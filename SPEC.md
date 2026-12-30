# fourd-jdbc: a JDBC driver for 4D

Status: specification for 0.1.0. Live test port: **19834**.

## 1. Why

JDBC opens a whole class of finished programs at once: DBeaver, DataGrip, Metabase, Apache Spark, Kafka Connect, Flyway, any Spring service. The JDBC drivers that exist for 4D date from the time of 4D 2003, before 4D had its present SQL server; no current one was found.

One JAR, no installation, for Java 11 and later.

First users: a 4D developer who wants DBeaver on their database; a company that loads 4D data into its warehouse with Spark.

## 2. Scope

In 0.1: JDBC 4.3, forward-only read-only results, complete `DatabaseMetaData`, prepared statements, transactions, a `DataSource`.

Not in 0.1: updatable or scrollable results, `CallableStatement`, XA, generated keys, savepoints unless 4D proves to have them, a connection pool (HikariCP does that), a Hibernate dialect. The matching methods throw `SQLFeatureNotSupportedException`, and metadata says no.

## 3. Architecture

- `core`: Java, package `io.github.miyako.fourd`, module `io.github.miyako.fourd.jdbc`.
- `native`: a C layer over **JNI**. DBeaver, Spark and Metabase run on Java 11 to 21, where the Foreign Function API is missing or a preview, so JNI is the base. A page crosses into Java as one `byte[]`, which Java decodes; there is no JNI call per cell. (Not a direct buffer: an array is freed by the collector and cannot be read after the connection has gone.)
- The JAR contains the native library for `osx-aarch64, osx-x86_64, windows-x86_64, linux-x86_64, linux-aarch64`. It is unpacked to a directory only the user can read, under a name with its SHA-256, and checked before loading. `-Dfourd.native.path=` replaces it. The native access flag that newer Java versions warn about is documented, and `Enable-Native-Access` is in the manifest.
- The same JAR loaded twice in different class loaders (as DBeaver and Tomcat do) must work: each loader unpacks into a directory of its own.
- Gradle, with a CMake step. No runtime dependencies.

## 4. Connection

```java
try (var db = DriverManager.getConnection("jdbc:fourd://db.example.com:19812/?sslmode=verify_full", "reports", password);
     var find = db.prepareStatement("SELECT ID, name FROM Customers WHERE city = ?")) {
    find.setString(1, "Paris");
    try (var rows = find.executeQuery()) {
        while (rows.next()) System.out.println(rows.getInt("ID") + " " + rows.getString("name"));
    }
}
```

URL `jdbc:fourd://host[:port]/[?key=value&…]` with `user, password, connectTimeout, readTimeout, pageSize, imageTypes, sslmode, sslca, sslcert, sslkey, sslhostname, objectsAsJson`; the same names as `Properties`. `getPropertyInfo` describes each with its choices. Registered through `ServiceLoader`. `FourdDataSource` has setters for all of them.

`Connection.setNetworkTimeout`, `isValid`, `abort` and `Statement.setQueryTimeout`, `cancel` are implemented; `cancel` closes the socket, as 4D has no cancel request, and the connection reports itself closed afterwards.

## 5. Types

| 4D | `java.sql.Types` | `getObject` | `getObject(…, Class)` |
| --- | --- | --- | --- |
| Boolean | BOOLEAN | Boolean | |
| Integer / Long / 64 bits | SMALLINT / INTEGER / BIGINT | Integer / Integer / Long | Short, BigInteger |
| Real | DOUBLE | Double | BigDecimal, Float |
| Alpha, UUID / Text | VARCHAR / LONGVARCHAR | String | UUID |
| Date | DATE | java.sql.Date | LocalDate, LocalDateTime |
| Time | TIME | java.sql.Time; over 24 h an SQLDataException, text still works | LocalTime, Duration |
| BLOB, Picture | LONGVARBINARY | byte[] | Blob, InputStream |
| Object | LONGVARBINARY, or LONGVARCHAR with `objectsAsJson` (decoded in Java, see A.3) | byte[] | |

An empty 4D date is NULL. Dates never pass through a time zone. The conversion table of the JDBC specification is implemented for the rest, with `SQLDataException` where a value does not fit. Column lookup by label ignores case.

