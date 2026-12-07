//! Opening, bootstrap, and snapshot materialization. The commit cycle
//! itself builds on these.

use std::{
    collections::{BTreeSet, HashSet},
    sync::Arc,
    time::{Duration, Instant},
};

use futures::{StreamExt, TryStreamExt, stream};
use slatedb::{
    Db, DbReader, DbTransaction, IsolationLevel,
    config::{FlushOptions, FlushType},
};
use tracing::{debug, info, warn};
use uuid::Uuid;

#[cfg(test)]
use crate::store::read::RecordSet;

mod pacer;

pub(crate) use pacer::FlushPacer;

use crate::{
    catalog::{
        CatalogSnapshot, SnapshotId, Store, Timestamp,
        projection::{
            ProjectionCache, fold_committed_batch, invalidate_head_view, migration_clear_at,
            note_migration_clear, raise_format_floor,
        },
    },
    commit_log::{
        CommitStore, LogCommitter, SlotAdoption, SlotCommit, SlotOffer, SlotWrite,
        mint_transaction_id,
    },
    error::{Error, Result},
    store::{
        StagedBytes,
        cache::CacheCounters,
        handle::{ReadHandle, ScanOrder, ScanShape},
        key::{self, EntityKey, Key, SysKey},
        open::StoreBuilder,
        proto, read, value,
    },
    telemetry::{STALL_INTERVAL, reporting_phase},
    transaction::{
        index_maintenance, inline,
        operations::{ChangeSet, Operation},
        session::CommitSession,
        verbs::{Transaction, TransactionParts},
    },
};

/// The original structural layout; later rewrites raise the readable floor.
pub(crate) const FORMAT_VERSION: u64 = 1;
/// The earliest format containing inline chunk row-range locators.
pub(crate) const FORMAT_WITH_INLINE_CHUNK_DIRECTORY: u64 = 6;
/// Inline tombstones retain each deletion snapshot under its own key.
pub(crate) const FORMAT_WITH_INLINE_TOMBSTONE_HISTORY: u64 = 9;
/// The store's commits are slot objects in a bucket-resident commit log, and
/// the store is their fold. Opening one needs the commit-log library's plugs;
/// a binary without them must refuse rather than commit past the log.
pub(crate) const FORMAT_WITH_COMMIT_LOG: u64 = 10;
/// The highest format this binary understands. It opens any store in
/// `MIN_FORMAT_VERSION..=MAX_FORMAT_VERSION` and refuses a newer one.
pub(crate) const MAX_FORMAT_VERSION: u64 = FORMAT_WITH_ORPHAN_DELETION;
/// File publication honors durable orphan-deletion reservations.
pub(crate) const FORMAT_WITH_ORPHAN_DELETION: u64 = 13;
/// Current schemas and tables have an atomic exact-name directory.
pub(crate) const FORMAT_WITH_NAMES: u64 = 11;
/// Current delete files have an atomic target-data-file directory.
pub(crate) const FORMAT_WITH_DELETE_TARGETS: u64 = 12;
/// The lowest format this binary reads directly; a store below it must be
/// migrated up first. Rises only when a format rewrites the keyspace.
pub(crate) const MIN_FORMAT_VERSION: u64 = FORMAT_WITH_INLINE_TOMBSTONE_HISTORY;
/// Bounded internal retries before a benign race is reported as a
/// conflict.
pub(crate) const MAX_COMMIT_ATTEMPTS: usize = 10;

/// Delay before the second commit attempt, in microseconds; each further
/// retry doubles it, up to [`RETRY_BACKOFF_MAX_MICROS`].
const RETRY_BACKOFF_BASE_MICROS: u64 = 2_000;
/// Ceiling on one retry's delay.
const RETRY_BACKOFF_MAX_MICROS: u64 = 50_000;

/// Intervening snapshot records read concurrently after a lost head race.
const INTERVENING_READ_CONCURRENCY: usize = 64;

/// Changelog and current-record reads kept in flight by an incremental head
/// refresh; sized for a remote object store.
#[cfg(test)]
const REFRESH_READ_CONCURRENCY: usize = 256;

/// How long to wait before re-running `attempt` (0-based; the first attempt
/// never waits): exponential to the cap, plus jitter of up to the base
/// delay.
pub(crate) fn retry_backoff(attempt: usize) -> Duration {
    if attempt == 0 {
        return Duration::ZERO;
    }
    let doublings = u32::try_from(attempt - 1).unwrap_or(u32::MAX).min(31);
    let step = RETRY_BACKOFF_BASE_MICROS
        .saturating_mul(1_u64 << doublings)
        .min(RETRY_BACKOFF_MAX_MICROS);
    let jitter = now_micros().unsigned_abs() % RETRY_BACKOFF_BASE_MICROS;
    Duration::from_micros(step.saturating_add(jitter))
}

/// Current time in microseconds since the Unix epoch, the width the
/// snapshot record stores.
pub(crate) fn now_micros() -> i64 {
    Timestamp::now().as_micros()
}

/// How long the write that holds the store's flight slot may stall before
/// its batch is given up on. The slot admits one batch at a time, so a
/// write that never returns would close the store to every later commit;
/// giving up reports the batch's fate as unknown, which is what it is, and
/// keeps the store answering. Long enough that only a genuine stall
/// reaches it: a healthy write returns in milliseconds, and this one has
/// already been reported [stalled](STALL_INTERVAL) thirty times over.
const FLIGHT_WRITE_DEADLINE: Duration = Duration::from_mins(5);

/// How a durable commit's bytes reach object storage.
#[derive(Clone, Default)]
pub(crate) enum CommitDurability {
    /// Hand the batch to the store and wait for its flush timer to carry it
    /// out. Only a store opened with the timer running may take this route;
    /// a catalog's writer runs without one and paces its flushes instead.
    #[default]
    OnFlushInterval,
    /// Flush through the writer's pacer: at once when the spacing has
    /// elapsed, else with the one flush deferred to when it does.
    Paced(Arc<FlushPacer>),
}

/// Commits `tx` and waits for the batch to reach object storage, by the
/// route `durability` names. The wait is unbounded: the store retries the
/// write indefinitely, and a deadline could not retract a batch that still
/// lands.
pub(crate) async fn commit_durable(
    tx: DbTransaction,
    operation: &'static str,
    staged: StagedBytes,
    durability: &CommitDurability,
) -> std::result::Result<Option<slatedb::WriteHandle>, slatedb::Error> {
    let handle = reporting_stalls(operation, staged, tx.commit()).await?;
    await_durable(handle.clone(), operation, staged, durability, 1).await?;
    Ok(handle)
}

/// Waits for `handle`'s already-visible batch to reach object storage by
/// the route `durability` names; an empty batch has no handle and nothing
/// to wait for. The wait is unbounded, as [`commit_durable`]'s is.
pub(crate) async fn await_durable(
    handle: Option<slatedb::WriteHandle>,
    operation: &'static str,
    staged: StagedBytes,
    durability: &CommitDurability,
    commits: usize,
) -> std::result::Result<(), slatedb::Error> {
    let Some(handle) = handle else {
        return Ok(());
    };
    match durability {
        CommitDurability::OnFlushInterval => {
            reporting_stalls(operation, staged, handle.await_durable()).await
        }
        // The flush the pacer performs or waits for is what puts the
        // batch in object storage.
        CommitDurability::Paced(pacer) => {
            reporting_stalls(operation, staged, pacer.await_durable(handle, commits)).await
        }
    }
}

/// Awaits `write`, naming `operation` and the batch's `staged` size in the
/// log every [`STALL_INTERVAL`] the wait runs long.
async fn reporting_stalls<T>(
    operation: &'static str,
    staged: StagedBytes,
    write: impl Future<Output = std::result::Result<T, slatedb::Error>>,
) -> std::result::Result<T, slatedb::Error> {
    let mut write = Box::pin(write);
    let mut waited = Duration::ZERO;
    loop {
        if let Ok(outcome) = tokio::time::timeout(STALL_INTERVAL, &mut write).await {
            return outcome;
        }
        waited = waited.saturating_add(STALL_INTERVAL);
        warn!(
            operation,
            waited_seconds = waited.as_secs(),
            staged_bytes = staged.0,
            "still waiting for object storage to accept a durable write; the batch goes as one \
             request and is retried indefinitely, so it will not fail on its own"
        );
    }
}

/// Refuses a store this binary must not touch: mid-migration, a format
/// newer/older than it understands, or one whose commits live in a commit
/// log when `log_resident` says no provider is present. `None` format
/// means the store is empty and needs bootstrap.
pub(crate) async fn validate_format(
    tx: ReadHandle<'_>,
    log_resident: bool,
) -> Result<Option<proto::FormatValue>> {
    let (migration, format) = futures::try_join!(read::read_migration(tx), read::read_format(tx))?;
    if migration.is_some() {
        return Err(Error::Migration(
            "store is mid-migration; refusing to open — Catalog::migrate resumes it from the \
             durable cursor, and takes a store path rather than an open catalog, so it runs \
             against a store no attach will touch"
                .to_string(),
        ));
    }
    match format {
        Some(format) if format.format_version > MAX_FORMAT_VERSION => {
            Err(Error::Migration(format!(
                "store format {} is newer than this binary understands (max {MAX_FORMAT_VERSION}); upgrade the binary",
                format.format_version
            )))
        }
        Some(format) if uses_commit_log(&format) && !log_resident => {
            Err(Error::Migration(format!(
                "store format {} keeps its commits in a bucket-resident commit log; opening it needs the commit-log library linked in and registered, or the lake demoted off its log by a binary that has it",
                format.format_version
            )))
        }
        Some(format) if format.format_version < MIN_FORMAT_VERSION => {
            Err(Error::Migration(format!(
                "store format {} predates this binary's minimum ({MIN_FORMAT_VERSION}); \
             migrate it up with Catalog::migrate, which takes a store path rather than an \
             open catalog and so runs on this same binary against the store it refuses to \
             open",
                format.format_version
            )))
        }
        Some(format) => Ok(Some(format)),
        None => Ok(None),
    }
}

