/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package org.h2.expression.function;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.sql.DriverManager;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Members run on machines with different locales, and what they store must be the same.
 *
 * @author hal.hildebrand
 */
public class DefaultLocaleTest {
    private static final Map<String, String> RESULTS = new LinkedHashMap<>();

    static {
        RESULTS.put("UPPER('title')", "TITLE");
        RESULTS.put("LOWER('TITLE')", "title");
        RESULTS.put("TO_CHAR(1234.5, '9,999.99')", "1,234.50");
        RESULTS.put("TO_CHAR(1234.5, '9G999D99')", "1,234.50");
        RESULTS.put("TO_CHAR(5, 'L9')", "$5");
        RESULTS.put("TO_CHAR(5, 'C9')", "USD5");
        RESULTS.put("TO_CHAR(DATE '2026-03-01', 'FMDAY, DD MONTH Y,YYY')", "SUNDAY, 01 MARCH 2,026");
        RESULTS.put("TO_CHAR(TIMESTAMP '2026-03-01 15:00:00', 'DY MON HH AM')", "SUN MAR 03 PM");
        RESULTS.put("TO_DATE('1 March 2026', 'DD Month YYYY')", "2026-03-01");
        RESULTS.put("FORMATDATETIME(DATE '2026-03-01', 'EEEE d MMMM')", "Sunday 1 March");
        RESULTS.put("CAST(PARSEDATETIME('1 March 2026', 'd MMMM yyyy') AS DATE)", "2026-03-01");
        RESULTS.put("DAYNAME(DATE '2026-03-01')", "Sunday");
        RESULTS.put("DAY_OF_WEEK(DATE '2026-03-01')", "1");
        RESULTS.put("WEEK(DATE '2026-03-01')", "10");
        RESULTS.put("CAST(DATE_TRUNC('WEEK', DATE '2026-03-04') AS DATE)", "2026-03-01");
    }

    private final Locale before = Locale.getDefault();

    @AfterEach
    public void restore() {
        Locale.setDefault(before);
    }

    @ParameterizedTest
    @ValueSource(strings = { "tr-TR", "de-DE", "ar-EG", "ja-JP", "en-GB", "en-US" })
    public void functionsDoNotFollowIt(String locale) throws Exception {
        Locale.setDefault(Locale.forLanguageTag(locale));
        var actual = new LinkedHashMap<String, String>();
        try (var connection = DriverManager.getConnection("jdbc:h2:mem:;MODE=PostgreSQL"); var statement = connection.createStatement()) {
            for (var expression : RESULTS.keySet()) {
                try (var result = statement.executeQuery("SELECT " + expression)) {
                    result.next();
                    actual.put(expression, result.getString(1).trim());
                } catch (Exception e) {
                    actual.put(expression, e.toString());
                }
            }
        }
        assertEquals(RESULTS, actual);
    }
}
