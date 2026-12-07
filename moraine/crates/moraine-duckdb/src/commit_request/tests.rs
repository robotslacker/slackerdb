use std::{
    ffi::c_void,
    ptr,
    sync::atomic::{AtomicUsize, Ordering},
    time::Duration,
};

use moraine::OptionScope;

use super::*;
use crate::{
    abi::moraine_detach,
    error::codes,
    test_support::{StrArena, TempDir, attach_ok, attached, bool_cell, null_cell, u64_cell},
};

/// The error's message, or an empty string when the call wrote none.
fn message(err: &MoraineError) -> String {
    if err.message.is_null() {
        return String::new();
    }
    // SAFETY: a failed call wrote a NUL-terminated message.
    unsafe { std::ffi::CStr::from_ptr(err.message) }
        .to_string_lossy()
        .into_owned()
}

fn new_request() -> *mut MoraineCommitRequestHandle {
    let mut request: *mut MoraineCommitRequestHandle = ptr::null_mut();
    let mut err = MoraineError::default();
    // SAFETY: valid local output slots.
    let code = unsafe { moraine_commit_request_new(&raw mut request, &raw mut err) };
    assert_eq!(code, codes::OK);
    request
}

fn add(request: *mut MoraineCommitRequestHandle, kind: i32, cells: &[MoraineCell]) -> i32 {
    let mut err = MoraineError::default();
    // SAFETY: `request` is live; `cells` is a valid slice for the call.
    unsafe { moraine_commit_request_add(request, kind, cells.as_ptr(), cells.len(), &raw mut err) }
}

fn add_detail(request: *mut MoraineCommitRequestHandle, kind: i32, cells: &[MoraineCell]) -> i32 {
    let mut err = MoraineError::default();
    // SAFETY: as `add`.
    unsafe {
        moraine_commit_request_add_detail(request, kind, cells.as_ptr(), cells.len(), &raw mut err)
    }
}

fn submit(
    handle: *mut MoraineCatalogHandle,
    request: *mut MoraineCommitRequestHandle,
    baseline: u64,
) -> (i32, MoraineCommitReceipt, MoraineError) {
    let mut receipt = MoraineCommitReceipt::default();
    let mut err = MoraineError::default();
    // SAFETY: both handles are live; outputs are valid local slots.
    let code = unsafe {
        moraine_commit_request_submit(
            handle,
            request,
            baseline,
            &raw mut receipt,
            None,
            ptr::null_mut(),
            &raw mut err,
        )
    };
    (code, receipt, err)
}

/// The head snapshot id, through a no-op verb commit.
fn head(handle: *mut MoraineCatalogHandle) -> u64 {
    let handle_ref = attached(handle);
    handle_ref
        .block_on(async { handle_ref.catalog.writer()?.commit(async |_| Ok(())).await })
        .unwrap()
        .get()
}

/// Commits `sales.orders(id BIGINT)` through a request; the table's id.
fn seed_table(handle: *mut MoraineCatalogHandle, arena: &mut StrArena) -> u64 {
    let seed = new_request();
    assert_eq!(add(seed, 0, &[u64_cell(1), arena.cell("sales")]), codes::OK);
    let mut cells = vec![u64_cell(2)];
    cells.extend(created(1));
    cells.push(arena.cell("orders"));
    assert_eq!(add(seed, 2, &cells), codes::OK);
    let column = [
        arena.cell("id"),
        arena.cell("BIGINT"),
        bool_cell(true),
        null_cell(),
        u64_cell(0),
    ];
    assert_eq!(add_detail(seed, 0, &column), codes::OK);
    let (code, mut receipt, err) = submit(handle, seed, head(handle));
    assert_eq!(code, codes::OK, "{}", message(&err));
    // SAFETY: written by the submit above.
    let table_id = unsafe { std::slice::from_raw_parts(receipt.created, receipt.created_len) }
        .iter()
        .find(|entry| entry.kind == 1)
        .map(|entry| entry.id)
        .expect("table id");
    // SAFETY: freed once each.
    unsafe {
        moraine_commit_receipt_free(&raw mut receipt);
        moraine_commit_request_free(seed);
    }
    table_id
}