/// Whether a format stamp requires the bucket-resident commit log.
pub(crate) fn uses_commit_log(format: &proto::FormatValue) -> bool {
    format.format_version == FORMAT_WITH_COMMIT_LOG || format.commit_log_batch_origin.is_some()
}

/// The log store the catalog records, `None` when its log is in the
/// catalog store.
pub(crate) async fn recorded_wal_store(tx: ReadHandle<'_>) -> Result<Option<String>> {
    Ok(read::read_global_options(tx)
        .await?
        .and_then(|options| options.options.get("wal_path").cloned()))
}

/// Validates the store an open found and primes what its first statement
/// reads, in one batch: the format stamp and migration marker, the
/// recorded log store, the newest snapshot record, and one entry of every
/// other segment `manifest` lists. Each sits in a different subspace, so one
/// round of table opens serves them all. Returns the format, or `None` for
/// a store no writer has initialized.
pub(crate) async fn validate_and_prime(
    tx: ReadHandle<'_>,
    wal_path: Option<&str>,
    log_resident: bool,
    manifest: &slatedb::manifest::VersionedManifest,
) -> Result<Option<proto::FormatValue>> {
    let segments = crate::store::census::manifest_bytes(manifest).segments;
    let (format, recorded, (), ()) = futures::try_join!(
        validate_format(tx, log_resident),
        recorded_wal_store(tx),
        prime_newest_snapshot(tx),
        warm_written_segments(tx, &segments),
    )?;
    let Some(format) = format else {
        return Ok(None);
    };
    check_wal_store(recorded.as_deref(), wal_path)?;
    Ok(Some(format))
}

/// Reads the newest snapshot record into the cache, best-effort: every
/// statement resolves its snapshot from it, so the first owes no table
/// open for it.
async fn prime_newest_snapshot(tx: ReadHandle<'_>) -> Result<()> {
    let primed = async {
        let mut newest = tx
            .scan_prefix_ordered(
                key::subspace_prefix(key::Subspace::Snapshot),
                ..,
                ScanShape::seek().retain(),
                ScanOrder::Descending,
            )
            .await?;
        newest.next().await?;
        Ok::<(), slatedb::Error>(())
    };
    if let Err(error) = primed.await {
        debug!(%error, "could not prime the newest snapshot; the first statement reads it");
    }
    Ok(())
}

/// Reads one entry of every written segment, best-effort, so the first
/// statement's reads of any subspace find their SST metadata resident.
async fn warm_written_segments(
    tx: ReadHandle<'_>,
    segments: &[crate::store::census::SegmentSize],
) -> Result<()> {
    let _ = crate::store::open::warm_written_segments(tx, segments).await;
    Ok(())
}

/// Writes `db`'s memtable out as a sorted-string table in the catalog
/// store, which is what carries what the log holds into that store and
/// moves the store's replay point past it.
pub(crate) async fn flush_memtable(db: &Db) -> Result<()> {
    db.flush_with_options(FlushOptions {
        flush_type: FlushType::MemTable,
    })
    .await
    .map_err(Error::from)
}

/// [`validate_wal_store`] against an already-open `db`, for the verbs that
/// open the writer themselves rather than through
/// [`open_initialized`].
pub(crate) async fn verify_wal_store(db: &Db, configured: Option<&str>) -> Result<()> {
    let tx = db.begin(IsolationLevel::Snapshot).map_err(Error::from)?;
    let checked = validate_wal_store(ReadHandle::Tx(&tx), configured).await;
    tx.rollback();
    checked
}

/// Refuses an open whose write-ahead log store is not the one the catalog
/// records. Either way round the log would be replayed from the wrong
/// store, and whatever the other one holds lost silently; moving it is
/// [`move_wal_store`](crate::Catalog::move_wal_store)'s job, which drains
/// the log it leaves behind first.
pub(crate) async fn validate_wal_store(tx: ReadHandle<'_>, configured: Option<&str>) -> Result<()> {
    check_wal_store(recorded_wal_store(tx).await?.as_deref(), configured)
}

/// Refuses an open whose log store disagrees with the one the catalog
/// records.
fn check_wal_store(recorded: Option<&str>, configured: Option<&str>) -> Result<()> {
    match (recorded, configured) {
        (Some(recorded), None) => Err(Error::Configuration(format!(
            "this catalog keeps its write-ahead log on `{recorded}`, so every open has to name \
             that store (`CatalogOptions::wal_store`, or the extension's `WAL_PATH`); \
             `move_wal_store` is what brings the log back into the catalog store"
        ))),
        (None, Some(configured)) => Err(Error::Configuration(format!(
            "this catalog keeps its write-ahead log in the catalog store, and this open names \
             `{configured}`; where the log lives is recorded in the catalog, so move it with \
             `move_wal_store` rather than at an open, which would leave the log it already \
             holds unread"
        ))),
        (Some(recorded), Some(configured)) if recorded != configured => {
            Err(Error::Configuration(format!(
                "this catalog keeps its write-ahead log on `{recorded}` and this open names \
                 `{configured}`; open it against the store it records, which holds the commits \
                 no sorted-string table carries yet, or move the log with `move_wal_store`"
            )))
        }
        _ => Ok(()),
    }
}

/// Stages the initial state of an empty store into `tx`: format stamp,
/// snapshot 0, the `main` schema record, the global option record
/// (`encrypted` as `"true"`/`"false"`, plus `data_path` and `wal_path`
/// when given), and the head pointer.
fn stage_bootstrap(
    tx: &DbTransaction,
    encrypted: bool,
    data_path: Option<&str>,
    wal_path: Option<&str>,
) -> Result<StagedBytes> {
    let mut writes: Vec<StagedWrite> = Vec::with_capacity(5);
    let mut stage = |key: Key, bytes: Vec<u8>| writes.push((key.encode(), Some(bytes)));
    stage(
        Key::Sys(SysKey::Format),
        value::encode_value(&proto::FormatValue {
            format_version: MAX_FORMAT_VERSION,
            writer_version: env!("CARGO_PKG_VERSION").to_string(),
            commit_log_batch_origin: None,
        }),
    );
    // Bootstrap's snapshot records minting `main`.
    let mut bootstrap_changes = ChangeSet::default();
    bootstrap_changes.created_schemas.insert("main".to_string());
    stage(
        Key::Snapshot { snapshot_id: 0 },
        value::encode_value(&proto::SnapshotValue {
            snapshot_id: 0,
            snapshot_time_micros: now_micros(),
            schema_version: 0,
            next_catalog_id: 1,
            next_file_id: 0,
            changes_made: bootstrap_changes.to_changes_made(),
            author: None,
            commit_message: None,
            commit_extra_info: None,
            schema_changed_table_ids: Vec::new(),
            deleted_data_file_ids: Vec::new(),
            deletes_untargeted_files: false,
        }),
    );
    stage(
        Key::current(EntityKey::Schema { schema_id: 0 }),
        value::encode_value(&proto::SchemaValue {
            schema_id: 0,
            schema_uuid: Uuid::new_v4().to_string(),
            begin_snapshot: 0,
            end_snapshot: None,
            schema_name: "main".to_string(),
            path: "main/".to_string(),
            path_is_relative: true,
            parent_schema_id: None,
        }),
    );
    let mut options = std::collections::HashMap::from([
        (
            "encrypted".to_string(),
            if encrypted { "true" } else { "false" }.to_string(),
        ),
        // The catalog shape this store serves. A store written before this
        // was recorded has no row, which reads as the same version.
        (
            "version".to_string(),
            crate::catalog::CATALOG_VERSION.to_string(),
        ),
    ]);
    if let Some(path) = data_path {
        options.insert("data_path".to_string(), path.to_string());
    }
    if let Some(path) = wal_path {
        options.insert("wal_path".to_string(), path.to_string());
    }
    stage(
        Key::current(EntityKey::Option {
            scope_kind: 0,
            scope_id: 0,
        }),
        value::encode_value(&proto::OptionScopeValue { options }),
    );
    stage(
        Key::Sys(SysKey::Head),
        value::encode_value(&proto::HeadValue {
            snapshot_id: 0,
            batch_seq: 0,
        }),
    );

    writes.push((
        Key::Name(crate::store::key::NameKey {
            kind: crate::store::key::NameKind::Schema,
            parent: 0,
            name: "main".into(),
            entity_id: 0,
        })
        .encode(),
        Some(Vec::new()),
    ));
    stage_writes(tx, &writes)
}

/// How many attempts an open that is fenced while creating the catalog
/// gets before the fence reaches the caller. Every attempt takes the
/// writer epoch in turn, so the count stays small.
const GENESIS_ATTEMPTS: u32 = 3;

/// Why an open attempt returned no catalog.
enum OpenFailure {
    /// Fenced while creating the catalog; nothing was written.
    FencedAtGenesis(Error),
    /// Anything else: opening again would reach the same answer.
    Fatal(Error),
}

/// Opens the store, bootstrapping an empty one in one atomic batch under
/// conflict detection; a lost bootstrap race re-validates instead of
/// double-initializing. Every exit that does not commit rolls back. Only a
/// genesis displaced by another initializer re-attempts, up to
/// [`GENESIS_ATTEMPTS`]; a fence anywhere else is the caller's to handle.
/// Returns the format version the store stands at, already validated.
pub(crate) async fn open_initialized(
    store: StoreBuilder<'_>,
    encrypted: bool,
    data_path: Option<&str>,
    wal_path: Option<&str>,
    flush_spacing: Duration,
    log_resident: bool,
) -> Result<(Db, Arc<CacheCounters>, u64, Arc<FlushPacer>)> {
    let mut attempt = 1;
    loop {
        match open_attempt(
            &store,
            encrypted,
            data_path,
            wal_path,
            flush_spacing,
            log_resident,
        )
        .await
        {
            Ok(opened) => return Ok(opened),
            Err(OpenFailure::Fatal(err)) => return Err(err),
            Err(OpenFailure::FencedAtGenesis(err)) => {
                if attempt == GENESIS_ATTEMPTS {
                    return Err(err);
                }
                warn!(
                    attempt,
                    "another writer took the store over while this open was creating the \
                     catalog; nothing was written, so this open re-attempts"
                );
                attempt += 1;
            }
        }
    }
}

