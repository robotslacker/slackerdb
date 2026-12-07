# RFC 0002: Public API

## Summary

The `moraine` crate exposes four handle types, `Catalog`, `ReadOnlyCatalog`,
`ReadScope`, and `Transaction`, over hand-written domain structs and one `Error`
enum with a variant per failure domain. A host opens a catalog on an
`object_store`, reads it through pinned scopes, and mutates it through a closure
the catalog may run more than once. `crates/moraine/src/lib.rs` lists all
exported items.

## Handle types

- **`ReadOnlyCatalog`** is the read surface. It carries every read and no
  mutator.
- **`Catalog`** is the read-write handle. It implements `Deref<Target =
  ReadOnlyCatalog>` and adds the mutators. Clones share one store handle, so
  `close` through any clone closes all. One process holds a `Catalog` per
  store, and a second open fences the first.
- **`ReadScope`** pins one store revision and one snapshot id, current or
  historical. Each lookup reads only the records it needs, and the scope
  retains no decoded catalog. `CatalogCursor<T>` is the streaming form and
  decodes one record per `next()`.
- **`Transaction`** is the mutation handle a commit closure receives. Its
  metadata accessors match `ReadScope` and include its own staged changes.

A `ReadOnlyCatalog` has no `commit` method, enforced by a `compile_fail`
doctest. The runtime refusal exists only in the DuckDB shim, where a C ABI has
one handle type.

`CatalogSnapshot` is also exported: an immutable decoded view at one snapshot,
used by `ffi_support`. `CatalogSnapshot::reserve_copy` admits a caller-owned
copy against the process working-memory allowance.

## Opening

```rust
let catalog = Catalog::open(object_store, CatalogOptions::default()).await?;
let reader = Catalog::open_read_only(object_store, options).await?;
```

`Catalog::open(Arc<dyn ObjectStore>, CatalogOptions)` takes the writer and
bootstraps an empty store. `Catalog::open_read_only` takes the same arguments,
returns a `ReadOnlyCatalog`, never fences a writer, and refuses a store no
writer has initialized.

`CatalogOptions::path` places the catalog under a prefix within the bucket.
`wal_store: Option<WalStore>` puts the write-ahead log on a second object store,
paired with the name the catalog records, and every later open must name the
same store. `checkpoint: Option<String>` pins a read-only open to a checkpoint:
that reader never sees a later commit. `open` refuses it. A read-only open
without it keeps a checkpoint of its own, written as it opens and advanced as it
reads; `reader_poll_interval` bounds how stale it may be. Other fields configure
flush timing and caches<!-- site:omit -->, and
[the commit-log seam](0011-commit-log-seam.md)<!-- /site:omit -->.

Checkpoint ids are `String`. A writer mints one with
`create_checkpoint(lifetime)`. `delete_checkpoint` and `checkpoints` are
associated functions that touch only the manifest and never fence a live
catalog.

## Reads

```rust
let current = catalog.read_scope().await?;
let past = catalog.read_scope_at(snapshot_id).await?;
let mut tables = current.scan_tables_in(schema_id).await?;
while let Some(table) = tables.next().await? {}
```

Both constructors pin a store revision and validate the snapshot against
retention. A scope that cannot pin fails and does not fall back to a following
reader. `current_snapshot()` is synchronous because scope acquisition read the
header. Every other accessor is async and fallible. `scan_*` cursors hold one
store page and one decoded record.

Scope level means `ReadScope` and `Transaction` unless marked. Catalog level
means `ReadOnlyCatalog`.

| Accessor | Returns | Level |
|---|---|---|
| `current_snapshot()` | `SnapshotInfo` of the pinned view | scope |
| `schemas`, `tables_in`, `views_in`, `macros_in`, and the `*_by_name` and `*_by_id` lookups for each | schemas, tables, views, macros | scope |
| `indexes_of`, `index_by_name`, `index_by_schema_name`, `index_on_columns`, `index_by_id` | index definitions | scope |
| `columns_of`, `partitioning_of`, `sorting_of`, `mappings_of`, `tags_of`, `option`, `data_path`, `table_stats`, `column_stats`, `data_files_of`, `delete_files_of` | per-table definitions, options, statistics, and live files with inlined chunks | scope |
| `scheduled_deletions()` | `Vec<ScheduledDeletion>` | `ReadScope` only |
| `scan_schemas`, `scan_tables_in`, `scan_views_in`, `scan_macros_in`, `scan_columns_of`, `scan_data_files_of`, `scan_delete_files_of`, `scan_indexes_of`, `scan_mappings_of` | `CatalogCursor<T>` | `ReadScope` only |
| `recent_rows`, `recent_rows_at`, `recent_row` | inlined rows as `RecentRow` | catalog |
| `index_lookup`, `index_lookup_many`, `index_range`, `index_nulls` | candidate row ids at head | catalog |
| `index_key_rows` | `Option<Vec<u64>>`: exact complete-key matches, or `None` when declined | catalog |
| `locate_row_ids`, `scan_rows_at`, `locate_row_positions_at`, `index_predicate_rows` | row positions and scans through a `DataStore` | catalog |
| `warm_tables`, `verify_index`, `store_census`, `maintenance_status` | cache warm-up, index audit, store weight, past passes | catalog |

