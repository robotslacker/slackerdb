//! Catalog attachment, configuration, migration, and teardown.

use std::{
    ffi::{CStr, c_char, c_void},
    panic::{AssertUnwindSafe, catch_unwind},
    ptr,
    sync::Arc,
};

use moraine::CatalogOptions;
use object_store::{ObjectStore, aws::AmazonS3Builder, local::LocalFileSystem, memory::InMemory};
use tracing::{info, warn};

use super::{
    free_c_string, guard,
    s3_credentials::{MoraineS3CredentialSource, RefreshingCredentials},
    to_c_string,
    wal_store::{MoraineWalStore, borrow_wal_store, refuse_wal_store_in_data_path},
};
use crate::{
    abi::guard_into,
    error::{AbiError, MoraineError, codes},
    runtime::{
        AttachedCatalog, CANCELLED_ATTACH_SHUTDOWN, DataFiles, DataSlot, MoraineCatalogHandle,
        MoraineInterruptProbe, block_on_cancellable_in, new_runtime,
    },
};

/// Mirrors the C `MoraineS3Config`: S3 credentials for an `s3://` store,
/// sourced from a DuckDB secret. A null or entirely unset config uses the
/// AWS_* environment; `use_ssl` is -1 unset, 0 false, 1 true.
///
/// # Borrowing contract
///
/// The struct and non-null NUL-terminated strings must stay live for the ABI
/// call. A non-null `credential_source` must stay live for that call and obey
/// its callback contract; Rust retains its context for the store's lifetime.
#[repr(C)]
pub struct MoraineS3Config {
    /// AWS access key id.
    pub key_id: *const c_char,
    /// AWS secret access key.
    pub secret: *const c_char,
    /// AWS region.
    pub region: *const c_char,
    /// AWS session token, for temporary credentials.
    pub session_token: *const c_char,
    /// Endpoint URL for S3-compatible stores (e.g. MinIO).
    pub endpoint: *const c_char,
    /// Addressing style: `"path"` or `"vhost"`.
    pub url_style: *const c_char,
    /// TLS toggle: -1 unset, 0 plain HTTP, 1 HTTPS.
    pub use_ssl: i32,
    /// Optional refreshable credentials, retained when borrowed by Rust.
    pub credential_source: *const MoraineS3CredentialSource,
}

/// Explicit S3 settings borrowed from a [`MoraineS3Config`].
pub(crate) struct S3Creds<'a> {
    key_id: Option<&'a str>,
    secret: Option<&'a str>,
    region: Option<&'a str>,
    session_token: Option<&'a str>,
    endpoint: Option<&'a str>,
    url_style: Option<&'a str>,
    use_ssl: Option<bool>,
    provider: Option<Arc<RefreshingCredentials>>,
}

impl S3Creds<'_> {
    /// A copy that outlives the C strings it was borrowed from.
    pub(crate) fn to_owned(&self) -> OwnedS3Creds {
        OwnedS3Creds {
            key_id: self.key_id.map(str::to_owned),
            secret: self.secret.map(str::to_owned),
            region: self.region.map(str::to_owned),
            session_token: self.session_token.map(str::to_owned),
            endpoint: self.endpoint.map(str::to_owned),
            url_style: self.url_style.map(str::to_owned),
            use_ssl: self.use_ssl,
            provider: self.provider.clone(),
        }
    }
}

/// [`S3Creds`] owned by the handle, for a data store opened after attach.
pub(crate) struct OwnedS3Creds {
    key_id: Option<String>,
    secret: Option<String>,
    region: Option<String>,
    session_token: Option<String>,
    endpoint: Option<String>,
    url_style: Option<String>,
    use_ssl: Option<bool>,
    provider: Option<Arc<RefreshingCredentials>>,
}

impl OwnedS3Creds {
    fn borrow(&self) -> S3Creds<'_> {
        S3Creds {
            key_id: self.key_id.as_deref(),
            secret: self.secret.as_deref(),
            region: self.region.as_deref(),
            session_token: self.session_token.as_deref(),
            endpoint: self.endpoint.as_deref(),
            url_style: self.url_style.as_deref(),
            use_ssl: self.use_ssl,
            provider: self.provider.clone(),
        }
    }
}

/// Borrows explicit settings; null or entirely unset uses the environment.
///
/// # Safety
///
/// `s3`, if non-null, must point to a valid [`MoraineS3Config`] whose
/// non-null string fields are NUL-terminated C strings, all valid for
/// reads for the duration of the borrow.
/// A non-null credential source must obey its callback contract.
pub(crate) unsafe fn borrow_s3_creds<'a>(s3: *const MoraineS3Config) -> Option<S3Creds<'a>> {
    // SAFETY: caller contract above.
    let config = unsafe { s3.as_ref() }?;
    // SAFETY: each string field is null or a NUL-terminated C string valid
    // for the borrow, per the same contract.
    let credentials = unsafe {
        S3Creds {
            key_id: opt_str(config.key_id),
            secret: opt_str(config.secret),
            region: opt_str(config.region),
            session_token: opt_str(config.session_token),
            endpoint: opt_str(config.endpoint),
            url_style: opt_str(config.url_style),
            use_ssl: match config.use_ssl {
                0 => Some(false),
                1 => Some(true),
                _ => None,
            },
            provider: config
                .credential_source
                .as_ref()
                .map(|source| Arc::new(RefreshingCredentials::new(source))),
        }
    };
    let configured = [
        credentials.key_id,
        credentials.secret,
        credentials.region,
        credentials.session_token,
        credentials.endpoint,
        credentials.url_style,
    ]
    .iter()
    .any(Option::is_some)
        || credentials.use_ssl.is_some()
        || credentials.provider.is_some();
    configured.then_some(credentials)
}

/// Borrows a nullable C string as `Some(&str)`, mapping null, empty, and
/// non-UTF-8 to `None`. For S3 secret fields; paths use
/// [`opt_borrow_str`], which errors on bad UTF-8.
///
/// # Safety
///
/// `ptr`, if non-null, must point to a NUL-terminated C string valid for
/// reads for the duration of this call.
unsafe fn opt_str<'a>(ptr: *const c_char) -> Option<&'a str> {
    if ptr.is_null() {
        return None;
    }
    // SAFETY: caller contract; non-null checked above.
    let s = unsafe { CStr::from_ptr(ptr) }.to_str().ok()?;
    (!s.is_empty()).then_some(s)
}

/// Borrows a nullable C string as `Some(&str)`: null and empty mean "not
/// given", but invalid UTF-8 fails the call.
///
/// # Safety
///
/// `ptr`, if non-null, must point to a NUL-terminated C string valid for
/// reads for the duration of this call.
pub(crate) unsafe fn opt_borrow_str<'a>(
    ptr: *const c_char,
    arg_name: &str,
) -> Result<Option<&'a str>, AbiError> {
    if ptr.is_null() {
        return Ok(None);
    }
    // SAFETY: caller contract above.
    let s = unsafe { borrow_str(ptr, arg_name) }?;
    Ok((!s.is_empty()).then_some(s))
}

