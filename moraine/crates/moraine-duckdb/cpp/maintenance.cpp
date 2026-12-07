#include "maintenance.hpp"

#include "duckdb/main/client_context_state.hpp"

#include "duckdb/main/connection_manager.hpp"
#include "duckdb/main/database_manager.hpp"
#include "duckdb/main/extension/extension_loader.hpp"
#include "duckdb/planner/extension_callback.hpp"

#include "catalog.hpp"
#include "moraine_abi.h"
#include "owned_array.hpp"

#include <algorithm>
#include <fstream>
#include <iostream>
#include <map>

namespace moraine_duckdb {

namespace {

// The DuckLake steps a pass runs, in order, with the parameters each
// accepts. Names are DuckLake's own minus the `ducklake_` prefix; an
// attach option is `MAINTENANCE_<step>` to enable a step with DuckLake's
// defaults, or `MAINTENANCE_<step>_<parameter>` to pass one through.
//
// Expiry leads because it is the only step that shrinks the catalog
// rather than adding to it, and every later step is then served a smaller
// snapshot projection. Flush precedes merge so its small files are merge
// input; merge and rewrite precede cleanup because merge schedules its
// superseded bytes directly and cleanup drains that schedule in the same
// pass; cleanup precedes orphan detection so the schedule is drained
// first. The sweep runs last, on what the earlier steps left behind.
struct StepSpec {
	const char *name;
	std::vector<const char *> parameters;
};

const std::vector<StepSpec> &StepSpecs() {
	static const std::vector<StepSpec> specs = {
	    {"expire_snapshots", {"older_than", "versions"}},
	    {"flush_inlined_data", {}},
	    {"merge_adjacent_files", {"max_compacted_files"}},
	    {"rewrite_data_files", {"delete_threshold", "max_compacted_files"}},
	    {"cleanup_old_files", {"older_than", "cleanup_all"}},
	    {"delete_orphaned_files", {"older_than", "cleanup_all"}},
	};
	return specs;
}

bool IsTableStep(const std::string &name) {
	return name == "flush_inlined_data" || name == "merge_adjacent_files" || name == "rewrite_data_files";
}

// Only operations whose confirmed transaction abort can be rerun in full.
bool CanRetryStep(const std::string &name) {
	return IsTableStep(name) || name == "expire_snapshots";
}

bool IsTransactionConflict(const duckdb::QueryResult &result) {
	const auto &error = result.GetError();
	return result.GetErrorType() == duckdb::ExceptionType::TRANSACTION &&
	       error.find("Transaction conflict - ") != std::string::npos &&
	       duckdb::StringUtil::Lower(error).find("commit outcome unknown") == std::string::npos;
}

// This refusal happens before the commit is staged; shrinking it is safe.
bool IsOversizedCommit(const std::string &error) {
	return error.find("commit stages ") != std::string::npos &&
	       error.find(" operations, counted as inserts plus twice the updates plus deletes, above the ") !=
	           std::string::npos &&
	       error.find(" a single commit allows. Split the work into several smaller commits.") != std::string::npos &&
	       duckdb::StringUtil::Lower(error).find("commit outcome unknown") == std::string::npos;
}

// Progress must leave the process before a later allocation can kill it.
void Progress(bool enabled, const std::string &step, const std::string &state) {
	if (!enabled) {
		return;
	}
	std::string memory;
	std::ifstream status("/proc/self/status");
	std::string line;
	while (std::getline(status, line)) {
		if (line.rfind("VmRSS:", 0) == 0 || line.rfind("VmHWM:", 0) == 0) {
			memory += " " + line;
		}
	}
	std::cerr << "moraine-maintenance step=" << step << " state=" << state << memory << std::endl;
}

// A step's accumulating state while options are parsed in arrival order.
struct PendingStep {
	bool enabled = false;
	bool explicitly_disabled = false;
	std::vector<std::string> arguments;
};

std::string KnownStepList() {
	std::string known;
	for (auto &spec : StepSpecs()) {
		if (!known.empty()) {
			known += ", ";
		}
		known += spec.name;
	}
	return known;
}

} // namespace

MaintenanceConfig ParseMaintenanceOptions(const std::vector<std::pair<std::string, duckdb::Value>> &options) {
	MaintenanceConfig config;
	std::map<std::string, std::string> definition_options;
	std::vector<PendingStep> pending(StepSpecs().size());
	bool compact_store_parameter_given = false;
	bool compact_store_explicitly_disabled = false;

	for (auto &option : options) {
		auto name = duckdb::StringUtil::Lower(option.first);
		if (!duckdb::StringUtil::StartsWith(name, "maintenance_")) {
			continue;
		}
		auto rest = name.substr(std::string("maintenance_").size());
		if (rest == "kind") {
			auto kind = option.second.GetValue<std::string>();
			if (kind != "routine" && kind != "heavy") {
				throw duckdb::BinderException("MAINTENANCE_KIND must be routine or heavy");
			}
			config.schedule.kind = kind == "routine" ? 1 : 2;
			continue;
		}
		if (rest == "after_snapshots") {
			config.schedule.after_snapshots = option.second.GetValue<uint64_t>();
			continue;
		}
		if (rest != "interval" && rest != "progress") {
			definition_options[name] = option.second.ToSQLString();
		}

		if (rest == "interval") {
			// Accept a plain count of seconds or an INTERVAL value; both
			// read naturally at an attach.
			if (option.second.type().id() == duckdb::LogicalTypeId::INTERVAL) {
				auto interval = option.second.GetValue<duckdb::interval_t>();
				config.interval_ms = static_cast<uint64_t>(duckdb::Interval::GetMicro(interval) / 1000);
			} else {
				config.interval_ms = option.second.GetValue<uint64_t>() * 1000;
			}
			if (config.interval_ms == 0) {
				throw duckdb::BinderException("MAINTENANCE_INTERVAL must be a positive duration");
			}
			continue;
		}
		if (rest == "batch_size") {
			config.batch_size = option.second.GetValue<uint64_t>();
			if (config.batch_size == 0) {
				throw duckdb::BinderException("MAINTENANCE_BATCH_SIZE must be positive");
			}
			continue;
		}
		if (rest == "table_batches") {
			config.table_batches = option.second.GetValue<bool>();
			continue;
		}
		if (rest == "progress") {
			config.progress = option.second.GetValue<bool>();
			continue;
		}
		if (rest == "sweep_indexes") {
			config.sweep_indexes = option.second.GetValue<bool>();
			continue;
		}
		if (rest == "compact_store") {
			config.compact_store = option.second.GetValue<bool>();
			compact_store_explicitly_disabled = !config.compact_store;
			continue;
		}
		if (rest == "compact_store_subspace") {
			config.compact_store_subspace = option.second.GetValue<std::string>();
			// Checked here rather than when a pass runs: a name validated
			// only at pass time would let a typo attach cleanly and then
			// fail every scheduled pass, unattended, for as long as it
			// stood. The vocabulary stays the core's — this asks it.
			if (!moraine_subspace_is_known(config.compact_store_subspace.c_str())) {
				auto known = moraine_subspace_names();
				std::string list = known != nullptr ? std::string(known) : "";
				if (known != nullptr) {
					moraine_error_free(known);
				}
				throw duckdb::BinderException(
				    "MAINTENANCE_COMPACT_STORE_SUBSPACE names no subspace \"%s\"; known subspaces are: %s",
				    config.compact_store_subspace, list);
			}
			// Supplying a parameter enables its step.
			compact_store_parameter_given = true;
			continue;
		}
		if (rest == "compact_store_timeout") {
			if (option.second.type().id() == duckdb::LogicalTypeId::INTERVAL) {
				auto interval = option.second.GetValue<duckdb::interval_t>();
				config.compact_store_timeout_ms = static_cast<uint64_t>(duckdb::Interval::GetMicro(interval) / 1000);
			} else {
				config.compact_store_timeout_ms = option.second.GetValue<uint64_t>() * 1000;
			}
			if (config.compact_store_timeout_ms == 0) {
				throw duckdb::BinderException("MAINTENANCE_COMPACT_STORE_TIMEOUT must be a positive duration");
			}
			compact_store_parameter_given = true;
			continue;
		}

		// Longest-match the step name, then treat any remainder as one of
		// that step's own parameters. Both contain underscores, so the
		// split cannot be positional.
		bool matched = false;
		for (duckdb::idx_t i = 0; i < StepSpecs().size(); i++) {
			auto &spec = StepSpecs()[i];
			std::string step = spec.name;
			if (rest == step) {
				matched = true;
				if (option.second.GetValue<bool>()) {
					pending[i].enabled = true;
				} else {
					pending[i].explicitly_disabled = true;
				}
				break;
			}
			if (!duckdb::StringUtil::StartsWith(rest, step + "_")) {
				continue;
			}
			auto parameter = rest.substr(step.size() + 1);
			auto &accepted = spec.parameters;
			if (std::find_if(accepted.begin(), accepted.end(),
			                 [&](const char *candidate) { return parameter == candidate; }) == accepted.end()) {
				throw duckdb::BinderException(
				    "ducklake_%s takes no parameter named \"%s\"; MAINTENANCE_%s_<parameter> passes "
				    "DuckLake's own parameters through unchanged",
				    step, parameter, duckdb::StringUtil::Upper(step));
			}
			if (parameter == "max_compacted_files" && option.second.GetValue<uint64_t>() == 0) {
				throw duckdb::BinderException("MAINTENANCE_%s_MAX_COMPACTED_FILES must be positive",
				                              duckdb::StringUtil::Upper(step));
			}
			matched = true;
			// Supplying a parameter enables its step.
			pending[i].enabled = true;
			// Attach options are evaluated once, at attach. A timestamp
			// written as `now()` therefore freezes into a literal, and a
			// schedule would keep expiring against its attach-time
			// instant forever — retention silently stopping as the lake
			// moves on. An interval expresses the rolling window that
			// was meant, rendered so DuckLake evaluates it each pass.
			if (parameter == "older_than" && option.second.type().id() == duckdb::LogicalTypeId::INTERVAL) {
				// `now()` is TIMESTAMPTZ, and subtracting an interval from
				// one needs the `icu` extension. Casting to TIMESTAMP uses
				// an operator that is always available, and DuckLake
				// accepts either for this parameter.
				pending[i].arguments.push_back(parameter + " => now()::TIMESTAMP - " + option.second.ToSQLString());
			} else {
				pending[i].arguments.push_back(parameter + " => " + option.second.ToSQLString());
			}
			break;
		}
		if (!matched) {
			throw duckdb::BinderException("unknown maintenance option \"MAINTENANCE_%s\"; known steps are: %s",
			                              duckdb::StringUtil::Upper(rest), KnownStepList());
		}
	}

	// Supplying a parameter enables its step, as it does for every
	// DuckLake step — but disabling a step while parameterizing it says
	// two contradictory things, so it is refused rather than resolved.
	if (compact_store_parameter_given) {
		if (compact_store_explicitly_disabled) {
			throw duckdb::BinderException(
			    "MAINTENANCE_COMPACT_STORE is false but one of its parameters was supplied; drop one or "
			    "the other");
		}
		config.compact_store = true;
	}

	for (duckdb::idx_t i = 0; i < pending.size(); i++) {
		auto &step = pending[i];
		if (step.explicitly_disabled && !step.arguments.empty()) {
			throw duckdb::BinderException(
			    "MAINTENANCE_%s is false but one of its parameters was supplied; drop one or the other",
			    duckdb::StringUtil::Upper(StepSpecs()[i].name));
		}
		if (step.enabled && !step.explicitly_disabled) {
			config.ducklake_steps.push_back(DuckLakeStep {StepSpecs()[i].name, step.arguments});
		}
	}
	config.schedule.definition = "maintenance-v1;";
	for (auto &option : definition_options) {
		config.schedule.definition += std::to_string(option.first.size()) + ":" + option.first +
		                              std::to_string(option.second.size()) + ":" + option.second;
	}
	if (config.schedule.after_snapshots > 0 && (config.schedule.kind == 0 || config.interval_ms == 0)) {
		throw duckdb::BinderException("MAINTENANCE_AFTER_SNAPSHOTS requires MAINTENANCE_KIND and MAINTENANCE_INTERVAL");
	}
	config.schedule.interval_ms = config.interval_ms;
	config.schedule.only_if_due = config.schedule.kind != 0;
	return config;
}

namespace {

// The name DuckLake gives its metadata catalog by default. An attach
// that passes `METADATA_CATALOG` uses its own name instead, which is why
// this prefix is only ever a fallback.
constexpr const char *METADATA_PREFIX = "__ducklake_metadata_";
constexpr const char *MAINTENANCE_CLOSE_STATE = "moraine_maintenance_close";
constexpr const char *MAINTENANCE_CONNECTION_STATE = "moraine_maintenance_connection";

class MaintenanceConnectionState : public duckdb::ClientContextState {};

class MaintenanceLifecycle;

class MaintenanceCloseState : public duckdb::ClientContextState {
public:
	MaintenanceCloseState(MaintenanceLifecycle &lifecycle, uint64_t host_epoch)
	    : lifecycle_(lifecycle), host_epoch_(host_epoch) {
	}
	~MaintenanceCloseState() override;

private:
	MaintenanceLifecycle &lifecycle_;
	uint64_t host_epoch_;
};

thread_local bool opening_maintenance_connection = false;

class MaintenanceConnectionScope {
public:
	MaintenanceConnectionScope() : previous_(opening_maintenance_connection) {
		opening_maintenance_connection = true;
	}
	~MaintenanceConnectionScope() {
		opening_maintenance_connection = previous_;
	}

private:
	bool previous_;
};

class MaintenanceLifecycle : public duckdb::ExtensionCallback {
public:
	void Add(const duckdb::shared_ptr<MaintenanceScheduler> &scheduler) {
		std::lock_guard<std::mutex> guard(lock_);
		Prune();
		schedulers_.push_back(scheduler);
	}

