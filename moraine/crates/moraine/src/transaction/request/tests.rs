mod maintenance;

use std::sync::Arc;

use object_store::memory::InMemory;

use super::*;
use crate::{
    Error,
    catalog::{
        Catalog, CatalogOptions, ColumnDef, ColumnId, ColumnStats, DataFile, DataFileId,
        OptionScope, PathIdentity, SchemaId, TableId,
    },
};

async fn open() -> Catalog {
    Catalog::open(Arc::new(InMemory::new()), CatalogOptions::default())
        .await
        .unwrap()
}

fn column(name: &str) -> ColumnDef {
    ColumnDef {
        name: name.to_string(),
        column_type: "BIGINT".to_string(),
        nulls_allowed: true,
        ..Default::default()
    }
}

fn parquet(path: &str) -> DataFile {
    DataFile {
        path: path.to_string(),
        path_is_relative: true,
        file_format: "parquet".to_string(),
        record_count: 10,
        file_size_bytes: 1_000,
        footer_size: 100,
        encryption_key: None,
        partition_values: Vec::new(),
        column_stats: Vec::new(),
    }
}

/// A table under `main`, and the snapshot that created it.
async fn seed_table(catalog: &Catalog, name: &str) -> (TableId, SnapshotId) {
    let created = std::sync::Mutex::new(None);
    let snapshot = catalog
        .commit(async |tx| {
            let schema = match tx.schema_by_name("main").await? {
                Some(schema) => schema.id,
                None => tx.create_schema("main").await?,
            };
            let table = tx
                .create_table(schema, name, &[column("a"), column("b")])
                .await?;
            *created.lock().unwrap() = Some(table);
            Ok(())
        })
        .await
        .unwrap();
    (created.into_inner().unwrap().unwrap(), snapshot)
}

/// Placeholders resolve across operations and the receipt maps each to
/// the id the commit allocated.
#[tokio::test]
async fn request_resolves_placeholders_and_reports_created_ids() {
    let catalog = open().await;
    let baseline = catalog
        .commit(async |tx| tx.create_schema("seed").await.map(|_| ()))
        .await
        .unwrap();

    let schema = Placeholder::new(1);
    let table = Placeholder::new(2);
    let file = Placeholder::new(3);
    let receipt = catalog
        .commit_request(&CommitRequest {
            baseline,
            operations: vec![
                RequestOperation::CreateSchema {
                    placeholder: schema,
                    name: "sales".to_string(),
                    identity: None,
                    parent: None,
                },
                RequestOperation::CreateTable {
                    placeholder: table,
                    schema: ObjectRef::Created(schema),
                    name: "orders".to_string(),
                    columns: vec![column("id"), column("amount")],
                    identity: None,
                },
                RequestOperation::RegisterDataFile {
                    placeholder: file,
                    table: ObjectRef::Created(table),
                    file: parquet("orders-1.parquet"),
                    mapping: None,
                    column_refs: Vec::new(),
                },
                RequestOperation::UpdateTableStats {
                    table: ObjectRef::Created(table),
                    counts: TableCounts {
                        record_count: 10,
                        file_size_bytes: 1_000,
                    },
                    baseline: None,
                },
            ],
        })
        .await
        .unwrap();

    let snapshot = receipt.snapshot.expect("a snapshot was minted");
    assert_eq!(snapshot.get(), baseline.get() + 1);
    let created: std::collections::HashMap<_, _> = receipt.created.into_iter().collect();
    let CreatedId::Schema(schema_id) = created[&schema] else {
        panic!("schema placeholder resolved to {:?}", created[&schema]);
    };
    let CreatedId::Table {
        id: table_id,
        columns,
    } = &created[&table]
    else {
        panic!("table placeholder resolved to {:?}", created[&table]);
    };
    let CreatedId::DataFile(file_id) = created[&file] else {
        panic!("file placeholder resolved to {:?}", created[&file]);
    };
    assert_eq!(columns.len(), 2);

    let table_id = *table_id;
    catalog
        .commit(async |tx| {
            let info = tx.table_by_id(table_id).await?.expect("table exists");
            assert_eq!(info.schema_id, schema_id);
            assert_eq!(info.name, "orders");
            let files = tx.data_files_of(table_id).await?;
            assert_eq!(files.len(), 1);
            assert_eq!(files[0].id, file_id);
            let stats = tx.table_stats(table_id).await?.expect("stats recorded");
            assert_eq!(stats.record_count, 10);
            Ok(())
        })
        .await
        .unwrap();
}

/// A commit landing after the request's baseline that touches the same
/// table is a conflict, even when the head is quiet while the request runs.
#[tokio::test]
async fn request_conflicts_with_an_alteration_after_its_baseline() {
    let catalog = open().await;
    let (table, baseline) = seed_table(&catalog, "orders").await;
    catalog
        .commit(async |tx| tx.add_column(table, &column("c")).await.map(|_| ()))
        .await
        .unwrap();

    let error = catalog
        .commit_request(&CommitRequest {
            baseline,
            operations: vec![RequestOperation::RegisterDataFile {
                placeholder: Placeholder::new(1),
                table: ObjectRef::Existing(table),
                file: parquet("orders-1.parquet"),
                mapping: None,
                column_refs: Vec::new(),
            }],
        })
        .await
        .unwrap_err();
    assert!(matches!(error, Error::CommitConflict(_)), "{error}");
    assert!(error.to_string().contains("conflict"));

    catalog
        .commit(async |tx| {
            assert!(tx.data_files_of(table).await?.is_empty());
            Ok(())
        })
        .await
        .unwrap();
}

/// Commits after the baseline that only append, or touch other tables,
/// leave the request benign.
#[tokio::test]
async fn request_tolerates_benign_commits_after_its_baseline() {
    let catalog = open().await;
    let (orders, _) = seed_table(&catalog, "orders").await;
    let (events, baseline) = seed_table(&catalog, "events").await;
    catalog
        .commit(async |tx| {
            tx.register_data_file(orders, parquet("orders-0.parquet"))
                .await?;
            tx.add_column(events, &column("c")).await?;
            Ok(())
        })
        .await
        .unwrap();

    let receipt = catalog
        .commit_request(&CommitRequest {
            baseline,
            operations: vec![RequestOperation::RegisterDataFile {
                placeholder: Placeholder::new(1),
                table: ObjectRef::Existing(orders),
                file: parquet("orders-1.parquet"),
                mapping: None,
                column_refs: Vec::new(),
            }],
        })
        .await
        .unwrap();
    assert_eq!(
        receipt.snapshot.map(SnapshotId::get),
        Some(baseline.get() + 2)
    );
}

/// An options-only request mints no snapshot.
#[tokio::test]
async fn options_only_request_mints_no_snapshot() {
    let catalog = open().await;
    let (_, baseline) = seed_table(&catalog, "orders").await;

    let receipt = catalog
        .commit_request(&CommitRequest {
            baseline,
            operations: vec![RequestOperation::SetOption {
                scope: OptionRef::Existing(OptionScope::Global),
                key: "data_inlining_row_limit".to_string(),
                value: "10".to_string(),
            }],
        })
        .await
        .unwrap();
    assert_eq!(receipt.snapshot, None);
    assert!(receipt.created.is_empty());

    catalog
        .commit(async |tx| {
            assert_eq!(tx.current_snapshot().id, baseline);
            assert_eq!(
                tx.option(OptionScope::Global, "data_inlining_row_limit")
                    .await?
                    .as_deref(),
                Some("10")
            );
            Ok(())
        })
        .await
        .unwrap();
}

/// A reference to a placeholder no earlier operation created, or a
/// baseline ahead of the head, is refused before anything is staged.
#[tokio::test]
async fn malformed_requests_are_refused() {
    let catalog = open().await;
    let (table, baseline) = seed_table(&catalog, "orders").await;

    let dangling = catalog
        .commit_request(&CommitRequest {
            baseline,
            operations: vec![RequestOperation::RegisterDataFile {
                placeholder: Placeholder::new(1),
                table: ObjectRef::Created(Placeholder::new(9)),
                file: parquet("orders-1.parquet"),
                mapping: None,
                column_refs: Vec::new(),
            }],
        })
        .await
        .unwrap_err();
    assert!(matches!(dangling, Error::Constraint(_)), "{dangling}");

    let ahead = catalog
        .commit_request(&CommitRequest {
            baseline: SnapshotId::new(baseline.get() + 5),
            operations: vec![RequestOperation::DropTable { table }],
        })
        .await
        .unwrap_err();
    assert!(matches!(ahead, Error::Constraint(_)), "{ahead}");

    catalog
        .commit(async |tx| {
            assert!(tx.table_by_id(table).await?.is_some());
            Ok(())
        })
        .await
        .unwrap();
}

