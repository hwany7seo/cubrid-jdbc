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
import static org.junit.Assert.assertTrue;

import cubrid.jdbc.jci.CUBRIDCommandType;
import cubrid.jdbc.jci.StreamSocket;
import cubrid.jdbc.jci.UConnection;
import cubrid.jdbc.jci.UPreparedStatementCache;
import cubrid.jdbc.jci.UStatement;
import cubrid.jdbc.lb.LbTestAccess;
import cubrid.jdbc.lb.LbTestSettings;
import cubrid.jdbc.lb.statement.LBPreparedStatement;
import cubrid.jdbc.lb.statement.StatementTestAccess;
import java.nio.ByteBuffer;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import org.junit.Before;
import org.junit.Test;

/**
 * The statement cache gives one statement to every prepare of its SQL. The statement it drops is
 * closed once no prepare uses it any more.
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
        CUBRIDPreparedStatement first = prepare(SQL);
        first.close();

        PreparedStatement second = conn.prepareStatement(SQL);

        assertSame(first, second);
        assertFalse(second.isClosed());
    }

    @Test
    public void theStatementTheCacheDropsIsClosed() throws Exception {
        CUBRIDPreparedStatement[] stmts = new CUBRIDPreparedStatement[CACHE_SIZE + 1];
        UStatement[] handles = new UStatement[CACHE_SIZE + 1];
        for (int i = 0; i < stmts.length; i++) {
            stmts[i] = prepare(SQL + i);
            handles[i] = stmts[i].u_stmt;
            stmts[i].close();
        }

        assertTrue(stmts[0].isClosed());
        assertTrue(handles[0].isClosed());
        assertFalse(stmts[1].isClosed());
        assertFalse(stmts[2].isClosed());
    }

    @Test
    public void aDroppedStatementStillInUseIsClosedByItsUser() throws Exception {
        CUBRIDPreparedStatement inUse = prepare(SQL);
        prepare(SQL + 1).close();
        prepare(SQL + 2).close();

        assertFalse(inUse.isClosed());
        inUse.setInt(1, 1);
        inUse.addBatch();

        inUse.close();
        assertTrue(inUse.isClosed());
    }

    @Test
    public void aStatementTwoPreparesShareIsClearedWhenBothClosedIt() throws Exception {
        CUBRIDPreparedStatement first = prepare(SQL);
        PreparedStatement second = conn.prepareStatement(SQL);
        assertSame(first, second);
        second.setInt(1, 1);
        second.addBatch();

        first.close();
        assertTrue(first.u_stmt.hasBatch());

        second.close();
        assertFalse(first.isClosed());
        assertFalse(first.u_stmt.hasBatch());
    }

    @Test
    public void aDroppedStatementTwoPreparesShareIsClosedByTheLastOne() throws Exception {
        CUBRIDPreparedStatement first = prepare(SQL);
        PreparedStatement second = conn.prepareStatement(SQL);
        prepare(SQL + 1).close();
        prepare(SQL + 2).close();

        first.close();
        assertFalse(second.isClosed());

        second.close();
        assertTrue(second.isClosed());
    }

    /** The CAS of a pooled connection lives on, so the handles must not stay there. */
    @Test
    public void theConnectionClosesItsCachedStatements() throws Exception {
        CUBRIDPreparedStatement closed = prepare(SQL);
        UStatement closedHandle = closed.u_stmt;
        closed.close();
        CUBRIDPreparedStatement shared = prepare(SQL + 1);
        UStatement sharedHandle = shared.u_stmt;
        conn.prepareStatement(SQL + 1);

        conn.closeConnection();

        assertTrue(closedHandle.isClosed());
        assertTrue(sharedHandle.isClosed());
    }

    /** The broker of this socket does not pool statements: a rollback frees their handles. */
    @Test
    public void aRollbackClosesACachedStatementNobodyUses() throws Exception {
        CUBRIDPreparedStatement stmt = prepare(SQL);
        UStatement handle = stmt.u_stmt;
        stmt.close();

        conn.rollback();

        assertTrue(stmt.isClosed());
        assertTrue(handle.isClosed());
        assertNotSame(stmt, prepare(SQL));
    }

    @Test
    public void aRollbackKeepsACachedStatementInUse() throws Exception {
        CUBRIDPreparedStatement stmt = prepare(SQL);

        conn.rollback();

        assertFalse(stmt.isClosed());
        assertSame(stmt, conn.prepareStatement(SQL));
    }

    @Test
    public void loadBalanceStatementTwoPreparesShareIsClearedWhenBothClosedIt() throws Exception {
        CUBRIDConnection lb = LbTestAccess.newLoadBalanceConnection(LbTestSettings.defaults());
        LBPreparedStatement stmt = (LBPreparedStatement) lb.prepareStatement(SQL);
        lb.prepStmtCache = new UPreparedStatementCache<String, PreparedStatement>(10);
        lb.prepStmtCache.put(SQL, stmt);
        stmt.addUser();
        stmt.setInt(1, 9);

        stmt.close();
        assertEquals(1, StatementTestAccess.boundParameters(stmt));

        stmt.close();
        assertFalse(stmt.isClosed());
        assertEquals(0, StatementTestAccess.boundParameters(stmt));
    }

    @Test
    public void loadBalanceStatementTheCacheDroppedIsClosedOnceUnused() throws Exception {
        CUBRIDConnection lb = LbTestAccess.newLoadBalanceConnection(LbTestSettings.defaults());
        LBPreparedStatement inUse = (LBPreparedStatement) lb.prepareStatement(SQL);
        inUse.addUser();

        inUse.closeIfUnused();
        inUse.close();
        assertFalse(inUse.isClosed());

        inUse.close();
        assertTrue(inUse.isClosed());

        LBPreparedStatement unused = (LBPreparedStatement) lb.prepareStatement(SQL);
        lb.prepStmtCache = new UPreparedStatementCache<String, PreparedStatement>(10);
        lb.prepStmtCache.put(SQL, unused);
        unused.close();
        assertFalse(unused.isClosed());
        lb.prepStmtCache.clear();

        unused.closeIfUnused();
        assertTrue(unused.isClosed());
    }

    @Test
    public void theLoadBalanceConnectionClosesItsCachedStatements() throws Exception {
        CUBRIDConnection lb = LbTestAccess.newLoadBalanceConnection(LbTestSettings.defaults());
        PreparedStatement stmt = lb.prepareStatement(SQL);
        lb.prepStmtCache = new UPreparedStatementCache<String, PreparedStatement>(10);
        lb.prepStmtCache.put(SQL, stmt);
        stmt.close();
        assertFalse(stmt.isClosed());

        lb.close();

        assertTrue(stmt.isClosed());
    }

    private CUBRIDPreparedStatement prepare(String sql) throws SQLException {
        /* The PREPARE reply for an INSERT with one parameter: no result cache, no columns. */
        socket.replyNext(
                ByteBuffer.allocate(14)
                        .putInt(-1)
                        .put(CUBRIDCommandType.CUBRID_STMT_INSERT)
                        .putInt(1)
                        .put((byte) 0)
                        .putInt(0)
                        .array());
        return (CUBRIDPreparedStatement) conn.prepareStatement(sql);
    }
}
