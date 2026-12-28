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

package cubrid.jdbc.driver;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import cubrid.jdbc.jci.CUBRIDCommandType;
import cubrid.jdbc.jci.StreamSocket;
import cubrid.jdbc.jci.UConnection;
import cubrid.jdbc.jci.UErrorCode;
import cubrid.jdbc.jci.UStatement;
import java.nio.ByteBuffer;
import java.sql.ResultSet;
import java.sql.SQLException;
import org.junit.Before;
import org.junit.Test;

/**
 * The statement cache holds the statements the application closed, not those in use. The broker of
 * this socket does not pool statements, so the end of a transaction frees their handles.
 */
public final class PreparedStatementCacheTest {

    private static final String SQL = "INSERT INTO t VALUES (?)";

    private static final int CACHE_SIZE = 2;

    private StreamSocket socket;
    private CUBRIDConnection conn;

    @Before
    public void connect() throws Exception {
        socket = new StreamSocket(UConnection.PROTOCOL_V13, 0);
        socket.cacheStatements(CACHE_SIZE);
        conn = new CUBRIDConnection(socket, "jdbc:cubrid:stream", "dba");
        /* a close in auto-commit ends the transaction, which here drops the idle statements */
        conn.setAutoCommit(false);
        socket.setAutoCommit(false);
    }

    @Test
    public void theNextPrepareGetsTheHandleWithoutBatchAndBoundValues() throws Exception {
        CUBRIDPreparedStatement first = prepare(SQL);
        UStatement handle = first.u_stmt;
        first.setInt(1, 1);
        first.addBatch();
        first.setInt(1, 9);
        first.close();

        CUBRIDPreparedStatement second = (CUBRIDPreparedStatement) conn.prepareStatement(SQL);

        assertSame(handle, second.u_stmt);
        assertFalse(handle.hasBatch());
        SQLException e = assertThrows(SQLException.class, () -> second.addBatch());
        assertEquals(UErrorCode.ER_NOT_BIND, e.getErrorCode());
    }

    @Test
    public void aClosedStatementDoesNotTouchTheNextUse() throws Exception {
        CUBRIDPreparedStatement first = prepare(SQL);
        first.close();
        CUBRIDPreparedStatement second = (CUBRIDPreparedStatement) conn.prepareStatement(SQL);
        second.setInt(1, 1);
        second.addBatch();

        first.close();

        assertTrue(first.isClosed());
        assertThrows(SQLException.class, () -> first.setInt(1, 2));
        assertFalse(second.isClosed());
        assertTrue(second.u_stmt.hasBatch());
    }

    @Test
    public void twoOpenStatementsOfTheSameSqlDoNotShareAHandle() throws Exception {
        CUBRIDPreparedStatement first = prepare(SQL);
        CUBRIDPreparedStatement second = prepare(SQL);
        UStatement firstHandle = first.u_stmt;
        assertNotSame(firstHandle, second.u_stmt);
        second.setInt(1, 1);
        second.addBatch();

        first.close();
        assertTrue(second.u_stmt.hasBatch());

        second.close();
        assertTrue(firstHandle.isClosed());
        assertEquals(1, conn.prepStmtCache.size());
    }

    @Test
    public void anUpdatableStatementDoesNotGetAReadOnlyHandle() throws Exception {
        CUBRIDPreparedStatement readOnly = prepare(SQL);
        UStatement handle = readOnly.u_stmt;
        readOnly.close();

        replyToPrepare();
        CUBRIDPreparedStatement updatable =
                (CUBRIDPreparedStatement)
                        conn.prepareStatement(
                                SQL, ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_UPDATABLE);

        assertNotSame(handle, updatable.u_stmt);
    }

    @Test
    public void theStatementClosedLongestAgoIsClosedOnTheCas() throws Exception {
        UStatement[] handles = new UStatement[CACHE_SIZE + 1];
        for (int i = 0; i < handles.length; i++) {
            CUBRIDPreparedStatement stmt = prepare(SQL + i);
            handles[i] = stmt.u_stmt;
            stmt.close();
        }

        assertTrue(handles[0].isClosed());
        assertFalse(handles[1].isClosed());
        assertEquals(1, socket.handlesToClose());
        assertEquals(CACHE_SIZE, conn.prepStmtCache.size());
        assertEquals(0, conn.statements.size());
    }

    @Test
    public void aRollbackDropsTheIdleStatements() throws Exception {
        CUBRIDPreparedStatement stmt = prepare(SQL);
        UStatement handle = stmt.u_stmt;
        stmt.close();

        conn.rollback();

        assertTrue(handle.isClosed());
        assertEquals(0, conn.prepStmtCache.size());
        assertEquals(0, socket.handlesToClose());
    }

    @Test
    public void aRollbackKeepsTheBatchOfAnOpenStatement() throws Exception {
        CUBRIDPreparedStatement stmt = prepare(SQL);
        stmt.setInt(1, 1);
        stmt.addBatch();

        conn.rollback();

        assertFalse(stmt.isClosed());
        assertTrue(stmt.u_stmt.hasBatch());

        stmt.close();
        assertEquals(0, conn.prepStmtCache.size());
    }

    @Test
    public void closingTheConnectionClosesTheIdleStatements() throws Exception {
        CUBRIDPreparedStatement stmt = prepare(SQL);
        UStatement handle = stmt.u_stmt;
        stmt.close();

        conn.closeConnection();

        assertTrue(handle.isClosed());
    }

    private CUBRIDPreparedStatement prepare(String sql) throws SQLException {
        replyToPrepare();
        return (CUBRIDPreparedStatement) conn.prepareStatement(sql);
    }

    /* The PREPARE reply for an INSERT with one parameter: no result cache, no columns. */
    private void replyToPrepare() {
        socket.replyNext(
                ByteBuffer.allocate(14)
                        .putInt(-1)
                        .put(CUBRIDCommandType.CUBRID_STMT_INSERT)
                        .putInt(1)
                        .put((byte) 0)
                        .putInt(0)
                        .array());
    }
}
