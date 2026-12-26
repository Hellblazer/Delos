/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.h2;

import org.h2.message.DbException;

/**
 * How deep the statement that a parser reads is nested, and how high the tree is that it makes of it. The parser, and
 * later the planner and the execution, call themselves for each level. How many levels fit on the stack of a thread
 * depends on how far the code is compiled, so members would differ on a statement that comes near its end. A transaction
 * is refused long before, at the same place by all.
 * <p>
 * The height is counted for a chain such as 1 + 1 + 1 as well: it is read in a loop, but its tree has a level for each
 * operator. Where the height is not known exactly it is taken as higher.
 *
 * @author hal.hildebrand
 */
public final class Nesting {
    /** Levels that the parser goes down. A pair of parentheses takes two */
    public static final int MAX_DEPTH = 200;

    /** Levels of the tree of a statement */
    public static final int MAX_HEIGHT = 1000;

    /**
     * How often the queries of views and derived tables are planned for a statement. Each is planned twice for each time
     * that the query around it is, so this doubles with each view on a view
     */
    public static final int MAX_PLANS = 2000;

    /** The levels that a query counts for: it takes the parser and the execution more calls than an operator */
    private static final int QUERY = 3;

    private int depth;
    private int height;
    private int plans;

    /** What is read next is one level below. Give the result to {@link #leave(int)} after it */
    public int enter() {
        return enter(1);
    }

    public void leave(int outer) {
        leave(outer, 1);
    }

    /** {@link #enter()}, for a query */
    public int enterQuery() {
        return enter(QUERY);
    }

    public void leaveQuery(int outer) {
        leave(outer, QUERY);
    }

    /** All that was read on this level becomes the operand of another operator */
    public void chain() {
        height++;
        check();
    }

    /** Two queries that were read become one, as by UNION */
    public void chainQuery() {
        height += QUERY;
        check();
    }

    /** What is read next is the query of a derived table. Give the result to {@link #leaveTable(int)} after it */
    public int enterTable() {
        var outer = plans;
        plans = 0;
        return outer;
    }

    public void leaveTable(int outer) {
        var inner = plans;
        plans = outer;
        table(height, inner);
    }

    /** What was read is a view, or will be one, with a query of this height, and as many plans for each time it is read */
    public void table(int height, int plans) {
        this.height = Math.max(this.height, height + QUERY);
        this.plans = (int) Math.min(Integer.MAX_VALUE, this.plans + 2L * plans + 1);
        check();
        if (this.plans > MAX_PLANS) {
            refuse("views and derived tables that are planned more than " + MAX_PLANS + " times");
        }
    }

    public int height() {
        return height;
    }

    public int plans() {
        return plans;
    }

    public void reset() {
        depth = 0;
        height = 0;
        plans = 0;
    }

    private int enter(int levels) {
        depth += levels;
        if (depth > MAX_DEPTH) {
            refuse("nesting of more than " + MAX_DEPTH + " levels");
        }
        var outer = height;
        height = 0;
        return outer;
    }

    private void leave(int outer, int levels) {
        depth -= levels;
        height = Math.max(outer, height + levels);
        check();
    }

    private void check() {
        if (depth + height > MAX_HEIGHT) {
            refuse("nesting of more than " + MAX_HEIGHT + " levels");
        }
    }

    private static void refuse(String what) {
        if (SenderSql.CURRENT.get() != null) {
            throw DbException.getUnsupportedException(what + " in a transaction");
        }
    }
}