/// One attempt at [`open_initialized`], separating the fence that a second
/// attempt can get past from the failures it cannot.
async fn open_attempt(
    store: &StoreBuilder<'_>,
    encrypted: bool,
    data_path: Option<&str>,
    wal_path: Option<&str>,
    flush_spacing: Duration,
    log_resident: bool,
) -> std::result::Result<(Db, Arc<CacheCounters>, u64, Arc<FlushPacer>), OpenFailure> {
    let started = Instant::now();
    let (db, counters) = store.open_writer().await.map_err(OpenFailure::Fatal)?;
    let pacer = FlushPacer::new(db.clone(), flush_spacing);
    info!(
        writer_open_ms = crate::telemetry::milliseconds(started.elapsed()),
        "opened the store read-write"
    );
    let tx = begin_snapshot(&db)?;

    let manifest = db.status().current_manifest;
    match validate_and_prime(ReadHandle::Tx(&tx), wal_path, log_resident, &manifest).await {
        Ok(Some(format)) => {
            tx.rollback();
            return Ok((db, counters, format.format_version, pacer));
        }
        Ok(None) => {}
        Err(err) => {
            tx.rollback();
            return Err(OpenFailure::Fatal(err));
        }
    }

    let staged = match stage_bootstrap(&tx, encrypted, data_path, wal_path) {
        Ok(staged) => staged,
        Err(err) => {
            tx.rollback();
            return Err(OpenFailure::Fatal(err));
        }
    };

    let durability = CommitDurability::Paced(Arc::clone(&pacer));
    match commit_durable(tx, "bootstrap", staged, &durability).await {
        Ok(_) => {
            // The record naming the log store cannot be left in that log
            // alone: an open handed the wrong one, or none, would find no
            // catalog here and bootstrap a second one over this.
            if wal_path.is_some()
                && let Err(error) = flush_memtable(&db).await
            {
                return Err(OpenFailure::Fatal(error));
            }
            info!(
                encrypted,
                data_path, wal_path, "bootstrapped a fresh catalog store"
            );
            Ok((db, counters, MAX_FORMAT_VERSION, pacer))
        }
        Err(err) if err.kind() == slatedb::ErrorKind::Transaction => {
            // Lost the bootstrap race: someone initialized concurrently.
            let tx = begin_snapshot(&db)?;
            let manifest = db.status().current_manifest;
            let validated =
                validate_and_prime(ReadHandle::Tx(&tx), wal_path, log_resident, &manifest).await;
            tx.rollback();
            match validated {
                Ok(Some(format)) => Ok((db, counters, format.format_version, pacer)),
                Ok(None) => Err(OpenFailure::Fatal(Error::Corruption(
                    "bootstrap race left the store uninitialized".to_string(),
                ))),
                Err(err) => Err(OpenFailure::Fatal(err)),
            }
        }
        Err(err) if err.kind() == slatedb::ErrorKind::Closed(slatedb::CloseReason::Fenced) => {
            Err(OpenFailure::FencedAtGenesis(err.into()))
        }
        Err(err) => Err(OpenFailure::Fatal(err.into())),
    }
}

/// Begins a snapshot-isolated transaction for an open attempt. A fence
/// caught here is fatal: nothing has been staged yet.
fn begin_snapshot(db: &Db) -> std::result::Result<DbTransaction, OpenFailure> {
    db.begin(IsolationLevel::Snapshot)
        .map_err(|err| OpenFailure::Fatal(Error::from(err)))
}

/// Opens the store on its own log, replaying whatever that log holds, and
/// flushes it into the tree, so a plug that replaces the log afterwards
/// skips nothing a crashed writer left behind.
pub(crate) async fn drain_own_log(store: StoreBuilder<'_>) -> Result<()> {
    let (db, _counters) = store.open_writer().await?;
    flush_memtable(&db).await?;
    db.close().await.map_err(Error::from)?;
    info!("drained the store's own log ahead of adopting the commit log");

    Ok(())
}

/// Adopts the log for a store below the log-resident format: flushes what
/// the store holds, then races the format stamp at the first slot through
/// `store`, which applies whichever stamp holds it. Returns the format the
/// store is at after.
pub(crate) async fn adopt_commit_log(store: &dyn CommitStore, db: &Db, format: u64) -> Result<u64> {
    if read::read_format(ReadHandle::Writer(db))
        .await?
        .as_ref()
        .is_some_and(uses_commit_log)
    {
        return Ok(format);
    }
    let adopted_format = format.max(FORMAT_WITH_COMMIT_LOG);

    // The plug acknowledges the store's own rows, the bootstrap included,
    // before they are durable; the flush makes them so.
    flush_memtable(db).await?;
    let head = read::read_head(ReadHandle::Writer(db))
        .await?
        .unwrap_or_default();
    let stamp = SlotWrite {
        key: Key::Sys(SysKey::Format).encode(),
        value: Some(value::encode_value(&proto::FormatValue {
            format_version: adopted_format,
            writer_version: env!("CARGO_PKG_VERSION").to_string(),
            commit_log_batch_origin: Some(head.batch_seq),
        })),
    };
    match store
        .adopt(SlotCommit {
            transaction_id: mint_transaction_id(),
            validated_head: head.snapshot_id,
            changes_made: String::new(),
            writes: vec![stamp],
        })
        .await?
    {
        SlotAdoption::Adopted => info!("adopted the commit log"),
        SlotAdoption::AdoptedByPeer(_) => info!("a peer adopted the commit log first"),
    }

    Ok(adopted_format)
}

/// The batch counter the commit log's first slot stands on, from the format
/// stamp the adoption folded.
pub(crate) async fn batch_origin(handle: ReadHandle<'_>) -> Result<u64> {
    read::read_format(handle)
        .await?
        .and_then(|format| format.commit_log_batch_origin)
        .ok_or_else(|| {
            Error::Corruption(
                "the store is on the commit log but its format stamp records no batch origin"
                    .to_string(),
            )
        })
}

/// How offering a batch to the log went.
enum Offered {
    /// The batch holds this slot.
    Won(u64),
    /// Other committers' slots beat it; they are folded, and the held view
    /// is dropped, so the retry re-prepares against them.
    Lost,
    /// The log could not say.
    Failed(Error),
}

/// Offers the batch to the log. On a loss what beat the batch is in this
/// process's store already, and the held view is dropped for the retry.
async fn offer_batch(
    log: &LogCommitter,
    head_before: u64,
    head_after: u64,
    staged_writes: &[StagedWrite],
    projections: &std::sync::RwLock<ProjectionCache>,
) -> Offered {
    match offer_slot(log, head_before, head_after, staged_writes).await {
        Ok(SlotOffer::Won { sequence }) => Offered::Won(sequence),
        // What beat the batch is in this process's store already; the held
        // view is dropped so the retry re-prepares against it.
        Ok(SlotOffer::Lost { .. }) => {
            invalidate_head_view(projections);
            Offered::Lost
        }
        Err(err) => {
            invalidate_head_view(projections);
            Offered::Failed(err)
        }
    }
}

/// Offers a batch as the slot its head stamp implies, validated against
/// `head_before`. The stamp's batch counter names the slot, so a batch
/// prepared against a stale head names a taken slot and loses.
async fn offer_slot(
    log: &LogCommitter,
    head_before: u64,
    head_after: u64,
    writes: &[StagedWrite],
) -> Result<SlotOffer> {
    let Some(stamp) = staged_head_value(writes) else {
        return Err(Error::Corruption(
            "a batch with no head stamp cannot be a slot".to_string(),
        ));
    };
    let sequence = log.sequence_of(stamp.batch_seq);
    log.store
        .write_at(
            sequence,
            SlotCommit {
                transaction_id: mint_transaction_id(),
                validated_head: head_before,
                changes_made: staged_changes_made(writes, head_after),
                writes: writes
                    .iter()
                    .map(|(key, value)| SlotWrite {
                        key: key.clone(),
                        value: value.clone(),
                    })
                    .collect(),
            },
        )
        .await
}

/// The `changes_made` of the snapshot a batch mints, or empty when it mints
/// none.
fn staged_changes_made(writes: &[StagedWrite], snapshot_id: u64) -> String {
    let encoded = Key::Snapshot { snapshot_id }.encode();
    writes
        .iter()
        .rev()
        .find(|(key, _)| *key == encoded)
        .and_then(|(_, write)| write.as_ref())
        .and_then(|bytes| value::decode_value::<proto::SnapshotValue>(bytes).ok())
        .map(|snapshot| snapshot.changes_made)
        .unwrap_or_default()
}

/// Opens the store read-only as a [`DbReader`], validating the format it
/// finds and returning it. Never fences a live writer and never
/// bootstraps: an uninitialized store is refused.
pub(crate) async fn open_reader_initialized(
    store: StoreBuilder<'_>,
    wal_path: Option<&str>,
    log_resident: bool,
) -> Result<(DbReader, Arc<CacheCounters>, u64)> {
    let started = Instant::now();
    let (reader, counters) = store.open_reader().await?;
    let opened = started.elapsed();

    let started = Instant::now();
    let format = validate_reader(&reader, wal_path, log_resident).await?;
    info!(
        reader_open_ms = crate::telemetry::milliseconds(opened),
        validate_ms = crate::telemetry::milliseconds(started.elapsed()),
        "opened the store read-only"
    );

    Ok((reader, counters, format))
}

