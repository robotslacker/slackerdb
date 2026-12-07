//! Regression pins on what DuckLake asks of moraine at the tracked
//! version: the nested attach it generates, the `ducklake_*` tables it
//! actually reads and writes, the conflict-resolution read it owes moraine
//! mid-retry, and the DuckDB/DuckLake build pair the loadable is linked
//! against.
//!
//! Every one of these is a fact about *DuckLake's* code, not moraine's, so
//! each is re-verified by running rather than asserted from the source
//! once. Moving a pin here is a deliberate, reviewed bump.
//!
//! The observation mechanism throughout is DuckDB's own `QueryLog`, which
//! records every statement executed on the instance — DuckLake's internal
//! metadata connection included. Nothing in moraine is instrumented for
//! these tests.

use crate::helpers::*;

/// The exact DuckLake commit whose behaviour these pins describe and that
/// the repository patch is applied to.
const DUCKLAKE_SOURCE_COMMIT: &str = "32721f5b28cb0353db6645d345094a6d81809fe7";

/// Git's default lower bound for an abbreviated object name.
const MINIMUM_GIT_ABBREVIATION_LENGTH: usize = 7;

/// How DuckLake's `ducklake:` prefix names and nests the moraine attach —
/// the one fact the whole chain rests on, and previously only
/// source-verified.
///
/// Three parts, all observed rather than inferred: the statement text
/// DuckLake generates, the catalog name it derives from the outer alias,
/// and the `HIDDEN true` that keeps the nested database out of
/// `duckdb_databases()` while leaving it addressable by name.
#[test]
#[ignore = "needs the built DuckDB CLI and packaged Moraine extension"]
fn ducklake_nests_a_hidden_moraine_attach_named_for_its_alias() {
    let dir = TempDir::new("nest-store");
    let data_dir = TempDir::new("nest-data");
    let store = dir.path();

    // A non-default alias, so the derivation is visible rather than
    // coincidental.
    let log = query_log(store, data_dir.path(), "warehouse", &["SELECT 1;"]);
    let expected = format!(
        "ATTACH OR REPLACE 'moraine:{}' AS \"__ducklake_metadata_warehouse\" (HIDDEN true)",
        store.display()
    );
    assert!(
        log.iter().any(|statement| statement.trim() == expected),
        "DuckLake's nested attach changed shape.\nexpected: {expected}\nlog: {log:#?}"
    );

    // The exists-probe that decides "this is already a DuckLake catalog",
    // which moraine's synthesized `ducklake_metadata` must answer.
    let probe = "SELECT NULL FROM \"__ducklake_metadata_warehouse\".\"main\".ducklake_metadata \
                 LIMIT 1";
    assert!(
        log.iter().any(|statement| statement.trim() == probe),
        "DuckLake's exists-probe changed shape.\nexpected: {probe}\nlog: {log:#?}"
    );

    // Addressable by that name, and hidden from the database listing.
    let visible = assert_session_ok(
        cli_command()
            .arg("-c")
            .arg("SET threads=1;")
            .arg("-c")
            .arg(load_statement())
            .arg("-c")
            .arg(format!(
                "ATTACH 'ducklake:moraine:{}' AS warehouse (DATA_PATH '{}');",
                store.display(),
                data_dir.path().display()
            ))
            .arg("-c")
            .arg("SELECT count(*) FROM __ducklake_metadata_warehouse.main.ducklake_snapshot;")
            .arg("-c")
            .arg("SELECT database_name, coalesce(path, '') FROM duckdb_databases() ORDER BY 1;")
            .output()
            .expect("failed to spawn duckdb CLI"),
        "nested-catalog probe",
        "duckdb_databases",
    );
    let rows = csv_rows(&visible);
    assert_eq!(
        rows[0],
        vec!["1".to_string()],
        "the nested catalog is addressable by name: {visible}"
    );
    assert!(
        !rows
            .iter()
            .any(|row| row[0].starts_with("__ducklake_metadata")),
        "the nested attach is HIDDEN, so it must not appear in duckdb_databases(): {rows:?}"
    );
    // The outer catalog reports the nested path — the literal string the
    // `ducklake:` prefix strip hands on.
    assert!(
        rows.iter()
            .any(|row| row[0] == "warehouse" && row[1] == format!("moraine:{}", store.display())),
        "the outer catalog's path is the nested attach string: {rows:?}"
    );
}

/// Which `ducklake_*` tables DuckLake reads and writes, over a workload
/// that reaches every catalog feature moraine models.
///
/// This is what says which scans are worth optimizing, and it is a set
/// equality on purpose: a table appearing here for the first time is
/// either one moraine already serves (fine, add it) or one it does not
/// (a bind error waiting for a user), and either way the pin should say
/// so rather than let it pass.
///
/// `R` is any statement that only reads; `W` covers `INSERT`, `UPDATE`,
/// `DELETE`, and `CREATE`, so a table marked `RW` is both read and
/// mutated somewhere in the workload.
#[test]
#[ignore = "needs the built DuckDB CLI and packaged Moraine extension"]
#[allow(clippy::too_many_lines)]
fn ducklakes_catalog_access_set_is_pinned() {
    let dir = TempDir::new("access-store");
    let data_dir = TempDir::new("access-data");

    let log = query_log(
        dir.path(),
        data_dir.path(),
        "lake",
        &[
            "CREATE TABLE lake.main.t(a BIGINT, b VARCHAR);",
            // Past the inlining limit, so a real data file and its stats land.
            "INSERT INTO lake.main.t SELECT range, 'x' FROM range(100);",
            "UPDATE lake.main.t SET b = 'y' WHERE a < 10;",
            "DELETE FROM lake.main.t WHERE a > 90;",
            "ALTER TABLE lake.main.t ADD COLUMN c DOUBLE;",
            "CREATE VIEW lake.main.v AS SELECT a FROM lake.main.t;",
            "COMMENT ON TABLE lake.main.t IS 'pinned';",
            "CALL ducklake_flush_inlined_data('lake');",
            "CALL ducklake_merge_adjacent_files('lake');",
            "CALL ducklake_expire_snapshots('lake', older_than => now());",
            "CALL ducklake_cleanup_old_files('lake', older_than => now());",
            "SELECT count(*) FROM lake.main.t;",
        ],
    );

    let mut access: std::collections::BTreeMap<String, (bool, bool)> =
        std::collections::BTreeMap::new();
    for statement in &log {
        // Only DuckLake's own metadata traffic: the outer statements name
        // `lake`, and the maintenance functions share the `ducklake_`
        // prefix with the tables.
        if !statement.contains("__ducklake_metadata_lake") {
            continue;
        }
        // A statement may open with a CTE; the verb after it says whether it writes.
        let upper = statement.trim_start().to_uppercase();
        let writes = ["INSERT", "UPDATE", "DELETE", "CREATE", "DROP"]
            .iter()
            .any(|verb| {
                upper.starts_with(verb)
                    || (upper.starts_with("WITH") && upper.contains(&format!(") {verb} ")))
            });
        for table in ducklake_tables_named_in(statement) {
            let entry = access.entry(table).or_insert((false, false));
            if writes {
                entry.1 = true;
            } else {
                entry.0 = true;
            }
        }
    }
    let observed: Vec<String> = access
        .into_iter()
        .map(|(table, (read, write))| {
            let mut ops = String::new();
            if read {
                ops.push('R');
            }
            if write {
                ops.push('W');
            }
            format!("{table} {ops}")
        })
        .collect();

    // Pinned against DuckLake ac7595b0: no write reaches any table through
    // SQL. Every entry is a table moraine serves; the two dynamic inline
    // families carry the ids this workload happens to allocate.
    let expected = [
        "ducklake_data_file R",
        "ducklake_delete_file R",
        "ducklake_file_partition_value R",
        "ducklake_files_scheduled_for_deletion R",
        "ducklake_inlined_data_1_1 R",
        "ducklake_inlined_data_1_2 R",
        "ducklake_inlined_delete_1 R",
        "ducklake_metadata R",
        "ducklake_schema_versions R",
        "ducklake_snapshot R",
        // Change records are staged directly; only their reads execute SQL.
        "ducklake_snapshot_changes R",
    ];
    assert_eq!(
        observed, expected,
        "DuckLake's catalog access set changed. Before moving this pin: a \
         new table must be one moraine serves, and a table that gained writes must have a \
         staged-row translation."
    );

    // `ducklake_file_variant_stats` is absent from this workload because
    // DuckLake writes it only for a column whose extra stats are VARIANT,
    // and none here is one. A table carrying a variant does reach it —
    // see `variant_columns_inline_flush_and_carry_their_statistics`.
    assert!(
        !observed
            .iter()
            .any(|entry| entry.starts_with("ducklake_file_variant_stats")),
        "DuckLake now touches ducklake_file_variant_stats: {observed:?}"
    );
}

/// Every `ducklake_*` identifier a statement names, deduplicated, in
/// first-seen order.
fn ducklake_tables_named_in(statement: &str) -> Vec<String> {
    let mut found = Vec::new();
    let bytes = statement.as_bytes();
    let mut index = 0;
    while let Some(offset) = statement[index..].find("ducklake_") {
        let start = index + offset;
        let mut end = start;
        while end < bytes.len() && (bytes[end].is_ascii_alphanumeric() || bytes[end] == b'_') {
            end += 1;
        }
        let name = &statement[start..end];
        // `__ducklake_metadata_lake` is the nested database, not a table.
        if name != "ducklake_metadata_lake" && !found.iter().any(|seen| seen == name) {
            found.push(name.to_string());
        }
        index = end;
    }
    found
}

/// The second conflict-propagation obligation: moraine must serve
/// DuckLake's conflict-resolution read *inside* an open write transaction,
/// because that is where `RunCommitLoop` issues it — between a failed
/// commit attempt and the next.
///
/// The query below is `GetSnapshotAndStatsAndChangesQuery` transcribed
/// verbatim from the pinned DuckLake source, with its two placeholders
/// substituted. Driving a real lost race here is not possible: moraine
/// admits one read-write process, so a second committer fences the first
/// instead of racing it. What moraine owes is that this read works and
/// reports the truth while a transaction is open, which is what this pins.
#[test]
#[ignore = "needs the built DuckDB CLI and packaged Moraine extension"]
fn moraine_serves_the_conflict_resolution_read_inside_a_transaction() {
    let dir = TempDir::new("conflict-store");
    let data_dir = TempDir::new("conflict-data");

    run_ducklake_sql(
        dir.path(),
        data_dir.path(),
        "CREATE TABLE lake.main.t(a BIGINT); INSERT INTO lake.main.t VALUES (1);",
    );

    let conflict_query = |snapshot_id: u64| {
        format!(
            "SELECT snapshot_id, schema_version, next_catalog_id, next_file_id, \
             COALESCE((SELECT STRING_AGG(changes_made, ',') \
             FROM \"__ducklake_metadata_lake\".\"main\".ducklake_snapshot_changes c \
             WHERE c.snapshot_id > {snapshot_id}), '') AS changes, \
             NULL AS table_id, NULL AS column_id, NULL AS record_count, NULL AS next_row_id, \
             NULL AS file_size_bytes, NULL AS contains_null, NULL AS contains_nan, \
             NULL AS min_value, NULL AS max_value, NULL AS extra_stats \
             FROM \"__ducklake_metadata_lake\".\"main\".ducklake_snapshot \
             WHERE snapshot_id = (SELECT MAX(snapshot_id) \
             FROM \"__ducklake_metadata_lake\".\"main\".ducklake_snapshot) \
             UNION ALL \
             SELECT NULL, NULL, NULL, NULL, NULL, table_id, column_id, record_count, \
             next_row_id, file_size_bytes, contains_null, contains_nan, min_value, max_value, \
             extra_stats \
             FROM \"__ducklake_metadata_lake\".\"main\".ducklake_table_stats \
             LEFT JOIN \"__ducklake_metadata_lake\".\"main\".ducklake_table_column_stats \
             USING (table_id) \
             WHERE record_count IS NOT NULL AND file_size_bytes IS NOT NULL \
             ORDER BY table_id NULLS FIRST;"
        )
    };

    // Inside an open write transaction, exactly where RunCommitLoop runs it.
    let inside = run_ducklake_sql(
        dir.path(),
        data_dir.path(),
        &format!(
            "BEGIN; INSERT INTO lake.main.t VALUES (2); {} ROLLBACK;",
            conflict_query(0)
        ),
    );
    let rows = csv_rows(&inside);
    assert!(
        !rows.is_empty(),
        "the conflict-resolution read returned nothing: {inside}"
    );
    // The head snapshot row comes first (table_id NULLS FIRST). Asserted
    // on the raw text rather than a parsed column: `changes` is a
    // comma-joined aggregate, which no naive CSV split survives.
    assert_eq!(rows[0][0], "2", "head snapshot id: {rows:?}");
    assert!(
        inside.contains("created_table"),
        "the changes column must aggregate every later snapshot's changes_made: {inside}"
    );
    // The statistics half of the union arrives too — DuckLake reads its
    // global stats from the same query.
    assert!(
        rows.len() > 1,
        "the table-stats half of the union is missing: {rows:?}"
    );
}

