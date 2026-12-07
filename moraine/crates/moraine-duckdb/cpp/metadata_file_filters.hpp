#pragma once

#include "storage/ducklake_metadata_manager.hpp"

namespace moraine_duckdb {

//! Converts file statistics to DuckDB's filter and runtime-bound types.
class MetadataFileFilters {
public:
	using Row = std::vector<duckdb::Value>;
	explicit MetadataFileFilters(const duckdb::FilterPushdownInfo *filters);
	bool NeedsColumn(duckdb::idx_t column) const;
	bool Matches(duckdb::ClientContext &context, const duckdb::unordered_map<duckdb::idx_t, Row> &statistics) const;
	duckdb::unordered_map<duckdb::idx_t, duckdb::DuckLakeFileColumnStats>
	RuntimeBounds(const duckdb::unordered_map<duckdb::idx_t, Row> &statistics) const;
	void Order(duckdb::vector<duckdb::DuckLakeFileListEntry> &files) const;

private:
	const duckdb::FilterPushdownInfo *filters;
	duckdb::set<duckdb::idx_t> columns;
	duckdb::vector<duckdb::DuckLakeFileListOrder> ordering;
};

} // namespace moraine_duckdb
