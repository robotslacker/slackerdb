//! Dumps for the tag tables: `ducklake_tag` and `ducklake_column_tag`.

use std::ffi::c_char;

use super::{conversion::dump_row, free_rows};

/// One `ducklake_tag` row, as the metadata cursors page it —
/// flattened from the object's container record; ended entries included,
/// lifecycle carried verbatim.
#[repr(C)]
pub struct MoraineTagRow {
    /// `object_id`.
    pub object_id: u64,
    /// `begin_snapshot`.
    pub begin_snapshot: u64,
    /// Whether `end_snapshot` is present.
    pub has_end_snapshot: bool,
    /// `end_snapshot`, valid iff `has_end_snapshot`.
    pub end_snapshot: u64,
    /// `key`, owned.
    pub key: *mut c_char,
    /// `value`, owned.
    pub value: *mut c_char,
}

dump_row! {
    moraine::ffi_support::TagRow => MoraineTagRow {
        values { object_id, begin_snapshot }
        optional { end_snapshot => has_end_snapshot }
        strings { key, value }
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
pub unsafe extern "C" fn moraine_dump_tags_free(items: *mut MoraineTagRow, len: usize) {
    // SAFETY: forwarded caller contract.
    unsafe {
        free_rows(items, len);
    }
}

/// One `ducklake_column_tag` row, as the metadata
/// cursors page it — flattened from the column's latest
/// record (a version transition carries entries forward, so only the
/// latest record's set is emitted).
#[repr(C)]
pub struct MoraineColumnTagRow {
    /// `table_id`.
    pub table_id: u64,
    /// `column_id`.
    pub column_id: u64,
    /// `begin_snapshot`.
    pub begin_snapshot: u64,
    /// Whether `end_snapshot` is present.
    pub has_end_snapshot: bool,
    /// `end_snapshot`, valid iff `has_end_snapshot`.
    pub end_snapshot: u64,
    /// `key`, owned.
    pub key: *mut c_char,
    /// `value`, owned.
    pub value: *mut c_char,
}

dump_row! {
    moraine::ffi_support::ColumnTagRow => MoraineColumnTagRow {
        values { table_id, column_id, begin_snapshot }
        optional { end_snapshot => has_end_snapshot }
        strings { key, value }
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
pub unsafe extern "C" fn moraine_dump_column_tags_free(
    items: *mut MoraineColumnTagRow,
    len: usize,
) {
    // SAFETY: forwarded caller contract.
    unsafe {
        free_rows(items, len);
    }
}

/// One `ducklake_view_column_tag` row, as the metadata
/// cursors page it — flattened from the view's latest
/// record, as column tags are from their column's.
#[repr(C)]
pub struct MoraineViewColumnTagRow {
    /// `view_id`.
    pub view_id: u64,
    /// `column_name`, owned. A view's columns are named rather than given
    /// ids, so the name is the key within the view.
    pub column_name: *mut c_char,
    /// `begin_snapshot`.
    pub begin_snapshot: u64,
    /// Whether `end_snapshot` is present.
    pub has_end_snapshot: bool,
    /// `end_snapshot`, valid iff `has_end_snapshot`.
    pub end_snapshot: u64,
    /// `key`, owned.
    pub key: *mut c_char,
    /// `value`, owned.
    pub value: *mut c_char,
}

dump_row! {
    moraine::ffi_support::ViewColumnTagRow => MoraineViewColumnTagRow {
        values { view_id, begin_snapshot }
        optional { end_snapshot => has_end_snapshot }
        strings { column_name, key, value }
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
pub unsafe extern "C" fn moraine_dump_view_column_tags_free(
    items: *mut MoraineViewColumnTagRow,
    len: usize,
) {
    // SAFETY: forwarded caller contract.
    unsafe {
        free_rows(items, len);
    }
}