/// The object store an attach path resolves to.
pub(crate) enum StoreKind {
    /// A directory on the local filesystem, created if absent.
    LocalFile,
    /// A fresh, empty in-memory store.
    Memory,
    /// An S3 (or S3-compatible) bucket.
    S3 { bucket: String },
}

impl StoreKind {
    /// Classifies an attach path by scheme, returning the store kind and the
    /// bucket-relative key prefix (empty for local and in-memory stores).
    pub(crate) fn from_path(path: &str) -> Result<(Self, String), AbiError> {
        if let Some(rest) = path.strip_prefix("s3://") {
            let (bucket, prefix) = rest.split_once('/').unwrap_or((rest, ""));
            if bucket.is_empty() {
                return Err(AbiError::invalid_argument(
                    "moraine_attach: s3:// URL is missing a bucket",
                ));
            }
            return Ok((
                Self::S3 {
                    bucket: bucket.to_string(),
                },
                prefix.to_string(),
            ));
        }
        for scheme in [
            "gs://", "gcs://", "azure://", "az://", "http://", "https://",
        ] {
            if path.starts_with(scheme) {
                return Err(AbiError::invalid_argument(format!(
                    "moraine_attach: unsupported store scheme in `{path}` \
                     (supported: a local path, `memory://`, or `s3://`)"
                )));
            }
        }
        if path == "memory://" || path == "memory:" {
            return Ok((Self::Memory, String::new()));
        }
        Ok((Self::LocalFile, String::new()))
    }

    pub(crate) fn open(
        &self,
        path: &str,
        s3: Option<&S3Creds>,
    ) -> Result<(Arc<dyn ObjectStore>, moraine::CacheIdentity), AbiError> {
        match self {
            Self::LocalFile => {
                std::fs::create_dir_all(path).map_err(|e| {
                    AbiError::invalid_argument(format!(
                        "moraine_attach: cannot create directory `{path}`: {e}"
                    ))
                })?;
                let fs = LocalFileSystem::new_with_prefix(path).map_err(|e| {
                    AbiError::invalid_argument(format!(
                        "moraine_attach: cannot open `{path}` as a store root: {e}"
                    ))
                })?;
                let identity = moraine::CacheIdentity::local(&fs).map_err(|error| {
                    AbiError::invalid_argument(format!("cannot identify local store: {error}"))
                })?;
                Ok((Arc::new(fs), identity))
            }
            Self::Memory => Ok((Arc::new(InMemory::new()), moraine::CacheIdentity::default())),
            Self::S3 { bucket } => {
                let builder = s3_builder(bucket, s3);
                let identity = s3_cache_identity(&builder);
                let store = builder.build().map_err(|e| {
                    AbiError::invalid_argument(format!(
                        "moraine_attach: cannot open s3 bucket `{bucket}`: {e} \
                         (check the s3 secret or the AWS_* environment)"
                    ))
                })?;
                Ok((Arc::new(store), identity))
            }
        }
    }
}

/// The configured S3 bucket, with the credentials a secret supplied and
/// whatever the bucket's own name settles.
pub(super) fn s3_builder(bucket: &str, s3: Option<&S3Creds>) -> AmazonS3Builder {
    // With a secret, only the secret's values apply; without one, the
    // environment credential chain does.
    let base = if s3.is_some() {
        AmazonS3Builder::new()
    } else {
        AmazonS3Builder::from_env()
    };
    let mut builder = base.with_bucket_name(bucket);
    // A directory bucket is addressed zonally and signed with a session
    // token, which is a different request shape rather than an option: the
    // name is what says so, and AWS reserves the suffix for it.
    if is_directory_bucket(bucket) {
        builder = builder.with_s3_express(true);
    }
    if let Some(c) = s3 {
        if let Some(provider) = &c.provider {
            builder = builder.with_credentials(provider.clone());
        }
        if let Some(v) = c.key_id {
            builder = builder.with_access_key_id(v);
        }
        if let Some(v) = c.secret {
            builder = builder.with_secret_access_key(v);
        }
        if let Some(v) = c.region {
            builder = builder.with_region(v);
        }
        if let Some(v) = c.session_token {
            builder = builder.with_token(v);
        }
        // DuckDB's secret defaults `endpoint` to `s3.amazonaws.com`;
        // forwarding that would override the region-derived endpoint, and a
        // directory bucket's zonal one.
        if let Some(v) = c.endpoint
            && !v.is_empty()
            && !matches!(v, "s3.amazonaws.com" | "https://s3.amazonaws.com")
        {
            builder = builder.with_endpoint(endpoint_url(v, c.use_ssl));
        }
        if let Some(style @ ("path" | "vhost")) = c.url_style {
            builder = builder.with_virtual_hosted_style_request(style == "vhost");
        }
        if c.use_ssl == Some(false) {
            builder = builder.with_allow_http(true);
        }
    }
    builder
}

/// `endpoint` as a URL. A DuckDB secret names the endpoint without a
/// scheme and says `USE_SSL` instead; `object_store` needs the scheme.
fn endpoint_url(endpoint: &str, use_ssl: Option<bool>) -> String {
    if endpoint.contains("://") {
        return endpoint.to_owned();
    }
    let scheme = if use_ssl == Some(false) {
        "http"
    } else {
        "https"
    };
    format!("{scheme}://{endpoint}")
}

/// Whether `bucket` is an S3 directory bucket — an S3 Express One Zone
/// bucket, whose name ends in the zone and the suffix AWS reserves for
/// them.
fn is_directory_bucket(bucket: &str) -> bool {
    bucket.ends_with("--x-s3") || bucket.ends_with("--xa-s3")
}

/// Identifies the configured S3 object namespace without retaining credentials.
pub(super) fn s3_cache_identity(builder: &AmazonS3Builder) -> moraine::CacheIdentity {
    use object_store::aws::AmazonS3ConfigKey;

    let namespace = [
        AmazonS3ConfigKey::Endpoint,
        AmazonS3ConfigKey::S3Endpoint,
        AmazonS3ConfigKey::Region,
        AmazonS3ConfigKey::Bucket,
        AmazonS3ConfigKey::VirtualHostedStyleRequest,
        AmazonS3ConfigKey::S3Express,
    ]
    .map(|key| builder.get_config_value(&key));
    moraine::CacheIdentity::new(&format!("s3:{namespace:?}"))
}

