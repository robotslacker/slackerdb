# RFC 0007: Read path, caching, and memory

## Summary

Every read runs at one fixed store revision and decodes only the records it asks
for. Writers read through a SlateDB snapshot. Independent readers open their own
`DbReader` over the latest state, replaying the write-ahead log to resolve every
acknowledged commit, and keep a checkpoint of their own so collection cannot
remove what they read. Each store has a foyer block cache, with a shared
process-wide budget. SST metadata has higher eviction priority than data blocks.
Row summaries are published as immutable sidecars beside embedded-row-id data
files. Live allocations are admitted against a separate working-memory
allowance. Operations fail when they exceed it.

## Read revisions

A transaction reads one consistent store revision across every call it makes.
The revision is fixed when the read scope opens and never changes while the
scope lives. No decoded catalog is retained between operations: each lookup
reads its requested records, decodes them, and releases them with its result.
Reuse of fetched bytes is the block cache's job, described below.

**Writer scopes.** A read-write handle reads through a SlateDB `DbSnapshot`
taken at scope open. The snapshot pins the writer's view without loading any
catalog entity. A staged transaction overlays its pending rows on that fixed
view, and coalesced commits fold earlier members' pending writes into each
member's premises. Nothing a committer reads is cached past the operation that
read it.

**Single-writer reader scopes.** An independent reader cannot take a
`DbSnapshot`, so it reads through a `DbReader` of its own.
`crates/moraine/src/store/checkpoint.rs` holds one open.
`crates/moraine/src/catalog/handle/reader_scopes.rs` shares those readers
across transactions. The reader a read-only handle opens as it attaches is the
first one its scopes share: the attach's own validation, head reads, and the
first transactions all go through it, so attaching and the first transaction
open one reader rather than two. It stays open for the handle's life for
status and shutdown, and rotation never retires it. A handle over a commit log
keeps a base reader apart from its per-transaction views.

Reader acquisition works as follows.

1. A commit is acknowledged once its writes are WAL-durable, and the writer
   does nothing further: it announces no checkpoint and writes no manifest, so
   a commit costs one object-store request. The writer's own reads take a
   snapshot of its `Db`, so a writer always reads its own writes.
2. A reader opens a `DbReader` in SlateDB's managed-checkpoint mode, which
   replays the write-ahead log past the manifest it opened on. It therefore
   resolves every commit acknowledged before it opened, with no announcement
   from the writer and no agreement about naming between them. Visibility
   follows from the log being the commit.
3. That reader keeps a checkpoint of its own and refreshes it while it lives.
   This is the only thing that stops the collector removing the SSTs and log
   slots it reads: nothing else references them, since no writer publishes on
   a reader's behalf. The cost is two manifest writes per reader opened, paid
   by the reader rather than by every commit.
4. A store that refuses that write — read-only credentials — refuses the open,
   naming the two ways in: a grant to write under the catalog's `manifest/`
   prefix, the only objects a reader ever writes, or a pinned open against a
   checkpoint the writer minted, which writes nothing. There is no reader
   without a checkpoint. `READ_WINDOW`, fifteen minutes, is the collector's
   minimum age for log and compacted objects, the margin that covers a reader
   between checkpoint refreshes.
5. Because a reader advances only on its own manifest poll, freshness comes
   from opening one rather than from waiting on one: a scope's reader polls on
   `READ_WINDOW` and replays only to the log boundary it opened on, so no
   poll, including the first one its store runs on opening, re-points it
   while a transaction holds it. A scope
   shares the reader its predecessor opened for `reader_poll_interval`, and
   opens a newer one past that; a committer, which must read its own commits
   through a reader, opens one per transaction.
6. A writer that closes or crashes leaves nothing to refresh and nothing to
   expire. Readers go on opening their own readers over whatever the log and
   manifest say, which is the last acknowledged commit either way.

A checkpoint detached from the latest manifest does not advance that
manifest's WAL boundary, so a reader replaying the log can already see durable
commits such a checkpoint omits.

<!-- site:omit -->
Under the [commit-log seam](0011-commit-log-seam.md), each read scope and commit
preparation acquires a fixed protected reader from its provider. The provider
captures the durable WAL boundary without taking a writer, and the reader renews
that checkpoint without advancing the view. A commit is acknowledged at its
slot. An attach caches its latest fixed reader and serializes acquisition. The
provider may opt into reuse by confirming that the protected view includes every
durable commit without advancing it. A false result opens a new reader; an error
fails acquisition. Providers that do not opt in keep opening a reader per scope.
Old scopes retain their original reader. A provider can open a successor through
`open_incremental_reader`, sharing admitted replay buffers while independently
retaining protection. Providers may share checkpoint ownership without coupling
view closure. A completed cut becomes the next replay seed even if a newer
commit arrives before the post-build probe; the next acquisition still checks
freshness. Only the delta needs new admission. If the provider declines
incremental opening, an unused cached reader closes before fresh replay reserves
memory. Closing the attach drops the cached reference. The interval-based
reader-sharing rules below apply to single-writer catalogs.
<!-- /site:omit -->

