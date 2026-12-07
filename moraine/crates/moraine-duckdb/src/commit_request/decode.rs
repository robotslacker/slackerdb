//! Decodes the cell records `moraine_commit_request_add` and
//! `moraine_commit_request_add_detail` carry into request operations.
//!
//! Shared encodings: an object reference is two cells, `kind` (`0`
//! existing, `1` created) then the id or placeholder; a column reference is
//! three, `kind` (`0` existing, `1` added, `2` defined) then the id or
//! placeholder then the position for `defined`. Optional values are a NULL
//! cell or the value.

use moraine::{
    ColumnAlteration, ColumnDef, ColumnId, ColumnRef, ColumnStats, DataFile, DataFileId,
    DeleteFile, FileColumnStats, FileVariantStats, FlushedDataFile, MacroId,
    MacroImplementationDef, MacroParameterDef, MappingId, MergedSource, NameMappingDef, ObjectRef,
    OptionRef, OptionScope, PathIdentity, Placeholder, ReplacedDeleteFile, RequestOperation as Op,
    RewrittenFile, SchemaId, SnapshotId, SortKeyDef, TableCounts, TableId, TagRef, TagTarget,
    ViewId, ffi_support::staged::Cell,
};

use crate::error::AbiError;

/// Reads one record's cells in order.
pub(super) struct Cursor<'a> {
    name: &'static str,
    cells: &'a [Cell],
    next: usize,
}

impl<'a> Cursor<'a> {
    pub(super) fn new(name: &'static str, cells: &'a [Cell]) -> Self {
        Self {
            name,
            cells,
            next: 0,
        }
    }

    fn malformed(&self, what: &str) -> AbiError {
        AbiError::invalid_argument(format!(
            "commit request {}: cell {} {what}",
            self.name, self.next
        ))
    }

