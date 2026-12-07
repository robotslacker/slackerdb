//! The `check-pins` task: every place that names a DuckDB version must
//! name the one `.github/duckdb-versions` calls primary, and every place
//! that names a DuckLake commit must match the explicit bundled source.
//!
//! A C++-ABI extension is refused by any DuckDB whose version string
//! differs from the one in its metadata footer, so the pin is not a
//! preference — it decides which engine can load the artifact at all. It
//! is also named in several places that cannot be derived from one another
//! (two git submodules, a Rust constant, the debug build's input defaults,
//! a README table), and a bump that misses one produces an artifact that
//! builds, passes CI, and then fails to load. This makes that a build
//! failure instead. The workflows that publish name no version at all:
//! they build and prove whatever the manifest lists.
//!
//! The bundled DuckLake source is selected independently in `source-pins`.
//! The wire-contract suite validates that exact source against the supported
//! DuckDB release; stock DuckLake must not be loaded alongside the bundle.

use std::process::Command;

use anyhow::{Context, bail, ensure};

use crate::duckdb::{
    duckdb_pin, primary_submodule_pins, supported_duckdb_versions, workspace_root,
};

/// Where DuckDB names the DuckLake commit `INSTALL ducklake` resolves to.
pub const DUCKLAKE_CONFIG: &str = "duckdb/.github/config/extensions/ducklake.cmake";

/// The wire-contract suite, which pins that commit as the version the
/// behaviour it describes was observed against.
const WIRE_CONTRACT: &str = "crates/moraine-duckdb/tests/ducklake_load/wire_contract.rs";

/// The crate README, whose pin table names the version and its commit.
const README: &str = "crates/moraine-duckdb/README.md";

/// Prose that names the pinned DuckLake commit.
const DUCKLAKE_PROSE: [&str; 2] = [README, "docs/rfcs/0006-extension-surface.md"];

/// The DuckLake commit each supported DuckDB release bundles.
pub const DUCKLAKE_RELEASE_PINS: &str = "patches/ducklake/source-pins";

/// The task that prepares the patched DuckLake, which names both the DuckDB
/// release the series targets and the DuckLake revision it fetches.
const DUCKLAKE_PATCH_TASK: &str = "xtask/src/ducklake_patch.rs";

/// Every workflow that touches a DuckDB version: the two that publish
/// builds, the one that proves them, and the on-demand debug build.
const WORKFLOWS: [&str; 4] = [
    ".github/workflows/extension.yml",
    ".github/workflows/release.yml",
    VALIDATION_WORKFLOW,
    DEBUG_BUILD_WORKFLOW,
];

/// The one workflow naming a version outright: its on-demand inputs default
/// to the primary pin. The others take every version from the manifest.
const DEBUG_BUILD_WORKFLOW: &str = ".github/workflows/debug-build.yml";

/// The workflows that build the extension, and so have to prove the build
/// they produce before publishing it.
const BUILDING_WORKFLOWS: [&str; 2] = [
    ".github/workflows/extension.yml",
    ".github/workflows/release.yml",
];

/// Loads each uploaded build into the stock CLI for the DuckDB it names.
pub const VALIDATION_WORKFLOW: &str = ".github/workflows/validate-extension.yml";

/// How much of a commit `duckdb_extensions()` reports as
/// `extension_version`, and so how much the pins carry.
const SHORT_COMMIT: usize = 8;

/// Prints every supported release as a JSON array, for a workflow matrix:
/// adding a line to `.github/duckdb-versions` is what makes CI build and
/// prove another release.
pub fn print_version_matrix() {
    println!("{}", version_matrix(&supported_duckdb_versions()));
}

fn version_matrix(versions: &[String]) -> String {
    let entries: Vec<String> = versions
        .iter()
        .map(|version| format!("\"{version}\""))
        .collect();
    format!("[{}]", entries.join(","))
}

