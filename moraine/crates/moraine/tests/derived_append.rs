//! Ordinary transactions derive index entries from their rows.

use std::sync::Arc;

use arrow::{
    array::Int64Array,
    datatypes::{DataType, Field, Schema},
    record_batch::RecordBatch,
};
use moraine::{Catalog, CatalogOptions, ColumnDef, IndexDef, IndexMaintenance, InlineChunk};
use object_store::memory::InMemory;

#[tokio::test]
async fn ordinary_inline_appends_derive_entries_and_reject_duplicate_keys() {
    let catalog = Catalog::open(Arc::new(InMemory::new()), CatalogOptions::default())
        .await
        .unwrap();
    catalog
        .commit(async |tx| {
            let schema = tx.schema_by_name("main").await?.unwrap().id;
            tx.create_table(
                schema,
                "rows",
                &[ColumnDef {
                    name: "id".into(),
                    column_type: "BIGINT".into(),
                    ..Default::default()
                }],
            )
            .await?;
            Ok(())
        })
        .await
        .unwrap();
    let scope = catalog.read_scope().await.unwrap();
    let schema = scope.schema_by_name("main").await.unwrap().unwrap().id;
    let table = scope
        .table_by_name(schema, "rows")
        .await
        .unwrap()
        .unwrap()
        .id;
    let column = scope.columns_of(table).await.unwrap()[0].id;
    catalog
        .create_index(
            table,
            &IndexDef {
                name: "unique_id".into(),
                columns: vec![column],
                unique: true,
            },
            &[],
            IndexMaintenance::Synchronous,
            None,
            "",
        )
        .await
        .unwrap();
    let schema = Arc::new(Schema::new(vec![Field::new("id", DataType::Int64, false)]));
    let batch =
        RecordBatch::try_new(schema.clone(), vec![Arc::new(Int64Array::from(vec![42]))]).unwrap();
    let (arrow_schema, arrow_body) = inline_ipc(&batch);
    let chunk = InlineChunk {
        schema_version: 0,
        arrow_schema,
        arrow_body,
        row_count: 1,
    };
    catalog
        .commit(async |tx| {
            tx.inline_insert(table, &chunk).await?;
            Ok(())
        })
        .await
        .unwrap();
    let before = catalog.read_scope().await.unwrap().current_snapshot().id;
    let error = catalog
        .commit(async |tx| {
            tx.inline_insert(table, &chunk).await?;
            Ok(())
        })
        .await
        .unwrap_err();
    assert!(matches!(error, moraine::Error::Constraint(_)), "{error}");
    assert_eq!(
        catalog.read_scope().await.unwrap().current_snapshot().id,
        before
    );
}

