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
import cubrid.jdbc.jci.UPreparedStatementCache;
import cubrid.jdbc.jci.UResCache;
import cubrid.jdbc.lb.LbTestAccess;
import cubrid.jdbc.lb.LbTestSettings;
import cubrid.jdbc.lb.statement.LBPreparedStatement;
import cubrid.jdbc.lb.statement.StatementTestAccess;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.ByteBuffer;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import org.junit.Test;

/**
 * The statement cache gives one statement to every prepare of its SQL, and each prepare its own
 * object to close. The statement stays open when its prepares closed it, and the next prepare of
 * its SQL gets it without the batch and the bound values of its last use.
 */
public final class CachedPreparedStatementCloseTest {

    private static final String SQL = "INSERT INTO t VALUES (?)";

    /** No PREPARE reply waits on the socket for the second prepare: the cache answers it. */
    @Test
    public void theNextPrepareGetsTheStatementWithoutTheBatchAndTheBoundValues() throws Exception {
        CUBRIDConnection conn = newConnection();
        PreparedStatement first = prepare(conn);
        first.setInt(1, 1);
        first.addBatch();
        first.setInt(1, 9);
        first.close();

        PreparedStatement second = conn.prepareStatement(SQL);

        assertNotSame(first, second);
        assertFalse(cached(conn).isClosed());
        assertEquals(0, second.executeBatch().length);
        SQLException e = assertThrows(SQLException.class, () -> second.addBatch());
        assertEquals(UErrorCode.ER_NOT_BIND, e.getErrorCode());
    }

    @Test
    public void aClosedStatementIsClosedThoughTheCacheKeepsItsStatement() throws Exception {
        CUBRIDConnection conn = newConnection();
        PreparedStatement stmt = prepare(conn);

        stmt.close();

        assertTrue(stmt.isClosed());
        assertFalse(cached(conn).isClosed());
        SQLException e = assertThrows(SQLException.class, () -> stmt.setInt(1, 1));
        assertEquals(CUBRIDJDBCErrorCode.prepared_statement_closed, e.getErrorCode());
    }

    /** The first prepare still has its reference, and closes it once more. */
    @Test
    public void aSecondCloseLeavesTheBatchOfTheNextPrepare() throws Exception {
        CUBRIDConnection conn = newConnection();
        PreparedStatement first = prepare(conn);
        first.close();
        PreparedStatement second = conn.prepareStatement(SQL);
        second.setInt(1, 1);
        second.addBatch();
        second.setInt(1, 2);

        first.close();

        assertTrue(cached(conn).u_stmt.hasBatch());
        second.addBatch();
    }

    @Test
    public void aStatementTwoPreparesHaveOpenIsClearedWhenBothClosedIt() throws Exception {
        CUBRIDConnection conn = newConnection();
        PreparedStatement first = prepare(conn);
        PreparedStatement second = conn.prepareStatement(SQL);
        second.setInt(1, 1);
        second.addBatch();

        first.close();
        first.close();
        assertTrue(cached(conn).u_stmt.hasBatch());

        second.close();
        assertFalse(cached(conn).isClosed());
        assertFalse(cached(conn).u_stmt.hasBatch());
    }

    /** rs.getStatement().close() must close the prepare, not go to the cached statement. */
    @Test
    public void aResultSetNamesTheStatementOfItsPrepare() throws Exception {
        CUBRIDConnection conn = newConnection();
        conn.setAutoCommit(false);
        socket(conn).setAutoCommit(false);
        socket(conn).replyNext(prepared(CUBRIDCommandType.CUBRID_STMT_SELECT, -1));
        PreparedStatement stmt = conn.prepareStatement("SELECT 1 FROM t WHERE a = ?");
        stmt.setInt(1, 7);
        socket(conn).replyNext(executedSelectWithNoRow());

        ResultSet rs = stmt.executeQuery();

        assertSame(stmt, rs.getStatement());
        assertSame(stmt, stmt.getResultSet().getStatement());
    }

