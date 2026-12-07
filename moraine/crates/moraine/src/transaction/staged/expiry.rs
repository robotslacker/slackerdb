//! Snapshot expiry planned by moraine, staged as the row deletes DuckLake's
//! cleanup would issue.

use std::collections::{BTreeMap, BTreeSet, HashMap, HashSet, hash_map::Entry};

use super::{Cell, RowOperation, StagedTransaction, TableKind, proto, store_inline};
use crate::{error::Result, store::key::InlineOperation};

/// What an expiry removed beyond its rows, for the caches that hold it.
#[derive(Debug, Default, Clone, PartialEq, Eq)]
pub struct ExpiryReport {
    /// Name mappings reclaimed with their dead tables.
    pub removed_mappings: Vec<u64>,
}

/// The snapshots that survive an expiry; a version is dead when none of
/// them falls in `[begin_snapshot, end_snapshot)`.
struct Survivors(BTreeSet<u64>);

impl Survivors {
    fn dead(&self, begin_snapshot: u64, end_snapshot: Option<u64>) -> bool {
        end_snapshot.is_some_and(|end| {
            begin_snapshot >= end || self.0.range(begin_snapshot..end).next().is_none()
        })
    }
}

/// A row's `end_snapshot` cell.
fn end_cell(end_snapshot: Option<u64>) -> Cell {
    end_snapshot.map_or(Cell::Null, Cell::U64)
}

impl StagedTransaction {
    /// Expires `snapshots`: deletes their records and every entity version,
    /// file, inlined row, and dependent record no surviving snapshot can
    /// see, and schedules the files for removal.
    ///
    /// # Errors
    ///
    /// Returns an error if a read fails or a staged row is malformed.
    pub async fn expire_snapshots(&mut self, snapshots: &[u64]) -> Result<ExpiryReport> {
        let expired: BTreeSet<u64> = snapshots.iter().copied().collect();
        let survivors = Survivors(
            self.visible_snapshots()
                .await?
                .into_iter()
                .map(|snapshot| snapshot.snapshot_id)
                .filter(|id| !expired.contains(id))
                .collect(),
        );
        for snapshot_id in &expired {
            self.stage(RowOperation::Delete {
                table: TableKind::Snapshot,
                cells: vec![Cell::U64(*snapshot_id)],
            });
        }

        let tables = self.visible_tables().await?;
        let dead_tables = dead_tables(&tables, &survivors);
        let paths = table_paths(&tables, &self.visible_schemas().await?);
        let mut report = ExpiryReport::default();
        self.expire_dead_tables(&dead_tables, &mut report).await?;
        let removed_files = self.expire_files(&dead_tables, &paths, &survivors).await?;
        self.expire_delete_files(&dead_tables, &removed_files, &paths, &survivors)
            .await?;
        self.expire_catalog_versions(&survivors).await?;
        self.expire_inline_rows(&dead_tables, &survivors).await?;
        Ok(report)
    }

    /// Takes `file_ids` off the deletion schedule once their files are gone.
    ///
    /// # Errors
    ///
    /// Returns an error if the staged rows exceed the transaction's memory
    /// allowance.
    pub fn remove_scheduled_files(&mut self, file_ids: &[u64]) -> Result<()> {
        for file_id in file_ids {
            self.try_stage(RowOperation::Delete {
                table: TableKind::FilesScheduledForDeletion,
                cells: vec![Cell::U64(*file_id)],
            })?;
        }
        Ok(())
    }

