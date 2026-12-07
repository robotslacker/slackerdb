//! Real inline rows for index fixtures.

use std::sync::Arc;

use arrow::{
    array::{ArrayRef, Int64Array},
    datatypes::{DataType, Field, Schema},
    record_batch::RecordBatch,
};
use moraine::{IndexDef, IndexId, IndexKeyValue, InlineChunk, Result, TableId, Transaction};

pub struct SeedRow {
    pub row_id: u64,
    pub values: Vec<Option<IndexKeyValue>>,
}

pub trait SeedIndex {
    async fn seed_index(
        &mut self,
        table: TableId,
        definition: &IndexDef,
        rows: &[SeedRow],
    ) -> Result<IndexId>;
}

#[allow(clippy::unwrap_used, clippy::panic)]
impl SeedIndex for Transaction {
    async fn seed_index(
        &mut self,
        table: TableId,
        definition: &IndexDef,
        rows: &[SeedRow],
    ) -> Result<IndexId> {
        let index = self.create_index(table, definition).await?;
        let columns = self.columns_of(table).await?;
        let schema = Arc::new(Schema::new(
            columns
                .iter()
                .map(|column| Field::new(&column.name, DataType::Int64, true))
                .collect::<Vec<_>>(),
        ));
        let mut start = 0;
        while start < rows.len() {
            let mut end = start + 1;
            while end < rows.len() && rows[end].row_id == rows[end - 1].row_id + 1 {
                end += 1;
            }
            let arrays: Vec<ArrayRef> = columns
                .iter()
                .map(|column| {
                    let position = definition.columns.iter().position(|id| *id == column.id);
                    Arc::new(Int64Array::from(
                        rows[start..end]
                            .iter()
                            .map(|row| {
                                position
                                    .and_then(|position| row.values[position].as_ref())
                                    .map(|value| match value {
                                        IndexKeyValue::Int { value, .. } => {
                                            i64::try_from(*value).unwrap()
                                        }
                                        _ => panic!("fixture expects BIGINT"),
                                    })
                            })
                            .collect::<Vec<_>>(),
                    )) as ArrayRef
                })
                .collect();
            let batch = RecordBatch::try_new(schema.clone(), arrays).unwrap();
            let chunk = inline_chunk(&batch);
            self.inline_insert_at(table, &chunk, rows[start].row_id)
                .await?;
            start = end;
        }
        Ok(index)
    }
}

#[allow(clippy::unwrap_used)]
pub fn inline_chunk(batch: &RecordBatch) -> InlineChunk {
    use arrow::ipc::writer::{
        DictionaryTracker, IpcDataGenerator, IpcWriteContext, IpcWriteOptions, StreamWriter,
    };
    let mut schema = Vec::new();
    StreamWriter::try_new(&mut schema, &batch.schema())
        .unwrap()
        .finish()
        .unwrap();
    let (_, encoded) = IpcDataGenerator::default()
        .encode(
            batch,
            &mut DictionaryTracker::new(false),
            &IpcWriteOptions::default(),
            &mut IpcWriteContext::default(),
        )
        .unwrap();
    let mut body = Vec::new();
    body.extend_from_slice(
        &u32::try_from(encoded.ipc_message.len())
            .unwrap()
            .to_le_bytes(),
    );
    body.extend_from_slice(&encoded.ipc_message);
    body.extend_from_slice(&encoded.arrow_data);
    InlineChunk {
        schema_version: 0,
        arrow_schema: schema,
        arrow_body: body,
        row_count: batch.num_rows() as u64,
    }
}

/// Cancels the real driver after its first durable partial step.
#[allow(clippy::unwrap_used, clippy::panic)]
pub async fn interrupt_build(
    catalog: &moraine::Catalog,
    table: TableId,
    definition: &IndexDef,
    store: Option<moraine::DataStore>,
    entries: usize,
) -> IndexId {
    let mut build = Box::pin(catalog.create_index_staged(
        table,
        definition,
        &[],
        store,
        "",
        Some(moraine::BuildStep {
            entries,
            bytes: 1024 * 1024,
        }),
    ));
    let checkpoint = tokio::time::timeout(std::time::Duration::from_secs(10), async {
        loop {
            let scope = catalog.read_scope().await.unwrap();
            if let Some(index) = scope.index_by_name(table, &definition.name).await.unwrap()
                && index.state == moraine::IndexState::Building
                && index.build_cursor.is_some()
            {
                break index.id;
            }
            tokio::task::yield_now().await;
        }
    });
    let index = tokio::select! {
        result = &mut build => panic!("build finished before cancellation: {result:?}"),
        index = checkpoint => index.unwrap(),
    };
    drop(build);
    index
}