    fn take(&mut self) -> Result<&'a Cell, AbiError> {
        let cell = self
            .cells
            .get(self.next)
            .ok_or_else(|| self.malformed("is missing"))?;
        self.next += 1;
        Ok(cell)
    }

    pub(super) fn finish(self) -> Result<(), AbiError> {
        if self.next == self.cells.len() {
            Ok(())
        } else {
            Err(self.malformed("is unexpected"))
        }
    }

    pub(super) fn u64(&mut self) -> Result<u64, AbiError> {
        match self.take()? {
            Cell::U64(value) => Ok(*value),
            Cell::I64(value) if *value >= 0 => {
                u64::try_from(*value).map_err(|_| AbiError::invalid_argument("negative id"))
            }
            _ => Err(self.malformed("is not an unsigned integer")),
        }
    }

    pub(super) fn opt_u64(&mut self) -> Result<Option<u64>, AbiError> {
        match self.cells.get(self.next) {
            Some(Cell::Null) => {
                self.next += 1;
                Ok(None)
            }
            _ => self.u64().map(Some),
        }
    }

    pub(super) fn bool(&mut self) -> Result<bool, AbiError> {
        match self.take()? {
            Cell::Bool(value) => Ok(*value),
            _ => Err(self.malformed("is not a boolean")),
        }
    }

    pub(super) fn opt_bool(&mut self) -> Result<Option<bool>, AbiError> {
        match self.cells.get(self.next) {
            Some(Cell::Null) => {
                self.next += 1;
                Ok(None)
            }
            _ => self.bool().map(Some),
        }
    }

    pub(super) fn str(&mut self) -> Result<String, AbiError> {
        match self.take()? {
            Cell::Str(value) => Ok(value.clone()),
            _ => Err(self.malformed("is not a string")),
        }
    }

    pub(super) fn opt_str(&mut self) -> Result<Option<String>, AbiError> {
        match self.cells.get(self.next) {
            Some(Cell::Null) => {
                self.next += 1;
                Ok(None)
            }
            _ => self.str().map(Some),
        }
    }

    pub(super) fn object<Id>(&mut self, wrap: fn(u64) -> Id) -> Result<ObjectRef<Id>, AbiError> {
        let kind = self.u64()?;
        let id = self.u64()?;
        match kind {
            0 => Ok(ObjectRef::Existing(wrap(id))),
            1 => Ok(ObjectRef::Created(Placeholder::new(id))),
            _ => Err(self.malformed("is not an object reference kind")),
        }
    }

    pub(super) fn column(&mut self) -> Result<ColumnRef, AbiError> {
        let kind = self.u64()?;
        let id = self.u64()?;
        let index = self.u64()?;
        match kind {
            0 => Ok(ColumnRef::Existing(ColumnId::new(id))),
            1 => Ok(ColumnRef::Added(Placeholder::new(id))),
            2 => Ok(ColumnRef::Defined {
                table: Placeholder::new(id),
                index,
            }),
            _ => Err(self.malformed("is not a column reference kind")),
        }
    }

    /// Every remaining cell as an unsigned integer.
    pub(super) fn rest_u64(&mut self) -> Result<Vec<u64>, AbiError> {
        let mut values = Vec::with_capacity(self.cells.len().saturating_sub(self.next));
        while self.next < self.cells.len() {
            values.push(self.u64()?);
        }
        Ok(values)
    }

    /// Three cells: uuid, path, and whether the path is relative.
    fn table_identity(&mut self) -> Result<PathIdentity, AbiError> {
        Ok(PathIdentity {
            uuid: self.str()?,
            path: self.str()?,
            path_is_relative: self.bool()?,
        })
    }

    /// Whether cells remain unread.
    pub(super) fn remaining(&self) -> bool {
        self.next < self.cells.len()
    }

    fn remaining_len(&self) -> usize {
        self.cells.len().saturating_sub(self.next)
    }

    fn table_counts(&mut self) -> Result<TableCounts, AbiError> {
        Ok(TableCounts {
            record_count: self.u64()?,
            file_size_bytes: self.u64()?,
        })
    }

    /// Seven cells: null and NaN flags, bounds, extra statistics, exactness.
    fn column_stats(&mut self) -> Result<ColumnStats, AbiError> {
        Ok(ColumnStats {
            contains_null: self.opt_bool()?,
            contains_nan: self.opt_bool()?,
            min_value: self.opt_str()?,
            max_value: self.opt_str()?,
            extra_stats: self.opt_str()?,
            min_is_exact: self.opt_bool()?,
            max_is_exact: self.opt_bool()?,
        })
    }

    pub(super) fn placeholder(&mut self) -> Result<Placeholder, AbiError> {
        self.u64().map(Placeholder::new)
    }

    fn data_file(&mut self) -> Result<DataFile, AbiError> {
        Ok(DataFile {
            path: self.str()?,
            path_is_relative: self.bool()?,
            file_format: self.str()?,
            record_count: self.u64()?,
            file_size_bytes: self.u64()?,
            footer_size: self.u64()?,
            encryption_key: self.opt_str()?,
            partition_values: Vec::new(),
            column_stats: Vec::new(),
        })
    }

    fn delete_file(&mut self) -> Result<DeleteFile, AbiError> {
        Ok(DeleteFile {
            data_file_id: DataFileId::new(0),
            path: self.str()?,
            path_is_relative: self.bool()?,
            format: self.str()?,
            delete_count: self.u64()?,
            file_size_bytes: self.u64()?,
            footer_size: self.u64()?,
            encryption_key: self.opt_str()?,
        })
    }

    fn tag_target(&mut self) -> Result<TagRef, AbiError> {
        let kind = self.u64()?;
        let id = self.u64()?;
        match kind {
            0 => Ok(TagRef::Existing(TagTarget::Schema(SchemaId::new(id)))),
            1 => Ok(TagRef::Existing(TagTarget::Table(TableId::new(id)))),
            2 => Ok(TagRef::Existing(TagTarget::View(ViewId::new(id)))),
            3 => Ok(TagRef::CreatedSchema(Placeholder::new(id))),
            4 => Ok(TagRef::CreatedTable(Placeholder::new(id))),
            5 => Ok(TagRef::CreatedView(Placeholder::new(id))),
            _ => Err(self.malformed("is not a tag target kind")),
        }
    }

    fn option_scope(&mut self) -> Result<OptionRef, AbiError> {
        let kind = self.u64()?;
        let id = self.u64()?;
        match kind {
            0 => Ok(OptionRef::Existing(OptionScope::Global)),
            1 => Ok(OptionRef::Existing(OptionScope::Schema(SchemaId::new(id)))),
            2 => Ok(OptionRef::Existing(OptionScope::Table(TableId::new(id)))),
            3 => Ok(OptionRef::CreatedSchema(Placeholder::new(id))),
            4 => Ok(OptionRef::CreatedTable(Placeholder::new(id))),
            _ => Err(self.malformed("is not an option scope kind")),
        }
    }
}