**Transactions.** 4D rolls a transaction back when a statement in it fails, and commits later statements one by one (A.3). After a failure the driver therefore refuses statements with 25P02 until `rollback()`; `commit()` throws 40000. `START TRANSACTION` is sent before the first statement, not by `setAutoCommit(false)`. Transactions started in SQL are counted whatever the auto-commit mode. A failure undoes all that are nested, and the driver refuses statements until each has been ended.

With auto-commit on and no transaction open, `UPDATE`, `DELETE`, `INSERT ... SELECT` and `INSERT` with several rows are sent between `START TRANSACTION` and `COMMIT TRANSACTION`, or `ROLLBACK TRANSACTION` after an error, which is still the one reported. Time limits and `cancel` close the connection, so that the server rolls back. So does a refused ROLLBACK after a failure. Other statements are sent alone.

Exceptions are the standard subclasses (`SQLSyntaxErrorException`, `SQLIntegrityConstraintViolationException`, `SQLNonTransientConnectionException`, `SQLTimeoutException`, …) with SQLState and 4D's number as vendor code.

## 6. SQL and metadata

- `getIdentifierQuoteString()` returns one string for both ends, and 4D needs `[` and `]`. It reports `"`, and the driver rewrites `"name"` to `[name]` outside strings and comments. `nativeSQL` shows the result. JDBC escapes `{d} {t} {ts} {fn} {oj} {escape}`; 4D knows `d`, `ts` and `oj` itself, the driver rewrites the others.
- `ResultSetMetaData` before execution is available only for a plain SELECT without parameters, through `LIMIT 0` if 4D answers that with metadata; otherwise `null`, as JDBC allows.
- `setMaxRows` is applied on the client by not fetching further pages; `setFetchSize` is the page size.
- `DatabaseMetaData`: tables, columns, primary, imported, exported and cross keys, index info, type info, functions, and every `supports…` method answered from a verified fact. No catalogues or schemas.
- Tools that send derived tables fail in 4D's parser; the driver unwraps only `SELECT * FROM (Q) alias` and documents that.

## 7. Tests

JUnit 5 (6 needs Java 17) with a replay server in Java. Runs on Java 11, 17, 21 and 25. Class-loader test. HikariCP and Spark's `spark.read.format("jdbc")` as integration tests; Spark needs a `JdbcDialect` for 4D's quoting, delivered as an optional class. By hand, reported as done or not done: DBeaver (with a ready driver definition in the documentation), DataGrip, Metabase.

## 8. Distribution

`fourd-jdbc-<version>.jar` with all platforms, sources and Javadoc, on the GitHub release. The native files are signed before they are packed. Maven coordinates `io.github.miyako:fourd-jdbc`; Maven Central needs the owner's account and signing key, so the workflow stops at an uploadable bundle.

## 9. Milestones

1. JNI layer, connect, query, all types.
2. Prepared statements, transactions, errors, timeouts, abort.
3. Metadata, escapes, quoting; DBeaver browses a 4D database.
4. All-platform JAR, class loaders, Spark, documentation, 0.1.0.

Accepted when: the suite passes on all five platforms and four Java versions from the packed JAR; the metadata methods return the columns JDBC prescribes; a crash of the JVM is impossible to provoke with closed or shared objects in the stress test.

---

# Appendix A. Rules shared by all SQLlib_4D siblings

## A.1 Foundation

