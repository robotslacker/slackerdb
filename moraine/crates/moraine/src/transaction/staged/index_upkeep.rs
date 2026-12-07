//! Equality-index upkeep for staged commits: deriving entry adds and
//! removals from registered files and inline chunks by scoped-reading
//! them.

use std::{collections::BTreeSet, time::Instant};

use arrow::datatypes::SchemaRef;
use bytes::Bytes;
use futures::{
    FutureExt, StreamExt, TryStreamExt,
    future::BoxFuture,
    stream::{self, BoxStream},
};
use tokio::sync::OnceCell;

use super::{
    Arc, CatalogSnapshot, Cell, ColumnInfo, DataStore, Error, HashMap, HashSet, IndexInfo,
    InlineOperation, ReadHandle, Result, RowOperation, StagedEntries, StagedIndexEntry, TableId,
    TableKind, commit, data_file,
    decode::{Cursor, decode_data_file, decode_delete_file},
    inline::inline_chunk_range_write,
    proto,
    rebase::Rebase,
    stage_index_entry_stream, store_inline,
};
use crate::{
    catalog::projection::{self, ProjectionCache},
    transaction::{operations::ChangeSet, session::CommitSession},
};

/// Mapping parents and children authored by this commit, before publication.
fn pending_mappings(ops: &[RowOperation]) -> Result<HashMap<(u64, u64), proto::MappingValue>> {
    let mut children = super::apply::collect_child_rows(ops, &Rebase::none())?;
    let mut mappings = HashMap::new();
    for operation in ops {
        if let RowOperation::Insert {
            table: TableKind::ColumnMapping,
            cells,
        } = operation
        {
            let mut mapping = super::decode::decode_column_mapping(cells)?;
            mapping.name_mappings = children
                .name_mappings
                .remove(&mapping.mapping_id)
                .unwrap_or_default();
            mappings.insert((mapping.table_id, mapping.mapping_id), mapping);
        }
    }
    Ok(mappings)
}

/// How many files one upkeep phase reads at once.
const FILE_READ_CONCURRENCY: usize = crate::data_file::WIDEST_PATH_FAN_OUT;

/// Per-commit fan-out into the process-wide Arrow encoding worker pool.
const INLINE_DECODE_CONCURRENCY: usize = 8;

/// Inline schema point reads one prefetch keeps in flight, sized for a
/// remote object store.
const INLINE_READ_CONCURRENCY: usize = 16;

/// What a commit changes that its tables' equality indexes must follow,
/// under the ids the commit lands with.
#[derive(Default)]
pub(crate) struct MaintenanceInputs<'a> {
    /// Tables this commit compacts and otherwise leaves alone.
    pub(crate) compacted: BTreeSet<u64>,
    /// Tables this commit kills rows in.
    pub(crate) deleted_from: BTreeSet<u64>,
    /// Name mappings the commit publishes, by `(table, mapping)`.
    pub(crate) mappings: HashMap<(u64, u64), proto::MappingValue>,
    /// Columns the commit writes, by `(table, column)`.
    pub(crate) pending_columns: HashMap<(u64, u64), proto::ColumnValue>,
    /// Inline schemas the commit registers, by `(table, version)`.
    pub(crate) pending_schemas: HashMap<(u64, u64), &'a [u8]>,
    /// Data files the commit registers.
    pub(crate) data_files: Vec<proto::DataFileValue>,
    /// Delete files the commit registers.
    pub(crate) delete_files: Vec<proto::DeleteFileValue>,
    /// Inline file deletions as `(table, data file, position)`.
    pub(crate) inline_file_deletes: Vec<(u64, u64, u64)>,
    /// Inline row deletions as `(table, row id)`.
    pub(crate) inline_deletes: Vec<(u64, u64)>,
    /// Data files the commit ends or removes, as `(table, data file)`.
    pub(crate) ended_data_files: Vec<(u64, u64)>,
    /// Inline chunks the commit inserts, with their tables.
    pub(crate) inline_chunks: Vec<(u64, InlineChunk<'a>)>,
}

impl<'a> MaintenanceInputs<'a> {
    /// The inputs a staged-row commit carries, rebased onto its premise.
    pub(super) fn from_rows(ops: &'a [RowOperation], rebase: &Rebase) -> Result<Self> {
        let scope = change_scope(ops)?;
        let mut inputs = Self {
            compacted: scope.compacted,
            deleted_from: scope.deleted_from,
            mappings: pending_mappings(ops)?,
            pending_schemas: pending_inline_schemas(ops),
            ..Self::default()
        };
        for op in ops {
            match op {
                RowOperation::Insert {
                    table: TableKind::Column,
                    cells,
                } => {
                    let column = super::decode::decode_column(cells)?;
                    inputs
                        .pending_columns
                        .insert((column.table_id, column.column_id), column);
                }
                RowOperation::Insert {
                    table: TableKind::DataFile,
                    cells,
                } => {
                    let mut file = decode_data_file(cells)?;
                    rebase.data_file(&mut file);
                    inputs.data_files.push(file);
                }
                RowOperation::Insert {
                    table: TableKind::DeleteFile,
                    cells,
                } => {
                    let mut file = decode_delete_file(cells)?;
                    rebase.delete_file(&mut file);
                    inputs.delete_files.push(file);
                }
                RowOperation::InlineFileDelete {
                    table_id,
                    data_file_id,
                    row_id,
                    ..
                } => inputs
                    .inline_file_deletes
                    .push((*table_id, *data_file_id, *row_id)),
                RowOperation::InlineInlineDelete {
                    table_id, row_id, ..
                } => inputs.inline_deletes.push((*table_id, *row_id)),
                RowOperation::UpdateSetEnd {
                    table: TableKind::DataFile,
                    cells,
                } => {
                    let (table_id, data_file_id) = ended_data_file(cells)?;
                    inputs
                        .ended_data_files
                        .push((table_id, rebase.file_id(data_file_id)));
                }
                RowOperation::InlineInsert {
                    table_id,
                    schema_version,
                    begin_snapshot,
                    row_id_start,
                    row_count,
                    arrow_body,
                    ..
                } => inputs.inline_chunks.push((
                    *table_id,
                    InlineChunk {
                        schema_version: *schema_version,
                        begin_snapshot: *begin_snapshot,
                        row_id_start: *row_id_start,
                        row_count: *row_count,
                        body: InlineBody::Borrowed(arrow_body),
                    },
                )),
                _ => {}
            }
        }
        Ok(inputs)
    }

    /// The inputs a typed transaction carries: its records against the
    /// state it read, under the ids it allocated.
    pub(crate) fn from_transaction(
        parts: &'a crate::transaction::verbs::TransactionParts,
        base: &CatalogSnapshot,
    ) -> Self {
        let changes = ChangeSet::from_operations(&parts.operations);
        let state = &parts.state;
        let mut inputs = Self {
            compacted: changes.compaction_only_tables(),
            deleted_from: changes.deleted_from_tables,
            inline_file_deletes: parts.inline_file_deletes.clone(),
            ..Self::default()
        };
        for (table_id, mappings) in &state.mappings {
            for (mapping_id, mapping) in mappings {
                let known = base
                    .mappings
                    .get(table_id)
                    .is_some_and(|known| known.contains_key(mapping_id));
                if !known {
                    inputs
                        .mappings
                        .insert((*table_id, *mapping_id), (**mapping).clone());
                }
            }
        }
        for (table_id, columns) in &state.columns {
            for (column_id, column) in columns {
                let unchanged = base
                    .columns
                    .get(table_id)
                    .and_then(|known| known.get(column_id))
                    .is_some_and(|known| known == column);
                if !unchanged {
                    inputs
                        .pending_columns
                        .insert((*table_id, *column_id), (**column).clone());
                }
            }
        }
        inputs.file_changes(state, base);
        for op in &parts.inline_ops {
            match op {
                super::super::inline::InlineStage::Schema {
                    table_id,
                    schema_version,
                    arrow_schema,
                } => {
                    inputs
                        .pending_schemas
                        .insert((*table_id, *schema_version), arrow_schema.as_slice());
                }
                super::super::inline::InlineStage::Insert {
                    table_id,
                    schema_version,
                    begin_snapshot,
                    row_id_start,
                    row_count,
                    arrow_body,
                    ..
                } => inputs.inline_chunks.push((
                    *table_id,
                    InlineChunk {
                        schema_version: *schema_version,
                        begin_snapshot: *begin_snapshot,
                        row_id_start: *row_id_start,
                        row_count: *row_count,
                        body: InlineBody::Slice(arrow_body),
                    },
                )),
                super::super::inline::InlineStage::Tombstone {
                    table_id, row_id, ..
                } => inputs.inline_deletes.push((*table_id, *row_id)),
                _ => {}
            }
        }
        inputs
    }

