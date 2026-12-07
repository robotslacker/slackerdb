#include "metadata_manager.hpp"

#include "catalog.hpp"
#include "inline_tables.hpp"
#include "settings.hpp"
#include "transaction_manager.hpp"

#include "common/ducklake_name_map.hpp"
#include "common/ducklake_util.hpp"
#include "storage/ducklake_catalog.hpp"
#include "storage/ducklake_catalog_set.hpp"
#include "storage/ducklake_inlined_data.hpp"
#include "storage/ducklake_stats.hpp"
#include "storage/ducklake_variant_stats.hpp"
#include "storage/ducklake_schema_entry.hpp"
#include "storage/ducklake_table_entry.hpp"
#include "storage/ducklake_transaction.hpp"
#include "duckdb/common/types/blob.hpp"
#include "fault.hpp"
#include "duckdb/common/types/column/column_data_collection.hpp"

#include <functional>
#include <memory>

namespace moraine_duckdb {
namespace {

// One cell record under construction; owns the strings its cells borrow.
class CellRecord {
public:
	void U64(uint64_t value) {
		MoraineCell cell {};
		cell.kind = 1;
		cell.u64_value = value;
		cells_.push_back(cell);
	}
	void Bool(bool value) {
		MoraineCell cell {};
		cell.kind = 3;
		cell.bool_value = value;
		cells_.push_back(cell);
	}
	void Null() {
		MoraineCell cell {};
		cells_.push_back(cell);
	}
	void Str(std::string value) {
		strings_.push_back(std::make_unique<std::string>(std::move(value)));
		MoraineCell cell {};
		cell.kind = 4;
		cell.str_value = strings_.back()->c_str();
		cells_.push_back(cell);
	}
	void OptStr(bool present, const std::string &value) {
		if (present) {
			Str(value);
		} else {
			Null();
		}
	}
	void OptBool(bool present, bool value) {
		if (present) {
			Bool(value);
		} else {
			Null();
		}
	}
	void OptU64(bool present, uint64_t value) {
		if (present) {
			U64(value);
		} else {
			Null();
		}
	}
	// An existing object or column reference.
	void Existing(uint64_t id) {
		U64(0);
		U64(id);
	}
	// A reference to an object this request creates.
	void Created(uint64_t placeholder) {
		U64(1);
		U64(placeholder);
	}
	void ExistingColumn(uint64_t id) {
		U64(0);
		U64(id);
		U64(0);
	}
	const MoraineCell *Data() const {
		return cells_.data();
	}
	size_t Size() const {
		return cells_.size();
	}

private:
	std::vector<MoraineCell> cells_;
	std::vector<std::unique_ptr<std::string>> strings_;
};

struct RequestHandle {
	MoraineCommitRequestHandle *request = nullptr;
	RequestHandle() {
		MoraineError error {};
		if (moraine_commit_request_new(&request, &error) != MORAINE_OK) {
			ThrowMoraineError(error);
		}
	}
	~RequestHandle() {
		moraine_commit_request_free(request);
	}
	RequestHandle(const RequestHandle &) = delete;
	RequestHandle &operator=(const RequestHandle &) = delete;