/// The DuckDB/DuckLake build pair the loadable is linked against, checked
/// by running rather than assumed.
///
/// moraine statically links the DuckDB `.github/duckdb-versions` names as
/// primary and bundles the patched DuckLake built against it. ABI friction
/// would show up as a load failure, a crash, or a wrong answer at the
/// boundary where DuckLake hands moraine C++ objects by pointer — so the
/// pin is: the bundle loads, reports DuckLake as the pinned revision, and
/// the full chain answers correctly.
#[test]
#[ignore = "needs the built DuckDB CLI and packaged Moraine extension"]
fn the_pinned_duckdb_and_ducklake_builds_interoperate() {
    let dir = TempDir::new("pin-store");
    let data_dir = TempDir::new("pin-data");

    assert_eq!(
        csv_rows(&run_ducklake_sql(
            dir.path(),
            data_dir.path(),
            "SELECT version();"
        )),
        vec![vec![duckdb_pin()]],
        "the CLI is not the pinned DuckDB release"
    );
    let extension_rows = csv_rows(&run_ducklake_sql(
        dir.path(),
        data_dir.path(),
        "SELECT extension_version FROM duckdb_extensions() WHERE extension_name = 'ducklake';",
    ));
    assert_eq!(
        extension_rows.len(),
        1,
        "DuckLake version: {extension_rows:?}"
    );
    assert_eq!(
        extension_rows[0].len(),
        1,
        "DuckLake version: {extension_rows:?}"
    );
    let extension_version = &extension_rows[0][0];
    assert!(
        extension_version.len() >= MINIMUM_GIT_ABBREVIATION_LENGTH
            && DUCKLAKE_SOURCE_COMMIT.starts_with(extension_version),
        "the bundled DuckLake reports source revision {extension_version}, not an \
         abbreviation of {DUCKLAKE_SOURCE_COMMIT}; re-verify every pin in this file and RFC \
         0006's version table"
    );

    // The chain answers: the interoperation itself, not just the version
    // strings.
    run_ducklake_sql(
        dir.path(),
        data_dir.path(),
        "CREATE TABLE lake.main.t(a BIGINT); INSERT INTO lake.main.t VALUES (1), (2);",
    );
    assert_eq!(
        csv_rows(&run_ducklake_sql(
            dir.path(),
            data_dir.path(),
            "SELECT sum(a) FROM lake.main.t;",
        )),
        vec![vec!["3"]],
    );
}

/// The primary DuckDB pin, read from the same manifest the build and the
/// release matrix use, so a bump moves one place. `xtask` is not a
/// dependency of this crate, so the file is included rather than called.
fn duckdb_pin() -> &'static str {
    include_str!("../../../../.github/duckdb-versions")
        .lines()
        .map(str::trim)
        .find(|line| !line.is_empty() && !line.starts_with('#'))
        .and_then(|entry| entry.split_whitespace().next())
        .expect(".github/duckdb-versions lists no DuckDB version")
}

/// Commit snapshots use the typed staging path instead of binding an INSERT.
#[test]
#[ignore = "needs the built DuckDB CLI and packaged Moraine extension"]
fn snapshot_commit_avoids_metadata_insert_sql() {
    let store = TempDir::new("snapshot-direct");
    let data = TempDir::new("snapshot-direct-data");
    let queries = query_log(
        store.path(),
        data.path(),
        "lake",
        &[
            "CREATE TABLE lake.main.t(i BIGINT);",
            "INSERT INTO lake.main.t VALUES (1);",
        ],
    );
    assert!(
        !queries
            .iter()
            .any(|query| query.contains("ducklake_snapshot VALUES")),
        "{queries:#?}"
    );
    let rows = csv_rows(&run_ducklake_sql(
        store.path(),
        data.path(),
        "SELECT count(*), count(snapshot_time), max(snapshot_id) FROM __ducklake_metadata_lake.ducklake_snapshot;",
    ));
    assert_eq!(rows, vec![vec!["3", "3", "2"]]);
}

/// New inline tables accept chunks without generating per-row SQL.
#[test]
#[ignore = "needs the built DuckDB CLI and packaged Moraine extension"]
fn first_inline_write_avoids_values_sql() {
    let store = TempDir::new("first-inline-append");
    let data = TempDir::new("first-inline-append-data");
    let queries = query_log(
        store.path(),
        data.path(),
        "lake",
        &[
            "BEGIN; CREATE TABLE lake.main.t(i BIGINT, s VARCHAR); INSERT INTO lake.main.t VALUES (1, 'first'), (2, NULL); COMMIT;",
            "BEGIN; ALTER TABLE lake.main.t ADD COLUMN extra BIGINT; INSERT INTO lake.main.t VALUES (3, 'new schema', 9); COMMIT;",
            "BEGIN; CREATE TABLE lake.main.discarded(i BIGINT); INSERT INTO lake.main.discarded VALUES (99); ROLLBACK;",
        ],
    );
    assert!(
        !queries.iter().any(|query| query.contains("INSERT INTO")
            && query.contains(".ducklake_inlined_data_")
            && !query.contains(".ducklake_inlined_data_tables")
            && query.contains("VALUES")),
        "{queries:#?}"
    );
    let rows = csv_rows(&run_ducklake_sql(
        store.path(),
        data.path(),
        "SELECT rowid, i, s, extra FROM lake.main.t ORDER BY i;",
    ));
    assert_eq!(
        rows,
        vec![
            vec!["0", "1", "first", "NULL"],
            vec!["1", "2", "NULL", "NULL"],
            vec!["2", "3", "new schema", "9"]
        ]
    );
    let discarded = csv_rows(&run_ducklake_sql(
        store.path(),
        data.path(),
        "SELECT count(*) FROM duckdb_tables() WHERE database_name = 'lake' AND table_name = 'discarded';",
    ));
    assert_eq!(discarded, vec![vec!["0"]]);
}

/// Snapshot lookup uses the pinned metadata provider without binding SQL.
#[test]
#[ignore = "needs the built DuckDB CLI and packaged Moraine extension"]
fn snapshot_lookup_avoids_metadata_select_sql() {
    let store = TempDir::new("snapshot-lookup-direct");
    let data = TempDir::new("snapshot-lookup-direct-data");
    let queries = query_log(
        store.path(),
        data.path(),
        "lake",
        &[
            "CREATE TABLE lake.main.t(i BIGINT);",
            "INSERT INTO lake.main.t VALUES (1);",
            "INSERT INTO lake.main.t VALUES (2);",
        ],
    );
    assert!(
        !queries.iter().any(|query| query
            .contains("SELECT snapshot_id, schema_version, next_catalog_id, next_file_id,")
            && query.contains("MAX(value)")),
        "{queries:#?}"
    );
    assert_eq!(
        csv_rows(&run_ducklake_sql(
            store.path(),
            data.path(),
            "SELECT i FROM lake.main.t ORDER BY i;"
        )),
        vec![vec!["1"], vec!["2"]]
    );
}

/// Snapshot lookup retains DuckLake's maximum-version check across option
/// scopes.
#[test]
#[ignore = "needs the built DuckDB CLI and packaged Moraine extension"]
fn snapshot_lookup_checks_catalog_version() {
    let store = TempDir::new("snapshot-lookup-version");
    let data = TempDir::new("snapshot-lookup-version-data");
    run_ducklake_sql(
        store.path(),
        data.path(),
        "CREATE TABLE lake.main.t(i BIGINT);",
    );
    with_catalog(store.path(), async |catalog| {
        catalog
            .commit(async |tx| {
                let main = tx.schema_by_name("main").await?.expect("main").id;
                let table = tx.table_by_name(main, "t").await?.expect("t").id;
                tx.set_option(moraine::OptionScope::Table(table), "version", "9.9")
                    .await
            })
            .await
            .unwrap();
    });
    let output = run_session(
        &Attach::Moraine {
            store_dir: store.path(),
            data_path: data.path(),
            options: "",
            read_only: false,
        },
        "INSERT INTO lake.main.t VALUES (1);",
    );
    assert!(!output.status.success(), "{}", combined_output(&output));
    assert!(
        combined_output(&output)
            .contains("The catalog was migrated by another connection from version 1.0 to 9.9"),
        "{}",
        combined_output(&output)
    );
}

/// Inline appends resolve the latest registered schema without metadata SQL.
#[test]
#[ignore = "needs the built DuckDB CLI and packaged Moraine extension"]
fn inline_append_avoids_registry_select_sql() {
    let store = TempDir::new("inline-registry-direct");
    let data = TempDir::new("inline-registry-direct-data");
    let queries = query_log(
        store.path(),
        data.path(),
        "lake",
        &[
            "CREATE TABLE lake.main.t(i BIGINT);",
            "INSERT INTO lake.main.t VALUES (1);",
            "ALTER TABLE lake.main.t ADD COLUMN s VARCHAR;",
            "INSERT INTO lake.main.t VALUES (2, 'new');",
            "INSERT INTO lake.main.t VALUES (3, NULL);",
        ],
    );
    assert!(
        !queries.iter().any(
            |query| query.contains("SELECT table_name, schema_version FROM")
                && query.contains("ducklake_inlined_data_tables")
        ),
        "{queries:#?}"
    );
    assert_eq!(
        csv_rows(&run_ducklake_sql(
            store.path(),
            data.path(),
            "SELECT rowid, i, s FROM lake.main.t ORDER BY i;"
        )),
        vec![
            vec!["0", "1", "NULL"],
            vec!["1", "2", "new"],
            vec!["2", "3", "NULL"]
        ]
    );
}

/// Appends fetch only their statistics and stage their metadata without SQL.
#[test]
#[ignore = "needs the built DuckDB CLI and packaged Moraine extension"]
fn append_statistics_avoid_metadata_sql() {
    let store = TempDir::new("append-statistics-direct");
    let data = TempDir::new("append-statistics-direct-data");
    run_ducklake_sql(
        store.path(),
        data.path(),
        "CREATE TABLE lake.main.t(i BIGINT, s VARCHAR, f DOUBLE);
         CREATE TABLE lake.main.other(i BIGINT);
         INSERT INTO lake.main.t VALUES (1, 'seed', 1.0);
         INSERT INTO lake.main.other VALUES (100);",
    );
    let queries = query_log(
        store.path(),
        data.path(),
        "lake",
        &[
            "INSERT INTO lake.main.t VALUES (2, NULL, 'NaN');",
            "BEGIN; CALL ducklake_set_commit_message('lake', 'writer', 'append', extra_info => 'details'); INSERT INTO lake.main.t VALUES (3, 'quoted '' long string payload', NULL); COMMIT;",
            "INSERT INTO lake.main.other VALUES (101);",
        ],
    );
    for query in &queries {
        assert!(
            !query.contains("SELECT table_id, column_id, record_count"),
            "{query}"
        );
        assert!(
            !query.contains("UPDATE") || !query.contains("ducklake_table_stats"),
            "{query}"
        );
        assert!(
            !query.contains("UPDATE") || !query.contains("ducklake_table_column_stats"),
            "{query}"
        );
        assert!(
            !query.contains("INSERT INTO") || !query.contains("ducklake_snapshot_changes"),
            "{query}"
        );
    }
    assert_eq!(
        csv_rows(&run_ducklake_sql(
            store.path(),
            data.path(),
            "SELECT record_count, next_row_id FROM __ducklake_metadata_lake.ducklake_table_stats ORDER BY table_id;"
        )),
        vec![vec!["3", "3"], vec!["2", "2"]]
    );
    assert_eq!(
        csv_rows(&run_ducklake_sql(
            store.path(),
            data.path(),
            "SELECT rowid, i FROM lake.main.t ORDER BY i;"
        )),
        vec![vec!["0", "1"], vec!["1", "2"], vec!["2", "3"]]
    );
    assert_eq!(
        csv_rows(&run_ducklake_sql(
            store.path(),
            data.path(),
            "SELECT author, commit_message, commit_extra_info FROM __ducklake_metadata_lake.ducklake_snapshot_changes WHERE author = 'writer';"
        )),
        vec![vec!["writer", "append", "details"]]
    );
    assert_eq!(
        csv_rows(&run_ducklake_sql(
            store.path(),
            data.path(),
            "SELECT column_id, contains_null, contains_nan, min_value, max_value FROM __ducklake_metadata_lake.ducklake_table_column_stats WHERE table_id = (SELECT table_id FROM __ducklake_metadata_lake.ducklake_table WHERE table_name = 't') ORDER BY column_id;"
        )),
        vec![
            vec!["1", "false", "NULL", "1", "3"],
            vec![
                "2",
                "true",
                "NULL",
                "\"quoted ' long string payload\"",
                "seed"
            ],
            vec!["3", "true", "true", "1.0", "nan"]
        ]
    );
}

/// A statistics lookup does not deserialize another table's statistics.
#[test]
#[ignore = "needs the built DuckDB CLI and packaged Moraine extension"]
fn append_statistics_are_table_scoped() {
    let store = TempDir::new("statistics-scope");
    let data = TempDir::new("statistics-scope-data");
    run_ducklake_sql(
        store.path(),
        data.path(),
        "CREATE TABLE lake.main.t(i BIGINT);
         CREATE TABLE lake.main.unrelated(g GEOMETRY);
         INSERT INTO lake.main.t VALUES (1);
         INSERT INTO lake.main.unrelated VALUES ('POINT(1 2)'::GEOMETRY);",
    );
    // The unrelated table's statistics are made undeserializable.
    with_catalog(store.path(), async |catalog| {
        catalog
            .commit(async |tx| {
                let main = tx.schema_by_name("main").await?.expect("main").id;
                let table = tx
                    .table_by_name(main, "unrelated")
                    .await?
                    .expect("unrelated")
                    .id;
                let column = tx.columns_of(table).await?[0].id;
                tx.update_column_stats(
                    table,
                    column,
                    moraine::ColumnStats {
                        extra_stats: Some("invalid-json".into()),
                        ..Default::default()
                    },
                )
                .await
            })
            .await
            .unwrap();
    });
    assert_eq!(
        csv_rows(&run_ducklake_sql(
            store.path(),
            data.path(),
            "INSERT INTO lake.main.t VALUES (2); SELECT rowid, i FROM lake.main.t ORDER BY i;"
        )),
        vec![vec!["0", "1"], vec!["1", "2"]]
    );
}

