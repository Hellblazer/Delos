/*
 * Copyright (c) 2022, salesforce.com, inc.
 * All rights reserved.
 * SPDX-License-Identifier: BSD-3-Clause
 * For full license text, see the LICENSE file in the repo root or https://opensource.org/licenses/BSD-3-Clause
 */
package com.hellblazer.delos.demesnes.isolate;

import ch.qos.logback.classic.BasicConfigurator;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.joran.JoranConfigurator;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.demesne.proto.DemesneParameters;
import com.hellblazer.delos.demesne.proto.ViewChange;
import com.hellblazer.delos.model.demesnes.DemesneImpl;
import com.hellblazer.delos.stereotomy.EventCoordinates;
import com.hellblazer.delos.stereotomy.event.proto.*;
import com.hellblazer.delos.stereotomy.identifier.SelfAddressingIdentifier;
import com.hellblazer.delos.stereotomy.identifier.spec.IdentifierSpecification;
import com.hellblazer.delos.stereotomy.identifier.spec.RotationSpecification;
import org.graalvm.nativeimage.IsolateThread;
import org.graalvm.nativeimage.c.function.CEntryPoint;
import org.graalvm.nativeimage.c.type.CTypeConversion;
import org.graalvm.word.WordFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.security.GeneralSecurityException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;
import java.util.logging.LogManager;

/**
 * GraalVM Isolate for the Delos DelegatedDomain stack
 *
 * @author hal.hildebrand
 */
public class DemesneIsolate {
    // Before the fields: a logger reads them when it is made
    static {
        // Enable isolate mode to use NIO transport (prevents native library conflicts)
        System.setProperty("delos.isolate.mode", "true");

        System.setProperty("org.slf4j.simpleLogger.defaultLogLevel", "debug");
        System.setProperty(".level", "FINEST");
    }

    /** From jni.h: free the elements, and do not copy them back */
    private static final int                          JNI_ABORT = 2;

    private static final AtomicReference<DemesneImpl> demesne = new AtomicReference<>();
    private static final Lock                         lock    = new ReentrantLock();
    private static final Logger                       log     = LoggerFactory.getLogger(DemesneIsolate.class);

    @CEntryPoint(name = "Java_com_hellblazer_delos_model_demesnes_JniBridge_createIsolate", builtin = CEntryPoint.Builtin.CREATE_ISOLATE)
    public static native IsolateThread createIsolate();

    @CEntryPoint(name = "Java_com_hellblazer_delos_model_demesnes_JniBridge_active")
    private static boolean active(JNIEnvironment jniEnv, JClass clazz, @CEntryPoint.IsolateThreadContext long isolateId) {
        try {
            final var d = demesne.get();
            return d != null && d.active();
        } catch (Throwable e) {
            throwInHost(jniEnv, e);
            return false;
        }
    }

    @CEntryPoint(name = "Java_com_hellblazer_delos_model_demesnes_JniBridge_commit")
    private static void commit(JNIEnvironment jniEnv, JClass clazz, @CEntryPoint.IsolateThreadContext long isolateId,
                               JByteArray eventCoordinates, int eventCoordinatesLen) {
        try {
            demesne().commit(EventCoords.parseFrom(bytes(jniEnv, eventCoordinates, eventCoordinatesLen)));
        } catch (Throwable e) {
            throwInHost(jniEnv, e);
        }
    }

    /**
     * The file logback.xml in the working directory, if there is one. Naming it in logback.configurationFile is no way
     * to do this: logback looks for that name among the resources too, and the image refuses names it doesn't know
     */
    private static void configureLogback() {
        var file = new File(System.getProperty("user.dir"), "logback.xml");
        if (!file.isFile() || !(LoggerFactory.getILoggerFactory() instanceof LoggerContext context)) {
            return;
        }
        try {
            context.reset();
            var configurator = new JoranConfigurator();
            configurator.setContext(context);
            configurator.doConfigure(file);
        } catch (Throwable e) {
            System.err.println("Cannot use logging configuration: " + file + ": " + e);
            context.reset();
            final var basic = new BasicConfigurator();
            basic.setContext(context);
            basic.configure(context);
        }
    }

