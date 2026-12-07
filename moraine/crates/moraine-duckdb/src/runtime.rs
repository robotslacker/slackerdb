//! Opaque handles owned across the FFI boundary, and the sync↔async
//! bridge: one tokio multi-threaded runtime per attached catalog.

use std::{
    ffi::c_void,
    future::Future,
    sync::{Arc, Mutex, PoisonError, RwLock},
    time::Duration,
};

use moraine::{Catalog, CatalogSnapshot, ReadOnlyCatalog, SnapshotId, TableId};
use tokio::runtime::{Builder, Runtime};

mod background;

use background::{Pass, Worker};

use crate::{
    abi::{DataSource, adopt_data_root, lake_is_encrypted},
    error::AbiError,
    logging::{HandleId, enter_handle, tag_thread_for_handle},
};

/// A C-side cancellation probe polled while a cancellable call's core
/// future is pending; returning `true` cancels the call. `None` disables
/// the pull channel for that call. Mirrors `MoraineInterruptProbe` in
/// `cpp/moraine_abi.h`.
pub type MoraineInterruptProbe = Option<unsafe extern "C" fn(probe_ctx: *mut c_void) -> bool>;

/// The longest one call through this ABI may run before it is given up
/// on. A backstop, not a latency target: durability waits are unbounded
/// by design, since a deadline cannot retract bytes that may still land.
pub(crate) const STATEMENT_DEADLINE: Duration = Duration::from_hours(1);

/// How often a cancellable call polls its interrupt probe while the core
/// future is pending. The first poll fires immediately, so a pending
/// interrupt cancels before the future does any work.
const INTERRUPT_POLL_INTERVAL: Duration = Duration::from_millis(100);

/// An attached catalog: owns the tokio runtime created at `ATTACH` and
/// the [`Catalog`] handle opened on it. Every FFI entry point `block_on`s
/// through `runtime`.
///
/// Opaque to C — only ever seen as a `MoraineCatalogHandle*` obtained
/// from [`moraine_attach_with_wal_store`](crate::abi::moraine_attach_with_wal_store) and released via
/// [`moraine_detach`](crate::abi::moraine_detach).
pub struct MoraineCatalogHandle {
    pub(crate) runtime: Arc<Runtime>,
    pub(crate) catalog: AttachedCatalog,
    /// Routes this handle's `tracing` events to its registered log sink.
    pub(crate) log_id: HandleId,
    /// The `DATA_PATH` store, shared with read aliases of this handle.
    pub(crate) data: Arc<DataSlot>,
    /// Stopped before closing the catalog it reads. The flag records
    /// whether the worker was started with a data store.
    warming: Mutex<Option<(Worker, bool)>>,
}

/// The `DATA_PATH` store and the bucket-relative key prefix under it
/// (empty for a local or bare-bucket store), prepended to a data file's
/// stored path. `store` is `None` while the lake records no data root;
/// index maintenance and scoped reads are skipped without one.
#[derive(Clone, Default)]
pub(crate) struct DataFiles {
    pub(crate) store: Option<moraine::DataStore>,
    pub(crate) prefix: String,
}

/// The data store, resolved at attach when the attach or the lake named
/// the root and on first use otherwise, once DuckLake has recorded one.
pub(crate) struct DataSlot {
    resolved: RwLock<Option<DataFiles>>,
    source: Option<DataSource>,
}

impl DataSlot {
    pub(crate) fn new(resolved: Option<DataFiles>, source: DataSource) -> Self {
        Self {
            resolved: RwLock::new(resolved),
            source: Some(source),
        }
    }

    /// A slot holding `files` with nothing further to resolve.
    #[cfg(test)]
    pub(crate) fn fixed(files: DataFiles) -> Self {
        Self {
            resolved: RwLock::new(Some(files)),
            source: None,
        }
    }

    /// A slot nothing can resolve, for handles opened without an attach.
    fn empty() -> Self {
        Self {
            resolved: RwLock::new(None),
            source: None,
        }
    }

    fn resolved(&self) -> Option<DataFiles> {
        self.resolved
            .read()
            .unwrap_or_else(PoisonError::into_inner)
            .clone()
    }
}

/// Which mode the attach opened in. A write on a read-only attach is
/// refused at runtime by [`AttachedCatalog::writer`].
pub(crate) enum AttachedCatalog {
    Writer(Catalog),
    Reader(ReadOnlyCatalog),
}

impl AttachedCatalog {
    /// The read surface, which both modes serve.
    pub(crate) fn reads(&self) -> &ReadOnlyCatalog {
        match self {
            Self::Writer(catalog) => catalog,
            Self::Reader(catalog) => catalog,
        }
    }

