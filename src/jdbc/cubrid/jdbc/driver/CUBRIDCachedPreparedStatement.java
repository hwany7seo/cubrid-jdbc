/*
 * Copyright (C) 2008 Search Solution Corporation.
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

import cubrid.sql.CUBRIDOID;
import cubrid.sql.CUBRIDTimestamptz;
import java.io.InputStream;
import java.io.Reader;
import java.math.BigDecimal;
import java.net.URL;
import java.sql.Array;
import java.sql.Blob;
import java.sql.Clob;
import java.sql.Connection;
import java.sql.Date;
import java.sql.NClob;
import java.sql.ParameterMetaData;
import java.sql.Ref;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.RowId;
import java.sql.SQLException;
import java.sql.SQLType;
import java.sql.SQLWarning;
import java.sql.SQLXML;
import java.sql.Time;
import java.sql.Timestamp;
import java.util.Calendar;

/**
 * What a prepare of SQL the statement cache holds returns to the application.
 *
 * <p>The cache gives one statement to every prepare of its SQL. Each prepare gets its own object of
 * this class for it, so that the close() of one prepare closes that prepare only, once: a second
 * close(), or one through a reference kept from an earlier prepare, does nothing to the statement
 * the next prepare got. Everything else goes to the cached statement.
 */
@SuppressWarnings("deprecation")
public class CUBRIDCachedPreparedStatement extends CUBRIDPreparedStatement {
    private final CUBRIDPreparedStatement cached;

    /**
     * @param c the connection that caches the statement
     * @param cached the statement in the cache of that connection
     */
    public CUBRIDCachedPreparedStatement(CUBRIDConnection c, CUBRIDPreparedStatement cached) {
        super(c);
        this.cached = cached;
        cached.addUser();
    }

    @Override
    public void close() throws SQLException {
        synchronized (this) {
            if (is_closed) return;
            is_closed = true;
        }
        cached.release(this);
    }

    /** Closed by its prepare, or with the cached statement: its connection closed, for one. */
    @Override
    public boolean isClosed() throws SQLException {
        return is_closed || cached.isClosed();
    }

    /* For a call that can leave something in the cached statement, or takes its result. */
    private CUBRIDPreparedStatement open() throws SQLException {
        checkIsOpen();
        cached.usedBy(this);
        return cached;
    }

    /*
     * For a call that only reads: it leaves nothing for the close() of this prepare to clear, so
     * it does not make this prepare the one that used the cached statement last.
     */
    private CUBRIDPreparedStatement read() throws SQLException {
        checkIsOpen();
        return cached;
    }

    /* The application has this object, not the cached statement, to close. */
    private ResultSet report(ResultSet rs) {
        if (rs instanceof CUBRIDResultSet) {
            ((CUBRIDResultSet) rs).setReportedStatement(this);
        }
        return rs;
    }

    @Override
    public ResultSet executeQuery() throws SQLException {
        return report(open().executeQuery());
    }

    @Override
    public ResultSet getResultSet() throws SQLException {
        return report(open().getResultSet());
    }

    @Override
    public ResultSet getGeneratedKeys() throws SQLException {
        return report(open().getGeneratedKeys());
    }

    @Override
    public boolean isWrapperFor(Class<?> iface) throws SQLException {
        return iface.isInstance(this) || read().isWrapperFor(iface);
    }

    @Override
    public <T> T unwrap(Class<T> iface) throws SQLException {
        if (iface.isInstance(this)) {
            checkIsOpen();
            return iface.cast(this);
        }
        return read().unwrap(iface);
    }

    @Override
    public ResultSet executeQuery(String sql) throws SQLException {
        return open().executeQuery(sql);
    }

    @Override
    public int executeUpdate(String sql) throws SQLException {
        return open().executeUpdate(sql);
    }

    @Override
    public int getMaxFieldSize() throws SQLException {
        return read().getMaxFieldSize();
    }

    @Override
    public void setMaxFieldSize(int max) throws SQLException {
        open().setMaxFieldSize(max);
    }

    @Override
    public int getMaxRows() throws SQLException {
        return read().getMaxRows();
    }

    @Override
    public void setMaxRows(int max) throws SQLException {
        open().setMaxRows(max);
    }

    @Override
    public void setEscapeProcessing(boolean enable) throws SQLException {
        open().setEscapeProcessing(enable);
    }

    @Override
    public int getQueryTimeout() throws SQLException {
        return read().getQueryTimeout();
    }

    @Override
    public void setQueryTimeout(int seconds) throws SQLException {
        open().setQueryTimeout(seconds);
    }

