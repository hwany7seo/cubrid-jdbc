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
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import cubrid.jdbc.jci.CUBRIDCommandType;
import cubrid.jdbc.jci.StreamSocket;
import cubrid.jdbc.jci.UConnection;
import cubrid.jdbc.jci.UErrorCode;
import cubrid.jdbc.jci.UPreparedStatementCache;
import cubrid.jdbc.jci.UResCache;
import cubrid.jdbc.lb.LbTestAccess;
import cubrid.jdbc.lb.LbTestSettings;
import cubrid.jdbc.lb.statement.LBPreparedStatement;
import cubrid.jdbc.lb.statement.StatementTestAccess;
import java.nio.ByteBuffer;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import org.junit.Test;

/**
 * A prepared statement the statement cache holds stays open when the application closes it, and the
 * next prepare of its SQL gets it back without the batch and the bound values of its last use.
 */
public final class CachedPreparedStatementCloseTest {

    private static final String SQL = "INSERT INTO t VALUES (?)";

    @Test
    public void closeDropsTheBatch() throws Exception {
        CUBRIDPreparedStatement stmt = cachedStatement(newConnection());
        stmt.setInt(1, 1);
        stmt.addBatch();

        stmt.close();

        assertFalse(stmt.isClosed());
        assertEquals(0, stmt.executeBatch().length);
    }

    @Test
    public void closeDropsTheBoundValues() throws Exception {
        CUBRIDPreparedStatement stmt = cachedStatement(newConnection());
        stmt.setInt(1, 9);

        stmt.close();

        assertFalse(stmt.isClosed());
        SQLException e = assertThrows(SQLException.class, () -> stmt.addBatch());
        assertEquals(UErrorCode.ER_NOT_BIND, e.getErrorCode());
    }

    /** No PREPARE reply waits on the socket for the second prepare: the cache answers it. */
    @Test
    public void theNextPrepareGetsTheStatementWithoutTheBatchAndTheBoundValues() throws Exception {
        CUBRIDConnection conn = newCachingConnection();
        CUBRIDPreparedStatement first = prepare(conn);
        first.setInt(1, 1);
        first.addBatch();
        first.setInt(1, 9);
        first.close();

        PreparedStatement second = conn.prepareStatement(SQL);

        assertSame(first, second);
        assertEquals(0, second.executeBatch().length);
        SQLException e = assertThrows(SQLException.class, () -> second.addBatch());
        assertEquals(UErrorCode.ER_NOT_BIND, e.getErrorCode());
    }

    /** The result set the application closes after the statement still frees its cache entry. */
    @Test
    public void aResultSetClosedAfterTheStatementFreesItsResultCacheEntry() throws Exception {
        CUBRIDConnection conn = newCachingConnection();
        conn.setAutoCommit(false);
        ((StreamSocket) conn.u_con).setAutoCommit(false);
        ((StreamSocket) conn.u_con).replyNext(prepared(CUBRIDCommandType.CUBRID_STMT_SELECT, 0));
        CUBRIDPreparedStatement stmt =
                (CUBRIDPreparedStatement) conn.prepareStatement("SELECT 1 FROM t WHERE a = ?");
        stmt.setInt(1, 7);
        ((StreamSocket) conn.u_con).replyNext(executedSelectWithNoRow());
        ResultSet rs = stmt.executeQuery();
        UResCache entry = stmt.u_stmt.getResCache();
        assertFalse(StreamSocket.canExpire(entry));

        stmt.close();
        rs.close();

        assertFalse(stmt.isClosed());
        assertTrue(StreamSocket.canExpire(entry));
    }

    /** The broker of this socket does not pool statements, so a commit closes them. */
    @Test
    public void commitKeepsTheBatchOfAStatementStillOpen() throws Exception {
        CUBRIDConnection conn = newCachingConnection();
        ((StreamSocket) conn.u_con).replyNext(prepared(CUBRIDCommandType.CUBRID_STMT_INSERT, -1));
        CUBRIDPreparedStatement stmt =
                (CUBRIDPreparedStatement)
                        conn.prepareStatement(
                                SQL,
                                ResultSet.TYPE_FORWARD_ONLY,
                                ResultSet.CONCUR_READ_ONLY,
                                ResultSet.CLOSE_CURSORS_AT_COMMIT);
        stmt.setInt(1, 1);
        stmt.addBatch();
        stmt.setInt(1, 2);

        conn.commit();

        assertFalse(stmt.isClosed());
        assertTrue(stmt.u_stmt.hasBatch());
        stmt.addBatch();

        stmt.close();
        assertFalse(stmt.u_stmt.hasBatch());
    }

    @Test
    public void commitStillClosesAStatementThatIsNotCached() throws Exception {
        CUBRIDConnection conn = newConnection();
        ((StreamSocket) conn.u_con).replyNext(prepared(CUBRIDCommandType.CUBRID_STMT_INSERT, -1));
        PreparedStatement stmt =
                conn.prepareStatement(
                        SQL,
                        ResultSet.TYPE_FORWARD_ONLY,
                        ResultSet.CONCUR_READ_ONLY,
                        ResultSet.CLOSE_CURSORS_AT_COMMIT);

        conn.commit();

        assertTrue(stmt.isClosed());
    }

