use crate::helpers::*;

#[test]
#[ignore = "needs the built DuckDB CLI and packaged Moraine extension"]
fn ducklake_inline_data_round_trip_through_flush() {
    let dir = TempDir::new("inline-store");
    let data_dir = TempDir::new("inline-data");
    // No fixture seed: bootstrap alone (an empty attach mints `main`)
    // is enough for a CREATE TABLE; row inlining is on at DuckLake's
    // compiled default of ten rows, so these small inserts inline.
    let store = dir.path();
    let data_path = data_dir.path();

    run_ducklake_sql(
        store,
        data_path,
        "CREATE TABLE lake.main.t (i BIGINT, s VARCHAR, d DOUBLE, b BOOLEAN);",
    );
    run_ducklake_sql(
        store,
        data_path,
        "INSERT INTO lake.main.t VALUES (1, 'a', 1.5, true), (2, NULL, NULL, false), \
         (3, 'c', 3.25, NULL);",
    );
    // A second statement is a second chunk: proves multi-chunk decode.
    run_ducklake_sql(
        store,
        data_path,
        "INSERT INTO lake.main.t VALUES (4, 'd', 4.5, true), (5, 'e', 5.5, false);",
    );

    let select = csv_rows(&run_ducklake_sql(
        store,
        data_path,
        "SELECT * FROM lake.main.t ORDER BY i;",
    ));
    assert_eq!(
        select,
        vec![
            vec!["1", "a", "1.5", "true"],
            vec!["2", "NULL", "NULL", "false"],
            vec!["3", "c", "3.25", "NULL"],
            vec!["4", "d", "4.5", "true"],
            vec!["5", "e", "5.5", "false"],
        ]
    );
    // Every inlined row is served through the dynamic
    // `ducklake_inlined_data_<t>_<v>` entry, not a real materialized
    // table: no Parquet file is registered yet.
    let pre_flush_files = csv_rows(&run_standalone_sql(
        store,
        "SELECT count(*) FROM m.ducklake_data_file WHERE end_snapshot IS NULL;",
    ));
    assert_eq!(pre_flush_files, vec![vec!["0".to_string()]]);

    run_ducklake_sql(store, data_path, "DELETE FROM lake.main.t WHERE i = 3;");
    let after_delete = csv_rows(&run_ducklake_sql(
        store,
        data_path,
        "SELECT i FROM lake.main.t ORDER BY i;",
    ));
    assert_eq!(
        after_delete,
        vec![vec!["1"], vec!["2"], vec!["4"], vec!["5"]]
    );

    run_ducklake_sql(
        store,
        data_path,
        "CALL ducklake_flush_inlined_data('lake');",
    );
    let after_flush = csv_rows(&run_ducklake_sql(
        store,
        data_path,
        "SELECT * FROM lake.main.t ORDER BY i;",
    ));
    assert_eq!(
        after_flush,
        vec![
            vec!["1", "a", "1.5", "true"],
            vec!["2", "NULL", "NULL", "false"],
            vec!["4", "d", "4.5", "true"],
            vec!["5", "e", "5.5", "false"],
        ]
    );

    // Row-faithful check through the standalone surface: the `t`
    // table's inline entry is drained (the flush's `inline/*` deletes
    // landed) and exactly one live `ducklake_data_file` now backs it.
    let table_id = csv_rows(&run_standalone_sql(
        store,
        "SELECT table_id FROM m.ducklake_table WHERE table_name = 't' AND end_snapshot IS NULL;",
    ));
    assert_eq!(table_id, vec![vec!["1".to_string()]]);
    let remaining_inline_rows = csv_rows(&run_standalone_sql(
        store,
        "SELECT count(*) FROM m.ducklake_inlined_data_1_1;",
    ));
    assert_eq!(remaining_inline_rows, vec![vec!["0".to_string()]]);
    let post_flush_files = csv_rows(&run_standalone_sql(
        store,
        "SELECT count(*), sum(record_count) FROM m.ducklake_data_file WHERE end_snapshot IS NULL;",
    ));
    assert_eq!(
        post_flush_files,
        vec![vec!["1".to_string(), "5".to_string()]]
    );
}

/// Nested user-column types (`LIST`, `STRUCT`, `MAP`) create, inline, and
/// round-trip end to end. DuckLake stores a nested column as a marker
/// row (`list`/`struct`/`map`) plus child `ducklake_column` rows; moraine
/// stores those verbatim and passes the marker through its metadata
/// projection, and the Arrow IPC inline path carries the values. Read
/// back through scalar extractors so the comma-splitting `csv_rows`
/// never sees a nested value's internal commas.
#[test]
#[ignore = "needs the built DuckDB CLI and packaged Moraine extension"]
fn ducklake_inline_nested_types_round_trip_through_flush() {
    let dir = TempDir::new("inline-nested-store");
    let data_dir = TempDir::new("inline-nested-data");
    let store = dir.path();
    let data_path = data_dir.path();

    run_ducklake_sql(
        store,
        data_path,
        "CREATE TABLE lake.main.n \
         (id BIGINT, tags BIGINT[], pt STRUCT(x INTEGER, y INTEGER), mp MAP(VARCHAR, INTEGER));",
    );
    run_ducklake_sql(
        store,
        data_path,
        "INSERT INTO lake.main.n VALUES \
         (1, [10, 20, 30], {'x': 1, 'y': 2}, MAP {'a': 7}), \
         (2, [], {'x': 3, 'y': 4}, MAP {}), \
         (3, NULL, NULL, NULL);",
    );

    let extracted = "SELECT id, len(tags), tags[1], pt.x, pt.y, map_extract(mp, 'a')[1], cardinality(mp) \
                     FROM lake.main.n ORDER BY id;";
    let want = vec![
        vec!["1", "3", "10", "1", "2", "7", "1"],
        vec!["2", "0", "NULL", "3", "4", "NULL", "0"],
        vec!["3", "NULL", "NULL", "NULL", "NULL", "NULL", "NULL"],
    ];
    assert_eq!(
        csv_rows(&run_ducklake_sql(store, data_path, extracted)),
        want
    );

    // Served through the inline entry, not a materialized Parquet file.
    let pre_flush_files = csv_rows(&run_standalone_sql(
        store,
        "SELECT count(*) FROM m.ducklake_data_file WHERE end_snapshot IS NULL;",
    ));
    assert_eq!(pre_flush_files, vec![vec!["0".to_string()]]);

    // Flush transcodes the inlined nested rows through the shim's decode
    // into Parquet; the read afterward is DuckLake's Parquet reader.
    run_ducklake_sql(
        store,
        data_path,
        "CALL ducklake_flush_inlined_data('lake');",
    );
    assert_eq!(
        csv_rows(&run_ducklake_sql(store, data_path, extracted)),
        want
    );

    let remaining_inline_rows = csv_rows(&run_standalone_sql(
        store,
        "SELECT count(*) FROM m.ducklake_inlined_data_1_1;",
    ));
    assert_eq!(remaining_inline_rows, vec![vec!["0".to_string()]]);
}