    /// Every record of a table no surviving snapshot sees any version of.
    async fn expire_dead_tables(
        &mut self,
        dead_tables: &BTreeMap<u64, Vec<Option<u64>>>,
        report: &mut ExpiryReport,
    ) -> Result<()> {
        if dead_tables.is_empty() {
            return Ok(());
        }
        for (table_id, ends) in dead_tables {
            for end in ends {
                self.stage(RowOperation::Delete {
                    table: TableKind::Table,
                    cells: vec![Cell::U64(*table_id), end_cell(*end)],
                });
            }
            self.stage(RowOperation::Delete {
                table: TableKind::TableStats,
                cells: vec![Cell::U64(*table_id)],
            });
        }
        for stats in self.visible_table_column_stats().await? {
            if dead_tables.contains_key(&stats.table_id) {
                self.stage(RowOperation::Delete {
                    table: TableKind::TableColumnStats,
                    cells: vec![Cell::U64(stats.table_id), Cell::U64(stats.column_id)],
                });
            }
        }
        for partition in self.visible_partition_info().await? {
            if dead_tables.contains_key(&partition.table_id) {
                self.stage(RowOperation::Delete {
                    table: TableKind::PartitionInfo,
                    cells: vec![
                        Cell::U64(partition.table_id),
                        Cell::U64(partition.partition_id),
                        end_cell(partition.end_snapshot),
                    ],
                });
            }
        }
        for column in self.visible_columns().await? {
            if dead_tables.contains_key(&column.table_id) {
                self.stage(RowOperation::Delete {
                    table: TableKind::Column,
                    cells: vec![
                        Cell::U64(column.table_id),
                        Cell::U64(column.column_id),
                        end_cell(column.end_snapshot),
                    ],
                });
            }
        }
        for sort in self.visible_sort_info().await? {
            if dead_tables.contains_key(&sort.table_id) {
                self.stage(RowOperation::Delete {
                    table: TableKind::SortInfo,
                    cells: vec![
                        Cell::U64(sort.table_id),
                        Cell::U64(sort.sort_id),
                        end_cell(sort.end_snapshot),
                    ],
                });
            }
        }
        for (table_id, begin_snapshot, schema_version) in
            self.visible_schema_version_records().await?
        {
            if dead_tables.contains_key(&table_id) {
                self.stage(RowOperation::Delete {
                    table: TableKind::SchemaVersions,
                    cells: vec![
                        Cell::U64(begin_snapshot),
                        Cell::U64(schema_version),
                        Cell::U64(table_id),
                    ],
                });
            }
        }
        for mapping in self.visible_mappings().await? {
            if dead_tables.contains_key(&mapping.table_id) {
                self.stage(RowOperation::Delete {
                    table: TableKind::ColumnMapping,
                    cells: vec![Cell::U64(mapping.mapping_id), Cell::U64(mapping.table_id)],
                });
                report.removed_mappings.push(mapping.mapping_id);
            }
        }
        self.expire_options(2, "table", |scope_id| dead_tables.contains_key(&scope_id))
            .await?;
        self.drop_dead_inline_tables(dead_tables).await
    }

    /// The inline tables and file-deletion table of each dead table.
    async fn drop_dead_inline_tables(
        &mut self,
        dead_tables: &BTreeMap<u64, Vec<Option<u64>>>,
    ) -> Result<()> {
        for table_id in dead_tables.keys() {
            let versions = store_inline::scan_inline_schemas(self.read_handle(), *table_id).await?;
            for (schema_version, _) in versions {
                self.stage(RowOperation::InlineSchemaDrop {
                    table_id: *table_id,
                    schema_version,
                });
            }
            if store_inline::read_inline_file_delete_table(self.read_handle(), *table_id).await? {
                self.stage(RowOperation::InlineFileDeleteTableDrop {
                    table_id: *table_id,
                });
            }
        }
        Ok(())
    }

    /// Deletes the option rows of `scope` whose owner `dead` names.
    async fn expire_options(
        &mut self,
        scope_kind: u64,
        scope: &str,
        dead: impl Fn(u64) -> bool,
    ) -> Result<()> {
        for (kind, scope_id, options) in self.visible_option_scopes().await? {
            if kind != scope_kind || !dead(scope_id) {
                continue;
            }
            for key in options.options.keys() {
                self.stage(RowOperation::Delete {
                    table: TableKind::Metadata,
                    cells: vec![
                        Cell::Str(key.clone()),
                        Cell::Str(scope.to_owned()),
                        Cell::U64(scope_id),
                    ],
                });
            }
        }
        Ok(())
    }

    /// Data files of dead tables and dead versions, with their statistics
    /// and partition values; each is scheduled for removal. Returns the
    /// removed files' ids.
    async fn expire_files(
        &mut self,
        dead_tables: &BTreeMap<u64, Vec<Option<u64>>>,
        paths: &HashMap<u64, String>,
        survivors: &Survivors,
    ) -> Result<HashSet<u64>> {
        let mut removed = HashSet::new();
        // Statistics are read per table with a dead file, once.
        let mut stats_by_table: HashMap<u64, Vec<proto::FileColumnStatsValue>> = HashMap::new();
        for file in self.visible_data_files().await? {
            if !dead_tables.contains_key(&file.table_id)
                && !survivors.dead(file.begin_snapshot, file.end_snapshot)
            {
                continue;
            }
            self.stage(RowOperation::Delete {
                table: TableKind::DataFile,
                cells: vec![
                    Cell::U64(file.table_id),
                    Cell::U64(file.data_file_id),
                    end_cell(file.end_snapshot),
                ],
            });
            if let Entry::Vacant(vacant) = stats_by_table.entry(file.table_id) {
                vacant.insert(self.visible_file_column_stats_of(file.table_id).await?);
            }
            for column in stats_by_table
                .get(&file.table_id)
                .into_iter()
                .flatten()
                .filter(|s| s.data_file_id == file.data_file_id)
            {
                self.stage(RowOperation::Delete {
                    table: TableKind::FileColumnStats,
                    cells: vec![
                        Cell::U64(file.data_file_id),
                        Cell::U64(file.table_id),
                        Cell::U64(column.column_id),
                    ],
                });
            }
            // Variant statistics ride the column statistics records above.
            self.schedule(
                file.data_file_id,
                file.table_id,
                &file.path,
                file.path_is_relative,
                paths,
            );
            removed.insert(file.data_file_id);
        }
        Ok(removed)
    }