/// Decodes one `moraine_commit_request_add` record.
pub(super) fn operation(kind: i32, cells: &[Cell]) -> Result<Op, AbiError> {
    let name = operation_name(kind)?;
    let mut cursor = Cursor::new(name, cells);
    let operation = if kind < 14 {
        definition_operation(kind, &mut cursor)?
    } else if kind < 19 {
        view_macro_operation(kind, &mut cursor)?
    } else if kind < 29 {
        data_operation(kind, &mut cursor)?
    } else if kind < 41 {
        inline_operation(kind, &mut cursor)?
    } else {
        late_operation(kind, &mut cursor)?
    };
    cursor.finish()?;
    Ok(operation)
}

/// Kind 0: a schema, with its identity (three cells) and its parent (two)
/// each optional after the name, the identity first.
fn create_schema_operation(cursor: &mut Cursor<'_>) -> Result<Op, AbiError> {
    let placeholder = cursor.placeholder()?;
    let name = cursor.str()?;
    let identity = (cursor.remaining_len() >= 3)
        .then(|| cursor.table_identity())
        .transpose()?;
    let parent = cursor
        .remaining()
        .then(|| cursor.object(SchemaId::new))
        .transpose()?;
    Ok(Op::CreateSchema {
        placeholder,
        name,
        identity,
        parent,
    })
}

/// Kinds 0 through 13: schema, table, column, and layout operations.
fn definition_operation(kind: i32, cursor: &mut Cursor<'_>) -> Result<Op, AbiError> {
    Ok(match kind {
        0 => create_schema_operation(cursor)?,
        1 => Op::DropSchema {
            schema: SchemaId::new(cursor.u64()?),
        },
        2 => Op::CreateTable {
            placeholder: cursor.placeholder()?,
            schema: cursor.object(SchemaId::new)?,
            name: cursor.str()?,
            columns: Vec::new(),
            identity: cursor
                .remaining()
                .then(|| cursor.table_identity())
                .transpose()?,
        },
        3 => Op::RenameTable {
            table: TableId::new(cursor.u64()?),
            new_name: cursor.str()?,
        },
        4 => Op::SetTableSchema {
            table: TableId::new(cursor.u64()?),
            schema: cursor.object(SchemaId::new)?,
        },
        5 => Op::DropTable {
            table: TableId::new(cursor.u64()?),
        },
        6 => Op::AddColumn {
            placeholder: cursor.placeholder()?,
            table: cursor.object(TableId::new)?,
            def: ColumnDef::default(),
        },
        7 => Op::RenameColumn {
            table: cursor.object(TableId::new)?,
            column: cursor.column()?,
            new_name: cursor.str()?,
        },
        8 => Op::AlterColumn {
            table: cursor.object(TableId::new)?,
            column: cursor.column()?,
            alteration: {
                let column_type = cursor.opt_str()?;
                let nulls_allowed = cursor.opt_bool()?;
                let changes_default = cursor.bool()?;
                let default_value = cursor.opt_str()?;
                // Optional: the new default's type and dialect, then the
                // initial default behind a flag.
                let (default_value_type, default_value_dialect) = if cursor.remaining() {
                    (cursor.opt_str()?, cursor.opt_str()?)
                } else {
                    (None, None)
                };
                let initial_default = if cursor.remaining() {
                    let changes_initial = cursor.bool()?;
                    let initial = cursor.opt_str()?;
                    changes_initial.then_some(initial)
                } else {
                    None
                };
                ColumnAlteration {
                    column_type,
                    nulls_allowed,
                    default_value: changes_default.then_some(default_value),
                    default_value_type,
                    default_value_dialect,
                    initial_default,
                }
            },
        },
        9 => Op::DropColumn {
            table: cursor.object(TableId::new)?,
            column: cursor.column()?,
        },
        10 => Op::SetPartitioning {
            table: cursor.object(TableId::new)?,
            columns: Vec::new(),
        },
        11 => Op::ClearPartitioning {
            table: cursor.object(TableId::new)?,
        },
        12 => Op::SetSorting {
            table: cursor.object(TableId::new)?,
            keys: Vec::new(),
        },
        13 => Op::ClearSorting {
            table: cursor.object(TableId::new)?,
        },
        _ => return Err(AbiError::invalid_argument("unreachable operation kind")),
    })
}

