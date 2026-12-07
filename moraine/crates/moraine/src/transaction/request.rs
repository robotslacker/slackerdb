//! Replayable commit requests: an owned description of one client
//! transaction, replayed through the verb path against the batch premise
//! and refused when a commit after the caller's baseline conflicts with it.

use std::{
    collections::HashMap,
    sync::{Arc, Mutex},
};

use crate::{
    Error, Result,
    catalog::{
        ColumnAlteration, ColumnDef, ColumnId, ColumnStats, DataFile, DataFileId, DeleteFile,
        DeleteFileId, FlushedDataFile, IndexId, InlineChunk, MacroId, MacroImplementationDef,
        MappingId, MergedSource, NameMappingDef, OptionScope, PartitionColumnDef, PathIdentity,
        ReplacedDeleteFile, RewrittenFile, SchemaId, SnapshotId, SortKeyDef, Store, TableId,
        TagTarget, ViewId, projection::ProjectionCache,
    },
    transaction::{
        commit::{self, Batch, StageOnto, Staging},
        demand::Transaction,
        operations::ChangeSet,
    },
};

mod file_inputs;

/// A caller-chosen id for an object the request creates, so later
/// operations can reference it before the commit allocates its real id.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, PartialOrd, Ord)]
pub struct Placeholder(u64);

impl Placeholder {
    /// Wraps a raw placeholder id.
    #[must_use]
    pub const fn new(id: u64) -> Self {
        Self(id)
    }

    /// The raw placeholder id.
    #[must_use]
    pub const fn get(self) -> u64 {
        self.0
    }
}

/// An object a request operation refers to: one the catalog already holds,
/// or one an earlier operation of the same request creates.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum ObjectRef<Id> {
    /// An object committed before the request.
    Existing(Id),
    /// An object created earlier in the request.
    Created(Placeholder),
}

/// A column a request operation refers to.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum ColumnRef {
    /// A column committed before the request.
    Existing(ColumnId),
    /// A column an earlier `AddColumn` operation created.
    Added(Placeholder),
    /// The `index`th column, in definition order, of a table an earlier
    /// `CreateTable` operation created.
    Defined {
        /// The created table.
        table: Placeholder,
        /// Position among the table's columns as `columns_of` lists them.
        index: u64,
    },
}

/// A tag's target: a committed object, or one the request creates.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum TagRef {
    /// A committed schema, table, or view.
    Existing(TagTarget),
    /// The schema a [`RequestOperation::CreateSchema`] creates.
    CreatedSchema(Placeholder),
    /// The table a [`RequestOperation::CreateTable`] creates.
    CreatedTable(Placeholder),
    /// The view a [`RequestOperation::CreateView`] creates.
    CreatedView(Placeholder),
}

/// The scope an option operation names: committed, or a schema or table the
/// request itself creates.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum OptionRef {
    /// The catalog, or a committed schema or table.
    Existing(OptionScope),
    /// The schema a [`RequestOperation::CreateSchema`] creates.
    CreatedSchema(Placeholder),
    /// The table a [`RequestOperation::CreateTable`] creates.
    CreatedTable(Placeholder),
}

