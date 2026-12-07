//! The DuckDB CLI session the benchmark drivers run their scripts through,
//! and the result row a script prints for the driver to read back.

use std::{
    fmt::Write as _,
    io::Write as _,
    path::PathBuf,
    process::{Child, Command, Output, Stdio},
};

use anyhow::{Context as _, ensure};

use crate::{
    catalog_target::{CatalogTarget, sql_literal},
    duckdb, ducklake_patch,
};

/// The binaries one benchmark run drives: the pinned DuckDB CLI and the
/// packaged moraine extension.
pub struct Artifacts {
    pub cli: PathBuf,
    pub moraine: PathBuf,
}

impl Artifacts {
    /// Builds and packages the extension and finds the CLI.
    pub fn prepare() -> anyhow::Result<Self> {
        let moraine = duckdb::build_and_package_extension(&ducklake_patch::prepare()?)?;
        let cli = duckdb::ensure_duckdb_cli()?;
        Ok(Self { cli, moraine })
    }

    /// The statements every script opens with: one thread, the extension
    /// directory, the target's extensions, the extension, the target's
    /// secret.
    pub fn preamble(&self, target: &CatalogTarget) -> anyhow::Result<String> {
        let mut script = String::new();
        let _ = writeln!(script, "SET threads=1;");
        let _ = writeln!(
            script,
            "SET extension_directory={};",
            sql_literal(&duckdb::extension_install_directory().display().to_string())
        );
        script.push_str(&target.extensions_sql());
        let _ = writeln!(
            script,
            "LOAD {};",
            sql_literal(&self.moraine.display().to_string())
        );
        if let Some(secret) = target.secret_sql()? {
            let _ = writeln!(script, "{secret}");
        }
        Ok(script)
    }

    /// Runs `script` through the CLI in batch CSV mode with `env` set and
    /// returns its stdout. A failing script fails with the script and both
    /// of its streams.
    pub fn run_script(
        &self,
        script: &str,
        what: &str,
        env: &[(&str, &str)],
    ) -> anyhow::Result<String> {
        let mut command = Command::new(&self.cli);
        command
            .arg("-unsigned")
            .arg("-batch")
            .arg("-csv")
            .stdin(Stdio::piped())
            .stdout(Stdio::piped())
            .stderr(Stdio::piped());
        for (key, value) in env {
            command.env(key, value);
        }
        let child = command
            .spawn()
            .with_context(|| format!("spawning DuckDB for {what}"))?;
        let output = communicate(child, script)?;
        let stdout = String::from_utf8_lossy(&output.stdout).into_owned();
        ensure!(
            output.status.success(),
            "{what} failed:\n--- script ---\n{script}\n--- stdout ---\n{stdout}\n--- stderr ---\n{}",
            String::from_utf8_lossy(&output.stderr)
        );
        Ok(stdout)
    }
}

/// Feeds `sql` to a spawned CLI while draining both of its pipes, so a
/// large script and a large result cannot deadlock each other.
pub fn communicate(mut child: Child, sql: &str) -> anyhow::Result<Output> {
    let mut input = child.stdin.take().context("DuckDB stdin is unavailable")?;
    std::thread::scope(|scope| {
        let writer = scope.spawn(move || input.write_all(sql.as_bytes()));
        let output = child.wait_with_output();
        writer
            .join()
            .map_err(|_| anyhow::anyhow!("DuckDB stdin writer panicked"))??;
        Ok(output?)
    })
}

/// The comma-separated fields of the result row starting with `marker`,
/// which must hold `expected` of them.
pub fn marker_fields<'a>(
    stdout: &'a str,
    marker: &str,
    expected: usize,
) -> anyhow::Result<Vec<&'a str>> {
    let row = stdout
        .lines()
        .find(|line| line.starts_with(marker))
        .with_context(|| format!("benchmark result row is missing from CLI output:\n{stdout}"))?;
    let fields: Vec<&str> = row.split(',').collect();
    ensure!(
        fields.len() == expected,
        "benchmark result has {} fields, not {expected}",
        fields.len()
    );
    Ok(fields)
}

/// One typed field of a result row.
pub fn parse_field<T>(fields: &[&str], index: usize, name: &str) -> anyhow::Result<T>
where
    T: std::str::FromStr,
    T::Err: std::error::Error + Send + Sync + 'static,
{
    fields
        .get(index)
        .with_context(|| format!("missing `{name}`"))?
        .parse()
        .with_context(|| format!("parsing `{name}`"))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn large_input_and_both_output_pipes_are_drained_together() {
        let child = Command::new("tee")
            .arg("/dev/stderr")
            .stdin(Stdio::piped())
            .stdout(Stdio::piped())
            .stderr(Stdio::piped())
            .spawn()
            .unwrap();
        let sql = "x".repeat(1024 * 1024);
        let (sender, receiver) = std::sync::mpsc::channel();
        std::thread::spawn(move || sender.send(communicate(child, &sql)).unwrap());
        let output = receiver
            .recv_timeout(std::time::Duration::from_secs(10))
            .unwrap()
            .unwrap();
        assert!(output.status.success());
        assert_eq!(output.stdout.len(), 1024 * 1024);
        assert_eq!(output.stderr, output.stdout);
    }

    #[test]
    fn the_marked_row_is_read_by_field() {
        let stdout = "Run Time (s): real 0.1\nRESULT,3,4.5\n";
        let fields = marker_fields(stdout, "RESULT", 3).unwrap();
        assert_eq!(parse_field::<u64>(&fields, 1, "count").unwrap(), 3);
        assert!((parse_field::<f64>(&fields, 2, "ms").unwrap() - 4.5).abs() < f64::EPSILON);
        assert!(marker_fields(stdout, "RESULT", 2).is_err());
        assert!(marker_fields("nothing\n", "RESULT", 3).is_err());
    }
}