    /** The result set the application closes after the statement still frees its cache entry. */
    @Test
    public void aResultSetClosedAfterTheStatementFreesItsResultCacheEntry() throws Exception {
        CUBRIDConnection conn = newConnection();
        conn.setAutoCommit(false);
        socket(conn).setAutoCommit(false);
        socket(conn).replyNext(prepared(CUBRIDCommandType.CUBRID_STMT_SELECT, 0));
        PreparedStatement stmt = conn.prepareStatement("SELECT 1 FROM t WHERE a = ?");
        stmt.setInt(1, 7);
        socket(conn).replyNext(executedSelectWithNoRow());
        ResultSet rs = stmt.executeQuery();
        UResCache entry =
                ((CUBRIDPreparedStatement) conn.prepStmtCache.get("SELECT 1 FROM t WHERE a = ?"))
                        .u_stmt.getResCache();
        assertFalse(StreamSocket.canExpire(entry));

        stmt.close();
        rs.close();

        assertTrue(StreamSocket.canExpire(entry));
    }

    /** The broker of this socket does not pool statements, so a rollback closes them. */
    @Test
    public void rollbackKeepsTheBatchOfAStatementStillOpen() throws Exception {
        CUBRIDConnection conn = newConnection();
        PreparedStatement stmt = prepare(conn);
        stmt.setInt(1, 1);
        stmt.addBatch();
        stmt.setInt(1, 2);

        conn.rollback();

        assertFalse(stmt.isClosed());
        assertTrue(cached(conn).u_stmt.hasBatch());
        stmt.addBatch();

        stmt.close();
        assertFalse(cached(conn).u_stmt.hasBatch());
    }

    @Test
    public void rollbackStillClosesAStatementThatIsNotCached() throws Exception {
        CUBRIDConnection conn = newConnection();
        PreparedStatement stmt = prepare(conn);
        conn.prepStmtCache.clear();

        conn.rollback();

        assertTrue(stmt.isClosed());
    }

    /** The broker of this socket does not pool statements, so a commit closes them. */
    @Test
    public void commitKeepsTheBatchOfAStatementStillOpen() throws Exception {
        CUBRIDConnection conn = newConnection();
        PreparedStatement stmt = prepareClosingCursorsAtCommit(conn);
        stmt.setInt(1, 1);
        stmt.addBatch();
        stmt.setInt(1, 2);

        conn.commit();

        assertFalse(stmt.isClosed());
        assertTrue(cached(conn).u_stmt.hasBatch());
        stmt.addBatch();
    }

    @Test
    public void commitStillClosesAStatementThatIsNotCached() throws Exception {
        CUBRIDConnection conn = newConnection();
        PreparedStatement stmt = prepareClosingCursorsAtCommit(conn);
        conn.prepStmtCache.clear();

        conn.commit();

        assertTrue(stmt.isClosed());
    }

    /** The cache dropped the statement while it was open and now holds another of the same SQL. */
    @Test
    public void closeClosesAStatementAnotherOneReplacedInTheCache() throws Exception {
        CUBRIDConnection conn = newConnection();
        PreparedStatement stmt = prepare(conn);
        CUBRIDPreparedStatement dropped = cached(conn);
        conn.prepStmtCache.clear();
        PreparedStatement other = prepare(conn);
        other.setInt(1, 1);
        other.addBatch();

        stmt.close();

        assertTrue(dropped.isClosed());
        assertFalse(other.isClosed());
        assertTrue(cached(conn).u_stmt.hasBatch());
    }

    /** One left inherited would run against the fields of this object, not the cached statement. */
    @Test
    public void everyPublicMethodGoesToTheCachedStatement() {
        List<String> inherited = new ArrayList<String>();
        for (Class<?> c = CUBRIDPreparedStatement.class; c != Object.class; c = c.getSuperclass()) {
            for (Method m : c.getDeclaredMethods()) {
                if (!Modifier.isPublic(m.getModifiers())
                        || Modifier.isStatic(m.getModifiers())
                        || m.isSynthetic()) {
                    continue;
                }
                try {
                    CUBRIDCachedPreparedStatement.class.getDeclaredMethod(
                            m.getName(), m.getParameterTypes());
                } catch (NoSuchMethodException e) {
                    inherited.add(m.toString());
                }
            }
        }

        assertEquals("[]", inherited.toString());
    }

