//! Durable, bounded maintenance-pass status.

use std::sync::Arc;

use crate::{
    Catalog, MaintenanceBoundary, MaintenanceCoverage, MaintenanceKind, MaintenanceProgress,
    MaintenanceState, MaintenanceStatusPass, MaintenanceStatusStep, ReadOnlyCatalog, Timestamp,
    error::{Error, Result},
    store::{
        key::{Key, SysKey},
        proto::{
            MaintenanceCoverageValue, MaintenanceProgressValue, MaintenanceStatusPassValue,
            MaintenanceStatusStepValue,
        },
        read, value,
    },
    transaction::commit::{self, MAX_COMMIT_ATTEMPTS, StagedWrite},
};

const RETAINED_PASSES: usize = 16;

/// Reads the durable history, newest first.
pub(crate) async fn read(catalog: &ReadOnlyCatalog) -> Result<Vec<MaintenanceStatusPass>> {
    let session = catalog.begin_read().await?;
    let stored = read::read_maintenance_status(session.handle()).await;
    session.finish();

    Ok(stored?
        .unwrap_or_default()
        .passes
        .into_iter()
        .rev()
        .map(decode_pass)
        .collect())
}

/// Reads progress and its comparison head from the same view.
pub(crate) async fn state(catalog: &ReadOnlyCatalog) -> Result<MaintenanceState> {
    let session = catalog.begin_read().await?;
    let head = commit::read_head_value(session.handle()).await?;
    let stored = read::read_maintenance_status(session.handle()).await?;
    session.finish();
    Ok(MaintenanceState {
        head: MaintenanceBoundary {
            snapshot_id: head.snapshot_id,
            batch_seq: head.batch_seq,
        },
        progress: stored
            .unwrap_or_default()
            .progress
            .into_iter()
            .filter_map(|progress| {
                let coverage = decode_coverage(progress.coverage?)?;
                Some(MaintenanceProgress {
                    definition: progress.definition,
                    kind: coverage.kind,
                    boundary: coverage.boundary,
                    completed_at: Timestamp::from_micros(progress.completed_at_micros),
                    work_pending: progress.work_pending,
                })
            })
            .collect(),
    })
}

/// Appends one pass and durably retains the newest bounded window, as a
/// head-preserving commit stamped with the head it was recorded against.
pub(crate) async fn record(catalog: &Catalog, mut pass: MaintenanceStatusPass) -> Result<()> {
    let completed_at = Timestamp::now();
    let store = catalog.store();
    let durability = store.commit_durability();

    for attempt in 0..MAX_COMMIT_ATTEMPTS {
        if attempt > 0 {
            tokio::time::sleep(commit::retry_backoff(attempt)).await;
        }

        let session = store.begin_commit_session().await?;
        let base = commit::read_head_value(session.handle()).await?;
        commit::refuse_mid_migration_at(session.handle(), catalog.projections(), &base).await?;
        let status = read::read_maintenance_status(session.handle()).await?;
        pass.head_snapshot_id = base.snapshot_id;
        pass.head_batch_seq = base.batch_seq;
        let mut status = status.unwrap_or_default();
        if let Some(coverage) = pass.coverage {
            if coverage.boundary.snapshot_id > base.snapshot_id
                || coverage.boundary.batch_seq > base.batch_seq
            {
                return Err(Error::Constraint(
                    "maintenance coverage is ahead of the catalog head".into(),
                ));
            }
            if pass
                .steps
                .iter()
                .all(|step| matches!(step.status.as_str(), "ran" | "skipped"))
            {
                let encoded = encode_coverage(coverage);
                let previous = status.progress.iter().position(|progress| {
                    progress
                        .coverage
                        .as_ref()
                        .is_some_and(|value| value.kind == encoded.kind)
                });
                let newer = previous.is_none_or(|index| {
                    status.progress[index]
                        .coverage
                        .as_ref()
                        .is_none_or(|value| encoded.batch_seq > value.batch_seq)
                });
                if newer {
                    let progress = MaintenanceProgressValue {
                        definition: pass.definition.clone(),
                        coverage: Some(encoded),
                        completed_at_micros: completed_at.as_micros(),
                        work_pending: pass.work_pending,
                    };
                    if let Some(index) = previous {
                        status.progress[index] = progress;
                    } else {
                        status.progress.push(progress);
                    }
                }
            }
        }
        status.passes.push(encode_pass(pass.clone()));
        if status.passes.len() > RETAINED_PASSES {
            let remove = status.passes.len() - RETAINED_PASSES;
            status.passes.drain(..remove);
        }

        let head = base.snapshot_id;
        let mut writes: Vec<StagedWrite> = vec![(
            Key::Sys(SysKey::MaintenanceStatus).encode(),
            Some(value::encode_value(&status)),
        )];
        writes.push(commit::head_stamp(head, base.batch_seq));
        let staged = commit::stage_writes_on(&session, &writes).await?;

        let landed = commit::commit_batch(
            Arc::new(session),
            commit::HeadTransition {
                before: head,
                after: head,
            },
            &writes,
            staged,
            commit::Landing {
                projections: catalog.projections(),
                log: store.commit_log(),
            },
            &durability,
        )
        .await?;
        if matches!(landed, commit::Landed::Committed(_)) {
            return Ok(());
        }
    }

    Err(Error::RetryBudgetExhausted(format!(
        "maintenance status did not settle in {MAX_COMMIT_ATTEMPTS} attempts"
    )))
}

