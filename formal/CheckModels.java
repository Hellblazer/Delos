/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/**
 * Runs TLC on every model in models.txt and compares each result with the one expected there. A model that is to fail
 * has to fail in the way stated, so a control that stops failing is reported as well.
 * <pre>
 *   java formal/CheckModels.java            check the models
 *   java formal/CheckModels.java DIRECTORY  check the models of a directory with a models.txt of its own
 *   java formal/CheckModels.java --jar      print where the checker is, after getting it if need be
 * </pre>
 * The checker is the release below. It is kept in ~/.cache/delos/tla, and is not used unless its checksum is right.
 */
public class CheckModels {
    private static final String   VERSION = "1.7.4";
    private static final String   SHA256  = "936a262061c914694dfd669a543be24573c45d5aa0ff20a8b96b23d01e050e88";
    private static final URI      SOURCE  = URI.create(
    "https://github.com/tlaplus/tlaplus/releases/download/v" + VERSION + "/tla2tools.jar");
    private static final Duration LIMIT   = Duration.ofMinutes(10); // for one model
    private static final Pattern  COUNTS  = Pattern.compile("(\\d+) states generated, (\\d+) distinct states found");

    /** @param expected "holds", or the invariant or temporal property that is violated */
    private record Model(Path spec, Path config, String expected) {
        String name() {
            return spec.getFileName().toString().replace(".tla", "") + " / " + config.getFileName().toString().replace(
            ".cfg", "");
        }
    }

    private record Result(Model model, String problem, String counts, Path log) {
    }

    public static void main(String[] args) throws Exception {
        var jar = checker();
        if (args.length == 1 && args[0].equals("--jar")) {
            System.out.println(jar);
            return;
        }
        if (args.length > 1) {
            throw new IllegalArgumentException("Expected at most the directory of the models");
        }
        var root = (args.length == 1 ? Path.of(args[0]) : sources()).toAbsolutePath().normalize();
        var models = models(root);
        var output = root.resolve("target").resolve("tla");
        Files.createDirectories(output);

        var tasks = new ArrayList<Callable<Result>>();
        models.forEach(m -> tasks.add(() -> check(m, jar, output)));
        var failed = 0;
        var atOnce = Math.clamp(Runtime.getRuntime().availableProcessors() / 2, 1, 4);
        try (var executor = Executors.newFixedThreadPool(atOnce)) {
            for (var future : executor.invokeAll(tasks)) {
                var result = future.get();
                var good = result.problem == null;
                System.out.printf("%s  %s: %s%s (%s)%n", good ? "ok  " : "FAIL", result.model.name(),
                                  result.model.expected.equals("holds") ? "holds" : "violates " + result.model.expected,
                                  good ? ", as expected" : " was expected, but " + result.problem, result.counts);
                if (!good) {
                    System.out.println("      " + result.log);
                    failed++;
                }
            }
        }
        System.out.printf("%d of %d models as expected, TLA+ tools %s%n", models.size() - failed, models.size(),
                          VERSION);
        if (failed > 0) {
            System.exit(1);
        }
    }

    /** The directory of this file, wherever it is run from */
    private static Path sources() {
        var file = System.getProperty("jdk.launcher.sourcefile");
        return file != null ? Path.of(file).toAbsolutePath().getParent() : Path.of("formal");
    }

    /**
     * Lines of: directory/Spec Config expected. Each configuration has to be listed, so that none is left out unseen. A
     * directory below with a models.txt of its own is checked by itself: for models that are slow, or not to be published
     */
    private static List<Model> models(Path root) throws IOException {
        var models = new ArrayList<Model>();
        var listed = new HashSet<Path>();
        for (var line : Files.readAllLines(root.resolve("models.txt"))) {
            var text = line.replaceFirst("#.*", "").strip();
            if (text.isEmpty()) {
                continue;
            }
            var parts = text.split("\\s+");
            if (parts.length != 3) {
                throw new IllegalArgumentException("Not a spec, a configuration and a result: " + line);
            }
            var spec = root.resolve(parts[0] + ".tla");
            var config = spec.resolveSibling(parts[1] + ".cfg");
            for (var file : List.of(spec, config)) {
                if (!Files.isRegularFile(file)) {
                    throw new IllegalArgumentException("No such file: " + file);
                }
            }
            listed.add(config);
            models.add(new Model(spec, config, parts[2]));
        }
        try (var files = Files.walk(root)) {
            var forgotten = files.filter(f -> f.toString().endsWith(".cfg"))
                                 .filter(f -> !f.startsWith(root.resolve("target")))
                                 .filter(f -> !listed.contains(f))
                                 .filter(f -> !separate(f, root))
                                 .toList();
            if (!forgotten.isEmpty()) {
                throw new IllegalArgumentException("Not in models.txt: " + forgotten);
            }
        }
        if (models.isEmpty()) {
            throw new IllegalArgumentException("There are no models in " + root);
        }
        return models;
    }

