#include "metadata_manager.hpp"

#include "catalog.hpp"
#include "transaction_manager.hpp"

#include "storage/ducklake_catalog.hpp"
#include "storage/ducklake_table_entry.hpp"
#include "storage/ducklake_transaction.hpp"

namespace moraine_duckdb {

duckdb::idx_t MoraineMetadataManager::GetBeginSnapshotForTable(duckdb::TableIndex table_id) {
	duckdb::optional_idx begin;
	VisitMetadata("ducklake_table", {}, table_id.index, [&](const std::vector<duckdb::Value> &row) {
		auto candidate = row[2].GetValue<duckdb::idx_t>();
		if (!begin.IsValid() || candidate < begin.GetIndex()) {
			begin = candidate;
		}
	});
	if (!begin.IsValid()) {
		throw duckdb::InternalException("Table %llu does not exist", table_id.index);
	}
	return begin.GetIndex();
}

duckdb::idx_t MoraineMetadataManager::GetNextColumnId(duckdb::TableIndex table_id) {
	duckdb::optional_idx highest;
	auto track = [&](const std::vector<duckdb::Value> &row, size_t index) {
		if (row[index].IsNull()) {
			return;
		}
		auto column_id = row[index].GetValue<duckdb::idx_t>();
		if (!highest.IsValid() || column_id > highest.GetIndex()) {
			highest = column_id;
		}
	};
	// Dropped columns keep their ids reserved, and before 1.1 a column added
	// and dropped in one transaction left its id only in the file statistics.
	VisitMetadata("ducklake_column", {}, table_id.index, [&](const std::vector<duckdb::Value> &row) { track(row, 0); });
	VisitMetadata("ducklake_file_column_stats", {}, table_id.index,
	              [&](const std::vector<duckdb::Value> &row) { track(row, 2); });
	if (!highest.IsValid()) {
		throw duckdb::InternalException("Invalid result for GetNextColumnId");
	}
	return highest.GetIndex() + 1;
}

duckdb::idx_t MoraineMetadataManager::GetBeginSnapshotForSchemaVersion(duckdb::TableIndex table_id,
                                                                       duckdb::idx_t schema_version) {
	auto &catalog = transaction.GetCatalog();
	auto begin = catalog.TryGetSchemaVersionBeginSnapshot(table_id, schema_version);
	if (begin.IsValid()) {
		return begin.GetIndex();
	}
	VisitMetadata("ducklake_schema_versions", {}, table_id.index, [&](const std::vector<duckdb::Value> &row) {
		if (row[1].GetValue<duckdb::idx_t>() == schema_version) {
			auto candidate = row[0].GetValue<duckdb::idx_t>();
			if (!begin.IsValid() || candidate < begin.GetIndex()) {
				begin = candidate;
			}
		}
	});
	if (!begin.IsValid()) {
		return GetBeginSnapshotForTable(table_id);
	}
	if (!transaction.ChangesMade()) {
		catalog.CacheSchemaVersionBeginSnapshot(table_id, schema_version, begin.GetIndex());
	}
	return begin.GetIndex();
}

duckdb::DuckLakeTableSchemaVersions MoraineMetadataManager::GetTableSchemaVersions(duckdb::TableIndex table_id,
                                                                                   duckdb::DuckLakeSnapshot snapshot) {
	duckdb::DuckLakeTableSchemaVersions result;
	VisitMetadata("ducklake_schema_versions", {}, table_id.index, [&](const std::vector<duckdb::Value> &row) {
		if (row[0].GetValue<duckdb::idx_t>() > snapshot.snapshot_id) {
			return;
		}
		auto version = row[1].GetValue<duckdb::idx_t>();
		if (!result.creation.IsValid() || version < result.creation.GetIndex()) {
			result.creation = version;
		}
		if (!result.last_change.IsValid() || version > result.last_change.GetIndex()) {
			result.last_change = version;
		}
	});
	return result;
}

duckdb::vector<duckdb::DuckLakeInlinedTableInfo>
MoraineMetadataManager::GetInlinedDataTables(const duckdb::DuckLakeTableEntry &table,
                                             duckdb::DuckLakeSnapshot snapshot) {
	auto &loaded = table.GetInlinedDataTables();
	bool may_be_dropped = loaded.size() > 1;
	if (loaded.size() == 1) {
		may_be_dropped = transaction.GetCatalog().CatalogSnapshot() ||
		                 snapshot.schema_version < transaction.GetSnapshot().schema_version;
	}
	if (!may_be_dropped) {
		return loaded;
	}
	RecordDrivingContext();
	auto &context = *transaction.GetConnection().context;
	auto &catalog = ResolveMoraineCatalog(context, transaction.GetCatalog().MetadataDatabaseName());
	auto &metadata_transaction = catalog.GetCatalogTransaction(context).transaction->Cast<MoraineTransaction>();
	duckdb::vector<duckdb::DuckLakeInlinedTableInfo> result;
	for (const auto &entry : loaded) {
		bool registered = false;
		MoraineError error {};
		if (moraine_inline_table_registered(metadata_transaction.ReadHandle(), table.GetTableId().index,
		                                    entry.schema_version, &registered, moraine_shim_is_interrupted, &context,
		                                    &error) != MORAINE_OK) {
			ThrowMoraineError(error);
		}
		if (registered) {
			result.push_back(entry);
		}
	}
	return result;
}

} // namespace moraine_duckdb
