#include "metadata_manager.hpp"

#include "metadata_tables.hpp"

#include <algorithm>

namespace moraine_duckdb {

duckdb::vector<duckdb::DuckLakeColumnMappingInfo>
MoraineMetadataManager::GetColumnMappings(duckdb::optional_idx start_from) {
	duckdb::map<uint64_t, duckdb::DuckLakeColumnMappingInfo> mappings;
	VisitMetadata("ducklake_column_mapping", duckdb::optional_idx(), kEveryVersion,
	              [&](const std::vector<duckdb::Value> &row) {
		              auto id = row[0].GetValue<uint64_t>();
		              if (start_from.IsValid() && id < start_from.GetIndex()) {
			              return;
		              }
		              duckdb::DuckLakeColumnMappingInfo mapping;
		              mapping.mapping_id = duckdb::MappingIndex(id);
		              mapping.table_id = duckdb::TableIndex(row[1].GetValue<uint64_t>());
		              mapping.map_type = row[2].GetValue<duckdb::string>();
		              mappings.emplace(id, std::move(mapping));
	              });
	VisitMetadata("ducklake_name_mapping", duckdb::optional_idx(), kEveryVersion,
	              [&](const std::vector<duckdb::Value> &row) {
		              auto mapping = mappings.find(row[0].GetValue<uint64_t>());
		              if (mapping == mappings.end()) {
			              return;
		              }
		              duckdb::DuckLakeNameMapColumnInfo column;
		              column.column_id = row[1].GetValue<uint64_t>();
		              column.source_name = row[2].GetValue<duckdb::string>();
		              column.target_field_id = duckdb::FieldIndex(row[3].GetValue<uint64_t>());
		              if (!row[4].IsNull()) {
			              column.parent_column = row[4].GetValue<uint64_t>();
		              }
		              column.hive_partition = row[5].GetValue<bool>();
		              mapping->second.map_columns.push_back(std::move(column));
	              });
	duckdb::vector<duckdb::DuckLakeColumnMappingInfo> result;
	for (auto &entry : mappings) {
		auto &columns = entry.second.map_columns;
		if (columns.empty()) {
			continue;
		}
		std::stable_sort(
		    columns.begin(), columns.end(),
		    [](const duckdb::DuckLakeNameMapColumnInfo &left, const duckdb::DuckLakeNameMapColumnInfo &right) {
			    if (left.parent_column.IsValid() != right.parent_column.IsValid()) {
				    return !left.parent_column.IsValid();
			    }
			    return left.parent_column.IsValid() && left.parent_column.GetIndex() < right.parent_column.GetIndex();
		    });
		result.push_back(std::move(entry.second));
	}
	return result;
}

} // namespace moraine_duckdb
