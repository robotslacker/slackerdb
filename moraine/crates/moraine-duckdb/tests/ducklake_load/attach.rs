use std::sync::Arc;

use moraine::{Catalog, CatalogOptions, OptionScope};
use object_store::local::LocalFileSystem;

use crate::helpers::*;

/// `moraine:` prefix dispatch (no `TYPE moraine` needed): DuckDB
/// resolves the prefix before this shim ever sees the path. Proven
/// standalone here, independent of DuckLake.
#[test]
#[ignore = "needs the built DuckDB CLI and packaged extension; run via `cargo xtask e2e`"]
fn moraine_prefix_attach_without_type_clause() {
    let dir = TempDir::new("prefix");
    // Never scanned by this test — placeholder stats are fine.
    seed(dir.path(), 0, 0);

    let output = cli_command()
        .arg("-c")
        .arg(format!("LOAD '{}';", ext_path().display()))
        .arg("-c")
        .arg(format!("ATTACH 'moraine:{}' AS m;", dir.path().display()))
        .arg("-c")
        .arg("SELECT database_name FROM duckdb_databases() WHERE database_name = 'm';")
        .output()
        .expect("failed to spawn duckdb CLI");
    assert!(
        output.status.success(),
        "moraine: prefix attach failed:\nstdout: {}\nstderr: {}",
        String::from_utf8_lossy(&output.stdout),
        String::from_utf8_lossy(&output.stderr)
    );
    assert_eq!(
        csv_rows(&String::from_utf8_lossy(&output.stdout)),
        vec![vec!["m".to_string()]]
    );
}

/// The full `ducklake:moraine:` chain: attach, read through DuckLake's
/// own reader, count (pushdown), time travel, `ducklake_snapshots()`.
#[test]
#[ignore = "needs the built DuckDB CLI and packaged Moraine extension"]
fn ducklake_attach_reads_through_moraine_metadata() {
    let dir = TempDir::new("store");
    let data_dir = TempDir::new("data");
    // Written first: `seed` needs the real file's size/footer stats to
    // register a data file DuckLake's own reader can open.
    let (file_size_bytes, footer_size) = write_parquet(data_dir.path());
    seed(dir.path(), file_size_bytes, footer_size);
    let store = dir.path();
    let data_path = data_dir.path();

    let select = csv_rows(&run_ducklake_sql(
        store,
        data_path,
        "SELECT * FROM lake.main.t ORDER BY id;",
    ));
    assert_eq!(
        u64::try_from(select.len()).expect("row count fits u64"),
        ROW_COUNT
    );
    assert_eq!(select[0], vec!["0".to_string(), "0.0".to_string()]);
    assert_eq!(select[4], vec!["4".to_string(), "6.0".to_string()]);

    let count = csv_rows(&run_ducklake_sql(
        store,
        data_path,
        "SELECT count(*) FROM lake.main.t;",
    ));
    assert_eq!(count, vec![vec![ROW_COUNT.to_string()]]);

    let snapshots = csv_rows(&run_ducklake_sql(
        store,
        data_path,
        "SELECT count(*) FROM ducklake_snapshots('lake');",
    ));
    assert_eq!(snapshots.len(), 1);

    // Time travel: `t` is created, gets its data file, and is renamed
    // all within `seed`'s one commit (snapshot 1); snapshot 0 is
    // bootstrap's own `main`-minting snapshot, before `t` exists at
    // all. `AT (VERSION => 1)` must see it; `AT (VERSION => 0)` must
    // not — proving version-scoped resolution runs through this shim's
    // synthesized `ducklake_table`/`ducklake_snapshot` rows.
    let at_v1 = csv_rows(&run_ducklake_sql(
        store,
        data_path,
        "SELECT count(*) FROM lake.main.t AT (VERSION => 1);",
    ));
    assert_eq!(at_v1, vec![vec![ROW_COUNT.to_string()]]);

    let output = cli_command()
        .arg("-c")
        .arg(load_statement())
        .arg("-c")
        .arg(format!(
            "ATTACH 'ducklake:moraine:{}' AS lake (DATA_PATH '{}');",
            store.display(),
            data_path.display()
        ))
        .arg("-c")
        .arg("SELECT count(*) FROM lake.main.t AT (VERSION => 0);")
        .output()
        .expect("failed to spawn duckdb CLI");
    assert!(
        !output.status.success(),
        "querying `t` AT (VERSION => 0), before it existed, unexpectedly succeeded"
    );
    let stderr = String::from_utf8_lossy(&output.stderr);
    assert!(
        stderr.contains("Catalog Error") || stderr.contains("does not exist"),
        "expected a catalog error naming the missing table; got: {stderr}"
    );
}