[Data inlining](0004-data-inlining.md) defines the inlined rows, which a scope
does not serve. [Equality and range indexes](0009-equality-indexes.md) defines
the head-only index lookups.

## Commit model

```rust
let snapshot: SnapshotId = catalog.commit(async |tx| {
    let schema = tx.create_schema("sales").await?;
    tx.create_table(schema, "orders", &columns).await?;
    Ok(())
}).await?;
```

`commit` runs the closure against the head, loads each operation's
dependencies on demand, and publishes the accumulated delta as one atomic
store write. A later read inside the closure sees earlier staged mutations.
After a benign head race the catalog runs the closure again against the new
head, so the closure must be pure and idempotent: it must not consume captured
state or perform external side effects. Write Parquet before calling `commit`.
A closure error aborts the commit.

`commit_group(&[CommitMember])` commits several closures as one atomic group.
Members run in order, each sees the staged writes of the members before it,
and each receives its own `SnapshotId`. A race runs the whole group again. Any
member's error aborts the group.

Retry bounds, conflict rules, and group commit are defined by [the commit
protocol](0003-commit-protocol.md). The DuckDB extension commits
DuckLake-authored rows through that protocol's staged path and does not call
these closures.

## Typed extension boundary

The extension's typed metadata adapter consumes the domain operations and
pinned read scopes of this API. DuckLake C++ objects, REST request types, and
HTTP transport are confined to the extension. Missing domain operations are
added here with their contracts and tests; they do not become C++ catalog
logic or a second store implementation.

An adapter transaction owns replayable input and keeps its original read
snapshot as the conflict baseline. Calling the ordinary head-based `commit`
closure alone does not establish that baseline. The adapter must preserve the
staged path's conflict validation when replacing it. Successful publication
returns that transaction's snapshot and final created-object identities;
a concurrently advanced catalog head is not a substitute for its result.

`Catalog::commit_request(&CommitRequest) -> CommitReceipt` is that entry
point. A `CommitRequest` carries the client's `baseline` snapshot and its
`RequestOperation`s in statement order; each operation mirrors one
`Transaction` verb, naming objects the request itself creates through
`Placeholder`s (`ObjectRef::Created`, `ColumnRef::Added`,
`ColumnRef::Defined`, `TagRef`, and `OptionRef` for a tag or option on a
created entry). A flush names its output files by placeholder so a delete file
in the same request can target one, and a name mapping names its target
columns through `ColumnRef`s. The request is replayed onto each attempt's
premise, and a commit between the baseline and that premise that conflicts
with the replayed change set fails the request with `CommitConflict` before
anything is
staged; benign races replay it. The `CommitReceipt` reports the minted
snapshot, `None` for an options-only request, the id every placeholder
resolved to, and the deferred-maintenance indexes the commit left for
`repair_deferred_indexes`. Writes derive index entries from rows; callers
supply no entries or removals.
`Transaction::set_data_store` provides Parquet access. Inline-only writes need
no data store. `commit_request_with_data_store` provides the same access for
requests.
Missing required data aborts the commit.

## Errors

`Error` is `#[non_exhaustive]`. Only `CommitConflict` renders a message
containing `conflict`, `concurrent`, `unique`, or `primary key`, the
substrings DuckLake's commit loop retries on.

