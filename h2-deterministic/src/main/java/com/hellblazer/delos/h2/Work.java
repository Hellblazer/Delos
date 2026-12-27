/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.h2;

import org.h2.message.DbException;
import org.h2.value.Value;

import java.math.BigDecimal;

/**
 * What a sender's transaction has cost so far, and how much it may. One thread of each member executes the transactions,
 * so one that does not end holds the group, and one that takes more memory than a member has ends it. No clock and no
 * measure of the heap can say when it is enough, since members differ in both. This counts what follows from the state
 * and the statement alone, so that all members refuse a transaction at the same place.
 * <p>
 * A step is about the work of looking at a row. The bytes are those of all that the transaction collects in memory:
 * results, groups, and large values. What is let go of again is not taken off, so they are more than what is held at any
 * time.
 * <p>
 * What is over stays over: a procedure that catches the failure fails again with the next step, and
 * {@link #isOver()} says so at the end.
 * <p>
 * Nothing may be counted that differs between a member that executed all transactions and one that restored a checkpoint.
 * So a value that is read from the store does not count when it is made, as it may be in memory already, see
 * {@link #pause()}.
 *
 * @author hal.hildebrand
 */
public final class Work {
    public static final long DEFAULT_STEPS = 10_000_000;
    public static final long DEFAULT_BYTES = 128L << 20;

    /** Characters or bytes of a value that is not a large object, and of the text of a statement */
    public static final int MAX_LENGTH = 1 << 20;

    /** The memory of an array or a row, with all that is in it. The same value can be in it many times */
    private static final long MAX_COLLECTION = 16L * MAX_LENGTH;

    /** The digits of a number, and the zeros between them and its point. A few characters can stand for a billion zeros */
    private static final int MAX_DIGITS = 1_000;

    /** How far statements can execute each other */
    private static final int MAX_DEPTH = 200;

    /** How far arrays, rows, geometry collections and domains can be in each other. Comparing and converting them goes down as far */
    private static final int MAX_NESTED = 100;

    /** The memory of what stands for a large object */
    private static final int LOB = 140;

    /** Up to this length, a value costs no more than the row it is in */
    private static final int SMALL = 1024;

    /** What compiling a view may take, whoever has it compiled and whatever the limits of the group are */
    private static final long VIEW_STEPS = 2_000_000;
    private static final long VIEW_BYTES = 32L << 20;

    /** The work of what is done apart from the statement that brings it about, see {@link #apart(Runnable)} */
    private static final ThreadLocal<Work> APART = new ThreadLocal<>();

    private final long maxSteps;
    private final long maxBytes;
    private final int  maxLength;
    private       long steps;
    private       long bytes;
    private       long text;
    private       long weight = 1;
    private       int  depth;
    private       int  paused;
    private       int  completing;

    /**
     * @param maxSteps 0 for the default
     * @param maxBytes 0 for the default
     * @param founding true for the genesis, which may do ten times as much
     */
    public Work(long maxSteps, long maxBytes, boolean founding) {
        int times = founding ? 10 : 1;
        this.maxSteps = Math.multiplyExact(maxSteps == 0 ? DEFAULT_STEPS : maxSteps, times);
        this.maxBytes = Math.multiplyExact(maxBytes == 0 ? DEFAULT_BYTES : maxBytes, times);
        this.maxLength = MAX_LENGTH * times;
    }

    private static Work current() {
        var apart = APART.get();
        if (apart != null) {
            return apart;
        }
        var rules = SenderSql.CURRENT.get();
        return rules == null ? null : rules.work();
    }

    private static Work counting() {
        var work = current();
        return work == null || work.paused > 0 ? null : work;
    }

    private static Work limiting() {
        var work = counting();
        return work == null || work.completing > 0 ? null : work;
    }

    /** What is done now is of a transaction, or of a view, and has limits */
    public static boolean isLimited() {
        return limiting() != null;
    }

    /**
     * Compile a view. It is compiled by its creator, by whoever changes what it reads, and when a member restores a
     * checkpoint, and has to be found valid or invalid each time. So it has limits of its own.
     *
     * @param charged true if the statement pays for it as well. It does so when it makes the view, and not when it is the
     *                first to use a view since the member has started, as others are not
     * @return the steps it took
     */
    public static long apart(boolean charged, Runnable action) {
        var outer = APART.get();
        var work = new Work(VIEW_STEPS, VIEW_BYTES, false);
        APART.set(work);
        try {
            action.run();
            work.check();
        } finally {
            if (outer == null) {
                APART.remove();
            } else {
                APART.set(outer);
            }
            if (charged) {
                steps(Math.min(work.steps, VIEW_STEPS));
            }
        }
        return work.steps;
    }

    /**
     * What follows completes a change that has begun, or takes it back. It counts, but is refused only after it: the schema
     * in memory would not be that in the store otherwise, and a member that opens its database again would have another one
     * than the others. Give the result to {@link #completed(Work)}
     */
    public static Work completing() {
        var work = current();
        if (work != null) {
            work.completing++;
        }
        return work;
    }