/// Flushing a table that carries **inlined file-deletions** — deletes
/// against rows living in a real Parquet file, rather than against
/// inlined rows.
///
/// This is the shape `ducklake_inline_data_round_trip_through_flush`
/// above does not reach: there, every row is inlined, so a DELETE writes
/// an `inline/inline_delete` tombstone. Once an insert overflows the
/// inlining limit and lands as a Parquet file, a DELETE against it
/// records an `inline/file_delete` instead, and the flush must
/// materialize those into a real delete file and then clear them —
/// DuckLake issues an unqualified `DELETE FROM
/// ducklake_inlined_delete_<table_id>` to do it.
#[test]
#[ignore = "needs the built DuckDB CLI and packaged Moraine extension"]
fn ducklake_flush_clears_inlined_file_deletions() {
    let dir = TempDir::new("idel-flush-store");
    let data_dir = TempDir::new("idel-flush-data");
    let store = dir.path();
    let data_path = data_dir.path();

    run_ducklake_sql(store, data_path, "CREATE TABLE lake.main.t (i BIGINT);");
    // 100 rows overflows the inlining limit, so this lands as a Parquet
    // data file rather than an inlined chunk.
    run_ducklake_sql(
        store,
        data_path,
        "INSERT INTO lake.main.t SELECT range FROM range(100);",
    );
    assert_eq!(
        csv_rows(&run_standalone_sql(
            store,
            "SELECT count(*) FROM m.ducklake_data_file WHERE end_snapshot IS NULL;",
        )),
        vec![vec!["1"]],
        "the overflowing insert must land as a real data file"
    );

    // A delete against a Parquet-resident row is inlined, not written as
    // a delete file — that is what the flush below has to resolve.
    run_ducklake_sql(
        store,
        data_path,
        "DELETE FROM lake.main.t WHERE i IN (5, 7);",
    );
    assert_eq!(
        csv_rows(&run_standalone_sql(
            store,
            "SELECT count(*) FROM m.ducklake_delete_file WHERE end_snapshot IS NULL;",
        )),
        vec![vec!["0"]],
        "the delete is inlined, so no delete file exists yet"
    );

    run_ducklake_sql(
        store,
        data_path,
        "CALL ducklake_flush_inlined_data('lake');",
    );

    // The flush wrote a real delete file and cleared the inlined
    // deletions it materialized.
    assert_eq!(
        csv_rows(&run_standalone_sql(
            store,
            "SELECT count(*) FROM m.ducklake_delete_file WHERE end_snapshot IS NULL;",
        )),
        vec![vec!["1"]],
        "the flush must register a delete file for the inlined deletions"
    );

    // The rows stay deleted, and are now deleted exactly once — a
    // surviving inlined deletion alongside the delete file would be the
    // silent double-count this clearing exists to prevent.
    assert_eq!(
        csv_rows(&run_ducklake_sql(
            store,
            data_path,
            "SELECT count(*), sum(i) FROM lake.main.t;",
        )),
        vec![vec!["98", "4938"]],
        "5 and 7 stay deleted after the flush"
    );
    assert_eq!(
        csv_rows(&run_ducklake_sql(
            store,
            data_path,
            "SELECT i FROM lake.main.t WHERE i IN (5, 7);",
        )),
        Vec::<Vec<String>>::new()
    );

    // A second flush is a no-op rather than a re-run: nothing inlined is
    // left to materialize.
    run_ducklake_sql(
        store,
        data_path,
        "CALL ducklake_flush_inlined_data('lake');",
    );
    assert_eq!(
        csv_rows(&run_standalone_sql(
            store,
            "SELECT count(*) FROM m.ducklake_delete_file WHERE end_snapshot IS NULL;",
        )),
        vec![vec!["1"]],
        "a second flush must not write another delete file"
    );

    // The emptied table must still exist. DuckLake caches "this inlined
    // deletion table exists" for the life of the catalog and never
    // re-probes, so anything it runs after the flush *in the same
    // session* queries a table it believes is there. One session, flush
    // then maintenance then read — the sequence that catches an existence
    // derived from whether any deletion is currently recorded.
    let after = csv_rows(&run_ducklake_sql(
        store,
        data_path,
        "CALL ducklake_flush_inlined_data('lake'); \
         CALL ducklake_merge_adjacent_files('lake'); \
         SELECT count(*) FROM lake.main.t;",
    ));
    assert_eq!(
        after.last().expect("a count row"),
        &vec!["98".to_string()],
        "the emptied inlined-deletion table must still exist for the rest of the session"
    );
}

