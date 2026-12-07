#include "inline_tables.hpp"

#include "catalog.hpp"
#include "metadata_tables.hpp"
#include "owned_array.hpp"
#include "transaction_manager.hpp"

#include "duckdb/common/arrow/arrow_converter.hpp"
#include "duckdb/common/arrow/arrow_wrapper.hpp"
#include "duckdb/common/types/column/column_data_collection.hpp"
#include "duckdb/function/table/arrow.hpp"
#include "duckdb/function/table/arrow/arrow_duck_schema.hpp"
#include "duckdb/main/client_context.hpp"

#include <algorithm>
#include <cstring>
#include <limits>
#include <optional>

namespace moraine_duckdb {

namespace {

duckdb::Value Bigint(uint64_t v) {
	return duckdb::Value::BIGINT(static_cast<int64_t>(v));
}

duckdb::Value OptBigint(bool has, uint64_t v) {
	if (!has) {
		return duckdb::Value(duckdb::LogicalType::BIGINT);
	}
	return Bigint(v);
}

uint64_t CellAsU64(const duckdb::Value &v) {
	return static_cast<uint64_t>(v.GetValue<int64_t>());
}

} // namespace

std::string InlinedDataTableName(uint64_t table_id, uint64_t schema_version) {
	return "ducklake_inlined_data_" + std::to_string(table_id) + "_" + std::to_string(schema_version);
}

std::string InlinedDeleteTableName(uint64_t table_id) {
	return "ducklake_inlined_delete_" + std::to_string(table_id);
}

namespace {

// Parses a run of ASCII digits from `s` starting at `pos`, requiring at
// least one digit and consuming to the end of `s`. Returns nullopt on any
// non-digit, empty digit run, or overflow.
std::optional<uint64_t> ParseTrailingU64(const std::string &s, size_t pos) {
	if (pos >= s.size()) {
		return std::nullopt;
	}
	uint64_t value = 0;
	for (size_t i = pos; i < s.size(); i++) {
		char c = s[i];
		if (c < '0' || c > '9') {
			return std::nullopt;
		}
		auto digit = static_cast<uint64_t>(c - '0');
		if (value > (std::numeric_limits<uint64_t>::max() - digit) / 10) {
			return std::nullopt;
		}
		value = value * 10 + digit;
	}
	return value;
}

} // namespace

std::optional<InlinedDataTableId> ParseInlinedDataTableName(const std::string &name) {
	static const std::string prefix = "ducklake_inlined_data_";
	if (name.rfind(prefix, 0) != 0) {
		return std::nullopt;
	}
	auto rest = name.substr(prefix.size());
	auto underscore = rest.rfind('_');
	if (underscore == std::string::npos || underscore == 0) {
		return std::nullopt;
	}
	auto table_id = ParseTrailingU64(rest.substr(0, underscore), 0);
	auto schema_version = ParseTrailingU64(rest, underscore + 1);
	if (!table_id || !schema_version) {
		return std::nullopt;
	}
	return InlinedDataTableId {*table_id, *schema_version};
}

std::optional<uint64_t> ParseInlinedDeleteTableName(const std::string &name) {
	static const std::string prefix = "ducklake_inlined_delete_";
	if (name.rfind(prefix, 0) != 0) {
		return std::nullopt;
	}
	return ParseTrailingU64(name, prefix.size());
}

MoraineArrowBytes EncodeInlineSchema(duckdb::ClientContext &context,
                                     const std::vector<DecodedInlineColumn> &user_columns) {
	duckdb::vector<duckdb::LogicalType> types;
	duckdb::vector<std::string> names;
	types.reserve(user_columns.size());
	names.reserve(user_columns.size());
	for (auto &col : user_columns) {
		types.push_back(col.type);
		names.push_back(col.name);
	}

	// Lossless: encode UUID (and other extension types) type-faithfully — a
	// UUID as a 16-byte blob, byte-identical to how DuckDB writes it to
	// Parquet — so an equality index derives the same value whether a row is
	// inlined or written to a data file. The lossy default would render a
	// UUID as a string, diverging from the Parquet path.
	auto options = context.GetClientProperties();
	options.arrow_lossless_conversion = true;
	ArrowSchema c_schema;
	duckdb::ArrowConverter::ToArrowSchema(&c_schema, types, names, options);

	MoraineArrowBytes bytes {};
	MoraineError err {};
	// Consumes `c_schema` (releases DuckDB's buffers); do not release it here.
	if (moraine_arrow_encode_schema(&c_schema, &bytes, &err) != 0) {
		ThrowMoraineError(err);
	}
	return bytes;
}

std::vector<DecodedInlineColumn> DecodeInlineSchema(duckdb::ClientContext &context, const uint8_t *data, size_t len) {
	ArrowSchema c_schema;
	ArrowArray c_array;
	MoraineError err {};
	if (moraine_arrow_decode_stream(data, len, &c_schema, &c_array, &err) != 0) {
		ThrowMoraineError(err);
	}
	// A schema-only stream still yields a (zero-row) array; release it.
	if (c_array.release) {
		c_array.release(&c_array);
	}

	std::vector<DecodedInlineColumn> result;
	result.reserve(static_cast<size_t>(c_schema.n_children));
	for (int64_t i = 0; i < c_schema.n_children; i++) {
		ArrowSchema &child = *c_schema.children[i];
		std::string name = child.name ? child.name : "";
		auto arrow_type = duckdb::ArrowType::GetTypeFromSchema(context, child);
		result.push_back(DecodedInlineColumn {std::move(name), arrow_type->GetDuckType()});
	}
	if (c_schema.release) {
		c_schema.release(&c_schema);
	}
	return result;
}

MoraineArrowBytes EncodeInlineChunkRows(duckdb::ClientContext &context, duckdb::DataChunk &chunk,
                                        duckdb::idx_t user_col_start, duckdb::idx_t row_offset,
                                        duckdb::idx_t row_count) {
	auto user_count = chunk.ColumnCount() - user_col_start;
	duckdb::vector<duckdb::LogicalType> types;
	duckdb::vector<std::string> names;
	types.reserve(user_count);
	names.reserve(user_count);
	for (duckdb::idx_t i = 0; i < user_count; i++) {
		types.push_back(chunk.data[user_col_start + i].GetType());
		// Column identity comes from the `inline/schema` record; these names
		// only ride the chunk stream and are never read back.
		names.push_back("c" + std::to_string(i));
	}

	// Export just the user columns of just this row range: `ToArrowArray`
	// serializes every column and every row of the chunk it is handed, so
	// slice the tail into a standalone view.
	duckdb::DataChunk user_chunk;
	user_chunk.InitializeEmpty(types);
	for (duckdb::idx_t i = 0; i < user_count; i++) {
		user_chunk.data[i].Slice(chunk.data[user_col_start + i], row_offset, row_offset + row_count);
	}
	user_chunk.SetChildCardinality(row_count);

	// Lossless, matching the inline schema registration: a UUID encodes as a
	// 16-byte blob (as in Parquet), not a string, so index maintenance sees
	// the same value across the inline and data-file paths.
	auto options = context.GetClientProperties();
	options.arrow_lossless_conversion = true;
	ArrowSchema c_schema;
	duckdb::ArrowConverter::ToArrowSchema(&c_schema, types, names, options);
	ArrowArray c_array;
	duckdb::ArrowConverter::ToArrowArray(user_chunk, &c_array, options, {});

	MoraineArrowBytes bytes {};
	MoraineError err {};
	// Consumes both `c_schema` and `c_array`; do not release them here.
	if (moraine_arrow_encode_chunk(&c_schema, &c_array, &bytes, &err) != 0) {
		ThrowMoraineError(err);
	}
	return bytes;
}

DecodedInlineSchema::DecodedInlineSchema(const uint8_t *schema_ipc, size_t schema_ipc_len) : handle_(nullptr) {
	MoraineError err {};
	if (moraine_arrow_schema_decode(schema_ipc, schema_ipc_len, &handle_, &err) != MORAINE_OK) {
		ThrowMoraineError(err);
	}
}

DecodedInlineSchema::~DecodedInlineSchema() {
	moraine_arrow_schema_free(handle_);
}

std::vector<duckdb::unique_ptr<duckdb::DataChunk>>
DecodeInlineChunkPieces(duckdb::ClientContext &context, const DecodedInlineSchema &schema, MoraineInlineChunk &chunk,
                        const std::vector<duckdb::LogicalType> &user_types) {
	ArrowSchema c_schema;
	ArrowArray c_array;
	MoraineError err {};
	if (moraine_arrow_decode_inline_chunk_with_schema(schema.Get(), &chunk, &c_schema, &c_array, &err) != 0) {
		ThrowMoraineError(err);
	}

	// Build a per-column `ArrowType` map from the stream's own embedded schema.
	duckdb::ArrowTableSchema arrow_table;
	duckdb::ArrowTableFunction::PopulateArrowTableSchema(context, arrow_table, c_schema);
	auto &columns = arrow_table.GetColumns();
	if (columns.size() != user_types.size()) {
		if (c_schema.release) {
			c_schema.release(&c_schema);
		}
		if (c_array.release) {
			c_array.release(&c_array);
		}
		throw duckdb::InternalException("moraine: inline chunk has %llu columns, expected %llu — schema/body mismatch",
		                                static_cast<unsigned long long>(columns.size()),
		                                static_cast<unsigned long long>(user_types.size()));
	}

	// Drive DuckDB's own record-batch importer (the arrow-scan path), which
	// applies each column's validity and offset. The decoded array is a
	// struct whose children are the columns; the scan state owns it and
	// releases it once, at end of scope, after every value is copied out.
	// `arrow_scan_is_projected = false` maps output columns 1:1 to the arrow
	// columns, so no projection `column_ids` are needed.
	auto chunk_wrapper = duckdb::make_uniq<duckdb::ArrowArrayWrapper>();
	chunk_wrapper->arrow_array = c_array;
	auto total = static_cast<duckdb::idx_t>(chunk_wrapper->arrow_array.length);

	duckdb::ArrowScanLocalState scan_state(std::move(chunk_wrapper), context);
	for (duckdb::idx_t col = 0; col < user_types.size(); col++) {
		scan_state.column_ids.push_back(col);
	}

	duckdb::vector<duckdb::LogicalType> chunk_types(user_types.begin(), user_types.end());
	std::vector<duckdb::unique_ptr<duckdb::DataChunk>> pieces;
	pieces.reserve((total + STANDARD_VECTOR_SIZE - 1) / STANDARD_VECTOR_SIZE);
	while (scan_state.chunk_offset < total) {
		auto size = std::min<duckdb::idx_t>(total - scan_state.chunk_offset, STANDARD_VECTOR_SIZE);
		auto out = duckdb::make_uniq<duckdb::DataChunk>();
		out->Initialize(context, chunk_types);
		// `ArrowToDuckDB` reads `output.size()` as the row count to convert, so
		// the cardinality must be set before the call, not after.
		out->SetCardinality(size);
		duckdb::ArrowTableFunction::ArrowToDuckDB(scan_state, columns, *out, /* arrow_scan_is_projected */ false);
		pieces.push_back(std::move(out));
		scan_state.chunk_offset += size;
	}

	if (c_schema.release) {
		c_schema.release(&c_schema);
	}
	return pieces;
}

namespace {

// The lifecycle column names an inlined table declares. Catalog version
// 1.1 moves them behind the prefix DuckLake reserves for its own
// columns, so a user column can never collide with one.
struct InlinedColumnNames {
	static constexpr const char *PREFIX = "_ducklake_";

