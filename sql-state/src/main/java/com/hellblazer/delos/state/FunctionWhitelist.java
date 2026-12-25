/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.state;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Enforces function whitelist for deterministic SQL execution in Byzantine fault-tolerant systems.
 * <p>
 * <strong>CRITICAL REQUIREMENT:</strong> All replicas must execute identical SQL with identical
 * results. Non-deterministic functions (RAND, CURRENT_TIMESTAMP, FILE_READ, etc.) cause consensus
 * divergence and must be rejected at parse time.
 * <p>
 * <strong>Usage:</strong>
 * <pre>
 * FunctionWhitelist.validate(sql);  // Throws SQLException if forbidden functions found
 * </pre>
 * <p>
 * Related: Delos-a5g5 (Function whitelist enforcement), Delos-21jp (H2 function audit)
 *
 * @author hal.hildebrand
 */
public class FunctionWhitelist {

    /**
     * Pattern to extract function calls from SQL.
     * Matches: FUNCTION_NAME(
     * Excludes: Table names, column names in FROM/JOIN clauses
     */
    private static final Pattern FUNCTION_PATTERN = Pattern.compile(
        "\\b([A-Z_][A-Z0-9_]*)\\s*\\(",
        Pattern.CASE_INSENSITIVE
    );

    // Literals and quoted identifiers are one token each, so nothing inside them is read as syntax
    private static final Pattern TOKEN = Pattern.compile(
        "'(?:[^']++|'')*+'|\"(?:[^\"]++|\"\")*+\"|[\\p{L}\\p{N}_$]++|\\S"
    );

    // The words that may stand between CREATE and TABLE, VIEW or INDEX
    private static final Set<String> CREATE_MODIFIERS = Set.of("OR", "REPLACE", "FORCE", "CACHED", "MEMORY", "TEMPORARY",
                                                               "TEMP", "LOCAL", "GLOBAL", "MATERIALIZED", "UNIQUE",
                                                               "HASH", "SPATIAL", "NULLS", "DISTINCT");

    // The words that make up the names of column types
    private static final Set<String> TYPE_WORDS = Set.of("INTEGER", "INT", "BIGINT", "SMALLINT", "TINYINT", "DECIMAL",
                                                         "DEC", "NUMERIC", "NUMBER", "DECFLOAT", "FLOAT", "REAL",
                                                         "DOUBLE", "PRECISION", "CHARACTER", "CHAR", "VARCHAR",
                                                         "VARCHAR_IGNORECASE", "VARCHAR_CASESENSITIVE", "NCHAR",
                                                         "NVARCHAR", "NATIONAL", "VARYING", "LARGE", "OBJECT", "CLOB",
                                                         "NCLOB", "BLOB", "BINARY", "VARBINARY", "DATE", "TIME",
                                                         "TIMESTAMP", "DATETIME", "BOOLEAN", "BIT", "ARRAY", "UUID",
                                                         "JSON", "GEOMETRY", "ENUM", "JAVA_OBJECT", "OTHER");

    /**
     * FORBIDDEN FUNCTIONS - Non-deterministic operations.
     * <p>
     * These functions produce different results across replicas and MUST NOT be used:
     * <ul>
     *   <li><strong>Random/UUID:</strong> RAND, RANDOM, RANDOM_UUID, SECURE_RAND</li>
     *   <li><strong>Time:</strong> CURRENT_TIMESTAMP, NOW, SYSDATE, SYSTIMESTAMP, LOCALTIME, LOCALTIMESTAMP</li>
     *   <li><strong>System:</strong> MEMORY, MEMORY_FREE, MEMORY_USED, SESSION_ID</li>
     *   <li><strong>File I/O:</strong> FILE_READ, FILE_WRITE, CSVREAD, CSVWRITE, LINK_SCHEMA</li>
     *   <li><strong>Identity:</strong> IDENTITY, SCOPE_IDENTITY (use application-generated IDs)</li>
     *   <li><strong>Hash:</strong> HASH (uses Object.hashCode() which varies by JVM)</li>
     * </ul>
     * <p>
     * <strong>Use deterministic alternatives instead:</strong>
     * <ul>
     *   <li>Time: Use BlockClock via application layer (height + tx index)</li>
     *   <li>Random: Use SecureRandom with deterministic seed (via application layer)</li>
     *   <li>Identity: Generate IDs in application layer before SQL execution</li>
     * </ul>
     */
    private static final Set<String> FORBIDDEN_FUNCTIONS = Set.of(
        // Random/UUID
        "RAND", "RANDOM", "RANDOM_UUID", "SECURE_RAND",

        // Time (all wall-clock time functions)
        "CURRENT_TIMESTAMP", "NOW", "SYSDATE", "SYSTIMESTAMP",
        "CURRENT_TIME", "CURRENT_DATE", "LOCALTIME", "LOCALTIMESTAMP",
        "DATEADD", "DATEDIFF", "DAYNAME", "MONTHNAME",

        // System introspection
        "MEMORY", "MEMORY_FREE", "MEMORY_USED", "LOCK_TIMEOUT",
        "SESSION_ID", "TRANSACTION_ID", "LOCK_MODE",

        // File I/O
        "FILE_READ", "FILE_WRITE", "CSVREAD", "CSVWRITE",
        "LINK_SCHEMA", "COPY",

        // Identity/Sequence (non-deterministic across replicas)
        "IDENTITY", "SCOPE_IDENTITY", "CURRVAL", "NEXTVAL",

        // Hash (Object.hashCode varies)
        "HASH", "ORA_HASH",

        // Database metadata (varies per replica)
        "DATABASE", "DATABASE_PATH", "H2VERSION",

        // User/Session context (varies per connection)
        "USER", "CURRENT_USER", "SESSION_USER"
    );