    /// The mutator surface, or the refusal a read-only attach gets.
    pub(crate) fn writer(&self) -> Result<&Catalog, moraine::Error> {
        match self {
            Self::Writer(catalog) => Ok(catalog),
            Self::Reader(_) => Err(moraine::Error::Constraint(
                "catalog opened read-only; writes are unavailable".to_string(),
            )),
        }
    }
}

impl MoraineCatalogHandle {
    pub(crate) fn new(runtime: Runtime, catalog: AttachedCatalog, log_id: HandleId) -> Self {
        let runtime = Arc::new(runtime);
        Self {
            runtime,
            catalog,
            log_id,
            data: Arc::new(DataSlot::empty()),
            warming: Mutex::new(None),
        }
    }

    /// The data store and its prefix, adopting the root the lake recorded
    /// after attach. Blocks on the handle's runtime; for use off it.
    pub(crate) fn data_files(&self) -> Result<DataFiles, AbiError> {
        self.block_on(self.resolve_data_files())
    }

    /// As [`Self::data_files`], from inside a future on the runtime.
    pub(crate) async fn resolve_data_files(&self) -> Result<DataFiles, AbiError> {
        if let Some(files) = self.data.resolved() {
            return Ok(files);
        }
        let Some(source) = &self.data.source else {
            return Ok(DataFiles::default());
        };
        let recorded =
            moraine::ffi_support::catalog_read::global_option(self.catalog.reads(), "data_path")
                .await?;
        let Some(root) = recorded else {
            return Ok(DataFiles::default());
        };
        let files = if lake_is_encrypted(self.catalog.reads()).await? {
            DataFiles::default()
        } else {
            adopt_data_root(source, &root)?
        };
        *self
            .data
            .resolved
            .write()
            .unwrap_or_else(PoisonError::into_inner) = Some(files.clone());
        Ok(files)
    }

    /// A borrowed read-only surface; its owner drops it without closing the
    /// shared store.
    pub(crate) fn read_alias(&self, reads: ReadOnlyCatalog) -> Self {
        Self {
            runtime: Arc::clone(&self.runtime),
            catalog: AttachedCatalog::Reader(reads),
            log_id: self.log_id,
            data: Arc::clone(&self.data),
            warming: Mutex::new(None),
        }
    }

    /// Publishes missing row summaries after the attach has returned, for a
    /// writer with a data store; existing summaries cost one header read.
    pub(crate) fn spawn_backfill_at_attach(&self) {
        self.enqueue_pass(Pass::attach());
    }

    /// Warms touched tables and publishes files registered by this commit.
    pub(crate) fn spawn_commit_passes(
        &self,
        files: Vec<(TableId, moraine::DataFileId)>,
        committed: SnapshotId,
    ) {
        if !files.is_empty() {
            match Pass::commit(files, committed) {
                Ok(pass) => self.enqueue_pass(pass),
                Err(error) => tracing::warn!(%error, "background publication admission refused"),
            }
        }
    }

    fn enqueue_pass(&self, pass: Pass) {
        let files = self.data_files().unwrap_or_else(|error| {
            tracing::warn!(error = %error.message, "data path refused; publication skipped");
            DataFiles::default()
        });
        let store = match self.catalog {
            AttachedCatalog::Writer(_) => files.store,
            AttachedCatalog::Reader(_) => None,
        };
        let mut warming = self.warming.lock().unwrap_or_else(PoisonError::into_inner);
        // A worker started before the lake recorded its data root cannot
        // publish; replace it once one resolves.
        if store.is_some()
            && matches!(*warming, Some((_, false)))
            && let Some((worker, _)) = warming.take()
        {
            worker.stop(&self.runtime);
        }
        let (worker, _) = warming.get_or_insert_with(|| {
            let has_store = store.is_some();
            (
                Worker::start(
                    &self.runtime,
                    self.catalog.reads().clone(),
                    store,
                    files.prefix,
                ),
                has_store,
            )
        });
        worker.push(pass);
    }

