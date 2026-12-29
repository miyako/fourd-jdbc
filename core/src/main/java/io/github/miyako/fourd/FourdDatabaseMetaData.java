/*
 * Copyright (c) 2026 Keisuke Miyako
 * SPDX-License-Identifier: MIT
 */
package io.github.miyako.fourd;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.RowIdLifetime;
import java.sql.SQLException;
import java.sql.Types;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * What 4D can do, and what is in the database, read from 4D's system tables. There are no catalogues and
 * no usable schemas: their columns are null, and an argument for them is ignored unless it asks for one by name.
 */
final class FourdDatabaseMetaData implements DatabaseMetaData {
    private static final String NUMERIC_FUNCTIONS = "ABS,ACOS,ASIN,ATAN,ATAN2,CEILING,COS,COT,DEGREES,EXP,FLOOR,LOG,"
            + "LOG10,MOD,PI,POWER,RADIANS,RAND,ROUND,SIGN,SIN,SQRT,TAN,TRUNCATE";
    private static final String STRING_FUNCTIONS = "ASCII,CHAR,CHAR_LENGTH,CHARACTER_LENGTH,CONCAT,INSERT,LCASE,LEFT,"
            + "LENGTH,LOCATE,LTRIM,OCTET_LENGTH,POSITION,REPEAT,REPLACE,RIGHT,RTRIM,SPACE,SUBSTRING,UCASE";
    private static final String TIME_FUNCTIONS = "CURDATE,CURRENT_DATE,CURRENT_TIME,CURRENT_TIMESTAMP,CURTIME,DAYNAME,"
            + "DAYOFMONTH,DAYOFWEEK,DAYOFYEAR,EXTRACT,HOUR,MINUTE,MONTH,MONTHNAME,NOW,QUARTER,SECOND,WEEK,YEAR";
    /** Those that need no {fn}. */
    private static final String OTHER_FUNCTIONS = "COALESCE,CONCATENATE,DATABASE_PATH,LOWER,NULLIF,TRIM,TRUNC,UPPER";
    private static final List<String> NEED_ESCAPE = Arrays.asList("CHARACTER_LENGTH", "LCASE", "UCASE", "NOW");

    private static final String[] SYSTEM_TABLES = {"_USER_COLUMNS", "_USER_CONSTRAINTS", "_USER_CONS_COLUMNS",
        "_USER_INDEXES", "_USER_IND_COLUMNS", "_USER_SCHEMAS", "_USER_TABLES", "_USER_VIEWS", "_USER_VIEW_COLUMNS"};

    /** Those that 4D 21 does not take as a name without quotes, as far as they are not in SQL:2003. */
    private static final String KEYWORDS = "ALPHA_NUMERIC,AUTO_CLOSE,AUTO_GENERATE,AUTO_INCREMENT,BIT,BYTE,DATABASE,"
            + "DISABLE,DURATION,ENABLE,IF,INDEX,INDEXES,INT16,INT32,INT64,LATEST,LIMIT,LOCK,LOG,MODIFY,OFFSET,PICTURE,"
            + "READ_WRITE,REMOTE,REPLACE,REPLICATE,SQL_INTERNAL,STAMP,SYNCHRONIZE,TEXT,TRIGGERS,TRUNCATE,USE,UUID";

    private final FourdConnection connection;

    FourdDatabaseMetaData(FourdConnection connection) {
        this.connection = connection;
    }

    // ---- results ----

    private static final WireType TEXT = WireType.STRING;
    private static final WireType INT = WireType.LONG;
    private static final WireType SHORT = WireType.WORD;
    private static final WireType BOOL = WireType.BOOLEAN;

    private ResultSet result(Column[] columns, List<Object[]> rows) {
        return new FourdResultSet(connection, null, columns, new Rows.InMemory(rows),
                connection.settings().pageSize, null);
    }

    private ResultSet nothing(Object... columns) throws SQLException {
        checkOpen();
        return result(Column.of(columns), Collections.emptyList());
    }

    private void checkOpen() throws SQLException {
        if (connection.isClosed()) {
            throw Errors.closed("connection");
        }
    }

    /** By some columns, in the order in which JDBC wants them. */
    private static void sort(List<Object[]> rows, int... columns) {
        Comparator<Object[]> order = null;
        for (int column : columns) {
            Comparator<Object[]> next = Comparator.comparing(row -> sortable(row[column]),
                    Comparator.nullsFirst(Comparator.naturalOrder()));
            order = order == null ? next : order.thenComparing(next);
        }
        rows.sort(order);
    }

    @SuppressWarnings("unchecked")
    private static Comparable<Object> sortable(Object value) {
        return (Comparable<Object>) value;
    }

    // ---- names ----

    /** A search pattern with % and _, in which case does not count. */
    private static final class Names {
        private final Pattern pattern;
        /** The name if there are no wildcards, otherwise null. */
        final String exact;

        Names(String jdbc) {
            StringBuilder regex = new StringBuilder();
            StringBuilder name = new StringBuilder();
            boolean wild = jdbc == null;
            for (int i = 0; jdbc != null && i < jdbc.length(); i++) {
                char c = jdbc.charAt(i);
                if (c == '\\' && i + 1 < jdbc.length()) {
                    c = jdbc.charAt(++i);
                } else if (c == '%' || c == '_') {
                    /* An underscore in a name that was not escaped still leaves the exact name the likely one. */
                    wild |= c == '%';
                    regex.append(c == '%' ? ".*" : ".");
                    name.append(c);
                    continue;
                }
                regex.append(Pattern.quote(String.valueOf(c)));
                name.append(c);
            }
            pattern = jdbc == null ? null : Pattern.compile(regex.toString(),
                    Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE | Pattern.DOTALL);
            exact = wild || jdbc.replace("\\_", "").indexOf('_') >= 0 ? null : name.toString();
        }

        private Names(String exact, Pattern pattern) {
            this.exact = exact;
            this.pattern = pattern;
        }

        /** Not a pattern. */
        static Names only(String name) {
            return new Names(name, name == null ? null
                    : Pattern.compile(Pattern.quote(name), Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE));
        }