    /**
     * ALLOWED FUNCTIONS - Deterministic operations safe for Byzantine consensus.
     * <p>
     * These functions produce identical results given identical inputs:
     * <ul>
     *   <li><strong>String:</strong> CONCAT, SUBSTRING, UPPER, LOWER, TRIM, LENGTH, REPLACE, etc.</li>
     *   <li><strong>Math:</strong> ABS, CEIL, FLOOR, ROUND, MOD, POWER, SQRT, etc.</li>
     *   <li><strong>Aggregates:</strong> SUM, COUNT, AVG, MIN, MAX, STDDEV, VARIANCE, etc.</li>
     *   <li><strong>Type conversion:</strong> CAST, CONVERT, TO_CHAR, TO_NUMBER, TO_DATE, etc.</li>
     *   <li><strong>Conditional:</strong> CASE, COALESCE, NULLIF, NVL, DECODE, etc.</li>
     * </ul>
     */
    private static final Set<String> ALLOWED_FUNCTIONS = Set.of(
        // String functions
        "CONCAT", "CONCAT_WS", "SUBSTRING", "SUBSTR", "LEFT", "RIGHT",
        "UPPER", "LOWER", "TRIM", "LTRIM", "RTRIM", "LENGTH", "CHAR_LENGTH",
        "REPLACE", "TRANSLATE", "INSERT", "REPEAT", "SPACE", "REVERSE",
        "POSITION", "LOCATE", "INSTR", "ASCII", "CHR", "CHAR",
        "LPAD", "RPAD", "SOUNDEX", "DIFFERENCE",

        // Math functions
        "ABS", "CEIL", "CEILING", "FLOOR", "ROUND", "TRUNCATE", "TRUNC",
        "MOD", "POWER", "SQRT", "EXP", "LN", "LOG", "LOG10",
        "DEGREES", "RADIANS", "SIN", "COS", "TAN", "ASIN", "ACOS", "ATAN",
        "ATAN2", "SINH", "COSH", "TANH", "SIGN", "PI",

        // Aggregate functions
        "SUM", "COUNT", "AVG", "MIN", "MAX", "STDDEV_POP", "STDDEV_SAMP",
        "VAR_POP", "VAR_SAMP", "VARIANCE", "EVERY", "SOME", "ANY",
        "BIT_AND", "BIT_OR", "BIT_XOR", "BOOL_AND", "BOOL_OR",
        "GROUP_CONCAT", "STRING_AGG", "ARRAY_AGG", "MEDIAN",

        // Type conversion
        "CAST", "CONVERT", "TO_CHAR", "TO_NUMBER", "TO_DATE", "TO_TIMESTAMP",
        "HEXTORAW", "RAWTOHEX", "STRINGTOUTF8", "UTF8TOSTRING",

        // Conditional
        "CASE", "COALESCE", "NULLIF", "NVL", "NVL2", "DECODE",
        "IFNULL", "ISNULL", "GREATEST", "LEAST",

        // Date/Time (deterministic parsing, not current time)
        "DATE", "TIME", "TIMESTAMP", "PARSEDATETIME", "FORMATDATETIME",
        "EXTRACT", "YEAR", "QUARTER", "MONTH", "WEEK", "DAY",
        "HOUR", "MINUTE", "SECOND", "DAYOFWEEK", "DAYOFMONTH", "DAYOFYEAR",

        // Comparison
        "EQUALS", "GREATER", "LESS",

        // Bitwise
        "BITAND", "BITOR", "BITXOR", "BITNOT", "BITGET", "BITSET",

        // Array (deterministic operations)
        "ARRAY", "CARDINALITY",

        // Compression (deterministic)
        "COMPRESS", "EXPAND",

        // Encoding (deterministic)
        "ENCRYPT", "DECRYPT",

        // Table functions (some are deterministic)
        "TABLE", "UNNEST"
    );