/// Commit information lands on the snapshot record, and a request that
/// sets it alone still mints nothing.
#[tokio::test]
async fn commit_info_lands_on_the_snapshot_record() {
    let catalog = open().await;
    let (_, baseline) = seed_table(&catalog, "orders").await;

    let receipt = catalog
        .commit_request(&CommitRequest {
            baseline,
            operations: vec![
                RequestOperation::SetCommitInfo {
                    author: Some("alex".to_string()),
                    commit_message: Some("nightly load".to_string()),
                    commit_extra_info: None,
                },
                RequestOperation::CreateSchema {
                    placeholder: Placeholder::new(1),
                    name: "sales".to_string(),
                    identity: None,
                    parent: None,
                },
            ],
        })
        .await
        .unwrap();
    let snapshot = receipt.snapshot.unwrap();

    let mut cursor = crate::ffi_support::metadata_cursor::MetadataCursor::open(
        &catalog,
        crate::ffi_support::staged::TableKind::Snapshot,
        None,
        None,
    )
    .await
    .unwrap();
    let records = cursor.snapshots().await.unwrap().records;
    let record = records
        .iter()
        .find(|record| record.snapshot_id == snapshot.get())
        .expect("the minted snapshot");
    assert_eq!(record.author.as_deref(), Some("alex"));
    assert_eq!(record.commit_message.as_deref(), Some("nightly load"));
    assert_eq!(record.commit_extra_info, None);

    let info_only = catalog
        .commit_request(&CommitRequest {
            baseline: snapshot,
            operations: vec![RequestOperation::SetCommitInfo {
                author: Some("nobody".to_string()),
                commit_message: None,
                commit_extra_info: None,
            }],
        })
        .await
        .unwrap();
    assert_eq!(info_only.snapshot, None);
}

/// Inline file deletions record the named positions against the data file
/// at the commit's snapshot, and refuse an unknown file or no rows.
#[tokio::test]
async fn inline_file_deletes_record_positions() {
    let catalog = open().await;
    let (table, baseline) = seed_table(&catalog, "orders").await;
    let file = Placeholder::new(1);
    let registered = catalog
        .commit_request(&CommitRequest {
            baseline,
            operations: vec![RequestOperation::RegisterDataFile {
                placeholder: file,
                table: ObjectRef::Existing(table),
                file: parquet("orders-1.parquet"),
                mapping: None,
                column_refs: Vec::new(),
            }],
        })
        .await
        .unwrap();
    let CreatedId::DataFile(file_id) = registered.created[0].1 else {
        panic!("file placeholder resolved to {:?}", registered.created[0].1);
    };

    let deleted = catalog
        .commit_request(&CommitRequest {
            baseline: registered.snapshot.unwrap(),
            operations: vec![RequestOperation::InlineFileDelete {
                table: ObjectRef::Existing(table),
                data_file: ObjectRef::Existing(file_id),
                row_ids: vec![2, 5],
            }],
        })
        .await
        .unwrap();
    let snapshot = deleted.snapshot.unwrap().get();
    assert_eq!(
        crate::ffi_support::inline::inline_file_deletes(&catalog, table.get())
            .await
            .unwrap(),
        vec![(file_id.get(), 2, snapshot), (file_id.get(), 5, snapshot)]
    );

    let unknown_file = catalog
        .commit_request(&CommitRequest {
            baseline: deleted.snapshot.unwrap(),
            operations: vec![RequestOperation::InlineFileDelete {
                table: ObjectRef::Existing(table),
                data_file: ObjectRef::Existing(DataFileId::new(file_id.get() + 50)),
                row_ids: vec![1],
            }],
        })
        .await
        .unwrap_err();
    assert!(matches!(unknown_file, Error::NotFound(_)), "{unknown_file}");
    let no_rows = catalog
        .commit_request(&CommitRequest {
            baseline: deleted.snapshot.unwrap(),
            operations: vec![RequestOperation::InlineFileDelete {
                table: ObjectRef::Existing(table),
                data_file: ObjectRef::Existing(file_id),
                row_ids: Vec::new(),
            }],
        })
        .await
        .unwrap_err();
    assert!(matches!(no_rows, Error::Constraint(_)), "{no_rows}");
}

/// A preserved row-id start keeps the rows' identities and moves the
/// table's counter past them.
#[tokio::test]
async fn preserved_inline_row_ids_are_kept() {
    let catalog = open().await;
    let (table, baseline) = seed_table(&catalog, "orders").await;
    let chunk = |rows: u64| crate::catalog::InlineChunk {
        schema_version: 0,
        arrow_schema: b"schema".to_vec(),
        arrow_body: b"body".to_vec(),
        row_count: rows,
    };

    let preserved = catalog
        .commit_request(&CommitRequest {
            baseline,
            operations: vec![RequestOperation::InlineInsert {
                table: ObjectRef::Existing(table),
                chunk: chunk(3),
                row_id_start: Some(100),
            }],
        })
        .await
        .unwrap();
    let allocated = catalog
        .commit_request(&CommitRequest {
            baseline: preserved.snapshot.unwrap(),
            operations: vec![RequestOperation::InlineInsert {
                table: ObjectRef::Existing(table),
                chunk: chunk(2),
                row_id_start: None,
            }],
        })
        .await
        .unwrap();

    let record = crate::ffi_support::inline::scan_inline(
        &catalog,
        table.get(),
        crate::ffi_support::inline::InlineScanKind::Table,
        allocated.snapshot.unwrap().get(),
        0,
        None,
    )
    .await
    .unwrap();
    let mut row_ids: Vec<u64> = record.rows.iter().map(|row| row.row_id).collect();
    row_ids.sort_unstable();
    assert_eq!(row_ids, vec![100, 101, 102, 103, 104]);
}

/// Statistics authored against the baseline carry onto a premise another
/// append moved: counts as the client's difference, bounds widened by type.
#[tokio::test]
async fn request_statistics_rebase_over_a_concurrent_append() {
    let catalog = open().await;
    let (table, baseline) = seed_table(&catalog, "orders").await;
    let column = {
        let found = std::sync::Mutex::new(None);
        catalog
            .commit(async |tx| {
                *found.lock().unwrap() = Some(tx.columns_of(table).await?[0].id);
                Ok(())
            })
            .await
            .unwrap();
        found.into_inner().unwrap().unwrap()
    };
    let baseline_counts = TableCounts {
        record_count: 0,
        file_size_bytes: 0,
    };
    let bounds = |min: &str, max: &str| ColumnStats {
        contains_null: Some(false),
        contains_nan: None,
        min_value: Some(min.to_string()),
        max_value: Some(max.to_string()),
        extra_stats: None,
        min_is_exact: Some(true),
        max_is_exact: Some(true),
    };

    // Another writer appends ten rows between our baseline and our commit.
    catalog
        .commit(async |tx| {
            tx.register_data_file(table, parquet("orders-0.parquet"))
                .await?;
            tx.update_column_stats(table, column, bounds("5", "50"))
                .await
        })
        .await
        .unwrap();

    let receipt = catalog
        .commit_request(&CommitRequest {
            baseline,
            operations: vec![
                RequestOperation::RegisterDataFile {
                    placeholder: Placeholder::new(1),
                    table: ObjectRef::Existing(table),
                    file: parquet("orders-1.parquet"),
                    mapping: None,
                    column_refs: Vec::new(),
                },
                RequestOperation::UpdateTableStats {
                    table: ObjectRef::Existing(table),
                    counts: TableCounts {
                        record_count: 10,
                        file_size_bytes: 1_000,
                    },
                    baseline: Some(baseline_counts),
                },
                RequestOperation::UpdateColumnStats {
                    table: ObjectRef::Existing(table),
                    column: ColumnRef::Existing(column),
                    stats: bounds("1", "20"),
                    baseline: Some(ColumnStats::default()),
                },
            ],
        })
        .await
        .unwrap();
    assert!(receipt.snapshot.is_some());

    catalog
        .commit(async |tx| {
            let stats = tx.table_stats(table).await?.expect("stats");
            assert_eq!(stats.record_count, 20);
            assert_eq!(stats.file_size_bytes, 2_000);
            let column_stats = tx.column_stats(table, column).await?.expect("column stats");
            assert_eq!(column_stats.min_value.as_deref(), Some("1"));
            assert_eq!(column_stats.max_value.as_deref(), Some("50"));
            assert_eq!(column_stats.min_is_exact, Some(true));
            Ok(())
        })
        .await
        .unwrap();
}

