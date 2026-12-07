#include "metadata_manager.hpp"

#include "catalog.hpp"
#include "inline_tables.hpp"
#include "transaction_manager.hpp"

#include "storage/ducklake_catalog.hpp"
#include "storage/ducklake_transaction.hpp"

namespace moraine_duckdb {
namespace {

using Row = std::vector<duckdb::Value>;

duckdb::idx_t Number(const Row &row, size_t index) {
	return row[index].GetValue<duckdb::idx_t>();
}

duckdb::idx_t NumberOrZero(const Row &row, size_t index) {
	return row[index].IsNull() ? 0 : Number(row, index);
}

bool PartiallyVisible(const Row &row, size_t partial_max, duckdb::idx_t snapshot) {
	return !row[partial_max].IsNull() && Number(row, partial_max) > snapshot;
}

} // namespace

duckdb::optional_idx MoraineMetadataManager::NetDataFileRowCount(duckdb::TableIndex table_id,
                                                                 duckdb::DuckLakeSnapshot snapshot, bool require_exact,
                                                                 bool exclude_new_files) {
	duckdb::unordered_set<duckdb::idx_t> visible;
	duckdb::idx_t inserted = 0;
	bool exact = true;
	VisitMetadata("ducklake_data_file", snapshot.snapshot_id, table_id.index, [&](const Row &row) {
		auto file_id = Number(row, 0);
		visible.insert(file_id);
		if (exclude_new_files && file_id >= snapshot.next_file_id) {
			return;
		}
		exact = exact && !PartiallyVisible(row, 15, snapshot.snapshot_id);
		inserted += NumberOrZero(row, 8);
	});

	duckdb::idx_t deleted = 0;
	VisitMetadata("ducklake_delete_file", snapshot.snapshot_id, table_id.index, [&](const Row &row) {
		if (!visible.count(Number(row, 4))) {
			return;
		}
		exact = exact && !PartiallyVisible(row, 12, snapshot.snapshot_id);
		deleted += NumberOrZero(row, 8);
	});
	if (require_exact && !exact) {
		return duckdb::optional_idx();
	}

	for (const auto &file : FileDeletionRows(table_id, 0, snapshot.snapshot_id, false)) {
		if (visible.count(file.first)) {
			deleted += file.second.size();
		}
	}
	return deleted > inserted ? 0 : inserted - deleted;
}

duckdb::idx_t MoraineMetadataManager::GetNetDataFileRowCount(duckdb::TableIndex table_id,
                                                             duckdb::DuckLakeSnapshot snapshot) {
	return NetDataFileRowCount(table_id, snapshot, false, true).GetIndex();
}

duckdb::optional_idx MoraineMetadataManager::GetNetDataFileRowCountForStats(duckdb::TableIndex table_id,
                                                                            duckdb::DuckLakeSnapshot snapshot) {
	return NetDataFileRowCount(table_id, snapshot, true, false);
}

duckdb::idx_t MoraineMetadataManager::GetNetInlinedRowCount(const duckdb::Identifier &inlined_table_name,
                                                            duckdb::DuckLakeSnapshot snapshot) {
	auto parsed = ParseInlinedDataTableName(inlined_table_name.GetIdentifierName());
	if (!parsed) {
		return DuckLakeMetadataManager::GetNetInlinedRowCount(inlined_table_name, snapshot);
	}
	RecordDrivingContext();
	auto &context = *transaction.GetConnection().context;
	auto &catalog = ResolveMoraineCatalog(context, transaction.GetCatalog().MetadataDatabaseName());
	auto &metadata_transaction = catalog.GetCatalogTransaction(context).transaction->Cast<MoraineTransaction>();
	uint64_t count = 0;
	MoraineError error {};
	if (moraine_inline_net_row_count(metadata_transaction.ReadHandle(), parsed->table_id, parsed->schema_version,
	                                 snapshot.snapshot_id, &count, moraine_shim_is_interrupted, &context,
	                                 &error) != MORAINE_OK) {
		ThrowMoraineError(error);
	}
	return count;
}

duckdb::vector<duckdb::DuckLakeTableSizeInfo> MoraineMetadataManager::GetTableSizes(duckdb::DuckLakeSnapshot snapshot) {
	duckdb::vector<duckdb::DuckLakeTableSizeInfo> sizes;
	VisitCatalogMetadata("ducklake_table", snapshot.snapshot_id, kEveryVersion, [&](const Row &row) {
		duckdb::DuckLakeTableSizeInfo size;
		size.schema_id = duckdb::SchemaIndex(Number(row, 4));
		size.table_id = duckdb::TableIndex(Number(row, 0));
		size.table_name = row[5].GetValue<duckdb::string>();
		size.table_uuid = row[1].GetValue<duckdb::string>();
		sizes.push_back(std::move(size));
	});
	for (auto &size : sizes) {
		VisitMetadata("ducklake_data_file", snapshot.snapshot_id, size.table_id.index, [&](const Row &row) {
			size.file_count++;
			size.file_size_bytes += NumberOrZero(row, 9);
		});
		VisitMetadata("ducklake_delete_file", snapshot.snapshot_id, size.table_id.index, [&](const Row &row) {
			size.delete_file_count++;
			size.delete_file_size_bytes += NumberOrZero(row, 9);
		});
	}
	return sizes;
}

} // namespace moraine_duckdb