| Variant | Meaning |
|---|---|
| `CommitConflict` | Another writer committed a conflicting change. Retryable. |
| `RetryBudgetExhausted` | The internal retry budget was spent on benign races. Re-drive as smaller commits. |
| `Corruption` | Stored bytes failed to decode, or carry a newer encoding. |
| `NotFound` | The named entity does not exist or is not live. |
| `AlreadyExists` | The operation would violate name uniqueness. |
| `Constraint` | The operation would violate a structural constraint. |
| `Unsupported` | A DuckLake feature moraine does not implement. Terminal. |
| `SnapshotExpired` | A snapshot fell below the retention horizon. Re-resolve from head. |
| `CommitOutcomeUnknown` | A submitted commit was not acknowledged and may have landed. Reconcile before resubmitting. |
| `Interrupted` | A host interrupt cancelled the operation. |
| `Migration` | The store requires, is undergoing, or carries an unsupported structural format. Terminal. |
| `IndexBuilding` | The index's staged backfill has not completed. |
| `Configuration` | An environment or option value is unparsable or out of range. |
| `Fenced` | Another process opened the store read-write. This writer can no longer commit. |
| `OpenRaced` | Another process created the store during this open. Nothing was written. Reopen to adopt it. |
| `Store` | The underlying store failed. Carries the source error. |
| `ConcurrentModification` | Concurrent modification during index maintenance. |
| `RowPosition { row_id, data_file_id, reason }` | A row could not be positioned against the named file. Positioning never guesses. |

## Transaction operations

Mutation methods on `Transaction` are async.

| Group | Operations |
|---|---|
| Schemas | `create_schema`, `create_schema_identified` (under the UUID and path an external client assigned), `drop_schema` |
| Tables | `create_table`, `create_table_identified` (under the UUID and path an external client assigned), `rename_table`, `set_table_schema`, `drop_table` |
| Columns | `add_column`, `add_field` (beneath a struct column), `rename_column`, `alter_column`, `drop_column`. `ColumnDef` carries the default's type and dialect and an initial default verbatim for an external client; `ColumnAlteration` carries the new default's type and dialect alongside it and a recast initial default, and a type change drops the column's bounds, which were written in the old type. |
| Views | `create_view`, `create_view_identified` (under the UUID and column aliases an external client assigned), `rename_view`, `alter_view`, `drop_view` |
| Macros | `create_macro`, `drop_macro` |
| Partitioning | `set_partitioning` (an empty spec is a live record of an unpartitioned table, as DuckLake writes a reset), `clear_partitioning` |
| Sorting | `set_sorting`, `clear_sorting`. A sort change does not advance the schema version. |
| Indexes | `create_index`, `create_index_ordered`, `create_index_staged`, `drop_index` |
| Data files | `register_data_file`, carrying column statistics and partition values. `expire_data_file`. `merge_data_files`, which removes the merged sources outright, schedules their files, and registers the outputs backdated under the sources' row ids and snapshots. `rewrite_data_files`, which ends the sources and their delete files with history, registers the outputs at the commit under preserved row ids, moves the bytes, and keeps the gross row count so bounds stay inexact. `expire_data_file` drops the table's column bounds with the file for the same reason. `drop_data_file` ends a file a delete emptied the same way, recording a delete of that file rather than a compaction, so a concurrent insert conflicts as DuckLake's would. `register_data_file_mapped` reads the file's columns through a name mapping; `create_name_mapping` records one, with its id from the data-file counter as DuckLake allocates it. `note_delete_attempt` records a delete that matched no rows, which conflicts with a concurrent insert and stores nothing. |
| Delete files | `register_delete_file`; `register_delete_file_replacing`, which removes the data file's superseded delete file outright, schedules its removal, and records the new file from the earliest deletion it carries forward with its own deletions dated to the commit; `register_delete_file_dated`, which records a file of earlier deletions, as a flush of inline file deletions writes them, from the given snapshot and partial up to a given one, replacing the superseded file the same way when asked. `expire_delete_file` |
| Statistics | `update_table_stats`, `update_column_stats` |
| Tags | `set_tag`, `remove_tag` on a schema, table, or view; `set_column_tag`, `remove_column_tag` on a column, whose tags travel on its record; `set_view_column_tag`, `remove_view_column_tag` on a view's column, named rather than numbered, whose tags travel on the view's record without versioning it. A request names a created target through a `TagRef` placeholder. |
| Options | `set_option`, `unset_option`. An options-only commit mints no snapshot. |
| Inlined data | `inline_insert`, `inline_insert_at` (rows keep the dense ids from a given start), `inline_delete`, `inline_file_delete` (positions of a data file deleted inline, combining with its delete file), `flush_inlined_data`, `flush_inlined_data_at` (draining only chunks at or below the snapshot the flushed files were read at, which a replay after a benign race needs), `flush_inline_file_deletes_at` (removing the inline file deletions dated at or below the snapshot a flush read, which its dated delete files now carry), `register_inline_table` (registers the inlined-data table of a version with its Arrow schema, deregisters the empty versions it supersedes, and advances the schema version when nothing else does, as DuckLake keys its catalog cache on it). `FileColumnStats` carries the shredded field statistics of a `VARIANT` column. |
| Commit record | `set_commit_info`: author, message, and extra information on the snapshot. No change-set entry; mints no snapshot by itself. |

