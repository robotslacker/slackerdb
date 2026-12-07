//! Validates prepared file inputs before replay and narrows pure compaction
//! conflicts.

use std::collections::{BTreeMap, BTreeSet};

use super::{ChangeSet, CommitRequest, Error, ObjectRef, RequestOperation, Result, Transaction};

type Files = BTreeMap<u64, BTreeSet<u64>>;

pub(super) struct FileInputs {
    compactions: Files,
}

impl FileInputs {
    pub(super) async fn validate(request: &CommitRequest, tx: &mut Transaction) -> Result<Self> {
        let mut targets = Files::new();
        let mut compactions = Files::new();
        for operation in &request.operations {
            use RequestOperation as Op;
            match operation {
                Op::MergeDataFiles { table, sources, .. } => {
                    let files = compactions.entry(table.get()).or_default();
                    files.extend(sources.iter().map(|source| source.id.get()));
                }
                Op::RewriteDataFiles { table, sources, .. } => {
                    compactions
                        .entry(table.get())
                        .or_default()
                        .extend(sources.iter().map(|file| file.get()));
                }
                Op::RegisterDeleteFile {
                    table: ObjectRef::Existing(table),
                    data_file: ObjectRef::Existing(file),
                    ..
                }
                | Op::RegisterDeleteFileDated {
                    table: ObjectRef::Existing(table),
                    data_file: ObjectRef::Existing(file),
                    ..
                }
                | Op::InlineFileDelete {
                    table: ObjectRef::Existing(table),
                    data_file: ObjectRef::Existing(file),
                    ..
                }
                | Op::DropDataFile { table, file } => {
                    targets.entry(table.get()).or_default().insert(file.get());
                }
                _ => {}
            }
        }
        for (table, files) in &compactions {
            targets.entry(*table).or_default().extend(files);
        }
        for (table, files) in targets {
            for file in files {
                if !tx.has_data_file(table, file).await? {
                    return Err(if request.baseline.get() < tx.current_snapshot().id.get() {
                        Error::CommitConflict(format!(
                            "data file {file} in table {table} is no longer live; retry the operation"
                        ))
                    } else {
                        Error::NotFound(format!("data file {file} of table {table}"))
                    });
                }
            }
        }
        Ok(Self { compactions })
    }

    pub(super) fn conflicts(&self, ours: &ChangeSet, theirs: &ChangeSet) -> bool {
        let mut remaining = theirs.clone();
        for table in ours.compaction_only_tables() {
            let Some(sources) = self.compactions.get(&table) else {
                continue;
            };
            if theirs.altered_tables.contains(&table)
                || theirs.dropped_tables.contains(&table)
                || (theirs.deleted_from_tables.contains(&table)
                    && (theirs.deletes_untargeted_files
                        || !sources.is_disjoint(&theirs.deleted_data_file_ids)))
            {
                return true;
            }
            // Every source still exists at this premise. An intervening
            // compaction therefore consumed other files, and deletes above were disjoint.
            remaining.merge_adjacent_tables.remove(&table);
            remaining.rewrite_delete_tables.remove(&table);
            remaining.compacted_tables.remove(&table);
            remaining.inline_flush_tables.remove(&table);
            remaining.deleted_from_tables.remove(&table);
            remaining.file_delete_tables.remove(&table);
            remaining.inlined_delete_tables.remove(&table);
        }
        crate::transaction::operations::conflicts(ours, &remaining)
    }
}
