#pragma once

#include "storage/ducklake_metadata_manager.hpp"
#include "storage/ducklake_transaction_changes.hpp"

#include "duckdb/main/client_context_state.hpp"

#include <optional>
#include <set>

struct MoraineFileChangeRow;
struct MoraineCommitReceipt;

namespace duckdb {
struct AlterTableInfo;
struct SetCommentInfo;
struct SetColumnCommentInfo;
struct LocalTableDataChanges;
struct DuckLakeTableStats;
} // namespace duckdb

namespace moraine_duckdb {

struct MetadataTableSpec;

//! Names the context whose statement is driving the metadata connection
//! this is registered on. DuckLake creates that connection and never hands
//! it out, so its own interrupt flag is one nobody can set; work blocking
//! beneath it reads the driver's flag through this instead.
class ParentContextState : public duckdb::ClientContextState {
public:
	static constexpr const char *KEY = "moraine_parent_context";

	explicit ParentContextState(duckdb::weak_ptr<duckdb::ClientContext> parent_p) : parent(std::move(parent_p)) {
	}

	//! The context whose statement reached this catalog.
	duckdb::weak_ptr<duckdb::ClientContext> parent;
};

//! One catalog change captured for the typed commit route.
struct CapturedChange {
	enum class Kind {
		CreateSchema,
		DropSchema,
		CreateTable,
		DropTable,
		RenameTable,
		AddColumn,
		RenameColumn,
		AlterColumn,
		DropColumn,
		SetPartitioning,
		ClearPartitioning,
		SetSorting,
		ClearSorting,
		CreateView,
		DropView,
		CreateMacro,
		DropMacro,
		SetTag,
		RemoveTag,
		SetColumnTag,
		RemoveColumnTag,
		RenameView,
		ChangedFields,
		SetViewColumnTag,
		RemoveViewColumnTag
	};
	Kind kind;
	//! The schema or table the change targets: transaction-local for a created one.
	uint64_t id = 0;
	//! The created entry's oid, for reconciling DuckLake's local entry after commit.
	uint64_t oid = 0;
	//! The owning schema of a created table, or a created schema's parent.
	uint64_t schema_id = 0;
	bool has_parent = false;
	duckdb::string name;
	duckdb::string uuid;
	duckdb::DuckLakePath path;
	//! Created-table columns, or the one added column once its entry arrives.
	duckdb::vector<duckdb::DuckLakeColumnInfo> columns;
	//! The renamed, altered, dropped, or tagged column's field id, or its
	//! position when the table is one this transaction created.
	uint64_t column_id = 0;
	bool column_by_position = false;
	//! An added, altered, or renamed column, partitioning, or sorting
	//! awaiting the table version that carries it.
	bool awaiting_column = false;
	//! The placeholder the request gave an added column.
	uint64_t column_placeholder = 0;
	//! A created view's query.
	duckdb::string sql;
	//! A created view's column aliases, as DuckLake quotes them.
	bool has_aliases = false;
	duckdb::string aliases;
	//! A created macro's definition, and whether it is a scalar or table macro.
	duckdb::DuckLakeMacroInfo macro_info;
	duckdb::CatalogType entry_type = duckdb::CatalogType::INVALID;
	//! A tag's target kind (0 schema, 1 table, 2 view), key, and value.
	uint64_t tag_kind = 0;
	duckdb::string key;
	duckdb::string value;
	//! A tagged view column, which a view names rather than numbers.
	duckdb::string column_name;
	//! A new partitioning: field ids with their transforms.
	duckdb::vector<std::pair<uint64_t, duckdb::string>> partition_fields;
	//! A new sorting.
	duckdb::vector<duckdb::DuckLakeSortFieldInfo> sort_fields;
	//! A type, nested-field, or field-rename change: the fields it ends and
	//! the fields it writes, re-added ones under their old ids.
	duckdb::vector<uint64_t> dropped_fields;
	duckdb::vector<duckdb::DuckLakeNewColumn> new_fields;
	//! Whether the change is a field rename, whose re-added field changes
	//! only its name.
	bool renames_field = false;
};

//! A catalog option this transaction set or reset, published with its commit.
struct PendingOption {
	duckdb::DuckLakeConfigOption option;
	bool reset = false;
};

//! A committed data file a transaction dropped whole.
struct DroppedFile {
	uint64_t table_id;
	uint64_t data_file_id;
	uint64_t row_count;
};

//! Each root column's field id to its position among the table's columns.
duckdb::unordered_map<uint64_t, uint64_t> RootPositions(const duckdb::DuckLakeTableEntry &table);

//! The metadata manager DuckLake creates for a lake whose metadata path
//! carries the `moraine:` prefix.
class MoraineMetadataManager : public duckdb::DuckLakeMetadataManager {
public:
	explicit MoraineMetadataManager(duckdb::DuckLakeTransaction &transaction);

