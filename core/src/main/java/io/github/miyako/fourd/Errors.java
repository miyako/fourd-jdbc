/*
 * Copyright (c) 2026 Keisuke Miyako
 * SPDX-License-Identifier: MIT
 */
package io.github.miyako.fourd;

import java.sql.SQLDataException;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.SQLIntegrityConstraintViolationException;
import java.sql.SQLInvalidAuthorizationSpecException;
import java.sql.SQLNonTransientConnectionException;
import java.sql.SQLNonTransientException;
import java.sql.SQLSyntaxErrorException;
import java.sql.SQLTimeoutException;
import java.sql.SQLTransactionRollbackException;
import java.sql.SQLTransientException;

/** Turns SQLSTATEs into the exception classes of JDBC, and 4D's numbers into SQLSTATEs. */
final class Errors {
    private Errors() {
    }

    static SQLException of(String state, String message) {
        return of(state, 0, message);
    }

    static SQLException of(String state, int code, String message) {
        switch (state.substring(0, 2)) {
            case "08":
                return new SQLNonTransientConnectionException(message, state, code);
            case "0A":
                return new SQLFeatureNotSupportedException(message, state, code);
            case "07":
            case "42":
                return new SQLSyntaxErrorException(message, state, code);
            case "22":
                return new SQLDataException(message, state, code);
            case "23":
                return new SQLIntegrityConstraintViolationException(message, state, code);
            case "25":
                return new SQLNonTransientException(message, state, code);
            case "28":
                return new SQLInvalidAuthorizationSpecException(message, state, code);
            case "40":
                return new SQLTransactionRollbackException(message, state, code);
            case "55":
                return new SQLTransientException(message, state, code);
            default:
                return state.equals("HYT00") || state.equals("HYT01")
                        ? new SQLTimeoutException(message, state, code) : new SQLException(message, state, code);
        }
    }

    static SQLException unsupported(String what) {
        return of("0A000", what + " is not supported by the 4D driver");
    }

    static SQLException closed(String what) {
        return of(what.equals("connection") ? "08003" : "HY010", "The " + what + " is closed");
    }

    static SQLException data(String message) {
        return of("22000", message);
    }

    /**
     * Most of the server's texts are "Failed to execute statement."; the number is what tells them apart.
     */
    static SQLException server(long number, String text) {
        int code = (int) number;
        String state;
        String detail;
        switch (code) {
            case 1101: state = "42S02"; detail = "no such table"; break;
            case 1102: state = "42S22"; detail = "no such column"; break;
            case 1103: state = "42000"; detail = "table is not in the FROM clause"; break;
            case 1104: state = "42000"; detail = "ambiguous column name"; break;
            case 1105: state = "42000"; detail = "ambiguous table alias"; break;
            case 1108: state = "42804"; detail = "incompatible types; 4D does not convert between text and numbers"; break;
            case 1110: state = "07002"; detail = "wrong number of parameters"; break;
            case 1111: state = "42804"; detail = "incompatible parameter type"; break;
            case 1112: state = "42000"; detail = "unknown function"; break;
            case 1113: state = "22012"; detail = "division by zero"; break;
            case 1124: state = "42804"; detail = "values of different types in one predicate"; break;
            case 1118:
            case 1129: state = "42000"; detail = "column is neither grouped nor aggregated"; break;
            case 1132: state = "42000"; detail = "number of values does not match number of columns"; break;
            case 1134: state = "23502"; detail = "column does not allow NULL"; break;
            case 1136: state = "42S01"; detail = "table already exists"; break;
            case 1167:
            case 1208: state = "55006"; detail = "the structure is locked by another process"; break;
            case 1203: state = "0A000"; detail = "not implemented by 4D"; break;
            case 1209: state = "55006"; detail = "the table is in use"; break;
            case 1214: state = "22003"; detail = "value out of range"; break;
            case 1220: state = "58030"; detail = "a record cannot be loaded"; break;
            case 1221: state = "55006"; detail = "a record is locked by another process or transaction"; break;
            case 1248: state = "23000"; detail = "duplicate value, NULL in a mandatory column, or broken reference"; break;
            case 1301: state = "42000"; detail = "syntax error, or a reserved word that needs quotes"; break;
            case 1501:
            case 1503:
            case 1505: state = "22007"; detail = "text is not a date or time"; break;
            case 1605: state = "42000"; detail = "unexpected character"; break;
            default: state = code >= 1100 && code < 1200 || code >= 1300 && code < 1500 ? "42000" : "HY000"; detail = null;
        }
        return of(state, code, "4D error " + number + ": " + text + (detail == null ? "" : " (" + detail + ")"));
    }
}