fn encode_pass(pass: MaintenanceStatusPass) -> MaintenanceStatusPassValue {
    MaintenanceStatusPassValue {
        definition: pass.definition,
        started_at_micros: pass.started_at.as_micros(),
        trigger: pass.trigger,
        head_snapshot_id: pass.head_snapshot_id,
        head_batch_seq: pass.head_batch_seq,
        work_pending: pass.work_pending,
        coverage: pass.coverage.map(encode_coverage),
        steps: pass
            .steps
            .into_iter()
            .map(|step| MaintenanceStatusStepValue {
                step: step.step,
                status: step.status,
                detail: step.detail,
            })
            .collect(),
    }
}

fn decode_pass(pass: MaintenanceStatusPassValue) -> MaintenanceStatusPass {
    let mut decoded = MaintenanceStatusPass::new(
        Timestamp::from_micros(pass.started_at_micros),
        pass.trigger,
        pass.steps
            .into_iter()
            .map(|step| MaintenanceStatusStep::new(step.step, step.status, step.detail))
            .collect(),
    );
    decoded.definition = pass.definition;
    decoded.head_snapshot_id = pass.head_snapshot_id;
    decoded.head_batch_seq = pass.head_batch_seq;
    decoded.work_pending = pass.work_pending;
    decoded.coverage = pass.coverage.and_then(decode_coverage);
    decoded
}

fn encode_coverage(coverage: MaintenanceCoverage) -> MaintenanceCoverageValue {
    MaintenanceCoverageValue {
        kind: match coverage.kind {
            MaintenanceKind::Routine => 1,
            MaintenanceKind::Heavy => 2,
        },
        snapshot_id: coverage.boundary.snapshot_id,
        batch_seq: coverage.boundary.batch_seq,
    }
}

fn decode_coverage(value: MaintenanceCoverageValue) -> Option<MaintenanceCoverage> {
    let kind = match value.kind {
        1 => MaintenanceKind::Routine,
        2 => MaintenanceKind::Heavy,
        _ => return None,
    };
    Some(MaintenanceCoverage {
        kind,
        boundary: MaintenanceBoundary {
            snapshot_id: value.snapshot_id,
            batch_seq: value.batch_seq,
        },
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[tokio::test]
    async fn maintenance_writes_do_not_decode_catalog_entities() {
        let catalog = Catalog::open(
            Arc::new(object_store::memory::InMemory::new()),
            crate::CatalogOptions::default(),
        )
        .await
        .unwrap();
        let transaction = catalog.begin_write_tx().unwrap();
        transaction
            .put(
                Key::current(crate::store::key::EntityKey::File {
                    table_id: 99,
                    data_file_id: 1,
                })
                .encode(),
                [0xff],
            )
            .unwrap();
        catalog.commit_write_tx(transaction).await.unwrap();
        record(
            &catalog,
            MaintenanceStatusPass::new(Timestamp::from_micros(1), "test", Vec::new()),
        )
        .await
        .unwrap();
        assert_eq!(read(&catalog).await.unwrap().len(), 1);
        catalog.commit_own_rows_durably(Vec::new()).await.unwrap();
        catalog.close().await.unwrap();
    }
}

#[cfg(test)]
#[path = "maintenance_status/tests.rs"]
mod progress_tests;
