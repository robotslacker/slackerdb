//! `moraine_raise_catalog_version`: the operator's SQL surface for moving a
//! store to the newest DuckLake catalog version this build serves.
//!
//! The shape a store serves is read once per attach, so a raise shows up in
//! sessions that attach after it rather than the one that made it. That, the
//! dry run that records nothing, the acknowledgement a recording raise
//! takes, the lifecycle columns an inlined table declares under each shape,
//! and the lake still answering on the raised one are the properties under
//! test.

use std::path::Path;

use crate::helpers::*;

/// A table the 1.1 shape declares and the 1.0 shape does not.
const EXTENDED_ONLY_TABLE: &str = "ducklake_view_column_tag";

/// The `from_version`/`to_version` row one raise reports.
fn raise(store: &Path, options: &str) -> Vec<Vec<String>> {
    csv_rows(&run_standalone_sql(
        store,
        &format!(
            "SELECT from_version, to_version FROM moraine_raise_catalog_version('m'{options});"
        ),
    ))
}

/// Whether a fresh session finds the extended shape's marker table.
fn serves_extended_shape(store: &Path) -> bool {
    let sql = format!("SELECT count(*) FROM m.{EXTENDED_ONLY_TABLE};");
    let output = run_session(
        &Attach::Standalone {
            store_dir: store,
            read_only: false,
        },
        &sql,
    );
    if output.status.success() {
        return true;
    }

    // Only a missing table reads as the narrow shape: any other failure
    // would otherwise pass for one and make the assertions vacuous.
    let combined = combined_output(&output);
    assert!(
        combined.contains(EXTENDED_ONLY_TABLE) && combined.contains("does not exist"),
        "expected the narrow shape to lack {EXTENDED_ONLY_TABLE}, got: {combined}"
    );
    false
}

/// The one inlined data table a seeded store has, named by the registry.
/// The per-table entry is built when a lookup asks for it by name, so it
/// is absent from `duckdb_tables()`.
fn inlined_table_name(store: &Path) -> String {
    let rows = csv_rows(&run_standalone_sql(
        store,
        "SELECT table_name FROM m.ducklake_inlined_data_tables;",
    ));
    assert_eq!(
        rows.len(),
        1,
        "expected one inlined data table, got {rows:?}"
    );
    rows[0][0].clone()
}

/// The lifecycle columns `table` declares, in declaration order.
fn lifecycle_columns(store: &Path, table: &str) -> Vec<String> {
    csv_rows(&run_standalone_sql(
        store,
        &format!("SELECT column_name FROM (DESCRIBE SELECT * FROM m.{table});"),
    ))
    .into_iter()
    .map(|row| row[0].clone())
    .take(3)
    .collect()
}