/// A created table keeps the identity the client assigned, and a column
/// added with an initial default records it.
#[tokio::test]
async fn identity_and_initial_defaults_land_on_the_records() {
    let catalog = open().await;
    let (table, baseline) = seed_table(&catalog, "orders").await;
    let created = Placeholder::new(1);
    let receipt = catalog
        .commit_request(&CommitRequest {
            baseline,
            operations: vec![
                RequestOperation::CreateTable {
                    placeholder: created,
                    schema: ObjectRef::Existing(SchemaId::new(0)),
                    name: "events".to_string(),
                    columns: vec![column("id")],
                    identity: Some(PathIdentity {
                        uuid: "0190f5a0-0000-7000-8000-000000000042".to_string(),
                        path: "custom/events/".to_string(),
                        path_is_relative: true,
                    }),
                },
                RequestOperation::AddColumn {
                    placeholder: Placeholder::new(2),
                    table: ObjectRef::Existing(table),
                    def: ColumnDef {
                        initial_default: Some("7".to_string()),
                        default_value: Some("7".to_string()),
                        default_value_type: Some("literal".to_string()),
                        ..column("c")
                    },
                },
            ],
        })
        .await
        .unwrap();
    let CreatedId::Table { id: events, .. } = &receipt.created[0].1 else {
        panic!("table placeholder resolved to {:?}", receipt.created[0].1);
    };
    let CreatedId::Column(added) = receipt.created[1].1 else {
        panic!("column placeholder resolved to {:?}", receipt.created[1].1);
    };

    let mut tables = crate::ffi_support::metadata_cursor::MetadataCursor::open(
        &catalog,
        crate::ffi_support::staged::TableKind::Table,
        Some(events.get()),
        None,
    )
    .await
    .unwrap();
    let record = tables.tables().await.unwrap().records.remove(0);
    assert_eq!(record.table_uuid, "0190f5a0-0000-7000-8000-000000000042");
    assert_eq!(record.path, "custom/events/");
    assert!(record.path_is_relative);

    let mut columns = crate::ffi_support::metadata_cursor::MetadataCursor::open(
        &catalog,
        crate::ffi_support::staged::TableKind::Column,
        Some(table.get()),
        None,
    )
    .await
    .unwrap();
    let records = columns.columns().await.unwrap().records;
    let column = records
        .iter()
        .find(|record| record.column_id == added.get())
        .expect("the added column");
    assert_eq!(column.initial_default.as_deref(), Some("7"));
    assert_eq!(column.default_value_type.as_deref(), Some("literal"));
}

/// File statistics naming a created table's columns by provisional id
/// resolve to the ids the commit allocated.
#[tokio::test]
async fn file_statistics_resolve_created_columns() {
    let catalog = open().await;
    let baseline = catalog
        .commit(async |tx| tx.create_schema("seed").await.map(|_| ()))
        .await
        .unwrap();
    let table = Placeholder::new(1);
    let mut file = parquet("orders-1.parquet");
    file.column_stats = vec![crate::catalog::FileColumnStats {
        column_id: ColumnId::new(900),
        column_size_bytes: 10,
        value_count: Some(10),
        null_count: Some(0),
        min_value: Some("1".to_string()),
        max_value: Some("9".to_string()),
        contains_nan: None,
        extra_stats: None,
        variant_stats: Vec::new(),
    }];
    let receipt = catalog
        .commit_request(&CommitRequest {
            baseline,
            operations: vec![
                RequestOperation::CreateTable {
                    placeholder: table,
                    schema: ObjectRef::Existing(SchemaId::new(0)),
                    name: "orders".to_string(),
                    columns: vec![column("id"), column("amount")],
                    identity: None,
                },
                RequestOperation::RegisterDataFile {
                    placeholder: Placeholder::new(2),
                    table: ObjectRef::Created(table),
                    file,
                    mapping: None,
                    column_refs: vec![(ColumnId::new(900), ColumnRef::Defined { table, index: 1 })],
                },
            ],
        })
        .await
        .unwrap();
    let CreatedId::Table { id, columns } = &receipt.created[0].1 else {
        panic!("table placeholder resolved to {:?}", receipt.created[0].1);
    };

    let mut stats = crate::ffi_support::metadata_cursor::MetadataCursor::open(
        &catalog,
        crate::ffi_support::staged::TableKind::FileColumnStats,
        Some(id.get()),
        None,
    )
    .await
    .unwrap();
    let records = stats.file_column_stats().await.unwrap().records;
    assert_eq!(records.len(), 1);
    assert_eq!(records[0].column_id, columns[1].get());
}

/// A created schema keeps the identity the client assigned.
#[tokio::test]
async fn created_schemas_keep_their_identity() {
    let catalog = open().await;
    let (_, baseline) = seed_table(&catalog, "orders").await;
    let schema_receipt = catalog
        .commit_request(&CommitRequest {
            baseline,
            operations: vec![RequestOperation::CreateSchema {
                placeholder: Placeholder::new(9),
                name: "archive".to_string(),
                identity: Some(PathIdentity {
                    uuid: "0190f5a0-0000-7000-8000-000000000099".to_string(),
                    path: "cold/archive/".to_string(),
                    path_is_relative: false,
                }),
                parent: None,
            }],
        })
        .await
        .unwrap();
    let CreatedId::Schema(archive) = schema_receipt.created[0].1 else {
        panic!(
            "schema placeholder resolved to {:?}",
            schema_receipt.created[0].1
        );
    };
    let mut schemas = crate::ffi_support::metadata_cursor::MetadataCursor::open(
        &catalog,
        crate::ffi_support::staged::TableKind::Schema,
        None,
        None,
    )
    .await
    .unwrap();
    let schema = schemas
        .schemas()
        .await
        .unwrap()
        .records
        .into_iter()
        .find(|record| record.schema_id == archive.get())
        .expect("the created schema");
    assert_eq!(schema.schema_uuid, "0190f5a0-0000-7000-8000-000000000099");
    assert_eq!(schema.path, "cold/archive/");
    assert!(!schema.path_is_relative);
}

/// One delete-file registration against `data_file`, optionally replacing
/// an earlier one.
async fn register_delete(
    catalog: &Catalog,
    baseline: SnapshotId,
    table: TableId,
    data_file: DataFileId,
    path: &str,
    replacing: Option<ReplacedDeleteFile>,
) -> Result<CommitReceipt> {
    catalog
        .commit_request(&CommitRequest {
            baseline,
            operations: vec![RequestOperation::RegisterDeleteFile {
                placeholder: Placeholder::new(1),
                table: ObjectRef::Existing(table),
                data_file: ObjectRef::Existing(data_file),
                file: DeleteFile {
                    data_file_id: data_file,
                    path: path.to_string(),
                    path_is_relative: true,
                    format: "parquet".to_string(),
                    delete_count: 1,
                    file_size_bytes: 10,
                    footer_size: 1,
                    encryption_key: None,
                },
                replacing,
            }],
        })
        .await
}