/// Borrows a raw pointer argument as a `&str`, checking it for null and
/// UTF-8 validity.
///
/// # Safety
///
/// `ptr`, if non-null, must point to a NUL-terminated C string valid for
/// reads for the duration of this call.
pub(crate) unsafe fn borrow_str<'a>(
    ptr: *const c_char,
    arg_name: &str,
) -> Result<&'a str, AbiError> {
    if ptr.is_null() {
        return Err(AbiError::invalid_argument(format!("`{arg_name}` is null")));
    }
    // SAFETY: caller contract above.
    unsafe { CStr::from_ptr(ptr) }
        .to_str()
        .map_err(|_| AbiError::invalid_argument(format!("`{arg_name}` is not valid UTF-8")))
}

/// Borrows a raw byte-buffer argument as a `&[u8]`. A null `ptr` is valid
/// only when `len` is `0`.
///
/// # Safety
///
/// `ptr`, if non-null, must point to `len` valid, readable bytes for the
/// duration of this call.
pub(crate) unsafe fn borrow_bytes<'a>(
    ptr: *const u8,
    len: usize,
    arg_name: &str,
) -> Result<&'a [u8], AbiError> {
    if ptr.is_null() {
        if len == 0 {
            return Ok(&[]);
        }
        return Err(AbiError::invalid_argument(format!(
            "`{arg_name}` is null but its length is nonzero"
        )));
    }
    // SAFETY: caller contract above.
    Ok(unsafe { std::slice::from_raw_parts(ptr, len) })
}

/// Whether two store URIs name the same object store with one containing
/// the other, refusing a scheme neither could name. The comparison itself
/// is the core's, so the attach and `moraine_move_wal` refuse the same
/// layouts.
pub(super) fn nested_stores(one: &str, other: &str) -> Result<bool, AbiError> {
    StoreKind::from_path(one)?;
    StoreKind::from_path(other)?;
    Ok(moraine::store_paths_overlap(one, other))
}

/// Refuses an attach whose catalog store and data root sit on the same
/// object store with one containing the other: DuckLake's orphan cleanup
/// would delete the catalog's own objects.
pub(super) fn refuse_overlapping_data_path(
    store_path: &str,
    data_path: &str,
) -> Result<(), AbiError> {
    if nested_stores(store_path, data_path)? {
        return Err(AbiError::new(
            codes::CONSTRAINT,
            format!(
                "the catalog store `{store_path}` and DATA_PATH `{data_path}` are nested on the \
                 same object store; DuckLake's orphaned-file cleanup lists DATA_PATH and would \
                 delete the catalog's own objects. Put them in sibling locations."
            ),
        ));
    }
    Ok(())
}

/// What resolving one attach's `DATA_PATH` store takes: the paths it is
/// checked against, the credentials it opens with, and whether this attach
/// may record a root the lake has none of.
pub(super) struct DataStoreArguments<'a> {
    pub(super) store_path: &'a str,
    pub(super) data_path_arg: Option<String>,
    pub(super) wal_store: Option<&'a moraine::WalStore>,
    pub(super) read_only: bool,
    pub(super) s3_creds: Option<&'a S3Creds<'a>>,
}

/// What adopting a data root the lake records after attach takes: the
/// paths it is checked against and the credentials it opens with.
pub(crate) struct DataSource {
    store_path: String,
    wal_store: Option<moraine::WalStore>,
    s3: Option<OwnedS3Creds>,
}

/// Refuses a data root nested with the catalog store or the log store,
/// then opens it. DuckLake records the root it is given when it creates
/// the lake, so an attach that named none adopts it here on first use.
pub(crate) fn adopt_data_root(source: &DataSource, root: &str) -> Result<DataFiles, AbiError> {
    refuse_overlapping_data_path(&source.store_path, root)?;
    refuse_wal_store_in_data_path(source.wal_store.as_ref(), root)?;
    let s3 = source.s3.as_ref().map(OwnedS3Creds::borrow);
    open_data_files(root, s3.as_ref())
}

/// Opens the data root with its bucket-relative key prefix.
fn open_data_files(path: &str, s3_creds: Option<&S3Creds>) -> Result<DataFiles, AbiError> {
    let (kind, prefix) = StoreKind::from_path(path)?;
    if matches!(kind, StoreKind::LocalFile) {
        std::fs::create_dir_all(path).map_err(|error| {
            AbiError::invalid_argument(format!("cannot create data directory `{path}`: {error}"))
        })?;
        let prefix = object_store::path::Path::from_filesystem_path(path).map_err(|error| {
            AbiError::invalid_argument(format!("cannot resolve data directory `{path}`: {error}"))
        })?;
        // A foreign file can carry an absolute path outside DATA_PATH.
        let store = LocalFileSystem::new();
        return Ok(DataFiles {
            store: Some(moraine::DataStore::with_cache_identity(
                Arc::new(store),
                moraine::CacheIdentity::unrooted_local(),
            )),
            prefix: prefix.to_string(),
        });
    }
    let (store, identity) = kind.open(path, s3_creds)?;
    Ok(DataFiles {
        store: Some(moraine::DataStore::with_cache_identity(store, identity)),
        prefix,
    })
}

/// Whether the lake records itself as encrypted. Moraine reads no byte of
/// an encrypted data file, so such a lake gets no data store.
pub(crate) async fn lake_is_encrypted(
    catalog: &moraine::ReadOnlyCatalog,
) -> Result<bool, AbiError> {
    let encrypted = moraine::ffi_support::catalog_read::global_option(catalog, "encrypted").await?;
    Ok(encrypted.as_deref() == Some("true"))
}

/// Resolves the `DATA_PATH` store at attach. The recorded data root is
/// authoritative: a differing `data_path_arg` is refused, and a lake with
/// none recorded adopts the given value (recording it unless read-only).
/// `None`/`None` leaves the store to be adopted on first use; an encrypted
/// lake resolves to no store at all.
fn resolve_data_store(
    runtime: &tokio::runtime::Runtime,
    catalog: &AttachedCatalog,
    arguments: DataStoreArguments<'_>,
) -> Result<Option<DataFiles>, AbiError> {
    let DataStoreArguments {
        store_path,
        data_path_arg,
        wal_store,
        read_only,
        s3_creds,
    } = arguments;
    let recorded = runtime
        .block_on(moraine::ffi_support::catalog_read::global_option(
            catalog.reads(),
            "data_path",
        ))
        .map_err(AbiError::from)?;
    // Recorded only after the overlap check below, so a refused attach
    // leaves nothing behind.
    let mut adopting = false;
    let data_root = match (data_path_arg, recorded) {
        (Some(given), Some(recorded)) => {
            if given.trim_end_matches('/') != recorded.trim_end_matches('/') {
                return Err(AbiError::invalid_argument(format!(
                    "META_DATA_PATH `{given}` does not match the data path recorded for this \
                     lake (`{recorded}`); a lake's data path is fixed when it is created"
                )));
            }
            Some(recorded)
        }
        (Some(given), None) => {
            adopting = !read_only;
            Some(given)
        }
        (None, recorded) => recorded,
    };

    let Some(root) = data_root else {
        return Ok(None);
    };
    refuse_overlapping_data_path(store_path, &root)?;
    refuse_wal_store_in_data_path(wal_store, &root)?;

    if adopting {
        runtime
            .block_on(catalog.writer()?.adopt_data_path(&root))
            .map_err(AbiError::from)?;
    }

    if runtime.block_on(lake_is_encrypted(catalog.reads()))? {
        return Ok(Some(DataFiles::default()));
    }
    open_data_files(&root, s3_creds).map(Some)
}