        boolean match(Object name) {
            return pattern == null || name != null && pattern.matcher((String) name).matches();
        }
    }

    /** Asking for a catalogue or schema by name finds nothing. */
    private static boolean elsewhere(String catalog, String schema) {
        return catalog != null && !catalog.isEmpty() && !catalog.equals("%")
                || schema != null && !schema.isEmpty() && !schema.equals("%");
    }

    /** Rows of a system table for the tables with these names, which are in the column at {@code position}. */
    private List<Object[]> read(String columns, String table, int position, Names names) throws SQLException {
        String select = "SELECT " + columns + " FROM " + table;
        if (names.exact != null) {
            String key = columns.split(", ")[position];
            List<Object[]> rows = connection.query(0, select + " WHERE " + key + " = ?", names.exact);
            if (!rows.isEmpty()) {
                return rows;
            }
            /* The server's comparison is case sensitive. */
        }
        List<Object[]> rows = new ArrayList<>(connection.query(0, select));
        rows.removeIf(row -> !names.match(row[position]));
        return rows;
    }

    private static int number(Object value) throws SQLException {
        return value == null ? 0 : (int) Values.toLong(value, Integer.MIN_VALUE, Integer.MAX_VALUE);
    }

    private static boolean flag(Object value) throws SQLException {
        return value != null && Values.toBoolean(value);
    }

    // ---- tables and columns ----

    @Override
    public ResultSet getTables(String catalog, String schema, String table, String[] types) throws SQLException {
        checkOpen();
        List<Object[]> rows = new ArrayList<>();
        if (!elsewhere(catalog, schema)) {
            Names names = new Names(table);
            List<String> wanted = types == null ? null : Arrays.asList(types);
            if (wanted == null || wanted.contains("TABLE")) {
                for (Object[] row : read("TABLE_NAME", "_USER_TABLES", 0, names)) {
                    rows.add(table(row[0], "TABLE"));
                }
            }
            if (wanted == null || wanted.contains("VIEW")) {
                for (Object[] row : read("VIEW_NAME", "_USER_VIEWS", 0, names)) {
                    rows.add(table(row[0], "VIEW"));
                }
            }
            if (wanted == null || wanted.contains("SYSTEM TABLE")) {
                for (String name : SYSTEM_TABLES) {
                    if (names.match(name)) {
                        rows.add(table(name, "SYSTEM TABLE"));
                    }
                }
            }
        }
        sort(rows, 3, 2);
        return result(Column.of("TABLE_CAT", TEXT, "TABLE_SCHEM", TEXT, "TABLE_NAME", TEXT, "TABLE_TYPE", TEXT,
                "REMARKS", TEXT, "TYPE_CAT", TEXT, "TYPE_SCHEM", TEXT, "TYPE_NAME", TEXT,
                "SELF_REFERENCING_COL_NAME", TEXT, "REF_GENERATION", TEXT), rows);
    }

    private static Object[] table(Object name, String type) {
        return new Object[] {null, null, name, type, null, null, null, null, null, null};
    }

    @Override
    public ResultSet getTableTypes() throws SQLException {
        checkOpen();
        return result(Column.of("TABLE_TYPE", TEXT), Arrays.asList(new Object[] {"SYSTEM TABLE"},
                new Object[] {"TABLE"}, new Object[] {"VIEW"}));
    }

    @Override
    public ResultSet getSchemas() throws SQLException {
        return nothing("TABLE_SCHEM", TEXT, "TABLE_CATALOG", TEXT);
    }

    @Override
    public ResultSet getSchemas(String catalog, String schema) throws SQLException {
        return getSchemas();
    }

    @Override
    public ResultSet getCatalogs() throws SQLException {
        return nothing("TABLE_CAT", TEXT);
    }

    /** A column of a table or view, from the system tables. */
    private static final class Field {
        private static final int UUID = 13;
        final String table;
        final String name;
        final int position;
        final WireType type;
        final String typeName;
        final Object size;
        final boolean nullable;
        final boolean automatic;

        Field(String table, String name, int position, int dataType, int length, boolean nullable, boolean automatic) {
            this.table = table;
            this.name = name;
            this.position = position;
            this.type = WireType.ofCatalogue(dataType);
            this.typeName = dataType == UUID ? "UUID" : type.sqlName;
            this.nullable = nullable;
            this.automatic = automatic;
            /* The length is in bytes, and 0 if there is no limit. */
            this.size = dataType == UUID ? 32 : type == WireType.STRING && length > 0 ? length / 2 : type.precision;
        }

        boolean isText() {
            return type.javaClass == String.class;
        }
    }

    private List<Field> fields(Names tables) throws SQLException {
        List<Field> fields = new ArrayList<>();
        List<Object[]> rows = read("TABLE_NAME, COLUMN_NAME, COLUMN_ID, DATA_TYPE, DATA_LENGTH, NULLABLE, "
                + "AUTOINCREMENT, AUTOGENERATE", "_USER_COLUMNS", 0, tables);
        for (Object[] row : rows) {
            row[2] = number(row[2]);
        }
        sort(rows, 0, 2);
        Object table = null;
        int position = 0;
        for (Object[] row : rows) {
            /* Deleted columns leave gaps in COLUMN_ID. */
            position = row[0].equals(table) ? position + 1 : 1;
            table = row[0];
            fields.add(new Field((String) row[0], (String) row[1], position, number(row[3]), number(row[4]),
                    flag(row[5]), flag(row[6]) || flag(row[7])));
        }
        Map<Object, Integer> positions = new LinkedHashMap<>();
        for (Object[] row : read("VIEW_NAME, COLUMN_NAME, DATA_TYPE, DATA_LENGTH, NULLABLE", "_USER_VIEW_COLUMNS", 0,
                tables)) {
            fields.add(new Field((String) row[0], (String) row[1], positions.merge(row[0], 1, Integer::sum),
                    number(row[2]), number(row[3]), flag(row[4]), false));
        }
        return fields;
    }