/// Checks every pinned DuckDB version reference against the primary entry
/// in `.github/duckdb-versions`, reporting all mismatches at once rather
/// than the first.
pub fn check_pins() -> anyhow::Result<()> {
    let pin = duckdb_pin();
    let supported = supported_duckdb_versions();
    ensure!(
        !pin.is_empty(),
        ".github/duckdb-versions lists no DuckDB version"
    );
    println!("primary pin: {pin}");
    println!("supported:   {}", supported.join(", "));

    let mut problems = Vec::new();
    // Compared by commit rather than tag: a submodule is routinely a
    // shallow clone with no tags fetched, where `git describe` has nothing
    // to say.
    let pinned_submodules = primary_submodule_pins();
    ensure!(
        pinned_submodules.len() == 2,
        "the primary entry in .github/duckdb-versions must pin both submodules \
         (`duckdb=<commit> extension-ci-tools=<commit>`); it pins {}",
        pinned_submodules.len()
    );

    for (path, expected) in &pinned_submodules {
        match submodule_commit(path) {
            Ok(commit) if &commit == expected => {}
            Ok(commit) => problems.push(format!(
                "the `{path}` submodule is at `{commit}`, but .github/duckdb-versions \
                 pins `{expected}` for {pin} — `git -C {path} checkout {expected}`"
            )),
            Err(error) => problems.push(format!(
                "could not read the `{path}` submodule's commit: {error} \
                 (run `git submodule update --init`)"
            )),
        }
    }

    // Workflows differ in kind. Any DuckDB version one writes down is a
    // pin, so an unlisted one is a mistake; the publishing pair writes
    // none, taking the whole list from the manifest, while the debug
    // build's inputs default to the primary.
    for file in WORKFLOWS {
        let contents = read(file)?;
        if file == DEBUG_BUILD_WORKFLOW && !contents.contains(pin) {
            problems.push(format!("{file} never names the primary pin `{pin}`"));
        }
        for stale in stale_versions(&contents, &supported) {
            problems.push(format!(
                "{file} pins DuckDB `{stale}`, which is not in .github/duckdb-versions"
            ));
        }
        problems.extend(tools_ref_problem(file, &contents));
        if BUILDING_WORKFLOWS.contains(&file) {
            problems.extend(smoke_problem(file, &contents));
            problems.extend(build_version_problems(file, &contents));
        }
    }
    problems.extend(validation_problems(&read(VALIDATION_WORKFLOW)?));

    let readme = read(README)?;
    if !readme.contains(pin) {
        problems.push(format!(
            "{README}'s pin table never names the primary pin `{pin}`"
        ));
    }

    // The pin table is the one place a version and its commit are written
    // side by side, so a bump that moves one and not the other reads as
    // agreeing with itself. Abbreviated to whatever length the table uses.
    if let Some(expected) = pinned_submodules
        .iter()
        .find(|(path, _)| path == "duckdb")
        .map(|(_, commit)| commit)
    {
        match backticked_after(&readme, "git hash ") {
            Some(abbreviated) if expected.starts_with(abbreviated) => {}
            Some(abbreviated) => problems.push(format!(
                "{README}'s pin table gives git hash `{abbreviated}`, which is not a prefix \
                 of the `duckdb` commit .github/duckdb-versions pins (`{expected}`)"
            )),
            None => problems.push(format!("{README}'s pin table gives no `git hash`")),
        }
    }

    match string_constant(&read(DUCKLAKE_PATCH_TASK)?, "SUPPORTED_DUCKDB_PIN") {
        Some(targeted) if targeted == pin => {}
        Some(targeted) => problems.push(format!(
            "{DUCKLAKE_PATCH_TASK} targets DuckDB `{targeted}`, not the primary pin `{pin}`"
        )),
        None => problems.push(format!(
            "{DUCKLAKE_PATCH_TASK} declares no `SUPPORTED_DUCKDB_PIN`"
        )),
    }

    problems.extend(patch_series_problems()?);
    let ducklake = pinned_ducklake_commit();
    match &ducklake {
        Ok(commit) => {
            problems.extend(ducklake_problems(commit)?);
            problems.extend(ducklake_release_problems(&supported, commit)?);
        }
        Err(problem) => problems.push(problem.clone()),
    }

    ensure!(
        problems.is_empty(),
        "the DuckDB pin is inconsistent:\n  - {}",
        problems.join("\n  - ")
    );
    println!("ok: every DuckDB version reference matches .github/duckdb-versions");
    if let Ok(commit) = &ducklake {
        println!(
            "ok: every DuckLake commit reference matches the source paired with {pin} ({commit})"
        );
    }
    Ok(())
}