/// Turns an opened catalog into the handle the caller gets, resolving the
/// `DATA_PATH` store its reads need — and closing the catalog rather than
/// leaving it attached when that resolution fails.
fn handle_for_catalog(
    runtime: tokio::runtime::Runtime,
    catalog: AttachedCatalog,
    log_id: crate::logging::HandleId,
    arguments: DataStoreArguments<'_>,
) -> Result<Box<MoraineCatalogHandle>, AbiError> {
    let source = DataSource {
        store_path: arguments.store_path.to_owned(),
        wal_store: arguments.wal_store.cloned(),
        s3: arguments.s3_creds.map(S3Creds::to_owned),
    };
    let resolved = match resolve_data_store(&runtime, &catalog, arguments) {
        Ok(resolved) => resolved,
        Err(error) => {
            // Flush and release the open catalog before failing the attach.
            let _ = runtime.block_on(catalog.reads().close());
            return Err(error);
        }
    };

    let mut handle = MoraineCatalogHandle::new(runtime, catalog, log_id);
    handle.data = Arc::new(DataSlot::new(resolved, source));
    handle.spawn_backfill_at_attach();
    Ok(Box::new(handle))
}

/// Winds down the runtime of an attach that will not produce a handle,
/// with a deadline, and returns the error that ended it.
fn cancel_attach(runtime: tokio::runtime::Runtime, error: AbiError) -> AbiError {
    runtime.shutdown_timeout(CANCELLED_ATTACH_SHUTDOWN);
    error
}

/// The object-cache cap an ABI byte count names; zero means "not given".
/// The runtime an attach owns, sized for a host running `host_threads`.
fn attach_runtime(
    log_id: crate::logging::HandleId,
    host_threads: u64,
) -> Result<tokio::runtime::Runtime, AbiError> {
    new_runtime(log_id, usize::try_from(host_threads).unwrap_or(usize::MAX)).map_err(|error| {
        AbiError::new(
            codes::INTERNAL,
            format!("failed to start tokio runtime: {error}"),
        )
    })
}

/// The cache arguments one attach carries, so setting them is one call.
pub(super) struct CacheArguments<'a> {
    pub(super) dir: Option<&'a str>,
    pub(super) size_bytes: u64,
    pub(super) memory_bytes: u64,
    pub(super) auxiliary_percent: u32,
    pub(super) puts: bool,
    pub(super) compaction_puts: bool,
}

/// Applies `arguments` to `options`.
pub(super) fn set_cache_options(options: &mut CatalogOptions, arguments: &CacheArguments<'_>) {
    options.cache_dir = arguments.dir.map(std::path::PathBuf::from);
    options.cache_size = cache_size_option(arguments.size_bytes);
    options.cache_memory = cache_size_option(arguments.memory_bytes);
    options.cache_auxiliary_percent = percent_option(arguments.auxiliary_percent);
    options.cache_puts = arguments.puts;
    options.cache_compaction_puts = arguments.compaction_puts;
}

/// A percent option, where zero is the caller saying nothing.
pub(super) fn percent_option(percent: u32) -> Option<u32> {
    (percent != 0).then_some(percent)
}

pub(super) fn cache_size_option(cache_size_bytes: u64) -> Option<u64> {
    (cache_size_bytes != 0).then_some(cache_size_bytes)
}

/// The minimum spacing between WAL flushes an ABI millisecond count names.
/// Zero means "not given"; `u64::MAX` is the shim's sentinel for an
/// explicit zero, which flushes every commit that finds no flush in the
/// air.
fn flush_interval_option(flush_interval_ms: u64) -> Option<std::time::Duration> {
    match flush_interval_ms {
        0 => None,
        u64::MAX => Some(std::time::Duration::ZERO),
        ms => Some(std::time::Duration::from_millis(ms)),
    }
}

