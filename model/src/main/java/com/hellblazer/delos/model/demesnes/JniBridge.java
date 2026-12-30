/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.model.demesnes;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import org.scijava.nativelib.NativeLoader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.protobuf.InvalidProtocolBufferException;
import com.hellblazer.delos.demesne.proto.DemesneParameters;
import com.hellblazer.delos.demesne.proto.ViewChange;
import com.hellblazer.delos.stereotomy.event.proto.EventCoords;
import com.hellblazer.delos.stereotomy.event.proto.Ident;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.model.Domain;
import com.hellblazer.delos.stereotomy.EventCoordinates;
import com.hellblazer.delos.stereotomy.event.DelegatedInceptionEvent;
import com.hellblazer.delos.stereotomy.event.DelegatedRotationEvent;
import com.hellblazer.delos.stereotomy.event.KeyEvent;
import com.hellblazer.delos.stereotomy.event.protobuf.ProtobufEventFactory;
import com.hellblazer.delos.stereotomy.identifier.Identifier;
import com.hellblazer.delos.stereotomy.identifier.SelfAddressingIdentifier;
import com.hellblazer.delos.stereotomy.identifier.spec.IdentifierSpecification.Builder;
import com.hellblazer.delos.stereotomy.identifier.spec.RotationSpecification;

/**
 * Interface to DelegatedDomain Demesne running in the GraalVM Isolate as JNI library.
 * Implements AutoCloseable to ensure proper resource cleanup of native isolates.
 *
 * @author hal.hildebrand
 */
public class JniBridge implements Demesne, AutoCloseable {
    private static final String DEMESNE_SHARED_LIB_NAME = "demesne";
    private static final Logger log                     = LoggerFactory.getLogger(JniBridge.class);

    static {
        try {
            log.info("Loading JNI bridge library");
            NativeLoader.loadLibrary(DEMESNE_SHARED_LIB_NAME);
        } catch (IOException e) {
            throw new IllegalStateException("Cannot load shared library: " + DEMESNE_SHARED_LIB_NAME, e);
        }
    }

    /**
     * The id is that of a thread in the isolate, the one that created it, and no other thread may call with it. So one
     * thread makes all calls. It is there as long as the isolate, which is never torn down.
     */
    private final ExecutorService caller = Executors.newSingleThreadExecutor(
    Thread.ofPlatform().daemon().name("Isolate caller").factory());
    private final long            isolateId;

    public JniBridge(DemesneParameters parameters) {
        log.info("Creating isolate");
        isolateId = call(JniBridge::createIsolate);
        if (isolateId == 0) {
            throw new IllegalStateException("Cannot create an isolate");
        }
        final var serialized = parameters.toByteString().toByteArray();
        log.info("launching isolate: {}", isolateId);
        if (!call(() -> launch(isolateId, serialized, serialized.length))) {
            // the isolate itself remains: the library has no entry point which tears one down
            throw new IllegalStateException("Cannot launch the demesne of isolate: " + isolateId);
        }
    }

    private static native boolean active(long isolateId);

    private static native void commit(long isolateId, byte[] eventCoordinates, int eventCoordinatesLen);

    private static native long createIsolate();

    private static native byte[] id(long isolateId);

    private static native byte[] inception(long isolateId, byte[] identifier, int identifierLen, byte[] spec,
                                           int specLen);

    private static native boolean launch(long isolateId, byte[] parameters, int paramLen);

    private static native boolean resume(long isolateId);

    private static native byte[] rotate(long isolateId, byte[] spec, int specLen);

    private static native void start(long isolateId);

    private static native void stop(long isolateId);

    static ViewChange viewChangeOf(Digest viewId, List<EventCoordinates> joining, List<Digest> leaving) {
        return ViewChange.newBuilder()
                         .setView(viewId.toDigeste())
                         .addAllJoining(joining.stream().map(EventCoordinates::toEventCoords).toList())
                         .addAllLeaving(leaving.stream().map(Digest::toDigeste).toList())
                         .build();
    }

    private static native boolean viewChange(long isolateId, byte[] parameters, int paramLength);

    @Override
    public boolean active() {
        return call(() -> active(isolateId));
    }

    @Override
    public void commit(EventCoords coordinates) {
        var bytes = coordinates.toByteArray();
        run(() -> commit(isolateId, bytes, bytes.length));
    }

    @Override
    public SelfAddressingIdentifier getId() {
        final var bytes = call(() -> id(isolateId));
        try {
            return (SelfAddressingIdentifier) Identifier.from(Ident.parseFrom(bytes));
        } catch (InvalidProtocolBufferException e) {
            throw new IllegalStateException("Cannot get sub domain id", e);
        }
    }

    @Override
    public DelegatedInceptionEvent inception(Ident identifier, Builder<SelfAddressingIdentifier> specification) {
        final var ident = identifier.toByteString().toByteArray();
        final var spec = specification.toSpec().toByteArray();
        var bytes = call(() -> inception(isolateId, ident, ident.length, spec, spec.length));
        return (DelegatedInceptionEvent) ProtobufEventFactory.toKeyEvent(bytes, KeyEvent.DELEGATED_INCEPTION_TYPE);
    }

    @Override
    public boolean resume() {
        return call(() -> resume(isolateId));
    }

    @Override
    public DelegatedRotationEvent rotate(RotationSpecification.Builder specification) {
        final var spec = specification.toSpec().toByteString().toByteArray();
        var bytes = call(() -> rotate(isolateId, spec, spec.length));
        return (DelegatedRotationEvent) ProtobufEventFactory.toKeyEvent(bytes, KeyEvent.DELEGATED_ROTATION_TYPE);
    }

    @Override
    public void start() {
        run(() -> start(isolateId));
    }

    @Override
    public void stop() {
        try {
            run(() -> stop(isolateId));
        } catch (IllegalStateException e) {
            // JNI reports all isolate errors under the same type. Only a successful return confirms file release.
            throw new Domain.IncompleteShutdownException("Cannot confirm shutdown of isolate " + isolateId, e);
        }
    }

    @Override
    public void close() {
        stop();
    }

    @Override
    public void viewChange(Digest viewId, List<EventCoordinates> joining, List<Digest> leaving) {
        var bytes = viewChangeOf(viewId, joining, leaving).toByteArray();
        call(() -> viewChange(isolateId, bytes, bytes.length));
    }

    /** An exception of the isolate comes from the native method, and is thrown to the caller of this */
    private <T> T call(Callable<T> call) {
        try {
            return CompletableFuture.supplyAsync(() -> {
                try {
                    return call.call();
                } catch (RuntimeException e) {
                    throw e;
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            }, caller).join();
        } catch (CompletionException e) {
            throw new IllegalStateException(e.getCause().getMessage(), e.getCause());
        }
    }

    private void run(Runnable call) {
        call(() -> {
            call.run();
            return null;
        });
    }
}