/// Catalog options and global statistics load without intermediate metadata
/// SQL.
#[test]
#[ignore = "needs the built DuckDB CLI and packaged Moraine extension"]
fn catalog_options_and_statistics_avoid_metadata_sql() {
    let store = TempDir::new("typed-catalog-reads");
    let data = TempDir::new("typed-catalog-reads-data");
    run_ducklake_sql(
        store.path(),
        data.path(),
        "CREATE TABLE lake.main.items(id BIGINT); INSERT INTO lake.main.items VALUES (1), (2);",
    );
    let queries = query_log(
        store.path(),
        data.path(),
        "lake",
        &["SELECT count(*), min(id), max(id) FROM lake.main.items;"],
    );
    for query in &queries {
        let normalized = query.split_whitespace().collect::<Vec<_>>().join(" ");
        assert!(
            !normalized.starts_with("SELECT key, value, scope, scope_id FROM"),
            "options still use metadata SQL: {queries:#?}"
        );
        assert!(
            !normalized.contains("FROM \"__ducklake_metadata_lake\".\"main\".ducklake_table_stats"),
            "statistics still use metadata SQL: {queries:#?}"
        );
    }
    assert_eq!(
        csv_rows(&run_ducklake_sql(
            store.path(),
            data.path(),
            "SELECT count(*), min(id), max(id) FROM lake.main.items;"
        )),
        vec![vec!["2", "1", "2"]]
    );
}