/// Attaches a moraine catalog: creates the runtime this handle owns for
/// its lifetime, opens (creating and initializing if empty) the catalog,
/// and writes the resulting handle to `*out`.
///
/// `path`'s scheme selects the store: a local filesystem directory
/// (created if absent) by default, `memory://` for an in-memory store, or
/// `s3://<bucket>[/<prefix>]` for S3. For an `s3://` path, `s3` supplies
/// explicit settings; null or entirely unset uses the AWS_* environment.
/// It is ignored for other schemes.
///
/// `encrypted` requests DuckLake data-file encryption. Recorded when a
/// fresh store bootstraps; ignored on an already-initialized store, whose
/// stored flag ([`moraine_catalog_encrypted`]) is authoritative.
///
/// `cache_dir`, `cache_size_bytes`, and `cache_memory_bytes` are settled
/// process-wide by the first attach; a later attach naming different values
/// logs them as ignored. Settled process-wide is not the same as counted
/// process-wide, and the three differ on that: `cache_dir` is where each
/// store's disk tier lives and is recovered from (null keeps the caches in
/// memory); `cache_size_bytes` caps **each store's** device, so peak disk is
/// that figure times the attached stores; `cache_memory_bytes` is the
/// process-shared cache budget across every store's cache and the
/// parsed-footer cache. It is not a process RSS limit: SlateDB write buffers,
/// catalog projections, commit staging, DuckDB, and allocator retention are
/// outside it. `0` means "not given" for either byte count.
///
/// `cache_puts` admits flushed SST metadata and data blocks on write;
/// `cache_compaction_puts` independently admits compaction outputs. Both
/// are explicit at this ABI boundary.
///
/// `wal`, if non-null, writes the catalog's write-ahead log to the store
/// its `path` names — a URI of the same forms `path` takes, with its own
/// credentials — instead of the catalog store. Settled when the catalog is
/// created: the URI is recorded then, and a later attach naming a
/// different store, or none, is refused. A log store nested in `DATA_PATH`
/// is refused outright, since DuckLake's orphan sweep lists that root.
///
/// `checkpoint` pins a read-only attach to an existing SlateDB checkpoint
/// (see [`super::moraine_create_checkpoint`]); the open writes nothing and
/// serves a fixed cut. Null or empty follows the latest manifest; a non-null
/// value with `read_only` false is [`codes::INVALID_ARGUMENT`].
///
/// `reader_poll_interval_ms` is how stale a read-only attach may be: how
/// long its transactions share one store reader before opening a newer
/// one; `0` keeps the catalog's default. Longer is cheaper and staler, for
/// a dashboard that attaches for the day. On a committer over a commit log
/// it buys no freshness — every read refreshes the reader — and only sets
/// how often the reader polls to keep its checkpoint alive. A `checkpoint`
/// attach polls for nothing and ignores it.
///
/// `host_threads` is how many execution threads the calling host runs;
/// the handle's worker pool is that count clamped to `[2, 8]`, with `0`
/// taking the floor. The size is fixed for the handle's life.
///
/// Cancellable via `probe`/`probe_ctx`, exactly as the read entry points
/// are. A cancelled attach returns [`codes::INTERRUPTED`], writes no
/// handle, and leaves nothing attached; it may still have fenced a writer
/// attached before it, which must re-attach as after any failed attach.
///
/// Returns [`codes::OK`] on success. On failure, `*out` is left
/// unwritten and, if `err` is non-null, `*err` carries the code and a
/// message.
///
/// # Safety
///
/// `path` must be a valid NUL-terminated C string. `s3`, if non-null,
/// must satisfy [`MoraineS3Config`]'s borrowing contract. `cache_dir`,
/// `data_path`, and `checkpoint`, if non-null, must be valid NUL-terminated C
/// strings. `wal`, if non-null, must point to a valid [`MoraineWalStore`] whose
/// `path` is null or a NUL-terminated C string and whose `s3` is null or a
/// valid [`MoraineS3Config`].
/// `cache_size_bytes`, `cache_memory_bytes`, `cache_puts`,
/// `cache_compaction_puts`, `flush_on_commit`, `reader_poll_interval_ms`,
/// and `host_threads` are unconstrained. `probe`, if non-null, must be safe to
/// call with `probe_ctx` from any thread. `out` must be a valid, writable `*mut
/// *mut MoraineCatalogHandle`. `err`, if non-null, must be a valid, writable
/// [`MoraineError`]. All for the duration of this call.
#[unsafe(no_mangle)]
#[allow(clippy::too_many_lines)]
pub unsafe extern "C" fn moraine_attach_with_options(
    path: *const c_char,
    s3: *const MoraineS3Config,
    read_only: bool,
    encrypted: bool,
    flush_interval_ms: u64,
    flush_on_commit: bool,
    reader_poll_interval_ms: u64,
    cache_dir: *const c_char,
    cache_size_bytes: u64,
    cache_memory_bytes: u64,
    cache_auxiliary_percent: u32,
    cache_puts: bool,
    cache_compaction_puts: bool,
    data_path: *const c_char,
    wal: *const MoraineWalStore,
    checkpoint: *const c_char,
    host_threads: u64,
    probe: MoraineInterruptProbe,
    probe_ctx: *mut c_void,
    out: *mut *mut MoraineCatalogHandle,
    err: *mut MoraineError,
) -> i32 {
    let attempt = || -> Result<Box<MoraineCatalogHandle>, AbiError> {
        // Before anything that could emit an event.
        crate::logging::install();
        crate::memory::install();
        // SAFETY: `path` validity is this function's own safety contract.
        let path_str = unsafe { borrow_str(path, "path") }?;
        // SAFETY: `cache_dir` validity is this function's own safety contract.
        let cache_dir = unsafe { opt_borrow_str(cache_dir, "cache_dir") }?;
        // SAFETY: `checkpoint` validity is this function's own safety
        // contract.
        let checkpoint = unsafe { opt_borrow_str(checkpoint, "checkpoint") }?;
        if checkpoint.is_some() && !read_only {
            return Err(AbiError::invalid_argument(
                "moraine_attach: a checkpoint pins a fixed past cut, so it applies to a \
                 read-only attach only — add READ_ONLY, or drop the checkpoint",
            ));
        }

        let (store_kind, prefix) = StoreKind::from_path(path_str)?;

        // SAFETY: `s3` validity is this function's own safety contract.
        let s3_creds = unsafe { borrow_s3_creds(s3) };

        let (object_store, cache_identity) = store_kind.open(path_str, s3_creds.as_ref())?;
        // Allocated before the runtime so its worker threads are tagged
        // from their first instant.
        let log_id = crate::logging::allocate_handle_id();
        let _log_guard = crate::logging::enter_handle(log_id);
        let runtime = attach_runtime(log_id, host_threads)?;

        // SAFETY: `data_path` validity is this function's own safety contract.
        let data_path_arg = unsafe { opt_borrow_str(data_path, "data_path") }?.map(str::to_owned);
        // SAFETY: `wal` validity is this function's own safety contract.
        let wal_store = unsafe { borrow_wal_store(wal) }?;

        // Checked before the open, which records `data_path` and the log
        // store when it bootstraps a fresh store. `resolve_data_store`
        // checks the recorded data path against both again.
        if let Some(given) = data_path_arg.as_deref() {
            refuse_overlapping_data_path(path_str, given)?;
            refuse_wal_store_in_data_path(wal_store.as_ref(), given)?;
        }

        let mut options = CatalogOptions::default();
        options.path = prefix;
        options.cache_identity = Some(cache_identity);
        options.encrypted = encrypted;
        options.flush_interval =
            flush_interval_option(flush_interval_ms).unwrap_or(options.flush_interval);
        options.flush_on_commit = flush_on_commit;
        if reader_poll_interval_ms > 0 {
            options.reader_poll_interval =
                std::time::Duration::from_millis(reader_poll_interval_ms);
        }
        set_cache_options(
            &mut options,
            &CacheArguments {
                dir: cache_dir,
                size_bytes: cache_size_bytes,
                memory_bytes: cache_memory_bytes,
                auxiliary_percent: cache_auxiliary_percent,
                puts: cache_puts,
                compaction_puts: cache_compaction_puts,
            },
        );
        options.checkpoint = checkpoint.map(str::to_owned);
        options.data_path.clone_from(&data_path_arg);
        options.wal_store.clone_from(&wal_store);
        // SAFETY: `probe`/`probe_ctx` validity is this function's own
        // safety contract.
        let opened = unsafe {
            if read_only {
                block_on_cancellable_in(
                    &runtime,
                    probe,
                    probe_ctx,
                    moraine::Catalog::open_read_only(object_store, options),
                )
                .map(AttachedCatalog::Reader)
                // A read-only attach never bootstraps, so a fresh store fails
                // here; the hint names the fix.
                .map_err(AbiError::with_read_only_attach_hint)
            } else {
                block_on_cancellable_in(
                    &runtime,
                    probe,
                    probe_ctx,
                    moraine::Catalog::open(object_store, options),
                )
                .map(AttachedCatalog::Writer)
            }
        };
        let catalog = match opened {
            Ok(catalog) => catalog,
            Err(error) => return Err(cancel_attach(runtime, error)),
        };

        // The DATA_PATH store reuses the catalog store's S3 secret.
        handle_for_catalog(
            runtime,
            catalog,
            log_id,
            DataStoreArguments {
                store_path: path_str,
                data_path_arg,
                wal_store: wal_store.as_ref(),
                read_only,
                s3_creds: s3_creds.as_ref(),
            },
        )
    };

    // SAFETY: `err` and `out` validity is this function's own safety contract.
    unsafe { guard_into(err, out, || attempt().map(Box::into_raw)) }
}