/// Adds one nullable BIGINT column detail to the operation added last.
fn add_bigint_column(request: *mut MoraineCommitRequestHandle, arena: &mut StrArena, name: &str) {
    let column = [
        arena.cell(name),
        arena.cell("BIGINT"),
        bool_cell(true),
        null_cell(),
        u64_cell(0),
    ];
    assert_eq!(add_detail(request, 0, &column), codes::OK);
}

fn existing(id: u64) -> [MoraineCell; 2] {
    [u64_cell(0), u64_cell(id)]
}

fn created(placeholder: u64) -> [MoraineCell; 2] {
    [u64_cell(1), u64_cell(placeholder)]
}

/// Operations and details build one request whose receipt maps every
/// placeholder, and the committed catalog holds the result.
#[test]
fn a_request_creates_a_table_with_a_file_and_reports_ids() {
    let lake = TempDir::new("commit-request-create");
    let handle = attach_ok(lake.path());
    let baseline = head(handle);
    let mut arena = StrArena::new();
    let request = new_request();

    assert_eq!(
        add(request, 0, &[u64_cell(1), arena.cell("sales")]),
        codes::OK
    );
    let mut cells = vec![u64_cell(2)];
    cells.extend(created(1));
    cells.push(arena.cell("orders"));
    assert_eq!(add(request, 2, &cells), codes::OK);
    for name in ["id", "amount"] {
        let column = [
            arena.cell(name),
            arena.cell("BIGINT"),
            bool_cell(true),
            null_cell(),
            u64_cell(0),
        ];
        assert_eq!(add_detail(request, 0, &column), codes::OK);
    }
    let mut cells = vec![u64_cell(3)];
    cells.extend(created(2));
    cells.extend([
        arena.cell("orders-1.parquet"),
        bool_cell(true),
        arena.cell("parquet"),
        u64_cell(10),
        u64_cell(1_000),
        u64_cell(100),
        null_cell(),
    ]);
    assert_eq!(add(request, 19, &cells), codes::OK);
    let mut cells = Vec::new();
    cells.extend(created(2));
    cells.extend([u64_cell(10), u64_cell(1_000)]);
    assert_eq!(add(request, 23, &cells), codes::OK);
    let mut cells = Vec::new();
    cells.extend(created(2));
    cells.extend([u64_cell(2), u64_cell(2), u64_cell(0)]);
    for _ in 0..2 {
        cells.extend([
            bool_cell(false),
            null_cell(),
            arena.cell("1"),
            arena.cell("10"),
            null_cell(),
            bool_cell(true),
            bool_cell(true),
        ]);
    }
    assert_eq!(add(request, 24, &cells), codes::OK);

    let (code, receipt, err) = submit(handle, request, baseline);
    assert_eq!(code, codes::OK, "{}", message(&err));
    assert!(receipt.has_snapshot);
    assert_eq!(receipt.snapshot_id, baseline + 1);
    // SAFETY: the receipt's arrays were written by the submit above.
    let created_ids = unsafe { std::slice::from_raw_parts(receipt.created, receipt.created_len) };
    assert_eq!(created_ids.len(), 3);
    let table = created_ids
        .iter()
        .find(|entry| entry.placeholder == 2)
        .expect("table placeholder");
    assert_eq!(table.kind, 1);
    assert_eq!(table.columns_len, 2);
    let table_id = moraine::TableId::new(table.id);

    let handle_ref = attached(handle);
    handle_ref
        .block_on(async {
            handle_ref
                .catalog
                .writer()?
                .commit(async |tx| {
                    assert_eq!(tx.data_files_of(table_id).await?.len(), 1);
                    assert_eq!(
                        tx.table_by_id(table_id).await?.map(|info| info.name),
                        Some("orders".to_string())
                    );
                    Ok(())
                })
                .await
        })
        .unwrap();

    let mut receipt = receipt;
    // SAFETY: freed exactly once; request freed exactly once; detached once.
    unsafe {
        moraine_commit_receipt_free(&raw mut receipt);
        moraine_commit_request_free(request);
        moraine_detach(handle);
    }
}

