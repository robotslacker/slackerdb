# RFC 0011: Commit-log seam

## Summary

Moraine is single-writer, and its single-writer path is complete on its own. A
bucket-resident commit log, which lets several processes commit to one lake,
lives in a separate library and plugs into one boundary in this crate: a
provider trait the library implements, a commit store the catalog commits
through, and the hooks the catalog hands back. The offer, fold, flush, truncate,
and maintenance loop lives in the library. Nothing on disk changes.

## Seam boundary

The seam is the module `crates/moraine/src/commit_log.rs` and the two places the
catalog calls through it: committing a batch, and opening a store or reader with
a provider present. The catalog decides nothing about slots. It derives the
sequence a batch names, stamps the format, supplies the hooks, and calls
`write_at`.

Every byte that crosses the seam is opaque to the library. A `SlotWrite` is a
key and an optional value. A `SlotCommit` is a batch of writes under a
committer-minted `transaction_id`, with its `validated_head` and the DuckLake
`changes_made` of the snapshot it mints. A `SlotEnvelope` is the commits that
won one slot, in order.

The catalog configures every SlateDB store and reader. A provider completes
fixed reader construction so it can capture and protect its log boundary.
`ReaderSession::can_reuse` optionally confirms that an existing protected reader
still includes every durable commit, without advancing it. The default is false.
The catalog serializes scope acquisition and retains the latest reader only;
old scopes keep their own references. A successfully opened cut becomes the
next replay seed even if the post-build probe finds a newer commit. The next
acquisition still probes before reusing that cut. Probe errors fail acquisition
rather than serving potentially stale state. Sessions are minted over the same
retry-wrapped store handles as their readers, preserving storage identity.
Each scope collection retains one session for its anchor, freshness checks,
cold opens, and incremental successors. Different opens retain independent
sessions; each view still receives its own fixed WAL boundary and replay-memory
reservation.

`ReaderSession::open_incremental_reader` may create a successor from an existing
fixed reader. Its protection must be independently retained, its captured view
must remain fixed, and shared replay buffers must retain their memory admission.
A provider may share checkpoint ownership if closing one view cannot invalidate
another, and if its storage collector retains everything every view needs.
Returning `None` declines this optimization and opens a fresh reader after
retiring an unused cached reader. Errors fail acquisition and leave old scopes
unchanged. Providers need no new implementation unless they opt in.

## Commit store

`CommitStore` is the write every process shares, over the store or reader the
catalog opened.

| Method | Role |
|---|---|
| `adopted` | Whether a store's stamp holds the log's first slot. |
| `adopt(stamp)` | Races `stamp` for the first slot. Returns `SlotAdoption::Adopted` or `SlotAdoption::AdoptedByPeer(envelope)`. Only a holder may call it. A follower gets `Error::Constraint`. |
| `write_at(sequence, commit)` | Offers `commit` as the slot at `sequence`. Returns `SlotOffer`. |
| `fold_tail` | Folds what landed past this process's cursor into a held store, or refreshes a followed reader. Returns the slot count. |
| `close` | Writes a held store out, lets it go, and closes the store or reader beneath. |

`write_at` is the commit path through the log. The caller derives `sequence`
from the state the commit was prepared against. The sequence may be at most one
past what this process's store knows. A stale head names a taken slot and loses.

`SlotOffer::Won { sequence }` means the validated commit durably holds the slot.
Reader refresh, checkpoint acquisition, flushing, and compaction cannot turn a
known win into an unknown outcome. A lost slot requires a fresh fixed view and
revalidation; the catalog never writes a logged batch into SlateDB itself.

`adopted` and `adopt` serve the open path. `fold_tail` serves demotion.

## Provider and sessions

`CommitLogProvider` is what the library hands the catalog.

| Method | Returns |
|---|---|
| `writer_session(log_store, path)` | A fresh `WriterSession` for one read-write open. |
| `reader_session(log_store, path)` | A fresh `ReaderSession` including durable WAL for one read-only open. |
| `holding(db, session, hooks)` | A `CommitStore` over a writer the catalog opened with the session's plug: a holder, into which every slot folds. |
| `following(reader, session, hooks)` | A `CommitStore` over a reader the catalog opened with the session's plug: a follower, whose writes land as slots. |
| `garbage_collector(log_store, path)` | The `WalGc` plug SlateDB's collector truncates the log through. |
| `external_compaction` | Whether another process compacts the stores opened over this provider. Defaults to `false`. |

