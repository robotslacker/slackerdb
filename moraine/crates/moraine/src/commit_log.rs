//! The seam a bucket-resident commit log plugs into. A library that keeps a
//! store's commits as slot objects hands the catalog a [`CommitStore`]: the
//! write every process shares, over the SlateDB store or reader the catalog
//! opened. The catalog decides nothing about slots. It derives the sequence
//! a batch names, stamps the format, supplies the two hooks the library
//! needs — how to open the store as its writer, and what a folded slot must
//! carry — and calls through. This crate holds the seam and nothing of the
//! log; a store stamped for the log cannot be opened without a provider.
//!
//! A host supplies a provider one of two ways: per open, through
//! [`CatalogOptions::commit_log`](crate::CatalogOptions::commit_log), or
//! once per process, through [`register_commit_log`], which is how a
//! library linked into the DuckDB extension reaches an attach it never sees
//! the options of. The per-open provider outranks the registered one.
//!
//! Every byte that crosses the seam is opaque to the library: a
//! [`SlotWrite`] is a key and a value the catalog encoded, and a
//! [`SlotCommit`] is a batch of them with what it was validated against.

use std::{
    any::Any,
    fmt,
    sync::{Arc, OnceLock},
};

use async_trait::async_trait;
use object_store::ObjectStore;
use slatedb::{
    Db, DbReader,
    wal::{WalGc, WalReader, WriterInit},
};

use crate::error::{Error, Result};

/// One write a slot carries: a key and its value, or a delete.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct SlotWrite {
    /// The store key, as the catalog encodes it.
    pub key: Vec<u8>,
    /// The value written, or `None` to delete the key.
    pub value: Option<Vec<u8>>,
}

/// One commit offered to the log: a batch of writes under an id the
/// committer minted, with the head it was validated against.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct SlotCommit {
    /// The committer-minted id, unique across every committer sharing the
    /// log; an ambiguous put is resolved by matching it.
    pub transaction_id: [u8; 16],
    /// The snapshot id this commit was validated against.
    pub validated_head: u64,
    /// The commit's DuckLake `changes_made` classification, if it minted a
    /// snapshot; empty otherwise.
    pub changes_made: String,
    /// The writes, in the order they apply.
    pub writes: Vec<SlotWrite>,
}

/// What one slot holds: the commits that won it, in order.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct SlotEnvelope {
    /// The commits, in the order they apply.
    pub commits: Vec<SlotCommit>,
}

impl SlotEnvelope {
    /// Every write the envelope's commits carry, in order.
    pub fn writes(&self) -> impl Iterator<Item = &SlotWrite> + '_ {
        self.commits.iter().flat_map(|commit| commit.writes.iter())
    }
}

/// How an offer ended.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum SlotOffer {
    /// The validated commit durably holds `sequence`; a fresh fixed view can
    /// read it.
    Won {
        /// The sequence won.
        sequence: u64,
    },
    /// Another committer holds the sequence raced. The caller acquires a
    /// fresh fixed view and revalidates before retrying.
    Lost {
        /// The sequence raced.
        sequence: u64,
        /// The envelope that holds it.
        winner: SlotEnvelope,
        /// The last sequence this process's store now covers.
        through: u64,
    },
}

/// How an adoption ended. Either way the stamp that holds the first slot is
/// in this process's store already.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum SlotAdoption {
    /// This process's stamp holds the first slot.
    Adopted,
    /// A peer's stamp holds the first slot; here it is, for the catalog to
    /// check.
    AdoptedByPeer(SlotEnvelope),
}