    @Override
    public ResultSet getColumns(String catalog, String schema, String table, String column) throws SQLException {
        checkOpen();
        boolean json = connection.settings().objectsAsJson;
        List<Object[]> rows = new ArrayList<>();
        if (!elsewhere(catalog, schema)) {
            Names tables = new Names(table);
            Names columns = new Names(column);
            List<Field> fields = fields(tables);
            if (table != null && fields.isEmpty()) {
                fields = systemFields(tables);
            }
            for (Field field : fields) {
                if (!columns.match(field.name)) {
                    continue;
                }
                WireType type = field.type == WireType.OBJECT && json ? WireType.JSON : field.type;
                rows.add(new Object[] {null, null, field.table, field.name, type.jdbcType, field.typeName, field.size,
                    null, type.isNumber() && type != WireType.REAL ? 0 : null, type.isNumber() ? 10 : null,
                    field.nullable ? columnNullable : columnNoNulls, null, null, null, null,
                    field.isText() ? (Object) (int) Math.min((Integer) field.size * 2L, Integer.MAX_VALUE) : null,
                    field.position, field.nullable ? "YES" : "NO", null, null, null, null,
                    field.automatic ? "YES" : "NO", "NO"});
            }
        }
        sort(rows, 2, 16);
        return result(Column.of("TABLE_CAT", TEXT, "TABLE_SCHEM", TEXT, "TABLE_NAME", TEXT, "COLUMN_NAME", TEXT,
                "DATA_TYPE", INT, "TYPE_NAME", TEXT, "COLUMN_SIZE", INT, "BUFFER_LENGTH", INT, "DECIMAL_DIGITS", INT,
                "NUM_PREC_RADIX", INT, "NULLABLE", INT, "REMARKS", TEXT, "COLUMN_DEF", TEXT, "SQL_DATA_TYPE", INT,
                "SQL_DATETIME_SUB", INT, "CHAR_OCTET_LENGTH", INT, "ORDINAL_POSITION", INT, "IS_NULLABLE", TEXT,
                "SCOPE_CATALOG", TEXT, "SCOPE_SCHEMA", TEXT, "SCOPE_TABLE", TEXT, "SOURCE_DATA_TYPE", SHORT,
                "IS_AUTOINCREMENT", TEXT, "IS_GENERATEDCOLUMN", TEXT), rows);
    }

    /** 4D does not list these in its system tables. They are returned only if nothing else has such a name. */
    private List<Field> systemFields(Names tables) throws SQLException {
        List<Field> fields = new ArrayList<>();
        for (String table : SYSTEM_TABLES) {
            if (tables.match(table)) {
                int position = 0;
                for (Column column : connection.describe(Sql.of("SELECT * FROM " + table, false))) {
                    int type = 0;
                    while (type < 22 && WireType.ofCatalogue(type) != column.type) {
                        type++;
                    }
                    fields.add(new Field(table, column.label, ++position, type, 0, true, false));
                }
            }
        }
        return fields;
    }

    @Override
    public ResultSet getPseudoColumns(String catalog, String schema, String table, String column) throws SQLException {
        return nothing("TABLE_CAT", TEXT, "TABLE_SCHEM", TEXT, "TABLE_NAME", TEXT, "COLUMN_NAME", TEXT, "DATA_TYPE", INT,
                "COLUMN_SIZE", INT, "DECIMAL_DIGITS", INT, "NUM_PREC_RADIX", INT, "COLUMN_USAGE", TEXT, "REMARKS", TEXT,
                "CHAR_OCTET_LENGTH", INT, "IS_NULLABLE", TEXT);
    }

    // ---- keys ----

    /** A primary or foreign key. */
    private static final class Key {
        String name;
        boolean foreign;
        String table;
        String relatedTable;
        boolean cascades;
        final List<String> columns = new ArrayList<>();
        final List<String> relatedColumns = new ArrayList<>();
    }

    private List<Key> keys(Names tables, boolean foreign) throws SQLException {
        Map<String, Key> keys = new LinkedHashMap<>();
        for (Object[] row : read("TABLE_NAME, CONSTRAINT_ID, CONSTRAINT_NAME, CONSTRAINT_TYPE, RELATED_TABLE_NAME, "
                + "DELETE_RULE", "_USER_CONSTRAINTS", 0, tables)) {
            boolean isForeign = "R".equals(row[3]);
            if (isForeign != foreign || !isForeign && !"P".equals(row[3])) {
                continue;
            }
            Key key = new Key();
            key.table = (String) row[0];
            key.name = row[2] == null || ((String) row[2]).isEmpty() ? null : (String) row[2];
            key.foreign = isForeign;
            key.relatedTable = (String) row[4];
            key.cascades = "CASCADE".equals(row[5]);
            keys.put(Values.toText(row[1]), key);
        }
        List<Object[]> columns = read("TABLE_NAME, CONSTRAINT_ID, COLUMN_NAME, COLUMN_POSITION, RELATED_COLUMN_NAME",
                "_USER_CONS_COLUMNS", 0, tables);
        for (Object[] row : columns) {
            row[3] = number(row[3]);
        }
        sort(columns, 3);
        for (Object[] row : columns) {
            Key key = keys.get(Values.toText(row[1]));
            if (key != null) {
                key.columns.add((String) row[2]);
                key.relatedColumns.add((String) row[4]);
            }
        }
        return new ArrayList<>(keys.values());
    }

    @Override
    public ResultSet getPrimaryKeys(String catalog, String schema, String table) throws SQLException {
        checkOpen();
        List<Object[]> rows = new ArrayList<>();
        if (!elsewhere(catalog, schema)) {
            for (Key key : keys(Names.only(table), false)) {
                for (int i = 0; i < key.columns.size(); i++) {
                    rows.add(new Object[] {null, null, key.table, key.columns.get(i), i + 1, key.name});
                }
            }
        }
        sort(rows, 3);
        return result(Column.of("TABLE_CAT", TEXT, "TABLE_SCHEM", TEXT, "TABLE_NAME", TEXT, "COLUMN_NAME", TEXT,
                "KEY_SEQ", SHORT, "PK_NAME", TEXT), rows);
    }