/// Opens a catalog with the default reader publication interval.
///
/// # Safety
///
/// All pointer and callback requirements are identical to
/// [`moraine_attach_with_options`].
#[unsafe(no_mangle)]
pub unsafe extern "C" fn moraine_attach_with_wal_store(
    path: *const c_char,
    s3: *const MoraineS3Config,
    read_only: bool,
    encrypted: bool,
    flush_interval_ms: u64,
    flush_on_commit: bool,
    cache_dir: *const c_char,
    cache_size_bytes: u64,
    cache_memory_bytes: u64,
    cache_auxiliary_percent: u32,
    cache_puts: bool,
    cache_compaction_puts: bool,
    data_path: *const c_char,
    wal: *const MoraineWalStore,
    checkpoint: *const c_char,
    host_threads: u64,
    probe: MoraineInterruptProbe,
    probe_ctx: *mut c_void,
    out: *mut *mut MoraineCatalogHandle,
    err: *mut MoraineError,
) -> i32 {
    // SAFETY: forwards every pointer and callback unchanged under the same
    // contract.
    unsafe {
        moraine_attach_with_options(
            path,
            s3,
            read_only,
            encrypted,
            flush_interval_ms,
            flush_on_commit,
            0,
            cache_dir,
            cache_size_bytes,
            cache_memory_bytes,
            cache_auxiliary_percent,
            cache_puts,
            cache_compaction_puts,
            data_path,
            wal,
            checkpoint,
            host_threads,
            probe,
            probe_ctx,
            out,
            err,
        )
    }
}

/// Writes the lake's recorded data root (the stored global `data_path`
/// option) to `*out` as an owned C string, or null when none was recorded.
/// Free a non-null result exactly once with [`moraine_string_free`].
///
/// Cancellable via `probe`/`probe_ctx`, exactly as
/// [`super::moraine_snapshot_scoped`].
///
/// # Safety
///
/// `handle` must be a live handle from [`moraine_attach_with_wal_store`]. `out`
/// must be a valid, writable `*mut *mut c_char`. `probe`/`probe_ctx` follow the
/// ABI cancellation contract. `err`, if non-null, must be writable. All for the
/// duration of this call.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn moraine_data_path(
    handle: *mut MoraineCatalogHandle,
    probe: MoraineInterruptProbe,
    probe_ctx: *mut c_void,
    out: *mut *mut c_char,
    err: *mut MoraineError,
) -> i32 {
    let attempt = || -> Result<(), AbiError> {
        // SAFETY: caller contract for `handle`.
        let handle_ref = unsafe { &*handle };
        // SAFETY: caller contract for `probe`/`probe_ctx`.
        let path = unsafe {
            handle_ref.block_on_cancellable(
                probe,
                probe_ctx,
                moraine::ffi_support::catalog_read::global_option(
                    handle_ref.catalog.reads(),
                    "data_path",
                ),
            )
        }?;
        let path_ptr = match path {
            Some(path) => to_c_string(path)?.into_raw(),
            None => ptr::null_mut(),
        };
        // SAFETY: `out` is non-null and writable per the caller contract.
        unsafe { *out = path_ptr };
        Ok(())
    };

    // SAFETY: `err` validity is this function's own safety contract.
    match unsafe { guard(err, attempt) } {
        Ok(()) => codes::OK,
        Err(code) => code,
    }
}

/// Writes the DuckLake catalog version this store serves to `*out`, as a
/// NUL-terminated string to free exactly once with [`moraine_string_free`].
///
/// # Safety
/// `handle` is live and exclusively accessed; `out` is writable; `err` is
/// writable when non-null.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn moraine_catalog_version(
    handle: *mut MoraineCatalogHandle,
    probe: MoraineInterruptProbe,
    probe_ctx: *mut c_void,
    out: *mut *mut c_char,
    err: *mut MoraineError,
) -> i32 {
    let attempt = || -> Result<(), AbiError> {
        // SAFETY: caller contract for `handle`.
        let handle_ref = unsafe { &*handle };
        // SAFETY: caller contract for `probe`/`probe_ctx`.
        let recorded = unsafe {
            handle_ref.block_on_cancellable(
                probe,
                probe_ctx,
                moraine::ffi_support::catalog_read::global_option(
                    handle_ref.catalog.reads(),
                    "version",
                ),
            )
        }?;
        let version = recorded.unwrap_or_else(|| moraine::CATALOG_VERSION.to_string());
        let version_ptr = to_c_string(version)?.into_raw();
        // SAFETY: `out` is non-null and writable per the caller contract.
        unsafe { *out = version_ptr };
        Ok(())
    };

    // SAFETY: `err` validity is this function's own safety contract.
    match unsafe { guard(err, attempt) } {
        Ok(()) => codes::OK,
        Err(code) => code,
    }
}

/// Raises the catalog version this store records to the newest shape this
/// build serves, writing the move to `*out_from`/`*out_to` as
/// NUL-terminated strings to free exactly once each with
/// [`moraine_string_free`].
///
/// `dry_run` reports the move it would make and records nothing. Equal
/// values mean there was nothing to raise.
///
/// # Safety
/// `handle` is live and exclusively accessed; `out_from`/`out_to` are
/// writable; `err` is writable when non-null.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn moraine_raise_catalog_version(
    handle: *mut MoraineCatalogHandle,
    dry_run: bool,
    probe: MoraineInterruptProbe,
    probe_ctx: *mut c_void,
    out_from: *mut *mut c_char,
    out_to: *mut *mut c_char,
    err: *mut MoraineError,
) -> i32 {
    let attempt = || -> Result<(), AbiError> {
        if out_from.is_null() || out_to.is_null() {
            return Err(AbiError::invalid_argument("`out_from`/`out_to` is null"));
        }
        // SAFETY: caller contract for `handle`.
        let handle_ref = unsafe { &*handle };
        // SAFETY: caller contract for `probe`/`probe_ctx`.
        let raised = unsafe {
            handle_ref.block_on_cancellable(
                probe,
                probe_ctx,
                handle_ref.catalog.writer()?.raise_catalog_version(dry_run),
            )
        }?;
        let from = to_c_string(raised.from)?.into_raw();
        let to = to_c_string(raised.to)?.into_raw();
        // SAFETY: both checked non-null above; caller contract.
        unsafe {
            *out_from = from;
            *out_to = to;
        }
        Ok(())
    };

    // SAFETY: `err` validity is this function's own safety contract.
    match unsafe { guard(err, attempt) } {
        Ok(()) => codes::OK,
        Err(code) => code,
    }
}

