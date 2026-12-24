# Building the dbInstall package

[中文](PACKAGING.md)

For release builders: how to build SlackerDB's offline installer package from the sources and third-party files. Using the package is described in the "dbInstall" chapter of the project manual.

The package is built by `installer-framework/pack/pack.sh`, **not by Maven**; Maven only produces the program files that go into it. Steps:

1. [Build the program files](#step-1-build-the-program-files)
2. [Prepare the resource directory](#step-2-prepare-the-resource-directory)
3. [Pack](#step-3-pack)
4. [Verify the package](#step-4-verify-the-package)

Run all commands below in the source root.

## Requirements for the build machine

- JDK 21, Maven and Node, as needed to build the sources.
- `bash`, `tar`, `unzip`, and `sha256sum` or `shasum`. Windows packages also need `zip` (on Windows without `zip`, the script uses the system's `tar.exe`).
- Linux packages can be built on Linux or macOS; Windows packages need bash (Linux, macOS, or Git Bash / WSL on Windows).
- The resources can be downloaded elsewhere and copied over; packing itself needs no network.

## Step 1: build the program files

```bash
mvn -q clean package -DskipTests
```

Afterwards you should have:

- `dist/slackerdb-dist_<version>.zip`: the distribution;
- `dbInstall/target/dbinstall.jar`: the installer.

Keep only one `slackerdb-dist_*.zip` in `dist/`: `pack.conf` takes the first one it finds, so an old version left there would end up in the package. Clean `dist/` before changing versions.

## Step 2: prepare the resource directory

Third-party files (JDK, DuckDB offline extensions, silo, WinSW) go under `dbInstall/resource/`, by kind and then by platform. Platforms use DuckDB's names:

| Directory | Platform | `--host` / `--targets` of `pack.sh` |
|---|---|---|
| `linux_amd64` | Linux x86-64 | `linux-x64` |
| `linux_arm64` | Linux aarch64 | `linux-aarch64` |
| `windows_amd64` | Windows x86-64 | `windows-x64` |

Before running `pack.sh` the directory should look like this (prepare only the platforms you actually pack):

```
dbInstall/resource/
├── jdk/                                   JDK 21, unpacked contents, no extra directory level
│   ├── linux_amd64/
│   │   ├── bin/java                       must exist
│   │   ├── lib/
│   │   ├── conf/
│   │   └── ...
│   ├── linux_arm64/
│   │   └── bin/java ...
│   └── windows_amd64/
│       └── bin/java.exe ...
├── extensions/                            DuckDB offline extensions, same version as the DuckDB in dbserver
│   ├── linux_amd64/
│   │   ├── httpfs.duckdb_extension
│   │   ├── ducklake.duckdb_extension
│   │   ├── moraine.duckdb_extension
│   │   ├── postgres_scanner.duckdb_extension
│   │   ├── sqlite_scanner.duckdb_extension
│   │   ├── quack.duckdb_extension
│   │   └── autocomplete.duckdb_extension
│   ├── linux_arm64/                       same files
│   └── windows_amd64/                     same files, moraine is optional
├── silo/                                  silo (S3 object storage), optional
│   ├── linux_amd64/
│   │   ├── silo                           the executable
│   │   └── LICENSE, NOTICE, README.md
│   ├── linux_arm64/                       same files
│   └── windows_amd64/
│       └── silo.exe ...
└── winsw/
    └── windows_amd64/
        └── WinSW-x64.exe                  Windows only
```

These directories are in the repository, and every place that needs a file has a placeholder, `<file name>.placeholder`, which says what belongs there, where to get it and how to put it in place. The real file goes next to it, without the `.placeholder` suffix. Keep the placeholders; they are never packed. The real files are in `.gitignore`.

If you are not sure what is missing, just run step 3: `pack.sh` lists the missing files with their full paths and how to get them.

### JDK

- JDK 21, the complete JDK for the platform, for example [Eclipse Temurin](https://adoptium.net/temurin/releases/?version=21). It runs the installer and is also installed to `<installation directory>/jdk/` on the target.
- Put the *contents* of the JDK under `jdk/<platform>/` so that `bin/java` (Windows: `bin/java.exe`) exists; `jdk/linux_amd64/jdk-21.0.x/bin/java` is wrong:

  ```bash
  tar -xzf <JDK package>.tar.gz --strip-components=1 -C dbInstall/resource/jdk/linux_amd64
  ```
- Linux JDKs must be glibc builds (not musl / Alpine).

### DuckDB offline extensions

| Extension | Used for | Source |
|---|---|---|
| `httpfs` | S3 access, encrypted databases | DuckDB extension repository |
| `ducklake` | DuckLake (standalone-lake, cluster-lake) | DuckDB extension repository |
| `postgres_scanner` | PostgreSQL metadata databases | DuckDB extension repository |
| `sqlite_scanner` | SQLite metadata databases | DuckDB extension repository |
| `quack` | Quack metadata databases | DuckDB extension repository |
| `autocomplete` | Completion and formatting in the dbDesk SQL console | DuckDB extension repository |
| `moraine` | moraine metadata databases (the default for clusters) | SlackerDB's moraine branch, see below |

All are required, except `moraine` on Windows: the package builds without it, but Windows nodes then cannot use moraine metadata.

The version must match the DuckDB built into dbserver **exactly**. There is no version directory: `pack.sh` reads the version and platform from the extension files, reports mismatches, and arranges the files as `extensions/v<version>/<platform>/`, the layout DuckDB needs, while packing. It also prints the version it expects (`pack-hook: dbserver uses DuckDB v2.0.1`).

Download from the extension repository (v2.0.1 and linux_amd64 as an example; the repository serves `.gz` files, which **must be decompressed**):

```bash
VER=v2.0.1
PLAT=linux_amd64
for ext in httpfs ducklake postgres_scanner sqlite_scanner quack autocomplete; do
    curl -fsSL "https://extensions.duckdb.org/$VER/$PLAT/$ext.duckdb_extension.gz" \
        | gunzip > "dbInstall/resource/extensions/$PLAT/$ext.duckdb_extension"
done
```

**moraine**: do not use the file from DuckDB's community extension repository; it lacks fixes SlackerDB needs. Use a build of SlackerDB's branch (<https://github.com/robotslacker/moraine> or <https://gitee.com/RobotSlacker/moraine>, branch `slackerdb`); see `moraine.duckdb_extension.placeholder`.

Other extensions you need offline can go into the same directory; they are installed into `<installation directory>/extensions/` on the target.

### silo (optional)

[silo](https://github.com/pgsty/silo) is an S3-compatible object storage. With silo in the package, a cluster installation can deploy it; the package also builds without it, and then only existing S3 storage or a shared file system can be used. Packing prints a note for every platform without silo.

Download the release for each platform from <https://github.com/pgsty/silo/releases> (tested version: `RELEASE.2026-12-16T00-00-00Z`), verify the checksum and unpack it into `silo/<platform>/`:

```bash
tar -xzf silo_<version>_linux_amd64.tar.gz -C dbInstall/resource/silo/linux_amd64
tar -xzf silo_<version>_linux_arm64.tar.gz -C dbInstall/resource/silo/linux_arm64
unzip silo_<version>_windows_amd64.zip -d dbInstall/resource/silo/windows_amd64
```

silo is licensed under AGPL-3.0: keep `LICENSE` and `NOTICE` from the release, they are distributed with the package. Each platform adds about 38 MB.

### WinSW

WinSW hosts the services on Windows. Download the 64-bit executable from <https://github.com/winsw/winsw/releases> and save it as `dbInstall/resource/winsw/windows_amd64/WinSW-x64.exe` (this exact name).

### Moving from the old layout

The layout used to be `resource/<linux-x64 etc.>/{jdk,extensions/v<version>/<platform>,winsw}`. Files you already have can simply be moved, for example for Linux x86-64:

```bash
cd dbInstall/resource
cp -a linux-x64/jdk/. jdk/linux_amd64/ && rm -r linux-x64/jdk
mv linux-x64/extensions/v*/linux_amd64/*.duckdb_extension extensions/linux_amd64/
```

`pack.sh` also prints such commands when it finds files in the old directories.

## Step 3: pack

```bash
PACK=installer-framework/pack/pack.sh

# Linux x86-64; add linux-aarch64 when installing to aarch64 nodes as well
$PACK --conf dbInstall/pack/pack.conf --host linux-x64 --targets linux-x64,linux-aarch64

# A package that runs on aarch64 machines
$PACK --conf dbInstall/pack/pack.conf --host linux-aarch64

# Windows
$PACK --conf dbInstall/pack/pack.conf --host windows-x64
```

| Option | Description |
|---|---|
| `--host` | Platform the installer runs on: `linux-x64`, `linux-aarch64` or `windows-x64` |
| `--targets` | Platforms whose programs go into the package, comma-separated; only the host by default. It must contain every platform the installer will install to, in any combination (Linux and Windows nodes together: `linux-x64,windows-x64`) |
| `--version` | Overrides the version (default: the version in the dist file name) |
| `--out` | Output directory (default: `dist/` in the source root) |
| `-h`, `--help` | Shows the usage |

Wrong options exit with code 2 and show the usage; missing files and failed checks exit with code 1. Messages are Chinese or English depending on the system locale.

- If the script lacks the execute permission (sources copied from Windows, for example), run `bash installer-framework/pack/pack.sh ...`.
- If the DuckDB version cannot be detected, set it: `DUCKDB_VERSION=2.0.1 $PACK ...`.
- On Windows you can also use `installer-framework\pack\pack.ps1 -Conf dbInstall\pack\pack.conf -Version <version>`. The version is required, and `bash` must be available for the check script.

On success the last line shows where the package is. Contents of `slackerdb-installer-<version>-<host>.tar.gz` (`.zip` for Windows):

```
slackerdb-installer-0.2.3-linux-x64/
├── install.sh / install.bat         launcher: runs the installer with the bundled JDK
├── installer/dbinstall.jar          the installer (from dbInstall/target/)
├── payload/common.tar.gz            platform-independent program files (from dist/slackerdb-dist_<version>.zip)
├── payload/linux-x64.tar.gz         platform files: jdk/, extensions/, silo/ if provided, plus winsw/ on Windows (from dbInstall/resource/)
├── payload/linux-aarch64.tar.gz     other platforms added with --targets
├── samples/                         sample response files (from dbInstall/samples/)
├── README.txt                       from dbInstall/pack/README.txt
└── SHA256SUMS                       checksums
```

## Step 4: verify the package

1. Unpack and verify the checksums:

   ```bash
   tar -xzf dist/slackerdb-installer-0.2.3-linux-x64.tar.gz -C /tmp
   cd /tmp/slackerdb-installer-0.2.3-linux-x64
   sha256sum -c SHA256SUMS        # macOS: shasum -a 256 -c SHA256SUMS
   ```
2. `./install.sh --version` prints the right version and `./install.sh --print-sample` a complete sample.
3. Rehearse: `./install.sh -f samples/install-standalone.yaml --dry-run` should end with exit code 0 (checks only, no changes).
4. Install for real on a clean test machine and create a database; check that the services start, that clients can connect and that dbDesk opens:

   ```bash
   ./install.sh -f samples/install-standalone.yaml
   ./install.sh -f samples/create-database.yaml
   ```
5. For a cluster package, also run `samples/install-cluster.yaml` on a test cluster and check that the shared storage probe passes on every node; with silo in the package, also run `samples/install-cluster-silo.yaml`.

## Common errors

| Message | Fix |
|---|---|
| `option --conf needs a value`, `unknown option: ...` | Correct the command as shown in the usage |
| `dbinstall.jar` or `slackerdb-dist_*.zip` missing | Run step 1 |
| `bin/java`, `WinSW-x64.exe` etc. missing | Provide each file as described under "How"; if the JDK is one directory too deep, move its contents up one level |
| `<name>.duckdb_extension` missing | Run the download command in the message; for moraine see the placeholder |
| `....duckdb_extension.gz is still compressed` | Run the `gunzip` command in the message |
| `... is not a DuckDB extension` | Incomplete download or not decompressed; download it again |
| `... is built for ...` | Use the platform and version the message asks for |
| `... is not an executable for ..., replace it with silo for ...` | Download silo again for the platform of the directory |
| `... has files but no silo` | The release was unpacked one directory too deep or renamed; unpack it again as described above |
| `cannot tell the DuckDB version from ...` | Set `DUCKDB_VERSION=x.y.z` |

## When versions change

- **New SlackerDB version**: clean the old distribution out of `dist/`, then start from step 1; the resources can be reused.
- **DuckDB upgrade**: get all extensions again for the new version (including moraine) and overwrite the old files; the version in the placeholders in the repository changes as well.
- **silo update**: empty `resource/silo/<platform>/` and unpack the new release, keeping the placeholder.
- **JDK update**: empty `resource/jdk/<platform>/` and unpack the new JDK, keeping the placeholder.