/// Read-only attach: `READ_ONLY` opens moraine's `DbReader`
/// (never the writer `Db`, so it never fences a live writer), and reads
/// flow through it end to end. The standalone `moraine: (READ_ONLY)`
/// surface is the reference case — DuckDB sets the access mode directly
/// from the flag and the shim reads it; a read-only DuckLake chain reads
/// the committed data the same way a read-write one does. Write rejection
/// and no-fencing are pinned by the core `tests/catalog.rs` suite, and
/// DuckDB enforces the outer `READ_ONLY` at the SQL layer.
#[test]
#[ignore = "needs the built DuckDB CLI and packaged Moraine extension"]
fn ducklake_read_only_attach_reads_through_a_reader() {
    let dir = TempDir::new("ro-store");
    let data_dir = TempDir::new("ro-data");
    let store = dir.path();
    let data_path = data_dir.path();

    // Seed through a read-write attach.
    run_ducklake_sql(store, data_path, "CREATE TABLE lake.main.t (a BIGINT);");
    run_ducklake_sql(store, data_path, "INSERT INTO lake.main.t VALUES (1), (2);");

    // Standalone read-only (moraine's DbReader) serves the metadata
    // projection — the reference case for the shim's access-mode wiring.
    assert_eq!(
        csv_rows(&run_standalone_read_only_sql(
            store,
            "SELECT count(*) FROM m.ducklake_table WHERE end_snapshot IS NULL;",
        )),
        vec![vec!["1"]]
    );

    // A read-only DuckLake chain reads the committed rows.
    assert_eq!(
        csv_rows(&run_ducklake_read_only_sql(
            store,
            data_path,
            "SELECT a FROM lake.main.t ORDER BY a;",
        )),
        vec![vec!["1"], vec!["2"]]
    );
}

/// Whether DuckLake forwards an outer `READ_ONLY` into the nested moraine
/// metadata attach — the question the test above cannot answer, because
/// rows read back either way.
///
/// The decisive observation is a fencing one, and it needs two live
/// processes: A holds a read-write chain open, B attaches the *same* store
/// through the same chain with outer `READ_ONLY` and reads, then A writes
/// again.
///
/// - **Forwarded:** B's metadata attach opened moraine's `DbReader`, never took
///   the writer epoch, and A's second write lands.
/// - **Not forwarded:** B's metadata attach opened the writer `Db`, took the
///   epoch, and A's second write fails fenced.
///
/// The assertion pins the answer this DuckLake version gives, so a change
/// on either side surfaces here rather than as a mystery fence in the
/// field.
#[test]
#[ignore = "needs the built DuckDB CLI and packaged Moraine extension"]
fn ducklake_forwards_read_only_into_the_metadata_attach() {
    let dir = TempDir::new("ro-forward-store");
    let data_dir = TempDir::new("ro-forward-data");
    let store = dir.path();
    let data_path = data_dir.path();

    run_ducklake_sql(store, data_path, "CREATE TABLE lake.main.t (a BIGINT);");

    let read = std::cell::RefCell::new(Vec::new());
    let output = run_ducklake_sql_around(
        store,
        data_path,
        "INSERT INTO lake.main.t VALUES (1);\n",
        std::time::Duration::from_secs(2),
        || {
            // Process B, while A still holds the store's writer epoch.
            *read.borrow_mut() = csv_rows(&run_ducklake_read_only_sql(
                store,
                data_path,
                "SELECT a FROM lake.main.t ORDER BY a;",
            ));
        },
        "INSERT INTO lake.main.t VALUES (2);\n",
    );

    // B read what A had committed, whichever handle it opened.
    assert_eq!(read.into_inner(), vec![vec!["1"]]);

    let combined = combined_output(&output);
    assert!(
        output.status.success(),
        "DuckLake did not forward the outer READ_ONLY: the read-only chain \
         opened moraine's writer and fenced the live one. If this holds, document READ_ONLY on the \
         `moraine:` attach itself as the escape hatch.\nstdout+stderr: {combined}"
    );
    assert_eq!(
        csv_rows(&run_ducklake_sql(
            store,
            data_path,
            "SELECT a FROM lake.main.t ORDER BY a;",
        )),
        vec![vec!["1"], vec!["2"]],
        "the writer's second commit is durable, so nothing fenced it"
    );
}

