use std::{ffi::OsStr, process::Command};

/// Keeps diagnostics out of query output for both argument and stdin sessions.
pub fn command(path: impl AsRef<OsStr>) -> Command {
    let mut command = Command::new(path);
    command.args([
        "-unsigned",
        "-csv",
        "-no-init",
        "-cmd",
        "SET logging_sink = 'memory';",
    ]);
    command
}

#[test]
#[ignore = "needs the built DuckDB CLI"]
fn diagnostic_logs_do_not_enter_query_results() {
    use std::{io::Write, process::Stdio};

    let path = std::env::var("MORAINE_DUCKDB_CLI").expect("DuckDB CLI path");
    let sql = "CREATE TEMP TABLE before_result AS
                   SELECT write_log('before header', level := 'warning');
               SELECT 42 AS value;
               CREATE TEMP TABLE after_result AS
                   SELECT write_log('after row' || chr(10) || 'continued', level := 'warning');
               SELECT count(*) AS diagnostics FROM duckdb_logs
                   WHERE message IN ('before header', 'after row' || chr(10) || 'continued');";
    for stdin in [false, true] {
        let mut command = command(&path);
        command.stdout(Stdio::piped()).stderr(Stdio::piped());
        if stdin {
            command.stdin(Stdio::piped());
        } else {
            command.args(["-c", sql]);
        }
        let mut child = command.spawn().expect("spawn DuckDB");
        if stdin {
            child
                .stdin
                .take()
                .expect("stdin pipe")
                .write_all(sql.as_bytes())
                .expect("write SQL");
        }
        let output = child.wait_with_output().expect("wait for DuckDB");
        assert!(
            output.status.success(),
            "{}",
            String::from_utf8_lossy(&output.stderr)
        );
        assert_eq!(
            String::from_utf8(output.stdout).unwrap(),
            "value\n42\ndiagnostics\n2\n",
            "stdin={stdin}"
        );
    }
}
