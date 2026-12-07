//! The commit-request ABI: C builds a [`CommitRequest`] one record at a
//! time and submits it against a client baseline, receiving the minted
//! snapshot and every placeholder's final id. Records reuse
//! [`MoraineCell`]; the per-operation layouts are documented in the
//! `decode` module. Same conventions as [`crate::staged`]: `catch_unwind`/null
//! discipline via [`guard`](crate::abi), one `_free` per allocation.

use std::{
    ffi::c_void,
    panic::{AssertUnwindSafe, catch_unwind},
    sync::Mutex,
};

use moraine::{
    CommitRequest, CreatedId, ObjectRef, Placeholder, RequestOperation, SnapshotId, TableId,
    ffi_support::staged::Cell,
};

use crate::{
    abi::{borrow, borrow_str, free_array, guard, reserve_array, write_reserved_array},
    error::{AbiError, MoraineError, codes},
    runtime::{MoraineCatalogHandle, MoraineInterruptProbe},
    staged::MoraineCell,
};

mod decode;

/// A request under construction; opaque to C.
pub struct MoraineCommitRequestHandle {
    operations: Mutex<Vec<RequestOperation>>,
}

impl MoraineCommitRequestHandle {
    fn operations(&self) -> Result<std::sync::MutexGuard<'_, Vec<RequestOperation>>, AbiError> {
        self.operations.lock().map_err(|_| {
            AbiError::new(
                codes::INTERNAL,
                "commit request poisoned by an earlier panic; discard it",
            )
        })
    }
}

/// One placeholder's resolution in a [`MoraineCommitReceipt`].
#[repr(C)]
pub struct MoraineCreatedId {
    /// The placeholder the request named.
    pub placeholder: u64,
    /// `0` schema, `1` table, `2` column, `3` view, `4` macro, `5` data
    /// file, `6` delete file.
    pub kind: i32,
    /// The allocated id.
    pub id: u64,
    /// For a table, its column ids in definition order; else null.
    pub columns: *mut u64,
    /// `columns`' length.
    pub columns_len: usize,
}

/// What a submitted request produced. Owned arrays are released by
/// [`moraine_commit_receipt_free`].
#[repr(C)]
pub struct MoraineCommitReceipt {
    /// Whether the commit minted a snapshot; false for an options-only
    /// request.
    pub has_snapshot: bool,
    /// The minted snapshot id, valid iff `has_snapshot`.
    pub snapshot_id: u64,
    /// Every placeholder's resolution.
    pub created: *mut MoraineCreatedId,
    /// `created`'s length.
    pub created_len: usize,
}

impl Default for MoraineCommitReceipt {
    fn default() -> Self {
        Self {
            has_snapshot: false,
            snapshot_id: 0,
            created: std::ptr::null_mut(),
            created_len: 0,
        }
    }
}

/// Decodes a borrowed cell record.
///
/// # Safety
///
/// `cells`, when non-null, must point to `len` readable [`MoraineCell`]s
/// whose non-null `str_value`s are NUL-terminated UTF-8 strings, all valid
/// for the duration of the call.
unsafe fn decode_cells(cells: *const MoraineCell, len: usize) -> Result<Vec<Cell>, AbiError> {
    if len == 0 {
        return Ok(Vec::new());
    }
    if cells.is_null() {
        return Err(AbiError::invalid_argument(
            "commit request: `cells` is null but `cells_len` is nonzero",
        ));
    }
    // SAFETY: caller contract above.
    let slice = unsafe { std::slice::from_raw_parts(cells, len) };
    slice
        .iter()
        .map(|cell| match cell.kind {
            0 => Ok(Cell::Null),
            1 => Ok(Cell::U64(cell.u64_value)),
            2 => Ok(Cell::I64(cell.i64_value)),
            3 => Ok(Cell::Bool(cell.bool_value)),
            4 => {
                // SAFETY: caller contract above.
                let text = unsafe { borrow_str(cell.str_value, "cell.str_value") }?;
                Ok(Cell::Str(text.to_string()))
            }
            other => Err(AbiError::invalid_argument(format!(
                "commit request: unknown cell kind {other}"
            ))),
        })
        .collect()
}

