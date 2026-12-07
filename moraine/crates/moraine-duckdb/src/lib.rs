//! DuckDB extension for [moraine]: attaches a moraine store as a DuckDB
//! catalog. Three layers, thin by policy — no DuckLake domain logic lives
//! outside the core crate:
//!
//! 1. a **C++ shim** (`cpp/*.cpp`, compiled by the DuckDB extension toolchain)
//!    links DuckDB's internal C++ API and registers a `StorageExtension`;
//! 2. a **C ABI** (the [`abi`] module, mirrored by hand in `cpp/moraine_abi.h`)
//!    marshals calls across the language boundary and owns the sync↔async
//!    bridge — one tokio runtime per attached catalog, `block_on` at every
//!    entry point, `catch_unwind` so a core panic surfaces as an error code,
//!    never an unwind into C++;
//! 3. the async [moraine] core, unaware any of this exists.
//!
//! **Primary path:** `ATTACH 'ducklake:moraine:<store>' AS lake (DATA_PATH
//! '<data-path>')` — DuckLake drives moraine as its own metadata catalog.
//! `CREATE`/`INSERT`/`UPDATE`/`DELETE`/`DROP`/rename against `lake.*`
//! translate to staged row mutations (the [`staged`] module) committed as
//! one atomic batch; reads (`SELECT`, time travel, `ducklake_snapshots()`)
//! go through DuckLake's own reader over the `ducklake_*` rows this crate
//! projects (the [`dumps`] module). See `README.md`'s "Serving as
//! DuckLake's metadata catalog" section.
//!
//! `CREATE INDEX`, `CREATE UNIQUE INDEX`, and `DROP INDEX` on Moraine-backed
//! DuckLake tables use the existing index engine through DuckDB extension
//! hooks. They require autocommit; ordinary predicates select indexes
//! automatically. Index names are case-insensitively unique within a schema.
//! `WITH (staged = true)` selects resumable bounded construction.
//!
//! **Secondary path — metadata-only inspection:** `ATTACH '<path>' AS m
//! (TYPE moraine)`, or the bare `moraine:<path>` prefix (the same form
//! DuckLake's nested attach uses internally). Schema/table/view listing
//! (`duckdb_databases()`, `duckdb_tables()`, `duckdb_views()`,
//! `duckdb_columns()`), `DESCRIBE`, and every `ducklake_*` metadata table
//! work through this attach. User-table *data* does not: a `SELECT`
//! against a real user table binds normally (so `DESCRIBE`/`EXPLAIN` still
//! work) but raises `InvalidInputException` at execution time, naming the
//! `ducklake:moraine:` attach to use instead. See `README.md`'s
//! "User-table data" section.
//!
//! **Not implemented, throws `NotImplementedException`:** DDL issued
//! directly against a user schema/table (`CREATE`/`DROP`/`ALTER` outside
//! DuckLake's own `ducklake_*` writes) and querying a view's definition
//! (no SQL parser vendored).
//!
//! **Single writer.** A read-write attach opens a [`moraine::Catalog`]
//! over the writer, so only one process may hold a given store attached
//! that way; a second read-write attach fences the first's writer rather
//! than failing itself. `READ_ONLY` opens a reader instead, which never
//! fences the live writer, so any number may attach alongside it. With a
//! commit-log provider registered, which only a build wrapping this core
//! does, a read-write attach commits through the log instead and any
//! number may write. See `README.md` for the pinned build shape.
//!
//! # Write-cache admission
//!
//! `META_CACHE_PUTS` defaults to `true`: freshly flushed SST metadata and
//! data blocks enter the bounded decoded cache. `META_CACHE_COMPACTION_PUTS`
//! independently admits compaction outputs and also defaults to `true`, so a
//! rewritten index is resident as soon as the merge lands; set it to `false`
//! when a large merge must not displace read-hot blocks. Both work without a
//! disk cache; set both to `false` for read-only filling.
//!
//! # Maintenance
//!
//! `CALL moraine_maintenance('lake')` runs one pass of the configured
//! maintenance sequence and returns `(step, status, detail)`;
//! `moraine_maintenance_progress('lake')` reads the last successful routine
//! and heavy pass independently of the bounded report history. Explicit
//! `kind => 'routine'` or `kind => 'heavy'` classifies a manual pass.
//! `moraine_maintenance_status('lake')` reports the last 16 durable passes
//! without running anything, adding `started_at` and whether each was
//! `scheduled` or `manual` (including after a process restart and from a
//! read-only attach). Both accept either the lake name or the name of its
//! metadata catalog. The trigger refuses inside an explicit transaction and
//! on a read-only attach.
//!
//! When `META_MAINTENANCE_INTERVAL` is given, a read-write attach runs a
//! thread that performs the same pass on that cadence. Without an interval
//! no thread starts, and a read-only attach never schedules.
//!
//! ```sql
//! ATTACH 'ducklake:moraine:/lake/catalog' AS lake (
//!     DATA_PATH '/lake/data',
//!     META_MAINTENANCE_INTERVAL INTERVAL '1 hour',
//!     META_MAINTENANCE_EXPIRE_SNAPSHOTS_OLDER_THAN INTERVAL '7 days',
//!     META_MAINTENANCE_MERGE_ADJACENT_FILES true,
//!     META_MAINTENANCE_CLEANUP_OLD_FILES_OLDER_THAN INTERVAL '1 hour');
//! ```
//!
//! Give a scheduled `older_than` an interval, not a timestamp: attach
//! options are evaluated once, so a timestamp freezes at attach time. An
//! interval is a rolling window evaluated on each pass. A timestamp is
//! what a one-off `moraine_maintenance` call wants.
//!
//! Every step that mutates the lake is opt-in. Step options derive from
//! DuckLake's own names: `META_MAINTENANCE_<function minus its `ducklake_`
//! prefix>` enables a step with DuckLake's defaults, and appending
//! `_<parameter>` passes one through unaltered. The steps run in this
//! order: `expire_snapshots`, `flush_inlined_data`, `merge_adjacent_files`,
//! `rewrite_data_files`, `cleanup_old_files`, `delete_orphaned_files`,
//! then moraine's orphaned-index sweep, then the store merge
//! (`META_MAINTENANCE_COMPACT_STORE`). A failed step abandons the rest of
//! the DuckLake sequence but never the sweep.
//! `META_MAINTENANCE_SWEEP_INDEXES false` disables the sweep and
//! `META_MAINTENANCE_BATCH_SIZE` bounds its deletes per commit. DuckLake
//! rejects a list-valued `META_` option, so `expire_snapshots`' `versions`
//! is spelled as a string: `META_MAINTENANCE_EXPIRE_SNAPSHOTS_VERSIONS
//! '[1,2]'`.
//!
//! # Inlined-data repair
//!
//! A flush deregisters the inlined schema version it emptied, and the
//! `CREATE TABLE` DuckLake issues when it first writes under a version is
//! the only thing that registers one. A version deregistered while rows
//! were still under it is therefore enumerated by no later flush: its
//! name resolves and scans read it, but its rows never reach a data file.
//!
//! Every read-write attach re-registers such a version, leaving its
//! retained schema alone, so the next flush drains it; a version a flush
//! legitimately emptied holds nothing and stays deregistered. The repair
//! is attach-time because that is where it takes hold — DuckLake reads
//! the registry when it loads the catalog for a schema version and caches
//! that for the life of the attach, re-reading only when a drop
//! invalidates it, so a version re-registered mid-process is drained by
//! the first flush after the next attach. A read-only attach opens no
//! writer and repairs nothing. What was repaired is reported to the
//! database log at `WARN`.
//!
//! # Measurement
//!
//! `CALL moraine_store_census('lake')` measures the store itself: one row
//! per keyspace subspace, carrying physical bytes, SST counts, and
//! sorted-run counts read from the store's manifest. It costs two object
//! reads, mutates nothing, and works on a `READ_ONLY` attach. `live :=
//! true` adds a scan that counts live keys, which costs a full read of the
//! store; without it the live columns are NULL. `moraine_compact_store`
//! runs the store merge alone.
//!
//! ```sql
//! -- If store_sst_bytes is far below store_total_bytes the weight is in
//! -- the write-ahead log, which no merge reclaims.
//! SELECT any_value(store_total_bytes), any_value(store_sst_bytes),
//!        any_value(store_wal_bytes)
//! FROM moraine_store_census('lake');
//!
//! -- Where is the weight, and how much of it is dead?
//! SELECT subspace, bytes, sorted_runs FROM moraine_store_census('lake')
//! ORDER BY bytes DESC;
//!
//! -- Reclaim it, once, without re-attaching.
//! SELECT * FROM moraine_compact_store('lake', timeout := INTERVAL 10 MINUTES);
//!
//! -- ...or on a cadence, as the last step of the maintenance pass.
//! ATTACH 'ducklake:moraine:s3://bucket/catalog' AS lake (
//!   DATA_PATH 's3://bucket/data',
//!   META_MAINTENANCE_INTERVAL INTERVAL 1 HOUR,
//!   META_MAINTENANCE_COMPACT_STORE true
//! );
//! ```
//!
//! # Store format
//!
//! This build opens format 9 stores and initializes new stores at that
//! format. Index and inline writes do not change it. Older stores require
//! a structural upgrade through `moraine_migrate` before attaching.
//!
//! `moraine_raise_format` reports the stored format and the supported
//! additive ceiling. Both are 9 for an attached store, so the call is a
//! no-op in this build, with or without `dry_run`.
//!
//! ```sql
//! -- Inspect the format without writing; both columns report 9.
//! SELECT from_format, to_format
//! FROM moraine_raise_format('lake', dry_run := true);
//! ```
//!
//! The raise operation does not rewrite keys or cross structural migration
//! boundaries; it cannot make an older store readable by this build.
//!
//! # Diagnostics
//!
//! The core emits `tracing` events; this crate forwards them to DuckDB's
//! logger, so they appear in `duckdb_logs` under the `moraine` type.
//! `MORAINE_LOG` sets the captured level for moraine's own events (default
//! `info`); `MORAINE_LOG_DEPENDENCIES` does the same for everything it
//! depends on (default `warn`), which is held back separately because one
//! HTTP client at `debug` buries a catalog's own records. See [`logging`]
//! for the buffering and drain mechanics.
//!
//! `enable_logging` is a table function, and its default storage writes to
//! stdout; ask for `memory` to query the records back.
//!
//! ```sql
//! CALL enable_logging(level => 'info', storage => 'memory');
//! -- run the workload, then:
//! SELECT log_level, message FROM duckdb_logs WHERE type = 'moraine';
//! ```

#![deny(unsafe_op_in_unsafe_fn)]

pub mod abi;
pub mod arrow_ipc;
pub mod commit_request;
pub mod dumps;
pub mod error;
pub mod inline;
pub mod logging;
mod memory;
pub mod metadata_cursor;
pub mod runtime;
pub mod staged;
#[cfg(test)]
mod test_support;