    /// The data files `state` registers, ends, or removes against `base`,
    /// and the delete files it registers.
    fn file_changes(&mut self, state: &CatalogSnapshot, base: &CatalogSnapshot) {
        for (table_id, files) in &state.data_files {
            let known = base.data_files.get(table_id);
            for (file_id, file) in files {
                match known.and_then(|known| known.get(file_id)) {
                    None => self.data_files.push((**file).clone()),
                    Some(before)
                        if before.end_snapshot.is_none() && file.end_snapshot.is_some() =>
                    {
                        self.ended_data_files.push((*table_id, *file_id));
                    }
                    Some(_) => {}
                }
            }
        }
        for (table_id, files) in &base.data_files {
            let remaining = state.data_files.get(table_id);
            for file_id in files.keys() {
                if !remaining.is_some_and(|remaining| remaining.contains_key(file_id)) {
                    self.ended_data_files.push((*table_id, *file_id));
                }
            }
        }
        for (table_id, files) in &state.delete_files {
            let known = base.delete_files.get(table_id);
            for (file_id, file) in files {
                if !known.is_some_and(|known| known.contains_key(file_id)) {
                    self.delete_files.push((**file).clone());
                }
            }
        }
    }

    /// Whether any table the inputs touch has an index in `base`.
    pub(crate) fn touches_indexed_table(&self, base: &CatalogSnapshot) -> bool {
        let indexed = |table_id: &u64| {
            base.indexes
                .get(table_id)
                .is_some_and(|set| !set.is_empty())
        };
        self.data_files.iter().any(|file| indexed(&file.table_id))
            || self.delete_files.iter().any(|file| indexed(&file.table_id))
            || self
                .inline_file_deletes
                .iter()
                .any(|(table, _, _)| indexed(table))
            || self.inline_deletes.iter().any(|(table, _)| indexed(table))
            || self
                .ended_data_files
                .iter()
                .any(|(table, _)| indexed(table))
            || self.inline_chunks.iter().any(|(table, _)| indexed(table))
    }
}

/// Decoded inline schemas shared by every chunk in one commit, one cell
/// per table version.
struct InlineSchemaCache<'a> {
    pending: &'a HashMap<(u64, u64), &'a [u8]>,
    decoded: tokio::sync::Mutex<HashMap<(u64, u64), Arc<SchemaCell>>>,
}

type SchemaCell = OnceCell<SchemaRef>;

impl<'a> InlineSchemaCache<'a> {
    fn new(pending: &'a HashMap<(u64, u64), &'a [u8]>) -> Self {
        Self {
            pending,
            decoded: tokio::sync::Mutex::new(HashMap::new()),
        }
    }

    /// Fills the cells for `versions` concurrently so each chunk's `get` is a
    /// hit. Failures are left for that `get` to surface, since a version no
    /// chunk ends up decoding must not fail the commit.
    async fn prefetch(
        &self,
        db_tx: &CommitSession,
        versions: impl IntoIterator<Item = (u64, u64)>,
    ) {
        let distinct: HashSet<(u64, u64)> = versions.into_iter().collect();
        let reads: Vec<BoxFuture<'_, ()>> = distinct
            .into_iter()
            .map(|(table_id, schema_version)| {
                async move {
                    let _ = self.get(db_tx, table_id, schema_version).await;
                }
                .boxed()
            })
            .collect();
        stream::iter(reads)
            .buffer_unordered(INLINE_READ_CONCURRENCY)
            .collect::<Vec<()>>()
            .await;
    }

    async fn get(
        &self,
        db_tx: &CommitSession,
        table_id: u64,
        schema_version: u64,
    ) -> Result<SchemaRef> {
        let key = (table_id, schema_version);
        let cell = {
            let mut decoded = self.decoded.lock().await;
            Arc::clone(decoded.entry(key).or_default())
        };

        let schema = cell
            .get_or_try_init(|| async {
                let schema_ipc = if let Some(bytes) = self.pending.get(&key) {
                    Bytes::copy_from_slice(bytes)
                } else {
                    store_inline::read_inline_schema(db_tx.handle(), table_id, schema_version)
                        .await?
                        .ok_or_else(|| {
                            Error::Corruption(format!(
                                "no inline schema for table {table_id} version {schema_version}"
                            ))
                        })?
                };
                data_file::decode_inline_schema(schema_ipc)
            })
            .await?;
        Ok(Arc::clone(schema))
    }
}

/// What a commit's registered and targeted files need before their entries
/// can be derived.
pub(super) struct FileContext<'a> {
    /// The `DATA_PATH` store, absent when the caller supplied none.
    store: Option<&'a DataStore>,
    handle: ReadHandle<'a>,
    /// The store-relative prefix data files resolve against.
    prefix: &'a str,
    /// Tables this commit compacts and does nothing else to.
    compacted: BTreeSet<u64>,
    /// Tables this commit kills rows in, which is what separates a data
    /// file dropped because its rows died from one ended because
    /// compaction re-homed them under their own ids.
    deleted_from: BTreeSet<u64>,
    delete_file_permits: Arc<tokio::sync::Semaphore>,
    metrics: Arc<data_file::ScopedReadMetrics>,
    /// Per-table index metadata and compiled projections, built on first use.
    indexing: std::sync::Mutex<HashMap<u64, Arc<TableIndexing>>>,
    mappings: HashMap<(u64, u64), proto::MappingValue>,
    pending_columns: HashMap<(u64, u64), proto::ColumnValue>,
    /// The handle's projection cache, for the inline locator scan's width
    /// bound.
    projections: &'a std::sync::RwLock<ProjectionCache>,
    /// The row-id bounds of the files read for their entries, handed back
    /// with the locator writes.
    bounds_writes: std::sync::Mutex<Vec<commit::StagedWrite>>,
}

impl FileContext<'_> {
    async fn file_columns(
        &self,
        base: &CatalogSnapshot,
        file: &proto::DataFileValue,
    ) -> Result<Vec<data_file::ReadColumn>> {
        let table = TableId::new(file.table_id);
        let mut columns = if let Some(mapping) = file
            .mapping_id
            .and_then(|id| self.mappings.get(&(file.table_id, id)))
        {
            base.mapped_read_columns(table, Some(file), Some(mapping))?
        } else {
            base.file_read_columns_at(self.handle, table, file).await?
        };
        if file.mapping_id.is_none() && file.begin_snapshot > base.snapshot.snapshot_id {
            self.apply_pending_column_names(file.table_id, &mut columns);
        }
        Ok(columns)
    }

    fn apply_pending_column_names(&self, table: u64, columns: &mut [data_file::ReadColumn]) {
        for column in columns {
            if let Some(pending) = self.pending_columns.get(&(table, column.field_id)) {
                column.source_name = Some(pending.column_name.clone());
                column.name_is_known = true;
            }
        }
    }

    fn indexing(&self, base: &CatalogSnapshot, table: TableId) -> Result<Arc<TableIndexing>> {
        let mut cache = self.indexing.lock().map_err(|_| {
            Error::Interrupted("index metadata cache poisoned by a failed upkeep task".to_owned())
        })?;
        if let Some(indexing) = cache.get(&table.get()) {
            return Ok(Arc::clone(indexing));
        }

        let indexing = Arc::new(TableIndexing::build(base, table)?);
        cache.insert(table.get(), Arc::clone(&indexing));
        Ok(indexing)
    }
}