    /**
     * Validates SQL statement against function whitelist.
     * <p>
     * Throws SQLException if any forbidden function is detected.
     *
     * @param sql SQL statement to validate
     * @throws SQLException if forbidden functions found or if sql is null
     */
    public static void validate(String sql) throws SQLException {
        validate(sql, false);
    }

    /**
     * Validates, reading the parentheses of table, index and view DDL as syntax rather than as calls if asked to. What
     * an SQL statement may run is replicated behaviour, so members ask for this only once they all can.
     *
     * @param sql     SQL statement to validate
     * @param readDdl whether to recognise the column lists and type lengths of DDL
     * @throws SQLException if forbidden functions found or if sql is null
     */
    static void validate(String sql, boolean readDdl) throws SQLException {
        if (sql == null || sql.isBlank()) {
            throw new SQLException("SQL statement cannot be null or empty");
        }

        String sqlUpper = sql.toUpperCase(Locale.ROOT);

        // Check for forbidden functions that may not have parentheses
        for (String forbiddenFunc : FORBIDDEN_FUNCTIONS) {
            // Match word boundaries to avoid false positives
            Pattern pattern = Pattern.compile("\\b" + forbiddenFunc + "\\b");
            Matcher matcher = pattern.matcher(sqlUpper);
            if (matcher.find()) {
                // Additional context check: is it after FROM or JOIN? (table name, not function)
                int position = matcher.start();
                String before = sqlUpper.substring(Math.max(0, position - 10), position);
                if (before.matches(".*\\b(FROM|JOIN)\\s*$")) {
                    continue; // It's a table name, not a function
                }

                throw new SQLException(String.format(
                    "Forbidden non-deterministic function: %s\n" +
                    "This function produces different results across replicas, causing consensus divergence.\n" +
                    "\n" +
                    "Alternatives:\n" +
                    "  - For time: Use BlockClock via application layer (height + tx index)\n" +
                    "  - For random: Use SecureRandom with deterministic seed (via application layer)\n" +
                    "  - For identity: Generate IDs in application layer before SQL\n" +
                    "\n" +
                    "See h2-deterministic/RISKS.md for details.\n" +
                    "Related: Delos-a5g5 (Function whitelist enforcement)",
                    forbiddenFunc
                ));
            }
        }

        Set<Integer> syntax = readDdl ? ddlSyntax(sql) : Set.of();

        // Extract all function calls (with parentheses) from SQL
        Matcher matcher = FUNCTION_PATTERN.matcher(sql);
        while (matcher.find()) {
            String functionName = matcher.group(1).toUpperCase(Locale.ROOT);
            int position = matcher.start();

            // Skip SQL keywords that look like functions but aren't
            if (isKeyword(functionName)) {
                continue;
            }

            // Get context before function name
            String before = sqlUpper.substring(Math.max(0, position - 10), position);

            // Check if function is explicitly forbidden (check BEFORE context checks)
            // Forbidden functions are never allowed, even in FROM/JOIN clauses
            if (FORBIDDEN_FUNCTIONS.contains(functionName)) {
                throw new SQLException(String.format(
                    "Forbidden non-deterministic function: %s()\n" +
                    "This function produces different results across replicas, causing consensus divergence.\n" +
                    "\n" +
                    "Alternatives:\n" +
                    "  - For time: Use BlockClock via application layer (height + tx index)\n" +
                    "  - For random: Use SecureRandom with deterministic seed (via application layer)\n" +
                    "  - For identity: Generate IDs in application layer before SQL\n" +
                    "\n" +
                    "See h2-deterministic/RISKS.md for details.\n" +
                    "Related: Delos-a5g5 (Function whitelist enforcement)",
                    functionName
                ));
            }

            // Skip a name that DDL syntax puts before a parenthesis
            if (syntax.contains(position)) {
                continue;
            }

            // Skip if it's a table name (after FROM, JOIN, or INTO)
            if (before.matches(".*\\b(FROM|JOIN|INTO)\\s*$")) {
                continue;
            }

            // Skip if it's a type name in CAST/CONVERT
            if (isTypeName(functionName) && before.matches(".*\\b(AS|TO)\\s*$")) {
                continue;
            }

            // Check if function is explicitly allowed
            if (!ALLOWED_FUNCTIONS.contains(functionName)) {
                // Unknown function - conservative rejection
                throw new SQLException(String.format(
                    "Unknown function: %s()\n" +
                    "This function is not in the approved whitelist for deterministic execution.\n" +
                    "\n" +
                    "If this function is deterministic, add it to FunctionWhitelist.ALLOWED_FUNCTIONS.\n" +
                    "If non-deterministic, use application-layer alternative.\n" +
                    "\n" +
                    "Related: Delos-a5g5 (Function whitelist enforcement)",
                    functionName
                ));
            }
        }
    }