/// A delete file replacing the data file's live one removes the old record
/// outright and schedules its file; naming the wrong file is refused.
#[tokio::test]
async fn a_replacing_delete_file_removes_the_old_record_outright() {
    let catalog = open().await;
    let (table, baseline) = seed_table(&catalog, "orders").await;
    let registered = catalog
        .commit_request(&CommitRequest {
            baseline,
            operations: vec![RequestOperation::RegisterDataFile {
                placeholder: Placeholder::new(1),
                table: ObjectRef::Existing(table),
                file: parquet("orders-1.parquet"),
                mapping: None,
                column_refs: Vec::new(),
            }],
        })
        .await
        .unwrap();
    let CreatedId::DataFile(data_file) = registered.created[0].1 else {
        panic!("file placeholder resolved to {:?}", registered.created[0].1);
    };
    let first = register_delete(
        &catalog,
        registered.snapshot.unwrap(),
        table,
        data_file,
        "orders-1-del-1.parquet",
        None,
    )
    .await
    .unwrap();
    let CreatedId::DeleteFile(old) = first.created[0].1 else {
        panic!(
            "delete file placeholder resolved to {:?}",
            first.created[0].1
        );
    };
    let replaced = |id: DeleteFileId| ReplacedDeleteFile {
        id,
        path: "main/orders/orders-1-del-1.parquet".to_string(),
        path_is_relative: true,
        deletes_since: first.snapshot,
    };

    let wrong = register_delete(
        &catalog,
        first.snapshot.unwrap(),
        table,
        data_file,
        "orders-1-del-2.parquet",
        Some(replaced(DeleteFileId::new(old.get() + 40))),
    )
    .await
    .unwrap_err();
    assert!(matches!(wrong, Error::Constraint(_)), "{wrong}");
    let second = register_delete(
        &catalog,
        first.snapshot.unwrap(),
        table,
        data_file,
        "orders-1-del-2.parquet",
        Some(replaced(old)),
    )
    .await
    .unwrap();
    let CreatedId::DeleteFile(new) = second.created[0].1 else {
        panic!(
            "delete file placeholder resolved to {:?}",
            second.created[0].1
        );
    };

    let mut deletes = crate::ffi_support::metadata_cursor::MetadataCursor::open(
        &catalog,
        crate::ffi_support::staged::TableKind::DeleteFile,
        Some(table.get()),
        None,
    )
    .await
    .unwrap();
    let records = deletes.delete_files().await.unwrap().records;
    let ids: Vec<u64> = records.iter().map(|record| record.delete_file_id).collect();
    assert_eq!(
        ids,
        vec![new.get()],
        "the old record left no history mirror"
    );
    assert_eq!(records[0].begin_snapshot, first.snapshot.unwrap().get());
    assert_eq!(records[0].partial_max, second.snapshot.map(SnapshotId::get));
    let mut scheduled = crate::ffi_support::metadata_cursor::MetadataCursor::open(
        &catalog,
        crate::ffi_support::staged::TableKind::FilesScheduledForDeletion,
        None,
        None,
    )
    .await
    .unwrap();
    let scheduled = scheduled.scheduled_deletions().await.unwrap().records;
    assert_eq!(scheduled.len(), 1);
    assert_eq!(scheduled[0].data_file_id, old.get());
    assert_eq!(scheduled[0].path, "main/orders/orders-1-del-1.parquet");
}

/// A flush bounded at the snapshot it read drains those chunks into the
/// flushed file and leaves chunks inlined above it in place.
#[tokio::test]
async fn a_bounded_flush_leaves_later_inline_chunks() {
    let catalog = open().await;
    let (table, baseline) = seed_table(&catalog, "orders").await;
    let chunk = |rows: u64| crate::catalog::InlineChunk {
        schema_version: 0,
        arrow_schema: b"schema".to_vec(),
        arrow_body: b"body".to_vec(),
        row_count: rows,
    };
    let inline = |baseline, rows| CommitRequest {
        baseline,
        operations: vec![RequestOperation::InlineInsert {
            table: ObjectRef::Existing(table),
            chunk: chunk(rows),
            row_id_start: None,
        }],
    };
    let first = catalog.commit_request(&inline(baseline, 3)).await.unwrap();
    let read_at = first.snapshot.unwrap();
    let second = catalog.commit_request(&inline(read_at, 2)).await.unwrap();

    let mut file = parquet("orders-flush.parquet");
    file.record_count = 3;
    let flushed = catalog
        .commit_request(&CommitRequest {
            baseline: second.snapshot.unwrap(),
            operations: vec![RequestOperation::FlushInlinedData {
                table,
                schema_version: 0,
                flush_snapshot: read_at,
                placeholders: Vec::new(),
                flushed: vec![crate::catalog::FlushedDataFile {
                    file,
                    row_id_start: 0,
                    begin_snapshot: read_at,
                    partial_max: None,
                }],
            }],
        })
        .await
        .unwrap();

    let record = crate::ffi_support::inline::scan_inline(
        &catalog,
        table.get(),
        crate::ffi_support::inline::InlineScanKind::Table,
        flushed.snapshot.unwrap().get(),
        0,
        None,
    )
    .await
    .unwrap();
    let mut row_ids: Vec<u64> = record.rows.iter().map(|row| row.row_id).collect();
    row_ids.sort_unstable();
    assert_eq!(
        row_ids,
        vec![3, 4],
        "the later chunk survives the bounded flush"
    );
    catalog
        .commit(async |tx| {
            let files = tx.data_files_of(table).await?;
            assert_eq!(files.len(), 1);
            assert_eq!(files[0].row_id_start, Some(0));
            assert_eq!(tx.table_stats(table).await?.expect("stats").record_count, 5);
            Ok(())
        })
        .await
        .unwrap();
}

/// Two registered files merged into one: the table, the source ids, and
/// the snapshots that registered each source and the merge.
struct Merged {
    table: TableId,
    sources: (DataFileId, DataFileId),
    first: SnapshotId,
    second: SnapshotId,
}

async fn merge_two_files(catalog: &Catalog) -> Merged {
    let (table, baseline) = seed_table(catalog, "orders").await;
    let register = |baseline, path: &str| {
        let mut file = parquet(path);
        file.column_stats = vec![crate::catalog::FileColumnStats {
            column_id: ColumnId::new(1),
            column_size_bytes: 10,
            value_count: Some(10),
            null_count: Some(0),
            min_value: Some("1".to_string()),
            max_value: Some("9".to_string()),
            contains_nan: None,
            extra_stats: None,
            variant_stats: Vec::new(),
        }];
        CommitRequest {
            baseline,
            operations: vec![RequestOperation::RegisterDataFile {
                placeholder: Placeholder::new(1),
                table: ObjectRef::Existing(table),
                file,
                mapping: None,
                column_refs: Vec::new(),
            }],
        }
    };
    let first = catalog
        .commit_request(&register(baseline, "orders-1.parquet"))
        .await
        .unwrap();
    let second = catalog
        .commit_request(&register(first.snapshot.unwrap(), "orders-2.parquet"))
        .await
        .unwrap();
    let source_id = |receipt: &CommitReceipt| match receipt.created[0].1 {
        CreatedId::DataFile(id) => id,
        ref other => panic!("file placeholder resolved to {other:?}"),
    };
    let sources = (source_id(&first), source_id(&second));
    let source = |id: DataFileId, path: &str| MergedSource {
        id,
        path: path.to_string(),
        path_is_relative: true,
    };
    let mut merged = parquet("orders-merged.parquet");
    merged.record_count = 20;
    catalog
        .commit_request(&CommitRequest {
            baseline: second.snapshot.unwrap(),
            operations: vec![RequestOperation::MergeDataFiles {
                table,
                sources: vec![
                    source(sources.0, "main/orders/orders-1.parquet"),
                    source(sources.1, "main/orders/orders-2.parquet"),
                ],
                outputs: vec![crate::catalog::FlushedDataFile {
                    file: merged,
                    row_id_start: 0,
                    begin_snapshot: first.snapshot.unwrap(),
                    partial_max: second.snapshot,
                }],
            }],
        })
        .await
        .unwrap();
    Merged {
        table,
        sources,
        first: first.snapshot.unwrap(),
        second: second.snapshot.unwrap(),
    }
}

/// A merge removes its sources outright with their statistics and registers
/// the output under the sources' row ids and first snapshot.
#[tokio::test]
async fn a_merge_replaces_its_sources_outright() {
    let catalog = open().await;
    let merged = merge_two_files(&catalog).await;
    let files = crate::ffi_support::metadata_cursor::MetadataCursor::open(
        &catalog,
        crate::ffi_support::staged::TableKind::DataFile,
        Some(merged.table.get()),
        None,
    )
    .await
    .unwrap()
    .data_files()
    .await
    .unwrap()
    .records;
    assert_eq!(files.len(), 1, "the sources left no history mirrors");
    assert_eq!(files[0].begin_snapshot, merged.first.get());
    assert_eq!(files[0].partial_max, Some(merged.second.get()));
    assert_eq!(files[0].row_id_start, Some(0));
    let stats = crate::ffi_support::metadata_cursor::MetadataCursor::open(
        &catalog,
        crate::ffi_support::staged::TableKind::FileColumnStats,
        Some(merged.table.get()),
        None,
    )
    .await
    .unwrap()
    .file_column_stats()
    .await
    .unwrap()
    .records;
    assert!(
        stats
            .iter()
            .all(|record| record.data_file_id == files[0].data_file_id)
    );
}