/// What one [`moraine_migrate_with_wal_store`] call did.
#[repr(C)]
pub struct MoraineMigrationReport {
    /// The structural format the store carried when the call began.
    pub from_format: u64,
    /// The format it carries now. Equal to `from_format` when there was
    /// nothing to run.
    pub to_format: u64,
    /// Whether the call resumed a migration a previous run left partly
    /// applied, rather than starting from a settled store.
    pub resumed: bool,
    /// Comma-separated names of the units that ran, in order, or null when
    /// none did. Free with [`moraine_string_free`].
    pub units_run: *mut c_char,
}

/// Applies every structural format migration this binary carries that the
/// store at `path` still needs. Opens the store itself; a store carrying a
/// migration marker is one an attach refuses.
///
/// `checkpoint` takes a whole-store checkpoint before the first rewrite and
/// releases it once the run is durable, leaving a manual recovery point if
/// the migration fails partway.
///
/// `wal`, if non-null, names the store the catalog's write-ahead log lives
/// on, exactly as [`moraine_attach_with_wal_store`] does; a catalog whose
/// log sits elsewhere cannot be opened without it.
///
/// Returns [`codes::OK`] on success, having written `*out`. On failure
/// `*out` is left unwritten and, if `err` is non-null, `*err` carries the
/// code and a message.
///
/// # Safety
///
/// `path` must be a valid NUL-terminated C string. `s3`, if non-null, must
/// satisfy [`MoraineS3Config`]'s borrowing contract. `wal`, if non-null, must
/// point to a valid [`MoraineWalStore`] under the same contract as
/// [`moraine_attach_with_wal_store`]'s. `cache_dir`, if non-null, must be a
/// valid NUL-terminated C string. `cache_size_bytes` and
/// `cache_puts` are unconstrained. `out`
/// must be a valid, writable [`MoraineMigrationReport`]. `err`, if non-null,
/// must be a valid, writable [`MoraineError`]. All for the duration of this
/// call.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn moraine_migrate_with_wal_store(
    path: *const c_char,
    s3: *const MoraineS3Config,
    wal: *const MoraineWalStore,
    flush_interval_ms: u64,
    cache_dir: *const c_char,
    cache_size_bytes: u64,
    cache_puts: bool,
    checkpoint: bool,
    out: *mut MoraineMigrationReport,
    err: *mut MoraineError,
) -> i32 {
    let attempt = || -> Result<(), AbiError> {
        // Before anything that could emit an event.
        crate::logging::install();
        crate::memory::install();
        // SAFETY: `path` validity is this function's own safety contract.
        let path_str = unsafe { borrow_str(path, "path") }?;
        // SAFETY: `cache_dir` validity is this function's own safety contract.
        let cache_dir = unsafe { opt_borrow_str(cache_dir, "cache_dir") }?;
        let (store_kind, prefix) = StoreKind::from_path(path_str)?;

        // SAFETY: `s3` validity is this function's own safety contract.
        let s3_creds = unsafe { borrow_s3_creds(s3) };

        let (object_store, cache_identity) = store_kind.open(path_str, s3_creds.as_ref())?;
        // SAFETY: `wal` validity is this function's own safety contract.
        let wal_store = unsafe { borrow_wal_store(wal) }?;
        let log_id = crate::logging::allocate_handle_id();
        let _log_guard = crate::logging::enter_handle(log_id);
        let runtime = new_runtime(log_id, 0).map_err(|e| {
            AbiError::new(
                codes::INTERNAL,
                format!("failed to start tokio runtime: {e}"),
            )
        })?;

        let mut options = moraine::CatalogOptions::default();
        options.path = prefix;
        options.cache_identity = Some(cache_identity);
        if let Some(interval) = flush_interval_option(flush_interval_ms) {
            options.flush_interval = interval;
        }
        options.cache_dir = cache_dir.map(std::path::PathBuf::from);
        options.cache_size = cache_size_option(cache_size_bytes);
        options.cache_puts = cache_puts;
        options.cache_compaction_puts = cache_puts;
        options.wal_store = wal_store;

        let mut request = moraine::MigrationRequest::default();
        request.checkpoint = checkpoint;

        let report = runtime
            .block_on(moraine::Catalog::migrate(object_store, options, request))
            .map_err(AbiError::from)?;

        let units_run = if report.units_run.is_empty() {
            ptr::null_mut()
        } else {
            to_c_string(report.units_run.join(","))?.into_raw()
        };
        // SAFETY: `out` is non-null and writable per the caller contract.
        unsafe {
            *out = MoraineMigrationReport {
                from_format: report.from_format,
                to_format: report.to_format,
                resumed: report.resumed,
                units_run,
            };
        }
        Ok(())
    };

    // SAFETY: `err` validity is this function's own safety contract.
    match unsafe { guard(err, attempt) } {
        Ok(()) => codes::OK,
        Err(code) => code,
    }
}

/// Raises the store `handle` names to the newest purely additive format
/// this binary writes, opening the record shapes gated behind it, and
/// reports the formats either side of the move.
///
/// A one-way door, and the only thing that opens it: the shapes it
/// admits are ones an older binary misreads rather than refuses, so the
/// store can no longer be opened by a binary that predates the format.
/// A reader already attached on an older binary is not refused by this —
/// raise the format only once every reader understands it. `dry_run`
/// reports the move it would make and stamps nothing, which is the only
/// way to read a store's format without changing it.
///
/// # Safety
///
/// `handle` must be a pointer previously returned by
/// [`moraine_attach_with_wal_store`] and not yet detached.
/// `out_from`/`out_to` must be valid, writable pointers, and `err`, if
/// non-null, a valid, writable [`MoraineError`], for the duration of the
/// call.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn moraine_raise_format(
    handle: *mut MoraineCatalogHandle,
    dry_run: bool,
    out_from: *mut u64,
    out_to: *mut u64,
    err: *mut MoraineError,
) -> i32 {
    let attempt = || -> Result<(), AbiError> {
        if out_from.is_null() || out_to.is_null() {
            return Err(AbiError::invalid_argument("output pointer is null"));
        }
        // SAFETY: caller contract for `handle`.
        let handle_ref = unsafe { &*handle };
        let catalog = handle_ref.catalog.writer().map_err(AbiError::from)?;
        let raised = handle_ref
            .block_on(catalog.raise_format(dry_run))
            .map_err(AbiError::from)?;
        // SAFETY: checked non-null above; caller contract for validity.
        unsafe {
            *out_from = raised.from_format;
            *out_to = raised.to_format;
        }
        Ok(())
    };

    // SAFETY: `err` validity is this function's own safety contract.
    match unsafe { guard(err, attempt) } {
        Ok(()) => codes::OK,
        Err(code) => code,
    }
}

