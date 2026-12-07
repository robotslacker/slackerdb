//! Dumps for the statistics tables: `ducklake_table_stats`,
//! `ducklake_table_column_stats`, and `ducklake_file_column_stats`.

use std::ffi::c_char;

use super::{conversion::dump_row, free_rows};

/// One `ducklake_table_stats` row, as the metadata
/// cursors page it. Unversioned — no lifecycle columns.
#[repr(C)]
pub struct MoraineTableStatsRow {
    /// `table_id`.
    pub table_id: u64,
    /// `record_count`.
    pub record_count: u64,
    /// `next_row_id`.
    pub next_row_id: u64,
    /// `file_size_bytes`.
    pub file_size_bytes: u64,
}

dump_row! {
    moraine::ffi_support::TableStatsRecord => MoraineTableStatsRow {
        values { table_id, record_count, next_row_id, file_size_bytes }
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
pub unsafe extern "C" fn moraine_dump_table_stats_free(
    items: *mut MoraineTableStatsRow,
    len: usize,
) {
    // SAFETY: forwarded caller contract.
    unsafe {
        free_rows(items, len);
    }
}

/// One `ducklake_table_column_stats` row, as the metadata
/// cursors page it. Unversioned.
#[repr(C)]
pub struct MoraineTableColumnStatsRow {
    /// `table_id`.
    pub table_id: u64,
    /// `column_id`.
    pub column_id: u64,
    /// Whether `contains_null` is present.
    pub has_contains_null: bool,
    /// `contains_null`, valid iff `has_contains_null`.
    pub contains_null: bool,
    /// Whether `contains_nan` is present.
    pub has_contains_nan: bool,
    /// `contains_nan`, valid iff `has_contains_nan`.
    pub contains_nan: bool,
    /// `min_value`, owned, null if absent.
    pub min_value: *mut c_char,
    /// `max_value`, owned, null if absent.
    pub max_value: *mut c_char,
    /// `extra_stats`, owned, null if absent.
    pub extra_stats: *mut c_char,
    /// Whether `min_is_exact` is present.
    pub has_min_is_exact: bool,
    /// `min_is_exact`, valid iff `has_min_is_exact`.
    pub min_is_exact: bool,
    /// Whether `max_is_exact` is present.
    pub has_max_is_exact: bool,
    /// `max_is_exact`, valid iff `has_max_is_exact`.
    pub max_is_exact: bool,
}

dump_row! {
    moraine::ffi_support::TableColumnStatsRecord => MoraineTableColumnStatsRow {
        values { table_id, column_id }
        optional {
            contains_null => has_contains_null,
            contains_nan => has_contains_nan,
            min_is_exact => has_min_is_exact,
            max_is_exact => has_max_is_exact,
        }
        strings {}
        optional_strings { min_value, max_value, extra_stats }
    }
}

/// Frees the array the metadata cursors page.
///
/// # Safety
///
/// `items`/`len` must be exactly the pair one cursor call wrote, not yet
/// freed.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn moraine_dump_table_column_stats_free(
    items: *mut MoraineTableColumnStatsRow,
    len: usize,
) {
    // SAFETY: forwarded caller contract.
    unsafe {
        free_rows(items, len);
    }
}

/// One `ducklake_file_column_stats` row, as the metadata
/// cursors page it. Unversioned. Variant stats
/// (`ducklake_file_variant_stats`) are a separate table and not carried
/// here.
#[repr(C)]
pub struct MoraineFileColumnStatsRow {
    /// `data_file_id`.
    pub data_file_id: u64,
    /// `table_id`.
    pub table_id: u64,
    /// `column_id`.
    pub column_id: u64,
    /// `column_size_bytes`.
    pub column_size_bytes: u64,
    /// Whether `value_count` is present.
    pub has_value_count: bool,
    /// `value_count`, valid iff `has_value_count`.
    pub value_count: u64,
    /// Whether `null_count` is present.
    pub has_null_count: bool,
    /// `null_count`, valid iff `has_null_count`.
    pub null_count: u64,
    /// `min_value`, owned, null if absent.
    pub min_value: *mut c_char,
    /// `max_value`, owned, null if absent.
    pub max_value: *mut c_char,
    /// Whether `contains_nan` is present.
    pub has_contains_nan: bool,
    /// `contains_nan`, valid iff `has_contains_nan`.
    pub contains_nan: bool,
    /// `extra_stats`, owned, null if absent.
    pub extra_stats: *mut c_char,
    /// Whether `min_is_exact` is present.
    pub has_min_is_exact: bool,
    /// `min_is_exact`, valid iff `has_min_is_exact`.
    pub min_is_exact: bool,
    /// Whether `max_is_exact` is present.
    pub has_max_is_exact: bool,
    /// `max_is_exact`, valid iff `has_max_is_exact`.
    pub max_is_exact: bool,
}

dump_row! {
    moraine::ffi_support::FileColumnStatsRecord => MoraineFileColumnStatsRow {
        values { data_file_id, table_id, column_id, column_size_bytes }
        optional {
            value_count => has_value_count,
            null_count => has_null_count,
            contains_nan => has_contains_nan,
            min_is_exact => has_min_is_exact,
            max_is_exact => has_max_is_exact,
        }
        strings {}
        optional_strings { min_value, max_value, extra_stats }
    }
}

/// Frees the array the metadata cursors page.
///
/// # Safety
///
/// `items`/`len` must be exactly the pair one cursor call wrote, not yet
/// freed.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn moraine_dump_file_column_stats_free(
    items: *mut MoraineFileColumnStatsRow,
    len: usize,
) {
    // SAFETY: forwarded caller contract.
    unsafe {
        free_rows(items, len);
    }
}