    /**
     * Where, in a single CREATE TABLE, INDEX or VIEW or ALTER TABLE statement, a name is followed by a parenthesis that
     * belongs to the DDL: a column list, a constraint or the length of a column's type. This is not a parser; whatever
     * it does not recognise is left to be read as a call.
     *
     * @return the offsets in the statement of those names
     */
    private static Set<Integer> ddlSyntax(String sql) {
        var ddl = new Ddl(sql);
        if (ddl.tokens.isEmpty()) {
            return Set.of();
        }
        if (ddl.is(0, "CREATE")) {
            var i = 1;
            while (CREATE_MODIFIERS.contains(ddl.at(i))) {
                i++;
            }
            var kind = ddl.at(i);
            i = ddl.skip(i + 1, "IF", "NOT", "EXISTS");
            switch (kind) {
                case "TABLE" -> {
                    var name = ddl.name(i);
                    if (ddl.mark(name, name + 1)) {
                        ddl.columns(name + 1);
                        ddl.constraints();
                    }
                }
                case "VIEW" -> {
                    var name = ddl.name(i);
                    ddl.mark(name, name + 1);
                }
                case "INDEX" -> {
                    var on = ddl.is(i, "ON") ? i : ddl.name(i) + 1;
                    if (ddl.is(on, "ON")) {
                        var table = ddl.name(on + 1);
                        ddl.mark(table, table + 1);
                    }
                }
                default -> {
                }
            }
        } else if (ddl.is(0, "ALTER") && ddl.is(1, "TABLE")) {
            var action = ddl.name(ddl.skip(2, "IF", "EXISTS")) + 1;
            if (ddl.is(action, "ADD")) {
                if (ddl.mark(action, action + 1)) {
                    ddl.columns(action + 1);
                } else {
                    var column = ddl.skip(ddl.skip(action + 1, "COLUMN"), "IF", "NOT", "EXISTS");
                    ddl.type(column + 1);
                }
            } else if (ddl.is(action, "ALTER")) {
                var column = ddl.skip(ddl.skip(action + 1, "COLUMN"), "IF", "EXISTS");
                ddl.type(ddl.skip(ddl.skip(column + 1, "SET", "DATA", "TYPE"), "TYPE"));
            }
            ddl.constraints();
        }
        return ddl.syntax;
    }

    /**
     * Checks if a token is a SQL type name (not a function).
     */
    private static boolean isTypeName(String token) {
        return switch (token) {
            case "INTEGER", "INT", "BIGINT", "SMALLINT", "TINYINT",
                 "DECIMAL", "NUMERIC", "FLOAT", "REAL", "DOUBLE",
                 "VARCHAR", "CHAR", "CLOB", "BLOB", "BINARY", "VARBINARY",
                 "DATE", "TIME", "TIMESTAMP", "BOOLEAN", "BIT",
                 "ARRAY", "UUID", "JSON", "GEOMETRY" -> true;
            default -> false;
        };
    }