| Owner | Holds |
|---|---|
| The block cache | SST metadata and blocks, shared across handles and reader generations |
| A read scope | its `DbSnapshot` or its own checkpoint reader |
| One operation | its decoded records and output page |
| DuckDB | native catalog entries and query execution state |
| Lookup facilities | bounded row directories and probe memos under the lookup allowance |

Acquiring a reader works as follows.

1. A new transaction shares the handle's latest reader, without a store
   request, while that reader was opened less than `reader_poll_interval`
   ago. The interval is therefore how stale a reader may be; zero opens one
   per transaction. A committer opens one per transaction whatever the
   interval, since it has no `Db` of its own and can only read its own
   commits through a reader.
2. Otherwise it opens a `DbReader` in managed-checkpoint mode over the latest
   state. The open establishes a checkpoint, which is two manifest writes,
   and replays the write-ahead log, so the reader resolves every commit
   acknowledged before it opened.
3. A store that refuses the checkpoint write fails the acquisition with the
   alternatives named; no reader runs on retention alone.
4. The reader an operation holds never changes under it: a newer one is a
   new reader, and the old one lives until its last reference drops.

For native readers, at most `MAX_READER_GENERATIONS` generations,
eight, may be live in one handle. Acquiring another is refused with `Constraint`
until an older transaction or cursor finishes. An unshared older generation is
retired before its replacement reserves replay memory. A new generation never
changes what an existing transaction sees. An explicit checkpoint attach, named
through the `checkpoint` attach option, uses an external reader whose checkpoint
someone else owns and that writes nothing.

Logged fixed scopes do not use this generation-count cap. Each acquisition
opens independently, and WAL replay bytes share the process working-memory
budget through `AdmittedReader`; memory exhaustion refuses acquisition. Dropping
the final scope closes its reader and releases retained replay allocations.

SlateDB checkpoints protect store files only. DuckLake's external Parquet
files are retained under [maintenance](0010-maintenance.md), which is a
separate contract.

**Scopes and cursors.** `ReadOnlyCatalog::read_scope()` opens a `ReadScope` at
the latest committed snapshot. `read_scope_at(snapshot)` opens one at a
retained historical snapshot. Both return fixed, demand-loaded views:
unversioned options and statistics are fixed by the same scope, including
during time travel. There is no eager whole-catalog entry point on the read
path. A `CatalogSnapshot` is an explicit materialization a caller asks for and
pays for under working memory.

A `CatalogCursor` streams records of one entity kind in encoded-key order,
current records followed by ended ones, applying begin and end visibility at the
selected snapshot. Across the C ABI a metadata cursor holds one page of at most
`PAGE_RECORDS` records, sixty-four, or `PAGE_BYTES`, one mebibyte, whichever
fills first. Freeing the page releases its rows and their working-memory
reservation. Cancellation or a failed read invalidates the cursor. The DuckDB
metadata tables all
stream through this cursor, so two scans of one table inside one transaction
agree even when another connection commits between them.

A cursor over the two snapshot tables opens at a floor, the first snapshot id
it reads, which the shim pushes from a `snapshot_id` comparison against a
constant, inside a staged transaction as well. DuckLake's commit-time conflict
check bounds both of its arms by the transaction's start snapshot, and the
shim answers DuckLake's head lookup from the stamp the metadata transaction
pinned, so neither reads every retained snapshot.

## Snapshot expiry and consistent operations

**Expiry.** A `ReadScope` at snapshot `S` names object-store files. Once `S`
falls below the retention horizon, maintenance may schedule those files for
deletion, so the view is safe for data access only while `S` is retained.
Snapshot ids are sequential up to the head, so a requested snapshot at or
below the head with no stored record is an expired one. Opening a scope at
such a snapshot fails with the typed `SnapshotExpired` error, and the caller
re-resolves from head. A reader never dereferences a reclaimed file silently:
either `S` is retained or the open fails.

DuckLake holds one catalog snapshot per transaction, resolved on first catalog
access and kept for the transaction's life. In autocommit mode that is one
statement. Inside `BEGIN ... COMMIT` it is the whole block, which the user
controls. The retention window must therefore exceed the longest open explicit
transaction. A window based on statement duration alone can expire an open
transaction.

**Head-stamp guard.** Equality, `IN`, range, and `NULL` index lookups, full
inline scans, and requested inline-row lookups each read many keys and must
see one revision. On a manifest-following handle, `store::read::consistent`
records the full head stamp before the operation and compares it after. An
error is returned only after that comparison, because a missing chunk during a
pass the head moved under is a torn read and not stored corruption. A pass
whose head changed is rerun, up to `STABLE_READ_ATTEMPTS` passes, eight. If
every pass changes, the operation fails with `RetryBudgetExhausted`. It does
not fall back to an unguarded scan. On an isolated handle, a `DbSnapshot` or a
checkpoint reader, the operation runs once. The guard covers a single call and
nothing wider.

