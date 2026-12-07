#include "metadata_manager.hpp"

#include "catalog.hpp"
#include "transaction_manager.hpp"

#include "common/index.hpp"
#include "common/ducklake_util.hpp"
#include "storage/ducklake_catalog.hpp"
#include "storage/ducklake_inlined_data.hpp"
#include "storage/ducklake_table_entry.hpp"
#include "storage/ducklake_transaction.hpp"

#include "duckdb/common/allocator.hpp"
#include "duckdb/common/string_util.hpp"
#include "duckdb/common/types/data_chunk.hpp"
#include "duckdb/main/appender.hpp"
#include "duckdb/transaction/meta_transaction.hpp"

#include <algorithm>
#include <array>
#include <mutex>

namespace moraine_duckdb {

const MetadataTableSpec &MoraineMetadataManager::MetadataSpec(const char *name) {
	auto &context = *transaction.GetConnection().context;
	auto &catalog = ResolveMoraineCatalog(context, transaction.GetCatalog().MetadataDatabaseName());
	for (const auto &spec : MoraineMetadataTableSpecs(catalog.ServesExtendedCatalog())) {
		if (std::string(spec.name) == name) {
			return spec;
		}
	}
	throw duckdb::InternalException("moraine: missing metadata table %s", name);
}

MoraineMetadataManager::MoraineMetadataManager(duckdb::DuckLakeTransaction &transaction)
    : duckdb::DuckLakeMetadataManager(transaction) {
	// Every commit finishes through FlushChangesServerSide below, which
	// is where the id the catalog landed can reach DuckLake.
	transaction.GetCatalog().SetRetrialsServerSide(true);
}

duckdb::vector<duckdb::DuckLakeFileForCleanup>
MoraineMetadataManager::PrepareOrphanDeletion(const duckdb::vector<duckdb::DuckLakeFileForCleanup> &files) {
	auto &context = *transaction.GetConnection().context;
	auto &catalog = ResolveMoraineCatalog(context, transaction.GetCatalog().MetadataDatabaseName());
	std::vector<const char *> paths;
	std::vector<uint8_t> approved(files.size(), 0);
	for (const auto &file : files) {
		paths.push_back(file.path.c_str());
	}
	MoraineError error {};
	if (moraine_plan_orphan_deletion(catalog.Handle(), paths.data(), paths.size(), approved.data(),
	                                 moraine_shim_is_interrupted, &context, &error) != MORAINE_OK) {
		ThrowMoraineError(error);
	}
	duckdb::vector<duckdb::DuckLakeFileForCleanup> result;
	for (size_t index = 0; index < files.size(); index++) {
		if (approved[index]) {
			result.push_back(files[index]);
		}
	}
	return result;
}

void MoraineMetadataManager::DeleteSnapshots(const duckdb::vector<duckdb::DuckLakeSnapshotInfo> &snapshots) {
	auto &context = *transaction.GetConnection().context;
	auto &catalog = ResolveMoraineCatalog(context, transaction.GetCatalog().MetadataDatabaseName());
	auto &moraine_transaction = catalog.GetCatalogTransaction(context).transaction->Cast<MoraineTransaction>();
	std::vector<uint64_t> ids;
	duckdb::unordered_set<duckdb::idx_t> expired_next_file_ids;
	for (auto &snapshot : snapshots) {
		ids.push_back(snapshot.id);
		expired_next_file_ids.insert(snapshot.next_file_id);
	}
	uint64_t *mappings = nullptr;
	size_t mapping_count = 0;
	MoraineError error {};
	if (moraine_tx_expire_snapshots(moraine_transaction.StagedTx(), ids.data(), ids.size(), &mappings, &mapping_count,
	                                moraine_shim_is_interrupted, &context, &error) != MORAINE_OK) {
		ThrowMoraineError(error);
	}
	std::vector<uint64_t> reclaimed(mappings, mappings + mapping_count);
	moraine_u64_list_free(mappings, mapping_count);
	for (auto mapping : reclaimed) {
		transaction.DeferNameMapCacheInvalidation(duckdb::MappingIndex(mapping));
	}
	transaction.GetCatalog().InvalidateTableStatsCaches(expired_next_file_ids);
	ClearCache();
}

void MoraineMetadataManager::RemoveFilesScheduledForCleanup(
    const duckdb::vector<duckdb::DuckLakeFileForCleanup> &files) {
	auto &context = *transaction.GetConnection().context;
	auto &catalog = ResolveMoraineCatalog(context, transaction.GetCatalog().MetadataDatabaseName());
	auto &moraine_transaction = catalog.GetCatalogTransaction(context).transaction->Cast<MoraineTransaction>();
	std::vector<uint64_t> ids;
	for (auto &file : files) {
		ids.push_back(file.id.index);
	}
	MoraineError error {};
	if (moraine_tx_remove_scheduled_files(moraine_transaction.StagedTx(), ids.data(), ids.size(), &error) !=
	    MORAINE_OK) {
		ThrowMoraineError(error);
	}
}

void MoraineMetadataManager::FlushChangesServerSide(duckdb::DuckLakeTransaction &flush_transaction,
                                                    duckdb::DuckLakeSnapshot transaction_snapshot,
                                                    const duckdb::TransactionChangeInformation &transaction_changes,
                                                    const duckdb::DuckLakeRetryConfig &) {
	// A commit with nothing to publish stages nothing.
	if (RequestPublishes(flush_transaction, transaction_changes)) {
		FlushChangesTyped(flush_transaction, transaction_snapshot, transaction_changes);
	}
}

duckdb::unique_ptr<duckdb::DuckLakeSnapshot> MoraineMetadataManager::GetSnapshot() {
	RecordDrivingContext();
	auto &context = *transaction.GetConnection().context;
	auto &catalog = ResolveMoraineCatalog(context, transaction.GetCatalog().MetadataDatabaseName());
	auto &moraine_transaction = catalog.GetCatalogTransaction(context).transaction->Cast<MoraineTransaction>();
	uint64_t snapshot_id = 0;
	uint64_t batch_seq = 0;
	if (moraine_transaction.StagedTxIfOpen() || !moraine_transaction.SnapshotStamp(snapshot_id, batch_seq)) {
		return duckdb::DuckLakeMetadataManager::GetSnapshot();
	}

	const auto &snapshot_spec = MetadataSpec("ducklake_snapshot");
	MoraineMetadataCursor *cursor = nullptr;
	MoraineError error {};
	if (moraine_metadata_cursor_open(moraine_transaction.ReadHandle(), snapshot_spec.table_kind, kEveryVersion,
	                                 snapshot_id, &cursor, moraine_shim_is_interrupted, &context,
	                                 &error) != MORAINE_OK) {
		ThrowMoraineError(error);
	}
	std::unique_ptr<MoraineMetadataCursor, decltype(&moraine_metadata_cursor_free)> owned_cursor(
	    cursor, moraine_metadata_cursor_free);
	auto snapshots = snapshot_spec.page_provider(cursor, moraine_shim_is_interrupted, &context);
	if (snapshots.size() != 1 || snapshots[0][0].GetValue<uint64_t>() != snapshot_id) {
		throw duckdb::InvalidInputException("Corrupt DuckLake - pinned head snapshot is missing or ambiguous");
	}

	const auto &metadata_spec = MetadataSpec("ducklake_metadata");
	auto metadata = MetadataRowsFor(context, catalog, metadata_spec);
	duckdb::string catalog_version;
	for (const auto &row : *metadata) {
		if (!row[0].IsNull() && row[0].GetValue<duckdb::string>() == "version" && !row[1].IsNull()) {
			catalog_version = std::max(catalog_version, row[1].GetValue<duckdb::string>());
		}
	}
	auto attached_version = duckdb::DuckLakeVersionToString(transaction.GetCatalog().GetDuckLakeVersion());
	if (!catalog_version.empty() && catalog_version != attached_version) {
		throw duckdb::InvalidInputException(
		    "The catalog was migrated by another connection from version %s to %s, reattach to pick up the new version",
		    attached_version, catalog_version);
	}
	const auto &row = snapshots[0];
	return duckdb::make_uniq<duckdb::DuckLakeSnapshot>(
	    row[0].GetValue<duckdb::idx_t>(), row[2].GetValue<duckdb::idx_t>(), row[3].GetValue<duckdb::idx_t>(),
	    row[4].GetValue<duckdb::idx_t>());
}

duckdb::string MoraineMetadataManager::GetLatestSnapshotQuery() const {
	// The metadata connection's transaction is open here, so its catalog
	// transaction either exists or starts on the same pinned head the query
	// would read.
	auto &context = *transaction.GetConnection().context;
	auto &catalog = ResolveMoraineCatalog(context, transaction.GetCatalog().MetadataDatabaseName());
	auto &moraine_transaction = catalog.GetCatalogTransaction(context).transaction->Cast<MoraineTransaction>();
	uint64_t snapshot_id = 0;
	uint64_t batch_seq = 0;
	if (!moraine_transaction.SnapshotStamp(snapshot_id, batch_seq)) {
		return duckdb::DuckLakeMetadataManager::GetLatestSnapshotQuery();
	}
	return duckdb::StringUtil::Format(R"(SELECT snapshot_id, schema_version, next_catalog_id, next_file_id,
(SELECT MAX(value) FROM {METADATA_CATALOG}.ducklake_metadata WHERE key = 'version')
FROM {METADATA_CATALOG}.ducklake_snapshot
WHERE snapshot_id = %llu;)",
	                                  static_cast<unsigned long long>(snapshot_id));
}

