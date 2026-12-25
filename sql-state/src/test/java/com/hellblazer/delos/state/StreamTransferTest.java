/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.state;

import com.google.protobuf.ByteString;
import deterministic.org.h2.engine.SessionLocal;
import deterministic.org.h2.jdbc.JdbcConnection;
import deterministic.org.h2.value.*;
import deterministic.org.h2.value.lob.LobDataDatabase;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.StringReader;
import java.util.List;
import java.util.Properties;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The values of a transaction are read by every replica, whatever the sender claims about them
 *
 * @author hal.hildebrand
 */
public class StreamTransferTest {
    // the types of values on the wire
    private static final int ARRAY     = 17;
    private static final int BLOB      = 15;
    private static final int CLOB      = 16;
    private static final int INTEGER   = 4;
    private static final int ROW       = 27;
    private static final int VARBINARY = 12;
    private static final int VARCHAR   = 13;

    @Test
    public void lengthsBeyondTheInputAreRefused() throws Exception {
        for (int length : new int[] { Integer.MAX_VALUE, Integer.MAX_VALUE - 8, 1_000_000, 1, -2, Integer.MIN_VALUE }) {
            refused(ints(length));
            for (int type : new int[] { VARBINARY, VARCHAR, ROW }) {
                refused(ints(1, type, length));
            }
        }
        for (long length : new long[] { 0xFFFFFFFF7FFFFFFFL, 0x300000007FFFFFFFL, Long.MIN_VALUE, Long.MAX_VALUE,
                                        Integer.MAX_VALUE, 1, -2 }) {
            for (int type : new int[] { BLOB, CLOB }) {
                refused(ints(1, type, (int) (length >> 32), (int) length));
            }
        }
        // a negative length of an array is of an older version, and a string follows
        refused(ints(1, ARRAY, Integer.MAX_VALUE));
        refused(ints(1, ARRAY, ~Integer.MAX_VALUE, 0));
        // one more than there are
        refused(ints(3, INTEGER, 1, INTEGER, 2));
    }

    @Test
    public void nestingIsLimited() throws Exception {
        assertEquals(1, read(nested(10, ARRAY)).length);
        assertEquals(1, read(nested(10, ROW)).length);
        refused(nested(100_000, ARRAY));
        refused(nested(100_000, ROW));
    }

    @Test
    public void valuesInSeveralBuffersAreRead() throws Exception {
        var values = new Value[] { ValueVarchar.get("a string of some length"), ValueInteger.get(7),
                                   ValueVarbinary.get(new byte[300]),
                                   ValueArray.get(new Value[] { ValueInteger.get(1), ValueInteger.get(2) }, null) };
        var whole = new StreamTransfer(null).write(java.util.Arrays.asList(values));
        assertArrayEquals(values, read(whole));
        for (int i = 1; i < whole.size(); i++) {
            var rope = ByteString.copyFrom(whole.substring(0, i).toByteArray())
                                 .concat(ByteString.copyFrom(whole.substring(i).toByteArray()));
            assertArrayEquals(values, read(rope), "split at: " + i);
        }
    }

    /** A large object which the sender holds in its database is sent as its content: no one else has that database */
    @Test
    public void largeObjectsAreSentByContent() throws Exception {
        var bytes = new byte[10_000];
        for (int i = 0; i < bytes.length; i++) {
            bytes[i] = (byte) i;
        }
        var chars = "a character large object. ".repeat(500);
        try (var sender = database(); var receiver = database()) {
            // as a Mutator converts the arguments of a transaction
            var blob = ValueToObjectConverter.objectToValue(session(sender), new ByteArrayInputStream(bytes),
                                                            Value.UNKNOWN);
            var clob = ValueToObjectConverter.objectToValue(session(sender), new StringReader(chars), Value.UNKNOWN);
            assertInstanceOf(LobDataDatabase.class, ((ValueLob) blob).getLobData());
            assertInstanceOf(LobDataDatabase.class, ((ValueLob) clob).getLobData());

            var sent = new StreamTransfer(session(sender)).write(List.of(blob, clob));
            var read = new StreamTransfer(session(receiver)).read(sent);

            assertArrayEquals(bytes, read[0].getBytes());
            assertEquals(chars, read[1].getString());
        }
    }

    /** An id in the sender's claim would name whatever the reading member has under that id */
    @Test
    public void referencesToLargeObjectsAreRefused() throws Exception {
        try (var receiver = database()) {
            var transfer = new StreamTransfer(session(receiver));
            for (int type : new int[] { BLOB, CLOB }) {
                var bytes = new ByteArrayOutputStream();
                var out = new DataOutputStream(bytes);
                out.writeInt(1); // one value
                out.writeInt(type);
                out.writeLong(-1); // a reference
                out.writeInt(1); // table
                out.writeLong(1); // id
                out.writeInt(32);
                out.write(new byte[32]);
                out.writeLong(10); // lengths
                out.writeLong(10);
                var reference = ByteString.copyFrom(bytes.toByteArray());
                assertThrows(IllegalStateException.class, () -> transfer.read(reference));
            }
        }
    }

    private static JdbcConnection database() throws Exception {
        return new JdbcConnection("jdbc:h2:mem:transfer-" + UUID.randomUUID(), new Properties(), "", "", false);
    }

    private static SessionLocal session(JdbcConnection connection) {
        return (SessionLocal) connection.getSession();
    }

    private static ByteString ints(int... values) throws IOException {
        var bytes = new ByteArrayOutputStream();
        var out = new DataOutputStream(bytes);
        for (int value : values) {
            out.writeInt(value);
        }
        return ByteString.copyFrom(bytes.toByteArray());
    }

    private static ByteString nested(int depth, int type) throws IOException {
        var values = new int[1 + 2 * depth + 2];
        values[0] = 1;
        for (int i = 0; i < depth; i++) {
            values[1 + 2 * i] = type;
            values[2 + 2 * i] = 1;
        }
        values[1 + 2 * depth] = INTEGER;
        values[2 + 2 * depth] = 1;
        return ints(values);
    }

    private static Value[] read(ByteString values) {
        return new StreamTransfer(null).read(values);
    }

    private static void refused(ByteString values) {
        assertThrows(IllegalStateException.class, () -> read(values));
    }
}
