/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.state;

import deterministic.org.h2.Driver;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Properties;
import java.util.function.DoubleBinaryOperator;

import static org.junit.jupiter.api.Assertions.*;

/**
 * SQL functions return what StrictMath does, which is the same on all processors. What Math returns may differ in the
 * last digit, on some processors only.
 *
 * @author hal.hildebrand
 */
public class ExactMathTest {

    @Test
    public void theLastDigitIsThatOfStrictMath() throws Exception {
        var functions = new LinkedHashMap<String, DoubleBinaryOperator>();
        functions.put("sin(x)", (x, y) -> StrictMath.sin(x));
        functions.put("cos(x)", (x, y) -> StrictMath.cos(x));
        functions.put("tan(x)", (x, y) -> StrictMath.tan(x));
        functions.put("cot(x)", (x, y) -> 1 / StrictMath.tan(x));
        functions.put("asin(1 / x)", (x, y) -> StrictMath.asin(1 / x));
        functions.put("acos(1 / x)", (x, y) -> StrictMath.acos(1 / x));
        functions.put("atan(x)", (x, y) -> StrictMath.atan(x));
        functions.put("atan2(x, y)", StrictMath::atan2);
        functions.put("sinh(x)", (x, y) -> StrictMath.sinh(x));
        functions.put("cosh(x)", (x, y) -> StrictMath.cosh(x));
        functions.put("tanh(1 / x)", (x, y) -> StrictMath.tanh(1 / x));
        functions.put("exp(x)", (x, y) -> StrictMath.exp(x));
        functions.put("ln(x)", (x, y) -> StrictMath.log(x));
        functions.put("log10(x)", (x, y) -> StrictMath.log10(x));
        functions.put("log(y, x)", (x, y) -> StrictMath.log(x) / StrictMath.log(y));
        functions.put("power(x, y)", StrictMath::pow);
        var query = "select " + String.join(", ", functions.keySet())
                    + " from (values (cast(? as double precision), cast(? as double precision))) v(x, y)";
        try (var connection = new Driver().connect("jdbc:h2:mem:", new Properties());
             var statement = connection.prepareStatement(query)) {
            for (int i = 1; i <= 2_000; i++) {
                double x = 1 + i / 100.0;
                double y = 1 + i / 700.0;
                statement.setDouble(1, x);
                statement.setDouble(2, y);
                try (var result = statement.executeQuery()) {
                    assertTrue(result.next());
                    int column = 1;
                    for (var function : functions.entrySet()) {
                        assertEquals(function.getValue().applyAsDouble(x, y), result.getDouble(column++),
                                     function.getKey() + " of " + x + ", " + y);
                    }
                }
            }
        }
    }
}