/// One operation of a [`CommitRequest`], mirroring a [`Transaction`] verb.
/// Variants carry the verb's arguments, with placeholders where the verb
/// takes an id the request itself creates.
#[derive(Debug, Clone, PartialEq)]
#[allow(missing_docs)]
pub enum RequestOperation {
    /// `identity`, when given, is the UUID and path the client assigned.
    /// `parent`, when given, nests the schema beneath another.
    CreateSchema {
        placeholder: Placeholder,
        name: String,
        identity: Option<PathIdentity>,
        parent: Option<ObjectRef<SchemaId>>,
    },
    DropSchema {
        schema: SchemaId,
    },
    /// `identity`, when given, is the UUID and path the client assigned.
    CreateTable {
        placeholder: Placeholder,
        schema: ObjectRef<SchemaId>,
        name: String,
        columns: Vec<ColumnDef>,
        identity: Option<PathIdentity>,
    },
    RenameTable {
        table: TableId,
        new_name: String,
    },
    SetTableSchema {
        table: TableId,
        schema: ObjectRef<SchemaId>,
    },
    DropTable {
        table: TableId,
    },
    AddColumn {
        placeholder: Placeholder,
        table: ObjectRef<TableId>,
        def: ColumnDef,
    },
    RenameColumn {
        table: ObjectRef<TableId>,
        column: ColumnRef,
        new_name: String,
    },
    AlterColumn {
        table: ObjectRef<TableId>,
        column: ColumnRef,
        alteration: ColumnAlteration,
    },
    DropColumn {
        table: ObjectRef<TableId>,
        column: ColumnRef,
    },
    /// `columns` pairs each partition column with its transform.
    SetPartitioning {
        table: ObjectRef<TableId>,
        columns: Vec<(ColumnRef, String)>,
    },
    ClearPartitioning {
        table: ObjectRef<TableId>,
    },
    SetSorting {
        table: ObjectRef<TableId>,
        keys: Vec<SortKeyDef>,
    },
    ClearSorting {
        table: ObjectRef<TableId>,
    },
    CreateView {
        placeholder: Placeholder,
        schema: ObjectRef<SchemaId>,
        name: String,
        dialect: String,
        sql: String,
        /// The UUID an external client assigned; `None` mints one.
        uuid: Option<String>,
        /// The column aliases an external client recorded, verbatim.
        column_aliases: Option<String>,
    },
    AlterView {
        view: ViewId,
        dialect: String,
        sql: String,
    },
    DropView {
        view: ViewId,
    },
    CreateMacro {
        placeholder: Placeholder,
        schema: ObjectRef<SchemaId>,
        name: String,
        implementations: Vec<MacroImplementationDef>,
    },
    DropMacro {
        macro_id: MacroId,
    },
    /// `column_refs` maps a provisional column id in the file's statistics
    /// to the column it stands for, so statistics of a table the request
    /// creates resolve to the ids the commit allocates.
    RegisterDataFile {
        placeholder: Placeholder,
        table: ObjectRef<TableId>,
        file: DataFile,
        /// The name mapping the file's columns are read through, if any.
        mapping: Option<ObjectRef<MappingId>>,
        column_refs: Vec<(ColumnId, ColumnRef)>,
    },
    /// [`Transaction::drop_data_file`].
    DropDataFile {
        table: TableId,
        file: DataFileId,
    },
    /// `data_file` overrides `file.data_file_id`, so a delete file can
    /// target a data file the same request registers.
    /// `replacing`, when given, names the data file's live delete file the
    /// new one supersedes.
    RegisterDeleteFile {
        placeholder: Placeholder,
        table: ObjectRef<TableId>,
        data_file: ObjectRef<DataFileId>,
        file: DeleteFile,
        replacing: Option<ReplacedDeleteFile>,
    },
    ExpireDeleteFile {
        table: TableId,
        file: DeleteFileId,
    },
    /// `baseline` is the row the client read at its baseline snapshot; when
    /// the premise differs, the client's change is applied to the premise as a
    /// difference. Absent, the counts are stored verbatim.
    UpdateTableStats {
        table: ObjectRef<TableId>,
        counts: TableCounts,
        baseline: Option<TableCounts>,
    },
    /// `baseline` is the row the client read at its baseline snapshot; when
    /// the premise differs, the client's bounds are widened over the premise's
    /// by the column's type. Absent, the statistics are stored verbatim.
    UpdateColumnStats {
        table: ObjectRef<TableId>,
        column: ColumnRef,
        stats: ColumnStats,
        baseline: Option<ColumnStats>,
    },
    SetTag {
        target: TagRef,
        key: String,
        value: String,
    },
    RemoveTag {
        target: TagRef,
        key: String,
    },
    /// [`Transaction::set_column_tag`].
    SetColumnTag {
        table: ObjectRef<TableId>,
        column: ColumnRef,
        key: String,
        value: String,
    },
    /// [`Transaction::remove_column_tag`].
    RemoveColumnTag {
        table: ObjectRef<TableId>,
        column: ColumnRef,
        key: String,
    },
    /// [`Transaction::rename_view`].
    RenameView {
        view: ViewId,
        new_name: String,
    },
    /// [`Transaction::add_field`].
    AddField {
        placeholder: Placeholder,
        table: ObjectRef<TableId>,
        parent: ColumnRef,
        def: ColumnDef,
    },
    /// [`Transaction::register_delete_file_dated`].
    RegisterDeleteFileDated {
        placeholder: Placeholder,
        table: ObjectRef<TableId>,
        data_file: ObjectRef<DataFileId>,
        file: DeleteFile,
        begin_snapshot: SnapshotId,
        partial_max: Option<SnapshotId>,
        replacing: Option<ReplacedDeleteFile>,
    },
    /// [`Transaction::flush_inline_file_deletes_at`].
    FlushInlineFileDeletes {
        table: TableId,
        flush_snapshot: SnapshotId,
    },
    /// [`Transaction::set_view_column_tag`].
    SetViewColumnTag {
        view: ObjectRef<ViewId>,
        column_name: String,
        key: String,
        value: String,
    },
    /// [`Transaction::remove_view_column_tag`].
    RemoveViewColumnTag {
        view: ObjectRef<ViewId>,
        column_name: String,
        key: String,
    },
    /// [`Transaction::note_delete_attempt`].
    NoteDeleteAttempt {
        table: ObjectRef<TableId>,
    },
    /// [`Transaction::create_name_mapping`].
    /// `targets` names each entry's target field in order, one per entry,
    /// and may name a column of a table the request creates; each entry's
    /// own `target_field_id` is ignored.
    CreateNameMapping {
        placeholder: Placeholder,
        table: ObjectRef<TableId>,
        entries: Vec<NameMappingDef>,
        targets: Vec<ColumnRef>,
    },
    /// [`Transaction::register_inline_table`].
    RegisterInlineTable {
        table: ObjectRef<TableId>,
        schema_version: u64,
        arrow_schema: Vec<u8>,
    },
    SetOption {
        scope: OptionRef,
        key: String,
        value: String,
    },
    UnsetOption {
        scope: OptionRef,
        key: String,
    },
    /// `row_id_start` keeps the rows' ids as [`Transaction::inline_insert_at`]
    /// does; absent, ids are allocated.
    InlineInsert {
        table: ObjectRef<TableId>,
        chunk: InlineChunk,
        row_id_start: Option<u64>,
    },
    InlineFileDelete {
        table: ObjectRef<TableId>,
        data_file: ObjectRef<DataFileId>,
        row_ids: Vec<u64>,
    },
    InlineDelete {
        table: ObjectRef<TableId>,
        row_id: u64,
    },
    /// `flush_snapshot` is the snapshot the flushed rows were read at; chunks
    /// inlined above it are left in place.
    /// `placeholders` names the flushed files in order, one per file or
    /// none, so a delete file in the same request can target one.
    FlushInlinedData {
        table: TableId,
        schema_version: u64,
        flush_snapshot: SnapshotId,
        flushed: Vec<FlushedDataFile>,
        placeholders: Vec<Placeholder>,
    },
    SetCommitInfo {
        author: Option<String>,
        commit_message: Option<String>,
        commit_extra_info: Option<String>,
    },
    /// [`Transaction::merge_data_files`].
    MergeDataFiles {
        table: TableId,
        sources: Vec<MergedSource>,
        outputs: Vec<FlushedDataFile>,
    },
    /// [`Transaction::rewrite_data_files`].
    RewriteDataFiles {
        table: TableId,
        sources: Vec<DataFileId>,
        outputs: Vec<RewrittenFile>,
    },
}

