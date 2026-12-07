#include "metadata_manager.hpp"

#include <algorithm>

#include "storage/ducklake_catalog.hpp"
#include "storage/ducklake_schema_entry.hpp"
#include "storage/ducklake_table_entry.hpp"
#include "storage/ducklake_transaction.hpp"
#include "storage/ducklake_view_entry.hpp"
#include "storage/ducklake_macro_entry.hpp"
#include "storage/ducklake_partition_data.hpp"
#include "storage/ducklake_sort_data.hpp"
#include "storage/ducklake_transaction_state.hpp"
#include "common/ducklake_util.hpp"

#include "duckdb/common/enum_util.hpp"
#include "duckdb/catalog/catalog_entry/macro_catalog_entry.hpp"
#include "duckdb/parser/parsed_data/alter_table_info.hpp"
#include "duckdb/parser/parsed_data/comment_on_column_info.hpp"
#include "duckdb/parser/parsed_data/create_table_info.hpp"
#include "duckdb/parser/parsed_data/create_view_info.hpp"

namespace moraine_duckdb {
namespace {

using Kind = CapturedChange::Kind;

// The field id of a table's root column named `name`, if it exists.
duckdb::optional_idx RootFieldId(const duckdb::DuckLakeTableEntry &table, const duckdb::Identifier &name) {
	if (!table.GetColumns().ColumnExists(name)) {
		return duckdb::optional_idx();
	}
	auto &column = table.GetColumns().GetColumn(name);
	return table.GetFieldData().GetByRootIndex(column.Physical()).GetFieldIndex().index;
}

// DuckLake's name for a partition transform, as its metadata stores it.
duckdb::string TransformName(const duckdb::DuckLakeTransform &transform) {
	if (transform.type == duckdb::DuckLakeTransformType::BUCKET) {
		return duckdb::StringUtil::Format("bucket(%d)", transform.bucket_count);
	}
	return duckdb::DuckLakePartitionUtils::GetTransformName(transform.type);
}

} // namespace

void MoraineMetadataManager::OnCreateSchema(duckdb::DuckLakeSchemaEntry &schema) {
	auto &lake = transaction.GetCatalog();
	CapturedChange change;
	change.kind = Kind::CreateSchema;
	change.id = schema.GetSchemaId().index;
	if (auto parent = schema.ParentDuckLakeSchema()) {
		change.has_parent = true;
		change.schema_id = parent->GetSchemaId().index;
	}
	change.oid = schema.oid;
	change.name = schema.name.GetIdentifierName();
	change.uuid = schema.GetSchemaUUID();
	change.path =
	    duckdb::DuckLakeMetadataManager::GetRelativePath(schema.DataPath(), lake.DataPath(), lake.Separator());
	captured_changes.push_back(std::move(change));
}

void MoraineMetadataManager::OnCreateTable(duckdb::DuckLakeSchemaEntry &schema, const duckdb::CreateTableInfo &info,
                                           const duckdb::DuckLakeTableEntry &table) {
	auto &lake = transaction.GetCatalog();
	CapturedChange change;
	change.kind = Kind::CreateTable;
	change.id = table.GetTableId().index;
	change.oid = table.oid;
	change.schema_id = schema.GetSchemaId().index;
	change.name = info.GetTableName().GetIdentifierName();
	change.uuid = table.GetTableUUID();
	change.path =
	    duckdb::DuckLakeMetadataManager::GetRelativePath(table.DataPath(), schema.DataPath(), lake.Separator());
	auto not_null = table.GetNotNullFields();
	for (auto &column : table.GetColumns().Logical()) {
		auto &field = table.GetFieldData().GetByRootIndex(column.Physical());
		auto converted = duckdb::DuckLakeTableEntry::ConvertColumn(column.Name(), column.Type(), field);
		converted.nulls_allowed = not_null.count(column.Name()) == 0;
		change.columns.push_back(std::move(converted));
	}
	created_tables.insert(change.id);
	local_tables[change.id] = &table;
	auto table_id = change.id;
	captured_changes.push_back(std::move(change));
	// Comments given with the definition tag the placeholder.
	if (!table.comment.IsNull()) {
		CapturedChange comment;
		comment.kind = Kind::SetTag;
		comment.tag_kind = 4;
		comment.id = table_id;
		comment.key = "comment";
		comment.value = table.comment.ToString();
		captured_changes.push_back(std::move(comment));
	}
	auto root_positions = RootPositions(table);
	uint64_t position = 0;
	for (auto &column : table.GetColumns().Logical()) {
		if (!column.Comment().IsNull()) {
			CapturedChange comment;
			comment.kind = Kind::SetColumnTag;
			comment.id = table_id;
			comment.column_id = position;
			comment.column_by_position = true;
			comment.key = "comment";
			comment.value = column.Comment().ToString();
			captured_changes.push_back(std::move(comment));
		}
		position++;
	}
	// Partitioning, sorting, and options given with the definition apply
	// to the placeholder; partition columns are named by position.
	if (auto partition = table.GetPartitionData()) {
		CapturedChange partitioning;
		partitioning.kind = Kind::SetPartitioning;
		partitioning.id = table_id;
		partitioning.column_by_position = true;
		for (auto &field : partition->fields) {
			auto root = root_positions.find(field.field_id.index);
			if (root == root_positions.end()) {
				throw duckdb::NotImplementedException("moraine: partitioning a new table by a nested field");
			}
			partitioning.partition_fields.emplace_back(root->second, TransformName(field.transform));
		}
		captured_changes.push_back(std::move(partitioning));
	}
	if (table.GetSortData() && !table.GetSortData()->fields.empty()) {
		CapturedChange sorting;
		sorting.kind = Kind::SetSorting;
		sorting.id = table_id;
		sorting.awaiting_column = true;
		CompleteCapturedChange(sorting, table);
		captured_changes.push_back(std::move(sorting));
	}
	for (auto &option : table.GetTableOptions()) {
		duckdb::DuckLakeConfigOption config_option;
		config_option.option.key = option.first;
		config_option.option.value = option.second;
		config_option.table_id = duckdb::TableIndex(table_id);
		pending_options.push_back({config_option, false});
	}
}

void MoraineMetadataManager::OnCreateView(duckdb::DuckLakeViewEntry &view) {
	auto info = view.GetInfo();
	auto &view_info = info->Cast<duckdb::CreateViewInfo>();
	CapturedChange change;
	change.kind = Kind::CreateView;
	change.id = view.GetViewId().index;
	change.oid = view.oid;
	change.schema_id = view.ParentSchema().Cast<duckdb::DuckLakeSchemaEntry>().GetSchemaId().index;
	change.name = view.name.GetIdentifierName();
	change.uuid = view.GetViewUUID();
	change.sql = view.GetQuerySQL();
	change.has_aliases = !view.aliases.empty();
	if (change.has_aliases) {
		change.aliases = duckdb::DuckLakeUtil::ToQuotedList(view.aliases);
	}
	auto view_id = change.id;
	captured_changes.push_back(std::move(change));
	if (!view.comment.IsNull()) {
		CapturedChange comment;
		comment.kind = Kind::SetTag;
		comment.tag_kind = 5;
		comment.id = view_id;
		comment.key = "comment";
		comment.value = view.comment.ToString();
		captured_changes.push_back(std::move(comment));
	}
	// Comments given with the definition tag the placeholder's columns.
	for (auto &entry : view_info.column_comments_map) {
		if (entry.second.IsNull()) {
			continue;
		}
		CapturedChange comment;
		comment.kind = Kind::SetViewColumnTag;
		comment.id = view_id;
		comment.column_name = entry.first.GetIdentifierName();
		comment.key = "comment";
		comment.value = entry.second.ToString();
		captured_changes.push_back(std::move(comment));
	}
}

void MoraineMetadataManager::OnCreateMacro(duckdb::MacroCatalogEntry &macro) {
	CapturedChange change;
	change.kind = Kind::CreateMacro;
	// Macros have no id before the commit: a fresh transaction-local id is
	// the placeholder.
	change.id = transaction.GetLocalCatalogId();
	change.oid = macro.oid;
	change.entry_type = macro.type;
	change.schema_id = macro.schema.Cast<duckdb::DuckLakeSchemaEntry>().GetSchemaId().index;
	change.name = macro.name.GetIdentifierName();
	change.macro_info = duckdb::DuckLakeTransactionState::GetMacroInfo(macro);
	captured_changes.push_back(std::move(change));
}

void MoraineMetadataManager::OnAlterEntry(duckdb::CatalogEntry &entry, const duckdb::AlterInfo &info) {
	switch (info.type) {
	case duckdb::AlterType::ALTER_TABLE:
		if (entry.type != duckdb::CatalogType::TABLE_ENTRY) {
			throw duckdb::NotImplementedException("moraine: ALTER TABLE on a %s",
			                                      duckdb::EnumUtil::ToString(entry.type));
		}
		CaptureTableAlteration(entry.Cast<duckdb::DuckLakeTableEntry>(), info.Cast<duckdb::AlterTableInfo>());
		return;
	case duckdb::AlterType::SET_COMMENT:
		CaptureComment(entry, info.Cast<duckdb::SetCommentInfo>());
		return;
	case duckdb::AlterType::SET_COLUMN_COMMENT:
		CaptureColumnComment(entry, info.Cast<duckdb::SetColumnCommentInfo>());
		return;
	case duckdb::AlterType::ALTER_VIEW: {
		auto &alter = info.Cast<duckdb::AlterViewInfo>();
		if (entry.type != duckdb::CatalogType::VIEW_ENTRY ||
		    alter.alter_view_type != duckdb::AlterViewType::RENAME_VIEW) {
			throw duckdb::NotImplementedException("moraine: ALTER VIEW %s",
			                                      duckdb::EnumUtil::ToString(alter.alter_view_type));
		}
		auto view_id = entry.Cast<duckdb::DuckLakeViewEntry>().GetViewId().index;
		auto new_name = alter.Cast<duckdb::RenameViewInfo>().new_view_name.GetIdentifierName();
		if (duckdb::DuckLakeTransaction::IsTransactionLocal(view_id)) {
			// A created view is published under its final name.
			RenameCreatedEntry(Kind::CreateView, view_id, new_name);
			return;
		}
		CapturedChange change;
		change.kind = Kind::RenameView;
		change.id = view_id;
		change.name = new_name;
		captured_changes.push_back(std::move(change));
		return;
	}
	default:
		throw duckdb::NotImplementedException("moraine: ALTER %s", duckdb::EnumUtil::ToString(info.type));
	}
}

void MoraineMetadataManager::RenameCreatedEntry(Kind kind, uint64_t id, const duckdb::string &name) {
	for (auto &captured : captured_changes) {
		if (captured.kind == kind && captured.id == id) {
			captured.name = name;
			return;
		}
	}
	throw duckdb::InternalException("moraine: renamed entry %llu was created outside the manager's hooks", id);
}

void MoraineMetadataManager::CaptureComment(duckdb::CatalogEntry &entry, const duckdb::SetCommentInfo &info) {
	CapturedChange change;
	switch (entry.type) {
	case duckdb::CatalogType::TABLE_ENTRY:
		change.tag_kind = 1;
		change.id = entry.Cast<duckdb::DuckLakeTableEntry>().GetTableId().index;
		break;
	case duckdb::CatalogType::VIEW_ENTRY:
		change.tag_kind = 2;
		change.id = entry.Cast<duckdb::DuckLakeViewEntry>().GetViewId().index;
		break;
	case duckdb::CatalogType::SCHEMA_ENTRY:
		change.tag_kind = 0;
		change.id = entry.Cast<duckdb::DuckLakeSchemaEntry>().GetSchemaId().index;
		break;
	default:
		throw duckdb::NotImplementedException("moraine: COMMENT ON a %s", duckdb::EnumUtil::ToString(entry.type));
	}
	// A created entry is tagged through its placeholder.
	if (duckdb::DuckLakeTransaction::IsTransactionLocal(change.id)) {
		change.tag_kind += 3;
	}
	change.key = "comment";
	if (info.comment_value.IsNull()) {
		change.kind = Kind::RemoveTag;
	} else {
		change.kind = Kind::SetTag;
		change.value = info.comment_value.ToString();
	}
	captured_changes.push_back(std::move(change));
}

void MoraineMetadataManager::CaptureColumnComment(duckdb::CatalogEntry &entry,
                                                  const duckdb::SetColumnCommentInfo &info) {
	if (entry.type == duckdb::CatalogType::VIEW_ENTRY) {
		CapturedChange change;
		change.id = entry.Cast<duckdb::DuckLakeViewEntry>().GetViewId().index;
		change.column_name = info.column_name.GetIdentifierName();
		change.key = "comment";
		if (info.comment_value.IsNull()) {
			change.kind = Kind::RemoveViewColumnTag;
		} else {
			change.kind = Kind::SetViewColumnTag;
			change.value = info.comment_value.ToString();
		}
		captured_changes.push_back(std::move(change));
		return;
	}
	if (entry.type != duckdb::CatalogType::TABLE_ENTRY) {
		throw duckdb::NotImplementedException("moraine: COMMENT ON COLUMN of a %s",
		                                      duckdb::EnumUtil::ToString(entry.type));
	}
	auto &table = entry.Cast<duckdb::DuckLakeTableEntry>();
	CapturedChange change;
	change.id = table.GetTableId().index;
	if (duckdb::DuckLakeTransaction::IsTransactionLocal(change.id)) {
		// A created table's columns are named by position.
		if (!table.GetColumns().ColumnExists(info.column_name)) {
			throw duckdb::InternalException("moraine: commented column %s is not on the table",
			                                info.column_name.GetIdentifierName());
		}
		change.column_id = table.GetColumns().GetColumn(info.column_name).Logical().index;
		change.column_by_position = true;
	} else {
		auto field = RootFieldId(table, info.column_name);
		if (!field.IsValid()) {
			throw duckdb::InternalException("moraine: commented column %s is not a root column",
			                                info.column_name.GetIdentifierName());
		}
		change.column_id = field.GetIndex();
	}
	change.key = "comment";
	if (info.comment_value.IsNull()) {
		change.kind = Kind::RemoveColumnTag;
	} else {
		change.kind = Kind::SetColumnTag;
		change.value = info.comment_value.ToString();
	}
	captured_changes.push_back(std::move(change));
}

void MoraineMetadataManager::CaptureTableAlteration(const duckdb::DuckLakeTableEntry &table,
                                                    const duckdb::AlterTableInfo &alter) {
	CapturedChange change;
	change.id = table.GetTableId().index;
	switch (alter.alter_table_type) {
	case duckdb::AlterTableType::RENAME_TABLE: {
		auto new_name = alter.Cast<duckdb::RenameTableInfo>().new_table_name.GetIdentifierName();
		if (duckdb::DuckLakeTransaction::IsTransactionLocal(change.id)) {
			// A created table is published under its final name.
			RenameCreatedEntry(Kind::CreateTable, change.id, new_name);
			return;
		}
		change.kind = Kind::RenameTable;
		change.name = new_name;
		break;
	}
	case duckdb::AlterTableType::RENAME_COLUMN: {
		auto &rename = alter.Cast<duckdb::RenameColumnInfo>();
		auto field = RootFieldId(table, rename.old_name);
		if (!field.IsValid()) {
			throw duckdb::InternalException("moraine: renamed column %s is not a root column",
			                                rename.old_name.GetIdentifierName());
		}
		change.kind = Kind::RenameColumn;
		change.column_id = field.GetIndex();
		change.name = rename.new_name.GetIdentifierName();
		change.awaiting_column = true;
		break;
	}
	case duckdb::AlterTableType::ADD_COLUMN: {
		auto &add = alter.Cast<duckdb::AddColumnInfo>();
		if (add.if_column_not_exists && table.ColumnExists(add.new_column.Name())) {
			return;
		}
		// The column's field id and defaults arrive with the altered entry.
		change.kind = Kind::AddColumn;
		change.awaiting_column = true;
		break;
	}
	case duckdb::AlterTableType::REMOVE_COLUMN: {
		auto &remove = alter.Cast<duckdb::RemoveColumnInfo>();
		auto field = RootFieldId(table, remove.removed_column);
		if (!field.IsValid()) {
			if (remove.if_column_exists) {
				return;
			}
			throw duckdb::InternalException("moraine: dropped column %s is not a root column",
			                                remove.removed_column.GetIdentifierName());
		}
		change.kind = Kind::DropColumn;
		change.column_id = field.GetIndex();
		break;
	}
	case duckdb::AlterTableType::SET_NOT_NULL:
	case duckdb::AlterTableType::DROP_NOT_NULL:
	case duckdb::AlterTableType::SET_DEFAULT:
		// The altered column's record arrives with the altered entry.
		change.kind = Kind::AlterColumn;
		change.awaiting_column = true;
		break;
	case duckdb::AlterTableType::SET_PARTITIONED_BY:
		change.kind = Kind::SetPartitioning;
		change.awaiting_column = true;
		break;
	case duckdb::AlterTableType::SET_SORTED_BY:
		change.kind = Kind::SetSorting;
		change.awaiting_column = true;
		break;
	case duckdb::AlterTableType::ALTER_COLUMN_TYPE:
	case duckdb::AlterTableType::ADD_FIELD:
	case duckdb::AlterTableType::REMOVE_FIELD:
	case duckdb::AlterTableType::RENAME_FIELD:
		// The fields the change ends and writes arrive with the altered entry.
		change.kind = Kind::ChangedFields;
		change.renames_field = alter.alter_table_type == duckdb::AlterTableType::RENAME_FIELD;
		change.awaiting_column = true;
		break;
	case duckdb::AlterTableType::SET_TABLE_OPTIONS:
	case duckdb::AlterTableType::RESET_TABLE_OPTIONS:
		// The options arrive through the option hooks.
		return;
	default:
		throw duckdb::NotImplementedException("moraine: ALTER TABLE %s",
		                                      duckdb::EnumUtil::ToString(alter.alter_table_type));
	}
	captured_changes.push_back(std::move(change));
}

void MoraineMetadataManager::OnDropEntry(duckdb::CatalogEntry &entry) {
	CapturedChange change;
	switch (entry.type) {
	case duckdb::CatalogType::SCHEMA_ENTRY:
		change.kind = Kind::DropSchema;
		change.id = entry.Cast<duckdb::DuckLakeSchemaEntry>().GetSchemaId().index;
		break;
	case duckdb::CatalogType::TABLE_ENTRY:
		change.kind = Kind::DropTable;
		change.id = entry.Cast<duckdb::DuckLakeTableEntry>().GetTableId().index;
		break;
	case duckdb::CatalogType::VIEW_ENTRY:
		change.kind = Kind::DropView;
		change.id = entry.Cast<duckdb::DuckLakeViewEntry>().GetViewId().index;
		break;
	case duckdb::CatalogType::MACRO_ENTRY:
	case duckdb::CatalogType::TABLE_MACRO_ENTRY: {
		// DuckLake knows a created macro by name, not by a local id.
		auto schema_id = entry.ParentSchema().Cast<duckdb::DuckLakeSchemaEntry>().GetSchemaId();
		if (transaction.GetTransactionLocalEntry(entry.type, schema_id, entry.name)) {
			ForgetCreatedMacro(entry.type, schema_id.index, entry.name.GetIdentifierName());
			return;
		}
		change.kind = Kind::DropMacro;
		change.id = entry.type == duckdb::CatalogType::MACRO_ENTRY
		                ? entry.Cast<duckdb::DuckLakeScalarMacroEntry>().GetIndex().index
		                : entry.Cast<duckdb::DuckLakeTableMacroEntry>().GetIndex().index;
		break;
	}
	default:
		throw duckdb::NotImplementedException("moraine: DROP of a %s", duckdb::EnumUtil::ToString(entry.type));
	}
	// Dropping what this transaction created leaves nothing to publish:
	// the entry's captured changes go with it, and DuckLake forgets the
	// files a dropped local table was given. DuckLake drops a schema's
	// entries before the schema, so none can still name it.
	if (duckdb::DuckLakeTransaction::IsTransactionLocal(change.id)) {
		if (change.kind == Kind::DropSchema) {
			for (auto &captured : captured_changes) {
				bool creates = captured.kind == Kind::CreateTable || captured.kind == Kind::CreateView ||
				               captured.kind == Kind::CreateMacro;
				if (creates && captured.schema_id == change.id) {
					throw duckdb::InternalException("moraine: dropped schema %llu still holds created entries",
					                                change.id);
				}
			}
		}
		ForgetCreatedEntry(change.id);
		return;
	}
	captured_changes.push_back(std::move(change));
}

void MoraineMetadataManager::ForgetCreatedMacro(duckdb::CatalogType type, uint64_t schema_id,
                                                const duckdb::string &name) {
	auto kept = std::remove_if(captured_changes.begin(), captured_changes.end(), [&](const CapturedChange &change) {
		return change.kind == Kind::CreateMacro && change.entry_type == type && change.schema_id == schema_id &&
		       change.name == name;
	});
	if (kept == captured_changes.end()) {
		throw duckdb::InternalException("moraine: dropped macro %s was created outside the manager's hooks", name);
	}
	captured_changes.erase(kept, captured_changes.end());
}

void MoraineMetadataManager::ForgetCreatedEntry(uint64_t id) {
	auto kept = std::remove_if(captured_changes.begin(), captured_changes.end(),
	                           [id](const CapturedChange &change) { return change.id == id; });
	captured_changes.erase(kept, captured_changes.end());
	auto kept_option =
	    std::remove_if(pending_options.begin(), pending_options.end(), [id](const PendingOption &pending) {
		    return (pending.option.table_id.IsValid() && pending.option.table_id.index == id) ||
		           (pending.option.schema_id.IsValid() && pending.option.schema_id.index == id);
	    });
	pending_options.erase(kept_option, pending_options.end());
	created_tables.erase(id);
	local_tables.erase(id);
}

void MoraineMetadataManager::OnEntryChanged(duckdb::CatalogEntry &entry) {
	if (entry.type != duckdb::CatalogType::TABLE_ENTRY) {
		return;
	}
	auto &table = entry.Cast<duckdb::DuckLakeTableEntry>();
	auto table_id = table.GetTableId().index;
	local_tables[table_id] = &table;
	if (captured_changes.empty()) {
		return;
	}
	auto &last = captured_changes.back();
	if (!last.awaiting_column || last.id != table_id) {
		return;
	}
	CompleteCapturedChange(last, table);
	// DuckLake rewrites a sorted table's expressions for a renamed column.
	if (last.kind == Kind::RenameColumn && table.GetSortData()) {
		CapturedChange sorting;
		sorting.kind = Kind::SetSorting;
		sorting.id = table_id;
		sorting.awaiting_column = true;
		CompleteCapturedChange(sorting, table);
		captured_changes.push_back(std::move(sorting));
	}
}

void MoraineMetadataManager::CompleteCapturedChange(CapturedChange &change, const duckdb::DuckLakeTableEntry &table) {
	change.awaiting_column = false;
	switch (change.kind) {
	case Kind::AddColumn:
		change.columns.push_back(table.GetAddColumnInfo());
		return;
	case Kind::AlterColumn: {
		auto field = table.GetLocalChange().field_index;
		change.column_id = field.index;
		change.columns.push_back(table.GetColumnInfo(field));
		return;
	}
	case Kind::SetPartitioning: {
		// A reset is an empty live spec, as DuckLake records it.
		auto partition = table.GetPartitionData();
		if (!partition) {
			return;
		}
		for (auto &field : partition->fields) {
			change.partition_fields.emplace_back(field.field_id.index, TransformName(field.transform));
		}
		return;
	}
	case Kind::ChangedFields: {
		auto &changed = table.GetChangedFields();
		for (auto &field : changed.dropped_fields) {
			change.dropped_fields.push_back(field.index);
		}
		change.new_fields = changed.new_fields;
		return;
	}
	case Kind::SetSorting: {
		auto sort = table.GetSortData();
		if (!sort || sort->fields.empty()) {
			change.kind = Kind::ClearSorting;
			return;
		}
		for (auto &field : sort->fields) {
			duckdb::DuckLakeSortFieldInfo info;
			info.sort_key_index = field.sort_key_index;
			info.expression = field.expression;
			info.dialect = field.dialect;
			info.sort_direction = field.sort_direction;
			info.null_order = field.null_order;
			change.sort_fields.push_back(std::move(info));
		}
		return;
	}
	default:
		return;
	}
}

void MoraineMetadataManager::OnDropFile(duckdb::TableIndex table_id, duckdb::DataFileIndex data_file_id,
                                        const duckdb::string &, duckdb::idx_t row_count, duckdb::idx_t) {
	// A delete that covers a whole committed file drops it instead of
	// writing a delete file; the request expires it with history.
	if (duckdb::DuckLakeTransaction::IsTransactionLocal(table_id.index) ||
	    duckdb::DuckLakeTransaction::IsTransactionLocal(data_file_id.index)) {
		throw duckdb::InternalException("moraine: dropped file %llu of table %llu is not committed", data_file_id.index,
		                                table_id.index);
	}
	dropped_files.push_back(DroppedFile {table_id.index, data_file_id.index, row_count});
}

} // namespace moraine_duckdb