/// Kinds 14 through 18: view and macro operations.
fn view_macro_operation(kind: i32, cursor: &mut Cursor<'_>) -> Result<Op, AbiError> {
    Ok(match kind {
        14 => {
            let placeholder = cursor.placeholder()?;
            let schema = cursor.object(SchemaId::new)?;
            let name = cursor.str()?;
            let dialect = cursor.str()?;
            let sql = cursor.str()?;
            // Optional: the identity an external client assigned.
            let (uuid, column_aliases) = if cursor.remaining() {
                (Some(cursor.str()?), cursor.opt_str()?)
            } else {
                (None, None)
            };
            Op::CreateView {
                placeholder,
                schema,
                name,
                dialect,
                sql,
                uuid,
                column_aliases,
            }
        }
        15 => Op::AlterView {
            view: ViewId::new(cursor.u64()?),
            dialect: cursor.str()?,
            sql: cursor.str()?,
        },
        16 => Op::DropView {
            view: ViewId::new(cursor.u64()?),
        },
        17 => Op::CreateMacro {
            placeholder: cursor.placeholder()?,
            schema: cursor.object(SchemaId::new)?,
            name: cursor.str()?,
            implementations: Vec::new(),
        },
        18 => Op::DropMacro {
            macro_id: MacroId::new(cursor.u64()?),
        },
        _ => return Err(AbiError::invalid_argument("unreachable operation kind")),
    })
}

/// Kinds 19 through 28: file, statistics, tag, and option operations.
fn data_operation(kind: i32, cursor: &mut Cursor<'_>) -> Result<Op, AbiError> {
    Ok(match kind {
        19 => {
            let placeholder = cursor.placeholder()?;
            let table = cursor.object(TableId::new)?;
            let file = cursor.data_file()?;
            // Optional: the name mapping the file is read through.
            let mapping = if cursor.remaining() {
                Some(cursor.object(MappingId::new)?)
            } else {
                None
            };
            Op::RegisterDataFile {
                placeholder,
                table,
                file,
                mapping,
                column_refs: Vec::new(),
            }
        }
        20 => Op::DropDataFile {
            table: TableId::new(cursor.u64()?),
            file: DataFileId::new(cursor.u64()?),
        },
        21 => Op::RegisterDeleteFile {
            placeholder: cursor.placeholder()?,
            table: cursor.object(TableId::new)?,
            data_file: cursor.object(DataFileId::new)?,
            file: cursor.delete_file()?,
            replacing: cursor
                .remaining()
                .then(|| -> Result<ReplacedDeleteFile, AbiError> {
                    Ok(ReplacedDeleteFile {
                        id: moraine::DeleteFileId::new(cursor.u64()?),
                        path: cursor.str()?,
                        path_is_relative: cursor.bool()?,
                        deletes_since: cursor.opt_u64()?.map(SnapshotId::new),
                    })
                })
                .transpose()?,
        },
        22 => Op::ExpireDeleteFile {
            table: TableId::new(cursor.u64()?),
            file: moraine::DeleteFileId::new(cursor.u64()?),
        },
        23 => Op::UpdateTableStats {
            table: cursor.object(TableId::new)?,
            counts: cursor.table_counts()?,
            baseline: cursor
                .remaining()
                .then(|| cursor.table_counts())
                .transpose()?,
        },
        24 => Op::UpdateColumnStats {
            table: cursor.object(TableId::new)?,
            column: cursor.column()?,
            stats: cursor.column_stats()?,
            baseline: cursor
                .remaining()
                .then(|| cursor.column_stats())
                .transpose()?,
        },
        25 => Op::SetTag {
            target: cursor.tag_target()?,
            key: cursor.str()?,
            value: cursor.str()?,
        },
        26 => Op::RemoveTag {
            target: cursor.tag_target()?,
            key: cursor.str()?,
        },
        27 => Op::SetOption {
            scope: cursor.option_scope()?,
            key: cursor.str()?,
            value: cursor.str()?,
        },
        28 => Op::UnsetOption {
            scope: cursor.option_scope()?,
            key: cursor.str()?,
        },
        _ => return Err(AbiError::invalid_argument("unreachable operation kind")),
    })
}

