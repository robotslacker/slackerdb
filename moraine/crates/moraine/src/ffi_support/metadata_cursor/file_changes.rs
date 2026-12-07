//! Snapshot-window selection for Parquet insertion and deletion scans.

use std::{
    collections::{BTreeMap, BTreeSet},
    sync::Arc,
};

use super::{MetadataCursor, MetadataPage, PAGE_BYTES, PAGE_RECORDS};
use crate::{
    Error, MemoryReservation, ReadOnlyCatalog, Result,
    ffi_support::{DataFileRecord, DeleteFileRecord, staged::TableKind},
    store::read::EntityRecord,
    transaction::operations::ChangeSet,
};

/// The rows a Parquet change scan reconstructs.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum FileChangeKind {
    /// Rows inserted during the inclusive snapshot interval.
    Insertions,
    /// Rows deleted during the inclusive snapshot interval.
    Deletions,
}

/// A file and its masks for one insertion or deletion scan.
pub struct FileChange {
    /// Registered data file, including ended files needed for history.
    pub data: DataFileRecord,
    /// Delete file applied by this scan, when present.
    pub delete: Option<DeleteFileRecord>,
    /// Earlier delete mask whose rows must not be reported again.
    pub previous_delete: Option<DeleteFileRecord>,
    /// Snapshot attributed to this file-level event.
    pub snapshot_id: u64,
    /// The event ends the entire data file.
    pub file_deleted: bool,
    /// Inclusive lower bound for embedded insertion snapshots.
    pub snapshot_filter_min: Option<u64>,
    /// Inclusive upper bound for embedded insertion snapshots.
    pub snapshot_filter_max: Option<u64>,
    /// Rewrite snapshots excluded from inserted rows.
    pub snapshot_filter_excluded: Vec<u64>,
    /// Inline deletions as `(row_position, deletion_snapshot)`.
    pub inlined_deletions: Vec<(u64, u64)>,
}

type DeleteRecords = BTreeMap<u64, Vec<(DeleteFileRecord, Arc<MemoryReservation>)>>;
type InlineRecords = BTreeMap<u64, Vec<(u64, u64)>>;

struct PendingData {
    data: Arc<DataFileRecord>,
    memory: MemoryReservation,
    next_delete: usize,
    terminal_emitted: bool,
}

#[derive(Clone, Copy)]
enum Event {
    Insertion,
    Partial(usize),
    Whole,
    Inline(u64),
}

/// A bounded change scan over one table at a fixed catalog read point.
pub struct FileChangeCursor {
    files: MetadataCursor,
    kind: FileChangeKind,
    start: u64,
    end: u64,
    deletes: DeleteRecords,
    rewrites: BTreeSet<u64>,
    inline: InlineRecords,
    _auxiliary_memory: MemoryReservation,
    pending: Option<PendingData>,
}

impl FileChangeCursor {
    /// Opens a table-scoped change scan with inclusive snapshot bounds.
    /// `include_inline` is false when local files already carry flushed masks.
    ///
    /// # Errors
    /// Returns an error for an unavailable end snapshot or failed metadata
    /// read.
    pub async fn open(
        catalog: &ReadOnlyCatalog,
        table_id: u64,
        kind: FileChangeKind,
        start: u64,
        end: u64,
        include_inline: bool,
    ) -> Result<Self> {
        let files =
            MetadataCursor::open(catalog, TableKind::DataFile, Some(table_id), None).await?;
        Self::from_metadata_cursor(files, kind, start, end, include_inline).await
    }

    /// Converts a table-scoped data-file cursor, preserving its authored
    /// overlay.
    ///
    /// # Errors
    /// Returns an error for the wrong cursor kind, unavailable snapshot, or
    /// read failure.
    pub async fn from_metadata_cursor(
        files: MetadataCursor,
        kind: FileChangeKind,
        start: u64,
        end: u64,
        include_inline: bool,
    ) -> Result<Self> {
        if files.table != TableKind::DataFile
            || files.selected_snapshot.is_some()
            || files.live_bound.is_some()
        {
            return Err(Error::Constraint(
                "file changes require an unfiltered data-file cursor".into(),
            ));
        }
        let table_id = files
            .table_id
            .ok_or_else(|| Error::Constraint("file changes require a table scope".into()))?;
        crate::transaction::commit::resolve_read_snapshot(
            files.scope.owned_read_handle().borrow(),
            Some(end),
        )
        .await?;
        let mut memory = MemoryReservation::reserve(0)?;
        let deletes = read_deletes(&files, table_id, end).await?;
        let rewrites = read_rewrites(&files, table_id, start, end, &mut memory).await?;
        let mut inline = InlineRecords::new();
        if include_inline && kind == FileChangeKind::Deletions {
            let rows = crate::ffi_support::inline::inline_file_deletes_in_range(
                &files.scope,
                table_id,
                0,
                end,
            )
            .await?;
            memory.resize(
                memory
                    .bytes()
                    .saturating_add((rows.len() as u64).saturating_mul(64)),
            )?;
            for (file, row, snapshot) in rows {
                inline.entry(file).or_default().push((row, snapshot));
            }
        }
        Ok(Self {
            files,
            kind,
            start,
            end,
            deletes,
            rewrites,
            inline,
            _auxiliary_memory: memory,
            pending: None,
        })
    }

