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
import com.hellblazer.delos.state.IdempotencyKey;
import com.hellblazer.delos.state.Mutator;
import com.hellblazer.delos.state.SqlStateMachine.CallResult;
import com.hellblazer.delos.state.proto.Call;
import com.hellblazer.delos.stereotomy.EventCoordinates;
import com.hellblazer.delos.stereotomy.KeyState;
import com.hellblazer.delos.stereotomy.LogsUnavailableException;
import com.hellblazer.delos.stereotomy.db.UniKERL;
import com.hellblazer.delos.stereotomy.event.AttachmentEvent;
import com.hellblazer.delos.stereotomy.event.KeyEvent;
import com.hellblazer.delos.stereotomy.event.proto.Validation_;
import com.hellblazer.delos.stereotomy.event.proto.Validations;
import com.hellblazer.delos.stereotomy.event.protobuf.KeyStateImpl;
import com.hellblazer.delos.stereotomy.processing.InvalidKeyEventException;
import com.hellblazer.delos.stereotomy.processing.KeyEventProcessingException;
import com.hellblazer.delos.stereotomy.services.grpc.proto.KeyEventsContext;
import com.hellblazer.delos.stereotomy.services.grpc.proto.KeyStates;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;

import java.sql.Connection;
import java.sql.JDBCType;
import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;

/**
 * KERL whose writes are stored procedure calls on the replicated sql state. Each write carries its own
 * {@link IdempotencyKey}, so a resubmission of it is applied at most once while the state has idempotency keys enabled:
 * a late retry cannot move an identifier's current key state back.
 *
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
        return append(event, IdempotencyKey.random());
    }

    /**
     * As {@link #append(KeyEvent)}, under the caller's key: calling again with the same key and event is answered with
     * what the first application returned
     */
    public KeyState append(KeyEvent event, IdempotencyKey key) {
        CompletableFuture<CallResult> submitted;
        try {
            submitted = mutator.execute(appendCall(event), timeout, key);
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
            throw refusal(e).orElseGet(() -> new RuntimeException(e));
        } catch (InterruptedException e) {
            throw interrupted(e);
        }
    }

    @Override
    public Void append(List<AttachmentEvent> events) {
        return append(events, IdempotencyKey.random());
    }

    /**
     * As {@link #append(List)}, under the caller's key
     */
    public Void append(List<AttachmentEvent> events, IdempotencyKey key) {
        try {
            mutator.execute(attachmentsCall(events), timeout, key).get();
        } catch (InvalidTransaction e) {
            throw new StatusRuntimeException(Status.INVALID_ARGUMENT);
        } catch (ExecutionException e) {
            throw new IllegalStateException(e.getCause());
        } catch (InterruptedException e) {
            throw interrupted(e);
        }
        return null;
    }

    @Override
    public List<KeyState> append(List<KeyEvent> events, List<AttachmentEvent> attachments) {
        return append(events, attachments, IdempotencyKey.random());
    }

    /**
     * As {@link #append(List, List)}, under the caller's key, which names the key events and the attachments together
     */
    public List<KeyState> append(List<KeyEvent> events, List<AttachmentEvent> attachments, IdempotencyKey key) {
        var batch = mutator.batch();
        if (!events.isEmpty()) {
            // together, as a rotation may bring the interactions before it
            batch.execute(eventsCall(events));
        }
        if (!attachments.isEmpty()) {
            // after the events they are attached to
            batch.execute(attachmentsCall(attachments));
        }
        try {
            var results = batch.submit(timeout, key).get();
            if (events.isEmpty()) {
                return Collections.emptyList();
            }
            return KeyStates.parseFrom((byte[]) ((CallResult) results.getFirst()).get(0))
                            .getKeyStatesList()
                            .stream()
                            .map(s -> (KeyState) new KeyStateImpl(s))
                            .toList();
        } catch (ExecutionException e) {
            throw refusal(e).orElseGet(() -> new IllegalStateException(e.getCause()));
        } catch (InterruptedException e) {
            throw interrupted(e);
        } catch (InvalidTransaction | InvalidProtocolBufferException e) {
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
            throw interrupted(e);
        }
        return null;
    }

    private Call appendCall(KeyEvent event) {
        return mutator.call("{ ? = call stereotomy.append(?, ?, ?) }", Collections.singletonList(JDBCType.BINARY),
                            event.getBytes(), event.getIlk(), getDigestAlgorithm().digestCode());
    }

    private Call eventsCall(List<KeyEvent> events) {
        return mutator.call("{ ? = call stereotomy.appendEvents(?, ?) }", Collections.singletonList(JDBCType.BINARY),
                            KeyEventsContext.newBuilder()
                                            .addAllKeyEvent(events.stream().map(KeyEvent::toKeyEvent_).toList())
                                            .build()
                                            .toByteArray(), getDigestAlgorithm().digestCode());
    }

    /** Nobody waits for the answer any more. What was submitted may be executed all the same */
    private static LogsUnavailableException interrupted(InterruptedException e) {
        Thread.currentThread().interrupt();
        return new LogsUnavailableException("Interrupted before the log answered", e);
    }

    /** The database wraps what the log throws. Whoever appends has to know that the log refused, not that it failed */
    private static Optional<RuntimeException> refusal(Throwable thrown) {
        for (var e = thrown; e != null; e = e.getCause()) {
            if (e instanceof InvalidKeyEventException || e instanceof KeyEventProcessingException) {
                return Optional.of((RuntimeException) e);
            }
        }
        return Optional.empty();
    }

    private Call attachmentsCall(List<AttachmentEvent> events) {
        return mutator.call("{ ? = call stereotomy.appendAttachments(?) }", Collections.singletonList(JDBCType.BINARY),
                            // an SQL array: a list would go as a serialized Java object, which no replica reads
                            (Object) events.stream().map(AttachmentEvent::getBytes).toArray(byte[][]::new));
    }
}