/// One table's indexes with their projections compiled once: every index
/// (removals) and the subset maintained on write (additions).
struct TableIndexing {
    all: Arc<IndexSet>,
    maintained: Arc<IndexSet>,
    deferred: Vec<u64>,
}

/// Indexes with the projection compiled for each, in parallel order.
struct IndexSet {
    indexes: Vec<IndexInfo>,
    projections: Vec<data_file::IndexProjection>,
}

impl IndexSet {
    fn build(live_columns: &[ColumnInfo], indexes: Vec<IndexInfo>, table: TableId) -> Result<Self> {
        let projections = index_projections(live_columns, &indexes, table)?;
        Ok(Self {
            indexes,
            projections,
        })
    }
}

impl TableIndexing {
    fn build(base: &CatalogSnapshot, table: TableId) -> Result<Self> {
        let all = base.indexes_of(table);
        let live_columns = base.columns_of(table);
        let maintained: Vec<_> = all
            .iter()
            .filter(|index| index.maintenance != crate::catalog::IndexMaintenance::Deferred)
            .cloned()
            .collect();
        let deferred = all
            .iter()
            .filter(|index| index.maintenance == crate::catalog::IndexMaintenance::Deferred)
            .map(|index| index.id.get())
            .collect();

        Ok(Self {
            all: Arc::new(IndexSet::build(&live_columns, all, table)?),
            maintained: Arc::new(IndexSet::build(&live_columns, maintained, table)?),
            deferred,
        })
    }
}

type IndexEntryStream<'a> = BoxStream<'a, Result<StagedIndexEntry>>;

/// One chunk's removals with the row ids it covered.
type ChunkRemovals = Result<(Vec<StagedIndexEntry>, HashSet<u64>)>;

fn staged_entry_stream(entries: Vec<StagedIndexEntry>) -> IndexEntryStream<'static> {
    stream::iter(entries.into_iter().map(Ok)).boxed()
}

/// Streams equality-index entries for one registered data file, one
/// bounded read batch at a time.
async fn stream_data_file_index_entries(
    base: &CatalogSnapshot,
    file: &proto::DataFileValue,
    killed: Option<&TargetDeletes>,
    context: &FileContext<'_>,
) -> Result<IndexEntryStream<'static>> {
    let file = file.clone();
    let table = TableId::new(file.table_id);
    let indexes = Arc::clone(&context.indexing(base, table)?.maintained);
    if indexes.indexes.is_empty() {
        return Ok(stream::empty().boxed());
    }

    let data_store = context.store.ok_or_else(|| {
        Error::Constraint(format!(
            "data file {} on indexed table {} cannot be read to maintain its equality index: no \
             data-path store is available",
            file.data_file_id, file.table_id
        ))
    })?;

    let path = data_file_object_path(base, &file, context.prefix)?;
    let parquet = data_file::ParquetFile::new(
        data_store.clone(),
        path,
        file.file_size_bytes,
        file.footer_size,
    )
    .with_metrics(Arc::clone(&context.metrics));

    // The killed positions, the read columns, and the footer depend only
    // on the snapshot, so their reads overlap.
    let killed = async {
        match killed {
            Some(deletes) => resolve_target_deletes(base, context, deletes)
                .await
                .map(Some),
            None => Ok(None),
        }
    };
    let (killed, columns, ()) = futures::try_join!(
        killed,
        context.file_columns(base, &file),
        data_file::load_metadata(&parquet, false)
    )?;
    if let Some(killed) = &killed {
        refuse_out_of_range(killed, &file)?;
    }
    if let Some(bounds) =
        data_file::row_id_bounds(&parquet, file.row_id_start, file.record_count).await?
    {
        context
            .bounds_writes
            .lock()
            .map_err(|_| {
                Error::Interrupted("row-id bounds poisoned by a failed upkeep task".to_owned())
            })?
            .push(crate::transaction::row_id_bounds::staged_write(
                file.table_id,
                file.data_file_id,
                bounds,
            ));
    }

    // A row this same commit deletes out of the file it also registers is
    // never indexed: an entry's key carries no file, so a removal beside an
    // add would be indistinguishable from an UPDATE's.
    let entries = data_file::scoped_read_index_entry_batches(
        parquet.with_columns(columns),
        indexes.projections.clone(),
        data_file::ScopedRows::All,
        data_file::RowIdSource::Resolve {
            row_id_start: file.row_id_start,
        },
        killed.as_ref().map(|killed| &killed.positions),
    )
    .await?;
    Ok(entries
        .map(move |batch| {
            batch.and_then(|batch| staged_scoped_entries(&indexes.indexes, batch, false))
        })
        .map_ok(|batch| stream::iter(batch.into_iter().map(Ok)))
        .try_flatten()
        .boxed())
}

/// Compiles one Arrow projection per index.
fn index_projections(
    live_columns: &[ColumnInfo],
    indexes: &[IndexInfo],
    table: TableId,
) -> Result<Vec<data_file::IndexProjection>> {
    indexes
        .iter()
        .map(|index| {
            Ok(data_file::IndexProjection {
                index_id: index.id.get(),
                unique: index.unique,
                positions: index_positions(live_columns, index, table)?,
                directions: index.directions.clone(),
                nulls: index.nulls.clone(),
            })
        })
        .collect()
}

/// Attaches index metadata to already encoded Arrow keys.
fn staged_scoped_entries(
    indexes: &[IndexInfo],
    scoped: Vec<data_file::ScopedIndexEntry>,
    delete: bool,
) -> Result<Vec<StagedIndexEntry>> {
    scoped
        .into_iter()
        .map(|entry| staged_scoped_entry(indexes, entry, delete))
        .collect()
}

/// A file-derived deletion names a row live at the base snapshot, whose
/// unique entry can be held by no other row while the index is ready; it
/// is staged without the guard read. A building or poisoned index may
/// still hold the value for another row, so its deletions keep the guard.
pub(super) fn staged_scoped_entry(
    indexes: &[IndexInfo],
    entry: data_file::ScopedIndexEntry,
    delete: bool,
) -> Result<StagedIndexEntry> {
    let index = indexes.get(entry.index).ok_or_else(|| {
        Error::Corruption("scoped read returned an unknown index projection".to_owned())
    })?;
    let building = index.state != crate::catalog::IndexState::Ready;

    Ok(StagedIndexEntry {
        index_id: index.id.get(),
        unique: entry.unique,
        key: entry.key,
        row_id: entry.row_id,
        delete,
        building,
        known_absent: false,
        known_held: delete && !building,
    })
}

