//! Dump for `ducklake_metadata`: the catalog options a store has stored.
//!
//! Options live outside the snapshot protocol — DuckLake writes them
//! within its metadata connection, minting no snapshot — so these rows
//! carry no lifecycle. They are simply what is set now.

use std::ffi::c_char;

use super::{conversion::dump_row, free_rows};

/// One `ducklake_metadata` row, as the metadata cursors page it.
#[repr(C)]
pub struct MoraineOptionRow {
    /// `key`, owned.
    pub key: *mut c_char,
    /// `value`, owned.
    pub value: *mut c_char,
    /// `scope`, owned, null for a global option.
    pub scope: *mut c_char,
    /// Whether `scope_id` is present.
    pub has_scope_id: bool,
    /// `scope_id`, valid iff `has_scope_id`.
    pub scope_id: u64,
}

dump_row! {
    moraine::ffi_support::OptionRow => MoraineOptionRow {
        values {}
        optional { scope_id => has_scope_id }
        strings { key, value }
        optional_strings { scope }
    }
}

/// Frees the array the metadata cursors page.
///
/// # Safety
///
/// `items`/`len` must be exactly the pair one cursor call wrote, not yet
/// freed.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn moraine_dump_options_free(items: *mut MoraineOptionRow, len: usize) {
    // SAFETY: forwarded caller contract.
    unsafe {
        free_rows(items, len);
    }
}