/// The complaint that a workflow publishes a build nothing proved.
///
/// Validation is a job of its own, on a runner of the build's platform:
/// a published loadable only ever has to work in the stock CLI for the
/// DuckDB it names, which is what that job loads it into.
fn smoke_problem(file: &str, contents: &str) -> Option<String> {
    let call = format!("uses: ./{VALIDATION_WORKFLOW}");
    let gated = contents.contains(&call)
        && contents.contains("duckdb_versions: ${{ needs.versions.outputs.matrix }}")
        && needs_job(contents, "validate");
    (!gated).then(|| {
        format!(
            "{file} builds the extension without a `validate` job calling `{call}` over \
             every built version that publishing waits on, so it would publish a build \
             nothing loaded"
        )
    })
}

/// Whether any job in `contents` lists `job` among its `needs`.
fn needs_job(contents: &str, job: &str) -> bool {
    contents
        .lines()
        .filter_map(|line| line.trim_start().strip_prefix("needs:"))
        .any(|needs| {
            needs
                .split(|character: char| {
                    !character.is_alphanumeric() && character != '-' && character != '_'
                })
                .any(|name| name == job)
        })
}

/// A distribution build takes the release DuckDB is checked out at from the
/// manifest, one matrix leg per supported version, and leaves `duckdb_tag`
/// alone: the tooling calls that input internal, and every version string a
/// build stamps follows `duckdb_version`.
fn build_version_problems(file: &str, contents: &str) -> Vec<String> {
    let mut problems: Vec<String> = [
        "cargo run -q -p xtask -- version-matrix",
        "duckdb_version: ${{ fromJson(needs.versions.outputs.matrix) }}",
        "duckdb_version: ${{ matrix.duckdb_version }}",
    ]
    .into_iter()
    .filter(|expected| !contents.contains(expected))
    .map(|expected| {
        format!("{file} must name `{expected}`, so a release the manifest adds is built")
    })
    .collect();

    if contents.contains("duckdb_tag:") {
        problems.push(format!(
            "{file} passes `duckdb_tag`, which stamps a tag onto the checkout instead of \
             naming the release to check out"
        ));
    }
    problems
}

/// The validation workflow loads one artifact per version it is handed, so
/// a release the manifest adds is proven rather than merely built.
fn validation_problems(contents: &str) -> Vec<String> {
    [
        "duckdb_version: ${{ fromJson(inputs.duckdb_versions) }}",
        "name: moraine-${{ matrix.duckdb_version }}-extension-",
        "validate-release-artifact",
    ]
    .into_iter()
    .filter(|expected| !contents.contains(expected))
    .map(|expected| format!("{VALIDATION_WORKFLOW} must name `{expected}`"))
    .collect()
}

/// The release build patches its bundled DuckLake from the list in
/// `ducklake.cmake`; the local build patches from `PATCH_PATHS`. A patch
/// on one list and not the other ships an extension whose bundled DuckLake
/// lacks what its own code sends it.
fn patch_series_problems() -> anyhow::Result<Vec<String>> {
    let config = read(crate::ducklake_patch::CONFIG_PATH)?;
    let in_cmake: Vec<&str> = config
        .lines()
        .filter_map(|line| line.trim().strip_prefix("${CMAKE_CURRENT_LIST_DIR}/"))
        .filter(|name| {
            std::path::Path::new(name)
                .extension()
                .is_some_and(|extension| extension.eq_ignore_ascii_case("patch"))
        })
        .collect();
    let in_xtask: Vec<&str> = crate::ducklake_patch::PATCH_PATHS
        .iter()
        .filter_map(|path| path.rsplit('/').next())
        .collect();
    let mut problems = Vec::new();
    for name in &in_xtask {
        if !in_cmake.contains(name) {
            problems.push(format!(
                "{} applies `{name}` but {} does not, so a release build ships a DuckLake \
                 without it",
                "xtask/src/ducklake_patch.rs",
                crate::ducklake_patch::CONFIG_PATH
            ));
        }
    }
    for name in &in_cmake {
        if !in_xtask.contains(name) {
            problems.push(format!(
                "{} applies `{name}` but xtask/src/ducklake_patch.rs does not",
                crate::ducklake_patch::CONFIG_PATH
            ));
        }
    }
    if in_cmake != in_xtask && problems.is_empty() {
        problems.push(format!(
            "{} and xtask/src/ducklake_patch.rs apply the DuckLake patches in different orders",
            crate::ducklake_patch::CONFIG_PATH
        ));
    }
    Ok(problems)
}