/// Opens an empty request and writes its handle to `*out`.
///
/// # Safety
///
/// `out` must be a valid, writable slot; `err`, if non-null, a valid,
/// writable [`MoraineError`].
#[unsafe(no_mangle)]
pub unsafe extern "C" fn moraine_commit_request_new(
    out: *mut *mut MoraineCommitRequestHandle,
    err: *mut MoraineError,
) -> i32 {
    let attempt = || -> Result<Box<MoraineCommitRequestHandle>, AbiError> {
        if out.is_null() {
            return Err(AbiError::invalid_argument("`out` is null"));
        }
        Ok(Box::new(MoraineCommitRequestHandle {
            operations: Mutex::new(Vec::new()),
        }))
    };
    // SAFETY: `err` validity is this function's own safety contract.
    match unsafe { guard(err, attempt) } {
        Ok(request) => {
            // SAFETY: checked non-null above.
            unsafe { *out = Box::into_raw(request) };
            codes::OK
        }
        Err(code) => code,
    }
}

/// Appends one operation, decoded from `cells` by `kind` as the `decode`
/// module documents. A malformed record is refused and leaves the request as it
/// was.
///
/// # Safety
///
/// `request` must be a live handle from [`moraine_commit_request_new`];
/// `cells`/`cells_len` must point to `cells_len` readable cells whose
/// strings are NUL-terminated UTF-8, valid for the call; `err` as above.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn moraine_commit_request_add(
    request: *mut MoraineCommitRequestHandle,
    kind: i32,
    cells: *const MoraineCell,
    cells_len: usize,
    err: *mut MoraineError,
) -> i32 {
    let attempt = || -> Result<(), AbiError> {
        // SAFETY: caller contract for `cells`.
        let cells = unsafe { decode_cells(cells, cells_len) }?;
        let operation = decode::operation(kind, &cells)?;
        // SAFETY: caller contract for `request`.
        unsafe { borrow(request, "request") }?
            .operations()?
            .push(operation);
        Ok(())
    };
    // SAFETY: `err` validity is this function's own safety contract.
    match unsafe { guard(err, attempt) } {
        Ok(()) => codes::OK,
        Err(code) => code,
    }
}

/// Attaches one detail record (a column, partition column, sort key, macro
/// implementation or parameter, partition value, column statistics, or
/// flushed file) to the operation added last.
///
/// # Safety
///
/// As [`moraine_commit_request_add`].
#[unsafe(no_mangle)]
pub unsafe extern "C" fn moraine_commit_request_add_detail(
    request: *mut MoraineCommitRequestHandle,
    kind: i32,
    cells: *const MoraineCell,
    cells_len: usize,
    err: *mut MoraineError,
) -> i32 {
    let attempt = || -> Result<(), AbiError> {
        // SAFETY: caller contract for `cells`.
        let cells = unsafe { decode_cells(cells, cells_len) }?;
        // SAFETY: caller contract for `request`.
        let mut operations = unsafe { borrow(request, "request") }?.operations()?;
        let last = operations.last_mut().ok_or_else(|| {
            AbiError::invalid_argument(
                "commit request: a detail must follow the operation it belongs to",
            )
        })?;
        decode::detail(kind, &cells, last)
    };
    // SAFETY: `err` validity is this function's own safety contract.
    match unsafe { guard(err, attempt) } {
        Ok(()) => codes::OK,
        Err(code) => code,
    }
}