Column and name mappings, snapshot expiry, and file cleanup have no verb.
`register_data_file` leaves `mapping_id` unset, and the `expire_*` verbs write
no scheduled deletion.

## Catalog-level operations

These operations mint no snapshot through the closure path, or need the writer
itself, so they are `Catalog` methods or associated functions.

| Operation | Role |
|---|---|
| `commit`, `commit_group` | The closure commit path. |
| `set_option`, `adopt_data_path`, `rewrite_data_path` | One-option commits that load no unrelated entities. |
| `create_index`, `drop_index`, `create_index_staged`, `create_index_staged_with_maintenance`, `repair_deferred_indexes` | Index builds reading data files through a `DataStore`, over one or many commits. |
| `maintain(MaintenanceRequest)`, `record_maintenance_pass`, `reclaim_index_entries`, `reregister_stranded_inline_schemas` | A bounded maintenance pass that mints no snapshot, and its pieces for a host that sequences them itself. |
| `compact_store(CompactStoreRequest)` | Merges a subspace's sorted runs into one. Needs the writer. |
| `create_checkpoint(lifetime)`, and the associated `delete_checkpoint` and `checkpoints` | Mint, release, or list checkpoints. None fences a writer. |
| `raise_format(dry_run)`, `raise_catalog_version(dry_run)` | Stamp the store forward to the ceiling this build serves. |
| `close()` | Flushes background work and shuts the shared store handle. |
| `store_census_of` (associated) | The manifest leg of a census without opening the catalog. |
| `migrate(object_store, options, MigrationRequest)` (associated) | Rewrites the store to the newest structural format. Takes the writer epoch and fences a running catalog. |
| `move_wal_store(object_store, options, to)` (associated) | Moves the write-ahead log to another store. Takes the writer. |
| <!-- site:omit -->`demote(object_store, options)` (associated) | Takes a lake off its commit log.  <!-- /site:omit -->|

`rewrite_data_path(old_root, new_root)` checks the recorded global root,
ignoring trailing slashes, and replaces it in one scoped option commit,
returning the committed snapshot id. A missing or mismatched old root and an
empty root fail without changing metadata. Relative schema, table, data-file,
and delete-file paths continue to resolve under the global root, in retained
snapshots too; absolute paths are untouched, imported files outside the root
included. The method neither copies nor verifies data objects, and the caller
must quiesce readers and writers, since open handles cache the old root.

[Maintenance](0010-maintenance.md) defines `maintain`, `store_census`, and
`compact_store`. [Storage format](0001-storage-format.md) defines `migrate`.

## Domain types

Public values are hand-written structs, decoupled from the protobuf messages
`store` persists, so a field change on disk is not a public break. Ids are
`Copy` newtypes over the catalog's `u64` id space with `new` and `get`:
`SnapshotId`, `SchemaId`, `TableId`, `ColumnId`, `DataFileId`, `DeleteFileId`,
`ViewId`, `MacroId`, `MappingId`, `IndexId`, `PartitionId`, `SortId`. Instants
cross the API as `Timestamp`, a signed microsecond count from the Unix epoch.
`DataStore` wraps the `DATA_PATH` object store with the `CacheIdentity` the
footer and row-summary caches key on. `WalStore` pairs a log store with its
recorded name. `MemoryReservation` holds a working-memory admission, and
`configure_memory(MemoryBudgets)` sets the process's budgets once, ahead of
their environment variables; `store_memory_budget` reads the store's.

## Versioning

Pre-1.0 semver: a breaking change bumps the minor version. Cargo features are
additive-only. The `fault-injection` and `fuzzing` exports and `ffi_support`
are `#[doc(hidden)]` and outside the semver contract.

## Alternatives

- **A store abstraction in the signature.** `Catalog::open` taking a SlateDB
  handle or a KV trait object would expose the substrate and tie moraine's
  semver to SlateDB's. Rejected: `object_store` is the deployment primitive.

## Background work

`BackgroundRequest::attach()` requests the summary backfill.
`BackgroundRequest::commit(files, committed)` reserves the file input
and requests publication and warming of touched tables. It can fail working
memory admission. `BackgroundWork::push` enqueues best-effort work, reporting
full queues; explicit summary backfill remains the recovery mechanism.

`BackgroundWork::run(catalog, data_store, prefix)` drives three independent
lanes until cancelled. Hosts own spawning, cancellation, and joining; the
catalog must outlive that task. Dropping the queue releases pending inputs.
No runtime is created by the core and no on-disk format changes.