/// A flush output's dense start is its lowest embedded id, so a batch
/// straddling two partitions leaves one partition's file with gaps the
/// start hides, ending exactly where a dense predecessor ends. DuckLake
/// judges the two adjacent by start arithmetic and registers the merged
/// file at the first file's start, but writes every row's id into it, so
/// every row keeps its id. (The commit's refusal of a merge that would
/// renumber is pinned at the core level, where such a merge can be
/// staged directly.)
#[test]
#[ignore = "needs the built DuckDB CLI and packaged Moraine extension"]
fn ducklake_merge_of_a_straddling_flush_output_keeps_every_row_id() {
    let dir = TempDir::new("straddle-merge-store");
    let data_dir = TempDir::new("straddle-merge-data");
    let store = dir.path();
    let data_path = data_dir.path();
    // `META_DATA_PATH` is what gives moraine a data store to read the
    // files through; without it the commit's own hold has nothing to read.
    let options = format!(
        ", META_DATA_PATH '{}', DATA_INLINING_ROW_LIMIT 1000",
        data_path.display()
    );
    let options = options.as_str();

    run_ducklake_sql_with_options(
        store,
        data_path,
        options,
        "CREATE TABLE lake.main.t (k BIGINT, m BIGINT);\n\
         ALTER TABLE lake.main.t SET PARTITIONED BY (m);\n\
         INSERT INTO lake.main.t SELECT range, 5 FROM range(0, 100);\n\
         CALL ducklake_flush_inlined_data('lake');\n\
         INSERT INTO lake.main.t \
           SELECT range, CASE WHEN range % 10 = 9 THEN 6 ELSE 5 END FROM range(100, 200);\n\
         CALL ducklake_flush_inlined_data('lake');",
    );
    let live_files = "SELECT count(*) FROM m.ducklake_data_file WHERE end_snapshot IS NULL;";
    assert_eq!(
        csv_rows(&run_standalone_sql(store, live_files)),
        vec![vec!["3"]],
        "a dense file, then one file per partition for the straddling batch"
    );

    assert_eq!(
        csv_rows(&run_ducklake_sql_with_options(
            store,
            data_path,
            options,
            "SELECT files_processed, files_created FROM ducklake_merge_adjacent_files('lake');",
        )),
        vec![vec!["2", "1"]],
        "the dense file and the straddling batch's file merge within their partition"
    );

    assert_eq!(
        csv_rows(&run_standalone_sql(store, live_files)),
        vec![vec!["2"]]
    );
    assert_eq!(
        csv_rows(&run_ducklake_sql_with_options(
            store,
            data_path,
            options,
            "SELECT count(*), count(*) FILTER (WHERE rowid <> k) FROM lake.main.t;",
        )),
        vec![vec!["200", "0"]],
        "every row keeps the id it was inserted under"
    );
}

/// An update's output keeps its rows' original ids per row yet is
/// registered with a dense start at the next free id, so the file
/// inserted after it starts exactly where that start plus its row count
/// ends. DuckLake chains them into one file registered at the update's
/// start, but writes the row-id column, so every row keeps its id, with
/// the commit's hold live to refuse anything else.
#[test]
#[ignore = "needs the built DuckDB CLI and packaged Moraine extension"]
fn ducklake_merge_of_an_update_output_keeps_every_row_id() {
    let dir = TempDir::new("update-merge-store");
    let data_dir = TempDir::new("update-merge-data");
    let store = dir.path();
    let data_path = data_dir.path();
    let options = format!(
        ", META_DATA_PATH '{}', DATA_INLINING_ROW_LIMIT 0",
        data_path.display()
    );
    let options = options.as_str();

    run_ducklake_sql_with_options(
        store,
        data_path,
        options,
        "CREATE TABLE lake.main.t (k BIGINT, m BIGINT);\n\
         INSERT INTO lake.main.t SELECT range, 0 FROM range(0, 100);\n\
         UPDATE lake.main.t SET m = 1 WHERE k % 10 = 9;\n\
         INSERT INTO lake.main.t SELECT range, 0 FROM range(110, 120);",
    );
    let ids = "SELECT rowid, k FROM lake.main.t ORDER BY rowid;";
    let before = csv_rows(&run_ducklake_sql_with_options(
        store, data_path, options, ids,
    ));
    assert_eq!(before.len(), 110);
    assert_eq!(
        csv_rows(&run_standalone_sql(
            store,
            "SELECT data_file_id, row_id_start, record_count FROM m.ducklake_data_file \
             WHERE end_snapshot IS NULL ORDER BY data_file_id;",
        )),
        vec![
            vec!["0", "0", "100"],
            vec!["1", "100", "10"],
            vec!["3", "110", "10"]
        ],
        "the update's output is registered at the next free id and the later file right after it"
    );

    assert_eq!(
        csv_rows(&run_ducklake_sql_with_options(
            store,
            data_path,
            options,
            "SELECT files_processed, files_created FROM ducklake_merge_adjacent_files('lake');",
        )),
        vec![vec!["2", "1"]],
        "the update's output and the file registered after it merge"
    );

    let after = csv_rows(&run_ducklake_sql_with_options(
        store, data_path, options, ids,
    ));
    assert_eq!(
        after, before,
        "every row keeps the id it had before the merge"
    );
}

