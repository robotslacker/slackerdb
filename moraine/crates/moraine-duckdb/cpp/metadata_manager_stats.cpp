#include "metadata_manager.hpp"

#include "catalog.hpp"
#include "transaction_manager.hpp"

#include "storage/ducklake_catalog.hpp"
#include "storage/ducklake_transaction.hpp"
#include "duckdb/parser/expression/constant_expression.hpp"
#include "duckdb/parser/parser.hpp"

#include <unordered_set>

namespace moraine_duckdb {

namespace {

template <class T>
bool ReadOptional(const duckdb::Value &value, T &target) {
	if (value.IsNull()) {
		return false;
	}
	target = value.GetValue<T>();
	return true;
}

duckdb::Value OptionalBoolean(bool present, bool value) {
	return present ? duckdb::Value::BOOLEAN(value) : duckdb::Value();
}

duckdb::Value StatisticsBound(bool present, const duckdb::string &value) {
	// DuckLake's SQL serializer drops bounds containing NUL bytes.
	return present && value.find('\0') == duckdb::string::npos ? duckdb::Value(value) : duckdb::Value();
}

} // namespace

MetadataRows MoraineMetadataManager::TableStatisticsRows(const char *name, duckdb::TableIndex table_id) {
	MetadataRows rows;
	VisitMetadata(name, duckdb::optional_idx(), table_id.index,
	              [&](const std::vector<duckdb::Value> &row) { rows.push_back(row); });
	return rows;
}

duckdb::vector<duckdb::DuckLakeGlobalStatsInfo>
MoraineMetadataManager::GetGlobalTableStats(duckdb::DuckLakeSnapshot snapshot,
                                            const duckdb::vector<duckdb::TableIndex> &table_ids) {
	RecordDrivingContext();
	MetadataRows table_rows;
	if (table_ids.empty()) {
		table_rows = TableStatisticsRows("ducklake_table_stats", duckdb::TableIndex(kEveryVersion));
	} else {
		for (auto table_id : table_ids) {
			auto rows = TableStatisticsRows("ducklake_table_stats", table_id);
			if (rows.size() > 1) {
				throw duckdb::InvalidInputException("moraine: ambiguous table statistics");
			}
			for (auto &row : rows) {
				table_rows.push_back(std::move(row));
			}
		}
	}
	duckdb::vector<duckdb::DuckLakeGlobalStatsInfo> stats;
	for (const auto &row : table_rows) {
		auto table_id = duckdb::TableIndex(row[0].GetValue<duckdb::idx_t>());
		duckdb::DuckLakeGlobalStatsInfo entry {};
		entry.table_id = table_id;
		entry.initialized = true;
		entry.record_count_unknown = !ReadOptional(row[1], entry.record_count);
		entry.next_row_id = row[2].GetValue<duckdb::idx_t>();
		entry.missing_table_size = !ReadOptional(row[3], entry.table_size_bytes);
		if (entry.missing_table_size) {
			// Older catalogs can require DuckLake's data-file size recovery query.
			return DuckLakeMetadataManager::GetGlobalTableStats(snapshot, table_ids);
		}
		for (const auto &column : TableStatisticsRows("ducklake_table_column_stats", table_id)) {
			duckdb::DuckLakeGlobalColumnStatsInfo column_stats {};
			column_stats.column_id = duckdb::FieldIndex(column[1].GetValue<duckdb::idx_t>());
			column_stats.has_contains_null = ReadOptional(column[2], column_stats.contains_null);
			column_stats.has_contains_nan = ReadOptional(column[3], column_stats.contains_nan);
			column_stats.has_min = ReadOptional(column[4], column_stats.min_val);
			column_stats.has_max = ReadOptional(column[5], column_stats.max_val);
			column_stats.has_extra_stats = ReadOptional(column[6], column_stats.extra_stats);
			if (column.size() > 7) {
				ReadOptional(column[7], column_stats.min_is_exact);
				ReadOptional(column[8], column_stats.max_is_exact);
			}
			entry.column_stats.push_back(std::move(column_stats));
		}
		stats.push_back(std::move(entry));
	}
	return stats;
}

duckdb::map<duckdb::TableIndex, duckdb::idx_t> MoraineMetadataManager::GetTableRecordCounts(duckdb::DuckLakeSnapshot) {
	RecordDrivingContext();
	duckdb::map<duckdb::TableIndex, duckdb::idx_t> counts;
	for (const auto &row : TableStatisticsRows("ducklake_table_stats", duckdb::TableIndex(kEveryVersion))) {
		if (!row[1].IsNull()) {
			counts.emplace(duckdb::TableIndex(row[0].GetValue<duckdb::idx_t>()), row[1].GetValue<duckdb::idx_t>());
		}
	}
	return counts;
}

} // namespace moraine_duckdb
