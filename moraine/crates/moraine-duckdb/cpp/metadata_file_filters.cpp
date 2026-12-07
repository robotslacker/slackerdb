#include "metadata_file_filters.hpp"

#include "storage/ducklake_stats.hpp"
#include "duckdb/planner/filter/expression_filter.hpp"

#include "duckdb/planner/filter/table_filter_functions.hpp"
#include "duckdb/storage/statistics/base_statistics.hpp"

#include <algorithm>
#include <limits>

namespace moraine_duckdb {
namespace {

using Row = MetadataFileFilters::Row;
using Statistics = duckdb::unordered_map<duckdb::idx_t, Row>;

template <class T>
bool Read(const Row &row, size_t index, T &value) {
	if (index >= row.size() || row[index].IsNull()) {
		return false;
	}
	value = row[index].GetValue<T>();
	return true;
}

void CollectColumns(const duckdb::DuckLakeFilterNode &node, duckdb::set<duckdb::idx_t> &columns) {
	if (node.column_filter) {
		columns.insert(node.column_filter->column_field_index);
	}
	for (const auto &child : node.children) {
		CollectColumns(*child, columns);
	}
}

bool MatchesColumn(duckdb::ClientContext &context, const duckdb::ColumnFilterInfo &filter,
                   const Statistics &statistics) {
	auto entry = statistics.find(filter.column_field_index);
	if (entry == statistics.end() || (!duckdb::DuckLakeColumnStats::StatsFromBounds(filter.column_type) &&
	                                  filter.column_type.id() != duckdb::LogicalTypeId::VARCHAR &&
	                                  filter.column_type.id() != duckdb::LogicalTypeId::SQLNULL)) {
		return true;
	}
	const auto &row = entry->second;
	duckdb::DuckLakeColumnStats column(filter.column_type);
	column.has_num_values = Read(row, 4, column.num_values);
	column.has_null_count = Read(row, 5, column.null_count);
	// Old writers used zero counts when no counts were available.
	if (column.num_values == 0 && column.null_count == 0) {
		column.has_num_values = false;
		column.has_null_count = false;
	}
	// Stored value_count excludes nulls; DuckDB's num_values includes them.
	if (column.has_num_values && column.has_null_count &&
	    column.num_values <= std::numeric_limits<duckdb::idx_t>::max() - column.null_count) {
		column.num_values += column.null_count;
	} else {
		column.has_num_values = false;
	}
	column.has_min = Read(row, 6, column.min);
	column.has_max = Read(row, 7, column.max);
	column.has_contains_nan = Read(row, 8, column.contains_nan);
	Read(row, 10, column.min_is_exact);
	Read(row, 11, column.max_is_exact);
	auto stats = column.ToStats();
	if (!stats) {
		return true;
	}
	auto result = filter.table_filter->CheckStatistics(context, *stats);
	return result != duckdb::FilterPropagateResult::FILTER_ALWAYS_FALSE &&
	       result != duckdb::FilterPropagateResult::FILTER_FALSE_OR_NULL;
}

bool MatchesNode(duckdb::ClientContext &context, const duckdb::DuckLakeFilterNode &node, const Statistics &statistics) {
	switch (node.type) {
	case duckdb::DuckLakeFilterNodeType::COLUMN_FILTER:
		return MatchesColumn(context, *node.column_filter, statistics);
	case duckdb::DuckLakeFilterNodeType::MATCH_NONE:
		return false;
	case duckdb::DuckLakeFilterNodeType::CONJUNCTION_AND:
		return std::all_of(node.children.begin(), node.children.end(),
		                   [&](const auto &child) { return MatchesNode(context, *child, statistics); });
	case duckdb::DuckLakeFilterNodeType::CONJUNCTION_OR:
		return std::any_of(node.children.begin(), node.children.end(),
		                   [&](const auto &child) { return MatchesNode(context, *child, statistics); });
	default:
		return true;
	}
}

} // namespace

MetadataFileFilters::MetadataFileFilters(const duckdb::FilterPushdownInfo *filters_p) : filters(filters_p) {
	if (!filters) {
		return;
	}
	for (const auto &entry : filters->column_filters) {
		const auto &column = entry.second;
		columns.insert(column.column_field_index);
		auto dynamic = duckdb::ExpressionFilter::GetOptionalDynamicFilterData(*column.table_filter);
		if (dynamic && ordering.empty()) {
			duckdb::annotated_shared_lock<duckdb::annotated_shared_mutex> lock(dynamic->lock);
			auto comparison = dynamic->comparison_type;
			bool high = comparison == duckdb::ExpressionType::COMPARE_GREATERTHAN ||
			            comparison == duckdb::ExpressionType::COMPARE_GREATERTHANOREQUALTO;
			bool low = comparison == duckdb::ExpressionType::COMPARE_LESSTHAN ||
			           comparison == duckdb::ExpressionType::COMPARE_LESSTHANOREQUALTO;
			if (high || low) {
				ordering.push_back({column.column_field_index, high, high, column.column_type});
			}
		}
	}
	for (const auto &tree : filters->filter_trees) {
		CollectColumns(*tree.root, columns);
	}
	for (auto column : filters->runtime_filter_columns) {
		columns.insert(column);
	}
	for (const auto &order : filters->file_order) {
		columns.insert(order.column_field_index);
		ordering.push_back(order);
	}
}

bool MetadataFileFilters::NeedsColumn(duckdb::idx_t column) const {
	return columns.count(column) != 0;
}

bool MetadataFileFilters::Matches(duckdb::ClientContext &context, const Statistics &statistics) const {
	if (!filters) {
		return true;
	}
	for (const auto &entry : filters->column_filters) {
		if (!MatchesColumn(context, entry.second, statistics)) {
			return false;
		}
	}
	for (const auto &tree : filters->filter_trees) {
		if (!MatchesNode(context, *tree.root, statistics)) {
			return false;
		}
	}
	return true;
}

duckdb::unordered_map<duckdb::idx_t, duckdb::DuckLakeFileColumnStats>
MetadataFileFilters::RuntimeBounds(const Statistics &statistics) const {
	duckdb::unordered_map<duckdb::idx_t, duckdb::DuckLakeFileColumnStats> result;
	for (const auto &entry : statistics) {
		duckdb::DuckLakeFileColumnStats column;
		column.has_min = Read(entry.second, 6, column.min);
		column.has_max = Read(entry.second, 7, column.max);
		column.has_contains_nan = Read(entry.second, 8, column.contains_nan);
		result.emplace(entry.first, std::move(column));
	}
	return result;
}

void MetadataFileFilters::Order(duckdb::vector<duckdb::DuckLakeFileListEntry> &files) const {
	for (auto order = ordering.rbegin(); order != ordering.rend(); ++order) {
		duckdb::unordered_map<duckdb::idx_t, duckdb::Value> values;
		for (const auto &file : files) {
			auto stats = file.column_min_max.find(order->column_field_index);
			if (stats == file.column_min_max.end()) {
				continue;
			}
			const auto &column = stats->second;
			if (order->use_max ? column.has_max : column.has_min) {
				auto value = duckdb::TryCastStatsBound(order->use_max ? column.max : column.min, order->column_type);
				if (value) {
					values.emplace(file.file_id.index, *value);
				}
			}
		}
		std::stable_sort(files.begin(), files.end(), [&](const auto &left, const auto &right) {
			auto lhs = values.find(left.file_id.index);
			auto rhs = values.find(right.file_id.index);
			if (lhs == values.end() || rhs == values.end()) {
				return lhs != values.end() && rhs == values.end();
			}
			return order->descending ? lhs->second > rhs->second : lhs->second < rhs->second;
		});
	}
}

} // namespace moraine_duckdb