	using duckdb::DuckLakeMetadataManager::Query;

	//! Records the driving context for compatibility metadata SQL, including
	//! the commit batch. Direct reads record it before opening their cursors.
	duckdb::unique_ptr<duckdb::QueryResult> Query(duckdb::string &query) override;
	duckdb::unique_ptr<duckdb::QueryResult> AttachMetadata(const duckdb::string &attach_query) override;

	//! Records the attach's `DATA_PATH` as the lake's `data_path` tag when
	//! the lake serves none. DuckLake writes that tag only while bootstrapping
	//! a catalog it creates, which a lake moraine's genesis created skips.
	//! A read-only attach records nothing.
	duckdb::DuckLakeMetadata LoadDuckLake() override;

	duckdb::DuckLakeCatalogInfo GetCatalogForSnapshot(duckdb::DuckLakeSnapshot snapshot) override;
	duckdb::idx_t GetBeginSnapshotForTable(duckdb::TableIndex table_id) override;
	duckdb::idx_t GetBeginSnapshotForSchemaVersion(duckdb::TableIndex table_id, duckdb::idx_t schema_version) override;
	duckdb::DuckLakeTableSchemaVersions GetTableSchemaVersions(duckdb::TableIndex table_id,
	                                                           duckdb::DuckLakeSnapshot snapshot) override;
	duckdb::vector<duckdb::DuckLakeInlinedTableInfo> GetInlinedDataTables(const duckdb::DuckLakeTableEntry &table,
	                                                                      duckdb::DuckLakeSnapshot snapshot) override;

	duckdb::unique_ptr<duckdb::DuckLakeSnapshot> GetSnapshot(duckdb::BoundAtClause &at_clause,
	                                                         duckdb::SnapshotBound bound,
	                                                         duckdb::idx_t newest_snapshot_id) override;

	//! Reads the pinned head and catalog version without planning metadata SQL.
	duckdb::unique_ptr<duckdb::DuckLakeSnapshot> GetSnapshot() override;

	//! The head snapshot by the id the metadata transaction pinned when it
	//! began, which is what DuckLake's `MAX(snapshot_id)` over every retained
	//! snapshot resolves to at that read point.
	duckdb::string GetLatestSnapshotQuery() const override;

	//! DuckLake's server-side commit route, which the constructor opts into:
	//! the commit goes as one typed request.
	void FlushChangesServerSide(duckdb::DuckLakeTransaction &flush_transaction,
	                            duckdb::DuckLakeSnapshot transaction_snapshot,
	                            const duckdb::TransactionChangeInformation &transaction_changes,
	                            const duckdb::DuckLakeRetryConfig &retry_config) override;

	//! Always false: the request needs the transaction's snapshot as its
	//! conflict baseline.
	bool CanSkipSnapshotFetch(const duckdb::TransactionChangeInformation &changes) const override;
	//! Notes an option change for the request.
	duckdb::idx_t SetConfigOption(const duckdb::DuckLakeConfigOption &option) override;
	bool ResetConfigOption(const duckdb::DuckLakeConfigOption &option) override;

	//! Capture catalog changes in statement order; a shape the request
	//! cannot express throws.
	void OnCreateSchema(duckdb::DuckLakeSchemaEntry &schema) override;
	void OnCreateTable(duckdb::DuckLakeSchemaEntry &schema, const duckdb::CreateTableInfo &info,
	                   const duckdb::DuckLakeTableEntry &table) override;
	void OnCreateView(duckdb::DuckLakeViewEntry &view) override;
	void OnCreateMacro(duckdb::MacroCatalogEntry &macro) override;
	void OnAlterEntry(duckdb::CatalogEntry &entry, const duckdb::AlterInfo &info) override;
	void OnDropEntry(duckdb::CatalogEntry &entry) override;
	void OnEntryChanged(duckdb::CatalogEntry &entry) override;
	void OnDropFile(duckdb::TableIndex table_id, duckdb::DataFileIndex data_file_id, const duckdb::string &path,
	                duckdb::idx_t row_count, duckdb::idx_t file_size_bytes) override;