**Store facts that survive invalidation.** Decoded head state is keyed by the
head stamp and replaced when the stamp moves. Three facts in
`crates/moraine/src/catalog/projection.rs` instead describe the store and
persist across invalidation, each resting on a monotonicity the store
enforces.

| Fact | Rule |
|---|---|
| Format floor | `sys/format` is forward-only. A version once observed is a permanent lower bound, seeded at open and raised when a landed batch carries a stamp. A commit at or below the floor reads no stamp. |
| Migration-clear head | The exact head stamp at which `sys/migration` was observed absent. Every landed commit restamps it. |
| Inline chunk-directory completeness | Per table, set once the directory has been verified against a full chunk walk. It stays set only under a format that excludes writers predating the directory. |

**Current-only narrowing.** Every DuckLake read of a versioned table carries
`begin_snapshot <= S AND (end_snapshot > S OR end_snapshot IS NULL)`. A record
in `history` always carries an `end_snapshot` at or below the head. A reader
keeping rows only while `S < end_snapshot` matches nothing in `history` once
`S` has reached the head, and a filter of `end_snapshot IS NULL` standing
alone matches nothing in `history` at any head. A scan whose caller has shown
one of those shapes reads `current` alone, `Versions::Live`. Any other scan
reads both subspaces, `Versions::LiveAndEnded`. The bound crosses the ABI as a
snapshot id, and the core compares it against the head inside the same
consistent read that serves the scan. The shim recognizes the filter shape and
consumes nothing: DuckLake keeps applying its filter, so an over-generous
recognition costs a wider read and never a wrong row. The narrowing applies
only inside a staged transaction, whose read point is pinned. A plain reader
resolves its head per scan and does not narrow.

## Block cache

**Instances and budget.** The block cache is one foyer instance per store,
shared by every `Db` and `DbReader` opened on that store in the process.
`moraine_cache_memory` is one memory budget for the process, split once at
the first attach. The first store to open settles the budget, the disk
directory, and the shares. A later attach asking for different values is
sized by what is settled.

| Share | Size | Default at 640 MiB |
|---|---|---|
| Lookup retention | one eighth of the budget | 80 MiB |
| Auxiliary metadata | one eightieth, or `moraine_cache_auxiliary_percent` up to 50 | 8 MiB |
| Blocks and SST metadata | the remainder, shared elastically by stores | 552 MiB |

The default budget without `moraine_cache_memory` is 640 MiB. Within the block
share an empty attach reserves nothing. Read fills, disk promotions, and
admitted flush or compaction output grow a store's allowance under pressure:
first from unassigned bytes, then by borrowing unused allowance from other
stores, then by reclaiming a fair share from larger borrowers. A donor keeps
twice what it holds: capacity is split evenly over the shards and evicted per
shard, so less would cut the fuller shards of a small working set. Transfers
happen under one process lock, shrinking donors before growing the recipient,
and the sum of store capacities never exceeds the block share. A store's final
detach releases its memory allowance. Its disk device stays open and keeps its
persisted blocks.

**Metadata protection.** SST indexes, filters, and statistics live in the same
cache as data blocks. Metadata is inserted with `Hint::Normal` and data blocks
with `Hint::Low`, and foyer's LRU drains the low-priority list before touching
the high-priority one. Metadata is evicted only when no data block is left to
evict. `METADATA_PRIORITY_POOL_RATIO`, 0.9, is the most of each of the eight
shards that metadata may hold under protection. It is a ceiling on protection
and never a reservation: a data block is admitted whatever the ratio says, and
metadata beyond the ratio is demoted to compete on recency. The eviction
policy must be LRU, because the priority hint is the only thing separating the
two kinds and foyer's other policies ignore it. SlateDB does not expose an
entry's kind on insert, so the kind is recorded on the typed index, filter,
and statistics fetches, and an untyped insert is treated as a block. Every
attach compares the store's recorded filter, index, and statistics bytes
against the protected capacity in force and warns when they do not fit.

**Disk tier.** With `moraine_cache_dir` set the cache is foyer's hybrid: the
memory tier spills at block grain to a device at `<dir>/<store>/blocks`, where
`<store>` is `v2-` followed by a hash of the cache identity and the store
path. Entries are written on insertion and recovered on the next open. SlateDB
scopes cache keys per opened handle from a process-local counter that follows
attach order, so a shared device could alias one store's recovered WAL block
for another after a restart in a different order. One device per store makes
that impossible. A store deleted and recreated at the same location restarts
its WAL ids, so its cache directory must be removed with it. The device is cut
into at most `DISK_CACHE_BLOCKS` files, sixty-four, each at least 16 MiB, so a
process attaching many stores does not exhaust its descriptor limit.
`moraine_cache_size` caps the device, defaulting to 16 GiB, and the device
fills only with what the store reads. The cache builds its own runtime for
foyer's background tasks, so no attach's runtime is borrowed and later dropped
under them.