/// `FLUSH_INTERVAL_MS` end to end: `ATTACH (META_FLUSH_INTERVAL_MS
/// 5)` → DuckLake's `META_` passthrough → this shim's inner attach →
/// the spacing the writer paces its WAL flushes at. The setting is
/// visible only as commit latency, so the assertion is that the option
/// is accepted, commits land, and a plain re-attach (default spacing)
/// reads them back.
#[test]
#[ignore = "needs the built DuckDB CLI and packaged Moraine extension"]
fn ducklake_attach_flush_interval_option_is_applied() {
    let dir = TempDir::new("flush-store");
    let data_dir = TempDir::new("flush-data");

    run_ducklake_sql_with_options(
        dir.path(),
        data_dir.path(),
        ", META_FLUSH_INTERVAL_MS 5",
        "CREATE TABLE lake.main.t(id BIGINT); \
         INSERT INTO lake.main.t VALUES (1), (2);",
    );

    assert_eq!(
        csv_rows(&run_ducklake_sql(
            dir.path(),
            data_dir.path(),
            "SELECT count(*) FROM lake.main.t;",
        )),
        vec![vec!["2".to_string()]]
    );
}

/// `FLUSH_ON_COMMIT` end to end: `ATTACH (META_FLUSH_ON_COMMIT true)` →
/// DuckLake's `META_` passthrough → this shim's inner attach → a flush
/// spacing of zero. Paired with a spacing of a minute, which a working
/// flush-on-commit overrides and a broken one leaves in charge, so the
/// option regressing shows up as a minute for the second commit rather
/// than as a wrong answer.
#[test]
#[ignore = "needs the built DuckDB CLI and packaged Moraine extension"]
fn ducklake_attach_flush_on_commit_option_is_applied() {
    let dir = TempDir::new("flush-on-commit-store");
    let data_dir = TempDir::new("flush-on-commit-data");

    run_ducklake_sql_with_options(
        dir.path(),
        data_dir.path(),
        ", META_FLUSH_INTERVAL_MS 60000, META_FLUSH_ON_COMMIT true",
        "CREATE TABLE lake.main.t(id BIGINT); \
         INSERT INTO lake.main.t VALUES (1), (2);",
    );

    assert_eq!(
        csv_rows(&run_ducklake_sql(
            dir.path(),
            data_dir.path(),
            "SELECT count(*) FROM lake.main.t;",
        )),
        vec![vec!["2".to_string()]]
    );
}