    /// Cancels and joins the worker before the catalog closes.
    pub(crate) fn finish_warming(&self) -> usize {
        let worker = self
            .warming
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner)
            .take();
        if let Some((worker, _)) = worker {
            worker.stop(&self.runtime);
            1
        } else {
            0
        }
    }

    /// Runs `future` on the handle's runtime, attributing events the
    /// calling thread emits to this handle.
    pub(crate) fn block_on<F: Future>(&self, future: F) -> F::Output {
        let _guard = enter_handle(self.log_id);
        self.runtime.block_on(future)
    }

    /// Runs `future` on the handle's runtime unless cancelled first by
    /// `probe` returning `true` (polled immediately, then every
    /// [`INTERRUPT_POLL_INTERVAL`]). Cancellation drops the future and
    /// returns the interrupted error.
    ///
    /// # Safety
    ///
    /// `probe`, if `Some`, must be safe to call with `probe_ctx` from any
    /// thread for the duration of this call.
    pub(crate) unsafe fn block_on_cancellable<T, E>(
        &self,
        probe: MoraineInterruptProbe,
        probe_ctx: *mut c_void,
        future: impl Future<Output = Result<T, E>>,
    ) -> Result<T, AbiError>
    where
        AbiError: From<E>,
    {
        let _guard = enter_handle(self.log_id);
        // SAFETY: forwarded caller contract.
        unsafe { block_on_cancellable_in(&self.runtime, probe, probe_ctx, future) }
    }

    /// Cancels before polling with certainty; after polling, the commit may
    /// have landed.
    ///
    /// # Safety
    ///
    /// `probe` must be safe to call with `probe_ctx` for this call's duration.
    pub(crate) unsafe fn block_on_commit<T, E>(
        &self,
        probe: MoraineInterruptProbe,
        probe_ctx: *mut c_void,
        future: impl Future<Output = Result<T, E>>,
    ) -> Result<T, AbiError>
    where
        AbiError: From<E>,
    {
        let started = std::cell::Cell::new(false);
        #[cfg(test)]
        let stall = COMMIT_STALL.replace(Duration::ZERO);
        // SAFETY: forwarded caller contract.
        let result = unsafe {
            self.block_on_cancellable(probe, probe_ctx, async {
                started.set(true);
                #[cfg(test)]
                tokio::time::sleep(stall).await;
                future.await
            })
        };
        result.map_err(|error| {
            if started.get() && error.code == crate::error::codes::INTERRUPTED {
                <AbiError as From<moraine::Error>>::from(moraine::Error::CommitOutcomeUnknown(
                    "the caller stopped waiting".into(),
                ))
            } else {
                error
            }
        })
    }
}

#[cfg(test)]
thread_local! {
    static COMMIT_STALL: std::cell::Cell<Duration> = const { std::cell::Cell::new(Duration::ZERO) };
}

/// Holds the next commit on this thread after it begins, where a slow store
/// would hold a submitted commit.
#[cfg(test)]
pub(crate) fn stall_next_commit_after_it_begins(stall: Duration) {
    COMMIT_STALL.set(stall);
}

/// Whether `probe` already says the caller has cancelled. For an entry
/// point that reaches no object store and so has nothing to race the
/// probe against, but must still refuse work a cancelled caller asked
/// for.
///
/// # Safety
///
/// `probe`, if `Some`, must be safe to call with `probe_ctx`.
pub(crate) unsafe fn already_cancelled(
    probe: MoraineInterruptProbe,
    probe_ctx: *mut c_void,
) -> bool {
    // SAFETY: caller contract — `probe` is callable with `probe_ctx`.
    probe.is_some_and(|probe| unsafe { probe(probe_ctx) })
}

/// Runs `future` on `runtime` unless `probe` cancels it first. Cancellation
/// is per call, not per handle: concurrent calls on one handle cancel
/// independently.
///
/// # Safety
///
/// `probe`, if `Some`, must be safe to call with `probe_ctx` from any
/// thread for the duration of this call.
pub(crate) unsafe fn block_on_cancellable_in<T, E>(
    runtime: &Runtime,
    probe: MoraineInterruptProbe,
    probe_ctx: *mut c_void,
    future: impl Future<Output = Result<T, E>>,
) -> Result<T, AbiError>
where
    AbiError: From<E>,
{
    // Checked before the first poll: a future that completes immediately
    // must not win over an already-pending interrupt.
    if let Some(probe) = probe {
        // SAFETY: caller contract — `probe` is callable with `probe_ctx`
        // for the duration of this call.
        if unsafe { probe(probe_ctx) } {
            return Err(AbiError::interrupted());
        }
    }

    // SAFETY: forwarded caller contract.
    unsafe { block_on_cancellable_within(runtime, probe, probe_ctx, future, STATEMENT_DEADLINE) }
}

