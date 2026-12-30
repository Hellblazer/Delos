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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.File;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.List;
import java.util.Properties;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The names in the jar of the deterministic H2. Plain H2 may be on the class path too, and before it.
 *
 * @author hal.hildebrand
 */
public class PackagedDatabaseTest {

    /** What keeps the name it has in plain H2 can be loaded from there, and must then fit */
    @Test
    public void aTypeWithTheNameOfPlainH2NamesNoneOfOurs() throws Exception {
        var jar = Driver.class.getProtectionDomain().getCodeSource().getLocation();
        List<String> kept;
        try (var file = new JarFile(new File(jar.toURI()))) {
            kept = file.stream()
                       .map(JarEntry::getName)
                       .filter(name -> name.startsWith("org/h2/") && name.endsWith(".class"))
                       .map(name -> name.substring(0, name.length() - ".class".length()).replace('/', '.'))
                       .toList();
        }
        assertTrue(kept.contains("org.h2.api.Trigger"), kept.toString());

        // This jar alone: on the class path of the tests plain H2 may come first
        try (var loader = new URLClassLoader(new URL[] { jar }, ClassLoader.getPlatformClassLoader())) {
            for (var name : kept) {
                var type = loader.loadClass(name);
                for (var parent : type.getInterfaces()) {
                    assertFalse(parent.getName().startsWith("deterministic."), type + " extends " + parent);
                }
                for (var method : type.getMethods()) {
                    Stream.concat(Stream.of(method.getReturnType()), Stream.of(method.getParameterTypes()))
                          .forEach(t -> assertFalse(t.getName().startsWith("deterministic."), method.toString()));
                }
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = { "CredentialsValidator", "TableEngine", "UserToRolesMapper" })
    public void aTypeThatNamesOursHasOurName(String name) throws Exception {
        assertTrue(Class.forName("deterministic.org.h2.api." + name).isInterface());
    }

    @Test
    public void theAuthenticatorCanBeTurnedOn() throws Exception {
        try (var connection = new Driver().connect("jdbc:h2:mem:packaged;AUTHENTICATOR=TRUE", new Properties());
             var statement = connection.createStatement();
             var rows = statement.executeQuery(
             "select setting_value from information_schema.settings where setting_name = 'AUTHENTICATOR'")) {
            assertTrue(rows.next());
            assertEquals("TRUE", rows.getString(1));
        }
    }
}
