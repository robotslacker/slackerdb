// Synthesized DuckLake metadata tables, with column shapes matching its catalog schema.
#pragma once

#include <functional>
#include <memory>
#include <optional>
#include <string>
#include <vector>

#include "duckdb.hpp"

#include "duckdb/catalog/catalog_entry/table_catalog_entry.hpp"

#include "moraine_abi.h"

namespace moraine_duckdb {

// SQL rows in column-declaration order.
using MetadataRows = std::vector<std::vector<duckdb::Value>>;

// A declared column; ducklake_type is parsed by MapColumnType.
struct MetadataColumnSpec {
	const char *name;
	const char *ducklake_type;
	bool not_null;
};

// Read and shape committed rows, forwarding the cancellation probe to the core.
using MetadataRowProvider = MetadataRows (*)(MoraineCatalogHandle *handle, MoraineInterruptProbe probe,
                                             void *probe_ctx);

// A synthesized table with no keyspace kind of its own.
constexpr int32_t kNoTableKind = -1;

// Every-version sentinel; zero is a valid snapshot ID.
constexpr uint64_t kEveryVersion = UINT64_MAX;

using MetadataPageProvider = MetadataRows (*)(MoraineMetadataCursor *, MoraineInterruptProbe, void *);

struct MetadataTableSpec {
	const char *name;
	std::vector<MetadataColumnSpec> columns;
	// Rows of a kind the cursors do not page, read whole.
	MetadataRowProvider provider;
	// The keyspace kind the cursor reads, or `kNoTableKind`.
	int32_t table_kind = kNoTableKind;
	// Key columns of a versioned kind. Empty for unversioned kinds.
	std::vector<duckdb::idx_t> end_key_columns;
	// Lifecycle column; meaningful only when end_key_columns is nonempty.
	duckdb::idx_t end_snapshot_column = 0;
	// Table ID column for scoped dumps, or -1 to materialize the whole kind.
	int32_t scope_column = -1;
	// Allows lifecycle filters to skip ended versions at the pinned head.
	bool live_narrowable = false;
	// Pages the kind through a metadata cursor, at the transaction's read
	// point with its staged rows overlaid. Preserve field order: table specs
	// use positional initializers.
	MetadataPageProvider page_provider = nullptr;
	// A bounded prefix of synthetic rows, replayed with the same read handle.
	MetadataRowProvider fixed_page_provider = nullptr;
};

// Every row of the kind as the transaction sees it, its staged rows overlaid.
std::shared_ptr<const MetadataRows> MetadataRowsFor(duckdb::ClientContext &context, duckdb::Catalog &catalog,
                                                    const MetadataTableSpec &spec);

// Whether this store records the catalog version whose shape adds
// 1.1's columns and tables. One read of the store's recorded version.
bool MoraineServesExtendedCatalog(MoraineCatalogHandle *handle);

// The synthesized tables, in the order they're registered. `extended`
// selects the shape catalog version 1.1 declares. Built once per
// shape; returns the same static instance every call for a given shape.
const std::vector<MetadataTableSpec> &MoraineMetadataTableSpecs(bool extended = false);

// A synthesized metadata table. Scans materialize rows through its spec.
class MoraineMetadataTableEntry : public duckdb::TableCatalogEntry {
public:
	MoraineMetadataTableEntry(duckdb::Catalog &catalog, duckdb::SchemaCatalogEntry &schema,
	                          duckdb::CreateTableInfo &info, const MetadataTableSpec &spec,
	                          MoraineCatalogHandle *handle);

	duckdb::unique_ptr<duckdb::BaseStatistics> GetStatistics(duckdb::ClientContext &context,
	                                                         duckdb::column_t column_id) override;
	duckdb::TableFunction GetScanFunction(duckdb::ClientContext &context,
	                                      duckdb::unique_ptr<duckdb::FunctionData> &bind_data) override;
	duckdb::TableStorageInfo GetStorageInfo(duckdb::ClientContext &context) override;

	const MetadataTableSpec &Spec() const {
		return spec_;
	}
	MoraineCatalogHandle *Handle() const {
		return handle_;
	}

private:
	const MetadataTableSpec &spec_;
	MoraineCatalogHandle *handle_;

public:
	// 2.0's `TableCatalogEntry` declares `GetColumns` pure and stores no
	// columns of its own, so every entry owns its list.
	const duckdb::ColumnList &GetColumns() const override {
		return columns_;
	}

private:
	duckdb::ColumnList columns_;
};

// Builds a `MoraineMetadataTableEntry` for every table in
// `MoraineMetadataTableSpecs()` and adds it to `tables` (keyed by name, via
// `emplace` — a same-named entry already present wins, never overwritten).
void PopulateMetadataTables(duckdb::Catalog &catalog, duckdb::SchemaCatalogEntry &schema, MoraineCatalogHandle *handle,
                            duckdb::case_insensitive_map_t<duckdb::unique_ptr<duckdb::CatalogEntry>> &tables);

// Bind data for a metadata-shaped scan: every row is materialized up front
// (these tables are metadata/inline-registry sized, not data-sized). Shared
// by the synthesized `ducklake_*` tables (this file) and the dynamic
// inline-table entries (inline_tables.cpp), which scan the same way.
struct MetadataScanBindData : public duckdb::FunctionData {
	// Shared with row-ID resolution; null for scans deferred until InitGlobal.
	std::shared_ptr<const MetadataRows> rows;
	// Null for inline tables. InitGlobal re-resolves catalog_name and checks
	// pointer identity before dereferencing: PREPARE can outlive DETACH.
	const MetadataTableSpec *spec = nullptr;
	duckdb::Catalog *catalog = nullptr;
	std::string catalog_name;
	// Pushed lifecycle bound; unset reads every version.
	duckdb::optional_idx live_bound;
	// Pushed `snapshot_id` floor for the snapshot tables; unset reads every snapshot.
	duckdb::optional_idx snapshot_floor;
	// Pushed table-ID equality; unset scans the whole kind.
	duckdb::optional_idx scope;
	// Exposed through get_bind_info for UPDATE/DELETE base-table resolution.
	duckdb::optional_ptr<duckdb::TableCatalogEntry> table_entry;

	duckdb::unique_ptr<duckdb::FunctionData> Copy() const override;
	bool Equals(const duckdb::FunctionData &other) const override;
};

// Builds the reusable eager-materialized-rows TableFunction. No `bind`
// callback (as in `MoraineScanFunction`, scan.hpp): the caller already
// produces complete `MetadataScanBindData` itself.
duckdb::TableFunction MetadataScanTableFunction();

} // namespace moraine_duckdb
