/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.model;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Each block of docs/API_REFERENCE.md marked "&lt;!-- example: x --&gt;" is, line for line, the text between
 * "// example:x" and "// end:x" in a test source that is compiled with its module. Change both together
 */
public class ApiReferenceSyncTest {

    private static final List<String> SOURCES = List.of(
    "cryptography/src/test/java/com/hellblazer/delos/cryptography/ApiReferenceExamplesTest.java",
    "stereotomy/src/test/java/com/hellblazer/delos/stereotomy/ApiReferenceExamplesTest.java",
    "tron/src/test/java/com/chiralbehaviors/tron/ApiReferenceExamplesTest.java",
    "delphinius/src/test/java/com/hellblazer/delos/delphinius/ApiReferenceExamplesTest.java",
    "gorgoneion-client/src/test/java/com/hellblazer/delos/gorgoneion/client/ApiReferenceExamplesTest.java",
    "model/src/test/java/com/hellblazer/delos/model/ApiReferenceClusterExamplesTest.java",
    "model/src/test/java/com/hellblazer/delos/model/ApiReferenceChoamExample.java");

    private static final Set<String> EXAMPLES = Set.of("choam", "session", "sql-state-machine", "digest", "signer",
                                                       "context", "stereotomy", "gorgoneion", "fsm", "oracle",
                                                       "initialize-cluster-imports", "initialize-cluster",
                                                       "submit-transaction", "query", "handle-failures");

    private static final Pattern BLOCK  = Pattern.compile("<!-- example: ([a-z-]+) -->\\R```java\\R(.*?)\\R```",
                                                          Pattern.DOTALL);
    private static final Pattern REGION = Pattern.compile("// example:([a-z-]+)\\R(.*?)// end:\\1(?![a-z-])",
                                                          Pattern.DOTALL);

    @Test
    public void theDocumentShowsTheCompiledExamples() throws IOException {
        var root = Path.of("..");
        var documented = new HashMap<String, List<String>>();
        var blocks = BLOCK.matcher(Files.readString(root.resolve("docs/API_REFERENCE.md")));
        while (blocks.find()) {
            assertNull(documented.put(blocks.group(1), lines(blocks.group(2))), "marked twice: " + blocks.group(1));
        }
        var compiled = new HashMap<String, List<String>>();
        for (var source : SOURCES) {
            var regions = REGION.matcher(Files.readString(root.resolve(source)));
            while (regions.find()) {
                // a block may be split, e.g. types at class level and statements in a method
                compiled.computeIfAbsent(regions.group(1), k -> new ArrayList<>()).addAll(lines(regions.group(2)));
            }
        }

        assertEquals(EXAMPLES, documented.keySet(), "blocks marked in the document");
        assertEquals(EXAMPLES, compiled.keySet(), "regions in the test sources");
        for (var name : EXAMPLES) {
            assertEquals(String.join("\n", documented.get(name)), String.join("\n", compiled.get(name)),
                         "docs/API_REFERENCE.md and the test source differ in example: " + name);
        }
    }

    /** Indentation and blank lines are not significant */
    private List<String> lines(String text) {
        return text.lines().map(String::strip).filter(l -> !l.isEmpty()).toList();
    }
}
