//! Dumps for the catalog entity tables: `ducklake_schema`,
//! `ducklake_table`, `ducklake_view`, and `ducklake_column`.

use std::ffi::c_char;

use super::{conversion::dump_row, free_rows};

/// One `ducklake_schema` row, as the metadata cursors page it.
#[repr(C)]
pub struct MoraineSchemaRow {
    /// `schema_id`.
    pub schema_id: u64,
    /// `schema_uuid`, owned.
    pub schema_uuid: *mut c_char,
    /// `begin_snapshot`.
    pub begin_snapshot: u64,
    /// Whether `end_snapshot` is present (`false` for a live/current row).
    pub has_end_snapshot: bool,
    /// `end_snapshot`, valid iff `has_end_snapshot`.
    pub end_snapshot: u64,
    /// `schema_name`, owned.
    pub schema_name: *mut c_char,
    /// `path`, owned.
    pub path: *mut c_char,
    /// `path_is_relative`.
    pub path_is_relative: bool,
    /// Whether `parent_schema_id` is present (`false` at the top level).
    pub has_parent_schema_id: bool,
    /// `parent_schema_id`, valid iff `has_parent_schema_id`.
    pub parent_schema_id: u64,
}

dump_row! {
    moraine::ffi_support::SchemaRecord => MoraineSchemaRow {
        values { schema_id, begin_snapshot, path_is_relative }
        optional { end_snapshot => has_end_snapshot, parent_schema_id => has_parent_schema_id }
        strings { schema_uuid, schema_name, path }
        optional_strings {}
    }
}

/// Frees a page of rows a metadata cursor returned.
///
/// # Safety
///
/// `items`/`len` must be exactly the pair one cursor call wrote, not yet
/// freed.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn moraine_dump_schemas_free(items: *mut MoraineSchemaRow, len: usize) {
    // SAFETY: forwarded caller contract.
    unsafe {
        free_rows(items, len);
    }
}

/// One `ducklake_table` row, as the metadata cursors page it.
/// `next_column_id` is moraine-internal field-id bookkeeping, not a
/// DuckLake column, and is not carried here.
#[repr(C)]
pub struct MoraineTableRow {
    /// `table_id`.
    pub table_id: u64,
    /// `table_uuid`, owned.
    pub table_uuid: *mut c_char,
    /// `begin_snapshot`.
    pub begin_snapshot: u64,
    /// Whether `end_snapshot` is present.
    pub has_end_snapshot: bool,
    /// `end_snapshot`, valid iff `has_end_snapshot`.
    pub end_snapshot: u64,
    /// `schema_id`.
    pub schema_id: u64,
    /// `table_name`, owned.
    pub table_name: *mut c_char,
    /// `path`, owned.
    pub path: *mut c_char,
    /// `path_is_relative`.
    pub path_is_relative: bool,
}

dump_row! {
    moraine::ffi_support::TableRecord => MoraineTableRow {
        values { table_id, begin_snapshot, schema_id, path_is_relative }
        optional { end_snapshot => has_end_snapshot }
        strings { table_uuid, table_name, path }
        optional_strings {}
    }
}

/// Frees a page of rows a metadata cursor returned.
///
/// # Safety
///
/// `items`/`len` must be exactly the pair one cursor call wrote, not yet
/// freed.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn moraine_dump_tables_free(items: *mut MoraineTableRow, len: usize) {
    // SAFETY: forwarded caller contract.
    unsafe {
        free_rows(items, len);
    }
}

/// One `ducklake_view` row, as the metadata cursors page it.
#[repr(C)]
pub struct MoraineViewRow {
    /// `view_id`.
    pub view_id: u64,
    /// `view_uuid`, owned.
    pub view_uuid: *mut c_char,
    /// `begin_snapshot`.
    pub begin_snapshot: u64,
    /// Whether `end_snapshot` is present.
    pub has_end_snapshot: bool,
    /// `end_snapshot`, valid iff `has_end_snapshot`.
    pub end_snapshot: u64,
    /// `schema_id`.
    pub schema_id: u64,
    /// `view_name`, owned.
    pub view_name: *mut c_char,
    /// `dialect`, owned.
    pub dialect: *mut c_char,
    /// `sql`, owned.
    pub sql: *mut c_char,
    /// `column_aliases`, owned, null if absent.
    pub column_aliases: *mut c_char,
}

dump_row! {
    moraine::ffi_support::ViewRecord => MoraineViewRow {
        values { view_id, begin_snapshot, schema_id }
        optional { end_snapshot => has_end_snapshot }
        strings { view_uuid, view_name, dialect, sql }
        optional_strings { column_aliases }
    }
}

/// Frees a page of rows a metadata cursor returned.
///
/// # Safety
///
/// `items`/`len` must be exactly the pair one cursor call wrote, not yet
/// freed.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn moraine_dump_views_free(items: *mut MoraineViewRow, len: usize) {
    // SAFETY: forwarded caller contract.
    unsafe {
        free_rows(items, len);
    }
}

/// One `ducklake_column` row, as the metadata cursors page it.
/// Column tags (`ducklake_column_tag`) are a separate table, not a
/// column, and are not carried here.
#[repr(C)]
pub struct MoraineColumnRow {
    /// `column_id`.
    pub column_id: u64,
    /// `begin_snapshot`.
    pub begin_snapshot: u64,
    /// Whether `end_snapshot` is present.
    pub has_end_snapshot: bool,
    /// `end_snapshot`, valid iff `has_end_snapshot`.
    pub end_snapshot: u64,
    /// `table_id`.
    pub table_id: u64,
    /// `column_order`.
    pub column_order: u64,
    /// `column_name`, owned.
    pub column_name: *mut c_char,
    /// `column_type`, owned.
    pub column_type: *mut c_char,
    /// `initial_default`, owned, null if absent.
    pub initial_default: *mut c_char,
    /// `default_value`, owned, null if absent.
    pub default_value: *mut c_char,
    /// `nulls_allowed`.
    pub nulls_allowed: bool,
    /// Whether `parent_column` is present.
    pub has_parent_column: bool,
    /// `parent_column`, valid iff `has_parent_column`.
    pub parent_column: u64,
    /// `default_value_type`, owned, null if absent.
    pub default_value_type: *mut c_char,
    /// `default_value_dialect`, owned, null if absent.
    pub default_value_dialect: *mut c_char,
}

dump_row! {
    moraine::ffi_support::ColumnRecord => MoraineColumnRow {
        values { column_id, begin_snapshot, table_id, column_order, nulls_allowed }
        optional { end_snapshot => has_end_snapshot, parent_column => has_parent_column }
        strings { column_name, column_type }
        optional_strings {
            initial_default,
            default_value,
            default_value_type,
            default_value_dialect,
        }
    }
}

/// Frees a page of rows a metadata cursor returned.
///
/// # Safety
///
/// `items`/`len` must be exactly the pair one cursor call wrote, not yet
/// freed.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn moraine_dump_columns_free(items: *mut MoraineColumnRow, len: usize) {
    // SAFETY: forwarded caller contract.
    unsafe {
        free_rows(items, len);
    }
}