	void OnConnectionOpened(duckdb::ClientContext &context) override {
		if (opening_maintenance_connection) {
			context.registered_state->GetOrCreate<MaintenanceConnectionState>(MAINTENANCE_CONNECTION_STATE);
			return;
		}

		std::lock_guard<std::mutex> guard(lock_);
		host_epoch_++;
	}

	void OnConnectionClosed(duckdb::ClientContext &context) override {
		if (context.registered_state->Get<MaintenanceConnectionState>(MAINTENANCE_CONNECTION_STATE)) {
			return;
		}

		auto &connections = duckdb::ConnectionManager::Get(context).GetConnectionListReference();
		for (auto &entry : connections) {
			auto &other = entry.first.get();
			if (&other == &context || entry.second.expired()) {
				continue;
			}
			if (!other.registered_state->Get<MaintenanceConnectionState>(MAINTENANCE_CONNECTION_STATE)) {
				return;
			}
		}

		uint64_t host_epoch;
		{
			std::lock_guard<std::mutex> guard(lock_);
			host_epoch = host_epoch_;
		}
		context.registered_state->GetOrCreate<MaintenanceCloseState>(MAINTENANCE_CLOSE_STATE, *this, host_epoch);
	}

	void StopIfNoHostOpened(uint64_t host_epoch) {
		std::vector<duckdb::shared_ptr<MaintenanceScheduler>> schedulers;
		{
			std::lock_guard<std::mutex> guard(lock_);
			if (host_epoch_ != host_epoch) {
				return;
			}
			Prune();
			for (auto &scheduler : schedulers_) {
				auto live = scheduler.lock();
				if (live) {
					schedulers.push_back(std::move(live));
				}
			}
		}
		for (auto &scheduler : schedulers) {
			scheduler->Stop();
		}
	}

private:
	void Prune() {
		schedulers_.erase(std::remove_if(schedulers_.begin(), schedulers_.end(),
		                                 [](const auto &scheduler) { return scheduler.expired(); }),
		                  schedulers_.end());
	}