/// A conflicting commit above the baseline surfaces as the conflict code,
/// and the same request can be re-submitted at a fresh baseline.
#[test]
fn a_conflict_above_the_baseline_is_reported_and_resubmittable() {
    let lake = TempDir::new("commit-request-conflict");
    let handle = attach_ok(lake.path());
    let mut arena = StrArena::new();

    let seed = new_request();
    assert_eq!(add(seed, 0, &[u64_cell(1), arena.cell("sales")]), codes::OK);
    let mut cells = vec![u64_cell(2)];
    cells.extend(created(1));
    cells.push(arena.cell("orders"));
    assert_eq!(add(seed, 2, &cells), codes::OK);
    assert_eq!(
        add_detail(
            seed,
            0,
            &[
                arena.cell("id"),
                arena.cell("BIGINT"),
                bool_cell(true),
                null_cell(),
                u64_cell(0)
            ]
        ),
        codes::OK
    );
    let (code, mut receipt, err) = submit(handle, seed, head(handle));
    assert_eq!(code, codes::OK, "{}", message(&err));
    // SAFETY: written by the submit above.
    let table_id = unsafe { std::slice::from_raw_parts(receipt.created, receipt.created_len) }
        .iter()
        .find(|entry| entry.kind == 1)
        .map(|entry| entry.id)
        .expect("table id");
    let baseline = receipt.snapshot_id;
    // SAFETY: freed once each.
    unsafe {
        moraine_commit_receipt_free(&raw mut receipt);
        moraine_commit_request_free(seed);
    }

    // A column lands above the baseline.
    let handle_ref = attached(handle);
    handle_ref
        .block_on(async {
            handle_ref
                .catalog
                .writer()?
                .commit(async |tx| {
                    tx.add_column(
                        moraine::TableId::new(table_id),
                        &moraine::ColumnDef {
                            name: "extra".into(),
                            column_type: "BIGINT".into(),
                            nulls_allowed: true,
                            ..Default::default()
                        },
                    )
                    .await
                    .map(|_| ())
                })
                .await
        })
        .unwrap();

    let request = new_request();
    let mut cells = vec![u64_cell(7)];
    cells.extend(existing(table_id));
    cells.extend([
        arena.cell("orders-1.parquet"),
        bool_cell(true),
        arena.cell("parquet"),
        u64_cell(10),
        u64_cell(1_000),
        u64_cell(100),
        null_cell(),
    ]);
    assert_eq!(add(request, 19, &cells), codes::OK);
    let (code, _, err) = submit(handle, request, baseline);
    assert_eq!(code, codes::COMMIT_CONFLICT, "{}", message(&err));
    assert!(message(&err).contains("conflict"));

    let (code, mut receipt, err) = submit(handle, request, head(handle));
    assert_eq!(code, codes::OK, "{}", message(&err));
    assert!(receipt.has_snapshot);
    // SAFETY: freed once each; detached once.
    unsafe {
        moraine_commit_receipt_free(&raw mut receipt);
        moraine_commit_request_free(request);
        moraine_detach(handle);
    }
}

/// Inline rows cross as bytes and land as live rows.
#[test]
fn inline_rows_cross_the_boundary() {
    let lake = TempDir::new("commit-request-inline");
    let handle = attach_ok(lake.path());
    let mut arena = StrArena::new();

    let request = new_request();
    assert_eq!(
        add(request, 0, &[u64_cell(1), arena.cell("sales")]),
        codes::OK
    );
    let mut cells = vec![u64_cell(2)];
    cells.extend(created(1));
    cells.push(arena.cell("orders"));
    assert_eq!(add(request, 2, &cells), codes::OK);
    assert_eq!(
        add_detail(
            request,
            0,
            &[
                arena.cell("id"),
                arena.cell("BIGINT"),
                bool_cell(true),
                null_cell(),
                u64_cell(0)
            ]
        ),
        codes::OK
    );
    let schema = b"arrow-schema";
    let body = b"arrow-body";
    let mut err = MoraineError::default();
    // SAFETY: the request is live; byte slices are valid for the call.
    let code = unsafe {
        moraine_commit_request_inline_insert(
            request,
            1,
            2,
            0,
            schema.as_ptr(),
            schema.len(),
            body.as_ptr(),
            body.len(),
            3,
            false,
            0,
            &raw mut err,
        )
    };
    assert_eq!(code, codes::OK, "{}", message(&err));
    let (code, mut receipt, err) = submit(handle, request, head(handle));
    assert_eq!(code, codes::OK, "{}", message(&err));
    // SAFETY: written by the submit above.
    let table_id = unsafe { std::slice::from_raw_parts(receipt.created, receipt.created_len) }
        .iter()
        .find(|entry| entry.kind == 1)
        .map(|entry| entry.id)
        .expect("table id");
    let snapshot = receipt.snapshot_id;
    let handle_ref = attached(handle);
    let rows = handle_ref
        .block_on(moraine::ffi_support::inline::inline_net_row_count(
            handle_ref.catalog.reads(),
            table_id,
            0,
            snapshot,
        ))
        .unwrap();
    assert_eq!(rows, 3);
    // SAFETY: freed once each; detached once.
    unsafe {
        moraine_commit_receipt_free(&raw mut receipt);
        moraine_commit_request_free(request);
        moraine_detach(handle);
    }
}