	void Add(int32_t kind, const CellRecord &record) {
		MoraineError error {};
		if (moraine_commit_request_add(request, kind, record.Data(), record.Size(), &error) != MORAINE_OK) {
			ThrowMoraineError(error);
		}
	}
	void AddDetail(int32_t kind, const CellRecord &record) {
		MoraineError error {};
		if (moraine_commit_request_add_detail(request, kind, record.Data(), record.Size(), &error) != MORAINE_OK) {
			ThrowMoraineError(error);
		}
	}
};

struct ArrowBytes {
	MoraineArrowBytes bytes {};
	explicit ArrowBytes(MoraineArrowBytes bytes_p) : bytes(bytes_p) {
	}
	~ArrowBytes() {
		moraine_arrow_bytes_free(bytes);
	}
	ArrowBytes(const ArrowBytes &) = delete;
	ArrowBytes &operator=(const ArrowBytes &) = delete;
};

constexpr int32_t kRegisterDataFile = 19;
constexpr int32_t kDropDataFile = 20;
constexpr int32_t kRegisterDeleteFile = 21;
constexpr int32_t kInlineDelete = 29;
constexpr int32_t kInlineFileDelete = 32;
constexpr int32_t kUpdateTableStats = 23;
constexpr int32_t kUpdateColumnStats = 24;
constexpr int32_t kSetCommitInfo = 31;
constexpr int32_t kCreateSchema = 0;
constexpr int32_t kDropSchema = 1;
constexpr int32_t kCreateTable = 2;
constexpr int32_t kRenameTable = 3;
constexpr int32_t kDropTable = 5;
constexpr int32_t kAddColumn = 6;
constexpr int32_t kRenameColumn = 7;
constexpr int32_t kAlterColumn = 8;
constexpr int32_t kDropColumn = 9;
constexpr int32_t kSetPartitioning = 10;
constexpr int32_t kClearPartitioning = 11;
constexpr int32_t kSetSorting = 12;
constexpr int32_t kClearSorting = 13;
constexpr int32_t kCreateView = 14;
constexpr int32_t kDropView = 16;
constexpr int32_t kCreateMacro = 17;
constexpr int32_t kDropMacro = 18;
constexpr int32_t kSetTag = 25;
constexpr int32_t kRemoveTag = 26;
constexpr int32_t kSetColumnTag = 35;
constexpr int32_t kRemoveColumnTag = 36;
constexpr int32_t kRenameView = 37;
constexpr int32_t kAddField = 38;
constexpr int32_t kNoteDeleteAttempt = 39;
constexpr int32_t kCreateNameMapping = 40;
constexpr int32_t kNameMappingDetail = 12;
constexpr int32_t kRegisterDeleteFileDated = 41;
constexpr int32_t kFlushInlineFileDeletes = 42;
constexpr int32_t kSetViewColumnTag = 43;
constexpr int32_t kRemoveViewColumnTag = 44;
constexpr int32_t kSetOption = 27;
constexpr int32_t kUnsetOption = 28;
constexpr int32_t kPartitionColumnDetail = 1;
constexpr int32_t kSortKeyDetail = 2;
constexpr int32_t kMacroImplementationDetail = 3;
constexpr int32_t kMacroParameterDetail = 4;
constexpr int32_t kColumnDetail = 0;
constexpr int32_t kPartitionValueDetail = 5;
constexpr int32_t kColumnStatsDetail = 6;
constexpr int32_t kVariantStatsDetail = 11;
constexpr int32_t kColumnRefDetail = 8;
constexpr int32_t kFlushInlinedData = 30;
constexpr int32_t kFlushedFileDetail = 7;
constexpr int32_t kMergeDataFiles = 33;
constexpr int32_t kMergedSourceDetail = 9;
constexpr int32_t kRewriteDataFiles = 34;
constexpr int32_t kRewrittenFileDetail = 10;

void OptValue(CellRecord &record, const duckdb::Value &value) {
	record.OptStr(!value.IsNull(), value.IsNull() ? std::string() : value.ToString());
}

// The seven statistics cells of one column, as the request decodes them.
// The value of a SQL string literal DuckLake formatted for its own SQL.
std::string UnquoteSqlLiteral(const std::string &literal) {
	if (literal.size() < 2 || literal.front() != '\'' || literal.back() != '\'') {
		return literal;
	}
	std::string value = literal.substr(1, literal.size() - 2);
	return duckdb::StringUtil::Replace(value, "''", "'");
}

// The base64 text DuckLake stores a file's encryption key as.
std::string Base64Key(const std::string &key) {
	return duckdb::Blob::ToBase64(duckdb::string_t(key));
}

void ColumnStatsCells(CellRecord &record, const duckdb::DuckLakeGlobalColumnStatsInfo &column) {
	record.OptBool(column.has_contains_null, column.contains_null);
	record.OptBool(column.has_contains_nan, column.contains_nan);
	bool has_min = column.has_min && column.min_val.find('\0') == std::string::npos;
	bool has_max = column.has_max && column.max_val.find('\0') == std::string::npos;
	record.OptStr(has_min, column.min_val);
	record.OptStr(has_max, column.max_val);
	record.OptStr(column.has_extra_stats, UnquoteSqlLiteral(column.extra_stats));
	record.OptBool(has_min, column.min_is_exact);
	record.OptBool(has_max, column.max_is_exact);
}

// One column and, in pre-order, its children as column details.
void AddColumnDetails(RequestHandle &request, const duckdb::DuckLakeColumnInfo &column, uint64_t depth) {
	CellRecord record;
	record.Str(column.name.GetIdentifierName());
	record.Str(column.type);
	record.Bool(column.nulls_allowed);
	OptValue(record, column.default_value);
	record.U64(depth);
	record.OptStr(!column.default_value_type.empty(), column.default_value_type);
	record.Str("duckdb");
	OptValue(record, column.initial_default);
	request.AddDetail(kColumnDetail, record);
	for (auto &child : column.children) {
		AddColumnDetails(request, child, depth + 1);
	}
}

// A schema or table the transaction created is a placeholder; else existing.
void ObjectRef(CellRecord &record, uint64_t id) {
	if (duckdb::DuckLakeTransaction::IsTransactionLocal(id)) {
		record.Created(id);
	} else {
		record.Existing(id);
	}
}

// The captured catalog changes, in statement order.
void AddChangedFields(const CapturedChange &change, RequestHandle &request, uint64_t &column_placeholder);

// The tagged column: a created table's column by position, else by field id.
void TaggedColumn(CellRecord &record, const CapturedChange &change) {
	if (change.column_by_position) {
		record.U64(2);
		record.U64(change.id);
		record.U64(change.column_id);
	} else {
		record.ExistingColumn(change.column_id);
	}
}

void AddCapturedChanges(duckdb::vector<CapturedChange> &changes, RequestHandle &request) {
	using Kind = CapturedChange::Kind;
	uint64_t column_placeholder = 1ULL << 62;
	for (auto &change : changes) {
		CellRecord record;
		switch (change.kind) {
		case Kind::CreateSchema:
			record.U64(change.id);
			record.Str(change.name);
			record.Str(change.uuid);
			record.Str(change.path.path);
			record.Bool(change.path.path_is_relative);
			if (change.has_parent) {
				ObjectRef(record, change.schema_id);
			}
			request.Add(kCreateSchema, record);
			break;
		case Kind::DropSchema:
			record.U64(change.id);
			request.Add(kDropSchema, record);
			break;
		case Kind::CreateTable:
			record.U64(change.id);
			ObjectRef(record, change.schema_id);
			record.Str(change.name);
			record.Str(change.uuid);
			record.Str(change.path.path);
			record.Bool(change.path.path_is_relative);
			request.Add(kCreateTable, record);
			for (auto &column : change.columns) {
				AddColumnDetails(request, column, 0);
			}
			break;
		case Kind::DropTable:
			record.U64(change.id);
			request.Add(kDropTable, record);
			break;
		case Kind::RenameTable:
			record.U64(change.id);
			record.Str(change.name);
			request.Add(kRenameTable, record);
			break;
		case Kind::AddColumn:
			change.column_placeholder = column_placeholder++;
			record.U64(change.column_placeholder);
			ObjectRef(record, change.id);
			request.Add(kAddColumn, record);
			for (auto &column : change.columns) {
				AddColumnDetails(request, column, 0);
			}
			break;
		case Kind::RenameColumn:
			ObjectRef(record, change.id);
			record.ExistingColumn(change.column_id);
			record.Str(change.name);
			request.Add(kRenameColumn, record);
			break;
		case Kind::DropColumn:
			ObjectRef(record, change.id);
			record.ExistingColumn(change.column_id);
			request.Add(kDropColumn, record);
			break;
		case Kind::AlterColumn: {
			// Nullability and the default as the altered entry carries them;
			// the type stays.
			auto &column = change.columns[0];
			ObjectRef(record, change.id);
			record.ExistingColumn(change.column_id);
			record.Null();
			record.Bool(column.nulls_allowed);
			record.Bool(true);
			OptValue(record, column.default_value);
			record.OptStr(!column.default_value_type.empty(), column.default_value_type);
			record.Str("duckdb");
			request.Add(kAlterColumn, record);
			break;
		}
		case Kind::SetPartitioning:
			ObjectRef(record, change.id);
			request.Add(kSetPartitioning, record);
			for (auto &field : change.partition_fields) {
				CellRecord detail;
				if (change.column_by_position) {
					detail.U64(2);
					detail.U64(change.id);
					detail.U64(field.first);
				} else {
					detail.ExistingColumn(field.first);
				}
				detail.Str(field.second);
				request.AddDetail(kPartitionColumnDetail, detail);
			}
			break;
		case Kind::ClearPartitioning:
			ObjectRef(record, change.id);
			request.Add(kClearPartitioning, record);
			break;
		case Kind::SetSorting:
			ObjectRef(record, change.id);
			request.Add(kSetSorting, record);
			for (auto &field : change.sort_fields) {
				CellRecord detail;
				detail.Str(field.expression);
				detail.Str(field.dialect);
				detail.Str(field.sort_direction == duckdb::OrderType::DESCENDING ? "DESC" : "ASC");
				detail.Str(field.null_order == duckdb::OrderByNullType::NULLS_FIRST ? "NULLS_FIRST" : "NULLS_LAST");
				request.AddDetail(kSortKeyDetail, detail);
			}
			break;
		case Kind::ClearSorting:
			ObjectRef(record, change.id);
			request.Add(kClearSorting, record);
			break;
		case Kind::CreateView:
			record.U64(change.id);
			ObjectRef(record, change.schema_id);
			record.Str(change.name);
			record.Str("duckdb");
			record.Str(change.sql);
			record.Str(change.uuid);
			record.OptStr(change.has_aliases, change.aliases);
			request.Add(kCreateView, record);
			break;
		case Kind::DropView:
			record.U64(change.id);
			request.Add(kDropView, record);
			break;
		case Kind::CreateMacro:
			record.U64(change.id);
			ObjectRef(record, change.schema_id);
			record.Str(change.name);
			request.Add(kCreateMacro, record);
			for (auto &implementation : change.macro_info.implementations) {
				CellRecord detail;
				detail.Str(implementation.dialect);
				detail.Str(implementation.sql);
				detail.Str(implementation.type);
				request.AddDetail(kMacroImplementationDetail, detail);
				for (auto &parameter : implementation.parameters) {
					CellRecord parameter_detail;
					parameter_detail.Str(parameter.parameter_name.GetIdentifierName());
					parameter_detail.Str(parameter.parameter_type);
					OptValue(parameter_detail, parameter.default_value);
					parameter_detail.Str(parameter.default_value_type);
					request.AddDetail(kMacroParameterDetail, parameter_detail);
				}
			}
			break;
		case Kind::DropMacro:
			record.U64(change.id);
			request.Add(kDropMacro, record);
			break;
		case Kind::SetTag:
			record.U64(change.tag_kind);
			record.U64(change.id);
			record.Str(change.key);
			record.Str(change.value);
			request.Add(kSetTag, record);
			break;
		case Kind::RemoveTag:
			record.U64(change.tag_kind);
			record.U64(change.id);
			record.Str(change.key);
			request.Add(kRemoveTag, record);
			break;
		case Kind::SetColumnTag:
			ObjectRef(record, change.id);
			TaggedColumn(record, change);
			record.Str(change.key);
			record.Str(change.value);
			request.Add(kSetColumnTag, record);
			break;
		case Kind::RemoveColumnTag:
			ObjectRef(record, change.id);
			TaggedColumn(record, change);
			record.Str(change.key);
			request.Add(kRemoveColumnTag, record);
			break;
		case Kind::RenameView:
			record.U64(change.id);
			record.Str(change.name);
			request.Add(kRenameView, record);
			break;
		case Kind::SetViewColumnTag:
			ObjectRef(record, change.id);
			record.Str(change.column_name);
			record.Str(change.key);
			record.Str(change.value);
			request.Add(kSetViewColumnTag, record);
			break;
		case Kind::RemoveViewColumnTag:
			ObjectRef(record, change.id);
			record.Str(change.column_name);
			record.Str(change.key);
			request.Add(kRemoveViewColumnTag, record);
			break;
		case Kind::ChangedFields:
			AddChangedFields(change, request, column_placeholder);
			break;
		}
	}
}

// A field the change re-adds under its old id is a rename or a type change
// of that field; a field it only ends is dropped; the rest are new fields
// beneath an existing or newly added parent.
void AddChangedFields(const CapturedChange &change, RequestHandle &request, uint64_t &column_placeholder) {
	duckdb::unordered_set<uint64_t> dropped(change.dropped_fields.begin(), change.dropped_fields.end());
	duckdb::unordered_set<uint64_t> readded;
	for (auto &field : change.new_fields) {
		if (dropped.count(field.column_info.id.index)) {
			readded.insert(field.column_info.id.index);
		}
	}
	for (auto field : change.dropped_fields) {
		if (readded.count(field)) {
			continue;
		}
		CellRecord record;
		ObjectRef(record, change.id);
		record.ExistingColumn(field);
		request.Add(kDropColumn, record);
	}
	// New fields by DuckLake's provisional id, for the parents of later ones.
	duckdb::unordered_map<uint64_t, uint64_t> placeholders;
	for (auto &field : change.new_fields) {
		auto &column = field.column_info;
		CellRecord record;
		if (readded.count(column.id.index)) {
			ObjectRef(record, change.id);
			record.ExistingColumn(column.id.index);
			if (change.renames_field) {
				record.Str(column.name.GetIdentifierName());
				request.Add(kRenameColumn, record);
				continue;
			}
			record.Str(column.type);
			record.Bool(column.nulls_allowed);
			record.Bool(true);
			OptValue(record, column.default_value);
			record.OptStr(!column.default_value_type.empty(), column.default_value_type);
			record.Str("duckdb");
			record.Bool(true);
			OptValue(record, column.initial_default);
			request.Add(kAlterColumn, record);
			continue;
		}
		auto placeholder = column_placeholder++;
		placeholders[column.id.index] = placeholder;
		record.U64(placeholder);
		ObjectRef(record, change.id);
		auto parent = field.parent_idx.IsValid() ? field.parent_idx.GetIndex() : 0;
		auto added_parent = placeholders.find(parent);
		if (added_parent != placeholders.end()) {
			record.U64(1);
			record.U64(added_parent->second);
			record.U64(0);
		} else {
			record.ExistingColumn(parent);
		}
		request.Add(kAddField, record);
		// The new field's own fields arrive as later entries, each under its
		// parent; only this level's definition goes with the record.
		duckdb::DuckLakeColumnInfo leaf = column;
		leaf.children.clear();
		AddColumnDetails(request, leaf, 0);
	}
}

} // namespace

duckdb::unordered_map<uint64_t, uint64_t> RootPositions(const duckdb::DuckLakeTableEntry &table) {
	duckdb::unordered_map<uint64_t, uint64_t> positions;
	uint64_t position = 0;
	for (auto &column : table.GetColumns().Logical()) {
		positions[table.GetFieldData().GetByRootIndex(column.Physical()).GetFieldIndex().index] = position++;
	}
	return positions;
}

namespace {

// The files this commit dropped from one table, with their rows.
struct DroppedFiles {
	std::set<duckdb::DataFileIndex> ids;
	duckdb::idx_t row_count = 0;
};

DroppedFiles DroppedFrom(const duckdb::vector<DroppedFile> &dropped_files, uint64_t table_id) {
	DroppedFiles dropped;
	for (auto &file : dropped_files) {
		if (file.table_id == table_id) {
			dropped.ids.insert(duckdb::DataFileIndex(file.data_file_id));
			dropped.row_count += file.row_count;
		}
	}
	return dropped;
}

// The cells of a delete file's record after its target: the file, its own
// dating, and the delete file it replaces. A DELETE that replaces a file
// carries the replaced file's start instead, which the core dates it from.
// Returns the kind.
int32_t DeleteFileCells(CellRecord &record, const duckdb::DuckLakeDeleteFile &file, duckdb::DuckLakeCatalog &lake,
                        const duckdb::DuckLakePath &path) {
	record.Str(path.path);
	record.Bool(path.path_is_relative);
	record.Str(duckdb::DeleteFileFormatToString(file.format));
	record.U64(file.delete_count);
	record.U64(file.file_size_bytes);
	record.U64(file.footer_size);
	record.OptStr(!file.encryption_key.empty(), Base64Key(file.encryption_key));
	bool replacing = file.overwritten_delete_file.delete_file_id.IsValid();
	bool dated = file.begin_snapshot.IsValid() && (!replacing || file.source == duckdb::DeleteFileSource::FLUSH);
	if (dated) {
		record.U64(file.begin_snapshot.GetIndex());
		record.OptU64(file.max_snapshot.IsValid(), file.max_snapshot.IsValid() ? file.max_snapshot.GetIndex() : 0);
	}
	if (replacing) {
		// The superseded delete file's record goes, and its file is
		// scheduled for removal by its data-path-relative path.
		auto removed = duckdb::DuckLakeMetadataManager::GetRelativePath(file.overwritten_delete_file.path,
		                                                                lake.DataPath(), lake.Separator());
		record.U64(file.overwritten_delete_file.delete_file_id.index);
		record.Str(removed.path);
		record.Bool(removed.path_is_relative);
		if (!dated) {
			record.OptU64(file.begin_snapshot.IsValid(),
			              file.begin_snapshot.IsValid() ? file.begin_snapshot.GetIndex() : 0);
		}
	}
	return dated ? kRegisterDeleteFileDated : kRegisterDeleteFile;
}

// A data file this request registers, with the delete files written against
// it in the same transaction.
struct AttachedDeletes {
	uint64_t data_file_placeholder;
	const duckdb::DuckLakeDataFile *file;
};

// Registers the delete files attached to the request's own data files; they
// follow every data file, as DuckLake allocates their ids.
void AddAttachedDeletes(RequestHandle &request, const duckdb::vector<AttachedDeletes> &attached, uint64_t table_id,
                        const duckdb::DuckLakeTableEntry &table, duckdb::DuckLakeCatalog &lake, uint64_t &placeholder) {
	for (auto &entry : attached) {
		for (auto &delete_file : entry.file->delete_files) {
			auto path = duckdb::DuckLakeMetadataManager::GetRelativePath(delete_file.file_name, table.DataPath(),
			                                                             lake.Separator());
			CellRecord record;
			record.U64(placeholder++);
			ObjectRef(record, table_id);
			record.Created(entry.data_file_placeholder);
			auto kind = DeleteFileCells(record, delete_file, lake, path);
			request.Add(kind, record);
		}
	}
}

// One flushed data file as a detail of the flush added last.
void AddFlushedFile(RequestHandle &request, const duckdb::DuckLakeDataFile &file, const duckdb::DuckLakeFileInfo &info,
                    const duckdb::DuckLakePath &path, uint64_t placeholder) {
	CellRecord record;
	record.U64(file.flush_row_id_start.GetIndex());
	record.U64(file.begin_snapshot.GetIndex());
	record.OptU64(file.max_partial_file_snapshot.IsValid(),
	              file.max_partial_file_snapshot.IsValid() ? file.max_partial_file_snapshot.GetIndex() : 0);
	record.Str(path.path);
	record.Bool(path.path_is_relative);
	record.Str("parquet");
	record.U64(info.row_count);
	record.U64(info.file_size_bytes);
	record.U64(info.footer_size.IsValid() ? info.footer_size.GetIndex() : 0);
	record.OptStr(!info.encryption_key.empty(), Base64Key(info.encryption_key));
	record.U64(placeholder);
	request.AddDetail(kFlushedFileDetail, record);
}

// The per-column statistics details of one registered or flushed file.
void AddFileColumnStats(RequestHandle &request, const duckdb::DuckLakeFileInfo &info) {
	for (auto &partition : info.partition_values) {
		CellRecord value;
		value.Str(partition.partition_value.IsNull() ? std::string() : partition.partition_value.ToString());
		request.AddDetail(kPartitionValueDetail, value);
	}
	for (auto &column : info.column_stats) {
		auto &stats = column.second;
		CellRecord detail;
		detail.U64(column.first.index);
		detail.U64(stats.column_size_bytes);
		bool counts = stats.has_null_count && stats.has_num_values && stats.null_count <= stats.num_values;
		detail.OptU64(counts, stats.num_values - stats.null_count);
		detail.OptU64(counts, stats.null_count);
		detail.OptStr(stats.has_min, stats.min);
		detail.OptStr(stats.has_max, stats.max);
		detail.OptBool(stats.has_contains_nan, stats.contains_nan);
		std::string extra;
		bool has_extra = stats.extra_stats && !stats.ExtraStatsUnknown() && stats.extra_stats->TrySerialize(extra);
		detail.OptStr(has_extra, UnquoteSqlLiteral(extra));
		request.AddDetail(kColumnStatsDetail, detail);
		if (!has_extra || stats.extra_stats->GetStatsType() != duckdb::DuckLakeExtraStatsType::VARIANT) {
			continue;
		}
		// Each shredded variant field carries statistics of its own.
		auto &variant = static_cast<duckdb::DuckLakeColumnVariantStats &>(*stats.extra_stats);
		for (auto &field : variant.shredded_field_stats) {
			auto &field_stats = field.second.field_stats;
			CellRecord variant_detail;
			variant_detail.Str(field.first);
			variant_detail.Str(duckdb::DuckLakeTypes::ToString(field.second.shredded_type));
			variant_detail.U64(field_stats.column_size_bytes);
			bool field_counts = field_stats.has_null_count && field_stats.has_num_values &&
			                    field_stats.null_count <= field_stats.num_values;
			variant_detail.OptU64(field_counts, field_stats.num_values - field_stats.null_count);
			variant_detail.OptU64(field_counts, field_stats.null_count);
			variant_detail.OptStr(field_stats.has_min, field_stats.min);
			variant_detail.OptStr(field_stats.has_max, field_stats.max);
			variant_detail.OptBool(field_stats.has_contains_nan, field_stats.contains_nan);
			std::string field_extra;
			bool has_field_extra = field_stats.extra_stats && !field_stats.ExtraStatsUnknown() &&
			                       field_stats.extra_stats->TrySerialize(field_extra);
			variant_detail.OptStr(has_field_extra, UnquoteSqlLiteral(field_extra));
			request.AddDetail(kVariantStatsDetail, variant_detail);
		}
	}
}

const duckdb::DuckLakeGlobalColumnStatsInfo *FindColumn(const duckdb::DuckLakeGlobalStatsInfo &stats,
                                                        duckdb::FieldIndex column_id) {
	for (auto &column : stats.column_stats) {
		if (column.column_id == column_id) {
			return &column;
		}
	}
	return nullptr;
}

// The inline table version the rows belong to: the latest registration not
// predating the table's last schema change, else the snapshot's version.
std::optional<uint64_t> RegisteredInlineVersion(const duckdb::DuckLakeTableEntry &table, duckdb::idx_t last_change) {
	std::optional<uint64_t> best;
	for (auto &registration : table.GetInlinedDataTables()) {
		if (registration.schema_version >= last_change && (!best || registration.schema_version > *best)) {
			best = registration.schema_version;
		}
	}
	return best;
}

} // namespace

void MoraineMetadataManager::RecordDataPath(const duckdb::string &stored_path) {
	auto &context = *transaction.GetConnection().context;
	auto &catalog = ResolveMoraineCatalog(context, transaction.GetCatalog().MetadataDatabaseName());
	RequestHandle request;
	CellRecord record;
	record.U64(0);
	record.U64(0);
	record.Str("data_path");
	record.Str(stored_path);
	request.Add(kSetOption, record);
	// An options-only request conflicts with nothing, so any baseline serves.
	MoraineCommitReceipt receipt {};
	MoraineError error {};
	if (moraine_commit_request_submit(catalog.Handle(), request.request, 0, &receipt, moraine_shim_is_interrupted,
	                                  &context, &error) != MORAINE_OK) {
		ThrowMoraineError(error);
	}
	moraine_commit_receipt_free(&receipt);
}

void MoraineMetadataManager::AddFlushes(duckdb::DuckLakeTransaction &flush_transaction,
                                        duckdb::DuckLakeSnapshot transaction_snapshot, void *request_handle,
                                        uint64_t &placeholder) {
	auto &request = *static_cast<RequestHandle *>(request_handle);
	auto &lake = transaction.GetCatalog();
	duckdb::unordered_set<uint64_t> files_placed;
	for (auto &flushed : flush_transaction.GetFlushedInlinedTables()) {
		auto parsed = ParseInlinedDataTableName(flushed.inlined_table.table_name.GetIdentifierName());
		if (!parsed) {
			throw duckdb::InternalException("moraine: typed commit cannot place flushed table %s",
			                                flushed.inlined_table.table_name.GetIdentifierName());
		}
		duckdb::TableIndex table_id(parsed->table_id);
		CellRecord record;
		record.U64(table_id.index);
		record.U64(parsed->schema_version);
		record.U64(flushed.flush_snapshot_id);
		request.Add(kFlushInlinedData, record);
		// The files of a table flushed at several versions all go with the
		// first; every version drains its own chunks.
		if (!flushed.wrote_files || !files_placed.insert(table_id.index).second) {
			continue;
		}
		auto table_entry = lake.GetEntryById(flush_transaction, transaction_snapshot, table_id);
		if (!table_entry) {
			throw duckdb::InternalException("moraine: typed commit lost table %llu", table_id.index);
		}
		auto &table = table_entry->Cast<duckdb::DuckLakeTableEntry>();
		// A file flushed from an older version can carry statistics of a
		// column since dropped, which the table no longer has.
		duckdb::unordered_set<uint64_t> live_fields;
		std::function<void(const duckdb::DuckLakeColumnInfo &)> collect =
		    [&](const duckdb::DuckLakeColumnInfo &column) {
			    live_fields.insert(column.id.index);
			    for (auto &child : column.children) {
				    collect(child);
			    }
		    };
		for (auto &column : table.GetTableColumns()) {
			collect(column);
		}
		duckdb::vector<AttachedDeletes> attached;
		for (auto &entry : flush_transaction.GetLocalChanges().Changes()) {
			if (entry.first != table_id) {
				continue;
			}
			for (auto &file : entry.second.new_data_files) {
				if (!file.flush_row_id_start.IsValid()) {
					continue;
				}
				auto snapshot = transaction_snapshot;
				auto info =
				    duckdb::DuckLakeTransaction::BuildDataFileInfo(file, snapshot, table_id, duckdb::optional_idx());
				for (auto it = info.column_stats.begin(); it != info.column_stats.end();) {
					it = live_fields.count(it->first.index) ? std::next(it) : info.column_stats.erase(it);
				}
				auto path = duckdb::DuckLakeMetadataManager::GetRelativePath(info.file_name, table.DataPath(),
				                                                             lake.Separator());
				auto file_placeholder = placeholder++;
				AddFlushedFile(request, file, info, path, file_placeholder);
				AddFileColumnStats(request, info);
				if (!file.delete_files.empty()) {
					attached.push_back(AttachedDeletes {file_placeholder, &file});
				}
			}
		}
		AddAttachedDeletes(request, attached, table_id.index, table, lake, placeholder);
	}
}

void MoraineMetadataManager::AddMerges(duckdb::DuckLakeTransaction &flush_transaction,
                                       duckdb::DuckLakeSnapshot transaction_snapshot, void *request_handle) {
	auto &request = *static_cast<RequestHandle *>(request_handle);
	auto &lake = transaction.GetCatalog();
	for (auto &entry : flush_transaction.GetLocalChanges().Changes()) {
		auto table_id = entry.first;
		if (entry.second.compactions.empty()) {
			continue;
		}
		auto table_entry = lake.GetEntryById(flush_transaction, transaction_snapshot, table_id);
		if (!table_entry) {
			throw duckdb::InternalException("moraine: typed commit lost table %llu", table_id.index);
		}
		auto &table = table_entry->Cast<duckdb::DuckLakeTableEntry>();
		for (auto &compaction : entry.second.compactions) {
			if (compaction.type != duckdb::CompactionType::MERGE_ADJACENT_TABLES) {
				continue;
			}
			// The output spans the sources' snapshots: it begins where the
			// first did and, for several sources, is partial up to the latest.
			auto begin_snapshot = compaction.source_files[0].file.begin_snapshot;
			duckdb::optional_idx partial_max;
			if (compaction.source_files.size() > 1) {
				for (auto &source : compaction.source_files) {
					auto source_max = source.max_partial_file_snapshot.IsValid()
					                      ? source.max_partial_file_snapshot.GetIndex()
					                      : source.file.begin_snapshot;
					if (!partial_max.IsValid() || source_max > partial_max.GetIndex()) {
						partial_max = source_max;
					}
				}
			}
			CellRecord record;
			record.U64(table_id.index);
			request.Add(kMergeDataFiles, record);
			for (auto &source : compaction.source_files) {
				auto removed = duckdb::DuckLakeMetadataManager::GetRelativePath(source.file.data.path, lake.DataPath(),
				                                                                lake.Separator());
				CellRecord detail;
				detail.U64(source.file.id.index);
				detail.Str(removed.path);
				detail.Bool(removed.path_is_relative);
				request.AddDetail(kMergedSourceDetail, detail);
			}
			duckdb::idx_t output_rows = 0;
			for (auto &written : compaction.written_files) {
				auto snapshot = transaction_snapshot;
				auto info =
				    duckdb::DuckLakeTransaction::BuildDataFileInfo(written, snapshot, table_id, duckdb::optional_idx());
				auto path = duckdb::DuckLakeMetadataManager::GetRelativePath(info.file_name, table.DataPath(),
				                                                             lake.Separator());
				auto row_id_start =
				    compaction.row_id_start.IsValid() ? compaction.row_id_start.GetIndex() + output_rows : 0;
				output_rows += info.row_count;
				CellRecord output;
				output.U64(row_id_start);
				output.U64(begin_snapshot);
				output.OptU64(partial_max.IsValid(), partial_max.IsValid() ? partial_max.GetIndex() : 0);
				output.Str(path.path);
				output.Bool(path.path_is_relative);
				output.Str("parquet");
				output.U64(info.row_count);
				output.U64(info.file_size_bytes);
				output.U64(info.footer_size.IsValid() ? info.footer_size.GetIndex() : 0);
				output.OptStr(!info.encryption_key.empty(), Base64Key(info.encryption_key));
				request.AddDetail(kFlushedFileDetail, output);
				AddFileColumnStats(request, info);
			}
		}
	}
}

void MoraineMetadataManager::AddRewrites(duckdb::DuckLakeTransaction &flush_transaction,
                                         duckdb::DuckLakeSnapshot transaction_snapshot, void *request_handle) {
	auto &request = *static_cast<RequestHandle *>(request_handle);
	auto &lake = transaction.GetCatalog();
	for (auto &entry : flush_transaction.GetLocalChanges().Changes()) {
		auto table_id = entry.first;
		if (entry.second.compactions.empty()) {
			continue;
		}
		auto table_entry = lake.GetEntryById(flush_transaction, transaction_snapshot, table_id);
		if (!table_entry) {
			throw duckdb::InternalException("moraine: typed commit lost table %llu", table_id.index);
		}
		auto &table = table_entry->Cast<duckdb::DuckLakeTableEntry>();
		for (auto &compaction : entry.second.compactions) {
			if (compaction.type != duckdb::CompactionType::REWRITE_DELETES) {
				continue;
			}
			CellRecord record;
			record.U64(table_id.index);
			for (auto &source : compaction.source_files) {
				record.U64(source.file.id.index);
			}
			request.Add(kRewriteDataFiles, record);
			duckdb::idx_t output_rows = 0;
			for (auto &written : compaction.written_files) {
				auto snapshot = transaction_snapshot;
				auto info =
				    duckdb::DuckLakeTransaction::BuildDataFileInfo(written, snapshot, table_id, duckdb::optional_idx());
				auto path = duckdb::DuckLakeMetadataManager::GetRelativePath(info.file_name, table.DataPath(),
				                                                             lake.Separator());
				CellRecord output;
				output.OptU64(compaction.row_id_start.IsValid(),
				              compaction.row_id_start.IsValid() ? compaction.row_id_start.GetIndex() + output_rows : 0);
				output_rows += info.row_count;
				output.Str(path.path);
				output.Bool(path.path_is_relative);
				output.Str("parquet");
				output.U64(info.row_count);
				output.U64(info.file_size_bytes);
				output.U64(info.footer_size.IsValid() ? info.footer_size.GetIndex() : 0);
				output.OptStr(!info.encryption_key.empty(), Base64Key(info.encryption_key));
				request.AddDetail(kRewrittenFileDetail, output);
				AddFileColumnStats(request, info);
			}
		}
	}
}

void MoraineMetadataManager::AddInlineTableRegistrations(
    duckdb::DuckLakeTransaction &flush_transaction, duckdb::DuckLakeSnapshot transaction_snapshot,
    const duckdb::TransactionChangeInformation &transaction_changes, void *request_handle) {
	auto &request = *static_cast<RequestHandle *>(request_handle);
	auto &lake = transaction.GetCatalog();
	auto driving = transaction.context.lock();
	auto &context = *transaction.GetConnection().context;
	// A created or reshaped table that inlines rows gets its inlined-data
	// table at the version this commit mints, as DuckLake registers it.
	auto register_table = [&](const duckdb::DuckLakeTableEntry &table, int32_t table_kind, uint64_t table_id) {
		auto schema_id = table.ParentSchema().Cast<duckdb::DuckLakeSchemaEntry>().GetSchemaId();
		if (!driving ||
		    lake.DataInliningRowLimit(*driving, schema_id, duckdb::TableIndex(table.GetTableId().index)) == 0) {
			return;
		}
		std::vector<DecodedInlineColumn> user_columns;
		for (auto &column : table.GetColumns().Logical()) {
			user_columns.push_back(DecodedInlineColumn {column.Name().GetIdentifierName(), column.Type()});
		}
		ArrowBytes schema(EncodeInlineSchema(context, user_columns));
		MoraineError error {};
		if (moraine_commit_request_inline_table(request.request, table_kind, table_id,
		                                        transaction_snapshot.schema_version + 1, schema.bytes.data,
		                                        schema.bytes.len, &error) != MORAINE_OK) {
			ThrowMoraineError(error);
		}
	};
	for (auto table_id : created_tables) {
		auto local = local_tables.find(table_id);
		if (local != local_tables.end() && local->second) {
			register_table(*local->second, 1, table_id);
		}
	}
	for (auto &table_id : transaction_changes.altered_tables_with_schema_version_changes) {
		if (created_tables.count(table_id.index)) {
			continue;
		}
		auto local = local_tables.find(table_id.index);
		if (local != local_tables.end() && local->second) {
			register_table(*local->second, 0, table_id.index);
		}
	}
}

void MoraineMetadataManager::AddAddedColumnStats(duckdb::DuckLakeTransaction &flush_transaction, void *request_handle) {
	auto &request = *static_cast<RequestHandle *>(request_handle);
	auto &lake = transaction.GetCatalog();
	// A column added to a table with rows carries the statistics of its
	// default for those rows, as DuckLake writes them with the alteration. A
	// table the commit also appends to seeds them into its append instead.
	duckdb::unordered_set<uint64_t> appended;
	for (auto &entry : flush_transaction.GetLocalChanges().Changes()) {
		if (!entry.second.new_data_files.empty() ||
		    (entry.second.new_inlined_data && entry.second.new_inlined_data->data)) {
			appended.insert(entry.first.index);
		}
	}
	for (auto &change : captured_changes) {
		if (change.kind != CapturedChange::Kind::AddColumn || change.columns.empty() ||
		    created_tables.count(change.id) || appended.count(change.id)) {
			continue;
		}
		auto local = local_tables.find(change.id);
		if (local == local_tables.end() || !local->second) {
			continue;
		}
		auto stats = lake.GetTableStats(flush_transaction, duckdb::TableIndex(change.id));
		if (!stats || stats->record_count_unknown || stats->record_count == 0) {
			continue;
		}
		duckdb::set<duckdb::FieldIndex> fields;
		fields.insert(change.columns[0].id);
		duckdb::DuckLakeNewGlobalStats globals;
		globals.stats.column_stats = local->second->GetAddedFieldStats(fields, stats->record_count);
		auto info = duckdb::DuckLakeTransaction::ConvertNewGlobalStats(duckdb::TableIndex(change.id), globals);
		for (auto &column : info.column_stats) {
			CellRecord record;
			record.Existing(change.id);
			record.U64(1);
			record.U64(change.column_placeholder);
			record.U64(0);
			ColumnStatsCells(record, column);
			request.Add(kUpdateColumnStats, record);
		}
	}
}

void MoraineMetadataManager::ReconcileCreatedEntries(const MoraineCommitReceipt &receipt) {
	duckdb::ducklake_entry_oids_t oids;
	for (size_t index = 0; index < receipt.created_len; index++) {
		auto &created = receipt.created[index];
		for (auto &change : captured_changes) {
			if (change.id != created.placeholder || change.oid == 0) {
				continue;
			}
			if (change.kind == CapturedChange::Kind::CreateSchema && created.kind == 0) {
				oids[{duckdb::CatalogType::SCHEMA_ENTRY, created.id}] = change.oid;
			} else if (change.kind == CapturedChange::Kind::CreateTable && created.kind == 1) {
				oids[{duckdb::CatalogType::TABLE_ENTRY, created.id}] = change.oid;
			} else if (change.kind == CapturedChange::Kind::CreateView && created.kind == 3) {
				oids[{duckdb::CatalogType::VIEW_ENTRY, created.id}] = change.oid;
			} else if (change.kind == CapturedChange::Kind::CreateMacro && created.kind == 4) {
				oids[{change.entry_type, created.id}] = change.oid;
			}
		}
	}
	if (!oids.empty()) {
		transaction.GetCatalog().SetEntryOids(oids);
	}
}

bool MoraineMetadataManager::CanSkipSnapshotFetch(const duckdb::TransactionChangeInformation &) const {
	// The request's baseline is the transaction's snapshot, always fetched.
	return false;
}

duckdb::idx_t MoraineMetadataManager::SetConfigOption(const duckdb::DuckLakeConfigOption &option) {
	// Published with the commit; DuckLake only needs the rows the option had.
	pending_options.push_back({option, false});
	auto rows = ConfigOptionRowCount(option);
	return rows == 0 ? 1 : rows;
}

bool MoraineMetadataManager::ResetConfigOption(const duckdb::DuckLakeConfigOption &option) {
	pending_options.push_back({option, true});
	return ConfigOptionRowCount(option) > 0;
}

duckdb::string MoraineMetadataManager::ConfigOptionLockSql() const {
	// DuckLake only tests this for emptiness, to flush an options-only
	// transaction; the request carries the options.
	return pending_options.empty() ? duckdb::string() : duckdb::string("-- options travel with the typed request");
}

bool MoraineMetadataManager::RequestPublishes(duckdb::DuckLakeTransaction &flush_transaction,
                                              const duckdb::TransactionChangeInformation &changes) const {
	if (changes.HasRefChanges() || flush_transaction.ExpiresSnapshotsOnCommit()) {
		throw duckdb::NotImplementedException("moraine: snapshot tags need a DuckLake 2.0 catalog");
	}
	for (auto &change : captured_changes) {
		if (change.awaiting_column) {
			throw duckdb::InternalException("moraine: a captured table change never received its table version");
		}
	}
	duckdb::unordered_set<uint64_t> flushed_tables;
	for (auto &flushed : flush_transaction.GetFlushedInlinedTables()) {
		auto parsed = ParseInlinedDataTableName(flushed.inlined_table.table_name.GetIdentifierName());
		if (!parsed) {
			throw duckdb::InternalException("moraine: typed commit cannot place flushed table %s",
			                                flushed.inlined_table.table_name.GetIdentifierName());
		}
		flushed_tables.insert(parsed->table_id);
	}
	bool publishes = !captured_changes.empty() || !dropped_files.empty() || !pending_options.empty() ||
	                 !changes.tables_delete_attempted.empty() ||
	                 !flush_transaction.GetNewNameMaps().name_maps.empty() ||
	                 !flush_transaction.GetFlushedInlinedFileDeletions().empty();
	for (auto &entry : flush_transaction.GetLocalChanges().Changes()) {
		auto &table_changes = entry.second;
		bool created_here = created_tables.count(entry.first.index) > 0;
		if (duckdb::DuckLakeTransaction::IsTransactionLocal(entry.first.index) && !created_here) {
			throw duckdb::InternalException("moraine: table %llu was created outside the manager's hooks",
			                                entry.first.index);
		}
		for (auto &compaction : table_changes.compactions) {
			bool compacts = compaction.type == duckdb::CompactionType::MERGE_ADJACENT_TABLES ||
			                compaction.type == duckdb::CompactionType::REWRITE_DELETES;
			if (!compacts || compaction.source_files.empty()) {
				throw duckdb::InternalException("moraine: unknown compaction shape on table %llu", entry.first.index);
			}
		}
		publishes |= !table_changes.compactions.empty();
		for (auto &file_entry : table_changes.new_delete_files) {
			for (auto &file : file_entry.second) {
				// A replacing file carries the superseded file's start; a file
				// partial at its end names its own start too.
				bool replacing = file.overwritten_delete_file.delete_file_id.IsValid();
				if (!replacing && file.max_snapshot.IsValid() && !file.begin_snapshot.IsValid()) {
					throw duckdb::InternalException("moraine: delete file %s is dated without a begin snapshot",
					                                file.file_name);
				}
				if (duckdb::DuckLakeTransaction::IsTransactionLocal(file.data_file_id.index)) {
					throw duckdb::InternalException("moraine: delete file %s targets an uncommitted data file",
					                                file.file_name);
				}
			}
		}
		publishes |=
		    !table_changes.new_delete_files.empty() || !table_changes.new_inlined_data_deletes.empty() ||
		    (table_changes.new_inlined_file_deletes && !table_changes.new_inlined_file_deletes->file_deletes.empty());
		for (auto &file : table_changes.new_data_files) {
			bool flushed = file.flush_row_id_start.IsValid();
			if (flushed && !flushed_tables.count(entry.first.index)) {
				throw duckdb::InternalException("moraine: file %s carries flushed row ids outside a flush",
				                                file.file_name);
			}
			if (!flushed && file.max_partial_file_snapshot.IsValid()) {
				throw duckdb::InternalException("moraine: appended file %s is partial", file.file_name);
			}
		}
		publishes |= !table_changes.new_data_files.empty() ||
		             (table_changes.new_inlined_data && table_changes.new_inlined_data->data);
	}
	return publishes;
}

void MoraineMetadataManager::AddBoundsOfDroppedTables(duckdb::DuckLakeTransaction &flush_transaction,
                                                      duckdb::DuckLakeSnapshot snapshot,
                                                      const duckdb::unordered_set<uint64_t> &handled,
                                                      void *request_handle) {
	auto &request = *static_cast<RequestHandle *>(request_handle);
	auto &lake = transaction.GetCatalog();
	duckdb::unordered_set<uint64_t> seen;
	for (auto &dropped_file : dropped_files) {
		auto table_id = duckdb::TableIndex(dropped_file.table_id);
		if (handled.count(table_id.index) || !seen.insert(table_id.index).second) {
			continue;
		}
		auto current = lake.GetTableStats(flush_transaction, table_id);
		auto entry = lake.GetEntryById(flush_transaction, snapshot, table_id);
		if (!current || current->record_count_unknown || !entry) {
			continue;
		}
		auto dropped = DroppedFrom(dropped_files, table_id.index);
		auto recomputed =
		    RecomputeBoundsAfterDrop(flush_transaction, snapshot, entry->Cast<duckdb::DuckLakeTableEntry>(),
		                             dropped.ids, dropped.row_count, *current);
		if (!recomputed) {
			continue;
		}
		duckdb::DuckLakeNewGlobalStats before;
		before.initialized = true;
		before.stats = *current;
		duckdb::DuckLakeNewGlobalStats after;
		after.initialized = true;
		after.stats = std::move(*recomputed);
		auto before_info = duckdb::DuckLakeTransaction::ConvertNewGlobalStats(table_id, before);
		auto after_info = duckdb::DuckLakeTransaction::ConvertNewGlobalStats(table_id, after);
		for (auto &column : after_info.column_stats) {
			auto *baseline = FindColumn(before_info, column.column_id);
			if (!baseline) {
				continue;
			}
			CellRecord record;
			record.Existing(table_id.index);
			record.ExistingColumn(column.column_id.index);
			ColumnStatsCells(record, column);
			ColumnStatsCells(record, *baseline);
			request.Add(kUpdateColumnStats, record);
		}
	}
}

void MoraineMetadataManager::FlushChangesTyped(duckdb::DuckLakeTransaction &flush_transaction,
                                               duckdb::DuckLakeSnapshot transaction_snapshot,
                                               const duckdb::TransactionChangeInformation &transaction_changes) {
	RecordDrivingContext();
	auto &lake = transaction.GetCatalog();
	auto &context = *transaction.GetConnection().context;
	auto &catalog = ResolveMoraineCatalog(context, lake.MetadataDatabaseName());

	RequestHandle request;
	{
		auto &commit_info = flush_transaction.GetCommitInfo();
		CellRecord record;
		OptValue(record, commit_info.author);
		OptValue(record, commit_info.commit_message);
		OptValue(record, commit_info.commit_extra_info);
		request.Add(kSetCommitInfo, record);
	}

	for (auto &dropped : dropped_files) {
		CellRecord record;
		record.U64(dropped.table_id);
		record.U64(dropped.data_file_id);
		request.Add(kDropDataFile, record);
	}
	uint64_t placeholder = 1;
	AddCapturedChanges(captured_changes, request);
	// Options follow the catalog changes: one may scope to a created entry.
	for (auto &pending : pending_options) {
		CellRecord record;
		if (pending.option.table_id.IsValid()) {
			record.U64(duckdb::DuckLakeTransaction::IsTransactionLocal(pending.option.table_id.index) ? 4 : 2);
			record.U64(pending.option.table_id.index);
		} else if (pending.option.schema_id.IsValid()) {
			record.U64(duckdb::DuckLakeTransaction::IsTransactionLocal(pending.option.schema_id.index) ? 3 : 1);
			record.U64(pending.option.schema_id.index);
		} else {
			record.U64(0);
			record.U64(0);
		}
		record.Str(pending.option.option.key);
		if (pending.reset) {
			request.Add(kUnsetOption, record);
		} else {
			record.Str(pending.option.option.value);
			request.Add(kSetOption, record);
		}
	}
	bool schema_changed = flush_transaction.SchemaChangesMade();
	AddInlineTableRegistrations(flush_transaction, transaction_snapshot, transaction_changes, &request);
	AddAddedColumnStats(flush_transaction, &request);
	for (auto &table_id : transaction_changes.tables_delete_attempted) {
		if (transaction_changes.tables_deleted_from.count(table_id) ||
		    transaction_changes.tables_deleted_inlined.count(table_id)) {
			continue;
		}
		CellRecord record;
		ObjectRef(record, table_id.index);
		request.Add(kNoteDeleteAttempt, record);
	}
	for (auto &entry : flush_transaction.GetNewNameMaps().name_maps) {
		auto &mapping = *entry.second;
		CellRecord record;
		record.U64(entry.first.index);
		ObjectRef(record, mapping.table_id.index);
		request.Add(kCreateNameMapping, record);
		std::optional<duckdb::unordered_map<uint64_t, uint64_t>> created_positions;
		if (duckdb::DuckLakeTransaction::IsTransactionLocal(mapping.table_id.index)) {
			auto local = local_tables.find(mapping.table_id.index);
			if (local == local_tables.end() || !local->second) {
				throw duckdb::InternalException(
				    "moraine: name mapping names table %llu, which the manager did not capture",
				    mapping.table_id.index);
			}
			created_positions = RootPositions(*local->second);
		}
		for (auto &column : mapping.FlattenColumns()) {
			CellRecord detail;
			detail.U64(column.column_id);
			detail.Str(column.source_name);
			if (created_positions) {
				// A created table's columns are named by position.
				auto root = created_positions->find(column.target_field_id.index);
				if (root == created_positions->end()) {
					throw duckdb::NotImplementedException("moraine: name mapping onto a nested field of a new table");
				}
				detail.U64(2);
				detail.U64(mapping.table_id.index);
				detail.U64(root->second);
			} else {
				detail.ExistingColumn(column.target_field_id.index);
			}
			detail.OptU64(column.parent_column.IsValid(),
			              column.parent_column.IsValid() ? column.parent_column.GetIndex() : 0);
			detail.Bool(column.hive_partition);
			request.AddDetail(kNameMappingDetail, detail);
		}
	}
	// Files take their ids in emission order: flushed files, each table's
	// data files with the delete files attached to them, standalone delete
	// files, then compaction outputs.
	AddFlushes(flush_transaction, transaction_snapshot, &request, placeholder);
	duckdb::unordered_set<uint64_t> stats_handled;
	for (auto &entry : flush_transaction.GetLocalChanges().Changes()) {
		auto table_id = entry.first;
		auto &table_changes = entry.second;
		bool has_inline = table_changes.new_inlined_data && table_changes.new_inlined_data->data;
		if (table_changes.new_data_files.empty() && !has_inline) {
			continue;
		}
		bool created_here = created_tables.count(table_id.index) > 0;
		auto table_ref = [&](CellRecord &record) {
			if (created_here) {
				record.Created(table_id.index);
			} else {
				record.Existing(table_id.index);
			}
		};
		duckdb::DuckLakeNewGlobalStats before;
		// A table without a statistics row starts from nothing, as a created
		// table does; the request then carries no baseline for it.
		bool has_baseline = false;
		if (!created_here) {
			auto current = lake.GetTableStats(flush_transaction, table_id);
			if (current) {
				if (current->record_count_unknown) {
					throw duckdb::InternalException("moraine: table %llu has no row count", table_id.index);
				}
				before.stats = *current;
				before.initialized = true;
				has_baseline = true;
			}
		}
		auto after = before;

		duckdb::optional_ptr<const duckdb::DuckLakeTableEntry> table_entry;
		auto local = local_tables.find(table_id.index);
		if (local != local_tables.end()) {
			table_entry = local->second;
		} else if (auto committed = lake.GetEntryById(flush_transaction, transaction_snapshot, table_id)) {
			table_entry = &committed->Cast<duckdb::DuckLakeTableEntry>();
		}
		if (!table_entry) {
			throw duckdb::InternalException("moraine: typed commit lost table %llu", table_id.index);
		}
		auto &table = *table_entry;
		if (has_baseline) {
			ResolveNullOnlyBounds(flush_transaction, transaction_snapshot, table, table_changes, after.stats);
		}

		// A column this transaction added starts from its default's statistics
		// for the rows the table had, as DuckLake seeds it before merging.
		duckdb::unordered_map<uint64_t, uint64_t> added_columns;
		if (!created_here && !before.stats.record_count_unknown && before.stats.record_count > 0) {
			for (auto &change : captured_changes) {
				if (change.kind != CapturedChange::Kind::AddColumn || change.id != table_id.index ||
				    change.columns.empty()) {
					continue;
				}
				duckdb::set<duckdb::FieldIndex> fields;
				fields.insert(change.columns[0].id);
				for (auto &seeded : table.GetAddedFieldStats(fields, before.stats.record_count)) {
					before.stats.column_stats.insert(seeded);
					after.stats.column_stats.insert(seeded);
					added_columns[seeded.first.index] = change.column_placeholder;
				}
			}
		}

		duckdb::vector<AttachedDeletes> attached;
		for (auto &file : table_changes.new_data_files) {
			auto snapshot = transaction_snapshot;
			auto info =
			    duckdb::DuckLakeTransaction::BuildDataFileInfo(file, snapshot, table_id, duckdb::optional_idx());
			after.stats.MergeFileStats(file, info.column_stats);
			if (file.flush_row_id_start.IsValid()) {
				// Registered with its flush above; only its statistics fold in here.
				continue;
			}
			auto path =
			    duckdb::DuckLakeMetadataManager::GetRelativePath(info.file_name, table.DataPath(), lake.Separator());

			CellRecord record;
			auto file_placeholder = placeholder++;
			if (!file.delete_files.empty()) {
				attached.push_back(AttachedDeletes {file_placeholder, &file});
			}
			record.U64(file_placeholder);
			table_ref(record);
			record.Str(path.path);
			record.Bool(path.path_is_relative);
			record.Str("parquet");
			record.U64(info.row_count);
			record.U64(info.file_size_bytes);
			record.U64(info.footer_size.IsValid() ? info.footer_size.GetIndex() : 0);
			record.OptStr(!info.encryption_key.empty(), Base64Key(info.encryption_key));
			if (file.mapping_id.IsValid()) {
				ObjectRef(record, file.mapping_id.index);
			}
			request.Add(kRegisterDataFile, record);
			if (created_here) {
				// The file names the table's columns by DuckLake's pre-order field
				// ids, which the commit allocates afresh in the same order.
				for (auto &column : info.column_stats) {
					CellRecord reference;
					reference.U64(column.first.index);
					reference.U64(2);
					reference.U64(table_id.index);
					reference.U64(column.first.index - 1);
					request.AddDetail(kColumnRefDetail, reference);
				}
			}

			for (auto &partition : info.partition_values) {
				CellRecord value;
				value.Str(partition.partition_value.IsNull() ? std::string() : partition.partition_value.ToString());
				request.AddDetail(kPartitionValueDetail, value);
			}
			for (auto &column : info.column_stats) {
				auto &stats = column.second;
				CellRecord detail;
				detail.U64(column.first.index);
				detail.U64(stats.column_size_bytes);
				bool counts = stats.has_null_count && stats.has_num_values && stats.null_count <= stats.num_values;
				detail.OptU64(counts, stats.num_values - stats.null_count);
				detail.OptU64(counts, stats.null_count);
				detail.OptStr(stats.has_min, stats.min);
				detail.OptStr(stats.has_max, stats.max);
				detail.OptBool(stats.has_contains_nan, stats.contains_nan);
				std::string extra;
				bool has_extra =
				    stats.extra_stats && !stats.ExtraStatsUnknown() && stats.extra_stats->TrySerialize(extra);
				detail.OptStr(has_extra, extra);
				request.AddDetail(kColumnStatsDetail, detail);
			}
		}
		AddAttachedDeletes(request, attached, table_id.index, table, lake, placeholder);

		if (has_inline) {
			auto &inlined = *table_changes.new_inlined_data;
			for (auto &column : inlined.column_stats) {
				after.stats.MergeStats(column.first, column.second);
			}
			auto count = inlined.Count();
			after.stats.record_count += count;
			after.stats.next_row_id += count;

			uint64_t schema_version;
			bool registers_inline_table = false;
			if (created_here || transaction_changes.altered_tables_with_schema_version_changes.count(table_id)) {
				// The commit mints the version the table's new shape carries.
				schema_version = transaction_snapshot.schema_version + 1;
			} else {
				auto versions = GetTableSchemaVersions(table_id, transaction_snapshot);
				auto last_change = versions.last_change.IsValid() ? versions.last_change.GetIndex() : 0;
				if (auto registered = RegisteredInlineVersion(table, last_change)) {
					schema_version = *registered;
				} else {
					// A new inline table, as DuckLake places it: at the last
					// shape change, else at the creation when the commit
					// changes schemas anyway, else at a version this commit
					// mints. DuckLake keys its catalog cache on the schema
					// version, so a commit without other schema changes
					// advances it either way.
					if (versions.ChangedSinceCreation()) {
						schema_version = last_change;
					} else if (schema_changed) {
						schema_version = versions.creation.IsValid() ? versions.creation.GetIndex()
						                                             : transaction_snapshot.schema_version;
					} else {
						schema_version = transaction_snapshot.schema_version + 1;
					}
					registers_inline_table = true;
					schema_changed = true;
				}
			}
			std::vector<DecodedInlineColumn> user_columns;
			for (auto &column : table.GetColumns().Logical()) {
				user_columns.push_back(DecodedInlineColumn {column.Name().GetIdentifierName(), column.Type()});
			}
			ArrowBytes schema(EncodeInlineSchema(context, user_columns));
			if (registers_inline_table) {
				MoraineError error {};
				if (moraine_commit_request_inline_table(request.request, 0, table_id.index, schema_version,
				                                        schema.bytes.data, schema.bytes.len, &error) != MORAINE_OK) {
					ThrowMoraineError(error);
				}
			}
			auto insert_rows = [&](duckdb::DataChunk &chunk, duckdb::idx_t offset, duckdb::idx_t rows, bool preserved,
			                       uint64_t row_id_start) {
				ArrowBytes body(EncodeInlineChunkRows(context, chunk, 0, offset, rows));
				MoraineError error {};
				if (moraine_commit_request_inline_insert(request.request, created_here ? 1 : 0, table_id.index,
				                                         schema_version, schema.bytes.data, schema.bytes.len,
				                                         body.bytes.data, body.bytes.len, rows, preserved, row_id_start,
				                                         &error) != MORAINE_OK) {
					ThrowMoraineError(error);
				}
			};
			// Rows that keep their ids go in runs of consecutive ids, as the
			// request takes a start per chunk.
			bool preserved = inlined.HasPreservedRowIds();
			duckdb::idx_t position = 0;
			for (auto &chunk : inlined.data->Chunks()) {
				if (!preserved) {
					insert_rows(chunk, 0, chunk.size(), false, 0);
					continue;
				}
				duckdb::idx_t run_start = 0;
				while (run_start < chunk.size()) {
					auto first = static_cast<uint64_t>(inlined.row_ids[position + run_start]);
					duckdb::idx_t run_end = run_start + 1;
					while (run_end < chunk.size() && static_cast<uint64_t>(inlined.row_ids[position + run_end]) ==
					                                     first + (run_end - run_start)) {
						run_end++;
					}
					insert_rows(chunk, run_start, run_end - run_start, true, first);
					run_start = run_end;
				}
				position += chunk.size();
			}
		}

		auto before_info = duckdb::DuckLakeTransaction::ConvertNewGlobalStats(table_id, before);
		auto after_info = duckdb::DuckLakeTransaction::ConvertNewGlobalStats(table_id, after);
		if (!created_here) {
			// A created table's counts come from the files the commit registers.
			CellRecord record;
			record.Existing(table_id.index);
			record.U64(after_info.record_count);
			record.U64(after_info.table_size_bytes);
			if (has_baseline) {
				record.U64(before_info.record_count);
				record.U64(before_info.table_size_bytes);
			}
			request.Add(kUpdateTableStats, record);
		}
		// The core drops a table's column bounds with a dropped file, since
		// DuckLake's merged bounds would put the dropped rows' bounds back;
		// the exact bounds of what remains replace them where they can be
		// computed. Bounds once dropped otherwise stay unknown: merged from
		// nothing, they would describe this commit's rows alone.
		auto dropped = DroppedFrom(dropped_files, table_id.index);
		bool bounds_unknown =
		    has_baseline && !created_here && before_info.column_stats.empty() && before_info.record_count > 0;
		bool skip_bounds = bounds_unknown;
		if (!dropped.ids.empty()) {
			skip_bounds = true;
			if (has_baseline) {
				if (auto recomputed = RecomputeBoundsAfterDrop(flush_transaction, transaction_snapshot, table,
				                                               dropped.ids, dropped.row_count, before.stats)) {
					duckdb::DuckLakeNewGlobalStats globals;
					globals.initialized = true;
					globals.stats = std::move(*recomputed);
					after_info = duckdb::DuckLakeTransaction::ConvertNewGlobalStats(table_id, globals);
					skip_bounds = false;
				}
			}
		}
		for (auto &column : after_info.column_stats) {
			if (skip_bounds) {
				break;
			}
			// DuckLake only updates the rows a table with statistics has; a
			// column whose statistics were removed stays without them.
			if (!before_info.column_stats.empty() && !created_here && !FindColumn(before_info, column.column_id)) {
				continue;
			}
			CellRecord record;
			table_ref(record);
			auto added = added_columns.find(column.column_id.index);
			if (created_here) {
				record.U64(2);
				record.U64(table_id.index);
				record.U64(column.column_id.index - 1);
			} else if (added != added_columns.end()) {
				record.U64(1);
				record.U64(added->second);
				record.U64(0);
			} else {
				record.ExistingColumn(column.column_id.index);
			}
			ColumnStatsCells(record, column);
			if (auto *baseline = FindColumn(before_info, column.column_id)) {
				ColumnStatsCells(record, *baseline);
			}
			request.Add(kUpdateColumnStats, record);
		}
		stats_handled.insert(table_id.index);
	}
	AddBoundsOfDroppedTables(flush_transaction, transaction_snapshot, stats_handled, &request);

	for (auto &entry : flush_transaction.GetLocalChanges().Changes()) {
		auto table_id = entry.first;
		auto &table_changes = entry.second;
		for (auto &delete_entry : table_changes.new_inlined_data_deletes) {
			for (auto row_id : delete_entry.second->rows) {
				CellRecord record;
				record.Existing(table_id.index);
				record.U64(row_id);
				request.Add(kInlineDelete, record);
			}
		}
		if (table_changes.new_inlined_file_deletes) {
			for (auto &file_entry : table_changes.new_inlined_file_deletes->file_deletes) {
				if (file_entry.second.empty()) {
					continue;
				}
				CellRecord record;
				record.Existing(table_id.index);
				record.Existing(file_entry.first);
				for (auto row_id : file_entry.second) {
					record.U64(row_id);
				}
				request.Add(kInlineFileDelete, record);
			}
		}
		if (table_changes.new_delete_files.empty()) {
			continue;
		}
		auto table_entry = lake.GetEntryById(flush_transaction, transaction_snapshot, table_id);
		if (!table_entry) {
			throw duckdb::InternalException("moraine: typed commit lost table %llu", table_id.index);
		}
		auto &table = table_entry->Cast<duckdb::DuckLakeTableEntry>();
		for (auto &file_entry : table_changes.new_delete_files) {
			for (auto &file : file_entry.second) {
				auto path = duckdb::DuckLakeMetadataManager::GetRelativePath(file.file_name, table.DataPath(),
				                                                             lake.Separator());
				CellRecord record;
				record.U64(placeholder++);
				record.Existing(table_id.index);
				record.Existing(file.data_file_id.index);
				auto kind = DeleteFileCells(record, file, lake, path);
				request.Add(kind, record);
			}
		}
	}
	// A flush of inline file deletions moved those dated at or below its
	// snapshot into the delete files above.
	for (auto &flushed : flush_transaction.GetFlushedInlinedFileDeletions()) {
		CellRecord record;
		record.U64(flushed.first.index);
		record.U64(flushed.second);
		request.Add(kFlushInlineFileDeletes, record);
	}
	AddMerges(flush_transaction, transaction_snapshot, &request);
	AddRewrites(flush_transaction, transaction_snapshot, &request);

	// A fault the driving session armed loses the acknowledgement of this commit.
	{
		auto parent_state = context.registered_state->Get<ParentContextState>(ParentContextState::KEY);
		auto parent = parent_state ? parent_state->parent.lock() : nullptr;
		if (TakeMoraineDroppedCommitAck(parent ? *parent : context)) {
			moraine_fault_drop_next_commit_ack();
		}
	}
	MoraineCommitReceipt receipt {};
	MoraineError error {};
	auto code = moraine_commit_request_submit(catalog.Handle(), request.request, transaction_snapshot.snapshot_id,
	                                          &receipt, moraine_shim_is_interrupted, &context, &error);
	if (code == MORAINE_COMMIT_OUTCOME_UNKNOWN) {
		// The write may have landed: the files it names must survive rollback.
		flush_transaction.SetFilesOwnedByClient();
		std::string message =
		    error.message ? std::string(error.message) : std::string("moraine: commit outcome unknown");
		moraine_error_free(error.message);
		throw duckdb::TransactionException("DuckLake commit outcome unknown; files retained for reconciliation. %s",
		                                   message);
	}
	if (code == MORAINE_COMMIT_CONFLICT) {
		// DuckLake's own wording, which its retry logic and moraine's
		// maintenance driver recognize as a transient refusal.
		std::string message = error.message ? std::string(error.message) : std::string("moraine: commit conflict");
		moraine_error_free(error.message);
		// This request was refused before publication; only its own outputs are unreferenced.
		flush_transaction.CleanupFiles();
		throw duckdb::TransactionException("Transaction conflict - %s", message);
	}
	if (code != MORAINE_OK) {
		ThrowMoraineError(error);
	}
	if (receipt.has_snapshot) {
		lake.SetCommittedSnapshotId(receipt.snapshot_id);
	}
	ReconcileCreatedEntries(receipt);
	moraine_commit_receipt_free(&receipt);
	flush_transaction.ApplyServerSideCommit(transaction_snapshot.schema_version + (schema_changed ? 1 : 0));
}

} // namespace moraine_duckdb