/// [`block_on_cancellable_in`], with the deadline named so a test can
/// reach one it can wait out.
///
/// # Safety
///
/// As [`block_on_cancellable_in`].
unsafe fn block_on_cancellable_within<T, E>(
    runtime: &Runtime,
    probe: MoraineInterruptProbe,
    probe_ctx: *mut c_void,
    future: impl Future<Output = Result<T, E>>,
    deadline: Duration,
) -> Result<T, AbiError>
where
    AbiError: From<E>,
{
    let stall = crate::abi::take_read_stall();
    runtime.block_on(async {
        let probe_fired = async {
            let Some(probe) = probe else {
                return std::future::pending::<()>().await;
            };
            let mut ticks = tokio::time::interval(INTERRUPT_POLL_INTERVAL);
            loop {
                ticks.tick().await;
                // SAFETY: caller contract — `probe` is callable with
                // `probe_ctx` for the duration of this call.
                if unsafe { probe(probe_ctx) } {
                    return;
                }
            }
        };

        // An armed stall precedes the work rather than replacing it, so a
        // cancelled call is cancelled where a slow store would hold it.
        let stalled = async {
            if !stall.is_zero() {
                tokio::time::sleep(stall).await;
            }
            future.await
        };

        // `biased`: a cancellation signal wins whenever ready, even if
        // the core future is also immediately ready. The deadline comes
        // last, so a call that finishes on the same poll reports its own
        // result rather than the deadline's.
        tokio::select! {
            biased;
            () = probe_fired => Err(AbiError::interrupted()),
            result = stalled => result.map_err(AbiError::from),
            () = tokio::time::sleep(deadline) => Err(AbiError::timed_out(deadline)),
        }
    })
}

/// How long a cancelled attach waits for its abandoned runtime to wind
/// down before abandoning it in turn; a plain runtime drop would block on
/// the half-built store's background tasks.
pub(crate) const CANCELLED_ATTACH_SHUTDOWN: Duration = Duration::from_secs(5);

/// A pinned catalog read scope.
///
/// Opaque to C — only ever seen as a `MoraineSnapshotHandle*` obtained
/// from [`moraine_snapshot_scoped`](crate::abi::moraine_snapshot_scoped) and
/// released via [`moraine_snapshot_free`](crate::abi::moraine_snapshot_free).
pub struct MoraineSnapshotHandle {
    pub(crate) stamp: (u64, u64),
    pub(crate) read_alias: Box<MoraineCatalogHandle>,
    pub(crate) read_identity: moraine::IndexReadIdentity,
}

impl MoraineSnapshotHandle {
    pub(crate) fn project(
        &self,
        projection: moraine::ffi_support::catalog_read::SnapshotProjection,
    ) -> Result<Arc<CatalogSnapshot>, AbiError> {
        let alias = &self.read_alias;
        // SAFETY: no callback or context is supplied; the deadline still applies.
        unsafe {
            alias.block_on_cancellable(
                None,
                std::ptr::null_mut(),
                moraine::ffi_support::catalog_read::project_snapshot(
                    alias.catalog.reads(),
                    projection,
                ),
            )
        }
        .map(Arc::new)
    }
}

/// The fewest workers an attached catalog's runtime may have. Must stay
/// at least two: a CPU-bound poll must not stall SlateDB's flush and
/// compaction.
const MIN_WORKER_THREADS: usize = 2;

/// The most workers an attached catalog's runtime may have, however many
/// threads the host asks for.
const MAX_WORKER_THREADS: usize = 8;

/// The worker count for a host that asks for `requested` threads of its
/// own, or the [floor](MIN_WORKER_THREADS) if it asks for nothing.
pub(crate) fn worker_threads(requested: usize) -> usize {
    requested.clamp(MIN_WORKER_THREADS, MAX_WORKER_THREADS)
}

/// Builds the multi-threaded tokio runtime an attached catalog owns for
/// the lifetime of its handle, sized for a host running `requested`
/// threads of its own (`0` when the host does not say). Each worker is
/// tagged with `log_id` at spawn and named for it, so a thread dump can
/// tell which catalog a worker or driver belongs to. The size is fixed
/// at attach.
pub(crate) fn new_runtime(log_id: HandleId, requested: usize) -> std::io::Result<Runtime> {
    let runtime = Builder::new_multi_thread()
        .worker_threads(worker_threads(requested))
        .enable_all()
        // At most 15 bytes: the kernel truncates longer names in `/proc`.
        .thread_name(format!("moraine-{log_id}"))
        .on_thread_start(move || tag_thread_for_handle(log_id))
        .build()?;
    Ok(runtime)
}

#[cfg(test)]
mod deadline_tests {
    use std::time::Duration;

    use super::{block_on_cancellable_within, new_runtime};
    use crate::{error::codes, logging::allocate_handle_id};

    const DEADLINE: Duration = Duration::from_millis(50);