/// Rows for `count` parents' worth of data in one insert, and the number
/// of Parquet files the catalog holds afterwards. Inlining writes none.
fn data_files_after_inserting(
    store: &std::path::Path,
    data_path: &std::path::Path,
    attach_options: &str,
    rows: u64,
) -> String {
    run_ducklake_sql_with_options(
        store,
        data_path,
        attach_options,
        &format!(
            "CREATE TABLE lake.main.t (i BIGINT);\n\
             INSERT INTO lake.main.t SELECT range FROM range({rows});"
        ),
    );
    csv_rows(&run_standalone_sql(
        store,
        "SELECT count(*) FROM m.ducklake_data_file WHERE end_snapshot IS NULL;",
    ))
    .into_iter()
    .next()
    .and_then(|row| row.into_iter().next())
    .expect("a count row")
}

/// DuckLake's compiled default bounds an insert at ten rows, and moraine
/// serves no option row of its own to displace it: a small insert inlines,
/// a large one writes a file.
#[test]
#[ignore = "needs the built DuckDB CLI and packaged Moraine extension"]
fn ducklake_inlining_defaults_to_ten_rows() {
    let small = TempDir::new("limit-small-store");
    let small_data = TempDir::new("limit-small-data");
    assert_eq!(
        data_files_after_inserting(small.path(), small_data.path(), "", 5),
        "0",
        "five rows are under the default, so they inline"
    );

    let large = TempDir::new("limit-large-store");
    let large_data = TempDir::new("limit-large-data");
    assert_eq!(
        data_files_after_inserting(large.path(), large_data.path(), "", 400),
        "1",
        "four hundred are over it, so they land as a data file"
    );
}

/// `ATTACH ... (DATA_INLINING_ROW_LIMIT n)` raises the limit.
///
/// DuckLake resolves the limit from its config options first and only
/// falls back to the setting and its compiled default, and an ATTACH
/// option and a `ducklake_metadata` row land in the same map — so any row
/// moraine serves for this key silently outranks what the attach asked
/// for. Serving none is what keeps the option meaningful.
#[test]
#[ignore = "needs the built DuckDB CLI and packaged Moraine extension"]
fn ducklake_attach_option_raises_the_inlining_row_limit() {
    let dir = TempDir::new("limit-attach-store");
    let data_dir = TempDir::new("limit-attach-data");
    assert_eq!(
        data_files_after_inserting(
            dir.path(),
            data_dir.path(),
            ", DATA_INLINING_ROW_LIMIT 1000",
            400
        ),
        "0",
        "the attach option must take effect, so 400 rows inline"
    );
}

/// `SET ducklake_default_data_inlining_row_limit` raises it too — the
/// same shadowing question, reached through DuckDB's setting rather than
/// through an ATTACH option.
#[test]
#[ignore = "needs the built DuckDB CLI and packaged Moraine extension"]
fn ducklake_session_setting_raises_the_inlining_row_limit() {
    let dir = TempDir::new("limit-setting-store");
    let data_dir = TempDir::new("limit-setting-data");
    let store = dir.path();
    let data_path = data_dir.path();

    run_ducklake_sql(
        store,
        data_path,
        "SET ducklake_default_data_inlining_row_limit = 1000;\n\
         CREATE TABLE lake.main.t (i BIGINT);\n\
         INSERT INTO lake.main.t SELECT range FROM range(400);",
    );
    assert_eq!(
        csv_rows(&run_standalone_sql(
            store,
            "SELECT count(*) FROM m.ducklake_data_file WHERE end_snapshot IS NULL;",
        )),
        vec![vec!["0"]],
        "the session setting must take effect, so 400 rows inline"
    );
}

/// A stored option raises the limit as well, which is the durable form of
/// the two knobs above: `set_option` records a `ducklake_metadata` row,
/// and a stored row is what DuckLake resolves before either of them.
#[test]
#[ignore = "needs the built DuckDB CLI and packaged Moraine extension"]
fn ducklake_stored_option_raises_the_inlining_row_limit() {
    let dir = TempDir::new("limit-stored-store");
    let data_dir = TempDir::new("limit-stored-data");
    let store = dir.path();
    let data_path = data_dir.path();

    run_ducklake_sql(
        store,
        data_path,
        "CALL lake.set_option('data_inlining_row_limit', 1000);",
    );
    run_ducklake_sql(
        store,
        data_path,
        "CREATE TABLE lake.main.t (i BIGINT);\n\
         INSERT INTO lake.main.t SELECT range FROM range(400);",
    );
    assert_eq!(
        csv_rows(&run_standalone_sql(
            store,
            "SELECT count(*) FROM m.ducklake_data_file WHERE end_snapshot IS NULL;",
        )),
        vec![vec!["0"]],
        "the stored option must take effect, so 400 rows inline"
    );
    assert_eq!(
        csv_rows(&run_ducklake_sql(
            store,
            data_path,
            "SELECT count(*) FROM lake.main.t;",
        )),
        vec![vec!["400"]]
    );
}

/// A single-row delete reads each inline body once, as its predicate scan does.
#[test]
#[ignore = "needs the built DuckDB CLI and packaged Moraine extension"]
fn deleting_one_inlined_row_costs_one_pass_over_the_table() {
    use std::fmt::Write;
    let dir = TempDir::new("inline-delete-cost");
    let data_dir = TempDir::new("inline-delete-cost-data");
    let store = dir.path();
    let data_path = data_dir.path();
    let mut setup = String::from("CREATE TABLE lake.main.t (i BIGINT);\n");
    for chunk in 0..40 {
        writeln!(setup, "INSERT INTO lake.main.t VALUES ({chunk});").unwrap();
    }
    run_ducklake_sql(store, data_path, &setup);

    let bodies = |statement: &str| -> u64 {
        let output = run_session_with_env(
            &Attach::Moraine {
                store_dir: store,
                data_path,
                options: "",
                read_only: false,
            },
            &format!(
                "CALL enable_logging(level => 'debug', storage => 'memory');
                {statement}
                SELECT 'bodies', count(*) FROM duckdb_logs WHERE type='moraine'
                AND message LIKE '%reading inline chunk body%';"
            ),
            &[("MORAINE_LOG", "debug")],
        );
        assert!(output.status.success(), "{}", combined_output(&output));
        csv_rows(&combined_output(&output))
            .iter()
            .find(|row| row[0] == "bodies")
            .expect("body tally")[1]
            .parse()
            .expect("numeric tally")
    };
    let scanned = bodies("SELECT count(*) FROM lake.main.t WHERE i = 39;");
    let deleted = bodies("DELETE FROM lake.main.t WHERE i = 0;");
    assert_eq!(scanned, 40, "each of the forty chunk bodies is read once");
    assert_eq!(
        deleted, scanned,
        "the delete sink must not reread inline bodies"
    );
}