    public static void completed(Work work) {
        if (work != null) {
            work.completing--;
        }
    }

    /** What it costs to execute a text of this length once. There can be an operation in every four characters of it */
    public static long textSteps(long length) {
        return length >> 7;
    }

    /** A row was looked at. That takes longer the longer the statement is, since it says what is done with the row */
    public static void row() {
        var work = counting();
        if (work != null) {
            work.addSteps(work.weight);
        }
    }

    public static void steps(long steps) {
        if (steps > 0) {
            var work = counting();
            if (work != null) {
                work.addSteps(steps);
            }
        }
    }

    /** These many bytes are collected in memory */
    public static void collect(long bytes) {
        var work = counting();
        if (work != null) {
            work.addSteps(1 + (bytes >> 10));
            work.addBytes(bytes);
        }
    }

    /** This is as far down in others of its kind. Gives the depth back */
    public static int nested(int depth) {
        if (depth > MAX_NESTED && limiting() != null) {
            throw refused("Arrays, rows or domains that are in each other to more than " + MAX_NESTED + " levels");
        }
        return depth;
    }

    /**
     * Also refused for the founders and for local statements. A geometry keeps what was found out about it, so whether a
     * member parses it again differs
     *
     * @param depth how many collections a geometry is in
     * @return the depth
     */
    public static int nestedGeometry(int depth) {
        if (depth > MAX_NESTED) {
            throw refused("Geometry collections that are in each other to more than " + MAX_NESTED + " levels");
        }
        return depth;
    }

    /** The values are collected in memory */
    public static void collect(Value... values) {
        var work = counting();
        if (work != null) {
            var size = memory(values);
            work.addSteps(1 + (size >> 10));
            work.addBytes(size);
        }
    }

    /**
     * A row is written to, or removed from, these many indexes. Until the transaction ends the database keeps what it was as
     * well
     */
    public static void write(int indexes, Value... values) {
        var work = counting();
        if (work != null) {
            var size = memory(values);
            work.addSteps(indexes * (4 + (size >> 10)));
            work.addBytes(size);
        }
    }

    /** A value is read, or searched for, again. Large ones take time each time */
    public static void read(Value... values) {
        var work = counting();
        if (work != null) {
            work.addSteps(memory(values) >> 10);
        }
    }

    /** A value is read by an expression, as it can be for each row */
    public static Value read(Value value) {
        if (value != null) {
            var type = value.getValueType();
            if (type < Value.BOOLEAN || type > Value.ENUM) { // the others are small
                read(new Value[] { value });
            }
        }
        return value;
    }

    /** A value is gone through in a way that takes this many times as long as to compare it */
    public static void process(Value value, int times) {
        var work = counting();
        if (work != null && value != null) {
            work.addSteps(times * (memory(value) >> 10));
        }
    }

    /** There will be a value with these many characters or bytes. Ask before the memory for it is taken */
    public static void length(long length) {
        if (length > SMALL) {
            var work = limiting();
            if (work != null && length > work.maxLength) {
                throw refused("A value of " + length + " characters or bytes");
            }
        }
    }

    /** There is a new value with these many characters or bytes. To make it from others takes a step for each 128 */
    public static void made(int length) {
        if (length >= 128) {
            var work = counting();
            if (work != null) {
                length(length);
                work.addSteps(length >> 7);
                if (length > SMALL) {
                    work.addBytes(length);
                }
            }
        }
    }

    /**
     * There is a new array or row
     *
     * @return the memory of all that is in it, or 0 if that is not known
     */
    public static long made(Value[] values) {
        var work = counting();
        if (work == null) {
            return 0;
        }
        var size = memory(values);
        if (size > Math.min(MAX_COLLECTION, work.maxBytes) && work.completing == 0) {
            throw refused("An array or a row of " + size + " bytes");
        }
        if (values.length > 16) {
            work.addSteps(values.length >> 4);
            work.addBytes(8L * values.length);
        }
        return size;
    }

    /**
     * There is a new number. Refuse it if it has too many digits, or zeros, before more is done with it
     */
    public static BigDecimal number(BigDecimal number) {
        if (number == null) {
            return null;
        }
        var digits = number.precision();
        if ((Math.abs((long) number.scale()) > MAX_DIGITS || digits > MAX_DIGITS) && limiting() != null) {
            throw refused("A number of more than " + MAX_DIGITS + " digits");
        }
        steps(digits >> 5);
        return number;
    }

    /** The text is made a number, which takes the square of its length. Ask before */
    public static String numeral(String text) {
        if (text.length() > SMALL) {
            var work = counting();
            if (work != null) {
                if (text.length() > 2 * MAX_DIGITS && work.completing == 0) {
                    throw refused("A number of " + text.length() + " characters");
                }
                work.addSteps((long) text.length() * text.length() >> 14);
            }
        }
        return text;
    }

