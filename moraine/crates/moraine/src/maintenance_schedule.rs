//! Shared maintenance decisions; callers own execution, leases and retry
//! delays.
use std::{collections::BTreeMap, time::Duration};

use crate::{MaintenanceKind, MaintenanceState, Timestamp};

/// Triggers for one explicitly configured maintenance kind.
///
/// ```
/// use std::time::Duration;
///
/// use moraine::{
///     MaintenanceDue, MaintenanceKind, MaintenancePolicy, MaintenanceState, Timestamp,
/// };
/// let policy = MaintenancePolicy {
///     after_snapshots: Some(256),
///     interval: Some(Duration::from_hours(6)),
/// };
/// assert_eq!(
///     policy.due(
///         &MaintenanceState::default(),
///         MaintenanceKind::Routine,
///         "cleanup-v1",
///         Timestamp::now()
///     ),
///     Some(MaintenanceDue::NoSuccess)
/// );
/// ```
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct MaintenancePolicy {
    /// Run after this many new snapshots. Zero and `None` disable this trigger.
    pub after_snapshots: Option<u64>,
    /// Recheck retention and pending work even when no new snapshots arrive.
    pub interval: Option<Duration>,
}

/// Why a configured maintenance pass is due.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum MaintenanceDue {
    /// No successful pass has certified this kind.
    NoSuccess,
    /// The last success used a different pass definition.
    DefinitionChanged,
    /// Enough new catalog snapshots have arrived.
    Snapshots,
    /// The interval elapsed and the last pass left work.
    PendingWork,
    /// The interval elapsed; age-dependent work must be checked again.
    Periodic,
}

impl MaintenancePolicy {
    /// Decides from one catalog view. Refresh the view after obtaining
    /// execution ownership.
    #[must_use]
    pub fn due(
        self,
        state: &MaintenanceState,
        kind: MaintenanceKind,
        definition: &str,
        now: Timestamp,
    ) -> Option<MaintenanceDue> {
        if self.after_snapshots.is_none_or(|count| count == 0) && self.interval.is_none() {
            return None;
        }
        let Some(success) = state.progress.iter().find(|progress| progress.kind == kind) else {
            return Some(MaintenanceDue::NoSuccess);
        };
        if success.definition != definition {
            return Some(MaintenanceDue::DefinitionChanged);
        }
        let snapshots = state
            .head
            .snapshot_id
            .saturating_sub(success.boundary.snapshot_id);
        if self
            .after_snapshots
            .is_some_and(|count| count > 0 && snapshots >= count)
        {
            return Some(MaintenanceDue::Snapshots);
        }
        let age = u64::try_from(
            now.as_micros()
                .saturating_sub(success.completed_at.as_micros()),
        )
        .unwrap_or(0);
        if self
            .interval
            .is_some_and(|interval| Duration::from_micros(age) >= interval)
        {
            return Some(if success.work_pending {
                MaintenanceDue::PendingWork
            } else {
                MaintenanceDue::Periodic
            });
        }
        None
    }
}

/// Identifies a pass by its sorted maintenance options and SQL literal values.
/// Equivalent literal spellings may conservatively produce different
/// definitions.
#[must_use]
pub fn maintenance_definition<'a>(options: impl IntoIterator<Item = (&'a str, &'a str)>) -> String {
    let options: BTreeMap<_, _> = options
        .into_iter()
        .filter_map(|(name, value)| {
            let name = name.to_ascii_lowercase();
            let name = name.strip_prefix("meta_").unwrap_or(&name);
            if !name.starts_with("maintenance_")
                || matches!(
                    name,
                    "maintenance_interval"
                        | "maintenance_kind"
                        | "maintenance_after_snapshots"
                        | "maintenance_progress"
                )
            {
                return None;
            }
            Some((name.to_owned(), value.trim()))
        })
        .collect();
    let mut definition = String::from("maintenance-v1;");
    for (name, value) in options {
        use std::fmt::Write;
        // Writing to a String cannot fail.
        let _ = write!(definition, "{}:{name}{}:{value}", name.len(), value.len());
    }
    definition
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn definitions_ignore_order_case_and_runner_settings_but_preserve_retention() {
        let first = maintenance_definition([
            ("META_MAINTENANCE_CLEANUP_OLD_FILES", "true"),
            ("maintenance_interval", "10"),
        ]);
        assert_eq!(
            first,
            maintenance_definition([("maintenance_cleanup_old_files", "true")])
        );
        assert_ne!(
            first,
            maintenance_definition([("maintenance_cleanup_old_files", "false")])
        );
    }
}