    @Override
    public ResultSet getImportedKeys(String catalog, String schema, String table) throws SQLException {
        return foreignKeys(elsewhere(catalog, schema), Names.only(null), Names.only(table), 2);
    }

    @Override
    public ResultSet getExportedKeys(String catalog, String schema, String table) throws SQLException {
        return foreignKeys(elsewhere(catalog, schema), Names.only(table), Names.only(null), 6);
    }

    @Override
    public ResultSet getCrossReference(String parentCatalog, String parentSchema, String parentTable,
            String foreignCatalog, String foreignSchema, String foreignTable) throws SQLException {
        return foreignKeys(elsewhere(parentCatalog, parentSchema) || elsewhere(foreignCatalog, foreignSchema),
                Names.only(parentTable), Names.only(foreignTable), 6);
    }

    /** @param sortedBy the column with the name of the other table */
    private ResultSet foreignKeys(boolean none, Names parents, Names children, int sortedBy) throws SQLException {
        checkOpen();
        List<Object[]> rows = new ArrayList<>();
        if (!none) {
            Map<String, String> primaryNames = new LinkedHashMap<>();
            List<Key> foreign = keys(children, true);
            foreign.removeIf(key -> !parents.match(key.relatedTable));
            if (!foreign.isEmpty()) {
                for (Key key : keys(Names.only(foreign.size() == 1 ? foreign.get(0).relatedTable : null), false)) {
                    primaryNames.put(key.table + "\0" + key.columns, key.name);
                }
            }
            for (Key key : foreign) {
                for (int i = 0; i < key.columns.size(); i++) {
                    rows.add(new Object[] {null, null, key.relatedTable, key.relatedColumns.get(i), null, null, key.table,
                        key.columns.get(i), i + 1, importedKeyRestrict,
                        key.cascades ? importedKeyCascade : importedKeyRestrict, key.name,
                        primaryNames.get(key.relatedTable + "\0" + key.relatedColumns), importedKeyNotDeferrable});
                }
            }
        }
        sort(rows, sortedBy, 11, 8);
        return result(Column.of("PKTABLE_CAT", TEXT, "PKTABLE_SCHEM", TEXT, "PKTABLE_NAME", TEXT, "PKCOLUMN_NAME", TEXT,
                "FKTABLE_CAT", TEXT, "FKTABLE_SCHEM", TEXT, "FKTABLE_NAME", TEXT, "FKCOLUMN_NAME", TEXT, "KEY_SEQ", SHORT,
                "UPDATE_RULE", SHORT, "DELETE_RULE", SHORT, "FK_NAME", TEXT, "PK_NAME", TEXT, "DEFERRABILITY", SHORT), rows);
    }

    /** 4D 21 takes the UNIQUE of CREATE UNIQUE INDEX, but neither enforces nor reports it. */
    @Override
    public ResultSet getIndexInfo(String catalog, String schema, String table, boolean unique, boolean approximate)
            throws SQLException {
        checkOpen();
        List<Object[]> rows = new ArrayList<>();
        if (!elsewhere(catalog, schema)) {
            Names names = Names.only(table);
            Map<String, Object[]> indexes = new LinkedHashMap<>();
            for (Object[] row : read("TABLE_NAME, INDEX_UUID, INDEX_NAME, UNIQUENESS, KEYWORD", "_USER_INDEXES", 0, names)) {
                if (!unique || flag(row[3])) {
                    indexes.put((String) row[1], row);
                }
            }
            List<Object[]> columns = indexes.isEmpty() ? Collections.emptyList()
                    : read("TABLE_NAME, INDEX_UUID, COLUMN_NAME, COLUMN_POSITION", "_USER_IND_COLUMNS", 0, names);
            Map<String, List<Object[]>> byIndex = new LinkedHashMap<>();
            for (Object[] row : columns) {
                row[3] = number(row[3]);
                if (indexes.containsKey(row[1])) {
                    byIndex.computeIfAbsent((String) row[1], id -> new ArrayList<>()).add(row);
                }
            }
            for (Map.Entry<String, List<Object[]>> entry : byIndex.entrySet()) {
                Object[] index = indexes.get(entry.getKey());
                sort(entry.getValue(), 3);
                int position = 0;
                for (Object[] row : entry.getValue()) {
                    boolean named = index[2] != null && !((String) index[2]).isEmpty();
                    rows.add(new Object[] {null, null, index[0], !flag(index[3]), null, named ? index[2] : index[1],
                        (int) tableIndexOther, ++position, row[2], null, null, null, null});
                }
            }
        }
        sort(rows, 3, 6, 5, 7);
        return result(Column.of("TABLE_CAT", TEXT, "TABLE_SCHEM", TEXT, "TABLE_NAME", TEXT, "NON_UNIQUE", BOOL,
                "INDEX_QUALIFIER", TEXT, "INDEX_NAME", TEXT, "TYPE", SHORT, "ORDINAL_POSITION", SHORT, "COLUMN_NAME", TEXT,
                "ASC_OR_DESC", TEXT, "CARDINALITY", WireType.LONG8, "PAGES", WireType.LONG8, "FILTER_CONDITION", TEXT), rows);
    }

    /** The primary key. */
    @Override
    public ResultSet getBestRowIdentifier(String catalog, String schema, String table, int scope, boolean nullable)
            throws SQLException {
        checkOpen();
        List<Object[]> rows = new ArrayList<>();
        if (!elsewhere(catalog, schema)) {
            Names names = Names.only(table);
            for (Key key : keys(names, false)) {
                for (Field field : fields(names)) {
                    if (key.table.equals(field.table) && key.columns.contains(field.name)) {
                        rows.add(new Object[] {bestRowSession, field.name, field.type.jdbcType, field.typeName, field.size,
                            null, field.type.isNumber() && field.type != WireType.REAL ? 0 : null, bestRowNotPseudo});
                    }
                }
            }
        }
        return result(Column.of("SCOPE", SHORT, "COLUMN_NAME", TEXT, "DATA_TYPE", INT, "TYPE_NAME", TEXT, "COLUMN_SIZE", INT,
                "BUFFER_LENGTH", INT, "DECIMAL_DIGITS", SHORT, "PSEUDO_COLUMN", SHORT), rows);
    }