/// Reading a table costs no inlined schema it does not decode against.
///
/// Every table carries a registered inlined table from `CREATE TABLE`
/// onwards, and DuckLake scans each registered schema version on every
/// read of the base table. Reading the schema list per version turns that
/// into one whole-list scan per version; the list is only needed to decode
/// a body, so a version holding no inlined row must not read it at all.
#[test]
#[ignore = "needs the built DuckDB CLI and packaged Moraine extension"]
fn reading_a_table_costs_no_inlined_schema_it_does_not_decode_against() {
    let lookups_over_versions = |added_columns: usize| -> u64 {
        let dir = TempDir::new("inline-schema-cost");
        let data_dir = TempDir::new("inline-schema-cost-data");
        let store = dir.path();
        let data_path = data_dir.path();

        let alters = (0..added_columns)
            .map(|column| format!("ALTER TABLE lake.main.t ADD COLUMN c{column} BIGINT;"))
            .collect::<Vec<_>>()
            .join("\n");
        run_ducklake_sql(
            store,
            data_path,
            &format!(
                "CREATE TABLE lake.main.t (i BIGINT);\nINSERT INTO lake.main.t VALUES (1);\n{alters}"
            ),
        );

        // As in `deleting_one_inlined_row_costs_one_pass_over_the_table`:
        // the counters belong to the attach, so both tallies and the
        // statement between them share one session.
        let tally = "SELECT metadata_hits + metadata_misses + block_hits + block_misses \
                       FROM moraine_cache_tally('lake');";
        let rows = csv_rows(&run_ducklake_sql(
            store,
            data_path,
            &format!("{tally}\nSELECT i FROM lake.main.t;\n{tally}"),
        ));
        let read = |row: &Vec<String>| row[0].parse::<u64>().expect("a tally is a number");
        read(rows.last().expect("a closing tally")) - read(rows.first().expect("an opening tally"))
    };

    // One version against thirteen. The single inlined row lives in the
    // first, so the other twelve decode nothing and must cost no schema
    // read — leaving the growth in the scans DuckLake itself performs.
    let one_version = lookups_over_versions(0);
    let many_versions = lookups_over_versions(12);
    let budget = one_version * 43 / 10;
    assert!(
        many_versions <= budget,
        "thirteen schema versions cost {many_versions} lookups against a budget of {budget} \
         (one version costs {one_version}): each version is re-reading the whole schema list \
         to decode nothing"
    );
}

/// A schema-evolved table's read costs each version its own rows, not the
/// whole table again.
///
/// DuckLake reads every registered `ducklake_inlined_data_<t>_<v>` on
/// every scan of the base table, so a table evolved through V versions is
/// read V times per statement. Each of those reads must haul only its own
/// version's chunks: an unscoped scan turns V versions into V whole-table
/// materializations, and the read cost grows with V twice over. Both
/// tables live in one lake so commit depth — which prices every lookup —
/// cancels out of the comparison.
#[test]
#[ignore = "needs the built DuckDB CLI and packaged Moraine extension"]
fn an_evolved_tables_read_hauls_each_version_once() {
    let dir = TempDir::new("inline-version-cost");
    let data_dir = TempDir::new("inline-version-cost-data");
    let store = dir.path();
    let data_path = data_dir.path();

    // The same twelve rows twice: `plain` under one schema version,
    // `evolved` spread across thirteen, commits interleaved.
    let setup: String = std::iter::once(
        "CREATE TABLE lake.main.plain (i BIGINT);\nCREATE TABLE lake.main.evolved (i BIGINT);"
            .to_string(),
    )
    .chain((1..=12).map(|row| {
        format!(
            "INSERT INTO lake.main.plain VALUES ({row});\n\
             INSERT INTO lake.main.evolved (i) VALUES ({row});\n\
             ALTER TABLE lake.main.evolved ADD COLUMN c{row} BIGINT;"
        )
    }))
    .collect::<Vec<_>>()
    .join("\n");
    run_ducklake_sql(store, data_path, &setup);

    // As in `deleting_one_inlined_row_costs_one_pass_over_the_table`: the
    // counters belong to the attach, so each tally pair and the statement
    // between them share one session.
    let lookups = |table: &str| -> u64 {
        let tally = "SELECT metadata_hits + metadata_misses + block_hits + block_misses \
                       FROM moraine_cache_tally('lake');";
        let rows = csv_rows(&run_ducklake_sql(
            store,
            data_path,
            &format!("{tally}\nSELECT count(i) FROM lake.main.{table};\n{tally}"),
        ));
        let read = |row: &Vec<String>| row[0].parse::<u64>().expect("a tally is a number");
        read(rows.last().expect("a closing tally")) - read(rows.first().expect("an opening tally"))
    };

    let plain = lookups("plain");
    let evolved = lookups("evolved");
    let budget = plain * 8;
    assert!(
        evolved <= budget,
        "the evolved table cost {evolved} lookups against a budget of {budget} (the plain one \
         costs {plain}): each version's read is materializing the whole table instead of its \
         own rows"
    );
}

