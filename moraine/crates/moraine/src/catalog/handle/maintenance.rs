//! Store census, maintenance status, reclamation, and compaction.

use std::{
    collections::{BTreeMap, BTreeSet, HashSet},
    sync::Arc,
    time::Instant,
};

use futures::{StreamExt, TryStreamExt, stream};
use object_store::ObjectStore;
use tracing::info;

use super::{Catalog, ReadOnlyCatalog};
use crate::{
    catalog::{
        IndexId, Timestamp,
        census::{
            CensusRequest, CompactStoreReport, CompactStoreRequest, CompactionTarget, LiveCount,
            MergeOutcome, StoreCensus, StoreObjects, SubspaceCensus, SubspaceMerge, SubspaceName,
        },
        projection::invalidate_current_state,
    },
    error::{Error, Result},
    store::{
        census::{self as store_census, SegmentSize},
        compaction::{self as store_compaction, MergeEnd},
        handle::{ReadHandle, ScanShape},
        index_entries as store_index_entries, inline as store_inline,
        key::{EntityKey, EntityKind, IndexKind, Key, Subspace, index_index_prefix},
        read as store_read,
    },
    telemetry::milliseconds,
    transaction::{commit, maintenance_status, staged::inline::inline_schema_undrop_write},
};

/// Batches between two progress records of one dead-range sweep.
const SWEEP_PROGRESS_BATCHES: u64 = 64;

/// One subspace's row, zeroed when the manifest carries no segment for it.
fn measure(subspace: SubspaceName, segment: Option<&SegmentSize>) -> SubspaceCensus {
    SubspaceCensus {
        subspace,
        bytes: segment.map_or(0, |segment| segment.bytes),
        filter_bytes: segment.map_or(0, |segment| segment.filter_bytes),
        index_bytes: segment.map_or(0, |segment| segment.index_bytes),
        stats_bytes: segment.map_or(0, |segment| segment.stats_bytes),
        l0_ssts: segment.map_or(0, |segment| segment.l0_ssts),
        sorted_runs: segment.map_or(0, |segment| segment.sorted_runs),
        sorted_run_ssts: segment.map_or(0, |segment| segment.sorted_run_ssts),
        live: None,
    }
}

/// Counts the live entries of every known subspace under one read session.
/// An unknown segment addresses no keys this build can decode, so it has
/// no count.
async fn count_live_entries(handle: ReadHandle<'_>) -> Result<Vec<(Subspace, LiveCount)>> {
    stream::iter(Subspace::ALL.into_iter().map(|subspace| async move {
        let tally = store_census::scan_live(handle, subspace).await?;
        let live = LiveCount {
            keys: tally.keys,
            key_bytes: tally.key_bytes,
            value_bytes: tally.value_bytes,
            scheduled_files: tally.scheduled_files,
        };

        Ok((subspace, live))
    }))
    .buffer_unordered(Subspace::ALL.len())
    .try_collect()
    .await
}

/// The physical bytes `census` recorded for `subspace`, or zero if it
/// carries no such subspace.
fn bytes_of(census: &StoreCensus, subspace: &SubspaceName) -> u64 {
    census
        .subspaces
        .iter()
        .find(|measured| &measured.subspace == subspace)
        .map_or(0, |measured| measured.bytes)
}

fn verify_merges(merges: &[SubspaceMerge]) -> Result<()> {
    let Some(merge) = merges.iter().find(|merge| {
        matches!(
            merge.outcome,
            MergeOutcome::Pending | MergeOutcome::Failed(_)
        )
    }) else {
        return Ok(());
    };
    let detail = match &merge.outcome {
        MergeOutcome::Pending => "still pending".to_owned(),
        MergeOutcome::Failed(detail) => detail.clone(),
        MergeOutcome::Completed | MergeOutcome::Skipped(_) => String::new(),
    };
    Err(Error::Constraint(format!(
        "store merge for {} did not complete: {detail}",
        merge.subspace
    )))
}

/// What a maintenance pass should reclaim.
#[derive(Debug, Clone, PartialEq, Eq)]
#[non_exhaustive]
pub struct MaintenanceRequest {
    /// Reclaim the entry ranges of indexes that are no longer live —
    /// orphaned by `drop_index`, or by a `drop_table` that ended the
    /// table's indexes with it.
    pub sweep_orphaned_index_entries: bool,
    /// Reclaim file column statistics describing a data file no snapshot
    /// can still resolve.
    ///
    /// Statistics carry no snapshot of their own, so the one record is
    /// what every read of that file resolves through — including a
    /// time-travelling one, whose file record comes from history. They
    /// are therefore reclaimable only once the file is absent from both
    /// live state and history, which is where expiry leaves it.
    pub sweep_orphaned_file_column_stats: bool,
    /// Reclaim the `inline/*` records of a table the catalog no longer
    /// records at all.
    ///
    /// A table absent from both live state and history is named by no read
    /// at any resolvable snapshot, so its inlined rows are reachable by
    /// nothing: not a flush, which writes through a catalog entry, and not
    /// a scan, which resolves one. Stores written before a drop took its
    /// inlined rows with it still hold them.
    pub sweep_orphaned_inline_tables: bool,
    /// Maximum entries deleted per commit. Must be nonzero.
    pub batch_size: usize,
}

impl Default for MaintenanceRequest {
    fn default() -> Self {
        Self {
            sweep_orphaned_index_entries: true,
            sweep_orphaned_file_column_stats: true,
            sweep_orphaned_inline_tables: true,
            batch_size: 65_536,
        }
    }
}