    @Test
    public void loadBalanceNextPrepareGetsTheStatementWithoutTheBatchAndTheBoundValues()
            throws Exception {
        CUBRIDConnection conn = LbTestAccess.newLoadBalanceConnection(LbTestSettings.defaults());
        LBPreparedStatement cached = loadBalanceCached(conn);
        PreparedStatement stmt = new CUBRIDCachedPreparedStatement(conn, cached);
        stmt.setInt(1, 1);
        stmt.addBatch();
        stmt.setInt(1, 9);

        stmt.close();

        assertTrue(stmt.isClosed());
        assertFalse(cached.isClosed());
        assertEquals(0, cached.executeBatch().length);
        assertEquals(0, StatementTestAccess.boundParameters(cached));
    }

    @Test
    public void loadBalanceSecondCloseLeavesTheBoundValuesOfTheNextPrepare() throws Exception {
        CUBRIDConnection conn = LbTestAccess.newLoadBalanceConnection(LbTestSettings.defaults());
        LBPreparedStatement cached = loadBalanceCached(conn);
        PreparedStatement first = new CUBRIDCachedPreparedStatement(conn, cached);
        first.close();
        PreparedStatement second = new CUBRIDCachedPreparedStatement(conn, cached);
        second.setInt(1, 9);

        first.close();

        assertEquals(1, StatementTestAccess.boundParameters(cached));
    }

    @Test
    public void loadBalanceCloseClosesAStatementAnotherOneReplacedInTheCache() throws Exception {
        CUBRIDConnection conn = LbTestAccess.newLoadBalanceConnection(LbTestSettings.defaults());
        LBPreparedStatement dropped = loadBalanceCached(conn);
        PreparedStatement stmt = new CUBRIDCachedPreparedStatement(conn, dropped);
        LBPreparedStatement other = (LBPreparedStatement) conn.prepareStatement(SQL);
        conn.prepStmtCache.put(SQL, other);
        other.setInt(1, 9);

        stmt.close();

        assertTrue(dropped.isClosed());
        assertFalse(other.isClosed());
        assertEquals(1, StatementTestAccess.boundParameters(other));
    }

    /** As usePreparedStmtCache=true: prepareStatement() itself puts the statement in the cache. */
    private static CUBRIDConnection newConnection() throws Exception {
        StreamSocket socket = new StreamSocket(UConnection.PROTOCOL_V13, 0);
        socket.cacheStatements(10);
        return new CUBRIDConnection(socket, "jdbc:cubrid:stream", "dba");
    }

    private static StreamSocket socket(CUBRIDConnection conn) {
        return (StreamSocket) conn.u_con;
    }

    private static PreparedStatement prepare(CUBRIDConnection conn) throws SQLException {
        socket(conn).replyNext(prepared(CUBRIDCommandType.CUBRID_STMT_INSERT, -1));
        return conn.prepareStatement(SQL);
    }

    private static PreparedStatement prepareClosingCursorsAtCommit(CUBRIDConnection conn)
            throws SQLException {
        socket(conn).replyNext(prepared(CUBRIDCommandType.CUBRID_STMT_INSERT, -1));
        return conn.prepareStatement(
                SQL,
                ResultSet.TYPE_FORWARD_ONLY,
                ResultSet.CONCUR_READ_ONLY,
                ResultSet.CLOSE_CURSORS_AT_COMMIT);
    }

    /** The statement the cache holds for the SQL of these tests. */
    private static CUBRIDPreparedStatement cached(CUBRIDConnection conn) {
        return (CUBRIDPreparedStatement) conn.prepStmtCache.get(SQL);
    }

    /** The test connection has no leg to read usePreparedStmtCache from, so the test caches. */
    private static LBPreparedStatement loadBalanceCached(CUBRIDConnection conn)
            throws SQLException {
        LBPreparedStatement stmt = (LBPreparedStatement) conn.prepareStatement(SQL);
        conn.prepStmtCache = new UPreparedStatementCache<String, PreparedStatement>(10);
        conn.prepStmtCache.put(SQL, stmt);
        return stmt;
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