/// A flush deregisters the inlined table it emptied, and the name keeps
/// resolving anyway. DuckLake caches a table's inlined-table list under
/// its schema version for the life of an attach, and a flush does not
/// move that version, so a session that read the list before the flush
/// goes on naming a table the flush dropped; answering with an empty
/// scan is what keeps its next read from failing to bind. A session that
/// reads the list after the flush never sees the version at all, so the
/// retained schema costs no scan.
#[test]
#[ignore = "needs the built DuckDB CLI and packaged Moraine extension"]
fn a_flushed_inline_table_deregisters_but_still_resolves() {
    let dir = TempDir::new("inline-deregistered-store");
    let data_dir = TempDir::new("inline-deregistered-data");
    let store = dir.path();
    let data_path = data_dir.path();

    // An ALTER between inserts mints a second inlined table, which is
    // what makes the first superseded — and a superseded, emptied table
    // is exactly what the flush's cleanup drops.
    run_ducklake_sql(
        store,
        data_path,
        "CREATE TABLE lake.main.t (i BIGINT);\n\
         INSERT INTO lake.main.t VALUES (1);\n\
         ALTER TABLE lake.main.t ADD COLUMN s VARCHAR;\n\
         INSERT INTO lake.main.t VALUES (2, 'b');",
    );

    let registered = |label: &str| -> Vec<(String, String)> {
        csv_rows(&run_standalone_sql(
            store,
            "SELECT table_id, schema_version FROM m.ducklake_inlined_data_tables \
             ORDER BY schema_version;",
        ))
        .into_iter()
        .map(|row| {
            let mut cells = row.into_iter();
            let table_id = cells.next().unwrap_or_else(|| panic!("{label}: table_id"));
            let version = cells.next().unwrap_or_else(|| panic!("{label}: version"));
            (table_id, version)
        })
        .collect()
    };

    let before = registered("before the flush");
    assert!(
        before.len() >= 2,
        "the ALTER must have minted a second inlined table, got {before:?}"
    );
    let (table_id, superseded) = before[0].clone();

    run_ducklake_sql(
        store,
        data_path,
        "CALL ducklake_flush_inlined_data('lake');",
    );

    let after = registered("after the flush");
    assert!(
        !after.iter().any(|(_, version)| *version == superseded),
        "the flushed version must leave ducklake_inlined_data_tables, got {after:?}"
    );

    // The bind a pre-flush session still issues. Its rows are in the
    // file the flush wrote, so an empty answer is the correct one.
    let scan = csv_rows(&run_standalone_sql(
        store,
        &format!("SELECT count(*) FROM m.ducklake_inlined_data_{table_id}_{superseded};"),
    ));
    assert_eq!(scan, vec![vec!["0".to_string()]]);

    // And the table itself still reads whole, through the flushed file.
    let rows = csv_rows(&run_ducklake_sql(
        store,
        data_path,
        "SELECT i, s FROM lake.main.t ORDER BY i;",
    ));
    assert_eq!(rows, vec![vec!["1", "NULL"], vec!["2", "b"]]);
}

/// Deregistered duplicate and distinct schema versions still bind after
/// flushing, and the surviving table retains every row.
#[test]
#[ignore = "needs the built DuckDB CLI and packaged Moraine extension"]
fn a_flushed_duplicate_schema_collapses_and_still_binds() {
    /// The floor at which a schema recorded as a reference is legible.
    const SCHEMA_REFERENCE_FORMAT: u64 = 7;

    let dir = TempDir::new("inline-collapse-store");
    let data_dir = TempDir::new("inline-collapse-data");
    let store = dir.path();
    let data_path = data_dir.path();

    run_ducklake_sql(
        store,
        data_path,
        "CREATE TABLE lake.main.t (i BIGINT);\n\
         INSERT INTO lake.main.t VALUES (1);\n\
         ALTER TABLE lake.main.t ADD COLUMN c BIGINT;\n\
         INSERT INTO lake.main.t VALUES (2, 20);\n\
         ALTER TABLE lake.main.t DROP COLUMN c;\n\
         INSERT INTO lake.main.t VALUES (3);",
    );

    let registered = || -> Vec<(String, String)> {
        csv_rows(&run_standalone_sql(
            store,
            "SELECT table_id, schema_version FROM m.ducklake_inlined_data_tables \
             ORDER BY schema_version;",
        ))
        .into_iter()
        .map(|row| (row[0].clone(), row[1].clone()))
        .collect()
    };
    let format = |label: &str| -> u64 {
        let rows = csv_rows(&run_ducklake_sql(
            store,
            data_path,
            "SELECT from_format FROM moraine_raise_format('lake', dry_run := true);",
        ));
        rows.first().unwrap_or_else(|| panic!("{label}: a row"))[0]
            .parse()
            .expect("a format is a number")
    };

    let before = registered();
    assert_eq!(
        before.len(),
        3,
        "each column change mints an inlined table, got {before:?}"
    );
    let (table_id, first) = before[0].clone();
    let (_, middle) = before[1].clone();

    run_ducklake_sql(
        store,
        data_path,
        "CALL ducklake_flush_inlined_data('lake');",
    );

    let after = registered();
    assert_eq!(
        after.len(),
        1,
        "the two superseded versions must leave the registry, got {after:?}"
    );

    // The format required at attach already includes schema references.
    let after_format = format("after the flush");
    assert!(
        after_format >= SCHEMA_REFERENCE_FORMAT,
        "a collapsed schema must be fenced off from binaries that cannot read it, \
         got {after_format}"
    );

    // Both deregistered versions still bind and scan empty: the first
    // through its reference to the surviving version's bytes, the middle
    // — whose columns are its own — through the bytes it kept.
    for version in [&first, &middle] {
        let scan = csv_rows(&run_standalone_sql(
            store,
            &format!("SELECT count(*) FROM m.ducklake_inlined_data_{table_id}_{version};"),
        ));
        assert_eq!(scan, vec![vec!["0".to_string()]], "version {version}");
    }

    let rows = csv_rows(&run_ducklake_sql(
        store,
        data_path,
        "SELECT i FROM lake.main.t ORDER BY i;",
    ));
    assert_eq!(rows, vec![vec!["1"], vec!["2"], vec!["3"]]);
}