    private static boolean separate(Path config, Path root) {
        for (var d = config.getParent(); !d.equals(root); d = d.getParent()) {
            if (Files.isRegularFile(d.resolve("models.txt"))) {
                return true;
            }
        }
        return false;
    }

    private static Result check(Model model, Path jar, Path output) throws Exception {
        var name = model.name().replace(" / ", "-");
        var log = output.resolve(name + ".log");
        // Each run has its own: TLC unpacks its standard modules into the temporary directory, and runs disturb each other
        var work = Files.createTempDirectory("tlc-");
        try {
            var process = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                                             "-XX:+UseParallelGC", "-Xmx1g", "-Djava.io.tmpdir=" + work,
                                             "-DTLA-Library=" + sources().resolve("shared"), "-cp",
                                             jar.toString(), "tlc2.TLC", "-workers", "1", "-seed", "5", "-fp", "0",
                                             "-metadir", work.resolve("states").toString(), "-config",
                                             model.config.toString(), model.spec.toString()).directory(work.toFile())
                                                                                           .redirectErrorStream(true)
                                                                                           .redirectOutput(log.toFile())
                                                                                           .start();
            if (!process.waitFor(LIMIT.toSeconds(), TimeUnit.SECONDS)) {
                process.destroyForcibly().waitFor();
                return new Result(model, "it took longer than " + LIMIT.toMinutes() + " minutes", "stopped", log);
            }
            var text = Files.readString(log);
            var counts = "no states";
            for (var matcher = COUNTS.matcher(text); matcher.find(); ) {
                counts = matcher.group(1) + " states, " + matcher.group(2) + " distinct";
            }
            return new Result(model, compare(model, process.exitValue(), text), counts, log);
        } finally {
            try (var files = Files.walk(work)) {
                files.sorted((a, b) -> b.compareTo(a)).forEach(f -> f.toFile().delete());
            }
        }
    }

    /** @return what is wrong, or null */
    private static String compare(Model model, int exit, String text) throws IOException {
        if (exit == 0 && text.contains("Model checking completed. No error has been found.")) {
            return model.expected.equals("holds") ? null : "nothing was violated";
        }
        var invariant = Pattern.compile("Error: Invariant (\\S+) is violated").matcher(text);
        if (exit == 12 && invariant.find()) {
            var violated = invariant.group(1);
            return violated.equals(model.expected) ? null : violated + " was violated";
        }
        if (exit == 13 && (text.contains("Error: Temporal properties were violated.") || text.contains(
        "Error: Action property "))) {
            // TLC does not name it, so there can be only one
            var properties = properties(model.config);
            if (properties.size() != 1) {
                return "one of " + properties + " was violated: a control may have only one PROPERTY";
            }
            return properties.contains(model.expected) ? null : properties + " was violated";
        }
        return "TLC ended with " + exit;
    }

    private static Set<String> properties(Path config) throws IOException {
        var properties = new HashSet<String>();
        var within = false;
        for (var line : Files.readAllLines(config)) {
            for (var word : line.replaceFirst("\\\\\\*.*", "").strip().split("\\s+")) {
                if (word.matches("[A-Z_]{4,}")) {
                    within = word.equals("PROPERTY") || word.equals("PROPERTIES");
                } else if (within && !word.isEmpty()) {
                    properties.add(word);
                }
            }
        }
        return properties;
    }

    private static Path checker() throws Exception {
        var directory = Path.of(System.getProperty("user.home"), ".cache", "delos", "tla");
        var jar = directory.resolve("tla2tools-" + VERSION + ".jar");
        if (Files.isRegularFile(jar) && SHA256.equals(checksum(jar))) {
            return jar;
        }
        Files.createDirectories(directory);
        var part = Files.createTempFile(directory, "tla2tools-", ".part");
        try (var client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL).connectTimeout(
        Duration.ofSeconds(20)).build()) {
            System.err.println("Getting " + SOURCE);
            var response = client.send(HttpRequest.newBuilder(SOURCE).timeout(Duration.ofMinutes(2)).build(),
                                       HttpResponse.BodyHandlers.ofFile(part));
            if (response.statusCode() != 200) {
                throw new IOException("Status " + response.statusCode() + " from " + SOURCE);
            }
            var found = checksum(part);
            if (!SHA256.equals(found)) {
                throw new IOException("Wrong checksum of " + SOURCE + ": " + found);
            }
            Files.move(part, jar, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(part);
        }
        return jar;
    }

    private static String checksum(Path file) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file)));
    }
}