    /// Delete files of dead tables, of removed data files, and of dead
    /// versions, each scheduled for removal.
    async fn expire_delete_files(
        &mut self,
        dead_tables: &BTreeMap<u64, Vec<Option<u64>>>,
        removed_files: &HashSet<u64>,
        paths: &HashMap<u64, String>,
        survivors: &Survivors,
    ) -> Result<()> {
        for file in self.visible_delete_files().await? {
            if !dead_tables.contains_key(&file.table_id)
                && !removed_files.contains(&file.data_file_id)
                && !survivors.dead(file.begin_snapshot, file.end_snapshot)
            {
                continue;
            }
            self.stage(RowOperation::Delete {
                table: TableKind::DeleteFile,
                cells: vec![
                    Cell::U64(file.table_id),
                    Cell::U64(file.delete_file_id),
                    end_cell(file.end_snapshot),
                ],
            });
            self.schedule(
                file.delete_file_id,
                file.table_id,
                &file.path,
                file.path_is_relative,
                paths,
            );
        }
        Ok(())
    }

    /// Schedules a file for removal under its data-path-relative path.
    fn schedule(
        &mut self,
        file_id: u64,
        table_id: u64,
        path: &str,
        path_is_relative: bool,
        paths: &HashMap<u64, String>,
    ) {
        let (path, relative) = match (path_is_relative, paths.get(&table_id)) {
            (true, Some(prefix)) => (format!("{prefix}{path}"), true),
            _ => (path.to_owned(), path_is_relative),
        };
        self.stage(RowOperation::Insert {
            table: TableKind::FilesScheduledForDeletion,
            cells: vec![
                Cell::U64(file_id),
                Cell::Str(path),
                Cell::Bool(relative),
                Cell::I64(crate::transaction::commit::now_micros()),
            ],
        });
    }

    /// Dead versions of schemas, views, macros, tags, and view column
    /// tags, and the options of schemas with no version left.
    async fn expire_catalog_versions(&mut self, survivors: &Survivors) -> Result<()> {
        let schemas = self.visible_schemas().await?;
        let mut remaining_schemas: HashSet<u64> = HashSet::new();
        let mut deleted_schemas = false;
        for schema in &schemas {
            if survivors.dead(schema.begin_snapshot, schema.end_snapshot) {
                deleted_schemas = true;
                self.stage(RowOperation::Delete {
                    table: TableKind::Schema,
                    cells: vec![Cell::U64(schema.schema_id), end_cell(schema.end_snapshot)],
                });
            } else {
                remaining_schemas.insert(schema.schema_id);
            }
        }
        for view in self.visible_views().await? {
            if survivors.dead(view.begin_snapshot, view.end_snapshot) {
                self.stage(RowOperation::Delete {
                    table: TableKind::View,
                    cells: vec![Cell::U64(view.view_id), end_cell(view.end_snapshot)],
                });
            }
        }
        for container in self.visible_tag_containers().await? {
            for entry in &container.entries {
                if survivors.dead(entry.begin_snapshot, entry.end_snapshot) {
                    self.stage(RowOperation::Delete {
                        table: TableKind::Tag,
                        cells: vec![
                            Cell::U64(container.object_id),
                            Cell::Str(entry.key.clone()),
                            Cell::U64(entry.begin_snapshot),
                        ],
                    });
                }
            }
        }
        for (view_id, tag) in self.visible_view_column_tags().await? {
            if survivors.dead(tag.begin_snapshot, tag.end_snapshot) {
                self.stage(RowOperation::Delete {
                    table: TableKind::ViewColumnTag,
                    cells: vec![
                        Cell::U64(view_id),
                        Cell::Str(tag.column_name),
                        Cell::Str(tag.key),
                        Cell::U64(tag.begin_snapshot),
                    ],
                });
            }
        }
        for macro_value in self.visible_macros().await? {
            if survivors.dead(macro_value.begin_snapshot, macro_value.end_snapshot) {
                self.stage(RowOperation::Delete {
                    table: TableKind::Macro,
                    cells: vec![
                        Cell::U64(macro_value.macro_id),
                        end_cell(macro_value.end_snapshot),
                    ],
                });
            }
        }
        if deleted_schemas {
            self.expire_options(1, "schema", |scope_id| {
                !remaining_schemas.contains(&scope_id)
            })
            .await?;
        }
        Ok(())
    }