/// A merge schedules its sources for removal and moves the table's bytes
/// without changing its row count.
#[tokio::test]
async fn a_merge_schedules_sources_and_keeps_counts() {
    let catalog = open().await;
    let merged = merge_two_files(&catalog).await;
    let scheduled = crate::ffi_support::metadata_cursor::MetadataCursor::open(
        &catalog,
        crate::ffi_support::staged::TableKind::FilesScheduledForDeletion,
        None,
        None,
    )
    .await
    .unwrap()
    .scheduled_deletions()
    .await
    .unwrap()
    .records;
    let mut scheduled_ids: Vec<u64> = scheduled.iter().map(|record| record.data_file_id).collect();
    scheduled_ids.sort_unstable();
    assert_eq!(
        scheduled_ids,
        vec![merged.sources.0.get(), merged.sources.1.get()]
    );
    catalog
        .commit(async |tx| {
            let stats = tx.table_stats(merged.table).await?.expect("stats");
            assert_eq!(stats.record_count, 20);
            assert_eq!(stats.file_size_bytes, 1_000);
            Ok(())
        })
        .await
        .unwrap();
}

/// A delete rewrite ends the source and its delete file with history,
/// registers the output at the commit under the preserved row ids, and
/// keeps the gross row count.
#[tokio::test]
async fn a_rewrite_ends_its_source_with_history() {
    let catalog = open().await;
    let (table, baseline) = seed_table(&catalog, "orders").await;
    let registered = catalog
        .commit_request(&CommitRequest {
            baseline,
            operations: vec![RequestOperation::RegisterDataFile {
                placeholder: Placeholder::new(1),
                table: ObjectRef::Existing(table),
                file: parquet("orders-1.parquet"),
                mapping: None,
                column_refs: Vec::new(),
            }],
        })
        .await
        .unwrap();
    let CreatedId::DataFile(source) = registered.created[0].1 else {
        panic!("file placeholder resolved to {:?}", registered.created[0].1);
    };
    let deleted = register_delete(
        &catalog,
        registered.snapshot.unwrap(),
        table,
        source,
        "orders-1-del.parquet",
        None,
    )
    .await
    .unwrap();

    let mut rewritten = parquet("orders-1-rewritten.parquet");
    rewritten.record_count = 9;
    let receipt = catalog
        .commit_request(&CommitRequest {
            baseline: deleted.snapshot.unwrap(),
            operations: vec![RequestOperation::RewriteDataFiles {
                table,
                sources: vec![source],
                outputs: vec![RewrittenFile {
                    file: rewritten,
                    row_id_start: Some(0),
                }],
            }],
        })
        .await
        .unwrap();
    let rewrite = receipt.snapshot.unwrap().get();

    let records = crate::ffi_support::metadata_cursor::MetadataCursor::open(
        &catalog,
        crate::ffi_support::staged::TableKind::DataFile,
        Some(table.get()),
        None,
    )
    .await
    .unwrap()
    .data_files()
    .await
    .unwrap()
    .records;
    let ended = records
        .iter()
        .find(|record| record.data_file_id == source.get())
        .expect("the source keeps its history");
    assert_eq!(ended.end_snapshot, Some(rewrite));
    let output = records
        .iter()
        .find(|record| record.data_file_id != source.get())
        .expect("the output");
    assert_eq!(output.begin_snapshot, rewrite);
    assert_eq!(output.row_id_start, Some(0));
    let delete_records = crate::ffi_support::metadata_cursor::MetadataCursor::open(
        &catalog,
        crate::ffi_support::staged::TableKind::DeleteFile,
        Some(table.get()),
        None,
    )
    .await
    .unwrap()
    .delete_files()
    .await
    .unwrap()
    .records;
    assert_eq!(delete_records.len(), 1);
    assert_eq!(delete_records[0].end_snapshot, Some(rewrite));
    catalog
        .commit(async |tx| {
            let stats = tx.table_stats(table).await?.expect("stats");
            assert_eq!(
                stats.record_count, 10,
                "the gross count keeps bounds inexact"
            );
            assert_eq!(stats.file_size_bytes, 1_000);
            Ok(())
        })
        .await
        .unwrap();
}

/// A view keeps the identity and aliases the client assigned, a column
/// tag ends its earlier value into history, and an altered default carries
/// its type.
#[tokio::test]
async fn views_column_tags_and_defaults_land_on_the_records() {
    let catalog = open().await;
    let (table, baseline) = seed_table(&catalog, "orders").await;
    let found = std::sync::Mutex::new(None);
    catalog
        .commit(async |tx| {
            let schema = tx.schema_by_name("main").await?.expect("main").id;
            let columns = tx.columns_of(table).await?;
            let a = columns
                .iter()
                .find(|column| column.name == "a")
                .expect("a")
                .id;
            *found.lock().unwrap() = Some((schema, a));
            Ok(())
        })
        .await
        .unwrap();
    let (schema, a) = found.into_inner().unwrap().unwrap();
    let main = ObjectRef::Existing(schema);
    let a = ColumnRef::Existing(a);

    let receipt = catalog
        .commit_request(&CommitRequest {
            baseline,
            operations: vec![
                RequestOperation::CreateView {
                    placeholder: Placeholder::new(1),
                    schema: main,
                    name: "recent".into(),
                    dialect: "duckdb".into(),
                    sql: "SELECT a FROM orders".into(),
                    uuid: Some("0190f5a0-0000-7000-8000-00000000beef".into()),
                    column_aliases: Some("\"first\"".into()),
                },
                RequestOperation::SetColumnTag {
                    table: ObjectRef::Existing(table),
                    column: a,
                    key: "comment".into(),
                    value: "primary".into(),
                },
                RequestOperation::SetColumnTag {
                    table: ObjectRef::Existing(table),
                    column: a,
                    key: "comment".into(),
                    value: "key".into(),
                },
                RequestOperation::AlterColumn {
                    table: ObjectRef::Existing(table),
                    column: a,
                    alteration: ColumnAlteration {
                        default_value: Some(Some("now()".into())),
                        default_value_type: Some("expression".into()),
                        default_value_dialect: Some("duckdb".into()),
                        ..ColumnAlteration::default()
                    },
                },
            ],
        })
        .await
        .unwrap();
    let snapshot = receipt.snapshot.unwrap().get();

    let views = crate::ffi_support::metadata_cursor::MetadataCursor::open(
        &catalog,
        crate::ffi_support::staged::TableKind::View,
        None,
        None,
    )
    .await
    .unwrap()
    .views()
    .await
    .unwrap()
    .records;
    assert_eq!(views.len(), 1);
    assert_eq!(views[0].view_uuid, "0190f5a0-0000-7000-8000-00000000beef");
    assert_eq!(views[0].column_aliases.as_deref(), Some("\"first\""));

    let columns = crate::ffi_support::metadata_cursor::MetadataCursor::open(
        &catalog,
        crate::ffi_support::staged::TableKind::Column,
        Some(table.get()),
        None,
    )
    .await
    .unwrap()
    .columns()
    .await
    .unwrap()
    .records;
    let altered = columns
        .iter()
        .find(|record| record.column_name == "a" && record.end_snapshot.is_none())
        .expect("the live column a");
    assert_eq!(altered.default_value.as_deref(), Some("now()"));
    assert_eq!(altered.default_value_type.as_deref(), Some("expression"));
    assert_eq!(altered.default_value_dialect.as_deref(), Some("duckdb"));
    let tags: Vec<(Option<u64>, &str)> = altered
        .tags
        .iter()
        .map(|tag| (tag.end_snapshot, tag.value.as_str()))
        .collect();
    assert_eq!(tags, vec![(Some(snapshot), "primary"), (None, "key")]);
}