/// What a maintenance pass reclaimed.
#[derive(Debug, Clone, Default, PartialEq, Eq)]
#[non_exhaustive]
pub struct MaintenanceReport {
    /// Dead indexes whose entry ranges were reclaimed.
    pub indexes_swept: u64,
    /// Entry keys deleted across those ranges.
    pub index_entries_reclaimed: u64,
    /// File column statistics deleted for unresolvable data files.
    pub file_column_stats_reclaimed: u64,
    /// Tables whose orphaned `inline/*` records were reclaimed.
    pub inline_tables_swept: u64,
    /// `inline/*` keys deleted across those tables.
    pub inline_records_reclaimed: u64,
}

/// One step reported by a completed maintenance pass.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct MaintenanceStatusStep {
    /// Maintenance operation name.
    pub step: String,
    /// Outcome name, such as `ran`, `skipped`, or `failed`.
    pub status: String,
    /// Human-readable outcome detail.
    pub detail: String,
}

impl MaintenanceStatusStep {
    /// Builds one reported maintenance step.
    #[must_use]
    pub fn new(
        step: impl Into<String>,
        status: impl Into<String>,
        detail: impl Into<String>,
    ) -> Self {
        Self {
            step: step.into(),
            status: status.into(),
            detail: detail.into(),
        }
    }
}

/// The scheduling class certified by a maintenance pass.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum MaintenanceKind {
    /// Regular expiry, flush, merge, cleanup, and catalog reclamation.
    Routine,
    /// Whole-prefix orphan scans and file rewrites.
    Heavy,
}

/// A fixed catalog boundary captured before maintenance starts.
#[derive(Debug, Default, Clone, Copy, PartialEq, Eq)]
pub struct MaintenanceBoundary {
    /// Latest catalog snapshot at capture time.
    pub snapshot_id: u64,
    /// Catalog batch sequence at capture time.
    pub batch_seq: u64,
}

/// The scheduling class and starting boundary examined by a pass.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct MaintenanceCoverage {
    /// The class of work performed.
    pub kind: MaintenanceKind,
    /// Captured before any maintenance work begins.
    pub boundary: MaintenanceBoundary,
}

/// The last successful pass of one kind, retained independently of history.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct MaintenanceProgress {
    /// Exact pass definition certified by this success; empty for legacy
    /// records.
    pub definition: String,
    /// The class of work performed.
    pub kind: MaintenanceKind,
    /// The starting boundary examined; later commits remain outstanding.
    pub boundary: MaintenanceBoundary,
    /// When the successful report was first submitted for recording.
    pub completed_at: Timestamp,
    /// Whether another pass is needed even without newer commits.
    pub work_pending: bool,
}

/// The current head and shared scheduling progress from one fixed read view.
#[derive(Debug, Default, Clone, PartialEq, Eq)]
pub struct MaintenanceState {
    /// Current catalog boundary.
    pub head: MaintenanceBoundary,
    /// At most one successful record per kind.
    pub progress: Vec<MaintenanceProgress>,
}

/// One completed maintenance pass in the catalog's durable status history.
#[derive(Debug, Clone, PartialEq, Eq)]
#[non_exhaustive]
pub struct MaintenanceStatusPass {
    /// Exact configured pass definition; empty for legacy or unclassified
    /// reports.
    pub definition: String,
    /// When the pass began.
    pub started_at: Timestamp,
    /// What triggered the pass, such as `scheduled` or `manual`.
    pub trigger: String,
    /// Steps in execution order.
    pub steps: Vec<MaintenanceStatusStep>,
    /// The head snapshot the pass was recorded against. Set when recorded.
    pub head_snapshot_id: u64,
    /// The head's batch counter when the pass was recorded, which on a
    /// commit log is what the record's slot sequence derives from. Set when
    /// recorded.
    pub head_batch_seq: u64,
    /// Whether the pass left work for a later one: files scheduled for
    /// deletion still inside their grace period, or a merge still pending.
    pub work_pending: bool,
    /// Starting coverage, absent for unclassified or legacy reports.
    pub coverage: Option<MaintenanceCoverage>,
}

impl MaintenanceStatusPass {
    /// Builds one completed maintenance pass.
    #[must_use]
    pub fn new(
        started_at: Timestamp,
        trigger: impl Into<String>,
        steps: Vec<MaintenanceStatusStep>,
    ) -> Self {
        Self {
            definition: String::new(),
            started_at,
            trigger: trigger.into(),
            steps,
            head_snapshot_id: 0,
            head_batch_seq: 0,
            work_pending: false,
            coverage: None,
        }
    }

    /// Associates a pass with the boundary captured before its work began.
    #[must_use]
    pub fn with_coverage(mut self, kind: MaintenanceKind, boundary: MaintenanceBoundary) -> Self {
        self.coverage = Some(MaintenanceCoverage { kind, boundary });
        self
    }

    /// Records the pass definition whose coverage this report certifies.
    #[must_use]
    pub fn with_definition(mut self, definition: impl Into<String>) -> Self {
        self.definition = definition.into();
        self
    }

    /// Marks whether the pass left work for a later one.
    #[must_use]
    pub fn with_work_pending(mut self, pending: bool) -> Self {
        self.work_pending = pending;
        self
    }
}

/// What one search for stranded inlined schemas examined, so a pass that
/// repairs nothing says why rather than looking like a clean store.
#[derive(Debug, Default, Clone, Copy, PartialEq, Eq)]
struct StrandedScan {
    /// Deregistration markers found, across every table.
    markers: usize,
    /// Markers whose version holds no live rows: an ordinary flush.
    without_rows: usize,
    /// Markers whose version has no schema record, so re-listing it would
    /// name columns nothing resolves.
    without_schema: usize,
}

