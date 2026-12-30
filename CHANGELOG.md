# Changelog

## Unreleased

- With auto-commit on, `UPDATE`, `DELETE`, `INSERT ... SELECT` and an `INSERT` of several rows change all of their rows or none. 4D kept the rows it had changed before an error. This costs two more short requests for each of these statements.
- After a failure in nested transactions started in SQL, one `ROLLBACK TRANSACTION` was enough for the driver to go on. What followed was stored at once, although the program was still in the outer transaction.

What behaves differently:

- If 4D refuses the rollback after a failure, the connection is closed, so that nothing can get lost in a transaction still open.
- After such a failure statements are refused with SQLSTATE `25P02` until each of the nested transactions has been ended. `rollback()` still ends all of them.

## 0.1.0

First version, built on SQLlib_4D 2.0.2.

- JDBC 4.3 driver for the SQL server of 4D, for Java 11 and later, in one JAR for macOS, Windows and Linux.
- Prepared statements, batches, transactions, time limits, `cancel` and `abort`.
- All types of 4D's SQL, objects also as JSON.
- TLS, with the certificate authorities that Java trusts or your own.
- `DatabaseMetaData` from 4D's system tables; `"quoted"` names and JDBC escapes.
- `FourdDataSource`, and a dialect for Apache Spark.
