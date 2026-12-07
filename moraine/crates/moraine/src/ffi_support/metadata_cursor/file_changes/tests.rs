use std::sync::Arc;

use super::*;
use crate::{
    Catalog, CatalogOptions,
    store::{
        key::{EntityKey, InlineKey, InlineOperation, Key, SysKey},
        proto::{DataFileValue, DeleteFileValue, HeadValue, InlineFileDeleteValue, SnapshotValue},
        value::encode_value,
    },
};

fn snapshot_record(snapshot_id: u64) -> SnapshotValue {
    SnapshotValue {
        snapshot_id,
        changes_made: if snapshot_id == 4 {
            "rewrite_delete:1".into()
        } else {
            String::new()
        },
        ..Default::default()
    }
}

async fn fixture() -> Catalog {
    let catalog = Catalog::open(
        Arc::new(object_store::memory::InMemory::new()),
        CatalogOptions::default(),
    )
    .await
    .unwrap();
    let write = catalog.begin_write_tx().unwrap();
    write
        .put(
            Key::Sys(SysKey::Head).encode(),
            encode_value(&HeadValue {
                snapshot_id: 6,
                batch_seq: 0,
            }),
        )
        .unwrap();
    for snapshot_id in 1..=6 {
        write
            .put(
                Key::Snapshot { snapshot_id }.encode(),
                encode_value(&snapshot_record(snapshot_id)),
            )
            .unwrap();
    }
    for (id, begin, end, partial) in [
        (1, 1, Some(3), None),
        (2, 2, Some(4), None),
        (3, 4, None, None),
        (4, 1, None, Some(5)),
        (5, 5, None, None),
    ] {
        let entity = EntityKey::File {
            table_id: 1,
            data_file_id: id,
        };
        let key = end.map_or_else(|| Key::current(entity), |end| Key::history(entity, end));
        write
            .put(
                key.encode(),
                encode_value(&DataFileValue {
                    table_id: 1,
                    data_file_id: id,
                    begin_snapshot: begin,
                    end_snapshot: end,
                    partial_max: partial,
                    path: format!("data-{id}.parquet"),
                    record_count: 10,
                    ..Default::default()
                }),
            )
            .unwrap();
    }
    for (id, file, begin, end, partial) in [(10, 1, 2, Some(3), None), (11, 4, 3, None, Some(5))] {
        let entity = EntityKey::DeleteFile {
            table_id: 1,
            delete_file_id: id,
        };
        let key = end.map_or_else(|| Key::current(entity), |end| Key::history(entity, end));
        write
            .put(
                key.encode(),
                encode_value(&DeleteFileValue {
                    table_id: 1,
                    delete_file_id: id,
                    data_file_id: file,
                    begin_snapshot: begin,
                    end_snapshot: end,
                    partial_max: partial,
                    path: format!("delete-{id}.parquet"),
                    ..Default::default()
                }),
            )
            .unwrap();
    }
    for (file, row, begin) in [(1, 0, 1), (1, 1, 2), (5, 0, 5)] {
        write
            .put(
                Key::Inline(InlineKey::Live(InlineOperation::FileDelete {
                    table_id: 1,
                    data_file_id: file,
                    row_id: row,
                }))
                .encode(),
                encode_value(&InlineFileDeleteValue {
                    begin_snapshot: begin,
                }),
            )
            .unwrap();
    }
    catalog.commit_write_tx(write).await.unwrap();
    catalog
}

async fn collect(cursor: &mut FileChangeCursor) -> Vec<FileChange> {
    let mut rows = Vec::new();
    loop {
        let page = cursor.next_page().await.unwrap();
        if page.records.is_empty() {
            return rows;
        }
        assert!(!page.retained_memory().is_empty());
        rows.extend(page.records);
    }
}

#[tokio::test]
async fn insertions_preserve_partial_bounds_and_exclude_rewrites() {
    let catalog = fixture().await;
    let mut cursor = FileChangeCursor::open(&catalog, 1, FileChangeKind::Insertions, 2, 5, true)
        .await
        .unwrap();
    let mut rows = collect(&mut cursor).await;
    rows.sort_by_key(|row| row.data.data_file_id);
    assert_eq!(
        rows.iter()
            .map(|row| row.data.data_file_id)
            .collect::<Vec<_>>(),
        [2, 4, 5]
    );
    assert_eq!(rows[1].snapshot_filter_min, Some(2));
    assert_eq!(rows[1].snapshot_filter_max, None);
    assert_eq!(rows[1].snapshot_filter_excluded, [4]);
    let mut cursor = FileChangeCursor::open(&catalog, 1, FileChangeKind::Insertions, 2, 3, true)
        .await
        .unwrap();
    let partial = collect(&mut cursor)
        .await
        .into_iter()
        .find(|row| row.data.data_file_id == 4)
        .unwrap();
    assert_eq!(partial.snapshot_filter_max, Some(3));
    assert!(partial.snapshot_filter_excluded.is_empty());
}

