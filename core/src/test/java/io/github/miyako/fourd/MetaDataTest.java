/*
 * Copyright (c) 2026 Keisuke Miyako
 * SPDX-License-Identifier: MIT
 */
package io.github.miyako.fourd;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Method;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class MetaDataTest extends RecordedTest {
    private static String columns(ResultSet result) throws SQLException {
        List<String> names = new ArrayList<>();
        for (int i = 1; i <= result.getMetaData().getColumnCount(); i++) {
            names.add(result.getMetaData().getColumnLabel(i));
        }
        result.close();
        return String.join(" ", names);
    }

    /** Some columns of each row. */
    private static String pick(ResultSet result, String... names) throws SQLException {
        StringBuilder text = new StringBuilder();
        while (result.next()) {
            text.append(text.length() > 0 ? ";" : "");
            for (String name : names) {
                text.append(name == names[0] ? "" : ",").append(result.getString(name));
            }
        }
        result.close();
        return text.toString();
    }

    private void schema() throws SQLException {
        run("DROP VIEW IF EXISTS t_md_view", "DROP TABLE IF EXISTS t_md_line", "DROP TABLE IF EXISTS t_md_order");
        run("CREATE TABLE t_md_order (region INT NOT NULL, nr INT NOT NULL, note VARCHAR(40), code UUID, "
                + "CONSTRAINT pk_order PRIMARY KEY (region, nr))",
                "CREATE TABLE t_md_line (id INT64 PRIMARY KEY, region INT, nr INT, sku VARCHAR(10), amount REAL, "
                + "CONSTRAINT fk_line FOREIGN KEY (region, nr) REFERENCES t_md_order (region, nr) ON DELETE CASCADE)",
                "CREATE INDEX ix_sku ON t_md_line (sku)", "CREATE INDEX ix_two ON t_md_line (amount, sku)",
                "CREATE VIEW t_md_view (nr, note) AS SELECT nr, note FROM t_md_order");
    }

    private void dropSchema() throws SQLException {
        run("DROP VIEW t_md_view", "DROP TABLE t_md_line", "DROP TABLE t_md_order");
    }

    @Test
    void tablesAndColumns() throws Exception {
        schema();
        DatabaseMetaData m = db.getMetaData();
        assertEquals("t_md_line,TABLE;t_md_order,TABLE;t_md_view,VIEW",
                pick(m.getTables(null, null, "T\\_md\\_%", null), "TABLE_NAME", "TABLE_TYPE"));
        assertEquals("t_md_view", pick(m.getTables(null, null, "t_md_%", new String[] {"VIEW"}), "TABLE_NAME"));
        assertEquals("t_md_line", pick(m.getTables(null, null, "t\\_md\\_line", new String[] {"TABLE"}), "TABLE_NAME"));
        assertEquals("", pick(m.getTables("other", null, "%", null), "TABLE_NAME"));
        assertTrue(pick(m.getTables(null, null, null, new String[] {"SYSTEM TABLE"}), "TABLE_NAME")
                .contains("_USER_COLUMNS"));

        String[] some = {"COLUMN_NAME", "DATA_TYPE", "TYPE_NAME", "COLUMN_SIZE", "NULLABLE", "ORDINAL_POSITION", "IS_NULLABLE"};
        assertEquals("region," + Types.INTEGER + ",INT,10,0,1,NO;nr," + Types.INTEGER + ",INT,10,0,2,NO;note,"
                + Types.VARCHAR + ",VARCHAR,40,1,3,YES;code," + Types.VARCHAR + ",UUID,32,1,4,YES",
                pick(m.getColumns(null, null, "T_MD_ORDER", "%"), some));
        assertEquals("note", pick(m.getColumns(null, "", "t\\_md\\_order", "NOT_"), "COLUMN_NAME"));
        assertEquals("nr,1;note,2", pick(m.getColumns(null, null, "t\\_md\\_view", null), "COLUMN_NAME", "ORDINAL_POSITION"));
        assertTrue(pick(m.getColumns(null, null, "\\_USER\\_TABLES", null), "COLUMN_NAME").contains("TABLE_NAME"));
        /* Metadata of a result and of a table agree. */
        try (ResultSet c = m.getColumns(null, null, "Types", null);
                java.sql.Statement s = db.createStatement();
                ResultSet r = s.executeQuery("SELECT * FROM Types LIMIT 0")) {
            int i = 0;
            while (c.next()) {
                assertEquals(c.getString("COLUMN_NAME"), r.getMetaData().getColumnLabel(++i));
                assertEquals(c.getInt("DATA_TYPE"), r.getMetaData().getColumnType(i), c.getString("COLUMN_NAME"));
                assertEquals(c.getString("TYPE_NAME"), r.getMetaData().getColumnTypeName(i), c.getString("COLUMN_NAME"));
            }
            assertEquals(r.getMetaData().getColumnCount(), i);
        }
        dropSchema();
    }

    @Test
    void keysAndIndexes() throws Exception {
        schema();
        DatabaseMetaData m = db.getMetaData();
        assertEquals("nr,2,pk_order;region,1,pk_order",
                pick(m.getPrimaryKeys(null, null, "t_md_order"), "COLUMN_NAME", "KEY_SEQ", "PK_NAME"));
        String[] some = {"PKTABLE_NAME", "PKCOLUMN_NAME", "FKTABLE_NAME", "FKCOLUMN_NAME", "KEY_SEQ", "DELETE_RULE",
            "FK_NAME", "PK_NAME"};
        /* 4D 21 appends the M1R itself. */
        String expected = "t_md_order,region,t_md_line,region,1,0,fk_lineM1R,pk_order;"
                + "t_md_order,nr,t_md_line,nr,2,0,fk_lineM1R,pk_order";
        assertEquals(expected, pick(m.getImportedKeys(null, null, "T_MD_LINE"), some));
        assertEquals(expected, pick(m.getExportedKeys(null, null, "t_md_order"), some));
        assertEquals(expected, pick(m.getCrossReference(null, null, "t_md_order", null, null, "t_md_line"), some));
        assertEquals("", pick(m.getExportedKeys(null, null, "t_md_line"), some));
        assertEquals("", pick(m.getCrossReference(null, null, "t_md_line", null, null, "t_md_order"), some));

        String indexes = pick(m.getIndexInfo(null, null, "t_md_line", false, true),
                "INDEX_NAME", "NON_UNIQUE", "ORDINAL_POSITION", "COLUMN_NAME");
        assertTrue(indexes.contains("ix_sku,true,1,sku"), indexes);
        assertTrue(indexes.contains("ix_two,true,1,amount;ix_two,true,2,sku"), indexes);
        String unique = pick(m.getIndexInfo(null, null, "t_md_line", true, true), "INDEX_NAME");
        assertTrue(!unique.isEmpty() && !unique.contains("ix_"), unique); /* that of the primary key */
        assertEquals("region," + DatabaseMetaData.bestRowSession + ";nr," + DatabaseMetaData.bestRowSession,
                pick(m.getBestRowIdentifier(null, null, "t_md_order", DatabaseMetaData.bestRowSession, true),
                        "COLUMN_NAME", "SCOPE"));
        dropSchema();
    }

    /** The names and the order that the documentation of java.sql.DatabaseMetaData prescribes. */
    @Test
    void prescribedColumns() throws Exception {
        DatabaseMetaData m = db.getMetaData();
        assertEquals("TABLE_CAT TABLE_SCHEM TABLE_NAME TABLE_TYPE REMARKS TYPE_CAT TYPE_SCHEM TYPE_NAME "
                + "SELF_REFERENCING_COL_NAME REF_GENERATION", columns(m.getTables(null, null, "Types", null)));
        assertEquals("TABLE_CAT TABLE_SCHEM TABLE_NAME COLUMN_NAME DATA_TYPE TYPE_NAME COLUMN_SIZE BUFFER_LENGTH "
                + "DECIMAL_DIGITS NUM_PREC_RADIX NULLABLE REMARKS COLUMN_DEF SQL_DATA_TYPE SQL_DATETIME_SUB "
                + "CHAR_OCTET_LENGTH ORDINAL_POSITION IS_NULLABLE SCOPE_CATALOG SCOPE_SCHEMA SCOPE_TABLE "
                + "SOURCE_DATA_TYPE IS_AUTOINCREMENT IS_GENERATEDCOLUMN", columns(m.getColumns(null, null, "Types", null)));
        assertEquals("TABLE_CAT TABLE_SCHEM TABLE_NAME COLUMN_NAME KEY_SEQ PK_NAME",
                columns(m.getPrimaryKeys(null, null, "Types")));
        String foreign = "PKTABLE_CAT PKTABLE_SCHEM PKTABLE_NAME PKCOLUMN_NAME FKTABLE_CAT FKTABLE_SCHEM FKTABLE_NAME "
                + "FKCOLUMN_NAME KEY_SEQ UPDATE_RULE DELETE_RULE FK_NAME PK_NAME DEFERRABILITY";
        assertEquals(foreign, columns(m.getImportedKeys(null, null, "Types")));
        assertEquals(foreign, columns(m.getExportedKeys(null, null, "Types")));
        assertEquals(foreign, columns(m.getCrossReference(null, null, "Types", null, null, "Types")));
        assertEquals("TABLE_CAT TABLE_SCHEM TABLE_NAME NON_UNIQUE INDEX_QUALIFIER INDEX_NAME TYPE ORDINAL_POSITION "
                + "COLUMN_NAME ASC_OR_DESC CARDINALITY PAGES FILTER_CONDITION",
                columns(m.getIndexInfo(null, null, "Types", false, false)));
        String row = "SCOPE COLUMN_NAME DATA_TYPE TYPE_NAME COLUMN_SIZE BUFFER_LENGTH DECIMAL_DIGITS PSEUDO_COLUMN";
        assertEquals(row, columns(m.getBestRowIdentifier(null, null, "Types", 0, false)));
        assertEquals(row, columns(m.getVersionColumns(null, null, "Types")));
        assertEquals("TYPE_NAME DATA_TYPE PRECISION LITERAL_PREFIX LITERAL_SUFFIX CREATE_PARAMS NULLABLE CASE_SENSITIVE "
                + "SEARCHABLE UNSIGNED_ATTRIBUTE FIXED_PREC_SCALE AUTO_INCREMENT LOCAL_TYPE_NAME MINIMUM_SCALE "
                + "MAXIMUM_SCALE SQL_DATA_TYPE SQL_DATETIME_SUB NUM_PREC_RADIX", columns(m.getTypeInfo()));
        assertEquals("TABLE_SCHEM TABLE_CATALOG", columns(m.getSchemas()));
        assertEquals("TABLE_SCHEM TABLE_CATALOG", columns(m.getSchemas(null, null)));
        assertEquals("TABLE_CAT", columns(m.getCatalogs()));
        assertEquals("TABLE_TYPE", columns(m.getTableTypes()));
        assertEquals("FUNCTION_CAT FUNCTION_SCHEM FUNCTION_NAME REMARKS FUNCTION_TYPE SPECIFIC_NAME",
                columns(m.getFunctions(null, null, null)));
        assertEquals("FUNCTION_CAT FUNCTION_SCHEM FUNCTION_NAME COLUMN_NAME COLUMN_TYPE DATA_TYPE TYPE_NAME PRECISION "
                + "LENGTH SCALE RADIX NULLABLE REMARKS CHAR_OCTET_LENGTH ORDINAL_POSITION IS_NULLABLE SPECIFIC_NAME",
                columns(m.getFunctionColumns(null, null, null, null)));
        assertEquals("PROCEDURE_CAT PROCEDURE_SCHEM PROCEDURE_NAME RESERVED1 RESERVED2 RESERVED3 REMARKS PROCEDURE_TYPE "
                + "SPECIFIC_NAME", columns(m.getProcedures(null, null, null)));
        assertEquals("PROCEDURE_CAT PROCEDURE_SCHEM PROCEDURE_NAME COLUMN_NAME COLUMN_TYPE DATA_TYPE TYPE_NAME PRECISION "
                + "LENGTH SCALE RADIX NULLABLE REMARKS COLUMN_DEF SQL_DATA_TYPE SQL_DATETIME_SUB CHAR_OCTET_LENGTH "
                + "ORDINAL_POSITION IS_NULLABLE SPECIFIC_NAME", columns(m.getProcedureColumns(null, null, null, null)));
        assertEquals("TABLE_CAT TABLE_SCHEM TABLE_NAME COLUMN_NAME GRANTOR GRANTEE PRIVILEGE IS_GRANTABLE",
                columns(m.getColumnPrivileges(null, null, "Types", null)));
        assertEquals("TABLE_CAT TABLE_SCHEM TABLE_NAME GRANTOR GRANTEE PRIVILEGE IS_GRANTABLE",
                columns(m.getTablePrivileges(null, null, "Types")));
        assertEquals("TYPE_CAT TYPE_SCHEM TYPE_NAME CLASS_NAME DATA_TYPE REMARKS BASE_TYPE",
                columns(m.getUDTs(null, null, null, null)));
        assertEquals("TYPE_CAT TYPE_SCHEM TYPE_NAME SUPERTYPE_CAT SUPERTYPE_SCHEM SUPERTYPE_NAME",
                columns(m.getSuperTypes(null, null, null)));
        assertEquals("TABLE_CAT TABLE_SCHEM TABLE_NAME SUPERTABLE_NAME", columns(m.getSuperTables(null, null, null)));
        assertEquals("TYPE_CAT TYPE_SCHEM TYPE_NAME ATTR_NAME DATA_TYPE ATTR_TYPE_NAME ATTR_SIZE DECIMAL_DIGITS "
                + "NUM_PREC_RADIX NULLABLE REMARKS ATTR_DEF SQL_DATA_TYPE SQL_DATETIME_SUB CHAR_OCTET_LENGTH "
                + "ORDINAL_POSITION IS_NULLABLE SCOPE_CATALOG SCOPE_SCHEMA SCOPE_TABLE SOURCE_DATA_TYPE",
                columns(m.getAttributes(null, null, null, null)));
        assertEquals("NAME MAX_LEN DEFAULT_VALUE DESCRIPTION", columns(m.getClientInfoProperties()));
        assertEquals("TABLE_CAT TABLE_SCHEM TABLE_NAME COLUMN_NAME DATA_TYPE COLUMN_SIZE DECIMAL_DIGITS NUM_PREC_RADIX "
                + "COLUMN_USAGE REMARKS CHAR_OCTET_LENGTH IS_NULLABLE", columns(m.getPseudoColumns(null, null, null, null)));
    }

    /** Every method without arguments has an answer. */
    @Test
    void simpleAnswers() throws Exception {
        DatabaseMetaData m = db.getMetaData();
        for (Method method : DatabaseMetaData.class.getMethods()) {
            if (method.getParameterCount() == 0) {
                assertNotNull(method.invoke(m), method.getName());
            }
        }
        assertEquals("\"", m.getIdentifierQuoteString());
        assertEquals(System.getProperty("driver.version"), m.getDriverVersion());
        assertFalse(m.getURL().contains("Designer"));
        assertFalse(m.supportsUnion());
    }

    private boolean works(String sql) {
        try {
            run(sql);
            return true;
        } catch (SQLException e) {
            return false;
        }
    }

    /** The answers of the supports... methods are those of the server. */
    @Test
    void answersAreTrue() throws Exception {
        DatabaseMetaData m = db.getMetaData();
        table("t_true", "id INT PRIMARY KEY, n INT, g INT, t VARCHAR(20)");
        run("INSERT INTO t_true (id, n, g, t) VALUES (1, 2, 1, 'a'), (2, NULL, 1, 'b'), (3, 1, 2, 'c')");
        assertEquals("2;3;1", query("SELECT id FROM t_true ORDER BY n"));
        assertEquals("1;3;2", query("SELECT id FROM t_true ORDER BY n DESC"));
        assertTrue(m.nullsAreSortedLow());
        assertEquals("null", query("SELECT CONCAT(t, NULLIF(t, 'b')) FROM t_true WHERE id = 2"));
        assertTrue(m.nullPlusNonNullIsNull());
        Object[][] claims = {
            {m.supportsUnion(), "SELECT id FROM t_true UNION SELECT n FROM t_true"},
            {m.supportsUnionAll(), "SELECT id FROM t_true UNION ALL SELECT n FROM t_true"},
            {m.supportsOuterJoins(), "SELECT a.id FROM t_true a LEFT OUTER JOIN t_true b ON a.id = b.n"},
            {m.supportsFullOuterJoins(), "SELECT a.id FROM t_true a FULL OUTER JOIN t_true b ON a.id = b.n"},
            {m.supportsExpressionsInOrderBy(), "SELECT id FROM t_true ORDER BY n + 1"},
            {m.supportsOrderByUnrelated(), "SELECT id FROM t_true ORDER BY g"},
            {m.supportsGroupBy(), "SELECT g, COUNT(*) FROM t_true GROUP BY g"},
            {m.supportsGroupByUnrelated(), "SELECT COUNT(*) FROM t_true GROUP BY g"},
            {m.supportsGroupByBeyondSelect(), "SELECT g, COUNT(*) FROM t_true GROUP BY g, t"},
            {m.supportsLikeEscapeClause(), "SELECT id FROM t_true WHERE t LIKE 'a\\_' ESCAPE '\\'"},
            {m.supportsSubqueriesInComparisons(), "SELECT id FROM t_true WHERE n = (SELECT MAX(n) FROM t_true)"},
            {m.supportsSubqueriesInExists(), "SELECT id FROM t_true WHERE EXISTS (SELECT id FROM t_true)"},
            {m.supportsSubqueriesInIns(), "SELECT id FROM t_true WHERE id IN (SELECT n FROM t_true)"},
            {m.supportsSubqueriesInQuantifieds(), "SELECT id FROM t_true WHERE id > ANY (SELECT n FROM t_true)"},
            {m.supportsCorrelatedSubqueries(),
                "SELECT a.id FROM t_true a WHERE EXISTS (SELECT b.id FROM t_true b WHERE b.n = a.id)"},
            {m.supportsTableCorrelationNames(), "SELECT x.id FROM t_true AS x"},
            {m.supportsColumnAliasing(), "SELECT id AS other FROM t_true"},
            {m.supportsSelectForUpdate(), "SELECT id FROM t_true FOR UPDATE"},
            {m.supportsAlterTableWithAddColumn(), "ALTER TABLE t_true ADD extra INT"},
            {m.supportsAlterTableWithDropColumn(), "ALTER TABLE t_true DROP extra"},
            {m.supportsSavepoints(), "SAVEPOINT one"},
        };
        for (Object[] claim : claims) {
            assertEquals(claim[0], works((String) claim[1]), (String) claim[1]);
        }
        run("DROP TABLE t_true");
    }

    @Test
    void functionsExist() throws Exception {
        table("t_fn", "n INT, r REAL, t VARCHAR(20), d TIMESTAMP, h INTERVAL");
        run("INSERT INTO t_fn (n, r, t, d, h) VALUES (1, 0.5, 'abc', {d '2024-02-29'}, {t '08:30:00'})");
        DatabaseMetaData m = db.getMetaData();
        List<String> failures = new ArrayList<>();
        for (String name : m.getNumericFunctions().split(",")) {
            check(failures, name, name.matches("PI|RAND") ? "" : name.matches("ATAN2|MOD|POWER|ROUND|TRUNCATE") ? "n, 1" : "r");
        }
        for (String name : m.getStringFunctions().split(",")) {
            check(failures, name, name.equals("INSERT") ? "t, 1, 1, 'x'" : name.equals("REPLACE") ? "t, 'a', 'x'"
                    : name.equals("SUBSTRING") ? "t, 1, 2" : name.matches("CONCAT|LOCATE") ? "t, 'x'"
                    : name.matches("LEFT|RIGHT|REPEAT") ? "t, 2" : name.equals("POSITION") ? "'b' IN t"
                    : name.matches("CHAR|SPACE") ? "65" : "t");
        }
        for (String name : m.getTimeDateFunctions().split(",")) {
            check(failures, name, name.matches("CUR.*|NOW") ? "" : name.equals("EXTRACT") ? "YEAR FROM d"
                    : name.matches("HOUR|MINUTE|SECOND") ? "h" : "d");
        }
        for (String name : m.getSystemFunctions().split(",")) {
            check(failures, name, "n, 1");
        }
        assertEquals("", String.join("; ", failures));
        run("DROP TABLE t_fn");
    }

    private void check(List<String> failures, String name, String arguments) {
        if (!works("SELECT {fn " + name + "(" + arguments + ")} FROM t_fn")) {
            failures.add(name);
        }
    }
}
