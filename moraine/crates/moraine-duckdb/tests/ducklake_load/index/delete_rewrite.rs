use crate::helpers::*;

/// 100,000 rows in two files, keys permuted so column statistics prune
/// nothing, with a unique index over the key. Past the probe's size gate,
/// which every trigger here needs.
fn indexed_table(run: &dyn Fn(&str) -> String) {
    run("CREATE TABLE lake.main.t AS SELECT (i*7919)%100000 AS a,
             repeat(md5(i::VARCHAR),6) AS b FROM range(50000) r(i);
         INSERT INTO lake.main.t SELECT (i*7919)%100000,
             repeat(md5(i::VARCHAR),6) FROM range(50000,100000) r(i);");
    run("CREATE UNIQUE INDEX by_a ON lake.main.t(a);");
}

/// A `DELETE` whose whole predicate an index answers plans as the
/// positional deletion of the rows it reports: no scan survives, so nothing
/// is read.
#[test]
#[ignore = "needs the built DuckDB CLI and packaged Moraine extension"]
fn an_indexed_equality_delete_reads_nothing() {
    let store = TempDir::new("delete-rewrite-store");
    let data = TempDir::new("delete-rewrite-data");
    let meta = format!(
        ", META_DATA_PATH '{}', DATA_INLINING_ROW_LIMIT 0",
        data.path().display()
    );
    let run = |sql: &str| run_ducklake_sql_with_options(store.path(), data.path(), &meta, sql);
    indexed_table(&run);

    assert_eq!(
        csv_rows(&run(
            "SELECT count(*) FROM duckdb_functions() WHERE function_name IN
            ('moraine_rows_at', 'moraine_delete_located', 'moraine_update',
             'ducklake_update_positions');"
        )),
        vec![vec!["0"]],
        "the automatic rewrite must not restore public locator functions"
    );

    let plan = run("EXPLAIN ANALYZE DELETE FROM lake.main.t WHERE a = 30001;");
    assert!(
        plan.contains("MORAINE_DELETE_POSITIONS"),
        "the delete was not rewritten: {plan}"
    );
    assert!(
        !plan.contains("DUCKLAKE_SCAN") && !plan.contains("ducklake_scan"),
        "a scan survived the rewrite: {plan}"
    );

    assert_eq!(
        csv_rows(&run(
            "SELECT count(*) FILTER (WHERE a = 30001), count(*) FROM lake.main.t;"
        )),
        vec![vec!["0".to_string(), "99999".to_string()]],
        "the rewrite removed its row and only its row"
    );
}

/// The rewrite deletes the rows it was asked for and no others, including
/// when the value no row holds. A DuckLake `DELETE` prints no count, so the
/// table is counted instead.
#[test]
#[ignore = "needs the built DuckDB CLI and packaged Moraine extension"]
fn the_rewrite_deletes_exactly_its_rows() {
    let store = TempDir::new("delete-rewrite-count-store");
    let data = TempDir::new("delete-rewrite-count-data");
    let meta = format!(
        ", META_DATA_PATH '{}', DATA_INLINING_ROW_LIMIT 0",
        data.path().display()
    );
    let run = |sql: &str| run_ducklake_sql_with_options(store.path(), data.path(), &meta, sql);
    indexed_table(&run);

    assert_eq!(
        csv_rows(&run(
            "DELETE FROM lake.main.t WHERE a = 30001;
             DELETE FROM lake.main.t WHERE a = 999999;
             SELECT count(*) FILTER (WHERE a = 30001), count(*) FROM lake.main.t;"
        ))
        .last()
        .cloned()
        .unwrap_or_default(),
        vec!["0".to_string(), "99999".to_string()],
        "a value no row holds must delete nothing, and the key exactly one row"
    );

    // Repeating it is a no-op: the row is already gone.
    assert_eq!(
        csv_rows(&run("DELETE FROM lake.main.t WHERE a = 30001;
             SELECT count(*) FROM lake.main.t;"))
        .last()
        .cloned()
        .unwrap_or_default(),
        vec!["99999".to_string()],
        "deleting an already-dead row changed the table"
    );
}

/// An index the extension created is exact by construction: every entry
/// came from moraine's own reads, so the rewrite runs on it without a
/// verifier pass, and SQL writes after creation keep it so.
#[test]
#[ignore = "needs the built DuckDB CLI and packaged Moraine extension"]
fn a_fresh_index_answers_a_positional_delete_without_a_verify_pass() {
    let store = TempDir::new("delete-rewrite-derived-store");
    let data = TempDir::new("delete-rewrite-derived-data");
    let meta = format!(
        ", META_DATA_PATH '{}', DATA_INLINING_ROW_LIMIT 0",
        data.path().display()
    );
    let run = |sql: &str| run_ducklake_sql_with_options(store.path(), data.path(), &meta, sql);
    indexed_table(&run);
    run("INSERT INTO lake.main.t VALUES (100001, 'after');");

    let listing = run("SELECT index_name, state FROM moraine_indexes('lake','main','t');");
    assert!(has_line(&listing, "by_a,ready"), "{listing}");
    let plan = run("EXPLAIN ANALYZE DELETE FROM lake.main.t WHERE a = 30001;");
    assert!(
        plan.contains("MORAINE_DELETE_POSITIONS"),
        "a derived-only index must drive the positional delete: {plan}"
    );
    let result = run("SELECT 'remaining', count(*) FROM lake.main.t;
         SELECT 'verified', missing, dead, mismatched FROM moraine_index_verify('lake','main','t','by_a');");
    assert!(has_line(&result, "remaining,100000"), "{result}");
    assert!(has_line(&result, "verified,0,0,0"), "{result}");
}

/// A declined rewrite still reuses its lookup for scan pruning rather than
/// probing twice; deletion vectors are the decline here.
#[test]
#[ignore = "needs the built DuckDB CLI and packaged Moraine extension"]
fn a_declined_rewrite_reuses_its_lookup_for_pruning() {
    let store = TempDir::new("delete-rewrite-declined-store");
    let data = TempDir::new("delete-rewrite-declined-data");
    let meta = format!(
        ", META_DATA_PATH '{}', DATA_INLINING_ROW_LIMIT 0",
        data.path().display()
    );
    let run = |sql: &str| run_ducklake_sql_with_options(store.path(), data.path(), &meta, sql);
    indexed_table(&run);
    run("CALL ducklake_set_option('lake', 'write_deletion_vectors', true);");

    let result = run_session_with_env(
        &Attach::Moraine {
            store_dir: store.path(),
            data_path: data.path(),
            options: &meta,
            read_only: false,
        },
        "CALL enable_logging(level => 'debug', storage => 'memory');
         EXPLAIN DELETE FROM lake.main.t WHERE a = 30001;
         SELECT 'placements', count(*) FROM duckdb_logs
         WHERE type = 'moraine' AND message LIKE '%located row ids%';",
        &[("MORAINE_LOG", "debug")],
    );
    let plan = combined_output(&result);
    assert!(result.status.success(), "{plan}");
    assert!(!plan.contains("MORAINE_DELETE_POSITIONS"), "{plan}");
    assert!(
        csv_rows(&plan).contains(&vec!["placements".into(), "1".into()]),
        "a declined rewrite must reuse its lookup for scan pruning: {plan}"
    );
}

/// A residual predicate is not something the index answered, so a delete
/// carrying one keeps its scan.
#[test]
#[ignore = "needs the built DuckDB CLI and packaged Moraine extension"]
fn a_second_predicate_keeps_the_scan() {
    let store = TempDir::new("delete-rewrite-residual-store");
    let data = TempDir::new("delete-rewrite-residual-data");
    let meta = format!(
        ", META_DATA_PATH '{}', DATA_INLINING_ROW_LIMIT 0",
        data.path().display()
    );
    let run = |sql: &str| run_ducklake_sql_with_options(store.path(), data.path(), &meta, sql);
    indexed_table(&run);

    let plan = run("EXPLAIN DELETE FROM lake.main.t WHERE a = 30001 AND b = 'nothing';");
    assert!(
        !plan.contains("MORAINE_DELETE_POSITIONS"),
        "a residual predicate must keep the scan: {plan}"
    );
    assert_eq!(
        csv_rows(&run(
            "DELETE FROM lake.main.t WHERE a = 30001 AND b = 'other';
             SELECT count(*) FROM lake.main.t;"
        ))
        .last()
        .cloned()
        .unwrap_or_default(),
        vec!["100000".to_string()],
        "the residual predicate still decides"
    );
}

/// Plain UPDATE and an explicit index join both read their row by position
/// from the one file holding it.
#[test]
#[ignore = "needs the built DuckDB CLI and packaged Moraine extension"]
fn an_update_matches_explicit_lookup_pruning() {
    let located = |plan: &str| {
        assert!(
            plan.contains("Coverage costing ms") && !plan.contains("MORAINE_DELETE_POSITIONS"),
            "an UPDATE reads by position under DuckLake's own update: {plan}"
        );
        assert!(
            plan.lines()
                .any(|line| line.contains("Total Files Read: 1")),
            "{plan}"
        );
    };

    {
        let store = TempDir::new("update-floor-predicate-store");
        let data = TempDir::new("update-floor-predicate-data");
        let meta = format!(
            ", META_DATA_PATH '{}', DATA_INLINING_ROW_LIMIT 0",
            data.path().display()
        );
        let run = |sql: &str| run_ducklake_sql_with_options(store.path(), data.path(), &meta, sql);
        indexed_table(&run);
        located(&run(
            "EXPLAIN ANALYZE UPDATE lake.main.t SET b = 'z' WHERE a = 30001;",
        ));
        let result = run("SELECT 'changed', count(*) FROM lake.main.t WHERE a = 30001 AND b = 'z';
             SELECT 'verified', missing, dead, mismatched FROM moraine_index_verify('lake','main','t','by_a');");
        assert!(has_line(&result, "changed,1"), "{result}");
        assert!(has_line(&result, "verified,0,0,0"), "{result}");
    }

    {
        let store = TempDir::new("update-floor-named-store");
        let data = TempDir::new("update-floor-named-data");
        let meta = format!(
            ", META_DATA_PATH '{}', DATA_INLINING_ROW_LIMIT 0",
            data.path().display()
        );
        let run = |sql: &str| run_ducklake_sql_with_options(store.path(), data.path(), &meta, sql);
        indexed_table(&run);
        located(&run("EXPLAIN ANALYZE UPDATE lake.main.t SET b = 'z' \
             FROM moraine_index_lookup('lake','main','t','by_a',30001) hits \
             WHERE t.rowid = hits.row_id;"));
        let result = run("SELECT 'changed', count(*) FROM lake.main.t WHERE a = 30001 AND b = 'z';
             SELECT 'verified', missing, dead, mismatched FROM moraine_index_verify('lake','main','t','by_a');");
        assert!(has_line(&result, "changed,1"), "{result}");
        assert!(has_line(&result, "verified,0,0,0"), "{result}");
    }
}

/// A prepared delete rebinds after writes and rollback, including pending
/// deletes.
#[test]
#[ignore = "needs the built DuckDB CLI and packaged Moraine extension"]
fn prepared_deletes_obey_transaction_boundaries() {
    let store = TempDir::new("delete-rewrite-prepared-store");
    let data = TempDir::new("delete-rewrite-prepared-data");
    let meta = format!(
        ", META_DATA_PATH '{}', DATA_INLINING_ROW_LIMIT 0",
        data.path().display()
    );
    let run = |sql: &str| run_ducklake_sql_with_options(store.path(), data.path(), &meta, sql);
    indexed_table(&run);
    let result = run("PREPARE remove AS DELETE FROM lake.main.t WHERE a = 30001;
        BEGIN;
        EXECUTE remove;
        EXECUTE remove;
        SELECT 'pending', count(*) FROM lake.main.t WHERE a = 30001;
        ROLLBACK;
        SELECT 'rolled_back', count(*) FROM lake.main.t WHERE a = 30001;
        EXECUTE remove;
        INSERT INTO lake.main.t VALUES (30001, 'replacement');
        EXECUTE remove;
        SELECT 'final', count(*) FROM lake.main.t WHERE a = 30001;
        SELECT 'verified', missing, dead, mismatched FROM moraine_index_verify('lake','main','t','by_a');");
    for expected in ["pending,0", "rolled_back,1", "final,0", "verified,0,0,0"] {
        assert!(has_line(&result, expected), "{result}");
    }
}

/// Rewritten deletes preserve committed delete files and transaction-local
/// inserts.
#[test]
#[ignore = "needs the built DuckDB CLI and packaged Moraine extension"]
fn deletes_preserve_existing_masks_and_local_rows() {
    let store = TempDir::new("delete-rewrite-masks-store");
    let data = TempDir::new("delete-rewrite-masks-data");
    let meta = format!(
        ", META_DATA_PATH '{}', DATA_INLINING_ROW_LIMIT 0",
        data.path().display()
    );
    let run = |sql: &str| run_ducklake_sql_with_options(store.path(), data.path(), &meta, sql);
    indexed_table(&run);
    run("DELETE FROM lake.main.t WHERE a < 1000;");
    let plan = run("EXPLAIN ANALYZE DELETE FROM lake.main.t WHERE a = 30001;");
    assert!(plan.contains("MORAINE_DELETE_POSITIONS"), "{plan}");
    let result = run("BEGIN;
        INSERT INTO lake.main.t VALUES (30001, 'local');
        DELETE FROM lake.main.t WHERE a = 30001;
        COMMIT;
        SELECT 'remaining', count(*) FROM lake.main.t;
        SELECT 'verified', missing, dead, mismatched FROM moraine_index_verify('lake','main','t','by_a');");
    assert!(has_line(&result, "remaining,98999"), "{result}");
    assert!(has_line(&result, "verified,0,0,0"), "{result}");
}

/// Deletion-vector tables retain DuckLake's ordinary DELETE operator.
#[test]
#[ignore = "needs the built DuckDB CLI and packaged Moraine extension"]
fn deletion_vectors_keep_the_scan() {
    let store = TempDir::new("delete-rewrite-vectors-store");
    let data = TempDir::new("delete-rewrite-vectors-data");
    let meta = format!(
        ", META_DATA_PATH '{}', DATA_INLINING_ROW_LIMIT 0",
        data.path().display()
    );
    let run = |sql: &str| run_ducklake_sql_with_options(store.path(), data.path(), &meta, sql);
    indexed_table(&run);
    run("CALL ducklake_set_option('lake', 'write_deletion_vectors', true);");
    let plan = run("EXPLAIN DELETE FROM lake.main.t WHERE a = 30001;");
    assert!(!plan.contains("MORAINE_DELETE_POSITIONS"), "{plan}");
    // Index upkeep currently decodes Parquet delete files, so exercise
    // the fallback before committing a deletion vector.
    assert_eq!(
        csv_rows(&run("BEGIN; DELETE FROM lake.main.t WHERE a = 30001;
        SELECT count(*) FROM lake.main.t WHERE a = 30001; ROLLBACK;")),
        vec![vec!["0"]]
    );
}

/// Updating an indexed key preserves row ids and maintains subsequent probes.
#[test]
#[ignore = "needs the built DuckDB CLI and packaged Moraine extension"]
fn an_indexed_update_maintains_keys_and_row_ids() {
    let store = TempDir::new("update-key-store");
    let data = TempDir::new("update-key-data");
    let meta = format!(
        ", META_DATA_PATH '{}', DATA_INLINING_ROW_LIMIT 0",
        data.path().display()
    );
    let run = |sql: &str| run_ducklake_sql_with_options(store.path(), data.path(), &meta, sql);
    indexed_table(&run);
    let result = run("CREATE TEMP TABLE original AS SELECT rowid AS id FROM lake.main.t WHERE a = 30001;
        UPDATE lake.main.t SET a = 200000, b = upper(b) WHERE a = 30001;
        SELECT 'old', count(*) FROM lake.main.t WHERE a = 30001;
        SELECT 'new', count(*) FROM lake.main.t WHERE a = 200000 AND rowid = (SELECT id FROM original);
        SELECT 'verified', missing, dead, mismatched FROM moraine_index_verify('lake','main','t','by_a');");
    for expected in ["old,0", "new,1", "verified,0,0,0"] {
        assert!(has_line(&result, expected), "{result}");
    }
}

/// A non-unique equality deletes every matching row across multiple files.
#[test]
#[ignore = "needs the built DuckDB CLI and packaged Moraine extension"]
fn a_non_unique_delete_spans_files() {
    let store = TempDir::new("delete-rewrite-multiple-store");
    let data = TempDir::new("delete-rewrite-multiple-data");
    let meta = format!(
        ", META_DATA_PATH '{}', DATA_INLINING_ROW_LIMIT 0",
        data.path().display()
    );
    let run = |sql: &str| run_ducklake_sql_with_options(store.path(), data.path(), &meta, sql);
    run("CREATE TABLE lake.main.t AS SELECT (i*7919)%1000 AS a,
             repeat(md5(i::VARCHAR),6) AS b FROM range(50000) r(i);
         INSERT INTO lake.main.t SELECT (i*7919)%1000,
             repeat(md5(i::VARCHAR),6) FROM range(50000,100000) r(i);
         CREATE INDEX by_a ON lake.main.t(a);
         SELECT * FROM moraine_index_verify('lake','main','t','by_a');");
    assert_eq!(
        csv_rows(&run("SELECT count(*), count(DISTINCT rowid >= 50000)
        FROM lake.main.t WHERE a = 1;")),
        vec![vec!["100", "2"]]
    );
    let plan = run("EXPLAIN ANALYZE DELETE FROM lake.main.t WHERE a = 1;");
    assert!(plan.contains("MORAINE_DELETE_POSITIONS"), "{plan}");
    assert_eq!(
        csv_rows(&run(
            "SELECT count(*), count(*) FILTER (WHERE a = 1) FROM lake.main.t;"
        )),
        vec![vec!["99900", "0"]]
    );
    assert_eq!(
        csv_rows(&run("SELECT stored, expected, missing, dead, mismatched
        FROM moraine_index_verify('lake','main','t','by_a');")),
        vec![vec!["99900", "99900", "0", "0", "0"]]
    );
}