A session is the cursor one open shares with its plug. `WriterSession` yields
`writer_init`, the SlateDB `WriterInit` the `Db` is built with, and answers
`adopted` before the store is built. The plug replays the log in place of the
store's own log, so a store on a log nobody has adopted drains its own log into
the tree first. `ReaderSession` yields `reader`, the SlateDB `WalReader` the
`DbReader` is built with, and `open_fixed_reader`, which captures a protected
fixed view for a transaction. Both carry `as_any`.

A read-write open with a provider commits as an independent follower using fixed
transaction views. When the log is not adopted, the open first takes the store
as a holder, adopts, and closes it. The catalog builds a holder only for
adoption and demotion. Every other hold is the library's, through the hooks.

When `external_compaction` returns `true`, a writer starts neither SlateDB's
compactor nor its collector, the same as `CatalogOptions::external_compaction`.

## Catalog hooks

`CatalogHooks` is what the catalog hands the library with a store or reader.

| Field | Content |
|---|---|
| `take: Arc<dyn TakeStore>` | How the library opens the store as its writer. |
| `inspect: Inspect` | A check run on every slot before it is folded. A refused slot is not folded and the fold stops with the refusal. |
| `path` | The store's path, as it was opened. |
| `object_store` | The store's object store, as it was opened. |

`TakeStore::take` opens the store as its writer through the catalog's own writer
open, over a fresh writer session from the provider, and the open's replay is
the fold. The enterprise runner checks every subspace's L0 pressure before
opening; core does not choose whether a maintenance fold should run.

The catalog's `inspect` is the head-stamp check: every slot past the first
carries one `sys/head` write. Any other count is `Error::Corruption`.

Flush thresholds, polling, retention, and cleanup delays belong to the
enterprise provider. Core carries no corresponding options or settings record.
`CommitStore::maintenance_batch_completed` is an awaited, default no-op hook
after a bounded reclamation batch. Enterprise implements its pacing; core owns
key selection, scanning, and durable deletion.

`ReaderSession::open_fixed_reader` receives the catalog-configured reader
builder, reader options, and administrator. The provider captures and protects
the durable log boundary and returns a fixed reader that owns its checkpoint
lifetime. The catalog retains that reader across every read in one transaction
and closes it when the last scope releases it. Both read scopes and commit
preparation use this surface; no provider publication hook is involved.

The provider owns maintenance scheduling. The core carries no fold cadence or
cadence-compaction setting. `CatalogOptions::external_compaction` suppresses
SlateDB's built-in compactor and collector; a provider can also declare that
ownership through `CommitLogProvider::external_compaction`, including when a
registered provider serves attaches whose options it cannot configure.

Staged transaction creation is asynchronous because acquiring a protected fixed
view performs object-store operations. The DuckDB ABI remains synchronous and
runs acquisition through its cancellable runtime boundary.

## Catalog entry points

`Catalog::commit_log_hooks(&object_store, &options) -> CatalogHooks` returns
the hooks as a live catalog would hand them, including `take` for opening
a writer without a live catalog. A live catalog keeps its commit store private;
only writer and reader sessions support provider downcasting.

Enterprise owns demotion: check the stored requirement, enforce L0 headroom,
open a writer through the hooks, fold and reject continuing writes, stamp the
transition, close the writer, then remove log objects. All committers must stay
stopped throughout. Errors close the acquired writer before returning.

`Catalog::requires_commit_log` inspects the stored format without adoption.
`Catalog::detach_commit_log` validates the format, clears its log requirement,
and flushes the stamp through a caller-held writer. Core retains the key layout,
format-version rules, and durable transition; enterprise retains retry and log
cleanup orchestration. An already detached catalog skips writer acquisition.

## Provider registration

A host supplies a provider one of two ways.