/// The cache options end to end: `ATTACH (META_CACHE_DIR '…',
/// META_CACHE_SIZE 67108864, META_CACHE_PUTS true)` → DuckLake's `META_`
/// passthrough → this shim's inner attach → the store's on-disk object
/// cache, its cap, and its write-path filling. A cap shows only as disk that
/// stays bounded, so the assertion is that the options are accepted, commits
/// land through the capped cache, and the cache directory fills.
#[test]
#[ignore = "needs the built DuckDB CLI and packaged Moraine extension"]
fn ducklake_attach_cache_options_are_applied() {
    let dir = TempDir::new("cache-size-store");
    let data_dir = TempDir::new("cache-size-data");
    let cache_dir = TempDir::new("cache-size-cache");

    let attach_options = format!(
        ", META_CACHE_DIR '{}', META_CACHE_SIZE 67108864, META_CACHE_PUTS true, \
         META_CACHE_COMPACTION_PUTS true",
        cache_dir.path().display()
    );
    run_ducklake_sql_with_options(
        dir.path(),
        data_dir.path(),
        &attach_options,
        "CREATE TABLE lake.main.t(id BIGINT); \
         INSERT INTO lake.main.t VALUES (1), (2);",
    );

    assert_eq!(
        csv_rows(&run_ducklake_sql_with_options(
            dir.path(),
            data_dir.path(),
            &attach_options,
            "SELECT count(*) FROM lake.main.t;",
        )),
        vec![vec!["2".to_string()]]
    );

    let populated =
        std::fs::read_dir(cache_dir.path()).is_ok_and(|mut entries| entries.next().is_some());
    assert!(
        populated,
        "expected a bounded object cache under {:?}",
        cache_dir.path()
    );
}

/// `SET moraine_cache_dir` and `moraine_cache_size` size the cache the
/// first attach opens, as the attach options do.
#[test]
#[ignore = "needs the built DuckDB CLI and packaged Moraine extension"]
fn settings_size_the_cache_the_first_attach_opens() {
    let dir = TempDir::new("cache-setting-store");
    let data_dir = TempDir::new("cache-setting-data");
    let cache_dir = TempDir::new("cache-setting-cache");

    let session = |sql: &str| {
        run_unattached(&format!(
            "SET moraine_cache_dir = '{}'; SET moraine_cache_size = '64MB'; \
             ATTACH 'ducklake:moraine:{}' AS lake (DATA_PATH '{}'); {sql}",
            cache_dir.path().display(),
            dir.path().display(),
            data_dir.path().display(),
        ))
    };
    assert_session_ok(
        session("CREATE TABLE lake.main.t(id BIGINT); INSERT INTO lake.main.t VALUES (1), (2);"),
        "duckdb CLI",
        "cache settings",
    );
    let stdout = assert_session_ok(
        session("SELECT count(*) FROM lake.main.t;"),
        "duckdb CLI",
        "cache settings",
    );
    // Each SET leaves a blank line ahead of the result's header.
    assert_eq!(csv_rows(&stdout).last(), Some(&vec!["2".to_string()]));

    let populated =
        std::fs::read_dir(cache_dir.path()).is_ok_and(|mut entries| entries.next().is_some());
    assert!(
        populated,
        "expected the disk tier under the directory the setting named: {:?}",
        cache_dir.path()
    );
}

/// `SET moraine_working_memory` caps the process as the environment
/// variable does, and a refused read leaves the lake readable.
#[test]
#[ignore = "needs the built DuckDB CLI and packaged Moraine extension"]
fn a_working_memory_setting_caps_the_process() {
    let store = TempDir::new("working-setting");
    let data = TempDir::new("working-setting-data");
    run_ducklake_sql(
        store.path(),
        data.path(),
        "CREATE TABLE lake.main.rows (value BIGINT); INSERT INTO lake.main.rows VALUES (7);",
    );

    let output = run_unattached(&format!(
        "SET moraine_working_memory = '1 byte'; \
         ATTACH 'ducklake:moraine:{}' AS lake (DATA_PATH '{}'); \
         SELECT * FROM lake.main.rows;",
        store.path().display(),
        data.path().display(),
    ));
    assert!(!output.status.success());
    let error = String::from_utf8_lossy(&output.stderr);
    assert!(error.contains("working memory"), "{error}");
    assert_eq!(
        csv_rows(&run_ducklake_sql(
            store.path(),
            data.path(),
            "SELECT * FROM lake.main.rows;"
        )),
        vec![vec!["7".to_owned()]]
    );
}