/// Every `<DuckDB version> <DuckLake commit>` entry in `source-pins`, in
/// file order.
pub fn ducklake_source_pins() -> anyhow::Result<Vec<(String, String)>> {
    Ok(parse_source_pins(&read(DUCKLAKE_RELEASE_PINS)?)
        .into_iter()
        .map(|(version, commit)| (version.to_owned(), commit.to_owned()))
        .collect())
}

fn parse_source_pins(contents: &str) -> Vec<(&str, &str)> {
    contents
        .lines()
        .map(str::trim)
        .filter(|line| !line.is_empty() && !line.starts_with('#'))
        .filter_map(|line| line.split_once(char::is_whitespace))
        .map(|(version, commit)| (version, commit.trim()))
        .collect()
}

fn ducklake_release_problems(
    versions: &[String],
    primary_commit: &str,
) -> anyhow::Result<Vec<String>> {
    let contents = read(DUCKLAKE_RELEASE_PINS)?;
    let pins = parse_source_pins(&contents);
    let mut problems = Vec::new();

    for version in versions {
        if !pins.iter().any(|(pinned, _)| *pinned == version) {
            problems.push(format!(
                "{DUCKLAKE_RELEASE_PINS} has no DuckLake source pin for DuckDB `{version}`"
            ));
        }
    }
    for (version, _) in &pins {
        if !versions.iter().any(|supported| supported == version) {
            problems.push(format!(
                "{DUCKLAKE_RELEASE_PINS} pins DuckDB `{version}`, which is not supported"
            ));
        }
    }
    if pins.len() != versions.len() {
        problems.push(format!(
            "{DUCKLAKE_RELEASE_PINS} has {} source pins for {} supported DuckDB versions",
            pins.len(),
            versions.len()
        ));
    }
    for (version, commit) in &pins {
        if commit.len() != 40
            || !commit
                .chars()
                .all(|character| character.is_ascii_hexdigit())
        {
            problems.push(format!(
                "{DUCKLAKE_RELEASE_PINS} gives DuckDB `{version}` a non-commit pin `{commit}`"
            ));
        }
    }
    if !pins
        .iter()
        .any(|(version, commit)| *version == versions[0] && *commit == primary_commit)
    {
        problems.push(format!(
            "{DUCKLAKE_RELEASE_PINS} does not map primary DuckDB `{}` to DuckLake `{primary_commit}`",
            versions[0]
        ));
    }

    Ok(problems)
}

/// The explicit DuckLake source paired with the primary DuckDB release.
fn pinned_ducklake_commit() -> Result<String, String> {
    let pins = read(DUCKLAKE_RELEASE_PINS).map_err(|error| error.to_string())?;
    bundled_ducklake_commit(&pins, duckdb_pin()).map(str::to_owned)
}

fn bundled_ducklake_commit<'a>(contents: &'a str, version: &str) -> Result<&'a str, String> {
    let matching: Vec<_> = parse_source_pins(contents)
        .into_iter()
        .filter(|(release, _)| *release == version)
        .collect();
    let [(_, commit)] = matching.as_slice() else {
        return Err(format!("expected one DuckLake source for {version}"));
    };
    if commit.len() != 40
        || !commit
            .chars()
            .all(|character| character.is_ascii_hexdigit())
    {
        return Err(format!(
            "DuckLake source for {version} must be a full commit"
        ));
    }
    Ok(commit)
}