**Auxiliary cache.** The scoped Parquet reader keeps a separate foyer hybrid
at `<dir>/auxiliary-v2`, holding parsed footers, page indexes, and row
summaries keyed by cache identity, path, and recorded file size. A resident
footer gains its page index in place. Footers and summaries are admitted
whatever the read declares. Projected column ranges are admitted at low
priority, so they leave before any footer or summary. A read declared
single-touch, an index build or a backfill, fetches ranges without admitting
them. An object recorded at or below `WHOLE_OBJECT_READ_BYTES`, one mebibyte,
is fetched whole on first touch. Every data-file read passes through one
process-wide admission at the `DataStore`: eight permits per core, clamped
between `WIDEST_PATH_FAN_OUT`, sixty-four, and 256, capped at one eighth of
the soft open-file limit and never below eight. Background reads may hold half
of it.

**Cache identity.** `CacheIdentity` names the object namespace a cache entry
belongs to. Equal identities assert that equal object paths name the same
immutable contents. `CacheIdentity::new(namespace)` derives a stable identity
from a string that must include the backend, endpoint, bucket or filesystem
root, and any wrapper prefix. `CacheIdentity::local(store)` names a local
store by its resolved root. `Default` yields a random identity, which is what
in-memory attachments and opens without an identity receive. Credentials are
excluded so rotation preserves reuse. Display strings never determine
equivalence.

**Admission by read shape.** Every catalog scan selects fetch geometry and then
explicitly chooses `retain()` or `reuse_only()`. Both consult existing cache
entries; only the former admits missed blocks. `ScanShape` carries these
independent decisions. Parquet range reads use the same `CacheAdmission` policy;
parsed footers and summaries retain their separate metadata admission rules.
Foyer's admission picker repeats the rule at the disk device.

| Shape | Read-ahead | Fetches in flight | Admits blocks | Used for |
|---|---|---|---|---|
| `wide().reuse_only()` | 8 MiB | 32 | no | whole-subspace walks, cascades, expiry, backfills |
| `wide().retain()` | 8 MiB | 32 | yes | targeted lookups and range probes |
| `bounded().reuse_only()` | 256 KiB | 2 | no | a sequential consumer deriving as it goes |
| `bounded().retain()` | 256 KiB | 2 | yes | a table's metadata reads |
| `equality().retain()` | 1 MiB | 2 | yes | one equality prefix |
| `seek().retain()` | one block | 1 | yes | one or a few entries from a wide range |

`seek().retain()` exists because SlateDB spawns read-ahead fetches when an
iterator opens and does not cancel them on drop, so a read-ahead shape dropped
after one entry keeps fetching. Admission changes neither visibility nor
completeness.

Entity cursors take an explicit `CacheAdmission` from their caller. Backfill
and sequential metadata enumeration reuse existing blocks without admitting
misses; targeted transaction reads and table warming retain misses. The
extension's metadata cursors retain when scoped to a table, since that is a
plan reading the records later plans read again, after a flush or compaction
has replaced the SSTs the attach warmed; unscoped, they walk the catalog whole
and reuse only. Both current and historical segments use the requested
policy.

**Read activity monitoring.** While reads arrive, an info event named
`read cache activity: cumulative process totals` reports at most once every
ten seconds. Counts are process-wide and cumulative: retaining and reuse-only
catalog scans opened, complete Parquet range bytes submitted for admission or
bypassed by policy, and publication decoded-page records, estimated bytes, and
selections reused from an existing page. They are activity counts, not cache
occupancy or physical requests. Repeated selections after cancellation count
again. Short operations may finish before the next report.

Publication progress separately reports the current page's retained decoded
bytes. Existing cache tallies report hits and misses; `ObjectStoreTally`
reports SlateDB object-store calls, including its retries, and logical data
ranges. Neither sees HTTP retries or caching internal to a supplied store.
Several block misses can share one coalesced request, so a block miss must
never be described as one S3 GET.

**Adaptive split.** A SlateDB iterator is one sequential cursor however far it
prefetches. A scan over a kind whose record count scales with the data
(columns, data files, delete files, file and table column statistics) walks as
one iterator until it has streamed one read-ahead's worth of bytes, then seeks
the kind's highest key, divides the id bytes between the last key seen and
that key evenly, and reads the remainder as `SCAN_SPLIT` concurrent
sub-ranges, eight. Sub-ranges are concatenated in range order, so a split scan
yields the same records in the same order as one iterator. A catalog that fits
one read-ahead costs one iterator.

**Store settings.** The SST block size is 4 KiB. Every SST carries a bloom
filter (`MIN_FILTER_KEYS` is zero), because a commit's L0 flush is routinely
under SlateDB's default threshold and an absent-key probe is the read filters
exist for. Non-unique equality probes also use the named prefix filter policy
`moraine-index-equality-v1` over the encoded indexed value without the row-id
suffix. A writer polls the manifest every five seconds. These are
implementation constants and have no attach option.