/// Validates the format an open reader finds and returns it. Never
/// bootstraps: an uninitialized store is refused.
pub(crate) async fn validate_reader(
    reader: &DbReader,
    wal_path: Option<&str>,
    log_resident: bool,
) -> Result<u64> {
    let manifest = reader.status().current_manifest;
    match validate_and_prime(
        ReadHandle::Reader(reader),
        wal_path,
        log_resident,
        &manifest,
    )
    .await?
    {
        Some(format) => Ok(format.format_version),
        None => Err(Error::Corruption(
            "store is not an initialized moraine catalog; a read-only attach \
             needs a writer to have created it first"
                .to_string(),
        )),
    }
}

/// As [`refuse_mid_migration`], skipping the read when the marker was
/// already observed absent at `head`. A migration starts by stamping the
/// head, so a batch cannot begin one without moving `head` off the stamp.
pub(crate) async fn refuse_mid_migration_at(
    tx: ReadHandle<'_>,
    projections: &std::sync::RwLock<ProjectionCache>,
    head: &proto::HeadValue,
) -> Result<()> {
    if migration_clear_at(projections, head) {
        return Ok(());
    }
    refuse_mid_migration(tx).await?;
    note_migration_clear(projections, *head);

    Ok(())
}

/// Refuses a store whose keyspace is mid-migration: any scan of it may be
/// partial.
pub(crate) async fn refuse_mid_migration(tx: ReadHandle<'_>) -> Result<()> {
    match read::read_migration(tx).await? {
        Some(marker) => Err(Error::Migration(format!(
            "store is migrating from format {} to {}; reads are unavailable until it completes",
            marker.from_format, marker.to_format
        ))),
        None => Ok(()),
    }
}

/// The head record; an initialized store always has one.
pub(crate) async fn read_head_value(tx: ReadHandle<'_>) -> Result<proto::HeadValue> {
    read::read_head(tx)
        .await?
        .ok_or_else(|| Error::Corruption("store has no head pointer".to_string()))
}

/// The latest committed snapshot id.
pub(crate) async fn read_head_id(tx: ReadHandle<'_>) -> Result<u64> {
    Ok(read_head_value(tx).await?.snapshot_id)
}

/// The head write every batch carries: the snapshot id it leaves at head
/// (unchanged for a maintenance batch) and a batch count one above the one
/// standing. `sys/head` is the single conflict anchor.
pub(crate) fn head_stamp(snapshot_id: u64, standing_batch_seq: u64) -> StagedWrite {
    (
        Key::Sys(SysKey::Head).encode(),
        Some(value::encode_value(&proto::HeadValue {
            snapshot_id,
            batch_seq: standing_batch_seq.saturating_add(1),
        })),
    )
}

/// Resolves a requested read point to the snapshot it reads at and that
/// snapshot's record. `at: None` resolves to head.
pub(crate) async fn resolve_read_snapshot(
    tx: ReadHandle<'_>,
    at: Option<u64>,
) -> Result<(u64, proto::SnapshotValue)> {
    let head = read_head_id(tx).await?;
    resolve_below(tx, at, head).await
}

/// As [`resolve_read_snapshot`], for a caller that has already read head.
async fn resolve_below(
    tx: ReadHandle<'_>,
    at: Option<u64>,
    head: u64,
) -> Result<(u64, proto::SnapshotValue)> {
    let target = match at {
        Some(requested) if requested > head => {
            return Err(Error::NotFound(format!(
                "snapshot {requested} (head is {head})"
            )));
        }
        Some(requested) => requested,
        None => head,
    };
    // Ids are sequential to head, so a missing record at or below it is an
    // expired snapshot.
    let snapshot = read::read_snapshot(tx, target).await?.ok_or_else(|| {
        Error::SnapshotExpired(format!(
            "snapshot {target} is below the retention horizon (head is {head}); \
             re-resolve from head"
        ))
    })?;

    Ok((target, snapshot))
}

/// Materializes a catalog view through an open transaction. `at: None`
/// reads the head (`current` only); `at: Some(s)` also scans `history` to
/// reconstruct the entities live at `s`.
#[cfg(test)]
pub(crate) async fn materialize(tx: ReadHandle<'_>, at: Option<u64>) -> Result<CatalogSnapshot> {
    match at {
        None => Ok(materialize_capturing(tx).await?.0),
        Some(_) => {
            read::consistent(tx, || async move {
                let ((), head) = futures::try_join!(refuse_mid_migration(tx), read_head_value(tx))?;
                let (target, snapshot) = resolve_below(tx, at, head.snapshot_id).await?;
                let mut view = CatalogSnapshot {
                    snapshot,
                    ..CatalogSnapshot::default()
                };
                let mut visit = |record: read::EntityRecord| {
                    if record.lifecycle().is_none_or(|(begin, end)| {
                        begin <= target && end.is_none_or(|end| end > target)
                    }) {
                        view.admit(record.estimated_bytes().saturating_mul(4))?;
                        view.put_record(record);
                    }
                    Ok(())
                };
                read::visit_entity_records(tx, false, &mut visit).await?;
                read::visit_entity_records(tx, true, &mut visit).await?;
                Ok(view)
            })
            .await
        }
    }
}

/// As [`materialize`] at head, also handing back the scanned `current`
/// records from the same consistent cut.
#[cfg(test)]
pub(crate) async fn materialize_capturing(
    tx: ReadHandle<'_>,
) -> Result<(CatalogSnapshot, Arc<RecordSet>)> {
    read::consistent(tx, || async move {
        let ((), head) = futures::try_join!(refuse_mid_migration(tx), read_head_value(tx))?;
        let (_, snapshot) = resolve_below(tx, None, head.snapshot_id).await?;

        let started = Instant::now();
        let current = read::scan_current_records(tx).await?;
        let scanned = started.elapsed();
        info!(
            records = current.len(),
            scan_ms = crate::telemetry::milliseconds(scanned),
            "scanned `current`"
        );

        let mut view = CatalogSnapshot::try_build_from(
            snapshot,
            current.values().map(Arc::as_ref),
            std::iter::empty(),
            None,
        )?;
        // A head view stands at the store state the head record names.
        view.batch_seq = head.batch_seq;

        // The scan's decode scratch is gone by here, and a cold build is
        // the largest allocation burst a session makes.
        crate::memory::release_after_phase();

        Ok((view, Arc::new(current)))
    })
    .await
}

/// The largest changelog a commit records; a batch past it records nothing
/// and readers rescan. Sized so an ordinary bulk write still leaves a
/// replayable trail — a batch that records nothing forces every reader
/// behind it to rematerialize, which costs far more than the changelog it
/// declined to write. [`REFRESH_CHURN_SHARE`] still bounds what a replay
/// will accept, so this cap governs recording alone.
const MAX_REFRESH_KEYS: usize = 4_096;

/// A refresher rescans rather than replays a gap whose churn exceeds this
/// share of the live catalog.
#[cfg(test)]
const REFRESH_CHURN_SHARE: usize = 2;

/// The `current` keys a batch wrote, sorted and deduplicated. The flag is
/// false — and the list empty — for a batch that wrote more than
/// [`MAX_REFRESH_KEYS`] of them or holds a key this binary cannot decode.
fn refresh_keys_of(writes: &[StagedWrite]) -> (Vec<Vec<u8>>, bool) {
    let mut keys: BTreeSet<Vec<u8>> = BTreeSet::new();
    for (encoded, _) in writes {
        match Key::decode(encoded) {
            Ok(Key::Current(_)) => {
                keys.insert(encoded.clone());
                if keys.len() > MAX_REFRESH_KEYS {
                    return (Vec::new(), false);
                }
            }
            Ok(_) => {}
            Err(_) => return (Vec::new(), false),
        }
    }

    (keys.into_iter().collect(), true)
}

/// How many commits' changelogs the store keeps: each commit deletes the
/// one this many snapshots back.
const CHANGELOG_WINDOW: u64 = 64;

/// The changelog writes a batch minting `snapshot_id` carries: its own
/// record of the `current` keys `writes` names, and the deletion of the
/// record `CHANGELOG_WINDOW` snapshots back. A batch with no usable
/// changelog writes only the deletion; the absent record tells a reader to
/// rematerialize.
pub(crate) fn changelog_writes(snapshot_id: u64, writes: &[StagedWrite]) -> Vec<StagedWrite> {
    let (keys, complete) = refresh_keys_of(writes);
    let mut out = Vec::with_capacity(2);
    if complete {
        out.push((
            Key::Changelog { snapshot_id }.encode(),
            Some(value::encode_value(&proto::ChangelogValue { keys })),
        ));
    }
    if let Some(expired) = snapshot_id.checked_sub(CHANGELOG_WINDOW) {
        out.push((
            Key::Changelog {
                snapshot_id: expired,
            }
            .encode(),
            None,
        ));
    }

    out
}

/// Advances `base` to head by replaying the changelog of every snapshot in
/// the gap, re-reading exactly the `current` keys those commits wrote.
///
/// Returns `None`, and the caller rematerializes, when head has not moved
/// forward, a batch in the gap minted no snapshot, a snapshot record or
/// changelog in the gap is missing, or the churn exceeds
/// [`REFRESH_CHURN_SHARE`] of the live catalog.
#[cfg(test)]
pub(crate) async fn refresh(
    tx: ReadHandle<'_>,
    base: &CatalogSnapshot,
) -> Result<Option<CatalogSnapshot>> {
    Ok(refresh_with_writes(tx, base).await?.map(|(view, _)| view))
}

/// As [`refresh`], also handing back the `current` writes it re-read
/// across the gap, so the shared record set can fold forward with the
/// view.
#[cfg(test)]
pub(crate) async fn refresh_with_writes(
    tx: ReadHandle<'_>,
    base: &CatalogSnapshot,
) -> Result<Option<(CatalogSnapshot, Vec<StagedWrite>)>> {
    read::consistent(tx, || async move {
        let head = read_head_value(tx).await?;
        let churn_limit = base.live_entity_count() / REFRESH_CHURN_SHARE;
        replay(tx, base, &head, churn_limit).await
    })
    .await
}

