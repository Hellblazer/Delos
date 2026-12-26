/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.state;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Array;
import java.sql.CallableStatement;
import java.sql.Date;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Time;
import java.time.LocalDate;
import java.time.LocalTime;

/**
 * java.sql.Date and java.sql.Time are the day and the time of day in the zone of this process. The database has the zone
 * UTC, on every member, and H2 would convert between the two: a date became the day before, or after. These go by the
 * day and time they show.
 */
final class LocalTimes {

    private LocalTimes() {
    }

    /** @return what to store for the object */
    static Object toLocal(Object x) {
        return switch (x) {
            case Date date -> date.toLocalDate();
            case Time time -> time.toLocalTime().plusNanos(Math.floorMod(time.getTime(), 1000L) * 1_000_000);
            case null, default -> x;
        };
    }

    static Object object(CallableStatement call, int i) throws SQLException {
        var x = call.getObject(i);
        if (isLazy(x)) {
            readAll(call.getObject(i));
        }
        return switch (x) {
            case Date date -> Date.valueOf(call.getObject(i, LocalDate.class));
            case Time time -> time(call.getObject(i, LocalTime.class));
            case null, default -> x;
        };
    }

    /** @return the rows, for a row set to copy */
    static ResultSet of(ResultSet rows) {
        return (ResultSet) Proxy.newProxyInstance(LocalTimes.class.getClassLoader(), new Class<?>[] { ResultSet.class },
                                                  (proxy, method, args) -> {
            try {
                var x = method.invoke(rows, args);
                if (!method.getName().equals("getObject") || args.length != 1) {
                    return x;
                }
                var column = args[0] instanceof Integer i ? i : rows.findColumn((String) args[0]);
                if (isLazy(x)) {
                    readAll(rows.getObject(column));
                }
                return switch (x) {
                    case Date date -> Date.valueOf(rows.getObject(column, LocalDate.class));
                    case Time time -> time(rows.getObject(column, LocalTime.class));
                    case null, default -> x;
                };
            } catch (InvocationTargetException e) {
                throw e.getTargetException();
            }
        });
    }

    /** What is in an array or a row is read when it is asked for, which may be long after the transaction */
    private static boolean isLazy(Object x) {
        return x instanceof Array || x instanceof ResultSet;
    }

    /** Read all there is in an array or a row, at any depth, so that what the transaction must not read is refused in it */
    private static void readAll(Object x) throws SQLException {
        switch (x) {
            case Array array -> readAll(array.getArray());
            case Object[] elements -> {
                for (var element : elements) {
                    readAll(element);
                }
            }
            case ResultSet row -> {
                while (row.next()) {
                    for (int i = 1; i <= row.getMetaData().getColumnCount(); i++) {
                        readAll(row.getObject(i));
                    }
                }
            }
            case null, default -> {
            }
        }
    }

    private static Time time(LocalTime time) {
        return new Time(Time.valueOf(time).getTime() + time.getNano() / 1_000_000);
    }
}