	explicit InlinedColumnNames(bool prefixed) {
		if (prefixed) {
			row_id = PREFIX + row_id;
			begin_snapshot = PREFIX + begin_snapshot;
			end_snapshot = PREFIX + end_snapshot;
		}
	}

	std::string row_id = "row_id";
	std::string begin_snapshot = "begin_snapshot";
	std::string end_snapshot = "end_snapshot";
};

duckdb::CreateTableInfo BuildInlineDataTableInfo(duckdb::SchemaCatalogEntry &schema, uint64_t table_id,
                                                 uint64_t schema_version,
                                                 const std::vector<DecodedInlineColumn> &user_columns,
                                                 const InlinedColumnNames &names) {
	duckdb::CreateTableInfo info(schema, duckdb::Identifier(InlinedDataTableName(table_id, schema_version)));
	info.columns.AddColumn(duckdb::ColumnDefinition(duckdb::Identifier(names.row_id), duckdb::LogicalType::BIGINT));
	info.columns.AddColumn(
	    duckdb::ColumnDefinition(duckdb::Identifier(names.begin_snapshot), duckdb::LogicalType::BIGINT));
	info.columns.AddColumn(
	    duckdb::ColumnDefinition(duckdb::Identifier(names.end_snapshot), duckdb::LogicalType::BIGINT));
	for (auto &col : user_columns) {
		info.columns.AddColumn(duckdb::ColumnDefinition(duckdb::Identifier(col.name), col.type));
	}
	return info;
}

// One row of the scan's current window: the three metadata columns
// verbatim, plus where the row's user values live in the window's decoded
// chunks. The user values themselves are never copied out of those
// chunks — the scan slices them across column-wise.
struct InlineDataRow {
	uint64_t row_id;
	uint64_t begin_snapshot;
	bool has_end_snapshot;
	uint64_t end_snapshot;
	// Index into the window's `pieces`.
	size_t piece;
	duckdb::idx_t row_in_piece;
};

// `row_id`, `begin_snapshot`, `end_snapshot` precede the user columns in
// `ducklake_inlined_data_<t>_<v>`.
constexpr duckdb::column_t kInlineUserColumnStart = 3;

// Rows one refill pulls from the core. Sized so a window's chunk bodies
// fill the core's point-read concurrency rather than arriving one round
// trip at a time, while a whole-table read still decodes one window's
// worth at once.
constexpr duckdb::idx_t kInlineScanWindowRows = 8 * STANDARD_VECTOR_SIZE;

// What one bound `ducklake_inlined_data_<t>_<v>` statement needs: where to
// open its scan.
struct InlineDataScanBindData : public duckdb::FunctionData {
	MoraineCatalogHandle *handle = nullptr;
	std::string catalog_name;
	uint64_t table_id = 0;
	uint64_t schema_version = 0;
	// This entry's user columns, in order — what a chunk body decodes to.
	std::vector<duckdb::LogicalType> user_types;
	// Exposed through `get_bind_info` so `LogicalGet::GetTable()` resolves
	// this entry.
	duckdb::optional_ptr<duckdb::TableCatalogEntry> table_entry;

