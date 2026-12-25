/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.state;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.File;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Driver;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.Locale;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * An error of the database says what is wrong, on every member in the same words
 *
 * @author hal.hildebrand
 */
public class ErrorTextTest {

    /** The texts are read once, when the class is loaded, so each language has the database loaded anew */
    @ParameterizedTest
    @ValueSource(strings = { "en", "de" })
    public void saysWhatIsWrongInEnglish(String language) throws Exception {
        var urls = Arrays.stream(System.getProperty("java.class.path").split(File.pathSeparator))
                         .map(ErrorTextTest::url)
                         .toArray(URL[]::new);
        var locale = Locale.getDefault();
        Locale.setDefault(Locale.of(language));
        try (var loader = new URLClassLoader(urls, ClassLoader.getPlatformClassLoader())) {
            var driver = (Driver) loader.loadClass("deterministic.org.h2.Driver").getConstructor().newInstance();
            try (Connection connection = driver.connect("jdbc:h2:mem:", new Properties());
                 var statement = connection.createStatement()) {
                var failure = assertThrows(SQLException.class, () -> statement.execute("select * from missing"));

                assertEquals("Table \"MISSING\" not found", failure.getMessage().split(" \\(|;")[0]);
            }
        } finally {
            Locale.setDefault(locale);
        }
    }

    private static URL url(String entry) {
        try {
            return Path.of(entry).toUri().toURL();
        } catch (java.net.MalformedURLException e) {
            throw new IllegalStateException(e);
        }
    }
}