/// Two appends race onto a table without statistics: the one that commits
/// second read no row, and its bounds still merge with the first's.
#[tokio::test]
async fn statistics_merge_when_the_baseline_row_did_not_exist() {
    let catalog = open().await;
    let (table, baseline) = seed_table(&catalog, "orders").await;
    let found = std::sync::Mutex::new(None);
    catalog
        .commit(async |tx| {
            let columns = tx.columns_of(table).await?;
            *found.lock().unwrap() = columns
                .iter()
                .find(|column| column.name == "a")
                .map(|c| c.id);
            Ok(())
        })
        .await
        .unwrap();
    let a = found.into_inner().unwrap().unwrap();
    let append = |path: &str, min: &str, max: &str| CommitRequest {
        baseline,
        operations: vec![
            RequestOperation::RegisterDataFile {
                placeholder: Placeholder::new(1),
                table: ObjectRef::Existing(table),
                file: parquet(path),
                mapping: None,
                column_refs: Vec::new(),
            },
            RequestOperation::UpdateColumnStats {
                table: ObjectRef::Existing(table),
                column: ColumnRef::Existing(a),
                stats: ColumnStats {
                    contains_null: Some(false),
                    min_value: Some(min.into()),
                    max_value: Some(max.into()),
                    ..ColumnStats::default()
                },
                baseline: None,
            },
        ],
    };
    catalog
        .commit_request(&append("first.parquet", "100", "102"))
        .await
        .unwrap();
    catalog
        .commit_request(&append("second.parquet", "0", "49"))
        .await
        .unwrap();
    catalog
        .commit(async |tx| {
            let stats = tx.column_stats(table, a).await?.expect("stats");
            assert_eq!(stats.min_value.as_deref(), Some("0"));
            assert_eq!(stats.max_value.as_deref(), Some("102"));
            Ok(())
        })
        .await
        .unwrap();
}

/// A view rename keeps the view's id, a field lands beneath its parent, and
/// a type change recasts the initial default and drops the column's bounds.
#[tokio::test]
async fn renames_fields_and_type_changes_replay() {
    let catalog = open().await;
    let (table, _) = seed_table(&catalog, "orders").await;
    let found = std::sync::Mutex::new(None);
    let baseline = catalog
        .commit(async |tx| {
            let schema = tx.schema_by_name("main").await?.expect("main").id;
            let columns = tx.columns_of(table).await?;
            let a = columns
                .iter()
                .find(|column| column.name == "a")
                .expect("a")
                .id;
            let view = tx
                .create_view(schema, "recent", "duckdb", "SELECT a FROM orders")
                .await?;
            let parent = tx
                .add_column(
                    table,
                    &ColumnDef {
                        name: "s".into(),
                        column_type: "struct".into(),
                        nulls_allowed: true,
                        children: vec![column("x")],
                        ..Default::default()
                    },
                )
                .await?;
            tx.update_column_stats(
                table,
                a,
                ColumnStats {
                    min_value: Some("1".into()),
                    max_value: Some("9".into()),
                    ..ColumnStats::default()
                },
            )
            .await?;
            *found.lock().unwrap() = Some((a, view, parent));
            Ok(())
        })
        .await
        .unwrap();
    let (a, view, parent) = found.into_inner().unwrap().unwrap();

    let receipt = catalog
        .commit_request(&CommitRequest {
            baseline,
            operations: vec![
                RequestOperation::RenameView {
                    view,
                    new_name: "latest".into(),
                },
                RequestOperation::AddField {
                    placeholder: Placeholder::new(1),
                    table: ObjectRef::Existing(table),
                    parent: ColumnRef::Existing(parent),
                    def: column("y"),
                },
                RequestOperation::AlterColumn {
                    table: ObjectRef::Existing(table),
                    column: ColumnRef::Existing(a),
                    alteration: ColumnAlteration {
                        column_type: Some("DOUBLE".into()),
                        initial_default: Some(Some("1.0".into())),
                        ..ColumnAlteration::default()
                    },
                },
            ],
        })
        .await
        .unwrap();
    assert!(matches!(receipt.created[0].1, CreatedId::Column(_)));
    catalog
        .commit(async |tx| {
            let columns = tx.columns_of(table).await?;
            let y = columns.iter().find(|column| column.name == "y").expect("y");
            assert_eq!(y.parent_column, Some(parent));
            let a_now = columns.iter().find(|column| column.name == "a").expect("a");
            assert_eq!(a_now.column_type, "DOUBLE");
            let stats = tx.column_stats(table, a).await?.expect("stats row stays");
            assert_eq!(stats.min_value, None);
            assert_eq!(stats.max_value, None);
            let schema = tx.schema_by_name("main").await?.expect("main").id;
            assert!(tx.view_by_name(schema, "latest").await?.is_some());
            assert!(tx.view_by_name(schema, "recent").await?.is_none());
            Ok(())
        })
        .await
        .unwrap();
}

/// A delete that matched no rows conflicts with an insert committed after
/// its baseline, as DuckLake's check has it.
#[tokio::test]
async fn a_delete_that_matched_nothing_conflicts_with_a_later_insert() {
    let catalog = open().await;
    let (table, baseline) = seed_table(&catalog, "orders").await;
    catalog
        .commit_request(&CommitRequest {
            baseline,
            operations: vec![RequestOperation::RegisterDataFile {
                placeholder: Placeholder::new(1),
                table: ObjectRef::Existing(table),
                file: parquet("orders-1.parquet"),
                mapping: None,
                column_refs: Vec::new(),
            }],
        })
        .await
        .unwrap();
    let refused = catalog
        .commit_request(&CommitRequest {
            baseline,
            operations: vec![
                RequestOperation::NoteDeleteAttempt {
                    table: ObjectRef::Existing(table),
                },
                RequestOperation::RegisterDataFile {
                    placeholder: Placeholder::new(1),
                    table: ObjectRef::Existing(table),
                    file: parquet("orders-2.parquet"),
                    mapping: None,
                    column_refs: Vec::new(),
                },
            ],
        })
        .await
        .unwrap_err();
    assert!(
        matches!(refused, crate::Error::CommitConflict(_)),
        "{refused}"
    );
}

/// A name mapping lands with the file that reads through it, and a comment
/// tags a table the same request creates.
#[tokio::test]
async fn name_mappings_and_created_entry_tags_resolve() {
    let catalog = open().await;
    let (table, baseline) = seed_table(&catalog, "orders").await;
    let found = std::sync::Mutex::new(None);
    catalog
        .commit(async |tx| {
            let schema = tx.schema_by_name("main").await?.expect("main").id;
            let columns = tx.columns_of(table).await?;
            let a = columns
                .iter()
                .find(|column| column.name == "a")
                .expect("a")
                .id;
            *found.lock().unwrap() = Some((schema, a));
            Ok(())
        })
        .await
        .unwrap();
    let (schema, a) = found.into_inner().unwrap().unwrap();
    let receipt = catalog
        .commit_request(&CommitRequest {
            baseline,
            operations: vec![
                RequestOperation::CreateNameMapping {
                    placeholder: Placeholder::new(1),
                    table: ObjectRef::Existing(table),
                    entries: vec![crate::catalog::NameMappingDef {
                        column_id: 1,
                        source_name: "alpha".into(),
                        target_field_id: 0,
                        parent_column: None,
                        is_partition: false,
                    }],
                    targets: vec![ColumnRef::Existing(a)],
                },
                RequestOperation::RegisterDataFile {
                    placeholder: Placeholder::new(2),
                    table: ObjectRef::Existing(table),
                    file: parquet("mapped.parquet"),
                    mapping: Some(ObjectRef::Created(Placeholder::new(1))),
                    column_refs: Vec::new(),
                },
                RequestOperation::CreateTable {
                    placeholder: Placeholder::new(3),
                    schema: ObjectRef::Existing(schema),
                    name: "events".into(),
                    columns: vec![column("id")],
                    identity: None,
                },
                RequestOperation::SetTag {
                    target: TagRef::CreatedTable(Placeholder::new(3)),
                    key: "comment".into(),
                    value: "new".into(),
                },
            ],
        })
        .await
        .unwrap();
    assert!(matches!(receipt.created[0].1, CreatedId::Mapping(_)));
    let CreatedId::Table { id: events, .. } = receipt.created[2].1 else {
        panic!("table placeholder resolved to {:?}", receipt.created[2].1);
    };
    let files = crate::ffi_support::metadata_cursor::MetadataCursor::open(
        &catalog,
        crate::ffi_support::staged::TableKind::DataFile,
        Some(table.get()),
        None,
    )
    .await
    .unwrap()
    .data_files()
    .await
    .unwrap()
    .records;
    assert!(files[0].mapping_id.is_some());
    let tags = crate::ffi_support::metadata_cursor::MetadataCursor::open(
        &catalog,
        crate::ffi_support::staged::TableKind::Tag,
        None,
        None,
    )
    .await
    .unwrap()
    .tags()
    .await
    .unwrap()
    .records;
    assert!(
        tags.iter()
            .any(|tag| tag.object_id == events.get() && tag.value == "new")
    );
}