void MoraineMetadataManager::RecordDrivingContext() {
	auto &registered = *transaction.GetConnection().context->registered_state;
	if (registered.Get<ParentContextState>(ParentContextState::KEY)) {
		return;
	}
	registered.Insert(ParentContextState::KEY, duckdb::make_shared_ptr<ParentContextState>(transaction.context));
}

duckdb::unique_ptr<duckdb::QueryResult> MoraineMetadataManager::Query(duckdb::string &query) {
	RecordDrivingContext();
	return duckdb::DuckLakeMetadataManager::Query(query);
}

duckdb::unique_ptr<duckdb::QueryResult> MoraineMetadataManager::AttachMetadata(const duckdb::string &attach_query) {
	RecordDrivingContext();
	return duckdb::DuckLakeMetadataManager::AttachMetadata(attach_query);
}

duckdb::DuckLakeMetadata MoraineMetadataManager::LoadDuckLake() {
	RecordDrivingContext();
	auto &context = *transaction.GetConnection().context;
	auto &lake = transaction.GetCatalog();
	auto &catalog = ResolveMoraineCatalog(context, lake.MetadataDatabaseName());
	auto rows = MetadataRowsFor(context, catalog, MetadataSpec("ducklake_metadata"));
	duckdb::DuckLakeMetadata metadata;
	for (const auto &row : *rows) {
		duckdb::DuckLakeTag tag {row[0].GetValue<duckdb::string>(), row[1].GetValue<duckdb::string>()};
		if (row[2].IsNull()) {
			metadata.tags.push_back(std::move(tag));
			continue;
		}
		auto scope = row[2].GetValue<duckdb::string>();
		if (scope == "schema") {
			metadata.schema_settings.push_back({duckdb::SchemaIndex(row[3].GetValue<duckdb::idx_t>()), std::move(tag)});
		} else if (scope == "table") {
			metadata.table_settings.push_back({duckdb::TableIndex(row[3].GetValue<duckdb::idx_t>()), std::move(tag)});
		} else {
			throw duckdb::InvalidInputException("Unsupported setting scope %s - only schema/table are supported",
			                                    scope);
		}
	}
	bool recorded = std::any_of(metadata.tags.begin(), metadata.tags.end(),
	                            [](const duckdb::DuckLakeTag &tag) { return tag.key == "data_path"; });
	if (recorded || lake.DataPath().empty() || lake.GetAttached().IsReadOnly()) {
		return metadata;
	}
	RecordDataPath(StorePath(lake.DataPath()));
	return metadata;
}

namespace {

duckdb::unique_ptr<duckdb::DuckLakeMetadataManager>
CreateMoraineMetadataManager(duckdb::DuckLakeTransaction &transaction) {
	return duckdb::make_uniq<MoraineMetadataManager>(transaction);
}

} // namespace

duckdb::string MoraineMetadataManager::DataFilePath(const duckdb::DuckLakeTableEntry &table,
                                                    const duckdb::DuckLakePath &path) {
	return FromRelativePath(path, table.DataPath());
}

void RegisterMoraineMetadataManager() {
	// One registry for the process, one extension load per database
	// instance, and a duplicate name throws.
	static std::once_flag registered;
	std::call_once(registered,
	               [] { duckdb::DuckLakeMetadataManager::Register("moraine", CreateMoraineMetadataManager); });
}

} // namespace moraine_duckdb
