#include "metadata_manager.hpp"

#include "catalog.hpp"
#include "transaction_manager.hpp"

#include "functions/ducklake_table_functions.hpp"
#include "storage/ducklake_catalog.hpp"
#include "storage/ducklake_transaction.hpp"
#include "duckdb/planner/tableref/bound_at_clause.hpp"

namespace moraine_duckdb {

duckdb::unique_ptr<duckdb::DuckLakeSnapshot> MoraineMetadataManager::GetSnapshot(duckdb::BoundAtClause &at_clause,
                                                                                 duckdb::SnapshotBound bound,
                                                                                 duckdb::idx_t newest_snapshot_id) {
	RecordDrivingContext();
	auto &context = *transaction.GetConnection().context;
	const auto &unit = at_clause.Unit();
	const auto &value = at_clause.GetValue();
	duckdb::DuckLakeTableFunctionUtil::VerifySnapshotIdentifier(value);
	int32_t kind = 0;
	uint64_t version = 0;
	int64_t timestamp_micros = 0;
	if (unit == "version") {
		version = ResolveSnapshotVersion(value);
	} else if (unit == "timestamp") {
		kind = bound == duckdb::SnapshotBound::LOWER_BOUND ? 2 : 1;
		auto timestamp = value.CastAs(context, duckdb::LogicalType::TIMESTAMP_TZ).GetValue<duckdb::timestamp_tz_t>();
		if (timestamp > duckdb::timestamp_tz_t(duckdb::Timestamp::GetCurrentTimestamp())) {
			throw duckdb::InvalidInputException("Cannot time travel to a future timestamp: %s", value.ToString());
		}
		timestamp_micros = timestamp.value;
	} else {
		throw duckdb::InvalidInputException("Unsupported AT clause unit - %s", unit);
	}

	auto &catalog = ResolveMoraineCatalog(context, transaction.GetCatalog().MetadataDatabaseName());
	auto &metadata_transaction = catalog.GetCatalogTransaction(context).transaction->Cast<MoraineTransaction>();
	auto *staged = metadata_transaction.StagedTxIfOpen();
	MoraineMetadataCursor *cursor = nullptr;
	MoraineError error {};
	const auto &spec = MetadataSpec("ducklake_snapshot");
	auto code = staged ? moraine_tx_metadata_cursor_open(staged, spec.table_kind, kEveryVersion, version, &cursor,
	                                                     moraine_shim_is_interrupted, &context, &error)
	                   : moraine_metadata_cursor_open(metadata_transaction.ReadHandle(), spec.table_kind, kEveryVersion,
	                                                  version, &cursor, moraine_shim_is_interrupted, &context, &error);
	if (code != MORAINE_OK) {
		ThrowMoraineError(error);
	}
	std::unique_ptr<MoraineMetadataCursor, decltype(&moraine_metadata_cursor_free)> owned_cursor(
	    cursor, moraine_metadata_cursor_free);
	MoraineSnapshotRow *rows = nullptr;
	size_t count = 0;
	if (moraine_metadata_cursor_select_snapshot(cursor, kind, version, timestamp_micros, newest_snapshot_id, &rows,
	                                            &count, moraine_shim_is_interrupted, &context, &error) != MORAINE_OK) {
		ThrowMoraineError(error);
	}
	auto free_rows = [count](MoraineSnapshotRow *items) {
		moraine_dump_snapshots_free(items, count);
	};
	std::unique_ptr<MoraineSnapshotRow, decltype(free_rows)> owned_rows(rows, free_rows);
	if (count == 1) {
		return duckdb::make_uniq<duckdb::DuckLakeSnapshot>(rows[0].snapshot_id, rows[0].schema_version,
		                                                   rows[0].next_catalog_id, rows[0].next_file_id);
	}
	if (kind == 2) {
		duckdb::BoundAtClause newest(duckdb::Identifier("version"), duckdb::Value::UBIGINT(newest_snapshot_id));
		auto snapshot = GetSnapshot(newest, bound, newest_snapshot_id);
		snapshot->snapshot_id++;
		return snapshot;
	}
	throw duckdb::InvalidInputException("No snapshot found at %s %s",
	                                    duckdb::StringUtil::Lower(unit.GetIdentifierName()), value.ToString());
}

} // namespace moraine_duckdb