/// The DuckLake commit DuckDB's extension config declares — the one
/// `INSTALL ducklake` against the pinned CLI resolves to.
pub fn declared_ducklake_commit(config: &str) -> Option<&str> {
    config
        .split_whitespace()
        .skip_while(|word| *word != "GIT_TAG")
        .nth(1)
        .map(|commit| commit.trim_end_matches(')'))
        .filter(|commit| !commit.is_empty())
}

/// What the first pair of backticks after `marker` encloses.
fn backticked_after<'a>(contents: &'a str, marker: &str) -> Option<&'a str> {
    let after = contents.find(marker)? + marker.len();
    let rest = contents.get(after..)?;
    let open = rest.find('`')? + 1;
    let quoted = rest.get(open..)?;
    quoted.find('`').and_then(|end| quoted.get(..end))
}

/// The value of a `const NAME: &str = "…";` declaration.
fn string_constant<'a>(contents: &'a str, name: &str) -> Option<&'a str> {
    let opening = format!("const {name}: &str = \"");
    let start = contents.find(&opening)? + opening.len();
    let rest = contents.get(start..)?;
    rest.find('"').and_then(|end| rest.get(..end))
}

fn ducklake_commit_matches(commit: &str, pinned: &str) -> bool {
    pinned.len() >= SHORT_COMMIT
        && pinned.len() <= commit.len()
        && pinned
            .chars()
            .all(|character| character.is_ascii_hexdigit())
        && commit.starts_with(pinned)
}

/// Every place naming a DuckLake commit that disagrees with `commit`.
///
/// The suite's constant may use the full commit or an unambiguous prefix;
/// prose only has to carry the conventional short form, since the same file
/// can quote the commit in more than one form.
fn ducklake_problems(commit: &str) -> anyhow::Result<Vec<String>> {
    let short = commit.get(..SHORT_COMMIT).unwrap_or(commit);
    let mut problems = Vec::new();

    // The whole commit, not a prefix: the task fetches this revision and
    // then refuses a checkout whose `HEAD` is anything else.
    match string_constant(&read(DUCKLAKE_PATCH_TASK)?, "DUCKLAKE_REVISION") {
        Some(revision) if revision == commit => {}
        Some(revision) => problems.push(format!(
            "{DUCKLAKE_PATCH_TASK} fetches DuckLake `{revision}`, but {DUCKLAKE_RELEASE_PINS} \
             declares `{commit}`"
        )),
        None => problems.push(format!(
            "{DUCKLAKE_PATCH_TASK} declares no `DUCKLAKE_REVISION`"
        )),
    }

    match string_constant(&read(WIRE_CONTRACT)?, "DUCKLAKE_SOURCE_COMMIT") {
        Some(pinned) if ducklake_commit_matches(commit, pinned) => {}
        Some(pinned) => problems.push(format!(
            "{WIRE_CONTRACT} pins DuckLake `{pinned}`, but {DUCKLAKE_RELEASE_PINS} declares \
             `{commit}` — re-verify every pin in that file against the new DuckLake"
        )),
        None => problems.push(format!(
            "{WIRE_CONTRACT} declares no `DUCKLAKE_SOURCE_COMMIT`"
        )),
    }

    for file in DUCKLAKE_PROSE {
        if !read(file)?.contains(short) {
            problems.push(format!(
                "{file} never names the DuckLake commit `{short}` that {DUCKLAKE_RELEASE_PINS} declares"
            ));
        }
    }

    Ok(problems)
}

/// The complaint that a workflow calls the reusable extension build at one
/// extension-ci-tools ref and asks it to generate the build matrix from
/// another.
///
/// The two are one artifact: the distribution matrix a `ci_tools_version`
/// checkout supplies is read by the workflow body at the `uses:` ref, so an
/// older matrix omits fields a newer body requires. That drops the platforms
/// it cannot describe silently — no job, no failure, an incomplete release.
fn tools_ref_problem(file: &str, contents: &str) -> Option<String> {
    let called = word_after(contents, "_extension_distribution.yml@")?;
    let generated_from = word_after(contents, "ci_tools_version: ")?;
    (called != generated_from).then(|| {
        format!(
            "{file} calls extension-ci-tools `{called}` but generates its build matrix from \
             `{generated_from}`; both must name the same ref, or the platforms the older \
             matrix cannot describe are dropped without failing"
        )
    })
}

