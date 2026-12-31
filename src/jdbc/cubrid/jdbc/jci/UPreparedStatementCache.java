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
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashSet;

/**
 * The server statements of a connection that a prepare can have without a PREPARE request. Each
 * prepare gets a statement of its own, so nothing one of them binds, batches or reads reaches
 * another; only the handle on the CAS goes from one to the next:
 *
 * <ul>
 *   <li>from a statement the application closed, which is kept here idle, or
 *   <li>from one it left open that needs the CAS no longer: {@link Holder#lendHandle}.
 * </ul>
 *
 * A statement is idle here or in use, never both. The connection's lock guards it.
 */
public class UPreparedStatementCache {

    /** An open statement of the application, over a handle another prepare may get. */
    public interface Holder {
        /**
         * @param closeResult to close the result set this statement still reads from the CAS, and
         *     give the handle then
         * @return a statement as newly prepared over the handle of this one, or null if this one
         *     keeps it
         */
        UStatement lendHandle(boolean closeResult);
    }

    /*
     * How many open statements of one SQL keep a handle each because they still read from the CAS.
     * Statements nested deeper than this over one SQL are not expected; an application that leaves
     * result sets half read and closes nothing gets here with its next prepares.
     */
    static final int READING_PER_SQL_MAX = 25;

    private final int maxSize;

    /* by SQL and prepare flags, the one closed last at the end */
    private final HashMap<String, ArrayList<UStatement>> idleOf =
            new HashMap<String, ArrayList<UStatement>>();

    /* all of them, the one closed longest ago first */
    private final LinkedHashSet<UStatement> idle = new LinkedHashSet<UStatement>();

    /* the open ones that have a handle, the one prepared last at the end */
    private final HashMap<String, ArrayList<Holder>> holdersOf =
            new HashMap<String, ArrayList<Holder>>();

    public UPreparedStatementCache(int maxSize) {
        this.maxSize = maxSize;
    }

    /**
     * A statement over a handle prepared with this SQL and these flags, or null if a PREPARE is
     * needed: every open statement of the SQL still reads its result from the CAS.
     */
    public UStatement take(String sql, byte prepareFlag) {
        String key = key(sql, prepareFlag);

        ArrayList<UStatement> closed = idleOf.get(key);
        while (closed != null) {
            UStatement stmt = closed.remove(closed.size() - 1);
            if (closed.isEmpty()) {
                idleOf.remove(key);
                closed = null;
            }
            idle.remove(stmt);
            if (stmt.isReusable()) {
                return stmt;
            }
            stmt.closeIdle();
        }

        ArrayList<Holder> open = holdersOf.get(key);
        if (open == null) {
            return null;
        }
        for (int i = open.size() - 1; i >= 0; i--) {
            UStatement stmt = open.get(i).lendHandle(false);
            if (stmt != null) {
                open.remove(i);
                if (open.isEmpty()) {
                    holdersOf.remove(key);
                }
                return stmt;
            }
        }

        /*
         * Every open statement of the SQL still reads from the CAS. An application that leaves its
         * result sets half read and closes nothing would hold one more handle with each prepare,
         * so past READING_PER_SQL_MAX the statement prepared first gives its handle, and its
         * result set closes.
         */
        if (open.size() >= READING_PER_SQL_MAX) {
            /* a copy: closing a result set may end a transaction, which changes the holders */
            for (Holder eldest : new ArrayList<Holder>(open)) {
                UStatement stmt = eldest.lendHandle(true);
                if (stmt != null) {
                    open = holdersOf.get(key);
                    if (open != null && open.remove(eldest) && open.isEmpty()) {
                        holdersOf.remove(key);
                    }
                    return stmt;
                }
            }
        }
        return null;
    }

    /** An open statement got this handle: a later prepare of the SQL asks it for the handle. */
    public void hold(Holder holder, UStatement stmt) {
        if (maxSize <= 0) {
            return;
        }
        String key = key(stmt.getQuery(), stmt.getPrepareFlag());
        ArrayList<Holder> open = holdersOf.get(key);
        if (open == null) {
            open = new ArrayList<Holder>(1);
            holdersOf.put(key, open);
        }
        if (!open.contains(holder)) {
            open.add(holder);
        }
    }

    /**
     * The application closed the statement. Its handle is kept for the next prepare of the SQL, and
     * the handle kept longest goes if there are too many.
     *
     * @return false if the statement cannot be used again: the caller closes it
     */
    public boolean give(Holder holder, UStatement stmt) {
        String key = key(stmt.getQuery(), stmt.getPrepareFlag());
        ArrayList<Holder> open = holdersOf.get(key);
        if (open != null && open.remove(holder) && open.isEmpty()) {
            holdersOf.remove(key);
        }

        if (maxSize <= 0 || !stmt.hasHandle() || !stmt.clearForReuse()) {
            return false;
        }
        ArrayList<UStatement> closed = idleOf.get(key);
        if (closed == null) {
            closed = new ArrayList<UStatement>(1);
            idleOf.put(key, closed);
        }
        closed.add(stmt);
        idle.add(stmt);

        if (idle.size() > maxSize) {
            UStatement eldest = idle.iterator().next();
            remove(eldest);
            eldest.closeIdle();
        }
        return true;
    }

    /**
     * The end of a transaction freed the handle of an open statement, which has nothing to lend
     * until it prepares again.
     */
    public void release(Holder holder, UStatement stmt) {
        String key = key(stmt.getQuery(), stmt.getPrepareFlag());
        ArrayList<Holder> open = holdersOf.get(key);
        if (open != null && open.remove(holder) && open.isEmpty()) {
            holdersOf.remove(key);
        }
        stmt.forgetHandle();
    }

    /** Closes the statements whose handle went with the transaction that ended. */
    public void removeUnusable() {
        for (UStatement stmt : new ArrayList<UStatement>(idle)) {
            if (!stmt.isReusable()) {
                remove(stmt);
                stmt.closeIdle();
            }
        }
    }

    public void clear() {
        ArrayList<UStatement> all = new ArrayList<UStatement>(idle);
        idle.clear();
        idleOf.clear();
        holdersOf.clear();
        for (UStatement stmt : all) {
            stmt.closeIdle();
        }
    }

    /** The number of idle statements. */
    public int size() {
        return idle.size();
    }

    private void remove(UStatement stmt) {
        idle.remove(stmt);
        String key = key(stmt.getQuery(), stmt.getPrepareFlag());
        ArrayList<UStatement> closed = idleOf.get(key);
        if (closed != null) {
            for (Iterator<UStatement> it = closed.iterator(); it.hasNext(); ) {
                if (it.next() == stmt) {
                    it.remove();
                    break;
                }
            }
            if (closed.isEmpty()) {
                idleOf.remove(key);
            }
        }
    }

    private static String key(String sql, byte prepareFlag) {
        return prepareFlag + ":" + sql;
    }
}
