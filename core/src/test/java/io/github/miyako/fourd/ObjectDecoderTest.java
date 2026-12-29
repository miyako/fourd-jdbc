/*
 * Copyright (c) 2026 Keisuke Miyako
 * SPDX-License-Identifier: MIT
 */
package io.github.miyako.fourd;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.Random;
import org.junit.jupiter.api.Test;

class ObjectDecoderTest {
    private static byte[] bytes(int... values) {
        byte[] bytes = new byte[values.length];
        for (int i = 0; i < values.length; i++) {
            bytes[i] = (byte) values[i];
        }
        return bytes;
    }

    @Test
    void values() throws Exception {
        assertEquals("{}", ObjectDecoder.toJson(bytes(5, 0xFF, 0xFF)));
        assertEquals("{\"a\":true}", ObjectDecoder.toJson(bytes(5, 1, 0, 'a', 0, 2, 0xFF, 0xFF)));
        assertEquals("[null,false]", ObjectDecoder.toJson(bytes(6, 2, 0, 0, 0, 0, 1)));
    }

    /** Damaged data must end in an SQLException, whatever it is. */
    @Test
    void damagedData() {
        byte[] good = ByteBuffer.allocate(40).order(ByteOrder.LITTLE_ENDIAN).put((byte) 5).putShort((short) 1)
                .putChar('a').put((byte) 6).putInt(2).put((byte) 3).putInt(2).putChar('x').putChar('y')
                .put((byte) 4).putDouble(1.5).putShort((short) -1).array();
        Random random = new Random(1);
        for (int i = 0; i < 200_000; i++) {
            byte[] bad = Arrays.copyOf(good, random.nextInt(good.length + 1));
            for (int n = random.nextInt(4); n-- > 0 && bad.length > 0;) {
                bad[random.nextInt(bad.length)] = (byte) random.nextInt(256);
            }
            try {
                ObjectDecoder.toJson(bad);
            } catch (SQLException e) {
                assertEquals("22", e.getSQLState().substring(0, 2));
            }
        }
        byte[] deep = new byte[100_000];
        for (int i = 0; i + 5 <= deep.length; i += 5) {
            deep[i] = 6;
            deep[i + 1] = 1;
        }
        assertThrows(SQLException.class, () -> ObjectDecoder.toJson(deep));
    }
}
