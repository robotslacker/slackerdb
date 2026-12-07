#include "metadata_manager.hpp"

#include "catalog.hpp"
#include "inline_tables.hpp"
#include "storage/ducklake_catalog.hpp"
#include "storage/ducklake_metadata_manager.hpp"
#include "storage/ducklake_stats.hpp"
#include "storage/ducklake_table_entry.hpp"
#include "storage/ducklake_transaction.hpp"
#include "storage/ducklake_transaction_changes.hpp"
#include "duckdb/common/operator/cast_operators.hpp"
#include "duckdb/common/string_util.hpp"

#include <functional>
#include <map>
#include <set>

// Table column bounds the SQL commit computes from the catalog and the typed
// route must compute the same way: bounds of columns that held only NULLs,
// which the commit's rows then set, and exact bounds after a whole-file drop.

namespace moraine_duckdb {
namespace {

bool IsFoldableScalarType(const duckdb::LogicalType &type) {
	if (type.IsNumeric() || type.IsTemporal()) {
		return true;
	}
	auto id = type.id();
	return id == duckdb::LogicalTypeId::VARCHAR || id == duckdb::LogicalTypeId::BOOLEAN;
}

struct SchemaColumn {
	duckdb::FieldIndex field_index;
	duckdb::Identifier name;
	duckdb::LogicalType type;
	bool is_root;
};

// The table's columns, roots first in order with their nested leaves after each.
std::vector<SchemaColumn> FlattenedColumns(const duckdb::DuckLakeTableEntry &table) {
	std::vector<SchemaColumn> columns;
	std::function<void(const duckdb::DuckLakeFieldId &, bool)> add = [&](const duckdb::DuckLakeFieldId &field,
	                                                                     bool is_root) {
		columns.push_back(SchemaColumn {field.GetFieldIndex(), field.Name(), field.Type(), is_root});
		for (auto &child : field.Children()) {
			add(*child, false);
		}
	};
	for (auto &field : table.GetFieldData().GetFieldIds()) {
		add(*field, true);
	}
	return columns;
}

// Whether every new file and the inlined rows set bounds for the column.
bool NewDataSetsBounds(duckdb::FieldIndex column_id, const duckdb::LogicalType &type,
                       const duckdb::LocalTableDataChanges &table_changes) {
	bool has_values = false;
	auto covers = [&](const duckdb::map<duckdb::FieldIndex, duckdb::DuckLakeColumnStats> &column_stats) {
		auto entry = column_stats.find(column_id);
		if (entry == column_stats.end() || entry->second.type != type) {
			return false;
		}
		if (!entry->second.AnyValid()) {
			return true;
		}
		has_values = true;
		return entry->second.has_min && entry->second.has_max;
	};
	for (auto &file : table_changes.new_data_files) {
		if (!covers(file.column_stats)) {
			return false;
		}
	}
	if (table_changes.new_inlined_data && !covers(table_changes.new_inlined_data->column_stats)) {
		return false;
	}
	return has_values;
}

void RemoveReturnedColumns(duckdb::QueryResult &result, std::set<duckdb::FieldIndex> &columns) {
	for (auto &row : result) {
		columns.erase(duckdb::FieldIndex(row.GetValue<duckdb::idx_t>(0)));
	}
}

} // namespace

void MoraineMetadataManager::ResolveNullOnlyBounds(duckdb::DuckLakeTransaction &flush_transaction,
                                                   duckdb::DuckLakeSnapshot snapshot,
                                                   const duckdb::DuckLakeTableEntry &table,
                                                   const duckdb::LocalTableDataChanges &table_changes,
                                                   duckdb::DuckLakeTableStats &stats) {
	auto table_id = table.GetTableId();
	std::set<duckdb::FieldIndex> candidates;
	for (auto &entry : stats.column_stats) {
		auto &column = entry.second;
		bool without_nulls = column.has_null_count && column.null_count == 0;
		if (column.bounds_unknown && !without_nulls && NewDataSetsBounds(entry.first, column.type, table_changes)) {
			candidates.insert(entry.first);
		}
	}
	if (candidates.empty()) {
		return;
	}

	// Recorded values in live files, and defaults older files hold.
	auto recorded = Query(duckdb::DuckLakeMetadataManager::GetColumnsWithRecordedValuesSql(table_id, candidates));
	recorded->ThrowIfError("moraine: reading the columns with recorded values failed: ");
	RemoveReturnedColumns(*recorded, candidates);
	if (candidates.empty()) {
		return;
	}
	auto defaults = Query(duckdb::DuckLakeMetadataManager::GetColumnDefaultsSql(table_id, candidates));
	defaults->ThrowIfError("moraine: reading the columns' defaults failed: ");
	duckdb::map<duckdb::FieldIndex, duckdb::idx_t> null_default_columns;
	std::set<duckdb::FieldIndex> value_defaults;
	std::set<duckdb::FieldIndex> top_level;
	for (auto &row : *defaults) {
		duckdb::FieldIndex column_id(row.GetValue<duckdb::idx_t>(0));
		auto begin_snapshot = row.GetValue<duckdb::idx_t>(1);
		auto entry = null_default_columns.emplace(column_id, begin_snapshot);
		entry.first->second = duckdb::MinValue(entry.first->second, begin_snapshot);
		if (!row.GetValue<bool>(2)) {
			value_defaults.insert(column_id);
		}
		if (row.GetValue<bool>(3)) {
			top_level.insert(column_id);
		}
	}
	for (auto &column_id : value_defaults) {
		null_default_columns.erase(column_id);
	}
	auto file_values =
	    Query(duckdb::DuckLakeMetadataManager::GetColumnsWithFileValuesSql(table_id, candidates, null_default_columns));
	file_values->ThrowIfError("moraine: reading the columns with file values failed: ");
	RemoveReturnedColumns(*file_values, candidates);

	// Inlined rows: a nested column cannot be counted, so it keeps its values.
	for (auto column_id : std::set<duckdb::FieldIndex>(candidates)) {
		if (!top_level.count(column_id)) {
			candidates.erase(column_id);
		}
	}
	if (!candidates.empty()) {
		duckdb::unordered_set<std::string> flushed;
		for (auto &flushed_table : flush_transaction.GetFlushedInlinedTables()) {
			flushed.insert(flushed_table.inlined_table.table_name.GetIdentifierName());
		}
		duckdb::DuckLakeInlinedColNames names(transaction.GetCatalog().SupportsV1_1Metadata());
		for (auto &inlined : table.GetInlinedDataTables(flush_transaction, snapshot)) {
			if (flushed.count(inlined.table_name.GetIdentifierName()) || candidates.empty()) {
				continue;
			}
			for (auto column_id : std::set<duckdb::FieldIndex>(candidates)) {
				auto field = table.GetFieldData().GetByFieldIndex(column_id);
				if (!field) {
					continue;
				}
				auto select =
				    duckdb::StringUtil::Format("COUNT(%s)", duckdb::SQLQuotedIdentifier::ToString(field->Name()));
				auto result = Query(snapshot, duckdb::DuckLakeMetadataManager::ReadInlinedDataAggregatesSql(
				                                  inlined.table_name, select, names));
				if (result->HasError()) {
					// An older version without the column holds a non-NULL default of it.
					if (value_defaults.count(column_id)) {
						candidates.erase(column_id);
					}
					continue;
				}
				for (auto &row : *result) {
					if (!row.IsNull(0) && row.GetValue<duckdb::idx_t>(0) > 0) {
						candidates.erase(column_id);
					}
				}
			}
		}
	}
	for (auto &column_id : candidates) {
		stats.column_stats.find(column_id)->second.bounds_unknown = false;
	}
}

std::optional<duckdb::DuckLakeTableStats> MoraineMetadataManager::RecomputeBoundsAfterDrop(
    duckdb::DuckLakeTransaction &flush_transaction, duckdb::DuckLakeSnapshot snapshot,
    const duckdb::DuckLakeTableEntry &table, const std::set<duckdb::DataFileIndex> &dropped,
    duckdb::idx_t dropped_row_count, const duckdb::DuckLakeTableStats &current) {
	auto table_id = table.GetTableId();
	auto &lake = transaction.GetCatalog();
	auto &context = *transaction.GetConnection().context;
	bool v1_1 = lake.SupportsV1_1Metadata();
	duckdb::DuckLakeInlinedColNames names(v1_1);

	// The rows already deleted from the dropped files are not part of the
	// table's net row count.
	duckdb::Identifier inlined_deletion_table;
	auto &flushed_deletions = flush_transaction.GetFlushedInlinedFileDeletions();
	if (flushed_deletions.find(table_id) == flushed_deletions.end()) {
		auto &catalog = ResolveMoraineCatalog(context, lake.MetadataDatabaseName());
		bool exists = false;
		MoraineError error {};
		if (moraine_inline_file_delete_table_exists(catalog.Handle(), table_id.index, &exists,
		                                            moraine_shim_is_interrupted, &context, &error) != MORAINE_OK) {
			ThrowMoraineError(error);
		}
		if (exists) {
			inlined_deletion_table = duckdb::DuckLakeMetadataManager::InlinedFileDeletionTableName(table_id);
		}
	}
	auto deleted = Query(snapshot, duckdb::DuckLakeMetadataManager::GetDeleteCountForDataFilesSql(
	                                   table_id, dropped, inlined_deletion_table));
	deleted->ThrowIfError("moraine: reading the delete counts of dropped files failed: ");
	duckdb::idx_t dropped_delete_count = 0;
	for (auto &row : *deleted) {
		dropped_delete_count = static_cast<duckdb::idx_t>(row.GetValue<int64_t>(0));
	}
	if (dropped_delete_count > dropped_row_count) {
		return std::nullopt;
	}
	auto net_dropped = dropped_row_count - dropped_delete_count;

	auto columns = FlattenedColumns(table);
	duckdb::map<duckdb::FieldIndex, duckdb::LogicalType> type_by_field;
	for (auto &column : columns) {
		type_by_field.insert(std::make_pair(column.field_index, column.type));
	}

	duckdb::DuckLakeTableStats stats;
	stats.next_row_id = current.next_row_id;
	duckdb::idx_t gross_rows = 0;
	duckdb::idx_t file_count = 0;
	duckdb::idx_t last_file_id = 0;
	duckdb::map<duckdb::FieldIndex, duckdb::idx_t> files_with_stats;
	auto files = Query(snapshot, duckdb::DuckLakeMetadataManager::ReadFileColumnStatsForTableSql(table_id, v1_1));
	files->ThrowIfError("moraine: reading the remaining files' statistics failed: ");
	bool has_exactness = duckdb::DuckLakeMetadataManager::ResultHasColumn(*files, "min_is_exact");
	for (auto &row : *files) {
		auto data_file_id = static_cast<duckdb::idx_t>(row.GetValue<int64_t>(0));
		if (dropped.count(duckdb::DataFileIndex(data_file_id))) {
			continue;
		}
		if (file_count == 0 || data_file_id != last_file_id) {
			last_file_id = data_file_id;
			file_count++;
			auto rows = static_cast<duckdb::idx_t>(row.GetValue<int64_t>(1));
			stats.record_count += rows;
			stats.table_size_bytes += static_cast<duckdb::idx_t>(row.GetValue<int64_t>(2));
			gross_rows += rows;
		}
		if (row.IsNull(3)) {
			continue;
		}
		duckdb::FieldIndex field(static_cast<duckdb::idx_t>(row.GetValue<int64_t>(3)));
		auto type = type_by_field.find(field);
		if (type == type_by_field.end()) {
			continue;
		}
		files_with_stats[field]++;
		duckdb::DuckLakeColumnStats column(type->second);
		if (!row.IsNull(4) && !row.IsNull(5)) {
			auto value_count = static_cast<duckdb::idx_t>(row.GetValue<int64_t>(4));
			auto null_count = static_cast<duckdb::idx_t>(row.GetValue<int64_t>(5));
			column.has_num_values = true;
			column.num_values = value_count + null_count;
			column.has_null_count = true;
			column.null_count = null_count;
		}
		if (!row.IsNull(6)) {
			column.has_min = true;
			column.min = row.GetValue<std::string>(6);
		}
		if (!row.IsNull(7)) {
			column.has_max = true;
			column.max = row.GetValue<std::string>(7);
		}
		if (!row.IsNull(8)) {
			column.has_contains_nan = true;
			column.contains_nan = row.GetValue<bool>(8);
		}
		if (!row.IsNull(9) && column.extra_stats) {
			column.extra_stats->Deserialize(row.GetValue<std::string>(9));
		}
		if (has_exactness) {
			column.min_is_exact = !row.IsNull(10) && row.GetValue<bool>(10);
			column.max_is_exact = !row.IsNull(11) && row.GetValue<bool>(11);
		}
		stats.MergeStats(field, column);
	}

	// The merged file bounds are exact only when no deletion remains on any
	// remaining file.
	if (gross_rows + net_dropped != GetNetDataFileRowCount(table_id, snapshot)) {
		return std::nullopt;
	}

	auto inlined_tables = table.GetInlinedDataTables(flush_transaction, snapshot);
	duckdb::idx_t stored_inlined = 0;
	duckdb::idx_t live_inlined = 0;
	for (auto &inlined : inlined_tables) {
		auto counts =
		    Query(snapshot, duckdb::DuckLakeMetadataManager::GetInlinedRowCountsSql(inlined.table_name, names));
		counts->ThrowIfError("moraine: reading the inlined row counts failed: ");
		for (auto &row : *counts) {
			stored_inlined += row.GetValue<duckdb::idx_t>(0);
			live_inlined += row.GetValue<duckdb::idx_t>(1);
		}
	}
	if (stored_inlined != live_inlined) {
		return std::nullopt;
	}
	if (live_inlined > 0) {
		// Inlined rows of an older shape are left to the catalog's own merge.
		auto older = Query(snapshot, duckdb::DuckLakeMetadataManager::GetInlinedTablesBeforeSchemaChangeSql(table_id));
		older->ThrowIfError("moraine: reading the inlined tables failed: ");
		for (auto &row : *older) {
			(void)row;
			return std::nullopt;
		}
		std::vector<SchemaColumn> roots;
		for (auto &column : columns) {
			if (column.is_root) {
				if (!IsFoldableScalarType(column.type)) {
					return std::nullopt;
				}
				roots.push_back(column);
			}
		}
		for (auto &inlined : inlined_tables) {
			std::string select = "COUNT(*)";
			for (auto &column : roots) {
				auto expression = CastColumnToTarget(duckdb::SQLQuotedIdentifier::ToString(column.name), column.type);
				bool is_float = column.type.IsFloating();
				std::string nan = is_float
				                      ? duckdb::StringUtil::Format("COALESCE(BOOL_OR(isnan(%s)), false)", expression)
				                      : std::string("false");
				select += duckdb::StringUtil::Format(", MIN(%s)::VARCHAR, MAX(%s)::VARCHAR, COUNT(%s), %s", expression,
				                                     expression, expression, nan);
			}
			auto aggregates =
			    Query(snapshot,
			          duckdb::DuckLakeMetadataManager::ReadInlinedDataAggregatesSql(inlined.table_name, select, names));
			aggregates->ThrowIfError("moraine: reading the inlined rows' bounds failed: ");
			for (auto &row : *aggregates) {
				auto total = static_cast<duckdb::idx_t>(row.GetValue<int64_t>(0));
				if (total == 0) {
					break;
				}
				duckdb::idx_t offset = 1;
				for (auto &column : roots) {
					bool is_float = column.type.IsFloating();
					bool contains_nan = !row.IsNull(offset + 3) && row.GetValue<bool>(offset + 3);
					duckdb::DuckLakeColumnStats column_stats(column.type);
					auto non_null = static_cast<duckdb::idx_t>(row.GetValue<int64_t>(offset + 2));
					column_stats.has_num_values = true;
					column_stats.num_values = total;
					column_stats.has_null_count = true;
					column_stats.null_count = total - non_null;
					if (is_float) {
						column_stats.has_contains_nan = true;
						column_stats.contains_nan = contains_nan;
					}
					if (!(is_float && contains_nan)) {
						if (!row.IsNull(offset + 0)) {
							column_stats.has_min = true;
							column_stats.min = row.GetValue<std::string>(offset + 0);
							column_stats.min_is_exact = true;
						}
						if (!row.IsNull(offset + 1)) {
							column_stats.has_max = true;
							column_stats.max = row.GetValue<std::string>(offset + 1);
							column_stats.max_is_exact = true;
						}
					}
					stats.MergeStats(column.field_index, column_stats);
					offset += 4;
				}
			}
		}
		stats.record_count += live_inlined;
	}
	for (auto &entry : stats.column_stats) {
		if (files_with_stats[entry.first] != file_count) {
			// A file written before the column was added has no statistics for it.
			return std::nullopt;
		}
	}

	// Columns the table opted out of bounds for stay without them.
	auto skipped = Query(duckdb::StringUtil::Format("SELECT value FROM {METADATA_CATALOG}.ducklake_metadata "
	                                                "WHERE key='skip_stats_columns' AND scope='table' AND scope_id=%d;",
	                                                table_id.index));
	skipped->ThrowIfError("moraine: reading the skip_stats_columns option failed: ");
	for (auto &row : *skipped) {
		if (row.IsNull(0)) {
			continue;
		}
		for (auto &field : duckdb::StringUtil::Split(row.GetValue<std::string>(0), ',')) {
			duckdb::idx_t field_index;
			if (duckdb::TryCast::Operation<duckdb::string_t, duckdb::idx_t>(duckdb::string_t(field), field_index)) {
				auto entry = stats.column_stats.find(duckdb::FieldIndex(field_index));
				if (entry != stats.column_stats.end()) {
					entry->second.ClearBounds();
				}
			}
		}
	}

	// Every column appears, so a column without live data reads as unknown.
	for (auto &column : columns) {
		if (stats.column_stats.find(column.field_index) == stats.column_stats.end()) {
			stats.column_stats.insert(std::make_pair(column.field_index, duckdb::DuckLakeColumnStats(column.type)));
		}
	}
	return stats;
}

} // namespace moraine_duckdb