    /**
     * Checks if a token is a SQL keyword (not a function).
     * <p>
     * Keywords that may be followed by '(' but are not functions:
     * SELECT, INSERT, UPDATE, DELETE, FROM, WHERE, JOIN, etc.
     */
    private static boolean isKeyword(String token) {
        return switch (token) {
            case "SELECT", "INSERT", "UPDATE", "DELETE", "FROM", "WHERE",
                 "JOIN", "INNER", "OUTER", "LEFT", "RIGHT", "FULL", "CROSS",
                 "ON", "USING", "GROUP", "ORDER", "HAVING", "LIMIT", "OFFSET",
                 "UNION", "INTERSECT", "EXCEPT", "WITH", "AS", "DISTINCT",
                 "ALL", "EXISTS", "IN", "NOT", "AND", "OR", "BETWEEN",
                 "VALUES", "SET", "CREATE", "ALTER", "DROP", "TRUNCATE",
                 "GRANT", "REVOKE", "BEGIN", "COMMIT", "ROLLBACK",
                 "IF", "THEN", "ELSE", "END", "LOOP", "WHILE", "FOR" -> true;
            default -> false;
        };
    }

    /**
     * Returns immutable set of forbidden functions for testing/documentation.
     */
    public static Set<String> getForbiddenFunctions() {
        return Set.copyOf(FORBIDDEN_FUNCTIONS);
    }

    /**
     * Returns immutable set of allowed functions for testing/documentation.
     */
    public static Set<String> getAllowedFunctions() {
        return Set.copyOf(ALLOWED_FUNCTIONS);
    }

    /**
     * The tokens of one DDL statement, and the names found to be syntax
     */
    private static class Ddl {
        private final List<String>  tokens  = new ArrayList<>();
        private final List<Integer> offsets = new ArrayList<>();
        private final Set<Integer>  syntax  = new HashSet<>();

        // A statement with a comment, a second statement or quoting that is not read here has no tokens
        private Ddl(String sql) {
            var matcher = TOKEN.matcher(sql);
            var end = -1;
            while (matcher.find()) {
                var token = matcher.group().toUpperCase(Locale.ROOT);
                var comment = matcher.start() == end && (token.equals("-") && last().equals("-") || (
                token.equals("*") || token.equals("/")) && last().equals("/"));
                if (comment || last().equals(";") || token.contains("$$") || token.equals("`") || token.equals("'")
                || token.equals("\"")) {
                    tokens.clear();
                    return;
                }
                tokens.add(token);
                offsets.add(matcher.start());
                end = matcher.end();
            }
        }

        private String last() {
            return tokens.isEmpty() ? "" : tokens.getLast();
        }

        private String at(int i) {
            return i >= 0 && i < tokens.size() ? tokens.get(i) : "";
        }

        // Every item of the column list opened at the parenthesis: a column's name, then perhaps its type
        private void columns(int open) {
            var depth = 0;
            for (var i = open; i < tokens.size(); i++) {
                var token = at(i);
                if (token.equals("(")) {
                    depth++;
                } else if (token.equals(")")) {
                    depth--;
                }
                if (depth == 0) {
                    return;
                }
                if (i == open || depth == 1 && token.equals(",")) {
                    type(i + 2);
                }
            }
        }

        private void constraints() {
            for (var i = 0; i < tokens.size(); i++) {
                switch (at(i)) {
                    case "CHECK", "UNIQUE", "DEFAULT" -> mark(i, i + 1);
                    case "KEY" -> {
                        if (is(i - 1, "PRIMARY") || is(i - 1, "FOREIGN")) {
                            mark(i, i + 1);
                        }
                    }
                    case "REFERENCES" -> {
                        var table = name(i + 1);
                        mark(table, table + 1);
                    }
                    default -> {
                    }
                }
            }
        }

        private boolean is(int i, String word) {
            return at(i).equals(word);
        }

        // Record the name as syntax if a parenthesis follows it
        private boolean mark(int name, int open) {
            if (!is(open, "(") || name >= tokens.size()) {
                return false;
            }
            syntax.add(offsets.get(name));
            return true;
        }

        // The last token of the, perhaps qualified, name that starts here
        private int name(int i) {
            while (is(i + 1, ".")) {
                i += 2;
            }
            return i;
        }

        private int skip(int i, String... words) {
            for (var w = 0; w < words.length; w++) {
                if (!is(i + w, words[w])) {
                    return i;
                }
            }
            return i + words.length;
        }

        // The words of a type that starts here: the last of them may take a length in parentheses
        private void type(int from) {
            var i = from;
            while (TYPE_WORDS.contains(at(i))) {
                i++;
            }
            if (i > from) {
                mark(i - 1, i);
            }
        }
    }
}