	using duckdb::DuckLakeMetadataManager::GetColumnMappings;
	duckdb::vector<duckdb::DuckLakeColumnMappingInfo> GetColumnMappings(duckdb::optional_idx start_from) override;

	duckdb::unique_ptr<duckdb::QueryResult> ReadInlinedData(duckdb::DuckLakeSnapshot snapshot,
	                                                        const duckdb::Identifier &table_name,
	                                                        const duckdb::vector<duckdb::string> &columns) override;
	duckdb::unique_ptr<duckdb::QueryResult>
	ReadInlinedDataInsertions(duckdb::DuckLakeSnapshot start, duckdb::DuckLakeSnapshot snapshot,
	                          const duckdb::Identifier &table_name,
	                          const duckdb::vector<duckdb::string> &columns) override;
	duckdb::unique_ptr<duckdb::QueryResult>
	ReadInlinedDataDeletions(duckdb::DuckLakeSnapshot start, duckdb::DuckLakeSnapshot snapshot,
	                         const duckdb::Identifier &table_name,
	                         const duckdb::vector<duckdb::string> &columns) override;

	duckdb::vector<duckdb::DuckLakeFileListEntry>
	GetFilesForTable(duckdb::DuckLakeTableEntry &table, duckdb::DuckLakeSnapshot snapshot,
	                 const duckdb::FilterPushdownInfo *filter_info, bool include_local_changes,
	                 duckdb::optional_ptr<const duckdb::vector<duckdb::DuckLakeProjectedColumn>> projection) override;
	duckdb::vector<duckdb::DuckLakeFileListExtendedEntry> GetExtendedFilesForTable(
	    duckdb::DuckLakeTableEntry &table, duckdb::DuckLakeSnapshot snapshot,
	    const duckdb::FilterPushdownInfo *filter_info,
	    duckdb::optional_ptr<const duckdb::vector<duckdb::DuckLakeProjectedColumn>> projection) override;

	duckdb::vector<duckdb::DuckLakeFileListEntry>
	GetTableInsertions(duckdb::DuckLakeTableEntry &table, duckdb::DuckLakeSnapshot start, duckdb::DuckLakeSnapshot end,
	                   duckdb::optional_ptr<const duckdb::vector<duckdb::DuckLakeProjectedColumn>> projection) override;
	duckdb::vector<duckdb::DuckLakeDeleteScanEntry>
	GetTableDeletions(duckdb::DuckLakeTableEntry &table, duckdb::DuckLakeSnapshot start, duckdb::DuckLakeSnapshot end,
	                  bool include_local_changes,
	                  duckdb::optional_ptr<const duckdb::vector<duckdb::DuckLakeProjectedColumn>> projection) override;

	bool ScopesTableStats() const override {
		return true;
	}
	//! Reads the named tables' statistics alone, through the catalog's row
	//! contract; a table without a recorded size uses DuckLake's recovery query.
	duckdb::vector<duckdb::DuckLakeGlobalStatsInfo>
	GetGlobalTableStats(duckdb::DuckLakeSnapshot snapshot,
	                    const duckdb::vector<duckdb::TableIndex> &table_ids = {}) override;
	duckdb::map<duckdb::TableIndex, duckdb::idx_t> GetTableRecordCounts(duckdb::DuckLakeSnapshot snapshot) override;
	duckdb::idx_t GetNetDataFileRowCount(duckdb::TableIndex table_id, duckdb::DuckLakeSnapshot snapshot) override;
	duckdb::optional_idx GetNetDataFileRowCountForStats(duckdb::TableIndex table_id,
	                                                    duckdb::DuckLakeSnapshot snapshot) override;
	duckdb::idx_t GetNetInlinedRowCount(const duckdb::Identifier &inlined_table_name,
	                                    duckdb::DuckLakeSnapshot snapshot) override;
	duckdb::vector<duckdb::DuckLakeTableSizeInfo> GetTableSizes(duckdb::DuckLakeSnapshot snapshot) override;
	duckdb::idx_t GetNextColumnId(duckdb::TableIndex table_id) override;

	duckdb::vector<duckdb::DuckLakeFileForCleanup>
	PrepareOrphanDeletion(const duckdb::vector<duckdb::DuckLakeFileForCleanup> &files) override;