    @Override
    public void cancel() throws SQLException {
        open().cancel();
    }

    @Override
    public SQLWarning getWarnings() throws SQLException {
        return read().getWarnings();
    }

    @Override
    public void clearWarnings() throws SQLException {
        open().clearWarnings();
    }

    @Override
    public void setCursorName(String name) throws SQLException {
        open().setCursorName(name);
    }

    @Override
    public boolean execute(String sql) throws SQLException {
        return open().execute(sql);
    }

    @Override
    public int getUpdateCount() throws SQLException {
        return read().getUpdateCount();
    }

    @Override
    public boolean getMoreResults() throws SQLException {
        return open().getMoreResults();
    }

    @Override
    public void setFetchDirection(int direction) throws SQLException {
        open().setFetchDirection(direction);
    }

    @Override
    public int getFetchDirection() throws SQLException {
        return read().getFetchDirection();
    }

    @Override
    public void setFetchSize(int rows) throws SQLException {
        open().setFetchSize(rows);
    }

    @Override
    public int getFetchSize() throws SQLException {
        return read().getFetchSize();
    }

    @Override
    public int getResultSetConcurrency() throws SQLException {
        return read().getResultSetConcurrency();
    }

    @Override
    public int getResultSetType() throws SQLException {
        return read().getResultSetType();
    }

    @Override
    public void addBatch(String sql) throws SQLException {
        open().addBatch(sql);
    }

    @Override
    public void clearBatch() throws SQLException {
        open().clearBatch();
    }

    @Override
    public int[] executeBatch() throws SQLException {
        return open().executeBatch();
    }

    @Override
    public void setReportedConnection(Connection reported) {
        cached.setReportedConnection(reported);
    }

    @Override
    public Connection getConnection() throws SQLException {
        return read().getConnection();
    }

    @Override
    public boolean execute(String sql, int autoGeneratedKeys) throws SQLException {
        return open().execute(sql, autoGeneratedKeys);
    }

    @Override
    public boolean execute(String sql, int[] columnIndexes) throws SQLException {
        return open().execute(sql, columnIndexes);
    }

    @Override
    public boolean execute(String sql, String[] columnNames) throws SQLException {
        return open().execute(sql, columnNames);
    }

    @Override
    public int executeUpdate(String sql, int autoGeneratedKeys) throws SQLException {
        return open().executeUpdate(sql, autoGeneratedKeys);
    }

    @Override
    public int executeUpdate(String sql, int[] columnIndexes) throws SQLException {
        return open().executeUpdate(sql, columnIndexes);
    }

    @Override
    public int executeUpdate(String sql, String[] columnNames) throws SQLException {
        return open().executeUpdate(sql, columnNames);
    }

    @Override
    public boolean getMoreResults(int current) throws SQLException {
        return open().getMoreResults(current);
    }

    @Override
    public int getResultSetHoldability() throws SQLException {
        return read().getResultSetHoldability();
    }

    @Override
    public CUBRIDOID executeInsert(String sql) throws SQLException {
        return open().executeInsert(sql);
    }

    @Override
    public byte getStatementType() {
        return cached.getStatementType();
    }

    @Override
    public String getQueryplan(String sql) throws SQLException {
        return open().getQueryplan(sql);
    }

    @Override
    public String getQueryplan() throws SQLException {
        return open().getQueryplan();
    }

    @Override
    public void setQueryInfo(boolean value) {
        /* Cannot throw: as on a closed statement that is not cached, the call changes nothing. */
        if (is_closed) return;
        cached.usedBy(this);
        cached.setQueryInfo(value);
    }

    @Override
    public void setOnlyQueryPlan(boolean value) {
        /* Cannot throw: as on a closed statement that is not cached, the call changes nothing. */
        if (is_closed) return;
        cached.usedBy(this);
        cached.setOnlyQueryPlan(value);
    }

    @Override
    public boolean isPoolable() throws SQLException {
        return read().isPoolable();
    }

    @Override
    public void setPoolable(boolean poolable) throws SQLException {
        open().setPoolable(poolable);
    }

    @Override
    public void closeOnCompletion() throws SQLException {
        open().closeOnCompletion();
    }

    @Override
    public boolean isCloseOnCompletion() throws SQLException {
        return read().isCloseOnCompletion();
    }

    @Override
    public void setCurrentTransaction(boolean is_from_current_transaction) {
        cached.setCurrentTransaction(is_from_current_transaction);
    }

    @Override
    public boolean isFromCurrentTransaction() {
        return cached.isFromCurrentTransaction();
    }