/// Every deregistered `(table_id, schema_version)` that still has both a
/// schema record and live rows — the pairs a flush can no longer reach —
/// and what the search examined to find them.
/// Tables are scanned once each, and only tables carrying a marker at all.
async fn stranded_inline_schemas(
    handle: ReadHandle<'_>,
) -> Result<(Vec<(u64, u64)>, StrandedScan)> {
    let (dropped, schemas) = futures::try_join!(
        store_inline::scan_all_inline_dropped_schemas(handle),
        store_inline::scan_all_inline_schema_keys(handle),
    )?;
    let mut scan = StrandedScan {
        markers: dropped.len(),
        ..StrandedScan::default()
    };
    if dropped.is_empty() {
        return Ok((Vec::new(), scan));
    }
    let schemas: HashSet<(u64, u64)> = schemas.into_iter().collect();

    let mut by_table: BTreeMap<u64, Vec<u64>> = BTreeMap::new();
    for (table_id, schema_version) in dropped {
        by_table.entry(table_id).or_default().push(schema_version);
    }

    let mut stranded = Vec::new();
    for (table_id, versions) in by_table {
        let live = store_inline::scan_inline_live_schema_versions(handle, table_id).await?;
        for schema_version in versions {
            if !live.contains(&schema_version) {
                scan.without_rows += 1;
            } else if !schemas.contains(&(table_id, schema_version)) {
                // The marker belongs to a dropped table.
                scan.without_schema += 1;
            } else {
                stranded.push((table_id, schema_version));
            }
        }
    }

    Ok((stranded, scan))
}

impl ReadOnlyCatalog {
    /// Reads the current head and per-kind successful maintenance progress.
    /// Missing progress certifies no coverage, including for legacy reports.
    ///
    /// # Errors
    /// Returns a store or decoding error if the fixed view cannot be read.
    pub async fn maintenance_state(&self) -> Result<MaintenanceState> {
        maintenance_status::state(self).await
    }

    /// Returns the last 16 completed maintenance passes, newest first.
    ///
    /// Status is stored in the catalog, so a read-only attach and a process
    /// that reopens the store see passes completed by the previous writer.
    /// Recording status does not create a DuckLake snapshot.
    ///
    /// # Errors
    ///
    /// Returns a store or decoding error if the durable status cannot be
    /// read.
    pub async fn maintenance_status(&self) -> Result<Vec<MaintenanceStatusPass>> {
        maintenance_status::read(self).await
    }

    /// What the store weighs, subspace by subspace.
    ///
    /// The default request reads the store's manifest and nothing else, and
    /// reports physical bytes, SST counts, and sorted-run counts per
    /// subspace. Those figures include superseded versions and tombstones;
    /// the gap between them and the live count is what
    /// [`compact_store`](Catalog::compact_store) reclaims.
    ///
    /// Setting [`CensusRequest::count_live_entries`] adds a scan of every
    /// subspace, which costs a full read of the store.
    ///
    /// Available on a read-only catalog: both legs read, neither writes.
    ///
    /// # Errors
    ///
    /// Returns an error if the manifest or, for the scanning leg, the store
    /// cannot be read.
    ///
    /// # Examples
    ///
    /// ```
    /// # use std::sync::Arc;
    /// # use moraine::{Catalog, CatalogOptions, CensusRequest, SubspaceName};
    /// # use object_store::memory::InMemory;
    /// # tokio::runtime::Builder::new_current_thread().enable_all().build().unwrap().block_on(async {
    /// let catalog = Catalog::open(Arc::new(InMemory::new()), CatalogOptions::default()).await?;
    /// catalog.commit(async |tx| tx.create_schema("sales").await.map(|_| ())).await?;
    ///
    /// let census = catalog.store_census(CensusRequest::default()).await?;
    /// // Physical figures count what has been written out, so a store whose
    /// // commits are still in the write-ahead log reports nothing yet.
    /// assert!(census.total_bytes() >= 0);
    /// # Ok::<(), moraine::Error>(()) }).unwrap();
    /// ```
    pub async fn store_census(&self, request: CensusRequest) -> Result<StoreCensus> {
        let physical = store_census::read_manifest_census(
            &self.location.path,
            Arc::clone(&self.location.object_store),
            self.location.wal_object_store.clone(),
        );
        let live = async {
            if !request.count_live_entries {
                return Ok(Vec::new());
            }
            // One session for every subspace: one consistent cut.
            let session = self.begin_read().await?;
            let counted = count_live_entries(session.handle()).await;
            session.finish();
            counted
        };
        let (physical, live) = futures::try_join!(physical, live)?;

        Ok(assemble_census(&physical, &live))
    }
}

/// Lays a census out: every subspace reported, whether or not the manifest
/// carries a segment for it, so two censuses stay comparable row by row.
fn assemble_census(
    physical: &store_census::ManifestCensus,
    live: &[(Subspace, LiveCount)],
) -> StoreCensus {
    {
        let mut subspaces: Vec<SubspaceCensus> = Subspace::ALL
            .into_iter()
            .map(|subspace| {
                let mut measured =
                    measure(SubspaceName::from(subspace), physical.segment(subspace));
                measured.live = live
                    .iter()
                    .find(|(counted, _)| *counted == subspace)
                    .map(|(_, live)| *live);
                measured
            })
            .collect();
        subspaces.extend(
            physical
                .segments
                .iter()
                .filter(|segment| {
                    matches!(
                        SubspaceName::of_prefix(&segment.prefix),
                        SubspaceName::Unknown(_)
                    )
                })
                .map(|segment| measure(SubspaceName::of_prefix(&segment.prefix), Some(segment))),
        );

        StoreCensus {
            manifest_id: physical.manifest_id,
            subspaces,
            objects: physical.objects.as_ref().map(|totals| StoreObjects {
                total_objects: totals.total_objects,
                total_bytes: totals.total_bytes,
                wal_objects: totals.wal_objects,
                wal_bytes: totals.wal_bytes,
                manifest_objects: totals.manifest_objects,
                manifest_bytes: totals.manifest_bytes,
                sst_objects: totals.sst_objects,
                sst_bytes: totals.sst_bytes,
                other_objects: totals.other_objects,
                other_bytes: totals.other_bytes,
            }),
        }
    }
}