- Built on [SQLlib_4D](https://github.com/miyako/SQLlib_4D) (`lib4d_sql`, C, multi-licensed, used under BSD), as a git submodule at `third_party/SQLlib_4D`, pinned to a release tag. Now **v2.0.2**; move up with each release. Nothing in the submodule is edited here; defects go upstream.
- `FOURD_OPTIONS` (host, TLS, page size, protocol version) and the public `FOURD_API` functions in `lib4d_sql/fourd.h` are the only interface used, wherever that is enough. Where it is not, isolate the use of internals in one file and list it in the README's developer section.
- The library is linked statically into the binary. Only the entry points the host needs are exported (macOS `-exported_symbol`, Linux version script, Windows `.def`), so that names never clash with other modules in the process.
- A connection is not thread safe. The binding serialises calls on one connection, and never holds a runtime-wide lock (GIL and the like) while waiting for the network.
- New code is written from scratch under the MIT licence, "Copyright (c) 2026 Keisuke Miyako". Code is not copied from other drivers. `THIRD_PARTY_NOTICES.md` covers SQLlib_4D and, in binaries, OpenSSL.
- [PDO_4D](https://github.com/miyako/PDO_4D) (MIT, same owner) is the reference implementation for behaviour, tests, build scripts and release workflow. Read it first; its solutions may be reused.

- (†) Up to 2.0.1 SQLlib_4D connected with `select()`, which wrote past the end of the `fd_set` in a process with 1024 or more open files; 2.0.2 uses `poll()`. fourd-jdbc opens the socket itself, also with `poll()`, so that one time limit covers all addresses of a host.

## A.2 Connection settings, the same in every sibling

| Setting | Default | Meaning |
| --- | --- | --- |
| host, port | `localhost`, `19812` | |
| user, password | | |
| connect timeout | 30 s | Covers TCP, TLS and LOGIN |
| read timeout | 0 = none | Longest wait for one answer |
| page size | 100 | Rows per FETCH-RESULT |
| image types | empty | Formats wanted for pictures; empty = as stored |
| sslmode | `disabled` | `disabled`, `preferred`, `required`, `verify_ca`, `verify_full` |
| ssl ca / cert / key / hostname | | PEM paths; name expected in the certificate |

The documentation states plainly that password and data travel unencrypted unless `sslmode` says otherwise, and that only `verify_full` proves the server's identity. Secrets never appear in error messages, logs, or a connection's printed form.

## A.3 What is known about 4D

From PDO_4D (tested against 4D 21.2) and tabularis-4d. Confirm each point against the live fixture when the project first depends on it, and correct this file where 4D disagrees. Points marked (†) were found or corrected by fourd-jdbc.

**SQL**

- Identifiers are quoted with brackets: `[order date]`. Double quotes and backticks are errors. Strings use single quotes, doubled inside; a backslash is an ordinary character.
- Column names come back in capitals, unless `*` or an alias is used: `SELECT name AS [name]`.
- `SELECT … LIMIT n OFFSET m` works. Derived tables (`FROM (SELECT …)`) cannot be parsed. Joins, subqueries in predicates, views and `CAST` exist. Probe anything else before relying on it, and record the result in the repository.
- Placeholders are `?`. A scanner that rewrites named ones has to skip strings, `[names]`, `--` and `/* */` comments.
- One statement per request. No generated-key retrieval: there is no equivalent of last insert id.
- (†) A SELECT needs FROM. No UNION, scalar subquery in the select list, `||`, `!=`, NATURAL JOIN, ORDER BY with an expression or alias. NULLs sort low. `LIMIT 0` returns the columns. Two statements in one request hang the client.
- (†) `{t '…'}` becomes a date and fails against times; `CAST('…' AS INTERVAL)` works up to 24 h. `{fn}` and `{escape}` are not parsed.
- (†) `x LEFT OUTER JOIN y ON y.id = x.id + 1` drops the rows without a partner.
- `COUNT(*)` can be NULL instead of 0 when nothing matches.
- Transactions: `START TRANSACTION`, `COMMIT TRANSACTION`, `ROLLBACK TRANSACTION`. Isolation levels cannot be chosen. A server has one database; there is no `USE`.
- (†) **A statement that fails rolls back the innermost open transaction and ends it, without saying so.** Later statements are committed at once, and ROLLBACK does not undo them. Errors in the data of a row (status 0xFF) leave it open. DDL is not undone. LOGOUT and a lost connection roll back. START TRANSACTION can be nested; SAVEPOINT does not exist. Results stay readable after the end of the transaction.
- (†) **Outside of a transaction, a statement that fails halfway keeps the rows it has changed**: `UPDATE t SET v = 100 / n` those before the first `n = 0`, `INSERT ... SELECT` and `INSERT ... VALUES (...), (...)` those before a duplicate key. Within a transaction ROLLBACK undoes them, also in a table that never had a record. 4D's setting "SQL Autocommit" (off by default) has the same effect.
- If the first record a table ever had is read inside the transaction that added it, and then rolled back, 4D cannot read the table (error 1220) until another record is added (21.2, 21.3 LTS, 21 R5). Without the read it is fine.
- (†) `CREATE UNIQUE INDEX` is accepted, but duplicates are too, and `_USER_INDEXES` says not unique. `PRIMARY KEY` works.
- (†) CREATE TABLE knows INT, SMALLINT, BYTE, INT64, REAL, BOOLEAN, VARCHAR(n), TEXT, UUID, TIMESTAMP (a date), INTERVAL (a time), BLOB, PICTURE; NUMERIC becomes INT64. It rejects DECIMAL, CHAR, DATE, TIME, INTEGER, BIGINT, OBJECT, DEFAULT.
- DDL locks the schema: parallel DDL fails with 1208 or 1167.

**Values**

| 4D | Wire type | Notes |
| --- | --- | --- |
| Boolean | `VK_BOOLEAN` | |
| Integer, Long Integer | `VK_BYTE`, `VK_WORD`, `VK_LONG` | |
| Integer 64 bits | `VK_LONG8` | |
| Real | `VK_REAL` | IEEE double; there is no exact decimal |
| Alpha, Text, UUID | `VK_STRING`, `VK_TEXT` | UTF-16LE from the library, with a length in code units |
| Date | `VK_TIME` in the library's naming | Has a time part, normally zero. A zero date (year, month and day 0) is 4D's empty date |
| Time | `VK_DURATION` | Milliseconds; may exceed 24 h |
| BLOB, Picture | `VK_BLOB`, `VK_IMAGE` | Bytes. A picture whose format is not requested arrives as NULL |
| Object | `VK_BLOB_OBJ` | 4D's own binary encoding; `CAST(field AS VARCHAR)` gives JSON. (†) Little endian: tag 0 null, 1 false, 2 true, 3 text (i32 units, UTF-16), 4 double, 5 object (u16 key length, key, value …; 0xFFFF ends it; 0xFFFD: i32 kind `pict` or `blBJ`, i64 size, bytes), 6 collection (i32 count), 8 date (i64 ms; days − 2440587 = Unix day) |
| (float) | `VK_FLOAT` | Not decoded; report it as unsupported and suggest a CAST |

**Parameters**

- (†) A NULL parameter always fails with 1415; NULL has to be written into the statement. `WHERE x = NULL` is not a match, as in all SQL.
- (†) Empty text for a TEXT column and empty BLOBs are stored as NULL; VARCHAR keeps empty text.
- 4D does not convert between text and numbers (1108, 1111, 1124). A typed host language sends native types and leaves it at that. A driver that receives everything as text retries with the other type, as PDO_4D does.
- `IMAGE` and object values cannot be bound. (†) Dates are bound with the token `VK_TIME`, times with `VK_DURATION`; both work everywhere, the latter beyond 24 h. The token `VK_TIMESTAMP` fails with 3006 and puts the connection out of step.

**Catalogue**

- `_USER_TABLES(TABLE_NAME, TEMPORARY, …)`, `_USER_VIEWS(VIEW_NAME, …)`
- `_USER_COLUMNS(TABLE_NAME, COLUMN_NAME, DATA_TYPE, DATA_LENGTH, NULLABLE, AUTOINCREMENT, AUTOGENERATE, COLUMN_ID)`; (†) DATA_LENGTH is in bytes, two per character, 0 if unlimited. DATA_TYPE is 1 BOOLEAN, 2 BYTE, 3 SMALLINT, 4 INT, 5 INT64, 6 REAL, 7 FLOAT, 8 DATE, 9 TIME, 10 VARCHAR, 12 PICTURE, 13 UUID, 14 TEXT, 18 BLOB, 21 OBJECT
- `_USER_CONSTRAINTS(CONSTRAINT_ID, CONSTRAINT_NAME, CONSTRAINT_TYPE, TABLE_NAME, RELATED_TABLE_NAME, DELETE_RULE)`; type P primary, R foreign
- `_USER_CONS_COLUMNS(CONSTRAINT_ID, TABLE_NAME, COLUMN_NAME, COLUMN_POSITION, RELATED_COLUMN_NAME)`
- `_USER_INDEXES(INDEX_ID, INDEX_NAME, TABLE_NAME, UNIQUENESS)`, `_USER_IND_COLUMNS(INDEX_ID, TABLE_NAME, COLUMN_NAME, COLUMN_POSITION)`

**Errors.** The server's text is mostly "Failed to execute statement."; the number tells failures apart. Messages say what the number means. The library's own SQLSTATEs are partly PostgreSQL's; use the standard ones below.

| 4D | SQLSTATE | Meaning |
| --- | --- | --- |
| 1101 / 1102 | 42S02 / 42S22 | No such table / column |
| 1105 | 28000 at login; alias clash (42000) in a statement | |
| 1108, 1111, 1124 | HY004, HY105, HY004; 42804 in fourd-jdbc, so that JDBC's class is SQLSyntaxErrorException | Incompatible types |
| 1110 | 07002 | Wrong number of parameters |
| 1113 | 22012 | Division by zero |
| 1134 | 23000 | Column does not allow NULL |
| 1136 | 42S01 | Table exists |
| 1203 | HYC00; 0A000 in fourd-jdbc | Not implemented by 4D |
| 1214 | 22003 | Out of range |
| 1248 | 23000 | Duplicate value; (†) also NULL in a mandatory column and a broken reference |
| 1221, 1209, 1208, 1167 | 55006 | (†) Record, table or structure locked |
| 1501, 1503 | 22007 | (†) Text is not a date or time |
| 1301 | 42000 | Syntax error, often a reserved word that needs brackets |
| none (library −1) | 08001 / 08S01 | Cannot connect / connection lost. After 08S01 the connection is unusable |

## A.4 Tests

- **Replay.** The suite runs without 4D: recorded conversations with a real 4D are played back byte for byte, and the client must send exactly what it sent then. `tests/server.php` and `tests/recordings/` in PDO_4D define the format; port the player to the project's own language. Recording is a documented switch.
- **Live.** A 4D fixture (project, headless server) is copied from PDO_4D's `tests/fixture/`, with this project's own port (see the front page). tool4d has no SQL server; the full application is at `/Applications/4D 21.2/`. Live tests run one at a time.
- Every type both ways, NULL, empty and zero values, non-BMP text, 1 MB BLOBs, results over several pages, several open results, errors of each class, a server that hangs up or never answers, TLS in every mode with a good, a wrong and an expired certificate.
- Native code also runs under ASan and UBSan, and a loop of some thousand queries shows stable memory.

## A.5 Repository, CI and release

- Public repository `miyako/fourd-jdbc`, default branch `main`, MIT. Files: `README.md`, `CHANGELOG.md`, `LICENSE`, `THIRD_PARTY_NOTICES.md`, `SPEC.md` (this file, kept true as decisions change), `.github/workflows/`.
- README: what it is in two sentences, a complete example, install, settings, types, what differs in 4D's SQL, errors, limits, developing. Plain words, no claims that a test does not back.
- GitHub Actions pinned by commit SHA, `permissions: contents: read` by default, checkouts without persisted credentials. Pull requests run the replay suite on macOS arm64 and x86_64, Windows x64, Linux x86_64 and arm64.
- macOS arm64 runners are scarce: one job per architecture that builds everything in turn, and older runs of a pull request are cancelled.
- macOS deployment target 13.0; Linux binaries built against glibc 2.28 where the toolchain allows (manylinux_2_28), otherwise the floor is stated.
- **Signing.** Published binaries are signed: macOS with Developer ID, hardened runtime and notarisation; Windows through `miyako/4d-windows-signing`. This needs Apple secrets in the new repository (the same six names as in PDO_4D) and an entry in the signing policy, both of which only the owner can grant. The release workflow is manual, checks for them, and fails before it publishes anything unsigned.
- The version lives in one place. 0.x until the owner calls it 1.0.0.
- Registries (PyPI, NuGet, npm, Maven Central, the DuckDB community repository) need the owner's accounts. The workflow is prepared; publishing there is the owner's step.