#[tokio::test]
async fn deletions_keep_previous_masks_and_attribute_inline_rows_once() {
    let catalog = fixture().await;
    let mut cursor = FileChangeCursor::open(&catalog, 1, FileChangeKind::Deletions, 2, 5, true)
        .await
        .unwrap();
    let rows = collect(&mut cursor).await;
    assert_eq!(rows.len(), 4);
    let full = rows.iter().find(|row| row.file_deleted).unwrap();
    assert_eq!(full.data.data_file_id, 1);
    assert_eq!(full.snapshot_id, 3);
    assert_eq!(full.previous_delete.as_ref().unwrap().delete_file_id, 10);
    assert_eq!(full.inlined_deletions, [(0, 1), (1, 2)]);
    let partial = rows
        .iter()
        .find(|row| row.data.data_file_id == 1 && !row.file_deleted)
        .unwrap();
    assert!(partial.inlined_deletions.is_empty());
    let inline = rows.iter().find(|row| row.data.data_file_id == 5).unwrap();
    assert_eq!(inline.inlined_deletions, [(0, 5)]);
    assert!(inline.delete.is_none());
    let mut cursor = FileChangeCursor::open(&catalog, 1, FileChangeKind::Deletions, 3, 5, false)
        .await
        .unwrap();
    let rows = collect(&mut cursor).await;
    assert_eq!(rows.len(), 2);
    assert!(rows.iter().all(|row| row.inlined_deletions.is_empty()));
}

#[tokio::test]
async fn changes_keep_the_open_read_point_and_validate_the_end_snapshot() {
    let catalog = fixture().await;
    let mut cursor = FileChangeCursor::open(&catalog, 1, FileChangeKind::Insertions, 5, 5, true)
        .await
        .unwrap();
    let write = catalog.begin_write_tx().unwrap();
    write
        .delete(
            Key::current(EntityKey::File {
                table_id: 1,
                data_file_id: 5,
            })
            .encode(),
        )
        .unwrap();
    write
        .delete(Key::Snapshot { snapshot_id: 5 }.encode())
        .unwrap();
    catalog.commit_write_tx(write).await.unwrap();
    assert!(
        collect(&mut cursor)
            .await
            .iter()
            .any(|row| row.data.data_file_id == 5)
    );
    assert!(matches!(
        FileChangeCursor::open(&catalog, 1, FileChangeKind::Insertions, 0, 5, true).await,
        Err(crate::Error::SnapshotExpired(_))
    ));
    assert!(matches!(
        FileChangeCursor::open(&catalog, 1, FileChangeKind::Insertions, 0, 7, true).await,
        Err(crate::Error::NotFound(_))
    ));
}

#[tokio::test]
async fn one_files_delete_history_spans_bounded_owned_pages() {
    let catalog = fixture().await;
    let write = catalog.begin_write_tx().unwrap();
    write
        .put(
            Key::Sys(SysKey::Head).encode(),
            encode_value(&HeadValue {
                snapshot_id: 140,
                batch_seq: 0,
            }),
        )
        .unwrap();
    for snapshot_id in 7..=140 {
        write
            .put(
                Key::Snapshot { snapshot_id }.encode(),
                encode_value(&SnapshotValue {
                    snapshot_id,
                    ..Default::default()
                }),
            )
            .unwrap();
    }
    for index in 0..130 {
        let snapshot = 7 + index;
        let entity = EntityKey::DeleteFile {
            table_id: 1,
            delete_file_id: 100 + index,
        };
        let end = (index < 129).then_some(snapshot + 1);
        let key = end.map_or_else(|| Key::current(entity), |end| Key::history(entity, end));
        write
            .put(
                key.encode(),
                encode_value(&DeleteFileValue {
                    table_id: 1,
                    data_file_id: 4,
                    delete_file_id: 100 + index,
                    begin_snapshot: snapshot,
                    end_snapshot: end,
                    path: format!("history-{index}.parquet"),
                    ..Default::default()
                }),
            )
            .unwrap();
    }
    catalog.commit_write_tx(write).await.unwrap();
    let mut cursor = FileChangeCursor::open(&catalog, 1, FileChangeKind::Deletions, 7, 140, false)
        .await
        .unwrap();
    let mut counts = Vec::new();
    let mut ids = Vec::new();
    let mut held = Vec::new();
    loop {
        let page = cursor.next_page().await.unwrap();
        if page.records.is_empty() {
            break;
        }
        counts.push(page.records.len());
        ids.extend(
            page.records
                .iter()
                .map(|row| row.delete.as_ref().unwrap().delete_file_id),
        );
        held.push(page);
    }
    drop(cursor);
    assert_eq!(counts, [64, 64, 2]);
    assert_eq!(ids, (100..230).collect::<Vec<_>>());
    assert!(held.iter().all(|page| {
        page.retained_memory()
            .iter()
            .all(|memory| memory.bytes() > 0)
    }));
}