/// Stages the commit's index entry adds and removals, returning the ids of
/// any building indexes a duplicate poisoned with the bytes the entries
/// put on the batch.
#[allow(clippy::too_many_lines, clippy::too_many_arguments)]
pub(crate) async fn stage_index_maintenance(
    db_tx: &Arc<CommitSession>,
    base: &CatalogSnapshot,
    inputs: MaintenanceInputs<'_>,
    data_store: Option<&DataStore>,
    data_prefix: &str,
    metrics: Arc<data_file::ScopedReadMetrics>,
    projections: &std::sync::RwLock<ProjectionCache>,
) -> Result<StagedEntries> {
    for (table, indexes) in &base.indexes {
        if indexes
            .values()
            .any(|index| index.derived_only != Some(true))
        {
            let mut selected = base.clone();
            selected.indexes = [(*table, indexes.clone())].into_iter().collect();
            if inputs.touches_indexed_table(&selected) {
                return Err(Error::Constraint(format!(
                    "table {table} has a legacy index; drop and rebuild it before writing"
                )));
            }
        }
    }
    let inline_schemas = InlineSchemaCache::new(&inputs.pending_schemas);
    let context = FileContext {
        store: data_store,
        handle: db_tx.handle(),
        prefix: data_prefix,
        compacted: inputs.compacted.clone(),
        deleted_from: inputs.deleted_from.clone(),
        delete_file_permits: Arc::new(tokio::sync::Semaphore::new(FILE_READ_CONCURRENCY)),
        metrics: Arc::clone(&metrics),
        indexing: std::sync::Mutex::new(HashMap::new()),
        mappings: inputs.mappings.clone(),
        pending_columns: inputs.pending_columns.clone(),
        projections,
        bounds_writes: std::sync::Mutex::new(Vec::new()),
    };

    let DeletePlan {
        inline: inline_deletes,
        files: file_deletes,
    } = plan_deletes(base, &inputs, &context)?;
    // Shared between the add that reads around a target's kills and the
    // removal branch; the streams below own their items so their futures
    // carry no borrow.
    let file_deletes: HashMap<(u64, u64), Arc<TargetDeletes>> = file_deletes
        .into_iter()
        .map(|(key, deletes)| (key, Arc::new(deletes)))
        .collect();

    let AddPlan {
        registered,
        deferred,
        adds,
    } = plan_adds(base, &inputs, &file_deletes, &context)?;

    let locator_writes = Arc::new(tokio::sync::Mutex::new(Vec::new()));
    let locator_writes_for_removals = Arc::clone(&locator_writes);
    let mut staged_chunks = staged_inline_chunks(&inputs);
    let mut staged_versions = Vec::new();
    for (table_id, chunks) in &staged_chunks {
        if !context
            .indexing(base, TableId::new(*table_id))?
            .all
            .indexes
            .is_empty()
        {
            staged_versions.extend(chunks.iter().map(|chunk| (*table_id, chunk.schema_version)));
        }
    }
    inline_schemas.prefetch(db_tx, staged_versions).await;
    // Each phase is a vector of boxed futures rather than a mapped stream:
    // a closure returning an async block leaves the commit future's `Send`
    // proof to late-bound lifetimes the compiler cannot discharge.
    let mut inline_removals: Vec<BoxFuture<'_, Result<IndexEntryStream<'static>>>> = Vec::new();
    for (table_id, row_ids) in inline_deletes {
        let locator_writes = Arc::clone(&locator_writes_for_removals);
        let staged_chunks = staged_chunks.remove(&table_id).unwrap_or_default();
        inline_removals.push(
            inline_delete_removals(
                db_tx,
                base,
                &inline_schemas,
                &context,
                table_id,
                row_ids,
                staged_chunks,
                locator_writes,
            )
            .boxed(),
        );
    }
    let inline_deletions = stream::iter(inline_removals)
        .buffer_unordered(FILE_READ_CONCURRENCY)
        .try_flatten_unordered(None);

    let mut file_removals: Vec<BoxFuture<'_, Result<IndexEntryStream<'static>>>> = Vec::new();
    for ((table_id, data_file_id), deletes) in &file_deletes {
        if !registered.contains(&(*table_id, *data_file_id)) {
            file_removals.push(
                stream_file_delete_index_entries(base, *table_id, *data_file_id, deletes, &context)
                    .boxed(),
            );
        }
    }
    let file_deletions = stream::iter(file_removals)
        .buffer_unordered(FILE_READ_CONCURRENCY)
        .try_flatten_unordered(None);

    let deletions = stream::select(inline_deletions, file_deletions);

    let mut addition_reads: Vec<BoxFuture<'_, Result<IndexEntryStream<'static>>>> = Vec::new();
    for add in adds {
        addition_reads.push(produce_addition(db_tx, base, &inline_schemas, &context, add).boxed());
    }
    let additions = stream::iter(addition_reads)
        .buffer_unordered(FILE_READ_CONCURRENCY)
        .try_flatten_unordered(None);

    let mut staged = stage_index_entry_stream(db_tx, deletions, additions, 0).await?;
    staged.metrics.scoped_read = metrics.tally();
    // Handed back unstaged: this phase may run beside the inline
    // translation, which reads the directory these would write.
    staged.locator_writes = std::mem::take(&mut *locator_writes.lock().await);
    staged.locator_writes.extend(
        context
            .bounds_writes
            .into_inner()
            .unwrap_or_else(std::sync::PoisonError::into_inner),
    );
    staged.deferred = deferred.into_iter().collect();

    Ok(staged)
}

/// Removals for one table's inline row deletions, handing the directory
/// repairs they derive to `locator_writes`.
#[allow(clippy::too_many_arguments)]
async fn inline_delete_removals(
    db_tx: &CommitSession,
    base: &CatalogSnapshot,
    inline_schemas: &InlineSchemaCache<'_>,
    context: &FileContext<'_>,
    table_id: u64,
    row_ids: Vec<u64>,
    staged_chunks: Vec<InlineChunk<'static>>,
    locator_writes: Arc<tokio::sync::Mutex<Vec<commit::StagedWrite>>>,
) -> Result<IndexEntryStream<'static>> {
    let (entries, writes) = stage_inline_delete_entries(
        db_tx,
        base,
        inline_schemas,
        context,
        table_id,
        &row_ids,
        staged_chunks,
    )
    .await?;
    locator_writes.lock().await.extend(writes);
    Ok(staged_entry_stream(entries))
}

async fn produce_addition(
    db_tx: &CommitSession,
    base: &CatalogSnapshot,
    inline_schemas: &InlineSchemaCache<'_>,
    context: &FileContext<'_>,
    add: Add,
) -> Result<IndexEntryStream<'static>> {
    match add {
        Add::File { file, killed } => {
            stream_data_file_index_entries(base, &file, killed.as_deref(), context).await
        }
        Add::Inline { table_id, chunk } => {
            let entries = inline_chunk_index_entries(
                db_tx,
                base,
                inline_schemas,
                context,
                table_id,
                chunk,
                None,
            )
            .await?;
            Ok(staged_entry_stream(entries))
        }
    }
}

/// Classifies every staged delete without reading a data-store object;
/// each Parquet delete file stays attached to its target until that
/// target's producer resolves it.
fn plan_deletes(
    base: &CatalogSnapshot,
    inputs: &MaintenanceInputs<'_>,
    context: &FileContext<'_>,
) -> Result<DeletePlan> {
    let mut plan = DeletePlan::default();
    let indexed = |table_id: u64| -> Result<bool> {
        Ok(!context.compacted.contains(&table_id)
            && !context
                .indexing(base, TableId::new(table_id))?
                .all
                .indexes
                .is_empty())
    };
    for delete_file in &inputs.delete_files {
        if indexed(delete_file.table_id)? {
            plan.files
                .entry((delete_file.table_id, delete_file.data_file_id))
                .or_default()
                .files
                .push(delete_file.clone());
        }
    }
    // An inlined file-delete names a physical position, as a delete file's
    // `pos` does. Gated on the table's indexes as the delete-file arm is:
    // an unindexed table derives no entries, so its target must not be
    // planned at all, since resolving one reads the file's committed
    // delete files.
    for (table_id, data_file_id, position) in &inputs.inline_file_deletes {
        if indexed(*table_id)? {
            plan.files
                .entry((*table_id, *data_file_id))
                .or_default()
                .positions
                .push(*position);
        }
    }
    for (table_id, row_id) in &inputs.inline_deletes {
        if !context.compacted.contains(table_id) {
            plan.inline.entry(*table_id).or_default().push(*row_id);
        }
    }
    // A delete covering a file drops it rather than writing a delete file,
    // so nothing names the dead positions: the whole live remainder of the
    // file died. Gated on the commit having killed rows in this table,
    // since ending a data file also expresses compaction and a rewrite,
    // which re-home rows under their own ids and must keep every entry.
    for (table_id, data_file_id) in &inputs.ended_data_files {
        if context.deleted_from.contains(table_id) && indexed(*table_id)? {
            plan.files
                .entry((*table_id, *data_file_id))
                .or_default()
                .dropped = true;
        }
    }

    Ok(plan)
}