/// A table's row and byte counts as a statistics row carries them.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct TableCounts {
    /// Live rows.
    pub record_count: u64,
    /// Total data file bytes.
    pub file_size_bytes: u64,
}

/// One client transaction as an owned, replayable description. The
/// `baseline` is the snapshot the client validated its changes against;
/// a commit above it that conflicts with the request refuses the request.
#[derive(Debug, Clone, PartialEq)]
pub struct CommitRequest {
    /// The snapshot the client read and checked conflicts against.
    pub baseline: SnapshotId,
    /// The operations, in the order the client performed them.
    pub operations: Vec<RequestOperation>,
}

/// The id a placeholder resolved to.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum CreatedId {
    /// A created schema.
    Schema(SchemaId),
    /// A created table and its columns in definition order.
    Table {
        /// The table.
        id: TableId,
        /// Its columns as `columns_of` lists them.
        columns: Vec<ColumnId>,
    },
    /// An added column.
    Column(ColumnId),
    /// A created view.
    View(ViewId),
    /// A created macro.
    Macro(MacroId),
    /// A name mapping of a table.
    Mapping(MappingId),
    /// A registered data file.
    DataFile(DataFileId),
    /// A registered delete file.
    DeleteFile(DeleteFileId),
}

/// What a committed request produced.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct CommitReceipt {
    /// The minted snapshot; `None` for an options-only request.
    pub snapshot: Option<SnapshotId>,
    /// Every placeholder and the id it resolved to.
    pub created: Vec<(Placeholder, CreatedId)>,
    /// Deferred-maintenance indexes the commit left awaiting repair, which
    /// [`Catalog::repair_deferred_indexes`](crate::Catalog::repair_deferred_indexes)
    /// catches up.
    pub deferred_indexes: Vec<IndexId>,
}

/// Placeholder resolutions accumulated while replaying one attempt.
#[derive(Default)]
struct Resolved {
    created: Vec<(Placeholder, CreatedId)>,
    by_placeholder: HashMap<Placeholder, usize>,
}

impl Resolved {
    fn record(&mut self, placeholder: Placeholder, id: CreatedId) -> Result<()> {
        if self.by_placeholder.contains_key(&placeholder) {
            return Err(Error::Constraint(format!(
                "commit request reuses placeholder {}",
                placeholder.get()
            )));
        }
        self.by_placeholder.insert(placeholder, self.created.len());
        self.created.push((placeholder, id));
        Ok(())
    }

    fn lookup(&self, placeholder: Placeholder) -> Result<&CreatedId> {
        self.by_placeholder
            .get(&placeholder)
            .map(|index| &self.created[*index].1)
            .ok_or_else(|| {
                Error::Constraint(format!(
                    "commit request references placeholder {} before creating it",
                    placeholder.get()
                ))
            })
    }

    fn mismatch(placeholder: Placeholder, expected: &str) -> Error {
        Error::Constraint(format!(
            "commit request placeholder {} is not a {expected}",
            placeholder.get()
        ))
    }

    fn schema(&self, schema: ObjectRef<SchemaId>) -> Result<SchemaId> {
        match schema {
            ObjectRef::Existing(id) => Ok(id),
            ObjectRef::Created(placeholder) => match self.lookup(placeholder)? {
                CreatedId::Schema(id) => Ok(*id),
                _ => Err(Self::mismatch(placeholder, "schema")),
            },
        }
    }