/// A flush of inline file deletions registers a delete file dated to the
/// deletions it carries and removes those at or below its snapshot, leaving
/// later ones inlined.
#[tokio::test]
async fn a_dated_delete_file_drains_the_inline_file_deletes_it_carries() {
    let catalog = open().await;
    let (table, baseline) = seed_table(&catalog, "orders").await;
    let registered = catalog
        .commit_request(&CommitRequest {
            baseline,
            operations: vec![RequestOperation::RegisterDataFile {
                placeholder: Placeholder::new(1),
                table: ObjectRef::Existing(table),
                file: parquet("orders-1.parquet"),
                mapping: None,
                column_refs: Vec::new(),
            }],
        })
        .await
        .unwrap();
    let CreatedId::DataFile(file_id) = registered.created[0].1 else {
        panic!("file placeholder resolved to {:?}", registered.created[0].1);
    };
    let inline_delete = |baseline: SnapshotId, row_ids: Vec<u64>| {
        let catalog = &catalog;
        async move {
            catalog
                .commit_request(&CommitRequest {
                    baseline,
                    operations: vec![RequestOperation::InlineFileDelete {
                        table: ObjectRef::Existing(table),
                        data_file: ObjectRef::Existing(file_id),
                        row_ids,
                    }],
                })
                .await
                .unwrap()
                .snapshot
                .unwrap()
        }
    };
    let first = inline_delete(registered.snapshot.unwrap(), vec![2, 5]).await;
    let second = inline_delete(first, vec![7]).await;

    let dated =
        |begin: SnapshotId, partial_max: Option<SnapshotId>, flush: SnapshotId| CommitRequest {
            baseline: second,
            operations: vec![
                RequestOperation::RegisterDeleteFileDated {
                    placeholder: Placeholder::new(1),
                    table: ObjectRef::Existing(table),
                    data_file: ObjectRef::Existing(file_id),
                    file: DeleteFile {
                        data_file_id: file_id,
                        path: "orders-1-del-1.parquet".into(),
                        path_is_relative: true,
                        format: "parquet".into(),
                        delete_count: 2,
                        file_size_bytes: 10,
                        footer_size: 1,
                        encryption_key: None,
                    },
                    begin_snapshot: begin,
                    partial_max,
                    replacing: None,
                },
                RequestOperation::FlushInlineFileDeletes {
                    table,
                    flush_snapshot: flush,
                },
            ],
        };
    let undated = catalog
        .commit_request(&dated(SnapshotId::new(second.get() + 1), None, first))
        .await
        .unwrap_err();
    assert!(matches!(undated, Error::Constraint(_)), "{undated}");
    let flushed = catalog
        .commit_request(&dated(first, Some(first), first))
        .await
        .unwrap();

    assert_eq!(
        crate::ffi_support::inline::inline_file_deletes(&catalog, table.get())
            .await
            .unwrap(),
        vec![(file_id.get(), 7, second.get())],
        "the deletion above the flush snapshot stays inlined"
    );
    let mut deletes = crate::ffi_support::metadata_cursor::MetadataCursor::open(
        &catalog,
        crate::ffi_support::staged::TableKind::DeleteFile,
        Some(table.get()),
        None,
    )
    .await
    .unwrap();
    let records = deletes.delete_files().await.unwrap().records;
    assert_eq!(records.len(), 1);
    assert_eq!(records[0].begin_snapshot, first.get());
    assert_eq!(records[0].partial_max, Some(first.get()));
    assert!(flushed.snapshot.is_some());
}

/// View column tags travel on the view's record without versioning it; a
/// replaced value ends into history and a removal ends the live one.
#[tokio::test]
async fn view_column_tags_land_on_the_view_record() {
    let catalog = open().await;
    let (_, baseline) = seed_table(&catalog, "orders").await;
    let found = std::sync::Mutex::new(None);
    catalog
        .commit(async |tx| {
            let schema = tx.schema_by_name("main").await?.expect("main").id;
            *found.lock().unwrap() = Some(schema);
            Ok(())
        })
        .await
        .unwrap();
    let main = ObjectRef::Existing(found.into_inner().unwrap().unwrap());
    let view = Placeholder::new(1);
    let created = catalog
        .commit_request(&CommitRequest {
            baseline,
            operations: vec![
                RequestOperation::CreateView {
                    placeholder: view,
                    schema: main,
                    name: "recent".into(),
                    dialect: "duckdb".into(),
                    sql: "SELECT a FROM orders".into(),
                    uuid: None,
                    column_aliases: None,
                },
                RequestOperation::SetViewColumnTag {
                    view: ObjectRef::Created(view),
                    column_name: "a".into(),
                    key: "comment".into(),
                    value: "first".into(),
                },
            ],
        })
        .await
        .unwrap();
    let CreatedId::View(view_id) = created.created[0].1 else {
        panic!("view placeholder resolved to {:?}", created.created[0].1);
    };
    let created_at = created.snapshot.unwrap();

    let retagged = catalog
        .commit_request(&CommitRequest {
            baseline: created_at,
            operations: vec![
                RequestOperation::SetViewColumnTag {
                    view: ObjectRef::Existing(view_id),
                    column_name: "a".into(),
                    key: "comment".into(),
                    value: "second".into(),
                },
                RequestOperation::RemoveViewColumnTag {
                    view: ObjectRef::Existing(view_id),
                    column_name: "b".into(),
                    key: "comment".into(),
                },
            ],
        })
        .await
        .unwrap();
    let retagged_at = retagged.snapshot.unwrap().get();

    let mut views = crate::ffi_support::metadata_cursor::MetadataCursor::open(
        &catalog,
        crate::ffi_support::staged::TableKind::View,
        None,
        None,
    )
    .await
    .unwrap();
    let records = views.views().await.unwrap().records;
    assert_eq!(records.len(), 1, "tags leave the view unversioned");
    assert_eq!(records[0].begin_snapshot, created_at.get());
    let tags: Vec<(String, Option<u64>, String)> =
        crate::ffi_support::dump_view_column_tags(&catalog)
            .await
            .unwrap()
            .into_iter()
            .map(|tag| (tag.column_name, tag.end_snapshot, tag.value))
            .collect();
    assert_eq!(
        tags,
        vec![
            ("a".into(), Some(retagged_at), "first".into()),
            ("a".into(), None, "second".into()),
        ]
    );
}

/// Dropping a view ends its column tags with it.
#[tokio::test]
async fn dropping_a_view_ends_its_column_tags() {
    let catalog = open().await;
    let (_, baseline) = seed_table(&catalog, "orders").await;
    let found = std::sync::Mutex::new(None);
    catalog
        .commit(async |tx| {
            let schema = tx.schema_by_name("main").await?.expect("main").id;
            *found.lock().unwrap() = Some(schema);
            Ok(())
        })
        .await
        .unwrap();
    let main = ObjectRef::Existing(found.into_inner().unwrap().unwrap());
    let view = Placeholder::new(1);
    let created = catalog
        .commit_request(&CommitRequest {
            baseline,
            operations: vec![
                RequestOperation::CreateView {
                    placeholder: view,
                    schema: main,
                    name: "recent".into(),
                    dialect: "duckdb".into(),
                    sql: "SELECT a FROM orders".into(),
                    uuid: None,
                    column_aliases: None,
                },
                RequestOperation::SetViewColumnTag {
                    view: ObjectRef::Created(view),
                    column_name: "a".into(),
                    key: "comment".into(),
                    value: "first".into(),
                },
            ],
        })
        .await
        .unwrap();
    let CreatedId::View(view_id) = created.created[0].1 else {
        panic!("view placeholder resolved to {:?}", created.created[0].1);
    };

    let dropped = catalog
        .commit_request(&CommitRequest {
            baseline: created.snapshot.unwrap(),
            operations: vec![RequestOperation::DropView { view: view_id }],
        })
        .await
        .unwrap();

    let ends: Vec<Option<u64>> = crate::ffi_support::dump_view_column_tags(&catalog)
        .await
        .unwrap()
        .into_iter()
        .map(|tag| tag.end_snapshot)
        .collect();
    assert_eq!(ends, vec![dropped.snapshot.map(SnapshotId::get)]);
}