/// One pass of [`refresh`], against the state `head` names, declining a gap
/// whose churn passes `churn_limit`.
#[cfg(test)]
async fn replay(
    tx: ReadHandle<'_>,
    base: &CatalogSnapshot,
    head: &proto::HeadValue,
    churn_limit: usize,
) -> Result<Option<(CatalogSnapshot, Vec<StagedWrite>)>> {
    let from = base.snapshot.snapshot_id;
    let Some(minted) = head.snapshot_id.checked_sub(from).filter(|gap| *gap > 0) else {
        return Ok(None);
    };
    // Every commit moves the count by one, minting or not, so a gap whose
    // count outruns the snapshots it minted contains a batch that recorded
    // no changelog.
    if head.batch_seq.saturating_sub(base.batch_seq) != minted {
        return Ok(None);
    }

    let walk_changelogs = async {
        let changelogs = stream::iter(
            ((from + 1)..=head.snapshot_id)
                .map(|snapshot_id| read::read_changelog(tx, snapshot_id)),
        )
        .buffer_unordered(REFRESH_READ_CONCURRENCY);
        let mut changelogs = std::pin::pin!(changelogs);
        let mut keys: BTreeSet<Vec<u8>> = BTreeSet::new();
        while let Some(changelog) = changelogs.try_next().await? {
            let Some(changelog) = changelog else {
                return Ok(None);
            };
            keys.extend(changelog.keys);
            if keys.len() > churn_limit {
                return Ok(None);
            }
        }
        Ok::<_, Error>(Some(keys))
    };
    let (keys, latest) =
        futures::try_join!(walk_changelogs, read::read_snapshot(tx, head.snapshot_id))?;
    let (Some(keys), Some(latest)) = (keys, latest) else {
        return Ok(None);
    };

    // Each key's current value is its post-gap state; an absent one was
    // ended or reclaimed. Reads complete in key order, so entity parents
    // fold before their children.
    let writes: Vec<StagedWrite> = stream::iter(keys.into_iter().map(|key| async move {
        let value = tx.get(&key).await.map_err(Error::from)?;
        Ok::<_, Error>((key, value.map(|bytes| bytes.to_vec())))
    }))
    .buffered(REFRESH_READ_CONCURRENCY)
    .try_collect()
    .await?;

    let mut view = base.clone();
    fold::fold_batch(&mut view, &writes)?;
    view.snapshot = latest;
    view.batch_seq = head.batch_seq;

    Ok(Some((view, writes)))
}

/// One staged write: `Some` puts, `None` deletes.
pub(crate) type StagedWrite = (Vec<u8>, Option<Vec<u8>>);

mod diff;
mod fold;
mod group;
use diff::diff_options;
pub(crate) use diff::{Touched, diff_touched, diff_writes};
use group::Outcome;
pub(crate) use group::{
    Batch, Coalescer, DemandGroup, DemandMember, ScopedMember, StageOnto, Staging,
};

/// What a batch's durable write did.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) enum Landed {
    /// The batch is durable, with its write and projection costs separated.
    Committed(CommitTimings),
    /// A concurrent commit advanced the head first; nothing was written.
    LostRace,
}

/// Timings from the shared durable landing path.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) struct CommitTimings {
    /// Time waiting for the store to make the batch durable.
    pub(crate) durable: Duration,
    /// Time folding the landed batch into the maintained projections.
    pub(crate) projection: Duration,
}

/// The result of one attempt at a group.
enum CommitOutcome {
    /// The attempt committed; carries one snapshot id per member, in
    /// member order.
    Committed(Vec<SnapshotId>),
    /// Lost the head race: what each member tried to change, and the head
    /// the batch's premise was read at.
    LostRace {
        ours: Vec<ChangeSet>,
        head_before: u64,
    },
    /// The batch was abandoned before submission.
    Abandoned,
}

/// Runs one attempt: stages every member onto whichever batch the store is
/// forming, and takes that batch's fate as this attempt's. Members stage
/// one at a time, each against the state the members before it left.
async fn attempt_group<M>(
    db: &Store,
    members: &M,
    coalescer: &Arc<Coalescer>,
) -> Result<CommitOutcome>
where
    M: group::StageOnto + ?Sized,
{
    let staged = coalescer.stage(db, members).await?;

    // A caller that staged nothing against committed state alone is not
    // riding the batch and does not wait on it.
    if !staged.rides {
        return Ok(CommitOutcome::Committed(staged.ids));
    }

    // The last await a commit can park on, and the one place it waits for
    // something no thread holds: the batch lands on a task of its own, so a
    // member stranded here has nothing running to point at.
    match reporting_phase(
        "outcome",
        group::await_outcome_sealing(coalescer, staged.outcome),
    )
    .await
    {
        Outcome::Committed => Ok(CommitOutcome::Committed(staged.ids)),
        Outcome::LostRace => Ok(CommitOutcome::LostRace {
            ours: staged.ours,
            head_before: staged.head_before,
        }),
        Outcome::Abandoned => Ok(CommitOutcome::Abandoned),
        Outcome::Rejected(reason) => Err(Error::Constraint(reason)),
        Outcome::Unknown(reason) => Err(Error::CommitOutcomeUnknown(reason)),
        Outcome::Fenced(reason) => Err(Error::Fenced(reason)),
    }
}

/// Explicitly materializes the compatibility verb API's commit premises.
#[cfg(test)]
pub(crate) async fn head_view_for(
    handle: ReadHandle<'_>,
    projections: &std::sync::RwLock<ProjectionCache>,
) -> Result<Arc<CatalogSnapshot>> {
    let head = read_head_value(handle).await?;
    refuse_mid_migration_at(handle, projections, &head).await?;
    materialize(handle, None).await.map(Arc::new)
}

/// What one attempt staged onto its transaction.
enum Prepared {
    /// The closure changed nothing; the head is unchanged.
    Nothing {
        /// The head snapshot id the attempt read.
        head: u64,
    },
    /// Writes are staged and ready to commit.
    Staged {
        /// This member's change set, empty for an options-only commit.
        ours: Box<ChangeSet>,
        /// The snapshot id a successful commit reports.
        commits: u64,
        writes: Vec<StagedWrite>,
        /// The batch's size, index entries included.
        staged_bytes: StagedBytes,
    },
}

/// The `ducklake_schema_versions` record a schema-changing commit owes for
/// one table. It outlives the snapshot record: an expired snapshot's data
/// files still resolve their schema version through it.
pub(crate) fn schema_version_write(
    table_id: u64,
    begin_snapshot: u64,
    schema_version: u64,
) -> StagedWrite {
    (
        Key::SchemaVersion {
            table_id,
            begin_snapshot,
        }
        .encode(),
        Some(value::encode_value(&proto::SchemaVersionValue {
            schema_version,
        })),
    )
}

/// The snapshot record a verb commit mints, carrying the change set in
/// DuckLake's grammar plus the file-grain facts that grammar cannot name.
fn snapshot_record(
    snapshot_id: u64,
    schema_version: u64,
    (next_catalog_id, next_file_id): (u64, u64),
    schema_changed_table_ids: Vec<u64>,
    ours: &ChangeSet,
    commit_info: super::verbs::CommitInfo,
) -> proto::SnapshotValue {
    proto::SnapshotValue {
        snapshot_id,
        snapshot_time_micros: now_micros(),
        schema_version,
        next_catalog_id,
        next_file_id,
        changes_made: ours.to_changes_made(),
        author: commit_info.author,
        commit_message: commit_info.commit_message,
        commit_extra_info: commit_info.commit_extra_info,
        schema_changed_table_ids,
        deleted_data_file_ids: ours.deleted_data_file_ids.iter().copied().collect(),
        deletes_untargeted_files: ours.deletes_untargeted_files,
    }
}

/// Runs the closure against `base` and stages the resulting writes.
/// Options-only commits stage no snapshot record and no head advance.
async fn prepare_and_stage<F>(
    db_tx: &Arc<CommitSession>,
    projections: &std::sync::RwLock<ProjectionCache>,
    f: &F,
    base: &CatalogSnapshot,
) -> Result<Prepared>
where
    F: Fn(&mut Transaction) -> Result<()>,
{
    let head = base.snapshot.snapshot_id;
    let new_id = head + 1;
    let mut state = base.clone();
    state.admit(0)?;
    let mut tx = Transaction::new(state, new_id);
    f(&mut tx)?;
    finish_and_stage(db_tx, projections, tx.into_parts(), base, None, None).await
}

/// The counters a request commit reports to, and what it reads to derive
/// its index entries.
pub(crate) struct RequestContext {
    /// Receives the landed commit's size.
    pub(crate) counters: Arc<crate::store::cache::CacheCounters>,
    /// Derives index entries and collects deferred indexes for the receipt.
    pub(crate) derive: DeriveContext,
}

/// Where a commit that derives index entries reads the files it registers.
#[derive(Default)]
pub(crate) struct DeriveContext {
    pub(crate) store: Option<crate::data_file::DataStore>,
    pub(crate) prefix: String,
    pub(crate) reads: Arc<crate::data_file::DataStoreCounters>,
    /// The deferred-maintenance indexes the staged attempt left awaiting
    /// repair, for the receipt.
    pub(crate) deferred: std::sync::Mutex<Vec<u64>>,
}