/// An options-only request reports no snapshot and lands its option.
#[test]
fn an_options_only_request_reports_no_snapshot() {
    let lake = TempDir::new("commit-request-options");
    let handle = attach_ok(lake.path());
    let mut arena = StrArena::new();
    let table_id = seed_table(handle, &mut arena);
    let handle_ref = attached(handle);

    let options = new_request();
    assert_eq!(
        add(
            options,
            27,
            &[
                u64_cell(2),
                u64_cell(table_id),
                arena.cell("data_inlining_row_limit"),
                arena.cell("5")
            ]
        ),
        codes::OK
    );
    let (code, mut receipt, err) = submit(handle, options, head(handle));
    assert_eq!(code, codes::OK, "{}", message(&err));
    assert!(!receipt.has_snapshot);
    assert_eq!(receipt.created_len, 0);
    let value = handle_ref
        .block_on(async {
            handle_ref
                .catalog
                .writer()?
                .commit(async |tx| {
                    assert_eq!(
                        tx.option(
                            OptionScope::Table(moraine::TableId::new(table_id)),
                            "data_inlining_row_limit"
                        )
                        .await?
                        .as_deref(),
                        Some("5")
                    );
                    Ok(())
                })
                .await
        })
        .is_ok();
    assert!(value);
    // SAFETY: freed once each; detached once.
    unsafe {
        moraine_commit_receipt_free(&raw mut receipt);
        moraine_commit_request_free(options);
        moraine_detach(handle);
    }
}

/// A submit cancelled after it began may still land, so it reports an
/// unknown outcome rather than a plain interrupt.
#[test]
fn a_submit_cancelled_after_it_began_reports_an_unknown_outcome() {
    unsafe extern "C" fn from_the_third_poll(context: *mut c_void) -> bool {
        // SAFETY: the test passes a live counter.
        unsafe { &*context.cast::<AtomicUsize>() }.fetch_add(1, Ordering::SeqCst) >= 2
    }
    let lake = TempDir::new("commit-request-cancelled");
    let handle = attach_ok(lake.path());
    let mut arena = StrArena::new();
    let table_id = seed_table(handle, &mut arena);

    let options = new_request();
    assert_eq!(
        add(
            options,
            27,
            &[
                u64_cell(2),
                u64_cell(table_id),
                arena.cell("data_inlining_row_limit"),
                arena.cell("5")
            ]
        ),
        codes::OK
    );
    let polls = AtomicUsize::new(0);
    crate::runtime::stall_next_commit_after_it_begins(Duration::from_secs(5));
    let mut receipt = MoraineCommitReceipt::default();
    let mut err = MoraineError::default();
    // SAFETY: both handles are live; outputs are valid local slots; the
    // probe context outlives the call.
    let code = unsafe {
        moraine_commit_request_submit(
            handle,
            options,
            head(handle),
            &raw mut receipt,
            Some(from_the_third_poll),
            (&raw const polls).cast_mut().cast(),
            &raw mut err,
        )
    };
    assert_eq!(code, codes::COMMIT_OUTCOME_UNKNOWN, "{}", message(&err));
    // SAFETY: freed once each; detached once.
    unsafe {
        crate::abi::moraine_error_free(err.message);
        moraine_commit_request_free(options);
        moraine_detach(handle);
    }
}