    /** The number is made a text */
    public static void print(BigDecimal number) {
        product(number, number);
    }

    /** Two numbers with these many digits are multiplied or divided */
    public static void product(BigDecimal a, BigDecimal b) {
        if (a != null && b != null) {
            steps((long) a.precision() * b.precision() >> 18);
        }
    }

    /** What remains of the first when it is divided by the second. All digits before and after the points are gone through */
    public static void remainder(BigDecimal a, BigDecimal b) {
        steps(1 + ((long) (a.precision() + Math.abs(a.scale())) * (b.precision() + Math.abs(b.scale())) >> 9));
    }

    /** The formats of numbers and times are gone through many times */
    public static void format(String format) {
        if (format != null) {
            if (format.length() > SMALL && limiting() != null) {
                throw refused("A format of " + format.length() + " characters");
            }
            steps((format.length() >> 2) + (format.length() * format.length() >> 11));
        }
    }

    /** One text of this length is searched for in another */
    public static void search(String text, String what) {
        if (text != null && what != null) {
            steps((long) text.length() * what.length() >> 14);
        }
    }

    /** The text of a statement, or of a view that it reads, is parsed */
    public static void parse(String sql) {
        var work = counting();
        if (work != null) {
            if (sql.length() > work.maxLength && work.completing == 0) {
                throw refused("A statement of " + sql.length() + " characters");
            }
            work.addSteps(1 + (sql.length() >> 6));
            work.text += sql.length();
        }
    }

    /** A statement, or a view that it reads, was parsed, and will take this much work to plan, see {@link Nesting} */
    public static void planning(long work) {
        steps(stepsOfPlanning(work));
    }

    public static long stepsOfPlanning(long work) {
        return work >> 8;
    }

    /** All text that was parsed. The difference between two calls is that of a statement with the views it reads */
    public static long parsed() {
        var work = counting();
        return work == null ? 0 : work.text;
    }

    /**
     * A statement starts, perhaps in the midst of another. Give the result to {@link #end(long)}
     *
     * @param text       the length of all text that was parsed for it
     * @param parameters the values it was given
     */
    public static long start(long text, Value... parameters) {
        var work = counting();
        if (work == null) {
            return 1;
        }
        enter();
        var outer = work.weight;
        work.weight = 1 + textSteps(text) + (memory(parameters) >> 9);
        return outer;
    }

    public static void end(long outer) {
        var work = counting();
        if (work != null) {
            work.weight = outer;
            leave();
        }
    }

    /**
     * A statement is executed, perhaps by another: the action of a foreign key, a trigger, a function. Or a part of a
     * pattern or a geometry is gone through, in another one. How far that can go
     * before the stack ends is not the same for all members. Call {@link #leave()} after it, unless this fails
     */
    public static void enter() {
        var work = counting();
        if (work != null) {
            if (work.depth >= MAX_DEPTH && work.completing == 0) {
                throw refused("Statements, actions of foreign keys, checks or patterns that go through each other to more than " + MAX_DEPTH
                              + " levels");
            }
            work.depth++;
        }
    }

    public static void leave() {
        var work = counting();
        if (work != null) {
            work.depth--;
        }
    }

    /**
     * What follows reads from the store, and does so only if it is not in memory yet: it does not count. Give the result
     * to {@link #resume(Work)}
     */
    public static Work pause() {
        var work = current();
        if (work != null) {
            work.paused++;
        }
        return work;
    }

    public static void resume(Work work) {
        if (work != null) {
            work.paused--;
        }
    }

    /**
     * The memory of the values, and the length of the large objects. Those can be in the row or beside it, which is not the
     * same for a member that has restored a checkpoint, and so is what {@link Value#getMemory()} says of them
     */
    public static long memory(Value... values) {
        long size = 0;
        for (var value : values) {
            if (value != null) {
                size += switch (value.getValueType()) {
                    case Value.CLOB -> LOB + value.charLength();
                    case Value.BLOB -> LOB + value.octetLength();
                    default -> value.getMemory();
                };
            }
        }
        return size + 8L * values.length;
    }

    private static DbException refused(String what) {
        return DbException.getUnsupportedException(what + " in a transaction");
    }

    private void addSteps(long more) {
        steps += more;
        check();
    }

    private void addBytes(long more) {
        bytes += more;
        check();
    }

    private void check() {
        if (completing > 0) {
            return;
        }
        if (steps > maxSteps) {
            throw refused("More than " + maxSteps + " steps");
        }
        if (bytes > maxBytes) {
            throw refused("Collecting more than " + maxBytes + " bytes");
        }
    }

    /** Fail if the transaction has done too much, whatever became of the failure when it did */
    public void end() {
        check();
    }

    public boolean isOver() {
        return steps > maxSteps || bytes > maxBytes;
    }

    public long getSteps() {
        return steps;
    }

    public long getBytes() {
        return bytes;
    }
}
