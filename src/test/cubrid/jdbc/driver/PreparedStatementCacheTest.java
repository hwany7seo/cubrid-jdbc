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
import cubrid.jdbc.jci.UStatement;
import cubrid.jdbc.lb.LbTestAccess;
import cubrid.jdbc.lb.LbTestSettings;
import cubrid.jdbc.lb.statement.LBPreparedStatement;
import java.nio.ByteBuffer;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import org.junit.Before;
import org.junit.Test;

/**
 * The statement cache gives one statement to every prepare of its SQL. The statement it drops is
 * closed once no prepare has it open any more, and no statement stays behind a closed connection.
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
        conn.setAutoCommit(false);
        socket.setAutoCommit(false);
    }

    /** No PREPARE reply waits on the socket for the second prepare. */
    @Test
    public void aPrepareOfCachedSqlGetsTheStatementWithoutAskingTheCas() throws Exception {
        PreparedStatement first = prepare(SQL);
        CUBRIDPreparedStatement cached = cached(SQL);
        first.close();

        PreparedStatement second = conn.prepareStatement(SQL);

        assertNotSame(first, second);
        assertSame(cached, cached(SQL));
        assertFalse(second.isClosed());
    }

    /** As an application that never closes its statements: the cache still answers. */
    @Test
    public void aPrepareOfSqlStillOpenGetsTheStatementWithoutAskingTheCas() throws Exception {
        prepare(SQL);
        CUBRIDPreparedStatement cached = cached(SQL);

        PreparedStatement second = conn.prepareStatement(SQL);

        assertSame(cached, cached(SQL));
        assertFalse(second.isClosed());
    }

    @Test
    public void theStatementTheCacheDropsIsClosed() throws Exception {
        CUBRIDPreparedStatement[] stmts = new CUBRIDPreparedStatement[CACHE_SIZE + 1];
        UStatement[] handles = new UStatement[CACHE_SIZE + 1];
        for (int i = 0; i < stmts.length; i++) {
            PreparedStatement stmt = prepare(SQL + i);
            stmts[i] = cached(SQL + i);
            handles[i] = stmts[i].u_stmt;
            stmt.close();
        }

        assertTrue(stmts[0].isClosed());
        assertTrue(handles[0].isClosed());
        assertFalse(stmts[1].isClosed());
        assertFalse(stmts[2].isClosed());
    }

    @Test
    public void aDroppedStatementStillOpenIsClosedByItsPrepare() throws Exception {
        PreparedStatement open = prepare(SQL);
        CUBRIDPreparedStatement dropped = cached(SQL);
        prepare(SQL + 1).close();
        prepare(SQL + 2).close();

        assertFalse(open.isClosed());
        assertFalse(dropped.isClosed());
        open.setInt(1, 1);
        open.addBatch();

        open.close();
        assertTrue(dropped.isClosed());
    }

    /** One of the two closes twice: the statement still waits for the other. */
    @Test
    public void aDroppedStatementTwoPreparesHaveOpenIsClosedByTheLastOne() throws Exception {
        PreparedStatement first = prepare(SQL);
        PreparedStatement second = conn.prepareStatement(SQL);
        CUBRIDPreparedStatement dropped = cached(SQL);
        prepare(SQL + 1).close();
        prepare(SQL + 2).close();

        first.close();
        first.close();
        assertFalse(dropped.isClosed());
        assertFalse(second.isClosed());

        second.close();
        assertTrue(dropped.isClosed());
    }

    /** The CAS of a pooled connection lives on, so the handles must not stay there. */
    @Test
    public void theConnectionClosesItsCachedStatements() throws Exception {
        PreparedStatement closed = prepare(SQL);
        UStatement closedHandle = cached(SQL).u_stmt;
        closed.close();
        PreparedStatement open = prepare(SQL + 1);
        UStatement openHandle = cached(SQL + 1).u_stmt;

        conn.closeConnection();

        assertTrue(closedHandle.isClosed());
        assertTrue(openHandle.isClosed());
        assertTrue(open.isClosed());
    }

    /**
     * With STATEMENT_POOLING the end of a transaction takes a statement from the list of those the
     * connection closes, and leaves it in the cache.
     */
    @Test
    public void theConnectionClosesACachedStatementAnEarlierTransactionUsed() throws Exception {
        socket.poolStatements();
        prepare(SQL);
        UStatement handle = cached(SQL).u_stmt;
        conn.rollback();
        assertSame(handle, cached(SQL).u_stmt);

        conn.closeConnection();

        assertTrue(handle.isClosed());
    }

    /** The broker of this socket does not pool statements: a rollback frees their handles. */
    @Test
    public void aRollbackClosesACachedStatementNobodyHasOpen() throws Exception {
        PreparedStatement stmt = prepare(SQL);
        CUBRIDPreparedStatement cached = cached(SQL);
        UStatement handle = cached.u_stmt;
        stmt.close();

        conn.rollback();

        assertTrue(cached.isClosed());
        assertTrue(handle.isClosed());
        prepare(SQL);
        assertNotSame(cached, cached(SQL));
    }

    /** The commit keeps the holdable statement in the list, out of the current transaction. */
    @Test
    public void aRollbackClosesTheCachedStatementsAnEarlierTransactionUsed() throws Exception {
        socket.holdResults();
        prepare(SQL).close();
        prepare(SQL + 1).close();
        CUBRIDPreparedStatement first = cached(SQL);
        CUBRIDPreparedStatement second = cached(SQL + 1);
        conn.commit();
        assertFalse(first.isClosed());
        assertFalse(second.isClosed());

        conn.rollback();

        assertTrue(first.isClosed());
        assertTrue(second.isClosed());
        assertTrue(conn.prepStmtCache.isEmpty());
    }

    /**
     * The statement has no handle on the CAS any more, so the next prepare of its SQL must not get
     * it. The application still has it, as it was, until it closes it.
     */
    @Test
    public void aRollbackTakesACachedStatementSomeoneHasOpenOutOfTheCache() throws Exception {
        PreparedStatement stmt = prepare(SQL);
        CUBRIDPreparedStatement cached = cached(SQL);
        stmt.setInt(1, 1);
        stmt.addBatch();

        conn.rollback();

        assertFalse(stmt.isClosed());
        assertTrue(cached.u_stmt.hasBatch());
        assertFalse(prepare(SQL).isClosed());
        assertNotSame(cached, cached(SQL));

        stmt.close();
        assertTrue(cached.isClosed());
    }

    /** As code that rolls back where it catches the error and closes the statement after. */
    @Test
    public void aStatementClosedAfterTheRollbackIsNotTheNextPreparesStatement() throws Exception {
        PreparedStatement stmt = prepare(SQL);
        CUBRIDPreparedStatement cached = cached(SQL);

        conn.rollback();
        stmt.close();

        assertTrue(cached.isClosed());
        assertTrue(conn.prepStmtCache.isEmpty());
    }

    /**
     * In auto-commit the CAS rolls back when a statement fails, and frees every handle. The
     * statement that failed reports its own error, not that the rollback closed it, and leaves the
     * cache. A cached one nobody has open is closed.
     */
    @Test
    public void aStatementFailingInAutoCommitReportsItsErrorAndLeavesTheCache() throws Exception {
        conn.setAutoCommit(true);
        socket.setAutoCommit(true);
        socket.reportOutOfTransaction(0);
        prepare(SQL + 1).close();
        CUBRIDPreparedStatement idle = cached(SQL + 1);
        PreparedStatement failing = prepare(SQL);
        CUBRIDPreparedStatement failed = cached(SQL);
        failing.setInt(1, 1);
        socket.refuseNextRequest(-670, "unique constraint violation");

        SQLException e = assertThrows(SQLException.class, () -> failing.executeUpdate());

        assertEquals(-670, e.getErrorCode());
        assertFalse(failing.isClosed());
        assertTrue(idle.isClosed());
        assertTrue(conn.prepStmtCache.isEmpty());

        failing.close();
        assertTrue(failed.isClosed());
    }

    /** The CAS got no request, so it ended no transaction and freed nothing. */
    @Test
    public void aStatementFailingInTheDriverInAutoCommitKeepsTheCache() throws Exception {
        conn.setAutoCommit(true);
        socket.setAutoCommit(true);
        socket.reportOutOfTransaction(0);
        prepare(SQL + 1).close();
        CUBRIDPreparedStatement idle = cached(SQL + 1);
        PreparedStatement unbound = prepare(SQL);
        CUBRIDPreparedStatement cached = cached(SQL);

        SQLException e = assertThrows(SQLException.class, () -> unbound.executeUpdate());

        assertEquals(UErrorCode.ER_NOT_BIND, e.getErrorCode());
        assertFalse(idle.isClosed());
        assertSame(cached, cached(SQL));
    }

    /** The driver sends no rollback, so the CAS frees nothing. */
    @Test
    public void aRollbackOutOfATransactionKeepsTheCachedStatements() throws Exception {
        socket.holdResults();
        prepare(SQL).close();
        CUBRIDPreparedStatement cached = cached(SQL);
        conn.commit();
        socket.reportOutOfTransaction(0);

        conn.rollback();

        assertFalse(cached.isClosed());
        assertSame(cached, cached(SQL));
    }

    @Test
    public void aCommitKeepsAHoldableCachedStatement() throws Exception {
        socket.holdResults();
        prepare(SQL).close();
        CUBRIDPreparedStatement cached = cached(SQL);

        conn.commit();

        assertFalse(cached.isClosed());
        assertSame(cached, cached(SQL));
    }

    @Test
    public void withStatementPoolingARollbackKeepsTheCachedStatements() throws Exception {
        socket.poolStatements();
        prepare(SQL).close();
        CUBRIDPreparedStatement cached = cached(SQL);

        conn.rollback();

        assertFalse(cached.isClosed());
        assertSame(cached, cached(SQL));
    }

    @Test
    public void aStatementClosedBehindTheCacheIsPreparedAgain() throws Exception {
        prepare(SQL).close();
        CUBRIDPreparedStatement cached = cached(SQL);
        cached.close();

        PreparedStatement next = prepare(SQL);

        assertFalse(next.isClosed());
        assertNotSame(cached, cached(SQL));
    }

    @Test
    public void loadBalanceStatementTheCacheDroppedIsClosedOnceNoPrepareHasItOpen()
            throws Exception {
        CUBRIDConnection lb = LbTestAccess.newLoadBalanceConnection(LbTestSettings.defaults());
        LBPreparedStatement dropped = (LBPreparedStatement) lb.prepareStatement(SQL);
        PreparedStatement first = new CUBRIDCachedPreparedStatement(lb, dropped);
        PreparedStatement second = new CUBRIDCachedPreparedStatement(lb, dropped);

        dropped.closeIfUnused();
        first.close();
        first.close();
        assertFalse(dropped.isClosed());

        second.close();
        assertTrue(dropped.isClosed());

        LBPreparedStatement unused = (LBPreparedStatement) lb.prepareStatement(SQL);
        lb.prepStmtCache = new UPreparedStatementCache<String, PreparedStatement>(10);
        lb.prepStmtCache.put(SQL, unused);
        new CUBRIDCachedPreparedStatement(lb, unused).close();
        assertFalse(unused.isClosed());
        lb.prepStmtCache.clear();

        unused.closeIfUnused();
        assertTrue(unused.isClosed());
    }

    @Test
    public void theLoadBalanceConnectionClosesItsCachedStatements() throws Exception {
        CUBRIDConnection lb = LbTestAccess.newLoadBalanceConnection(LbTestSettings.defaults());
        LBPreparedStatement cached = (LBPreparedStatement) lb.prepareStatement(SQL);
        lb.prepStmtCache = new UPreparedStatementCache<String, PreparedStatement>(10);
        lb.prepStmtCache.put(SQL, cached);
        new CUBRIDCachedPreparedStatement(lb, cached).close();
        assertFalse(cached.isClosed());

        lb.close();

        assertTrue(cached.isClosed());
    }

    private PreparedStatement prepare(String sql) throws SQLException {
        /* The PREPARE reply for an INSERT with one parameter: no result cache, no columns. */
        socket.replyNext(
                ByteBuffer.allocate(14)
                        .putInt(-1)
                        .put(CUBRIDCommandType.CUBRID_STMT_INSERT)
                        .putInt(1)
                        .put((byte) 0)
                        .putInt(0)
                        .array());
        return conn.prepareStatement(sql);
    }

    /** The statement the cache holds for this SQL. */
    private CUBRIDPreparedStatement cached(String sql) {
        return (CUBRIDPreparedStatement) conn.prepStmtCache.get(sql);
    }
}