    fn table(&self, table: ObjectRef<TableId>) -> Result<TableId> {
        match table {
            ObjectRef::Existing(id) => Ok(id),
            ObjectRef::Created(placeholder) => match self.lookup(placeholder)? {
                CreatedId::Table { id, .. } => Ok(*id),
                _ => Err(Self::mismatch(placeholder, "table")),
            },
        }
    }

    fn view(&self, view: ObjectRef<ViewId>) -> Result<ViewId> {
        match view {
            ObjectRef::Existing(id) => Ok(id),
            ObjectRef::Created(placeholder) => match self.lookup(placeholder)? {
                CreatedId::View(id) => Ok(*id),
                _ => Err(Self::mismatch(placeholder, "view")),
            },
        }
    }

    fn mapping(&self, mapping: ObjectRef<MappingId>) -> Result<MappingId> {
        match mapping {
            ObjectRef::Existing(id) => Ok(id),
            ObjectRef::Created(placeholder) => match self.lookup(placeholder)? {
                CreatedId::Mapping(id) => Ok(*id),
                _ => Err(Self::mismatch(placeholder, "name mapping")),
            },
        }
    }

    fn option_scope(&self, scope: OptionRef) -> Result<OptionScope> {
        Ok(match scope {
            OptionRef::Existing(scope) => scope,
            OptionRef::CreatedSchema(placeholder) => match self.lookup(placeholder)? {
                CreatedId::Schema(id) => OptionScope::Schema(*id),
                _ => return Err(Self::mismatch(placeholder, "schema")),
            },
            OptionRef::CreatedTable(placeholder) => match self.lookup(placeholder)? {
                CreatedId::Table { id, .. } => OptionScope::Table(*id),
                _ => return Err(Self::mismatch(placeholder, "table")),
            },
        })
    }

    fn tag_target(&self, target: TagRef) -> Result<TagTarget> {
        Ok(match target {
            TagRef::Existing(target) => target,
            TagRef::CreatedSchema(placeholder) => match self.lookup(placeholder)? {
                CreatedId::Schema(id) => TagTarget::Schema(*id),
                _ => return Err(Self::mismatch(placeholder, "schema")),
            },
            TagRef::CreatedTable(placeholder) => match self.lookup(placeholder)? {
                CreatedId::Table { id, .. } => TagTarget::Table(*id),
                _ => return Err(Self::mismatch(placeholder, "table")),
            },
            TagRef::CreatedView(placeholder) => match self.lookup(placeholder)? {
                CreatedId::View(id) => TagTarget::View(*id),
                _ => return Err(Self::mismatch(placeholder, "view")),
            },
        })
    }

    fn data_file(&self, file: ObjectRef<DataFileId>) -> Result<DataFileId> {
        match file {
            ObjectRef::Existing(id) => Ok(id),
            ObjectRef::Created(placeholder) => match self.lookup(placeholder)? {
                CreatedId::DataFile(id) => Ok(*id),
                _ => Err(Self::mismatch(placeholder, "data file")),
            },
        }
    }

    fn column(&self, column: ColumnRef) -> Result<ColumnId> {
        match column {
            ColumnRef::Existing(id) => Ok(id),
            ColumnRef::Added(placeholder) => match self.lookup(placeholder)? {
                CreatedId::Column(id) => Ok(*id),
                _ => Err(Self::mismatch(placeholder, "column")),
            },
            ColumnRef::Defined { table, index } => match self.lookup(table)? {
                CreatedId::Table { columns, .. } => usize::try_from(index)
                    .ok()
                    .and_then(|index| columns.get(index))
                    .copied()
                    .ok_or_else(|| {
                        Error::Constraint(format!(
                            "commit request names column {index} of placeholder table {}, which \
                             defines {} columns",
                            table.get(),
                            columns.len()
                        ))
                    }),
                _ => Err(Self::mismatch(table, "table")),
            },
        }
    }
}

/// Replays `request` onto `tx` in order, resolving placeholders as it goes.
async fn replay(
    request: &CommitRequest,
    tx: &mut Transaction,
    resolved: &mut Resolved,
) -> Result<()> {
    for operation in &request.operations {
        if !replay_definition(operation, tx, resolved).await?
            && !replay_table_shape(operation, tx, resolved).await?
            && !replay_inline(operation, tx, resolved).await?
            && !replay_annotations(operation, tx, resolved).await?
        {
            replay_data(operation, tx, resolved).await?;
        }
    }
    Ok(())
}

