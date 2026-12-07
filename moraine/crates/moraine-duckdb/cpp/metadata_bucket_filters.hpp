#pragma once

#include "storage/ducklake_metadata_manager.hpp"

namespace moraine_duckdb {

//! Bucket equality constraints evaluated with DuckLake's partition transform.
class MetadataBucketFilters {
public:
	MetadataBucketFilters(duckdb::ClientContext &context, duckdb::DuckLakeTableEntry &table,
	                      const duckdb::FilterPushdownInfo *filters);
	bool Empty() const;
	bool Matches(duckdb::optional_idx partition, const duckdb::map<duckdb::idx_t, duckdb::Value> &values) const;

private:
	duckdb::optional_idx partition_id;
	duckdb::map<duckdb::idx_t, duckdb::set<duckdb::string>> buckets;
};

} // namespace moraine_duckdb
