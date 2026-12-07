//! The metadata transaction over the C ABI: pinned reads, maintenance
//! staging, and the commit or rollback that consumes it. Commit conflicts
//! surface without internal retry. The owning catalog and its runtime must
//! outlive every [`MoraineTxHandle`].

use std::{
    ffi::{c_char, c_void},
    panic::{AssertUnwindSafe, catch_unwind},
    sync::{Mutex, MutexGuard},
};

use moraine::ffi_support::staged::{
    StagedTransaction, TableKind, staged_begin, staged_begin_scoped,
};
use tracing::warn;

use crate::{
    abi::{borrow, guard, guard_into},
    error::{AbiError, MoraineError, codes},
    runtime::{MoraineCatalogHandle, MoraineInterruptProbe},
};

/// One value in a request row, as a tagged struct across the C boundary;
/// `str_value` is borrowed, valid only for the duration of the call that
/// reads it.
#[repr(C)]
pub struct MoraineCell {
    /// `0` = NULL, `1` = u64, `2` = i64, `3` = bool, `4` = string.
    pub kind: i32,
    /// Valid iff `kind == 1`.
    pub u64_value: u64,
    /// Valid iff `kind == 2`.
    pub i64_value: i64,
    /// Valid iff `kind == 3`.
    pub bool_value: bool,
    /// Valid iff `kind == 4`: a borrowed, NUL-terminated UTF-8 string.
    pub str_value: *const c_char,
}

/// A staged-row transaction, opaque to C. Owns one [`StagedTransaction`]
/// plus a borrowed pointer to the catalog handle it was opened on.
///
/// The transaction sits behind a mutex: DuckDB drives concurrent pipelines
/// through one handle — a Sink staging while another scan's init dumps —
/// and `stage` mutates the overlay the dumps read.
pub struct MoraineTxHandle {
    catalog: *const MoraineCatalogHandle,
    tx: Mutex<StagedTransaction>,
}

impl MoraineTxHandle {
    /// The staged transaction, exclusively. A poisoned lock (a panic in an
    /// earlier call, already contained) makes the staged state suspect, so
    /// it is refused rather than served.
    pub(crate) fn lock(&self) -> Result<MutexGuard<'_, StagedTransaction>, AbiError> {
        self.tx.lock().map_err(|_| {
            AbiError::new(
                codes::INTERNAL,
                "staged transaction unusable after an earlier panic",
            )
        })
    }
}

/// Freezes the transaction's authored rows for a paged metadata scan. For the
/// snapshot kinds `live_bound` is the first snapshot id read.
///
/// # Safety
/// The transaction must be live; outputs and error must be writable. The probe
/// and context must be callable from any thread for this call.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn moraine_tx_metadata_cursor_open(
    tx: *mut MoraineTxHandle,
    table_kind: i32,
    table_id: u64,
    live_bound: u64,
    out: *mut *mut crate::metadata_cursor::MoraineMetadataCursor,
    probe: MoraineInterruptProbe,
    probe_ctx: *mut c_void,
    err: *mut MoraineError,
) -> i32 {
    let attempt = || {
        if tx.is_null() || out.is_null() {
            return Err(AbiError::invalid_argument(
                "null staged cursor input or output",
            ));
        }
        // SAFETY: caller supplies a live transaction whose catalog outlives it.
        let tx = unsafe { borrow(tx, "tx") }?;
        // SAFETY: the transaction retains its live catalog pointer.
        let catalog = unsafe { &*tx.catalog };
        let transaction = tx.lock()?;
        let kind = decode_table_kind(table_kind)?;
        // SAFETY: callback and context obey the caller's lifetime contract.
        let cursor = unsafe {
            catalog.block_on_cancellable(
                probe,
                probe_ctx,
                transaction.metadata_cursor(
                    kind,
                    (table_id != u64::MAX).then_some(table_id),
                    (live_bound != u64::MAX).then_some(live_bound),
                ),
            )
        }?;
        Ok(crate::metadata_cursor::MoraineMetadataCursor::new(
            cursor, catalog,
        ))
    };
    // SAFETY: `err` and `out` validity is this function's own safety contract.
    unsafe { guard_into(err, out, || attempt().map(Box::into_raw)) }
}

/// Decodes the ABI's `table_kind` through the core's wire table
/// (`TableKind::ALL`).
fn decode_table_kind(v: i32) -> Result<TableKind, AbiError> {
    TableKind::try_from(v).map_err(|other| {
        AbiError::invalid_argument(format!("moraine_tx_stage: unknown table_kind {other}"))
    })
}