impl Catalog {
    /// The manifest leg of a store census, read without opening the
    /// catalog: what the store weighs per subspace as of its latest
    /// manifest, in two object reads plus one listing. The live leg needs
    /// an open handle; see [`ReadOnlyCatalog::store_census`].
    ///
    /// # Errors
    ///
    /// Returns an error if the manifest cannot be read.
    pub async fn store_census_of(
        object_store: Arc<dyn ObjectStore>,
        options: &super::CatalogOptions,
    ) -> Result<StoreCensus> {
        let object_store = crate::store::retry::Store::wrap(object_store);
        let wal_object_store = options
            .wal_store
            .as_ref()
            .map(|wal| crate::store::retry::Store::wrap(Arc::clone(wal.object_store())));
        let physical =
            store_census::read_manifest_census(&options.path, object_store, wal_object_store)
                .await?;

        Ok(assemble_census(&physical, &[]))
    }
}

impl ReadOnlyCatalog {
    /// The lowest index id at or after `from` holding an entry of `kind`,
    /// or `None` past the last one.
    pub(crate) async fn first_index_id_from(
        &self,
        kind: IndexKind,
        from: u64,
    ) -> Result<Option<u64>> {
        let session = self.begin_read().await?;
        let first = store_index_entries::first_index_id_from(session.handle(), kind, from).await;
        session.finish();

        first
    }
}

impl Catalog {
    /// Durably records a completed maintenance pass.
    ///
    /// The history retains the newest 16 passes. This is an unversioned
    /// catalog update: it does not advance the DuckLake snapshot head.
    ///
    /// # Errors
    ///
    /// Returns an error if the status cannot be encoded or durably written.
    pub async fn record_maintenance_pass(&self, pass: MaintenanceStatusPass) -> Result<()> {
        maintenance_status::record(self, pass).await
    }

    /// Deletes up to `limit` orphaned entries of a dropped index, in one
    /// bounded head-preserving batch, durable before it returns. Returns
    /// the number deleted; a host loops until it returns 0.
    ///
    /// # Errors
    ///
    /// Returns [`Error::Constraint`] if the index is still live, or a store
    /// error.
    pub async fn reclaim_index_entries(&self, index: IndexId, limit: usize) -> Result<usize> {
        let head = self.index_head().await?;
        if head
            .indexes
            .values()
            .any(|per_table| per_table.contains_key(&index.get()))
        {
            return Err(Error::Constraint(format!(
                "index {index} is still live; drop it before reclaiming its entries"
            )));
        }
        // Unallocated IDs may become live after this snapshot.
        if index.get() >= head.snapshot.next_catalog_id {
            return Ok(0);
        }

        let mut deletes: Vec<commit::StagedWrite> = Vec::new();
        let session = self.begin_read().await?;
        for kind in [IndexKind::Unique, IndexKind::Multi] {
            if deletes.len() >= limit {
                break;
            }
            let mut entries = session
                .handle()
                .scan_prefix(
                    index_index_prefix(kind, index.get()),
                    ..,
                    ScanShape::wide().reuse_only(),
                )
                .await?;
            while deletes.len() < limit {
                match entries.next().await? {
                    Some(entry) => deletes.push((entry.key.to_vec(), None)),
                    None => break,
                }
            }
        }
        session.finish();

        let reclaimed = deletes.len();
        if reclaimed > 0 {
            // Durable before returning: a host resumes from this batch, so
            // a crash after it must not take it back.
            self.commit_own_rows_durably(deletes).await?;
        }

        Ok(reclaimed)
    }

    /// Runs one maintenance pass, reclaiming what only moraine knows is
    /// dead, and reports what it did.
    ///
    /// # Errors
    ///
    /// Returns [`Error::Constraint`] on a read-only catalog,
    /// [`Error::Configuration`] for a zero `batch_size`, or a store error.
    ///
    /// # Examples
    ///
    /// ```
    /// # use std::sync::Arc;
    /// # use moraine::{Catalog, CatalogOptions, MaintenanceRequest};
    /// # use object_store::memory::InMemory;
    /// # tokio::runtime::Builder::new_current_thread().enable_all().build().unwrap().block_on(async {
    /// let catalog = Catalog::open(Arc::new(InMemory::new()), CatalogOptions::default()).await?;
    /// // A fresh catalog has nothing to reclaim.
    /// let report = catalog.maintain(MaintenanceRequest::default()).await?;
    /// assert_eq!(report.index_entries_reclaimed, 0);
    /// assert_eq!(report.file_column_stats_reclaimed, 0);
    /// # Ok::<(), moraine::Error>(()) }).unwrap();
    /// ```
    pub async fn maintain(&self, request: MaintenanceRequest) -> Result<MaintenanceReport> {
        // Refused before the nothing-to-do shortcut too.
        self.require_writes()?;
        if request.batch_size == 0 {
            return Err(Error::Configuration(
                "batch_size must be nonzero; zero would reclaim nothing and never terminate"
                    .to_string(),
            ));
        }

        let mut report = MaintenanceReport::default();
        if request.sweep_orphaned_file_column_stats {
            report.file_column_stats_reclaimed = self
                .reclaim_orphaned_file_column_stats(request.batch_size)
                .await?;
        }
        if request.sweep_orphaned_inline_tables {
            let (tables, records) = self
                .reclaim_orphaned_inline_tables(request.batch_size)
                .await?;
            report.inline_tables_swept = tables;
            report.inline_records_reclaimed = records;
        }
        if !request.sweep_orphaned_index_entries {
            return Ok(report);
        }

        let snapshot = self.index_head().await?;
        self.reclaim_orphaned_indexes(&snapshot, &request, &mut report)
            .await?;
        Ok(report)
    }

