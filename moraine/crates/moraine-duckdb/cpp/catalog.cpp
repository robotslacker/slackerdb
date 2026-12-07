#include "catalog.hpp"
#include "fault.hpp"

#include "storage/ducklake_transaction.hpp"
#include "index_cache.hpp"

#include "inline_tables.hpp"
#include "settings.hpp"
#include "metadata_manager.hpp"
#include "metadata_tables.hpp"
#include "owned_array.hpp"
#include "scan.hpp"
#include "s3_secret.hpp"
#include "transaction_manager.hpp"

#include "duckdb/planner/operator/logical_delete.hpp"
#include "duckdb/planner/operator/logical_insert.hpp"
#include "duckdb/planner/operator/logical_update.hpp"

#include "duckdb/catalog/catalog_transaction.hpp"
#include "duckdb/logging/logger.hpp"
#include "duckdb/main/database_manager.hpp"
#include "duckdb/storage/buffer_manager.hpp"
#include "duckdb/common/string_util.hpp"
#include "duckdb/main/secret/secret.hpp"
#include "duckdb/main/secret/secret_manager.hpp"

#include <cctype>
#include <cstdlib>
#include <unordered_map>
#include <vector>

namespace moraine_duckdb {

// What DuckDB compares to decide whether a cached plan still describes
// this catalog. The index path answers first: it resolves the DuckLake
// metadata connection's transaction rather than this context's. Failing
// that, the transaction's pinned store revision stands in, which advances
// with every commit. A transaction holding staged writes sees a catalog
// that revision does not describe — the rule `ReadHandle` applies — and a
// manifest-following reader pins no revision at all; both report nothing.
duckdb::optional_idx MoraineCatalog::GetCatalogVersion(duckdb::ClientContext &context) {
	auto indexed = IndexCatalogVersion(context, *this);
	if (indexed.IsValid()) {
		return indexed;
	}
	auto catalog_transaction = GetCatalogTransaction(context);
	if (!catalog_transaction.transaction) {
		return {};
	}
	auto &transaction = catalog_transaction.transaction->Cast<MoraineTransaction>();
	if (transaction.StagedTxIfOpen()) {
		return {};
	}
	uint64_t revision = 0;
	if (!moraine_snapshot_read_revision(transaction.Snapshot(), &revision)) {
		return {};
	}
	return duckdb::optional_idx(revision);
}

// Reconstructs a column's DuckDB `LogicalType` from a table's flat,
// position-ordered `ducklake_column` rows, folding nested children (linked
// by `parent_column`) into `LIST`/`STRUCT`/`MAP`. `by_id` maps each column's
// field id to its row; `children_of` maps a parent id to its child ids in
// column order. Scalars go through `MapColumnType`.
duckdb::LogicalType BuildColumnType(const MoraineColumnDesc &column,
                                    const std::unordered_map<uint64_t, const MoraineColumnDesc *> &by_id,
                                    const std::unordered_map<uint64_t, std::vector<uint64_t>> &children_of) {
	auto child_ids = children_of.find(column.id);
	auto children = child_ids == children_of.end() ? std::vector<uint64_t> {} : child_ids->second;

	if (duckdb::StringUtil::CIEquals(column.sql_type, "list")) {
		if (children.size() != 1) {
			throw duckdb::InternalException("moraine: LIST column \"%s\" must have exactly one child", column.name);
		}
		auto &element = *by_id.at(children[0]);
		return duckdb::LogicalType::LIST(BuildColumnType(element, by_id, children_of));
	}
	if (duckdb::StringUtil::CIEquals(column.sql_type, "struct")) {
		duckdb::child_list_t<duckdb::LogicalType> fields;
		fields.reserve(children.size());
		for (auto child_id : children) {
			auto &field = *by_id.at(child_id);
			fields.emplace_back(field.name, BuildColumnType(field, by_id, children_of));
		}
		return duckdb::LogicalType::STRUCT(std::move(fields));
	}
	if (duckdb::StringUtil::CIEquals(column.sql_type, "map")) {
		if (children.size() != 2) {
			throw duckdb::InternalException("moraine: MAP column \"%s\" must have a key and value child", column.name);
		}
		auto &key = *by_id.at(children[0]);
		auto &value = *by_id.at(children[1]);
		return duckdb::LogicalType::MAP(BuildColumnType(key, by_id, children_of),
		                                BuildColumnType(value, by_id, children_of));
	}
	return MapColumnType(column.sql_type);
}

namespace {

std::string ToUpperAscii(const std::string &s) {
	std::string result = s;
	for (auto &c : result) {
		c = static_cast<char>(std::toupper(static_cast<unsigned char>(c)));
	}
	return result;
}

} // namespace

MoraineCatalog &ResolveMoraineCatalog(duckdb::ClientContext &context, const std::string &catalog_name) {
	// The name DuckLake gives its metadata catalog when the attach does
	// not name one itself.
	const std::string metadata_prefix = "__ducklake_metadata_";

	auto as_moraine = [&](const std::string &name) -> MoraineCatalog * {
		auto catalog = duckdb::Catalog::GetCatalogEntry(context, duckdb::Identifier(name));
		if (catalog && catalog->GetCatalogType() == "moraine") {
			return &catalog->Cast<MoraineCatalog>();
		}
		return nullptr;
	};
	// The metadata catalog's own name.
	if (auto *catalog = as_moraine(catalog_name)) {
		return *catalog;
	}
	// The lake name, under DuckLake's default metadata naming.
	if (auto *catalog = as_moraine(metadata_prefix + catalog_name)) {
		return *catalog;
	}
	// A lake attached with `METADATA_CATALOG` named its metadata catalog
	// itself, so no name derivation finds it. Match on path instead.
	auto named = duckdb::Catalog::GetCatalogEntry(context, duckdb::Identifier(catalog_name));
	if (named) {
		auto lake_path = named->GetDBPath();
		for (auto &attached : duckdb::DatabaseManager::Get(context).GetDatabases(context)) {
			auto &candidate = attached->GetCatalog();
			if (candidate.GetCatalogType() != "moraine") {
				continue;
			}
			auto store_path = candidate.Cast<MoraineCatalog>().StorePath();
			if (!store_path.empty() && duckdb::StringUtil::EndsWith(lake_path, store_path)) {
				return candidate.Cast<MoraineCatalog>();
			}
		}
	}
	throw duckdb::InvalidInputException(
	    "\"%s\" is not a moraine-backed lake; pass the DuckLake lake name, or the name of its "
	    "metadata catalog (\"%s<lake>\" by default, or whatever METADATA_CATALOG named it)",
	    catalog_name, metadata_prefix);
}

MoraineCatalog &ResolveMoraineCatalog(duckdb::ClientContext &context, const duckdb::Identifier &catalog_name) {
	return ResolveMoraineCatalog(context, catalog_name.GetIdentifierName());
}

extern "C" bool moraine_shim_is_interrupted(void *client_context) {
	auto &context = *static_cast<duckdb::ClientContext *>(client_context);
	if (context.IsInterrupted()) {
		return true;
	}
	// A commit reaches this catalog on the metadata connection DuckLake
	// creates for its own use, never on the one the caller holds, so that
	// context's own flag is one nobody can set. The metadata manager records
	// the caller driving it; interrupting the caller has to reach this far or
	// a stalled commit cannot be cancelled at all.
	auto parent_state = context.registered_state->Get<ParentContextState>(ParentContextState::KEY);
	auto parent = parent_state ? parent_state->parent.lock() : nullptr;
	if (parent && parent->IsInterrupted()) {
		return true;
	}
	auto stall = TakeMoraineReadStall(parent ? *parent : context);
	if (stall) {
		moraine_fault_stall_next_read(stall);
	}
	return false;
}

namespace {

// The log type moraine's records carry in `duckdb_logs`. Under DuckDB's
// default LEVEL_ONLY mode the type is not filtered on, so no registration
// is needed for the records to appear.
constexpr const char *MORAINE_LOG_TYPE = "moraine";

// Writes one record through `logger`, dropping it on any failure: crossing
// back into C++ from Rust, an escaping exception would unwind through the
// ABI, and diagnostics are never worth that.
void WriteThroughLogger(duckdb::Logger &logger, int32_t level, const char *message) noexcept {
	try {
		auto log_level = static_cast<duckdb::LogLevel>(level);
		if (logger.ShouldLog(MORAINE_LOG_TYPE, log_level)) {
			logger.WriteLog(MORAINE_LOG_TYPE, log_level, message);
			// The in-memory log storage buffers a full vector before a
			// record reaches `duckdb_logs`. Diagnostics arrive a few per
			// minute, so an unflushed record is a lost one.
			logger.Flush();
		}
	} catch (...) {
	}
}

void WriteMoraineLogRecord(void *ctx, int32_t level, const char *message) {
	try {
		auto &context = *static_cast<duckdb::ClientContext *>(ctx);
		WriteThroughLogger(duckdb::Logger::Get(context), level, message);
	} catch (...) {
	}
}

void WriteMoraineLogRecordToDatabase(void *ctx, int32_t level, const char *message) {
	try {
		auto &db = *static_cast<duckdb::DatabaseInstance *>(ctx);
		WriteThroughLogger(duckdb::Logger::Get(db), level, message);
	} catch (...) {
	}
}

} // namespace

void DrainMoraineLogs(duckdb::ClientContext &context) noexcept {
	moraine_drain_logs(WriteMoraineLogRecord, &context);
}

void DrainMoraineLogs(duckdb::DatabaseInstance &db) noexcept {
	moraine_drain_logs(WriteMoraineLogRecordToDatabase, &db);
}

void WriteMoraineLog(duckdb::DatabaseInstance &db, duckdb::LogLevel level, const std::string &message) noexcept {
	try {
		WriteThroughLogger(duckdb::Logger::Get(db), static_cast<int32_t>(level), message.c_str());
	} catch (...) {
	}
}

void ThrowMoraineError(MoraineError &err) {
	std::string message = err.message ? std::string(err.message) : std::string("moraine: unknown error");
	int32_t code = err.code;
	if (err.message != nullptr) {
		moraine_error_free(err.message);
		err.message = nullptr;
	}
	switch (code) {
	case MORAINE_NOT_FOUND:
	case MORAINE_ALREADY_EXISTS:
	case MORAINE_CONSTRAINT:
	case MORAINE_SNAPSHOT_EXPIRED:
		throw duckdb::CatalogException(message);
	case MORAINE_COMMIT_CONFLICT:
	case MORAINE_RETRY_EXHAUSTED:
		throw duckdb::TransactionException(message);
	case MORAINE_INVALID_ARGUMENT:
		throw duckdb::InvalidInputException(message);
	case MORAINE_UNSUPPORTED:
		throw duckdb::NotImplementedException(message);
	case MORAINE_INTERRUPTED:
		throw duckdb::InterruptException();
	case MORAINE_COMMIT_OUTCOME_UNKNOWN:
		throw duckdb::IOException(duckdb::unordered_map<duckdb::string, duckdb::string> {{"commit_outcome", "unknown"}},
		                          message);
	case MORAINE_CORRUPTION:
	case MORAINE_STORE:
	case MORAINE_FENCED:
	case MORAINE_MIGRATION:
	// An attach that lost the store-creation race. Grouped here rather than
	// with the transaction codes on purpose: the remedy is to attach again,
	// and re-driving a commit would answer a race that predates any
	// transaction.
	case MORAINE_OPEN_RACED:
		throw duckdb::IOException(message);
	case MORAINE_INTERNAL:
	default:
		throw duckdb::InternalException(message);
	}
}

void ThrowMigrationRefusal(MoraineError &err, const std::string &path) {
	std::string message = err.message ? std::string(err.message) : std::string("moraine: unknown error");
	if (err.message != nullptr) {
		moraine_error_free(err.message);
		err.message = nullptr;
	}
	// `moraine_migrate` takes a store path precisely because the stores it
	// repairs are the ones no ATTACH will open, so the refusal and the
	// remedy are reachable from the same session and the same binary.
	throw duckdb::IOException("%s. Its SQL surface is moraine_migrate: SELECT * FROM moraine_migrate('%s')", message,
	                          path);
}

duckdb::LogicalType MapColumnType(const std::string &ducklake_type) {
	std::string upper = ToUpperAscii(ducklake_type);

	if (upper.rfind("DECIMAL(", 0) == 0 && upper.back() == ')') {
		auto inner = upper.substr(8, upper.size() - 9);
		auto comma = inner.find(',');
		if (comma != std::string::npos) {
			auto width_str = inner.substr(0, comma);
			auto scale_str = inner.substr(comma + 1);
			try {
				auto width = std::stoi(width_str);
				auto scale = std::stoi(scale_str);
				if (width > 0 && width <= 38 && scale >= 0 && scale <= width) {
					return duckdb::LogicalType::DECIMAL(static_cast<uint8_t>(width), static_cast<uint8_t>(scale));
				}
			} catch (const std::exception &) {
				// falls through to NotImplementedException below
			}
		}
		throw duckdb::NotImplementedException("moraine: unsupported DuckLake column type \"%s\"", ducklake_type);
	}

	// Accepts two vocabularies: DuckDB SQL type names (e.g. "BIGINT") and
	// DuckLake's own lowercase names (e.g. "int64", uppercased above).
	// `DuckLakeColumnType` (metadata_tables.cpp) is its inverse.
	if (upper == "BIGINT" || upper == "INT64") {
		return duckdb::LogicalType::BIGINT;
	} else if (upper == "INTEGER" || upper == "INT32") {
		return duckdb::LogicalType::INTEGER;
	} else if (upper == "SMALLINT" || upper == "INT16") {
		return duckdb::LogicalType::SMALLINT;
	} else if (upper == "TINYINT" || upper == "INT8") {
		return duckdb::LogicalType::TINYINT;
	} else if (upper == "UBIGINT" || upper == "UINT64") {
		return duckdb::LogicalType::UBIGINT;
	} else if (upper == "UINTEGER" || upper == "UINT32") {
		return duckdb::LogicalType::UINTEGER;
	} else if (upper == "USMALLINT" || upper == "UINT16") {
		return duckdb::LogicalType::USMALLINT;
	} else if (upper == "UTINYINT" || upper == "UINT8") {
		return duckdb::LogicalType::UTINYINT;
	} else if (upper == "DOUBLE" || upper == "FLOAT64") {
		return duckdb::LogicalType::DOUBLE;
	} else if (upper == "FLOAT" || upper == "FLOAT32") {
		return duckdb::LogicalType::FLOAT;
	} else if (upper == "REAL") {
		return duckdb::LogicalType::FLOAT;
	} else if (upper == "VARCHAR") {
		return duckdb::LogicalType::VARCHAR;
	} else if (upper == "TEXT") {
		return duckdb::LogicalType::VARCHAR;
	} else if (upper == "JSON") {
		// DuckLake's `json`: VARCHAR carrying a `JSON` alias, matched on the
		// alias (not the id) by `DuckLakeColumnType`'s inverse.
		return duckdb::LogicalType::JSON();
	} else if (upper == "VARIANT") {
		return duckdb::LogicalType::VARIANT();
	} else if (upper == "GEOMETRY") {
		// Requires the `spatial` extension at runtime for geometry values; the
		// type itself, and its Arrow inline encoding, resolve without it.
		return duckdb::LogicalType::GEOMETRY();
	} else if (upper == "BOOLEAN") {
		return duckdb::LogicalType::BOOLEAN;
	} else if (upper == "DATE") {
		return duckdb::LogicalType::DATE;
	} else if (upper == "TIMESTAMP" || upper == "TIMESTAMP_US") {
		// DuckLake's `timestamp_us` is the microsecond default, spelled
		// `timestamp`; the sub-second widths below are distinct ids.
		return duckdb::LogicalType::TIMESTAMP;
	} else if (upper == "TIMESTAMP_MS") {
		return duckdb::LogicalType::TIMESTAMP_MS;
	} else if (upper == "TIMESTAMP_NS") {
		return duckdb::LogicalType::TIMESTAMP_NS;
	} else if (upper == "TIMESTAMP_S") {
		return duckdb::LogicalType::TIMESTAMP_S;
	} else if (upper == "TIMESTAMPTZ" || upper == "TIMESTAMP WITH TIME ZONE") {
		return duckdb::LogicalType::TIMESTAMP_TZ;
	} else if (upper == "TIME") {
		return duckdb::LogicalType::TIME;
	} else if (upper == "TIME_NS") {
		return duckdb::LogicalType::TIME_NS;
	} else if (upper == "TIMETZ" || upper == "TIME WITH TIME ZONE") {
		return duckdb::LogicalType::TIME_TZ;
	} else if (upper == "BLOB") {
		return duckdb::LogicalType::BLOB;
	} else if (upper == "UUID") {
		return duckdb::LogicalType::UUID;
	} else if (upper == "HUGEINT" || upper == "INT128") {
		return duckdb::LogicalType::HUGEINT;
	} else if (upper == "UHUGEINT" || upper == "UINT128") {
		return duckdb::LogicalType::UHUGEINT;
	} else if (upper == "INTERVAL") {
		return duckdb::LogicalType::INTERVAL;
	}

	throw duckdb::NotImplementedException("moraine: unsupported DuckLake column type \"%s\"", ducklake_type);
}

MoraineTableEntry::MoraineTableEntry(duckdb::Catalog &catalog, duckdb::SchemaCatalogEntry &schema,
                                     duckdb::CreateTableInfo &info, MoraineSnapshotHandle *snapshot, uint64_t table_id)
    : duckdb::TableCatalogEntry(catalog, schema, info), snapshot_(snapshot), table_id_(table_id),
      columns_(std::move(info.columns)) {
}

duckdb::unique_ptr<duckdb::BaseStatistics> MoraineTableEntry::GetStatistics(duckdb::ClientContext &context,
                                                                            duckdb::column_t column_id) {
	throw duckdb::NotImplementedException("moraine: column statistics are not supported yet");
}

duckdb::TableFunction MoraineTableEntry::GetScanFunction(duckdb::ClientContext &context,
                                                         duckdb::unique_ptr<duckdb::FunctionData> &bind_data) {
	// Binds unconditionally (so DESCRIBE/EXPLAIN work); the scan itself
	// always redirects to DuckLake at execution time — see scan.hpp.
	auto scan_bind_data = duckdb::make_uniq<MoraineScanBindData>();
	scan_bind_data->qualified_table_name = ParentSchema().name + "." + name;
	scan_bind_data->store_path = ParentCatalog().GetDBPath();
	scan_bind_data->table_entry = this;
	bind_data = std::move(scan_bind_data);
	return MoraineScanFunction();
}

duckdb::TableStorageInfo MoraineTableEntry::GetStorageInfo(duckdb::ClientContext &context) {
	return duckdb::TableStorageInfo();
}

MoraineViewEntry::MoraineViewEntry(duckdb::Catalog &catalog, duckdb::SchemaCatalogEntry &schema,
                                   duckdb::CreateViewInfo &info)
    : duckdb::ViewCatalogEntry(catalog, schema, info) {
}

const duckdb::SelectStatement &MoraineViewEntry::GetQuery() {
	// `query` is always null (view definitions are never parsed yet); throw
	// rather than let the base implementation dereference it.
	throw duckdb::NotImplementedException("moraine: querying a view's definition is not supported yet");
}

void MoraineViewEntry::BindView(duckdb::ClientContext &context, duckdb::BindViewAction action) {
	throw duckdb::NotImplementedException("moraine: binding a view's definition is not supported yet");
}

std::string MoraineViewEntry::ToSQL() const {
	// `query` is null (view definitions are never parsed yet); compose the
	// definition textually from the listing ABI's strings instead.
	std::string result = "CREATE VIEW ";
	result += duckdb::KeywordHelper::WriteOptionallyQuoted(name.GetIdentifierName());
	result += " AS ";
	result += sql;
	result += ";";
	return result;
}

MoraineSchemaEntry::MoraineSchemaEntry(duckdb::Catalog &catalog, duckdb::CreateSchemaInfo &info,
                                       MoraineSnapshotHandle *snapshot, uint64_t schema_id)
    : duckdb::SchemaCatalogEntry(catalog, info), snapshot_(snapshot), schema_id_(schema_id) {
}

void MoraineSchemaEntry::EnsureTablesLoaded() {
	if (tables_loaded_) {
		return;
	}

	OwnedArray<MoraineTableDesc> table_descs(moraine_snapshot_tables_in_free);
	MoraineError err {};
	auto code = moraine_snapshot_tables_in(snapshot_, schema_id_, table_descs.OutItems(), table_descs.OutLen(), &err);
	if (code != MORAINE_OK) {
		ThrowMoraineError(err);
	}

	for (auto &table_desc : table_descs) {
		OwnedArray<MoraineColumnDesc> column_descs(moraine_snapshot_columns_of_free);
		MoraineError column_err {};
		auto column_code = moraine_snapshot_columns_of(snapshot_, table_desc.id, column_descs.OutItems(),
		                                               column_descs.OutLen(), &column_err);
		if (column_code != MORAINE_OK) {
			ThrowMoraineError(column_err);
		}

		// A nested column arrives as a top-level marker row plus child rows
		// (`parent_column` set), in column order. Index them so nested types
		// reconstruct, and add only the top-level columns.
		std::unordered_map<uint64_t, const MoraineColumnDesc *> by_id;
		std::unordered_map<uint64_t, std::vector<uint64_t>> children_of;
		for (auto &column_desc : column_descs) {
			by_id.emplace(column_desc.id, &column_desc);
			if (column_desc.has_parent_column) {
				children_of[column_desc.parent_column].push_back(column_desc.id);
			}
		}

		duckdb::CreateTableInfo info(*this, table_desc.name);
		duckdb::idx_t column_index = 0;
		for (auto &column_desc : column_descs) {
			if (column_desc.has_parent_column) {
				continue;
			}
			auto type = BuildColumnType(column_desc, by_id, children_of);
			info.columns.AddColumn(duckdb::ColumnDefinition(column_desc.name, type));
			if (!column_desc.nulls_allowed) {
				info.constraints.push_back(duckdb::make_uniq_base<duckdb::Constraint, duckdb::NotNullConstraint>(
				    duckdb::LogicalIndex(column_index)));
			}
			column_index++;
		}
		tables_.emplace(table_desc.name,
		                duckdb::make_uniq<MoraineTableEntry>(catalog, *this, info, snapshot_, table_desc.id));
	}

	if (name == "main") {
		// DuckLake's metadata connection queries every `ducklake_*` table from
		// the default schema, which is "main". A same-named real table wins
		// over the synthesized one via `emplace`'s no-overwrite rule.
		auto &moraine_catalog = ParentCatalog().Cast<MoraineCatalog>();
		PopulateMetadataTables(catalog, *this, moraine_catalog.Handle(), tables_);
	}

	// Set only after full success, so a mid-load exception leaves the next
	// call to retry rather than serve a partial table set.
	tables_loaded_ = true;
}

void MoraineSchemaEntry::EnsureViewsLoaded() {
	if (views_loaded_) {
		return;
	}

	OwnedArray<MoraineViewDesc> view_descs(moraine_snapshot_views_in_free);
	MoraineError err {};
	auto code = moraine_snapshot_views_in(snapshot_, schema_id_, view_descs.OutItems(), view_descs.OutLen(), &err);
	if (code != MORAINE_OK) {
		ThrowMoraineError(err);
	}

	for (auto &view_desc : view_descs) {
		duckdb::CreateViewInfo info(*this, view_desc.name);
		info.sql = view_desc.sql;
		// `info.query` is left null: view definitions are never parsed yet.
		// MoraineViewEntry::GetQuery/BindView throw rather than dereference it.
		views_.emplace(view_desc.name, duckdb::make_uniq<MoraineViewEntry>(catalog, *this, info));
	}

	// Same partial-load guard as EnsureTablesLoaded above.
	views_loaded_ = true;
}

void MoraineSchemaEntry::Scan(duckdb::ClientContext &context, duckdb::CatalogType type,
                              const std::function<void(duckdb::CatalogEntry &)> &callback) {
	Scan(type, callback);
}

void MoraineSchemaEntry::Scan(duckdb::CatalogType type, const std::function<void(duckdb::CatalogEntry &)> &callback) {
	if (type == duckdb::CatalogType::TABLE_ENTRY) {
		EnsureTablesLoaded();
		for (auto &entry : tables_) {
			callback(*entry.second);
		}
	} else if (type == duckdb::CatalogType::VIEW_ENTRY) {
		EnsureViewsLoaded();
		for (auto &entry : views_) {
			callback(*entry.second);
		}
	}
	// Every other CatalogType has nothing to enumerate.
}

duckdb::optional_ptr<duckdb::CatalogEntry> MoraineSchemaEntry::LookupEntry(duckdb::CatalogTransaction transaction,
                                                                           const duckdb::EntryLookupInfo &lookup_info) {
	auto type = lookup_info.GetCatalogType();
	auto &name = lookup_info.GetEntryName();
	if (type == duckdb::CatalogType::TABLE_ENTRY) {
		EnsureTablesLoaded();
		auto it = tables_.find(name);
		if (it != tables_.end()) {
			return it->second.get();
		}
		// A table reference (`FROM m.s.x`) arrives as a TABLE_ENTRY lookup
		// even when `x` is a view; fall back to the view map.
		EnsureViewsLoaded();
		auto view_it = views_.find(name);
		if (view_it != views_.end()) {
			return view_it->second.get();
		}
		// Neither a fixed nor a previously-resolved dynamic entry: try the
		// two inline name families (only ever driven against the metadata
		// connection's default schema, matching PopulateMetadataTables).
		// Cached into `tables_` on success so a repeat lookup within this
		// transaction is free.
		if (this->name == "main" && transaction.context) {
			auto &moraine_catalog = ParentCatalog().Cast<MoraineCatalog>();
			auto inline_entry =
			    LookupInlineTableEntry(*transaction.context, catalog, *this, moraine_catalog.Handle(), name);
			if (inline_entry) {
				auto *entry_ptr = inline_entry.get();
				tables_.emplace(name, std::move(inline_entry));
				return entry_ptr;
			}
		}
	} else if (type == duckdb::CatalogType::VIEW_ENTRY) {
		EnsureViewsLoaded();
		auto it = views_.find(name);
		if (it != views_.end()) {
			return it->second.get();
		}
	}
	return nullptr;
}

duckdb::optional_ptr<duckdb::CatalogEntry> MoraineSchemaEntry::CreateIndex(duckdb::CatalogTransaction transaction,
                                                                           duckdb::CreateIndexInfo &info,
                                                                           duckdb::TableCatalogEntry &table) {
	throw duckdb::NotImplementedException("moraine: creating an index is not supported (read-only catalog)");
}

duckdb::optional_ptr<duckdb::CatalogEntry> MoraineSchemaEntry::CreateFunction(duckdb::CatalogTransaction transaction,
                                                                              duckdb::CreateFunctionInfo &info) {
	throw duckdb::NotImplementedException("moraine: creating a function is not supported (read-only catalog)");
}

duckdb::optional_ptr<duckdb::CatalogEntry> MoraineSchemaEntry::CreateTable(duckdb::CatalogTransaction,
                                                                           duckdb::BoundCreateTableInfo &) {
	throw duckdb::NotImplementedException("moraine: the metadata catalog is read-only");
}

duckdb::optional_ptr<duckdb::CatalogEntry> MoraineSchemaEntry::CreateView(duckdb::CatalogTransaction transaction,
                                                                          duckdb::CreateViewInfo &info) {
	throw duckdb::NotImplementedException("moraine: creating a view is not supported (read-only catalog)");
}

duckdb::optional_ptr<duckdb::CatalogEntry> MoraineSchemaEntry::CreateSequence(duckdb::CatalogTransaction transaction,
                                                                              duckdb::CreateSequenceInfo &info) {
	throw duckdb::NotImplementedException("moraine: creating a sequence is not supported (read-only catalog)");
}

duckdb::optional_ptr<duckdb::CatalogEntry>
MoraineSchemaEntry::CreateTableFunction(duckdb::CatalogTransaction transaction, duckdb::CreateTableFunctionInfo &info) {
	throw duckdb::NotImplementedException("moraine: creating a table function is not supported (read-only catalog)");
}

duckdb::optional_ptr<duckdb::CatalogEntry>
MoraineSchemaEntry::CreateCopyFunction(duckdb::CatalogTransaction transaction, duckdb::CreateCopyFunctionInfo &info) {
	throw duckdb::NotImplementedException("moraine: creating a copy function is not supported (read-only catalog)");
}

duckdb::optional_ptr<duckdb::CatalogEntry>
MoraineSchemaEntry::CreatePragmaFunction(duckdb::CatalogTransaction transaction,
                                         duckdb::CreatePragmaFunctionInfo &info) {
	throw duckdb::NotImplementedException("moraine: creating a pragma function is not supported (read-only catalog)");
}

duckdb::optional_ptr<duckdb::CatalogEntry> MoraineSchemaEntry::CreateCollation(duckdb::CatalogTransaction transaction,
                                                                               duckdb::CreateCollationInfo &info) {
	throw duckdb::NotImplementedException("moraine: creating a collation is not supported (read-only catalog)");
}

duckdb::optional_ptr<duckdb::CatalogEntry> MoraineSchemaEntry::CreateType(duckdb::CatalogTransaction transaction,
                                                                          duckdb::CreateTypeInfo &info) {
	throw duckdb::NotImplementedException("moraine: creating a type is not supported (read-only catalog)");
}

void MoraineSchemaEntry::DropEntry(duckdb::ClientContext &, duckdb::DropInfo &) {
	throw duckdb::NotImplementedException("moraine: the metadata catalog is read-only");
}

void MoraineSchemaEntry::Alter(duckdb::CatalogTransaction transaction, duckdb::AlterInfo &info) {
	throw duckdb::NotImplementedException("moraine: altering an entry is not supported (read-only catalog)");
}

namespace {

// A flush deregisters the schema version it emptied, and the `CREATE
// TABLE` that first made a version is the only thing that registers one.
// A version deregistered while rows were still under it is therefore
// enumerated by no later flush, and its rows never reach a data file.
//
// Attach is where re-listing one takes hold. DuckLake reads the registry
// when it loads the catalog for a schema version and caches that per
// attach, re-reading only when a drop invalidates it, so a repair made
// later in a process is invisible to the flushes that process runs.
void ReregisterStrandedInlinedTables(MoraineCatalogHandle *handle, duckdb::AttachedDatabase &db) noexcept {
	uint64_t repaired = 0;
	MoraineError err {};
	// No interrupt probe: this runs on the attaching thread, before there
	// is a query to interrupt it from.
	auto code = moraine_inline_reregister_stranded(handle, &repaired, nullptr, nullptr, &err);
	if (code != MORAINE_OK) {
		// Reported, not thrown. The lake reads and writes correctly
		// without the repair — it is stranded rows that stay stranded —
		// and failing the attach would take away the connection an
		// operator would diagnose it from.
		std::string message = err.message != nullptr ? std::string(err.message) : "unknown error";
		if (err.message != nullptr) {
			moraine_error_free(err.message);
		}
		WriteMoraineLog(db.GetDatabase(), duckdb::LogLevel::LOG_WARNING,
		                "could not re-register stranded inlined tables: " + message);
		return;
	}
	if (repaired > 0) {
		WriteMoraineLog(db.GetDatabase(), duckdb::LogLevel::LOG_WARNING,
		                "re-registered " + std::to_string(repaired) +
		                    " inlined table(s) left deregistered while still holding rows; "
		                    "the next flush drains them");
	}
}

} // namespace

MoraineCatalog::MoraineCatalog(duckdb::AttachedDatabase &db, duckdb::ClientContext &context,
                               MoraineCatalogHandle *handle, std::string path, MaintenanceConfig maintenance)
    : duckdb::Catalog(db), handle_(handle), path_(std::move(path)) {
	// A throw here would abandon a partially constructed object, whose
	// destructor never runs — so the handle would leak with no
	// `moraine_detach`. Release it by hand and re-throw instead.
	try {
		extended_catalog_ = MoraineServesExtendedCatalog(handle_);
		scheduler_ = duckdb::make_shared_ptr<MaintenanceScheduler>(db.GetDatabase(), db.GetName().GetIdentifierName(),
		                                                           path_, handle_, std::move(maintenance));
		// A read-only attach never schedules — maintenance mutates, and
		// a `DbReader` never opens a writer. The trigger refuses too.
		if (!db.IsReadOnly()) {
			BindMaintenanceScheduler(context, scheduler_);
			scheduler_->Start();
		}
		// While this catalog lives, the handle's events push straight
		// through the database-scoped logger as they fire — a watcher on
		// another connection sees a running commit's diagnostics while it
		// runs, instead of one batch (minus evictions) when it returns.
		// Routed per handle: another attached lake's events go to its own
		// database, not this one.
		moraine_register_log_sink(handle_, WriteMoraineLogRecordToDatabase, &db.GetDatabase());
		if (!db.IsReadOnly()) {
			ReregisterStrandedInlinedTables(handle_, db);
		}
	} catch (...) {
		if (handle_ != nullptr) {
			moraine_unregister_log_sink(handle_);
		}
		if (scheduler_) {
			scheduler_->Stop();
			scheduler_.reset();
		}
		if (handle_ != nullptr) {
			moraine_detach(handle_);
			handle_ = nullptr;
		}
		throw;
	}
}

MoraineCatalog::~MoraineCatalog() {
	// First, before the database the sink writes into can start tearing
	// down: when unregistration returns, no push is in flight and none
	// will follow.
	if (handle_ != nullptr) {
		moraine_unregister_log_sink(handle_);
	}
	// The thread issues SQL against this database and calls through
	// `handle_`, so it must be stopped before either goes away.
	if (scheduler_) {
		scheduler_->Stop();
	}
	if (handle_ != nullptr) {
		moraine_detach(handle_);
		handle_ = nullptr;
	}
}

duckdb::unique_ptr<duckdb::Catalog> MoraineCatalog::Attach(duckdb::optional_ptr<duckdb::StorageExtensionInfo>,
                                                           duckdb::ClientContext &context, duckdb::AttachedDatabase &db,
                                                           const std::string &, duckdb::AttachInfo &info,
                                                           duckdb::AttachOptions &options) {
	MoraineCatalogHandle *handle = nullptr;
	MoraineError err {};
	// DuckDB resolves the attach's `READ_ONLY` flag into this access mode
	// (including through DuckLake's nested metadata attach); a read-only
	// catalog opens a `DbReader` and never fences the writer.
	bool read_only = options.access_mode == duckdb::AccessMode::READ_ONLY;
	// Options reach this attach through DuckLake's `META_` passthrough
	// (`META_ENCRYPTED true`, `META_FLUSH_INTERVAL_MS 5`, `META_CACHE_DIR '…'`),
	// or directly on a standalone `moraine:` attach. `ENCRYPTED` is
	// creation-time only: the ABI records it when a fresh store bootstraps and
	// ignores it afterward. `FLUSH_INTERVAL_MS` sets the minimum spacing
	// between WAL flushes: a commit past the spacing flushes at once, one
	// inside it joins a flush deferred to when it elapses. 0 on the ABI means
	// "not given", so an explicit zero (flush every commit) is mapped to the
	// ABI's sentinel (UINT64_MAX). `FLUSH_ON_COMMIT` is the same as a zero
	// spacing, kept for attach lines that set it.
	// `CACHE_DIR` is a local directory for the block cache's disk tier; it
	// must outlive the attach call, so it lives in this scope.
	// `CACHE_SIZE` bounds that directory and `CACHE_MEMORY` bounds the
	// cache's memory; 0 on the ABI means "not given" for either. All three
	// configure a cache the process shares rather than this attach's, so
	// only the first attach in the process sets them — a later attach naming
	// different ones is served what stands. `CACHE_PUTS` is per attach and
	// admits flushed SST blocks by default, while CACHE_COMPACTION_PUTS
	// independently admits merge outputs (default on).
	// `CHECKPOINT` pins a read-only attach to a checkpoint minted ahead of
	// time, so the open writes nothing at all; the ABI refuses it on a
	// read-write attach.
	// `READER_POLL_INTERVAL_MS` is how long a read-only attach's transactions
	// share one store reader before opening a newer one, and so how stale its
	// reads may be; longer is cheaper and staler, for a dashboard attached
	// for the day.
	// On a committer it keeps the reader's checkpoint alive rather than
	// its view fresh: every query refreshes the reader itself.
	bool encrypted = false;
	uint64_t flush_interval_ms = 0;
	bool flush_on_commit = false;
	uint64_t reader_poll_interval_ms = 0;
	std::string cache_dir;
	uint64_t cache_size_bytes = 0;
	uint64_t cache_memory_bytes = 0;
	uint64_t cache_auxiliary_percent = 0;
	bool cache_puts = true;
	bool cache_compaction_puts = true;
	std::string checkpoint;
	// `META_DATA_PATH` arrives here as `data_path`: the DATA_PATH the index
	// scoped read and maintenance resolve data files against. Optional,
	// since the core adopts the DATA_PATH the metadata manager records on
	// the first attach. (DuckLake keeps its own unprefixed `DATA_PATH` for
	// the data layer and does not forward it to this metadata attach.)
	std::string data_path;
	// `WAL_PATH` writes the write-ahead log to a store of its own — a
	// commit waits on one PUT of it, so an S3 Express One Zone bucket beside
	// a standard one shortens every commit. Its own secret resolves it, and
	// the catalog records it: a later attach naming a different store, or
	// none, is refused.
	std::string wal_path;
	// When the process has a commit-log provider registered, a read-write
	// attach is a committer and a read-only attach is a reader.
	// `MAINTENANCE_*` configures the scheduled pass: the cadence, and
	// which of DuckLake's own maintenance functions it runs. Every step
	// that mutates the lake is opt-in, so an attach naming none schedules
	// only the orphaned-index sweep.
	std::vector<std::pair<std::string, duckdb::Value>> maintenance_options;
	for (auto &option : info.options) {
		if (duckdb::StringUtil::StartsWith(duckdb::StringUtil::Lower(option.first), "maintenance_")) {
			maintenance_options.emplace_back(option.first, option.second);
		}
	}
	auto maintenance = ParseMaintenanceOptions(maintenance_options);
	for (auto &option : info.options) {
		auto name = duckdb::StringUtil::Lower(option.first);
		if (name == "encrypted") {
			encrypted = option.second.GetValue<bool>();
		} else if (name == "data_path") {
			data_path = option.second.GetValue<std::string>();
		} else if (name == "wal_path") {
			wal_path = option.second.GetValue<std::string>();
		} else if (name == "flush_interval_ms") {
			uint64_t requested = option.second.GetValue<uint64_t>();
			// The ABI reads 0 as "not given"; map an explicit zero (flush
			// continuously) to its continuous-flush sentinel so it is applied.
			flush_interval_ms = requested == 0 ? UINT64_MAX : requested;
		} else if (name == "flush_on_commit") {
			flush_on_commit = option.second.GetValue<bool>();
		} else if (name == "reader_poll_interval_ms") {
			reader_poll_interval_ms = option.second.GetValue<uint64_t>();
		} else if (name == "cache_dir") {
			cache_dir = option.second.GetValue<std::string>();
		} else if (name == "cache_size") {
			cache_size_bytes = option.second.GetValue<uint64_t>();
		} else if (name == "cache_memory") {
			cache_memory_bytes = option.second.GetValue<uint64_t>();
		} else if (name == "cache_auxiliary_percent") {
			cache_auxiliary_percent = option.second.GetValue<uint64_t>();
		} else if (name == "cache_puts") {
			cache_puts = option.second.GetValue<bool>();
		} else if (name == "cache_compaction_puts") {
			cache_compaction_puts = option.second.GetValue<bool>();
		} else if (name == "cache_preload") {
			throw duckdb::InvalidInputException(
			    "moraine: CACHE_PRELOAD was removed; the cache fills from the reads each statement makes");
		} else if (name == "checkpoint") {
			checkpoint = option.second.GetValue<std::string>();
		}
	}
	// The backing strings must outlive the attach call, so they live
	// in this scope rather than inside the resolver.
	MoraineS3Config s3 {};
	S3SecretStrings s3_strings;
	bool is_s3 = ResolveS3Config(context, info.path, s3, s3_strings);
	// The log store resolves its own secret: it is a different bucket, and
	// on S3 Express a different endpoint and region.
	MoraineS3Config wal_s3 {};
	S3SecretStrings wal_s3_strings;
	bool wal_is_s3 = !wal_path.empty() && ResolveS3Config(context, wal_path, wal_s3, wal_s3_strings);
	MoraineWalStore wal {};
	wal.path = wal_path.empty() ? nullptr : wal_path.c_str();
	wal.s3 = wal_is_s3 ? &wal_s3 : nullptr;
	// A process-wide knob the attach did not name comes from its setting.
	// The attach options stay accepted so an existing ATTACH keeps working.
	if (cache_dir.empty()) {
		cache_dir = SettingString(context, "moraine_cache_dir");
	}
	if (cache_size_bytes == 0) {
		cache_size_bytes = SettingBytes(context, "moraine_cache_size").value_or(0);
	}
	if (cache_memory_bytes == 0) {
		cache_memory_bytes = SettingBytes(context, "moraine_cache_memory").value_or(0);
	}
	if (cache_auxiliary_percent == 0) {
		cache_auxiliary_percent = SettingUnsigned(context, "moraine_cache_auxiliary_percent");
	}
	auto budgets = MemoryBudgetSettings(context);
	if (moraine_configure_memory(&budgets, &err) != MORAINE_OK) {
		ThrowMoraineError(err);
	}
	// DuckDB's own execution-thread count sizes the catalog's worker pool,
	// so a session pinned with `SET threads=1` does not get one sized to
	// the machine on top of DuckDB's. The ABI clamps it; read once here,
	// since the pool is fixed for the attach's life.
	uint64_t host_threads = duckdb::DatabaseInstance::GetDatabase(context).NumberOfThreads();
	if (moraine_validate_host_memory(duckdb::BufferManager::GetBufferManager(context).GetMaxMemory(),
	                                 cache_memory_bytes, !read_only, &err) != 0) {
		ThrowMoraineError(err);
	}
	auto code = moraine_attach_with_options(
	    info.path.c_str(), is_s3 ? &s3 : nullptr, read_only, encrypted, flush_interval_ms, flush_on_commit,
	    reader_poll_interval_ms, cache_dir.empty() ? nullptr : cache_dir.c_str(), cache_size_bytes, cache_memory_bytes,
	    static_cast<uint32_t>(cache_auxiliary_percent), cache_puts, cache_compaction_puts,
	    data_path.empty() ? nullptr : data_path.c_str(), wal_path.empty() ? nullptr : &wal,
	    checkpoint.empty() ? nullptr : checkpoint.c_str(), host_threads, moraine_shim_is_interrupted, &context, &handle,
	    &err);
	// Drained on both exits: the open's own events (and a failed open's)
	// would otherwise sit buffered until some later commit — or forever, on
	// a read-only attach that never commits.
	DrainMoraineLogs(context);
	if (code == MORAINE_MIGRATION) {
		// The core names its own verb; only this attach holds the path, and
		// only the shim may name a SQL function. A store refused here is
		// exactly one `moraine_migrate` repairs.
		ThrowMigrationRefusal(err, info.path);
	}
	if (code != MORAINE_OK) {
		ThrowMoraineError(err);
	}
	return duckdb::make_uniq<MoraineCatalog>(db, context, handle, info.path, std::move(maintenance));
}

void MoraineCatalog::Initialize(bool load_builtin) {
	// Nothing to load: content is fetched lazily per transaction from the listing ABI.
}

std::string MoraineCatalog::GetCatalogType() {
	return "moraine";
}

duckdb::optional_ptr<duckdb::CatalogEntry> MoraineCatalog::CreateSchema(duckdb::CatalogTransaction transaction,
                                                                        duckdb::CreateSchemaInfo &info) {
	throw duckdb::NotImplementedException("moraine: creating a schema is not supported (read-only catalog)");
}

duckdb::optional_ptr<duckdb::SchemaCatalogEntry>
MoraineCatalog::LookupSchema(duckdb::CatalogTransaction transaction, const duckdb::EntryLookupInfo &schema_lookup,
                             duckdb::OnEntryNotFound if_not_found) {
	if (!transaction.transaction) {
		throw duckdb::InternalException("moraine: schema lookup without an active transaction");
	}
	auto &tx = transaction.transaction->Cast<MoraineTransaction>();

	if (!tx.SchemasLoaded()) {
		OwnedArray<MoraineSchemaDesc> schema_descs(moraine_snapshot_schemas_free);
		MoraineError err {};
		auto code = moraine_snapshot_schemas(tx.Snapshot(), schema_descs.OutItems(), schema_descs.OutLen(), &err);
		if (code != MORAINE_OK) {
			ThrowMoraineError(err);
		}
		for (auto &schema_desc : schema_descs) {
			duckdb::CreateSchemaInfo info;
			info.SetSchema(duckdb::Identifier(schema_desc.name));
			tx.PutSchema(schema_desc.id,
			             duckdb::make_uniq<MoraineSchemaEntry>(*this, info, tx.Snapshot(), schema_desc.id));
		}
		tx.SetSchemasLoaded();
	}

	duckdb::optional_ptr<duckdb::SchemaCatalogEntry> found;
	tx.ForEachSchema([&](duckdb::SchemaCatalogEntry &entry) {
		if (!found && entry.name == schema_lookup.GetEntryName()) {
			found = &entry;
		}
	});
	if (!found && if_not_found == duckdb::OnEntryNotFound::THROW_EXCEPTION) {
		throw duckdb::CatalogException("schema \"%s\" does not exist", schema_lookup.GetEntryName());
	}
	return found;
}

void MoraineCatalog::ScanSchemas(duckdb::ClientContext &context,
                                 std::function<void(duckdb::SchemaCatalogEntry &)> callback) {
	// Force the schema cache to load via LookupSchema's load-then-search
	// path; RETURN_NULL means the not-found lookup itself throws nothing.
	LookupSchema(GetCatalogTransaction(context), duckdb::EntryLookupInfo(duckdb::CatalogType::SCHEMA_ENTRY, ""),
	             duckdb::OnEntryNotFound::RETURN_NULL);

	auto &tx = GetCatalogTransaction(context).transaction->Cast<MoraineTransaction>();
	tx.ForEachSchema(callback);
}

duckdb::PhysicalOperator &MoraineCatalog::PlanCreateTableAs(duckdb::ClientContext &, duckdb::PhysicalPlanGenerator &,
                                                            duckdb::LogicalCreateTable &, duckdb::PhysicalOperator &) {
	throw duckdb::NotImplementedException("moraine: CREATE TABLE AS is not supported (read-only catalog)");
}

duckdb::PhysicalOperator &MoraineCatalog::PlanInsert(duckdb::ClientContext &, duckdb::PhysicalPlanGenerator &,
                                                     duckdb::LogicalInsert &op,
                                                     duckdb::optional_ptr<duckdb::PhysicalOperator>) {
	throw duckdb::NotImplementedException("moraine: the metadata catalog is read-only; INSERT into \"%s\" is refused",
	                                      op.table.name);
}

duckdb::PhysicalOperator &MoraineCatalog::PlanDelete(duckdb::ClientContext &, duckdb::PhysicalPlanGenerator &,
                                                     duckdb::LogicalDelete &op, duckdb::PhysicalOperator &) {
	throw duckdb::NotImplementedException("moraine: the metadata catalog is read-only; DELETE from \"%s\" is refused",
	                                      op.table.name);
}

duckdb::PhysicalOperator &MoraineCatalog::PlanUpdate(duckdb::ClientContext &, duckdb::PhysicalPlanGenerator &,
                                                     duckdb::LogicalUpdate &op, duckdb::PhysicalOperator &) {
	throw duckdb::NotImplementedException("moraine: the metadata catalog is read-only; UPDATE of \"%s\" is refused",
	                                      op.table.name);
}

duckdb::DatabaseSize MoraineCatalog::GetDatabaseSize(duckdb::ClientContext &) {
	return duckdb::DatabaseSize();
}

bool MoraineCatalog::InMemory() {
	return false;
}

std::string MoraineCatalog::GetDBPath() {
	return path_;
}

void MoraineCatalog::OnDetach(duckdb::ClientContext &context) {
	// The handle is deliberately *not* freed here: doing so would race a
	// concurrent StartTransaction reading it via Handle(); only the
	// destructor frees it. The scheduler thread is a different matter —
	// it issues SQL against a database that is being detached, so it is
	// stopped and joined here, at the last point a live context proves
	// nothing is mid-teardown. Stop is idempotent; the destructor repeats
	// it as a fallback; destruction of the last host context stops it before
	// that context releases its database reference on the no-DETACH path.
	if (scheduler_) {
		scheduler_->Stop();
	}
}

void MoraineCatalog::DropSchema(duckdb::ClientContext &, duckdb::DropInfo &) {
	throw duckdb::NotImplementedException("moraine: dropping a schema is not supported (read-only catalog)");
}

} // namespace moraine_duckdb