/// `META_WAL_PATH` end to end: `ATTACH (META_WAL_PATH '…')` →
/// DuckLake's `META_` passthrough → this shim's inner attach → the store
/// SlateDB writes the log to. The log lands there and nowhere else, the
/// lake reads back through it, and an attach that omits it is refused —
/// the log holds commits no sorted-string table carries yet.
#[test]
#[ignore = "needs the built DuckDB CLI and packaged Moraine extension"]
fn ducklake_attach_writes_the_wal_to_the_store_it_names() {
    let dir = TempDir::new("wal-path-store");
    let data_dir = TempDir::new("wal-path-data");
    let wal_dir = TempDir::new("wal-path-log");

    let attach_options = format!(", META_WAL_PATH '{}'", wal_dir.path().display());
    run_ducklake_sql_with_options(
        dir.path(),
        data_dir.path(),
        &attach_options,
        "CREATE TABLE lake.main.t(id BIGINT); \
         INSERT INTO lake.main.t VALUES (1), (2);",
    );

    assert!(
        wal_dir.path().join("wal").is_dir(),
        "expected the write-ahead log under {:?}",
        wal_dir.path()
    );
    assert!(
        !dir.path().join("wal").exists(),
        "the catalog store must carry no log directory"
    );

    assert_eq!(
        csv_rows(&run_ducklake_sql_with_options(
            dir.path(),
            data_dir.path(),
            &attach_options,
            "SELECT count(*) FROM lake.main.t;",
        )),
        vec![vec!["2".to_string()]]
    );

    let refused = run_ducklake_sql_expect_err(
        dir.path(),
        data_dir.path(),
        "SELECT count(*) FROM lake.main.t;",
    );
    assert!(
        refused.contains("write-ahead log"),
        "an attach omitting META_WAL_PATH must be refused, got: {refused}"
    );
}

/// The memory tally separates per-catalog write buffers and projections
/// from process-shared cache occupancy, and remembers the landed commit.
#[test]
#[ignore = "needs the built DuckDB CLI and packaged Moraine extension"]
fn ducklake_attach_reports_attributed_memory() {
    let dir = TempDir::new("memory-tally-store");
    let data_dir = TempDir::new("memory-tally-data");
    let rows = csv_rows(&run_ducklake_sql(
        dir.path(),
        data_dir.path(),
        "CREATE TABLE lake.main.t(id BIGINT); \
         SELECT last_commit_staged_bytes > 0, last_commit_index_entries = 0, \
                slatedb_unflushed_bytes >= 0, projection_bytes >= 0, \
                cache_metadata_bytes >= 0, cache_block_bytes >= 0, \
                auxiliary_metadata_bytes >= 0 \
         FROM moraine_memory_tally('lake');",
    ));
    assert_eq!(rows.last(), Some(&vec!["true".to_string(); 7]));
    let rows = csv_rows(&run_ducklake_sql_with_options(
        dir.path(),
        data_dir.path(),
        ", META_CACHE_MEMORY 16777216",
        "INSERT INTO lake.main.t VALUES (1), (2); \
         CREATE INDEX by_id ON lake.main.t(id); \
         SELECT count(*) FROM moraine_index_lookup('lake', 'main', 't', 'by_id', 1); \
         SELECT lookup_capacity_bytes = 2097152, lookup_occupancy_bytes > 0, \
                lookup_occupancy_bytes <= lookup_capacity_bytes, \
                block_capacity_bytes + auxiliary_metadata_capacity_bytes + lookup_capacity_bytes = 16777216 \
         FROM moraine_cache_status();",
    ));
    assert_eq!(rows.last(), Some(&vec!["true".to_string(); 4]));
}

