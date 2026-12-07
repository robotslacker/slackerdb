//! The C ABI: `extern "C"` entry points the C++ shim calls into. Every
//! function here does the same four things, in order: null
//! checks, UTF-8 validation, a `catch_unwind`-guarded body that
//! `block_on`s into [`moraine`], and translation of the outcome into a
//! `(code, message)` pair (see [`crate::error`]).
//!
//! Two owned, opaque handle types cross the boundary as raw pointers:
//! [`MoraineCatalogHandle`] (one tokio runtime plus one open [`Catalog`]
//! per `ATTACH`) and [`MoraineSnapshotHandle`] (one fixed read scope per
//! `moraine_snapshot_scoped` call). Listing calls return
//! heap-allocated arrays of C descriptor structs; each has a paired
//! `_free` function that must be called exactly once.
//!
//! Read-only entry points also accept the borrowed catalog alias returned by
//! [`moraine_snapshot_read_handle`]. That alias must not be detached and must
//! not outlive its owning scoped snapshot.
//!
//! [`Catalog`]: moraine::Catalog

mod attach;
mod data_file_paths;
mod fault;
mod indexes;
mod lookup;
mod maintenance;
pub(crate) mod memory;
mod orphan_cleanup;
mod positions;
mod read_scope;
mod relocate;
mod row_scan;
mod s3_credentials;
mod snapshot;
mod wal_store;

#[cfg(test)]
mod tests;

mod checkpoints;

use std::{
    ffi::{CString, c_char},
    panic::{AssertUnwindSafe, catch_unwind},
    ptr,
};

pub use attach::*;
pub use checkpoints::*;
pub use data_file_paths::*;
pub use fault::*;
pub use indexes::*;
pub use lookup::*;
pub use maintenance::*;
pub use orphan_cleanup::*;
pub use positions::*;
pub use read_scope::*;
pub use relocate::*;
pub use row_scan::*;
pub use s3_credentials::*;
pub use snapshot::*;
pub use wal_store::*;

use crate::{
    error::{AbiError, INTERNAL_PANIC_MESSAGE, MoraineError, codes},
    runtime::{MoraineCatalogHandle, MoraineSnapshotHandle},
};

/// Runs `body`, containing any panic and turning both panics and `Err`
/// results into a `(code, message)` pair written to `err`.
///
/// # Safety
///
/// `err`, if non-null, must point to a valid, writable [`MoraineError`]
/// for the duration of this call.
pub(crate) unsafe fn guard<T>(
    err: *mut MoraineError,
    body: impl FnOnce() -> Result<T, AbiError>,
) -> Result<T, i32> {
    match catch_unwind(AssertUnwindSafe(body)) {
        Ok(Ok(value)) => Ok(value),
        Ok(Err(abi_err)) => {
            let code = abi_err.code;
            // SAFETY: `err` forwarded unchanged under this function's contract.
            unsafe {
                abi_err.write_into(err);
            }
            Err(code)
        }
        Err(_panic) => {
            // SAFETY: same as above.
            unsafe {
                AbiError::new(codes::INTERNAL, INTERNAL_PANIC_MESSAGE).write_into(err);
            }
            Err(codes::INTERNAL)
        }
    }
}

/// `pointer` as a shared reference; a null is an invalid argument named
/// `name`.
///
/// # Safety
///
/// `pointer`, if non-null, must be valid for reads for `'a`.
pub(crate) unsafe fn borrow<'a, T>(pointer: *const T, name: &str) -> Result<&'a T, AbiError> {
    // SAFETY: caller contract above, after the null check.
    unsafe { pointer.as_ref() }
        .ok_or_else(|| AbiError::invalid_argument(format!("`{name}` is null")))
}

/// `pointer` as an exclusive reference; a null is an invalid argument named
/// `name`.
///
/// # Safety
///
/// `pointer`, if non-null, must be valid for reads and writes for `'a` and
/// not aliased for its duration.
pub(crate) unsafe fn borrow_mut<'a, T>(pointer: *mut T, name: &str) -> Result<&'a mut T, AbiError> {
    // SAFETY: caller contract above, after the null check.
    unsafe { pointer.as_mut() }
        .ok_or_else(|| AbiError::invalid_argument(format!("`{name}` is null")))
}