/// The run of non-whitespace immediately after `marker`.
fn word_after<'a>(contents: &'a str, marker: &str) -> Option<&'a str> {
    let after = contents.find(marker)? + marker.len();
    let rest = contents.get(after..)?;
    let end = rest.find(char::is_whitespace).unwrap_or(rest.len());
    rest.get(..end).filter(|word| !word.is_empty())
}

/// A repo-relative file, read whole.
fn read(file: &str) -> anyhow::Result<String> {
    std::fs::read_to_string(workspace_root().join(file)).with_context(|| format!("reading {file}"))
}

/// The commit the submodule at `path` is checked out on.
fn submodule_commit(path: &str) -> anyhow::Result<String> {
    let output = Command::new("git")
        .args(["-C", path, "rev-parse", "HEAD"])
        .current_dir(workspace_root())
        .output()
        .with_context(|| format!("running git rev-parse in {path}"))?;
    if !output.status.success() {
        bail!(
            "git rev-parse exited with {}: {}",
            output.status,
            String::from_utf8_lossy(&output.stderr).trim()
        );
    }
    Ok(String::from_utf8_lossy(&output.stdout).trim().to_string())
}

/// Every `vN.N.N`-shaped DuckDB version in `contents` that the manifest
/// does not list. Scoped to the `v1.` prefix so a Rust crate version, an
/// action's `@v4`, or a DuckLake branch name is not mistaken for one.
fn stale_versions(contents: &str, supported: &[String]) -> Vec<String> {
    let mut found: Vec<String> = Vec::new();
    for (index, _) in contents.match_indices("v1.") {
        let rest = &contents[index..];
        let end = rest
            .find(|c: char| !(c.is_ascii_digit() || c == '.' || c == 'v'))
            .unwrap_or(rest.len());
        let candidate = rest[..end].trim_end_matches('.');
        // Three components: a DuckDB release, not a `v1.5` series name.
        if candidate.split('.').count() != 3 {
            continue;
        }
        if !supported.iter().any(|version| version == candidate)
            && !found.iter().any(|seen| seen == candidate)
        {
            found.push(candidate.to_string());
        }
    }
    found
}

#[cfg(test)]
mod tests {
    use super::*;

    /// Comments, blank lines and trailing whitespace are not entries.
    #[test]
    fn source_pins_parse_to_their_version_and_commit() {
        let contents = "# DuckDB version DuckLake commit\n\nv1.5.6 aaaa  \nv1.5.5 bbbb\n";
        assert_eq!(
            parse_source_pins(contents),
            vec![("v1.5.6", "aaaa"), ("v1.5.5", "bbbb")]
        );
    }

    /// A release ref is a `v` and a tag body, whatever the release is
    /// called: a prerelease carries a suffix a patch release does not.
    #[test]
    fn a_release_ref_is_a_v_and_a_tag_body() {
        for version in ["v1.5.6", "v2.0.0-alpha1", "v2.0.0-rc.1", "v2.0"] {
            assert!(
                crate::duckdb::is_release(version),
                "`{version}` names a release"
            );
        }
        for version in ["", "v", "main", "1.5.6", "v 1.5.6", "vnext"] {
            assert!(
                !crate::duckdb::is_release(version),
                "`{version}` names no release"
            );
        }
    }

    /// The manifest parses to at least one version, and the primary is the
    /// first of them.
    #[test]
    fn the_manifest_parses_and_leads_with_the_primary_pin() {
        let supported = supported_duckdb_versions();
        assert!(!supported.is_empty(), "the manifest lists no versions");
        assert_eq!(supported[0], duckdb_pin());
        for version in &supported {
            assert!(
                crate::duckdb::is_release(version),
                "`{version}` names no DuckDB release"
            );
        }
    }

