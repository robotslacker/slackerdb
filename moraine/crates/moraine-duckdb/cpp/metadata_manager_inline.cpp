#include "metadata_manager.hpp"

#include "catalog.hpp"
#include "inline_tables.hpp"
#include "owned_array.hpp"
#include "transaction_manager.hpp"

#include "storage/ducklake_catalog.hpp"
#include "storage/ducklake_transaction.hpp"
#include "duckdb/common/types/column/column_data_collection.hpp"
#include "duckdb/parser/expression/cast_expression.hpp"
#include "duckdb/parser/expression/columnref_expression.hpp"
#include "duckdb/parser/parser.hpp"

namespace moraine_duckdb {

duckdb::unique_ptr<duckdb::QueryResult>
MoraineMetadataManager::ReadInlineRows(int32_t scan_kind, uint64_t start, uint64_t snapshot,
                                       const duckdb::Identifier &table_name,
                                       const duckdb::vector<duckdb::string> &columns) {
	RecordDrivingContext();
	auto &context = *transaction.GetConnection().context;
	duckdb::unique_ptr<duckdb::QueryResult> result;
	// Parallel change-feed readers share the metadata connection and its catalog caches.
	context.RunFunctionInTransaction([&]() {
		auto &lake = transaction.GetCatalog();
		auto &catalog = ResolveMoraineCatalog(context, lake.MetadataDatabaseName());
		auto &metadata_transaction = catalog.GetCatalogTransaction(context).transaction->Cast<MoraineTransaction>();
		auto &entry = duckdb::Catalog::GetEntry<duckdb::TableCatalogEntry>(
		    context, duckdb::QualifiedName(duckdb::Identifier(lake.MetadataDatabaseName()),
		                                   duckdb::Identifier(lake.MetadataSchemaName()), table_name));
		auto *inline_table = dynamic_cast<MoraineInlineDataTableEntry *>(&entry);
		if (!inline_table) {
			throw duckdb::InvalidInputException("moraine: %s is not an inline data table", table_name);
		}
		duckdb::vector<duckdb::column_t> column_ids;
		duckdb::vector<duckdb::LogicalType> types;
		duckdb::vector<duckdb::Identifier> names;
		for (const auto &column : columns) {
			auto expressions = duckdb::Parser::GetBuiltinParser().ParseExpressionList(column);
			if (expressions.size() != 1) {
				throw duckdb::InvalidInputException("moraine: invalid inline projection %s", column);
			}
			const auto *expression = expressions[0].get();
			duckdb::optional<duckdb::LogicalType> cast_type;
			if (expression->GetExpressionClass() == duckdb::ExpressionClass::CAST) {
				auto &cast = expression->Cast<duckdb::CastExpression>();
				cast_type = duckdb::TransformStringToLogicalType(cast.TargetType().ToString(), context);
				expression = &cast.Child();
			}
			if (expression->GetExpressionClass() != duckdb::ExpressionClass::COLUMN_REF ||
			    expression->Cast<duckdb::ColumnRefExpression>().IsQualified()) {
				throw duckdb::InvalidInputException("moraine: invalid inline column %s", column);
			}
			auto name = expression->Cast<duckdb::ColumnRefExpression>().GetColumnName();
			auto index = inline_table->GetColumns().GetColumnIndex(name);
			column_ids.push_back(index.index);
			types.push_back(cast_type ? *cast_type : inline_table->GetColumns().GetColumn(index).Type());
			names.emplace_back("col" + std::to_string(names.size() + 1));
		}
		auto rows = inline_table->ReadProjectedRows(context, metadata_transaction.ReadHandle(), scan_kind, snapshot,
		                                            start, column_ids, types);
		result = duckdb::make_uniq<duckdb::QueryResult>(duckdb::StatementType::SELECT_STATEMENT,
		                                                duckdb::StatementProperties(), std::move(names),
		                                                std::move(rows), context.GetClientProperties());
	});
	return result;
}

duckdb::unique_ptr<duckdb::QueryResult>
MoraineMetadataManager::ReadInlinedData(duckdb::DuckLakeSnapshot snapshot, const duckdb::Identifier &table_name,
                                        const duckdb::vector<duckdb::string> &columns) {
	return ReadInlineRows(0, 0, snapshot.snapshot_id, table_name, columns);
}

duckdb::unique_ptr<duckdb::QueryResult>
MoraineMetadataManager::ReadInlinedDataInsertions(duckdb::DuckLakeSnapshot start, duckdb::DuckLakeSnapshot snapshot,
                                                  const duckdb::Identifier &table_name,
                                                  const duckdb::vector<duckdb::string> &columns) {
	return ReadInlineRows(1, start.snapshot_id, snapshot.snapshot_id, table_name, columns);
}

duckdb::unique_ptr<duckdb::QueryResult>
MoraineMetadataManager::ReadInlinedDataDeletions(duckdb::DuckLakeSnapshot start, duckdb::DuckLakeSnapshot snapshot,
                                                 const duckdb::Identifier &table_name,
                                                 const duckdb::vector<duckdb::string> &columns) {
	return ReadInlineRows(2, start.snapshot_id, snapshot.snapshot_id, table_name, columns);
}

duckdb::map<duckdb::idx_t, duckdb::map<duckdb::idx_t, duckdb::idx_t>>
MoraineMetadataManager::FileDeletionRows(duckdb::TableIndex table_id, duckdb::idx_t start, duckdb::idx_t end,
                                         bool include_local_changes) {
	duckdb::map<duckdb::idx_t, duckdb::map<duckdb::idx_t, duckdb::idx_t>> result;
	if (include_local_changes && transaction.InlinedFileDeletionsFlushed(table_id)) {
		return result;
	}
	RecordDrivingContext();
	auto &context = *transaction.GetConnection().context;
	auto &catalog = ResolveMoraineCatalog(context, transaction.GetCatalog().MetadataDatabaseName());
	auto &metadata_transaction = catalog.GetCatalogTransaction(context).transaction->Cast<MoraineTransaction>();
	OwnedArray<MoraineInlineFileDeleteRow> rows(moraine_inline_file_deletes_free);
	MoraineError error {};
	if (moraine_inline_file_deletes_in_range(metadata_transaction.ReadHandle(), table_id.index, start, end,
	                                         rows.OutItems(), rows.OutLen(), moraine_shim_is_interrupted, &context,
	                                         &error) != MORAINE_OK) {
		ThrowMoraineError(error);
	}
	for (const auto &row : rows) {
		result[row.file_id].emplace(row.row_id, row.begin_snapshot);
	}
	return result;
}

} // namespace moraine_duckdb