    pub(super) async fn index_head(&self) -> Result<crate::CatalogSnapshot> {
        let scope = self.index_read_scope().await?;
        let session = scope.reads().begin_read().await?;
        let mut view = crate::transaction::staged::dependencies::header(session.handle()).await?;
        let mut records = session
            .handle()
            .scan_prefix(
                crate::store::key::current_entity_kind_prefix(EntityKind::Index),
                ..,
                ScanShape::bounded().reuse_only(),
            )
            .await?;
        while let Some(entry) = records.next().await? {
            let record = store_read::decode_current_record(Key::decode(&entry.key)?, &entry.value)?;
            view.admit(record.estimated_bytes().saturating_add(80))?;
            view.put_record(record);
        }
        session.finish();
        Ok(view)
    }

    async fn reclaim_orphaned_indexes(
        &self,
        snapshot: &crate::CatalogSnapshot,
        request: &MaintenanceRequest,
        report: &mut MaintenanceReport,
    ) -> Result<()> {
        let live: HashSet<u64> = snapshot
            .indexes
            .values()
            .flat_map(|per_table| per_table.keys().copied())
            .collect();

        for kind in [IndexKind::Unique, IndexKind::Multi] {
            let mut from = 0u64;
            while let Some(index_id) = self.first_index_id_from(kind, from).await? {
                // Later scans may see new indexes absent from this snapshot.
                if index_id >= snapshot.snapshot.next_catalog_id {
                    break;
                }
                if !live.contains(&index_id) {
                    let reclaimed = self
                        .reclaim_dead_range(kind, index_id, request.batch_size)
                        .await?;
                    if reclaimed > 0 {
                        report.indexes_swept += 1;
                        report.index_entries_reclaimed += reclaimed;
                    }
                }
                // Seek past this index rather than walking its entries.
                match index_id.checked_add(1) {
                    Some(next) => from = next,
                    None => break,
                }
            }
        }

        Ok(())
    }

    /// Re-registers deregistered inline schema versions that still hold rows,
    /// making them eligible for flushing. Returns their `(table_id,
    /// schema_version)` pairs; empty versions remain deregistered, so the
    /// repair is safe to repeat.
    ///
    /// # Errors
    ///
    /// Returns [`Error::Constraint`] if the catalog was opened read-only,
    /// or a store error.
    ///
    /// # Examples
    ///
    /// ```
    /// # use std::sync::Arc;
    /// # use moraine::{Catalog, CatalogOptions};
    /// # use object_store::memory::InMemory;
    /// # tokio::runtime::Builder::new_current_thread().enable_all().build().unwrap().block_on(async {
    /// let catalog = Catalog::open(Arc::new(InMemory::new()), CatalogOptions::default()).await?;
    /// // A lake whose flushes all completed has nothing stranded.
    /// assert!(catalog.reregister_stranded_inline_schemas().await?.is_empty());
    /// # Ok::<(), moraine::Error>(()) }).unwrap();
    /// ```
    pub async fn reregister_stranded_inline_schemas(&self) -> Result<Vec<(u64, u64)>> {
        self.writer()?;

        let session = self.begin_read().await?;
        let found = stranded_inline_schemas(session.handle()).await;
        session.finish();
        let (stranded, scan) = found?;
        if stranded.is_empty() {
            // Reported rather than returned silently: a pass that repairs
            // nothing and a store with nothing to repair are otherwise
            // indistinguishable.
            info!(
                markers = scan.markers,
                without_rows = scan.without_rows,
                without_schema = scan.without_schema,
                "no inlined schema version needed re-registering"
            );
            return Ok(stranded);
        }

        let tx = self.begin_write_tx()?;
        for &(table_id, schema_version) in &stranded {
            let (key, _) = inline_schema_undrop_write(table_id, schema_version);
            tx.delete(key).map_err(Error::from)?;
        }
        // Non-durable: clearing a marker is idempotent, so a commit lost
        // to a crash leaves versions the next pass rediscovers.
        tx.commit().await.map_err(Error::from)?;

        info!(
            markers = scan.markers,
            without_rows = scan.without_rows,
            without_schema = scan.without_schema,
            versions = stranded.len(),
            "re-registered inlined schema versions that still held rows: {stranded:?}"
        );
        Ok(stranded)
    }

