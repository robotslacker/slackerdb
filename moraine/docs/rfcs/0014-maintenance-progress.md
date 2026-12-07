# Shared maintenance progress

Maintenance reports carry an optional kind (`routine` or `heavy`) and the
catalog boundary captured before the pass starts: snapshot ID and batch
sequence. The recording head remains separate. A pass must never claim a
concurrent commit as covered merely because that commit preceded its report.

`sys/maintenance_status` retains its bounded history and adds at most one
successful progress record per kind. Each contains the captured boundary,
completion time, and whether work remains. A successful pass has only `ran`
or `skipped` steps. Failures remain in history without advancing progress.
A bounded successful pass may advance its examined boundary while leaving
`work_pending`; that flag requires another pass even without new commits.

The report and progress update land in one head-preserving commit. Conflict
retries reread both records. A completion replaces progress only when its
captured batch sequence is newer, so overlapping or delayed completions
cannot regress coverage. A boundary beyond the recording head is rejected.

`ReadOnlyCatalog::maintenance_state` reads the current head and both progress
records from one fixed view. `MaintenanceStatusPass::with_coverage` associates a
report with its starting boundary. The SQL function accepts an explicit `kind`
argument; unclassified manual and timer passes only update history.
`moraine_maintenance_progress('lake')` exposes the retained successes, even when
their reports have left history. Callers configure what each kind runs and its
triggers; core evaluates the shared scheduling rule.

Scheduling counts snapshot changes after coverage, not raw log slots: status
writes preserve the snapshot and must not schedule their own replacement.
Maintenance changes may produce snapshots too, so this deliberately provides
a conservative upper bound on outstanding commits. Folding still counts slots.

The protobuf fields are additive. Missing progress means unknown coverage,
never successful maintenance. Older report writers can discard the added
fields when rewriting the singleton; this safely causes extra work. All
maintenance report writers must be upgraded for progress to remain durable
through a rolling deployment. No file-safety rule depends on these records.

## Shared scheduling

`MaintenancePolicy::due` takes a fixed `MaintenanceState`, kind, exact pass
definition, and current timestamp. A disabled policy never runs. Otherwise
missing success or a changed definition is immediately due. A snapshot threshold
can trigger earlier than the configured interval. The interval triggers even
without newer snapshots or `work_pending`: retained snapshots and files can
become eligible as they age. A future completion timestamp has age zero.
Callers retain their own retry backoff and execution ownership, then reread
progress before running. Read failure defers scheduled work.

Reports and successful progress also store a `definition` string. Missing fields
on older records decode as empty and cannot suppress a defined schedule.
Definitions encode sorted, lowercased maintenance option names and their SQL
literal values, using length prefixes and a version prefix. Cadence, kind and
diagnostic logging are excluded; enabled steps, retention and work bounds are
included. Different literal spellings may conservatively rerun equivalent work.
Secrets and other attach options never enter the definition. The definition
certifies the caller's configured pass, just as `kind` certifies its class; it
is not an authorization token.

The DuckDB timer opts into shared scheduling with
`META_MAINTENANCE_KIND 'routine'` or `'heavy'`, alongside
`META_MAINTENANCE_INTERVAL`. Its definition is derived from evaluated
maintenance options. `META_MAINTENANCE_AFTER_SNAPSHOTS` adds a count trigger,
checked on each timer tick. An unclassified timer retains its existing interval
behavior and does not suppress either shared kind.

`moraine_maintenance` accepts `only_if_due`, `after_snapshots`, `interval_ms`,
and an optional declared `definition` alongside `kind`. Without an explicit
definition it uses the attach's maintenance options. Scheduled execution checks
the shared Rust policy while holding the local pass mutex and captures coverage
from the same catalog read. A skip returns one `schedule, skipped, not due` row
and writes no success. Explicit manual execution remains unconditional. The core
timer has no distributed lease; concurrent timers remain ordinary conflicting
catalog writers. Enterprise runners acquire their existing per-lake lease before
calling the scheduled SQL path. Fencing and file safety remain independent.