	duckdb::unique_ptr<duckdb::FunctionData> Copy() const override {
		auto result = duckdb::make_uniq<InlineDataScanBindData>();
		result->handle = handle;
		result->catalog_name = catalog_name;
		result->table_id = table_id;
		result->schema_version = schema_version;
		result->user_types = user_types;
		result->table_entry = table_entry;
		return result;
	}

	bool Equals(const duckdb::FunctionData &other) const override {
		auto &that = other.Cast<InlineDataScanBindData>();
		return table_entry.get() == that.table_entry.get();
	}
};

// One open scan: the core cursor, the window it last served, and how far
// emission has walked that window. Single-threaded, so a row's physical
// rowid is its position in the order the windows arrive.
struct InlineDataScanGlobalState : public duckdb::GlobalTableFunctionState {
	InlineDataScanGlobalState() : schemas(moraine_inline_schemas_free) {
	}
	~InlineDataScanGlobalState() override {
		moraine_inline_scan_close(cursor);
	}

	MoraineInlineScanCursor *cursor = nullptr;
	MoraineCatalogHandle *read_handle = nullptr;
	// The columns DuckDB asked for, by index into the table's column list,
	// in output order. Empty for a zero-column probe, which DuckDB emits
	// only because this function advertises projection pushdown.
	std::vector<duckdb::column_t> column_ids;
	// Whether any user column was asked for. A scan of the metadata columns
	// alone — the flush's own `DELETE`, or a `COUNT(*)` — reads no body.
	bool wants_user_columns = false;
	bool wants_row_ids = false;