/// Derives the index entries a transaction's writes to indexed tables
/// left to the commit.
fn derive_index_entries<'a>(
    db_tx: &'a Arc<CommitSession>,
    projections: &'a std::sync::RwLock<ProjectionCache>,
    parts: &'a TransactionParts,
    base: &'a CatalogSnapshot,
    derive: &'a DeriveContext,
) -> futures::future::BoxFuture<'a, Result<Option<index_maintenance::StagedEntries>>> {
    use crate::transaction::staged::index_upkeep;

    Box::pin(async move {
        let inputs = index_upkeep::MaintenanceInputs::from_transaction(parts, base);
        // Newly defined indexes also cover rows added in this transaction.
        let mut premise = base.clone();
        premise.indexes = parts.state.indexes.clone();
        premise.tables = parts.state.tables.clone();
        premise.schemas = parts.state.schemas.clone();
        premise.columns = parts.state.columns.clone();
        let base = &premise;
        if !inputs.touches_indexed_table(base) {
            return Ok(None);
        }
        let metrics = Arc::new(crate::data_file::ScopedReadMetrics::reporting_to(
            Arc::clone(&derive.reads),
        ));
        let entries = index_upkeep::stage_index_maintenance(
            db_tx,
            base,
            inputs,
            derive.store.as_ref(),
            &derive.prefix,
            metrics,
            projections,
        )
        .await?;
        derive
            .deferred
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner)
            .clone_from(&entries.deferred);
        Ok(Some(entries))
    })
}

/// Stages backfill and derived index entries beside the inline writes,
/// before the entity diff so a poisoned or deferred definition rides it.
/// The two reads touch disjoint subspaces, so they run together.
#[allow(clippy::too_many_arguments)]
async fn stage_entries(
    db_tx: &Arc<CommitSession>,
    projections: &std::sync::RwLock<ProjectionCache>,
    index_entries: Vec<index_maintenance::StagedIndexEntry>,
    derived: Option<index_maintenance::StagedEntries>,
    inline_ops: &[inline::InlineStage],
    base: &CatalogSnapshot,
    state: &mut CatalogSnapshot,
    new_id: u64,
) -> Result<(index_maintenance::StagedEntries, Vec<StagedWrite>)> {
    let probe_scope = ProbeScope::of(&index_entries);
    let (mut entries, inline_writes) = futures::try_join!(
        index_maintenance::stage_index_entries(db_tx, index_entries),
        inline::stage_inline_writes(db_tx, projections, inline_ops),
    )?;
    probe_scope.report(state, &entries.metrics);
    if let Some(derived) = derived {
        entries.poisoned.extend(derived.poisoned);
        entries.bytes = entries.bytes.saturating_add(derived.bytes);
        entries.locator_writes.extend(derived.locator_writes);
        index_maintenance::apply_deferred_maintenance(base, state, &derived.deferred, new_id);
    }
    index_maintenance::apply_poison(state, &entries.poisoned);
    Ok((entries, inline_writes))
}

/// Stages a commit that changed options alone: no snapshot, and the
/// unchanged head re-put as the conflict anchor.
async fn stage_options_only(
    db_tx: &Arc<CommitSession>,
    base: &CatalogSnapshot,
    state: &CatalogSnapshot,
) -> Result<Prepared> {
    let head = base.snapshot.snapshot_id;
    let mut writes = Vec::new();
    diff_options(&mut writes, diff::Scope::Changed, base, state);
    if writes.is_empty() {
        return Ok(Prepared::Nothing { head });
    }
    writes.push(head_stamp(head, base.batch_seq));
    let staged_bytes = stage_writes_on(db_tx, &writes).await?;
    Ok(Prepared::Staged {
        ours: Box::default(),
        commits: head,
        writes,
        staged_bytes,
    })
}

/// Appends the schema-version records, the changelog, the snapshot record,
/// and the head stamp a commit mints; returns its change set.
fn seal_snapshot(
    writes: &mut Vec<StagedWrite>,
    operations: &[Operation],
    commit_info: super::verbs::CommitInfo,
    counters: (u64, u64),
    base: &CatalogSnapshot,
    new_id: u64,
) -> ChangeSet {
    let schema_changed = operations.iter().any(Operation::is_schema_changing);
    let schema_changed_table_ids: Vec<u64> = operations
        .iter()
        .filter_map(Operation::schema_changed_table_id)
        .collect::<BTreeSet<_>>()
        .into_iter()
        .collect();
    let schema_version = base.snapshot.schema_version + u64::from(schema_changed);
    for table_id in &schema_changed_table_ids {
        writes.push(schema_version_write(*table_id, new_id, schema_version));
    }
    let ours = ChangeSet::from_operations(operations);
    let changelog = changelog_writes(new_id, writes);

    let snapshot = snapshot_record(
        new_id,
        schema_version,
        counters,
        schema_changed_table_ids,
        &ours,
        commit_info,
    );
    writes.extend(changelog);
    writes.push((
        Key::Snapshot {
            snapshot_id: new_id,
        }
        .encode(),
        Some(value::encode_value(&snapshot)),
    ));
    writes.push(head_stamp(new_id, base.batch_seq));
    ours
}

async fn finish_and_stage(
    db_tx: &Arc<CommitSession>,
    projections: &std::sync::RwLock<ProjectionCache>,
    parts: TransactionParts,
    base: &CatalogSnapshot,
    context: Option<&RequestContext>,
    derive: Option<&DeriveContext>,
) -> Result<Prepared> {
    let head = base.snapshot.snapshot_id;
    let new_id = head + 1;
    let derived = match derive {
        Some(derive) => derive_index_entries(db_tx, projections, &parts, base, derive).await?,
        _ => None,
    };
    let TransactionParts {
        operations,
        commit_info,
        removed_outright,
        index_entries,
        inline_ops,
        raw_writes,
        mut state,
        next_catalog_id,
        next_file_id,
        ..
    } = parts;
    let growth = state
        .estimated_bytes()
        .saturating_sub(base.estimated_bytes());
    state.admit(growth.saturating_mul(4))?;

    if operations.is_empty() {
        return stage_options_only(db_tx, base, &state).await;
    }

    let index_entry_count = index_entries.len();
    let (entries, inline_writes) = stage_entries(
        db_tx,
        projections,
        index_entries,
        derived,
        &inline_ops,
        base,
        &mut state,
        new_id,
    )
    .await?;
    let poisoned = entries.poisoned;

    let mut writes = diff_writes(base, &state, new_id);
    writes.extend(entries.locator_writes);
    // A record removed outright keeps its current-key delete and loses the
    // history mirror the diff minted for it.
    if !removed_outright.is_empty() {
        let mirrors: HashSet<Vec<u8>> = removed_outright
            .iter()
            .map(|entity| Key::history(*entity, new_id).encode())
            .collect();
        writes.retain(|(key, _)| !mirrors.contains(key));
    }
    writes.extend(inline_writes);
    writes.extend(raw_writes);
    let ours = seal_snapshot(
        &mut writes,
        &operations,
        commit_info,
        (next_catalog_id, next_file_id),
        base,
        new_id,
    );
    let mut staged_bytes = stage_writes_on(db_tx, &writes).await?;
    staged_bytes.0 = staged_bytes.0.saturating_add(entries.bytes);
    if let Some(context) = context {
        context
            .counters
            .record_commit(index_entry_count as u64, staged_bytes.0);
    }
    tracing::debug!(
        snapshot = new_id,
        index_entries = index_entry_count,
        inline_ops = inline_ops.len(),
        catalog_writes = writes.len(),
        poisoned_indexes = poisoned.len(),
        staged_bytes = staged_bytes.0,
        "commit staged"
    );

    Ok(Prepared::Staged {
        ours: Box::new(ours),
        commits: new_id,
        writes,
        staged_bytes,
    })
}

/// Stages `writes` on a batch's session, which records them for the slot
/// the batch becomes.
pub(crate) async fn stage_writes_on(
    session: &CommitSession,
    writes: &[StagedWrite],
) -> Result<StagedBytes> {
    let mut staged = super::names::stage(session, writes).await?;
    staged.0 = staged
        .0
        .saturating_add(super::file_targets::stage(session, writes).await?.0);
    for (key, write) in writes {
        staged.add(key.len(), write.as_ref().map_or(0, Vec::len));
        match write {
            Some(bytes) => session.put(key, bytes),
            None => session.delete(key),
        }?;
    }
    Ok(staged)
}

/// Stages `writes` on a raw store transaction: the bootstrap, the format
/// raise, and maintenance, none of which is a slot.
pub(crate) fn stage_writes(db_tx: &DbTransaction, writes: &[StagedWrite]) -> Result<StagedBytes> {
    let mut staged = StagedBytes::default();
    for (key, write) in writes {
        staged.add(key.len(), write.as_ref().map_or(0, Vec::len));
        match write {
            Some(bytes) => db_tx.put(key, bytes),
            None => db_tx.delete(key),
        }
        .map_err(Error::from)?;
    }
    Ok(staged)
}

/// The head value a batch's own `sys/head` write leaves standing, if it
/// carries one.
fn staged_head_value(writes: &[StagedWrite]) -> Option<proto::HeadValue> {
    staged_sys_value::<proto::HeadValue>(writes, SysKey::Head)
}

/// The format version a batch's own stamp leaves standing, if it carries
/// one.
fn staged_format_version(writes: &[StagedWrite]) -> Option<u64> {
    staged_sys_value::<proto::FormatValue>(writes, SysKey::Format)
        .map(|format| format.format_version)
}

fn staged_sys_value<M: prost::Message + Default>(writes: &[StagedWrite], key: SysKey) -> Option<M> {
    let encoded = Key::Sys(key).encode();
    writes
        .iter()
        .rev()
        .find(|(key, _)| *key == encoded)
        .and_then(|(_, write)| write.as_ref())
        .and_then(|bytes| value::decode_value::<M>(bytes).ok())
}

/// The head pointer a batch moves: the id it commits against, and the id
/// it leaves standing. A head-preserving commit repeats the same id.
#[derive(Clone, Copy)]
pub(crate) struct HeadTransition {
    pub(crate) before: u64,
    pub(crate) after: u64,
}

/// A batch whose write is visible and folded into the projections, its
/// durability still owed.
pub(crate) struct Submitted {
    handle: Option<slatedb::WriteHandle>,
    staged_bytes: StagedBytes,
    head: u64,
    durable_started: Instant,
    projection: Duration,
}

/// What submitting a batch decided before any flush.
pub(crate) enum Submission {
    /// The write is visible; durability is [`await_submitted`]'s.
    Submitted(Submitted),
    /// A concurrent commit advanced the head first; nothing was written.
    LostRace,
    /// Validation refused the batch before any write was submitted.
    Rejected(String),
}