    /// Reads a bounded page, retaining its working memory until the page is
    /// dropped.
    ///
    /// # Errors
    /// Returns an error for a failed read or exhausted working-memory budget.
    pub async fn next_page(&mut self) -> Result<MetadataPage<FileChange>> {
        let mut records = Vec::new();
        let mut memory = Vec::new();
        let mut bytes = 0_u64;
        if self.start > self.end {
            return Ok(MetadataPage { records, memory });
        }
        while records.len() < PAGE_RECORDS && bytes < PAGE_BYTES {
            let Some((record, allowance)) = self.next_record().await? else {
                break;
            };
            bytes = bytes.saturating_add(allowance.bytes());
            records.push(record);
            memory.push(Arc::new(allowance));
        }
        Ok(MetadataPage { records, memory })
    }

    async fn next_record(&mut self) -> Result<Option<(FileChange, MemoryReservation)>> {
        loop {
            let mut pending = if let Some(pending) = self.pending.take() {
                pending
            } else {
                let Some((record, memory)) = self.files.next_entity().await? else {
                    return Ok(None);
                };
                let EntityRecord::File(data) = record else {
                    return Err(Error::Corruption(
                        "data-file cursor returned another entity".into(),
                    ));
                };
                PendingData {
                    data,
                    memory,
                    next_delete: 0,
                    terminal_emitted: false,
                }
            };
            if let Some(event) = self.next_event(&mut pending) {
                let result = self.materialize(&pending, event);
                self.pending = Some(pending);
                return result.map(Some);
            }
        }
    }

    fn whole_file_deleted(&self, data: &DataFileRecord) -> bool {
        data.end_snapshot.is_some_and(|end| {
            self.start <= end && end <= self.end && !self.rewrites.contains(&end)
        })
    }

    fn delete_records(&self, file: u64) -> &[(DeleteFileRecord, Arc<MemoryReservation>)] {
        self.deletes.get(&file).map_or(&[], Vec::as_slice)
    }

    fn inline_records(&self, file: u64) -> &[(u64, u64)] {
        self.inline.get(&file).map_or(&[], Vec::as_slice)
    }

    fn next_event(&self, pending: &mut PendingData) -> Option<Event> {
        let data = &pending.data;
        if self.kind == FileChangeKind::Insertions {
            if pending.terminal_emitted {
                return None;
            }
            pending.terminal_emitted = true;
            return (data.begin_snapshot <= self.end
                && (data.begin_snapshot >= self.start
                    || data.partial_max.is_some_and(|max| max >= self.start))
                && (data.partial_max.is_some() || !self.rewrites.contains(&data.begin_snapshot)))
            .then_some(Event::Insertion);
        }
        let inline_snapshot = self
            .inline_records(data.data_file_id)
            .iter()
            .filter_map(|&(_, snapshot)| (snapshot >= self.start).then_some(snapshot))
            .min();
        let deletes = self.delete_records(data.data_file_id);
        while pending.next_delete < deletes.len() {
            let index = pending.next_delete;
            pending.next_delete += 1;
            let delete = &deletes[index].0;
            if delete.begin_snapshot >= self.start
                || delete.partial_max.is_some_and(|max| max >= self.start)
                || (delete.partial_max.is_none() && data.partial_max.is_some())
                || inline_snapshot.is_some()
            {
                return Some(Event::Partial(index));
            }
        }
        if pending.terminal_emitted {
            return None;
        }
        pending.terminal_emitted = true;
        if self.whole_file_deleted(data) {
            return Some(Event::Whole);
        }
        if deletes.is_empty() {
            return inline_snapshot.map(Event::Inline);
        }
        None
    }