	std::mutex lock_;
	std::vector<duckdb::weak_ptr<MaintenanceScheduler>> schedulers_;
	uint64_t host_epoch_ = 0;
};

MaintenanceCloseState::~MaintenanceCloseState() {
	lifecycle_.StopIfNoHostOpened(host_epoch_);
}

} // namespace

MaintenanceScheduler::MaintenanceScheduler(duckdb::DatabaseInstance &db, std::string attached_name,
                                           std::string store_path, MoraineCatalogHandle *handle,
                                           MaintenanceConfig config)
    : db_(db), attached_name_(std::move(attached_name)), store_path_(std::move(store_path)), handle_(handle),
      config_(std::move(config)) {
}

std::string MaintenanceScheduler::ResolveLakeName(duckdb::Connection &connection) {
	// DuckLake's maintenance functions take the *lake* name, while this
	// catalog is attached under its metadata name. The two are related by
	// path — the lake attaches `moraine:<store path>` and this catalog
	// reports `<store path>` — so match on that rather than assuming the
	// default `__ducklake_metadata_<lake>` naming, which an attach can
	// override with `METADATA_CATALOG`.
	auto result = connection.Query("SELECT database_name, path FROM duckdb_databases() "
	                               "WHERE type = 'ducklake'");
	if (!result->HasError()) {
		for (auto &row : *result) {
			auto name = row.GetValue<std::string>(0);
			auto path = row.GetValue<std::string>(1);
			if (duckdb::StringUtil::EndsWith(path, store_path_)) {
				return name;
			}
		}
	}
	// No DuckLake above this catalog (a standalone `moraine:` attach), or
	// the listing failed. Fall back to the default naming so a lake that
	// follows it still works.
	if (duckdb::StringUtil::StartsWith(attached_name_, METADATA_PREFIX)) {
		return attached_name_.substr(std::string(METADATA_PREFIX).size());
	}
	return attached_name_;
}

MaintenanceScheduler::~MaintenanceScheduler() {
	Stop();
}

void MaintenanceScheduler::Start() {
	std::lock_guard<std::mutex> stop_guard(stop_lock_);
	if (config_.interval_ms == 0 || thread_.joinable()) {
		return;
	}
	{
		std::lock_guard<std::mutex> guard(wake_lock_);
		stopping_ = false;
	}
	thread_ = std::thread([this]() { Loop(); });
}

void MaintenanceScheduler::Stop() {
	std::lock_guard<std::mutex> stop_guard(stop_lock_);
	{
		std::lock_guard<std::mutex> guard(wake_lock_);
		stopping_ = true;
	}
	wake_.notify_all();
	if (thread_.joinable()) {
		thread_.join();
	}
}

void BindMaintenanceScheduler(duckdb::ClientContext &context,
                              const duckdb::shared_ptr<MaintenanceScheduler> &scheduler) {
	for (auto &callback : duckdb::ExtensionCallback::Iterate(context)) {
		auto lifecycle = dynamic_cast<MaintenanceLifecycle *>(callback.get());
		if (lifecycle != nullptr) {
			lifecycle->Add(scheduler);
			return;
		}
	}
	throw duckdb::InternalException("moraine: maintenance lifecycle callback is not registered");
}

void MaintenanceScheduler::Loop() {
	// Classified timers poll often enough for snapshot thresholds to precede the time trigger.
	auto poll_ms = config_.schedule.kind == 0 ? config_.interval_ms : std::min<uint64_t>(config_.interval_ms, 30000);
	auto interval = std::chrono::milliseconds(poll_ms);
	for (;;) {
		{
			std::unique_lock<std::mutex> guard(wake_lock_);
			// Waiting on the stop flag means detach does not have to
			// outlast a whole interval to shut the thread down.
			if (wake_.wait_for(guard, interval, [this]() { return stopping_; })) {
				return;
			}
		}
		// A tick arriving while a pass is still running skips rather than
		// queueing: two concurrent passes are safe but collide on
		// DuckLake's own conflict rules, and a scheduler that
		// manufactures its own conflicts is indefensible.
		try {
			RunPass(true, "scheduled", config_.schedule);
		} catch (const std::exception &error) {
			WriteMoraineLog(db_, duckdb::LogLevel::LOG_WARNING,
			                std::string("maintenance decision failed; retrying next tick: ") + error.what());
		}
	}
}

std::vector<MaintenanceStep> MaintenanceScheduler::RunNow(MaintenanceSchedule schedule) {
	return RunPass(false, "manual", std::move(schedule));
}

std::vector<MaintenanceStep> MaintenanceScheduler::RunPass(bool skip_if_busy, const char *trigger,
                                                           MaintenanceSchedule schedule) {
	std::unique_lock<std::mutex> pass(pass_lock_, std::defer_lock);
	if (skip_if_busy) {
		if (!pass.try_lock()) {
			return {};
		}
	} else {
		pass.lock();
	}

	const auto kind = schedule.kind;
	if (schedule.definition.empty()) {
		schedule.definition = config_.schedule.definition;
	}
	auto started_at = duckdb::Timestamp::GetCurrentTimestamp();
	uint64_t covered_snapshot_id = 0;
	uint64_t covered_batch_seq = 0;
	if (schedule.only_if_due) {
		MoraineError err {};
		uint32_t reason = 0;
		if (moraine_maintenance_due(handle_, kind, schedule.definition.c_str(), schedule.after_snapshots,
		                            schedule.interval_ms, &reason, &covered_snapshot_id, &covered_batch_seq,
		                            &err) != MORAINE_OK) {
			ThrowMoraineError(err);
		}
		if (reason == 0) {
			return {MaintenanceStep {"schedule", "skipped", "not due"}};
		}
	} else if (kind != 0) {
		MoraineError err {};
		if (moraine_maintenance_boundary(handle_, &covered_snapshot_id, &covered_batch_seq, &err) != MORAINE_OK) {
			ThrowMoraineError(err);
		}
	}
	std::vector<MaintenanceStep> report;
	// The pass runs on a connection of its own. `ClientContext::Query`
	// takes a non-recursive lock, so a query issued from inside a running
	// operator on the caller's own context would deadlock; a separate
	// connection on the same instance is the supported way in.
	MaintenanceConnectionScope maintenance_connection;
	duckdb::Connection connection(db_);
	auto lake = ResolveLakeName(connection);

	// Exhausted table conflicts defer only those tables. Global cleanup
	// waits for a complete pass; other failures still abandon the sequence.
	std::string aborted_by;
	std::string deferred_by;
	std::set<std::pair<std::string, std::string>> deferred_tables;
	for (auto &spec : StepSpecs()) {
		if (!aborted_by.empty()) {
			report.push_back(MaintenanceStep {spec.name, "skipped", "not attempted: " + aborted_by + " failed"});
			continue;
		}
		if (!deferred_tables.empty() && !IsTableStep(spec.name)) {
			report.push_back(MaintenanceStep {spec.name, "skipped", "not attempted: " + deferred_by + " failed"});
			continue;
		}
		auto configured = std::find_if(config_.ducklake_steps.begin(), config_.ducklake_steps.end(),
		                               [&](const DuckLakeStep &step) { return step.name == spec.name; });
		if (configured == config_.ducklake_steps.end()) {
			report.push_back(MaintenanceStep {spec.name, "skipped", "not configured at attach"});
			continue;
		}
		Progress(config_.progress, spec.name, "started");
		auto outcome = RunDuckLakeStep(connection, lake, *configured, deferred_tables);
		Progress(config_.progress, spec.name, outcome.status);
		if (outcome.status == "failed" && !outcome.deferred_conflict) {
			aborted_by = spec.name;
		}
		if (outcome.deferred_conflict && deferred_by.empty()) {
			deferred_by = spec.name;
		}
		report.push_back(std::move(outcome));
	}

	// The sweep runs regardless. It depends on no DuckLake step — it
	// reclaims moraine's own orphaned index ranges — so letting a failed
	// expiry suppress it would stop the reclamation this pass exists for
	// on every future pass too, for as long as the misconfiguration
	// stands, while the leak it fixes kept growing.
	Progress(config_.progress, "sweep_indexes", "started");
	report.push_back(config_.sweep_indexes ? RunSweep()
	                                       : MaintenanceStep {"sweep_indexes", "skipped", "disabled at attach"});

	Progress(config_.progress, "sweep_indexes", report.back().status);

	// Reported separately from the pass that does the work, because what
	// orphans file column statistics is DuckLake's expiry above rather
	// than anything moraine's own reclamation did — reading one number
	// against the other is how a leak here gets noticed.
	report.push_back(config_.sweep_indexes ? RunFileStatsSweep()
	                                       : MaintenanceStep {"sweep_file_stats", "skipped", "disabled at attach"});

	// Reported separately for the same reason: what strands inlined rows
	// is a table dropped above, not anything moraine's own reclamation
	// did.
	report.push_back(config_.sweep_indexes ? RunInlineTableSweep()
	                                       : MaintenanceStep {"sweep_inline_tables", "skipped", "disabled at attach"});

	// After DuckLake's cleanup above, which is what removes the data
	// files that strand them. Its orphan scan cannot: it matches
	// `.parquet` only, which is the same suffix rule that keeps it from
	// deleting a live summary by mistake.
	Progress(config_.progress, "sweep_row_summaries", "started");
	report.push_back(RunRowSummarySweep());
	Progress(config_.progress, "sweep_row_summaries", report.back().status);

	// The store merge runs last, on what every step above it left behind:
	// expiry tombstones rows and the sweep deletes index ranges, so
	// merging earlier would leave exactly the tombstones this pass just
	// created for the next pass to reclaim.
	Progress(config_.progress, "compact_store", "started");
	report.push_back(config_.compact_store ? RunStoreMerge()
	                                       : MaintenanceStep {"compact_store", "skipped", "not configured at attach"});

	Progress(config_.progress, "compact_store", report.back().status);
	RecordPass(started_at, trigger, report, kind, covered_snapshot_id, covered_batch_seq, schedule.definition);

	// The pass ran with no ClientContext (its own connection, its own
	// thread), so the core's events from the sweep and DuckLake steps sit
	// buffered; the database-scoped drain is the only one that can reach
	// them here. The outcome line makes a scheduled pass visible without
	// querying the report table: `warn` names each failed step, `info`
	// closes a clean pass.
	DrainMoraineLogs(db_);
	std::string failed;
	for (auto &step : report) {
		if (step.status == "failed") {
			failed += (failed.empty() ? "" : ", ") + step.step + ": " + step.detail;
		}
	}
	if (!failed.empty()) {
		WriteMoraineLog(db_, duckdb::LogLevel::LOG_WARNING,
		                std::string("maintenance pass (") + trigger + ") had failures — " + failed);
	} else {
		WriteMoraineLog(db_, duckdb::LogLevel::LOG_INFO, std::string("maintenance pass (") + trigger + ") completed");
	}
	return report;
}

void MaintenanceScheduler::RecordPass(duckdb::timestamp_t started_at, const char *trigger,
                                      const std::vector<MaintenanceStep> &report, uint32_t kind,
                                      uint64_t covered_snapshot_id, uint64_t covered_batch_seq,
                                      const std::string &definition) noexcept {
	try {
		std::vector<MoraineMaintenanceStatusStepInput> steps;
		steps.reserve(report.size());
		// A failed step is redone by the next pass; a pending merge is
		// finished by whichever compactor serves the lake. Either leaves
		// work for a later pass to look at.
		bool work_pending = false;
		for (auto &step : report) {
			steps.push_back(
			    MoraineMaintenanceStatusStepInput {step.step.c_str(), step.status.c_str(), step.detail.c_str()});
			work_pending = work_pending || step.status == "failed" || step.work_pending;
		}

		MoraineError err {};
		auto code = moraine_maintenance_status_record(handle_, started_at.value, trigger, steps.data(), steps.size(),
		                                              work_pending, kind, covered_snapshot_id, covered_batch_seq,
		                                              definition.c_str(), &err);
		if (code == MORAINE_OK) {
			return;
		}
		std::string message = err.message != nullptr ? std::string(err.message) : "unknown error";
		if (err.message != nullptr) {
			moraine_error_free(err.message);
		}
		WriteMoraineLog(db_, duckdb::LogLevel::LOG_WARNING,
		                "maintenance pass completed but its status could not be persisted: " + message);
	} catch (const std::exception &error) {
		WriteMoraineLog(db_, duckdb::LogLevel::LOG_WARNING,
		                "maintenance pass completed but its status could not be persisted: " +
		                    std::string(error.what()));
	} catch (...) {
		WriteMoraineLog(db_, duckdb::LogLevel::LOG_WARNING,
		                "maintenance pass completed but its status could not be persisted: unknown error");
	}
}

MaintenanceStep MaintenanceScheduler::RunDuckLakeStep(duckdb::Connection &connection, const std::string &lake,
                                                      const DuckLakeStep &step,
                                                      std::set<std::pair<std::string, std::string>> &deferred_tables) {
	const bool table_batches = config_.table_batches || step.name == "flush_inlined_data" || !deferred_tables.empty();
	if (table_batches && IsTableStep(step.name) && step.table.empty()) {
		auto tables = connection.Query("SELECT schema_name, table_name FROM duckdb_tables() WHERE database_name = " +
		                               duckdb::KeywordHelper::WriteQuoted(lake, '\'') +
		                               " AND NOT internal ORDER BY schema_name, table_name");
		if (tables->HasError()) {
			return MaintenanceStep {step.name, "failed", tables->GetError()};
		}
		uint64_t completed = 0;
		uint64_t deferred = 0;
		bool pending = false;
		std::string conflicts;
		for (auto &row : *tables) {
			auto schema = row.GetValue<std::string>(0);
			auto table = row.GetValue<std::string>(1);
			if (deferred_tables.count({schema, table}) != 0) {
				deferred++;
				pending = true;
				Progress(config_.progress, step.name, "table_deferred " + schema + "." + table);
				continue;
			}
			auto batch = step;
			batch.table = table;
			batch.schema = schema;
			Progress(config_.progress, step.name, "table_started " + schema + "." + table);
			auto outcome = RunDuckLakeStep(connection, lake, batch, deferred_tables);
			Progress(config_.progress, step.name, "table_" + outcome.status + " " + schema + "." + table);
			if (outcome.status == "failed") {
				outcome.detail = schema + "." + table + ": " + outcome.detail;
				if (outcome.deferred_conflict) {
					deferred_tables.emplace(schema, table);
					conflicts += (conflicts.empty() ? "" : "; ") + outcome.detail;
					deferred++;
					pending = true;
					continue;
				}
				return outcome;
			}
			pending = pending || outcome.work_pending;
			completed++;
		}
		auto detail = "completed " + std::to_string(completed) + " table batches";
		if (deferred != 0) {
			detail += "; deferred " + std::to_string(deferred) + " tables";
		}
		if (!conflicts.empty()) {
			return MaintenanceStep {step.name, "failed", detail + ": " + conflicts, true, true};
		}
		return MaintenanceStep {step.name, "ran", detail, pending};
	}

	std::string sql = "CALL ducklake_" + step.name + "(" + duckdb::KeywordHelper::WriteQuoted(lake, '\'');
	if (!step.table.empty()) {
		if (step.name == "flush_inlined_data") {
			sql += ", table_name => " + duckdb::KeywordHelper::WriteQuoted(step.table, '\'') + ", schema_name => " +
			       duckdb::KeywordHelper::WriteQuoted(step.schema, '\'');
		} else {
			sql += ", " + duckdb::KeywordHelper::WriteQuoted(step.table, '\'') + ", schema => " +
			       duckdb::KeywordHelper::WriteQuoted(step.schema, '\'');
		}
	}
	for (auto &argument : step.arguments) {
		sql += ", " + argument;
	}
	sql += ")";
	if (step.name == "expire_snapshots") {
		return RunSnapshotExpiryBatches(lake, step, sql);
	}
	return RunDuckLakeQuery(step, sql);
}

MaintenanceStep MaintenanceScheduler::RunSnapshotExpiryBatches(const std::string &lake, const DuckLakeStep &step,
                                                               const std::string &sql) {
	// DuckLake selects the eligible versions, preserving its retention rules
	// and latest-snapshot exclusion. Freeze that set for all smaller commits.
	const auto selection = sql.substr(0, sql.size() - 1) + ", dry_run => true)";
	std::vector<int64_t> snapshots;
	{
		duckdb::Connection connection(db_);
		auto candidates = connection.Query(selection);
		if (candidates->HasError()) {
			return MaintenanceStep {step.name, "failed", candidates->GetError()};
		}
		for (auto &row : *candidates) {
			snapshots.push_back(row.GetValue<int64_t>(0));
		}
	}
	std::sort(snapshots.begin(), snapshots.end());
	size_t completed = 0;
	size_t batches = 0;
	size_t batch_size = 64;
	auto progress = [&]() {
		return "processed " + std::to_string(completed) + " selected snapshots in " + std::to_string(batches) +
		       " batches";
	};
	while (completed < snapshots.size()) {
		{
			std::lock_guard<std::mutex> guard(wake_lock_);
			if (stopping_) {
				return MaintenanceStep {step.name, "failed", progress() + "; stopped before next expiry batch", true};
			}
		}
		auto count = std::min(batch_size, snapshots.size() - completed);
		std::string versions;
		for (size_t offset = 0; offset < count; ++offset) {
			versions += (offset == 0 ? "" : ",") + std::to_string(snapshots[completed + offset]);
		}
		Progress(config_.progress, step.name,
		         "batch_started snapshots=" + std::to_string(count) + " completed=" + std::to_string(completed));
		auto outcome =
		    RunDuckLakeQuery(step, "CALL ducklake_expire_snapshots(" + duckdb::KeywordHelper::WriteQuoted(lake, '\'') +
		                               ", versions => [" + versions + "])");
		if (outcome.status == "failed") {
			if (IsOversizedCommit(outcome.detail) && count > 1) {
				batch_size = std::max<size_t>(1, count / 2);
				Progress(config_.progress, step.name, "batch_reduced snapshots=" + std::to_string(batch_size));
				continue;
			}
			outcome.detail = progress() + "; expiry batch beginning at snapshot " +
			                 std::to_string(snapshots[completed]) + " failed: " + outcome.detail;
			if (IsOversizedCommit(outcome.detail) && count == 1) {
				outcome.detail +=
				    " A single snapshot exceeds the operation cap; it cannot be split into smaller snapshot batches.";
			}
			outcome.work_pending = true;
			return outcome;
		}
		completed += count;
		++batches;
		Progress(config_.progress, step.name, "batch_complete " + progress());
	}
	return MaintenanceStep {step.name, "ran", "selection: " + selection + "; " + progress()};
}

MaintenanceStep MaintenanceScheduler::RunDuckLakeQuery(const DuckLakeStep &step, const std::string &sql) {
	duckdb::unique_ptr<duckdb::QueryResult> result;
	constexpr unsigned max_attempts = 3;
	for (unsigned attempt = 1;; ++attempt) {
		{
			// Each whole CALL autocommits on a fresh connection and snapshot.
			duckdb::Connection fresh(db_);
			result = fresh.Query(sql);
		}
		if (!result->HasError()) {
			break;
		}
		const auto error = result->GetError();
		if (!CanRetryStep(step.name) || !IsTransactionConflict(*result)) {
			return MaintenanceStep {step.name, "failed", error};
		}
		if (attempt == max_attempts) {
			return MaintenanceStep {step.name, "failed",
			                        "conflict after " + std::to_string(attempt) + " attempts: " + error, true,
			                        IsTableStep(step.name) && !step.table.empty()};
		}
		auto delay = std::chrono::milliseconds(100 * attempt);
		auto scope = step.table.empty() ? "retry" : "table_retry " + step.schema + "." + step.table;
		Progress(config_.progress, step.name,
		         scope + " attempt=" + std::to_string(attempt + 1) + "/" + std::to_string(max_attempts) +
		             " delay_ms=" + std::to_string(delay.count()));
		std::unique_lock<std::mutex> guard(wake_lock_);
		if (wake_.wait_for(guard, delay, [this]() { return stopping_; })) {
			return MaintenanceStep {step.name, "failed", "stopped before retry: " + error};
		}
	}
	// A capped compaction that made progress may have left more candidates.
	bool pending = false;
	const bool capped = std::any_of(step.arguments.begin(), step.arguments.end(),
	                                [](const std::string &arg) { return arg.rfind("max_compacted_files =>", 0) == 0; });
	if (capped) {
		for (duckdb::idx_t column = 0; column < result->ColumnCount(); column++) {
			if (result->GetNames()[column] == "files_processed") {
				for (auto &row : *result) {
					pending = pending || row.GetValue<uint64_t>(column) > 0;
				}
			}
		}
	}
	return MaintenanceStep {step.name, "ran", sql, pending};
}

MaintenanceStep MaintenanceScheduler::RunSweep() {
	uint64_t indexes = 0;
	uint64_t entries = 0;
	// One pass reclaims all three, so the file-statistics and inlined-table
	// counts are carried out here and reported by the steps below without
	// a second call.
	file_stats_reclaimed_ = 0;
	inline_tables_swept_ = 0;
	inline_records_reclaimed_ = 0;
	MoraineError err {};
	// No interrupt probe: the sweep runs on the scheduler's own thread,
	// which stops through the stop flag rather than a query interrupt.
	auto code = moraine_maintain(handle_, config_.batch_size, &indexes, &entries, &file_stats_reclaimed_,
	                             &inline_tables_swept_, &inline_records_reclaimed_, nullptr, nullptr, &err);
	if (code != MORAINE_OK) {
		std::string message = err.message != nullptr ? std::string(err.message) : "unknown error";
		if (err.message != nullptr) {
			moraine_error_free(err.message);
		}
		file_stats_swept_ = false;
		return MaintenanceStep {"sweep_indexes", "failed", message};
	}
	file_stats_swept_ = true;
	return MaintenanceStep {"sweep_indexes", "ran",
	                        "reclaimed " + std::to_string(entries) + (entries == 1 ? " entry" : " entries") + " from " +
	                            std::to_string(indexes) + (indexes == 1 ? " dropped index" : " dropped indexes")};
}

MaintenanceStep MaintenanceScheduler::RunFileStatsSweep() {
	if (!file_stats_swept_) {
		return MaintenanceStep {"sweep_file_stats", "skipped", "the pass that reclaims them failed"};
	}
	return MaintenanceStep {"sweep_file_stats", "ran",
	                        "reclaimed " + std::to_string(file_stats_reclaimed_) +
	                            (file_stats_reclaimed_ == 1 ? " file column statistic" : " file column statistics")};
}

MaintenanceStep MaintenanceScheduler::RunInlineTableSweep() {
	if (!file_stats_swept_) {
		return MaintenanceStep {"sweep_inline_tables", "skipped", "the pass that reclaims them failed"};
	}
	return MaintenanceStep {"sweep_inline_tables", "ran",
	                        "reclaimed " + std::to_string(inline_records_reclaimed_) +
	                            (inline_records_reclaimed_ == 1 ? " inline record" : " inline records") + " from " +
	                            std::to_string(inline_tables_swept_) +
	                            (inline_tables_swept_ == 1 ? " forgotten table" : " forgotten tables")};
}

MaintenanceStep MaintenanceScheduler::RunRowSummarySweep() {
	uint64_t considered = 0;
	uint64_t reclaimed = 0;
	uint64_t failed = 0;
	MoraineError err {};
	// No interrupt probe: the sweep runs on the scheduler's own thread,
	// which stops through the stop flag rather than a query interrupt.
	auto code = moraine_sweep_row_summaries(handle_, &considered, &reclaimed, &failed, nullptr, nullptr, &err);
	if (code != MORAINE_OK) {
		std::string message = err.message != nullptr ? std::string(err.message) : "unknown error";
		if (err.message != nullptr) {
			moraine_error_free(err.message);
		}
		return MaintenanceStep {"sweep_row_summaries", "failed", message};
	}
	std::string detail = "reclaimed " + std::to_string(reclaimed) + " of " + std::to_string(considered) +
	                     (considered == 1 ? " published summary" : " published summaries");
	if (failed > 0) {
		detail += ", " + std::to_string(failed) + " left for the next pass";
	}
	return MaintenanceStep {"sweep_row_summaries", "ran", detail};
}

MaintenanceStep MaintenanceScheduler::RunStoreMerge() {
	OwnedArray<MoraineSubspaceMerge> merges(moraine_compact_store_free);
	MoraineError err {};
	// No interrupt probe: the pass runs on the scheduler's own thread,
	// which stops through the stop flag rather than a query interrupt.
	auto code = moraine_compact_store(
	    handle_, config_.compact_store_subspace.empty() ? nullptr : config_.compact_store_subspace.c_str(),
	    config_.compact_store_timeout_ms, false, merges.OutItems(), merges.OutLen(), nullptr, nullptr, &err);
	if (code != MORAINE_OK) {
		std::string message = err.message != nullptr ? std::string(err.message) : "unknown error";
		if (err.message != nullptr) {
			moraine_error_free(err.message);
		}
		return MaintenanceStep {"compact_store", "failed", message};
	}

	// One clause per subspace, so a pass that merged some and skipped
	// others says which was which rather than reporting a total.
	std::string detail;
	uint64_t reclaimed = 0;
	bool pending = false;
	for (auto &merge : merges) {
		if (!detail.empty()) {
			detail += ", ";
		}
		detail += std::string(merge.subspace) + ": " + merge.outcome;
		pending = pending || std::string(merge.outcome) == "pending";
		if (merge.detail != nullptr && *merge.detail != '\0') {
			detail += " (" + std::string(merge.detail) + ")";
		}
		if (merge.has_bytes_after && merge.bytes_after < merge.bytes_before) {
			reclaimed += merge.bytes_before - merge.bytes_after;
		}
	}
	if (reclaimed > 0) {
		detail += "; reclaimed " + std::to_string(reclaimed) + " bytes";
	}
	return MaintenanceStep {"compact_store", "ran", detail, pending};
}

namespace {

// Resolves the `MoraineCatalog` behind a lake name, accepting either the
// DuckLake name or moraine's metadata catalog directly — the same pair
// `moraine_index_*` accepts.
struct MaintenanceBindData : public duckdb::FunctionData {
	std::string catalog_name;
	// True for the status function, which reports without running.
	bool status_only = false;
	MaintenanceSchedule schedule;