/// Replays a schema, table, view, or macro operation; false when
/// `operation` is none of those.
async fn replay_definition(
    operation: &RequestOperation,
    tx: &mut Transaction,
    resolved: &mut Resolved,
) -> Result<bool> {
    use RequestOperation as Op;
    match operation {
        Op::CreateSchema {
            placeholder,
            name,
            identity,
            parent,
        } => {
            let id = match (identity, parent) {
                (identity, Some(parent)) => {
                    tx.create_nested_schema(name, identity.as_ref(), resolved.schema(*parent)?)
                        .await?
                }
                (Some(identity), None) => tx.create_schema_identified(name, identity).await?,
                (None, None) => tx.create_schema(name).await?,
            };
            resolved.record(*placeholder, CreatedId::Schema(id))?;
        }
        Op::DropSchema { schema } => tx.drop_schema(*schema).await?,
        Op::CreateTable {
            placeholder,
            schema,
            name,
            columns,
            identity,
        } => {
            let schema = resolved.schema(*schema)?;
            let id = match identity {
                Some(identity) => {
                    tx.create_table_identified(schema, name, columns, identity)
                        .await?
                }
                None => tx.create_table(schema, name, columns).await?,
            };
            let columns = tx
                .columns_of(id)
                .await?
                .into_iter()
                .map(|column| column.id)
                .collect();
            resolved.record(*placeholder, CreatedId::Table { id, columns })?;
        }
        Op::RenameTable { table, new_name } => tx.rename_table(*table, new_name).await?,
        Op::SetTableSchema { table, schema } => {
            tx.set_table_schema(*table, resolved.schema(*schema)?)
                .await?;
        }
        Op::DropTable { table } => tx.drop_table(*table).await?,
        Op::CreateView {
            placeholder,
            schema,
            name,
            dialect,
            sql,
            uuid,
            column_aliases,
        } => {
            let schema = resolved.schema(*schema)?;
            let id = match uuid {
                Some(uuid) => {
                    tx.create_view_identified(
                        schema,
                        name,
                        dialect,
                        sql,
                        column_aliases.as_deref(),
                        uuid,
                    )
                    .await?
                }
                None => tx.create_view(schema, name, dialect, sql).await?,
            };
            resolved.record(*placeholder, CreatedId::View(id))?;
        }
        Op::AlterView { view, dialect, sql } => tx.alter_view(*view, dialect, sql).await?,
        Op::RenameView { view, new_name } => tx.rename_view(*view, new_name).await?,
        Op::DropView { view } => tx.drop_view(*view).await?,
        Op::CreateMacro {
            placeholder,
            schema,
            name,
            implementations,
        } => {
            let id = tx
                .create_macro(resolved.schema(*schema)?, name, implementations)
                .await?;
            resolved.record(*placeholder, CreatedId::Macro(id))?;
        }
        Op::DropMacro { macro_id } => tx.drop_macro(*macro_id).await?,
        _ => return Ok(false),
    }
    Ok(true)
}

/// Replays a column, partitioning, or sorting operation; false when
/// `operation` is none of those.
async fn replay_table_shape(
    operation: &RequestOperation,
    tx: &mut Transaction,
    resolved: &mut Resolved,
) -> Result<bool> {
    use RequestOperation as Op;
    match operation {
        Op::AddColumn {
            placeholder,
            table,
            def,
        } => {
            let id = tx.add_column(resolved.table(*table)?, def).await?;
            resolved.record(*placeholder, CreatedId::Column(id))?;
        }
        Op::AddField {
            placeholder,
            table,
            parent,
            def,
        } => {
            let id = tx
                .add_field(resolved.table(*table)?, resolved.column(*parent)?, def)
                .await?;
            resolved.record(*placeholder, CreatedId::Column(id))?;
        }
        Op::RenameColumn {
            table,
            column,
            new_name,
        } => {
            tx.rename_column(resolved.table(*table)?, resolved.column(*column)?, new_name)
                .await?;
        }
        Op::AlterColumn {
            table,
            column,
            alteration,
        } => {
            tx.alter_column(
                resolved.table(*table)?,
                resolved.column(*column)?,
                alteration.clone(),
            )
            .await?;
        }
        Op::DropColumn { table, column } => {
            tx.drop_column(resolved.table(*table)?, resolved.column(*column)?)
                .await?;
        }
        Op::SetPartitioning { table, columns } => {
            let columns = columns
                .iter()
                .map(|(column, transform)| {
                    Ok(PartitionColumnDef {
                        column: resolved.column(*column)?,
                        transform: transform.clone(),
                    })
                })
                .collect::<Result<Vec<_>>>()?;
            tx.set_partitioning(resolved.table(*table)?, &columns)
                .await?;
        }
        Op::ClearPartitioning { table } => {
            tx.clear_partitioning(resolved.table(*table)?).await?;
        }
        Op::SetSorting { table, keys } => {
            tx.set_sorting(resolved.table(*table)?, keys).await?;
        }
        Op::ClearSorting { table } => tx.clear_sorting(resolved.table(*table)?).await?,
        _ => return Ok(false),
    }
    Ok(true)
}

