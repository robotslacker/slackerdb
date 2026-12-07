//! Dumps for the snapshot tables: `ducklake_snapshot` (with its merged
//! `ducklake_snapshot_changes` columns) and `ducklake_schema_versions`.

use std::ffi::c_char;

use super::{conversion::dump_row, free_rows};

/// One `ducklake_snapshot`/`ducklake_snapshot_changes` row (merged), as the
/// metadata cursors page it. `next_deletion_id` is
/// moraine-internal gc-file counter bookkeeping, not a DuckLake column,
/// and is not carried here.
#[repr(C)]
pub struct MoraineSnapshotRow {
    /// `snapshot_id`.
    pub snapshot_id: u64,
    /// `snapshot_time`, microseconds since the Unix epoch (UTC).
    pub snapshot_time_micros: i64,
    /// `schema_version`.
    pub schema_version: u64,
    /// `next_catalog_id`.
    pub next_catalog_id: u64,
    /// `next_file_id`.
    pub next_file_id: u64,
    /// `changes_made`, owned.
    pub changes_made: *mut c_char,
    /// `author`, owned, null if absent.
    pub author: *mut c_char,
    /// `commit_message`, owned, null if absent.
    pub commit_message: *mut c_char,
    /// `commit_extra_info`, owned, null if absent.
    pub commit_extra_info: *mut c_char,
}

dump_row! {
    moraine::ffi_support::SnapshotRecord => MoraineSnapshotRow {
        values { snapshot_id, snapshot_time_micros, schema_version, next_catalog_id, next_file_id }
        optional {}
        strings { changes_made }
        optional_strings { author, commit_message, commit_extra_info }
    }
}

/// Frees a page of rows a metadata cursor returned.
///
/// # Safety
///
/// `items`/`len` must be exactly the pair one cursor call wrote, not yet
/// freed.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn moraine_dump_snapshots_free(items: *mut MoraineSnapshotRow, len: usize) {
    // SAFETY: forwarded caller contract.
    unsafe {
        free_rows(items, len);
    }
}

/// One `ducklake_schema_versions` row, as the metadata
/// cursors page it: DuckLake's per-table schema-change
/// history, flattened from the snapshot records it folds into (see
/// `moraine::ffi_support::SchemaVersionRow`).
#[repr(C)]
pub struct MoraineSchemaVersionRow {
    /// `begin_snapshot` — the snapshot the schema change landed in.
    pub begin_snapshot: u64,
    /// `schema_version` — that snapshot's schema version.
    pub schema_version: u64,
    /// `table_id` — the created-or-schema-altered table.
    pub table_id: u64,
}

dump_row! {
    moraine::ffi_support::SchemaVersionRow => MoraineSchemaVersionRow {
        values { begin_snapshot, schema_version, table_id }
        optional {}
        strings {}
        optional_strings {}
    }
}

/// Frees the array the metadata cursors page.
///
/// # Safety
///
/// `items`/`len` must be exactly the pair one cursor call wrote, not yet
/// freed.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn moraine_dump_schema_versions_free(
    items: *mut MoraineSchemaVersionRow,
    len: usize,
) {
    // SAFETY: forwarded caller contract.
    unsafe {
        free_rows(items, len);
    }
}
