#include "metadata_bucket_filters.hpp"

#include "storage/ducklake_partition_data.hpp"
#include "storage/ducklake_table_entry.hpp"
#include "storage/ducklake_transaction.hpp"
#include "duckdb/execution/expression_executor.hpp"
#include "duckdb/planner/expression/bound_comparison_expression.hpp"
#include "duckdb/planner/expression/bound_conjunction_expression.hpp"
#include "duckdb/planner/expression/bound_constant_expression.hpp"
#include "duckdb/planner/expression/bound_function_expression.hpp"
#include "duckdb/planner/expression/bound_operator_expression.hpp"

namespace moraine_duckdb {
namespace {

// Equality can span buckets for NaNs and nested signed zeros.
static bool EqualsValuesInOtherBuckets(const duckdb::Value &value, bool nested) {
	if (value.IsNull()) {
		return false;
	}
	switch (value.type().InternalType()) {
	case duckdb::PhysicalType::FLOAT:
	case duckdb::PhysicalType::DOUBLE: {
		auto number = value.GetValue<double>();
		return duckdb::Value::IsNan(number) || (nested && number == 0);
	}
	case duckdb::PhysicalType::STRUCT:
		for (auto &child : duckdb::StructValue::GetChildren(value)) {
			if (EqualsValuesInOtherBuckets(child, true)) {
				return true;
			}
		}
		return false;
	case duckdb::PhysicalType::LIST:
		for (auto &child : duckdb::ListValue::GetChildren(value)) {
			if (EqualsValuesInOtherBuckets(child, true)) {
				return true;
			}
		}
		return false;
	default:
		return false;
	}
}

static duckdb::optional_idx FoldBucketValue(duckdb::ClientContext &context, const duckdb::Value &constant,
                                            const duckdb::LogicalType &col_type, duckdb::idx_t bucket_count,
                                            duckdb::string &out_partition_value) {
	if (constant.IsNull()) {
		return duckdb::optional_idx();
	}
	auto cast = constant.DefaultTryCastAs(col_type);
	if (!cast || EqualsValuesInOtherBuckets(*cast, false)) {
		return duckdb::optional_idx();
	}
	auto const_expr = duckdb::make_uniq<duckdb::BoundConstantExpression>(std::move(*cast));
	auto bucket_expr =
	    duckdb::DuckLakePartitionUtils::ApplyBucketTransform(context, std::move(const_expr), bucket_count);
	duckdb::Value result;
	if (!duckdb::ExpressionExecutor::TryEvaluateScalar(context, *bucket_expr, result)) {
		return duckdb::optional_idx();
	}
	if (result.IsNull()) {
		return duckdb::optional_idx();
	}
	out_partition_value = result.ToString();
	return duckdb::optional_idx(1);
}

static bool CollectBucketEqualityValues(duckdb::ClientContext &context, const duckdb::Expression &expr,
                                        const duckdb::LogicalType &col_type, duckdb::idx_t bucket_count,
                                        duckdb::vector<duckdb::string> &out) {
	if (duckdb::BoundComparisonExpression::IsComparison(expr)) {
		duckdb::ExpressionType comparison_type;
		auto constant_expr = duckdb::ExpressionFilter::TryGetColumnConstantComparison(
		    expr.Cast<duckdb::BoundFunctionExpression>(), comparison_type);
		if (!constant_expr || comparison_type != duckdb::ExpressionType::COMPARE_EQUAL) {
			return false;
		}
		duckdb::string partition_value;
		if (!FoldBucketValue(context, constant_expr->GetValue(), col_type, bucket_count, partition_value).IsValid()) {
			return false;
		}
		out.push_back(std::move(partition_value));
		return true;
	}
	switch (expr.GetExpressionClass()) {
	case duckdb::ExpressionClass::BOUND_OPERATOR: {
		if (expr.GetExpressionType() != duckdb::ExpressionType::COMPARE_IN) {
			return false;
		}
		auto &op_expr = expr.Cast<duckdb::BoundOperatorExpression>();
		if (op_expr.GetChildren().size() < 2 ||
		    !duckdb::ExpressionFilter::IsSimpleFilterColumnRef(*op_expr.GetChildren()[0])) {
			return false;
		}
		duckdb::vector<duckdb::string> partition_values;
		for (duckdb::idx_t i = 1; i < op_expr.GetChildren().size(); i++) {
			auto &child = *op_expr.GetChildren()[i];
			if (child.GetExpressionClass() != duckdb::ExpressionClass::BOUND_CONSTANT) {
				return false;
			}
			auto &constant = child.Cast<duckdb::BoundConstantExpression>().GetValue();
			if (constant.IsNull()) {
				continue;
			}
			duckdb::string partition_value;
			if (!FoldBucketValue(context, constant, col_type, bucket_count, partition_value).IsValid()) {
				return false;
			}
			partition_values.push_back(std::move(partition_value));
		}
		if (partition_values.empty()) {
			return false;
		}
		out.insert(out.end(), partition_values.begin(), partition_values.end());
		return true;
	}
	case duckdb::ExpressionClass::BOUND_CONJUNCTION: {
		if (expr.GetExpressionType() != duckdb::ExpressionType::CONJUNCTION_AND) {
			return false;
		}
		auto &conjunction = expr.Cast<duckdb::BoundConjunctionExpression>();
		for (auto &child : conjunction.GetChildren()) {
			CollectBucketEqualityValues(context, *child, col_type, bucket_count, out);
		}
		return !out.empty();
	}
	case duckdb::ExpressionClass::BOUND_FUNCTION: {
		auto optional_child = duckdb::ExpressionFilter::GetOptionalFilterChild(expr);
		return optional_child && CollectBucketEqualityValues(context, *optional_child, col_type, bucket_count, out);
	}
	default:
		return false;
	}
}

} // namespace

MetadataBucketFilters::MetadataBucketFilters(duckdb::ClientContext &context, duckdb::DuckLakeTableEntry &table,
                                             const duckdb::FilterPushdownInfo *filters) {
	auto partition = table.GetPartitionData();
	if (!filters || !partition || duckdb::DuckLakeTransaction::IsTransactionLocal(partition->partition_id)) {
		return;
	}
	partition_id = partition->partition_id;
	for (const auto &field : partition->fields) {
		auto column = filters->column_filters.find(field.field_id.index);
		if (field.transform.type != duckdb::DuckLakeTransformType::BUCKET || column == filters->column_filters.end()) {
			continue;
		}
		const auto &filter = column->second;
		if (!filter.table_filter || !filter.table_filter->expr) {
			continue;
		}
		duckdb::vector<duckdb::string> values;
		if (CollectBucketEqualityValues(context, *filter.table_filter->expr, filter.column_type,
		                                field.transform.bucket_count, values)) {
			buckets[field.partition_key_index].insert(values.begin(), values.end());
		}
	}
}

bool MetadataBucketFilters::Empty() const {
	return buckets.empty();
}

bool MetadataBucketFilters::Matches(duckdb::optional_idx partition,
                                    const duckdb::map<duckdb::idx_t, duckdb::Value> &values) const {
	if (!partition.IsValid() || !partition_id.IsValid() || partition.GetIndex() != partition_id.GetIndex()) {
		return true;
	}
	for (const auto &bucket : buckets) {
		auto value = values.find(bucket.first);
		// A missing partition value cannot prove a file is outside the filter.
		if (value != values.end() && !value->second.IsNull() &&
		    bucket.second.count(value->second.GetValue<duckdb::string>()) == 0) {
			return false;
		}
	}
	return true;
}

} // namespace moraine_duckdb
