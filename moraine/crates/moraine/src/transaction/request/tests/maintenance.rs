//! Prepared compactions classify races by their input files.

use super::*;

async fn files(catalog: &Catalog) -> (TableId, SnapshotId, Vec<(DataFileId, SnapshotId)>) {
    let (table, mut baseline) = seed_table(catalog, "orders").await;
    let mut files = Vec::new();
    for number in 0..4 {
        let receipt = catalog
            .commit_request(&CommitRequest {
                baseline,
                operations: vec![RequestOperation::RegisterDataFile {
                    placeholder: Placeholder::new(1),
                    table: ObjectRef::Existing(table),
                    file: parquet(&format!("file-{number}.parquet")),
                    mapping: None,
                    column_refs: Vec::new(),
                }],
            })
            .await
            .unwrap();
        let CreatedId::DataFile(file) = receipt.created[0].1 else {
            panic!("expected a file")
        };
        baseline = receipt.snapshot.unwrap();
        files.push((file, baseline));
    }
    (table, baseline, files)
}

fn merge(
    table: TableId,
    baseline: SnapshotId,
    files: &[(DataFileId, SnapshotId)],
    start: usize,
) -> CommitRequest {
    let mut output = parquet(&format!("merged-{start}.parquet"));
    output.record_count = 20;
    CommitRequest {
        baseline,
        operations: vec![RequestOperation::MergeDataFiles {
            table,
            sources: (start..start + 2)
                .map(|i| MergedSource {
                    id: files[i].0,
                    path: format!("file-{i}.parquet"),
                    path_is_relative: true,
                })
                .collect(),
            outputs: vec![FlushedDataFile {
                file: output,
                row_id_start: (start * 10) as u64,
                begin_snapshot: files[start].1,
                partial_max: Some(files[start + 1].1),
            }],
        }],
    }
}

/// Disjoint compactions and deletes preserve prepared output; shared inputs
/// refuse.
#[tokio::test]
async fn prepared_merges_validate_their_source_files() {
    for (compaction, same_input, inline) in [
        (true, false, false),
        (true, true, false),
        (false, false, false),
        (false, true, false),
        (false, false, true),
        (false, true, true),
    ] {
        let catalog = open().await;
        let (table, baseline, files) = files(&catalog).await;
        let prepared = merge(table, baseline, &files, 0);
        let target = if same_input { 0 } else { 2 };
        if compaction {
            catalog
                .commit_request(&merge(table, baseline, &files, target))
                .await
                .unwrap();
        } else if inline {
            catalog
                .commit_request(&CommitRequest {
                    baseline,
                    operations: vec![RequestOperation::InlineFileDelete {
                        table: ObjectRef::Existing(table),
                        data_file: ObjectRef::Existing(files[target].0),
                        row_ids: vec![(target * 10) as u64],
                    }],
                })
                .await
                .unwrap();
        } else {
            register_delete(
                &catalog,
                baseline,
                table,
                files[target].0,
                "delete.parquet",
                None,
            )
            .await
            .unwrap();
        }
        let result = catalog.commit_request(&prepared).await;
        if same_input {
            assert!(
                matches!(result, Err(Error::CommitConflict(_))),
                "{result:?}"
            );
        } else {
            assert!(result.is_ok(), "{result:?}");
        }
        catalog.close().await.unwrap();
    }
}

/// Both delete representations reject a source consumed after their baseline.
#[tokio::test]
async fn stale_delete_targets_are_conflicts() {
    for inline in [false, true] {
        let catalog = open().await;
        let (table, baseline, files) = files(&catalog).await;
        catalog
            .commit_request(&merge(table, baseline, &files, 0))
            .await
            .unwrap();
        let result = if inline {
            catalog
                .commit_request(&CommitRequest {
                    baseline,
                    operations: vec![RequestOperation::InlineFileDelete {
                        table: ObjectRef::Existing(table),
                        data_file: ObjectRef::Existing(files[0].0),
                        row_ids: vec![0],
                    }],
                })
                .await
        } else {
            register_delete(
                &catalog,
                baseline,
                table,
                files[0].0,
                "delete.parquet",
                None,
            )
            .await
        };
        assert!(
            matches!(result, Err(Error::CommitConflict(_))),
            "{result:?}"
        );
        catalog.close().await.unwrap();
    }
}