/// Raising reports the move, records it for later sessions, and is
/// idempotent; a dry run reports the same move and records nothing.
#[test]
#[ignore = "needs the built DuckDB CLI and packaged extension"]
fn raising_the_catalog_version_widens_the_shape_for_later_sessions() {
    let store = TempDir::new("raise-version-store");
    let data = TempDir::new("raise-version-data");
    run_ducklake_sql(
        store.path(),
        data.path(),
        "CREATE TABLE lake.main.t(a BIGINT);",
    );

    assert!(
        !serves_extended_shape(store.path()),
        "a freshly created store serves the 1.0 shape, without {EXTENDED_ONLY_TABLE}"
    );

    // Named parameters are matched case-insensitively: a dry run spelled
    // any way is still a dry run, never a one-way raise.
    assert_eq!(
        raise(store.path(), ", DRY_RUN => true"),
        vec![vec!["1.0", "1.1"]]
    );
    assert!(
        !serves_extended_shape(store.path()),
        "a dry run records nothing"
    );

    assert_eq!(
        csv_rows(&run_standalone_sql(store.path(),
            "CREATE TEMP TABLE seen AS SELECT 0 AS step, value FROM m.ducklake_metadata WHERE key = 'version';
             CREATE TEMP TABLE raised AS SELECT from_version, to_version FROM moraine_raise_catalog_version('m', confirm => true);
             INSERT INTO seen SELECT 1, from_version || '->' || to_version FROM raised;
             INSERT INTO seen SELECT 2, value FROM m.ducklake_metadata WHERE key = 'version';
             SELECT value FROM seen ORDER BY step;")),
        vec![vec!["1.0"], vec!["1.0->1.1"], vec!["1.0"]]
    );
    assert!(
        serves_extended_shape(store.path()),
        "the raise lands for sessions that attach after it"
    );
    assert_eq!(
        csv_rows(&run_standalone_sql(
            store.path(),
            "SELECT count(row_group_count) FROM m.ducklake_data_file;",
        )),
        vec![vec!["0"]],
        "the extended shape widens the tables the 1.0 shape already had"
    );

    // Nothing left to raise; the report says so rather than failing.
    assert_eq!(
        raise(store.path(), ", confirm => true"),
        vec![vec!["1.1", "1.1"]]
    );
}

/// The pinned DuckLake reads and writes a store on either catalog version,
/// so a raise keeps the lake usable rather than closing it.
#[test]
#[ignore = "needs the built DuckDB CLI and packaged extension"]
fn a_raised_store_still_serves_the_lake() {
    let store = TempDir::new("raised-lake-store");
    let data = TempDir::new("raised-lake-data");
    run_ducklake_sql(
        store.path(),
        data.path(),
        "CREATE TABLE lake.main.t(a BIGINT);",
    );
    run_ducklake_sql(
        store.path(),
        data.path(),
        "INSERT INTO lake.main.t VALUES (1), (2);",
    );
    assert_eq!(
        csv_rows(&run_ducklake_sql(
            store.path(),
            data.path(),
            "SELECT a FROM lake.main.t ORDER BY a;",
        )),
        vec![vec!["1"], vec!["2"]],
        "the lake reads before the raise"
    );

    assert_eq!(
        raise(store.path(), ", confirm => true"),
        vec![vec!["1.0", "1.1"]]
    );
    assert!(serves_extended_shape(store.path()));

    assert_eq!(
        csv_rows(&run_ducklake_sql(
            store.path(),
            data.path(),
            "INSERT INTO lake.main.t VALUES (3); SELECT a FROM lake.main.t ORDER BY a;",
        )),
        vec![vec!["1"], vec!["2"], vec!["3"]],
        "the raised store takes a write and reads back every row"
    );
    assert_eq!(
        csv_rows(&run_ducklake_sql(
            store.path(),
            data.path(),
            "SELECT min_value, max_value, min_is_exact, max_is_exact FROM __ducklake_metadata_lake.ducklake_table_column_stats;"
        )),
        vec![vec!["1", "3", "true", "true"]],
        "the raised shape stores DuckLake's numeric-bound exactness"
    );
}

/// Catalog shapes stay independent when both versions share a DuckDB instance.
#[test]
#[ignore = "needs the built DuckDB CLI and packaged extension"]
fn mixed_catalog_versions_preserve_their_shapes_in_either_attach_order() {
    let stable = TempDir::new("mixed-stable-store");
    let extended = TempDir::new("mixed-extended-store");
    let data = TempDir::new("mixed-version-data");
    for store in [&stable, &extended] {
        run_ducklake_sql(
            store.path(),
            data.path(),
            "CREATE TABLE lake.main.t(a BIGINT);",
        );
    }
    raise(extended.path(), ", confirm => true");

    for (first, second, first_extended) in [(&stable, &extended, false), (&extended, &stable, true)]
    {
        let sql = format!(
            "ATTACH 'moraine:{}' AS other;
             SELECT database_name, table_name, count(*) FROM duckdb_columns()
             WHERE database_name IN ('m', 'other') AND table_name IN (
                 'ducklake_schema', 'ducklake_data_file', 'ducklake_delete_file',
                 'ducklake_file_column_stats', 'ducklake_table_column_stats',
                 'ducklake_view_column_tag')
             GROUP BY database_name, table_name ORDER BY database_name, table_name;",
            second.path().display()
        );
        let mut expected = Vec::new();
        for (alias, is_extended) in [("m", first_extended), ("other", !first_extended)] {
            for (table, base, added) in [
                ("ducklake_data_file", 16, 1),
                ("ducklake_delete_file", 13, 1),
                ("ducklake_file_column_stats", 10, 2),
                ("ducklake_schema", 7, 1),
                ("ducklake_table_column_stats", 7, 2),
            ] {
                let width = base + if is_extended { added } else { 0 };
                expected.push(vec![alias.to_owned(), table.to_owned(), width.to_string()]);
            }
            if is_extended {
                expected.push(vec![
                    alias.to_owned(),
                    EXTENDED_ONLY_TABLE.to_owned(),
                    "6".to_owned(),
                ]);
            }
        }
        assert_eq!(csv_rows(&run_standalone_sql(first.path(), &sql)), expected);
    }
}

/// A raise that would record refuses without an acknowledgement, and
/// records nothing when it refuses. A dry run needs none: it is the
/// pre-flight for the door.
#[test]
#[ignore = "needs the built DuckDB CLI and packaged extension"]
fn a_recording_raise_takes_an_acknowledgement() {
    let store = TempDir::new("raise-confirm-store");
    let data = TempDir::new("raise-confirm-data");
    run_ducklake_sql(
        store.path(),
        data.path(),
        "CREATE TABLE lake.main.t(a BIGINT);",
    );

    for unacknowledged in ["", ", dry_run => false", ", confirm => false"] {
        let output = run_session(
            &Attach::Standalone {
                store_dir: store.path(),
                read_only: false,
            },
            &format!(
                "SELECT from_version, to_version FROM \
                 moraine_raise_catalog_version('m'{unacknowledged});"
            ),
        );
        let combined = combined_output(&output);
        assert!(
            !output.status.success() && combined.contains("confirm => "),
            "`{unacknowledged}` must refuse and say how to proceed, got: {combined}"
        );
    }

    assert!(
        !serves_extended_shape(store.path()),
        "a refused raise records nothing"
    );

    // The pre-flight itself is unacknowledged, and still reports the move.
    assert_eq!(
        raise(store.path(), ", dry_run => true"),
        vec![vec!["1.0", "1.1"]]
    );
}

/// 1.1 moves an inlined table's lifecycle columns behind the
/// `_ducklake_` prefix, rows inlined under the old shape read back under
/// the new one, and the staged-row lifecycle UPDATE takes the prefixed
/// spelling while any other UPDATE is still refused.
#[test]
#[ignore = "needs the built DuckDB CLI and packaged extension"]
fn raising_prefixes_the_lifecycle_columns_of_an_inlined_table() {
    let store = TempDir::new("raise-inline-store");
    let data = TempDir::new("raise-inline-data");
    let options = format!(
        ", META_DATA_PATH '{}', DATA_INLINING_ROW_LIMIT 1000",
        data.path().display()
    );

    run_ducklake_sql_with_options(
        store.path(),
        data.path(),
        &options,
        "CREATE TABLE lake.main.t (k BIGINT);\n\
         INSERT INTO lake.main.t SELECT range FROM range(0, 3);",
    );

    let table = inlined_table_name(store.path());
    assert_eq!(
        lifecycle_columns(store.path(), &table),
        vec!["row_id", "begin_snapshot", "end_snapshot"],
        "the 1.0 shape declares the lifecycle columns unprefixed"
    );

    assert_eq!(
        raise(store.path(), ", confirm => true"),
        vec![vec!["1.0", "1.1"]]
    );

    assert_eq!(
        lifecycle_columns(store.path(), &table),
        vec![
            "_ducklake_row_id",
            "_ducklake_begin_snapshot",
            "_ducklake_end_snapshot"
        ],
        "1.1 moves them behind the prefix DuckLake reserves"
    );
    assert_eq!(
        csv_rows(&run_standalone_sql(
            store.path(),
            &format!("SELECT count(*) FROM m.{table};"),
        )),
        vec![vec!["3"]],
        "rows inlined under the old shape read back under the new one"
    );

    // The prefixed names bind, and the catalog stays read-only under them.
    let refused = combined_output(&run_session(
        &Attach::Standalone {
            store_dir: store.path(),
            read_only: false,
        },
        &format!("UPDATE m.{table} SET _ducklake_end_snapshot = 42 WHERE _ducklake_row_id = 0;"),
    ));
    assert!(
        refused.contains("moraine: the metadata catalog is read-only"),
        "an UPDATE under the prefixed names is refused as read-only, got: {refused}"
    );
}

/// A raised store takes DDL that writes the columns its shape added.
///
/// DuckLake writes `parent_schema_id` on every schema it inserts once the
/// catalog serves 1.1, so a store that reports the raised shape has to
/// accept the wider row — a schema created on one is the shortest thing
/// that proves it.
#[test]
#[ignore = "needs the built DuckDB CLI and packaged extension"]
fn a_raised_store_takes_a_new_schema() {
    let store = TempDir::new("raised-schema-store");
    let data = TempDir::new("raised-schema-data");
    run_ducklake_sql(
        store.path(),
        data.path(),
        "CREATE TABLE lake.main.t(a BIGINT);",
    );
    assert_eq!(
        raise(store.path(), ", confirm => true"),
        vec![vec!["1.0", "1.1"]]
    );

    run_ducklake_sql(store.path(), data.path(), "CREATE SCHEMA lake.s2;");

    assert_eq!(
        csv_rows(&run_ducklake_sql(
            store.path(),
            data.path(),
            "SELECT schema_name, parent_schema_id IS NULL \
             FROM __ducklake_metadata_lake.main.ducklake_schema \
             WHERE end_snapshot IS NULL ORDER BY schema_name;",
        )),
        vec![
            vec!["main".to_string(), "true".to_string()],
            vec!["s2".to_string(), "true".to_string()]
        ],
        "a top-level schema records no parent"
    );
}

/// A schema nested under another records the parent DuckLake gave it, and
/// reads back under its qualified name.
#[test]
#[ignore = "needs the built DuckDB CLI and packaged extension"]
fn a_nested_schema_records_its_parent() {
    let store = TempDir::new("nested-schema-store");
    let data = TempDir::new("nested-schema-data");
    run_ducklake_sql(
        store.path(),
        data.path(),
        "CREATE TABLE lake.main.t(a BIGINT);",
    );
    assert_eq!(
        raise(store.path(), ", confirm => true"),
        vec![vec!["1.0", "1.1"]]
    );

    run_ducklake_sql(
        store.path(),
        data.path(),
        "CREATE SCHEMA lake.outer; CREATE SCHEMA lake.outer.inner;",
    );

    let rows = csv_rows(&run_ducklake_sql(
        store.path(),
        data.path(),
        "SELECT child.schema_name, parent.schema_name \
         FROM __ducklake_metadata_lake.main.ducklake_schema child \
         JOIN __ducklake_metadata_lake.main.ducklake_schema parent \
           ON child.parent_schema_id = parent.schema_id \
         WHERE child.end_snapshot IS NULL AND parent.end_snapshot IS NULL;",
    ));
    assert_eq!(
        rows,
        vec![vec!["inner".to_string(), "outer".to_string()]],
        "the nested schema points at its parent: {rows:?}"
    );

    run_ducklake_sql(
        store.path(),
        data.path(),
        "CREATE TABLE lake.outer.inner.t(a BIGINT); INSERT INTO lake.outer.inner.t VALUES (7);",
    );
    assert_eq!(
        csv_rows(&run_ducklake_sql(
            store.path(),
            data.path(),
            "SELECT a FROM lake.outer.inner.t;",
        )),
        vec![vec!["7"]],
        "a table in the nested schema reads back under its qualified name"
    );
}