/// `ENCRYPTED` end to end. The flag travels `ATTACH (ENCRYPTED,
/// META_ENCRYPTED true)` → DuckLake's `META_` passthrough → this
/// shim's inner attach → the store's creation-time flag, which the
/// synthesized `ducklake_metadata` serves back. DuckLake then writes
/// Parquet-encrypted data files and records their keys in catalog
/// rows; a later plain attach adopts the stored flag and decrypts.
#[test]
#[ignore = "needs the built DuckDB CLI and packaged Moraine extension"]
fn ducklake_encrypted_writes_encrypted_files_and_reads_back() {
    let dir = TempDir::new("enc-store");
    let data_dir = TempDir::new("enc-data");

    // Create and load in one encrypted session; 100 rows overflows
    // the inlining limit, forcing a real data file. DuckDB's built-in
    // crypto module only decrypts — writing needs either `httpfs`, which
    // publishes no build for an unreleased DuckDB, or this setting. What
    // moraine owns here is the flag and the key material, neither of which
    // the module choice touches.
    run_ducklake_sql_with_options(
        dir.path(),
        data_dir.path(),
        ", ENCRYPTED, META_ENCRYPTED true",
        "SET force_mbedtls_unsafe = 'true'; \
         CREATE TABLE lake.main.t(id BIGINT); \
         INSERT INTO lake.main.t SELECT range FROM range(100);",
    );

    // A plain re-attach adopts the stored flag and reads through
    // decryption.
    assert_eq!(
        csv_rows(&run_ducklake_sql(
            dir.path(),
            data_dir.path(),
            "SELECT count(*) FROM lake.main.t;",
        )),
        vec![vec!["100".to_string()]]
    );

    // The bytes at rest are not plaintext Parquet: an
    // encrypted-footer file does not end with the plaintext `PAR1`
    // trailer.
    let files = parquet_files_under(data_dir.path());
    assert!(
        !files.is_empty(),
        "no data files written under the data path"
    );
    for file in &files {
        let bytes = std::fs::read(file).expect("read data file");
        assert!(
            !bytes.ends_with(b"PAR1"),
            "{} is plaintext Parquet despite ENCRYPTED",
            file.display()
        );
    }

    // The catalog rows carry the stored flag and per-file key
    // material.
    let rt = tokio::runtime::Builder::new_current_thread()
        .enable_all()
        .build()
        .expect("test setup: build tokio runtime");
    rt.block_on(async {
        let store =
            Arc::new(LocalFileSystem::new_with_prefix(dir.path()).expect("open local store"));
        let catalog = Catalog::open(store, CatalogOptions::default())
            .await
            .expect("open catalog");
        let head = catalog.read_scope().await.expect("snapshot");
        assert_eq!(
            head.option(OptionScope::Global, "encrypted")
                .await
                .unwrap()
                .as_deref(),
            Some("true")
        );

        let schema = head
            .schema_by_name("main")
            .await
            .unwrap()
            .expect("main schema");
        let table = head
            .table_by_name(schema.id, "t")
            .await
            .unwrap()
            .expect("table t");
        let data_files = head.data_files_of(table.id).await.unwrap();
        assert!(!data_files.is_empty());
        for file in &data_files {
            assert!(
                file.encryption_key
                    .as_deref()
                    .is_some_and(|k| !k.is_empty()),
                "data file {} carries no encryption key",
                file.path
            );
        }
        catalog.close().await.expect("close catalog");
    });
}

#[test]
#[ignore = "needs the built DuckDB CLI and packaged extension; run via `cargo xtask e2e`"]
fn host_admission_refuses_attach_before_creating_a_store() {
    let store = TempDir::new("host-admission");
    let output = run_session_with_env(
        &Attach::MoraineBare {
            store_dir: store.path(),
        },
        "SELECT 1;",
        &[("MORAINE_HOST_MEMORY_BYTES", "1")],
    );
    assert!(!output.status.success());
    let error = String::from_utf8_lossy(&output.stderr);
    assert!(error.contains("host memory admission refused"), "{error}");
    assert_eq!(std::fs::read_dir(store.path()).unwrap().count(), 0);
}