/// Kinds 29 through 40: inlined-data, commit-record, maintenance, tag, and
/// late catalog operations.
fn inline_operation(kind: i32, cursor: &mut Cursor<'_>) -> Result<Op, AbiError> {
    Ok(match kind {
        29 => Op::InlineDelete {
            table: cursor.object(TableId::new)?,
            row_id: cursor.u64()?,
        },
        30 => Op::FlushInlinedData {
            table: TableId::new(cursor.u64()?),
            schema_version: cursor.u64()?,
            flush_snapshot: SnapshotId::new(cursor.u64()?),
            flushed: Vec::new(),
            placeholders: Vec::new(),
        },
        31 => Op::SetCommitInfo {
            author: cursor.opt_str()?,
            commit_message: cursor.opt_str()?,
            commit_extra_info: cursor.opt_str()?,
        },
        32 => Op::InlineFileDelete {
            table: cursor.object(TableId::new)?,
            data_file: cursor.object(DataFileId::new)?,
            row_ids: cursor.rest_u64()?,
        },
        33 => Op::MergeDataFiles {
            table: TableId::new(cursor.u64()?),
            sources: Vec::new(),
            outputs: Vec::new(),
        },
        34 => Op::RewriteDataFiles {
            table: TableId::new(cursor.u64()?),
            sources: cursor
                .rest_u64()?
                .into_iter()
                .map(DataFileId::new)
                .collect(),
            outputs: Vec::new(),
        },
        35 => Op::SetColumnTag {
            table: cursor.object(TableId::new)?,
            column: cursor.column()?,
            key: cursor.str()?,
            value: cursor.str()?,
        },
        36 => Op::RemoveColumnTag {
            table: cursor.object(TableId::new)?,
            column: cursor.column()?,
            key: cursor.str()?,
        },
        37 => Op::RenameView {
            view: ViewId::new(cursor.u64()?),
            new_name: cursor.str()?,
        },
        38 => Op::AddField {
            placeholder: cursor.placeholder()?,
            table: cursor.object(TableId::new)?,
            parent: cursor.column()?,
            def: ColumnDef::default(),
        },
        39 => Op::NoteDeleteAttempt {
            table: cursor.object(TableId::new)?,
        },
        40 => Op::CreateNameMapping {
            placeholder: cursor.placeholder()?,
            table: cursor.object(TableId::new)?,
            entries: Vec::new(),
            targets: Vec::new(),
        },
        _ => return Err(AbiError::invalid_argument("unreachable operation kind")),
    })
}

/// Kinds 41 through 44: dated delete files, file-delete flushes, and view
/// column tags.
fn late_operation(kind: i32, cursor: &mut Cursor<'_>) -> Result<Op, AbiError> {
    Ok(match kind {
        41 => {
            let placeholder = cursor.placeholder()?;
            let table = cursor.object(TableId::new)?;
            let data_file = cursor.object(DataFileId::new)?;
            let file = cursor.delete_file()?;
            let begin_snapshot = SnapshotId::new(cursor.u64()?);
            let partial_max = cursor.opt_u64()?.map(SnapshotId::new);
            // The replaced file's deletions are carried forward from the
            // snapshot the new file begins at.
            let replacing = cursor
                .remaining()
                .then(|| -> Result<ReplacedDeleteFile, AbiError> {
                    Ok(ReplacedDeleteFile {
                        id: moraine::DeleteFileId::new(cursor.u64()?),
                        path: cursor.str()?,
                        path_is_relative: cursor.bool()?,
                        deletes_since: Some(begin_snapshot),
                    })
                })
                .transpose()?;
            Op::RegisterDeleteFileDated {
                placeholder,
                table,
                data_file,
                file,
                begin_snapshot,
                partial_max,
                replacing,
            }
        }
        42 => Op::FlushInlineFileDeletes {
            table: TableId::new(cursor.u64()?),
            flush_snapshot: SnapshotId::new(cursor.u64()?),
        },
        43 => Op::SetViewColumnTag {
            view: cursor.object(ViewId::new)?,
            column_name: cursor.str()?,
            key: cursor.str()?,
            value: cursor.str()?,
        },
        44 => Op::RemoveViewColumnTag {
            view: cursor.object(ViewId::new)?,
            column_name: cursor.str()?,
            key: cursor.str()?,
        },
        _ => return Err(AbiError::invalid_argument("unreachable operation kind")),
    })
}