/// The `(table, data file)` an `UpdateSetEnd` or `UpdateSetBegin` over
/// `ducklake_data_file` names.
pub(super) fn ended_data_file(cells: &[Cell]) -> Result<(u64, u64)> {
    let mut cursor = Cursor::new(TableKind::DataFile, cells);
    let table_id = cursor.u64()?;
    let data_file_id = cursor.u64()?;
    Ok((table_id, data_file_id))
}

/// Plans entry additions without reading their bytes.
fn plan_adds(
    base: &CatalogSnapshot,
    inputs: &MaintenanceInputs<'_>,
    file_deletes: &HashMap<(u64, u64), Arc<TargetDeletes>>,
    context: &FileContext<'_>,
) -> Result<AddPlan> {
    let mut registered: HashSet<(u64, u64)> = HashSet::new();
    let mut deferred = BTreeSet::new();
    let mut adds: Vec<Add> = Vec::new();

    for file in &inputs.data_files {
        // A compacted file's entries are already stored under the same
        // keys; it is left out of `registered` too, since the commit
        // stages no delete against it.
        if context.compacted.contains(&file.table_id) {
            continue;
        }
        deferred.extend(
            context
                .indexing(base, TableId::new(file.table_id))?
                .deferred
                .iter()
                .copied(),
        );
        let key = (file.table_id, file.data_file_id);
        registered.insert(key);
        adds.push(Add::File {
            file: file.clone(),
            killed: file_deletes.get(&key).map(Arc::clone),
        });
    }
    for (table_id, chunk) in &inputs.inline_chunks {
        deferred.extend(
            context
                .indexing(base, TableId::new(*table_id))?
                .deferred
                .iter()
                .copied(),
        );
        adds.push(Add::Inline {
            table_id: *table_id,
            chunk: chunk.clone().into_owned(),
        });
    }

    Ok(AddPlan {
        registered,
        deferred,
        adds,
    })
}

#[derive(Default)]
struct DeletePlan {
    inline: HashMap<u64, Vec<u64>>,
    files: HashMap<(u64, u64), TargetDeletes>,
}

/// Every source of killed positions for one physical data file; delete
/// files stay unread until the target's producer starts.
#[derive(Default)]
struct TargetDeletes {
    positions: Vec<u64>,
    files: Vec<proto::DeleteFileValue>,
    /// The commit drops the file outright, which names every position it
    /// still held rather than any list of them.
    dropped: bool,
}

/// Addition reads and the metadata needed to exclude same-commit targets
/// from the removal branch.
struct AddPlan {
    registered: HashSet<(u64, u64)>,
    deferred: BTreeSet<u64>,
    adds: Vec<Add>,
}

/// One add a commit derives entries from; owned, so the stream reading it
/// borrows nothing.
enum Add {
    /// A registered data file, read from the data store.
    File {
        file: proto::DataFileValue,
        killed: Option<Arc<TargetDeletes>>,
    },
    /// An inlined chunk the commit itself carries.
    Inline {
        table_id: u64,
        chunk: InlineChunk<'static>,
    },
}

/// What this commit's `ducklake_snapshot_changes` row says about the
/// tables it touches; both sets empty without one.
#[derive(Default)]
struct ChangeScope {
    /// Tables this commit compacts and otherwise leaves alone.
    compacted: BTreeSet<u64>,
    /// Tables this commit kills rows in.
    deleted_from: BTreeSet<u64>,
}

fn change_scope(ops: &[RowOperation]) -> Result<ChangeScope> {
    let Some(cells) = ops.iter().find_map(|op| match op {
        RowOperation::Insert {
            table: TableKind::SnapshotChanges,
            cells,
        } => Some(cells.as_slice()),
        _ => None,
    }) else {
        return Ok(ChangeScope::default());
    };

    // The row's full shape is validated when the snapshot record is built.
    let mut cursor = Cursor::new(TableKind::SnapshotChanges, cells);
    cursor.u64()?;
    let changes = ChangeSet::parse(&cursor.string()?);
    Ok(ChangeScope {
        compacted: changes.compaction_only_tables(),
        deleted_from: changes.deleted_from_tables,
    })
}

/// The inline chunks this commit stages, grouped by table.
fn staged_inline_chunks(inputs: &MaintenanceInputs<'_>) -> HashMap<u64, Vec<InlineChunk<'static>>> {
    let mut chunks: HashMap<u64, Vec<InlineChunk<'static>>> = HashMap::new();
    for (table_id, chunk) in &inputs.inline_chunks {
        chunks
            .entry(*table_id)
            .or_default()
            .push(chunk.clone().into_owned());
    }
    chunks
}

/// The inline schemas this commit registers, for a chunk whose
/// `inline/schema` record is not committed yet (the first insert).
pub(super) fn pending_inline_schemas(ops: &[RowOperation]) -> HashMap<(u64, u64), &[u8]> {
    ops.iter()
        .filter_map(|op| match op {
            RowOperation::InlineSchema {
                table_id,
                schema_version,
                arrow_schema,
            } => Some(((*table_id, *schema_version), arrow_schema.as_slice())),
            _ => None,
        })
        .collect()
}

/// The index entries for one inline chunk's rows: every row when `held` is
/// `None` (an insert), or removals for just those rows when it is `Some`.
async fn inline_chunk_index_entries(
    db_tx: &CommitSession,
    base: &CatalogSnapshot,
    inline_schemas: &InlineSchemaCache<'_>,
    context: &FileContext<'_>,
    table_id: u64,
    chunk: InlineChunk<'_>,
    held: Option<&HashSet<u64>>,
) -> Result<Vec<StagedIndexEntry>> {
    let indexing = context.indexing(base, TableId::new(table_id))?;
    let indexes = if held.is_some() {
        Arc::clone(&indexing.all)
    } else {
        Arc::clone(&indexing.maintained)
    };
    if indexes.indexes.is_empty() {
        return Ok(Vec::new());
    }

    let schema = inline_schemas
        .get(db_tx, table_id, chunk.schema_version)
        .await?;
    let mut columns = base
        .inline_read_columns(db_tx.handle(), TableId::new(table_id), chunk.begin_snapshot)
        .await?;
    if chunk.begin_snapshot > base.snapshot.snapshot_id {
        context.apply_pending_column_names(table_id, &mut columns);
    }
    let body = chunk.body.into_bytes();
    let memory = Arc::new(crate::MemoryReservation::reserve(
        (body.len() as u64)
            .saturating_mul(4)
            .saturating_add(
                held.map_or(0, |rows| rows.capacity() as u64)
                    .saturating_mul(32),
            )
            .saturating_add(schema.fields().size() as u64)
            .saturating_add(4096),
    )?);
    let plan = InlineDecodePlan {
        columns,
        schema,
        body,
        indexes,
        row_id_start: chunk.row_id_start,
        held: held.cloned(),
    };

    let metrics = Arc::clone(&context.metrics);
    data_file::run_bounded_index_encoding(memory, move || {
        let started = Instant::now();
        metrics.inline_chunk();
        let result = plan.derive();
        metrics.encoded(started.elapsed());
        result
    })
    .await
}

/// Owned input for one blocking Arrow decode.
struct InlineDecodePlan {
    columns: Vec<data_file::ReadColumn>,
    schema: SchemaRef,
    body: Bytes,
    indexes: Arc<IndexSet>,
    row_id_start: u64,
    held: Option<HashSet<u64>>,
}

impl InlineDecodePlan {
    /// Decodes the chunk and encodes each row's index keys.
    fn derive(self) -> Result<Vec<StagedIndexEntry>> {
        let scoped = data_file::inline_batch_index_entries(
            self.schema,
            &self.body,
            &self.indexes.projections,
            self.row_id_start,
            self.held.as_ref(),
            Some(&self.columns),
        )?;
        let delete = self.held.is_some();
        let mut entries = staged_scoped_entries(&self.indexes.indexes, scoped, delete)?;
        // A chunk is selected by row-id range, not liveness: a superseded
        // version of a row, or the commit's own re-insert of it, derives a
        // removal whose value another live row may hold. Keep the guard.
        for entry in &mut entries {
            entry.known_held = false;
        }
        Ok(entries)
    }
}

/// One inline chunk this commit can read: already committed, or staged by
/// the commit itself.
#[derive(Clone)]
pub(crate) struct InlineChunk<'a> {
    schema_version: u64,
    begin_snapshot: u64,
    row_id_start: u64,
    row_count: u64,
    body: InlineBody<'a>,
}