/// The shared commit interface over the store or reader the catalog opened.
/// The provider owns log offers, reader refresh, and holder folds; maintenance
/// scheduling is independent of committing callers.
#[async_trait]
pub trait CommitStore: fmt::Debug + Send + Sync + 'static {
    /// Whether the log has been adopted: a store's stamp holds its first
    /// slot.
    ///
    /// # Errors
    ///
    /// [`Error::CommitOutcomeUnknown`] when the log could not be read.
    async fn adopted(&self) -> Result<bool>;

    /// Adopts a log nothing has adopted, with `stamp` as its first slot,
    /// numbering the slots past the store's own history. Only a process
    /// holding the store can. A peer may have adopted first; its stamp
    /// comes back, applied already.
    ///
    /// # Errors
    ///
    /// As [`write_at`](Self::write_at); [`Error::Constraint`] on a follower
    /// or a log adopted already.
    async fn adopt(&self, stamp: SlotCommit) -> Result<SlotAdoption>;

    /// Offers `commit` as the slot at `sequence`, which the caller derives
    /// from the state the commit was prepared against: a stale state names
    /// a taken slot and loses. The sequence may be at most one past what
    /// the durable log's tail. A win is acknowledged at the immutable slot;
    /// reader refresh and maintenance are separate operations.
    ///
    /// # Errors
    ///
    /// [`Error::CommitOutcomeUnknown`] when the log could not be reached, a
    /// put could not be attributed, or the slot was won and this process's
    /// store could not take it, in which case the error names the sequence
    /// and a reopen folds it; [`Error::Fenced`] when another process has
    /// taken a held store; [`Error::Corruption`] when a slot is not a valid
    /// envelope or the log is damaged.
    async fn write_at(&self, sequence: u64, commit: SlotCommit) -> Result<SlotOffer>;

    /// Folds what has landed past this process's cursor into the store it
    /// holds, or refreshes the reader it follows. Returns how many slots
    /// that was.
    ///
    /// # Errors
    ///
    /// As [`write_at`](Self::write_at).
    async fn fold_tail(&self) -> Result<u64>;

    /// Notifies the provider after a bounded maintenance batch.
    /// Providers may yield here to regulate maintenance writes.
    async fn maintenance_batch_completed(&self) {}

    /// Writes a held store out and lets it go, and closes the store or
    /// reader this was built over. The catalog closes neither itself.
    ///
    /// # Errors
    ///
    /// The store's error on the close.
    async fn close(&self) -> Result<()>;
}

/// One writer open's cursor, shared by its plug and the store built over
/// it. The provider mints it, the catalog builds the SlateDB writer over
/// [`writer_init`](Self::writer_init), and hands both back to the provider.
#[async_trait]
pub trait WriterSession: Any + Send + Sync + 'static {
    /// The write-ahead-log plug the writer is built with.
    fn writer_init(&self) -> Box<dyn WriterInit>;

    /// Whether the log has been adopted, asked before the store is built:
    /// a store not yet adopted drains its own log into the tree first,
    /// since the plug replays the log in place of it.
    ///
    /// # Errors
    ///
    /// [`Error::CommitOutcomeUnknown`] when the log could not be read.
    async fn adopted(&self) -> Result<bool>;

    /// The session as the crate that minted it knows it.
    fn as_any(&self) -> &dyn Any;
}

/// One reader open's cursor, shared by its plug and the store built over
/// it.
#[async_trait]
pub trait ReaderSession: Any + Send + Sync + 'static {
    /// The write-ahead-log plug the reader is built with.
    fn reader(&self) -> Arc<dyn WalReader>;

    /// Opens one fixed, protected view of the durable log using the configured
    /// reader builder. The reader owns protection until it closes.
    ///
    /// # Errors
    /// Returns an error when the boundary cannot be captured or replayed.
    async fn open_fixed_reader(
        &self,
        builder: slatedb::DbReaderBuilder<String>,
        options: slatedb::config::DbReaderOptions,
        admin: slatedb::admin::Admin,
    ) -> Result<DbReader>;

    /// Opens a successor fixed view, sharing the previous reader's replay data.
    /// Returns `None` when incremental opening is unsupported. The successor
    /// must retain protection independently and leave the previous view
    /// unchanged. Shared checkpoint ownership is allowed if closing either
    /// view cannot invalidate the other.
    ///
    /// # Errors
    /// Returns an error when the successor cannot be captured or replayed.
    async fn open_incremental_reader(
        &self,
        _previous: &DbReader,
        _builder: slatedb::DbReaderBuilder<String>,
        _options: slatedb::config::DbReaderOptions,
        _admin: slatedb::admin::Admin,
    ) -> Result<Option<DbReader>> {
        Ok(None)
    }

    /// Whether a protected reader still contains every durable commit.
    /// Defaults to false. Returning true must not advance the reader's view.
    ///
    /// # Errors
    /// Returns an error when freshness cannot be established.
    async fn can_reuse(&self, _reader: &DbReader) -> Result<bool> {
        Ok(false)
    }

    /// The session as the crate that minted it knows it.
    fn as_any(&self) -> &dyn Any;
}

/// Opens the store as a writer for maintenance over a fresh provider session.
/// The catalog uses its normal writer open, whose WAL replay folds the log.
#[async_trait]
pub trait TakeStore: Send + Sync + 'static {
    /// Opens the store as its writer. Callers check admission before opening;
    /// `None` permits implementations to decline an unavailable writer.
    ///
    /// # Errors
    ///
    /// As [`Catalog::open`](crate::Catalog::open).
    async fn take(&self) -> Result<Option<(Db, Arc<dyn WriterSession>)>>;
}

/// A check the library runs on every slot before it folds it. A slot the
/// check refuses is not folded, and the fold stops with the refusal.
pub type Inspect = Arc<dyn Fn(u64, &SlotEnvelope) -> Result<()> + Send + Sync>;