fn operation_name(kind: i32) -> Result<&'static str, AbiError> {
    const NAMES: [&str; 45] = [
        "create_schema",
        "drop_schema",
        "create_table",
        "rename_table",
        "set_table_schema",
        "drop_table",
        "add_column",
        "rename_column",
        "alter_column",
        "drop_column",
        "set_partitioning",
        "clear_partitioning",
        "set_sorting",
        "clear_sorting",
        "create_view",
        "alter_view",
        "drop_view",
        "create_macro",
        "drop_macro",
        "register_data_file",
        "drop_data_file",
        "register_delete_file",
        "expire_delete_file",
        "update_table_stats",
        "update_column_stats",
        "set_tag",
        "remove_tag",
        "set_option",
        "unset_option",
        "inline_delete",
        "flush_inlined_data",
        "set_commit_info",
        "inline_file_delete",
        "merge_data_files",
        "rewrite_data_files",
        "set_column_tag",
        "remove_column_tag",
        "rename_view",
        "add_field",
        "note_delete_attempt",
        "create_name_mapping",
        "register_delete_file_dated",
        "flush_inline_file_deletes",
        "set_view_column_tag",
        "remove_view_column_tag",
    ];
    usize::try_from(kind)
        .ok()
        .and_then(|index| NAMES.get(index).copied())
        .ok_or_else(|| {
            AbiError::invalid_argument(format!("commit request: unknown operation kind {kind}"))
        })
}

/// Attaches one `moraine_commit_request_add_detail` record to `last`, the
/// operation added most recently.
pub(super) fn detail(kind: i32, cells: &[Cell], last: &mut Op) -> Result<(), AbiError> {
    match kind {
        0..=2 => shape_detail(kind, cells, last),
        3 | 4 => macro_detail(kind, cells, last),
        5..=8 => file_detail(kind, cells, last),
        9..=11 => compaction_detail(kind, cells, last),
        12 => {
            let mut cursor = Cursor::new("name_mapping", cells);
            let column_id = cursor.u64()?;
            let source_name = cursor.str()?;
            let target = cursor.column()?;
            let entry = NameMappingDef {
                column_id,
                source_name,
                target_field_id: 0,
                parent_column: cursor.opt_u64()?,
                is_partition: cursor.bool()?,
            };
            cursor.finish()?;
            match last {
                Op::CreateNameMapping {
                    entries, targets, ..
                } => {
                    entries.push(entry);
                    targets.push(target);
                    Ok(())
                }
                _ => Err(mismatch("name mapping")),
            }
        }
        _ => Err(AbiError::invalid_argument(format!(
            "commit request: unknown detail kind {kind}"
        ))),
    }
}

fn mismatch(what: &str) -> AbiError {
    AbiError::invalid_argument(format!(
        "commit request: a {what} detail must follow the operation it belongs to"
    ))
}

