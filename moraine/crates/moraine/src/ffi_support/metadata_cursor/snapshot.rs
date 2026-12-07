//! Snapshot selection over the cursor's pinned revision and authored expiry.

use super::{MetadataCursor, MetadataPage};
use crate::{Result, ffi_support::SnapshotRecord};

/// A retained snapshot selected by id or commit timestamp.
#[derive(Clone, Copy, Debug)]
pub enum SnapshotSelection {
    /// The exact retained id.
    Version(u64),
    /// The latest timestamp no later than the supplied Unix microseconds.
    AtOrBefore(i64),
    /// The earliest timestamp no earlier than the supplied Unix microseconds.
    AtOrAfter(i64),
}

impl SnapshotSelection {
    fn accepts(self, row: &SnapshotRecord) -> bool {
        match self {
            Self::Version(version) => row.snapshot_id == version,
            Self::AtOrBefore(time) => row.snapshot_time_micros <= time,
            Self::AtOrAfter(time) => row.snapshot_time_micros >= time,
        }
    }

    fn prefers(self, candidate: &SnapshotRecord, previous: &SnapshotRecord) -> bool {
        match self {
            Self::Version(_) => false,
            Self::AtOrBefore(_) => candidate.snapshot_time_micros > previous.snapshot_time_micros,
            Self::AtOrAfter(_) => candidate.snapshot_time_micros < previous.snapshot_time_micros,
        }
    }
}

impl MetadataCursor {
    /// Returns at most one retained snapshot, bounded by the caller's newest
    /// visible id. Timestamp selection does not assume commit-time ordering.
    ///
    /// # Errors
    /// Returns a store, decoding, or cursor-kind error.
    pub async fn select_snapshot(
        &mut self,
        selection: SnapshotSelection,
        newest: u64,
    ) -> Result<MetadataPage<SnapshotRecord>> {
        let mut selected: Option<(SnapshotRecord, _)> = None;
        'pages: loop {
            let page = self.snapshots().await?;
            if page.records.is_empty() {
                break;
            }
            for (record, memory) in page.records.into_iter().zip(page.memory) {
                if record.snapshot_id > newest {
                    break 'pages;
                }
                if selection.accepts(&record)
                    && selected
                        .as_ref()
                        .is_none_or(|(previous, _)| selection.prefers(&record, previous))
                {
                    selected = Some((record, memory));
                    if matches!(selection, SnapshotSelection::Version(_)) {
                        break 'pages;
                    }
                }
            }
        }
        let (records, memory) = match selected {
            Some((record, memory)) => (vec![record], vec![memory]),
            None => (Vec::new(), Vec::new()),
        };
        Ok(MetadataPage { records, memory })
    }
}

#[cfg(test)]
mod tests {
    use std::sync::Arc;

    use super::*;
    use crate::{
        Catalog, CatalogOptions,
        ffi_support::staged::TableKind,
        store::{key::Key, value::encode_value},
    };

    #[tokio::test]
    async fn timestamp_selection_respects_visibility_without_assuming_timestamp_order() {
        let catalog = Catalog::open(
            Arc::new(object_store::memory::InMemory::new()),
            CatalogOptions::default(),
        )
        .await
        .unwrap();
        let write = catalog.begin_write_tx().unwrap();
        for (id, time) in [(1, 200), (2, 100), (3, 300), (4, 150)] {
            write
                .put(
                    Key::Snapshot { snapshot_id: id }.encode(),
                    encode_value(&SnapshotRecord {
                        snapshot_id: id,
                        snapshot_time_micros: time,
                        ..Default::default()
                    }),
                )
                .unwrap();
        }
        catalog.commit_write_tx(write).await.unwrap();
        for (selection, expected) in [
            (SnapshotSelection::Version(2), Some(2)),
            (SnapshotSelection::Version(4), None),
            (SnapshotSelection::AtOrBefore(150), Some(2)),
            (SnapshotSelection::AtOrAfter(150), Some(1)),
            (SnapshotSelection::AtOrBefore(99), None),
            (SnapshotSelection::AtOrAfter(301), None),
        ] {
            let mut cursor = MetadataCursor::open(&catalog, TableKind::Snapshot, None, Some(1))
                .await
                .unwrap();
            let page = cursor.select_snapshot(selection, 3).await.unwrap();
            assert_eq!(
                page.records.first().map(|row| row.snapshot_id),
                expected,
                "{selection:?}"
            );
            assert_eq!(page.records.len(), page.retained_memory().len());
        }
        catalog.close().await.unwrap();
    }
}
