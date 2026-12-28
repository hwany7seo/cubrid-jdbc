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

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;

/**
 * The statements of a connection that the application has closed, kept open on the CAS for the next
 * prepare of the same SQL. A statement is either here or in use, never both: {@link #take} removes
 * it and {@link #give} puts it back. The connection's lock guards it.
 */
public class UPreparedStatementCache {
    private final int maxSize;

    /* the one closed longest ago first */
    private final LinkedHashMap<String, UStatement> idle = new LinkedHashMap<String, UStatement>();

    public UPreparedStatementCache(int maxSize) {
        this.maxSize = maxSize;
    }

    /** An idle statement prepared with this SQL and these flags, or null if there is none. */
    public UStatement take(String sql, byte prepareFlag) {
        UStatement stmt = idle.remove(key(sql, prepareFlag));
        if (stmt != null && !stmt.isReusable()) {
            stmt.closeIdle();
            return null;
        }
        return stmt;
    }

    /**
     * Keeps a statement the application closed, and closes the one it takes the place of.
     *
     * @return false if the statement cannot be used again: the caller closes it
     */
    public boolean give(UStatement stmt) {
        if (maxSize <= 0 || !stmt.clearForReuse()) {
            return false;
        }
        String key = key(stmt.getQuery(), stmt.getPrepareFlag());
        UStatement replaced = idle.remove(key);
        if (replaced == null && idle.size() >= maxSize) {
            Iterator<UStatement> eldest = idle.values().iterator();
            replaced = eldest.next();
            eldest.remove();
        }
        idle.put(key, stmt);
        if (replaced != null) {
            replaced.closeIdle();
        }
        return true;
    }

    /** Closes the statements whose handle went with the transaction that ended. */
    public void removeUnusable() {
        for (Iterator<UStatement> it = idle.values().iterator(); it.hasNext(); ) {
            UStatement stmt = it.next();
            if (!stmt.isReusable()) {
                it.remove();
                stmt.closeIdle();
            }
        }
    }

    public void clear() {
        ArrayList<UStatement> all = new ArrayList<UStatement>(idle.values());
        idle.clear();
        for (UStatement stmt : all) {
            stmt.closeIdle();
        }
    }

    public int size() {
        return idle.size();
    }

    private static String key(String sql, byte prepareFlag) {
        return prepareFlag + ":" + sql;
    }
}