/// Parquet bytes for `batch`, written to `store` at `path`: the file's
/// size and footer length.
async fn write_parquet(
    store: &InMemory,
    path: &str,
    batch: &arrow::array::RecordBatch,
) -> (u64, u64) {
    use object_store::ObjectStoreExt;

    let mut buffer = Vec::new();
    {
        let mut writer =
            parquet::arrow::ArrowWriter::try_new(&mut buffer, batch.schema(), None).unwrap();
        writer.write(batch).unwrap();
        writer.close().unwrap();
    }
    let footer_offset = buffer.len() - 8;
    let footer = u64::from(u32::from_le_bytes(
        buffer[footer_offset..footer_offset + 4].try_into().unwrap(),
    ));
    let size = u64::try_from(buffer.len()).unwrap();
    store
        .put(&object_store::path::Path::from(path), buffer.into())
        .await
        .unwrap();
    (size, footer)
}

/// A two-column `BIGINT` batch of `a` values with `b` zeroed, the seeded
/// table's shape.
fn bigint_batch(values: &[i64]) -> arrow::array::RecordBatch {
    use arrow::{
        array::{Int64Array, RecordBatch},
        datatypes::{DataType, Field, Schema},
    };

    let schema = Schema::new(vec![
        Field::new("a", DataType::Int64, true),
        Field::new("b", DataType::Int64, true),
    ]);
    RecordBatch::try_new(
        Arc::new(schema),
        vec![
            Arc::new(Int64Array::from(values.to_vec())),
            Arc::new(Int64Array::from(vec![0; values.len()])),
        ],
    )
    .unwrap()
}

/// The schema-only IPC stream and one chunk body (message length, message,
/// buffers) for `batch`.
fn inline_ipc(batch: &arrow::array::RecordBatch) -> (Vec<u8>, Vec<u8>) {
    use arrow::ipc::writer::{
        DictionaryTracker, IpcDataGenerator, IpcWriteContext, IpcWriteOptions, StreamWriter,
    };

    let mut schema = Vec::new();
    {
        let mut writer = StreamWriter::try_new(&mut schema, &batch.schema()).unwrap();
        writer.finish().unwrap();
    }
    let generator = IpcDataGenerator::default();
    let mut tracker = DictionaryTracker::new(false);
    let (_, encoded) = generator
        .encode(
            batch,
            &mut tracker,
            &IpcWriteOptions::default(),
            &mut IpcWriteContext::default(),
        )
        .unwrap();
    let mut body = Vec::new();
    body.extend_from_slice(
        &u32::try_from(encoded.ipc_message.len())
            .unwrap()
            .to_le_bytes(),
    );
    body.extend_from_slice(&encoded.ipc_message);
    body.extend_from_slice(&encoded.arrow_data);
    (schema, body)
}

/// The seeded `orders` table with a non-unique index on `a`: the table, the
/// index, and the snapshot that created it.
async fn seed_indexed_table(catalog: &Catalog) -> (TableId, crate::catalog::IndexId, SnapshotId) {
    let (table, _) = seed_table(catalog, "orders").await;
    let found = std::sync::Mutex::new(None);
    let indexed = catalog
        .commit(async |tx| {
            let a = tx
                .columns_of(table)
                .await?
                .into_iter()
                .find(|column| column.name == "a")
                .expect("a")
                .id;
            let index = tx
                .create_index(
                    table,
                    &crate::catalog::IndexDef {
                        name: "by_a".into(),
                        columns: vec![a],
                        unique: false,
                    },
                )
                .await?;
            *found.lock().unwrap() = Some(index);
            Ok(())
        })
        .await
        .unwrap();
    (table, found.into_inner().unwrap().unwrap(), indexed)
}

/// The rows `index` holds `value` under.
async fn lookup(
    catalog: &Catalog,
    table: TableId,
    index: crate::catalog::IndexId,
    value: i64,
) -> Vec<u64> {
    catalog
        .index_lookup(
            table,
            index,
            &[crate::IndexKeyValue::Int {
                value: i128::from(value),
                width: crate::IntWidth::I64,
            }],
        )
        .await
        .unwrap()
}

/// A request that omits index entries has them derived from the file it
/// registers and the rows it inlines, and removed for the positions it
/// deletes inline, when the commit is given the data store.
#[tokio::test]
async fn requests_derive_index_entries_from_the_files_and_rows_they_name() {
    let catalog = open().await;
    let (table, index, indexed) = seed_indexed_table(&catalog).await;

    let store = Arc::new(InMemory::new());
    let (size, footer) = write_parquet(
        &store,
        "main/orders/orders-1.parquet",
        &bigint_batch(&[10, 20, 30]),
    )
    .await;
    let data_store = crate::DataStore::new(store);
    let mut file = parquet("orders-1.parquet");
    file.record_count = 3;
    file.file_size_bytes = size;
    file.footer_size = footer;
    let request = CommitRequest {
        baseline: indexed,
        operations: vec![RequestOperation::RegisterDataFile {
            placeholder: Placeholder::new(1),
            table: ObjectRef::Existing(table),
            file,
            mapping: None,
            column_refs: Vec::new(),
        }],
    };
    let unsupplied = catalog.commit_request(&request).await.unwrap_err();
    assert!(matches!(unsupplied, Error::Constraint(_)), "{unsupplied}");
    let registered = catalog
        .commit_request_with_data_store(&request, data_store.clone(), "")
        .await
        .unwrap();
    let CreatedId::DataFile(file_id) = registered.created[0].1 else {
        panic!("file placeholder resolved to {:?}", registered.created[0].1);
    };
    assert_eq!(
        lookup(&catalog, table, index, 20).await,
        vec![1],
        "the file's rows are indexed"
    );

    let (schema, body) = inline_ipc(&bigint_batch(&[40]));
    let inlined = catalog
        .commit_request_with_data_store(
            &CommitRequest {
                baseline: registered.snapshot.unwrap(),
                operations: vec![
                    RequestOperation::InlineInsert {
                        table: ObjectRef::Existing(table),
                        chunk: crate::catalog::InlineChunk {
                            schema_version: 0,
                            arrow_schema: schema,
                            arrow_body: body,
                            row_count: 1,
                        },
                        row_id_start: None,
                    },
                    RequestOperation::InlineFileDelete {
                        table: ObjectRef::Existing(table),
                        data_file: ObjectRef::Existing(file_id),
                        row_ids: vec![1],
                    },
                ],
            },
            data_store,
            "",
        )
        .await
        .unwrap();
    assert!(inlined.snapshot.is_some());
    assert_eq!(
        lookup(&catalog, table, index, 40).await,
        vec![3],
        "the inlined row is indexed"
    );
    assert_eq!(
        lookup(&catalog, table, index, 20).await,
        Vec::<u64>::new(),
        "the deleted row's entry went"
    );
    assert_eq!(lookup(&catalog, table, index, 30).await, vec![2]);
}

/// Dropping a table ends its tags at the drop, as DuckLake does, so an
/// expiry can reclaim them with the table.
#[tokio::test]
async fn dropping_a_table_ends_its_tags() {
    let catalog = open().await;
    let (table, baseline) = seed_table(&catalog, "orders").await;
    let tagged = catalog
        .commit_request(&CommitRequest {
            baseline,
            operations: vec![RequestOperation::SetTag {
                target: TagRef::Existing(TagTarget::Table(table)),
                key: "comment".into(),
                value: "brief".into(),
            }],
        })
        .await
        .unwrap();
    let dropped = catalog
        .commit_request(&CommitRequest {
            baseline: tagged.snapshot.unwrap(),
            operations: vec![RequestOperation::DropTable { table }],
        })
        .await
        .unwrap();

    let tags = crate::ffi_support::dump_tags(&catalog).await.unwrap();
    let ends: Vec<Option<u64>> = tags
        .iter()
        .filter(|tag| tag.object_id == table.get())
        .map(|tag| tag.end_snapshot)
        .collect();
    assert_eq!(ends, vec![dropped.snapshot.map(SnapshotId::get)]);
}