1. Per open, through `CatalogOptions::commit_log`.
2. Per process, through `moraine::register_commit_log(provider)`, which stores
   it in a `OnceLock`. A second registration is `Error::Configuration`.

An open uses the option when set, else the registration, else nothing. There is
no way to ignore the registration for one open. The registration route is how
the DuckDB extension is reached: it cannot construct a private crate's provider,
so a library linked into the extension registers one at load.

## Format stamp

Format 10 marks a commit-log catalog. Formats 11 and 12 mark one through the
`commit_log_batch_origin` field of the format stamp. `uses_commit_log` is true
when the version is 10 or the origin is set. Adoption stamps the format at
`max(current, 10)` and records the head's batch counter as
`commit_log_batch_origin`. Demotion clears the origin and preserves the
directories formats 11 and 12 add.

`validate_format` refuses a format newer than the binary first, then refuses a
commit-log format when no provider is present, as `Error::Migration` naming the
library. Maintenance, migration, and the log-store move open stores without
consulting the provider, and reach a log-resident store only through this
refusal.

## Log store and slot sequence

The log lives in the object store the catalog records as its log store: the
catalog store itself unless `CatalogOptions::wal_store` names a separate one.
Every provider method receives that store wrapped in the catalog's retrying
transport, with the catalog's path within it. `Catalog::move_wal_store` keeps
its meaning.

A committer's plug reports a slot served a moment before SlateDB applies its
rows, so the sequence a batch races is derived from the state the commit was
prepared against. Every slot past the first carries one head stamp, and the
head's batch counter advances by one per slot. Adoption records the counter the
first slot stands on in the format stamp. Slot `k` carries the head stamp at
`batch_origin + k - 1`, and a batch stamping the head at `batch_seq` races slot
`batch_seq - batch_origin + 1`. A batch with no head stamp is
`Error::Corruption`.

## Attach options

| Option | Effect |
|---|---|
| `READER_POLL_INTERVAL_MS` | How often a native read-only attach discovers a new publication; logged views always capture fresh state. |

The attach entry point `moraine_attach_with_options` carries the native reader
publication interval. Logged catalog views always capture the durable boundary;
there is no opt-in tail mode or catch-up pacing. The base reader keeps SlateDB's
managed checkpoint advancement so an idle catalog does not retain its opening
WAL range forever; transactions never use that advancing view.

## Parity behaviors

- Committers do not hold a writer after adoption. Read scopes and commit
  preparation acquire protected fixed views through the provider.
- A lost race returns the winning slot; the catalog acquires a fresh view and
  revalidates before another offer.
- A known durable slot completes acknowledgement. No live-reader catch-up is
  required, and the next fixed view includes it.
- Providers schedule independent finite writer passes. The provider owns
  replay, flush, compaction, collection, and shutdown; failure leaves durable
  slots for a later pass.
- Demote takes a lake back off its log. A demoted lake is refused re-adoption.

## Errors

| Case | Error |
|---|---|
| A second `register_commit_log` | `Error::Configuration` |
| A commit-log format opened without a provider | `Error::Migration` |
| A won slot this process's store could not take | `Error::CommitOutcomeUnknown` naming the sequence. A reopen folds it. |
| Another process took a held store | `Error::Fenced` |
| An invalid envelope, or a wrong head-stamp count | `Error::Corruption` |
| `adopt` on a follower, or on a log adopted already | `Error::Constraint` |

## Compatibility

The on-disk format, the slot contents, the WAL-id base, and the format stamp are
unchanged by the seam. The in-tree provider is a test fixture.

## Tests

- A store stamped for the log is refused without a provider, naming the library.
- One registration succeeds, a second is refused, and an open carrying its own
  provider never consults the registered one.
- A committer adopts an empty log and commits through it, and a tailing
  read-only open is served the slots.
- A lost race is served the winner before the retry lands.
- The provider takes the store through the hooks and folds, and the
  manifest's replay point moves.
- A demoted lake opens without its provider, and demoting needs the provider.

## Alternatives

- **Keep the offer-and-fold loop in this crate beside the library's.** Two
  implementations of one protocol drift, and only the library's runs under fault
  simulation. Rejected.
