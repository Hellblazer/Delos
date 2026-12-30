/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.state;

import com.hellblazer.delos.choam.proto.Transaction;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.state.proto.Txn;
import deterministic.org.h2.util.DateTimeUtils;
import org.joou.ULong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.TimeZone;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Two members in one JVM, the second later, in another time zone and with another language, store the same for these
 * expressions, and refuse the same ones. Other processors, other JDKs and a restart are not covered.
 *
 * @author hal.hildebrand
 */
public class SameAnswerTest {
    private static final DigestAlgorithm DIGEST = DigestAlgorithm.DEFAULT;

    private static final List<String> EXPRESSIONS = List.of(
    "rawtohex(compress(stringtoutf8(repeat('abc', 40))))",
    "rawtohex(compress(stringtoutf8(repeat('abc', 40)), 'DEFLATE'))",
    "rawtohex(compress(stringtoutf8(repeat('abc', 40)), 'deflate l 9'))",
    "rand()", "random()", "rand(7)", "random_uuid()", "secure_rand(8)", "current_timestamp", "now()", "current_time", "current_date", "localtime", "localtimestamp", "curdate()", "curtime()",
    "current_timestamp(9)", "localtimestamp(9)", "dateadd(day, 1, current_date)",
    "datediff(second, timestamp '2000-01-01 00:00:00', localtimestamp)", "dayname(date '2026-12-30')",
    "monthname(date '2026-12-30')", "to_char(timestamp '2026-12-30 01:02:03', 'DAY MONTH DY MON')",
    "to_char(1234567.891, 'L9G999G999D99')", "to_char(1234567.891, 'FM9,999,999.99')", "to_char(1234567.891)",
    "formatdatetime(timestamp '2026-12-30 01:02:03', 'EEEE MMMM d')",
    "formatdatetime(timestamp with time zone '2026-12-30 01:02:03+00', 'yyyy-MM-dd HH:mm z')",
    "parsedatetime('30 December 2026', 'd MMMM yyyy')",
    "cast(timestamp with time zone '2026-12-30 01:02:03+00' as timestamp)",
    "cast(timestamp '2026-07-30 01:02:03' as timestamp with time zone)", "time '01:02:03'",
    "cast(time '01:02:03' as timestamp)", "cast('01:02:03' as time with time zone)", "cast('01:02:03+05:30' as time)",
    "cast('2026-059' as date format 'YYYY-DDD')", "cast('01.02.03.5' as time(1) format 'HH24.MI.SS.FF1')",
    "cast(date '2026-12-30' as timestamp with time zone)", "extract(epoch from timestamp '2026-12-30 01:02:03')",
    "extract(timezone_hour from current_timestamp)", "week(date '2026-01-01')", "day_of_week(date '2026-12-27')",
    "extract(day_of_week from date '2026-12-27')", "date_trunc('week', date '2026-12-30')", "upper('title')",
    "lower('TITLE')", "'title' ilike 'TITLE'", "memory_free()", "memory_used()", "lock_mode()",
    "lock_timeout()", "session_id()", "transaction_id()", "file_read('/etc/hostname')",
    "file_write('x', '/tmp/not-written')", "csvwrite('/tmp/not-written', 'select 1')",
    "nextval('s')", "next value for s", "hash('SHA-256', 'x')", "ora_hash('x')",
    "ora_hash('x', 100, 3)", "database()", "database_path()", "h2version()", "user()", "current_user", "session_user",
    "system_user", "current_schema", "current_path", "current_role", "readonly()", "autocommit()", "cancel_session(1)",
    "zero()", "stringencode('é')", "xmltext('a')", "compress(stringtoutf8('aaaaaaaaaaaaaaaa'))",
    "encrypt('AES', x'00000000000000000000000000000000', stringtoutf8('x'))", "sin(0.7)", "exp(1.1)", "power(2.1, 3.3)",
    "log(2, 9)", "tanh(0.3)", "sqrt(2)", "soundex('robert')", "truncate_value('abc', 2, true)", "estimated_envelope('T', 'ID')",
    "disk_space_used('T')", "array_agg(id) from t", "listagg(id) from t", "any_value(id) from t", "(select id from t limit 1)");