/// Appends an inline insert of `row_count` rows: `arrow_schema` and `body`
/// are Arrow IPC bytes, copied. With `has_row_id_start`, the rows keep the
/// dense ids from `row_id_start`. `table_kind` is `0` for an existing table
/// (`table_id` its id) or `1` for a created one (`table_id` its placeholder).
///
/// # Safety
///
/// `request` as above; `arrow_schema`/`body`, when their lengths are
/// nonzero, must be readable for those lengths during the call.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn moraine_commit_request_inline_insert(
    request: *mut MoraineCommitRequestHandle,
    table_kind: i32,
    table_id: u64,
    schema_version: u64,
    arrow_schema: *const u8,
    arrow_schema_len: usize,
    body: *const u8,
    body_len: usize,
    row_count: u64,
    has_row_id_start: bool,
    row_id_start: u64,
    err: *mut MoraineError,
) -> i32 {
    let attempt = || -> Result<(), AbiError> {
        let table = match table_kind {
            0 => ObjectRef::Existing(TableId::new(table_id)),
            1 => ObjectRef::Created(Placeholder::new(table_id)),
            other => {
                return Err(AbiError::invalid_argument(format!(
                    "commit request inline_insert: unknown table reference kind {other}"
                )));
            }
        };
        // SAFETY: caller contract for the byte arguments.
        let arrow_schema = unsafe { copy_bytes(arrow_schema, arrow_schema_len, "arrow_schema") }?;
        // SAFETY: caller contract for the byte arguments.
        let arrow_body = unsafe { copy_bytes(body, body_len, "body") }?;
        let chunk = moraine::InlineChunk {
            schema_version,
            arrow_schema,
            arrow_body,
            row_count,
        };
        // SAFETY: caller contract for `request`.
        unsafe { borrow(request, "request") }?
            .operations()?
            .push(RequestOperation::InlineInsert {
                table,
                chunk,
                row_id_start: has_row_id_start.then_some(row_id_start),
            });
        Ok(())
    };
    // SAFETY: `err` validity is this function's own safety contract.
    match unsafe { guard(err, attempt) } {
        Ok(()) => codes::OK,
        Err(code) => code,
    }
}

/// Registers the inlined-data table of a table at `schema_version` with the
/// Arrow IPC schema its rows decode against. `table_kind` is `0` for an
/// existing table (`table_id` its id) or `1` for a created one (`table_id`
/// its placeholder).
///
/// # Safety
///
/// `request` as above; `arrow_schema`, when its length is nonzero, must be
/// readable for that length during the call.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn moraine_commit_request_inline_table(
    request: *mut MoraineCommitRequestHandle,
    table_kind: i32,
    table_id: u64,
    schema_version: u64,
    arrow_schema: *const u8,
    arrow_schema_len: usize,
    err: *mut MoraineError,
) -> i32 {
    let attempt = || -> Result<(), AbiError> {
        let table = match table_kind {
            0 => ObjectRef::Existing(TableId::new(table_id)),
            1 => ObjectRef::Created(Placeholder::new(table_id)),
            other => {
                return Err(AbiError::invalid_argument(format!(
                    "commit request inline_table: unknown table reference kind {other}"
                )));
            }
        };
        // SAFETY: caller contract for the byte arguments.
        let arrow_schema = unsafe { copy_bytes(arrow_schema, arrow_schema_len, "arrow_schema") }?;
        // SAFETY: caller contract for `request`.
        unsafe { borrow(request, "request") }?.operations()?.push(
            RequestOperation::RegisterInlineTable {
                table,
                schema_version,
                arrow_schema,
            },
        );
        Ok(())
    };
    // SAFETY: `err` validity is this function's own safety contract.
    match unsafe { guard(err, attempt) } {
        Ok(()) => codes::OK,
        Err(code) => code,
    }
}

