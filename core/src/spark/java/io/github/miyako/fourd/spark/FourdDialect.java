/*
 * Copyright (c) 2026 Keisuke Miyako
 * SPDX-License-Identifier: MIT
 */
package io.github.miyako.fourd.spark;

import java.sql.Types;
import java.util.Locale;
import org.apache.spark.sql.jdbc.JdbcDialect;
import org.apache.spark.sql.jdbc.JdbcDialects;
import org.apache.spark.sql.jdbc.JdbcType;
import org.apache.spark.sql.types.BinaryType$;
import org.apache.spark.sql.types.BooleanType$;
import org.apache.spark.sql.types.ByteType$;
import org.apache.spark.sql.types.DataType;
import org.apache.spark.sql.types.DateType$;
import org.apache.spark.sql.types.DecimalType;
import org.apache.spark.sql.types.DoubleType$;
import org.apache.spark.sql.types.FloatType$;
import org.apache.spark.sql.types.IntegerType$;
import org.apache.spark.sql.types.LongType$;
import org.apache.spark.sql.types.MetadataBuilder;
import org.apache.spark.sql.types.ShortType$;
import org.apache.spark.sql.types.StringType$;
import scala.Option;

/**
 * What Spark has to know about 4D. Call {@link #register} once in the driver program, before
 * {@code spark.read().format("jdbc")}.
 *
 * <p>4D cannot parse a query in the place of a table, so {@code dbtable} has to name a table or a view.
 */
public final class FourdDialect extends JdbcDialect {
    private static final long serialVersionUID = 1;

    /** For {@link JdbcDialects#registerDialect}. */
    public FourdDialect() {
    }

    /** Makes Spark use this dialect for URLs that start with {@code jdbc:fourd:}. */
    public static void register() {
        JdbcDialects.registerDialect(new FourdDialect());
    }

    @Override
    public boolean canHandle(String url) {
        return url.toLowerCase(Locale.ROOT).startsWith("jdbc:fourd:");
    }

    /** A 4D time may exceed 24 hours, and Spark would make it a point in time. */
    @Override
    public Option<DataType> getCatalystType(int sqlType, String typeName, int size, MetadataBuilder metadata) {
        return sqlType == Types.TIME ? Option.apply(StringType$.MODULE$) : Option.empty();
    }

    @Override
    public Option<JdbcType> getJDBCType(DataType type) {
        if (type == StringType$.MODULE$) {
            return type("TEXT", Types.LONGVARCHAR);
        }
        if (type == BooleanType$.MODULE$) {
            return type("BOOLEAN", Types.BOOLEAN);
        }
        if (type == ByteType$.MODULE$ || type == ShortType$.MODULE$) {
            return type("SMALLINT", Types.SMALLINT);
        }
        if (type == IntegerType$.MODULE$) {
            return type("INT", Types.INTEGER);
        }
        if (type == LongType$.MODULE$) {
            return type("INT64", Types.BIGINT);
        }
        if (type == FloatType$.MODULE$ || type == DoubleType$.MODULE$ || type instanceof DecimalType) {
            return type("REAL", Types.DOUBLE); /* 4D has no decimals */
        }
        if (type == DateType$.MODULE$) {
            return type("TIMESTAMP", Types.DATE);
        }
        if (type == BinaryType$.MODULE$) {
            return type("BLOB", Types.BLOB);
        }
        return Option.empty();
    }

    private static Option<JdbcType> type(String name, int number) {
        return Option.apply(new JdbcType(name, number));
    }

    @Override
    public String getTableExistsQuery(String table) {
        return "SELECT * FROM " + table + " LIMIT 0";
    }

    @Override
    public String getSchemaQuery(String table) {
        return getTableExistsQuery(table);
    }
}