/// `pointer`/`len` as a slice; a null pointer is valid only with a zero
/// length.
///
/// # Safety
///
/// `pointer`, if non-null, must point to `len` readable `T`s for `'a`.
pub(crate) unsafe fn borrow_slice<'a, T>(
    pointer: *const T,
    len: usize,
    name: &str,
) -> Result<&'a [T], AbiError> {
    if pointer.is_null() {
        if len != 0 {
            return Err(AbiError::invalid_argument(format!(
                "`{name}` is null but its length is nonzero"
            )));
        }
        return Ok(&[]);
    }
    // SAFETY: caller contract above.
    Ok(unsafe { std::slice::from_raw_parts(pointer, len) })
}

/// Runs `attempt` under [`guard`] and writes its value to `out`, which is
/// checked before any work.
///
/// # Safety
///
/// `out`, if non-null, must be writable; `err`, if non-null, must be a
/// valid, writable [`MoraineError`]. Both for the duration of this call.
pub(crate) unsafe fn guard_into<T>(
    err: *mut MoraineError,
    out: *mut T,
    attempt: impl FnOnce() -> Result<T, AbiError>,
) -> i32 {
    let checked = || {
        if out.is_null() {
            return Err(AbiError::invalid_argument("output pointer is null"));
        }
        attempt()
    };
    // SAFETY: `err` forwarded under this function's contract.
    match unsafe { guard(err, checked) } {
        Ok(value) => {
            // SAFETY: checked non-null above; writable by contract.
            unsafe { *out = value };
            codes::OK
        }
        Err(code) => code,
    }
}

/// Converts a Rust string to an owned [`CString`].
///
/// An embedded NUL byte is reported as [`codes::CORRUPTION`] rather than
/// panicking.
pub(crate) fn to_c_string(s: impl Into<Vec<u8>>) -> Result<CString, AbiError> {
    CString::new(s).map_err(|error| {
        AbiError::new(
            codes::CORRUPTION,
            format!(
                "catalog string contains an embedded NUL byte: {:?}",
                String::from_utf8_lossy(&error.into_vec())
            ),
        )
    })
}

/// Frees a C string previously minted via `CString::into_raw`, if
/// non-null.
///
/// # Safety
///
/// `ptr`, if non-null, must be a pointer previously returned by
/// `CString::into_raw` and not yet freed.
pub(crate) unsafe fn free_c_string(ptr: *mut c_char) {
    if ptr.is_null() {
        return;
    }
    // SAFETY: caller contract above.
    drop(unsafe { CString::from_raw(ptr) });
}

/// Transfers an admitted array to C; its paired free releases the allowance.
///
/// # Safety
/// The output pointers must be valid writable slots.
pub(crate) unsafe fn write_reserved_array<T>(
    items: Vec<T>,
    memory: moraine::MemoryReservation,
    out_items: *mut *mut T,
    out_len: *mut usize,
) {
    let mut boxed = items.into_boxed_slice();
    if !boxed.is_empty() {
        memory::retain(boxed.as_mut_ptr() as usize, memory);
    }
    let len = boxed.len();
    let pointer = Box::into_raw(boxed).cast::<T>();
    // SAFETY: caller provides valid output slots.
    unsafe {
        *out_items = pointer;
        *out_len = len;
    }
}

/// Reclaims an array written by [`write_reserved_array`], running `drop_elem`
/// on every element first (to release any owned C strings inside) before
/// dropping the backing allocation.
///
/// # Safety
///
/// `items`/`len` must be exactly the pointer and length written by a
/// matching [`write_reserved_array`] call, not yet freed.
pub(crate) unsafe fn free_array<T>(items: *mut T, len: usize, mut drop_elem: impl FnMut(&mut T)) {
    if items.is_null() {
        return;
    }
    // Remove the entry before the allocator can reuse this address.
    let _memory = memory::take(items as usize);
    // SAFETY: caller contract above.
    let slice = unsafe { std::slice::from_raw_parts_mut(items, len) };
    for elem in &mut *slice {
        drop_elem(elem);
    }
    let raw_slice = ptr::slice_from_raw_parts_mut(items, len);
    // SAFETY: reconstructs the exact `Box<[T]>` `write_reserved_array` produced.
    drop(unsafe { Box::from_raw(raw_slice) });
}