    @Override
    public ResultSet getVersionColumns(String catalog, String schema, String table) throws SQLException {
        return nothing("SCOPE", SHORT, "COLUMN_NAME", TEXT, "DATA_TYPE", INT, "TYPE_NAME", TEXT, "COLUMN_SIZE", INT,
                "BUFFER_LENGTH", INT, "DECIMAL_DIGITS", SHORT, "PSEUDO_COLUMN", SHORT);
    }

    // ---- types ----

    /** Names that CREATE TABLE takes. */
    @Override
    public ResultSet getTypeInfo() throws SQLException {
        checkOpen();
        List<Object[]> rows = new ArrayList<>();
        type(rows, WireType.LONG8, "INT64", null, null, null);
        type(rows, WireType.BLOB, "BLOB", null, null, null);
        type(rows, WireType.IMAGE, "PICTURE", null, null, null);
        type(rows, WireType.TEXT, "TEXT", "'", "'", null);
        type(rows, WireType.LONG, "INT", null, null, null);
        type(rows, WireType.WORD, "SMALLINT", null, null, null);
        type(rows, WireType.BYTE, "BYTE", null, null, null);
        type(rows, WireType.REAL, "REAL", null, null, null);
        type(rows, WireType.STRING, "VARCHAR", "'", "'", "length");
        type(rows, WireType.STRING, "UUID", "'", "'", null);
        type(rows, WireType.BOOLEAN, "BOOLEAN", null, null, null);
        type(rows, WireType.TIMESTAMP, "TIMESTAMP", "{d '", "'}", null);
        type(rows, WireType.DURATION, "INTERVAL", "{t '", "'}", null);
        sort(rows, 1);
        return result(Column.of("TYPE_NAME", TEXT, "DATA_TYPE", INT, "PRECISION", INT, "LITERAL_PREFIX", TEXT,
                "LITERAL_SUFFIX", TEXT, "CREATE_PARAMS", TEXT, "NULLABLE", SHORT, "CASE_SENSITIVE", BOOL, "SEARCHABLE", SHORT,
                "UNSIGNED_ATTRIBUTE", BOOL, "FIXED_PREC_SCALE", BOOL, "AUTO_INCREMENT", BOOL, "LOCAL_TYPE_NAME", TEXT,
                "MINIMUM_SCALE", SHORT, "MAXIMUM_SCALE", SHORT, "SQL_DATA_TYPE", INT, "SQL_DATETIME_SUB", INT,
                "NUM_PREC_RADIX", INT), rows);
    }

    private static void type(List<Object[]> rows, WireType type, String name, String prefix, String suffix,
            String parameters) {
        boolean text = type.javaClass == String.class;
        rows.add(new Object[] {name, type.jdbcType, name.equals("UUID") ? 32 : type.precision, prefix, suffix, parameters,
            typeNullable, text, (type.javaClass == byte[].class ? typePredNone
                    : text ? typeSearchable : typePredBasic), false, false, type == WireType.LONG || type == WireType.LONG8
                    || name.equals("UUID"), null, 0, 0, null, null, type.isNumber() ? 10 : null});
    }

    // ---- functions ----

    @Override
    public ResultSet getFunctions(String catalog, String schema, String function) throws SQLException {
        checkOpen();
        List<Object[]> rows = new ArrayList<>();
        if (!elsewhere(catalog, schema)) {
            Names names = new Names(function);
            for (String name : String.join(",", NUMERIC_FUNCTIONS, STRING_FUNCTIONS, TIME_FUNCTIONS, OTHER_FUNCTIONS)
                    .split(",")) {
                if (names.match(name) && !NEED_ESCAPE.contains(name)) {
                    rows.add(new Object[] {null, null, name, null, functionNoTable, name});
                }
            }
        }
        sort(rows, 2);
        return result(Column.of("FUNCTION_CAT", TEXT, "FUNCTION_SCHEM", TEXT, "FUNCTION_NAME", TEXT, "REMARKS", TEXT,
                "FUNCTION_TYPE", SHORT, "SPECIFIC_NAME", TEXT), rows);
    }

    @Override
    public ResultSet getFunctionColumns(String catalog, String schema, String function, String column)
            throws SQLException {
        return nothing("FUNCTION_CAT", TEXT, "FUNCTION_SCHEM", TEXT, "FUNCTION_NAME", TEXT, "COLUMN_NAME", TEXT,
                "COLUMN_TYPE", SHORT, "DATA_TYPE", INT, "TYPE_NAME", TEXT, "PRECISION", INT, "LENGTH", INT, "SCALE", SHORT,
                "RADIX", SHORT, "NULLABLE", SHORT, "REMARKS", TEXT, "CHAR_OCTET_LENGTH", INT, "ORDINAL_POSITION", INT,
                "IS_NULLABLE", TEXT, "SPECIFIC_NAME", TEXT);
    }

    @Override
    public ResultSet getProcedures(String catalog, String schema, String procedure) throws SQLException {
        return nothing("PROCEDURE_CAT", TEXT, "PROCEDURE_SCHEM", TEXT, "PROCEDURE_NAME", TEXT, "RESERVED1", TEXT,
                "RESERVED2", TEXT, "RESERVED3", TEXT, "REMARKS", TEXT, "PROCEDURE_TYPE", SHORT, "SPECIFIC_NAME", TEXT);
    }

    @Override
    public ResultSet getProcedureColumns(String catalog, String schema, String procedure, String column)
            throws SQLException {
        return nothing("PROCEDURE_CAT", TEXT, "PROCEDURE_SCHEM", TEXT, "PROCEDURE_NAME", TEXT, "COLUMN_NAME", TEXT,
                "COLUMN_TYPE", SHORT, "DATA_TYPE", INT, "TYPE_NAME", TEXT, "PRECISION", INT, "LENGTH", INT, "SCALE", SHORT,
                "RADIX", SHORT, "NULLABLE", SHORT, "REMARKS", TEXT, "COLUMN_DEF", TEXT, "SQL_DATA_TYPE", INT,
                "SQL_DATETIME_SUB", INT, "CHAR_OCTET_LENGTH", INT, "ORDINAL_POSITION", INT, "IS_NULLABLE", TEXT,
                "SPECIFIC_NAME", TEXT);
    }