impl InlineChunk<'_> {
    /// The chunk with its body copied out of the borrow.
    fn into_owned(self) -> InlineChunk<'static> {
        InlineChunk {
            schema_version: self.schema_version,
            begin_snapshot: self.begin_snapshot,
            row_id_start: self.row_id_start,
            row_count: self.row_count,
            body: InlineBody::Owned(self.body.into_bytes()),
        }
    }

    /// The ids of `sorted_row_ids` this chunk holds; the input is sorted
    /// ascending, so they form one contiguous run.
    fn held<'r>(&self, sorted_row_ids: &'r [u64]) -> &'r [u64] {
        let row_id_end = self.row_id_start.saturating_add(self.row_count);
        let start = sorted_row_ids.partition_point(|&row_id| row_id < self.row_id_start);
        let end = sorted_row_ids.partition_point(|&row_id| row_id < row_id_end);
        &sorted_row_ids[start..end.max(start)]
    }
}

#[derive(Clone)]
enum InlineBody<'a> {
    Borrowed(&'a Bytes),
    Slice(&'a [u8]),
    Owned(Bytes),
}

impl InlineBody<'_> {
    fn into_bytes(self) -> Bytes {
        match self {
            Self::Borrowed(body) => body.clone(),
            Self::Slice(body) => Bytes::copy_from_slice(body),
            Self::Owned(body) => body,
        }
    }
}

/// Derives removals for `sorted_row_ids` (sorted, unique) from the chunks
/// `locators` name; the locators arrive in ascending, non-overlapping row
/// order, so one forward walk assigns each its held run.
async fn derive_located_inline_removals(
    db_tx: &CommitSession,
    base: &CatalogSnapshot,
    inline_schemas: &InlineSchemaCache<'_>,
    context: &FileContext<'_>,
    table_id: u64,
    sorted_row_ids: &[u64],
    locators: Vec<store_inline::InlineChunkLocator>,
) -> Result<(Vec<StagedIndexEntry>, HashSet<u64>)> {
    let mut reads: Vec<BoxFuture<'_, ChunkRemovals>> = Vec::new();
    for locator in locators {
        // Ranges can overlap: an UPDATE re-inlines a row inside another live
        // chunk's range, so each locator takes the rows its own bounds hold
        // rather than consuming a shared cursor, which would give a shared
        // row to whichever locator came first.
        let low = sorted_row_ids.partition_point(|&row| row < locator.row_id_start());
        let high = sorted_row_ids.partition_point(|&row| row <= locator.row_id_end());
        let held: HashSet<u64> = sorted_row_ids[low..high].iter().copied().collect();
        reads.push(
            located_chunk_removals(
                db_tx,
                base,
                inline_schemas,
                context,
                table_id,
                locator,
                held,
            )
            .boxed(),
        );
    }
    let resolved = stream::iter(reads)
        .buffer_unordered(INLINE_DECODE_CONCURRENCY)
        .try_collect::<Vec<_>>()
        .await?;

    let (derived_vec, covered_vec): (Vec<_>, Vec<_>) = resolved.into_iter().unzip();
    let derived = derived_vec.into_iter().flatten().collect::<Vec<_>>();
    let covered = covered_vec.into_iter().flatten().collect::<HashSet<_>>();
    Ok((derived, covered))
}

/// Reads the chunk a locator names and derives removals for `held`.
async fn located_chunk_removals(
    db_tx: &CommitSession,
    base: &CatalogSnapshot,
    inline_schemas: &InlineSchemaCache<'_>,
    context: &FileContext<'_>,
    table_id: u64,
    locator: store_inline::InlineChunkLocator,
    held: HashSet<u64>,
) -> ChunkRemovals {
    let (operation, value) =
        store_inline::read_inline_chunk_locator(db_tx.handle(), table_id, locator).await?;
    let InlineOperation::Insert {
        schema_version,
        begin_snapshot,
        ..
    } = operation
    else {
        return Err(Error::Corruption(
            "inline chunk locator names a non-insert operation".to_owned(),
        ));
    };
    let chunk = InlineChunk {
        schema_version,
        begin_snapshot,
        row_id_start: value.row_id_start,
        row_count: value.row_count,
        body: InlineBody::Owned(value.body),
    };
    chunk_removals(db_tx, base, inline_schemas, context, table_id, chunk, held).await
}

/// Derives removals for `held` from one chunk.
async fn chunk_removals(
    db_tx: &CommitSession,
    base: &CatalogSnapshot,
    inline_schemas: &InlineSchemaCache<'_>,
    context: &FileContext<'_>,
    table_id: u64,
    chunk: InlineChunk<'static>,
    held: HashSet<u64>,
) -> ChunkRemovals {
    let entries = inline_chunk_index_entries(
        db_tx,
        base,
        inline_schemas,
        context,
        table_id,
        chunk,
        Some(&held),
    )
    .await?;
    Ok((entries, held))
}

async fn derive_inline_chunk_removals(
    db_tx: &CommitSession,
    base: &CatalogSnapshot,
    inline_schemas: &InlineSchemaCache<'_>,
    context: &FileContext<'_>,
    table_id: u64,
    sorted_row_ids: &[u64],
    chunks: Vec<InlineChunk<'static>>,
) -> Result<(Vec<StagedIndexEntry>, HashSet<u64>)> {
    let mut reads: Vec<BoxFuture<'_, ChunkRemovals>> = Vec::new();
    for chunk in chunks {
        let held: HashSet<u64> = chunk.held(sorted_row_ids).iter().copied().collect();
        if held.is_empty() {
            continue;
        }
        reads.push(
            chunk_removals(db_tx, base, inline_schemas, context, table_id, chunk, held).boxed(),
        );
    }
    let resolved = stream::iter(reads)
        .buffer_unordered(INLINE_DECODE_CONCURRENCY)
        .try_collect::<Vec<_>>()
        .await?;

    let (derived_vec, covered_vec): (Vec<_>, Vec<_>) = resolved.into_iter().unzip();
    let derived = derived_vec.into_iter().flatten().collect::<Vec<_>>();
    let covered = covered_vec.into_iter().flatten().collect::<HashSet<_>>();
    Ok((derived, covered))
}

fn legacy_inline_locator_writes(
    table_id: u64,
    chunks: &[(InlineOperation, proto::InlineChunkValue)],
) -> Result<Vec<commit::StagedWrite>> {
    chunks
        .iter()
        .filter_map(|(operation, chunk)| {
            if let InlineOperation::Insert {
                schema_version,
                begin_snapshot,
                chunk_seq,
                ..
            } = operation
            {
                Some(inline_chunk_range_write(
                    table_id,
                    *schema_version,
                    *begin_snapshot,
                    *chunk_seq,
                    chunk.row_id_start,
                    chunk.row_count,
                ))
            } else {
                None
            }
        })
        .collect()
}