/// Malformed records are refused when added, naming the operation.
#[test]
fn malformed_records_are_invalid_arguments() {
    let request = new_request();
    let mut arena = StrArena::new();
    assert_eq!(add(request, 0, &[u64_cell(1)]), codes::INVALID_ARGUMENT);
    assert_eq!(add(request, 99, &[]), codes::INVALID_ARGUMENT);
    assert_eq!(
        add_detail(
            request,
            0,
            &[
                arena.cell("id"),
                arena.cell("BIGINT"),
                bool_cell(true),
                null_cell(),
                u64_cell(0)
            ]
        ),
        codes::INVALID_ARGUMENT,
        "a column detail needs a table operation before it"
    );
    assert_eq!(
        add(request, 5, &[arena.cell("not a number")]),
        codes::INVALID_ARGUMENT
    );
    // SAFETY: freed once.
    unsafe { moraine_commit_request_free(request) };
}

/// Commit information and inline file deletions cross as records 31 and 32.
#[test]
fn commit_info_and_inline_file_deletes_cross_the_boundary() {
    let lake = TempDir::new("commit-request-file-deletes");
    let handle = attach_ok(lake.path());
    let mut arena = StrArena::new();
    let table_id = seed_table(handle, &mut arena);

    let request = new_request();
    assert_eq!(
        add(request, 31, &[arena.cell("alex"), null_cell(), null_cell()]),
        codes::OK
    );
    let mut cells = vec![u64_cell(7)];
    cells.extend(existing(table_id));
    cells.extend([
        arena.cell("orders-1.parquet"),
        bool_cell(true),
        arena.cell("parquet"),
        u64_cell(10),
        u64_cell(1_000),
        u64_cell(100),
        null_cell(),
    ]);
    assert_eq!(add(request, 19, &cells), codes::OK);
    let mut cells = Vec::new();
    cells.extend(existing(table_id));
    cells.extend(created(7));
    cells.extend([u64_cell(2), u64_cell(5)]);
    assert_eq!(add(request, 32, &cells), codes::OK);
    let (code, mut receipt, err) = submit(handle, request, head(handle));
    assert_eq!(code, codes::OK, "{}", message(&err));
    // SAFETY: written by the submit above.
    let file_id = unsafe { std::slice::from_raw_parts(receipt.created, receipt.created_len) }
        .iter()
        .find(|entry| entry.kind == 5)
        .map(|entry| entry.id)
        .expect("file id");
    let snapshot = receipt.snapshot_id;

    let handle_ref = attached(handle);
    let deletes = handle_ref
        .block_on(moraine::ffi_support::inline::inline_file_deletes(
            handle_ref.catalog.reads(),
            table_id,
        ))
        .unwrap();
    assert_eq!(
        deletes,
        vec![(file_id, 2, snapshot), (file_id, 5, snapshot)]
    );
    // SAFETY: freed once each; detached once.
    unsafe {
        moraine_commit_receipt_free(&raw mut receipt);
        moraine_commit_request_free(request);
        moraine_detach(handle);
    }
}

