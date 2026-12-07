# Patched DuckLake scoped reads, cleanup, and ordered copies

This directory carries the downstream DuckLake patches bundled with Moraine.
`source-pins` pairs each supported DuckDB release with an exact DuckLake commit.
The source is selected independently of stock DuckLake so the bundle can use
the typed metadata-manager interfaces introduced with REST. DuckDB remains
pinned to a published release; loading stock DuckLake before Moraine is refused.

The patches below apply directly to that source in file-name order. DuckDB's
patches for its stock DuckLake revision are not applied to this different
revision. The build and wire-contract tests validate the resulting pair.

1. `0012-perf-scope-table-statistics-reads.patch` lets a metadata manager
   declare that a lookup of one table's statistics loads that table alone, which
   DuckLake then asks for through its table-scoped statistics read. Other
   backends keep loading every table.

2. `0013-feat-authorize-orphan-deletion-before-removing-files.patch` adds an
   optional metadata-manager hook immediately before orphan deletion. Moraine
   commits deletion reservations against a fresh catalog view and returns the
   approved subset. The function deletes and reports only that subset. Dry runs
   create no reservations; other metadata backends retain their existing policy.

3. `0014-fix-ordered-copy-for-duckdb-2.0.patch` ports DuckDB's ordered-copy
   compatibility fix to the selected source. DuckDB carries it in its own
   patch series for stock DuckLake; DuckLake's history does not have it yet.
   Sorted writes preserve order through the logical copy operator instead of
   assuming the physical plan is a `PhysicalCopyToFile`; DuckDB can select its
   batch writer. The sorting and compaction integration tests cover the
   resulting plan.

The series is applied in one `git apply` invocation rather than one per file.

The series is pinned to the explicit DuckLake revision paired with each
supported DuckDB release in `source-pins`. The patched DuckLake is built
alongside moraine and linked into its loadable, so `LOAD moraine` registers both
and no separate DuckLake extension is installed or loaded.

Every hunk carries context, so `git apply` locates it by content in each
pinned source rather than by line number, and a hunk whose region moved fails
the apply instead of landing somewhere the result still compiles. Blank
context lines are written without their trailing space, which `git apply`
reads as the blank line it is.

The source mapping lives in `source-pins`. Each entry binds one DuckDB release
to the upstream DuckLake commit the bundle uses, and a release's build
cannot fetch its DuckLake without one. `cargo xtask bump-duckdb` writes the
new release's entry from DuckDB's stock selection; a typed-adapter bump
then selects and validates its source explicitly. `check-pins` requires one
immutable source per supported release.
Neither reads that source: `cargo xtask check-patch-pins` applies the series
to every one of them and names the release whose source rejects it, which
`cargo xtask e2e` also runs before building. Only the primary pin is built
locally, so without it a hunk the other sources have moved out from under
would first surface in that release's CI build.

## Build

`ducklake.cmake` is included by the repository's `extension_config.cmake`, so
every moraine build carries the series. Without `DUCKLAKE_PATCH_SOURCE` it
fetches the DuckLake commit `source-pins` names for the DuckDB being built
and applies the patches, which is how the release and community pipelines
build. `cargo xtask e2e` instead prepares a checkout under
`target/patched-ducklake/` first: it fetches the pinned DuckLake and vcpkg
revisions, applies the series and verifies the checkout's complete diff
byte-for-byte, and passes the checkout in. Either way DuckLake's `roaring`
dependency resolves through vcpkg (`vcpkg.json` at the repository root
declares it).

The build workflows run a row-ID statistics and positional-delete smoke
against what they build, in the container that built it
(`cargo xtask validate-release-artifact`).

## Load in DuckDB

A locally built artifact is unsigned, so start DuckDB with `-unsigned`. One
load registers DuckLake and moraine:

```sh
build/release/duckdb -unsigned
```

```sql
LOAD 'build/release/extension/moraine/moraine.duckdb_extension';

ATTACH 'ducklake:moraine:s3://bucket/catalog' AS lake (
    DATA_PATH 's3://bucket/data/',
    READ_ONLY
);
```

A `LOAD ducklake` afterward is a no-op: the bundled DuckLake is recorded as
the loaded `ducklake` extension, reporting its source revision through
`duckdb_extensions()`. Loading stock DuckLake *before* moraine is refused,
since it lacks the series and would collide with the bundle. The CLI and the
artifact must match on DuckDB version.

## Index-assisted read

Every lookup function returns the `row_id` of each row holding the key,
once, wherever its live copy sits. Join the lookup directly to the DuckLake
table on the row id:

```sql
SELECT data.*
FROM lake.main.items AS data
JOIN moraine_index_in(
    'lake', 'main', 'items', 'by_external_key',
    ['key-a', 'key-b']
) AS hits
  ON data.rowid = hits.row_id;
```

The same shape works with `moraine_index_lookup`, `moraine_index_range`, and
`moraine_index_nulls`. The Moraine extension replaces the table's scan beneath
the join with its own located scan, which reads the named rows from the files
and inlined tables holding them and evaluates the scan's filters itself, so the
read touches only the files holding the rows. An ordinary predicate an index
answers plans the same way, with no join in the query; a `DELETE` it answers in
full runs as a positional delete with no scan when the index is certified or
every entry came from moraine's own reads. Inside a transaction that has
inserted rows, the located scan serves the committed rows and the transaction's
inlined ones, under an UPDATE or DELETE as well; once the transaction has
written a file for the table, a read joins DuckLake's scan over those files and
a mutation keeps DuckLake's scan. Where the located scan cannot serve a query —
a projection of part of a struct, a column of a type it cannot decode — the plan
runs as written.

The same condition locates rows for DML — `DELETE … USING` and
`UPDATE … FROM` — and inside an `EXISTS` probe:

```sql
DELETE FROM lake.main.items
USING moraine_index_lookup(
    'lake', 'main', 'items', 'by_external_key', 'key-a'
) AS hits
WHERE items.rowid = hits.row_id;
```

## Release

There is no separate DuckLake release. The moraine release workflow builds
the bundle for the version in `.github/duckdb-versions` on the four native
platforms, each build running the row-ID statistics and positional-delete
smoke (`release-smoke.sql`) against itself, through
`cargo xtask validate-release-artifact`.

Differential tests explicitly create the reference catalog at format 1.0,
matching Moraine's default. Upstream's default format is 2.0-dev1 and includes
snapshot-tag and expiry semantics outside this migration.