/// Derives the entry removals for rows tombstoned out of inline chunks,
/// reading each row's indexed values from the chunk holding it.
async fn stage_inline_delete_entries(
    db_tx: &CommitSession,
    base: &CatalogSnapshot,
    inline_schemas: &InlineSchemaCache<'_>,
    context: &FileContext<'_>,
    table_id: u64,
    row_ids: &[u64],
    staged_chunks: Vec<InlineChunk<'static>>,
) -> Result<(Vec<StagedIndexEntry>, Vec<commit::StagedWrite>)> {
    if context
        .indexing(base, TableId::new(table_id))?
        .all
        .indexes
        .is_empty()
    {
        return Ok((Vec::new(), Vec::new()));
    }

    let mut sorted_row_ids = row_ids.to_vec();
    sorted_row_ids.sort_unstable();
    sorted_row_ids.dedup();

    let committed = async {
        let locators = store_inline::find_inline_chunk_locators_for_rows(
            db_tx.handle(),
            table_id,
            row_ids,
            projection::inline_chunk_width(context.projections, table_id),
        )
        .await?;
        if let Some(locators) = locators {
            inline_schemas
                .prefetch(
                    db_tx,
                    locators
                        .iter()
                        .filter_map(|locator| Some((table_id, locator.schema_version()?))),
                )
                .await;
            let (entries, covered) = derive_located_inline_removals(
                db_tx,
                base,
                inline_schemas,
                context,
                table_id,
                &sorted_row_ids,
                locators,
            )
            .await?;

            return Ok((entries, covered, Vec::new()));
        }

        let committed = store_inline::scan_inline_chunks(db_tx.handle(), table_id).await?;
        let locator_writes = legacy_inline_locator_writes(table_id, &committed)?;
        let chunks: Vec<_> = committed
            .into_iter()
            .filter_map(|(operation, value)| match operation {
                InlineOperation::Insert {
                    schema_version,
                    begin_snapshot,
                    ..
                } => Some(InlineChunk {
                    schema_version,
                    begin_snapshot,
                    row_id_start: value.row_id_start,
                    row_count: value.row_count,
                    body: InlineBody::Owned(value.body),
                }),
                _ => None,
            })
            .collect();
        inline_schemas
            .prefetch(
                db_tx,
                chunks.iter().map(|chunk| (table_id, chunk.schema_version)),
            )
            .await;
        let (entries, covered) = derive_inline_chunk_removals(
            db_tx,
            base,
            inline_schemas,
            context,
            table_id,
            &sorted_row_ids,
            chunks,
        )
        .await?;

        Ok::<_, Error>((entries, covered, locator_writes))
    };

    // A row inserted and deleted inside one commit lives in a chunk that is
    // still only staged.
    let staged = derive_inline_chunk_removals(
        db_tx,
        base,
        inline_schemas,
        context,
        table_id,
        &sorted_row_ids,
        staged_chunks,
    );
    let ((mut entries, mut covered, locator_writes), (staged_entries, staged_covered)) =
        futures::try_join!(committed, staged)?;
    entries.extend(staged_entries);
    covered.extend(staged_covered);

    // A tombstone naming no live chunk would leave its entries behind.
    if let Some(missing) = row_ids.iter().find(|row_id| !covered.contains(row_id)) {
        return Err(Error::Corruption(format!(
            "inline delete of row {missing} on indexed table {table_id} names no inline chunk, so \
             its index entries cannot be derived"
        )));
    }
    Ok((entries, locator_writes))
}

/// The physical row positions (not row ids) a commit kills inside one data
/// file, sorted and unique.
#[derive(Debug)]
pub(super) struct KilledRows {
    positions: data_file::RowPositions,
}

impl KilledRows {
    fn from_unsorted(positions: Vec<u64>) -> Self {
        Self {
            positions: data_file::RowPositions::from_unsorted(positions),
        }
    }

    fn is_empty(&self) -> bool {
        self.positions.is_empty()
    }
}

/// The positions of one data file that were already dead before this
/// commit: the union of the delete files `base` holds against it.
async fn committed_dead_positions(
    base: &CatalogSnapshot,
    table_id: u64,
    data_file_id: u64,
    context: &FileContext<'_>,
) -> Result<Vec<u64>> {
    let committed = base.delete_files_targeting(table_id, data_file_id);

    let reads: Vec<BoxFuture<'_, Result<Vec<u64>>>> = committed
        .map(|delete_file| read_delete_file_positions(base, delete_file, context).boxed())
        .collect();
    let discovered: Vec<Vec<u64>> = stream::iter(reads)
        .buffer_unordered(FILE_READ_CONCURRENCY)
        .try_collect()
        .await?;
    Ok(discovered.into_iter().flatten().collect())
}

/// Resolves every delete source for one data file into one sorted, unique
/// position set.
async fn resolve_target_deletes(
    base: &CatalogSnapshot,
    context: &FileContext<'_>,
    deletes: &TargetDeletes,
) -> Result<KilledRows> {
    let positions = named_positions(base, context, deletes).await?;
    Ok(KilledRows::from_unsorted(positions))
}

/// The positions every delete source names, unsorted and possibly repeated.
async fn named_positions(
    base: &CatalogSnapshot,
    context: &FileContext<'_>,
    deletes: &TargetDeletes,
) -> Result<Vec<u64>> {
    let reads: Vec<BoxFuture<'_, Result<Vec<u64>>>> = deletes
        .files
        .iter()
        .map(|delete_file| read_delete_file_positions(base, delete_file, context).boxed())
        .collect();
    let discovered: Vec<Vec<u64>> = stream::iter(reads)
        .buffer_unordered(FILE_READ_CONCURRENCY)
        .try_collect()
        .await?;
    let mut positions = deletes.positions.clone();
    positions.extend(discovered.into_iter().flatten());
    Ok(positions)
}

/// The positions of one committed data file this commit *newly* kills.
///
/// DuckLake rewrites a delete file whole, so each one names every position
/// dead so far. Without subtracting what was already dead, one commit's
/// removals grow with the file's whole delete history — a scoped read of
/// rows whose entries went several commits ago.
async fn newly_killed_rows(
    base: &CatalogSnapshot,
    table_id: u64,
    data_file_id: u64,
    context: &FileContext<'_>,
    deletes: &TargetDeletes,
) -> Result<KilledRows> {
    let (mut positions, already_dead) = futures::try_join!(
        named_positions(base, context, deletes),
        committed_dead_positions(base, table_id, data_file_id, context)
    )?;

    if deletes.dropped {
        positions.extend(0..live_data_file(base, table_id, data_file_id)?.record_count);
    }

    if !already_dead.is_empty() {
        let already_dead: HashSet<u64> = already_dead.into_iter().collect();
        positions.retain(|position| !already_dead.contains(position));
    }

    Ok(KilledRows::from_unsorted(positions))
}

/// Reads physical positions from one already-decoded delete-file record.
async fn read_delete_file_positions(
    base: &CatalogSnapshot,
    delete_file: &proto::DeleteFileValue,
    context: &FileContext<'_>,
) -> Result<Vec<u64>> {
    let _permit = Arc::clone(&context.delete_file_permits)
        .acquire_owned()
        .await
        .map_err(|_| {
            Error::Interrupted(
                "delete-file read limiter stopped before position discovery".to_owned(),
            )
        })?;
    let data_store = context.store.ok_or_else(|| {
        Error::Constraint(format!(
            "delete file {} on indexed table {} cannot be read to maintain its equality index: no \
             data-path store is available",
            delete_file.delete_file_id, delete_file.table_id
        ))
    })?;

    if delete_file.format != "parquet" {
        return Err(Error::Unsupported(format!(
            "delete file {} is a {} file; equality indexes read Parquet delete files only",
            delete_file.delete_file_id, delete_file.format
        )));
    }
    let path = delete_file_object_path(base, delete_file, context.prefix)?;
    let positions = data_file::delete_file_positions(
        data_file::ParquetFile::new(
            data_store.clone(),
            path,
            delete_file.file_size_bytes,
            delete_file.footer_size,
        )
        .with_metrics(Arc::clone(&context.metrics)),
    )
    .await?;

    Ok(positions)
}