/// Reopening catalog definitions preserves nested columns, defaults, views,
/// macros, and historical schemas without metadata SELECTs.
#[test]
#[ignore = "needs the built DuckDB CLI and packaged Moraine extension"]
fn catalog_definitions_avoid_metadata_sql() {
    let store = TempDir::new("typed-definitions");
    let data = TempDir::new("typed-definitions-data");
    run_ducklake_sql(store.path(), data.path(),
        "CREATE SCHEMA lake.inventory;
         CREATE TABLE lake.inventory.items(id BIGINT, payload STRUCT(label VARCHAR, values INTEGER[]), price INTEGER DEFAULT 7);
         INSERT INTO lake.inventory.items(id, payload) VALUES (1, {'label': 'first', 'values': [2, 3]});
         CREATE VIEW lake.inventory.labels AS SELECT id, payload.label AS label FROM lake.inventory.items;
         CREATE MACRO lake.inventory.twice(x) AS x * 2;
         COMMENT ON TABLE lake.inventory.items IS 'inventory';
         COMMENT ON COLUMN lake.inventory.items.price IS 'unit price';");
    let queries = query_log(
        store.path(),
        data.path(),
        "lake",
        &[
            "SELECT id, payload.label, price, lake.inventory.twice(price) FROM lake.inventory.items;",
            "SELECT * FROM lake.inventory.labels;",
            "SELECT id, payload.label, price FROM lake.inventory.items AT (VERSION => 3);",
        ],
    );
    for query in &queries {
        let tables = ducklake_tables_named_in(query);
        assert!(
            !tables.iter().any(|name| matches!(
                name.as_str(),
                "ducklake_schema"
                    | "ducklake_table"
                    | "ducklake_column"
                    | "ducklake_view"
                    | "ducklake_macro"
                    | "ducklake_partition_info"
                    | "ducklake_sort_info"
            )),
            "catalog definitions still use metadata SQL: {query}"
        );
    }
    assert_eq!(
        csv_rows(&run_ducklake_sql(
            store.path(),
            data.path(),
            "SELECT id, payload.label, price, lake.inventory.twice(price) FROM lake.inventory.items;"
        )),
        vec![vec!["1", "first", "7", "14"]]
    );
}

/// Version and timestamp time travel resolve retained snapshots without SQL.
#[test]
#[ignore = "needs the built DuckDB CLI and packaged Moraine extension"]
fn historical_snapshot_lookup_avoids_metadata_sql() {
    let store = TempDir::new("typed-historical-snapshots");
    let data = TempDir::new("typed-historical-snapshots-data");
    run_ducklake_sql(
        store.path(),
        data.path(),
        "CREATE TABLE lake.main.items(id BIGINT); INSERT INTO lake.main.items VALUES (1); INSERT INTO lake.main.items VALUES (2);",
    );
    let timestamp = csv_rows(&run_ducklake_sql(store.path(), data.path(),
        "SELECT snapshot_time FROM __ducklake_metadata_lake.ducklake_snapshot WHERE snapshot_id = 2;"))[0][0].clone();
    let at_time = format!("SELECT id FROM lake.main.items AT (TIMESTAMP => '{timestamp}');");
    let queries = query_log(
        store.path(),
        data.path(),
        "lake",
        &[
            "SELECT id FROM lake.main.items AT (VERSION => 2);",
            &at_time,
        ],
    );
    for query in &queries {
        assert!(
            !query.contains("FROM \"__ducklake_metadata_lake\".\"main\".ducklake_snapshot"),
            "historical snapshots still use metadata SQL: {query}"
        );
    }
    assert_eq!(
        csv_rows(&run_ducklake_sql(store.path(), data.path(), &at_time)),
        vec![vec!["1"]]
    );
}

/// Inline projections and change feeds use the snapshot-scoped Arrow reader.
#[test]
#[ignore = "needs the built DuckDB CLI and packaged Moraine extension"]
fn inline_reads_avoid_metadata_sql() {
    let store = TempDir::new("typed-inline-reads");
    let data = TempDir::new("typed-inline-reads-data");
    run_ducklake_sql(
        store.path(),
        data.path(),
        "CREATE TABLE lake.main.items(id BIGINT, payload STRUCT(label VARCHAR, numbers INTEGER[]));
         INSERT INTO lake.main.items VALUES (1, {'label': 'first', 'numbers': [2, 3]}), (2, NULL);
         UPDATE lake.main.items SET payload = {'label': 'changed', 'numbers': [4]} WHERE id = 1;
         ALTER TABLE lake.main.items ADD COLUMN extra INTEGER DEFAULT 7;
         INSERT INTO lake.main.items VALUES (3, {'label': 'new', 'numbers': []}, 9);
         DELETE FROM lake.main.items WHERE id = 2;",
    );
    let queries = query_log(
        store.path(),
        data.path(),
        "lake",
        &[
            "SELECT id, payload.label, extra FROM lake.main.items ORDER BY id;",
            "SELECT id, payload FROM lake.main.items AT (VERSION => 2) ORDER BY id;",
            "SELECT snapshot_id, rowid, change_type, id FROM ducklake_table_changes('lake', 'main', 'items', 2, 6) ORDER BY ALL;",
        ],
    );
    assert!(
        !queries.iter().any(|query| ducklake_tables_named_in(query)
            .iter()
            .any(|name| name.starts_with("ducklake_inlined_data_")
                || name == "ducklake_schema_versions")),
        "inline reads still use metadata SQL: {queries:#?}"
    );
    assert_eq!(
        csv_rows(&run_ducklake_sql(
            store.path(),
            data.path(),
            "SELECT id, payload.label, extra FROM lake.main.items ORDER BY id;"
        )),
        vec![vec!["1", "changed", "7"], vec!["3", "new", "9"]]
    );
}

/// File scans retain partition pruning, delete files, and time travel without
/// metadata SQL for their file inventory.
#[test]
#[ignore = "needs the built DuckDB CLI and packaged Moraine extension"]
fn file_lists_avoid_metadata_sql() {
    let store = TempDir::new("typed-file-lists");
    let data = TempDir::new("typed-file-lists-data");
    run_ducklake_sql(
        store.path(),
        data.path(),
        "CALL lake.set_option('data_inlining_row_limit', 0);
         CREATE TABLE lake.main.items(id BIGINT, part INTEGER);
         ALTER TABLE lake.main.items SET PARTITIONED BY (part);
         INSERT INTO lake.main.items VALUES (1, 1), (2, 1), (3, 2);
         DELETE FROM lake.main.items WHERE id = 1;",
    );
    let queries = query_log(
        store.path(),
        data.path(),
        "lake",
        &[
            "SELECT id FROM lake.main.items WHERE part = 1 ORDER BY id;",
            "SELECT id FROM lake.main.items AT (VERSION => 3) ORDER BY id;",
            "SELECT count(*) FROM ducklake_list_files('lake', 'items');",
        ],
    );
    assert!(
        !queries.iter().any(|query| ducklake_tables_named_in(query)
            .iter()
            .any(|name| name == "ducklake_data_file" || name == "ducklake_delete_file")),
        "file inventories still use metadata SQL: {queries:#?}"
    );
    assert_eq!(
        csv_rows(&run_ducklake_sql(
            store.path(),
            data.path(),
            "SELECT id FROM lake.main.items WHERE part = 1 ORDER BY id;"
        )),
        vec![vec!["2"]]
    );
    assert_eq!(
        csv_rows(&run_ducklake_sql(
            store.path(),
            data.path(),
            "SELECT id FROM lake.main.items AT (VERSION => 3) ORDER BY id;"
        )),
        vec![vec!["1"], vec!["2"], vec!["3"]]
    );
}

/// File filters preserve cross-column disjunctions, NaNs, nulls, and top-N
/// results.
#[test]
#[ignore = "needs the built DuckDB CLI and packaged Moraine extension"]
fn typed_file_filters_preserve_rows() {
    let store = TempDir::new("typed-file-filters");
    let data = TempDir::new("typed-file-filters-data");
    run_ducklake_sql(
        store.path(),
        data.path(),
        "CALL lake.set_option('data_inlining_row_limit', 0);
         CREATE TABLE lake.main.items(id BIGINT, label VARCHAR, amount DOUBLE);
         INSERT INTO lake.main.items VALUES (1, 'alpha', 1), (2, NULL, NULL);
         INSERT INTO lake.main.items VALUES (3, 'beta', 'NaN'), (4, 'gamma', 4);
         INSERT INTO lake.main.items VALUES (5, 'delta', 5), (6, 'epsilon', 6);",
    );
    for (query, expected) in [
        (
            "SELECT id FROM lake.main.items WHERE (id = 1 AND label = 'alpha') OR (id = 4 AND amount > 3) ORDER BY id;",
            vec![vec!["1"], vec!["4"]],
        ),
        (
            "SELECT id FROM lake.main.items WHERE amount > 4 ORDER BY id;",
            vec![vec!["3"], vec!["5"], vec!["6"]],
        ),
        (
            "SELECT id FROM lake.main.items WHERE label IS NULL OR amount IS NULL ORDER BY id;",
            vec![vec!["2"]],
        ),
        (
            "SELECT id FROM lake.main.items ORDER BY amount DESC NULLS LAST LIMIT 2;",
            vec![vec!["3"], vec!["6"]],
        ),
        (
            "SELECT id FROM lake.main.items WHERE label >= 'delta' ORDER BY id;",
            vec![vec!["4"], vec!["5"], vec!["6"]],
        ),
    ] {
        assert_eq!(
            csv_rows(&run_ducklake_sql(store.path(), data.path(), query)),
            expected,
            "{query}"
        );
    }
}

/// Inline delete masks use the same pinned snapshot as their Parquet files.
#[test]
#[ignore = "needs the built DuckDB CLI and packaged Moraine extension"]
fn inline_file_deletions_avoid_metadata_sql() {
    let store = TempDir::new("typed-file-deletions");
    let data = TempDir::new("typed-file-deletions-data");
    run_ducklake_sql(
        store.path(),
        data.path(),
        "CREATE TABLE lake.main.items(id BIGINT);
         INSERT INTO lake.main.items SELECT range FROM range(100);
         DELETE FROM lake.main.items WHERE id = 1;",
    );
    let queries = query_log(
        store.path(),
        data.path(),
        "lake",
        &[
            "SELECT id FROM lake.main.items WHERE id < 3 ORDER BY id;",
            "SELECT id FROM lake.main.items AT (VERSION => 2) WHERE id < 3 ORDER BY id;",
        ],
    );
    assert!(
        !queries
            .iter()
            .any(|query| query.contains("ducklake_inlined_delete_")),
        "inline deletion masks still use metadata SQL: {queries:#?}"
    );
    for (query, expected) in [
        (
            "SELECT id FROM lake.main.items WHERE id < 3 ORDER BY id;",
            vec![vec!["0"], vec!["2"]],
        ),
        (
            "SELECT id FROM lake.main.items AT (VERSION => 2) WHERE id < 3 ORDER BY id;",
            vec![vec!["0"], vec!["1"], vec!["2"]],
        ),
    ] {
        assert_eq!(
            csv_rows(&run_ducklake_sql(store.path(), data.path(), query)),
            expected
        );
    }
}

/// Parquet change feeds resolve their files and rewrite exclusions without SQL.
#[test]
#[ignore = "needs the built DuckDB CLI and packaged Moraine extension"]
fn parquet_change_feeds_avoid_metadata_sql() {
    let store = TempDir::new("typed-parquet-changes");
    let data = TempDir::new("typed-parquet-changes-data");
    run_ducklake_sql(
        store.path(),
        data.path(),
        "CALL lake.set_option('data_inlining_row_limit', 0);
         CREATE TABLE lake.main.items(id BIGINT);
         INSERT INTO lake.main.items VALUES (1), (2);
         DELETE FROM lake.main.items WHERE id = 1;
         UPDATE lake.main.items SET id = 3 WHERE id = 2;",
    );
    let queries = query_log(
        store.path(),
        data.path(),
        "lake",
        &[
            "SELECT * FROM ducklake_table_insertions('lake', 'main', 'items', 0, 4);",
            "SELECT * FROM ducklake_table_deletions('lake', 'main', 'items', 0, 4);",
            "SELECT * FROM ducklake_table_changes('lake', 'main', 'items', 0, 4);",
        ],
    );
    assert!(
        !queries.iter().any(
            |query| ducklake_tables_named_in(query).iter().any(|name| matches!(
                name.as_str(),
                "ducklake_data_file" | "ducklake_delete_file" | "ducklake_snapshot_changes"
            ))
        ),
        "Parquet change feeds still use metadata SQL: {queries:#?}"
    );
    assert_eq!(
        csv_rows(&run_ducklake_sql(
            store.path(),
            data.path(),
            "SELECT snapshot_id, change_type, id FROM ducklake_table_changes('lake', 'main', 'items', 0, 4) ORDER BY snapshot_id, change_type, id;"
        )),
        vec![
            vec!["2", "insert", "1"],
            vec!["2", "insert", "2"],
            vec!["3", "delete", "1"],
            vec!["4", "update_postimage", "3"],
            vec!["4", "update_preimage", "2"]
        ]
    );
}

/// Exact row counts for aggregate pruning come from typed file, delete, and
/// inline reads.
#[test]
#[ignore = "needs the built DuckDB CLI and packaged Moraine extension"]
fn net_row_counts_avoid_metadata_sql() {
    let store = TempDir::new("typed-net-row-counts");
    let data = TempDir::new("typed-net-row-counts-data");
    run_ducklake_sql(
        store.path(),
        data.path(),
        "CALL lake.set_option('data_inlining_row_limit', 0);
         CREATE TABLE lake.main.items(id BIGINT);
         INSERT INTO lake.main.items SELECT range FROM range(100);
         DELETE FROM lake.main.items WHERE id = 2;
         CALL lake.set_option('data_inlining_row_limit', 10);
         INSERT INTO lake.main.items VALUES (100), (101), (102);
         DELETE FROM lake.main.items WHERE id = 1;
         DELETE FROM lake.main.items WHERE id = 101;",
    );
    let queries = query_log(
        store.path(),
        data.path(),
        "lake",
        &[
            "SELECT count(*) FROM lake.main.items;",
            "SELECT min(id), max(id) FROM lake.main.items;",
        ],
    );
    assert!(
        !queries.iter().any(|query| ducklake_tables_named_in(query)
            .iter()
            .any(|name| name == "ducklake_data_file"
                || name == "ducklake_delete_file"
                || name.starts_with("ducklake_inlined_"))),
        "net row counts still use metadata SQL: {queries:#?}"
    );
    assert_eq!(
        csv_rows(&run_ducklake_sql(
            store.path(),
            data.path(),
            "SELECT count(*) FROM lake.main.items
             UNION ALL
             SELECT count(*) FROM lake.main.items WHERE id >= 0;"
        )),
        vec![vec!["100"], vec!["100"]]
    );
}

/// Column id allocation after a drop reads the column history without SQL.
#[test]
#[ignore = "needs the built DuckDB CLI and packaged Moraine extension"]
fn next_column_id_avoids_metadata_sql() {
    let store = TempDir::new("typed-next-column-id");
    let data = TempDir::new("typed-next-column-id-data");
    run_ducklake_sql(
        store.path(),
        data.path(),
        "CREATE TABLE lake.main.t(a BIGINT, b BIGINT);
         INSERT INTO lake.main.t VALUES (1, 2);
         ALTER TABLE lake.main.t DROP COLUMN b;",
    );
    let queries = query_log(
        store.path(),
        data.path(),
        "lake",
        &[
            "ALTER TABLE lake.main.t ADD COLUMN c BIGINT;",
            "INSERT INTO lake.main.t VALUES (3, 4);",
        ],
    );
    assert!(
        !queries.iter().any(|query| query.contains("MAX(column_id)")),
        "column id allocation still uses metadata SQL: {queries:#?}"
    );
    assert_eq!(
        csv_rows(&run_ducklake_sql(
            store.path(),
            data.path(),
            "SELECT (SELECT max(column_id) FROM __ducklake_metadata_lake.ducklake_column WHERE column_name = 'c')
                  > (SELECT max(column_id) FROM __ducklake_metadata_lake.ducklake_column WHERE column_name = 'b');"
        )),
        vec![vec!["true"]],
        "the dropped column's id is not reused"
    );
    assert_eq!(
        csv_rows(&run_ducklake_sql(
            store.path(),
            data.path(),
            "SELECT a, coalesce(c, -1) AS c FROM lake.main.t ORDER BY a;"
        )),
        vec![vec!["1", "-1"], vec!["3", "4"]]
    );
}

/// Table size summaries count files through typed reads.
#[test]
#[ignore = "needs the built DuckDB CLI and packaged Moraine extension"]
fn table_sizes_avoid_metadata_sql() {
    let store = TempDir::new("typed-table-sizes");
    let data = TempDir::new("typed-table-sizes-data");
    run_ducklake_sql(
        store.path(),
        data.path(),
        "CALL lake.set_option('data_inlining_row_limit', 0);
         CREATE TABLE lake.main.items(id BIGINT);
         CREATE TABLE lake.main.empty(id BIGINT);
         INSERT INTO lake.main.items SELECT range FROM range(100);
         DELETE FROM lake.main.items WHERE id = 1;",
    );
    let sizes = "SELECT table_name, file_count, delete_file_count, file_size_bytes > 0, \
                 delete_file_size_bytes > 0 FROM ducklake_table_info('lake') ORDER BY table_name;";
    let queries = query_log(
        store.path(),
        data.path(),
        "lake",
        &[
            sizes,
            "SELECT database_name FROM pragma_database_size() WHERE database_name = 'lake';",
        ],
    );
    assert!(
        !queries.iter().any(|query| ducklake_tables_named_in(query)
            .iter()
            .any(|name| name == "ducklake_data_file" || name == "ducklake_delete_file")),
        "table sizes still use metadata SQL: {queries:#?}"
    );
    assert_eq!(
        csv_rows(&run_ducklake_sql(store.path(), data.path(), sizes)),
        vec![
            vec!["empty", "0", "0", "false", "false"],
            vec!["items", "1", "1", "true", "true"]
        ]
    );
}

/// With typed commits enabled, an append-only commit publishes its files,
/// inline rows, statistics, and snapshot without metadata SQL writes.
#[test]
#[ignore = "needs the built DuckDB CLI and packaged Moraine extension"]
fn typed_commits_route_appends_without_metadata_sql() {
    let store = TempDir::new("typed-commit-appends");
    let data = TempDir::new("typed-commit-appends-data");
    run_ducklake_sql(
        store.path(),
        data.path(),
        "CREATE TABLE lake.main.items(id BIGINT, name VARCHAR);
         CALL lake.set_option('data_inlining_row_limit', 10);
         INSERT INTO lake.main.items VALUES (1, 'seed');",
    );
    let queries = query_log(
        store.path(),
        data.path(),
        "lake",
        &[
            "INSERT INTO lake.main.items VALUES (2, 'inline'), (3, 'inline');",
            "INSERT INTO lake.main.items SELECT range, 'file' FROM range(10, 110);",
        ],
    );
    let writes: Vec<&String> = queries
        .iter()
        .filter(|query| {
            let statement = query.trim_start().to_ascii_uppercase();
            (statement.starts_with("INSERT") || statement.starts_with("UPDATE"))
                && query.contains("__ducklake_metadata_lake")
        })
        .collect();
    assert!(
        writes.is_empty(),
        "typed commits still write metadata through SQL: {writes:#?}"
    );
    assert_eq!(
        csv_rows(&run_ducklake_sql(
            store.path(),
            data.path(),
            "SELECT count(*), min(id), max(id) FROM lake.main.items;"
        )),
        vec![vec!["103", "1", "109"]]
    );
    assert_eq!(
        csv_rows(&run_ducklake_sql(
            store.path(),
            data.path(),
            "SELECT file_count, delete_file_count FROM ducklake_table_info('lake') WHERE table_name = 'items';"
        )),
        vec![vec!["1", "0"]]
    );
    assert_eq!(
        csv_rows(&run_ducklake_sql(
            store.path(),
            data.path(),
            "SELECT record_count FROM __ducklake_metadata_lake.ducklake_table_stats;"
        )),
        vec![vec!["103"]]
    );
}

/// With typed commits enabled, deletes publish their delete files, inline
/// deletions, and tombstones without metadata SQL writes.
#[test]
#[ignore = "needs the built DuckDB CLI and packaged Moraine extension"]
fn typed_commits_route_deletes_without_metadata_sql() {
    let store = TempDir::new("typed-commit-deletes");
    let data = TempDir::new("typed-commit-deletes-data");
    run_ducklake_sql(
        store.path(),
        data.path(),
        "CREATE TABLE lake.main.items(id BIGINT);
         CALL lake.set_option('data_inlining_row_limit', 10);
         INSERT INTO lake.main.items SELECT range FROM range(100);
         INSERT INTO lake.main.items VALUES (100), (101), (102);",
    );
    let queries = query_log(
        store.path(),
        data.path(),
        "lake",
        &[
            "DELETE FROM lake.main.items WHERE id = 5;",
            "DELETE FROM lake.main.items WHERE id = 101;",
            "DELETE FROM lake.main.items WHERE id BETWEEN 10 AND 59;",
        ],
    );
    let writes: Vec<&String> = queries
        .iter()
        .filter(|query| {
            let statement = query.trim_start().to_ascii_uppercase();
            (statement.starts_with("INSERT")
                || statement.starts_with("UPDATE")
                || statement.starts_with("DELETE"))
                && query.contains("__ducklake_metadata_lake")
        })
        .collect();
    assert!(
        writes.is_empty(),
        "typed commits still write metadata through SQL: {writes:#?}"
    );
    assert_eq!(
        csv_rows(&run_ducklake_sql(
            store.path(),
            data.path(),
            "SELECT count(*), min(id), max(id) FROM lake.main.items;"
        )),
        vec![vec!["51", "0", "102"]]
    );
    assert_eq!(
        csv_rows(&run_ducklake_sql(
            store.path(),
            data.path(),
            "SELECT count(*) FROM lake.main.items WHERE id IN (5, 101, 10, 59);"
        )),
        vec![vec!["0"]]
    );
    assert_eq!(
        csv_rows(&run_ducklake_sql(
            store.path(),
            data.path(),
            "SELECT (SELECT count(*) FROM __ducklake_metadata_lake.ducklake_delete_file),
                    (SELECT count(*) FROM __ducklake_metadata_lake.ducklake_inlined_delete_1);"
        )),
        vec![vec!["1", "1"]]
    );
}

/// A delete that empties a committed file drops the file on the typed
/// route: it ends with history, its rows leave the count, and time travel
/// still reads it.
#[test]
#[ignore = "needs the built DuckDB CLI and packaged Moraine extension"]
fn typed_commits_route_whole_file_drops_without_metadata_sql() {
    let store = TempDir::new("typed-commit-drop");
    let data = TempDir::new("typed-commit-drop-data");
    run_ducklake_sql(
        store.path(),
        data.path(),
        "CALL lake.set_option('data_inlining_row_limit', 0);
         CREATE TABLE lake.main.items(id BIGINT);
         INSERT INTO lake.main.items SELECT range FROM range(50);
         INSERT INTO lake.main.items SELECT range FROM range(50, 100);",
    );
    let queries = query_log(
        store.path(),
        data.path(),
        "lake",
        &["DELETE FROM lake.main.items WHERE id < 50;"],
    );
    assert_no_metadata_writes(&queries);
    assert_eq!(
        csv_rows(&run_ducklake_sql(
            store.path(),
            data.path(),
            "SELECT count(*), min(id), (SELECT count(*) FROM lake.main.items AT (VERSION => 3))
             FROM lake.main.items;"
        )),
        vec![vec!["50", "50", "100"]]
    );
    assert_eq!(
        csv_rows(&run_ducklake_sql(
            store.path(),
            data.path(),
            "SELECT (SELECT count(*) FROM __ducklake_metadata_lake.ducklake_data_file WHERE end_snapshot IS NOT NULL),
                    (SELECT count(*) FROM __ducklake_metadata_lake.ducklake_delete_file),
                    (SELECT record_count FROM __ducklake_metadata_lake.ducklake_table_stats);"
        )),
        vec![vec!["1", "0", "50"]]
    );
}

/// With typed commits enabled, catalog changes publish without metadata SQL
/// writes, keeping DuckLake's identities, defaults, and time travel.
#[test]
#[ignore = "needs the built DuckDB CLI and packaged Moraine extension"]
fn typed_commits_route_ddl_without_metadata_sql() {
    let store = TempDir::new("typed-commit-ddl");
    let data = TempDir::new("typed-commit-ddl-data");
    run_ducklake_sql(
        store.path(),
        data.path(),
        "CALL lake.set_option('data_inlining_row_limit', 10);",
    );
    let queries = query_log(
        store.path(),
        data.path(),
        "lake",
        &[
            "CREATE SCHEMA lake.sales;",
            "BEGIN; CREATE TABLE lake.sales.orders(id BIGINT NOT NULL, note VARCHAR DEFAULT 'none'); \
             INSERT INTO lake.sales.orders VALUES (1, 'a'), (2, 'b'); COMMIT;",
            "INSERT INTO lake.sales.orders SELECT range, 'bulk' FROM range(10, 110);",
            "ALTER TABLE lake.sales.orders ADD COLUMN qty INTEGER DEFAULT 7;",
            "ALTER TABLE lake.sales.orders RENAME COLUMN note TO memo;",
            "ALTER TABLE lake.sales.orders RENAME TO purchases;",
            "ALTER TABLE lake.sales.purchases DROP COLUMN memo;",
            "CREATE TABLE lake.sales.scratch(i BIGINT);",
            "DROP TABLE lake.sales.scratch;",
        ],
    );
    let writes: Vec<&String> = queries
        .iter()
        .filter(|query| {
            let statement = query.trim_start().to_ascii_uppercase();
            (statement.starts_with("INSERT")
                || statement.starts_with("UPDATE")
                || statement.starts_with("DELETE"))
                && query.contains("__ducklake_metadata_lake")
        })
        .collect();
    assert!(
        writes.is_empty(),
        "typed commits still write metadata through SQL: {writes:#?}"
    );
    assert_eq!(
        csv_rows(&run_ducklake_sql(
            store.path(),
            data.path(),
            "SELECT count(*), min(id), max(id), min(qty), max(qty) FROM lake.sales.purchases;"
        )),
        vec![vec!["102", "1", "109", "7", "7"]]
    );
    assert_eq!(
        csv_rows(&run_ducklake_sql(
            store.path(),
            data.path(),
            "SELECT column_name FROM (DESCRIBE lake.sales.purchases) ORDER BY column_name;"
        )),
        vec![vec!["id"], vec!["qty"]]
    );
    // Time travel still reads the dropped column at the snapshot that had it.
    assert_eq!(
        csv_rows(&run_ducklake_sql(
            store.path(),
            data.path(),
            "SELECT note FROM lake.sales.orders AT (VERSION => 3) WHERE id = 2;"
        )),
        vec![vec!["b"]]
    );
    assert_eq!(
        csv_rows(&run_ducklake_sql(
            store.path(),
            data.path(),
            "SELECT count(*) FROM (SHOW ALL TABLES) WHERE schema = 'sales';"
        )),
        vec![vec!["1"]]
    );
}

/// A column added with a default in the transaction that also appends gets
/// bounds covering the default and the appended values.
#[test]
#[ignore = "needs the built DuckDB CLI and packaged Moraine extension"]
fn typed_commits_merge_added_column_defaults_with_appends() {
    let store = TempDir::new("typed-commit-added-default");
    let data = TempDir::new("typed-commit-added-default-data");
    run_ducklake_sql(
        store.path(),
        data.path(),
        "CALL lake.set_option('data_inlining_row_limit', 0);
         CREATE TABLE lake.main.t(id BIGINT);
         INSERT INTO lake.main.t SELECT range FROM range(10);",
    );
    let queries = query_log(
        store.path(),
        data.path(),
        "lake",
        &[
            "BEGIN; ALTER TABLE lake.main.t ADD COLUMN bonus INTEGER DEFAULT 42; \
             INSERT INTO lake.main.t VALUES (10, 43), (11, 41); COMMIT;",
        ],
    );
    assert_no_metadata_writes(&queries);
    assert_eq!(
        csv_rows(&run_ducklake_sql(
            store.path(),
            data.path(),
            "SELECT min(bonus), max(bonus), count(*) FROM lake.main.t;"
        )),
        vec![vec!["41", "43", "12"]]
    );
    assert_eq!(
        csv_rows(&run_ducklake_sql(
            store.path(),
            data.path(),
            "SELECT min_value, max_value FROM __ducklake_metadata_lake.ducklake_table_column_stats
             WHERE column_id = (SELECT column_id FROM __ducklake_metadata_lake.ducklake_column
                                WHERE column_name = 'bonus' AND end_snapshot IS NULL);"
        )),
        vec![vec!["41", "43"]]
    );
}

/// Fails if any logged query writes a metadata table through SQL.
/// The metadata catalog is read-only: DML and DDL against its tables, the
/// inline tables included, are refused before any row is staged.
#[test]
#[ignore = "needs the built DuckDB CLI and packaged Moraine extension"]
fn the_metadata_catalog_is_read_only() {
    let store = TempDir::new("read-only-metadata");
    let data = TempDir::new("read-only-metadata-data");
    run_ducklake_sql(
        store.path(),
        data.path(),
        "CREATE TABLE lake.main.t(i BIGINT); INSERT INTO lake.main.t VALUES (1), (2);",
    );
    for statement in [
        "INSERT INTO __ducklake_metadata_lake.ducklake_tag VALUES (1, 1, NULL, 'k', 'v');",
        "UPDATE __ducklake_metadata_lake.ducklake_table SET end_snapshot = 2;",
        "DELETE FROM __ducklake_metadata_lake.ducklake_data_file;",
        "DELETE FROM __ducklake_metadata_lake.ducklake_inlined_data_1_1 WHERE i = 1;",
        "CREATE TABLE __ducklake_metadata_lake.ducklake_inlined_data_1_2(row_id BIGINT, begin_snapshot BIGINT, \
         end_snapshot BIGINT, i BIGINT);",
        "DROP TABLE __ducklake_metadata_lake.ducklake_inlined_data_1_1;",
    ] {
        let error = run_ducklake_sql_expect_err(store.path(), data.path(), statement);
        assert!(
            error.contains("moraine: the metadata catalog is read-only"),
            "{statement} must be refused as read-only: {error}"
        );
    }
    assert_eq!(
        csv_rows(&run_ducklake_sql(
            store.path(),
            data.path(),
            "SELECT count(*) FROM lake.main.t;"
        )),
        vec![vec!["2"]]
    );
}

fn assert_no_metadata_writes(queries: &[String]) {
    let writes: Vec<&String> = queries
        .iter()
        .filter(|query| {
            let statement = query.trim_start().to_ascii_uppercase();
            (statement.starts_with("INSERT")
                || statement.starts_with("UPDATE")
                || statement.starts_with("DELETE")
                || statement.starts_with("DROP"))
                && query.contains("__ducklake_metadata_lake")
        })
        .collect();
    assert!(
        writes.is_empty(),
        "typed commits still write metadata through SQL: {writes:#?}"
    );
}

/// Views, macros, comments, nullability and default changes, partitioning,
/// and sorting publish through the typed route and read back as DuckLake
/// wrote them.
#[test]
#[ignore = "needs the built DuckDB CLI and packaged Moraine extension"]
fn typed_commits_route_views_macros_and_alterations_without_metadata_sql() {
    let store = TempDir::new("typed-commit-catalog");
    let data = TempDir::new("typed-commit-catalog-data");
    run_ducklake_sql(
        store.path(),
        data.path(),
        "CREATE TABLE lake.main.orders(id BIGINT, qty INTEGER, note VARCHAR);
         INSERT INTO lake.main.orders VALUES (1, 2, 'a'), (2, 3, 'b');",
    );
    let queries = query_log(
        store.path(),
        data.path(),
        "lake",
        &[
            "CREATE VIEW lake.main.big(order_id, amount) AS SELECT id, qty FROM lake.main.orders WHERE qty > 2;",
            "CREATE MACRO lake.main.twice(x) AS x * 2;",
            "CREATE MACRO lake.main.scratch(x) AS x + 1;",
            "DROP MACRO lake.main.scratch;",
            "ALTER TABLE lake.main.orders ALTER COLUMN id SET NOT NULL;",
            "ALTER TABLE lake.main.orders ALTER COLUMN qty SET DEFAULT 5;",
            "COMMENT ON TABLE lake.main.orders IS 'orders placed';",
            "COMMENT ON COLUMN lake.main.orders.note IS 'free text';",
            "COMMENT ON VIEW lake.main.big IS 'the big ones';",
            "ALTER TABLE lake.main.orders SET PARTITIONED BY (qty);",
            "ALTER TABLE lake.main.orders SET SORTED BY (id DESC);",
            "INSERT INTO lake.main.orders(id, note) VALUES (3, 'c');",
            "CREATE VIEW lake.main.gone AS SELECT 1;",
            "DROP VIEW lake.main.gone;",
        ],
    );
    assert_no_metadata_writes(&queries);
    assert_eq!(
        csv_rows(&run_ducklake_sql(
            store.path(),
            data.path(),
            "SELECT order_id, amount FROM lake.main.big ORDER BY order_id;"
        )),
        vec![vec!["2", "3"], vec!["3", "5"]]
    );
    assert_eq!(
        csv_rows(&run_ducklake_sql(
            store.path(),
            data.path(),
            "SELECT lake.main.twice(21), (SELECT count(*) FROM (SHOW ALL TABLES) WHERE name = 'gone');"
        )),
        vec![vec!["42", "0"]]
    );
    assert_eq!(
        csv_rows(&run_ducklake_sql(
            store.path(),
            data.path(),
            "SELECT column_name, \"null\", \"default\"
             FROM (DESCRIBE lake.main.orders) ORDER BY column_name;"
        )),
        vec![
            vec!["id", "NO", "NULL"],
            vec!["note", "YES", "NULL"],
            vec!["qty", "YES", "5"],
        ]
    );
    assert_eq!(
        csv_rows(&run_ducklake_sql(
            store.path(),
            data.path(),
            "SELECT (SELECT value FROM __ducklake_metadata_lake.ducklake_tag
                     WHERE key = 'comment' AND end_snapshot IS NULL AND object_id = 1),
                    (SELECT value FROM __ducklake_metadata_lake.ducklake_tag
                     WHERE key = 'comment' AND end_snapshot IS NULL AND object_id <> 1),
                    (SELECT value FROM __ducklake_metadata_lake.ducklake_column_tag
                     WHERE key = 'comment' AND end_snapshot IS NULL),
                    (SELECT count(*) FROM __ducklake_metadata_lake.ducklake_partition_info
                     WHERE end_snapshot IS NULL),
                    (SELECT expression || ' ' || sort_direction
                     FROM __ducklake_metadata_lake.ducklake_sort_expression
                     JOIN __ducklake_metadata_lake.ducklake_sort_info USING (sort_id)
                     WHERE end_snapshot IS NULL),
                    (SELECT count(*) FROM __ducklake_metadata_lake.ducklake_macro WHERE end_snapshot IS NULL),
                    (SELECT count(*) FROM __ducklake_metadata_lake.ducklake_view WHERE end_snapshot IS NULL);"
        )),
        vec![vec![
            "orders placed",
            "the big ones",
            "free text",
            "1",
            "id DESC",
            "1",
            "1"
        ]]
    );
}