    private static void configureLogging(final DemesneParameters parameters) {
        try {
            final var loggingConfig = parameters.getLoggingConfig();
            File configFile = new File(loggingConfig);
            if (!loggingConfig.isBlank()) {
                System.err.println("Using logging configuration: " + configFile.getAbsolutePath());
                try {
                    final var config = new FileInputStream(configFile);
                    LogManager.getLogManager().updateConfiguration(config, s -> (o, n) -> n);
                } catch (FileNotFoundException e) {
                    System.err.println("No logging configuration found: " + configFile.getAbsolutePath());
                } catch (SecurityException | IOException e) {
                    System.setProperty(".level", "FINEST");
                    log.error("Unable to initialize logging configuration", e);
                    throw new IllegalStateException("Unable to initialize logging configuration", e);
                }
            } else {
                System.err.println("No logging configuration");
                System.setProperty(".level", "INFO");
            }

            log.trace("Testing");
        } catch (RuntimeException e) {
            log.error("Unable to commit event", e);
            throw e;
        }
    }

    /** The elements are given back, or each call would keep a copy of its argument for ever */
    private static byte[] bytes(JNIEnvironment jniEnv, JByteArray array, int length) {
        final var elements = jniEnv.getFunctions().getGetByteArrayElements().call(jniEnv, array, false);
        if (elements.isNull()) {
            throw new IllegalStateException("Cannot read the argument");
        }
        try {
            final var bytes = new byte[length];
            CTypeConversion.asByteBuffer(elements, length).get(bytes);
            return bytes;
        } finally {
            jniEnv.getFunctions().getReleaseByteArrayElements().call(jniEnv, array, elements, JNI_ABORT);
        }
    }

    private static DemesneImpl demesne() {
        final var d = demesne.get();
        if (d == null) {
            throw new IllegalStateException("No demesne has been launched");
        }
        return d;
    }

    @CEntryPoint(name = "Java_com_hellblazer_delos_model_demesnes_JniBridge_id")
    private static JByteArray id(JNIEnvironment jniEnv, JClass clazz, @CEntryPoint.IsolateThreadContext long isolateId) {
        try {
            return toArray(jniEnv, demesne().getId().toIdent().toByteArray());
        } catch (Throwable e) {
            throwInHost(jniEnv, e);
            return WordFactory.nullPointer();
        }
    }

    @CEntryPoint(name = "Java_com_hellblazer_delos_model_demesnes_JniBridge_inception")
    private static JByteArray inception(JNIEnvironment jniEnv, JClass clazz, @CEntryPoint.IsolateThreadContext long isolateId,
                                        JByteArray ident, int identLen, JByteArray spec, int specLen) {
        try {
            final var identifier = Ident.parseFrom(bytes(jniEnv, ident, identLen));
            final IdentifierSpecification.Builder<SelfAddressingIdentifier> specification = IdentifierSpecification.Builder.from(
            IdentifierSpec.parseFrom(bytes(jniEnv, spec, specLen)));
            final var inception = demesne().inception(identifier, specification);
            log.info("Inception: {}", inception);
            return toArray(jniEnv, inception.getBytes());
        } catch (Throwable e) {
            throwInHost(jniEnv, e);
            return WordFactory.nullPointer();
        }
    }

    private static void launch(DemesneParameters parameters) throws GeneralSecurityException, IOException {
        configureLogback();
        configureLogging(parameters);
        lock.lock();
        try {
            if (demesne.get() == null) {
                demesne.set(new DemesneImpl(parameters));
            }
        } finally {
            lock.unlock();
        }
    }

    @CEntryPoint(name = "Java_com_hellblazer_delos_model_demesnes_JniBridge_launch")
    private static boolean launch(JNIEnvironment jniEnv, JClass clazz, @CEntryPoint.IsolateThreadContext long isolateId,
                               JByteArray parameters, int parametersLen) {
        try {
            log.trace("Launch Demesne Isolate: {}", isolateId);
            launch(DemesneParameters.parseFrom(bytes(jniEnv, parameters, parametersLen)));
            return true;
        } catch (Throwable e) {
            throwInHost(jniEnv, e);
            return false;
        }
    }

