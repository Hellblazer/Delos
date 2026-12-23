/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.model.stereotomy;

import com.google.protobuf.InvalidProtocolBufferException;
import com.hellblazer.delos.choam.support.InvalidTransaction;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.JohnHancock;
import com.hellblazer.delos.state.Mutator;
import com.hellblazer.delos.state.SqlStateMachine.CallResult;
import com.hellblazer.delos.stereotomy.EventCoordinates;
import com.hellblazer.delos.stereotomy.KeyState;
import com.hellblazer.delos.stereotomy.db.UniKERL;
import com.hellblazer.delos.stereotomy.event.AttachmentEvent;
import com.hellblazer.delos.stereotomy.event.KeyEvent;
import com.hellblazer.delos.stereotomy.event.proto.KeyState_;
import com.hellblazer.delos.stereotomy.event.proto.Validation_;
import com.hellblazer.delos.stereotomy.event.proto.Validations;
import com.hellblazer.delos.stereotomy.event.protobuf.KeyStateImpl;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;

import java.sql.Connection;
import java.sql.JDBCType;
import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;

/**
 * @author hal.hildebrand
 */
public class ShardedKERL extends UniKERL {

    private final Mutator  mutator;
    private final Duration timeout;

    public ShardedKERL(Connection connection, Mutator mutator, Duration timeout, DigestAlgorithm digestAlgorithm) {
        super(connection, digestAlgorithm);
        this.mutator = mutator;
        this.timeout = timeout;
    }

    @Override
    public KeyState append(KeyEvent event) {
        var call = mutator.call("{ ? = call stereotomy.append(?, ?, ?) }", Collections.singletonList(JDBCType.BINARY),
                                event.getBytes(), event.getIlk(), DigestAlgorithm.DEFAULT.digestCode());
        CompletableFuture<CallResult> submitted;
        try {
            submitted = mutator.execute(call, timeout);
        } catch (InvalidTransaction e) {
            throw new IllegalStateException(e);
        }
        var b = submitted.thenApply(callResult -> {
            return (byte[]) callResult.outValues.get(0);
        });
        try {
            return b == null ? null : new KeyStateImpl(b.get());
        } catch (InvalidProtocolBufferException e) {
            return null;
        } catch (ExecutionException e) {
            throw new RuntimeException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
    }

    @Override
    public Void append(List<AttachmentEvent> events) {
        var call = mutator.call("{ ? = call stereotomy.appendAttachments(?) }",
                                Collections.singletonList(JDBCType.BINARY),
                                events.stream().map(AttachmentEvent::getBytes).toList());
        CompletableFuture<CallResult> submitted;
        try {
            submitted = mutator.execute(call, timeout);
        } catch (InvalidTransaction e) {
            throw new StatusRuntimeException(Status.INVALID_ARGUMENT);
        }
        return null;
    }

    @Override
    public List<KeyState> append(List<KeyEvent> events, List<AttachmentEvent> attachments) {
        var batch = mutator.batch();
        for (KeyEvent event : events) {
            batch.execute(
            mutator.call("{ ? = call stereotomy.append(?, ?, ?) }", Collections.singletonList(JDBCType.BINARY),
                         event.getBytes(), event.getIlk(), DigestAlgorithm.DEFAULT.digestCode()));
        }
        try {
            return batch.submit(timeout)
                        .thenApply(results -> results.stream()
                                                     .map(result -> (CallResult) result)
                                                     .map(cr -> cr.get(0))
                                                     .map(o -> (byte[]) o)
                                                     .map(b -> {
                                                         try {
                                                             return new KeyStateImpl(keyStateOf(b));
                                                         } catch (InvalidProtocolBufferException e) {
                                                             return (KeyState) null;
                                                         }
                                                     })
                                                     .toList())
                        .get();
        } catch (InvalidTransaction | InterruptedException | ExecutionException e) {
            throw new IllegalStateException(e);
        }

    }

    @Override
    public Void appendValidations(EventCoordinates coordinates, Map<EventCoordinates, JohnHancock> validations) {
        if (validations.isEmpty()) {
            return null;
        }
        // a change to the replica: it goes through consensus, the connection this reads with cannot write
        var serialized = Validations.newBuilder()
                                    .setCoordinates(coordinates.toEventCoords())
                                    .addAllValidations(validations.entrySet()
                                                                  .stream()
                                                                  .map(e -> Validation_.newBuilder()
                                                                                       .setValidator(
                                                                                       e.getKey().toEventCoords())
                                                                                       .setSignature(
                                                                                       e.getValue().toSig())
                                                                                       .build())
                                                                  .toList())
                                    .build()
                                    .toByteArray();
        var call = mutator.call("{ ? = call stereotomy.appendValidations(?) }",
                                Collections.singletonList(JDBCType.BINARY), serialized);
        try {
            mutator.execute(call, timeout).get();
        } catch (InvalidTransaction e) {
            throw new IllegalStateException(e);
        } catch (ExecutionException e) {
            throw new IllegalStateException(e.getCause());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return null;
    }

    private KeyState_ keyStateOf(byte[] b) throws InvalidProtocolBufferException {
        return KeyState_.parseFrom(b);
    }
}