/// Type changes, nested field changes, view renames, and option changes
/// publish through the typed route and read back as DuckLake wrote them.
#[test]
#[ignore = "needs the built DuckDB CLI and packaged Moraine extension"]
fn typed_commits_route_type_field_view_and_option_changes_without_metadata_sql() {
    let store = TempDir::new("typed-commit-late-catalog");
    let data = TempDir::new("typed-commit-late-catalog-data");
    run_ducklake_sql(
        store.path(),
        data.path(),
        "CREATE TABLE lake.main.t(id INTEGER, s STRUCT(a INTEGER, b VARCHAR));
         INSERT INTO lake.main.t VALUES (1, {'a': 10, 'b': 'x'}), (2, {'a': 20, 'b': 'y'});
         CREATE VIEW lake.main.v AS SELECT id FROM lake.main.t;",
    );
    let queries = query_log(
        store.path(),
        data.path(),
        "lake",
        &[
            "ALTER TABLE lake.main.t ALTER COLUMN id SET DATA TYPE BIGINT;",
            "ALTER TABLE lake.main.t ADD COLUMN s.c INTEGER DEFAULT 7;",
            "ALTER TABLE lake.main.t RENAME COLUMN s.b TO bb;",
            "ALTER TABLE lake.main.t DROP COLUMN s.a;",
            "ALTER VIEW lake.main.v RENAME TO v2;",
            "CALL lake.set_option('data_inlining_row_limit', 5);",
            "INSERT INTO lake.main.t VALUES (3, {'bb': 'z', 'c': 8});",
        ],
    );
    assert_no_metadata_writes(&queries);
    assert_eq!(
        csv_rows(&run_ducklake_sql(
            store.path(),
            data.path(),
            "SELECT id, s.bb, s.c FROM lake.main.t ORDER BY id;"
        )),
        vec![
            vec!["1", "x", "7"],
            vec!["2", "y", "7"],
            vec!["3", "z", "8"],
        ]
    );
    assert_eq!(
        csv_rows(&run_ducklake_sql(
            store.path(),
            data.path(),
            "SELECT (SELECT count(*) FROM lake.main.v2),
                    (SELECT column_type FROM __ducklake_metadata_lake.ducklake_column
                     WHERE column_name = 'id' AND end_snapshot IS NULL),
                    (SELECT value FROM __ducklake_metadata_lake.ducklake_metadata
                     WHERE key = 'data_inlining_row_limit'),
                    (SELECT count(*) FROM __ducklake_metadata_lake.ducklake_column
                     WHERE column_name = 'a' AND end_snapshot IS NULL);"
        )),
        vec![vec!["3", "int64", "5", "0"]]
    );
}

/// An update of inlined rows keeps their ids on the typed route.
#[test]
#[ignore = "needs the built DuckDB CLI and packaged Moraine extension"]
fn typed_commits_route_updates_of_inlined_rows_without_metadata_sql() {
    let store = TempDir::new("typed-commit-inline-update");
    let data = TempDir::new("typed-commit-inline-update-data");
    run_ducklake_sql(
        store.path(),
        data.path(),
        "CALL lake.set_option('data_inlining_row_limit', 100);
         CREATE TABLE lake.main.t(id BIGINT, v VARCHAR);
         INSERT INTO lake.main.t VALUES (1, 'a'), (2, 'b'), (3, 'c'), (4, 'd');",
    );
    let queries = query_log(
        store.path(),
        data.path(),
        "lake",
        &["UPDATE lake.main.t SET v = upper(v) WHERE id IN (1, 3);"],
    );
    assert_no_metadata_writes(&queries);
    assert_eq!(
        csv_rows(&run_ducklake_sql(
            store.path(),
            data.path(),
            "SELECT rowid, id, v FROM lake.main.t ORDER BY id;"
        )),
        vec![
            vec!["0", "1", "A"],
            vec!["1", "2", "b"],
            vec!["2", "3", "C"],
            vec!["3", "4", "d"],
        ]
    );
}

