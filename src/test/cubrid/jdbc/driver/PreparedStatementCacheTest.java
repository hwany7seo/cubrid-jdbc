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
 * Each prepare gets a statement of its own. The statement cache gives it the handle of a statement
 * the application closed, or of an open one that reads nothing more from the CAS. The broker of
 * this socket does not pool statements, so the end of a transaction frees the handles.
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
    public void aPrepareTakesTheHandleOfAnOpenStatementThatNeedsItNoMore() throws Exception {
        CUBRIDPreparedStatement first = prepare(SQL);
        first.setInt(1, 1);
        first.addBatch();
        first.setInt(1, 9);
        int handle = first.u_stmt.getServerHandle();
        int sent = socket.sent().length;

        CUBRIDPreparedStatement second = (CUBRIDPreparedStatement) conn.prepareStatement(SQL);

        assertEquals("no PREPARE", sent, socket.sent().length);
        assertNotSame(first.u_stmt, second.u_stmt);
        assertEquals(handle, second.u_stmt.getServerHandle());
        assertTrue(second.u_stmt.hasHandle());
        assertFalse(second.u_stmt.hasBatch());
        SQLException e = assertThrows(SQLException.class, () -> second.addBatch());
        assertEquals(UErrorCode.ER_NOT_BIND, e.getErrorCode());

        assertFalse(first.isClosed());
        assertFalse(first.u_stmt.hasHandle());
        assertTrue(first.u_stmt.hasBatch());
        first.addBatch();
        assertFalse(conn.statements.contains(first));
        assertTrue(conn.statements.contains(second));
    }

    @Test
    public void aStatementThatLentItsHandleClosesNothingOnTheCas() throws Exception {
        CUBRIDPreparedStatement first = prepare(SQL);
        CUBRIDPreparedStatement second = (CUBRIDPreparedStatement) conn.prepareStatement(SQL);
        second.setInt(1, 1);
        second.addBatch();

        first.close();
        first.close();

        assertTrue(first.isClosed());
        assertEquals(0, socket.handlesToClose());
        assertEquals(0, conn.prepStmtCache.size());
        assertTrue(second.u_stmt.hasHandle());
        assertTrue(second.u_stmt.hasBatch());

        second.close();
        assertEquals(1, conn.prepStmtCache.size());
    }

    @Test
    public void aStatementThatLentItsHandleExecutesOverAnIdleOne() throws Exception {
        CUBRIDPreparedStatement first = prepare(SQL);
        first.setInt(1, 1);
        first.addBatch();
        CUBRIDPreparedStatement second = (CUBRIDPreparedStatement) conn.prepareStatement(SQL);
        int handle = second.u_stmt.getServerHandle();
        second.close();
        assertEquals(1, conn.prepStmtCache.size());

        replyToBatch(1);
        int[] counts = first.executeBatch();

        assertEquals(1, counts.length);
        assertEquals(handle, first.u_stmt.getServerHandle());
        assertTrue(first.u_stmt.hasHandle());
        assertEquals(0, conn.prepStmtCache.size());
        assertTrue(conn.statements.contains(first));
    }

    @Test
    public void aStatementThatLentItsHandleTakesItBackFromAnOpenOne() throws Exception {
        CUBRIDPreparedStatement first = prepare(SQL);
        first.setInt(1, 1);
        first.addBatch();
        CUBRIDPreparedStatement second = (CUBRIDPreparedStatement) conn.prepareStatement(SQL);
        second.setInt(1, 2);
        second.addBatch();

        replyToBatch(1);
        assertEquals(1, first.executeBatch().length);

        assertTrue(first.u_stmt.hasHandle());
        assertFalse(second.u_stmt.hasHandle());
        assertTrue(second.u_stmt.hasBatch());
    }

    @Test
    public void aStatementThatLentItsHandlePreparesIfNoOtherGivesOne() throws Exception {
        CUBRIDPreparedStatement first = prepare(SQL);
        first.setInt(1, 1);
        first.addBatch();
        CUBRIDPreparedStatement second = (CUBRIDPreparedStatement) conn.prepareStatement(SQL);
        /* the plan of its query is read through the handle, so it keeps it */
        second.setQueryInfo(true);

        socket.replyNext(prepareReply());
        socket.thenReply(batchReply(1));
        assertEquals(1, first.executeBatch().length);

        assertTrue(first.u_stmt.hasHandle());
        assertTrue(second.u_stmt.hasHandle());
    }

    @Test
    public void twoStatementsThatBothNeedTheCasHaveAHandleEach() throws Exception {
        CUBRIDPreparedStatement first = prepare(SQL);
        first.setQueryInfo(true);
        CUBRIDPreparedStatement second = prepare(SQL);
        assertTrue(first.u_stmt.hasHandle());
        assertTrue(second.u_stmt.hasHandle());
        assertNotSame(first.u_stmt, second.u_stmt);

        first.close();
        second.close();
        assertEquals(2, conn.prepStmtCache.size());

        int sent = socket.sent().length;
        CUBRIDPreparedStatement third = (CUBRIDPreparedStatement) conn.prepareStatement(SQL);
        third.setQueryInfo(true);
        conn.prepareStatement(SQL);
        assertEquals("no PREPARE", sent, socket.sent().length);
        assertEquals(0, conn.prepStmtCache.size());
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
        /* the CAS freed the handle: the connection has nothing of the statement to close */
        assertFalse(stmt.u_stmt.hasHandle());
        assertEquals(0, conn.statements.size());

        stmt.close();
        assertEquals(0, conn.prepStmtCache.size());
        assertEquals(0, socket.handlesToClose());
    }

    @Test
    public void aStatementPreparesAgainAfterARollbackFreedItsHandle() throws Exception {
        CUBRIDPreparedStatement stmt = prepare(SQL);
        stmt.setInt(1, 1);
        stmt.addBatch();
        conn.rollback();

        socket.replyNext(prepareReply());
        socket.thenReply(batchReply(1));
        assertEquals(1, stmt.executeBatch().length);

        assertTrue(stmt.u_stmt.hasHandle());
        assertTrue(conn.statements.contains(stmt));
    }

    @Test
    public void aRollbackLeavesNoHandleToLend() throws Exception {
        CUBRIDPreparedStatement first = prepare(SQL);
        conn.rollback();

        CUBRIDPreparedStatement second = prepare(SQL);

        assertTrue(second.u_stmt.hasHandle());
        assertFalse(first.u_stmt.hasHandle());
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

    private void replyToPrepare() {
        socket.replyNext(prepareReply());
    }

    private void replyToBatch(int rows) {
        socket.replyNext(batchReply(rows));
    }

    /* The PREPARE reply for an INSERT with one parameter: no result cache, no columns. */
    private static byte[] prepareReply() {
        return ByteBuffer.allocate(14)
                .putInt(-1)
                .put(CUBRIDCommandType.CUBRID_STMT_INSERT)
                .putInt(1)
                .put((byte) 0)
                .putInt(0)
                .array();
    }

    /* The EXECUTE_BATCH reply: each row inserted one, then the shard id. */
    private static byte[] batchReply(int rows) {
        ByteBuffer reply = ByteBuffer.allocate(4 + rows * 12 + 4).putInt(rows);
        for (int i = 0; i < rows; i++) {
            reply.putInt(1).putInt(0).putShort((short) 0).putShort((short) 0);
        }
        return reply.putInt(0).array();
    }
}