    /// A call that outruns the statement deadline is given up on rather
    /// than held forever, and reports it as a cancellation so a caller
    /// already handling one handles this.
    #[test]
    fn a_call_that_outruns_the_deadline_is_given_up_on() {
        let runtime = new_runtime(allocate_handle_id(), 2).unwrap();
        // SAFETY: no probe, so `probe_ctx` is never dereferenced.
        let result: Result<(), _> = unsafe {
            block_on_cancellable_within(
                &runtime,
                None,
                std::ptr::null_mut(),
                std::future::pending::<Result<(), crate::error::AbiError>>(),
                DEADLINE,
            )
        };

        let error = result.expect_err("a pending call must hit the deadline");
        assert_eq!(error.code, codes::INTERRUPTED);
        assert!(
            error.message.contains(&format!("{DEADLINE:?}")),
            "the error names the deadline it hit: {}",
            error.message
        );
    }
}

#[cfg(test)]
mod tests {
    use super::{MAX_WORKER_THREADS, MIN_WORKER_THREADS, MoraineCatalogHandle, worker_threads};
    use crate::{
        abi::moraine_detach,
        test_support::{TempDir, attach_ok, attach_with_data_path, attached},
    };

    #[test]
    fn commit_bursts_share_one_worker_and_shutdown_is_repeatable() {
        let runtime = tokio::runtime::Builder::new_current_thread()
            .enable_all()
            .build()
            .unwrap();
        let catalog = runtime
            .block_on(moraine::Catalog::open(
                std::sync::Arc::new(object_store::memory::InMemory::new()),
                moraine::CatalogOptions::default(),
            ))
            .unwrap();
        let handle = MoraineCatalogHandle::new(
            runtime,
            super::AttachedCatalog::Writer(catalog),
            crate::logging::allocate_handle_id(),
        );
        // The current-thread runtime leaves every request pending until shutdown.
        for snapshot in 1..=100 {
            handle.spawn_commit_passes(
                vec![(moraine::TableId::new(1), moraine::DataFileId::new(1))],
                moraine::SnapshotId::new(snapshot),
            );
        }
        let workers = handle.finish_warming();
        assert_eq!(handle.finish_warming(), 0);
        handle.spawn_commit_passes(
            vec![(moraine::TableId::new(2), moraine::DataFileId::new(2))],
            moraine::SnapshotId::new(101),
        );
        assert_eq!(handle.finish_warming(), 1);
        handle
            .block_on(handle.catalog.writer().unwrap().close())
            .unwrap();
        assert_eq!(workers, 1);
    }

    /// An attach without a `DATA_PATH` store spawns no warming.
    /// Every attach warms the store's shared reads, data store or not.
    #[test]
    fn an_attach_without_a_data_path_store_spawns_one_warming_pass() {
        let lake = TempDir::new("warm-no-store");
        let handle = attach_ok(lake.path());
        let warming = attached(handle).finish_warming();

        assert_eq!(warming, 1, "the attach spawned no warming pass");
        // SAFETY: attached above, detached exactly once.
        unsafe { moraine_detach(handle) };
    }

    #[test]
    fn an_attach_with_a_data_path_store_spawns_one_warming_pass() {
        let lake = TempDir::new("warm-lake");
        let data = TempDir::new("warm-data");
        let handle = attach_with_data_path(lake.path(), data.path());
        let warming = attached(handle).finish_warming();

        assert_eq!(warming, 1, "the attach spawned no warming pass");
        // SAFETY: attached above, detached exactly once.
        unsafe { moraine_detach(handle) };
    }

    /// Detach ends the warming it spawned before closing the store.
    #[test]
    fn detaching_ends_the_warming_the_attach_spawned() {
        let lake = TempDir::new("warm-detach");
        let data = TempDir::new("warm-detach-data");
        let handle = attach_with_data_path(lake.path(), data.path());

        // SAFETY: attached above, detached exactly once.
        unsafe { moraine_detach(handle) };
    }

    /// The pool tracks the host between the floor and the ceiling, and is
    /// never single-threaded.
    #[test]
    fn the_worker_pool_tracks_the_host_between_its_floor_and_ceiling() {
        assert_eq!(
            worker_threads(0),
            MIN_WORKER_THREADS,
            "a host that says nothing takes the floor"
        );
        assert_eq!(
            worker_threads(1),
            MIN_WORKER_THREADS,
            "`SET threads=1` still gets a background worker"
        );
        assert_eq!(worker_threads(4), 4, "in range, the host's setting stands");
        assert_eq!(
            worker_threads(128),
            MAX_WORKER_THREADS,
            "a huge host thread count is capped"
        );
        const { assert!(MIN_WORKER_THREADS >= 2) };
    }
}