/// Comments given with a definition, or in the transaction that creates
/// it, tag the created entry through its placeholder.
#[test]
#[ignore = "needs the built DuckDB CLI and packaged Moraine extension"]
fn typed_commits_route_comments_on_created_entries_without_metadata_sql() {
    let store = TempDir::new("typed-commit-created-comments");
    let data = TempDir::new("typed-commit-created-comments-data");
    // The first attach records the data path; the logged session comes after.
    run_ducklake_sql(store.path(), data.path(), "SELECT 1;");
    let queries = query_log(
        store.path(),
        data.path(),
        "lake",
        &["BEGIN; CREATE TABLE lake.main.t(a INTEGER, b INTEGER); \
             COMMENT ON TABLE lake.main.t IS 'fresh'; COMMENT ON COLUMN lake.main.t.b IS 'second'; \
             CREATE VIEW lake.main.v AS SELECT a FROM lake.main.t; COMMENT ON VIEW lake.main.v IS 'seen'; COMMIT;"],
    );
    assert_no_metadata_writes(&queries);
    assert_eq!(
        csv_rows(&run_ducklake_sql(
            store.path(),
            data.path(),
            "SELECT (SELECT value FROM __ducklake_metadata_lake.ducklake_tag t
                     JOIN __ducklake_metadata_lake.ducklake_table tb ON tb.table_id = t.object_id
                     WHERE t.key = 'comment'),
                    (SELECT value FROM __ducklake_metadata_lake.ducklake_column_tag WHERE key = 'comment'),
                    (SELECT column_name FROM __ducklake_metadata_lake.ducklake_column c
                     JOIN __ducklake_metadata_lake.ducklake_column_tag ct ON ct.column_id = c.column_id),
                    (SELECT value FROM __ducklake_metadata_lake.ducklake_tag t
                     JOIN __ducklake_metadata_lake.ducklake_view v ON v.view_id = t.object_id
                     WHERE t.key = 'comment');"
        )),
        vec![vec!["fresh", "second", "b", "seen"]]
    );
}

/// A flush that drains two inline-table versions of one table registers
/// the files once and empties both.
#[test]
#[ignore = "needs the built DuckDB CLI and packaged Moraine extension"]
fn typed_commits_route_flushes_of_several_inline_versions_without_metadata_sql() {
    let store = TempDir::new("typed-commit-multi-flush");
    let data = TempDir::new("typed-commit-multi-flush-data");
    run_ducklake_sql(
        store.path(),
        data.path(),
        "CALL lake.set_option('data_inlining_row_limit', 100);
         CREATE TABLE lake.main.t(id BIGINT);
         INSERT INTO lake.main.t VALUES (1), (2);
         ALTER TABLE lake.main.t ADD COLUMN extra INTEGER;
         INSERT INTO lake.main.t VALUES (3, 30);",
    );
    let queries = query_log(
        store.path(),
        data.path(),
        "lake",
        &["CALL ducklake_flush_inlined_data('lake');"],
    );
    assert_no_metadata_writes(&queries);
    assert_eq!(
        csv_rows(&run_ducklake_sql(
            store.path(),
            data.path(),
            "SELECT (SELECT count(*) FROM __ducklake_metadata_lake.ducklake_data_file WHERE end_snapshot IS NULL),
                    (SELECT count(*) FROM __ducklake_metadata_lake.ducklake_inlined_data_1_1),
                    (SELECT count(*) FROM __ducklake_metadata_lake.ducklake_inlined_data_1_2),
                    (SELECT count(*) FROM lake.main.t),
                    (SELECT sum(id) FROM lake.main.t);"
        )),
        vec![vec!["2", "0", "0", "3", "6"]]
    );
}

/// Files added by name take a name mapping that the typed route publishes
/// with them; a later file with the same shape reuses the committed mapping.
#[test]
#[ignore = "needs the built DuckDB CLI and packaged Moraine extension"]
fn typed_commits_route_name_mappings_without_metadata_sql() {
    let store = TempDir::new("typed-commit-name-map");
    let data = TempDir::new("typed-commit-name-map-data");
    let foreign = data.path().join("region=east");
    std::fs::create_dir_all(&foreign).unwrap();
    let file = foreign.join("foreign.parquet");
    run_ducklake_sql(
        store.path(),
        data.path(),
        &format!(
            "CREATE TABLE lake.main.t(a BIGINT, b BIGINT, region VARCHAR);
             COPY (SELECT 20::BIGINT b, 10::BIGINT a) TO '{}' (FORMAT parquet);",
            file.display()
        ),
    );
    let queries = query_log(
        store.path(),
        data.path(),
        "lake",
        &[&format!(
            "CALL ducklake_add_data_files('lake', 't', '{}', hive_partitioning := true);",
            file.display()
        )],
    );
    assert_no_metadata_writes(&queries);
    assert_eq!(
        csv_rows(&run_ducklake_sql(
            store.path(),
            data.path(),
            "SELECT a, b, region FROM lake.main.t;"
        )),
        vec![vec!["10", "20", "east"]]
    );
    assert_eq!(
        csv_rows(&run_ducklake_sql(
            store.path(),
            data.path(),
            "SELECT (SELECT count(*) FROM __ducklake_metadata_lake.ducklake_column_mapping),
                    (SELECT count(*) FROM __ducklake_metadata_lake.ducklake_name_mapping),
                    (SELECT count(*) FROM __ducklake_metadata_lake.ducklake_data_file WHERE mapping_id IS NOT NULL);"
        )),
        vec![vec!["1", "3", "1"]]
    );

    let second = data.path().join("region=west").join("second.parquet");
    std::fs::create_dir_all(second.parent().unwrap()).unwrap();
    run_ducklake_sql(
        store.path(),
        data.path(),
        &format!(
            "COPY (SELECT 40::BIGINT b, 30::BIGINT a) TO '{}' (FORMAT parquet);
             CALL ducklake_add_data_files('lake', 't', '{}', hive_partitioning := true);",
            second.display(),
            second.display()
        ),
    );
    assert_eq!(
        csv_rows(&run_ducklake_sql(
            store.path(),
            data.path(),
            "SELECT (SELECT count(*) FROM __ducklake_metadata_lake.ducklake_column_mapping),
                    (SELECT count(*) FROM __ducklake_metadata_lake.ducklake_data_file WHERE mapping_id IS NOT NULL),
                    (SELECT string_agg(a || ':' || region, '|' ORDER BY a) FROM lake.main.t);"
        )),
        vec![vec!["1", "2", "10:east|30:west"]]
    );
}

/// A table's column bounds follow stock DuckLake through a whole-file
/// delete and the files added after it: the remaining rows' exact bounds
/// after the drop, bounds adopted into a column that held only NULLs, and
/// reads and deletes that match row for row.
#[test]
#[ignore = "needs the built DuckDB CLI and packaged Moraine extension"]
fn bounds_follow_stock_ducklake_through_whole_file_deletes() {
    let store = TempDir::new("bounds-after-drop");
    let data = TempDir::new("bounds-after-drop-data");
    let reference_meta = TempDir::new("bounds-after-drop-ref-meta");
    let reference_data = TempDir::new("bounds-after-drop-ref-data");
    let foreign = TempDir::new("bounds-after-drop-files");
    let apply = |sql: &str| {
        run_ducklake_sql(store.path(), data.path(), sql);
        run_reference_ducklake_sql(reference_meta.path(), reference_data.path(), sql);
    };
    let probe = |sql: &str| {
        assert_eq!(
            csv_rows(&run_ducklake_sql(store.path(), data.path(), sql)),
            csv_rows(&run_reference_ducklake_sql(
                reference_meta.path(),
                reference_data.path(),
                sql
            )),
            "{sql}"
        );
    };

    apply(
        "CREATE TABLE lake.main.t(value BIGINT, c0 BIGINT); INSERT INTO lake.main.t (value) VALUES (99), (99);",
    );
    for generation in 0..2 {
        let dir = foreign.path().join(format!("g{generation}"));
        std::fs::create_dir_all(&dir).unwrap();
        apply(&format!(
            "COPY (SELECT 1000::BIGINT AS value, 7::BIGINT AS c0) TO '{}' (FORMAT parquet);
             CALL ducklake_add_data_files('lake', 't', '{}');",
            dir.join("f.parquet").display(),
            dir.join("*.parquet").display()
        ));
        probe("SELECT value, count(*) FROM lake.main.t GROUP BY value ORDER BY value;");
        probe(BOUNDS);
        apply("DELETE FROM lake.main.t WHERE value = 1000;");
        probe("SELECT value, count(*) FROM lake.main.t GROUP BY value ORDER BY value;");
        probe(BOUNDS);
    }
}

const BOUNDS: &str = "SELECT column_id, contains_null, min_value, max_value \
                      FROM __ducklake_metadata_lake.ducklake_table_column_stats ORDER BY column_id;";

/// A delete that matched no rows rides along with the transaction's other
/// changes instead of sending the commit back to the SQL loop.
#[test]
#[ignore = "needs the built DuckDB CLI and packaged Moraine extension"]
fn typed_commits_route_deletes_that_matched_nothing_without_metadata_sql() {
    let store = TempDir::new("typed-commit-empty-delete");
    let data = TempDir::new("typed-commit-empty-delete-data");
    run_ducklake_sql(
        store.path(),
        data.path(),
        "CALL lake.set_option('data_inlining_row_limit', 0);
         CREATE TABLE lake.main.t(id BIGINT);
         INSERT INTO lake.main.t SELECT range FROM range(10);",
    );
    let queries = query_log(
        store.path(),
        data.path(),
        "lake",
        &[
            "BEGIN; DELETE FROM lake.main.t WHERE id = 999; INSERT INTO lake.main.t VALUES (10); COMMIT;",
        ],
    );
    assert_no_metadata_writes(&queries);
    assert_eq!(
        csv_rows(&run_ducklake_sql(
            store.path(),
            data.path(),
            "SELECT count(*), max(id) FROM lake.main.t;"
        )),
        vec![vec!["11", "10"]]
    );
}

/// A second delete file on one data file replaces the first through the
/// typed route, scheduling the old file for removal.
#[test]
#[ignore = "needs the built DuckDB CLI and packaged Moraine extension"]
fn typed_commits_replace_delete_files_without_metadata_sql() {
    let store = TempDir::new("typed-commit-replace-delete");
    let data = TempDir::new("typed-commit-replace-delete-data");
    run_ducklake_sql(
        store.path(),
        data.path(),
        "CALL lake.set_option('data_inlining_row_limit', 0);
         CREATE TABLE lake.main.items(id BIGINT);
         INSERT INTO lake.main.items SELECT range FROM range(100);",
    );
    let queries = query_log(
        store.path(),
        data.path(),
        "lake",
        &[
            "DELETE FROM lake.main.items WHERE id < 10;",
            "DELETE FROM lake.main.items WHERE id >= 90;",
        ],
    );
    let writes: Vec<&String> = queries
        .iter()
        .filter(|query| {
            let statement = query.trim_start().to_ascii_uppercase();
            (statement.starts_with("INSERT")
                || statement.starts_with("UPDATE")
                || statement.starts_with("DELETE"))
                && query.contains("__ducklake_metadata_lake")
        })
        .collect();
    assert!(
        writes.is_empty(),
        "typed commits still write metadata through SQL: {writes:#?}"
    );
    assert_eq!(
        csv_rows(&run_ducklake_sql(
            store.path(),
            data.path(),
            "SELECT count(*), min(id), max(id) FROM lake.main.items;"
        )),
        vec![vec!["80", "10", "89"]]
    );
    assert_eq!(
        csv_rows(&run_ducklake_sql(
            store.path(),
            data.path(),
            "SELECT (SELECT count(*) FROM __ducklake_metadata_lake.ducklake_delete_file),
                    (SELECT count(*) FROM __ducklake_metadata_lake.ducklake_files_scheduled_for_deletion);"
        )),
        vec![vec!["1", "1"]]
    );
}

/// With typed commits enabled, flushing inlined data registers the flushed
/// file and drains the inline rows without metadata SQL writes.
#[test]
#[ignore = "needs the built DuckDB CLI and packaged Moraine extension"]
fn typed_commits_route_inline_flushes_without_metadata_sql() {
    let store = TempDir::new("typed-commit-flush");
    let data = TempDir::new("typed-commit-flush-data");
    run_ducklake_sql(
        store.path(),
        data.path(),
        "CALL lake.set_option('data_inlining_row_limit', 10);
         CREATE TABLE lake.main.items(id BIGINT, name VARCHAR);
         INSERT INTO lake.main.items VALUES (1, 'a'), (2, 'b');
         INSERT INTO lake.main.items VALUES (3, 'c');",
    );
    let queries = query_log(
        store.path(),
        data.path(),
        "lake",
        &["CALL ducklake_flush_inlined_data('lake');"],
    );
    let writes: Vec<&String> = queries
        .iter()
        .filter(|query| {
            let statement = query.trim_start().to_ascii_uppercase();
            (statement.starts_with("INSERT")
                || statement.starts_with("UPDATE")
                || statement.starts_with("DELETE")
                || statement.starts_with("DROP"))
                && query.contains("__ducklake_metadata_lake")
        })
        .collect();
    assert!(
        writes.is_empty(),
        "typed commits still write metadata through SQL: {writes:#?}"
    );
    assert_eq!(
        csv_rows(&run_ducklake_sql(
            store.path(),
            data.path(),
            "SELECT count(*), min(id), max(id), count(DISTINCT rowid) FROM lake.main.items;"
        )),
        vec![vec!["3", "1", "3", "3"]]
    );
    assert_eq!(
        csv_rows(&run_ducklake_sql(
            store.path(),
            data.path(),
            "SELECT (SELECT count(*) FROM __ducklake_metadata_lake.ducklake_data_file),
                    (SELECT count(*) FROM __ducklake_metadata_lake.ducklake_inlined_data_tables);"
        )),
        vec![vec!["1", "1"]],
        "the current inline table stays registered for later inserts, as on the SQL route"
    );
    // Time travel still reads the rows while they were inline.
    assert_eq!(
        csv_rows(&run_ducklake_sql(
            store.path(),
            data.path(),
            "SELECT count(*) FROM lake.main.items AT (VERSION => 2);"
        )),
        vec![vec!["2"]]
    );
}