/// Replays an inlined-data or commit-record operation; false when
/// `operation` is none of those.
async fn replay_inline(
    operation: &RequestOperation,
    tx: &mut Transaction,
    resolved: &mut Resolved,
) -> Result<bool> {
    use RequestOperation as Op;
    match operation {
        Op::InlineInsert {
            table,
            chunk,
            row_id_start,
        } => {
            let table = resolved.table(*table)?;
            match row_id_start {
                Some(start) => tx.inline_insert_at(table, chunk, *start).await?,
                None => tx.inline_insert(table, chunk).await?,
            };
        }
        Op::InlineFileDelete {
            table,
            data_file,
            row_ids,
        } => {
            tx.inline_file_delete(
                resolved.table(*table)?,
                resolved.data_file(*data_file)?,
                row_ids,
            )
            .await?;
        }
        Op::SetCommitInfo {
            author,
            commit_message,
            commit_extra_info,
        } => tx.set_commit_info(
            author.as_deref(),
            commit_message.as_deref(),
            commit_extra_info.as_deref(),
        ),
        Op::InlineDelete { table, row_id } => {
            tx.inline_delete(resolved.table(*table)?, *row_id).await?;
        }
        Op::FlushInlinedData {
            table,
            schema_version,
            flush_snapshot,
            flushed,
            placeholders,
        } => {
            if !placeholders.is_empty() && placeholders.len() != flushed.len() {
                return Err(Error::Constraint(format!(
                    "flush of table {table} names {} placeholders for {} files",
                    placeholders.len(),
                    flushed.len()
                )));
            }
            let ids = tx
                .flush_inlined_data_at(*table, *schema_version, *flush_snapshot, flushed)
                .await?;
            for (placeholder, id) in placeholders.iter().zip(ids) {
                resolved.record(*placeholder, CreatedId::DataFile(id))?;
            }
        }
        Op::MergeDataFiles {
            table,
            sources,
            outputs,
        } => {
            tx.merge_data_files(*table, sources, outputs).await?;
        }
        Op::RewriteDataFiles {
            table,
            sources,
            outputs,
        } => {
            tx.rewrite_data_files(*table, sources, outputs).await?;
        }
        Op::RegisterInlineTable {
            table,
            schema_version,
            arrow_schema,
        } => {
            tx.register_inline_table(resolved.table(*table)?, *schema_version, arrow_schema)
                .await?;
        }
        _ => return Ok(false),
    }
    Ok(true)
}

/// Replays a file, statistics, tag, or option operation.
async fn replay_data(
    operation: &RequestOperation,
    tx: &mut Transaction,
    resolved: &mut Resolved,
) -> Result<()> {
    use RequestOperation as Op;
    match operation {
        Op::RegisterDataFile {
            placeholder,
            table,
            file,
            mapping,
            column_refs,
        } => {
            let mut file = file.clone();
            for stats in &mut file.column_stats {
                if let Some((_, column)) = column_refs.iter().find(|(id, _)| *id == stats.column_id)
                {
                    stats.column_id = resolved.column(*column)?;
                }
            }
            let mapping = match mapping {
                Some(mapping) => Some(resolved.mapping(*mapping)?),
                None => None,
            };
            let id = tx
                .register_data_file_mapped(resolved.table(*table)?, file, mapping)
                .await?;
            resolved.record(*placeholder, CreatedId::DataFile(id))?;
        }
        Op::DropDataFile { table, file } => tx.drop_data_file(*table, *file).await?,
        Op::RegisterDeleteFile {
            placeholder,
            table,
            data_file,
            file,
            replacing,
        } => {
            let mut file = file.clone();
            file.data_file_id = resolved.data_file(*data_file)?;
            let table = resolved.table(*table)?;
            let id = match replacing {
                Some(replaced) => {
                    tx.register_delete_file_replacing(table, file, replaced)
                        .await?
                }
                None => tx.register_delete_file(table, file).await?,
            };
            resolved.record(*placeholder, CreatedId::DeleteFile(id))?;
        }
        Op::ExpireDeleteFile { table, file } => tx.expire_delete_file(*table, *file).await?,
        Op::UpdateTableStats {
            table,
            counts,
            baseline,
        } => {
            let table = resolved.table(*table)?;
            let counts = rebased_counts(tx, table, *counts, *baseline).await?;
            tx.update_table_stats(table, counts.record_count, counts.file_size_bytes)
                .await?;
        }
        Op::UpdateColumnStats {
            table,
            column,
            stats,
            baseline,
        } => {
            let table = resolved.table(*table)?;
            let column = resolved.column(*column)?;
            let stats = rebased_column_stats(tx, table, column, stats, baseline.as_ref()).await?;
            tx.update_column_stats(table, column, stats).await?;
        }
        _ => {
            return Err(Error::Constraint(
                "commit request operation is not a data operation".into(),
            ));
        }
    }
    Ok(())
}

/// The mapping's entries with their targets resolved.
fn mapping_entries(
    entries: &[NameMappingDef],
    targets: &[ColumnRef],
    resolved: &Resolved,
) -> Result<Vec<NameMappingDef>> {
    if targets.len() != entries.len() {
        return Err(Error::Constraint(format!(
            "name mapping names {} targets for {} entries",
            targets.len(),
            entries.len()
        )));
    }
    entries
        .iter()
        .zip(targets)
        .map(|(entry, target)| {
            Ok(NameMappingDef {
                target_field_id: resolved.column(*target)?.get(),
                ..entry.clone()
            })
        })
        .collect()
}