/// What the catalog hands the library with a store or reader: how to open
/// the store as its writer, what every folded slot must carry, where the
/// store lives.
#[derive(Clone)]
pub struct CatalogHooks {
    /// How to open the store as its writer.
    pub take: Arc<dyn TakeStore>,
    /// What every slot must carry to be folded.
    pub inspect: Inspect,
    /// The store's path, as it was opened: where the manifests are.
    pub path: String,
    /// The store's object store, as it was opened.
    pub object_store: Arc<dyn ObjectStore>,
}

impl fmt::Debug for CatalogHooks {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("CatalogHooks")
            .field("path", &self.path)
            .finish_non_exhaustive()
    }
}

/// What a commit-log library hands the catalog, for the store at a path on
/// the object store that holds its log.
///
/// Every method receives the object store the catalog records as its log
/// store — the catalog store itself unless a separate one was configured —
/// already wrapped in the catalog's retrying transport, and the catalog's
/// path within it. One session per open: the catalog builds its SlateDB
/// handle over the session's plug and hands both back.
pub trait CommitLogProvider: fmt::Debug + Send + Sync + 'static {
    /// A fresh writer session for one read-write open.
    fn writer_session(&self, log_store: Arc<dyn ObjectStore>, path: &str)
    -> Arc<dyn WriterSession>;

    /// A fresh reader session including the durable log for one read-only open.
    fn reader_session(&self, log_store: Arc<dyn ObjectStore>, path: &str)
    -> Arc<dyn ReaderSession>;

    /// The commit store over a writer the catalog opened with `session`'s
    /// plug: a holder, into which every slot folds.
    fn holding(
        &self,
        db: Db,
        session: Arc<dyn WriterSession>,
        hooks: CatalogHooks,
    ) -> Arc<dyn CommitStore>;

    /// The commit store over a reader the catalog opened with `session`'s
    /// plug: a follower whose writes land as slots. Maintenance opens a
    /// separate writer through the hooks.
    fn following(
        &self,
        reader: Arc<DbReader>,
        session: Arc<dyn ReaderSession>,
        hooks: CatalogHooks,
    ) -> Arc<dyn CommitStore>;

    /// The plug SlateDB's garbage collector truncates the log through, for
    /// a maintenance process collecting on a store's behalf.
    fn garbage_collector(&self, log_store: Arc<dyn ObjectStore>, path: &str) -> Arc<dyn WalGc>;

    /// Whether maintenance outside this writer owns compaction and collection;
    /// defaults to `false`. Disables SlateDB's compactor and collector, like
    /// [`CatalogOptions::external_compaction`]. A maintenance worker must
    /// compact the folded files to keep the store below its L0 limit.
    ///
    /// [`CatalogOptions::external_compaction`]: crate::CatalogOptions::external_compaction
    fn external_compaction(&self) -> bool {
        false
    }
}

/// The catalog's binding to the commit store it commits through, and the
/// batch counter the log's first slot stands on: slot `k` carries the head
/// stamp at `batch_origin + k - 1`, which is how a batch names its slot.
#[derive(Clone)]
pub(crate) struct LogCommitter {
    pub(crate) store: Arc<dyn CommitStore>,
    pub(crate) batch_origin: u64,
}

impl fmt::Debug for LogCommitter {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("LogCommitter")
            .field("store", &self.store)
            .field("batch_origin", &self.batch_origin)
            .finish()
    }
}

impl LogCommitter {
    /// The slot a batch stamping the head at `batch_seq` belongs to.
    pub(crate) fn sequence_of(&self, batch_seq: u64) -> u64 {
        batch_seq
            .saturating_sub(self.batch_origin)
            .saturating_add(1)
    }
}

static REGISTERED: OnceLock<Arc<dyn CommitLogProvider>> = OnceLock::new();

/// Registers the process's commit-log provider, for opens that carry no
/// provider of their own. Refuses a second registration: one process, one
/// library.
///
/// # Errors
///
/// [`Error::Configuration`] when a provider is already registered.
pub fn register_commit_log(provider: Arc<dyn CommitLogProvider>) -> Result<()> {
    REGISTERED.set(provider).map_err(|_| {
        Error::Configuration(
            "a commit-log provider is already registered for this process".to_string(),
        )
    })
}

/// The provider registered for this process, if any.
pub(crate) fn registered_commit_log() -> Option<Arc<dyn CommitLogProvider>> {
    REGISTERED.get().map(Arc::clone)
}

/// A fresh committer-minted transaction id.
pub(crate) fn mint_transaction_id() -> [u8; 16] {
    *uuid::Uuid::new_v4().as_bytes()
}

#[cfg(test)]
pub(crate) mod test_log;
#[cfg(test)]
mod tests;
