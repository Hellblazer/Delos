/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.model.demesnes;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.StandardCharsets;
import java.util.List;

import org.scijava.nativelib.NativeLoader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.protobuf.InvalidProtocolBufferException;
import com.hellblazer.delos.demesne.proto.DemesneParameters;
import com.hellblazer.delos.demesne.proto.ViewChange;
import com.hellblazer.delos.stereotomy.event.proto.EventCoords;
import com.hellblazer.delos.stereotomy.event.proto.Ident;
import com.hellblazer.delos.cryptography.Digest;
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

    private final long isolateId;

    public JniBridge(DemesneParameters parameters) {
        log.info("Creating isolate");
        isolateId = createIsolate();
        final var serialized = parameters.toByteString().toByteArray();
        log.info("launching isolate: {}", isolateId);
        if (!launch(isolateId, serialized, serialized.length)) {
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

    private static native byte[] rotate(long isolateId, byte[] spec, int specLen);

    private static native void start(long isolateId);

    private static native void stop(long isolateId);

    private static byte[] toBytes(char[] chars) {
        CharBuffer charBuffer = CharBuffer.wrap(chars);
        ByteBuffer byteBuffer = StandardCharsets.UTF_8.encode(charBuffer);
        return byteBuffer.array();
    }

    private static native boolean viewChange(long isolateId, byte[] parameters, int paramLength);

    @Override
    public boolean active() {
        return active(isolateId);
    }

    @Override
    public void commit(EventCoords coordinates) {
        var bytes = coordinates.toByteArray();
        commit(isolateId, bytes, bytes.length);
    }

    @Override
    public SelfAddressingIdentifier getId() {
        final var bytes = id(isolateId);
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
        var bytes = inception(isolateId, ident, ident.length, spec, spec.length);
        return (DelegatedInceptionEvent) ProtobufEventFactory.toKeyEvent(bytes, KeyEvent.DELEGATED_INCEPTION_TYPE);
    }

    @Override
    public DelegatedRotationEvent rotate(RotationSpecification.Builder specification) {
        final var spec = specification.toSpec().toByteString().toByteArray();
        var bytes = rotate(isolateId, spec, spec.length);
        return (DelegatedRotationEvent) ProtobufEventFactory.toKeyEvent(bytes, KeyEvent.DELEGATED_ROTATION_TYPE);
    }

    @Override
    public void start() {
        start(isolateId);
    }

    @Override
    public void stop() {
        stop(isolateId);
    }

    @Override
    public void close() {
        stop();
    }

    @Override
    public void viewChange(Digest viewId, List<EventCoordinates> joining, List<Digest> leaving) {
        var bytes = ViewChange.newBuilder().build().toByteArray();
        viewChange(isolateId, bytes, bytes.length);
    }
}
