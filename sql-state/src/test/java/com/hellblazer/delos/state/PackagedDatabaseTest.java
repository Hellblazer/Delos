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
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassModel;
import java.lang.classfile.FieldModel;
import java.lang.classfile.MethodModel;
import java.lang.classfile.constantpool.MemberRefEntry;
import java.lang.invoke.MethodType;
import java.lang.reflect.AccessFlag;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.TreeSet;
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

    /**
     * Some classes come from H2 as it is and some are changed here, and those can be of an older H2 than the others. This
     * looks for the fields and methods that they use of each other
     */
    @Test
    public void whatAClassUsesOfAnotherIsThere() throws Exception {
        var classes = classes();
        var missing = new TreeSet<String>();
        var checked = 0;
        for (var user : classes.values()) {
            for (var constant : user.constantPool()) {
                // the servers are left out of the jar
                if (constant instanceof MemberRefEntry used && used.owner().asInternalName().matches("[^\\[]*(org|delos)/h2/.*")
                    && !used.owner().asInternalName().startsWith("deterministic/org/h2/server/")) {
                    checked++;
                    if (!isThere(used.owner().asInternalName(), used, user, classes)) {
                        missing.add(used.owner().asInternalName() + "." + used.name() + used.type() + " for "
                                    + user.thisClass().asInternalName());
                    }
                }
            }
        }
        assertTrue(checked > 10_000, "only " + checked);
        assertEquals(Set.of(), missing);
    }

    /** The last digit of what these methods return may depend on the processor. That of StrictMath does not */
    @Test
    public void noResultDependsOnTheProcessor() throws Exception {
        var inexact = Set.of("sin", "cos", "tan", "asin", "acos", "atan", "atan2", "sinh", "cosh", "tanh", "exp",
                             "expm1", "log", "log10", "log1p", "pow", "cbrt", "hypot");
        var users = new TreeSet<String>();
        for (var user : classes().values()) {
            for (var constant : user.constantPool()) {
                if (constant instanceof MemberRefEntry used && used.owner().asInternalName().equals("java/lang/Math")
                    && inexact.contains(used.name().stringValue())) {
                    users.add(user.thisClass().asInternalName() + " uses " + used.name());
                }
            }
        }
        assertEquals(Set.of(), users);
    }

    private static Map<String, ClassModel> classes() throws Exception {
        var classes = new HashMap<String, ClassModel>();
        try (var jar = new JarFile(new File(Driver.class.getProtectionDomain().getCodeSource().getLocation().toURI()))) {
            for (var entry : Collections.list(jar.entries())) {
                if (entry.getName().endsWith(".class") && !entry.getName().startsWith("META-INF/")) {
                    var type = ClassFile.of().parse(jar.getInputStream(entry).readAllBytes());
                    classes.put(type.thisClass().asInternalName(), type);
                }
            }
        }
        return classes;
    }

    private static boolean isThere(String owner, MemberRefEntry used, ClassModel user, Map<String, ClassModel> classes)
    throws ClassNotFoundException {
        var type = classes.get(owner);
        if (type == null) {
            return !owner.contains("/h2/") && isThere(Class.forName(owner.replace('/', '.')), used);
        }
        for (var element : type) {
            var found = switch (element) {
                case FieldModel field when field.fieldName().equals(used.name()) && field.fieldType()
                                                                                         .equals(used.type()) ->
                field.flags();
                case MethodModel method when method.methodName().equals(used.name()) && method.methodType()
                                                                                              .equals(used.type()) ->
                method.flags();
                default -> null;
            };
            if (found != null) {
                return !found.has(AccessFlag.PRIVATE) || outermost(owner).equals(
                outermost(user.thisClass().asInternalName()));
            }
        }
        if (used.name().equalsString("<init>")) {
            return false; // that of a parent is not its own
        }
        for (var parent : Stream.concat(type.superclass().stream(), type.interfaces().stream()).toList()) {
            if (isThere(parent.asInternalName(), used, user, classes)) {
                return true;
            }
        }
        return false;
    }

    /** What one of our classes has from the JDK */
    private static boolean isThere(Class<?> type, MemberRefEntry used) {
        if (type == null) {
            return false;
        }
        return Stream.of(type.getDeclaredMethods())
                     .anyMatch(m -> used.name().equalsString(m.getName()) && used.type()
                                                                                 .equalsString(MethodType.methodType(
                                                                                 m.getReturnType(),
                                                                                 m.getParameterTypes())
                                                                                                         .descriptorString()))
               || Stream.of(type.getDeclaredFields())
                        .anyMatch(f -> used.name().equalsString(f.getName()) && used.type()
                                                                                    .equalsString(f.getType()
                                                                                                   .descriptorString()))
               || isThere(type.getSuperclass(), used) || Stream.of(type.getInterfaces()).anyMatch(i -> isThere(i, used));
    }

    private static String outermost(String type) {
        var nested = type.indexOf('$');
        return nested < 0 ? type : type.substring(0, nested);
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