**Warming.** Every open validates the store and primes what its first
statement reads in one concurrent batch: the format stamp and migration
marker in `system`, the recorded log store in `current`, the newest snapshot
record, and one entry of every other segment the manifest lists, in
retaining shape, so each written subspace's SST index and filter are
resident before the first statement opens it and, through the disk tier,
for every later process. A segment of a megabyte or less is brought in
whole, one request either way; a larger one is one seek, its SST metadata
and one block, so an open never waits on a catalog's bulk. The batch runs
inside the open, alongside
the reads the open does anyway, so a cold scan's first read of inlined data
or a schema version is served from the cache rather than racing a warm that
starts after the attach returns; it is not configurable.
`ReadOnlyCatalog::warm_tables` reads, in `seek().retain()` shape, the first
entry of each named table's index and inline ranges, eight ranges at a time
process-wide. The extension runs it after a commit for the tables the commit
wrote.

**Lookup retention.** Row-lookup directories and revision-keyed probe memos
share the lookup allowance. Directories additionally keep local ceilings of
`DIRECTORY_CAPACITY` tables, 256, and `DIRECTORY_BYTES`, 64 MiB, per source
kind and catalog, and the index probe memo holds 8 MiB. Charges cover retained
summaries, file metadata, path strings, entry headers, keys, and container
capacity. They are estimates, and shared allocations are charged
conservatively. A failed reservation bypasses retention and cannot fail a
query. An oversized directory serves its query and is not retained. An active
reader keeps a value and its charge until its query finishes, after eviction.
`ReadOnlyCatalog::projection_bytes` reports the estimated bytes these
facilities hold.

**Configuration.** `moraine_cache_dir`, `moraine_cache_size`,
`moraine_cache_memory`, and `moraine_cache_auxiliary_percent` are settings,
one per process; `CACHE_PUTS` and `CACHE_COMPACTION_PUTS` are attach options,
one per lake. Both are documented with the [extension
surface](0006-extension-surface.md).
`moraine_cache_tally`, `moraine_cache_status`, `moraine_store_census`, and
`moraine_object_store_tally` report hits and misses per tier, capacity and
occupancy, recorded SST metadata bytes, and object-store requests. The
request tally counts head probes and listings apart from reads that return
bytes, since an open is mostly the former, and it covers the write-ahead-log
reader moraine builds for a read-only handle, which SlateDB's own
instrumentation does not reach.

**Lake data.** Ordinary lake scans never send data-file bytes through moraine.
Data bytes are held in DuckDB's external-file cache under its `memory_limit`.
The scoped Parquet reader exists for equality-index upkeep and located reads,
which bypass DuckDB's reader, and it never retains data pages past the
auxiliary allowance. Every registered file read carries DuckLake's recorded
file size and footer size in its `ParquetFile`, so the first request on a
large object fetches the serialized footer in one read. Data files then fetch
only indexed values and row ids, and delete files only their position column.
The two caches are separate budgets and may hold overlapping bytes. DuckDB's
own cache settings are global to the process, so the attach sets none of them.

## Published row summaries

A data file's row summary is its exact row-id membership and the position of
each id. For a file whose ids follow from `row_id_start` and its record count,
the summary is derived from catalog metadata with no read. For a file carrying
embedded row ids (flush outputs, update rewrites, compaction outputs that
preserved ids), it is derived by reading the file's row-id column. A published
summary makes that derivation happen once per deployment.

**Placement.** The sidecar is the data file's path with `.rowsum` appended,
under the same prefix and credentials. It is never named `.parquet`, because
DuckLake's orphan cleanup deletes any `.parquet` object its catalog does not
know.

**Format.** The sidecar is the auxiliary cache's disk-tier encoding, so a
fetch fills the disk tier by copying.

| Part | Contents |
|---|---|
| Header, 64 bytes | magic `MORAROWS`, version 1, `table_id`, `data_file_id`, `file_size`, cardinality, set length, order length, path length |
| Path | the data file's path as the reader resolved it |
| Set | a tag byte, then `FileRowSet::Range`, `Roaring`, or `Sorted` |
| Order | nothing for `RowOrder::Ascending`, the rank-to-position permutation for `Permuted`, and the physical row count, offsets, then positions for `Repeated` |

Positions are bit-packed at the width the physical row count needs, so an
order entry is addressable by arithmetic and a caller naming a few positions
reads a few bytes. A lookup fetches the header and set in one ranged read and
never fetches the order. The set must answer rank as well as membership, since
rank indexes the order.

**Identity.** A reader checks the header's `table_id`, `data_file_id`,
`file_size`, and path against the file it is describing. A mismatch, an
unknown version, a short read, or any decode error means absent: the reader
falls through. Data files are immutable, so a sidecar is never invalidated and
never required. `moraine_sidecar_tally` reports `SidecarTally` counts of hits,
misses, refusals, and publications.

**Producers.** A read never publishes. There are two producers, both driven by
the extension's background worker in
`crates/moraine-duckdb/src/runtime/background.rs`.

1. A backfill over the whole catalog at attach, which costs one 4 KiB header
   read per file already published.