    /// The declaration this parses is DuckDB's, in the exact shape its
    /// extension config writes.
    #[test]
    fn the_ducklake_commit_is_read_out_of_duckdbs_extension_config() {
        let config = "duckdb_extension_load(ducklake\n    \
             GIT_URL https://github.com/duckdb/ducklake\n    \
             GIT_TAG d8a1881e22516ea3d186d73e83c65fe5bd1a1dc4\n)\n";
        assert_eq!(
            declared_ducklake_commit(config),
            Some("d8a1881e22516ea3d186d73e83c65fe5bd1a1dc4")
        );
        // A one-line form closes the call on the same word.
        assert_eq!(
            declared_ducklake_commit("duckdb_extension_load(ducklake GIT_TAG abc123)"),
            Some("abc123")
        );
        assert_eq!(declared_ducklake_commit("GIT_URL only\n"), None);
    }

    #[test]
    fn a_backticked_value_is_read_after_its_marker() {
        let table = "| DuckDB | **v1.5.5** (git hash `d8cdaa33fd`, codename Variegata) |";
        assert_eq!(backticked_after(table, "git hash "), Some("d8cdaa33fd"));
        assert_eq!(backticked_after(table, "no such marker"), None);
    }

    #[test]
    fn a_string_constant_is_read_by_name() {
        let source = "const OTHER: &str = \"no\";\nconst WANTED: &str = \"yes\";\n";
        assert_eq!(string_constant(source, "WANTED"), Some("yes"));
        assert_eq!(string_constant(source, "MISSING"), None);
    }

    #[test]
    fn a_ducklake_pin_may_be_the_full_commit_or_an_unambiguous_prefix() {
        let commit = "d8a1881e22516ea3d186d73e83c65fe5bd1a1dc4";

        assert!(ducklake_commit_matches(commit, commit));
        assert!(ducklake_commit_matches(commit, "d8a1881e"));
        assert!(!ducklake_commit_matches(commit, "d8a1881"));
        assert!(!ducklake_commit_matches(commit, "d8a1881f"));
        assert!(!ducklake_commit_matches(commit, "not-a-commit"));
    }

    /// Every checked-in workflow that builds the extension waits on the job
    /// that loads what it built.
    #[test]
    fn every_building_workflow_gates_publishing_on_validation() {
        for file in BUILDING_WORKFLOWS {
            let contents = read(file).expect("reading the workflow");
            assert_eq!(smoke_problem(file, &contents), None);
        }
    }

    /// Every checked-in build takes the releases it builds from the manifest.
    #[test]
    fn distribution_builds_take_every_version_from_the_manifest() {
        for file in BUILDING_WORKFLOWS {
            let contents = read(file).expect("reading the workflow");
            let problems = build_version_problems(file, &contents);
            assert!(problems.is_empty(), "{problems:?}");
        }
    }

    /// The checked-in validation workflow loads one artifact per version.
    #[test]
    fn the_validation_workflow_is_driven_by_the_manifest() {
        let contents = read(VALIDATION_WORKFLOW).expect("reading the workflow");
        let problems = validation_problems(&contents);
        assert!(problems.is_empty(), "{problems:?}");
    }

    /// The matrix a workflow reads is every supported release, as JSON.
    #[test]
    fn the_version_matrix_is_the_manifest_as_json() {
        let matrix = version_matrix(&["v2.0.0".to_owned(), "v1.5.6".to_owned()]);

        assert_eq!(matrix, "[\"v2.0.0\",\"v1.5.6\"]");
    }

    /// The patch task targets the release the manifest calls primary.
    #[test]
    fn the_patch_task_targets_the_primary_pin() {
        let source = read(DUCKLAKE_PATCH_TASK).expect("reading the patch task");
        assert_eq!(
            string_constant(&source, "SUPPORTED_DUCKDB_PIN"),
            Some(duckdb_pin())
        );
    }

