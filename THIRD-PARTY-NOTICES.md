# Third-party notices

SlackerDB itself is released into the public domain under the Unlicense (see
`LICENSE`).  The distribution also contains the third-party components listed
below.  Each component remains under its own license; this file is an
attribution summary, not a replacement for those licenses.

## Scope and conventions

* Applies to the binary distribution `slackerdb-dist_<version>.zip`
  (`jlib/*.jar`, `bin/*`, `conf/*`).
* Version numbers and license names below are the resolved runtime values for
  the **0.2.4** build.
* Full license texts that ship inside a dependency are retained in the bundled
  JARs under `META-INF/` (Spring Boot "fat" JARs keep them in
  `BOOT-INF/lib/*.jar`).
* The EPL-2.0 text is also provided at `LICENSES/EPL-2.0.txt`.

## License summary

| License | Main components |
| --- | --- |
| Apache License 2.0 | Netty 4.1.132, Spring Boot 4.1.1 / Spring Framework 7.0.9, Jetty 12.1.12 (also EPL-2.0), Javalin 7.2.3 (with the Javalin OpenAPI / Swagger plugins 7.2.3), Swagger UI 5.31.2, Apache Tomcat 11.0.24, Vaadin 25.3.x, Jackson 2.21.5 / 3.1.5, Hibernate Validator 9.1.3, PF4J 3.13.0, Quartz 2.5.2, Caffeine 3.2.0, SnakeYAML 2.5, fastjson2 2.0.61, MySQL binlog connector 0.30.1, Atmosphere 3.0.5, Kotlin stdlib/reflect 2.3.21, micrometer / reactor, log4j-api / log4j-to-slf4j 2.25.5, commons-io 2.18.0, commons-logging 1.3.6, sqlite-jdbc 3.51.1.0, and other Apache-2.0 transitive libraries |
| MIT | DuckDB JDBC 2.0.1.0, OSHI 6.9.2, SLF4J 2.0.18 (including `jcl-over-slf4j`, `jul-to-slf4j`), Waffle 1.9.1 / 3.5.1, Java-WebSocket 1.6.0, jsoup 1.23.2, java-semver 0.10.2, checker-qual 3.42.0 |
| BSD 2-Clause | PostgreSQL JDBC 42.7.2, Ongres SCRAM 3.1 (`scram-client`, `scram-common`), Ongres stringprep 2.2 (`saslprep`, `stringprep`) |
| BSD 3-Clause | ANTLR4 runtime 4.13.2, JLine 3.26.3, JSch 0.2.18, ASM 9.10.1, protobuf-java 4.35.1, zstd-jni 1.5.0-2 |
| EPL-2.0 OR LGPL-2.1-only | Logback Classic/Core 1.5.38 (this distribution uses EPL-2.0) |
| EPL-2.0 OR GPL-2.0 with Classpath Exception | Jakarta Annotation 3.0.0, Jakarta Interceptor 2.1.0, Jakarta Servlet 6.1.0, Jakarta Transaction 2.0.1 (this distribution uses EPL-2.0) |
| Eclipse Distribution License 1.0 (BSD-3-Clause) | Jakarta Activation 2.1.4, Jakarta XML Bind API 4.0.5 |
| LGPL-2.1-or-later OR Apache-2.0 | JNA 5.17.0, `jna-platform` 5.17.0 (this distribution uses Apache-2.0) |
| GPL-2.0 with Universal FOSS Exception | MySQL Connector/J 8.3.0 (see the special note below) |
| CC0-1.0 | reactive-streams 1.0.4 |

## Notes on specific components

### MySQL Connector/J (GPL-2.0 with Universal FOSS Exception)

`com.mysql:mysql-connector-j:8.3.0` is distributed unmodified as part of the
CDC/sync capability.  Its license is GPL-2.0 with the Universal FOSS Exception.
That exception permits distributing it together with an OSI-approved
open-source project such as SlackerDB (Unlicense), but the GPL text and the
exception still apply to the Connector/J code itself.  Source for Connector/J
is available from the upstream MySQL project and Maven Central; keep the
`mysql-connector-j` artifact paired with its source artifact when redistributing
a modified copy.

### Jetty (Apache-2.0 OR EPL-2.0)

Jetty 12 is dual-licensed.  This distribution relies on the Apache-2.0 option;
the EPL-2.0 text is included anyway because other components use it.

### Logback and Jakarta APIs

Both are dual-licensed and this distribution relies on EPL-2.0.  The full
EPL-2.0 text is at `LICENSES/EPL-2.0.txt`.

## Planned addition: EclipseStore (EPL-2.0)

A future release is planned to embed **EclipseStore** at a stable upstream
version, for example:

```
org.eclipse.store:storage-embedded
org.eclipse.store:storage-rest
org.eclipse.store:integrations-spring-boot3
```

EclipseStore is licensed under the **Eclipse Public License 2.0 (EPL-2.0)**.
It is **not** part of the 0.2.4 distribution.  Before bundling it:

1. Add the exact coordinates and version to the summary table above.
2. Keep `LICENSES/EPL-2.0.txt` in the distribution.
3. Satisfy EPL-2.0 section 3.1: make the EclipseStore source code available
   (normally by pointing recipients at the corresponding EclipseStore release
   sources) and state how to obtain it.
4. Check whether the chosen EclipseStore modules introduce further transitive
   dependencies or notices, and add them here.

## Maintenance

The authoritative artifact list is the resolved runtime dependency set of the
`dbserver`, `dbproxy`, `dbcli`, `dbdesk`, `dbdriver` and `plugin` modules.
Inspect it with:

```bash
mvn -o dependency:list -DincludeScope=runtime \
  -pl dbserver,dbproxy,dbcli,dbdesk,dbdriver,plugin
```

Review this file whenever a dependency version changes or a new module is added
to `release/src/main/assembly/deployment.xml`.