2. A pass over the files a commit registered, queued from
   `CommitReport::registered_files` after the commit returns.

The process admits four commit publication passes, four backfills, and four
warming passes in separate pools. Warming cannot delay publication. Pending,
unstarted warming requests combine their table sets; requests arriving during
an active pass queue a later pass. Publication retains every registered file.
Coalescing keeps the original memory reservations and is bounded to 128
requests per warming pass.
Each pending lane holds at most `MAX_PENDING_PASSES`, 128. An attempt has a
five-minute deadline, excluding admission wait, and failures retry with
backoff from one second to one minute while attached. Detach cancels and joins
all three lanes. Retry warnings identify warming versus publication and the
commit cutoff. Publication reports its discovered, published, skipped, and
failed attempts periodically and at completion. Existing summaries and dense
files count as skipped; an oversized build logs its allowance separately.
Summary construction admits four builders process-wide,
`PUBLISH_CONCURRENCY`, of which at most two are background builds. Background
reads take at most half the data-store admission. A refused or skipped pass
logs a warning and leaves the file readable. The core exposes
`publish_row_summaries`, `publish_row_summaries_since`,
`publish_all_row_summaries`, `publish_selected_row_summaries`, and
`publish_selected_row_summaries_since` on `ReadOnlyCatalog` for explicit
publication. An encrypted lake publishes nothing, because moraine cannot read
an encrypted row-id column.

**Reclaim.** `ReadOnlyCatalog::sweep_published_summaries` lists the data path
once and deletes every `.rowsum` whose data file the same listing did not
find, reporting a `SidecarSweep` of considered, reclaimed, and failed objects.
It runs as a maintenance step after DuckLake's cleanup, which is what strands
sidecars.

A publication header check treats `NotFound` as absent. Other I/O failures
propagate for retry without rebuilding the summary. Invalid headers are
reported distinctly and may be rebuilt.

**Read path.** A summary is resolved in strict fallback order.

1. The dense range from catalog metadata, with no read.
2. The cached summary: memory, then the auxiliary disk tier.
3. The sidecar: its set, plus only the order entries a caller naming positions
   asks for.
4. The data file's row-id column.

A `FileSummary` holds either membership alone or a `PositionedRowSet` with its
order, and `resolves_positions` says which. A lookup admits a membership-only
summary. A located delete or update needs positions and reads them from the
sidecar's order or the file. A full summary and a membership reader share one
immutable membership allocation. Concurrent publication of one file is safe,
because the contents are a deterministic function of the file, and in-process
publishers of one file are serialized on its key. Publishing neither reads nor
fills the summary caches, so a backfill does not evict the working set of the
process running it.

## Working memory

Cache allowances bound retention. The working budget, default 1 GiB, is a
separate process-wide allowance for live working allocations. Every
allowance in this section is admission accounting of estimated bytes,
calibrated to refuse a little early. None measures allocator overhead or RSS.

An owner reserves before a known allocation and holds the reservation through
use. A refused reservation is an error: refused staging or translation poisons
the transaction so an accepted prefix cannot commit, and results are never
truncated. `MemoryReservation::reserve` and `resize` take and adjust bytes.
`into_bytes` and `into_record_batch` transfer ownership to a `Bytes` value or
an Arrow batch, so clones, slices, nested buffers, and Arrow C exports hold
the allowance until the last owner drops. `working_memory_usage()` returns
reserved bytes and capacity. A caller materializing a `CatalogSnapshot` admits
its copies with `CatalogSnapshot::reserve_copy`. Legacy methods returning
plain `Vec` values leave reservation to the caller.

Decoded values passed between phases of one operation use `WorkingValue<T>`:
an immutable shared allocation retaining its `MemoryReservation` until its last
reader drops it. Publication pages use this owner under their pinned snapshot.
Entity cursors return `Reserved<EntityRecord>`, binding the decoded record to
its working allowance. Consumers keep that owner while processing; transfer
into an already-accounted page explicitly moves both parts. Backfill queues
carry reserved file records through their asynchronous work.

Cross-operation lookup results continue to use revision-aware `RevisionMemo`
and retention-budget `Shared<T>` ownership. Working memory and cache retention
remain distinct allowances; sharing a value does not copy its payload or its
reservation.

Each budget is a `MemoryBudgets` field a host sets once per process through
`configure_memory`, which the extension fills from its `moraine_*_memory`
settings before the first attach; a budget left unset is read from the
environment variable named here, then defaults. The first `configure_memory`
wins, and a budget already read keeps the value it was read with.

