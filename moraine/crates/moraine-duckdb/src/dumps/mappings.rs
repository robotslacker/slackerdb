//! Dumps for the column-mapping tables: `ducklake_column_mapping` and
//! `ducklake_name_mapping`.

use std::ffi::c_char;

use super::{conversion::dump_row, free_rows};

/// One `ducklake_column_mapping` row, as the metadata
/// cursors page it.
#[repr(C)]
pub struct MoraineColumnMappingRow {
    /// `mapping_id`.
    pub mapping_id: u64,
    /// `table_id`.
    pub table_id: u64,
    /// `type`, owned.
    pub map_type: *mut c_char,
}

dump_row! {
    moraine::ffi_support::MappingRecord => MoraineColumnMappingRow {
        values { mapping_id, table_id }
        optional {}
        strings { map_type }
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
pub unsafe extern "C" fn moraine_dump_column_mappings_free(
    items: *mut MoraineColumnMappingRow,
    len: usize,
) {
    // SAFETY: forwarded caller contract.
    unsafe {
        free_rows(items, len);
    }
}

/// One `ducklake_name_mapping` row, as the metadata
/// cursors page it.
#[repr(C)]
pub struct MoraineNameMappingRow {
    /// `mapping_id`.
    pub mapping_id: u64,
    /// `column_id`: the row's 0-based ordinal within its mapping.
    pub column_id: u64,
    /// `source_name`, owned.
    pub source_name: *mut c_char,
    /// `target_field_id`.
    pub target_field_id: u64,
    /// Whether `parent_column` is present.
    pub has_parent_column: bool,
    /// `parent_column`, valid iff `has_parent_column`.
    pub parent_column: u64,
    /// `is_partition`.
    pub is_partition: bool,
}

dump_row! {
    moraine::ffi_support::NameMappingRow => MoraineNameMappingRow {
        values { mapping_id, column_id, target_field_id, is_partition }
        optional { parent_column => has_parent_column }
        strings { source_name }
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
pub unsafe extern "C" fn moraine_dump_name_mappings_free(
    items: *mut MoraineNameMappingRow,
    len: usize,
) {
    // SAFETY: forwarded caller contract.
    unsafe {
        free_rows(items, len);
    }
}