/// A table's identity, a column's initial default, and a file's provisional
/// column ids cross as trailing cells and a column-reference detail.
#[test]
fn identity_initial_default_and_column_refs_cross_the_boundary() {
    let lake = TempDir::new("commit-request-identity");
    let handle = attach_ok(lake.path());
    let mut arena = StrArena::new();
    let seeded = seed_table(handle, &mut arena);

    let request = new_request();
    let mut cells = vec![u64_cell(1)];
    cells.extend(existing(0));
    cells.extend([
        arena.cell("events"),
        arena.cell("0190f5a0-0000-7000-8000-000000000042"),
        arena.cell("custom/events/"),
        bool_cell(true),
    ]);
    assert_eq!(add(request, 2, &cells), codes::OK);
    add_bigint_column(request, &mut arena, "id");
    add_bigint_column(request, &mut arena, "amount");
    let mut cells = vec![u64_cell(2)];
    cells.extend(existing(seeded));
    assert_eq!(add(request, 6, &cells), codes::OK);
    let column = [
        arena.cell("c"),
        arena.cell("BIGINT"),
        bool_cell(true),
        arena.cell("7"),
        u64_cell(0),
        arena.cell("literal"),
        null_cell(),
        arena.cell("7"),
    ];
    assert_eq!(add_detail(request, 0, &column), codes::OK);
    let mut cells = vec![u64_cell(3)];
    cells.extend(created(1));
    cells.extend([
        arena.cell("events-1.parquet"),
        bool_cell(true),
        arena.cell("parquet"),
        u64_cell(10),
        u64_cell(1_000),
        u64_cell(100),
        null_cell(),
    ]);
    assert_eq!(add(request, 19, &cells), codes::OK);
    let stats = [
        u64_cell(900),
        u64_cell(10),
        u64_cell(10),
        u64_cell(0),
        arena.cell("1"),
        arena.cell("9"),
        null_cell(),
        null_cell(),
    ];
    assert_eq!(add_detail(request, 6, &stats), codes::OK);
    assert_eq!(
        add_detail(
            request,
            8,
            &[u64_cell(900), u64_cell(2), u64_cell(1), u64_cell(1)]
        ),
        codes::OK
    );

    let (code, mut receipt, err) = submit(handle, request, head(handle));
    assert_eq!(code, codes::OK, "{}", message(&err));
    // SAFETY: written by the submit above.
    let created_ids = unsafe { std::slice::from_raw_parts(receipt.created, receipt.created_len) };
    let table = created_ids
        .iter()
        .find(|entry| entry.placeholder == 1)
        .expect("table");
    assert_eq!(table.columns_len, 2);
    // SAFETY: the column array was written with the receipt.
    let amount = unsafe { std::slice::from_raw_parts(table.columns, table.columns_len) }[1];
    let events = moraine::TableId::new(table.id);

    let handle_ref = attached(handle);
    handle_ref
        .block_on(async {
            let scope = handle_ref.catalog.reads().read_scope().await?;
            let info = scope.table_by_id(events).await?.expect("events");
            assert_eq!(info.name, "events");
            let mut stats = moraine::ffi_support::metadata_cursor::MetadataCursor::open(
                handle_ref.catalog.reads(),
                moraine::ffi_support::staged::TableKind::FileColumnStats,
                Some(events.get()),
                None,
            )
            .await?;
            let records = stats.file_column_stats().await?.records;
            assert_eq!(records.len(), 1);
            assert_eq!(records[0].column_id, amount);
            Ok::<_, moraine::Error>(())
        })
        .unwrap();
    // SAFETY: freed once each; detached once.
    unsafe {
        moraine_commit_receipt_free(&raw mut receipt);
        moraine_commit_request_free(request);
        moraine_detach(handle);
    }
}

/// A view's identity cells and a column tag cross the boundary.
#[test]
fn view_identity_and_column_tags_cross_the_boundary() {
    let lake = TempDir::new("commit-request-view-identity");
    let handle = attach_ok(lake.path());
    let mut arena = StrArena::new();
    let seeded = seed_table(handle, &mut arena);

    let request = new_request();
    let mut cells = vec![u64_cell(1)];
    cells.extend(existing(0));
    cells.extend([
        arena.cell("recent"),
        arena.cell("duckdb"),
        arena.cell("SELECT 1 AS x"),
        arena.cell("0190f5a0-0000-7000-8000-00000000beef"),
        arena.cell("\"x\""),
    ]);
    assert_eq!(add(request, 14, &cells), codes::OK);
    let mut cells = vec![u64_cell(2)];
    cells.extend(existing(0));
    cells.push(arena.cell("items"));
    assert_eq!(add(request, 2, &cells), codes::OK);
    add_bigint_column(request, &mut arena, "id");
    let mut cells = Vec::new();
    cells.extend(created(2));
    cells.extend([u64_cell(2), u64_cell(2), u64_cell(0)]);
    cells.extend([arena.cell("comment"), arena.cell("the id")]);
    assert_eq!(add(request, 35, &cells), codes::OK);
    let _ = seeded;

    let (code, mut receipt, err) = submit(handle, request, head(handle));
    assert_eq!(code, codes::OK, "{}", message(&err));
    // SAFETY: written by the submit above.
    let created_ids = unsafe { std::slice::from_raw_parts(receipt.created, receipt.created_len) };
    assert!(
        created_ids
            .iter()
            .any(|created| created.placeholder == 1 && created.kind == 3),
        "the view placeholder resolves to a view id"
    );
    // SAFETY: freed exactly once; request freed exactly once; detached once.
    unsafe {
        moraine_commit_receipt_free(&raw mut receipt);
        moraine_commit_request_free(request);
        moraine_detach(handle);
    }
}