    fn materialize(
        &self,
        pending: &PendingData,
        event: Event,
    ) -> Result<(FileChange, MemoryReservation)> {
        let data = &pending.data;
        let deletes = self.delete_records(data.data_file_id);
        let delete = match event {
            Event::Insertion if data.partial_max.is_none() => deletes
                .iter()
                .find(|(row, _)| row.begin_snapshot == data.begin_snapshot),
            Event::Partial(index) => deletes.get(index),
            _ => None,
        };
        let previous = match event {
            Event::Partial(_) => deletes
                .iter()
                .rev()
                .find(|(row, _)| row.begin_snapshot < self.start),
            Event::Whole => deletes.iter().rev().find(|(row, _)| {
                data.end_snapshot
                    .is_some_and(|end| row.begin_snapshot <= end)
            }),
            _ => None,
        };
        let inline = self.inline_records(data.data_file_id);
        let bytes = pending
            .memory
            .bytes()
            .saturating_add(delete.map_or(0, |(_, memory)| memory.bytes()))
            .saturating_add(previous.map_or(0, |(_, memory)| memory.bytes()))
            .saturating_add((inline.len() as u64).saturating_mul(32))
            .saturating_add((self.rewrites.len() as u64).saturating_mul(16))
            .saturating_add(256);
        let memory = MemoryReservation::reserve(bytes)?;
        let insertion = matches!(event, Event::Insertion);
        let file_deleted = matches!(event, Event::Whole);
        let snapshot_id = match event {
            Event::Insertion => data.begin_snapshot,
            Event::Partial(index) => deletes[index].0.begin_snapshot,
            Event::Whole => data.end_snapshot.ok_or_else(|| {
                Error::Corruption("whole-file deletion has no end snapshot".into())
            })?,
            Event::Inline(snapshot) => snapshot,
        };
        let include_inline = !insertion && (file_deleted || !self.whole_file_deleted(data));
        Ok((
            FileChange {
                data: data.as_ref().clone(),
                delete: delete.map(|(row, _)| row.clone()),
                previous_delete: previous.map(|(row, _)| row.clone()),
                snapshot_id,
                file_deleted,
                snapshot_filter_min: (insertion
                    && data.partial_max.is_some()
                    && data.begin_snapshot < self.start)
                    .then_some(self.start),
                snapshot_filter_max: (insertion
                    && data.partial_max.is_some_and(|max| max > self.end))
                .then_some(self.end),
                snapshot_filter_excluded: if insertion {
                    data.partial_max.map_or_else(Vec::new, |max| {
                        self.rewrites
                            .range(data.begin_snapshot..)
                            .take_while(|snapshot| **snapshot <= max)
                            .copied()
                            .collect()
                    })
                } else {
                    Vec::new()
                },
                inlined_deletions: if include_inline {
                    inline
                        .iter()
                        .copied()
                        .filter(|&(_, snapshot)| file_deleted || snapshot >= self.start)
                        .collect()
                } else {
                    Vec::new()
                },
            },
            memory,
        ))
    }
}

async fn related(
    files: &MetadataCursor,
    kind: TableKind,
    table: Option<u64>,
    bound: Option<u64>,
) -> Result<MetadataCursor> {
    let mut cursor = MetadataCursor::open(&files.scope, kind, table, bound).await?;
    if let Some(overlay) = &files.overlay {
        cursor = cursor.with_overlay(overlay.clone());
    }
    Ok(cursor)
}

async fn read_deletes(files: &MetadataCursor, table: u64, end: u64) -> Result<DeleteRecords> {
    let mut cursor = related(files, TableKind::DeleteFile, Some(table), None).await?;
    let mut deletes = DeleteRecords::new();
    loop {
        let page = cursor.delete_files().await?;
        if page.records.is_empty() {
            break;
        }
        for (record, memory) in page.records.into_iter().zip(page.memory) {
            if record.begin_snapshot <= end {
                deletes
                    .entry(record.data_file_id)
                    .or_default()
                    .push((record, memory));
            }
        }
    }
    for entries in deletes.values_mut() {
        entries.sort_by_key(|(row, _)| (row.begin_snapshot, row.delete_file_id));
    }
    Ok(deletes)
}

async fn read_rewrites(
    files: &MetadataCursor,
    table: u64,
    start: u64,
    end: u64,
    memory: &mut MemoryReservation,
) -> Result<BTreeSet<u64>> {
    let mut cursor = related(files, TableKind::SnapshotChanges, None, Some(start)).await?;
    let mut rewrites = BTreeSet::new();
    loop {
        let page = cursor.snapshots().await?;
        if page.records.is_empty() {
            return Ok(rewrites);
        }
        for snapshot in page.records {
            if snapshot.snapshot_id > end {
                return Ok(rewrites);
            }
            if ChangeSet::parse(&snapshot.changes_made)
                .rewrite_delete_tables
                .contains(&table)
            {
                memory.resize(memory.bytes().saturating_add(64))?;
                rewrites.insert(snapshot.snapshot_id);
            }
        }
    }
}

#[cfg(test)]
mod tests;
