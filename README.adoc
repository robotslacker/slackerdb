= SlackerDB

image::docs/images/robotslacker.jpg[RobotSlacker,220]

SlackerDB is a Java-based service layer that puts DuckDB on the network. It speaks
the PostgreSQL wire protocol, so standard PostgreSQL clients (JDBC, ODBC, libpq,
psql, Python) connect without a special driver, and multiple clients can share one
DuckDB database. It also provides PostgreSQL `COPY`, registered SQL services,
HTTP management APIs, a WebSocket SQL channel, a plugin system, and a database
proxy for multi-instance deployments.

== Documentation

The manuals live under `docs/` and are built from `docs/en/index.adoc` and `docs/zh_cn/index_cn.adoc`.
Each index has a table of contents and includes the chapter files.

* English manual: link:docs/en/index.adoc[docs/en/index.adoc]
* Chinese manual: link:docs/zh_cn/index_cn.adoc[docs/zh_cn/index_cn.adoc]

PDFs are generated only with the `pdf` profile:

[source,bash]
----
mvn -Ppdf -pl docs package
# -> dist/slackerdb-docs_<version>.zip
#    slackerdb-en.pdf
#    slackerdb-zh_cn.pdf
----

== Quick start

Requirements: JDK 21, Maven 3.9+ (Node 24 only for the optional web console).

[source,bash]
----
mvn clean package -DskipTests
unzip dist/slackerdb-dist_<version>.zip -d slackerdb
cd slackerdb

# terminal 1: start the server on an explicit port
java -jar jlib/slackerdb-dbserver-*.jar --data_dir ./data --port 5432 start

# terminal 2: connect with the bundled client
bin/dbcli.sh --logon 127.0.0.1:5432/postgres
----

See the Getting Started chapter in the manual for configuration templates,
daemon mode, dbproxy, and offline builds.

== Related Components

Maintained separately, not part of this repository:

* moraine (DuckLake metadata extension, used by clusters): https://gitee.com/RobotSlacker/moraine[Gitee] / https://github.com/robotslacker/moraine[GitHub]
* duckdb-slackerdb (DuckDB extension that attaches SlackerDB): https://gitee.com/RobotSlacker/duckdb-slackerdb[Gitee] / https://github.com/robotslacker/duckdb-slackerdb[GitHub]
* javatools (offline build plugin): https://gitee.com/RobotSlacker/javatools[Gitee] / https://github.com/robotslacker/javatools[GitHub]

== License

SlackerDB is released into the public domain under the Unlicense; see
link:LICENSE[LICENSE]. Third-party components and their licenses are listed in
link:THIRD-PARTY-NOTICES.md[THIRD-PARTY-NOTICES.md] and link:NOTICE[NOTICE];
the EPL-2.0 text is at link:LICENSES/EPL-2.0.txt[LICENSES/EPL-2.0.txt].
