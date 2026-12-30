/*
 * Copyright (c) 2026 Keisuke Miyako
 * SPDX-License-Identifier: MIT
 */
package io.github.miyako.fourd;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A statement in 4D's dialect, made from one in JDBC's: {@code "name"} becomes {@code [name]}, JDBC escapes
 * are written out, and the placeholders are found. Nothing inside text, comments and {@code [names]} changes.
 */
final class Sql {
    /** The one derived table 4D can do without. */
    private static final Pattern WRAPPED = Pattern.compile("\\s*SELECT\\s+\\*\\s+FROM\\s*\\(\\s*(?=SELECT\\b)",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern WRAPPED_END = Pattern.compile("\\s*(?:AS\\s+)?(?:\\w+|\\[[^\\]]+\\])\\s*",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern FUNCTION = Pattern.compile("\\s*(\\w+)\\s*\\((.*)\\)\\s*", Pattern.DOTALL);

    /** For {@link java.sql.Connection#nativeSQL} and the server, once {@link #with} has filled in the NULLs. */
    final String text;
    private final int[] placeholders;

    private Sql(String text, List<Integer> placeholders) {
        this.text = text;
        this.placeholders = placeholders.stream().mapToInt(Integer::intValue).toArray();
    }

    int parameterCount() {
        return placeholders.length;
    }

    /** 4D takes no NULL parameters, so they are written into the statement. */
    String with(Object[] parameters) {
        StringBuilder result = null;
        int done = 0;
        for (int i = 0; i < placeholders.length; i++) {
            if (parameters[i] == Parameter.NULL) {
                if (result == null) {
                    result = new StringBuilder();
                }
                result.append(text, done, placeholders[i]).append("NULL");
                done = placeholders[i] + 1;
            }
        }
        return result == null ? text : result.append(text, done, text.length()).toString();
    }

    /** The first word in capitals; comments in front of it do not count. */
    String verb() {
        int i = 0;
        while (i < text.length() && (Character.isWhitespace(text.charAt(i)) || isComment(text, i))) {
            i = isComment(text, i) ? skip(text, i) : i + 1;
        }
        int end = i;
        while (end < text.length() && isWordPart(text.charAt(end))) {
            end++;
        }
        return text.substring(i, end).toUpperCase(Locale.ROOT);
    }

    /** Whether the word stands somewhere outside text, names and comments. */
    boolean contains(String word) {
        for (int i = 0; i < text.length();) {
            int next = skip(text, i);
            if (next == i) {
                int end = i;
                while (end < text.length() && isWordPart(text.charAt(end))) {
                    end++;
                }
                if (end - i == word.length() && text.regionMatches(true, i, word, 0, word.length())) {
                    return true;
                }
                next = Math.max(end, i + 1);
            }
            i = next;
        }
        return false;
    }

    /** Whether the statement could fail after it has changed some rows. */
    boolean changesSeveralRows() {
        switch (verb()) {
            case "UPDATE":
            case "DELETE":
                return true;
            case "INSERT":
                return contains("SELECT") || hasSeveralRows();
            default:
                return false;
        }
    }

    /** VALUES (...), (...): only there a comma stands outside of all parentheses. */
    private boolean hasSeveralRows() {
        int depth = 0;
        for (int i = 0; i < text.length();) {
            int next = skip(text, i);
            if (next == i) {
                char c = text.charAt(i);
                depth += c == '(' ? 1 : c == ')' ? -1 : 0;
                if (c == ',' && depth == 0) {
                    return true;
                }
                next++;
            }
            i = next;
        }
        return false;
    }

    static Sql of(String jdbc, boolean processEscapes) throws SQLException {
        if (jdbc == null) {
            throw Errors.of("42000", "The statement is null");
        }
        if (jdbc.indexOf('\0') >= 0) {
            throw Errors.of("42000", "The statement contains a NUL character");
        }
        String text = unwrap(translate(jdbc, processEscapes, true));
        List<Integer> placeholders = new ArrayList<>();
        for (int i = 0; i < text.length();) {
            int next = skip(text, i);
            if (next == i) {
                if (text.charAt(i) == '?') {
                    placeholders.add(i);
                }
                next++;
            }
            i = next;
        }
        return new Sql(text, placeholders);
    }

    private static boolean isWordPart(char c) {
        return Character.isLetterOrDigit(c) || c == '_';
    }

    private static boolean isComment(String sql, int i) {
        return sql.startsWith("--", i) || sql.startsWith("/*", i);
    }

    /** The end of the text, name or comment that starts here, or {@code i} if none does. */
    private static int skip(String sql, int i) {
        switch (sql.charAt(i)) {
            case '\'': return after(sql, "'", i + 1); /* a doubled quote simply starts another one */
            case '"': return after(sql, "\"", i + 1);
            case '[': return after(sql, "]", i + 1);
            case '-': return sql.startsWith("--", i) ? after(sql, "\n", i + 2) : i;
            case '/': return sql.startsWith("/*", i) ? after(sql, "*/", i + 2) : i;
            default: return i;
        }
    }

    private static int after(String sql, String end, int from) {
        int found = sql.indexOf(end, from);
        return found < 0 ? sql.length() : found + end.length();
    }

    private static String translate(String sql, boolean processEscapes, boolean outermost) throws SQLException {
        StringBuilder out = new StringBuilder(sql.length() + 16);
        boolean terminated = false;
        for (int i = 0; i < sql.length();) {
            char c = sql.charAt(i);
            int end = skip(sql, i);
            if (terminated && !Character.isWhitespace(c) && c != ';' && !isComment(sql, i)) {
                /* The server would run all of them, but answer for the last one only. */
                throw Errors.of("0A000", "4D SQL statements must be executed one at a time");
            }
            if (c == '"') {
                StringBuilder name = new StringBuilder();
                i = quotedName(sql, i, name);
                out.append('[').append(name).append(']');
            } else if (end > i) {
                if (!terminated) {
                    out.append(sql, i, end);
                }
                i = end;
            } else if (c == '{' && processEscapes) {
                int close = closingBrace(sql, i);
                escape(sql.substring(i + 1, close), out);
                i = close + 1;
            } else if (c == ';' && outermost) {
                terminated = true;
                i++;
            } else {
                if (!terminated) {
                    out.append(c);
                }
                i++;
            }
        }
        return out.toString();
    }

    private static int quotedName(String sql, int start, StringBuilder name) throws SQLException {
        int i = start + 1;
        while (i < sql.length()) {
            char c = sql.charAt(i++);
            if (c == '"') {
                if (i < sql.length() && sql.charAt(i) == '"') {
                    i++;
                } else {
                    if (name.length() == 0) {
                        break;
                    }
                    return i;
                }
            }
            if (c == ']') {
                throw Errors.of("42000", "4D has no way to write a name that contains ]");
            }
            name.append(c);
        }
        throw Errors.of("42000", "A quoted name is empty or not terminated");
    }

    private static int closingBrace(String sql, int start) throws SQLException {
        int depth = 0;
        for (int i = start; i < sql.length();) {
            int next = skip(sql, i);
            if (next == i) {
                char c = sql.charAt(i);
                depth += c == '{' ? 1 : c == '}' ? -1 : 0;
                if (depth == 0) {
                    return i;
                }
                next++;
            }
            i = next;
        }
        throw Errors.of("42000", "A JDBC escape is not terminated");
    }

    /** Writes what stands between the braces. */
    private static void escape(String inner, StringBuilder out) throws SQLException {
        int start = 0;
        while (start < inner.length() && Character.isWhitespace(inner.charAt(start))) {
            start++;
        }
        int end = start;
        while (end < inner.length() && isWordPart(inner.charAt(end))) {
            end++;
        }
        String argument = inner.substring(end);
        switch (inner.substring(start, end).toLowerCase(Locale.ROOT)) {
            case "d":
            case "ts": /* 4D knows these, and "oj" */
                out.append('{').append(inner).append('}');
                break;
            case "oj":
                out.append("{oj").append(translate(argument, true, false)).append('}');
                break;
            case "t": /* 4D would make it a date */
                out.append("CAST(").append(argument.trim()).append(" AS INTERVAL)");
                break;
            case "escape":
                out.append("ESCAPE ").append(argument.trim());
                break;
            case "limit":
                out.append("LIMIT ").append(translate(argument, true, false).trim());
                break;
            case "fn":
                function(translate(argument, true, false), out);
                break;
            case "call":
                throw Errors.of("0A000", "4D has no stored procedures; use {fn method() AS type} in a statement");
            default:
                throw Errors.of("42000", "Unknown JDBC escape {" + inner + "}");
        }
    }

    private static void function(String call, StringBuilder out) throws SQLException {
        Matcher matcher = FUNCTION.matcher(call);
        if (!matcher.matches()) {
            /* {fn method(...) AS type} calls a method of the 4D project. */
            out.append("{fn").append(call).append('}');
            return;
        }
        String name = matcher.group(1).toUpperCase(Locale.ROOT);
        String arguments = matcher.group(2);
        switch (name) {
            case "UCASE": name = "UPPER"; break;
            case "LCASE": name = "LOWER"; break;
            case "CHARACTER_LENGTH": name = "CHAR_LENGTH"; break;
            case "IFNULL": name = "COALESCE"; break;
            case "NOW": name = "CURRENT_TIMESTAMP"; break;
            case "CONVERT": {
                int comma = arguments.lastIndexOf(',');
                String type = comma < 0 ? "" : arguments.substring(comma + 1).trim().toUpperCase(Locale.ROOT);
                out.append("CAST(").append(comma < 0 ? arguments : arguments.substring(0, comma)).append(" AS ")
                        .append(typeName(type.startsWith("SQL_") ? type.substring(4) : type)).append(')');
                return;
            }
            default:
        }
        out.append(name).append('(').append(arguments).append(')');
    }

    private static String typeName(String jdbc) throws SQLException {
        switch (jdbc) {
            case "BIT":
            case "BOOLEAN": return "BOOLEAN";
            case "TINYINT":
            case "SMALLINT": return "SMALLINT";
            case "INTEGER": return "INT";
            case "BIGINT": return "INT64";
            case "REAL":
            case "FLOAT":
            case "DOUBLE":
            case "NUMERIC":
            case "DECIMAL": return "REAL";
            case "DATE":
            case "TIMESTAMP": return "TIMESTAMP";
            case "TIME": return "INTERVAL";
            case "CHAR":
            case "VARCHAR": return "VARCHAR";
            case "LONGVARCHAR":
            case "CLOB": return "TEXT";
            default: throw Errors.of("0A000", "{fn CONVERT} to " + jdbc + " is not supported");
        }
    }

    /** {@code SELECT * FROM (Q) alias} is Q. */
    private static String unwrap(String sql) {
        Matcher start = WRAPPED.matcher(sql);
        if (!start.lookingAt()) {
            return sql;
        }
        int depth = 1;
        for (int i = start.end(); i < sql.length();) {
            int next = skip(sql, i);
            if (next == i) {
                char c = sql.charAt(i);
                depth += c == '(' ? 1 : c == ')' ? -1 : 0;
                if (depth == 0) {
                    return WRAPPED_END.matcher(sql.substring(i + 1)).matches()
                            ? unwrap(sql.substring(start.end(), i)) : sql;
                }
                next++;
            }
            i = next;
        }
        return sql;
    }
}