	duckdb::unique_ptr<duckdb::FunctionData> Copy() const override {
		auto result = duckdb::make_uniq<MaintenanceBindData>();
		*result = *this;
		return result;
	}
	bool Equals(const duckdb::FunctionData &other_p) const override {
		auto &other = other_p.Cast<MaintenanceBindData>();
		return catalog_name == other.catalog_name && status_only == other.status_only &&
		       schedule.kind == other.schedule.kind && schedule.definition == other.schedule.definition &&
		       schedule.only_if_due == other.schedule.only_if_due &&
		       schedule.after_snapshots == other.schedule.after_snapshots &&
		       schedule.interval_ms == other.schedule.interval_ms;
	}
};

// One emitted row. The trigger reports a single pass and omits the pass
// columns; the status function reports the retained passes and carries
// them, so a failure stays attributable to when it happened and to what
// drove it.
struct ReportRow {
	duckdb::timestamp_t started_at;
	std::string trigger;
	MaintenanceStep step;
	bool work_pending = false;
};

struct MaintenanceGlobalState : public duckdb::GlobalTableFunctionState {
	std::vector<ReportRow> rows;
	bool with_pass_columns = false;
	duckdb::idx_t emitted = 0;
	duckdb::idx_t MaxThreads() const override {
		return 1;
	}
};

duckdb::unique_ptr<duckdb::FunctionData> MaintenanceBind(duckdb::ClientContext &, duckdb::TableFunctionBindInput &input,
                                                         duckdb::vector<duckdb::LogicalType> &return_types,
                                                         duckdb::vector<duckdb::Identifier> &names) {
	auto bind_data = duckdb::make_uniq<MaintenanceBindData>();
	if (input.inputs[0].IsNull()) {
		throw duckdb::BinderException("moraine_maintenance: the lake name must not be NULL");
	}
	bind_data->catalog_name = input.inputs[0].GetValue<std::string>();
	auto kind = input.named_parameters.find("kind");
	if (kind != input.named_parameters.end()) {
		if (kind->second.IsNull()) {
			throw duckdb::BinderException("maintenance kind must be routine or heavy");
		}
		auto name = kind->second.GetValue<std::string>();
		if (name != "routine" && name != "heavy") {
			throw duckdb::BinderException("maintenance kind must be routine or heavy");
		}
		bind_data->schedule.kind = name == "routine" ? 1 : 2;
	}
	for (auto &parameter : input.named_parameters) {
		if (parameter.second.IsNull()) {
			throw duckdb::BinderException("maintenance scheduling parameters must not be NULL");
		}
		if (parameter.first == "definition") {
			bind_data->schedule.definition = parameter.second.GetValue<std::string>();
		} else if (parameter.first == "only_if_due") {
			bind_data->schedule.only_if_due = parameter.second.GetValue<bool>();
		} else if (parameter.first == "after_snapshots") {
			bind_data->schedule.after_snapshots = parameter.second.GetValue<uint64_t>();
		} else if (parameter.first == "interval_ms") {
			bind_data->schedule.interval_ms = parameter.second.GetValue<uint64_t>();
		}
	}
	if (bind_data->schedule.only_if_due &&
	    (bind_data->schedule.kind == 0 ||
	     (bind_data->schedule.after_snapshots == 0 && bind_data->schedule.interval_ms == 0))) {
		throw duckdb::BinderException("scheduled maintenance requires kind and a positive trigger");
	}
	return_types = {duckdb::LogicalType::VARCHAR, duckdb::LogicalType::VARCHAR, duckdb::LogicalType::VARCHAR};
	names = {"step", "status", "detail"};
	return bind_data;
}

duckdb::unique_ptr<duckdb::FunctionData> StatusBind(duckdb::ClientContext &context,
                                                    duckdb::TableFunctionBindInput &input,
                                                    duckdb::vector<duckdb::LogicalType> &return_types,
                                                    duckdb::vector<duckdb::Identifier> &names) {
	auto bind_data = MaintenanceBind(context, input, return_types, names);
	bind_data->Cast<MaintenanceBindData>().status_only = true;
	// Retained passes carry when they ran, what drove them, and whether
	// they left work for a later one.
	return_types.insert(return_types.begin(), {duckdb::LogicalType::TIMESTAMP, duckdb::LogicalType::VARCHAR});
	names.insert(names.begin(), {"started_at", "trigger"});
	return_types.push_back(duckdb::LogicalType::BOOLEAN);
	names.push_back("work_pending");
	return bind_data;
}

// The pass runs once, at execution start.
duckdb::unique_ptr<duckdb::GlobalTableFunctionState> MaintenanceInitGlobal(duckdb::ClientContext &context,
                                                                           duckdb::TableFunctionInitInput &input) {
	auto &bind_data = input.bind_data->Cast<MaintenanceBindData>();
	auto &catalog = ResolveMoraineCatalog(context, bind_data.catalog_name);
	auto state = duckdb::make_uniq<MaintenanceGlobalState>();

	if (bind_data.status_only) {
		state->with_pass_columns = true;
		OwnedArray<MoraineMaintenanceStatusRow> rows(moraine_maintenance_status_free);
		MoraineError err {};
		auto code = moraine_maintenance_status_rows(catalog.Handle(), rows.OutItems(), rows.OutLen(), &err);
		if (code != MORAINE_OK) {
			ThrowMoraineError(err);
		}
		for (auto &row : rows) {
			state->rows.push_back(
			    ReportRow {duckdb::timestamp_t(row.started_at_micros), std::string(row.trigger),
			               MaintenanceStep {std::string(row.step), std::string(row.status), std::string(row.detail)},
			               row.work_pending});
		}
		return state;
	}

	if (catalog.GetAttached().IsReadOnly()) {
		throw duckdb::CatalogException("moraine_maintenance: \"%s\" is attached read-only; maintenance mutates",
		                               bind_data.catalog_name);
	}
	// The caller blocks while a separate connection writes the catalog,
	// so running inside an explicit transaction invites a self-deadlock.
	if (!context.transaction.IsAutoCommit()) {
		throw duckdb::TransactionException(
		    "moraine_maintenance cannot run inside an explicit transaction; COMMIT first");
	}
	for (auto &step : catalog.Scheduler().RunNow(bind_data.schedule)) {
		state->rows.push_back(ReportRow {duckdb::timestamp_t(0), "manual", step});
	}
	return state;
}

void MaintenanceImpl(duckdb::ClientContext &, duckdb::TableFunctionInput &data, duckdb::DataChunk &output) {
	auto &state = data.global_state->Cast<MaintenanceGlobalState>();
	duckdb::idx_t count = 0;
	while (state.emitted < state.rows.size() && count < STANDARD_VECTOR_SIZE) {
		auto &row = state.rows[state.emitted];
		duckdb::idx_t column = 0;
		if (state.with_pass_columns) {
			output.SetValue(column++, count, duckdb::Value::TIMESTAMP(row.started_at));
			output.SetValue(column++, count, duckdb::Value(row.trigger));
		}
		output.SetValue(column++, count, duckdb::Value(row.step.step));
		output.SetValue(column++, count, duckdb::Value(row.step.status));
		output.SetValue(column++, count, duckdb::Value(row.step.detail));
		if (state.with_pass_columns) {
			output.SetValue(column, count, duckdb::Value::BOOLEAN(row.work_pending));
		}
		state.emitted++;
		count++;
	}
	output.SetChildCardinality(count);
}

struct ProgressGlobalState : public duckdb::GlobalTableFunctionState {
	std::vector<MoraineMaintenanceProgressRow> rows;
	duckdb::idx_t emitted = 0;
	duckdb::idx_t MaxThreads() const override {
		return 1;
	}
};

duckdb::unique_ptr<duckdb::FunctionData> ProgressBind(duckdb::ClientContext &context,
                                                      duckdb::TableFunctionBindInput &input,
                                                      duckdb::vector<duckdb::LogicalType> &return_types,
                                                      duckdb::vector<duckdb::Identifier> &names) {
	auto result = MaintenanceBind(context, input, return_types, names);
	return_types = {duckdb::LogicalType::VARCHAR, duckdb::LogicalType::TIMESTAMP, duckdb::LogicalType::UBIGINT,
	                duckdb::LogicalType::UBIGINT, duckdb::LogicalType::BOOLEAN};
	names = {"kind", "completed_at", "covered_snapshot_id", "covered_batch_seq", "work_pending"};
	return result;
}

duckdb::unique_ptr<duckdb::GlobalTableFunctionState> ProgressInitGlobal(duckdb::ClientContext &context,
                                                                        duckdb::TableFunctionInitInput &input) {
	auto &bind = input.bind_data->Cast<MaintenanceBindData>();
	auto &catalog = ResolveMoraineCatalog(context, bind.catalog_name);
	auto state = duckdb::make_uniq<ProgressGlobalState>();
	OwnedArray<MoraineMaintenanceProgressRow> rows(moraine_maintenance_progress_free);
	MoraineError err {};
	if (moraine_maintenance_progress_rows(catalog.Handle(), rows.OutItems(), rows.OutLen(), &err) != MORAINE_OK) {
		ThrowMoraineError(err);
	}
	for (auto &row : rows) {
		state->rows.push_back(row);
	}
	return state;
}

void ProgressImpl(duckdb::ClientContext &, duckdb::TableFunctionInput &input, duckdb::DataChunk &output) {
	auto &state = input.global_state->Cast<ProgressGlobalState>();
	duckdb::idx_t count = 0;
	while (state.emitted < state.rows.size() && count < STANDARD_VECTOR_SIZE) {
		auto &row = state.rows[state.emitted++];
		output.SetValue(0, count, duckdb::Value(row.kind == 1 ? "routine" : "heavy"));
		output.SetValue(1, count, duckdb::Value::TIMESTAMP(duckdb::timestamp_t(row.completed_at_micros)));
		output.SetValue(2, count, duckdb::Value::UBIGINT(row.covered_snapshot_id));
		output.SetValue(3, count, duckdb::Value::UBIGINT(row.covered_batch_seq));
		output.SetValue(4, count, duckdb::Value::BOOLEAN(row.work_pending));
		++count;
	}
	output.SetChildCardinality(count);
}

// moraine_compact_store: step 8 on its own, for a store that needs
// merging once rather than on a cadence. The pass is the scheduled form;
// this is the form an operator reaches for after a census says where the
// weight is, without re-attaching a live application's catalog.

struct CompactBindData : public duckdb::FunctionData {
	std::string catalog_name;
	// Empty merges every subspace holding sorted runs.
	std::string subspace;
	// Zero returns as soon as the merges are submitted.
	uint64_t timeout_ms = 0;
	bool require_completed = false;