#[allow(clippy::unwrap_used)]
fn inline_ipc(batch: &arrow::array::RecordBatch) -> (Vec<u8>, Vec<u8>) {
    use arrow::ipc::writer::{
        DictionaryTracker, IpcDataGenerator, IpcWriteContext, IpcWriteOptions, StreamWriter,
    };

    let mut schema = Vec::new();
    {
        let mut writer = StreamWriter::try_new(&mut schema, &batch.schema()).unwrap();
        writer.finish().unwrap();
    }
    let generator = IpcDataGenerator::default();
    let mut tracker = DictionaryTracker::new(false);
    let (_, encoded) = generator
        .encode(
            batch,
            &mut tracker,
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
    (schema, body)
}

#[allow(clippy::unwrap_used)]
async fn indexed_table() -> (Catalog, moraine::TableId, Vec<moraine::IndexId>) {
    let catalog = Catalog::open(Arc::new(InMemory::new()), CatalogOptions::default())
        .await
        .unwrap();
    catalog
        .commit(async |tx| {
            let schema = tx.schema_by_name("main").await?.unwrap().id;
            let table = tx
                .create_table(
                    schema,
                    "rows",
                    &[ColumnDef {
                        name: "id".into(),
                        column_type: "BIGINT".into(),
                        ..Default::default()
                    }],
                )
                .await?;
            let column = tx.columns_of(table).await?[0].id;
            for (name, unique) in [("unique_id", true), ("by_id", false)] {
                tx.create_index(
                    table,
                    &IndexDef {
                        name: name.into(),
                        columns: vec![column],
                        unique,
                    },
                )
                .await?;
            }
            Ok(())
        })
        .await
        .unwrap();
    let scope = catalog.read_scope().await.unwrap();
    let schema = scope.schema_by_name("main").await.unwrap().unwrap().id;
    let table = scope
        .table_by_name(schema, "rows")
        .await
        .unwrap()
        .unwrap()
        .id;
    let indexes = scope
        .indexes_of(table)
        .await
        .unwrap()
        .into_iter()
        .map(|index| index.id)
        .collect();
    (catalog, table, indexes)
}

#[allow(clippy::unwrap_used)]
fn batch(values: Vec<i64>) -> RecordBatch {
    let schema = Arc::new(Schema::new(vec![Field::new("id", DataType::Int64, false)]));
    RecordBatch::try_new(schema, vec![Arc::new(Int64Array::from(values))]).unwrap()
}

#[allow(clippy::unwrap_used)]
fn chunk(values: Vec<i64>) -> InlineChunk {
    let batch = batch(values);
    let (arrow_schema, arrow_body) = inline_ipc(&batch);
    InlineChunk {
        schema_version: 0,
        arrow_schema,
        arrow_body,
        row_count: u64::try_from(batch.num_rows()).unwrap(),
    }
}

#[allow(clippy::unwrap_used)]
async fn assert_rows(
    catalog: &Catalog,
    table: moraine::TableId,
    indexes: &[moraine::IndexId],
    value: i128,
    expected: &[u64],
) {
    for index in indexes {
        assert_eq!(
            catalog
                .index_lookup(
                    table,
                    *index,
                    &[moraine::IndexKeyValue::Int {
                        value,
                        width: moraine::IntWidth::I64
                    }]
                )
                .await
                .unwrap(),
            expected
        );
    }
}

#[tokio::test]
async fn inline_deletes_remove_every_index_entry_and_release_unique_keys() {
    let (catalog, table, indexes) = indexed_table().await;
    catalog
        .commit(async |tx| {
            tx.inline_insert(table, &chunk(vec![42, 43]))
                .await
                .map(|_| ())
        })
        .await
        .unwrap();
    assert_rows(&catalog, table, &indexes, 42, &[0]).await;
    catalog
        .commit(async |tx| tx.inline_delete(table, 0).await)
        .await
        .unwrap();
    assert_rows(&catalog, table, &indexes, 42, &[]).await;
    assert_rows(&catalog, table, &indexes, 43, &[1]).await;
    catalog
        .commit(async |tx| tx.inline_insert(table, &chunk(vec![42])).await.map(|_| ()))
        .await
        .unwrap();
    assert_rows(&catalog, table, &indexes, 42, &[2]).await;
    catalog.close().await.unwrap();
}

#[tokio::test]
async fn grouped_appends_enforce_uniqueness_across_members_and_roll_back_together() {
    let (catalog, table, indexes) = indexed_table().await;
    let before = catalog.read_scope().await.unwrap().current_snapshot().id;
    let error = catalog
        .commit_group(&[
            &|tx: &mut moraine::Transaction| {
                Box::pin(async move { tx.inline_insert(table, &chunk(vec![42])).await.map(|_| ()) })
            },
            &|tx: &mut moraine::Transaction| {
                Box::pin(async move { tx.inline_insert(table, &chunk(vec![42])).await.map(|_| ()) })
            },
        ])
        .await
        .unwrap_err();
    assert!(matches!(error, moraine::Error::Constraint(_)), "{error}");
    assert_eq!(
        catalog.read_scope().await.unwrap().current_snapshot().id,
        before
    );
    assert_rows(&catalog, table, &indexes, 42, &[]).await;
    catalog.close().await.unwrap();
}

#[tokio::test]
async fn parquet_appends_and_file_deletes_derive_every_index_from_the_data_store() {
    use object_store::{ObjectStoreExt, path::Path};
    let (catalog, table, indexes) = indexed_table().await;
    let store = Arc::new(InMemory::new());
    let mut bytes = Vec::new();
    let input = batch(vec![10, 20]);
    let mut writer =
        parquet::arrow::ArrowWriter::try_new(&mut bytes, input.schema(), None).unwrap();
    writer.write(&input).unwrap();
    writer.close().unwrap();
    let size = u64::try_from(bytes.len()).unwrap();
    let footer_size = u64::from(u32::from_le_bytes(
        bytes[bytes.len() - 8..bytes.len() - 4].try_into().unwrap(),
    )) + 8;
    store
        .put(&Path::from("prefix/main/rows/data.parquet"), bytes.into())
        .await
        .unwrap();
    let file = moraine::DataFile {
        path: "data.parquet".into(),
        path_is_relative: true,
        file_format: "parquet".into(),
        record_count: 2,
        file_size_bytes: size,
        footer_size,
        encryption_key: None,
        partition_values: vec![],
        column_stats: vec![],
    };
    let before = catalog.read_scope().await.unwrap().current_snapshot().id;
    let error = catalog
        .commit(async |tx| tx.register_data_file(table, file.clone()).await.map(|_| ()))
        .await
        .unwrap_err();
    assert!(matches!(error, moraine::Error::Constraint(_)), "{error}");
    assert_eq!(
        catalog.read_scope().await.unwrap().current_snapshot().id,
        before
    );
    catalog
        .commit(async |tx| {
            tx.set_data_store(moraine::DataStore::new(store.clone()), "prefix");
            tx.register_data_file(table, file.clone()).await.map(|_| ())
        })
        .await
        .unwrap();
    assert_rows(&catalog, table, &indexes, 10, &[0]).await;
    assert_rows(&catalog, table, &indexes, 20, &[1]).await;
    let file_id = catalog
        .read_scope()
        .await
        .unwrap()
        .data_files_of(table)
        .await
        .unwrap()[0]
        .id;
    catalog
        .commit(async |tx| {
            tx.set_data_store(moraine::DataStore::new(store.clone()), "prefix");
            tx.inline_file_delete(table, file_id, &[0]).await
        })
        .await
        .unwrap();
    assert_rows(&catalog, table, &indexes, 10, &[]).await;
    assert_rows(&catalog, table, &indexes, 20, &[1]).await;
    catalog.close().await.unwrap();
}