/// DuckLake preserves a row's own id through an UPDATE and mints fresh ids
/// only for the rest, so one re-inlined chunk can carry non-contiguous ids.
/// A chunk records just its first id and a count, so its rows must be split
/// into contiguous runs — otherwise every row after the first is relabelled
/// with an id another row already owns. Regression.
#[test]
#[ignore = "needs the built DuckDB CLI and packaged Moraine extension"]
fn an_update_re_inlining_scattered_rows_keeps_each_rows_own_id() {
    let dir = TempDir::new("inline-scattered-store");
    let data_dir = TempDir::new("inline-scattered-data");
    let store = dir.path();
    let data_path = data_dir.path();

    run_ducklake_sql(
        store,
        data_path,
        "CREATE TABLE lake.main.t (a BIGINT, b VARCHAR);",
    );
    run_ducklake_sql(
        store,
        data_path,
        "INSERT INTO lake.main.t SELECT i, 'v0' FROM range(10) t(i);",
    );
    // Flush first, so the UPDATE below re-inlines rows that already own
    // file-assigned ids rather than minting a dense run of fresh ones.
    run_ducklake_sql(
        store,
        data_path,
        "CALL ducklake_flush_inlined_data('lake');",
    );
    // One statement, so all three land in one chunk with scattered ids.
    run_ducklake_sql(
        store,
        data_path,
        "UPDATE lake.main.t SET b = 'v1' WHERE a IN (1, 4, 7);",
    );

    let rows = run_ducklake_sql(
        store,
        data_path,
        "SELECT a, rowid FROM lake.main.t WHERE b = 'v1' ORDER BY a;",
    );
    assert_eq!(
        csv_rows(&rows),
        vec![
            vec!["1".to_string(), "1".to_string()],
            vec!["4".to_string(), "4".to_string()],
            vec!["7".to_string(), "7".to_string()],
        ],
        "a re-inlined row was relabelled by its chunk's dense range"
    );
}

/// A flush of an inlined table larger than one scan window: the shim
/// serves the rows a window at a time, so what lands in Parquet must be
/// every row, with each row's user columns still its own, and the flush's
/// own `DELETE` must resolve rowids the later windows handed out.
#[test]
#[ignore = "needs the built DuckDB CLI and packaged Moraine extension"]
fn ducklake_inline_flush_spans_several_scan_windows() {
    let dir = TempDir::new("inline-window-store");
    let data_dir = TempDir::new("inline-window-data");
    let store = dir.path();
    let data_path = data_dir.path();
    // Two and a half windows of 8 * STANDARD_VECTOR_SIZE rows, inlined by
    // one statement under a raised limit.
    let options = ", DATA_INLINING_ROW_LIMIT 100000";
    let rows = 40_000;

    run_ducklake_sql_with_options(
        store,
        data_path,
        options,
        "CREATE TABLE lake.main.t (i BIGINT, s VARCHAR);",
    );
    run_ducklake_sql_with_options(
        store,
        data_path,
        options,
        &format!("INSERT INTO lake.main.t SELECT i, 'v' || i FROM range({rows}) t(i);"),
    );
    let inline_files = csv_rows(&run_standalone_sql(
        store,
        "SELECT count(*) FROM m.ducklake_data_file WHERE end_snapshot IS NULL;",
    ));
    assert_eq!(
        inline_files,
        vec![vec!["0".to_string()]],
        "the whole insert must inline, or the flush has nothing to window"
    );

    // Deleted rows tombstone inline rows the flush's windows walk past.
    run_ducklake_sql_with_options(
        store,
        data_path,
        options,
        "DELETE FROM lake.main.t WHERE i % 10000 = 0;",
    );
    run_ducklake_sql_with_options(
        store,
        data_path,
        options,
        "CALL ducklake_flush_inlined_data('lake');",
    );

    let after_flush = csv_rows(&run_ducklake_sql_with_options(
        store,
        data_path,
        options,
        "SELECT count(*), sum(i), count(*) FILTER (WHERE s <> 'v' || i) FROM lake.main.t;",
    ));
    let kept = rows - 4;
    let expected_sum = (0..rows).filter(|i| i % 10000 != 0).sum::<i64>();
    assert_eq!(
        after_flush,
        vec![vec![
            kept.to_string(),
            expected_sum.to_string(),
            "0".to_string()
        ]],
        "every surviving row must arrive once, carrying its own values"
    );

    // The flush drained the inline entry and wrote the rows as files.
    let remaining_inline_rows = csv_rows(&run_standalone_sql(
        store,
        "SELECT count(*) FROM m.ducklake_inlined_data_1_1;",
    ));
    assert_eq!(remaining_inline_rows, vec![vec!["0".to_string()]]);
    let post_flush_files = csv_rows(&run_standalone_sql(
        store,
        "SELECT count(*) FROM m.ducklake_data_file WHERE end_snapshot IS NULL;",
    ));
    assert_ne!(post_flush_files, vec![vec!["0".to_string()]]);
}