/// Tags, options, name mappings, and delete attempts.
async fn replay_annotations(
    operation: &RequestOperation,
    tx: &mut Transaction,
    resolved: &mut Resolved,
) -> Result<bool> {
    use RequestOperation as Op;
    match operation {
        Op::SetTag { target, key, value } => {
            tx.set_tag(resolved.tag_target(*target)?, key, value)
                .await?;
        }
        Op::RemoveTag { target, key } => {
            tx.remove_tag(resolved.tag_target(*target)?, key).await?;
        }
        Op::NoteDeleteAttempt { table } => tx.note_delete_attempt(resolved.table(*table)?).await?,
        Op::RegisterDeleteFileDated {
            placeholder,
            table,
            data_file,
            file,
            begin_snapshot,
            partial_max,
            replacing,
        } => {
            let mut file = file.clone();
            file.data_file_id = resolved.data_file(*data_file)?;
            let id = tx
                .register_delete_file_dated(
                    resolved.table(*table)?,
                    file,
                    *begin_snapshot,
                    *partial_max,
                    replacing.as_ref(),
                )
                .await?;
            resolved.record(*placeholder, CreatedId::DeleteFile(id))?;
        }
        Op::FlushInlineFileDeletes {
            table,
            flush_snapshot,
        } => {
            tx.flush_inline_file_deletes_at(*table, *flush_snapshot)
                .await?;
        }
        Op::SetViewColumnTag {
            view,
            column_name,
            key,
            value,
        } => {
            tx.set_view_column_tag(resolved.view(*view)?, column_name, key, value)
                .await?;
        }
        Op::RemoveViewColumnTag {
            view,
            column_name,
            key,
        } => {
            tx.remove_view_column_tag(resolved.view(*view)?, column_name, key)
                .await?;
        }
        Op::CreateNameMapping {
            placeholder,
            table,
            entries,
            targets,
        } => {
            let entries = mapping_entries(entries, targets, resolved)?;
            let id = tx
                .create_name_mapping(resolved.table(*table)?, &entries)
                .await?;
            resolved.record(*placeholder, CreatedId::Mapping(id))?;
        }
        Op::SetColumnTag {
            table,
            column,
            key,
            value,
        } => {
            tx.set_column_tag(
                resolved.table(*table)?,
                resolved.column(*column)?,
                key,
                value,
            )
            .await?;
        }
        Op::RemoveColumnTag { table, column, key } => {
            tx.remove_column_tag(resolved.table(*table)?, resolved.column(*column)?, key)
                .await?;
        }
        Op::SetOption { scope, key, value } => {
            tx.set_option(resolved.option_scope(*scope)?, key, value)
                .await?;
        }
        Op::UnsetOption { scope, key } => {
            tx.unset_option(resolved.option_scope(*scope)?, key).await?;
        }
        _ => return Ok(false),
    }
    Ok(true)
}

/// The client's counts carried onto the premise: verbatim when the premise
/// still shows the baseline row, else the premise plus the client's change.
async fn rebased_counts(
    tx: &mut Transaction,
    table: TableId,
    counts: TableCounts,
    baseline: Option<TableCounts>,
) -> Result<TableCounts> {
    let Some(baseline) = baseline else {
        return Ok(counts);
    };
    // Loads the row into the base view; the base, not the working state,
    // is the premise before this request's own operations.
    tx.table_stats(table).await?;
    let Some(premise) = tx.base.table_stats(table) else {
        return Ok(counts);
    };
    let premise = TableCounts {
        record_count: premise.record_count,
        file_size_bytes: premise.file_size_bytes,
    };
    if premise == baseline {
        return Ok(counts);
    }
    let carry = |premise: u64, authored: u64, baseline: u64| {
        let moved = i128::from(premise) + i128::from(authored) - i128::from(baseline);
        u64::try_from(moved.max(0)).unwrap_or(u64::MAX)
    };
    Ok(TableCounts {
        record_count: carry(
            premise.record_count,
            counts.record_count,
            baseline.record_count,
        ),
        file_size_bytes: carry(
            premise.file_size_bytes,
            counts.file_size_bytes,
            baseline.file_size_bytes,
        ),
    })
}