    /// Bundled source selection is exact and independent of stock DuckLake.
    #[test]
    fn bundled_source_can_differ_from_stock_ducklake() {
        let pins = "v2.0.1 32721f5b28cb0353db6645d345094a6d81809fe7\n";
        assert_eq!(
            bundled_ducklake_commit(pins, "v2.0.1").expect("explicit source"),
            "32721f5b28cb0353db6645d345094a6d81809fe7"
        );
        assert!(bundled_ducklake_commit(pins, "v2.0.0").is_err());
        assert!(bundled_ducklake_commit(&format!("{pins}{pins}"), "v2.0.1").is_err());
        assert!(bundled_ducklake_commit("v2.0.1 main", "v2.0.1").is_err());
    }

    #[test]
    fn every_pinned_ducklake_commit_matches_the_bundled_source() {
        let commit = pinned_ducklake_commit().expect("explicit bundled source");
        assert_eq!(
            ducklake_problems(&commit).expect("reading the pinned files"),
            Vec::<String>::new()
        );
    }

    /// The mismatch that shipped a release with no macOS builds for one of
    /// its DuckDB versions.
    #[test]
    fn a_build_matrix_generated_from_another_tools_ref_is_a_problem() {
        let workflow = |generated_from| {
            format!(
                "    uses: duckdb/extension-ci-tools/.github/workflows/\
                 _extension_distribution.yml@v1.5.5\n      \
                 ci_tools_version: {generated_from}\n"
            )
        };
        assert_eq!(tools_ref_problem("w.yml", &workflow("v1.5.5")), None);
        let problem = tools_ref_problem("w.yml", &workflow("${{ matrix.duckdb_version }}"))
            .expect("a differing ref is a problem");
        assert!(problem.contains("`v1.5.5`"), "{problem}");
    }

    #[test]
    fn a_build_that_publishes_without_validation_is_a_problem() {
        let call = format!(
            "  validate:\n    needs: [versions, build]\n    uses: ./{VALIDATION_WORKFLOW}\n    \
             with:\n      duckdb_versions: ${{{{ needs.versions.outputs.matrix }}}}\n"
        );
        let gated = format!("{call}  release:\n    needs: [build, validate]\n");
        assert_eq!(smoke_problem("w.yml", &gated), None);

        // Calling the workflow without waiting on it publishes regardless.
        let ungated = call;
        let problem =
            smoke_problem("w.yml", &ungated).expect("a build nothing waits on is a problem");
        assert!(
            problem.contains("publish a build nothing loaded"),
            "{problem}"
        );

        let problem = smoke_problem("w.yml", "  release:\n    needs: [build, validate]\n")
            .expect("a build with no validation job is a problem");
        assert!(problem.contains(VALIDATION_WORKFLOW), "{problem}");
    }

    /// `needs:` names whole jobs: a job whose name merely starts with
    /// another's is not that other job.
    #[test]
    fn a_needs_list_names_whole_jobs() {
        assert!(needs_job("    needs: [build, validate]\n", "validate"));
        assert!(needs_job("    needs: validate\n", "validate"));
        assert!(!needs_job("    needs: validate-tag\n", "validate"));
        assert!(!needs_job("  validate:\n", "validate"));
    }

    /// The failure this exists for: a validation workflow pinned to one
    /// version keeps publishing the releases it never loads.
    #[test]
    fn a_validation_workflow_naming_one_version_is_a_problem() {
        let problems = validation_problems(
            "          name: moraine-v9.9.9-extension-${{ matrix.platform }}\n      \
             - run: cargo run -q -p xtask -- validate-release-artifact v9.9.9\n",
        );

        assert_eq!(problems.len(), 2, "{problems:?}");
    }

    #[test]
    fn stale_versions_ignores_series_names_and_known_releases() {
        let supported = vec!["v1.5.4".to_string()];
        assert!(stale_versions("duckdb_version: v1.5.4", &supported).is_empty());
        // A DuckLake branch name is a series, not a release.
        assert!(stale_versions("branch v1.5-variegata", &supported).is_empty());
        assert_eq!(
            stale_versions("duckdb_version: v1.5.3", &supported),
            vec!["v1.5.3".to_string()]
        );
    }
}