	duckdb::unique_ptr<duckdb::FunctionData> Copy() const override {
		auto result = duckdb::make_uniq<CompactBindData>();
		*result = *this;
		return result;
	}
	bool Equals(const duckdb::FunctionData &other_p) const override {
		auto &other = other_p.Cast<CompactBindData>();
		return catalog_name == other.catalog_name && subspace == other.subspace && timeout_ms == other.timeout_ms &&
		       require_completed == other.require_completed;
	}
};

// One merged subspace. Held on the global state rather than the bind
// data: these are what this run did, and bind data is shared and const.
struct CompactRow {
	std::string subspace;
	std::string outcome;
	std::string detail;
	uint64_t bytes_before;
	bool has_bytes_after;
	uint64_t bytes_after;
};

duckdb::unique_ptr<duckdb::FunctionData> CompactBind(duckdb::ClientContext &, duckdb::TableFunctionBindInput &input,
                                                     duckdb::vector<duckdb::LogicalType> &return_types,
                                                     duckdb::vector<duckdb::Identifier> &names) {
	auto bind_data = duckdb::make_uniq<CompactBindData>();
	if (input.inputs[0].IsNull()) {
		throw duckdb::BinderException("moraine_compact_store: the lake name must not be NULL");
	}
	bind_data->catalog_name = input.inputs[0].GetValue<std::string>();

	auto subspace = input.named_parameters.find("subspace");
	if (subspace != input.named_parameters.end() && !subspace->second.IsNull()) {
		bind_data->subspace = subspace->second.GetValue<std::string>();
		// Checked here for the same reason the attach option is: a name
		// this build does not know names no tree, so there is nothing to
		// merge and nothing sensible to report.
		if (!moraine_subspace_is_known(bind_data->subspace.c_str())) {
			auto known = moraine_subspace_names();
			std::string list = known != nullptr ? std::string(known) : "";
			if (known != nullptr) {
				moraine_error_free(known);
			}
			throw duckdb::BinderException("moraine_compact_store: no subspace named \"%s\"; known subspaces "
			                              "are: %s",
			                              bind_data->subspace, list);
		}
	}

	auto timeout = input.named_parameters.find("timeout");
	if (timeout != input.named_parameters.end() && !timeout->second.IsNull()) {
		if (timeout->second.type().id() == duckdb::LogicalTypeId::INTERVAL) {
			auto interval = timeout->second.GetValue<duckdb::interval_t>();
			bind_data->timeout_ms = static_cast<uint64_t>(duckdb::Interval::GetMicro(interval) / 1000);
		} else {
			bind_data->timeout_ms = timeout->second.GetValue<uint64_t>() * 1000;
		}
		if (bind_data->timeout_ms == 0) {
			throw duckdb::BinderException("moraine_compact_store: timeout must be a positive duration");
		}
	}
	auto require_completed = input.named_parameters.find("require_completed");
	if (require_completed != input.named_parameters.end() && !require_completed->second.IsNull()) {
		bind_data->require_completed = require_completed->second.GetValue<bool>();
	}
	if (bind_data->require_completed && bind_data->timeout_ms == 0) {
		throw duckdb::BinderException("moraine_compact_store: require_completed needs a timeout");
	}

	using duckdb::LogicalType;
	return_types = {LogicalType::VARCHAR, LogicalType::VARCHAR, LogicalType::VARCHAR, LogicalType::UBIGINT,
	                LogicalType::UBIGINT};
	names = {"subspace", "outcome", "detail", "bytes_before", "bytes_after"};
	return bind_data;
}

struct CompactGlobalState : public duckdb::GlobalTableFunctionState {
	std::vector<CompactRow> rows;
	duckdb::idx_t offset = 0;
	duckdb::idx_t MaxThreads() const override {
		return 1;
	}
};

// The merge is submitted once, at execution start — not at bind, which
// planning may repeat.
duckdb::unique_ptr<duckdb::GlobalTableFunctionState> CompactInitGlobal(duckdb::ClientContext &context,
                                                                       duckdb::TableFunctionInitInput &input) {
	auto &bind_data = input.bind_data->Cast<CompactBindData>();
	auto &catalog = ResolveMoraineCatalog(context, bind_data.catalog_name);
	if (catalog.GetAttached().IsReadOnly()) {
		// Submitting needs no writer, but executing does: the compactor
		// that promotes a submission runs inside the writer, so a reader
		// would queue work nothing would run and then wait it out.
		throw duckdb::CatalogException(
		    "moraine_compact_store: \"%s\" is attached read-only; the merge runs inside the writer",
		    bind_data.catalog_name);
	}

	OwnedArray<MoraineSubspaceMerge> merges(moraine_compact_store_free);
	MoraineError err {};
	auto code = moraine_compact_store(
	    catalog.Handle(), bind_data.subspace.empty() ? nullptr : bind_data.subspace.c_str(), bind_data.timeout_ms,
	    bind_data.require_completed, merges.OutItems(), merges.OutLen(), moraine_shim_is_interrupted, &context, &err);
	if (code != MORAINE_OK) {
		ThrowMoraineError(err);
	}

	auto state = duckdb::make_uniq<CompactGlobalState>();
	for (auto &merge : merges) {
		state->rows.push_back({std::string(merge.subspace), std::string(merge.outcome),
		                       merge.detail != nullptr ? std::string(merge.detail) : std::string(), merge.bytes_before,
		                       merge.has_bytes_after, merge.bytes_after});
	}
	return state;
}

void CompactImpl(duckdb::ClientContext &, duckdb::TableFunctionInput &data, duckdb::DataChunk &output) {
	auto &state = data.global_state->Cast<CompactGlobalState>();
	if (state.offset >= state.rows.size()) {
		output.SetChildCardinality(0);
		return;
	}
	duckdb::idx_t count = std::min<duckdb::idx_t>(STANDARD_VECTOR_SIZE, state.rows.size() - state.offset);
	for (duckdb::idx_t i = 0; i < count; i++) {
		auto &row = state.rows[state.offset + i];
		output.SetValue(0, i, duckdb::Value(row.subspace));
		output.SetValue(1, i, duckdb::Value(row.outcome));
		output.SetValue(2, i, duckdb::Value(row.detail));
		output.SetValue(3, i, duckdb::Value::UBIGINT(row.bytes_before));
		// NULL rather than zero unless the merge committed: a subspace
		// that reclaimed nothing and one that never ran differ.
		output.SetValue(4, i,
		                row.has_bytes_after ? duckdb::Value::UBIGINT(row.bytes_after)
		                                    : duckdb::Value(duckdb::LogicalType::UBIGINT));
	}
	state.offset += count;
	output.SetChildCardinality(count);
}

} // namespace

// moraine_raise_format: the operator's opt-in to the store formats that
// add record shapes an older binary would misread rather than refuse.
//
// It is a one-way door, and deliberately the only one: nothing a commit
// does moves a store past a format its readers may not understand, so a
// flush cannot strand them as a side effect. Raise it once every reader
// of the store is on a binary that understands the format — an already
// attached older reader is not refused by anything here.
struct RaiseFormatBindData : public duckdb::FunctionData {
	std::string catalog_name;
	// Reports the move without making it: the only way to read a store's
	// format without moving it, and the pre-flight for a one-way door.
	bool dry_run = false;