    /// Merges each targeted subspace's sorted runs into one, reclaiming the
    /// superseded versions and tombstones they hold.
    ///
    /// A subspace with no sorted runs is skipped, as is one already being
    /// merged.
    ///
    /// With [`CompactStoreRequest::wait`] set, the call returns once every
    /// submitted merge has committed or failed. A merge that outlives the
    /// wait is **not** cancelled: it keeps running, is reported
    /// [`MergeOutcome::Pending`], and a later census shows the result.
    ///
    /// # Errors
    ///
    /// Returns [`Error::Constraint`] if the catalog was opened read-only, or
    /// a store error if the merge cannot be submitted.
    #[allow(
        clippy::too_many_lines,
        reason = "the method keeps one ordered submit, await, classify, and measure protocol"
    )]
    pub async fn compact_store(&self, request: CompactStoreRequest) -> Result<CompactStoreReport> {
        self.require_writes()?;
        if request.require_completed && request.wait.is_none() {
            return Err(Error::Configuration(
                "require_completed needs a nonzero wait budget".to_owned(),
            ));
        }

        let target = match &request.target {
            CompactionTarget::WholeStore => None,
            CompactionTarget::Subspace(name) => match name.subspace() {
                Some(subspace) => Some(subspace),
                None => {
                    return Err(Error::Configuration(format!(
                        "{name} is not a subspace this build can merge"
                    )));
                }
            },
        };

        let before = self.store_census(CensusRequest::default()).await?;
        let submitted = store_compaction::submit_full_merge(
            &self.location.path,
            Arc::clone(&self.location.object_store),
            target,
        )
        .await?;

        let outcomes = if submitted.is_empty() {
            Vec::new()
        } else if let Some(budget) = request.wait {
            let mut outcomes: Vec<_> =
                stream::iter(submitted.iter().enumerate().map(|(position, merge)| {
                    let object_store = Arc::clone(&self.location.object_store);
                    async move {
                        store_compaction::await_merge(
                            &self.location.path,
                            object_store,
                            &merge.compaction,
                            budget,
                        )
                        .await
                        .map(|outcome| (position, outcome))
                    }
                }))
                .buffer_unordered(submitted.len())
                .try_collect()
                .await?;
            outcomes.sort_unstable_by_key(|(position, _)| *position);
            outcomes
                .into_iter()
                .map(|(_, outcome)| Some(outcome))
                .collect()
        } else {
            vec![None; submitted.len()]
        };

        let mut merges: Vec<SubspaceMerge> = submitted
            .iter()
            .zip(outcomes)
            .map(|(merge, outcome)| {
                let subspace = SubspaceName::of_prefix(&merge.segment);
                let outcome = match outcome {
                    None | Some(MergeEnd::Pending) => MergeOutcome::Pending,
                    Some(MergeEnd::Completed) => MergeOutcome::Completed,
                    Some(MergeEnd::Failed) => {
                        MergeOutcome::Failed("the merge ended without committing".to_string())
                    }
                };
                SubspaceMerge {
                    bytes_before: bytes_of(&before, &subspace),
                    subspace,
                    outcome,
                    bytes_after: None,
                }
            })
            .collect();

        // Every subspace the request covered but nothing was submitted for
        // is reported rather than dropped, so two calls stay comparable.
        for measured in &before.subspaces {
            let covered =
                target.is_none_or(|subspace| SubspaceName::from(subspace) == measured.subspace);
            if !covered || merges.iter().any(|m| m.subspace == measured.subspace) {
                continue;
            }
            // A plan omits a tree only when it has no sorted runs; one
            // already being merged is adopted, not omitted.
            merges.push(SubspaceMerge {
                subspace: measured.subspace.clone(),
                outcome: MergeOutcome::Skipped("no sorted runs to merge"),
                bytes_before: measured.bytes,
                bytes_after: None,
            });
        }

        if merges
            .iter()
            .any(|merge| merge.outcome == MergeOutcome::Completed)
        {
            let after = self.store_census(CensusRequest::default()).await?;
            for merge in &mut merges {
                if merge.outcome == MergeOutcome::Completed {
                    merge.bytes_after = Some(bytes_of(&after, &merge.subspace));
                }
            }
        }

        if request.require_completed {
            verify_merges(&merges)?;
        }

        Ok(CompactStoreReport { merges })
    }

    /// Every table id the catalog still records, live or in history — the
    /// tables a read at a resolvable snapshot can name.
    async fn recorded_tables(&self) -> Result<HashSet<u64>> {
        let scope = self.index_read_scope().await?;
        let session = scope.reads().begin_read().await?;
        let mut seen = HashSet::new();
        let mut current = session
            .handle()
            .scan_prefix(
                crate::store::key::current_entity_kind_prefix(EntityKind::Table),
                ..,
                ScanShape::bounded().reuse_only(),
            )
            .await?;
        while let Some(entry) = current.next().await? {
            if let Key::Current(crate::store::key::CurrentKey::Entity(EntityKey::Table {
                table_id,
            })) = Key::decode(&entry.key)?
            {
                seen.insert(table_id);
            }
        }
        // One kind, not the whole subspace: every other kind's history
        // would be read and decoded only to be discarded.
        let visited =
            store_read::visit_history_keys(session.handle(), EntityKind::Table, |history| {
                if let EntityKey::Table { table_id } = history.entity {
                    seen.insert(table_id);
                }
            })
            .await;
        session.finish();
        visited?;

        Ok(seen)
    }

    /// Deletes every `inline/*` record of a table the catalog records
    /// nowhere, `batch_size` keys per commit. Returns the tables swept and
    /// the keys deleted.
    async fn reclaim_orphaned_inline_tables(&self, batch_size: usize) -> Result<(u64, u64)> {
        let session = self.begin_read().await?;
        let registered = store_inline::scan_all_inline_schema_keys(session.handle()).await;
        session.finish();

        let recorded = self.recorded_tables().await?;
        let orphans: BTreeSet<u64> = registered?
            .into_iter()
            .map(|(table_id, _)| table_id)
            .filter(|table_id| !recorded.contains(table_id))
            .collect();

        let mut swept = 0u64;
        let mut reclaimed = 0u64;
        for table_id in orphans {
            let session = self.begin_read().await?;
            let keys = store_inline::scan_inline_table_keys(session.handle(), table_id).await;
            session.finish();
            let keys = keys?;
            if keys.is_empty() {
                continue;
            }

            for batch in keys.chunks(batch_size) {
                self.commit_own_rows(batch.iter().map(|key| (key.clone(), None)).collect())
                    .await?;
                reclaimed += batch.len() as u64;
                self.maintenance_batch_completed().await;
            }
            // Inlined keys fold into no projection, so the maintained ones
            // still hold what the batches removed.
            invalidate_current_state(&self.projections);
            swept += 1;
            info!(
                table_id,
                keys = keys.len(),
                "swept an orphaned inlined table"
            );
        }

        Ok((swept, reclaimed))
    }

    /// Deletes the statistics of every data file absent from both live
    /// state and history, `batch_size` per commit, and returns how many
    /// records went.
    async fn reclaim_orphaned_file_column_stats(&self, batch_size: usize) -> Result<u64> {
        let scope = self.index_read_scope().await?;
        let session = scope.reads().begin_read().await?;
        let handle = session.handle();
        let mut stats = handle
            .scan_prefix(
                crate::store::key::current_entity_kind_prefix(EntityKind::FileColumnStats),
                ..,
                ScanShape::bounded().reuse_only(),
            )
            .await?;
        let mut last_file = None;
        let mut batch = Vec::new();
        let mut total = 0;
        while let Some(entry) = stats.next().await? {
            let Key::Current(crate::store::key::CurrentKey::Entity(EntityKey::FileColumnStats {
                table_id,
                data_file_id,
                ..
            })) = Key::decode(&entry.key)?
            else {
                return Err(Error::Corruption(
                    "unexpected key in file statistics scan".into(),
                ));
            };
            let identity = (table_id, data_file_id);
            let resolvable = if let Some((previous, resolvable)) =
                last_file.filter(|(previous, _)| *previous == identity)
            {
                let _ = previous;
                resolvable
            } else {
                let file = EntityKey::File {
                    table_id,
                    data_file_id,
                };
                let live = handle.get(Key::current(file).encode()).await?.is_some();
                let historical = if live {
                    false
                } else {
                    handle
                        .scan_prefix(
                            crate::store::key::history_entity_prefix(file),
                            ..,
                            ScanShape::seek().retain(),
                        )
                        .await?
                        .next()
                        .await?
                        .is_some()
                };
                last_file = Some((identity, live || historical));
                live || historical
            };
            if !resolvable {
                batch.push((entry.key.to_vec(), None));
            }
            if batch.len() >= batch_size {
                total += batch.len() as u64;
                self.commit_own_rows(std::mem::take(&mut batch)).await?;
                self.maintenance_batch_completed().await;
            }
        }
        if !batch.is_empty() {
            total += batch.len() as u64;
            self.commit_own_rows(batch).await?;
        }
        session.finish();
        Ok(total)
    }

    async fn maintenance_batch_completed(&self) {
        if let Some(log) = self.store.commit_log() {
            log.store.maintenance_batch_completed().await;
        }
    }

    /// Deletes every entry of one dead index: one streaming scan of the
    /// range, `batch_size` deletes per commit, a progress record every
    /// `SWEEP_PROGRESS_BATCHES` batches and one more when the range is
    /// empty.
    async fn reclaim_dead_range(
        &self,
        kind: IndexKind,
        index_id: u64,
        batch_size: usize,
    ) -> Result<u64> {
        let started = Instant::now();
        // One scan for the whole range. Its snapshot predates every delete
        // below, so it never revisits a key; a scan per batch would pay a
        // seek and a fresh read-ahead for every commit.
        let session = self.begin_read().await?;
        let mut entries = session
            .handle()
            .scan_prefix(
                index_index_prefix(kind, index_id),
                ..,
                ScanShape::wide().reuse_only(),
            )
            .await?;

        let mut total = 0u64;
        let mut batches = 0u64;
        loop {
            let mut deletes: Vec<commit::StagedWrite> = Vec::with_capacity(batch_size);
            while deletes.len() < batch_size {
                match entries.next().await? {
                    Some(entry) => deletes.push((entry.key.to_vec(), None)),
                    None => break,
                }
            }
            if deletes.is_empty() {
                break;
            }
            let batch = deletes.len() as u64;
            // A head-preserving commit per batch; the deletes are
            // idempotent, so a batch lost to a crash leaves entries a later
            // pass rediscovers.
            self.commit_own_rows(deletes).await?;
            total = total.saturating_add(batch);
            batches = batches.saturating_add(1);
            if batches.is_multiple_of(SWEEP_PROGRESS_BATCHES) {
                info!(
                    kind = ?kind,
                    index_id,
                    reclaimed = total,
                    batches,
                    elapsed_ms = milliseconds(started.elapsed()),
                    "reclaiming a dead index's entries"
                );
            }
            self.maintenance_batch_completed().await;
        }
        drop(entries);
        session.finish();

        info!(
            kind = ?kind,
            index_id,
            reclaimed = total,
            batches,
            elapsed_ms = milliseconds(started.elapsed()),
            "reclaimed a dead index's entries"
        );
        Ok(total)
    }
}