/// With typed commits enabled, merging adjacent files replaces the sources
/// with the merged output without metadata SQL writes, and time travel still
/// reads the rows at their original snapshots.
#[test]
#[ignore = "needs the built DuckDB CLI and packaged Moraine extension"]
fn typed_commits_route_merges_without_metadata_sql() {
    let store = TempDir::new("typed-commit-merge");
    let data = TempDir::new("typed-commit-merge-data");
    run_ducklake_sql(
        store.path(),
        data.path(),
        "CALL lake.set_option('data_inlining_row_limit', 0);
         CREATE TABLE lake.main.items(id BIGINT);
         INSERT INTO lake.main.items SELECT range FROM range(50);
         INSERT INTO lake.main.items SELECT range FROM range(50, 100);",
    );
    let queries = query_log(
        store.path(),
        data.path(),
        "lake",
        &["CALL ducklake_merge_adjacent_files('lake');"],
    );
    let writes: Vec<&String> = queries
        .iter()
        .filter(|query| {
            let statement = query.trim_start().to_ascii_uppercase();
            (statement.starts_with("INSERT")
                || statement.starts_with("UPDATE")
                || statement.starts_with("DELETE")
                || statement.starts_with("DROP"))
                && query.contains("__ducklake_metadata_lake")
        })
        .collect();
    assert!(
        writes.is_empty(),
        "typed commits still write metadata through SQL: {writes:#?}"
    );
    assert_eq!(
        csv_rows(&run_ducklake_sql(
            store.path(),
            data.path(),
            "SELECT count(*), min(id), max(id), count(DISTINCT rowid) FROM lake.main.items;"
        )),
        vec![vec!["100", "0", "99", "100"]]
    );
    assert_eq!(
        csv_rows(&run_ducklake_sql(
            store.path(),
            data.path(),
            "SELECT (SELECT count(*) FROM __ducklake_metadata_lake.ducklake_data_file),
                    (SELECT count(*) FROM __ducklake_metadata_lake.ducklake_files_scheduled_for_deletion),
                    (SELECT record_count FROM __ducklake_metadata_lake.ducklake_table_stats);"
        )),
        vec![vec!["1", "2", "100"]]
    );
    assert_eq!(
        csv_rows(&run_ducklake_sql(
            store.path(),
            data.path(),
            "SELECT count(*) FROM lake.main.items AT (VERSION => 2);"
        )),
        vec![vec!["50"]]
    );
}

/// A delete rewrite on the typed route ends the source and its delete file
/// with history, registers the output at the commit, and keeps time travel.
#[test]
#[ignore = "needs the built DuckDB CLI and packaged Moraine extension"]
fn typed_commits_route_delete_rewrites_without_metadata_sql() {
    let store = TempDir::new("typed-commit-rewrite");
    let data = TempDir::new("typed-commit-rewrite-data");
    run_ducklake_sql(
        store.path(),
        data.path(),
        "CALL lake.set_option('data_inlining_row_limit', 0);
         CREATE TABLE lake.main.items(id BIGINT);
         INSERT INTO lake.main.items SELECT range FROM range(100);
         DELETE FROM lake.main.items WHERE id < 10;",
    );
    let queries = query_log(
        store.path(),
        data.path(),
        "lake",
        &["CALL ducklake_rewrite_data_files('lake', delete_threshold => 0.0);"],
    );
    let writes: Vec<&String> = queries
        .iter()
        .filter(|query| {
            let statement = query.trim_start().to_ascii_uppercase();
            (statement.starts_with("INSERT")
                || statement.starts_with("UPDATE")
                || statement.starts_with("DELETE")
                || statement.starts_with("DROP"))
                && query.contains("__ducklake_metadata_lake")
        })
        .collect();
    assert!(
        writes.is_empty(),
        "typed commits still write metadata through SQL: {writes:#?}"
    );
    assert_eq!(
        csv_rows(&run_ducklake_sql(
            store.path(),
            data.path(),
            "SELECT count(*), min(id), max(id), count(DISTINCT rowid), min(rowid), max(rowid)
             FROM lake.main.items;"
        )),
        vec![vec!["90", "10", "99", "90", "10", "99"]]
    );
    assert_eq!(
        csv_rows(&run_ducklake_sql(
            store.path(),
            data.path(),
            "SELECT (SELECT count(*) FROM __ducklake_metadata_lake.ducklake_data_file WHERE end_snapshot IS NULL),
                    (SELECT count(*) FROM __ducklake_metadata_lake.ducklake_data_file WHERE end_snapshot IS NOT NULL),
                    (SELECT count(*) FROM __ducklake_metadata_lake.ducklake_delete_file WHERE end_snapshot IS NOT NULL),
                    (SELECT count(*) FROM __ducklake_metadata_lake.ducklake_delete_file WHERE end_snapshot IS NULL),
                    (SELECT record_count FROM __ducklake_metadata_lake.ducklake_table_stats);"
        )),
        // The gross count stays so DuckLake treats the bounds as inexact.
        vec![vec!["1", "1", "1", "0", "100"]]
    );
    assert_eq!(
        csv_rows(&run_ducklake_sql(
            store.path(),
            data.path(),
            "SELECT (SELECT count(*) FROM lake.main.items AT (VERSION => 2)),
                    (SELECT count(*) FROM lake.main.items AT (VERSION => 3));"
        )),
        vec![vec!["100", "90"]]
    );
}

/// A flush of inline file deletions registers a delete file dated to the
/// deletions it carries, clears those it moved, and leaves history reading
/// as it did; a second flush replaces that file with the later deletions.
#[test]
#[ignore = "needs the built DuckDB CLI and packaged Moraine extension"]
fn typed_commits_route_flushes_of_inline_file_deletions_without_metadata_sql() {
    let store = TempDir::new("typed-commit-file-delete-flush");
    let data = TempDir::new("typed-commit-file-delete-flush-data");
    run_ducklake_sql(
        store.path(),
        data.path(),
        "CREATE TABLE lake.main.t(i BIGINT);
         INSERT INTO lake.main.t SELECT range FROM range(100);
         DELETE FROM lake.main.t WHERE i IN (5, 7);
         DELETE FROM lake.main.t WHERE i = 9;",
    );
    let queries = query_log(
        store.path(),
        data.path(),
        "lake",
        &["CALL ducklake_flush_inlined_data('lake');"],
    );
    assert_no_metadata_writes(&queries);
    // Snapshots: 1 create, 2 insert, 3 first delete, 4 second delete, 5 flush.
    assert_eq!(
        csv_rows(&run_ducklake_sql(
            store.path(),
            data.path(),
            "SELECT (SELECT count(*) FROM __ducklake_metadata_lake.ducklake_inlined_delete_1),
                    (SELECT begin_snapshot || ':' || partial_max FROM __ducklake_metadata_lake.ducklake_delete_file
                     WHERE end_snapshot IS NULL),
                    (SELECT count(*) FROM lake.main.t),
                    (SELECT count(*) FROM lake.main.t AT (VERSION => 3)),
                    (SELECT count(*) FROM lake.main.t AT (VERSION => 2));"
        )),
        vec![vec!["0", "3:4", "97", "98", "100"]]
    );

    let queries = query_log(
        store.path(),
        data.path(),
        "lake",
        &[
            "DELETE FROM lake.main.t WHERE i = 11;",
            "CALL ducklake_flush_inlined_data('lake');",
        ],
    );
    assert_no_metadata_writes(&queries);
    assert_eq!(
        csv_rows(&run_ducklake_sql(
            store.path(),
            data.path(),
            "SELECT (SELECT count(*) FROM __ducklake_metadata_lake.ducklake_delete_file),
                    (SELECT begin_snapshot || ':' || partial_max FROM __ducklake_metadata_lake.ducklake_delete_file),
                    (SELECT count(*) FROM __ducklake_metadata_lake.ducklake_files_scheduled_for_deletion),
                    (SELECT count(*) FROM lake.main.t),
                    (SELECT count(*) FROM lake.main.t AT (VERSION => 5)),
                    (SELECT count(*) FROM lake.main.t AT (VERSION => 3));"
        )),
        vec![vec!["1", "3:6", "1", "96", "97", "98"]]
    );
}

/// View column comments, given in the creating transaction or later, tag
/// the view's columns through the typed route.
#[test]
#[ignore = "needs the built DuckDB CLI and packaged Moraine extension"]
fn typed_commits_route_view_column_comments_without_metadata_sql() {
    let store = TempDir::new("typed-commit-view-column-comments");
    let data = TempDir::new("typed-commit-view-column-comments-data");
    run_ducklake_sql(
        store.path(),
        data.path(),
        "CREATE TABLE lake.main.t(a INTEGER, b INTEGER);",
    );
    // View column tags are a 1.1 table.
    run_standalone_sql(
        store.path(),
        "SELECT to_version FROM moraine_raise_catalog_version('m', confirm => true);",
    );
    let queries = query_log(
        store.path(),
        data.path(),
        "lake",
        &[
            "BEGIN; CREATE VIEW lake.main.v AS SELECT a, b FROM lake.main.t; \
             COMMENT ON COLUMN lake.main.v.a IS 'first'; COMMIT;",
            "COMMENT ON COLUMN lake.main.v.b IS 'second';",
            "COMMENT ON COLUMN lake.main.v.a IS 'changed';",
        ],
    );
    assert_no_metadata_writes(&queries);
    assert_eq!(
        csv_rows(&run_ducklake_sql(
            store.path(),
            data.path(),
            "SELECT column_name, value, end_snapshot IS NULL
             FROM __ducklake_metadata_lake.ducklake_view_column_tag
             ORDER BY begin_snapshot, column_name;"
        )),
        vec![
            vec!["a", "first", "false"],
            vec!["b", "second", "true"],
            vec!["a", "changed", "true"],
        ]
    );
    assert_eq!(
        csv_rows(&run_ducklake_sql(
            store.path(),
            data.path(),
            "SELECT column_name, comment FROM duckdb_columns() WHERE table_name = 'v' ORDER BY column_name;"
        )),
        vec![vec!["a", "changed"], vec!["b", "second"]]
    );
}

/// Dropping a schema, table, view, or macro the transaction created
/// publishes nothing for it, and the rest of the transaction routes.
#[test]
#[ignore = "needs the built DuckDB CLI and packaged Moraine extension"]
fn typed_commits_route_drops_of_created_entries_without_metadata_sql() {
    let store = TempDir::new("typed-commit-drop-created");
    let data = TempDir::new("typed-commit-drop-created-data");
    run_ducklake_sql(store.path(), data.path(), "SELECT 1;");
    let queries = query_log(
        store.path(),
        data.path(),
        "lake",
        &[
            "BEGIN; CREATE TABLE lake.main.gone(a INTEGER) WITH (parquet_compression = 'gzip'); \
             INSERT INTO lake.main.gone VALUES (1), (2); \
             COMMENT ON TABLE lake.main.gone IS 'brief'; \
             CREATE VIEW lake.main.gv AS SELECT 1 AS one; \
             CREATE TABLE lake.main.kept(b INTEGER); INSERT INTO lake.main.kept VALUES (3); \
             CREATE SCHEMA lake.scratch; CREATE MACRO lake.main.twice(x) AS x * 2; \
             DROP TABLE lake.main.gone; DROP VIEW lake.main.gv; \
             DROP MACRO lake.main.twice; DROP SCHEMA lake.scratch; COMMIT;",
        ],
    );
    assert_no_metadata_writes(&queries);
    assert_eq!(
        csv_rows(&run_ducklake_sql(
            store.path(),
            data.path(),
            "SELECT (SELECT string_agg(table_name, ',') FROM __ducklake_metadata_lake.ducklake_table),
                    (SELECT count(*) FROM __ducklake_metadata_lake.ducklake_view),
                    (SELECT count(*) FROM __ducklake_metadata_lake.ducklake_tag WHERE key = 'comment'),
                    (SELECT count(*) FROM __ducklake_metadata_lake.ducklake_data_file),
                    (SELECT count(*) FROM __ducklake_metadata_lake.ducklake_schema),
                    (SELECT count(*) FROM __ducklake_metadata_lake.ducklake_macro),
                    (SELECT count(*) FROM __ducklake_metadata_lake.ducklake_metadata WHERE key = 'parquet_compression'),
                    (SELECT sum(b) FROM lake.main.kept);"
        )),
        vec![vec!["kept", "0", "0", "0", "1", "0", "0", "3"]]
    );
}

