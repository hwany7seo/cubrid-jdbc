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
import cubrid.jdbc.lb.route.Router.RouteTarget;
import cubrid.jdbc.lb.statement.FakePhysicalPreparedStatement;
import cubrid.jdbc.lb.statement.LBPreparedStatement;
import cubrid.jdbc.lb.statement.StatementTestAccess;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.nio.ByteBuffer;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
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
    private static final String SELECT = "SELECT 1 FROM t WHERE a = ?";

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

    @Test
    public void theNextPrepareGetsTheSettingsOfANewStatement() throws Exception {
        CUBRIDConnection conn = newConnection();
        CUBRIDPreparedStatement first = (CUBRIDPreparedStatement) prepare(conn);
        first.setMaxRows(1);
        first.setMaxFieldSize(2);
        first.setQueryTimeout(3);
        first.setFetchSize(4);
        first.setPoolable(false);
        first.setQueryInfo(true);
        first.setOnlyQueryPlan(true);
        first.close();

        PreparedStatement second = conn.prepareStatement(SQL);

        assertEquals(0, second.getMaxRows());
        assertEquals(0, second.getMaxFieldSize());
        assertEquals(0, second.getQueryTimeout());
        assertEquals(0, second.getFetchSize());
        assertTrue(second.isPoolable());
        assertFalse(cached(conn).query_info_flag);
        assertFalse(cached(conn).only_query_plan);
    }

    /** One prepare is never closed. Those that are closed still leave nothing for the next one. */
    @Test
    public void aPrepareLeftOpenDoesNotKeepWhatTheOthersLeave() throws Exception {
        CUBRIDConnection conn = newConnection();
        PreparedStatement leftOpen = prepare(conn);
        leftOpen.setInt(1, 0);
        PreparedStatement second = conn.prepareStatement(SQL);
        second.setInt(1, 1);
        second.addBatch();
        second.setMaxRows(1);

        second.close();

        assertFalse(leftOpen.isClosed());
        PreparedStatement third = conn.prepareStatement(SQL);
        assertEquals(0, third.executeBatch().length);
        assertEquals(0, third.getMaxRows());
        SQLException e = assertThrows(SQLException.class, () -> third.addBatch());
        assertEquals(UErrorCode.ER_NOT_BIND, e.getErrorCode());
    }

    /** The two share the statement: the close of the one that used it last clears it for both. */
    @Test
    public void aPrepareThatDidNotUseTheStatementLastLeavesItAsItIs() throws Exception {
        CUBRIDConnection conn = newConnection();
        PreparedStatement first = prepare(conn);
        PreparedStatement second = conn.prepareStatement(SQL);
        first.setInt(1, 1);
        second.setInt(1, 2);
        second.addBatch();

        first.close();
        assertTrue(cached(conn).u_stmt.hasBatch());

        PreparedStatement third = conn.prepareStatement(SQL);
        third.setMaxRows(1);
        third.close();
        assertFalse(cached(conn).u_stmt.hasBatch());
        assertFalse(second.isClosed());
    }

    /** A prepare that only read the statement left nothing in it: its close() clears nothing. */
    @Test
    public void aPrepareThatOnlyReadTheStatementLeavesItAsItIs() throws Exception {
        CUBRIDConnection conn = newConnection();
        PreparedStatement first = prepare(conn);
        first.setInt(1, 1);
        first.addBatch();
        first.setMaxRows(1);

        PreparedStatement reader = conn.prepareStatement(SQL);
        reader.getMaxFieldSize();
        reader.getMaxRows();
        reader.getQueryTimeout();
        reader.getWarnings();
        reader.getUpdateCount();
        reader.getFetchDirection();
        reader.getFetchSize();
        reader.getResultSetConcurrency();
        reader.getResultSetType();
        reader.getConnection();
        reader.getResultSetHoldability();
        reader.isPoolable();
        assertThrows(SQLFeatureNotSupportedException.class, () -> reader.isCloseOnCompletion());
        reader.getMetaData();
        assertThrows(SQLFeatureNotSupportedException.class, () -> reader.getParameterMetaData());
        reader.isWrapperFor(PreparedStatement.class);
        reader.unwrap(PreparedStatement.class);
        reader.close();

        assertTrue(cached(conn).u_stmt.hasBatch());
        assertEquals(1, first.getMaxRows());
    }

    /** Reading is not using: the prepare left open does not become the one that used it last. */
    @Test
    public void aPrepareLeftOpenThatOnlyReadsDoesNotKeepWhatTheOthersLeave() throws Exception {
        CUBRIDConnection conn = newConnection();
        PreparedStatement leftOpen = prepare(conn);
        PreparedStatement second = conn.prepareStatement(SQL);
        second.setInt(1, 1);
        second.addBatch();
        second.setMaxRows(1);
        leftOpen.getQueryTimeout();

        second.close();

        PreparedStatement third = conn.prepareStatement(SQL);
        assertEquals(0, third.executeBatch().length);
        assertEquals(0, third.getMaxRows());
    }

    /** As on a closed statement that is not cached: the two calls that cannot throw do nothing. */
    @Test
    public void aClosedPrepareDoesNotChangeTheStatementOfTheNext() throws Exception {
        CUBRIDConnection conn = newConnection();
        PreparedStatement leftOpen = prepare(conn);
        CUBRIDPreparedStatement closed = (CUBRIDPreparedStatement) conn.prepareStatement(SQL);
        closed.close();
        PreparedStatement second = conn.prepareStatement(SQL);
        second.setMaxRows(1);

        closed.setQueryInfo(true);
        closed.setOnlyQueryPlan(true);

        assertFalse(cached(conn).query_info_flag);
        assertFalse(cached(conn).only_query_plan);
        second.close();
        assertEquals(0, leftOpen.getMaxRows());
    }

    /** As the close() of a statement that is not cached: the result set closes, autocommit ends. */
    @Test
    public void closeEndsTheExecutionOfItsPrepare() throws Exception {
        CUBRIDConnection conn = newConnection();
        socket(conn).poolStatements();
        PreparedStatement leftOpen = prepareSelect(conn);
        PreparedStatement stmt = conn.prepareStatement(SELECT);
        stmt.setInt(1, 7);
        socket(conn).replyNext(executedSelectWithNoRow());
        ResultSet rs = stmt.executeQuery();
        int commits = socket(conn).commits();

        stmt.close();

        assertTrue(rs.isClosed());
        assertEquals(commits + 1, socket(conn).commits());
        assertFalse(leftOpen.isClosed());
        assertFalse(cachedSelect(conn).isClosed());
    }

    /** The CAS frees the handle at the commit close() makes, as at any other commit. */
    @Test
    public void withoutStatementPoolingTheCommitOfCloseTakesTheStatementOutOfTheCache()
            throws Exception {
        CUBRIDConnection conn = newConnection();
        PreparedStatement stmt = prepareSelect(conn);
        stmt.setInt(1, 7);
        socket(conn).replyNext(executedSelectWithNoRow());
        ResultSet rs = stmt.executeQuery();
        CUBRIDPreparedStatement cached = cachedSelect(conn);

        stmt.close();

        assertTrue(rs.isClosed());
        assertTrue(cached.isClosed());
        assertFalse(conn.prepStmtCache.containsKey(SELECT));
        assertFalse(prepareSelect(conn).isClosed());
    }

    /** A result set closed before its statement ended the execution: close() does not again. */
    @Test
    public void closeAfterTheResultSetEndsNothingMore() throws Exception {
        CUBRIDConnection conn = newConnection();
        PreparedStatement stmt = prepareSelect(conn);
        stmt.setInt(1, 7);
        socket(conn).replyNext(executedSelectWithNoRow());
        stmt.executeQuery().close();
        int commits = socket(conn).commits();

        stmt.close();

        assertEquals(commits, socket(conn).commits());
    }

    @Test
    public void closeAfterTheConnectionClosedDoesNotFail() throws Exception {
        CUBRIDConnection conn = newConnection();
        PreparedStatement leftOpen = prepareSelect(conn);
        PreparedStatement stmt = conn.prepareStatement(SELECT);
        stmt.setInt(1, 7);
        socket(conn).replyNext(executedSelectWithNoRow());
        stmt.executeQuery();

        conn.close();

        stmt.close();
        leftOpen.close();
        assertTrue(stmt.isClosed());
    }

    /** Another prepare bound a value since and closes: the result set is not its own to close. */
    @Test
    public void closeLeavesTheResultSetOfAnotherPrepare() throws Exception {
        CUBRIDConnection conn = newConnection();
        PreparedStatement reader = prepareSelect(conn);
        reader.setInt(1, 7);
        socket(conn).replyNext(executedSelectWithNoRow());
        ResultSet rs = reader.executeQuery();
        PreparedStatement other = conn.prepareStatement(SELECT);
        other.setInt(1, 8);

        other.close();
        assertFalse(rs.isClosed());

        reader.close();
        assertTrue(rs.isClosed());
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

    /**
     * The broker of this socket does not pool statements, so a rollback closes them. A cached one
     * the application has open leaves the cache and stays as it was until the application closes
     * it.
     */
    @Test
    public void rollbackKeepsTheBatchOfAStatementStillOpen() throws Exception {
        CUBRIDConnection conn = newConnection();
        PreparedStatement stmt = prepare(conn);
        CUBRIDPreparedStatement cached = cached(conn);
        stmt.setInt(1, 1);
        stmt.addBatch();
        stmt.setInt(1, 2);

        conn.rollback();

        assertFalse(stmt.isClosed());
        assertTrue(cached.u_stmt.hasBatch());
        stmt.addBatch();

        stmt.close();
        assertTrue(cached.isClosed());
    }

    @Test
    public void rollbackStillClosesAStatementThatIsNotCached() throws Exception {
        CUBRIDConnection conn = newConnectionWithoutCache();
        PreparedStatement stmt = prepare(conn);

        conn.rollback();

        assertTrue(stmt.isClosed());
    }

    /** The broker of this socket does not pool statements, so a commit closes them. */
    @Test
    public void commitKeepsTheBatchOfAStatementStillOpen() throws Exception {
        CUBRIDConnection conn = newConnection();
        PreparedStatement stmt = prepareClosingCursorsAtCommit(conn);
        CUBRIDPreparedStatement cached = cached(conn);
        stmt.setInt(1, 1);
        stmt.addBatch();
        stmt.setInt(1, 2);

        conn.commit();

        assertFalse(stmt.isClosed());
        assertTrue(cached.u_stmt.hasBatch());
        stmt.addBatch();
    }

    @Test
    public void commitStillClosesAStatementThatIsNotCached() throws Exception {
        CUBRIDConnection conn = newConnectionWithoutCache();
        PreparedStatement stmt = prepareClosingCursorsAtCommit(conn);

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
    public void loadBalanceNextPrepareGetsTheSettingsOfANewStatement() throws Exception {
        CUBRIDConnection conn = LbTestAccess.newLoadBalanceConnection(LbTestSettings.defaults());
        LBPreparedStatement cached = loadBalanceCached(conn);
        PreparedStatement stmt = new CUBRIDCachedPreparedStatement(conn, cached);
        stmt.setMaxRows(1);
        stmt.setMaxFieldSize(2);
        stmt.setQueryTimeout(3);
        stmt.setFetchSize(4);
        stmt.setPoolable(false);

        stmt.close();

        assertEquals(0, cached.getMaxRows());
        assertEquals(0, cached.getMaxFieldSize());
        assertEquals(0, cached.getQueryTimeout());
        assertEquals(0, cached.getFetchSize());
        assertTrue(cached.isPoolable());
    }

    @Test
    public void loadBalancePrepareLeftOpenDoesNotKeepWhatTheOthersLeave() throws Exception {
        CUBRIDConnection conn = LbTestAccess.newLoadBalanceConnection(LbTestSettings.defaults());
        LBPreparedStatement cached = loadBalanceCached(conn);
        PreparedStatement leftOpen = new CUBRIDCachedPreparedStatement(conn, cached);
        leftOpen.setInt(1, 0);
        PreparedStatement second = new CUBRIDCachedPreparedStatement(conn, cached);
        second.setInt(1, 1);
        second.addBatch();
        second.setMaxRows(1);

        second.close();

        assertFalse(leftOpen.isClosed());
        assertEquals(0, cached.executeBatch().length);
        assertEquals(0, StatementTestAccess.boundParameters(cached));
        assertEquals(0, cached.getMaxRows());
    }

    /** As in core: the close() of the prepare that ran the execution closes its result set. */
    @Test
    public void loadBalanceCloseEndsTheExecutionOfItsPrepare() throws Exception {
        CUBRIDConnection conn = LbTestAccess.newLoadBalanceConnection(LbTestSettings.defaults());
        LBPreparedStatement cached = loadBalanceCachedSelect(conn);
        PhysicalSelect physical = new PhysicalSelect();
        cached.setPsProvider(physical);
        PreparedStatement leftOpen = new CUBRIDCachedPreparedStatement(conn, cached);
        PreparedStatement stmt = new CUBRIDCachedPreparedStatement(conn, cached);
        stmt.setInt(1, 7);
        stmt.executeQuery();
        assertEquals(0, physical.closedResultSets);

        stmt.close();

        assertEquals(1, physical.closedResultSets);
        assertFalse(leftOpen.isClosed());
        assertFalse(cached.isClosed());
    }

    /** As in core: a prepare that did not run the execution leaves its result set to the other. */
    @Test
    public void loadBalanceCloseLeavesTheResultSetOfAnotherPrepare() throws Exception {
        CUBRIDConnection conn = LbTestAccess.newLoadBalanceConnection(LbTestSettings.defaults());
        LBPreparedStatement cached = loadBalanceCachedSelect(conn);
        PhysicalSelect physical = new PhysicalSelect();
        cached.setPsProvider(physical);
        PreparedStatement reading = new CUBRIDCachedPreparedStatement(conn, cached);
        reading.setInt(1, 7);
        reading.executeQuery();
        PreparedStatement other = new CUBRIDCachedPreparedStatement(conn, cached);
        other.setInt(1, 8);

        other.close();
        assertEquals(0, physical.closedResultSets);

        reading.close();
        assertEquals(1, physical.closedResultSets);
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

    private static CUBRIDConnection newConnectionWithoutCache() throws Exception {
        StreamSocket socket = new StreamSocket(UConnection.PROTOCOL_V13, 0);
        return new CUBRIDConnection(socket, "jdbc:cubrid:stream", "dba");
    }

    private static StreamSocket socket(CUBRIDConnection conn) {
        return (StreamSocket) conn.u_con;
    }

    private static PreparedStatement prepare(CUBRIDConnection conn) throws SQLException {
        socket(conn).replyNext(prepared(CUBRIDCommandType.CUBRID_STMT_INSERT, -1));
        return conn.prepareStatement(SQL);
    }

    private static PreparedStatement prepareSelect(CUBRIDConnection conn) throws SQLException {
        socket(conn).replyNext(prepared(CUBRIDCommandType.CUBRID_STMT_SELECT, -1));
        return conn.prepareStatement(SELECT);
    }

    private static CUBRIDPreparedStatement cachedSelect(CUBRIDConnection conn) {
        return (CUBRIDPreparedStatement) conn.prepStmtCache.get(SELECT);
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

    private static LBPreparedStatement loadBalanceCachedSelect(CUBRIDConnection conn)
            throws SQLException {
        LBPreparedStatement stmt = (LBPreparedStatement) conn.prepareStatement(SELECT);
        conn.prepStmtCache = new UPreparedStatementCache<String, PreparedStatement>(10);
        conn.prepStmtCache.put(SELECT, stmt);
        return stmt;
    }

    /**
     * The physical statement of a load-balancing one: counts the result sets it gave and closed.
     */
    private static final class PhysicalSelect implements LBPreparedStatement.PhysicalPsProvider {
        int closedResultSets;

        private final PreparedStatement statement =
                new FakePhysicalPreparedStatement() {
                    @Override
                    protected Object dispatch(String name, Object[] args) {
                        return "executeQuery".equals(name) ? resultSet() : null;
                    }
                };

        private ResultSet resultSet() {
            return (ResultSet)
                    Proxy.newProxyInstance(
                            ResultSet.class.getClassLoader(),
                            new Class<?>[] {ResultSet.class},
                            new InvocationHandler() {
                                private boolean closed;

                                public Object invoke(Object proxy, Method method, Object[] args) {
                                    if ("close".equals(method.getName()) && !closed) {
                                        closed = true;
                                        closedResultSets++;
                                    }
                                    if ("isClosed".equals(method.getName())) {
                                        return Boolean.valueOf(closed);
                                    }
                                    if (Boolean.TYPE.equals(method.getReturnType())) {
                                        return Boolean.FALSE;
                                    }
                                    if (Integer.TYPE.equals(method.getReturnType())) {
                                        return Integer.valueOf(0);
                                    }
                                    return null;
                                }
                            });
        }

        public PreparedStatement getPreparedStatement(RouteTarget target, String rawSql) {
            return statement;
        }

        public void prepareOnBoundReadEndpoint(String rawSql) {}

        public void prepareOnWriteEndpoint(String rawSql) {}

        public void closePrepStmts() {}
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