    @CEntryPoint(name = "Java_com_hellblazer_delos_model_demesnes_JniBridge_resume")
    private static boolean resume(JNIEnvironment jniEnv, JClass clazz, @CEntryPoint.IsolateThreadContext long isolateId) {
        try {
            return demesne().resume();
        } catch (Throwable e) {
            throwInHost(jniEnv, e);
            return false;
        }
    }

    @CEntryPoint(name = "Java_com_hellblazer_delos_model_demesnes_JniBridge_rotate")
    private static JByteArray rotate(JNIEnvironment jniEnv, JClass clazz, @CEntryPoint.IsolateThreadContext long isolateId,
                               JByteArray spec, int specLen) {
        try {
            final var specification = RotationSpecification.Builder.from(RotationSpec.parseFrom(bytes(jniEnv, spec, specLen)));
            return toArray(jniEnv, demesne().rotate(specification).getBytes());
        } catch (Throwable e) {
            throwInHost(jniEnv, e);
            return WordFactory.nullPointer();
        }
    }

    @CEntryPoint(name = "Java_com_hellblazer_delos_model_demesnes_JniBridge_start")
    private static void start(JNIEnvironment jniEnv, JClass clazz, @CEntryPoint.IsolateThreadContext long isolateId) {
        try {
            demesne().start();
        } catch (Throwable e) {
            throwInHost(jniEnv, e);
        }
    }

    @CEntryPoint(name = "Java_com_hellblazer_delos_model_demesnes_JniBridge_stop")
    private static void stop(JNIEnvironment jniEnv, JClass clazz, @CEntryPoint.IsolateThreadContext long isolateId) {
        try {
            final var d = demesne.get();
            if (d != null) {
                d.stop();
            }
        } catch (Throwable e) {
            throwInHost(jniEnv, e);
        }
    }

    /**
     * Give the error to the caller, as an exception that is thrown there once the entry point has returned. One that left
     * the entry point would end the process of the host, with all its domains.
     */
    private static void throwInHost(JNIEnvironment jniEnv, Throwable error) {
        String message;
        try {
            log.error("Failed in the isolate", error);
            // The trace too, as the exception of the host has only its own
            final var trace = new StringWriter();
            error.printStackTrace(new PrintWriter(trace, true));
            message = "In the isolate: " + trace;
        } catch (Throwable e) { // out of memory, perhaps
            message = "In the isolate, and its error cannot be told";
        }
        try (var name = CTypeConversion.toCString("java/lang/IllegalStateException");
             var text = CTypeConversion.toCString(message)) {
            final var clazz = jniEnv.getFunctions().getFindClass().call(jniEnv, name.get());
            if (clazz.isNonNull()) { // or there is another one to throw already
                jniEnv.getFunctions().getThrowNew().call(jniEnv, clazz, text.get());
            }
        }
    }

    private static JByteArray toArray(JNIEnvironment jniEnv, byte[] bytes) {
        final var array = jniEnv.getFunctions().getNewByteArray().call(jniEnv, bytes.length);
        if (array.isNonNull()) { // or the host is out of memory, and throws that
            try (var buf = CTypeConversion.toCBytes(bytes)) {
                jniEnv.getFunctions().getSetByteArrayRegion().call(jniEnv, array, 0, bytes.length, buf.get());
            }
        }
        return array;
    }

    @CEntryPoint(name = "Java_com_hellblazer_delos_model_demesnes_JniBridge_viewChange")
    private static boolean viewChange(JNIEnvironment jniEnv, JClass clazz, @CEntryPoint.IsolateThreadContext long isolateId,
                               JByteArray vc, int vcLen) {
        try {
            final var viewChange = ViewChange.parseFrom(bytes(jniEnv, vc, vcLen));
            demesne().viewChange(Digest.from(viewChange.getView()),
                                 viewChange.getJoiningList().stream().map(EventCoordinates::from).toList(),
                                 viewChange.getLeavingList().stream().map(Digest::from).toList());
            return true;
        } catch (Throwable e) {
            throwInHost(jniEnv, e);
            return false;
        }
    }
}