/// The client's column statistics carried onto the premise: verbatim when
/// the premise still shows the baseline row, else widened over the premise's
/// by the column's type, as a staged rebase widens them.
async fn rebased_column_stats(
    tx: &mut Transaction,
    table: TableId,
    column: ColumnId,
    stats: &ColumnStats,
    baseline: Option<&ColumnStats>,
) -> Result<ColumnStats> {
    use crate::transaction::staged::rebase::{Bound, merge_bound, merge_exact, merge_flag};
    // Loads the row into the base view, which is the premise before this
    // request's own operations.
    tx.column_stats(table, column).await?;
    let Some(premise) = tx.base.column_stats(table, column) else {
        return Ok(stats.clone());
    };
    // A request that read no row was computed from nothing; a premise that
    // exists now came from a concurrent commit and merges like any other.
    let absent = ColumnStats::default();
    let baseline = baseline.unwrap_or(&absent);
    if premise == *baseline {
        return Ok(stats.clone());
    }
    let column_type = tx
        .columns_of(table)
        .await?
        .into_iter()
        .find(|info| info.id == column)
        .map(|info| info.column_type)
        .unwrap_or_default();
    Ok(ColumnStats {
        contains_null: merge_flag(premise.contains_null, stats.contains_null),
        contains_nan: merge_flag(premise.contains_nan, stats.contains_nan),
        min_value: merge_bound(
            &column_type,
            premise.min_value.as_deref(),
            stats.min_value.as_deref(),
            Bound::Lower,
        ),
        max_value: merge_bound(
            &column_type,
            premise.max_value.as_deref(),
            stats.max_value.as_deref(),
            Bound::Upper,
        ),
        extra_stats: (premise.extra_stats == stats.extra_stats)
            .then(|| stats.extra_stats.clone())
            .flatten(),
        min_is_exact: merge_exact(premise.min_is_exact, stats.min_is_exact),
        max_is_exact: merge_exact(premise.max_is_exact, stats.max_is_exact),
    })
}

/// A [`CommitRequest`] as a commit-cycle member: replays the request onto
/// each attempt's premise and declines when a commit between the baseline
/// and that premise conflicts with what the replay changed.
pub(crate) struct RequestMember<'a> {
    request: &'a CommitRequest,
    receipt: Mutex<Option<CommitReceipt>>,
    context: commit::RequestContext,
}

impl<'a> RequestMember<'a> {
    pub(crate) fn new(
        request: &'a CommitRequest,
        counters: Arc<crate::store::cache::CacheCounters>,
        reads: Arc<crate::data_file::DataStoreCounters>,
    ) -> Self {
        Self {
            request,
            receipt: Mutex::new(None),
            context: commit::RequestContext {
                counters,
                derive: commit::DeriveContext {
                    reads,
                    ..Default::default()
                },
            },
        }
    }

    /// Supplies Parquet access for index maintenance.
    pub(crate) fn with_data_store(
        mut self,
        data_store: crate::data_file::DataStore,
        data_prefix: &str,
    ) -> Self {
        self.context.derive.store = Some(data_store);
        data_prefix.clone_into(&mut self.context.derive.prefix);
        self
    }

    /// The receipt of the attempt that landed.
    pub(crate) fn into_receipt(self) -> Result<CommitReceipt> {
        self.receipt
            .into_inner()
            .map_err(|_| Error::Constraint("commit request receipt lock poisoned".into()))?
            .ok_or_else(|| Error::Corruption("commit request landed without a receipt".into()))
    }
}

impl StageOnto for RequestMember<'_> {
    async fn stage_onto(
        &self,
        batch: &mut Batch,
        _db: &Store,
        projections: &std::sync::RwLock<ProjectionCache>,
    ) -> Result<Staging> {
        let head_before = batch.head_before();
        let baseline = self.request.baseline.get();
        if baseline > head_before {
            return Err(Error::Constraint(format!(
                "commit request baseline {baseline} is ahead of the catalog head {head_before}"
            )));
        }

        let (mut transaction, observed) = batch.begin_demand().await?;
        let inputs = match file_inputs::FileInputs::validate(self.request, &mut transaction).await {
            Ok(inputs) => inputs,
            Err(error) => return Ok(Staging::Declined(error)),
        };
        let mut resolved = Resolved::default();
        let result = replay(self.request, &mut transaction, &mut resolved).await;
        if result.is_ok() && baseline < head_before {
            let ours = ChangeSet::from_operations(transaction.inner.operations());
            if !ours.is_empty()
                && let Some(winner) = commit::conflicting_change_between(
                    batch.db_tx.handle(),
                    baseline,
                    head_before,
                    |theirs| inputs.conflicts(&ours, theirs),
                )
                .await?
            {
                return Ok(Staging::Declined(Error::CommitConflict(format!(
                    "commit conflict: snapshot {winner} changed state this request read or wrote"
                ))));
            }
        }

        let staging = batch
            .finish_demand(
                transaction,
                observed,
                result,
                projections,
                Some(&self.context),
            )
            .await?;
        if let Staging::Staged { ids, .. } = &staging {
            let snapshot = ids.first().copied().filter(|id| id.get() > head_before);
            let deferred_indexes = std::mem::take(
                &mut *self
                    .context
                    .derive
                    .deferred
                    .lock()
                    .unwrap_or_else(std::sync::PoisonError::into_inner),
            )
            .into_iter()
            .map(IndexId::new)
            .collect();
            let receipt = CommitReceipt {
                snapshot,
                created: resolved.created,
                deferred_indexes,
            };
            *self
                .receipt
                .lock()
                .map_err(|_| Error::Constraint("commit request receipt lock poisoned".into()))? =
                Some(receipt);
        }
        Ok(staging)
    }
}

#[cfg(test)]
mod tests;