/// An inline write into a table whose current version is deregistered
/// registers a fresh version, as DuckLake mints one, and the rows drain at
/// the next flush. The retained record of the old version keeps its name
/// resolving.
#[test]
#[ignore = "needs the built DuckDB CLI and packaged Moraine extension"]
fn writing_under_a_deregistered_inlined_table_registers_it_again() {
    let dir = TempDir::new("inline-reregister");
    let data_dir = TempDir::new("inline-reregister-data");
    let store = dir.path();
    let data_path = data_dir.path();

    run_ducklake_sql(
        store,
        data_path,
        "CREATE TABLE lake.main.t (i BIGINT);\nINSERT INTO lake.main.t VALUES (1), (2);",
    );
    let registered = csv_rows(&run_standalone_sql(
        store,
        "SELECT table_name FROM m.ducklake_inlined_data_tables;",
    ));
    assert_eq!(
        registered,
        vec![vec!["ducklake_inlined_data_1_1".to_string()]]
    );

    // Emptied first, so deregistering it is the flush cleanup's ordinary
    // outcome rather than the stranding an attach undoes.
    run_ducklake_sql(
        store,
        data_path,
        "CALL ducklake_flush_inlined_data('lake');",
    );
    deregister_inline_table(store, 1, 1);
    let after_drop = csv_rows(&run_standalone_sql(
        store,
        "SELECT count(*) FROM m.ducklake_inlined_data_tables;",
    ));
    assert_eq!(after_drop, vec![vec!["0".to_string()]]);

    // The version still resolves its columns, which is what makes the
    // retained record the wrong answer to "does this exist?".
    let still_binds = csv_rows(&run_standalone_sql(
        store,
        "SELECT count(*) FROM m.ducklake_inlined_data_1_1;",
    ));
    assert_eq!(still_binds, vec![vec!["0".to_string()]]);

    run_ducklake_sql(store, data_path, "INSERT INTO lake.main.t VALUES (3);");
    let after_write = csv_rows(&run_standalone_sql(
        store,
        "SELECT table_name, schema_version FROM m.ducklake_inlined_data_tables;",
    ));
    assert_eq!(
        after_write,
        vec![vec![
            "ducklake_inlined_data_1_2".to_string(),
            "2".to_string()
        ]],
        "the write registers a fresh version, so a flush enumerates it"
    );

    // Rows written under the re-registered version reach a data file.
    run_ducklake_sql(
        store,
        data_path,
        "CALL ducklake_flush_inlined_data('lake');",
    );
    let flushed = csv_rows(&run_standalone_sql(
        store,
        "SELECT count(*), sum(record_count) FROM m.ducklake_data_file WHERE end_snapshot IS NULL;",
    ));
    assert_eq!(flushed, vec![vec!["2".to_string(), "3".to_string()]]);
    let read_back = csv_rows(&run_ducklake_sql(
        store,
        data_path,
        "SELECT count(*), sum(i) FROM lake.main.t;",
    ));
    assert_eq!(read_back, vec![vec!["3".to_string(), "6".to_string()]]);
}

/// A version deregistered while its rows were still live is re-registered
/// by the next read-write attach, so the next flush drains what was
/// stranded under it. A read-only attach repairs nothing.
#[test]
#[ignore = "needs the built DuckDB CLI and packaged Moraine extension"]
fn attaching_re_registers_a_deregistered_inlined_table_that_still_holds_rows() {
    let dir = TempDir::new("inline-stranded");
    let data_dir = TempDir::new("inline-stranded-data");
    let store = dir.path();
    let data_path = data_dir.path();

    run_ducklake_sql(
        store,
        data_path,
        "CREATE TABLE lake.main.t (i BIGINT);\nINSERT INTO lake.main.t VALUES (1), (2);",
    );

    // The stranding: the version leaves the registry with its rows still
    // under it, so no later flush enumerates it and nothing re-creates it.
    deregister_inline_table(store, 1, 1);

    let read_only = csv_rows(&run_standalone_read_only_sql(
        store,
        "SELECT count(*) FROM m.ducklake_inlined_data_tables;",
    ));
    assert_eq!(
        read_only,
        vec![vec!["0".to_string()]],
        "a read-only attach opens no writer, so it repairs nothing"
    );

    // The attach that repairs says so, and the repair is durable: a later
    // attach finds the version listed and nothing left to re-register.
    let repair_log = csv_rows(&run_standalone_sql(
        store,
        "SELECT count(*) FROM duckdb_logs WHERE type = 'moraine' \
         AND message LIKE '%re-registered 1 inlined table(s)%';",
    ));
    assert_eq!(
        repair_log,
        vec![vec!["1"]],
        "the read-write attach reports what it re-registered"
    );
    let repaired = csv_rows(&run_standalone_sql(
        store,
        "SELECT table_name, schema_version FROM m.ducklake_inlined_data_tables;",
    ));
    assert_eq!(
        repaired,
        vec![vec![
            "ducklake_inlined_data_1_1".to_string(),
            "1".to_string()
        ]],
        "the version its rows sit under is listed again"
    );

    run_ducklake_sql(
        store,
        data_path,
        "CALL ducklake_flush_inlined_data('lake');",
    );
    let flushed = csv_rows(&run_standalone_sql(
        store,
        "SELECT count(*), sum(record_count) FROM m.ducklake_data_file WHERE end_snapshot IS NULL;",
    ));
    assert_eq!(
        flushed,
        vec![vec!["1".to_string(), "2".to_string()]],
        "the stranded rows reach a data file"
    );
    let read_back = csv_rows(&run_ducklake_sql(
        store,
        data_path,
        "SELECT count(*), sum(i) FROM lake.main.t;",
    ));
    assert_eq!(read_back, vec![vec!["2".to_string(), "3".to_string()]]);
}