    // ---- what 4D has not, or does not tell ----

    @Override
    public ResultSet getColumnPrivileges(String catalog, String schema, String table, String column) throws SQLException {
        return nothing("TABLE_CAT", TEXT, "TABLE_SCHEM", TEXT, "TABLE_NAME", TEXT, "COLUMN_NAME", TEXT, "GRANTOR", TEXT,
                "GRANTEE", TEXT, "PRIVILEGE", TEXT, "IS_GRANTABLE", TEXT);
    }

    @Override
    public ResultSet getTablePrivileges(String catalog, String schema, String table) throws SQLException {
        return nothing("TABLE_CAT", TEXT, "TABLE_SCHEM", TEXT, "TABLE_NAME", TEXT, "GRANTOR", TEXT, "GRANTEE", TEXT,
                "PRIVILEGE", TEXT, "IS_GRANTABLE", TEXT);
    }

    @Override
    public ResultSet getUDTs(String catalog, String schema, String type, int[] types) throws SQLException {
        return nothing("TYPE_CAT", TEXT, "TYPE_SCHEM", TEXT, "TYPE_NAME", TEXT, "CLASS_NAME", TEXT, "DATA_TYPE", INT,
                "REMARKS", TEXT, "BASE_TYPE", SHORT);
    }

    @Override
    public ResultSet getSuperTypes(String catalog, String schema, String type) throws SQLException {
        return nothing("TYPE_CAT", TEXT, "TYPE_SCHEM", TEXT, "TYPE_NAME", TEXT, "SUPERTYPE_CAT", TEXT,
                "SUPERTYPE_SCHEM", TEXT, "SUPERTYPE_NAME", TEXT);
    }

    @Override
    public ResultSet getSuperTables(String catalog, String schema, String table) throws SQLException {
        return nothing("TABLE_CAT", TEXT, "TABLE_SCHEM", TEXT, "TABLE_NAME", TEXT, "SUPERTABLE_NAME", TEXT);
    }

    @Override
    public ResultSet getAttributes(String catalog, String schema, String type, String attribute) throws SQLException {
        return nothing("TYPE_CAT", TEXT, "TYPE_SCHEM", TEXT, "TYPE_NAME", TEXT, "ATTR_NAME", TEXT, "DATA_TYPE", INT,
                "ATTR_TYPE_NAME", TEXT, "ATTR_SIZE", INT, "DECIMAL_DIGITS", INT, "NUM_PREC_RADIX", INT, "NULLABLE", INT,
                "REMARKS", TEXT, "ATTR_DEF", TEXT, "SQL_DATA_TYPE", INT, "SQL_DATETIME_SUB", INT, "CHAR_OCTET_LENGTH", INT,
                "ORDINAL_POSITION", INT, "IS_NULLABLE", TEXT, "SCOPE_CATALOG", TEXT, "SCOPE_SCHEMA", TEXT,
                "SCOPE_TABLE", TEXT, "SOURCE_DATA_TYPE", SHORT);
    }

    @Override
    public ResultSet getClientInfoProperties() throws SQLException {
        return nothing("NAME", TEXT, "MAX_LEN", INT, "DEFAULT_VALUE", TEXT, "DESCRIPTION", TEXT);
    }

    // ---- the product ----

    @Override
    public String getDatabaseProductName() {
        return "4D";
    }

    /** The version of the protocol. The server does not tell its own. */
    @Override
    public String getDatabaseProductVersion() {
        return "SQL protocol 13.0";
    }

    @Override
    public int getDatabaseMajorVersion() {
        return 13;
    }

    @Override
    public int getDatabaseMinorVersion() {
        return 0;
    }

    @Override
    public String getDriverName() {
        return "fourd-jdbc";
    }

    @Override
    public String getDriverVersion() {
        return Version.TEXT;
    }

    @Override
    public int getDriverMajorVersion() {
        return Version.MAJOR;
    }

    @Override
    public int getDriverMinorVersion() {
        return Version.MINOR;
    }

    @Override
    public int getJDBCMajorVersion() {
        return 4;
    }

    @Override
    public int getJDBCMinorVersion() {
        return 3;
    }

    @Override
    public String getURL() {
        return connection.settings().url();
    }

    @Override
    public String getUserName() {
        return connection.settings().user;
    }

    @Override
    public Connection getConnection() {
        return connection;
    }

    @Override
    public boolean isReadOnly() {
        return false;
    }

    /** The driver turns {@code "name"} into 4D's {@code [name]}. */
    @Override
    public String getIdentifierQuoteString() {
        return "\"";
    }

    @Override
    public String getSearchStringEscape() {
        return "\\";
    }

    @Override
    public String getExtraNameCharacters() {
        return "";
    }

    @Override
    public String getSQLKeywords() {
        return KEYWORDS;
    }

    @Override
    public String getNumericFunctions() {
        return NUMERIC_FUNCTIONS;
    }

    @Override
    public String getStringFunctions() {
        return STRING_FUNCTIONS;
    }

    @Override
    public String getSystemFunctions() {
        return "IFNULL";
    }

    @Override
    public String getTimeDateFunctions() {
        return TIME_FUNCTIONS;
    }

    @Override
    public String getSchemaTerm() {
        return "schema";
    }

    @Override
    public String getProcedureTerm() {
        return "method";
    }

    @Override
    public String getCatalogTerm() {
        return "database";
    }

    @Override
    public String getCatalogSeparator() {
        return ".";
    }

    @Override
    public int getDefaultTransactionIsolation() {
        return Connection.TRANSACTION_READ_COMMITTED;
    }

    @Override
    public boolean supportsTransactionIsolationLevel(int level) {
        return level == Connection.TRANSACTION_READ_COMMITTED;
    }