#[cfg(test)]
mod tests {
    use std::sync::Arc;

    use object_store::memory::InMemory;

    use super::{StrandedScan, stranded_inline_schemas};
    use crate::{
        Catalog, CatalogOptions,
        store::{
            handle::ReadHandle,
            key::{InlineKey, Key},
        },
    };

    #[tokio::test]
    async fn statistics_reclamation_reads_keys_in_bounded_batches() {
        use crate::store::key::EntityKey;
        let catalog = Catalog::open(Arc::new(InMemory::new()), CatalogOptions::default())
            .await
            .unwrap();
        let tx = catalog.begin_write_tx().unwrap();
        tx.put(
            Key::current(EntityKey::View { view_id: 99 }).encode(),
            [0xff],
        )
        .unwrap();
        tx.put(
            Key::current(EntityKey::File {
                table_id: 1,
                data_file_id: 1,
            })
            .encode(),
            [0xff],
        )
        .unwrap();
        tx.put(
            Key::history(
                EntityKey::File {
                    table_id: 1,
                    data_file_id: 3,
                },
                1,
            )
            .encode(),
            [0xff],
        )
        .unwrap();
        for data_file_id in 1..=3 {
            tx.put(
                Key::current(EntityKey::FileColumnStats {
                    table_id: 1,
                    data_file_id,
                    column_id: 1,
                })
                .encode(),
                [0xff],
            )
            .unwrap();
        }
        catalog.commit_write_tx(tx).await.unwrap();
        assert_eq!(
            catalog.reclaim_orphaned_file_column_stats(1).await.unwrap(),
            1
        );
        let session = catalog.begin_read().await.unwrap();
        for (data_file_id, present) in [(1, true), (2, false), (3, true)] {
            assert_eq!(
                session
                    .handle()
                    .get(
                        Key::current(EntityKey::FileColumnStats {
                            table_id: 1,
                            data_file_id,
                            column_id: 1
                        })
                        .encode()
                    )
                    .await
                    .unwrap()
                    .is_some(),
                present
            );
        }
        session.finish();
        catalog.close().await.unwrap();
    }