/// Columns, partition columns, and sort keys.
fn shape_detail(kind: i32, cells: &[Cell], last: &mut Op) -> Result<(), AbiError> {
    match kind {
        0 => {
            let mut cursor = Cursor::new("column", cells);
            let mut column = ColumnDef {
                name: cursor.str()?,
                column_type: cursor.str()?,
                nulls_allowed: cursor.bool()?,
                default_value: cursor.opt_str()?,
                ..Default::default()
            };
            let depth = cursor.u64()?;
            // Optional: the default's type and dialect, and the initial default.
            if cursor.remaining() {
                column.default_value_type = cursor.opt_str()?;
                column.default_value_dialect = cursor.opt_str()?;
                column.initial_default = cursor.opt_str()?;
            }
            cursor.finish()?;
            let columns = match last {
                Op::CreateTable { columns, .. } => columns,
                Op::AddColumn { def, .. } | Op::AddField { def, .. } if depth > 0 => {
                    return nest(&mut def.children, column, depth - 1);
                }
                Op::AddColumn { def, .. } | Op::AddField { def, .. } => {
                    *def = column;
                    return Ok(());
                }
                _ => return Err(mismatch("column")),
            };
            nest(columns, column, depth)
        }
        1 => {
            let mut cursor = Cursor::new("partition_column", cells);
            let column = cursor.column()?;
            let transform = cursor.str()?;
            cursor.finish()?;
            match last {
                Op::SetPartitioning { columns, .. } => {
                    columns.push((column, transform));
                    Ok(())
                }
                _ => Err(mismatch("partition column")),
            }
        }
        2 => {
            let mut cursor = Cursor::new("sort_key", cells);
            let key = SortKeyDef {
                expression: cursor.str()?,
                dialect: cursor.str()?,
                sort_direction: cursor.str()?,
                null_order: cursor.str()?,
            };
            cursor.finish()?;
            match last {
                Op::SetSorting { keys, .. } => {
                    keys.push(key);
                    Ok(())
                }
                _ => Err(mismatch("sort key")),
            }
        }
        _ => Err(mismatch("shape")),
    }
}

/// Macro implementations and their parameters.
fn macro_detail(kind: i32, cells: &[Cell], last: &mut Op) -> Result<(), AbiError> {
    match kind {
        3 => {
            let mut cursor = Cursor::new("macro_implementation", cells);
            let implementation = MacroImplementationDef {
                dialect: cursor.str()?,
                sql: cursor.str()?,
                macro_type: cursor.str()?,
                parameters: Vec::new(),
            };
            cursor.finish()?;
            match last {
                Op::CreateMacro {
                    implementations, ..
                } => {
                    implementations.push(implementation);
                    Ok(())
                }
                _ => Err(mismatch("macro implementation")),
            }
        }
        4 => {
            let mut cursor = Cursor::new("macro_parameter", cells);
            let parameter = MacroParameterDef {
                name: cursor.str()?,
                parameter_type: cursor.str()?,
                default_value: cursor.opt_str()?,
                default_value_type: cursor.str()?,
            };
            cursor.finish()?;
            match last {
                Op::CreateMacro {
                    implementations, ..
                } => implementations
                    .last_mut()
                    .map(|implementation| implementation.parameters.push(parameter))
                    .ok_or_else(|| mismatch("macro parameter")),
                _ => Err(mismatch("macro parameter")),
            }
        }
        _ => Err(mismatch("macro")),
    }
}

/// Partition values, column statistics, and flushed files.
fn file_detail(kind: i32, cells: &[Cell], last: &mut Op) -> Result<(), AbiError> {
    match kind {
        5 => {
            let mut cursor = Cursor::new("partition_value", cells);
            let value = cursor.str()?;
            cursor.finish()?;
            last_file(last)
                .ok_or_else(|| mismatch("partition value"))?
                .partition_values
                .push(value);
            Ok(())
        }
        6 => {
            let mut cursor = Cursor::new("column_stats", cells);
            let stats = FileColumnStats {
                column_id: ColumnId::new(cursor.u64()?),
                column_size_bytes: cursor.u64()?,
                value_count: cursor.opt_u64()?,
                null_count: cursor.opt_u64()?,
                min_value: cursor.opt_str()?,
                max_value: cursor.opt_str()?,
                contains_nan: cursor.opt_bool()?,
                extra_stats: cursor.opt_str()?,
                variant_stats: Vec::new(),
            };
            cursor.finish()?;
            last_file(last)
                .ok_or_else(|| mismatch("column statistics"))?
                .column_stats
                .push(stats);
            Ok(())
        }
        7 => {
            let mut cursor = Cursor::new("flushed_file", cells);
            let row_id_start = cursor.u64()?;
            let begin_snapshot = SnapshotId::new(cursor.u64()?);
            let partial_max = cursor.opt_u64()?.map(SnapshotId::new);
            let file = cursor.data_file()?;
            // A trailing placeholder names the file for a delete file in
            // the same request.
            let placeholder = cursor
                .remaining()
                .then(|| cursor.placeholder())
                .transpose()?;
            cursor.finish()?;
            let flushed_file = FlushedDataFile {
                file,
                row_id_start,
                begin_snapshot,
                partial_max,
            };
            match (last, placeholder) {
                (
                    Op::FlushInlinedData {
                        flushed,
                        placeholders,
                        ..
                    },
                    placeholder,
                ) => {
                    if let Some(placeholder) = placeholder {
                        placeholders.push(placeholder);
                    }
                    flushed.push(flushed_file);
                    Ok(())
                }
                (Op::MergeDataFiles { outputs, .. }, None) => {
                    outputs.push(flushed_file);
                    Ok(())
                }
                _ => Err(mismatch("flushed file")),
            }
        }
        8 => {
            let mut cursor = Cursor::new("column_ref", cells);
            let provisional = ColumnId::new(cursor.u64()?);
            let column = cursor.column()?;
            cursor.finish()?;
            match last {
                Op::RegisterDataFile { column_refs, .. } => {
                    column_refs.push((provisional, column));
                    Ok(())
                }
                _ => Err(mismatch("column reference")),
            }
        }
        _ => Err(mismatch("file")),
    }
}

