#include "metadata_tables.hpp"

#include <algorithm>
#include <atomic>
#include <optional>
#include <string>

#include "duckdb/planner/expression/bound_columnref_expression.hpp"
#include "duckdb/planner/expression/bound_comparison_expression.hpp"
#include "duckdb/planner/expression/bound_conjunction_expression.hpp"
#include "duckdb/planner/expression/bound_operator_expression.hpp"
#include "duckdb/planner/expression/bound_constant_expression.hpp"
#include "duckdb/planner/operator/logical_get.hpp"

#include "duckdb/main/attached_database.hpp"
#include "duckdb/main/database_manager.hpp"

#include "catalog.hpp"
#include "transaction_manager.hpp"

namespace moraine_duckdb {

namespace {

duckdb::optional_ptr<duckdb::TableCatalogEntry>
MetadataScanTableEntry(duckdb::optional_ptr<const duckdb::FunctionData> bind_data) {
	auto &data = bind_data->Cast<MetadataScanBindData>();
	return data.table_entry;
}

// PREPARE can outlive DETACH: compare the old pointer before dereferencing it.
duckdb::Catalog &LiveBoundCatalog(duckdb::ClientContext &context, const MetadataScanBindData &bind_data) {
	auto database =
	    duckdb::DatabaseManager::Get(context).GetDatabase(context, duckdb::Identifier(bind_data.catalog_name));
	if (database && &database->GetCatalog() == bind_data.catalog) {
		return *bind_data.catalog;
	}
	throw duckdb::CatalogException("moraine: database \"%s\" was detached after this statement was bound",
	                               bind_data.catalog_name);
}

struct MetadataScanGlobalState : public duckdb::GlobalTableFunctionState {
	std::unique_ptr<MoraineMetadataCursor, decltype(&moraine_metadata_cursor_free)> cursor {
	    nullptr, moraine_metadata_cursor_free};
	MetadataPageProvider page_provider = nullptr;
	MetadataRows page;
	duckdb::idx_t page_offset = 0;
	// Stable row ordinals shared by scan workers.
	std::atomic<duckdb::idx_t> offset {0};
	duckdb::idx_t row_count = 0;
	// Projected columns in output order; empty for zero-column probes.
	std::vector<duckdb::column_t> column_ids;
	// Operation-owned rows for a deferred, non-streaming scan.
	std::shared_ptr<const MetadataRows> rows;
	idx_t MaxThreads() const override {
		return cursor != nullptr ? 1 : std::max<idx_t>(1, row_count / STANDARD_VECTOR_SIZE);
	}
};

using OwnedMetadataCursor = std::unique_ptr<MoraineMetadataCursor, decltype(&moraine_metadata_cursor_free)>;

OwnedMetadataCursor OpenMetadataCursor(MoraineCatalogHandle *handle, const MetadataTableSpec &spec, uint64_t scope,
                                       uint64_t live_bound, duckdb::ClientContext &context, MoraineTxHandle *staged) {
	MoraineMetadataCursor *cursor = nullptr;
	MoraineError err {};
	auto code = staged == nullptr ? moraine_metadata_cursor_open(handle, spec.table_kind, scope, live_bound, &cursor,
	                                                             moraine_shim_is_interrupted, &context, &err)
	                              : moraine_tx_metadata_cursor_open(staged, spec.table_kind, scope, live_bound, &cursor,
	                                                                moraine_shim_is_interrupted, &context, &err);
	if (code != MORAINE_OK) {
		ThrowMoraineError(err);
	}
	return OwnedMetadataCursor(cursor, moraine_metadata_cursor_free);
}

duckdb::unique_ptr<duckdb::GlobalTableFunctionState> MetadataScanInitGlobal(duckdb::ClientContext &context,
                                                                            duckdb::TableFunctionInitInput &input) {
	auto state = duckdb::make_uniq<MetadataScanGlobalState>();
	state->column_ids = input.column_ids;

	auto &bind_data = input.bind_data->Cast<MetadataScanBindData>();
	if (bind_data.spec == nullptr || bind_data.catalog == nullptr) {
		return state;
	}
	auto &catalog = LiveBoundCatalog(context, bind_data);
	auto catalog_transaction = catalog.GetCatalogTransaction(context);
	auto &transaction = catalog_transaction.transaction->Cast<MoraineTransaction>();
	auto *staged = transaction.StagedTxIfOpen();
	if (bind_data.spec->page_provider != nullptr) {
		auto *handle = moraine_snapshot_read_handle(transaction.Snapshot());
		if (handle == nullptr) {
			handle = catalog.Cast<MoraineCatalog>().Handle();
		}
		auto scope = bind_data.scope.IsValid() ? bind_data.scope.GetIndex() : UINT64_MAX;
		// The snapshot tables read from their floor; every other kind takes
		// the lifecycle bound.
		auto bound = bind_data.snapshot_floor.IsValid() ? bind_data.snapshot_floor
		             : bind_data.live_bound.IsValid()   ? bind_data.live_bound
		                                                : duckdb::optional_idx();
		state->cursor = OpenMetadataCursor(handle, *bind_data.spec, scope,
		                                   bound.IsValid() ? bound.GetIndex() : UINT64_MAX, context, staged);
		if (bind_data.spec->fixed_page_provider != nullptr) {
			state->page = bind_data.spec->fixed_page_provider(handle, moraine_shim_is_interrupted, &context);
		}
		state->page_provider = bind_data.spec->page_provider;
		return state;
	}

	if (bind_data.rows == nullptr) {
		state->rows = MetadataRowsFor(context, catalog, *bind_data.spec);
	}
	auto &materialized = state->rows != nullptr ? state->rows : bind_data.rows;
	state->row_count = materialized == nullptr ? 0 : materialized->size();
	return state;
}

// Filter references use projection order, not table column order.
duckdb::optional_idx ProjectedColumn(const duckdb::LogicalGet &get, duckdb::idx_t column) {
	auto &column_ids = get.GetColumnIds();
	for (duckdb::idx_t i = 0; i < column_ids.size(); i++) {
		if (!column_ids[i].IsVirtualColumn() && column_ids[i].GetPrimaryIndex() == column) {
			return i;
		}
	}
	return duckdb::optional_idx();
}

bool IsColumnRef(const duckdb::Expression &expression, const duckdb::LogicalGet &get, duckdb::idx_t projected) {
	if (expression.GetExpressionClass() != duckdb::ExpressionClass::BOUND_COLUMN_REF) {
		return false;
	}
	auto &column = expression.Cast<duckdb::BoundColumnRefExpression>();
	return column.Binding().table_index == get.table_index && column.Binding().column_index == projected;
}

duckdb::optional_idx ConstantSnapshot(const duckdb::Expression &expression) {
	if (expression.GetExpressionClass() != duckdb::ExpressionClass::BOUND_CONSTANT) {
		return duckdb::optional_idx();
	}
	auto &value = expression.Cast<duckdb::BoundConstantExpression>().GetValue();
	if (value.IsNull() || value.type().id() != duckdb::LogicalTypeId::BIGINT) {
		return duckdb::optional_idx();
	}
	// Reject negatives before conversion to optional_idx's unsigned sentinel.
	auto snapshot = value.GetValue<int64_t>();
	if (snapshot < 0) {
		return duckdb::optional_idx();
	}
	return static_cast<duckdb::idx_t>(snapshot);
}

// A bare IS NULL accepts every live snapshot; UINT64_MAX means absence.
constexpr uint64_t kLiveAtEverySnapshot = UINT64_MAX - 1;

// Recognizes IS NULL or (S < end_snapshot OR end_snapshot IS NULL).
// The core skips ended versions only when this bound reaches the pinned head.
duckdb::optional_idx LiveBoundOf(const duckdb::Expression &filter, const duckdb::LogicalGet &get,
                                 duckdb::idx_t projected) {
	if (filter.GetExpressionType() == duckdb::ExpressionType::OPERATOR_IS_NULL) {
		auto &is_null = filter.Cast<duckdb::BoundOperatorExpression>();
		if (is_null.GetChildren().size() == 1 && IsColumnRef(*is_null.GetChildren()[0], get, projected)) {
			return duckdb::optional_idx(kLiveAtEverySnapshot);
		}
		return duckdb::optional_idx();
	}
	if (filter.GetExpressionClass() != duckdb::ExpressionClass::BOUND_CONJUNCTION) {
		return duckdb::optional_idx();
	}
	auto &disjunction = filter.Cast<duckdb::BoundConjunctionExpression>();
	if (disjunction.GetExpressionType() != duckdb::ExpressionType::CONJUNCTION_OR ||
	    disjunction.GetChildren().size() != 2) {
		return duckdb::optional_idx();
	}

	duckdb::optional_idx bound;
	bool saw_is_null = false;
	for (auto &child : disjunction.GetChildren()) {
		if (child->GetExpressionType() == duckdb::ExpressionType::OPERATOR_IS_NULL) {
			auto &is_null = child->Cast<duckdb::BoundOperatorExpression>();
			if (is_null.GetChildren().size() == 1 && IsColumnRef(*is_null.GetChildren()[0], get, projected)) {
				saw_is_null = true;
			}
			continue;
		}
		auto type = child->GetExpressionType();
		if (type != duckdb::ExpressionType::COMPARE_LESSTHAN && type != duckdb::ExpressionType::COMPARE_GREATERTHAN) {
			continue;
		}
		auto &comparison = child->Cast<duckdb::BoundFunctionExpression>();
		auto &left = duckdb::BoundComparisonExpression::Left(comparison);
		auto &right = duckdb::BoundComparisonExpression::Right(comparison);
		// `S < end_snapshot` either way round; anything else, including the
		// inclusive forms, is left alone.
		auto &constant = type == duckdb::ExpressionType::COMPARE_LESSTHAN ? left : right;
		auto &column = type == duckdb::ExpressionType::COMPARE_LESSTHAN ? right : left;
		if (!IsColumnRef(column, get, projected)) {
			continue;
		}
		if (auto snapshot = ConstantSnapshot(constant); snapshot.IsValid()) {
			bound = snapshot;
		}
	}

	return saw_is_null ? bound : duckdb::optional_idx();
}

// `ducklake_snapshot` and `ducklake_snapshot_changes`, whose first column is
// `snapshot_id`.
bool IsSnapshotTable(const MetadataTableSpec &spec) {
	return spec.table_kind == 0 || spec.table_kind == 1;
}

// Recognizes `snapshot_id > S`, `snapshot_id >= S`, and `snapshot_id = S`,
// either way round, and records the first snapshot the scan must read.
// DuckDB keeps the filter.
void MetadataScanPushdownSnapshotFloor(duckdb::LogicalGet &get, MetadataScanBindData &bind_data,
                                       const duckdb::vector<duckdb::unique_ptr<duckdb::Expression>> &filters) {
	if (!IsSnapshotTable(*bind_data.spec) || bind_data.snapshot_floor.IsValid()) {
		return;
	}
	auto projected = ProjectedColumn(get, 0);
	if (!projected.IsValid()) {
		return;
	}
	for (auto &filter : filters) {
		auto type = filter->GetExpressionType();
		if (type != duckdb::ExpressionType::COMPARE_GREATERTHAN &&
		    type != duckdb::ExpressionType::COMPARE_GREATERTHANOREQUALTO &&
		    type != duckdb::ExpressionType::COMPARE_LESSTHAN &&
		    type != duckdb::ExpressionType::COMPARE_LESSTHANOREQUALTO &&
		    type != duckdb::ExpressionType::COMPARE_EQUAL) {
			continue;
		}
		auto &comparison = filter->Cast<duckdb::BoundFunctionExpression>();
		auto &left = duckdb::BoundComparisonExpression::Left(comparison);
		auto &right = duckdb::BoundComparisonExpression::Right(comparison);
		auto column_left = IsColumnRef(left, get, projected.GetIndex());
		auto column_right = IsColumnRef(right, get, projected.GetIndex());
		if (column_left == column_right) {
			continue;
		}
		// `snapshot_id > S` and `S < snapshot_id` are the same floor; an
		// equality is a floor too, with the filter keeping only that row.
		auto greater = type == duckdb::ExpressionType::COMPARE_GREATERTHAN ||
		               type == duckdb::ExpressionType::COMPARE_GREATERTHANOREQUALTO;
		if (type != duckdb::ExpressionType::COMPARE_EQUAL && column_left != greater) {
			continue;
		}
		auto exclusive =
		    type == duckdb::ExpressionType::COMPARE_GREATERTHAN || type == duckdb::ExpressionType::COMPARE_LESSTHAN;
		auto snapshot = ConstantSnapshot(column_left ? right : left);
		if (!snapshot.IsValid()) {
			continue;
		}
		auto floor = snapshot.GetIndex() + (exclusive ? 1 : 0);
		if (!bind_data.snapshot_floor.IsValid() || floor > bind_data.snapshot_floor.GetIndex()) {
			bind_data.snapshot_floor = duckdb::optional_idx(floor);
		}
	}
}

// Records a lifecycle bound without consuming DuckDB's filter.
void MetadataScanPushdownLiveBound(duckdb::LogicalGet &get, MetadataScanBindData &bind_data,
                                   const duckdb::vector<duckdb::unique_ptr<duckdb::Expression>> &filters) {
	// An end key must exist before end_snapshot_column is meaningful.
	if (!bind_data.spec->live_narrowable || bind_data.spec->end_key_columns.empty() || bind_data.live_bound.IsValid()) {
		return;
	}
	auto projected = ProjectedColumn(get, bind_data.spec->end_snapshot_column);
	if (!projected.IsValid()) {
		return;
	}
	for (auto &filter : filters) {
		if (auto bound = LiveBoundOf(*filter, get, projected.GetIndex()); bound.IsValid()) {
			bind_data.live_bound = bound;
			return;
		}
	}
}

// Narrows to a table-ID equality while leaving every filter for DuckDB to apply.
// Keep filter_pushdown disabled: this scan does not implement TableFilterType.
void MetadataScanPushdownComplexFilter(duckdb::ClientContext &, duckdb::LogicalGet &get,
                                       duckdb::FunctionData *bind_data_p,
                                       duckdb::vector<duckdb::unique_ptr<duckdb::Expression>> &filters) {
	if (bind_data_p == nullptr) {
		return;
	}
	auto &bind_data = bind_data_p->Cast<MetadataScanBindData>();
	if (bind_data.spec == nullptr) {
		return;
	}
	MetadataScanPushdownLiveBound(get, bind_data, filters);
	MetadataScanPushdownSnapshotFloor(get, bind_data, filters);
	if (bind_data.spec->scope_column < 0 || bind_data.scope.IsValid()) {
		return;
	}

	auto projected = ProjectedColumn(get, static_cast<duckdb::idx_t>(bind_data.spec->scope_column));
	if (!projected.IsValid()) {
		return;
	}

	for (auto &filter : filters) {
		if (filter->GetExpressionType() != duckdb::ExpressionType::COMPARE_EQUAL) {
			continue;
		}
		auto &comparison = filter->Cast<duckdb::BoundFunctionExpression>();
		auto &left = duckdb::BoundComparisonExpression::Left(comparison);
		auto &right = duckdb::BoundComparisonExpression::Right(comparison);
		// Either side may hold the column reference.
		const duckdb::Expression *orderings[2][2] = {
		    {&left, &right},
		    {&right, &left},
		};
		for (auto &ordering : orderings) {
			auto *reference = ordering[0];
			auto *constant = ordering[1];
			if (reference->GetExpressionClass() != duckdb::ExpressionClass::BOUND_COLUMN_REF ||
			    constant->GetExpressionClass() != duckdb::ExpressionClass::BOUND_CONSTANT) {
				continue;
			}
			auto &column = reference->Cast<duckdb::BoundColumnRefExpression>();
			if (column.Binding().table_index != get.table_index ||
			    column.Binding().column_index != projected.GetIndex()) {
				continue;
			}
			auto &value = constant->Cast<duckdb::BoundConstantExpression>().GetValue();
			if (value.IsNull() || value.type().id() != duckdb::LogicalTypeId::BIGINT) {
				continue;
			}
			// Reject negatives before conversion to optional_idx's unsigned sentinel.
			auto table_id = value.GetValue<int64_t>();
			if (table_id < 0) {
				continue;
			}
			bind_data.scope = static_cast<duckdb::idx_t>(table_id);
			return;
		}
	}
}

// Emits flat vectors; missing and unsupported virtual columns become NULL.
void EmitMetadataColumn(const MetadataRows &rows, duckdb::idx_t start, duckdb::idx_t count, duckdb::column_t col_id,
                        duckdb::Vector &target) {
	auto &validity = duckdb::FlatVector::ValidityMutable(target);
	auto cell = [&](duckdb::idx_t out_row) -> const duckdb::Value * {
		auto &row = rows[start + out_row];
		if (duckdb::IsVirtualColumn(col_id) || col_id >= row.size() || row[col_id].IsNull()) {
			validity.SetInvalid(out_row);
			return nullptr;
		}
		return &row[col_id];
	};
	switch (target.GetType().id()) {
	case duckdb::LogicalTypeId::BIGINT: {
		auto data = duckdb::FlatVector::GetDataMutable<int64_t>(target);
		for (duckdb::idx_t out_row = 0; out_row < count; out_row++) {
			if (auto *value = cell(out_row)) {
				data[out_row] = value->GetValue<int64_t>();
			}
		}
		return;
	}
	case duckdb::LogicalTypeId::BOOLEAN: {
		auto data = duckdb::FlatVector::GetDataMutable<bool>(target);
		for (duckdb::idx_t out_row = 0; out_row < count; out_row++) {
			if (auto *value = cell(out_row)) {
				data[out_row] = value->GetValue<bool>();
			}
		}
		return;
	}
	case duckdb::LogicalTypeId::VARCHAR: {
		auto data = duckdb::FlatVector::GetDataMutable<duckdb::string_t>(target);
		for (duckdb::idx_t out_row = 0; out_row < count; out_row++) {
			if (auto *value = cell(out_row)) {
				data[out_row] = duckdb::StringVector::AddString(target, duckdb::StringValue::Get(*value));
			}
		}
		return;
	}
	default:
		for (duckdb::idx_t out_row = 0; out_row < count; out_row++) {
			if (auto *value = cell(out_row)) {
				target.SetValue(out_row, *value);
			}
		}
		return;
	}
}

void MetadataScanFunctionImpl(duckdb::ClientContext &context, duckdb::TableFunctionInput &data,
                              duckdb::DataChunk &output) {
	auto &bind_data = data.bind_data->Cast<MetadataScanBindData>();
	auto &state = data.global_state->Cast<MetadataScanGlobalState>();
	if (state.cursor != nullptr) {
		if (state.page_offset == state.page.size()) {
			state.page = state.page_provider(state.cursor.get(), moraine_shim_is_interrupted, &context);
			state.page_offset = 0;
		}
		auto count = std::min<duckdb::idx_t>(STANDARD_VECTOR_SIZE, state.page.size() - state.page_offset);
		auto start = state.offset.fetch_add(count);
		for (duckdb::idx_t column = 0; column < state.column_ids.size(); column++) {
			if (state.column_ids[column] == duckdb::COLUMN_IDENTIFIER_ROW_ID) {
				auto ids = duckdb::FlatVector::GetDataMutable<int64_t>(output.data[column]);
				for (duckdb::idx_t row = 0; row < count; row++) {
					ids[row] = static_cast<int64_t>(start + row);
				}
			} else {
				EmitMetadataColumn(state.page, state.page_offset, count, state.column_ids[column], output.data[column]);
			}
		}
		state.page_offset += count;
		output.SetChildCardinality(count);
		return;
	}

	// A scan that deferred materialization holds its rows on the state;
	// every other one holds them on the bind data.
	auto &materialized = state.rows != nullptr ? state.rows : bind_data.rows;
	if (materialized == nullptr) {
		throw duckdb::InternalException("moraine: metadata scan bound without a materialized row set");
	}
	auto &rows = *materialized;
	auto start = state.offset.fetch_add(STANDARD_VECTOR_SIZE);
	if (start >= rows.size()) {
		output.SetChildCardinality(0);
		return;
	}
	duckdb::idx_t count = std::min<duckdb::idx_t>(STANDARD_VECTOR_SIZE, rows.size() - start);
	for (duckdb::idx_t out_col = 0; out_col < state.column_ids.size(); out_col++) {
		auto col_id = state.column_ids[out_col];
		auto &target = output.data[out_col];
		if (col_id == duckdb::COLUMN_IDENTIFIER_ROW_ID) {
			auto ids = duckdb::FlatVector::GetDataMutable<int64_t>(target);
			for (duckdb::idx_t out_row = 0; out_row < count; out_row++) {
				ids[out_row] = static_cast<int64_t>(start + out_row);
			}
			continue;
		}
		EmitMetadataColumn(rows, start, count, col_id, target);
	}
	output.SetChildCardinality(count);
}

} // namespace

duckdb::unique_ptr<duckdb::FunctionData> MetadataScanBindData::Copy() const {
	auto result = duckdb::make_uniq<MetadataScanBindData>();
	result->rows = rows;
	result->spec = spec;
	result->catalog = catalog;
	result->catalog_name = catalog_name;
	result->scope = scope;
	result->live_bound = live_bound;
	result->snapshot_floor = snapshot_floor;
	result->table_entry = table_entry;
	return result;
}

bool MetadataScanBindData::Equals(const duckdb::FunctionData &other_p) const {
	auto &other = other_p.Cast<MetadataScanBindData>();
	// `spec` and `scope` carry the identity `rows` does elsewhere: a
	// deferred scan has no row set at bind to compare, and two scans of one
	// kind narrowed to different tables are not interchangeable.
	auto same_scope =
	    scope.IsValid() == other.scope.IsValid() && (!scope.IsValid() || scope.GetIndex() == other.scope.GetIndex());
	auto same_live_bound = live_bound.IsValid() == other.live_bound.IsValid() &&
	                       (!live_bound.IsValid() || live_bound.GetIndex() == other.live_bound.GetIndex());
	auto same_floor = snapshot_floor.IsValid() == other.snapshot_floor.IsValid() &&
	                  (!snapshot_floor.IsValid() || snapshot_floor.GetIndex() == other.snapshot_floor.GetIndex());
	return rows == other.rows && spec == other.spec && same_scope && same_live_bound && same_floor &&
	       table_entry.get() == other.table_entry.get();
}

duckdb::TableFunction MetadataScanTableFunction() {
	// No `bind` callback (as in `MoraineScanFunction`, scan.cpp): the caller
	// already produces complete bind data itself.
	duckdb::TableFunction function("moraine_metadata_scan", {}, MetadataScanFunctionImpl, nullptr,
	                               MetadataScanInitGlobal, nullptr);
	// Required for the zero-real-column "virtual column" scan shape the
	// exists-probe query uses (see `MetadataScanGlobalState::column_ids`);
	// real projection pushdown falls out of the same mechanism.
	function.projection_pushdown = true;
	// Reads the equality a narrowable kind scopes its materialization by,
	// without consuming it (`MetadataScanPushdownComplexFilter`).
	// `filter_pushdown` deliberately stays off: it would delete the filter
	// operator and make this scan answerable for every `TableFilterType`.
	function.pushdown_complex_filter = MetadataScanPushdownComplexFilter;
	// Resolves `LogicalGet::GetTable()` so UPDATE/DELETE statements bind
	// against these tables.
	function.get_table_entry = MetadataScanTableEntry;
	return function;
}

MoraineMetadataTableEntry::MoraineMetadataTableEntry(duckdb::Catalog &catalog, duckdb::SchemaCatalogEntry &schema,
                                                     duckdb::CreateTableInfo &info, const MetadataTableSpec &spec,
                                                     MoraineCatalogHandle *handle)
    : duckdb::TableCatalogEntry(catalog, schema, info), spec_(spec), handle_(handle),
      columns_(std::move(info.columns)) {
}

duckdb::unique_ptr<duckdb::BaseStatistics> MoraineMetadataTableEntry::GetStatistics(duckdb::ClientContext &,
                                                                                    duckdb::column_t) {
	throw duckdb::NotImplementedException("moraine: column statistics are not supported yet");
}

std::shared_ptr<const MetadataRows> MetadataRowsFor(duckdb::ClientContext &context, duckdb::Catalog &catalog,
                                                    const MetadataTableSpec &spec) {
	auto catalog_transaction = catalog.GetCatalogTransaction(context);
	auto &transaction = catalog_transaction.transaction->Cast<MoraineTransaction>();
	auto *handle = moraine_snapshot_read_handle(transaction.Snapshot());
	if (handle == nullptr) {
		handle = catalog.Cast<MoraineCatalog>().Handle();
	}
	if (spec.page_provider == nullptr) {
		return std::make_shared<const MetadataRows>(spec.provider(handle, moraine_shim_is_interrupted, &context));
	}
	auto cursor = OpenMetadataCursor(handle, spec, UINT64_MAX, UINT64_MAX, context, transaction.StagedTxIfOpen());
	auto rows = std::make_shared<MetadataRows>();
	if (spec.fixed_page_provider != nullptr) {
		*rows = spec.fixed_page_provider(handle, moraine_shim_is_interrupted, &context);
	}
	while (true) {
		auto page = spec.page_provider(cursor.get(), moraine_shim_is_interrupted, &context);
		if (page.empty()) {
			break;
		}
		rows->insert(rows->end(), std::make_move_iterator(page.begin()), std::make_move_iterator(page.end()));
	}
	return rows;
}

duckdb::TableFunction MoraineMetadataTableEntry::GetScanFunction(duckdb::ClientContext &context,
                                                                 duckdb::unique_ptr<duckdb::FunctionData> &bind_data) {
	auto scan_bind_data = duckdb::make_uniq<MetadataScanBindData>();
	scan_bind_data->spec = &spec_;
	scan_bind_data->catalog = &ParentCatalog();
	scan_bind_data->catalog_name = ParentCatalog().GetName().GetIdentifierName();
	// A narrowable kind is left unmaterialized for `InitGlobal`: the filter
	// deciding how much of it to build has not been pushed down yet.
	if (spec_.page_provider == nullptr && spec_.scope_column < 0 && !spec_.live_narrowable) {
		scan_bind_data->rows = MetadataRowsFor(context, ParentCatalog(), spec_);
	}
	scan_bind_data->table_entry = this;
	bind_data = std::move(scan_bind_data);
	return MetadataScanTableFunction();
}

duckdb::TableStorageInfo MoraineMetadataTableEntry::GetStorageInfo(duckdb::ClientContext &) {
	return duckdb::TableStorageInfo();
}

void PopulateMetadataTables(duckdb::Catalog &catalog, duckdb::SchemaCatalogEntry &schema, MoraineCatalogHandle *handle,
                            duckdb::case_insensitive_map_t<duckdb::unique_ptr<duckdb::CatalogEntry>> &tables) {
	// The attach pinned the shape; the entries registered below carry that
	// one choice for its life.
	for (auto &spec : MoraineMetadataTableSpecs(catalog.Cast<MoraineCatalog>().ServesExtendedCatalog())) {
		duckdb::CreateTableInfo info(schema, spec.name);
		duckdb::idx_t column_index = 0;
		for (auto &col : spec.columns) {
			info.columns.AddColumn(duckdb::ColumnDefinition(col.name, MapColumnType(col.ducklake_type)));
			if (col.not_null) {
				info.constraints.push_back(duckdb::make_uniq_base<duckdb::Constraint, duckdb::NotNullConstraint>(
				    duckdb::LogicalIndex(column_index)));
			}
			column_index++;
		}
		tables.emplace(spec.name, duckdb::make_uniq<MoraineMetadataTableEntry>(catalog, schema, info, spec, handle));
	}
}

} // namespace moraine_duckdb
