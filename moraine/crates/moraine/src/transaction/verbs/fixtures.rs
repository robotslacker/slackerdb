//! Deliberate index-subspace fixtures for unit tests.

use super::*;
use crate::catalog::{FileIndexEntry, FileIndexRemoval};

impl Transaction {
    pub fn register_data_file_fixture(
        &mut self,
        table: TableId,
        file: DataFile,
        index_entries: &[FileIndexEntry],
    ) -> Result<DataFileId> {
        let result = self.register_data_file(table, file)?;
        let start = self.state.data_files[&table.get()][&result.get()]
            .row_id_start
            .unwrap();
        for entry in index_entries {
            let value = &self.state.indexes[&table.get()][&entry.index.get()];
            let shape = IndexShape::of_value(value);
            self.stage_index_entry(
                entry.index.get(),
                &shape,
                start + entry.ordinal,
                &entry.values,
                false,
            )?;
        }
        Ok(result)
    }

    pub fn register_delete_file_fixture(
        &mut self,
        table: TableId,
        file: DeleteFile,
        index_entries: &[FileIndexRemoval],
    ) -> Result<DeleteFileId> {
        let result = self.register_delete_file(table, file)?;
        for entry in index_entries {
            let value = &self.state.indexes[&table.get()][&entry.index.get()];
            let shape = IndexShape::of_value(value);
            self.stage_index_entry(entry.index.get(), &shape, entry.row_id, &entry.values, true)?;
        }
        Ok(result)
    }

    pub fn inline_insert_fixture(
        &mut self,
        table: TableId,
        chunk: &InlineChunk,
        index_entries: &[FileIndexEntry],
    ) -> Result<u64> {
        let result = self.inline_insert(table, chunk)?;
        let start = result;
        for entry in index_entries {
            let value = &self.state.indexes[&table.get()][&entry.index.get()];
            let shape = IndexShape::of_value(value);
            self.stage_index_entry(
                entry.index.get(),
                &shape,
                start + entry.ordinal,
                &entry.values,
                false,
            )?;
        }
        Ok(result)
    }

    pub fn inline_delete_fixture(
        &mut self,
        table: TableId,
        row_id: u64,
        index_entries: &[FileIndexRemoval],
    ) -> Result<()> {
        self.inline_delete(table, row_id)?;
        for entry in index_entries {
            let value = &self.state.indexes[&table.get()][&entry.index.get()];
            let shape = IndexShape::of_value(value);
            self.stage_index_entry(entry.index.get(), &shape, entry.row_id, &entry.values, true)?;
        }
        Ok(())
    }
}

impl Transaction {
    pub fn create_index(
        &mut self,
        table: TableId,
        def: &IndexDef,
        backfill: &[IndexEntry],
    ) -> Result<IndexId> {
        self.create_index_ordered_with_maintenance(
            table,
            def,
            &[],
            IndexMaintenance::Synchronous,
            backfill,
        )
    }

    pub fn create_index_ordered(
        &mut self,
        table: TableId,
        def: &IndexDef,
        orders: &[ColumnOrder],
        backfill: &[IndexEntry],
    ) -> Result<IndexId> {
        self.create_index_ordered_with_maintenance(
            table,
            def,
            orders,
            IndexMaintenance::Synchronous,
            backfill,
        )
    }

    pub fn create_index_ordered_with_maintenance(
        &mut self,
        table: TableId,
        def: &IndexDef,
        orders: &[ColumnOrder],
        maintenance: IndexMaintenance,
        backfill: &[IndexEntry],
    ) -> Result<IndexId> {
        self.create_index_derived(table, def, orders, maintenance, backfill)
    }

    pub fn create_index_staged(&mut self, table: TableId, def: &IndexDef) -> Result<IndexId> {
        self.create_index_staged_ordered(table, def, &[])
    }

    pub fn create_index_staged_ordered(
        &mut self,
        table: TableId,
        def: &IndexDef,
        orders: &[ColumnOrder],
    ) -> Result<IndexId> {
        self.create_index_staged_ordered_with_maintenance(
            table,
            def,
            orders,
            IndexMaintenance::Synchronous,
        )
    }

    pub fn create_index_staged_ordered_with_maintenance(
        &mut self,
        table: TableId,
        def: &IndexDef,
        orders: &[ColumnOrder],
        maintenance: IndexMaintenance,
    ) -> Result<IndexId> {
        self.create_index_staged_derived(table, def, orders, maintenance)
    }

    pub fn build_index_step(
        &mut self,
        index: IndexId,
        batch: &[IndexEntry],
        is_final: bool,
    ) -> Result<IndexState> {
        self.build_index_step_at(index, batch, is_final, None, None)
    }

    pub(crate) fn build_index_source_step(
        &mut self,
        index: IndexId,
        batch: &[IndexEntry],
        is_final: bool,
        source: Option<(u64, u64)>,
        inline: Option<&crate::store::proto::InlineBuildCursorValue>,
    ) -> Result<IndexState> {
        self.build_index_step_at(index, batch, is_final, source, inline)
    }

    fn build_index_step_at(
        &mut self,
        index: IndexId,
        batch: &[IndexEntry],
        is_final: bool,
        source: Option<(u64, u64)>,
        inline: Option<&crate::store::proto::InlineBuildCursorValue>,
    ) -> Result<IndexState> {
        let (table_id, value) = self.building_index(index)?;
        let shape = IndexShape::of_value(&value);
        let mut cursor = value.build_cursor_row_id.unwrap_or(0);
        for entry in batch {
            cursor = cursor.max(entry.row_id);
            self.stage_index_entry(index.get(), &shape, entry.row_id, &entry.values, false)?;
        }

        Ok(self.finish_build_step(
            table_id,
            value,
            cursor,
            batch.is_empty(),
            is_final,
            source,
            inline,
        ))
    }
}