/// Discards everything staged on the transaction. Rolling back is dropping
/// it, so this takes the last reference: the probes that shared it are all
/// awaited before staging returns.
pub(crate) fn rollback(db_tx: Arc<CommitSession>) {
    if let Some(session) = Arc::into_inner(db_tx) {
        session.rollback();
    }
}

/// Where a batch lands: the projections it folds into and, when commits
/// are slots, the log it is offered to first.
#[derive(Clone, Copy)]
pub(crate) struct Landing<'a> {
    pub(crate) projections: &'a std::sync::RwLock<ProjectionCache>,
    pub(crate) log: Option<&'a LogCommitter>,
}

/// [`Landing`] owned, for a submission that runs on a task of its own.
pub(crate) struct OwnedLanding {
    pub(crate) projections: Arc<std::sync::RwLock<ProjectionCache>>,
    pub(crate) log: Option<LogCommitter>,
}

impl OwnedLanding {
    fn borrow(&self) -> Landing<'_> {
        Landing {
            projections: &self.projections,
            log: self.log.as_ref(),
        }
    }
}

/// Commits the batch's write and folds it into the projections, without
/// waiting for the flush. Winning `sys/head` settles the race, so the
/// projections may fold before the bytes are durable; a flush that then
/// fails invalidates them.
pub(crate) async fn submit_batch(
    db_tx: Arc<CommitSession>,
    heads: HeadTransition,
    writes: &[StagedWrite],
    staged_bytes: StagedBytes,
    landing: Landing<'_>,
) -> Result<Submission> {
    let validation = Box::pin(super::orphan_cleanup::validate_publication(
        db_tx.handle(),
        writes,
    ))
    .await;
    if let Err(Error::Constraint(reason)) = validation {
        rollback(db_tx);
        return Ok(Submission::Rejected(reason));
    }
    validation?;
    let Landing { projections, log } = landing;
    // The probes read the transaction from their own tasks, so it is
    // shared; every one is awaited before staging returns, leaving this
    // the last reference.
    let Some(mut db_tx) = Arc::into_inner(db_tx) else {
        return Err(Error::Interrupted(
            "a reader outlived the batch it read from; nothing was submitted".to_owned(),
        ));
    };

    let head = heads.after;
    // A head-preserving commit reuses the head id with new content, so the
    // cache is dropped before the write is visible.
    let head_advanced = head > heads.before;
    if !head_advanced {
        invalidate_head_view(projections);
    }

    // With a commit log the slot is the commit point: win it first, and
    // fold what beat the batch before the retry re-prepares. The slot
    // carries what the session recorded, which is every write staged on it.
    // The library applies a won slot to the store it holds, or is served
    // it, so the session's own transaction is let go rather than committed.
    let (staged_writes, _memory) = db_tx.take_staged()?;
    if let Some(log) = log {
        let sequence = match offer_batch(log, heads.before, head, &staged_writes, projections).await
        {
            Offered::Won(sequence) => sequence,
            Offered::Lost => {
                db_tx.rollback();
                return Ok(Submission::LostRace);
            }
            Offered::Failed(err) => {
                db_tx.rollback();
                return Err(err);
            }
        };
        db_tx.rollback();
        let projection_started = Instant::now();
        settle_projections(projections, writes, head);
        debug!(sequence, "the batch holds its slot");
        crate::memory::release_after_phase();
        return Ok(Submission::Submitted(Submitted {
            handle: None,
            staged_bytes,
            head,
            durable_started: projection_started,
            projection: projection_started.elapsed(),
        }));
    }

    let durable_started = Instant::now();
    // Bounded, unlike the durability wait below it: this write holds the
    // store's flight slot, so stalling here stalls every later commit.
    let written = tokio::time::timeout(
        FLIGHT_WRITE_DEADLINE,
        reporting_stalls("commit", staged_bytes, db_tx.commit()),
    )
    .await;
    let Ok(written) = written else {
        // The write's fate is unknown, so the held view may be stale.
        invalidate_head_view(projections);
        return Err(Error::CommitOutcomeUnknown(format!(
            "the store did not accept the batch within {} seconds; it may still land",
            FLIGHT_WRITE_DEADLINE.as_secs()
        )));
    };
    match written {
        Ok(handle) => {
            let projection_started = Instant::now();
            settle_projections(projections, writes, head);
            // Translation scratch and the write ledger are released by the
            // time a batch is durable.
            crate::memory::release_after_phase();
            Ok(Submission::Submitted(Submitted {
                handle,
                staged_bytes,
                head,
                durable_started,
                projection: projection_started.elapsed(),
            }))
        }
        Err(err) if err.kind() == slatedb::ErrorKind::Transaction => Ok(Submission::LostRace),
        Err(err) if err.kind() == slatedb::ErrorKind::Closed(slatedb::CloseReason::Fenced) => {
            invalidate_head_view(projections);
            Err(err.into())
        }
        Err(err) => {
            // The write's fate is unknown, so the held view may be stale.
            invalidate_head_view(projections);
            Err(Error::CommitOutcomeUnknown(err.to_string()))
        }
    }
}

/// Folds a batch that landed into the projections: `sys/head` is the
/// conflict anchor, so winning it proves no batch landed between the
/// base's migration check and this write, and a format stamp is true once
/// its batch lands.
fn settle_projections(
    projections: &std::sync::RwLock<ProjectionCache>,
    writes: &[StagedWrite],
    head: u64,
) {
    if let Some(head_after) = staged_head_value(writes) {
        note_migration_clear(projections, head_after);
    }
    if let Some(stamped) = staged_format_version(writes) {
        raise_format_floor(projections, stamped);
    }
    fold_committed_batch(projections, writes, head);
}

/// Waits for a submitted batch to reach object storage.
pub(crate) async fn await_submitted(
    submitted: Submitted,
    projections: &std::sync::RwLock<ProjectionCache>,
    durability: &CommitDurability,
    commits: usize,
) -> Result<Landed> {
    let Submitted {
        handle,
        staged_bytes,
        head,
        durable_started,
        projection,
    } = submitted;
    match await_durable(handle, "commit", staged_bytes, durability, commits).await {
        Ok(()) => {
            let durable = durable_started.elapsed();
            debug!(
                operation = "commit",
                snapshot = head,
                staged_bytes = staged_bytes.0,
                elapsed_ms = crate::telemetry::milliseconds(durable),
                projection_ms = crate::telemetry::milliseconds(projection),
                elapsed_ns = crate::telemetry::nanoseconds(durable),
                projection_ns = crate::telemetry::nanoseconds(projection),
                "durable commit landed"
            );
            Ok(Landed::Committed(CommitTimings {
                durable,
                projection,
            }))
        }
        Err(err) if err.kind() == slatedb::ErrorKind::Closed(slatedb::CloseReason::Fenced) => {
            invalidate_head_view(projections);
            Err(err.into())
        }
        Err(err) => {
            // The write's fate is unknown, so the held view may be stale.
            invalidate_head_view(projections);
            Err(Error::CommitOutcomeUnknown(err.to_string()))
        }
    }
}

/// Commits one batch and waits for it to reach object storage:
/// [`submit_batch`] then [`await_submitted`].
pub(crate) async fn commit_batch(
    db_tx: Arc<CommitSession>,
    heads: HeadTransition,
    writes: &[StagedWrite],
    staged_bytes: StagedBytes,
    landing: Landing<'_>,
    durability: &CommitDurability,
) -> Result<Landed> {
    match submit_batch(db_tx, heads, writes, staged_bytes, landing).await? {
        Submission::Rejected(reason) => Err(Error::Constraint(reason)),
        Submission::LostRace => Ok(Landed::LostRace),
        Submission::Submitted(submitted) => {
            await_submitted(submitted, landing.projections, durability, 1).await
        }
    }
}

/// Runs [`commit_batch`] on a task of its own and waits for it, putting
/// the durable write out of reach of the caller's cancellation. A task
/// that never reports leaves the write's fate unknown and surfaces as
/// [`Error::CommitOutcomeUnknown`]; the caller must reconcile the operation
/// before resubmitting.
pub(crate) async fn commit_batch_off_task(
    db_tx: Arc<CommitSession>,
    heads: HeadTransition,
    writes: Vec<StagedWrite>,
    staged_bytes: StagedBytes,
    landing: OwnedLanding,
    durability: CommitDurability,
) -> Result<Landed> {
    let projections = Arc::clone(&landing.projections);
    let task = tokio::spawn(async move {
        commit_batch(
            db_tx,
            heads,
            &writes,
            staged_bytes,
            landing.borrow(),
            &durability,
        )
        .await
    });

    match task.await {
        Ok(landed) => landed,
        Err(err) => {
            // The task may have died between the durable write and the fold.
            invalidate_head_view(&projections);
            warn!(error = %err, "the durable write did not report back; its outcome is unknown");
            Err(Error::CommitOutcomeUnknown(format!(
                "the durable write did not report back ({err}); it may or may not have \
                 landed — reconcile the operation before resubmitting"
            )))
        }
    }
}

/// Which indexes a commit's entries probe, captured before staging
/// consumes them.
struct ProbeScope {
    indexes: BTreeSet<u64>,
    entries: usize,
    for_building_index: bool,
}

impl ProbeScope {
    fn of(entries: &[index_maintenance::StagedIndexEntry]) -> Self {
        Self {
            indexes: entries.iter().map(|entry| entry.index_id).collect(),
            entries: entries.len(),
            for_building_index: entries.iter().any(|entry| entry.building),
        }
    }

