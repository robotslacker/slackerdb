//! Owned change-feed pages crossing the C boundary.

use std::{ffi::c_void, ptr, sync::Mutex};

use moraine::ffi_support::metadata_cursor::{FileChange, FileChangeCursor, FileChangeKind};

use super::MoraineMetadataCursor;
use crate::{
    abi::{borrow, free_array, guard, guard_into, write_reserved_array},
    dumps::{DumpRow, MoraineDataFileRow, MoraineDeleteFileRow, convert_rows},
    error::{AbiError, MoraineError, codes},
    inline::MoraineInlineFileDeleteRow,
    runtime::{MoraineCatalogHandle, MoraineInterruptProbe},
};

/// One file-level change and its independently owned masks.
#[repr(C)]
pub struct MoraineFileChangeRow {
    /// Registered data file; non-null in a successful result.
    pub data: *mut MoraineDataFileRow,
    /// Applied delete file, or null.
    pub delete_file: *mut MoraineDeleteFileRow,
    /// Previous delete file, or null.
    pub previous_delete: *mut MoraineDeleteFileRow,
    /// Snapshot attributed to the event.
    pub snapshot_id: u64,
    /// The event ends the entire data file.
    pub file_deleted: bool,
    /// Whether an embedded insertion lower bound is present.
    pub has_snapshot_filter_min: bool,
    /// Inclusive embedded insertion lower bound.
    pub snapshot_filter_min: u64,
    /// Whether an embedded insertion upper bound is present.
    pub has_snapshot_filter_max: bool,
    /// Inclusive embedded insertion upper bound.
    pub snapshot_filter_max: u64,
    /// Owned excluded rewrite snapshots.
    pub excluded: *mut u64,
    /// Number of excluded snapshots.
    pub excluded_len: usize,
    /// Owned inline row deletion masks.
    pub inlined: *mut MoraineInlineFileDeleteRow,
    /// Number of inline masks.
    pub inlined_len: usize,
}

impl MoraineFileChangeRow {
    fn empty() -> Self {
        Self {
            data: ptr::null_mut(),
            delete_file: ptr::null_mut(),
            previous_delete: ptr::null_mut(),
            snapshot_id: 0,
            file_deleted: false,
            has_snapshot_filter_min: false,
            snapshot_filter_min: 0,
            has_snapshot_filter_max: false,
            snapshot_filter_max: 0,
            excluded: ptr::null_mut(),
            excluded_len: 0,
            inlined: ptr::null_mut(),
            inlined_len: 0,
        }
    }
}

struct PendingChange(MoraineFileChangeRow);
impl Drop for PendingChange {
    fn drop(&mut self) {
        // SAFETY: this guard owns every non-null field, including partially converted
        // rows.
        unsafe {
            self.0.release();
        }
    }
}

// SAFETY: each nested row and slice is allocated once and released by the
// matching owner.
unsafe impl DumpRow for MoraineFileChangeRow {
    type Record = FileChange;

    fn memory_bytes(record: &FileChange) -> u64 {
        (std::mem::size_of::<Self>() as u64)
            .saturating_add(MoraineDataFileRow::memory_bytes(&record.data))
            .saturating_add(
                record
                    .delete
                    .as_ref()
                    .map_or(0, MoraineDeleteFileRow::memory_bytes),
            )
            .saturating_add(
                record
                    .previous_delete
                    .as_ref()
                    .map_or(0, MoraineDeleteFileRow::memory_bytes),
            )
            .saturating_add((record.snapshot_filter_excluded.len() as u64).saturating_mul(8))
            .saturating_add((record.inlined_deletions.len() as u64).saturating_mul(24))
            .saturating_add(128)
    }

    fn convert(record: FileChange) -> Result<Self, AbiError> {
        let mut row = PendingChange(Self::empty());
        let file_id = record.data.data_file_id;
        row.0.data = Box::into_raw(Box::new(MoraineDataFileRow::convert(record.data)?));
        if let Some(delete) = record.delete {
            row.0.delete_file = Box::into_raw(Box::new(MoraineDeleteFileRow::convert(delete)?));
        }
        if let Some(previous) = record.previous_delete {
            row.0.previous_delete =
                Box::into_raw(Box::new(MoraineDeleteFileRow::convert(previous)?));
        }
        row.0.snapshot_id = record.snapshot_id;
        row.0.file_deleted = record.file_deleted;
        row.0.has_snapshot_filter_min = record.snapshot_filter_min.is_some();
        row.0.snapshot_filter_min = record.snapshot_filter_min.unwrap_or_default();
        row.0.has_snapshot_filter_max = record.snapshot_filter_max.is_some();
        row.0.snapshot_filter_max = record.snapshot_filter_max.unwrap_or_default();
        row.0.excluded_len = record.snapshot_filter_excluded.len();
        row.0.excluded =
            Box::into_raw(record.snapshot_filter_excluded.into_boxed_slice()).cast::<u64>();
        let inline: Vec<_> = record
            .inlined_deletions
            .into_iter()
            .map(|(row_id, begin_snapshot)| MoraineInlineFileDeleteRow {
                file_id,
                row_id,
                begin_snapshot,
            })
            .collect();
        row.0.inlined_len = inline.len();
        row.0.inlined =
            Box::into_raw(inline.into_boxed_slice()).cast::<MoraineInlineFileDeleteRow>();
        Ok(std::mem::replace(&mut row.0, Self::empty()))
    }