/// Opens a staged-row transaction at the current head and writes the
/// resulting handle to `*out`.
///
/// Refuses a caller that has already cancelled with
/// [`codes::INTERRUPTED`], leaving `*out` unwritten and nothing staged.
/// A lazy read scope's compatibility view is resolved with cancellation.
///
/// # Safety
///
/// `handle` must be a pointer previously returned by
/// [`moraine_attach_with_wal_store`](crate::abi::moraine_attach_with_wal_store)
/// and not yet detached, and must outlive every operation on the returned
/// transaction handle (through [`moraine_tx_commit`] or
/// [`moraine_tx_rollback`]). `out` must be a valid, writable `*mut *mut
/// MoraineTxHandle`. `probe`, if non-null, must be safe to call with
/// `probe_ctx` from any thread. `err`, if non-null, must be a valid, writable
/// [`MoraineError`]. All for the duration of this call.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn moraine_tx_begin(
    handle: *mut MoraineCatalogHandle,
    snapshot: *const crate::runtime::MoraineSnapshotHandle,
    out: *mut *mut MoraineTxHandle,
    probe: MoraineInterruptProbe,
    probe_ctx: *mut c_void,
    err: *mut MoraineError,
) -> i32 {
    let attempt = || -> Result<Box<MoraineTxHandle>, AbiError> {
        // SAFETY: caller contract for `handle`.
        let handle_ref = unsafe { borrow(handle, "handle") }?;
        // SAFETY: caller contract for `snapshot`: null, or a live handle.
        // SAFETY: `probe`/`probe_ctx` validity is this function's own
        // safety contract.
        if unsafe { crate::runtime::already_cancelled(probe, probe_ctx) } {
            return Err(AbiError::interrupted());
        }
        // SAFETY: caller contract for the optional snapshot.
        let snapshot = unsafe { snapshot.as_ref() };
        let files = handle_ref.data_files()?;
        // SAFETY: callback and context obey this function's caller contract.
        let tx = unsafe {
            handle_ref.block_on_cancellable(probe, probe_ctx, async {
                let tx = if let Some(scope) = snapshot.map(|snapshot| snapshot.read_alias.as_ref())
                {
                    staged_begin_scoped(
                        handle_ref.catalog.writer()?,
                        files.store,
                        files.prefix,
                        scope.catalog.reads().clone(),
                    )
                    .await?
                } else {
                    staged_begin(
                        handle_ref.catalog.writer()?,
                        files.store,
                        files.prefix,
                        None,
                    )
                    .await?
                };
                Ok::<_, AbiError>(tx)
            })
        }?;
        Ok(Box::new(MoraineTxHandle {
            catalog: handle,
            tx: Mutex::new(tx),
        }))
    };

    // SAFETY: `err` and `out` validity is this function's own safety contract.
    unsafe { guard_into(err, out, || attempt().map(Box::into_raw)) }
}

/// Stages the expiry of `snapshots` onto `tx`: their records and every
/// version, file, and inlined row no surviving snapshot sees go, the files
/// scheduled for removal. Writes the reclaimed name-mapping ids to
/// `*out_mappings` (`*out_mappings_len` of them), which
/// [`moraine_u64_list_free`] releases.
///
/// # Safety
///
/// `tx` must be a pointer previously returned by [`moraine_tx_begin`] and
/// not yet committed or rolled back; `snapshots` must point to
/// `snapshots_len` readable `u64`s; `out_mappings` and `out_mappings_len`
/// must be writable; `probe`, if non-null, must be safe to call with
/// `probe_ctx` from any thread; `err`, if non-null, must be a valid,
/// writable [`MoraineError`]. All for the duration of this call.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn moraine_tx_expire_snapshots(
    tx: *mut MoraineTxHandle,
    snapshots: *const u64,
    snapshots_len: usize,
    out_mappings: *mut *mut u64,
    out_mappings_len: *mut usize,
    probe: MoraineInterruptProbe,
    probe_ctx: *mut c_void,
    err: *mut MoraineError,
) -> i32 {
    let attempt = || -> Result<Vec<u64>, AbiError> {
        if (snapshots.is_null() && snapshots_len != 0)
            || out_mappings.is_null()
            || out_mappings_len.is_null()
        {
            return Err(AbiError::invalid_argument(
                "`snapshots` or an output pointer is null",
            ));
        }
        let ids: Vec<u64> = if snapshots_len == 0 {
            Vec::new()
        } else {
            // SAFETY: caller contract for `snapshots`.
            unsafe { std::slice::from_raw_parts(snapshots, snapshots_len) }.to_vec()
        };
        // SAFETY: caller supplies a live transaction whose catalog outlives it.
        let tx = unsafe { borrow(tx, "tx") }?;
        // SAFETY: the transaction retains its live catalog pointer.
        let catalog = unsafe { &*tx.catalog };
        let mut transaction = tx.lock()?;
        // SAFETY: callback and context obey the caller's lifetime contract.
        let report = unsafe {
            catalog.block_on_cancellable(probe, probe_ctx, transaction.expire_snapshots(&ids))
        }?;
        Ok(report.removed_mappings)
    };
    // SAFETY: caller supplies a writable error pointer if non-null.
    match unsafe { guard(err, attempt) } {
        Ok(mappings) => {
            let len = mappings.len();
            let list = Box::into_raw(mappings.into_boxed_slice());
            // SAFETY: checked non-null outputs are writable by contract.
            unsafe {
                *out_mappings = list.cast::<u64>();
                *out_mappings_len = len;
            }
            codes::OK
        }
        Err(code) => code,
    }
}

