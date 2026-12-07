#include "metadata_manager.hpp"

#include "metadata_file_filters.hpp"
#include "metadata_bucket_filters.hpp"
#include "storage/ducklake_catalog.hpp"
#include "storage/ducklake_table_entry.hpp"
#include "storage/ducklake_transaction.hpp"
#include "duckdb/common/types/blob.hpp"

namespace moraine_duckdb {
namespace {

using Row = std::vector<duckdb::Value>;
using Bounds = duckdb::unordered_map<duckdb::idx_t, duckdb::DuckLakeFileColumnStats>;

duckdb::idx_t Number(const Row &row, size_t index) {
	return row[index].GetValue<duckdb::idx_t>();
}

duckdb::optional_idx OptionalNumber(const Row &row, size_t index) {
	return index >= row.size() || row[index].IsNull() ? duckdb::optional_idx() : Number(row, index);
}

} // namespace

void MoraineMetadataManager::VisitFiles(duckdb::DuckLakeTableEntry &table, duckdb::DuckLakeSnapshot snapshot,
                                        const duckdb::FilterPushdownInfo *filters,
                                        const std::function<void(const Row &, const Row &, const Bounds &)> &visit) {
	auto table_id = table.GetTableId().index;
	duckdb::unordered_map<duckdb::idx_t, Row> deletions;
	VisitMetadata("ducklake_delete_file", snapshot.snapshot_id, table_id,
	              [&](const Row &row) { deletions.emplace(Number(row, 4), row); });
	MetadataFileFilters selection(filters);
	duckdb::unordered_map<duckdb::idx_t, duckdb::unordered_map<duckdb::idx_t, Row>> statistics;
	if (filters) {
		VisitMetadata("ducklake_file_column_stats", duckdb::optional_idx(), table_id, [&](const Row &row) {
			auto column = Number(row, 2);
			if (selection.NeedsColumn(column)) {
				statistics[Number(row, 0)].emplace(column, row);
			}
		});
	}
	MetadataBucketFilters buckets(*transaction.GetConnection().context, table, filters);
	duckdb::unordered_map<duckdb::idx_t, duckdb::map<duckdb::idx_t, duckdb::Value>> partitions;
	if (!buckets.Empty()) {
		VisitMetadata("ducklake_file_partition_value", snapshot.snapshot_id, table_id,
		              [&](const Row &row) { partitions[Number(row, 0)].emplace(Number(row, 2), row[3]); });
	}
	const duckdb::map<duckdb::idx_t, duckdb::Value> no_partitions;
	const Row absent;
	const duckdb::unordered_map<duckdb::idx_t, Row> no_statistics;
	VisitMetadata("ducklake_data_file", snapshot.snapshot_id, table_id, [&](const Row &row) {
		auto id = Number(row, 0);
		auto partition = partitions.find(id);
		if (!buckets.Matches(OptionalNumber(row, 12),
		                     partition == partitions.end() ? no_partitions : partition->second)) {
			return;
		}
		auto stats = statistics.find(id);
		const auto &columns = stats == statistics.end() ? no_statistics : stats->second;
		if (!selection.Matches(*transaction.GetConnection().context, columns)) {
			return;
		}
		auto deletion = deletions.find(id);
		visit(row, deletion == deletions.end() ? absent : deletion->second, selection.RuntimeBounds(columns));
	});
}

duckdb::DuckLakeFileData MoraineMetadataManager::FileData(duckdb::DuckLakeTableEntry &table, const Row &row,
                                                          bool deletion) {
	duckdb::DuckLakeFileData file;
	if (row.empty()) {
		return file;
	}
	file.path = DataFilePath(table, {row[5].GetValue<duckdb::string>(), row[6].GetValue<bool>()});
	file.file_size_bytes = Number(row, 9);
	file.footer_size = OptionalNumber(row, 10);
	auto key = deletion ? 11 : 13;
	if (transaction.GetCatalog().IsEncrypted()) {
		if (row[key].IsNull()) {
			throw duckdb::InvalidInputException("Database is encrypted, but file %s does not have an encryption key",
			                                    file.path);
		}
		file.encryption_key = duckdb::Blob::FromBase64(row[key].GetValue<duckdb::string>());
	}
	auto format = row[7].GetValue<duckdb::string>();
	if (deletion) {
		file.format = duckdb::DeleteFileFormatFromString(format);
	} else if (!duckdb::StringUtil::CIEquals(format, "parquet")) {
		throw duckdb::NotImplementedException("Unsupported data file format: %s", format);
	}
	file.row_count = OptionalNumber(row, 8);
	file.row_group_count = OptionalNumber(row, deletion ? 13 : 16);
	return file;
}

duckdb::vector<duckdb::DuckLakeFileListEntry>
MoraineMetadataManager::GetFilesForTable(duckdb::DuckLakeTableEntry &table, duckdb::DuckLakeSnapshot snapshot,
                                         const duckdb::FilterPushdownInfo *filter_info, bool include_local_changes,
                                         duckdb::optional_ptr<const duckdb::vector<duckdb::DuckLakeProjectedColumn>>) {
	auto inlined_deletions = FileDeletionRows(table.GetTableId(), 0, snapshot.snapshot_id, include_local_changes);
	duckdb::vector<duckdb::DuckLakeFileListEntry> files;
	VisitFiles(table, snapshot, filter_info, [&](const Row &data, const Row &deletion, const Bounds &bounds) {
		duckdb::DuckLakeFileListEntry file;
		file.file_id = duckdb::DataFileIndex(Number(data, 0));
		file.file = FileData(table, data, false);
		file.delete_file = FileData(table, deletion, true);
		file.row_id_start = OptionalNumber(data, 11);
		file.snapshot_id = Number(data, 2);
		if (!data[15].IsNull() && Number(data, 15) > snapshot.snapshot_id) {
			file.snapshot_filter_max = snapshot.snapshot_id;
		}
		if (!data[14].IsNull()) {
			file.mapping_id = duckdb::MappingIndex(Number(data, 14));
		}
		file.column_min_max = bounds;
		auto deleted = inlined_deletions.find(file.file_id.index);
		if (deleted != inlined_deletions.end()) {
			for (const auto &row : deleted->second) {
				file.inlined_file_deletions.insert(row.first);
			}
		}
		files.push_back(std::move(file));
	});
	MetadataFileFilters(filter_info).Order(files);
	return files;
}

duckdb::vector<duckdb::DuckLakeFileListExtendedEntry> MoraineMetadataManager::GetExtendedFilesForTable(
    duckdb::DuckLakeTableEntry &table, duckdb::DuckLakeSnapshot snapshot, const duckdb::FilterPushdownInfo *filter_info,
    duckdb::optional_ptr<const duckdb::vector<duckdb::DuckLakeProjectedColumn>>) {
	duckdb::vector<duckdb::DuckLakeFileListExtendedEntry> files;
	VisitFiles(table, snapshot, filter_info, [&](const Row &data, const Row &deletion, const Bounds &) {
		duckdb::DuckLakeFileListExtendedEntry file;
		file.file_id = duckdb::DataFileIndex(Number(data, 0));
		file.row_count = Number(data, 8);
		file.file = FileData(table, data, false);
		file.row_id_start = OptionalNumber(data, 11);
		if (!data[14].IsNull()) {
			file.mapping_id = duckdb::MappingIndex(Number(data, 14));
		}
		file.delete_file = FileData(table, deletion, true);
		if (!deletion.empty()) {
			file.delete_file_id = duckdb::DataFileIndex(Number(deletion, 0));
			file.delete_file_begin_snapshot = Number(deletion, 2);
		}
		files.push_back(std::move(file));
	});
	return files;
}

} // namespace moraine_duckdb