#[test]
#[ignore = "needs the built DuckDB CLI and packaged extension; run via `cargo xtask e2e`"]
fn translation_memory_refusal_leaves_the_table_unchanged() {
    let store = TempDir::new("translation-memory");
    let data = TempDir::new("translation-memory-data");
    run_ducklake_sql(
        store.path(),
        data.path(),
        "CREATE TABLE lake.main.memory_rows (value VARCHAR);",
    );
    let output = run_session_with_env(
        &Attach::Moraine {
            store_dir: store.path(),
            data_path: data.path(),
            options: "",
            read_only: false,
        },
        "INSERT INTO lake.main.memory_rows VALUES (repeat('x', 65536));",
        &[("MORAINE_COMMIT_MEMORY_BYTES", "4096")],
    );
    assert!(!output.status.success());
    let error = String::from_utf8_lossy(&output.stderr);
    assert!(error.contains("commit memory"), "{error}");
    assert_eq!(
        csv_rows(&run_ducklake_sql(
            store.path(),
            data.path(),
            "SELECT count(*) FROM lake.main.memory_rows;"
        )),
        vec![vec!["0".to_owned()]]
    );
}

#[test]
#[ignore = "needs the built DuckDB CLI and packaged extension; run via `cargo xtask e2e`"]
fn exhausted_working_memory_refuses_an_existing_attach_cleanly() {
    let store = TempDir::new("working-admission");
    let data = TempDir::new("working-admission-data");
    run_ducklake_sql(
        store.path(),
        data.path(),
        "CREATE TABLE lake.main.rows (value BIGINT); INSERT INTO lake.main.rows VALUES (7);",
    );
    let output = run_session_with_env(
        &Attach::Moraine {
            store_dir: store.path(),
            data_path: data.path(),
            options: "",
            read_only: false,
        },
        "SELECT * FROM lake.main.rows;",
        &[("MORAINE_WORKING_MEMORY_BYTES", "1")],
    );
    assert!(!output.status.success());
    let error = String::from_utf8_lossy(&output.stderr);
    assert!(error.contains("working memory"), "{error}");
    assert_eq!(
        csv_rows(&run_ducklake_sql(
            store.path(),
            data.path(),
            "SELECT * FROM lake.main.rows;"
        )),
        vec![vec!["7".to_owned()]]
    );
}

#[test]
#[ignore = "needs the built DuckDB CLI and packaged extension; run via `cargo xtask e2e`"]
fn inline_scan_memory_refusal_does_not_return_a_partial_result() {
    let store = TempDir::new("inline-memory");
    let data = TempDir::new("inline-memory-data");
    let attach = Attach::Moraine {
        store_dir: store.path(),
        data_path: data.path(),
        options: ", DATA_INLINING_ROW_LIMIT 4096",
        read_only: false,
    };
    let setup = run_session(
        &attach,
        "CREATE TABLE lake.main.rows AS SELECT i FROM range(2048) r(i);",
    );
    assert!(
        setup.status.success(),
        "{}",
        String::from_utf8_lossy(&setup.stderr)
    );
    let output = run_session_with_env(
        &attach,
        "SELECT sum(i * 2) FROM lake.main.rows;",
        &[("MORAINE_WORKING_MEMORY_BYTES", "262144")],
    );
    assert!(!output.status.success());
    let error = String::from_utf8_lossy(&output.stderr);
    assert!(error.contains("working memory"), "{error}");
    assert_eq!(
        csv_rows(&run_ducklake_sql(
            store.path(),
            data.path(),
            "SELECT sum(i * 2) FROM lake.main.rows;"
        )),
        vec![vec!["4192256".to_owned()]]
    );
}
