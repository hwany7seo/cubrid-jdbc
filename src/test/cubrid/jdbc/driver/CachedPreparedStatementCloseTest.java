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
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import cubrid.jdbc.jci.CUBRIDCommandType;
import cubrid.jdbc.jci.StreamSocket;
import cubrid.jdbc.jci.UConnection;
import cubrid.jdbc.jci.UErrorCode;
import cubrid.jdbc.jci.UPreparedStatementCache;
import cubrid.jdbc.lb.LbTestAccess;
import cubrid.jdbc.lb.LbTestSettings;
import cubrid.jdbc.lb.statement.LBPreparedStatement;
import cubrid.jdbc.lb.statement.StatementTestAccess;
import java.nio.ByteBuffer;
import java.sql.PreparedStatement;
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
        /* The PREPARE reply for an INSERT with one parameter: no result cache, no columns. */
        ((StreamSocket) conn.u_con)
                .replyNext(
                        ByteBuffer.allocate(14)
                                .putInt(-1)
                                .put(CUBRIDCommandType.CUBRID_STMT_INSERT)
                                .putInt(1)
                                .put((byte) 0)
                                .putInt(0)
                                .array());
        return (CUBRIDPreparedStatement) conn.prepareStatement(SQL);
    }
}