    #[tokio::test]
    async fn index_sweep_preserves_indexes_created_after_its_snapshot() {
        use std::cell::Cell;

        use crate::{ColumnDef, ColumnId, IndexDef, IndexEntry, IndexKeyValue, IntWidth};

        let catalog = Catalog::open(Arc::new(InMemory::new()), CatalogOptions::default())
            .await
            .unwrap();
        let table = Cell::new(None);
        catalog
            .commit_materialized(|tx| {
                let schema = tx.create_schema("s")?;
                table.set(Some(tx.create_table(
                    schema,
                    "t",
                    &[ColumnDef {
                        name: "id".into(),
                        column_type: "BIGINT".into(),
                        nulls_allowed: true,
                        default_value: None,
                        children: Vec::new(),
                        ..Default::default()
                    }],
                )?));
                Ok(())
            })
            .await
            .unwrap();
        let table = table.get().unwrap();
        let before = catalog.materialized().await.unwrap();

        for unique in [false, true] {
            let index = Cell::new(None);
            let value = IndexKeyValue::Int {
                value: 7,
                width: IntWidth::I64,
            };
            catalog
                .commit_materialized(|tx| {
                    index.set(Some(tx.create_index(
                        table,
                        &IndexDef {
                            name: format!("index_{unique}"),
                            columns: vec![ColumnId::new(1)],
                            unique,
                        },
                        &[IndexEntry {
                            row_id: 0,
                            values: vec![Some(value.clone())],
                        }],
                    )?));
                    Ok(())
                })
                .await
                .unwrap();
            let mut report = super::MaintenanceReport::default();
            catalog
                .reclaim_orphaned_indexes(
                    &before,
                    &super::MaintenanceRequest::default(),
                    &mut report,
                )
                .await
                .unwrap();
            assert_eq!(report.index_entries_reclaimed, 0);
            assert_eq!(
                catalog
                    .index_lookup(table, index.get().unwrap(), &[value])
                    .await
                    .unwrap()
                    .len(),
                1
            );
        }
        catalog.close().await.unwrap();
    }

    /// Writes one raw inline key. The scans behind the repair read keys
    /// alone, so the value only has to exist.
    async fn put(catalog: &Catalog, key: Key) {
        let tx = catalog.begin_write_tx().unwrap();
        tx.put(key.encode(), b"x").unwrap();
        tx.commit().await.unwrap();
    }

    /// A deregistered version is repairable only when it has both a schema
    /// record and live rows. The two ways it can fail that are counted
    /// apart, so a pass that repairs nothing says which it saw.
    #[tokio::test]
    async fn a_declined_marker_is_attributed_to_what_it_lacked() {
        let catalog = Catalog::open(Arc::new(InMemory::new()), CatalogOptions::default())
            .await
            .unwrap();

        // (1, 0): schema record and a locator — stranded, and repairable.
        put(
            &catalog,
            Key::Inline(InlineKey::Schema {
                table_id: 1,
                schema_version: 0,
            }),
        )
        .await;
        put(
            &catalog,
            Key::Inline(InlineKey::SchemaDropped {
                table_id: 1,
                schema_version: 0,
            }),
        )
        .await;
        put(
            &catalog,
            Key::Inline(InlineKey::ChunkLocator {
                table_id: 1,
                row_id_end: 1,
                schema_version: 0,
                begin_snapshot: 1,
                chunk_seq: 0,
            }),
        )
        .await;

        // (1, 1): a schema record but no locator — the flush emptied it.
        put(
            &catalog,
            Key::Inline(InlineKey::Schema {
                table_id: 1,
                schema_version: 1,
            }),
        )
        .await;
        put(
            &catalog,
            Key::Inline(InlineKey::SchemaDropped {
                table_id: 1,
                schema_version: 1,
            }),
        )
        .await;

        // (2, 0): rows but no schema record — the table itself is gone.
        put(
            &catalog,
            Key::Inline(InlineKey::SchemaDropped {
                table_id: 2,
                schema_version: 0,
            }),
        )
        .await;
        put(
            &catalog,
            Key::Inline(InlineKey::ChunkLocator {
                table_id: 2,
                row_id_end: 1,
                schema_version: 0,
                begin_snapshot: 1,
                chunk_seq: 0,
            }),
        )
        .await;

        let tx = catalog.begin_write_tx().unwrap();
        let (stranded, scan) = stranded_inline_schemas(ReadHandle::Tx(&tx)).await.unwrap();

        assert_eq!(stranded, vec![(1, 0)]);
        assert_eq!(
            scan,
            StrandedScan {
                markers: 3,
                without_rows: 1,
                without_schema: 1,
            }
        );

        catalog.close().await.unwrap();
    }

    /// A store with no marker at all is reported as examined, not as an
    /// empty repair indistinguishable from a declined one.
    #[tokio::test]
    async fn a_store_with_no_marker_reports_nothing_examined() {
        let catalog = Catalog::open(Arc::new(InMemory::new()), CatalogOptions::default())
            .await
            .unwrap();

        let tx = catalog.begin_write_tx().unwrap();
        let (stranded, scan) = stranded_inline_schemas(ReadHandle::Tx(&tx)).await.unwrap();

        assert!(stranded.is_empty());
        assert_eq!(scan, StrandedScan::default());

        catalog.close().await.unwrap();
    }
}