	std::vector<InlineDataRow> rows;
	std::vector<duckdb::unique_ptr<duckdb::DataChunk>> pieces;
	// Position within `rows`, and rows emitted across every window so far.
	duckdb::idx_t offset = 0;
	duckdb::idx_t emitted = 0;

	// This version's schema-only stream (`inline/schema`), read on the first
	// body decode and not before, then reused by every window. `schemas`
	// owns the bytes `decoded_schema` is built from, so it outlives every
	// decode.
	OwnedArray<MoraineInlineSchemaRow> schemas;
	duckdb::unique_ptr<DecodedInlineSchema> decoded_schema;

	duckdb::idx_t MaxThreads() const override {
		return 1;
	}
};

// This entry serves one `(table_id, schema_version)`; body-only chunks of
// that version decode against its schema-only stream. A flushed table has
// no body left to touch — its registration outlives its rows, so every
// read of the base table scans it.
const DecodedInlineSchema &InlineScanSchema(duckdb::ClientContext &context, const InlineDataScanBindData &bind_data,
                                            InlineDataScanGlobalState &state) {
	if (state.decoded_schema) {
		return *state.decoded_schema;
	}
	MoraineError err {};
	if (moraine_inline_schemas(state.read_handle, bind_data.table_id, state.schemas.OutItems(), state.schemas.OutLen(),
	                           moraine_shim_is_interrupted, &context, &err) != MORAINE_OK) {
		ThrowMoraineError(err);
	}
	for (auto &s : state.schemas) {
		if (s.schema_version == bind_data.schema_version) {
			state.decoded_schema = duckdb::make_uniq<DecodedInlineSchema>(s.arrow_schema, s.arrow_schema_len);
			return *state.decoded_schema;
		}
	}
	throw duckdb::InternalException("moraine: no inline schema recorded for table %llu schema version %llu",
	                                static_cast<unsigned long long>(bind_data.table_id),
	                                static_cast<unsigned long long>(bind_data.schema_version));
}

// Pulls the scan's next window and decodes the chunks its rows reference,
// replacing the window before it; false once the scan is exhausted.
bool RefillInlineWindow(duckdb::ClientContext &context, const InlineDataScanBindData &bind_data,
                        InlineDataScanGlobalState &state) {
	// A window's rows and the bodies they reference are owned together and
	// freed by the one moraine_inline_scan_free call below, pass or throw.
	struct WindowGuard {
		MoraineInlineRow *rows = nullptr;
		size_t rows_len = 0;
		MoraineInlineChunk *chunks = nullptr;
		size_t chunks_len = 0;
		~WindowGuard() {
			moraine_inline_scan_free(rows, rows_len, chunks, chunks_len);
		}
	} window;
	MoraineError err {};
	auto code =
	    moraine_inline_scan_next(state.cursor, kInlineScanWindowRows, &window.rows, &window.rows_len, &window.chunks,
	                             &window.chunks_len, moraine_shim_is_interrupted, &context, &err);
	if (code != MORAINE_OK) {
		ThrowMoraineError(err);
	}

	state.rows.clear();
	state.pieces.clear();
	state.offset = 0;
	if (window.rows_len == 0) {
		return false;
	}
	state.rows.reserve(window.rows_len);

	// Each chunk this window references decodes once, on first use, however
	// many of the window's rows it holds. `first_piece[c]` is where chunk
	// `c`'s pieces start in `pieces`; `npos` means "not decoded yet".
	std::vector<size_t> first_piece(window.chunks_len, std::numeric_limits<size_t>::max());
	std::vector<duckdb::idx_t> chunk_rows(window.chunks_len, 0);
	for (size_t i = 0; i < window.rows_len; i++) {
		auto &r = window.rows[i];
		// The core scoped the scan to this version; another version's chunk
		// would decode against the wrong schema.
		if (r.schema_version != bind_data.schema_version) {
			throw duckdb::InternalException("moraine: a version-scoped inline scan returned a row of another version");
		}
		if (r.chunk_index >= window.chunks_len) {
			throw duckdb::InternalException("moraine: inline scan chunk index out of range");
		}

		size_t piece = 0;
		duckdb::idx_t row_in_piece = 0;
		if (state.wants_user_columns) {
			if (first_piece[r.chunk_index] == std::numeric_limits<size_t>::max()) {
				auto &chunk = window.chunks[r.chunk_index];
				auto decoded = DecodeInlineChunkPieces(context, InlineScanSchema(context, bind_data, state), chunk,
				                                       bind_data.user_types);
				first_piece[r.chunk_index] = state.pieces.size();
				chunk_rows[r.chunk_index] = 0;
				for (auto &p : decoded) {
					chunk_rows[r.chunk_index] += p->size();
					state.pieces.push_back(std::move(p));
				}
			}
			if (r.offset_in_chunk >= chunk_rows[r.chunk_index]) {
				throw duckdb::InternalException("moraine: inline scan row offset out of range");
			}
			piece = first_piece[r.chunk_index] + r.offset_in_chunk / STANDARD_VECTOR_SIZE;
			row_in_piece = r.offset_in_chunk % STANDARD_VECTOR_SIZE;
		}

		state.rows.push_back(
		    InlineDataRow {r.row_id, r.begin_snapshot, r.has_end_snapshot, r.end_snapshot, piece, row_in_piece});
	}

	return true;
}

duckdb::unique_ptr<duckdb::GlobalTableFunctionState> InlineDataScanInitGlobal(duckdb::ClientContext &context,
                                                                              duckdb::TableFunctionInitInput &input) {
	auto &bind_data = input.bind_data->Cast<InlineDataScanBindData>();
	auto state = duckdb::make_uniq<InlineDataScanGlobalState>();
	auto &catalog =
	    duckdb::Catalog::GetCatalog(context, duckdb::Identifier(bind_data.catalog_name)).Cast<MoraineCatalog>();
	auto transaction = catalog.GetCatalogTransaction(context);
	state->read_handle = transaction.transaction->Cast<MoraineTransaction>().ReadHandle();
	state->column_ids = input.column_ids;
	for (auto col_id : state->column_ids) {
		if (col_id == duckdb::COLUMN_IDENTIFIER_ROW_ID) {
			state->wants_row_ids = true;
			continue;
		}
		if (!duckdb::IsVirtualColumn(col_id) && col_id >= kInlineUserColumnStart) {
			state->wants_user_columns = true;
		}
	}

	// The `ForFlush` variant at the maximum snapshot selects every row of
	// this version, so DuckDB's query engine applies the WHERE clause; the
	// shim serves raw rows, never interprets the predicate. The scan is
	// version-scoped in the core, so a schema-evolved table's other
	// versions cost this entry neither rows nor chunk bodies.
	MoraineError err {};
	auto code = moraine_inline_scan_open(state->read_handle, bind_data.table_id, /* SCAN_FOR_FLUSH */ 3,
	                                     std::numeric_limits<uint64_t>::max(), 0, bind_data.schema_version,
	                                     state->wants_user_columns, &state->cursor, moraine_shim_is_interrupted,
	                                     &context, &err);
	if (code != MORAINE_OK) {
		ThrowMoraineError(err);
	}

	return state;
}

duckdb::optional_ptr<duckdb::TableCatalogEntry>
InlineDataScanTableEntry(duckdb::optional_ptr<const duckdb::FunctionData> bind_data) {
	auto &data = bind_data->Cast<InlineDataScanBindData>();
	return data.table_entry;
}

// The three metadata columns, written straight into the output's flat
// vectors — no `Value` in the loop.
void EmitMetadataColumn(const std::vector<InlineDataRow> &rows, duckdb::idx_t offset, duckdb::idx_t count,
                        duckdb::column_t col_id, duckdb::Vector &target) {
	auto data = duckdb::FlatVector::GetDataMutable<int64_t>(target);
	auto &validity = duckdb::FlatVector::ValidityMutable(target);
	for (duckdb::idx_t out_row = 0; out_row < count; out_row++) {
		auto &row = rows[offset + out_row];
		switch (col_id) {
		case 0:
			data[out_row] = static_cast<int64_t>(row.row_id);
			break;
		case 1:
			data[out_row] = static_cast<int64_t>(row.begin_snapshot);
			break;
		default:
			if (!row.has_end_snapshot) {
				validity.SetInvalid(out_row);
				break;
			}
			data[out_row] = static_cast<int64_t>(row.end_snapshot);
			break;
		}
	}
}

// One user column, copied run by run out of the window's decoded chunks. A
// run is a maximal stretch of output rows that is also contiguous in one
// source piece, which in practice is most of the chunk: the scan orders by
// `row_id`, and row ids within a chunk follow insertion order.
void EmitUserColumn(const InlineDataScanGlobalState &state, duckdb::idx_t offset, duckdb::idx_t count,
                    duckdb::idx_t user_col, duckdb::Vector &target) {
	duckdb::idx_t at = 0;
	while (at < count) {
		auto &first = state.rows[offset + at];
		duckdb::idx_t run = 1;
		while (at + run < count) {
			auto &next = state.rows[offset + at + run];
			if (next.piece != first.piece || next.row_in_piece != first.row_in_piece + run) {
				break;
			}
			run++;
		}
		duckdb::VectorOperations::Copy(state.pieces[first.piece]->data[user_col], target, first.row_in_piece + run,
		                               first.row_in_piece, at);
		at += run;
	}
}

void InlineDataScanImpl(duckdb::ClientContext &context, duckdb::TableFunctionInput &data, duckdb::DataChunk &output) {
	auto &bind_data = data.bind_data->Cast<InlineDataScanBindData>();
	auto &state = data.global_state->Cast<InlineDataScanGlobalState>();
	if (state.offset >= state.rows.size() && !RefillInlineWindow(context, bind_data, state)) {
		output.SetChildCardinality(0);
		return;
	}
	duckdb::idx_t count = std::min<duckdb::idx_t>(STANDARD_VECTOR_SIZE, state.rows.size() - state.offset);

	for (duckdb::idx_t out_col = 0; out_col < state.column_ids.size(); out_col++) {
		auto col_id = state.column_ids[out_col];
		auto &target = output.data[out_col];
		if (col_id == duckdb::COLUMN_IDENTIFIER_ROW_ID) {
			// Physical rowids distinguish historical versions sharing a logical id.
			auto rowids = duckdb::FlatVector::GetDataMutable<int64_t>(target);
			for (duckdb::idx_t out_row = 0; out_row < count; out_row++) {
				rowids[out_row] = static_cast<int64_t>(state.emitted + out_row);
			}
			continue;
		}
		if (duckdb::IsVirtualColumn(col_id) || col_id >= kInlineUserColumnStart + bind_data.user_types.size()) {
			// Any other virtual column has no synthesized value; serve an
			// untyped NULL rather than read out of bounds.
			target.SetVectorType(duckdb::VectorType::CONSTANT_VECTOR);
			duckdb::ConstantVector::SetNull(target, true);
			continue;
		}
		if (col_id < kInlineUserColumnStart) {
			EmitMetadataColumn(state.rows, state.offset, count, col_id, target);
			continue;
		}
		EmitUserColumn(state, state.offset, count, col_id - kInlineUserColumnStart, target);
	}

	state.offset += count;
	state.emitted += count;
	output.SetChildCardinality(count);
}

} // namespace

MoraineInlineDataTableEntry::MoraineInlineDataTableEntry(duckdb::Catalog &catalog, duckdb::SchemaCatalogEntry &schema,
                                                         duckdb::CreateTableInfo &info, MoraineCatalogHandle *handle,
                                                         uint64_t table_id, uint64_t schema_version)
    : duckdb::TableCatalogEntry(catalog, schema, info), handle_(handle), table_id_(table_id),
      schema_version_(schema_version), columns_(std::move(info.columns)) {
}

duckdb::unique_ptr<duckdb::BaseStatistics> MoraineInlineDataTableEntry::GetStatistics(duckdb::ClientContext &,
                                                                                      duckdb::column_t) {
	throw duckdb::NotImplementedException("moraine: column statistics are not supported yet");
}

std::vector<duckdb::LogicalType> MoraineInlineDataTableEntry::UserColumnTypes() const {
	std::vector<duckdb::LogicalType> types;
	duckdb::idx_t index = 0;
	for (auto &col : GetColumns().Logical()) {
		if (index >= 3) {
			types.push_back(col.Type());
		}
		index++;
	}
	return types;
}

duckdb::unique_ptr<duckdb::ColumnDataCollection>
MoraineInlineDataTableEntry::ReadProjectedRows(duckdb::ClientContext &context, MoraineCatalogHandle *read_handle,
                                               int32_t scan_kind, uint64_t snapshot, uint64_t start,
                                               const duckdb::vector<duckdb::column_t> &column_ids,
                                               const duckdb::vector<duckdb::LogicalType> &types) const {
	InlineDataScanBindData bind_data;
	bind_data.table_id = table_id_;
	bind_data.schema_version = schema_version_;
	bind_data.user_types = UserColumnTypes();
	InlineDataScanGlobalState state;
	state.read_handle = read_handle;
	duckdb::vector<duckdb::LogicalType> source_types;
	for (auto column : column_ids) {
		bool user_column = !duckdb::IsVirtualColumn(column) && column >= kInlineUserColumnStart;
		source_types.push_back(user_column ? bind_data.user_types.at(column - kInlineUserColumnStart)
		                                   : duckdb::LogicalType::BIGINT);
		state.wants_user_columns |= user_column;
	}
	MoraineError error {};
	if (moraine_inline_scan_open(read_handle, table_id_, scan_kind, snapshot, start, schema_version_,
	                             state.wants_user_columns, &state.cursor, moraine_shim_is_interrupted, &context,
	                             &error) != MORAINE_OK) {
		ThrowMoraineError(error);
	}
	auto result = duckdb::make_uniq<duckdb::ColumnDataCollection>(context, types);
	duckdb::ColumnDataAppendState append;
	result->InitializeAppend(append);
	duckdb::DataChunk source;
	duckdb::DataChunk projected;
	source.Initialize(context, source_types);
	projected.Initialize(context, types);
	while (RefillInlineWindow(context, bind_data, state)) {
		while (state.offset < state.rows.size()) {
			auto count = std::min<duckdb::idx_t>(STANDARD_VECTOR_SIZE, state.rows.size() - state.offset);
			source.Reset();
			projected.Reset();
			for (duckdb::idx_t index = 0; index < column_ids.size(); index++) {
				auto column = column_ids[index];
				if (column < kInlineUserColumnStart) {
					EmitMetadataColumn(state.rows, state.offset, count, column, source.data[index]);
				} else {
					EmitUserColumn(state, state.offset, count, column - kInlineUserColumnStart, source.data[index]);
				}
				if (source_types[index] == types[index]) {
					projected.data[index].Reference(source.data[index]);
				} else {
					duckdb::VectorOperations::DefaultCast(source.data[index], projected.data[index], count);
				}
			}
			projected.SetChildCardinality(count);
			result->Append(append, projected);
			state.offset += count;
		}
	}
	return result;
}

duckdb::TableFunction
MoraineInlineDataTableEntry::GetScanFunction(duckdb::ClientContext &,
                                             duckdb::unique_ptr<duckdb::FunctionData> &bind_data) {
	// Nothing is read here: the scan opens, and its first window arrives,
	// when the plan initializes it — so a bind that never scans, which is
	// how DuckLake probes for the table, costs no store read at all.
	auto scan_bind_data = duckdb::make_uniq<InlineDataScanBindData>();
	scan_bind_data->handle = handle_;
	scan_bind_data->catalog_name = catalog.GetName().GetIdentifierName();
	scan_bind_data->table_id = table_id_;
	scan_bind_data->schema_version = schema_version_;
	scan_bind_data->user_types = UserColumnTypes();
	scan_bind_data->table_entry = this;
	bind_data = std::move(scan_bind_data);

	duckdb::TableFunction function("moraine_inline_data_scan", {}, InlineDataScanImpl, nullptr,
	                               InlineDataScanInitGlobal, nullptr);
	// Required for the zero-real-column probe shape, and real projection
	// pushdown falls out of the same mechanism — which matters more here than
	// for a metadata table: an unasked-for user column is never copied.
	function.projection_pushdown = true;
	function.get_table_entry = InlineDataScanTableEntry;
	return function;
}

duckdb::TableStorageInfo MoraineInlineDataTableEntry::GetStorageInfo(duckdb::ClientContext &) {
	return duckdb::TableStorageInfo();
}

MoraineInlineDeleteTableEntry::MoraineInlineDeleteTableEntry(duckdb::Catalog &catalog,
                                                             duckdb::SchemaCatalogEntry &schema,
                                                             duckdb::CreateTableInfo &info,
                                                             MoraineCatalogHandle *handle, uint64_t table_id)
    : duckdb::TableCatalogEntry(catalog, schema, info), handle_(handle), table_id_(table_id),
      columns_(std::move(info.columns)) {
}

duckdb::unique_ptr<duckdb::BaseStatistics> MoraineInlineDeleteTableEntry::GetStatistics(duckdb::ClientContext &,
                                                                                        duckdb::column_t) {
	throw duckdb::NotImplementedException("moraine: column statistics are not supported yet");
}

// The `(file_id, row_id, begin_snapshot)` rows of
// `ducklake_inlined_delete_<table_id>`. Shared by the scan and by the
// DELETE that resolves rowids back into records, so both see one
// definition of what the table holds — a rowid is an index into this
// output, and two independent materializations could disagree on the
// order.
std::vector<std::vector<duckdb::Value>> ProvideInlineFileDeleteRows(duckdb::ClientContext &context,
                                                                    MoraineCatalogHandle *handle, uint64_t table_id) {
	OwnedArray<MoraineInlineFileDeleteRow> file_deletes(moraine_inline_file_deletes_free);
	MoraineError err {};
	auto code = moraine_inline_file_deletes(handle, table_id, file_deletes.OutItems(), file_deletes.OutLen(),
	                                        moraine_shim_is_interrupted, &context, &err);
	if (code != MORAINE_OK) {
		ThrowMoraineError(err);
	}
	std::vector<std::vector<duckdb::Value>> rows;
	rows.reserve(file_deletes.size());
	for (auto &r : file_deletes) {
		rows.push_back({Bigint(r.file_id), Bigint(r.row_id), Bigint(r.begin_snapshot)});
	}
	return rows;
}

duckdb::TableFunction
MoraineInlineDeleteTableEntry::GetScanFunction(duckdb::ClientContext &context,
                                               duckdb::unique_ptr<duckdb::FunctionData> &bind_data) {
	auto scan_bind_data = duckdb::make_uniq<MetadataScanBindData>();
	auto transaction = catalog.GetCatalogTransaction(context);
	auto read_handle = transaction.transaction->Cast<MoraineTransaction>().ReadHandle();
	scan_bind_data->rows =
	    std::make_shared<const MetadataRows>(ProvideInlineFileDeleteRows(context, read_handle, table_id_));
	scan_bind_data->table_entry = this;
	bind_data = std::move(scan_bind_data);
	return MetadataScanTableFunction();
}

duckdb::TableStorageInfo MoraineInlineDeleteTableEntry::GetStorageInfo(duckdb::ClientContext &) {
	return duckdb::TableStorageInfo();
}

duckdb::unique_ptr<MoraineInlineDataTableEntry>
MakeInlineDataTableEntry(duckdb::Catalog &catalog, duckdb::SchemaCatalogEntry &schema, MoraineCatalogHandle *handle,
                         uint64_t table_id, uint64_t schema_version,
                         const std::vector<DecodedInlineColumn> &user_columns) {
	InlinedColumnNames names(catalog.Cast<MoraineCatalog>().ServesExtendedCatalog());
	auto info = BuildInlineDataTableInfo(schema, table_id, schema_version, user_columns, names);
	return duckdb::make_uniq<MoraineInlineDataTableEntry>(catalog, schema, info, handle, table_id, schema_version);
}

duckdb::unique_ptr<MoraineInlineDeleteTableEntry> MakeInlineDeleteTableEntry(duckdb::Catalog &catalog,
                                                                             duckdb::SchemaCatalogEntry &schema,
                                                                             MoraineCatalogHandle *handle,
                                                                             uint64_t table_id) {
	InlinedColumnNames names(catalog.Cast<MoraineCatalog>().ServesExtendedCatalog());
	duckdb::CreateTableInfo info(schema, duckdb::Identifier(InlinedDeleteTableName(table_id)));
	info.columns.AddColumn(duckdb::ColumnDefinition("file_id", duckdb::LogicalType::BIGINT));
	info.columns.AddColumn(duckdb::ColumnDefinition(duckdb::Identifier(names.row_id), duckdb::LogicalType::BIGINT));
	info.columns.AddColumn(
	    duckdb::ColumnDefinition(duckdb::Identifier(names.begin_snapshot), duckdb::LogicalType::BIGINT));
	return duckdb::make_uniq<MoraineInlineDeleteTableEntry>(catalog, schema, info, handle, table_id);
}

duckdb::unique_ptr<duckdb::CatalogEntry> LookupInlineTableEntry(duckdb::ClientContext &context,
                                                                duckdb::Catalog &catalog,
                                                                duckdb::SchemaCatalogEntry &schema,
                                                                MoraineCatalogHandle *handle, const std::string &name) {
	auto transaction = catalog.GetCatalogTransaction(context);
	auto read_handle = transaction.transaction->Cast<MoraineTransaction>().ReadHandle();
	if (auto parsed = ParseInlinedDataTableName(name)) {
		OwnedArray<MoraineInlineSchemaRow> schemas(moraine_inline_schemas_free);
		MoraineError err {};
		auto code = moraine_inline_schemas(read_handle, parsed->table_id, schemas.OutItems(), schemas.OutLen(),
		                                   moraine_shim_is_interrupted, &context, &err);
		if (code != MORAINE_OK) {
			ThrowMoraineError(err);
		}
		for (auto &row : schemas) {
			if (row.schema_version != parsed->schema_version) {
				continue;
			}
			auto user_columns = DecodeInlineSchema(context, row.arrow_schema, row.arrow_schema_len);
			return MakeInlineDataTableEntry(catalog, schema, handle, parsed->table_id, parsed->schema_version,
			                                user_columns);
		}
		return nullptr;
	}
	if (auto table_id = ParseInlinedDeleteTableName(name)) {
		bool exists = false;
		MoraineError err {};
		auto code = moraine_inline_file_delete_table_exists(read_handle, *table_id, &exists,
		                                                    moraine_shim_is_interrupted, &context, &err);
		if (code != MORAINE_OK) {
			ThrowMoraineError(err);
		}
		if (!exists) {
			return nullptr;
		}
		return MakeInlineDeleteTableEntry(catalog, schema, handle, *table_id);
	}
	return nullptr;
}

} // namespace moraine_duckdb
