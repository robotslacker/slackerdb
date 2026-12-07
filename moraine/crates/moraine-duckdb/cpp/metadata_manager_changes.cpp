#include "metadata_manager.hpp"

#include "catalog.hpp"
#include "owned_array.hpp"
#include "transaction_manager.hpp"
#include "storage/ducklake_catalog.hpp"
#include "storage/ducklake_table_entry.hpp"
#include "storage/ducklake_transaction.hpp"
#include "duckdb/common/types/blob.hpp"

namespace moraine_duckdb {
namespace {

template <class Record>
duckdb::DuckLakeFileData FileMetadata(MoraineMetadataManager &manager, duckdb::DuckLakeTableEntry &table,
                                      const Record &row, bool encrypted) {
	duckdb::DuckLakeFileData file;
	file.path = manager.DataFilePath(table, {row.path, row.path_is_relative});
	file.file_size_bytes = row.file_size_bytes;
	file.footer_size = row.footer_size;
	if (row.has_row_group_count) {
		file.row_group_count = row.row_group_count;
	}
	if (encrypted) {
		if (!row.encryption_key) {
			throw duckdb::InvalidInputException("Database is encrypted, but file %s does not have an encryption key",
			                                    file.path);
		}
		file.encryption_key = duckdb::Blob::FromBase64(row.encryption_key);
	}
	return file;
}

duckdb::DuckLakeFileData DataFile(MoraineMetadataManager &manager, duckdb::DuckLakeTableEntry &table,
                                  const MoraineDataFileRow &row, bool encrypted) {
	if (!duckdb::StringUtil::CIEquals(row.file_format, "parquet")) {
		throw duckdb::NotImplementedException("Unsupported data file format: %s", row.file_format);
	}
	auto file = FileMetadata(manager, table, row, encrypted);
	file.row_count = row.record_count;
	return file;
}

duckdb::DuckLakeFileData DeleteFile(MoraineMetadataManager &manager, duckdb::DuckLakeTableEntry &table,
                                    const MoraineDeleteFileRow *row, bool encrypted) {
	if (!row) {
		return {};
	}
	auto file = FileMetadata(manager, table, *row, encrypted);
	file.format = duckdb::DeleteFileFormatFromString(row->format);
	file.row_count = row->delete_count;
	return file;
}

duckdb::optional_idx Optional(bool present, uint64_t value) {
	return present ? duckdb::optional_idx(value) : duckdb::optional_idx();
}

} // namespace

void MoraineMetadataManager::VisitFileChanges(duckdb::DuckLakeTableEntry &table, duckdb::DuckLakeSnapshot start,
                                              duckdb::DuckLakeSnapshot end, int32_t kind, bool include_local_changes,
                                              const std::function<void(const MoraineFileChangeRow &)> &visit) {
	RecordDrivingContext();
	auto &context = *transaction.GetConnection().context;
	auto &catalog = ResolveMoraineCatalog(context, transaction.GetCatalog().MetadataDatabaseName());
	auto &metadata_transaction = catalog.GetCatalogTransaction(context).transaction->Cast<MoraineTransaction>();
	const auto &spec = MetadataSpec("ducklake_data_file");
	auto *staged = metadata_transaction.StagedTxIfOpen();
	auto table_id = table.GetTableId();
	MoraineMetadataCursor *input = nullptr;
	MoraineError error {};
	auto code =
	    staged ? moraine_tx_metadata_cursor_open(staged, spec.table_kind, table_id.index, kEveryVersion, &input,
	                                             moraine_shim_is_interrupted, &context, &error)
	           : moraine_metadata_cursor_open(metadata_transaction.ReadHandle(), spec.table_kind, table_id.index,
	                                          kEveryVersion, &input, moraine_shim_is_interrupted, &context, &error);
	if (code != MORAINE_OK) {
		ThrowMoraineError(error);
	}
	std::unique_ptr<MoraineMetadataCursor, decltype(&moraine_metadata_cursor_free)> owned_input(
	    input, moraine_metadata_cursor_free);
	MoraineFileChangeCursor *cursor = nullptr;
	bool include_inline = !(include_local_changes && transaction.InlinedFileDeletionsFlushed(table_id));
	if (moraine_file_changes_open(input, kind, start.snapshot_id, end.snapshot_id, include_inline, &cursor,
	                              moraine_shim_is_interrupted, &context, &error) != MORAINE_OK) {
		ThrowMoraineError(error);
	}
	std::unique_ptr<MoraineFileChangeCursor, decltype(&moraine_file_changes_close)> owned(cursor,
	                                                                                      moraine_file_changes_close);
	while (true) {
		OwnedArray<MoraineFileChangeRow> rows(moraine_file_changes_free);
		if (moraine_file_changes_next(cursor, rows.OutItems(), rows.OutLen(), moraine_shim_is_interrupted, &context,
		                              &error) != MORAINE_OK) {
			ThrowMoraineError(error);
		}
		if (rows.size() == 0) {
			return;
		}
		for (const auto &row : rows) {
			visit(row);
		}
	}
}

duckdb::vector<duckdb::DuckLakeFileListEntry> MoraineMetadataManager::GetTableInsertions(
    duckdb::DuckLakeTableEntry &table, duckdb::DuckLakeSnapshot start, duckdb::DuckLakeSnapshot end,
    duckdb::optional_ptr<const duckdb::vector<duckdb::DuckLakeProjectedColumn>>) {
	duckdb::vector<duckdb::DuckLakeFileListEntry> files;
	auto encrypted = transaction.GetCatalog().IsEncrypted();
	VisitFileChanges(table, start, end, 0, false, [&](const MoraineFileChangeRow &row) {
		const auto &data = *row.data;
		duckdb::DuckLakeFileListEntry entry;
		entry.file_id = duckdb::DataFileIndex(data.data_file_id);
		entry.file = DataFile(*this, table, data, encrypted);
		entry.delete_file = DeleteFile(*this, table, row.delete_file, encrypted);
		entry.row_id_start = Optional(data.has_row_id_start, data.row_id_start);
		entry.snapshot_id = row.snapshot_id;
		entry.snapshot_filter_min = Optional(row.has_snapshot_filter_min, row.snapshot_filter_min);
		entry.snapshot_filter_max = Optional(row.has_snapshot_filter_max, row.snapshot_filter_max);
		for (size_t index = 0; index < row.excluded_len; index++) {
			entry.snapshot_filter_excluded.push_back(row.excluded[index]);
		}
		if (data.has_mapping_id) {
			entry.mapping_id = duckdb::MappingIndex(data.mapping_id);
		}
		files.push_back(std::move(entry));
	});
	return files;
}

duckdb::vector<duckdb::DuckLakeDeleteScanEntry>
MoraineMetadataManager::GetTableDeletions(duckdb::DuckLakeTableEntry &table, duckdb::DuckLakeSnapshot start,
                                          duckdb::DuckLakeSnapshot end, bool include_local_changes,
                                          duckdb::optional_ptr<const duckdb::vector<duckdb::DuckLakeProjectedColumn>>) {
	duckdb::vector<duckdb::DuckLakeDeleteScanEntry> files;
	auto encrypted = transaction.GetCatalog().IsEncrypted();
	VisitFileChanges(table, start, end, 1, include_local_changes, [&](const MoraineFileChangeRow &row) {
		const auto &data = *row.data;
		duckdb::DuckLakeDeleteScanEntry entry;
		entry.file_id = duckdb::DataFileIndex(data.data_file_id);
		entry.file = DataFile(*this, table, data, encrypted);
		entry.delete_file = DeleteFile(*this, table, row.delete_file, encrypted);
		entry.previous_delete_file = DeleteFile(*this, table, row.previous_delete, encrypted);
		entry.row_count = data.record_count;
		entry.row_id_start = Optional(data.has_row_id_start, data.row_id_start);
		entry.insert_snapshot = Optional(!data.has_partial_max, data.begin_snapshot);
		entry.snapshot_id = row.snapshot_id;
		entry.start_snapshot = start.snapshot_id;
		entry.end_snapshot = end.snapshot_id;
		entry.file_deleted = row.file_deleted;
		if (data.has_mapping_id) {
			entry.mapping_id = duckdb::MappingIndex(data.mapping_id);
		}
		for (size_t index = 0; index < row.inlined_len; index++) {
			entry.inlined_file_deletions.emplace(row.inlined[index].row_id, row.inlined[index].begin_snapshot);
		}
		files.push_back(std::move(entry));
	});
	return files;
}

} // namespace moraine_duckdb