	duckdb::unique_ptr<duckdb::FunctionData> Copy() const override {
		auto result = duckdb::make_uniq<RaiseFormatBindData>();
		*result = *this;
		return result;
	}
	bool Equals(const duckdb::FunctionData &other_p) const override {
		auto &other = other_p.Cast<RaiseFormatBindData>();
		return catalog_name == other.catalog_name && dry_run == other.dry_run;
	}
};

duckdb::unique_ptr<duckdb::FunctionData> RaiseFormatBind(duckdb::ClientContext &, duckdb::TableFunctionBindInput &input,
                                                         duckdb::vector<duckdb::LogicalType> &return_types,
                                                         duckdb::vector<duckdb::Identifier> &names) {
	names = {"from_format", "to_format"};
	return_types = {duckdb::LogicalType::UBIGINT, duckdb::LogicalType::UBIGINT};

	if (input.inputs[0].IsNull()) {
		throw duckdb::BinderException("moraine_raise_format: the lake name must not be NULL");
	}
	auto bind_data = duckdb::make_uniq<RaiseFormatBindData>();
	bind_data->catalog_name = input.inputs[0].GetValue<std::string>();
	if (bind_data->catalog_name.empty()) {
		throw duckdb::BinderException("moraine_raise_format: the lake name must not be empty");
	}
	for (auto &option : input.named_parameters) {
		if (option.first == "dry_run") {
			if (option.second.IsNull()) {
				throw duckdb::BinderException("moraine_raise_format: dry_run must not be NULL");
			}
			bind_data->dry_run = option.second.GetValue<bool>();
		}
	}
	return bind_data;
}

struct RaiseFormatGlobalState : public duckdb::GlobalTableFunctionState {
	bool emitted = false;
};

duckdb::unique_ptr<duckdb::GlobalTableFunctionState> RaiseFormatInitGlobal(duckdb::ClientContext &,
                                                                           duckdb::TableFunctionInitInput &) {
	return duckdb::make_uniq<RaiseFormatGlobalState>();
}

void RaiseFormatImpl(duckdb::ClientContext &context, duckdb::TableFunctionInput &data, duckdb::DataChunk &output) {
	auto &bind_data = data.bind_data->Cast<RaiseFormatBindData>();
	auto &state = data.global_state->Cast<RaiseFormatGlobalState>();
	if (state.emitted) {
		output.SetChildCardinality(0);
		return;
	}
	state.emitted = true;

	auto &catalog = ResolveMoraineCatalog(context, bind_data.catalog_name);
	uint64_t from_format = 0;
	uint64_t to_format = 0;
	MoraineError err {};
	auto code = moraine_raise_format(catalog.Handle(), bind_data.dry_run, &from_format, &to_format, &err);
	if (code != MORAINE_OK) {
		ThrowMoraineError(err);
	}

	output.SetValue(0, 0, duckdb::Value::UBIGINT(from_format));
	output.SetValue(1, 0, duckdb::Value::UBIGINT(to_format));
	output.SetChildCardinality(1);
}

void RegisterMoraineMaintenanceFunctions(duckdb::ExtensionLoader &loader) {
	duckdb::ExtensionCallback::Register(loader.GetDatabaseInstance().config,
	                                    duckdb::make_shared_ptr<MaintenanceLifecycle>());
	duckdb::TableFunction maintenance("moraine_maintenance", {duckdb::LogicalType::VARCHAR}, MaintenanceImpl,
	                                  MaintenanceBind, MaintenanceInitGlobal);
	maintenance.GetSignature().WithTypedKwargs("options", [](duckdb::TypedKwargs &options) {
		options.Add("kind", duckdb::LogicalType::VARCHAR);
		options.Add("definition", duckdb::LogicalType::VARCHAR);
		options.Add("only_if_due", duckdb::LogicalType::BOOLEAN);
		options.Add("after_snapshots", duckdb::LogicalType::UBIGINT);
		options.Add("interval_ms", duckdb::LogicalType::UBIGINT);
	});
	loader.RegisterFunction(maintenance);

	duckdb::TableFunction status("moraine_maintenance_status", {duckdb::LogicalType::VARCHAR}, MaintenanceImpl,
	                             StatusBind, MaintenanceInitGlobal);
	loader.RegisterFunction(status);
	loader.RegisterFunction(duckdb::TableFunction("moraine_maintenance_progress", {duckdb::LogicalType::VARCHAR},
	                                              ProgressImpl, ProgressBind, ProgressInitGlobal));

	duckdb::TableFunction compact("moraine_compact_store", {duckdb::LogicalType::VARCHAR}, CompactImpl, CompactBind,
	                              CompactInitGlobal);
	compact.GetSignature().WithTypedKwargs("options", [](duckdb::TypedKwargs &options) {
		options.Add("subspace", duckdb::LogicalType::VARCHAR);
		options.Add("timeout", duckdb::LogicalType::ANY);
		options.Add("require_completed", duckdb::LogicalType::BOOLEAN);
	});
	loader.RegisterFunction(compact);

	duckdb::TableFunction raise_format("moraine_raise_format", {duckdb::LogicalType::VARCHAR}, RaiseFormatImpl,
	                                   RaiseFormatBind, RaiseFormatInitGlobal);
	raise_format.GetSignature().WithTypedKwargs(
	    "options", [](duckdb::TypedKwargs &options) { options.Add("dry_run", duckdb::LogicalType::BOOLEAN); });
	loader.RegisterFunction(raise_format);
}

} // namespace moraine_duckdb