/// Stages the removal of `file_ids` (`file_ids_len` of them) from the
/// deletion schedule onto `tx`.
///
/// # Safety
///
/// `tx` must be a pointer previously returned by [`moraine_tx_begin`] and
/// not yet committed or rolled back; `file_ids` must point to
/// `file_ids_len` readable `u64`s; `err`, if non-null, must be a valid,
/// writable [`MoraineError`]. All for the duration of this call.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn moraine_tx_remove_scheduled_files(
    tx: *mut MoraineTxHandle,
    file_ids: *const u64,
    file_ids_len: usize,
    err: *mut MoraineError,
) -> i32 {
    let attempt = || -> Result<(), AbiError> {
        if file_ids.is_null() && file_ids_len != 0 {
            return Err(AbiError::invalid_argument("`file_ids` is null"));
        }
        let ids: &[u64] = if file_ids_len == 0 {
            &[]
        } else {
            // SAFETY: caller contract for `file_ids`.
            unsafe { std::slice::from_raw_parts(file_ids, file_ids_len) }
        };
        // SAFETY: caller supplies a live transaction.
        let tx = unsafe { borrow(tx, "tx") }?;
        tx.lock()?.remove_scheduled_files(ids)?;
        Ok(())
    };
    // SAFETY: caller supplies a writable error pointer if non-null.
    match unsafe { guard(err, attempt) } {
        Ok(()) => codes::OK,
        Err(code) => code,
    }
}

/// Frees a list [`moraine_tx_expire_snapshots`] returned.
///
/// # Safety
///
/// `list` and `len` must be exactly what one call returned, freed once.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn moraine_u64_list_free(list: *mut u64, len: usize) {
    if list.is_null() {
        return;
    }
    // SAFETY: caller contract: the pointer and length of one returned list.
    drop(unsafe { Box::from_raw(std::ptr::slice_from_raw_parts_mut(list, len)) });
}

