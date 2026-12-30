# fourd-jdbc

A JDBC driver for [4D](https://www.4d.com). It connects Java programs and tools such as connection pools and Apache Spark to the SQL server of a 4D database.

```java
try (var db = DriverManager.getConnection("jdbc:fourd://db.example.com:19812/?sslmode=verify_full", "reports", password);
     var find = db.prepareStatement("SELECT ID, name FROM Customers WHERE city = ?")) {
    find.setString(1, "Paris");
    try (var rows = find.executeQuery()) {
        while (rows.next()) {
            System.out.println(rows.getInt("ID") + " " + rows.getString("name"));
        }
    }
}
```

The driver is a sibling of [PDO_4D](https://github.com/miyako/PDO_4D) and uses [SQLlib_4D](https://github.com/miyako/SQLlib_4D).

## Install

Put `fourd-jdbc-<version>.jar` from the [releases](https://github.com/miyako/fourd-jdbc/releases) on the class path. It has no dependencies, needs Java 11 or later, and contains native libraries for

- macOS 13 or later, Apple silicon and Intel
- Windows x64
- Linux x86_64 and arm64 with glibc 2.28 or later (not Alpine)

Java 24 and later warn about native code. `--enable-native-access=ALL-UNNAMED` on the command line of `java` ends that; on the module path it is `--enable-native-access=io.github.miyako.fourd.jdbc`.

The library is unpacked into the directory for temporary files. Where programs may not run from there, unpack it from the JAR yourself and name it with `-Dfourd.native.path=/path/to/libfourd_jdbc.so`.

In 4D, the SQL server has to be started (*Start SQL Server*, or automatically in the settings), and the user needs access to it.

## Settings

In the URL, `jdbc:fourd://host:port/?name=value&…` with special characters percent-encoded, or as properties, or with the setters of `io.github.miyako.fourd.FourdDataSource`.

| Name | Default | |
| --- | --- | --- |
| `user`, `password` | | |
| `connectTimeout` | `30` | seconds for the connection, the TLS handshake and the login, each |
| `readTimeout` | `0` | seconds to wait for an answer; 0 waits for ever. Also `Connection.setNetworkTimeout` |
| `pageSize` | `100` | rows fetched at a time; `Statement.setFetchSize` for one statement |
| `imageTypes` | | formats wanted for pictures, such as `png jpg`; empty: as they are stored |
| `objectsAsJson` | `false` | return object fields as JSON text |
| `sslmode` | `disabled` | see below |
| `sslca` | | PEM file with trusted certificate authorities; empty: those that Java trusts |
| `sslcert`, `sslkey` | | PEM files for a client certificate |
| `sslhostname` | the host | name to expect in the server's certificate |

### Encryption

**Without `sslmode` the password and all data travel unencrypted.**

| `sslmode` | |
| --- | --- |
| `disabled` | no encryption |
| `preferred` | encryption if the server offers it, otherwise none |
| `required` | encryption, but anybody could be at the other end |
| `verify_ca` | the certificate must come from a trusted authority |
| `verify_full` | and it must name the server. Only this proves that the server is the right one |

## Types

| 4D | `java.sql.Types` | `getObject` | also `getObject(…, Class)` |
| --- | --- | --- | --- |
| Boolean | `BOOLEAN` | `Boolean` | |
| Integer | `SMALLINT` | `Integer` | `Short` |
| Long Integer | `INTEGER` | `Integer` | |
| Integer 64 bits | `BIGINT` | `Long` | `BigInteger` |
| Real | `DOUBLE` | `Double` | `BigDecimal`, `Float` |
| Alpha, UUID | `VARCHAR` | `String` | `UUID` |
| Text | `LONGVARCHAR` | `String` | `Clob` |
| Date | `DATE` | `java.sql.Date` | `LocalDate`, `LocalDateTime` |
| Time | `TIME` | `java.sql.Time` | `LocalTime`, `Duration` |
| BLOB, Picture | `LONGVARBINARY` | `byte[]` | `Blob`, `InputStream` |
| Object | `LONGVARBINARY`, or `LONGVARCHAR` with `objectsAsJson` | `byte[]` or `String` | |

- 4D's empty date is NULL.
- A 4D time can exceed 24 hours. `getTime` then throws an `SQLDataException`; `getString` and `Duration` work.
- 4D itself turns empty text in *Text* fields and empty BLOBs into NULL. Alpha fields keep empty text.
- 4D has no exact decimals: a `BigDecimal` parameter with a fraction is sent as a double.
- Pictures and objects cannot be written through SQL.

## What differs in 4D's SQL

- Write `"order date"` for names with spaces and for reserved words. The driver makes `[order date]` of it, which works, too. `Connection.nativeSQL` shows the result.
- Text is case-sensitive in comparisons, names are not.
- The JDBC escapes `{d}`, `{t}`, `{ts}`, `{fn}`, `{oj}` and `{escape}` work.
- There is no `UNION`, no `SELECT` without `FROM`, no `||`, and no query in the place of a table: `FROM (SELECT …)`. Of these the driver translates only `SELECT * FROM (SELECT …) alias`. Use a view.
- `COUNT(*)` is NULL instead of 0 if nothing matches; `getInt` returns 0.
- 4D 21 accepts `CREATE UNIQUE INDEX`, but lets duplicates in. `PRIMARY KEY` works.
- After an insert that was undone because of a duplicate key, 4D 21 can refuse that key even once the row that had it is deleted.
- `VARCHAR(n)` cuts off longer text without an error.
- One statement per call.

### Transactions

If a statement fails inside a transaction, 4D rolls the transaction back at once, and would commit each later statement by itself. The driver does not let that happen: after a failure every statement throws an exception with SQLSTATE `25P02` until you call `rollback()`, and `commit()` throws an `SQLTransactionRollbackException`.

The same holds for a transaction that you start with `START TRANSACTION` in SQL. With auto-commit on, end it in SQL as well. If transactions are nested, a failure undoes all of them, and each one has to be ended by its own `ROLLBACK TRANSACTION`; with auto-commit off, `rollback()` ends them all.

With auto-commit on, `UPDATE`, `DELETE`, `INSERT ... SELECT` and an `INSERT` of several rows change all of their rows or none. 4D itself would keep the rows it had changed before an error, so the driver puts each of these statements into a transaction of its own. That takes two more short requests: 0.4 ms instead of 0.15 ms for an `UPDATE` of one row on the same computer, more over a network. Many of them are faster within one transaction. In a batch each statement is still on its own.

Should 4D refuse the rollback after a failure, the driver closes the connection, which makes 4D roll back.

A rollback does not undo `CREATE TABLE` and the like. The isolation level is always `READ_COMMITTED`. There are no savepoints.

If the first record that a table has ever had is read inside the transaction that added it, and then rolled back, 4D 21 cannot read the table (error 1220) until another record is added.

## Errors

Exceptions are of the standard subclasses of `SQLException`. `getErrorCode()` is 4D's number, and the message says what it means as far as that is known, as 4D's own text is nearly always "Failed to execute statement."

| SQLSTATE | 4D | |
| --- | --- | --- |
| `08001`, `HYT01` | | cannot connect, or not in time |
| `28000` | 1105 | wrong user name or password |
| `08S01` | | connection lost |
| `HYT00` | | time limit exceeded; the connection is closed |
| `57014` | | cancelled; the connection is closed |
| `42000` | 1301 | syntax error, often a reserved word without quotes |
| `42S02`, `42S22` | 1101, 1102 | no such table, no such column |
| `42804` | 1108, 1111, 1124 | incompatible types: 4D does not convert between text and numbers |
| `23000` | 1248 | duplicate key, NULL in a mandatory column, or broken reference |
| `55006` | 1221, 1209 | locked by another process |
| `25P02`, `40000` | | the transaction was rolled back, see above |

4D has no request to cancel a statement. `Statement.cancel`, `setQueryTimeout` and `Connection.abort` therefore close the connection. The server may still finish the statement.

An error in the data of a row, such as a division by zero, ends the result, but neither the connection nor the transaction.

## Limits

Results can be read once, forwards. Scrollable and updatable results, generated keys, savepoints, `CallableStatement` and XA throw an `SQLFeatureNotSupportedException`. `PreparedStatement.getMetaData` works before the execution only for a `SELECT` without parameters and `LIMIT`; otherwise it returns null.

## Tools

**HikariCP** needs no settings beyond the URL. It is part of the tests.

**Apache Spark** 3.5, also part of the tests. Register the dialect once:

```java
io.github.miyako.fourd.spark.FourdDialect.register();
Dataset<Row> customers = spark.read().format("jdbc")
    .option("url", "jdbc:fourd://db.example.com/").option("user", "reports").option("password", password)
    .option("dbtable", "Customers").load();
```

`dbtable` has to be a table or view; `query` does not work, for the reason above. Times become strings.

**DBeaver**: under *Database, Driver Manager, New*:

| | |
| --- | --- |
| Driver name | 4D |
| Driver type | Generic |
| Class name | `io.github.miyako.fourd.FourdDriver` |
| URL template | `jdbc:fourd://{host}:{port}/` |
| Default port | `19812` |
| Libraries | *Add File*: the JAR |

DBeaver, DataGrip and Metabase have not been tried yet.

## Developing

It takes a JDK 17 or later, CMake, a C compiler, and static OpenSSL 3 libraries (`scripts/build-openssl.sh` makes them).

```bash
git clone --recurse-submodules https://github.com/miyako/fourd-jdbc.git
```

```bash
./gradlew :core:jar -PopensslDir=/path/to/openssl
```

```bash
./gradlew :core:test :integration:test -PopensslDir=/path/to/openssl
```

The tests need no 4D: they play back recorded conversations with a 4D server, and the driver has to send exactly what it sent then. To run them against 4D 21, start `tests/fixture/serve.sh` and set `FOURD_TEST_URL=jdbc:fourd://127.0.0.1:19834/`; `FOURD_TEST_RECORD=1` in addition writes new recordings. `core/build.gradle.kts` explains the other options.

`native/` is a thin layer of C over SQLlib_4D. It uses that library's public functions, and in `internals.c` alone some private ones: to connect with image types and a time limit for the login, to change the page size, and to log out. An answer of the server crosses into Java as one array of bytes.

### Releases

The workflow *Release* is started by hand. It signs the libraries, tests the signed JAR on all platforms and publishes it here. It stops before that if anything cannot be signed. It needs

- the secrets `APPLE_DEVELOPER_ID_CERTIFICATE`, `APPLE_DEVELOPER_ID_CERTIFICATE_PASSWORD`, `KEYCHAIN_PASSWORD`, `NOTARYTOOL_APPLE_ID`, `NOTARYTOOL_TEAM_ID` and `NOTARYTOOL_PASSWORD`
- an entry for this repository in the policy of `miyako/4d-windows-signing`
- for Maven Central, `MAVEN_SIGNING_KEY` and `MAVEN_SIGNING_PASSWORD`. The bundle is then an artifact of the run, to be uploaded by hand.

## Licence

MIT, see [LICENSE](LICENSE). [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md) covers SQLlib_4D and OpenSSL.