/// Copies a borrowed byte range.
///
/// # Safety
///
/// `bytes`, when `len` is nonzero, must be readable for `len` bytes.
unsafe fn copy_bytes(bytes: *const u8, len: usize, name: &str) -> Result<Vec<u8>, AbiError> {
    if len == 0 {
        return Ok(Vec::new());
    }
    if bytes.is_null() {
        return Err(AbiError::invalid_argument(format!(
            "commit request inline_insert: `{name}` is null but its length is nonzero"
        )));
    }
    // SAFETY: caller contract above.
    Ok(unsafe { std::slice::from_raw_parts(bytes, len) }.to_vec())
}

/// Commits the request against `baseline`, the snapshot the client
/// validated its changes against, and writes the outcome to `*out`. The
/// request stays intact, so a caller re-validating at a newer snapshot can
/// submit it again. A conflict returns `MORAINE_COMMIT_CONFLICT`; an
/// unacknowledged write returns `MORAINE_COMMIT_OUTCOME_UNKNOWN`.
///
/// # Safety
///
/// `handle` must be a live catalog handle; `request` a live request
/// handle; `out` a valid, writable [`MoraineCommitReceipt`] whose arrays
/// the caller frees with [`moraine_commit_receipt_free`]; `probe`, if
/// non-null, callable with `probe_ctx` from any thread; `err` as above.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn moraine_commit_request_submit(
    handle: *mut MoraineCatalogHandle,
    request: *mut MoraineCommitRequestHandle,
    baseline: u64,
    out: *mut MoraineCommitReceipt,
    probe: MoraineInterruptProbe,
    probe_ctx: *mut c_void,
    err: *mut MoraineError,
) -> i32 {
    let attempt = || -> Result<MoraineCommitReceipt, AbiError> {
        if request.is_null() {
            return Err(AbiError::invalid_argument("`request` is null"));
        }
        if out.is_null() {
            return Err(AbiError::invalid_argument("`out` is null"));
        }
        // SAFETY: caller contract for `handle`.
        let handle_ref = unsafe { borrow(handle, "handle") }?;
        // SAFETY: caller contract for `request`.
        let operations = unsafe { borrow(request, "request") }?.operations()?.clone();
        let request = CommitRequest {
            baseline: SnapshotId::new(baseline),
            operations,
        };
        // Writes to indexed tables carry no entries: the core derives them
        // from the registered files and inline rows.
        let files = handle_ref.data_files()?;
        // SAFETY: `probe`/`probe_ctx` validity is this function's own
        // safety contract.
        let receipt = unsafe {
            handle_ref.block_on_cancellable(probe, probe_ctx, async {
                let writer = handle_ref.catalog.writer()?;
                match files.store {
                    Some(store) => {
                        writer
                            .commit_request_with_data_store(&request, store, &files.prefix)
                            .await
                    }
                    None => writer.commit_request(&request).await,
                }
            })
        }?;
        // Repair runs only when this commit deferred entries, after the data
        // snapshot is durable; its failure is not a commit failure, and a
        // repair that fails resumes on the next deferring commit or during
        // maintenance.
        if !receipt.deferred_indexes.is_empty()
            && let Ok(writer) = handle_ref.catalog.writer()
        {
            let files = handle_ref.data_files()?;
            let repair = writer.repair_deferred_indexes(files.store, &files.prefix, None);
            // SAFETY: `probe`/`probe_ctx` validity is this function's own
            // safety contract.
            if let Err(error) = unsafe { handle_ref.block_on_cancellable(probe, probe_ctx, repair) }
            {
                tracing::warn!(error = ?error, "deferred index repair will resume later");
            }
        }
        // An armed fault loses the acknowledgement of a commit that landed.
        if crate::abi::take_dropped_commit_ack() {
            return Err(AbiError::from(moraine::Error::CommitOutcomeUnknown(
                "fault-injection: the acknowledgement of a landed commit was dropped".to_owned(),
            )));
        }
        export_receipt(receipt)
    };
    // SAFETY: `err` validity is this function's own safety contract.
    match unsafe { guard(err, attempt) } {
        Ok(receipt) => {
            // SAFETY: checked non-null above.
            unsafe { *out = receipt };
            codes::OK
        }
        Err(code) => code,
    }
}