	//! Plans the expiry cascade from the snapshots DuckLake selected and
	//! stages its rows on the metadata transaction.
	void DeleteSnapshots(const duckdb::vector<duckdb::DuckLakeSnapshotInfo> &snapshots) override;
	//! The schedule rows go as staged deletes.
	void RemoveFilesScheduledForCleanup(const duckdb::vector<duckdb::DuckLakeFileForCleanup> &files) override;

	duckdb::string DataFilePath(const duckdb::DuckLakeTableEntry &table, const duckdb::DuckLakePath &path);

private:
	void VisitFileChanges(duckdb::DuckLakeTableEntry &table, duckdb::DuckLakeSnapshot start,
	                      duckdb::DuckLakeSnapshot end, int32_t kind, bool include_local_changes,
	                      const std::function<void(const MoraineFileChangeRow &)> &visit);

	duckdb::unique_ptr<duckdb::QueryResult> ReadInlineRows(int32_t scan_kind, uint64_t start, uint64_t snapshot,
	                                                       const duckdb::Identifier &table_name,
	                                                       const duckdb::vector<duckdb::string> &columns);
	const MetadataTableSpec &MetadataSpec(const char *name);
	void VisitMetadata(const char *name, duckdb::optional_idx snapshot, uint64_t scope,
	                   const std::function<void(const std::vector<duckdb::Value> &)> &visit,
	                   bool schema_history = false);
	void VisitCatalogMetadata(const char *name, duckdb::idx_t snapshot, uint64_t scope,
	                          const std::function<void(const std::vector<duckdb::Value> &)> &visit);
	void
	VisitFiles(duckdb::DuckLakeTableEntry &table, duckdb::DuckLakeSnapshot snapshot,
	           const duckdb::FilterPushdownInfo *filters,
	           const std::function<void(const std::vector<duckdb::Value> &, const std::vector<duckdb::Value> &,
	                                    const duckdb::unordered_map<duckdb::idx_t, duckdb::DuckLakeFileColumnStats> &)>
	               &visit);
	duckdb::map<duckdb::idx_t, duckdb::map<duckdb::idx_t, duckdb::idx_t>>
	FileDeletionRows(duckdb::TableIndex table_id, duckdb::idx_t start, duckdb::idx_t end, bool include_local_changes);
	duckdb::DuckLakeFileData FileData(duckdb::DuckLakeTableEntry &table, const std::vector<duckdb::Value> &row,
	                                  bool deletion);

	std::vector<std::vector<duckdb::Value>> TableStatisticsRows(const char *name, duckdb::TableIndex table_id);
	//! Visible data-file rows minus visible delete-file and inline deletions.
	//! Unset when `require_exact` and a partially visible file hides the count.
	duckdb::optional_idx NetDataFileRowCount(duckdb::TableIndex table_id, duckdb::DuckLakeSnapshot snapshot,
	                                         bool require_exact, bool exclude_new_files);

	//! Registers [`ParentContextState`] on the metadata connection, once.
	void RecordDrivingContext();

	//! Options this transaction set or reset, published with its commit.
	duckdb::vector<PendingOption> pending_options;
	duckdb::string ConfigOptionLockSql() const override;