| Budget | Variable | Default | Scope |
|---|---|---|---|
| `working` | `MORAINE_WORKING_MEMORY_BYTES` | 1 GiB | live allocations, process-wide |
| `staging` | `MORAINE_STAGING_MEMORY_BYTES` | 256 MiB | per staged transaction: operation vectors, cells, strings, schemas, Arrow bodies |
| `commit` | `MORAINE_COMMIT_MEMORY_BYTES` | 256 MiB | per commit session: translation scratch and the write ledger, admitted before each store write |
| `store` | `MORAINE_STORE_MEMORY_BYTES` | 1 GiB | SlateDB's unflushed-bytes threshold per writer. A transaction starting at a full threshold is refused |
| `summary` | `MORAINE_SUMMARY_MEMORY_BYTES` | 256 MiB, at least 64 | per summary build, admitting `bytes / 64` physical rows |
| `host` | `MORAINE_HOST_MEMORY_BYTES` | unset | enables the pre-attach host check |
| `host_headroom` | `MORAINE_HOST_HEADROOM_BYTES` | one quarter of the host value | native headroom in that check |

Staging and commit allowances are consumed alongside the shared working
allowance. Reservations follow coalesced members and commit submission through
acceptance. Submission transfers the recorded ledger without cloning it. A
refused write poisons the commit even when the caller ignores the immediate
error.

**Readers and Parquet.** Object-store range requests reserve their requested
bytes before fetching, and the returned bytes keep the reservation. A Parquet
reader reserves four times the largest selected row group's projected
uncompressed size before page decoding. Input ranges and output batches are
charged separately. That estimate can refuse a very large row group even for a
narrow selection. WAL replay for a reader generation admits each batch at
twice its payload plus 320 bytes per row before SlateDB copies it into a
memtable, and native WAL prefetch buffers at most 512 KiB.

**Exports and cursors.** Snapshot exports across the C ABI reserve the
selected descriptors, copied strings, and conversion scratch before allocating
and hold the allowance until the paired free call. Inline cursors admit their
materialized row selection before constructing it. Parquet row batches keep
their reservations through Arrow buffer ownership, including slices held after
the scan ends.

**Summary builds.** A build that exceeds its row allowance leaves the file
unpublished. Foreground reads then resolve positions by streaming row ids.
Blocking builders keep their permits and reservations until their synchronous
call returns, even after the waiter is cancelled.

**Publication progress.** `RowSummaryProgress::new(tables, since)` traverses an
attach or backfill selection with an exclusive snapshot cutoff.
`RowSummaryProgress::for_files(files)` publishes exact registered file ids with
no traversal. Discovery retains up to 128 decoded file records and an estimated
256 KiB per page, admitting one oversized record only under the working-memory
budget. It uses a cache-admitting metadata scan. Each `advance` publishes at
most four files from that page and keeps its snapshot between steps. Discovery
and publication reuse the same decoded file value. Only acknowledged files leave
the page, so cancellation retains unfinished work. Failed file ids stay resident
up to `RESIDENT_FILES`, 1,024, and spill to an anonymous temporary file beyond
that. Retry rounds consume those ids and never rescan successful files. A
cancelled step may repeat its in-flight window. Dropping the progress value
releases its snapshot and spools.

Publication retains one resolved table data prefix under the same read point
as its file records. Concurrent files share the load and allocation. Switching
tables replaces the retained context; a retry round clears it before acquiring
a new read point. Publication logs count context loads and reuses.

Index probe cache hits return shared row vectors, and cache fills retain the
resolved vector without a second payload allocation. Internal predicate probes
iterate that shared vector directly. Existing public methods returning `Vec`
materialize an owned result at their boundary, moving it when uniquely owned
and cloning it when retained elsewhere. Revision checks and retention charges
continue to apply to every shared result.

**Release hook.** `set_memory_release(hook)` installs what the process does to
return freed pages to the kernel. The core calls it after a cold catalog view,
a durable commit, and a publication window, at most once per
`RELEASE_INTERVAL`, one second, on the thread that finished the phase. The
DuckDB extension installs glibc's `malloc_trim`. A platform with no equivalent
leaves the hook uninstalled, which skips the release.

**Host check.** When the host budget is set,
`validate_host_memory(duckdb_bytes, other_bytes)` runs before the store opens
and refuses the attach if DuckDB's managed limit, the working allowance, the
cache budget, one writer's store allowance, and the headroom together exceed
the host value. The embedder includes other instances and stores in
`other_bytes` and revalidates after raising DuckDB's limit. A process or
container ceiling remains the final boundary.

## Tests

- A reader scope opened after acknowledgement sees the commit, and an open
  scope keeps its revision across later commits and past the interval a
  reader would otherwise re-point on.
- A checkpoint-pinned attach writes nothing to the object store; a reader with
  none to pin records a checkpoint of its own, and one whose store refuses that
  write is refused with the alternatives named.
- A read-only attach's first scopes share the reader the attach opened and
  write no second checkpoint.
- A shared reader is reused inside `reader_poll_interval`, and a scope past it
  opens a newer one; a committer opens one per transaction.
- A head change under a lookup rerun reaches `RetryBudgetExhausted` after
  eight passes without an unguarded fallback.
- A corrupt sidecar header, wrong identity, or unknown version falls through
  to the row-id column with the same result.
- A refused staging or commit reservation poisons the transaction and no
  prefix commits.

## Alternatives