/// The shared shell of a snapshot list export: null-check the outputs,
/// borrow the snapshot, run `produce` under the panic/error guard, and write
/// the array (see [`write_reserved_array`] for the owned-first rule on
/// `produce`).
///
/// # Safety
///
/// Every pointer must be valid per the ABI contract; `err`, if non-null, must
/// be writable.
unsafe fn snapshot_list<Row, Conversion>(
    snapshot: *mut MoraineSnapshotHandle,
    projection: moraine::ffi_support::catalog_read::SnapshotProjection,
    out_items: *mut *mut Row,
    out_len: *mut usize,
    err: *mut MoraineError,
    produce: impl FnOnce(&moraine::CatalogSnapshot) -> Result<Vec<Row>, AbiError>,
) -> i32 {
    let attempt = || -> Result<(Vec<Row>, moraine::MemoryReservation), AbiError> {
        if snapshot.is_null() {
            return Err(AbiError::invalid_argument("`snapshot` is null"));
        }
        if out_items.is_null() || out_len.is_null() {
            return Err(AbiError::invalid_argument("output pointer is null"));
        }
        // SAFETY: caller contract for `snapshot`.
        let snapshot = unsafe { &*snapshot }.project(projection)?;
        let memory =
            projection.reserve_export(&snapshot, size_of::<Row>(), size_of::<Conversion>())?;
        Ok((produce(&snapshot)?, memory))
    };

    // SAFETY: `err` validity is the caller's contract.
    match unsafe { guard(err, attempt) } {
        Ok((items, memory)) => {
            // SAFETY: checked non-null above; caller contract.
            unsafe { write_reserved_array(items, memory, out_items, out_len) };
            codes::OK
        }
        Err(code) => code,
    }
}

pub(crate) fn reserve_array<Row>(
    length: usize,
    payload: u64,
) -> Result<moraine::MemoryReservation, AbiError> {
    moraine::MemoryReservation::reserve(
        (length as u64)
            .saturating_mul(2 * size_of::<Row>() as u64)
            .saturating_add(payload),
    )
    .map_err(AbiError::from)
}

/// The shared shell of a handle list export: null-check the handle and
/// outputs, borrow the handle, run `produce` (which drives its own
/// `block_on_cancellable`) under the guard, and write the array.
///
/// # Safety
///
/// Every pointer must be valid per the ABI contract; `err`, if non-null, must
/// be writable.
unsafe fn handle_list<Row>(
    handle: *mut MoraineCatalogHandle,
    out_items: *mut *mut Row,
    out_len: *mut usize,
    err: *mut MoraineError,
    produce: impl FnOnce(
        &MoraineCatalogHandle,
    ) -> Result<(Vec<Row>, moraine::MemoryReservation), AbiError>,
) -> i32 {
    let attempt = || -> Result<(Vec<Row>, moraine::MemoryReservation), AbiError> {
        if handle.is_null() {
            return Err(AbiError::invalid_argument("`handle` is null"));
        }
        if out_items.is_null() || out_len.is_null() {
            return Err(AbiError::invalid_argument("output pointer is null"));
        }
        // SAFETY: caller contract for `handle`.
        produce(unsafe { &*handle })
    };

    // SAFETY: `err` validity is the caller's contract.
    match unsafe { guard(err, attempt) } {
        Ok((items, memory)) => {
            // SAFETY: checked non-null above; caller contract.
            unsafe { write_reserved_array(items, memory, out_items, out_len) };
            codes::OK
        }
        Err(code) => code,
    }
}

/// Frees the message of an error previously populated by a `moraine_*`
/// call. A null `message` is a no-op.
///
/// # Safety
///
/// `message`, if non-null, must be the exact pointer a `moraine_*` call
/// wrote into [`MoraineError::message`], not yet freed.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn moraine_error_free(message: *mut c_char) {
    let attempt = || {
        // SAFETY: caller contract above.
        unsafe { free_c_string(message) };
    };
    let _ = catch_unwind(AssertUnwindSafe(attempt));
}