/// Details 9 through 11: merged sources, rewritten files, and variant
/// field statistics.
fn compaction_detail(kind: i32, cells: &[Cell], last: &mut Op) -> Result<(), AbiError> {
    match kind {
        11 => {
            let mut cursor = Cursor::new("variant_stats", cells);
            let stats = FileVariantStats {
                variant_path: cursor.str()?,
                shredded_type: cursor.str()?,
                column_size_bytes: cursor.u64()?,
                value_count: cursor.opt_u64()?,
                null_count: cursor.opt_u64()?,
                min_value: cursor.opt_str()?,
                max_value: cursor.opt_str()?,
                contains_nan: cursor.opt_bool()?,
                extra_stats: cursor.opt_str()?,
            };
            cursor.finish()?;
            let column = last_file(last)
                .and_then(|file| file.column_stats.last_mut())
                .ok_or_else(|| mismatch("variant statistics"))?;
            column.variant_stats.push(stats);
            Ok(())
        }
        10 => {
            let mut cursor = Cursor::new("rewritten_file", cells);
            let row_id_start = cursor.opt_u64()?;
            let file = cursor.data_file()?;
            cursor.finish()?;
            match last {
                Op::RewriteDataFiles { outputs, .. } => {
                    outputs.push(RewrittenFile { file, row_id_start });
                    Ok(())
                }
                _ => Err(mismatch("rewritten file")),
            }
        }
        9 => {
            let mut cursor = Cursor::new("merged_source", cells);
            let source = MergedSource {
                id: DataFileId::new(cursor.u64()?),
                path: cursor.str()?,
                path_is_relative: cursor.bool()?,
            };
            cursor.finish()?;
            match last {
                Op::MergeDataFiles { sources, .. } => {
                    sources.push(source);
                    Ok(())
                }
                _ => Err(mismatch("merged source")),
            }
        }
        _ => Err(mismatch("compaction")),
    }
}

/// The data file a partition value or column statistics detail extends.
fn last_file(last: &mut Op) -> Option<&mut DataFile> {
    match last {
        Op::RegisterDataFile { file, .. } => Some(file),
        Op::FlushInlinedData { flushed, .. } => flushed.last_mut().map(|entry| &mut entry.file),
        Op::MergeDataFiles { outputs, .. } => outputs.last_mut().map(|entry| &mut entry.file),
        Op::RewriteDataFiles { outputs, .. } => outputs.last_mut().map(|entry| &mut entry.file),
        _ => None,
    }
}

/// Places `column` at `depth` under the last column of each level above.
fn nest(columns: &mut Vec<ColumnDef>, column: ColumnDef, depth: u64) -> Result<(), AbiError> {
    let mut level = columns;
    for _ in 0..depth {
        level = &mut level
            .last_mut()
            .ok_or_else(|| {
                AbiError::invalid_argument(
                    "commit request: a nested column detail has no parent column",
                )
            })?
            .children;
    }
    level.push(column);
    Ok(())
}