    unsafe fn release(&mut self) {
        // SAFETY: fields come from convert, or remain null after a partial conversion.
        unsafe {
            release_row(self.data);
            release_row(self.delete_file);
            release_row(self.previous_delete);
            if !self.excluded.is_null() {
                drop(Box::from_raw(ptr::slice_from_raw_parts_mut(
                    self.excluded,
                    self.excluded_len,
                )));
            }
            if !self.inlined.is_null() {
                drop(Box::from_raw(ptr::slice_from_raw_parts_mut(
                    self.inlined,
                    self.inlined_len,
                )));
            }
        }
    }
}

/// # Safety
/// `row` is null or an unreleased Box of a successfully converted row.
unsafe fn release_row<Row: DumpRow>(row: *mut Row) {
    if !row.is_null() {
        // SAFETY: the caller transfers the Box and its nested resources once.
        let mut row = unsafe { Box::from_raw(row) };
        // SAFETY: conversion initialized this row's independently owned resources.
        unsafe {
            row.release();
        }
    }
}

/// A change-feed scan over a pinned metadata cursor.
pub struct MoraineFileChangeCursor {
    cursor: Mutex<Option<FileChangeCursor>>,
    handle: MoraineCatalogHandle,
}

/// Converts a metadata cursor into a change scan; the input remains freeable
/// but unreadable. `kind` is 0 for insertions and 1 for deletions.
///
/// # Safety
/// The cursor must be live; output, probe, and error follow the metadata cursor
/// contract.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn moraine_file_changes_open(
    cursor: *mut MoraineMetadataCursor,
    kind: i32,
    start: u64,
    end: u64,
    include_inline: bool,
    out: *mut *mut MoraineFileChangeCursor,
    probe: MoraineInterruptProbe,
    probe_ctx: *mut c_void,
    err: *mut MoraineError,
) -> i32 {
    let attempt = || {
        if cursor.is_null() || out.is_null() {
            return Err(AbiError::invalid_argument(
                "null file-change cursor argument",
            ));
        }
        let kind = match kind {
            0 => FileChangeKind::Insertions,
            1 => FileChangeKind::Deletions,
            _ => return Err(AbiError::invalid_argument("unknown file-change kind")),
        };
        // SAFETY: the caller supplies a live cursor.
        let owned = unsafe { borrow(cursor, "cursor") }?;
        let cursor = owned
            .cursor
            .lock()
            .map_err(|_| AbiError::new(codes::INTERNAL, "metadata cursor poisoned"))?
            .take()
            .ok_or_else(|| AbiError::invalid_argument("metadata cursor failed previously"))?;
        // SAFETY: the caller supplies the probe's callback and context lifetime.
        let cursor = unsafe {
            owned.handle.block_on_cancellable(
                probe,
                probe_ctx,
                FileChangeCursor::from_metadata_cursor(cursor, kind, start, end, include_inline),
            )
        }?;
        Ok(Box::new(MoraineFileChangeCursor {
            cursor: Mutex::new(Some(cursor)),
            handle: owned
                .handle
                .read_alias(owned.handle.catalog.reads().clone()),
        }))
    };
    // SAFETY: `err` and `out` validity is this function's own safety contract.
    unsafe { guard_into(err, out, || attempt().map(Box::into_raw)) }
}

/// Returns a bounded page of owned file changes; cancellation makes the cursor
/// unreadable.
///
/// # Safety
/// The cursor must be live; outputs, probe, and error follow the metadata
/// cursor contract.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn moraine_file_changes_next(
    cursor: *mut MoraineFileChangeCursor,
    out_items: *mut *mut MoraineFileChangeRow,
    out_len: *mut usize,
    probe: MoraineInterruptProbe,
    probe_ctx: *mut c_void,
    err: *mut MoraineError,
) -> i32 {
    let attempt = || {
        if cursor.is_null() || out_items.is_null() || out_len.is_null() {
            return Err(AbiError::invalid_argument("null file-change page argument"));
        }
        // SAFETY: the caller supplies a live cursor.
        let owned = unsafe { borrow(cursor, "cursor") }?;
        let mut held = owned
            .cursor
            .lock()
            .map_err(|_| AbiError::new(codes::INTERNAL, "file-change cursor poisoned"))?;
        let mut cursor = held
            .take()
            .ok_or_else(|| AbiError::invalid_argument("file-change cursor failed previously"))?;
        // SAFETY: the caller supplies the probe's callback and context lifetime.
        let page = unsafe {
            owned
                .handle
                .block_on_cancellable(probe, probe_ctx, cursor.next_page())
        }?;
        let _retained = page.retained_memory().to_vec();
        let rows = convert_rows::<MoraineFileChangeRow>(page.records)?;
        *held = Some(cursor);
        Ok(rows)
    };
    // SAFETY: the caller supplies a writable error slot if non-null.
    match unsafe { guard(err, attempt) } {
        Ok((rows, memory)) => {
            // SAFETY: outputs are checked non-null and writable by contract.
            unsafe {
                write_reserved_array(rows, memory, out_items, out_len);
            }
            codes::OK
        }
        Err(code) => code,
    }
}

/// Releases an owned file-change page; null is a no-op.
///
/// # Safety
/// The pointer and length must be an unreleased result from
/// `moraine_file_changes_next`.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn moraine_file_changes_free(items: *mut MoraineFileChangeRow, len: usize) {
    let _ = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        // SAFETY: the caller transfers the page and its nested resources once.
        unsafe {
            free_array(items, len, |row| row.release());
        }
    }));
}

/// Releases a change cursor; null is a no-op.
///
/// # Safety
/// The pointer must be an unreleased result from `moraine_file_changes_open`.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn moraine_file_changes_close(cursor: *mut MoraineFileChangeCursor) {
    let _ = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        if !cursor.is_null() {
            // SAFETY: the caller transfers the cursor allocation once.
            drop(unsafe { Box::from_raw(cursor) });
        }
    }));
}