- **Pinning a scope to a detached checkpoint of the latest manifest.**
  Rejected: such a checkpoint does not advance the manifest's WAL boundary, so
  a reader pinned to it omits commits acknowledged only in the log.
- **A fixed metadata slot.** Rejected: a fixed fifth of the budget was both
  floor and ceiling, so holding a large store's filters meant inflating the
  whole budget. Eviction priority lets idle metadata space go to blocks.
- **Retained decoded catalog maps.** Rejected: memory proportional to catalog
  size, duplicating the block cache's reuse layer.

## Read execution ownership

### The read scope owns validity

`transaction/read_scope.rs` already supplies a pinned store revision and a
historical snapshot selection. That scope remains the validity boundary.
Operations borrow its read handle and checkpoint protection; they do not
invent another independent session or revision identifier.

A logical operation selects its required records once. Bounded cursors carry
the decoded records into consumers. Passing an identifier downstream and
looking up the same selected record again is reserved for protocols that
intentionally reacquire a read point, such as a publication retry round.
Derived table context belongs to that operation. Acquiring a new read point
clears context derived under the previous one.

Mutable transaction overlays remain separate from cached committed state.
Reusing a base record never bypasses an overlay or checkpoint validation.

### The typed store boundary owns reading mechanics

`store/read.rs` and its cursors own key construction, scan bounds, framing,
protobuf decoding, and admission of decoded working allocations. Transaction
read adapters perform domain projection. Catalog consumers request typed
records rather than assembling raw keys and repeating decoding logic.

Fetch geometry and cache admission remain independent. Callers choose their
read intent at the operation boundary, and the typed reader carries that
choice through all scan segments. Specialized point readers can select a
fixed seek policy. Selecting a table is not itself a retention policy.

The execution sequence is:

```text
pinned read scope
  -> typed read request and explicit policy
  -> bounded cursor of reserved decoded records
  -> domain consumer
```

Parquet access remains exclusively in `data_file`. It uses the same admission
vocabulary without acquiring catalog keyspace knowledge.

### Ownership follows useful lifetimes

Three lifetimes remain explicit:

| Lifetime | Owner and validity |
|---|---|
| Storage reuse | Existing per-store Foyer block cache and immutable block identity |
| Cross-operation derived results | Existing revision-aware lookup facilities and retention budget |
| One operation | Bounded records and table context under its pinned read point |

`Reserved<T>` carries a uniquely owned record and working allowance.
`WorkingValue<T>` is used when operation consumers genuinely share an
allocation. Existing retention-budget `Shared<T>` carries cached lookup
results, including values held after eviction. These have different admission
and failure rules; they are not collapsed into one universal cache wrapper.

Consumers borrow or share decoded values through internal stages. Ownership
conversion occurs at a mutation or public API boundary that requires it.
An explicit transfer into a separately accounted page moves the value and
its reservation together. No new helper is introduced for each record kind.

### Keep the cache architecture

Keep the per-store Foyer block cache and Parquet auxiliary cache, with their
existing process budget shares. They serve different storage representations.
The block cache cannot replace domain-level snapshot checks, and the auxiliary
cache does not become a catalog-record repository.

There is no general decoded catalog cache added by this refactor. Existing
revision-aware results remain shared, and bounded operation-local reuse
removes known duplicate work. A new cross-operation cache must demonstrate
that avoided lookup, decoding, and allocation costs exceed cache lookup,
retention, and memory-pressure costs.

### Telemetry follows the operation and storage boundary

Policy types contain policy only. `telemetry` owns counters and reporting;
operations identify their store, job or operation kind, and read revision
where applicable. High-cardinality identifiers belong in diagnostic traces,
not unbounded metric labels.

Report logical lookup and scan counts, cache hits by tier, admission and
bypass activity, decoded records and estimated live bytes, and physical
remote requests separately. Instrument requests at the remote boundary so
future local object-store caching cannot make local hits look like S3 GETs.

Use sampled CPU profiles and dedicated harnesses to separate protobuf decode,
allocation, and copying from I/O wait. Timed asynchronous reads are wall time,
not decode CPU time. Validate reporting overhead alongside its usefulness.

Compare cold reads, warm repeated reads, bulk backfill, concurrent commits,
and revision churn. Record latency, remote requests and bytes, CPU time,
and peak retained memory at the same memory budget. Results and reproducible
commands belong in `docs/benchmarks.md`; the evaluation narrative belongs in
the implementing PR.

Object-store GET telemetry counts calls below Moraine's caches, including
explicit retries. The supplied store may itself cache or retry; these counters
are not an HTTP request census. Conditional GETs and `NotModified` responses
are reported separately and do not imply timer polling. Multi-range data
reads are counted as batch calls, preserving the supplied store's coalescing.
Use endpoint access logs for exact remote request counts.

`store::value::tests::measure_decoding_and_shared_reuse` measures synchronous
thread CPU and allocations for decode, deep clone, and shared ownership. It
excludes I/O; asynchronous scan latency is not decode CPU. Existing reader,
lookup, and publication harnesses cover the end-to-end paths at fixed budgets.