/// Translates every staged row and lands them in one atomic batch,
/// consuming `tx`. On success, writes the new snapshot id to
/// `*out_snapshot_id`.
///
/// A lost race against a concurrent commit is never retried internally: it
/// returns [`codes::COMMIT_CONFLICT`] with the literal substring `conflict`
/// in the message, and the loser leaves the store unchanged. `tx` is freed
/// either way; it must not be passed to [`moraine_tx_rollback`]
/// afterward.
///
/// Cancellable: races the commit against `probe` (polled immediately, then
/// ~100 ms; a null `probe` disables polling). Where the cancellation lands
/// decides what it means:
///
/// - Before the core future is polled: [`codes::INTERRUPTED`], catalog
///   unchanged.
/// - After polling starts: cancellation returns
///   [`codes::COMMIT_OUTCOME_UNKNOWN`]. A submitted write keeps running; retain
///   its files and reconcile catalog state before resubmitting. Cancellation
///   during preparation is conservatively reported the same way.
/// - A completed write reports its snapshot id normally.
///
/// # Safety
///
/// `tx` must be a pointer previously returned by [`moraine_tx_begin`]
/// and not yet committed or rolled back. `out_snapshot_id` must be a
/// valid, writable `*mut u64`. `probe`, if non-null, must be safe to call
/// with `probe_ctx` from any thread. `err`, if non-null, must be a valid,
/// writable [`MoraineError`]. All for the duration of this call. The
/// catalog handle `tx` was opened on ([`moraine_tx_begin`]'s contract)
/// must still be attached.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn moraine_tx_commit(
    tx: *mut MoraineTxHandle,
    out_snapshot_id: *mut u64,
    probe: MoraineInterruptProbe,
    probe_ctx: *mut c_void,
    err: *mut MoraineError,
) -> i32 {
    let attempt = || -> Result<u64, AbiError> {
        if tx.is_null() {
            return Err(AbiError::invalid_argument("`tx` is null"));
        }
        // SAFETY: caller contract above; `tx` consumed exactly once.
        let boxed = unsafe { Box::from_raw(tx) };
        let MoraineTxHandle { catalog, tx } = *boxed;
        let tx = match tx.into_inner() {
            Ok(tx) => tx,
            // A panic in an earlier call (already contained) left the
            // staged state suspect: discard it rather than commit it.
            Err(poisoned) => {
                poisoned.into_inner().rollback();
                return Err(AbiError::new(
                    codes::INTERNAL,
                    "staged transaction unusable after an earlier panic; rolled back",
                ));
            }
        };
        // Checked after `tx` is reclaimed: the contract frees it on every
        // path, argument errors included.
        if out_snapshot_id.is_null() {
            tx.rollback();
            return Err(AbiError::invalid_argument("`out_snapshot_id` is null"));
        }
        // SAFETY: `catalog` outlives `tx` per `moraine_tx_begin`'s contract.
        let catalog_ref = unsafe { borrow(catalog, "catalog") }?;
        // SAFETY: `probe`/`probe_ctx` validity is this function's own
        // safety contract.
        let report =
            unsafe { catalog_ref.block_on_commit(probe, probe_ctx, tx.commit_reporting()) }?;
        catalog_ref.spawn_commit_passes(report.registered_files, report.snapshot_id);

        // Repair runs only when this commit deferred entries, after the data
        // snapshot is durable; its failure, including cancellation, is not
        // a commit failure. A repair that fails resumes on the next
        // deferring commit or during maintenance.
        if !report.deferred_indexes.is_empty() {
            match catalog_ref.catalog.writer() {
                Ok(writer) => {
                    let files = catalog_ref.data_files()?;
                    let repair = writer.repair_deferred_indexes(files.store, &files.prefix, None);
                    // SAFETY: `probe`/`probe_ctx` validity is this function's
                    // own safety contract.
                    let repaired =
                        unsafe { catalog_ref.block_on_cancellable(probe, probe_ctx, repair) };
                    if let Err(error) = repaired {
                        warn!(error = ?error, "deferred index repair will resume later");
                    }
                }
                Err(error) => {
                    warn!(error = %error, "deferred index repair will resume later");
                }
            }
        }

        // An armed fault loses the acknowledgement of a commit that landed,
        // which is what a caller sees when the store stops answering after
        // its write.
        if crate::abi::take_dropped_commit_ack() {
            return Err(AbiError::from(moraine::Error::CommitOutcomeUnknown(
                "fault-injection: the acknowledgement of a landed commit was dropped".to_owned(),
            )));
        }

        Ok(report.snapshot_id.get())
    };

    // SAFETY: `err` and `out_snapshot_id` validity is this function's own safety
    // contract.
    unsafe { guard_into(err, out_snapshot_id, attempt) }
}

/// Discards every staged row without writing anything, consuming `tx`.
/// Best-effort: has no error channel. A null `tx` is a no-op.
///
/// # Safety
///
/// `tx`, if non-null, must be a pointer previously returned by
/// [`moraine_tx_begin`] and not yet committed or rolled back.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn moraine_tx_rollback(tx: *mut MoraineTxHandle) {
    if tx.is_null() {
        return;
    }
    let attempt = || {
        // SAFETY: caller contract above.
        let boxed = unsafe { Box::from_raw(tx) };
        let catalog = boxed.catalog;
        // A rollback discards either way, so a poisoned lock is drained
        // rather than refused.
        match boxed.tx.into_inner() {
            Ok(tx) => tx.rollback(),
            Err(poisoned) => poisoned.into_inner().rollback(),
        }
        // The host resolves its own conflicts against the head it read from
        // this catalog, and refuses a commit before it ever reaches one. A
        // refusal decided against a stale head would otherwise be decided
        // the same way forever, because only a commit refreshes the head and
        // the refusal is what stops one happening. Forgetting it here costs
        // a rescan on a path that already failed.
        if !catalog.is_null() {
            // SAFETY: the handle's catalog outlives every transaction opened
            // against it, which is this pointer's own contract.
            unsafe { (*catalog).catalog.reads().forget_head_view() };
        }
    };
    let _ = catch_unwind(AssertUnwindSafe(attempt));
}

#[cfg(test)]
mod tests;