    @Override
    public int getShardId() {
        return cached.getShardId();
    }

    @Override
    public int executeUpdate() throws SQLException {
        return open().executeUpdate();
    }

    @Override
    public void setNull(int parameterIndex, int sqlType) throws SQLException {
        open().setNull(parameterIndex, sqlType);
    }

    @Override
    public void setBoolean(int parameterIndex, boolean x) throws SQLException {
        open().setBoolean(parameterIndex, x);
    }

    @Override
    public void setByte(int parameterIndex, byte x) throws SQLException {
        open().setByte(parameterIndex, x);
    }

    @Override
    public void setShort(int parameterIndex, short x) throws SQLException {
        open().setShort(parameterIndex, x);
    }

    @Override
    public void setInt(int parameterIndex, int x) throws SQLException {
        open().setInt(parameterIndex, x);
    }

    @Override
    public void setLong(int parameterIndex, long x) throws SQLException {
        open().setLong(parameterIndex, x);
    }

    @Override
    public void setFloat(int parameterIndex, float x) throws SQLException {
        open().setFloat(parameterIndex, x);
    }

    @Override
    public void setDouble(int parameterIndex, double x) throws SQLException {
        open().setDouble(parameterIndex, x);
    }

    @Override
    public void setBigDecimal(int parameterIndex, BigDecimal x) throws SQLException {
        open().setBigDecimal(parameterIndex, x);
    }

    @Override
    public void setString(int parameterIndex, String x) throws SQLException {
        open().setString(parameterIndex, x);
    }

    @Override
    public void setBytes(int parameterIndex, byte[] x) throws SQLException {
        open().setBytes(parameterIndex, x);
    }

    @Override
    public void setDate(int parameterIndex, Date x) throws SQLException {
        open().setDate(parameterIndex, x);
    }

    @Override
    public void setTime(int parameterIndex, Time x) throws SQLException {
        open().setTime(parameterIndex, x);
    }

    @Override
    public void setTimestamp(int parameterIndex, Timestamp x) throws SQLException {
        open().setTimestamp(parameterIndex, x);
    }

    @Override
    public void setTimestamptz(int parameterIndex, CUBRIDTimestamptz x) throws SQLException {
        open().setTimestamptz(parameterIndex, x);
    }

    @Override
    public void setAsciiStream(int parameterIndex, InputStream x, int length) throws SQLException {
        open().setAsciiStream(parameterIndex, x, length);
    }

    @Override
    public void setUnicodeStream(int parameterIndex, InputStream x, int length)
            throws SQLException {
        open().setUnicodeStream(parameterIndex, x, length);
    }

    @Override
    public void setBinaryStream(int parameterIndex, InputStream x, int length) throws SQLException {
        open().setBinaryStream(parameterIndex, x, length);
    }

    @Override
    public void clearParameters() throws SQLException {
        open().clearParameters();
    }

    @Override
    public void setObject(int parameterIndex, Object x, int targetSqlType, int scale)
            throws SQLException {
        open().setObject(parameterIndex, x, targetSqlType, scale);
    }

    @Override
    public void setObject(int parameterIndex, Object x, int targetSqlType) throws SQLException {
        open().setObject(parameterIndex, x, targetSqlType);
    }

    @Override
    public void setObject(int parameterIndex, Object x) throws SQLException {
        open().setObject(parameterIndex, x);
    }

    @Override
    public boolean execute() throws SQLException {
        return open().execute();
    }

    @Override
    public void addBatch() throws SQLException {
        open().addBatch();
    }

    @Override
    public void setCharacterStream(int parameterIndex, Reader reader, int length)
            throws SQLException {
        open().setCharacterStream(parameterIndex, reader, length);
    }

    @Override
    public void setRef(int i, Ref x) throws SQLException {
        open().setRef(i, x);
    }

    @Override
    public void setBlob(int parameterIndex, Blob x) throws SQLException {
        open().setBlob(parameterIndex, x);
    }

    @Override
    public void setClob(int parameterIndex, Clob x) throws SQLException {
        open().setClob(parameterIndex, x);
    }

    @Override
    public void setBlob(int parameterIndex, InputStream inputStream) throws SQLException {
        open().setBlob(parameterIndex, inputStream);
    }

    @Override
    public void setBlob(int parameterIndex, InputStream inputStream, long length)
            throws SQLException {
        open().setBlob(parameterIndex, inputStream, length);
    }

    @Override
    public void setClob(int parameterIndex, Reader reader) throws SQLException {
        open().setClob(parameterIndex, reader);
    }

