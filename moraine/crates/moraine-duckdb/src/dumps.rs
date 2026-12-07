//! The C row shapes of the `ducklake_*` tables, one per kind the store
//! models, carrying every lifecycle column verbatim (DuckLake filters
//! `begin_snapshot`/`end_snapshot` itself, in SQL). The metadata cursors
//! page rows in these shapes; each shape has one `_free`.
//!
//! Two nullability conventions cross the C boundary:
//! - an optional **string** is a null pointer for `None`;
//! - an optional **scalar** (`u64`/`bool`) is carried as a `has_<field>`
//!   companion flag next to the raw field, meaningless when the flag is
//!   `false`.

mod catalog;
mod conversion;
mod files;
mod macros;
mod mappings;
mod options;
mod partitions;
mod snapshots;
mod statistics;
mod tags;

pub use catalog::*;
pub(crate) use conversion::{DumpRow, convert_rows};
pub use files::*;
pub use macros::*;
pub use mappings::*;
pub use options::*;
pub use partitions::*;
pub use snapshots::*;
pub use statistics::*;
pub use tags::*;

use crate::abi::free_array;

/// Releases the rows and their array under `catch_unwind`. Null is a no-op.
///
/// # Safety
///
/// `items`/`len` must be exactly the pointer and length written by the
/// matching dump call, not yet freed.
unsafe fn free_rows<Row: conversion::DumpRow>(items: *mut Row, len: usize) {
    let attempt = std::panic::AssertUnwindSafe(|| {
        // SAFETY: forwarded caller contract.
        unsafe {
            free_array(items, len, |row| row.release());
        }
    });
    let _ = std::panic::catch_unwind(attempt);
}

#[cfg(test)]
pub(crate) mod test_support {
    //! Shared fixtures for the dump tests, reused by the per-family
    //! submodule tests.

    use std::{path::Path, sync::Arc};

    use moraine::{ColumnDef, ColumnStats, DataFile, DeleteFile, FileColumnStats};
    use object_store::local::LocalFileSystem;

    /// Seeds a catalog whose second commit renames the table `orders`,
    /// so `ducklake_table` carries one history row (the old name, ended)
    /// alongside its new current row — the fixture every dump test below
    /// exercises. Also carries a schema, two columns, a data file, a
    /// delete file, a view, and every statistics kind.
    /// The statistics the seeded file carries for `column`.
    fn seeded_column_stats(column: moraine::ColumnId) -> FileColumnStats {
        FileColumnStats {
            column_id: column,
            column_size_bytes: 100,
            value_count: Some(10),
            null_count: Some(0),
            min_value: Some("1".into()),
            max_value: Some("10".into()),
            contains_nan: None,
            extra_stats: None,
            variant_stats: Vec::new(),
        }
    }

    pub(crate) fn seed(dir: &Path) {
        let rt = tokio::runtime::Builder::new_current_thread()
            .enable_all()
            .build()
            .expect("test setup: build tokio runtime");

        rt.block_on(async {
            let store = Arc::new(
                LocalFileSystem::new_with_prefix(dir).expect("test setup: open local store"),
            );
            let catalog = moraine::Catalog::open(store, moraine::CatalogOptions::default())
                .await
                .expect("test setup: open catalog");
            catalog
                .commit(async |tx| {
                    let schema = tx.create_schema("sales").await?;
                    let table = tx
                        .create_table(
                            schema,
                            "orders",
                            &[
                                ColumnDef {
                                    name: "id".into(),
                                    column_type: "BIGINT".into(),
                                    nulls_allowed: false,
                                    default_value: None,
                                    children: Vec::new(),
                                    ..Default::default()
                                },
                                ColumnDef {
                                    name: "amount".into(),
                                    column_type: "DOUBLE".into(),
                                    nulls_allowed: true,
                                    default_value: None,
                                    children: Vec::new(),
                                    ..Default::default()
                                },
                            ],
                        )
                        .await?;
                    let column = tx.columns_of(table).await.unwrap()[0].id;
                    let file = tx
                        .register_data_file(
                            table,
                            DataFile {
                                path: "orders/data-1.parquet".into(),
                                path_is_relative: true,
                                file_format: "parquet".into(),
                                record_count: 10,
                                file_size_bytes: 1024,
                                footer_size: 64,
                                encryption_key: Some("a2V5LWRhdGE=".into()),
                                partition_values: vec![],
                                column_stats: vec![seeded_column_stats(column)],
                            },
                        )
                        .await?;
                    tx.register_delete_file(
                        table,
                        DeleteFile {
                            data_file_id: file,
                            path: "orders/delete-1.parquet".into(),
                            path_is_relative: true,
                            format: "parquet".into(),
                            delete_count: 2,
                            file_size_bytes: 128,
                            footer_size: 32,
                            encryption_key: Some("a2V5LWRlbA==".into()),
                        },
                    )
                    .await?;
                    tx.update_column_stats(
                        table,
                        column,
                        ColumnStats {
                            contains_null: Some(false),
                            min_value: Some("1".into()),
                            max_value: Some("10".into()),
                            ..ColumnStats::default()
                        },
                    )
                    .await?;
                    tx.create_view(schema, "orders_v", "duckdb", "select * from orders")
                        .await?;
                    Ok(())
                })
                .await
                .expect("test setup: commit fixtures");

            rename_orders(&catalog).await;

            catalog.close().await.expect("test setup: close catalog");
        });
    }

    async fn rename_orders(catalog: &moraine::Catalog) {
        catalog
            .commit(async |tx| {
                let schema = tx.schemas().await?[1].id;
                let table = tx.tables_in(schema).await.unwrap()[0].id;
                tx.rename_table(table, "orders2").await
            })
            .await
            .expect("test setup: rename table");
    }
}