/// Streams the entry removals for rows killed inside one committed data
/// file, by scoped-reading the killed positions. A delete against a file
/// this same commit registers never reaches here; those rows are left
/// unindexed at the add.
async fn stream_file_delete_index_entries(
    base: &CatalogSnapshot,
    table_id: u64,
    data_file_id: u64,
    deletes: &TargetDeletes,
    context: &FileContext<'_>,
) -> Result<IndexEntryStream<'static>> {
    let table = TableId::new(table_id);
    let indexes = Arc::clone(&context.indexing(base, table)?.all);
    if indexes.indexes.is_empty() {
        return Ok(stream::empty().boxed());
    }

    let file = live_data_file(base, table_id, data_file_id)?;
    let data_store = context.store.ok_or_else(|| {
        Error::Constraint(format!(
            "data file {data_file_id} on indexed table {table_id} cannot be read to maintain its \
             equality index: no data-path store is available"
        ))
    })?;
    let path = data_file_object_path(base, &file, context.prefix)?;
    let parquet = data_file::ParquetFile::new(
        data_store.clone(),
        path,
        file.file_size_bytes,
        file.footer_size,
    )
    .with_metrics(Arc::clone(&context.metrics));

    // The newly killed positions, the read columns, and the footer with
    // its page index depend only on the snapshot, so their reads overlap.
    let (killed, columns, ()) = futures::try_join!(
        newly_killed_rows(base, table_id, data_file_id, context, deletes),
        context.file_columns(base, &file),
        data_file::load_metadata(&parquet, true)
    )?;
    if killed.is_empty() {
        return Ok(stream::empty().boxed());
    }
    refuse_out_of_range(&killed, &file)?;

    // Positions are unique and in range, so covering the record count is
    // covering the file: read it whole rather than page-skipping past
    // nothing.
    let covers_file = usize::try_from(file.record_count)
        .is_ok_and(|count| count == killed.positions.as_slice().len());
    let rows = if covers_file {
        data_file::ScopedRows::All
    } else {
        data_file::ScopedRows::At(&killed.positions)
    };

    let entries = data_file::scoped_read_index_entry_batches(
        parquet.with_columns(columns),
        indexes.projections.clone(),
        rows,
        data_file::RowIdSource::Resolve {
            row_id_start: file.row_id_start,
        },
        None,
    )
    .await?;

    Ok(entries
        .map(move |batch| {
            batch.and_then(|batch| staged_scoped_entries(&indexes.indexes, batch, true))
        })
        .map_ok(|batch| stream::iter(batch.into_iter().map(Ok)))
        .try_flatten()
        .boxed())
}

/// One live data file of a table.
fn live_data_file(
    base: &CatalogSnapshot,
    table_id: u64,
    data_file_id: u64,
) -> Result<proto::DataFileValue> {
    base.data_files
        .get(&table_id)
        .and_then(|files| files.get(&data_file_id))
        .map(|file| (**file).clone())
        .ok_or_else(|| Error::NotFound(format!("data file {data_file_id} of table {table_id}")))
}

/// Refuses a killed position the target file does not hold; it could never
/// match a scoped entry and would silently orphan index rows.
fn refuse_out_of_range(killed: &KilledRows, file: &proto::DataFileValue) -> Result<()> {
    if let Some(&position) = killed.positions.as_slice().last()
        && position >= file.record_count
    {
        return Err(Error::Constraint(format!(
            "delete file for data file {} on table {} names position {position} outside the \
             file's record count {}",
            file.data_file_id, file.table_id, file.record_count
        )));
    }
    Ok(())
}

/// The object path of a registered data file: its stored path relative to the
/// table's data directory (`<schema path><table path>`) under `DATA_PATH`,
/// whose bucket-relative prefix leads for an `s3://` store.
pub(super) fn data_file_object_path(
    base: &CatalogSnapshot,
    file: &proto::DataFileValue,
    data_prefix: &str,
) -> Result<object_store::path::Path> {
    table_object_path(
        base,
        file.table_id,
        &file.path,
        file.path_is_relative,
        data_prefix,
    )
}

/// The object path of a registered delete file, resolved exactly as its
/// target data file's is.
pub(super) fn delete_file_object_path(
    base: &CatalogSnapshot,
    file: &proto::DeleteFileValue,
    data_prefix: &str,
) -> Result<object_store::path::Path> {
    table_object_path(
        base,
        file.table_id,
        &file.path,
        file.path_is_relative,
        data_prefix,
    )
}

pub(super) fn table_object_path(
    base: &CatalogSnapshot,
    table_id: u64,
    path: &str,
    path_is_relative: bool,
    data_prefix: &str,
) -> Result<object_store::path::Path> {
    let table_prefix = base
        .table_data_prefix(TableId::new(table_id))
        .map_err(|err| match err {
            Error::NotFound(_) => {
                Error::Corruption(format!("registered file names unknown table {table_id}"))
            }
            other => other,
        })?;
    crate::catalog::resolve_data_path(data_prefix, &table_prefix, path, path_is_relative)
}

/// Logical column positions shared by the index plans; each source schema
/// maps them to physical columns before reading.
pub(super) fn index_positions(
    live_columns: &[ColumnInfo],
    index: &IndexInfo,
    table: TableId,
) -> Result<Vec<usize>> {
    index
        .columns
        .iter()
        .map(|column| {
            live_columns
                .iter()
                .position(|c| c.id == *column)
                .ok_or_else(|| Error::NotFound(format!("indexed column {column} of table {table}")))
        })
        .collect()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn staged_inline_chunks_keep_the_staged_allocation() {
        let body = vec![1, 2, 3, 4];
        let pointer = body.as_ptr();
        let operations = vec![RowOperation::InlineInsert {
            table_id: 1,
            schema_version: 0,
            begin_snapshot: 1,
            row_id_start: 0,
            row_count: 1,
            arrow_body: body.into(),
        }];
        let inputs = MaintenanceInputs::from_rows(&operations, &Rebase::none()).unwrap();
        let mut chunks = staged_inline_chunks(&inputs);
        let bytes = chunks.get_mut(&1).unwrap().pop().unwrap().body.into_bytes();
        assert_eq!(bytes.as_ptr(), pointer);
        drop(chunks);
        drop(inputs);
        drop(operations);
        assert_eq!(bytes.as_ref(), &[1, 2, 3, 4]);
    }

    #[test]
    fn owned_inline_body_keeps_its_allocation() {
        let body = vec![1, 2, 3, 4];
        let pointer = body.as_ptr();

        let bytes = InlineBody::Owned(Bytes::from(body)).into_bytes();

        assert_eq!(bytes.as_ptr(), pointer);
    }

    /// A prefetch that names a version with no schema record does not fail;
    /// only the chunk that decodes against it does, while the recorded
    /// versions it fetched are served without another store read.
    #[tokio::test]
    async fn prefetch_leaves_missing_schema_errors_to_the_chunk_that_needs_them() {
        use object_store::memory::InMemory;
        use slatedb::IsolationLevel;

        use crate::store::{
            key::{InlineKey, Key},
            open::StoreBuilder,
            value,
        };

        let (db, _) = StoreBuilder::new("t", Arc::new(InMemory::new()))
            .open_writer()
            .await
            .unwrap();
        let schema = arrow::datatypes::Schema::new(vec![arrow::datatypes::Field::new(
            "id",
            arrow::datatypes::DataType::Int64,
            false,
        )]);
        let schema_ipc = super::super::tests::inline_schema_ipc(&schema);
        let tx = db.begin(IsolationLevel::Snapshot).unwrap();
        tx.put(
            Key::Inline(InlineKey::Schema {
                table_id: 7,
                schema_version: 1,
            })
            .encode(),
            value::encode_value(&proto::InlineSchemaValue {
                same_as_version: None,
                arrow_schema: schema_ipc.into(),
            }),
        )
        .unwrap();
        tx.commit().await.unwrap();

        let pending = HashMap::new();
        let cache = InlineSchemaCache::new(&pending);
        let tx = CommitSession::folder(db.begin(IsolationLevel::Snapshot).unwrap());
        cache.prefetch(&tx, [(7, 1), (7, 2)]).await;

        let decoded = cache.get(&tx, 7, 1).await.unwrap();
        assert_eq!(decoded.fields().len(), 1);
        assert!(matches!(
            cache.get(&tx, 7, 2).await,
            Err(Error::Corruption(_))
        ));

        tx.rollback();
        db.close().await.unwrap();
    }
}