	duckdb::vector<CapturedChange> captured_changes;
	//! Committed data files this transaction dropped whole.
	duckdb::vector<DroppedFile> dropped_files;
	//! Clears the unknown mark on the bounds of columns no live row holds a
	//! value of, when this commit's rows set them; DuckLake's commit does the
	//! same before merging.
	void ResolveNullOnlyBounds(duckdb::DuckLakeTransaction &flush_transaction, duckdb::DuckLakeSnapshot snapshot,
	                           const duckdb::DuckLakeTableEntry &table,
	                           const duckdb::LocalTableDataChanges &table_changes, duckdb::DuckLakeTableStats &stats);
	//! Adds the recomputed bounds of the tables this commit only dropped
	//! files from; `handled` names the tables the appends already covered.
	void AddBoundsOfDroppedTables(duckdb::DuckLakeTransaction &flush_transaction, duckdb::DuckLakeSnapshot snapshot,
	                              const duckdb::unordered_set<uint64_t> &handled, void *request_handle);
	//! The table's exact statistics from the files and inlined rows that
	//! remain after this commit dropped `dropped`, or none when a remaining
	//! deletion or an older inlined shape makes them inexact.
	std::optional<duckdb::DuckLakeTableStats>
	RecomputeBoundsAfterDrop(duckdb::DuckLakeTransaction &flush_transaction, duckdb::DuckLakeSnapshot snapshot,
	                         const duckdb::DuckLakeTableEntry &table, const std::set<duckdb::DataFileIndex> &dropped,
	                         duckdb::idx_t dropped_row_count, const duckdb::DuckLakeTableStats &current);
	//! The latest local version of each table this transaction created or
	//! reshaped, by the id DuckLake uses for it.
	duckdb::unordered_map<uint64_t, duckdb::optional_ptr<const duckdb::DuckLakeTableEntry>> local_tables;
	//! Adds the inlined-data table registrations of created and reshaped
	//! tables at the version this commit mints.
	void AddInlineTableRegistrations(duckdb::DuckLakeTransaction &flush_transaction,
	                                 duckdb::DuckLakeSnapshot transaction_snapshot,
	                                 const duckdb::TransactionChangeInformation &transaction_changes, void *request);
	//! Adds the default's statistics for each column added to a table with rows.
	void AddAddedColumnStats(duckdb::DuckLakeTransaction &flush_transaction, void *request);
	//! Points DuckLake's local entries for created schemas and tables at the
	//! ids the commit allocated.
	void ReconcileCreatedEntries(const MoraineCommitReceipt &receipt);
	//! Adds the transaction's inlined-data flushes: one per flushed inline
	//! table, carrying the files written for it under placeholders from
	//! `placeholder` on.
	void AddFlushes(duckdb::DuckLakeTransaction &flush_transaction, duckdb::DuckLakeSnapshot transaction_snapshot,
	                void *request_handle, uint64_t &placeholder);
	//! Adds the transaction's adjacent-file merges: each compaction as one
	//! merge of its sources into its outputs.
	void AddMerges(duckdb::DuckLakeTransaction &flush_transaction, duckdb::DuckLakeSnapshot transaction_snapshot,
	               void *request);
	//! Adds the transaction's delete rewrites: each compaction as one rewrite
	//! of its sources into its outputs.
	void AddRewrites(duckdb::DuckLakeTransaction &flush_transaction, duckdb::DuckLakeSnapshot transaction_snapshot,
	                 void *request);
	//! Captures one ALTER TABLE as a change.
	void CaptureTableAlteration(const duckdb::DuckLakeTableEntry &table, const duckdb::AlterTableInfo &alter);
	//! Captures a table or view comment as a tag change.
	void CaptureComment(duckdb::CatalogEntry &entry, const duckdb::SetCommentInfo &info);
	//! Captures a column comment as a column tag change.
	void CaptureColumnComment(duckdb::CatalogEntry &entry, const duckdb::SetColumnCommentInfo &info);
	//! Drops the captured changes and options of a created schema, table,
	//! or view the transaction then dropped.
	void ForgetCreatedEntry(uint64_t id);
	//! Drops the captured creation of a macro the transaction then dropped.
	void ForgetCreatedMacro(duckdb::CatalogType type, uint64_t schema_id, const duckdb::string &name);
	//! Renames the captured creation of an entry the transaction then renamed.
	void RenameCreatedEntry(CapturedChange::Kind kind, uint64_t id, const duckdb::string &name);
	//! Publishes the attach's `DATA_PATH` as the lake's option in its own commit.
	void RecordDataPath(const duckdb::string &stored_path);
	//! Completes a captured change with the altered table version that
	//! carries its column, partitioning, or sorting.
	void CompleteCapturedChange(CapturedChange &change, const duckdb::DuckLakeTableEntry &table);
	//! Tables this transaction created, by their transaction-local id.
	duckdb::unordered_set<uint64_t> created_tables;

	//! Throws on a commit shape the request cannot express; returns whether
	//! the commit has anything to publish.
	bool RequestPublishes(duckdb::DuckLakeTransaction &flush_transaction,
	                      const duckdb::TransactionChangeInformation &transaction_changes) const;
	//! Publishes the commit as one typed request against the transaction's
	//! snapshot, then reconciles DuckLake's local state.
	void FlushChangesTyped(duckdb::DuckLakeTransaction &flush_transaction,
	                       duckdb::DuckLakeSnapshot transaction_snapshot,
	                       const duckdb::TransactionChangeInformation &transaction_changes);
};

//! Registers the manager under the prefix DuckLake extracts from a metadata
//! path, so `ducklake:moraine:<store>` resolves to it rather than to the
//! base one. Safe to call per database instance: the registry is
//! process-wide and refuses a name it already holds.
void RegisterMoraineMetadataManager();

} // namespace moraine_duckdb
