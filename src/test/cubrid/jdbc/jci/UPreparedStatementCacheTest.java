/*
 * Copyright (c) 2016 CUBRID Corporation.
 *
 * Redistribution and use in source and binary forms, with or without modification,
 * are permitted provided that the following conditions are met:
 *
 * - Redistributions of source code must retain the above copyright notice,
 *   this list of conditions and the following disclaimer.
 *
 * - Redistributions in binary form must reproduce the above copyright notice,
 *   this list of conditions and the following disclaimer in the documentation
 *   and/or other materials provided with the distribution.
 *
 * - Neither the name of the <ORGANIZATION> nor the names of its contributors
 *   may be used to endorse or promote products derived from this software without
 *   specific prior written permission.
 *
 * THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS "AS IS" AND
 * ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE IMPLIED
 * WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE ARE DISCLAIMED.
 * IN NO EVENT SHALL THE COPYRIGHT OWNER OR CONTRIBUTORS BE LIABLE FOR ANY DIRECT,
 * INDIRECT, INCIDENTAL, SPECIAL, EXEMPLARY, OR CONSEQUENTIAL DAMAGES (INCLUDING,
 * BUT NOT LIMITED TO, PROCUREMENT OF SUBSTITUTE GOODS OR SERVICES; LOSS OF USE, DATA,
 * OR PROFITS; OR BUSINESS INTERRUPTION) HOWEVER CAUSED AND ON ANY THEORY OF LIABILITY,
 * WHETHER IN CONTRACT, STRICT LIABILITY, OR TORT (INCLUDING NEGLIGENCE OR OTHERWISE)
 * ARISING IN ANY WAY OUT OF THE USE OF THIS SOFTWARE, EVEN IF ADVISED OF THE POSSIBILITY
 * OF SUCH DAMAGE.
 *
 */

package cubrid.jdbc.jci;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import org.junit.Before;
import org.junit.Test;

/**
 * Which open statement the cache asks for its handle. Past READING_PER_SQL_MAX the statements of
 * one SQL hold no more handles: the one prepared first gives its handle though it still reads.
 */
public final class UPreparedStatementCacheTest {

    private static final String SQL = "SELECT a FROM t WHERE a > ?";

    private static final int MAX = UPreparedStatementCache.READING_PER_SQL_MAX;

    private StreamSocket socket;
    private UPreparedStatementCache cache;
    private List<String> asked;

    @Before
    public void connect() throws Exception {
        socket = new StreamSocket(UConnection.PROTOCOL_V13, 0);
        cache = new UPreparedStatementCache(2);
        asked = new ArrayList<String>();
    }

    @Test
    public void theStatementPreparedLastIsAskedFirst() throws Exception {
        UStatement lent = prepare();
        hold("1", lent, null);
        hold("2", null, null);

        assertSame(lent, cache.take(SQL, (byte) 0));
        assertEquals("[2, 1]", asked.toString());

        asked.clear();
        assertNull(cache.take(SQL, (byte) 0));
        assertEquals("the one that lent its handle holds none", "[2]", asked.toString());
    }

    @Test
    public void belowTheMaximumAStatementThatReadsKeepsItsHandle() throws Exception {
        for (int i = 1; i < MAX; i++) {
            hold(String.valueOf(i), null, prepare());
        }

        assertNull(cache.take(SQL, (byte) 0));
        assertEquals(MAX - 1, asked.size());
        assertFalse(asked.toString(), asked.toString().contains("close"));
    }

    @Test
    public void atTheMaximumTheStatementPreparedFirstGivesItsHandle() throws Exception {
        UStatement given = prepare();
        hold("1", null, given);
        for (int i = 2; i <= MAX; i++) {
            hold(String.valueOf(i), null, prepare());
        }

        assertSame(given, cache.take(SQL, (byte) 0));
        assertEquals(MAX + 1, asked.size());
        assertEquals("close 1", asked.get(MAX));

        asked.clear();
        assertNull(cache.take(SQL, (byte) 0));
        assertEquals(MAX - 1, asked.size());
        assertFalse(asked.toString(), asked.contains("1"));
    }

    @Test
    public void atTheMaximumTheFirstOneThatCanGivesItsHandle() throws Exception {
        UStatement given = prepare();
        hold("1", null, null);
        hold("2", null, given);
        for (int i = 3; i <= MAX; i++) {
            hold(String.valueOf(i), null, prepare());
        }

        assertSame(given, cache.take(SQL, (byte) 0));
        assertEquals("[close 1, close 2]", asked.subList(MAX, asked.size()).toString());
    }

    @Test
    public void statementsOfAnotherSqlDoNotCount() throws Exception {
        for (int i = 1; i < MAX; i++) {
            hold(String.valueOf(i), null, prepare());
        }
        cache.hold(holder("other", null, null), prepare("SELECT b FROM t WHERE b > ?"));

        assertNull(cache.take(SQL, (byte) 0));
        assertFalse(asked.toString(), asked.toString().contains("close"));
        assertFalse(asked.toString(), asked.contains("other"));
    }

    /* An open statement of SQL: it gives willing when asked, and forced when told to close. */
    private void hold(String name, UStatement willing, UStatement forced) throws Exception {
        cache.hold(holder(name, willing, forced), prepare());
    }

    private UPreparedStatementCache.Holder holder(
            final String name, final UStatement willing, final UStatement forced) {
        return new UPreparedStatementCache.Holder() {
            public UStatement lendHandle(boolean closeResult) {
                asked.add(closeResult ? "close " + name : name);
                return closeResult ? forced : willing;
            }
        };
    }

    private UStatement prepare() throws Exception {
        return prepare(SQL);
    }

    /* The PREPARE reply for a statement with one parameter and no columns. */
    private UStatement prepare(String sql) throws Exception {
        socket.replyNext(
                ByteBuffer.allocate(14)
                        .putInt(-1)
                        .put(CUBRIDCommandType.CUBRID_STMT_SELECT)
                        .putInt(1)
                        .put((byte) 0)
                        .putInt(0)
                        .array());
        return socket.prepare(sql, (byte) 0);
    }
}