    /** The broker of this socket does not pool statements, so a rollback closes them. */
    @Test
    public void rollbackKeepsTheBatchOfAStatementStillOpen() throws Exception {
        CUBRIDConnection conn = newConnection();
        CUBRIDPreparedStatement stmt = cachedStatement(conn);
        stmt.setInt(1, 1);
        stmt.addBatch();
        stmt.setInt(1, 2);

        conn.rollback();

        assertFalse(stmt.isClosed());
        assertTrue(stmt.u_stmt.hasBatch());
        stmt.addBatch();

        stmt.close();
        assertFalse(stmt.u_stmt.hasBatch());
    }

    @Test
    public void rollbackStillClosesAStatementThatIsNotCached() throws Exception {
        CUBRIDConnection conn = newConnection();
        CUBRIDPreparedStatement stmt = cachedStatement(conn);
        conn.prepStmtCache.clear();

        conn.rollback();

        assertTrue(stmt.isClosed());
    }

    /** The cache dropped the statement while it was open and now holds another of the same SQL. */
    @Test
    public void closeClosesAStatementAnotherOneReplacedInTheCache() throws Exception {
        CUBRIDConnection conn = newConnection();
        CUBRIDPreparedStatement stmt = cachedStatement(conn);
        CUBRIDPreparedStatement other = prepare(conn);
        conn.prepStmtCache.put(SQL, other);
        other.setInt(1, 1);
        other.addBatch();

        stmt.close();

        assertTrue(stmt.isClosed());
        assertFalse(other.isClosed());
        assertTrue(other.u_stmt.hasBatch());
    }

    @Test
    public void loadBalanceCloseClosesAStatementAnotherOneReplacedInTheCache() throws Exception {
        CUBRIDConnection conn = LbTestAccess.newLoadBalanceConnection(LbTestSettings.defaults());
        PreparedStatement stmt = conn.prepareStatement(SQL);
        PreparedStatement other = conn.prepareStatement(SQL);
        conn.prepStmtCache = new UPreparedStatementCache<String, PreparedStatement>(10);
        conn.prepStmtCache.put(SQL, other);
        other.setInt(1, 9);

        stmt.close();

        assertTrue(stmt.isClosed());
        assertFalse(other.isClosed());
        assertEquals(1, StatementTestAccess.boundParameters((LBPreparedStatement) other));
    }

    @Test
    public void loadBalanceCloseDropsTheBatchAndTheBoundValues() throws Exception {
        CUBRIDConnection conn = LbTestAccess.newLoadBalanceConnection(LbTestSettings.defaults());
        PreparedStatement stmt = conn.prepareStatement(SQL);
        conn.prepStmtCache = new UPreparedStatementCache<String, PreparedStatement>(10);
        conn.prepStmtCache.put(SQL, stmt);
        stmt.setInt(1, 1);
        stmt.addBatch();
        stmt.setInt(1, 9);

        stmt.close();

        assertFalse(stmt.isClosed());
        assertEquals(0, stmt.executeBatch().length);
        assertEquals(0, StatementTestAccess.boundParameters((LBPreparedStatement) stmt));
    }

    private static CUBRIDConnection newConnection() throws Exception {
        StreamSocket socket = new StreamSocket(UConnection.PROTOCOL_V13, 0);
        return new CUBRIDConnection(socket, "jdbc:cubrid:stream", "dba");
    }

    private static CUBRIDPreparedStatement cachedStatement(CUBRIDConnection conn)
            throws SQLException {
        CUBRIDPreparedStatement stmt = prepare(conn);
        conn.prepStmtCache = new UPreparedStatementCache<String, PreparedStatement>(10);
        conn.prepStmtCache.put(SQL, stmt);
        return stmt;
    }

    private static CUBRIDPreparedStatement prepare(CUBRIDConnection conn) throws SQLException {
        ((StreamSocket) conn.u_con).replyNext(prepared(CUBRIDCommandType.CUBRID_STMT_INSERT, -1));
        return (CUBRIDPreparedStatement) conn.prepareStatement(SQL);
    }

    /** As usePreparedStmtCache=true: prepareStatement() itself puts the statement in the cache. */
    private static CUBRIDConnection newCachingConnection() throws Exception {
        StreamSocket socket = new StreamSocket(UConnection.PROTOCOL_V13, 0);
        socket.cacheStatements(10);
        return new CUBRIDConnection(socket, "jdbc:cubrid:stream", "dba");
    }

    /**
     * The PREPARE reply for a statement with one parameter and no columns.
     *
     * @param resultCacheLifetime -1 when the server does not let the driver cache the result
     */
    private static byte[] prepared(byte statementType, int resultCacheLifetime) {
        return ByteBuffer.allocate(14)
                .putInt(resultCacheLifetime)
                .put(statementType)
                .putInt(1)
                .put((byte) 0)
                .putInt(0)
                .array();
    }

    /** The EXECUTE reply for a SELECT of no row, its result cached by the server at time 1. */
    private static byte[] executedSelectWithNoRow() {
        return ByteBuffer.allocate(31)
                .put((byte) 0) /* the driver's copy of the result is not reusable */
                .putInt(1)
                .put(CUBRIDCommandType.CUBRID_STMT_SELECT)
                .putInt(0)
                .putLong(0) /* no OID */
                .putInt(1)
                .putInt(0)
                .put((byte) 0) /* no column info */
                .putInt(0)
                .array();
    }
}
