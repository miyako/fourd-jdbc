/*
 * Copyright (c) 2026 Keisuke Miyako
 * SPDX-License-Identifier: MIT
 */
package io.github.miyako.fourd.integration;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import io.github.miyako.fourd.TestServer;
import io.github.miyako.fourd.spark.FourdDialect;
import java.sql.Connection;
import java.sql.Date;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;
import org.apache.spark.sql.DataFrameReader;
import org.apache.spark.sql.Dataset;
import org.apache.spark.sql.Row;
import org.apache.spark.sql.SaveMode;
import org.apache.spark.sql.SparkSession;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledForJreRange;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.JRE;
import org.junit.jupiter.api.condition.OS;

/** One task at a time, so that the order of the requests is always the same. */
@EnabledForJreRange(max = JRE.JAVA_17)
@DisabledOnOs(value = OS.WINDOWS, disabledReason = "Spark needs winutils.exe there")
class SparkTest {
    private static SparkSession spark;

    @BeforeAll
    static void start() {
        FourdDialect.register();
        spark = SparkSession.builder().master("local[1]").appName("fourd-jdbc").config("spark.ui.enabled", "false")
                .config("spark.sql.shuffle.partitions", "1").config("spark.driver.host", "127.0.0.1")
                .config("spark.driver.bindAddress", "127.0.0.1").getOrCreate();
    }

    @AfterAll
    static void stop() {
        if (spark != null) {
            spark.stop();
        }
    }

    private static DataFrameReader reader(TestServer server) {
        return spark.read().format("jdbc").option("url", server.url()).option("user", "Designer").option("password", "");
    }

    @Test
    void read() throws Exception {
        try (TestServer server = TestServer.of("SparkTest/read")) {
            try (Connection c = DriverManager.getConnection(server.url(), "Designer", "");
                    Statement s = c.createStatement()) {
                s.execute("DROP TABLE IF EXISTS t_spark");
                s.execute("CREATE TABLE t_spark (id INT PRIMARY KEY, \"order\" VARCHAR(20), big INT64, amount REAL, "
                        + "flag BOOLEAN, born TIMESTAMP, span INTERVAL, raw BLOB)");
                s.execute("INSERT INTO t_spark (id, \"order\", big, amount, flag, born, span, raw) VALUES "
                        + "(1, 'it''s', 9007199254740993, 0.5, TRUE, '2024-02-29', '08:30:00', X'0102')");
                /* No literal has more than 24 hours. */
                try (PreparedStatement p = c.prepareStatement("UPDATE t_spark SET span = ? WHERE id = 1")) {
                    p.setObject(1, Duration.ofHours(30));
                    p.executeUpdate();
                }
                s.execute("INSERT INTO t_spark (id) VALUES (2), (3), (4)");
            }
            Dataset<Row> table = reader(server).option("dbtable", "t_spark").load();
            assertEquals("id:int,order:string,big:bigint,amount:double,flag:boolean,born:date,span:string,raw:binary",
                    Arrays.stream(table.schema().fields())
                            .map(f -> f.name().toLowerCase() + ":" + f.dataType().simpleString())
                            .collect(Collectors.joining(",")));
            Row row = table.filter("`order` = 'it\\'s' AND born = DATE '2024-02-29'")
                    .collectAsList().get(0);
            assertEquals(9007199254740993L, row.getLong(2));
            assertEquals(0.5, row.getDouble(3));
            assertEquals(Date.valueOf("2024-02-29"), row.getDate(5));
            assertEquals("30:00:00", row.getString(6));
            assertArrayEquals(new byte[] {1, 2}, (byte[]) row.get(7));
            assertNull(table.filter("id = 2").collectAsList().get(0).get(1));

            Dataset<Row> partitioned = reader(server).option("dbtable", "t_spark").option("partitionColumn", "id")
                    .option("lowerBound", "1").option("upperBound", "5").option("numPartitions", "2").load();
            assertEquals("[1, 2, 3, 4]", partitioned.select("id").collectAsList().stream().map(r -> r.getInt(0))
                    .collect(Collectors.toList()).toString());
            try (Connection c = DriverManager.getConnection(server.url(), "Designer", "")) {
                c.createStatement().execute("DROP TABLE t_spark");
            }
        }
    }

    @Test
    void write() throws Exception {
        try (TestServer server = TestServer.of("SparkTest/write")) {
            Dataset<Row> rows = spark.sql("SELECT 1 AS id, 'one' AS name, 1.5D AS amount, true AS flag, "
                    + "CAST(12.25 AS DECIMAL(10,2)) AS price, DATE '2024-02-29' AS born "
                    + "UNION ALL SELECT 2, NULL, NULL, NULL, NULL, NULL").coalesce(1);
            for (SaveMode mode : new SaveMode[] {SaveMode.Overwrite, SaveMode.Append}) {
                rows.write().format("jdbc").option("url", server.url()).option("user", "Designer").option("password", "")
                        .option("dbtable", "t_spark_out").mode(mode).save();
            }
            List<Row> back = reader(server).option("dbtable", "t_spark_out").load().collectAsList();
            assertEquals(4, back.size());
            assertEquals("[1,one,1.5,true,12.25,2024-02-29]", back.get(0).toString());
            assertEquals("[2,null,null,null,null,null]", back.get(1).toString());
            try (Connection c = DriverManager.getConnection(server.url(), "Designer", "")) {
                c.createStatement().execute("DROP TABLE t_spark_out");
            }
        }
    }
}