    @Override
    public void setClob(int parameterIndex, Reader reader, long length) throws SQLException {
        open().setClob(parameterIndex, reader, length);
    }

    @Override
    public void setArray(int i, Array x) throws SQLException {
        open().setArray(i, x);
    }

    @Override
    public ResultSetMetaData getMetaData() throws SQLException {
        return read().getMetaData();
    }

    @Override
    public void setDate(int parameterIndex, Date x, Calendar cal) throws SQLException {
        open().setDate(parameterIndex, x, cal);
    }

    @Override
    public void setTime(int parameterIndex, Time x, Calendar cal) throws SQLException {
        open().setTime(parameterIndex, x, cal);
    }

    @Override
    public void setTimestamp(int parameterIndex, Timestamp x, Calendar cal) throws SQLException {
        open().setTimestamp(parameterIndex, x, cal);
    }

    @Override
    public void setTimestamptz(int parameterIndex, CUBRIDTimestamptz x, Calendar cal)
            throws SQLException {
        open().setTimestamptz(parameterIndex, x, cal);
    }

    @Override
    public void setNull(int paramIndex, int sqlType, String typeName) throws SQLException {
        open().setNull(paramIndex, sqlType, typeName);
    }

    @Override
    public ParameterMetaData getParameterMetaData() throws SQLException {
        return read().getParameterMetaData();
    }

    @Override
    public void setURL(int index, URL x) throws SQLException {
        open().setURL(index, x);
    }

    @Override
    public void setOID(int parameterIndex, CUBRIDOID x) throws SQLException {
        open().setOID(parameterIndex, x);
    }

    @Override
    public void setCollection(int parameterIndex, Object[] x) throws SQLException {
        open().setCollection(parameterIndex, x);
    }

    @Override
    public CUBRIDOID executeInsert() throws SQLException {
        return open().executeInsert();
    }

    @Override
    public boolean hasResultSet() {
        return cached.hasResultSet();
    }

    @Override
    public void setBinaryStream(int parameterIndex, InputStream x) throws SQLException {
        open().setBinaryStream(parameterIndex, x);
    }

    @Override
    public void setBinaryStream(int parameterIndex, InputStream x, long length)
            throws SQLException {
        open().setBinaryStream(parameterIndex, x, length);
    }

    @Override
    public void setAsciiStream(int parameterIndex, InputStream x) throws SQLException {
        open().setAsciiStream(parameterIndex, x);
    }

    @Override
    public void setAsciiStream(int parameterIndex, InputStream x, long length) throws SQLException {
        open().setAsciiStream(parameterIndex, x, length);
    }

    @Override
    public void setCharacterStream(int parameterIndex, Reader reader) throws SQLException {
        open().setCharacterStream(parameterIndex, reader);
    }

    @Override
    public void setCharacterStream(int parameterIndex, Reader reader, long length)
            throws SQLException {
        open().setCharacterStream(parameterIndex, reader, length);
    }

    @Override
    public void setNCharacterStream(int parameterIndex, Reader value) throws SQLException {
        open().setNCharacterStream(parameterIndex, value);
    }

    @Override
    public void setNCharacterStream(int parameterIndex, Reader value, long length)
            throws SQLException {
        open().setNCharacterStream(parameterIndex, value, length);
    }

    @Override
    public void setNClob(int parameterIndex, NClob value) throws SQLException {
        open().setNClob(parameterIndex, value);
    }

    @Override
    public void setNClob(int parameterIndex, Reader reader) throws SQLException {
        open().setNClob(parameterIndex, reader);
    }

    @Override
    public void setNClob(int parameterIndex, Reader reader, long length) throws SQLException {
        open().setNClob(parameterIndex, reader, length);
    }

    @Override
    public void setNString(int parameterIndex, String value) throws SQLException {
        open().setNString(parameterIndex, value);
    }

    @Override
    public void setRowId(int parameterIndex, RowId x) throws SQLException {
        open().setRowId(parameterIndex, x);
    }

    @Override
    public void setSQLXML(int parameterIndex, SQLXML xmlObject) throws SQLException {
        open().setSQLXML(parameterIndex, xmlObject);
    }

    @Override
    public void setObject(int parameterIndex, Object x, SQLType targetSqlType) throws SQLException {
        open().setObject(parameterIndex, x, targetSqlType);
    }

    @Override
    public void setObject(int parameterIndex, Object x, SQLType targetSqlType, int scaleOrLength)
            throws SQLException {
        open().setObject(parameterIndex, x, targetSqlType, scaleOrLength);
    }
}