/// Writes to an indexed table route typed: the commit derives the index
/// entries from the files and rows it publishes, and lookups follow.
#[test]
#[ignore = "needs the built DuckDB CLI and packaged Moraine extension"]
fn typed_commits_route_indexed_tables_without_metadata_sql() {
    let store = TempDir::new("typed-commit-indexed");
    let data = TempDir::new("typed-commit-indexed-data");
    run_ducklake_sql(
        store.path(),
        data.path(),
        "CREATE TABLE lake.main.t(a BIGINT);
         CREATE INDEX by_a ON lake.main.t(a);",
    );
    let queries = query_log(
        store.path(),
        data.path(),
        "lake",
        &[
            "INSERT INTO lake.main.t VALUES (1), (2), (3);",
            "INSERT INTO lake.main.t SELECT range FROM range(100, 200);",
            "DELETE FROM lake.main.t WHERE a = 150;",
            "CALL ducklake_flush_inlined_data('lake');",
            "DELETE FROM lake.main.t WHERE a = 2;",
        ],
    );
    assert_no_metadata_writes(&queries);
    let hits = |value: u64| {
        format!(
            "(SELECT count(*) FROM lake.main.t data \
             JOIN moraine_index_lookup('lake', 'main', 't', 'by_a', {value}) hits \
             ON data.rowid = hits.row_id)"
        )
    };
    assert_eq!(
        csv_rows(&run_ducklake_sql(
            store.path(),
            data.path(),
            &format!(
                "SELECT {}, {}, {}, {}, (SELECT count(*) FROM lake.main.t);",
                hits(1),
                hits(2),
                hits(150),
                hits(199)
            )
        )),
        vec![vec!["1", "0", "0", "1", "101"]]
    );
}

/// Snapshot expiry and file cleanup route typed: moraine plans the cascade
/// DuckLake's cleanup would issue as SQL, and lands the same rows as stock
/// DuckLake does.
#[test]
#[ignore = "needs the built DuckDB CLI and packaged Moraine extension"]
fn typed_commits_route_snapshot_expiry_and_cleanup_without_metadata_sql() {
    let typed = TempDir::new("typed-commit-expiry");
    let typed_data = TempDir::new("typed-commit-expiry-data");
    let sql = TempDir::new("typed-commit-expiry-sql");
    let sql_data = TempDir::new("typed-commit-expiry-sql-data");
    let workload = "CREATE TABLE lake.main.t(a BIGINT, b VARCHAR);
         INSERT INTO lake.main.t SELECT i, 'x' FROM range(100) r(i);
         INSERT INTO lake.main.t VALUES (1000, 'inline');
         CREATE TABLE lake.main.gone(c BIGINT);
         INSERT INTO lake.main.gone SELECT i FROM range(50) r(i);
         ALTER TABLE lake.main.t RENAME TO renamed;
         DELETE FROM lake.main.renamed WHERE a < 10;
         COMMENT ON TABLE lake.main.gone IS 'brief';
         DROP TABLE lake.main.gone;";
    run_ducklake_sql(typed.path(), typed_data.path(), workload);
    run_reference_ducklake_sql(sql.path(), sql_data.path(), workload);

    let queries = query_log(
        typed.path(),
        typed_data.path(),
        "lake",
        &[
            "CALL ducklake_expire_snapshots('lake', older_than => now());",
            "CALL ducklake_cleanup_old_files('lake', cleanup_all => true);",
        ],
    );
    assert_no_metadata_writes(&queries);
    run_reference_ducklake_sql(
        sql.path(),
        sql_data.path(),
        "CALL ducklake_expire_snapshots('lake', older_than => now());
         CALL ducklake_cleanup_old_files('lake', cleanup_all => true);",
    );

    let state = "SELECT 'snapshots', string_agg(snapshot_id, ',' ORDER BY snapshot_id)
             FROM __ducklake_metadata_lake.ducklake_snapshot
         UNION ALL SELECT 'tables', string_agg(table_id || ':' || coalesce(end_snapshot, -1), ',' ORDER BY table_id, begin_snapshot)
             FROM __ducklake_metadata_lake.ducklake_table
         UNION ALL SELECT 'columns', count(*)::VARCHAR FROM __ducklake_metadata_lake.ducklake_column
         UNION ALL SELECT 'files', string_agg(data_file_id, ',' ORDER BY data_file_id)
             FROM __ducklake_metadata_lake.ducklake_data_file
         UNION ALL SELECT 'delete_files', count(*)::VARCHAR FROM __ducklake_metadata_lake.ducklake_delete_file
         UNION ALL SELECT 'stats', count(*)::VARCHAR FROM __ducklake_metadata_lake.ducklake_table_stats
         UNION ALL SELECT 'tags', count(*)::VARCHAR FROM __ducklake_metadata_lake.ducklake_tag
         UNION ALL SELECT 'scheduled', count(*)::VARCHAR FROM __ducklake_metadata_lake.ducklake_files_scheduled_for_deletion
         UNION ALL SELECT 'rows', (SELECT count(*) FROM lake.main.renamed)::VARCHAR;";
    let typed_state = csv_rows(&run_ducklake_sql(typed.path(), typed_data.path(), state));
    let sql_state = csv_rows(&run_reference_ducklake_sql(
        sql.path(),
        sql_data.path(),
        state,
    ));
    assert_eq!(
        typed_state, sql_state,
        "the planned cascade diverges from stock DuckLake's"
    );
    assert_eq!(
        typed_state[0],
        vec!["snapshots", "9"],
        "only the head survives: {typed_state:?}"
    );
    assert_eq!(typed_state[8], vec!["rows", "91"]);
    assert_eq!(
        parquet_files_under(typed_data.path()).len(),
        parquet_files_under(sql_data.path()).len()
    );
}

/// A flush whose inline table holds a tombstoned row writes the flushed
/// file with a delete file attached; the request names the flushed file by
/// placeholder so the delete file can target it.
#[test]
#[ignore = "needs the built DuckDB CLI and packaged Moraine extension"]
fn typed_commits_route_flushes_with_tombstoned_rows_without_metadata_sql() {
    let store = TempDir::new("typed-commit-tombstone-flush");
    let data = TempDir::new("typed-commit-tombstone-flush-data");
    run_ducklake_sql(
        store.path(),
        data.path(),
        "CREATE TABLE lake.main.t(a BIGINT);
         INSERT INTO lake.main.t VALUES (1), (2), (3);
         DELETE FROM lake.main.t WHERE a = 2;",
    );
    let queries = query_log(
        store.path(),
        data.path(),
        "lake",
        &["CALL ducklake_flush_inlined_data('lake');"],
    );
    assert_no_metadata_writes(&queries);
    assert_eq!(
        csv_rows(&run_ducklake_sql(
            store.path(),
            data.path(),
            "SELECT (SELECT count(*) FROM __ducklake_metadata_lake.ducklake_data_file WHERE end_snapshot IS NULL),
                    (SELECT count(*) FROM __ducklake_metadata_lake.ducklake_delete_file WHERE end_snapshot IS NULL),
                    (SELECT d.data_file_id = f.data_file_id FROM __ducklake_metadata_lake.ducklake_delete_file d,
                         __ducklake_metadata_lake.ducklake_data_file f),
                    (SELECT string_agg(a, '|' ORDER BY a) FROM lake.main.t),
                    (SELECT count(*) FROM lake.main.t AT (VERSION => 2));"
        )),
        vec![vec!["1", "1", "true", "1|3", "3"]]
    );
}

/// A delete of rows a transaction wrote to a file earlier in the same
/// transaction attaches a delete file to that file; both land in one
/// request.
#[test]
#[ignore = "needs the built DuckDB CLI and packaged Moraine extension"]
fn typed_commits_route_deletes_of_same_transaction_files_without_metadata_sql() {
    let store = TempDir::new("typed-commit-local-delete");
    let data = TempDir::new("typed-commit-local-delete-data");
    run_ducklake_sql(
        store.path(),
        data.path(),
        "CREATE TABLE lake.main.t(a BIGINT);",
    );
    let queries = query_log(
        store.path(),
        data.path(),
        "lake",
        &[
            "BEGIN; INSERT INTO lake.main.t SELECT range FROM range(100); \
             DELETE FROM lake.main.t WHERE a < 10; COMMIT;",
        ],
    );
    assert_no_metadata_writes(&queries);
    assert_eq!(
        csv_rows(&run_ducklake_sql(
            store.path(),
            data.path(),
            "SELECT (SELECT count(*) FROM __ducklake_metadata_lake.ducklake_data_file),
                    (SELECT count(*) FROM __ducklake_metadata_lake.ducklake_delete_file),
                    (SELECT delete_count FROM __ducklake_metadata_lake.ducklake_delete_file),
                    (SELECT count(*) FROM lake.main.t),
                    (SELECT min(a) FROM lake.main.t);"
        )),
        vec![vec!["1", "1", "10", "90", "10"]]
    );
}

/// Table options set or reset with `ALTER TABLE` reach the request through
/// the option hooks, as `set_option` calls do.
#[test]
#[ignore = "needs the built DuckDB CLI and packaged Moraine extension"]
fn typed_commits_route_table_option_alters_without_metadata_sql() {
    let store = TempDir::new("typed-commit-table-options");
    let data = TempDir::new("typed-commit-table-options-data");
    run_ducklake_sql(
        store.path(),
        data.path(),
        "CREATE TABLE lake.main.t(a BIGINT); CREATE TABLE lake.main.u(b BIGINT);",
    );
    let queries = query_log(
        store.path(),
        data.path(),
        "lake",
        &[
            "ALTER TABLE lake.main.t SET (parquet_compression = 'gzip', data_inlining_row_limit = 50);",
            "ALTER TABLE lake.main.u SET (parquet_compression = 'zstd');",
            "ALTER TABLE lake.main.t RESET (parquet_compression);",
        ],
    );
    assert_no_metadata_writes(&queries);
    assert_eq!(
        csv_rows(&run_ducklake_sql(
            store.path(),
            data.path(),
            "SELECT scope_id, key, value FROM __ducklake_metadata_lake.ducklake_metadata
             WHERE scope = 'table' ORDER BY scope_id, key;"
        )),
        vec![
            vec!["1", "data_inlining_row_limit", "50"],
            vec!["2", "parquet_compression", "zstd"],
        ]
    );
}

/// Partitioning, sorting, and options given with a table's definition
/// apply to the created table's placeholder.
#[test]
#[ignore = "needs the built DuckDB CLI and packaged Moraine extension"]
fn typed_commits_route_table_definitions_with_layout_and_options_without_metadata_sql() {
    let store = TempDir::new("typed-commit-defined-layout");
    let data = TempDir::new("typed-commit-defined-layout-data");
    run_ducklake_sql(store.path(), data.path(), "SELECT 1;");
    let queries = query_log(
        store.path(),
        data.path(),
        "lake",
        &[
            "CREATE TABLE lake.main.t(a BIGINT, b BIGINT, c VARCHAR) PARTITIONED BY (b) SORTED BY (a) \
             WITH (parquet_compression = 'gzip');",
            "INSERT INTO lake.main.t SELECT i, i % 3, 'x' FROM range(30) r(i);",
        ],
    );
    assert_no_metadata_writes(&queries);
    assert_eq!(
        csv_rows(&run_ducklake_sql(
            store.path(),
            data.path(),
            "SELECT (SELECT c.column_name FROM __ducklake_metadata_lake.ducklake_partition_column p
                     JOIN __ducklake_metadata_lake.ducklake_column c USING (table_id, column_id)),
                    (SELECT expression || ' ' || sort_direction FROM __ducklake_metadata_lake.ducklake_sort_expression),
                    (SELECT value FROM __ducklake_metadata_lake.ducklake_metadata WHERE key = 'parquet_compression'),
                    (SELECT count(*) FROM __ducklake_metadata_lake.ducklake_data_file),
                    (SELECT count(*) FROM lake.main.t WHERE b = 1);"
        )),
        vec![vec!["b", "a ASC", "gzip", "3", "10"]]
    );
}

/// A name mapping onto a table created in the same transaction names the
/// table's columns by position.
#[test]
#[ignore = "needs the built DuckDB CLI and packaged Moraine extension"]
fn typed_commits_route_name_mappings_onto_created_tables_without_metadata_sql() {
    let store = TempDir::new("typed-commit-created-name-map");
    let data = TempDir::new("typed-commit-created-name-map-data");
    let foreign = data.path().join("region=west");
    std::fs::create_dir_all(&foreign).unwrap();
    let file = foreign.join("foreign.parquet");
    run_ducklake_sql(
        store.path(),
        data.path(),
        &format!(
            "COPY (SELECT 20::BIGINT b, 10::BIGINT a) TO '{}' (FORMAT parquet);",
            file.display()
        ),
    );
    let queries = query_log(
        store.path(),
        data.path(),
        "lake",
        &[&format!(
            "BEGIN; CREATE TABLE lake.main.t(a BIGINT, b BIGINT, region VARCHAR); \
             CALL ducklake_add_data_files('lake', 't', '{}', hive_partitioning := true); COMMIT;",
            file.display()
        )],
    );
    assert_no_metadata_writes(&queries);
    assert_eq!(
        csv_rows(&run_ducklake_sql(
            store.path(),
            data.path(),
            "SELECT a, b, region FROM lake.main.t;"
        )),
        vec![vec!["10", "20", "west"]]
    );
}

/// The first attach of a fresh lake records its data path through a request.
#[test]
#[ignore = "needs the built DuckDB CLI and packaged Moraine extension"]
fn a_fresh_attach_records_the_data_path_without_metadata_sql() {
    let store = TempDir::new("typed-attach-data-path");
    let data = TempDir::new("typed-attach-data-path-data");
    let queries = query_log(store.path(), data.path(), "lake", &["SELECT 1;"]);
    assert_no_metadata_writes(&queries);
    assert_eq!(
        csv_rows(&run_ducklake_sql(
            store.path(),
            data.path(),
            "SELECT key, scope IS NULL FROM __ducklake_metadata_lake.ducklake_metadata WHERE key = 'data_path';"
        )),
        vec![vec!["data_path", "true"]]
    );
}