/// One `ducklake_file_variant_stats` row, as the metadata
/// cursors page it — flattened from the embedded
/// entries of the column's statistics record.
#[repr(C)]
pub struct MoraineFileVariantStatsRow {
    /// `data_file_id`.
    pub data_file_id: u64,
    /// `table_id`.
    pub table_id: u64,
    /// `column_id`.
    pub column_id: u64,
    /// `variant_path`, owned.
    pub variant_path: *mut c_char,
    /// `shredded_type`, owned.
    pub shredded_type: *mut c_char,
    /// `column_size_bytes`.
    pub column_size_bytes: u64,
    /// Whether `value_count` is present.
    pub has_value_count: bool,
    /// `value_count`, valid iff `has_value_count`.
    pub value_count: u64,
    /// Whether `null_count` is present.
    pub has_null_count: bool,
    /// `null_count`, valid iff `has_null_count`.
    pub null_count: u64,
    /// `min_value`, owned, null if absent.
    pub min_value: *mut c_char,
    /// `max_value`, owned, null if absent.
    pub max_value: *mut c_char,
    /// Whether `contains_nan` is present.
    pub has_contains_nan: bool,
    /// `contains_nan`, valid iff `has_contains_nan`.
    pub contains_nan: bool,
    /// `extra_stats`, owned, null if absent.
    pub extra_stats: *mut c_char,
}

dump_row! {
    moraine::ffi_support::FileVariantStatsRow => MoraineFileVariantStatsRow {
        values { data_file_id, table_id, column_id, column_size_bytes }
        optional {
            value_count => has_value_count,
            null_count => has_null_count,
            contains_nan => has_contains_nan,
        }
        strings { variant_path, shredded_type }
        optional_strings { min_value, max_value, extra_stats }
    }
}

/// Frees the array the metadata cursors page.
///
/// # Safety
///
/// `items`/`len` must be exactly the pair one cursor call wrote, not yet
/// freed.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn moraine_dump_file_variant_stats_free(
    items: *mut MoraineFileVariantStatsRow,
    len: usize,
) {
    // SAFETY: forwarded caller contract.
    unsafe {
        free_rows(items, len);
    }
}