    /** Text can become anything but binary data, and everything but that can become text. */
    @Override
    public boolean supportsConvert(int from, int to) {
        return !isBinary(from) && !isBinary(to) && (isText(from) || isText(to) || isNumber(from) && isNumber(to));
    }

    private static boolean isBinary(int type) {
        return !isText(type) && !isNumber(type) && type != Types.DATE && type != Types.TIME && type != Types.TIMESTAMP
                && type != Types.BOOLEAN && type != Types.BIT;
    }

    private static boolean isText(int type) {
        return type == Types.VARCHAR || type == Types.CHAR || type == Types.LONGVARCHAR || type == Types.CLOB;
    }

    private static boolean isNumber(int type) {
        return type == Types.SMALLINT || type == Types.INTEGER || type == Types.BIGINT || type == Types.TINYINT
                || type == Types.REAL || type == Types.FLOAT || type == Types.DOUBLE || type == Types.NUMERIC
                || type == Types.DECIMAL;
    }

    @Override
    public boolean supportsResultSetType(int type) {
        return type == ResultSet.TYPE_FORWARD_ONLY;
    }

    @Override
    public boolean supportsResultSetConcurrency(int type, int concurrency) {
        return type == ResultSet.TYPE_FORWARD_ONLY && concurrency == ResultSet.CONCUR_READ_ONLY;
    }

    @Override
    public boolean supportsResultSetHoldability(int holdability) {
        return holdability == ResultSet.HOLD_CURSORS_OVER_COMMIT;
    }

    @Override
    public int getResultSetHoldability() {
        return ResultSet.HOLD_CURSORS_OVER_COMMIT;
    }

    @Override
    public int getSQLStateType() {
        return sqlStateSQL;
    }

    @Override
    public RowIdLifetime getRowIdLifetime() {
        return RowIdLifetime.ROWID_UNSUPPORTED;
    }

    @Override
    public <T> T unwrap(Class<T> type) throws SQLException {
        if (type.isInstance(this)) {
            return type.cast(this);
        }
        throw Errors.of("HY000", "Not a wrapper for " + type.getName());
    }

    @Override
    public boolean isWrapperFor(Class<?> type) {
        return type.isInstance(this);
    }

    // ---- yes and no ----

    @Override
    public boolean allProceduresAreCallable() {
        return false;
    }

    @Override
    public boolean allTablesAreSelectable() {
        return true;
    }

    @Override
    public boolean nullsAreSortedHigh() {
        return false;
    }

    /** NULLs come first, or last with DESC. */
    @Override
    public boolean nullsAreSortedLow() {
        return true;
    }

    @Override
    public boolean nullsAreSortedAtStart() {
        return false;
    }

    @Override
    public boolean nullsAreSortedAtEnd() {
        return false;
    }

    @Override
    public boolean usesLocalFiles() {
        return false;
    }

    @Override
    public boolean usesLocalFilePerTable() {
        return false;
    }

    @Override
    public boolean supportsMixedCaseIdentifiers() {
        return false;
    }

    @Override
    public boolean storesUpperCaseIdentifiers() {
        return false;
    }

    @Override
    public boolean storesLowerCaseIdentifiers() {
        return false;
    }

    @Override
    public boolean storesMixedCaseIdentifiers() {
        return true;
    }

    /** Brackets do not make names case sensitive. */
    @Override
    public boolean supportsMixedCaseQuotedIdentifiers() {
        return false;
    }

    @Override
    public boolean storesUpperCaseQuotedIdentifiers() {
        return false;
    }

    @Override
    public boolean storesLowerCaseQuotedIdentifiers() {
        return false;
    }

    @Override
    public boolean storesMixedCaseQuotedIdentifiers() {
        return true;
    }

    @Override
    public boolean supportsAlterTableWithAddColumn() {
        return true;
    }

    @Override
    public boolean supportsAlterTableWithDropColumn() {
        return true;
    }

    @Override
    public boolean supportsColumnAliasing() {
        return true;
    }

    @Override
    public boolean nullPlusNonNullIsNull() {
        return true;
    }

    @Override
    public boolean supportsConvert() {
        return true;
    }

    @Override
    public boolean supportsTableCorrelationNames() {
        return true;
    }

    @Override
    public boolean supportsDifferentTableCorrelationNames() {
        return false;
    }

    @Override
    public boolean supportsExpressionsInOrderBy() {
        return false;
    }

    @Override
    public boolean supportsOrderByUnrelated() {
        return true;
    }

    @Override
    public boolean supportsGroupBy() {
        return true;
    }

    @Override
    public boolean supportsGroupByUnrelated() {
        return true;
    }

    @Override
    public boolean supportsGroupByBeyondSelect() {
        return true;
    }

    @Override
    public boolean supportsLikeEscapeClause() {
        return true;
    }

    @Override
    public boolean supportsMultipleResultSets() {
        return false;
    }

    @Override
    public boolean supportsMultipleTransactions() {
        return true;
    }

    @Override
    public boolean supportsNonNullableColumns() {
        return true;
    }

    @Override
    public boolean supportsMinimumSQLGrammar() {
        return true;
    }

    @Override
    public boolean supportsCoreSQLGrammar() {
        return false;
    }

    @Override
    public boolean supportsExtendedSQLGrammar() {
        return false;
    }

    @Override
    public boolean supportsANSI92EntryLevelSQL() {
        return false;
    }

    @Override
    public boolean supportsANSI92IntermediateSQL() {
        return false;
    }

    @Override
    public boolean supportsANSI92FullSQL() {
        return false;
    }

    @Override
    public boolean supportsIntegrityEnhancementFacility() {
        return false;
    }

    @Override
    public boolean supportsOuterJoins() {
        return true;
    }

    @Override
    public boolean supportsFullOuterJoins() {
        return true;
    }

    @Override
    public boolean supportsLimitedOuterJoins() {
        return true;
    }

    @Override
    public boolean isCatalogAtStart() {
        return false;
    }