/// Frees an owned string a `moraine_*` call returned (such as
/// [`moraine_data_path`]'s `out`). A null pointer is ignored.
///
/// # Safety
///
/// `ptr` must be an owned string a `moraine_*` call returned and not yet
/// freed, or null.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn moraine_string_free(ptr: *mut c_char) {
    // SAFETY: caller contract — an owned `moraine_*` string or null.
    unsafe { free_c_string(ptr) };
}

/// Whether the catalog encrypts its data files: the stored global
/// `encrypted` option, fixed when the store was created. A store created
/// before the flag existed reads as not encrypted.
///
/// Cancellable via `probe`/`probe_ctx`, exactly as
/// [`super::moraine_snapshot_scoped`].
///
/// # Safety
///
/// `handle` must be a live handle from [`moraine_attach_with_wal_store`].
/// `out_encrypted` must be a valid, writable `*mut bool`. `probe`, if
/// non-null, must be safe to call with `probe_ctx` from any thread.
/// `err`, if non-null, must be a valid, writable [`MoraineError`]. All
/// for the duration of this call.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn moraine_catalog_encrypted(
    handle: *mut MoraineCatalogHandle,
    out_encrypted: *mut bool,
    probe: MoraineInterruptProbe,
    probe_ctx: *mut c_void,
    err: *mut MoraineError,
) -> i32 {
    let attempt = || -> Result<bool, AbiError> {
        if out_encrypted.is_null() {
            return Err(AbiError::invalid_argument("`out_encrypted` is null"));
        }
        // SAFETY: caller contract for `handle`.
        let handle_ref = unsafe { &*handle };
        // SAFETY: `probe`/`probe_ctx` validity is this function's own
        // safety contract.
        let encrypted = unsafe {
            handle_ref.block_on_cancellable(
                probe,
                probe_ctx,
                moraine::ffi_support::catalog_read::global_option(
                    handle_ref.catalog.reads(),
                    "encrypted",
                ),
            )
        }?;

        Ok(encrypted.as_deref() == Some("true"))
    };

    // SAFETY: `err` validity is this function's own safety contract.
    match unsafe { guard(err, attempt) } {
        Ok(encrypted) => {
            // SAFETY: checked non-null above; caller contract.
            unsafe { *out_encrypted = encrypted };
            codes::OK
        }
        Err(code) => code,
    }
}

/// Closes the catalog (flushing background work) and drops the runtime,
/// consuming `handle`. A close failure is logged, not returned; a null
/// `handle` is a no-op. Takes no probe: an interrupted teardown would leak
/// the handle or leave the store half-closed.
///
/// # Safety
///
/// `handle`, if non-null, must be a pointer previously returned by
/// [`moraine_attach_with_wal_store`] and not yet passed to `moraine_detach`.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn moraine_detach(handle: *mut MoraineCatalogHandle) {
    if handle.is_null() {
        return;
    }
    let attempt = || {
        // SAFETY: caller contract above; dropped exactly once.
        let boxed = unsafe { Box::from_raw(handle) };
        boxed.finish_warming();
        if let Err(err) = boxed.block_on(boxed.catalog.reads().close()) {
            warn!(error = %err, "catalog close failed during detach");
        }
        // Dropping the handle drops the runtime, which takes every task on
        // it -- including the one reporting that the runtime advances. A
        // detach that says nothing makes a runtime that stopped ticking
        // indistinguishable from one that was closed, which is the question
        // those records exist to answer.
        info!("detaching catalog; its runtime and tasks stop here");
    };
    let _ = catch_unwind(AssertUnwindSafe(attempt));
}

/// The process's memory budgets in bytes; zero leaves a budget to its
/// environment variable or default. Mirrors `moraine::MemoryBudgets`.
#[repr(C)]
#[derive(Clone, Copy, Debug, Default)]
pub struct MoraineMemoryBudgets {
    /// Live working allocations, process-wide.
    pub working: u64,
    /// Rows staged by one transaction.
    pub staging: u64,
    /// One commit's batch.
    pub commit: u64,
    /// SlateDB's unflushed writes per writer.
    pub store: u64,
    /// One file's row-summary build.
    pub summary: u64,
    /// The host's memory, which enables the pre-attach host check.
    pub host: u64,
    /// Memory left unclaimed on the host.
    pub host_headroom: u64,
}

impl From<&MoraineMemoryBudgets> for moraine::MemoryBudgets {
    fn from(budgets: &MoraineMemoryBudgets) -> Self {
        let given = |bytes: u64| (bytes > 0).then_some(bytes);
        Self {
            working: given(budgets.working),
            staging: given(budgets.staging),
            commit: given(budgets.commit),
            store: given(budgets.store),
            summary: given(budgets.summary),
            host: given(budgets.host),
            host_headroom: given(budgets.host_headroom),
        }
    }
}

/// Sets the process's memory budgets. The first call wins, so a host calls
/// it before its first attach; later calls change nothing.
///
/// # Safety
/// `budgets` must be null or point to a valid [`MoraineMemoryBudgets`] for
/// the duration of this call. `err` must be null or a writable error slot.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn moraine_configure_memory(
    budgets: *const MoraineMemoryBudgets,
    err: *mut MoraineError,
) -> i32 {
    let attempt = || -> Result<(), AbiError> {
        // SAFETY: caller contract for `budgets`.
        let Some(budgets) = (unsafe { budgets.as_ref() }) else {
            return Err(AbiError::invalid_argument("`budgets` is null"));
        };
        moraine::configure_memory(budgets.into());
        Ok(())
    };
    // SAFETY: error-slot validity is the caller's contract.
    match unsafe { guard(err, attempt) } {
        Ok(()) => codes::OK,
        Err(code) => code,
    }
}

/// Validates configured host headroom before opening a store. The host must
/// account for other database instances and stores in its headroom allowance.
///
/// # Safety
/// `err` must be null or a writable error slot.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn moraine_validate_host_memory(
    duckdb_bytes: u64,
    cache_bytes: u64,
    writer: bool,
    err: *mut MoraineError,
) -> i32 {
    let attempt = || -> Result<(), AbiError> {
        let cache = if cache_bytes == 0 {
            640 * 1024 * 1024
        } else {
            cache_bytes
        };
        let store = if writer {
            moraine::store_memory_budget().map_err(AbiError::from)?
        } else {
            0
        };
        moraine::validate_host_memory(duckdb_bytes, cache.saturating_add(store))
            .map_err(AbiError::from)
    };
    // SAFETY: error-slot validity is the caller's contract.
    match unsafe { guard(err, attempt) } {
        Ok(()) => codes::OK,
        Err(code) => code,
    }
}