fn export_receipt(receipt: moraine::CommitReceipt) -> Result<MoraineCommitReceipt, AbiError> {
    let mut payload = 0u64;
    let created: Vec<MoraineCreatedId> = receipt
        .created
        .into_iter()
        .map(|(placeholder, created)| {
            let (kind, id, columns) = match created {
                CreatedId::Schema(id) => (0, id.get(), Vec::new()),
                CreatedId::Table { id, columns } => (
                    1,
                    id.get(),
                    columns.iter().map(|column| column.get()).collect(),
                ),
                CreatedId::Column(id) => (2, id.get(), Vec::new()),
                CreatedId::View(id) => (3, id.get(), Vec::new()),
                CreatedId::Macro(id) => (4, id.get(), Vec::new()),
                CreatedId::DataFile(id) => (5, id.get(), Vec::new()),
                CreatedId::DeleteFile(id) => (6, id.get(), Vec::new()),
                CreatedId::Mapping(id) => (7, id.get(), Vec::new()),
            };
            payload = payload.saturating_add((columns.len() * size_of::<u64>()) as u64);
            let mut columns = columns.into_boxed_slice();
            let columns_len = columns.len();
            let columns_ptr = if columns.is_empty() {
                std::ptr::null_mut()
            } else {
                columns.as_mut_ptr()
            };
            if !columns.is_empty() {
                // Released by `moraine_commit_receipt_free` through the length.
                std::mem::forget(columns);
            }
            MoraineCreatedId {
                placeholder: placeholder.get(),
                kind,
                id,
                columns: columns_ptr,
                columns_len,
            }
        })
        .collect();
    let memory = reserve_array::<MoraineCreatedId>(created.len(), payload)?;
    let mut exported = MoraineCommitReceipt {
        has_snapshot: receipt.snapshot.is_some(),
        snapshot_id: receipt.snapshot.map_or(0, SnapshotId::get),
        ..MoraineCommitReceipt::default()
    };
    // SAFETY: the output slots are fields of a local value.
    unsafe {
        write_reserved_array(
            created,
            memory,
            &raw mut exported.created,
            &raw mut exported.created_len,
        );
    }
    Ok(exported)
}

/// Releases the arrays a [`moraine_commit_request_submit`] call wrote into
/// `receipt`, leaving it empty. Safe to call on a receipt that was never
/// written.
///
/// # Safety
///
/// `receipt` must be null or point to a receipt whose arrays were written
/// by `moraine_commit_request_submit` and not yet freed.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn moraine_commit_receipt_free(receipt: *mut MoraineCommitReceipt) {
    let attempt = || {
        if receipt.is_null() {
            return;
        }
        // SAFETY: caller contract above.
        let receipt = unsafe { &mut *receipt };
        // SAFETY: the arrays were written by `export_receipt`.
        unsafe {
            free_array(receipt.created, receipt.created_len, |entry| {
                if !entry.columns.is_null() {
                    let columns =
                        std::ptr::slice_from_raw_parts_mut(entry.columns, entry.columns_len);
                    drop(Box::from_raw(columns));
                    entry.columns = std::ptr::null_mut();
                }
            });
        }
        receipt.created = std::ptr::null_mut();
        receipt.created_len = 0;
    };
    let _ = catch_unwind(AssertUnwindSafe(attempt));
}

/// Frees a request handle.
///
/// # Safety
///
/// `request` must be null or a handle from [`moraine_commit_request_new`]
/// not yet freed.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn moraine_commit_request_free(request: *mut MoraineCommitRequestHandle) {
    let attempt = || {
        if request.is_null() {
            return;
        }
        // SAFETY: caller contract above.
        drop(unsafe { Box::from_raw(request) });
    };
    let _ = catch_unwind(AssertUnwindSafe(attempt));
}

#[cfg(test)]
mod tests;