    /// Reports how the entries were probed. A build step reports at
    /// `info`, since its probes are its whole commit; a writer's entries
    /// at `debug`.
    fn report(
        &self,
        state: &CatalogSnapshot,
        metrics: &index_maintenance::IndexMaintenanceMetrics,
    ) {
        if self.entries == 0 {
            return;
        }
        let index = (self.indexes.len() == 1)
            .then(|| self.indexes.iter().next().copied())
            .flatten();
        let index_name = index
            .and_then(|index| {
                state
                    .indexes
                    .values()
                    .find_map(|per_table| per_table.get(&index))
            })
            .map_or("", |value| value.index_name.as_str());
        macro_rules! event {
            ($level:ident) => {
                $level!(
                    index,
                    index_name = %index_name,
                    indexes = self.indexes.len(),
                    index_entries = self.entries,
                    unique_probes = metrics.unique_probes,
                    probe_hits = metrics.probe_hits,
                    probe_misses = metrics.probe_misses,
                    known_absent = metrics.known_absent,
                    probe_peak_in_flight = metrics.probe_peak_in_flight,
                    probe_window_ms = crate::telemetry::milliseconds(metrics.probe_window),
                    probe_service_ms = crate::telemetry::milliseconds(metrics.probe_service),
                    stage_ms = crate::telemetry::milliseconds(metrics.staging),
                    "staged index entries probed"
                )
            };
        }
        if self.for_building_index {
            event!(info);
        } else {
            event!(debug);
        }
    }
}

/// Commits a group of closures as one batch, retrying benign races with a
/// full re-run. A true conflict surfaces as [`Error::CommitConflict`],
/// which the caller may retry; an exhausted budget surfaces as
/// [`Error::RetryBudgetExhausted`], which it may not.
///
/// Returns one snapshot id per member, in member order. A group of one is
/// the ordinary commit path.
pub(crate) async fn commit_cycle<M>(
    db: &Store,
    members: &M,
    coalescer: &Arc<Coalescer>,
) -> Result<Vec<SnapshotId>>
where
    M: group::StageOnto + ?Sized,
{
    let started = std::time::Instant::now();
    let mut first_head = None;
    let mut last_intervening = Vec::new();

    for attempt in 0..MAX_COMMIT_ATTEMPTS {
        if attempt > 0 {
            tokio::time::sleep(retry_backoff(attempt)).await;
        }
        match attempt_group(db, members, coalescer).await? {
            CommitOutcome::Abandoned => {
                tracing::debug!(attempt, "commit's batch wrote nothing; retrying");
            }
            CommitOutcome::Committed(ids) => {
                tracing::debug!(
                    snapshot = ids.last().map(|id| id.get()),
                    members = ids.len(),
                    attempt,
                    elapsed_ms = crate::telemetry::milliseconds(started.elapsed()),
                    "commit landed"
                );
                return Ok(ids);
            }
            CommitOutcome::LostRace { ours, head_before } => {
                first_head.get_or_insert(head_before);
                // An options-only loser is last-write-wins: always benign.
                if ours.iter().all(ChangeSet::is_empty) {
                    tracing::debug!(
                        attempt,
                        head_before,
                        "commit lost the head race with nothing to conflict over; retrying"
                    );
                    continue;
                }
                let intervening = classify_intervening_changes(db, head_before, &ours).await?;
                if let Some(snapshot_id) = intervening.conflict {
                    tracing::debug!(
                        attempt,
                        head_before,
                        winner = snapshot_id,
                        "commit conflicts with an intervening commit; surfacing"
                    );
                    return Err(Error::CommitConflict(format!(
                        "concurrent commit {snapshot_id} touched the same state"
                    )));
                }
                last_intervening = intervening.snapshot_ids;
                tracing::debug!(
                    attempt,
                    head_before,
                    intervening = ?last_intervening,
                    "commit lost the head race to disjoint commits; retrying"
                );
            }
        }
    }

    let head_before = first_head.unwrap_or_default();
    tracing::warn!(
        attempts = MAX_COMMIT_ATTEMPTS,
        head_before,
        intervening = ?last_intervening,
        "commit exhausted its retry budget; reporting a terminal error"
    );
    Err(Error::RetryBudgetExhausted(format!(
        "spent {MAX_COMMIT_ATTEMPTS} attempts from head snapshot {head_before} without \
         settling; commits above it: {last_intervening:?}"
    )))
}

struct InterveningClassification {
    conflict: Option<u64>,
    snapshot_ids: Vec<u64>,
}

async fn read_head_snapshot_id(db: &Store) -> Result<u64> {
    let head_bytes = db
        .read_handle()
        .get(Key::Sys(SysKey::Head).encode())
        .await?
        .ok_or_else(|| Error::Corruption("store has no head pointer".to_string()))?;
    let head: proto::HeadValue = value::decode_value(&head_bytes)?;
    Ok(head.snapshot_id)
}

async fn read_intervening_change(
    handle: ReadHandle<'_>,
    snapshot_id: u64,
) -> Result<(u64, ChangeSet)> {
    let change_set = match handle.get(Key::Snapshot { snapshot_id }.encode()).await? {
        Some(bytes) => {
            let snapshot: proto::SnapshotValue = value::decode_value(&bytes)?;
            let mut change_set = ChangeSet::parse(&snapshot.changes_made);
            // `changes_made` names the tables deleted from; the record names
            // the files, which classifies deletes at file grain unless the
            // commit also deleted rows no file names.
            if !snapshot.deleted_data_file_ids.is_empty() {
                change_set.deleted_data_file_ids =
                    snapshot.deleted_data_file_ids.iter().copied().collect();
                change_set.deletes_untargeted_files = snapshot.deletes_untargeted_files;
            }
            change_set
        }
        None => ChangeSet {
            has_unknown: true,
            ..ChangeSet::default()
        },
    };
    Ok((snapshot_id, change_set))
}

fn intervening_change_stream(
    handle: ReadHandle<'_>,
    first: u64,
    last: u64,
) -> impl futures::Stream<Item = Result<(u64, ChangeSet)>> + '_ {
    stream::iter(
        (first..=last).map(move |snapshot_id| async move {
            read_intervening_change(handle, snapshot_id).await
        }),
    )
    .buffered(INTERVENING_READ_CONCURRENCY)
}

/// What a staged commit lost its race to: which intervening snapshot
/// conflicts with `ours`, every snapshot that landed above `head_before`,
/// and whether those account for the whole gap.
///
/// A head-preserving batch mints no snapshot id and states no changes, so
/// walking the ids never visits it. Every landed batch moves the batch
/// count by one, so a gap wider than the walk saw means something landed
/// that this cannot describe — and a race is only benign when nothing is
/// unaccounted for.
///
/// Exposed for the staged path, which cannot re-run its caller and so
/// reports the conflict rather than retrying past it.
pub(crate) async fn conflicting_intervening_change(
    db: &Store,
    head_before: &proto::HeadValue,
    ours: &ChangeSet,
) -> Result<(Option<u64>, Vec<u64>, bool)> {
    let classified =
        classify_intervening_changes(db, head_before.snapshot_id, std::slice::from_ref(ours))
            .await?;
    let batches = u64::try_from(classified.snapshot_ids.len()).unwrap_or(u64::MAX);
    let accounted = read_head_stamp(db)
        .await?
        .is_some_and(|head| head.batch_seq.saturating_sub(head_before.batch_seq) == batches);

    Ok((classified.conflict, classified.snapshot_ids, accounted))
}

/// The whole head stamp, or `None` when the store carries no head yet.
async fn read_head_stamp(db: &Store) -> Result<Option<proto::HeadValue>> {
    db.read_handle()
        .get(Key::Sys(SysKey::Head).encode())
        .await?
        .map(|bytes| value::decode_value(&bytes))
        .transpose()
}

async fn classify_intervening_changes(
    db: &Store,
    head_before: u64,
    ours: &[ChangeSet],
) -> Result<InterveningClassification> {
    let head = read_head_snapshot_id(db).await?;
    classify_changes_between(db, head_before, head, ours).await
}

/// The first snapshot in `(after, through]` refused by the request's conflict
/// check.
pub(crate) async fn conflicting_change_between(
    handle: ReadHandle<'_>,
    after: u64,
    through: u64,
    conflicts: impl Fn(&ChangeSet) -> bool,
) -> Result<Option<u64>> {
    if after >= through {
        return Ok(None);
    }
    let mut changes = std::pin::pin!(intervening_change_stream(
        handle,
        after.saturating_add(1),
        through
    ));
    while let Some((snapshot, theirs)) = changes.try_next().await? {
        if conflicts(&theirs) {
            return Ok(Some(snapshot));
        }
    }
    Ok(None)
}

async fn classify_changes_between(
    db: &Store,
    after: u64,
    through: u64,
    ours: &[ChangeSet],
) -> Result<InterveningClassification> {
    if after >= through {
        return Ok(InterveningClassification {
            conflict: None,
            snapshot_ids: Vec::new(),
        });
    }
    let mut changes = std::pin::pin!(intervening_change_stream(
        db.read_handle(),
        after.saturating_add(1),
        through,
    ));
    let mut snapshot_ids = Vec::new();
    while let Some((snapshot_id, theirs)) = changes.try_next().await? {
        snapshot_ids.push(snapshot_id);
        // A group conflicts if any member does. Reads complete in snapshot
        // order, so the lowest conflicting snapshot ends the scan.
        if ours
            .iter()
            .any(|mine| crate::transaction::operations::conflicts(mine, &theirs))
        {
            return Ok(InterveningClassification {
                conflict: Some(snapshot_id),
                snapshot_ids,
            });
        }
    }
    Ok(InterveningClassification {
        conflict: None,
        snapshot_ids,
    })
}

/// The change sets of every commit above `head_before`. An expired record
/// classifies as an unknowable change, never as corruption.
#[cfg(test)]
async fn intervening_changes(db: &Store, head_before: u64) -> Result<Vec<(u64, ChangeSet)>> {
    let head = read_head_snapshot_id(db).await?;
    if head_before >= head {
        return Ok(Vec::new());
    }
    intervening_change_stream(db.read_handle(), head_before.saturating_add(1), head)
        .try_collect()
        .await
}

#[cfg(test)]
mod tests;
