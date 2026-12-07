#include "metadata_manager.hpp"

#include "catalog.hpp"
#include "transaction_manager.hpp"

#include "common/ducklake_util.hpp"
#include "storage/ducklake_catalog.hpp"
#include "storage/ducklake_transaction.hpp"

#include <algorithm>

namespace moraine_duckdb {

namespace {

using Row = std::vector<duckdb::Value>;

uint64_t Number(const Row &row, size_t column) {
	return row[column].GetValue<uint64_t>();
}

duckdb::string Text(const Row &row, size_t column) {
	return row[column].GetValue<duckdb::string>();
}

duckdb::string CatalogPath(const Row &row, size_t column, const duckdb::string &parent,
                           const duckdb::string &separator) {
	if (row[column].IsNull()) {
		return parent;
	}
	duckdb::DuckLakePath path {Text(row, column), row[column + 1].GetValue<bool>()};
	return duckdb::DuckLakeMetadataManager::FromRelativePath(path, parent, separator);
}

duckdb::DuckLakeColumnInfo &ColumnAt(duckdb::vector<duckdb::DuckLakeColumnInfo> &columns,
                                     const duckdb::vector<duckdb::idx_t> &path) {
	auto *column = &columns[path[0]];
	for (size_t index = 1; index < path.size(); index++) {
		column = &column->children[path[index]];
	}
	return *column;
}

} // namespace

void MoraineMetadataManager::VisitMetadata(const char *name, duckdb::optional_idx snapshot, uint64_t scope,
                                           const std::function<void(const Row &)> &visit, bool schema_history) {
	RecordDrivingContext();
	auto &context = *transaction.GetConnection().context;
	auto &catalog = ResolveMoraineCatalog(context, transaction.GetCatalog().MetadataDatabaseName());
	auto &metadata_transaction = catalog.GetCatalogTransaction(context).transaction->Cast<MoraineTransaction>();
	const auto &spec = MetadataSpec(name);
	auto *staged = metadata_transaction.StagedTxIfOpen();
	auto bound = snapshot.IsValid() ? snapshot.GetIndex() : kEveryVersion;
	MoraineMetadataCursor *cursor = nullptr;
	MoraineError error {};
	auto code = staged ? moraine_tx_metadata_cursor_open(staged, spec.table_kind, scope, bound, &cursor,
	                                                     moraine_shim_is_interrupted, &context, &error)
	                   : moraine_metadata_cursor_open(metadata_transaction.ReadHandle(), spec.table_kind, scope, bound,
	                                                  &cursor, moraine_shim_is_interrupted, &context, &error);
	if (code != MORAINE_OK) {
		ThrowMoraineError(error);
	}
	std::unique_ptr<MoraineMetadataCursor, decltype(&moraine_metadata_cursor_free)> owned(cursor,
	                                                                                      moraine_metadata_cursor_free);
	if (snapshot.IsValid() &&
	    moraine_metadata_cursor_at_snapshot(cursor, bound, schema_history, moraine_shim_is_interrupted, &context,
	                                        &error) != MORAINE_OK) {
		ThrowMoraineError(error);
	}
	while (true) {
		auto page = spec.page_provider(cursor, moraine_shim_is_interrupted, &context);
		if (page.empty()) {
			return;
		}
		for (const auto &row : page) {
			visit(row);
		}
	}
}

void MoraineMetadataManager::VisitCatalogMetadata(const char *name, duckdb::idx_t snapshot, uint64_t scope,
                                                  const std::function<void(const Row &)> &visit) {
	VisitMetadata(name, snapshot, scope, visit, true);
}

duckdb::DuckLakeCatalogInfo MoraineMetadataManager::GetCatalogForSnapshot(duckdb::DuckLakeSnapshot snapshot) {
	duckdb::DuckLakeCatalogInfo result;
	auto &lake = transaction.GetCatalog();
	duckdb::map<uint64_t, size_t> schemas;
	VisitCatalogMetadata("ducklake_schema", snapshot.snapshot_id, kEveryVersion, [&](const Row &row) {
		duckdb::DuckLakeSchemaInfo schema;
		schema.id = duckdb::SchemaIndex(Number(row, 0));
		schema.uuid = Text(row, 1);
		schema.name = duckdb::Identifier(Text(row, 4));
		schema.path = CatalogPath(row, 5, lake.DataPath(), lake.Separator());
		if (row.size() > 7 && !row[7].IsNull()) {
			schema.parent_id = duckdb::SchemaIndex(Number(row, 7));
		}
		schemas.emplace(schema.id.index, result.schemas.size());
		result.schemas.push_back(std::move(schema));
	});

	duckdb::map<uint64_t, duckdb::vector<duckdb::DuckLakeTag>> tags;
	VisitCatalogMetadata("ducklake_tag", snapshot.snapshot_id, kEveryVersion,
	                     [&](const Row &row) { tags[Number(row, 0)].push_back({Text(row, 3), Text(row, 4)}); });
	duckdb::map<std::pair<uint64_t, uint64_t>, duckdb::vector<duckdb::DuckLakeTag>> column_tags;
	VisitCatalogMetadata("ducklake_column_tag", snapshot.snapshot_id, kEveryVersion, [&](const Row &row) {
		column_tags[{Number(row, 0), Number(row, 1)}].push_back({Text(row, 4), Text(row, 5)});
	});

	duckdb::map<uint64_t, duckdb::vector<duckdb::DuckLakeInlinedTableInfo>> inline_tables;
	auto &context = *transaction.GetConnection().context;
	auto &metadata_catalog = ResolveMoraineCatalog(context, lake.MetadataDatabaseName());
	auto registrations = MetadataRowsFor(context, metadata_catalog, MetadataSpec("ducklake_inlined_data_tables"));
	for (const auto &row : *registrations) {
		inline_tables[Number(row, 0)].push_back({duckdb::Identifier(Text(row, 1)), Number(row, 2)});
	}

	VisitCatalogMetadata("ducklake_table", snapshot.snapshot_id, kEveryVersion, [&](const Row &row) {
		duckdb::DuckLakeTableInfo table;
		table.id = duckdb::TableIndex(Number(row, 0));
		table.uuid = Text(row, 1);
		table.schema_id = duckdb::SchemaIndex(Number(row, 4));
		table.name = duckdb::Identifier(Text(row, 5));
		auto schema = schemas.find(table.schema_id.index);
		if (schema == schemas.end()) {
			throw duckdb::InvalidInputException(
			    "Failed to load DuckLake - table with id %llu references missing schema %llu", table.id.index,
			    table.schema_id.index);
		}
		table.path = CatalogPath(row, 6, result.schemas[schema->second].path, lake.Separator());
		table.tags = std::move(tags[table.id.index]);
		table.inlined_data_tables = std::move(inline_tables[table.id.index]);
		MetadataRows columns;
		VisitCatalogMetadata("ducklake_column", snapshot.snapshot_id, table.id.index,
		                     [&](const Row &column) { columns.push_back(column); });
		std::sort(columns.begin(), columns.end(), [](const Row &left, const Row &right) {
			if (left[10].IsNull() != right[10].IsNull()) {
				return left[10].IsNull();
			}
			if (!left[10].IsNull() && Number(left, 10) != Number(right, 10)) {
				return Number(left, 10) < Number(right, 10);
			}
			return Number(left, 4) < Number(right, 4);
		});
		duckdb::map<uint64_t, duckdb::vector<duckdb::idx_t>> paths;
		for (const auto &column : columns) {
			duckdb::DuckLakeColumnInfo info;
			info.id = duckdb::FieldIndex(Number(column, 0));
			info.name = duckdb::Identifier(Text(column, 5));
			info.type = Text(column, 6);
			info.initial_default = column[7];
			info.default_value = column[8].IsNull() || Text(column, 8) == "NULL" ? duckdb::Value() : column[8];
			info.nulls_allowed = column[9].GetValue<bool>();
			if (!column[11].IsNull()) {
				info.default_value_type = Text(column, 11);
			}
			info.tags = std::move(column_tags[{table.id.index, info.id.index}]);
			if (column[10].IsNull()) {
				paths.emplace(info.id.index, duckdb::vector<duckdb::idx_t> {table.columns.size()});
				table.columns.push_back(std::move(info));
			} else {
				auto parent = paths.find(Number(column, 10));
				if (parent == paths.end()) {
					throw duckdb::InvalidInputException("Failed to load DuckLake - missing parent of column %s",
					                                    info.name);
				}
				auto path = parent->second;
				auto &children = ColumnAt(table.columns, path).children;
				path.push_back(children.size());
				paths.emplace(info.id.index, std::move(path));
				children.push_back(std::move(info));
			}
		}
		if (table.columns.empty()) {
			throw duckdb::InvalidInputException("Failed to load DuckLake - Table entry %s does not have any columns",
			                                    table.name);
		}
		result.tables.push_back(std::move(table));
	});

	duckdb::map<uint64_t, duckdb::vector<duckdb::DuckLakeViewColumnTag>> view_tags;
	if (lake.SupportsV1_1Metadata()) {
		VisitCatalogMetadata("ducklake_view_column_tag", snapshot.snapshot_id, kEveryVersion, [&](const Row &row) {
			view_tags[Number(row, 0)].push_back({duckdb::Identifier(Text(row, 1)), Text(row, 4), Text(row, 5)});
		});
	}
	VisitCatalogMetadata("ducklake_view", snapshot.snapshot_id, kEveryVersion, [&](const Row &row) {
		duckdb::DuckLakeViewInfo view;
		view.id = duckdb::TableIndex(Number(row, 0));
		view.uuid = Text(row, 1);
		view.schema_id = duckdb::SchemaIndex(Number(row, 4));
		view.name = duckdb::Identifier(Text(row, 5));
		view.dialect = Text(row, 6);
		view.sql = Text(row, 7);
		if (!row[8].IsNull()) {
			view.column_aliases = duckdb::StringsToIdentifiers(duckdb::DuckLakeUtil::ParseQuotedList(Text(row, 8)));
		}
		view.tags = std::move(tags[view.id.index]);
		view.column_tags = std::move(view_tags[view.id.index]);
		result.views.push_back(std::move(view));
	});

	duckdb::map<uint64_t, size_t> macros;
	duckdb::map<std::pair<uint64_t, uint64_t>, size_t> implementations;
	VisitCatalogMetadata("ducklake_macro", snapshot.snapshot_id, kEveryVersion, [&](const Row &row) {
		duckdb::DuckLakeMacroInfo macro;
		macro.schema_id = duckdb::SchemaIndex(Number(row, 0));
		macro.macro_id = duckdb::MacroIndex(Number(row, 1));
		macro.macro_name = duckdb::Identifier(Text(row, 2));
		macros.emplace(macro.macro_id.index, result.macros.size());
		result.macros.push_back(std::move(macro));
	});
	VisitCatalogMetadata("ducklake_macro_impl", snapshot.snapshot_id, kEveryVersion, [&](const Row &row) {
		auto &macro = result.macros.at(macros.at(Number(row, 0)));
		implementations.emplace(std::make_pair(Number(row, 0), Number(row, 1)), macro.implementations.size());
		macro.implementations.push_back({Text(row, 2), Text(row, 3), Text(row, 4), {}});
	});
	duckdb::map<std::pair<uint64_t, uint64_t>, duckdb::map<uint64_t, duckdb::DuckLakeMacroParameters>> parameters;
	VisitCatalogMetadata("ducklake_macro_parameters", snapshot.snapshot_id, kEveryVersion, [&](const Row &row) {
		parameters[{Number(row, 0), Number(row, 1)}].emplace(
		    Number(row, 2),
		    duckdb::DuckLakeMacroParameters {duckdb::Identifier(Text(row, 3)), Text(row, 4), row[5], Text(row, 6)});
	});
	for (auto &entry : parameters) {
		auto &macro = result.macros.at(macros.at(entry.first.first));
		auto &implementation = macro.implementations.at(implementations.at(entry.first));
		for (auto &parameter : entry.second) {
			implementation.parameters.push_back(std::move(parameter.second));
		}
	}

	duckdb::map<uint64_t, size_t> partitions;
	VisitCatalogMetadata("ducklake_partition_info", snapshot.snapshot_id, kEveryVersion, [&](const Row &row) {
		duckdb::DuckLakePartitionInfo partition;
		partition.id = Number(row, 0);
		partition.table_id = duckdb::TableIndex(Number(row, 1));
		partitions.emplace(Number(row, 0), result.partitions.size());
		result.partitions.push_back(std::move(partition));
	});
	VisitCatalogMetadata("ducklake_partition_column", snapshot.snapshot_id, kEveryVersion, [&](const Row &row) {
		auto &partition = result.partitions.at(partitions.at(Number(row, 0)));
		partition.fields.push_back({Number(row, 2), duckdb::FieldIndex(Number(row, 3)), Text(row, 4)});
	});
	duckdb::map<uint64_t, size_t> sorts;
	VisitCatalogMetadata("ducklake_sort_info", snapshot.snapshot_id, kEveryVersion, [&](const Row &row) {
		duckdb::DuckLakeSortInfo sort;
		sort.id = Number(row, 0);
		sort.table_id = duckdb::TableIndex(Number(row, 1));
		sorts.emplace(Number(row, 0), result.sorts.size());
		result.sorts.push_back(std::move(sort));
	});
	VisitCatalogMetadata("ducklake_sort_expression", snapshot.snapshot_id, kEveryVersion, [&](const Row &row) {
		auto &sort = result.sorts.at(sorts.at(Number(row, 0)));
		duckdb::DuckLakeSortFieldInfo field;
		field.sort_key_index = Number(row, 2);
		field.expression = Text(row, 3);
		field.dialect = Text(row, 4);
		field.sort_direction = duckdb::StringUtil::CIEquals(Text(row, 5), "DESC") ? duckdb::OrderType::DESCENDING
		                                                                          : duckdb::OrderType::ASCENDING;
		field.null_order = duckdb::StringUtil::CIEquals(Text(row, 6), "NULLS_FIRST")
		                       ? duckdb::OrderByNullType::NULLS_FIRST
		                       : duckdb::OrderByNullType::NULLS_LAST;
		sort.fields.push_back(std::move(field));
	});
	for (auto &partition : result.partitions) {
		std::sort(partition.fields.begin(), partition.fields.end(),
		          [](const duckdb::DuckLakePartitionFieldInfo &left, const duckdb::DuckLakePartitionFieldInfo &right) {
			          return left.partition_key_index < right.partition_key_index;
		          });
	}
	for (auto &sort : result.sorts) {
		std::sort(sort.fields.begin(), sort.fields.end(),
		          [](const duckdb::DuckLakeSortFieldInfo &left, const duckdb::DuckLakeSortFieldInfo &right) {
			          return left.sort_key_index < right.sort_key_index;
		          });
	}
	return result;
}

} // namespace moraine_duckdb