    @Override
    public boolean supportsSchemasInDataManipulation() {
        return false;
    }

    @Override
    public boolean supportsSchemasInProcedureCalls() {
        return false;
    }

    @Override
    public boolean supportsSchemasInTableDefinitions() {
        return false;
    }

    @Override
    public boolean supportsSchemasInIndexDefinitions() {
        return false;
    }

    @Override
    public boolean supportsSchemasInPrivilegeDefinitions() {
        return false;
    }

    @Override
    public boolean supportsCatalogsInDataManipulation() {
        return false;
    }

    @Override
    public boolean supportsCatalogsInProcedureCalls() {
        return false;
    }

    @Override
    public boolean supportsCatalogsInTableDefinitions() {
        return false;
    }

    @Override
    public boolean supportsCatalogsInIndexDefinitions() {
        return false;
    }

    @Override
    public boolean supportsCatalogsInPrivilegeDefinitions() {
        return false;
    }

    @Override
    public boolean supportsPositionedDelete() {
        return false;
    }

    @Override
    public boolean supportsPositionedUpdate() {
        return false;
    }

    @Override
    public boolean supportsSelectForUpdate() {
        return true;
    }

    @Override
    public boolean supportsStoredProcedures() {
        return false;
    }

    @Override
    public boolean supportsSubqueriesInComparisons() {
        return true;
    }

    @Override
    public boolean supportsSubqueriesInExists() {
        return true;
    }

    @Override
    public boolean supportsSubqueriesInIns() {
        return true;
    }

    @Override
    public boolean supportsSubqueriesInQuantifieds() {
        return true;
    }

    @Override
    public boolean supportsCorrelatedSubqueries() {
        return true;
    }

    /** Not even UNION ALL. */
    @Override
    public boolean supportsUnion() {
        return false;
    }

    @Override
    public boolean supportsUnionAll() {
        return false;
    }

    @Override
    public boolean supportsOpenCursorsAcrossCommit() {
        return true;
    }

    @Override
    public boolean supportsOpenCursorsAcrossRollback() {
        return true;
    }

    @Override
    public boolean supportsOpenStatementsAcrossCommit() {
        return true;
    }

    @Override
    public boolean supportsOpenStatementsAcrossRollback() {
        return true;
    }

    @Override
    public boolean doesMaxRowSizeIncludeBlobs() {
        return false;
    }

    @Override
    public boolean supportsTransactions() {
        return true;
    }

    /** Both are allowed in a transaction, but a rollback does not undo the definitions. */
    @Override
    public boolean supportsDataDefinitionAndDataManipulationTransactions() {
        return true;
    }

    @Override
    public boolean supportsDataManipulationTransactionsOnly() {
        return false;
    }

    @Override
    public boolean dataDefinitionCausesTransactionCommit() {
        return false;
    }

    @Override
    public boolean dataDefinitionIgnoredInTransactions() {
        return false;
    }

    @Override
    public boolean supportsBatchUpdates() {
        return true;
    }

    @Override
    public boolean supportsSavepoints() {
        return false;
    }

    @Override
    public boolean supportsNamedParameters() {
        return false;
    }

    @Override
    public boolean supportsMultipleOpenResults() {
        return false;
    }

    @Override
    public boolean supportsGetGeneratedKeys() {
        return false;
    }

    @Override
    public boolean locatorsUpdateCopy() {
        return true;
    }

    @Override
    public boolean supportsStatementPooling() {
        return false;
    }

    @Override
    public boolean supportsStoredFunctionsUsingCallSyntax() {
        return false;
    }

    @Override
    public boolean autoCommitFailureClosesAllResultSets() {
        return false;
    }

    @Override
    public boolean generatedKeyAlwaysReturned() {
        return false;
    }

    @Override
    public boolean ownUpdatesAreVisible(int type) {
        return false;
    }

    @Override
    public boolean ownDeletesAreVisible(int type) {
        return false;
    }

    @Override
    public boolean ownInsertsAreVisible(int type) {
        return false;
    }

    @Override
    public boolean othersUpdatesAreVisible(int type) {
        return false;
    }

    @Override
    public boolean othersDeletesAreVisible(int type) {
        return false;
    }

    @Override
    public boolean othersInsertsAreVisible(int type) {
        return false;
    }

    @Override
    public boolean updatesAreDetected(int type) {
        return false;
    }

    @Override
    public boolean deletesAreDetected(int type) {
        return false;
    }

    @Override
    public boolean insertsAreDetected(int type) {
        return false;
    }

    // ---- limits: 0 means none, or not known ----

    @Override
    public int getMaxBinaryLiteralLength() {
        return 0;
    }

    @Override
    public int getMaxCharLiteralLength() {
        return 0;
    }

    @Override
    public int getMaxColumnNameLength() {
        return 0;
    }

    @Override
    public int getMaxColumnsInGroupBy() {
        return 0;
    }

    @Override
    public int getMaxColumnsInIndex() {
        return 0;
    }

    @Override
    public int getMaxColumnsInOrderBy() {
        return 0;
    }

    @Override
    public int getMaxColumnsInSelect() {
        return 0;
    }

    @Override
    public int getMaxColumnsInTable() {
        return 0;
    }

    @Override
    public int getMaxConnections() {
        return 0;
    }

    @Override
    public int getMaxCursorNameLength() {
        return 0;
    }

    @Override
    public int getMaxIndexLength() {
        return 0;
    }

    @Override
    public int getMaxSchemaNameLength() {
        return 0;
    }

    @Override
    public int getMaxProcedureNameLength() {
        return 0;
    }

    @Override
    public int getMaxCatalogNameLength() {
        return 0;
    }

    @Override
    public int getMaxRowSize() {
        return 0;
    }

    @Override
    public int getMaxStatementLength() {
        return 0;
    }

    @Override
    public int getMaxStatements() {
        return 0;
    }

    @Override
    public int getMaxTableNameLength() {
        return 0;
    }

    @Override
    public int getMaxTablesInSelect() {
        return 0;
    }

    @Override
    public int getMaxUserNameLength() {
        return 0;
    }
}