    /** They tell of one member, or reach what only it has */
    private static final Set<String> REFUSED = Set.of("rawtohex(compress(stringtoutf8(repeat('abc', 40)), 'DEFLATE'))",
                                                      "rawtohex(compress(stringtoutf8(repeat('abc', 40)), 'deflate l 9'))",
                                                      "memory_free()", "memory_used()", "lock_mode()", "lock_timeout()",
                                                      "session_id()", "transaction_id()", "file_read('/etc/hostname')",
                                                      "file_write('x', '/tmp/not-written')",
                                                      "csvwrite('/tmp/not-written', 'select 1')", "database()",
                                                      "database_path()", "readonly()", "autocommit()",
                                                      "cancel_session(1)", "estimated_envelope('T', 'ID')",
                                                      "disk_space_used('T')");

    @TempDir
    private File directory;

    @Test
    public void membersStoreTheSame() throws Exception {
        var zone = TimeZone.getDefault();
        var locale = Locale.getDefault();
        try {
            var one = answers("a", TimeZone.getTimeZone("America/Los_Angeles"), Locale.US);
            Thread.sleep(1_100);
            var two = answers("b", TimeZone.getTimeZone("Asia/Kolkata"), Locale.forLanguageTag("tr-TR"));
            var differ = new ArrayList<String>();
            one.forEach((expression, answer) -> {
                if (!answer.equals(two.get(expression))) {
                    differ.add(expression + ": " + answer + " and " + two.get(expression));
                }
            });
            assertEquals(List.of(), differ);
            assertEquals(REFUSED, one.entrySet()
                                     .stream()
                                     .filter(e -> e.getValue().startsWith("refused"))
                                     .map(Map.Entry::getKey)
                                     .collect(Collectors.toSet()), one::toString);
            assertEquals("01:02:03", one.get("time '01:02:03'"));
            assertEquals("1970-01-01 01:02:03", one.get("cast(time '01:02:03' as timestamp)"));
            assertEquals("01:02:03+00", one.get("cast('01:02:03' as time with time zone)"));
            assertEquals("2026-02-28", one.get("cast('2026-059' as date format 'YYYY-DDD')"));
            assertEquals("01:02:03.5", one.get("cast('01.02.03.5' as time(1) format 'HH24.MI.SS.FF1')"));
        } finally {
            TimeZone.setDefault(zone);
            Locale.setDefault(locale);
            DateTimeUtils.resetCalendar();
        }
    }

    private Map<String, String> answers(String name, TimeZone zone, Locale locale) throws Exception {
        TimeZone.setDefault(zone);
        Locale.setDefault(locale);
        DateTimeUtils.resetCalendar();
        var answers = new LinkedHashMap<String, String>();
        var state = new SqlStateMachine(DIGEST.getOrigin(), "jdbc:h2:file:" + new File(directory, name).getAbsolutePath(),
                                        new Properties(), new File(directory, name + "-checkpoints"));
        try {
            state.getExecutor()
                 .genesis(DIGEST.getOrigin(), List.of(
                 transaction("create table t(id int primary key)", "insert into t values (3), (1), (2)",
                             "create sequence s", "create table answer(n int primary key, v varchar)")));
            var n = 0;
            for (var expression : EXPRESSIONS) {
                n++;
                String answer;
                try {
                    execute(state, n, transaction("insert into answer select " + n + ", cast(" + (
                    expression.endsWith(" from t") ? expression.substring(0, expression.length() - 7) + " as varchar) from t"
                                                   : expression + " as varchar)")));
                    try (var reader = state.newConnection(); var statement = reader.createStatement();
                         var rows = statement.executeQuery("select v from answer where n = " + n)) {
                        assertTrue(rows.next());
                        answer = rows.getString(1);
                    }
                } catch (ExecutionException e) {
                    var cause = (Throwable) e;
                    while (cause.getCause() != null) {
                        cause = cause.getCause();
                    }
                    answer = "refused: " + String.valueOf(cause.getMessage()).lines().findFirst().orElse("");
                }
                answers.put(expression, String.valueOf(answer));
            }
        } finally {
            state.close();
        }
        return answers;
    }

    private void execute(SqlStateMachine state, int height, Transaction transaction) throws Exception {
        var block = ULong.valueOf(height);
        Digest hash = DIGEST.digest(block.toString());
        var completion = new CompletableFuture<Object>();
        state.getExecutor().beginBlock(block, hash);
        state.getExecutor().execute(0, DIGEST.getOrigin(), transaction, completion);
        state.getExecutor().endBlock(block, hash);
        completion.get();
    }

    private static Transaction transaction(String... sql) {
        return Transaction.newBuilder()
                          .setContent(Txn.newBuilder().setBatch(Mutator.batch(sql)).build().toByteString())
                          .build();
    }
}
