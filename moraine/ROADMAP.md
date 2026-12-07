# Roadmap

Moraine 0.10 targets DuckDB 2.0.1. Completed items below include unreleased
work on the current branch.

## Next

- [ ] Update the community extension to the current release. The
  [initial listing](https://github.com/duckdb/community-extensions/pull/3667)
  is merged, but the upstream descriptor still pins 0.9.2.
- [ ] Unify index creation around bounded, resumable staged builds,
  retaining per-commit entry and byte protections and removing the explicit
  staged-mode switch. Build online by default, with an option to block
  writes to the target table while its reads and operations on other tables
  continue.
- [ ] Windows builds. The extension is built and proven for Linux and macOS
  on x86-64 and arm64; Windows is unverified.

## Done

### Catalog

- [x] DuckLake catalog state on SlateDB: snapshots, schemas, tables, views,
  data-file metadata ([storage format](docs/rfcs/0001-storage-format.md)).
- [x] Atomic, multi-statement, cross-table transactions with DuckLake's
  conflict rules; lost races surface as conflicts for DuckLake's retry
  ([commit protocol](docs/rfcs/0003-commit-protocol.md)).
- [x] Time travel to any snapshot and the change data feed between
  snapshots, verified differentially against a stock DuckLake catalog.
- [x] Schema evolution (`ADD`, `RENAME`, `DROP COLUMN`, `ALTER COLUMN … TYPE`)
  over inlined and flushed data; every DuckLake scalar and nested type,
  `VARIANT` included; column and name mapping for externally written
  Parquet; macros; tags and comments; catalog options
  ([DuckLake feature mapping](docs/rfcs/0005-ducklake-feature-mapping.md)).
- [x] Partitioning with pruned reads, sort orders, and table, column, and
  per-file statistics.
- [x] Data inlining, on by default, with flush to Parquet
  ([data inlining](docs/rfcs/0004-data-inlining.md)).
- [x] Data-file encryption: `ENCRYPTED` lakes with per-file keys held in the
  catalog.

### Indexes

- [x] Ordered, optionally unique indexes over table columns, maintained in
  the same commit as the rows; `CREATE INDEX` and `DROP INDEX` from DuckDB;
  equality, `IN`, range, and `IS NULL` lookups chosen by the planner; staged
  builds for large tables and read-only verification
  ([equality and range indexes](docs/rfcs/0009-equality-indexes.md)).
- [x] Index additions and removals derived from actual rows during commit,
  with uniqueness enforced atomically across closure, grouped, and request
  commits; no caller-supplied index entries or separate certification step.
- [x] Indexed `UPDATE` and `DELETE` inside writing transactions, including
  locally inserted rows; scan-free `DELETE` by complete key sets.

### DuckDB extension

- [x] Moraine as DuckLake's catalog through a DuckDB `StorageExtension`, with
      the full DuckLake SQL surface
      ([extension surface](docs/rfcs/0006-extension-surface.md)).
- [x] Read-write and read-only attaches; a reader never fences the writer;
  checkpoint-pinned readers for strictly read-only credentials.
- [x] Query interruption: Ctrl-C aborts a blocked read, and a submitted
  commit completes and reports its outcome.
- [x] DuckLake bundled with the extension and loaded by the same `LOAD` command.
- [x] Typed metadata reads and replayable commit requests, including DDL.
  The metadata tables remain queryable but reject direct SQL writes.

### Operations

- [x] DuckLake's compaction, rewrite, snapshot expiry, and file cleanup, with
  row ids and pre-operation time travel preserved; a scheduled in-writer
  maintenance pass that also removes orphaned index entries, statistics,
  inline rows, and row summaries ([maintenance](docs/rfcs/0010-maintenance.md)).
- [x] Explicit, resumable, one-way on-disk format migration; the DuckLake
  catalog version raised on request.
- [x] Crash recovery: every state-changing path is one atomic batch or a
  resumable sequence ([crash recovery](docs/rfcs/0008-crash-recovery.md)).
- [x] Orphan deletion ordered against file publication: cleanup durably
  reserves paths before deleting objects, so a concurrent writer cannot
  publish a file being removed
  ([safe orphan cleanup](docs/rfcs/0013-safe-orphan-cleanup.md)).
- [x] Persisted maintenance progress by kind, with shared scheduling rules
  and coverage that cannot advance past the boundary a pass examined
  ([maintenance progress](docs/rfcs/0014-maintenance-progress.md)).

### Performance

- [x] Remove DuckLake metadata SQL from the commit path. The typed route
  avoids its parsing, binding, and planning overhead; the measured S3
  commit now spends nearly all its time waiting for the durable PUT
  ([commit timing](docs/benchmarks.md#commit-timing)).
- [x] The write-ahead log on an object store of its own, so a commit's one
  PUT can land on S3 Express One Zone while the catalog stays on standard
  storage; `moraine_move_wal` moves an existing lake's log either way.
- [x] Attach-tunable flush cadence; group commit, so concurrent commits
  share one flush.
- [x] One block cache per process with a disk tier and metadata protected in
  memory; row summaries published beside data files so pruning skips
  Parquet footers
  ([read path](docs/rfcs/0007-read-path-and-caching.md)).
- [x] Commit-served projections and shared commit preparation, so commit
  latency does not grow with snapshot history.
- [x] Reuse completed read views and WAL sessions across scope advances;
  warm written segments at attach and within the open catalog.
- [x] Working-memory budgets per process, transaction, commit, and summary
  build. Operations fail when they exceed their budget.

<!-- site:omit -->
### Multi-process writers

Moraine's own topology is one fenced SlateDB writer with many readers. A
bucket-resident commit log, slot objects written with create-if-absent
conditional puts and folded into the store, replaces it. The log lives in a
separate library under its own license and is never a dependency of this
repository; what Moraine owns is the boundary it plugs into
([commit-log seam](docs/rfcs/0011-commit-log-seam.md)), and the open build
stays complete on the single-writer path without it.

- [x] The provider boundary, the committer, the garbage-collection plug, a
  process registry with a per-open override, and the format stamp a
  provider-less binary refuses.
- [x] Adoption at open, staged writes offered to the log before they commit
  locally, a lost race folded before the retry lands.
- [x] Committers over a tailing reader, folding on a cadence, a maintenance
  pass from any committer, and `demote` to take a lake back off its log.
- [x] `COMMIT_LOG_TAIL` and `COMMIT_LOG_POLL_INTERVAL_MS` reaching all of it
  from the extension, ignored with no provider registered.
<!-- /site:omit -->

### Hardening and release

- [x] Re-enable crates.io publishing. Moraine uses published SlateDB 0.18.1
  without a workspace patch. The next release publishes the crate after CI
  and extension validation pass.
- [x] Tests against real object storage; arbitrary-bytes decode proptests
  for every store codec; fuzzing of codecs, the commit read path, and crash
  recovery.
- [x] Versioned tags drive the changelog and per-DuckDB-version,
  per-platform extension builds attached to GitHub releases.
- [x] Community extension listing accepted; release updates prepared by
  `cargo xtask community-pr`, which pins the descriptor to a published tag.