    /// Inlined rows whose tombstone no surviving snapshot precedes, table
    /// by table; a dead table's inline records went with its drop.
    async fn expire_inline_rows(
        &mut self,
        dead_tables: &BTreeMap<u64, Vec<Option<u64>>>,
        survivors: &Survivors,
    ) -> Result<()> {
        let tables: Vec<(u64, u64)> = store_inline::scan_all_inline_schema_keys(self.read_handle())
            .await?
            .into_iter()
            .filter(|(table_id, _)| !dead_tables.contains_key(table_id))
            .collect();
        let mut seen = HashSet::new();
        for (table_id, _) in tables {
            if !seen.insert(table_id) {
                continue;
            }
            let chunks =
                store_inline::scan_inline_chunk_headers(self.read_handle(), table_id).await?;
            let tombstones =
                store_inline::scan_inline_deletes(self.read_handle(), table_id).await?;
            let mut dead_rows: BTreeMap<u64, Vec<(u64, u64)>> = BTreeMap::new();
            for (row_id, tombstone) in tombstones {
                // A re-inlined row sits in several chunks' ranges; the
                // tombstone ends the latest version begun before it.
                let Some((schema_version, begin_snapshot)) = chunks
                    .iter()
                    .filter(|chunk| chunk.row_id_start() <= row_id && row_id <= chunk.row_id_end())
                    .filter_map(|chunk| match chunk.operation() {
                        InlineOperation::Insert {
                            schema_version,
                            begin_snapshot,
                            ..
                        } if begin_snapshot < tombstone.end_snapshot => {
                            Some((schema_version, begin_snapshot))
                        }
                        _ => None,
                    })
                    .max_by_key(|(_, begin_snapshot)| *begin_snapshot)
                else {
                    continue;
                };
                if survivors.dead(begin_snapshot, Some(tombstone.end_snapshot)) {
                    dead_rows
                        .entry(schema_version)
                        .or_default()
                        .push((row_id, begin_snapshot));
                }
            }
            for (schema_version, rows) in dead_rows {
                self.stage(RowOperation::InlineRowsDelete {
                    table_id,
                    schema_version,
                    rows,
                });
            }
        }
        Ok(())
    }
}

/// Tables with no version a surviving snapshot sees, with each version's
/// `end_snapshot`.
fn dead_tables(
    tables: &[proto::TableValue],
    survivors: &Survivors,
) -> BTreeMap<u64, Vec<Option<u64>>> {
    let mut versions: BTreeMap<u64, Vec<(u64, Option<u64>)>> = BTreeMap::new();
    for table in tables {
        versions
            .entry(table.table_id)
            .or_default()
            .push((table.begin_snapshot, table.end_snapshot));
    }
    versions
        .into_iter()
        .filter(|(_, versions)| {
            versions
                .iter()
                .all(|(begin, end)| survivors.dead(*begin, *end))
        })
        .map(|(table_id, versions)| (table_id, versions.into_iter().map(|(_, end)| end).collect()))
        .collect()
}

/// Each table's data prefix under the data path: its schema's path then
/// its own, from the latest version of each.
fn table_paths(
    tables: &[proto::TableValue],
    schemas: &[proto::SchemaValue],
) -> HashMap<u64, String> {
    let mut schema_paths: HashMap<u64, (u64, &str)> = HashMap::new();
    for schema in schemas {
        let entry = schema_paths
            .entry(schema.schema_id)
            .or_insert((schema.begin_snapshot, &schema.path));
        if schema.begin_snapshot >= entry.0 {
            *entry = (schema.begin_snapshot, &schema.path);
        }
    }
    let mut paths: HashMap<u64, (u64, String)> = HashMap::new();
    for table in tables {
        let schema_path = schema_paths
            .get(&table.schema_id)
            .map_or("", |(_, path)| *path);
        let entry = paths
            .entry(table.table_id)
            .or_insert_with(|| (table.begin_snapshot, format!("{schema_path}{}", table.path)));
        if table.begin_snapshot >= entry.0 {
            *entry = (table.begin_snapshot, format!("{schema_path}{}", table.path));
        }
    }
    paths
        .into_iter()
        .map(|(table_id, (_, path))| (table_id, path))
        .collect()
}

#[cfg(test)]
mod tests {
    use super::Survivors;

    /// A version whose end is not past its begin is dead, not a panic.
    #[test]
    fn an_inverted_version_is_dead() {
        let survivors = Survivors([3, 7].into_iter().collect());
        assert!(survivors.dead(7, Some(2)));
        assert!(survivors.dead(5, Some(5)));
        assert!(!survivors.dead(5, Some(8)));
        assert!(!survivors.dead(5, None));
    }
}
