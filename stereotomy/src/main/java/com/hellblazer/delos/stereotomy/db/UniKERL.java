/*
 * Copyright (c) 2021, salesforce.com, inc.
 * All rights reserved.
 * SPDX-License-Identifier: BSD-3-Clause
 * For full license text, see the LICENSE file in the repo root or https://opensource.org/licenses/BSD-3-Clause
 */
package com.hellblazer.delos.stereotomy.db;

import com.google.protobuf.InvalidProtocolBufferException;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.JohnHancock;
import com.hellblazer.delos.cryptography.proto.Sig;
import com.hellblazer.delos.stereotomy.DigestKERL;
import com.hellblazer.delos.stereotomy.EventCoordinates;
import com.hellblazer.delos.stereotomy.KEL;
import com.hellblazer.delos.stereotomy.KeyState;
import com.hellblazer.delos.stereotomy.event.AttachmentEvent;
import com.hellblazer.delos.stereotomy.event.AttachmentEvent.Attachment;
import com.hellblazer.delos.stereotomy.event.AttachmentEvent.AttachmentImpl;
import com.hellblazer.delos.stereotomy.event.KeyEvent;
import com.hellblazer.delos.stereotomy.event.Seal;
import com.hellblazer.delos.stereotomy.event.proto.EventCoords;
import com.hellblazer.delos.stereotomy.event.proto.Sealed;
import com.hellblazer.delos.stereotomy.event.proto.Validations;
import com.hellblazer.delos.stereotomy.services.grpc.proto.KeyEventsContext;
import com.hellblazer.delos.stereotomy.services.grpc.proto.KeyStates;
import com.hellblazer.delos.stereotomy.event.protobuf.AttachmentEventImpl;
import com.hellblazer.delos.stereotomy.event.protobuf.KeyStateImpl;
import com.hellblazer.delos.stereotomy.event.protobuf.ProtobufEventFactory;
import com.hellblazer.delos.stereotomy.identifier.Identifier;
import com.hellblazer.delos.stereotomy.processing.InvalidKeyEventException;
import com.hellblazer.delos.stereotomy.processing.Delegations;
import com.hellblazer.delos.stereotomy.processing.KeyEventProcessor;
import com.hellblazer.delos.stereotomy.processing.ReceivedSignatures;
import org.bouncycastle.mime.encoding.Base64InputStream;
import org.bouncycastle.mime.encoding.Base64OutputStream;
import org.h2.jdbc.JdbcSQLIntegrityConstraintViolationException;
import org.jooq.DSLContext;
import org.jooq.Record1;
import org.jooq.SQLDialect;
import org.jooq.exception.DataAccessException;
import org.jooq.impl.DSL;
import org.joou.ULong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.Charset;
import java.sql.Connection;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

import static com.hellblazer.delos.stereotomy.event.protobuf.ProtobufEventFactory.toKeyEvent;
import static com.hellblazer.delos.stereotomy.schema.tables.Attachment.ATTACHMENT;
import static com.hellblazer.delos.stereotomy.schema.tables.Coordinates.COORDINATES;
import static com.hellblazer.delos.stereotomy.schema.tables.CurrentKeyState.CURRENT_KEY_STATE;
import static com.hellblazer.delos.stereotomy.schema.tables.Event.EVENT;
import static com.hellblazer.delos.stereotomy.schema.tables.Identifier.IDENTIFIER;
import static com.hellblazer.delos.stereotomy.schema.tables.Receipt.RECEIPT;
import static com.hellblazer.delos.stereotomy.schema.tables.Validation.VALIDATION;
import static com.hellblazer.delos.utils.Utils.b64;

/**
 * @author hal.hildebrand
 */
abstract public class UniKERL implements DigestKERL {

    public static final String DIGEST_NONE_ENCODED = b64(Digest.NONE.getBytes());
    private static final Logger            log = LoggerFactory.getLogger(UniKERL.class);
    protected final      DigestAlgorithm   digestAlgorithm;
    protected final      DSLContext        dsl;
    protected final      KeyEventProcessor processor;

    /**
     * The log of a replica, which has the events of a delegate but not always those of its delegator. It does not look for
     * the seals
     */
    public UniKERL(Connection connection, DigestAlgorithm digestAlgorithm) {
        this(connection, digestAlgorithm, Delegations.NOT_CHECKED);
    }

    public UniKERL(Connection connection, DigestAlgorithm digestAlgorithm, Delegations delegations) {
        this.digestAlgorithm = digestAlgorithm;
        this.dsl = DSL.using(connection, SQLDialect.H2);
        processor = new KeyEventProcessor(this, delegations);
    }

    /**
     * @param kel the log that the context writes to
     */
    static void append(DSLContext dsl, KEL kel, AttachmentEvent attachment) {
        if (attachment.attachments().seals().isEmpty() && attachment.attachments().endorsements().isEmpty()) {
            return;
        }
        var coordinates = attachment.coordinates();
        final var identBytes = b64(coordinates.getIdentifier().toIdent());
        register(dsl, identBytes, kel.getDigestAlgorithm());

        Record1<Long> id;
        try {
            id = dsl.insertInto(COORDINATES)
                    .set(COORDINATES.DIGEST, b64(coordinates.getDigest().getBytes()))
                    .set(COORDINATES.IDENTIFIER,
                         dsl.select(IDENTIFIER.ID).from(IDENTIFIER).where(IDENTIFIER.PREFIX.eq(identBytes)))
                    .set(COORDINATES.ILK, coordinates.getIlk())
                    .set(COORDINATES.SEQUENCE_NUMBER, coordinates.getSequenceNumber().toBigInteger())
                    .returningResult(COORDINATES.ID)
                    .fetchOne();
        } catch (DataAccessException e) {
            // Already exists
            id = dsl.select(COORDINATES.ID)
                    .from(COORDINATES)
                    .join(IDENTIFIER)
                    .on(IDENTIFIER.PREFIX.eq(b64(coordinates.getIdentifier().toIdent())))
                    .where(COORDINATES.IDENTIFIER.eq(IDENTIFIER.ID))
                    .and(COORDINATES.DIGEST.eq(b64(coordinates.getDigest().getBytes())))
                    .and(COORDINATES.SEQUENCE_NUMBER.eq(coordinates.getSequenceNumber().toBigInteger()))
                    .and(COORDINATES.ILK.eq(coordinates.getIlk()))
                    .fetchOne();
        }
        var count = new AtomicInteger();
        for (Seal s : attachment.attachments().seals()) {
            final var bytes = s.toSealed().toByteArray();
            var seal = b64(bytes);
            count.accumulateAndGet(dsl.mergeInto(ATTACHMENT)
                                      .usingDual()
                                      .on(ATTACHMENT.FOR.eq(id.value1()))
                                      .and(ATTACHMENT.SEAL.eq(seal))
                                      .whenNotMatchedThenInsert()
                                      .set(ATTACHMENT.FOR, id.value1())
                                      .set(ATTACHMENT.SEAL, seal)
                                      .execute(), Integer::sum);
        }
        log.info("appended: {} seals out of: {} coords: {}", count.get(), attachment.attachments().seals().size(),
                 coordinates);

        count.set(0);
        for (var entry : attachment.attachments().endorsements().entrySet()) {
            var witness = entry.getKey();
            var stored = dsl.select(RECEIPT.SIGNATURE)
                            .from(RECEIPT)
                            .where(RECEIPT.FOR.eq(id.value1()))
                            .and(RECEIPT.WITNESS.eq(witness))
                            .fetchOne(r -> signature(r.value1()));
            var kept = ReceivedSignatures.endorsement(kel, coordinates, witness, stored, entry.getValue());
            if (!kept.equals(stored)) {
                var receipt = dsl.newRecord(RECEIPT);
                receipt.setFor(id.value1());
                receipt.setWitness(witness);
                receipt.setSignature(b64(kept.toSig()));
                count.accumulateAndGet(receipt.merge(), Integer::sum);
            }
        }
        log.info("appended: {} endorsements out of: {} coords: {}", count.get(),
                 attachment.attachments().endorsements().size(), coordinates);
    }

    /**
     * @return the signature, or null if it cannot be read
     */
    private static JohnHancock signature(String stored) {
        try {
            return JohnHancock.from(Sig.parseFrom(b64(stored)));
        } catch (InvalidProtocolBufferException | RuntimeException e) {
            log.error("Error deserializing signature", e);
            return null;
        }
    }

    public static void register(DSLContext context, String identBytes, DigestAlgorithm algorithm) {
        try {
            context.mergeInto(IDENTIFIER)
                   .using(context.selectOne())
                   .on(IDENTIFIER.PREFIX.eq(identBytes))
                   .whenNotMatchedThenInsert(IDENTIFIER.PREFIX, IDENTIFIER.PLACEMENT)
                   .values(identBytes, b64(algorithm.digest(b64(identBytes)).getBytes()))
                   .execute();
        } catch (DataAccessException e) {
            if (e.getCause() instanceof JdbcSQLIntegrityConstraintViolationException icv) {
                log.trace("Constraint violation ignored: {}", icv.toString());
            } else {
                throw e;
            }
        }
    }

    /**
     * Remove another event that has the coordinates of this one, with what was attached to it. The events that follow it
     * go too, as their coordinates refer to its digest.
     */
    static void replace(DSLContext context, KeyEvent event, DigestAlgorithm digestAlgorithm) {
        var coordinates = event.getCoordinates();
        var other = context.select(EVENT.COORDINATES)
                           .from(EVENT)
                           .join(COORDINATES)
                           .on(EVENT.COORDINATES.eq(COORDINATES.ID))
                           .join(IDENTIFIER)
                           .on(COORDINATES.IDENTIFIER.eq(IDENTIFIER.ID))
                           .where(IDENTIFIER.PREFIX.eq(b64(coordinates.getIdentifier().toIdent())))
                           .and(COORDINATES.DIGEST.eq(b64(coordinates.getDigest().getBytes())))
                           .and(COORDINATES.SEQUENCE_NUMBER.eq(coordinates.getSequenceNumber().toBigInteger()))
                           .and(COORDINATES.ILK.eq(coordinates.getIlk()))
                           .and(EVENT.DIGEST.ne(b64(event.hash(digestAlgorithm).getBytes())))
                           .fetchOne(EVENT.COORDINATES);
        if (other == null) {
            return;
        }
        // The last first: the database would follow a whole log from its first event in calls within each other
        var following = new ArrayDeque<Long>();
        var open = new ArrayDeque<Long>(List.of(other));
        while (!open.isEmpty()) {
            var at = open.remove();
            following.push(at);
            open.addAll(context.select(COORDINATES.ID)
                               .from(COORDINATES)
                               .join(EVENT)
                               .on(COORDINATES.DIGEST.eq(EVENT.DIGEST))
                               .where(EVENT.COORDINATES.eq(at))
                               .fetch(COORDINATES.ID));
        }
        for (var at : following) {
            // the current state goes with the event if it was the last one, and is set as the new events are appended
            context.deleteFrom(EVENT).where(EVENT.COORDINATES.eq(at)).execute();
            // and with the coordinates all that is attached
            context.deleteFrom(COORDINATES).where(COORDINATES.ID.eq(at)).execute();
        }
    }

    public static void append(DSLContext context, KeyEvent event, KeyState newState, DigestAlgorithm digestAlgorithm) {
        assert newState != null;
        final EventCoordinates prevCoords = event.getPrevious();
        final var preIdentifier = context.select(IDENTIFIER.ID)
                                         .from(IDENTIFIER)
                                         .where(IDENTIFIER.PREFIX.eq(b64(prevCoords.getIdentifier().toIdent())));
        final var prev = context.select(COORDINATES.ID)
                                .from(COORDINATES)
                                .where(COORDINATES.DIGEST.eq(b64(prevCoords.getDigest().getBytes())))
                                .and(COORDINATES.IDENTIFIER.eq(preIdentifier))
                                .and(COORDINATES.SEQUENCE_NUMBER.eq(prevCoords.getSequenceNumber().toBigInteger()))
                                .and(COORDINATES.ILK.eq(prevCoords.getIlk()))
                                .fetchOne();
        if (prev == null) {
            log.error("Cannot find previous coordinates: {}", prevCoords);
            throw new IllegalArgumentException(
            "Cannot find previous coordinates: " + prevCoords + " for inserted event");
        }
        final var identBytes = b64(event.getIdentifier().toIdent());
        register(context, identBytes, digestAlgorithm);

        var identifierId = context.select(IDENTIFIER.ID)
                                  .from(IDENTIFIER)
                                  .where(IDENTIFIER.PREFIX.eq(identBytes))
                                  .fetchOne();
        long id;
        try {
            id = context.insertInto(COORDINATES)
                        // as the event names it: a rotation may retire a conflicting event with the same coordinates
                        .set(COORDINATES.DIGEST, b64(event.getCoordinates().getDigest().getBytes()))
                        .set(COORDINATES.IDENTIFIER,
                             context.select(IDENTIFIER.ID).from(IDENTIFIER).where(IDENTIFIER.PREFIX.eq(identBytes)))
                        .set(COORDINATES.ILK, event.getIlk())
                        .set(COORDINATES.SEQUENCE_NUMBER, event.getSequenceNumber().toBigInteger())
                        .returningResult(COORDINATES.ID)
                        .fetchOne()
                        .value1();
        } catch (DataAccessException e) {
            log.trace("already published: {} : {}", event.getCoordinates(), e.toString());
            // Already exists
            var coordinates = event.getCoordinates();
            id = context.select(COORDINATES.ID)
                        .from(COORDINATES)
                        .join(IDENTIFIER)
                        .on(IDENTIFIER.PREFIX.eq(b64(coordinates.getIdentifier().toIdent())))
                        .where(COORDINATES.IDENTIFIER.eq(IDENTIFIER.ID))
                        .and(COORDINATES.DIGEST.eq(b64(coordinates.getDigest().getBytes())))
                        .and(COORDINATES.SEQUENCE_NUMBER.eq(coordinates.getSequenceNumber().toBigInteger()))
                        .and(COORDINATES.ILK.eq(coordinates.getIlk()))
                        .fetchOne()
                        .value1();
        }

        final var digest = event.hash(digestAlgorithm);
        try {
            context.insertInto(EVENT)
                   .set(EVENT.COORDINATES, id)
                   .set(EVENT.DIGEST, b64(digest.getBytes()))
                   .set(EVENT.CONTENT, compress(event.getBytes()))
                   .set(EVENT.CURRENT_STATE, compress(newState.getBytes()))
                   .execute();
        } catch (DataAccessException e) {
            var stored = context.select(EVENT.DIGEST).from(EVENT).where(EVENT.COORDINATES.eq(id)).fetchOne();
            if (stored == null) {
                throw e; // the database failed, and there is nothing wrong with the event
            }
            if (!stored.value1().equals(b64(digest.getBytes()))) {
                // the state would be that of an event which is not in the log
                throw new InvalidKeyEventException(
                "Another event is stored at: %s".formatted(event.getCoordinates()));
            }
            log.trace("already inserted event: {} : {}", e, e.toString());
        }
        context.mergeInto(CURRENT_KEY_STATE)
               .using(context.selectOne())
               .on(CURRENT_KEY_STATE.IDENTIFIER.eq(identifierId.value1()))
               .whenMatchedThenUpdate()
               .set(CURRENT_KEY_STATE.CURRENT, id)
               .whenNotMatchedThenInsert()
               .set(CURRENT_KEY_STATE.IDENTIFIER, identifierId.value1())
               .set(CURRENT_KEY_STATE.CURRENT, id)
               .execute();
        log.info("Inserted key state: {}", event);
    }

    public static void appendAttachments(Connection connection, byte[][] attachments) {
        // in the transaction of whoever calls the alias: one of its own would commit that
        var context = DSL.using(connection, SQLDialect.H2);
        var kel = new UniKERLDirect(connection, DigestAlgorithm.DEFAULT);
        for (var bytes : attachments) {
            AttachmentEvent event;
            try {
                event = new AttachmentEventImpl(
                com.hellblazer.delos.stereotomy.event.proto.AttachmentEvent.parseFrom(bytes));
            } catch (InvalidProtocolBufferException e) {
                log.error("Error deserializing attachment event", e);
                continue;
            }
            append(context, kel, event);
        }
    }

    /**
     * The {@code stereotomy.appendValidations} SQL alias: {@link #appendValidations} for a change that reaches the
     * database through consensus
     *
     * @param serialized the bytes of a {@code Validations} message
     */
    public static void appendValidationsCall(Connection connection, byte[] serialized)
    throws InvalidProtocolBufferException {
        var validations = Validations.parseFrom(serialized);
        // the order of the message, so every replica inserts the rows in the same order
        var signatures = new LinkedHashMap<EventCoordinates, JohnHancock>();
        validations.getValidationsList()
                   .forEach(v -> signatures.put(EventCoordinates.from(v.getValidator()),
                                                JohnHancock.from(v.getSignature())));
        appendValidations(DSL.using(connection, SQLDialect.H2), new UniKERLDirect(connection, DigestAlgorithm.DEFAULT),
                          EventCoordinates.from(validations.getCoordinates()), signatures);
    }

    /**
     * The {@code stereotomy.appendEvent} SQL alias. The replicated state has the events of all of its identifiers in one
     * order, so a delegated event needs the seal of its delegator in it
     */
    public static byte[] appendEvent(Connection connection, byte[] event, String ilk, int digestCode) {
        final var uni = new UniKERLDirect(connection, DigestAlgorithm.fromDigestCode(digestCode), Delegations.SAME_LOG);
        var keyEvent = ProtobufEventFactory.toKeyEvent(event, ilk);
        if (keyEvent == null) {
            throw new InvalidKeyEventException("Not an event of type: %s".formatted(ilk));
        }
        // in the transaction of whoever calls the alias: one of its own would commit that
        var result = uni.append(DSL.using(connection, SQLDialect.H2), keyEvent);

        return result == null ? null : result.getBytes();
    }

    /**
     * The {@code stereotomy.appendEvents} SQL alias, for events that go into the log together. As in {@link #appendEvent}, a
     * delegated event needs its seal
     *
     * @param serialized the bytes of a {@code KeyEventsContext} message
     * @return the bytes of a {@code KeyStates} message with the state after each event
     */
    public static byte[] appendEvents(Connection connection, byte[] serialized, int digestCode)
    throws InvalidProtocolBufferException {
        var uni = new UniKERLDirect(connection, DigestAlgorithm.fromDigestCode(digestCode), Delegations.SAME_LOG);
        var events = KeyEventsContext.parseFrom(serialized)
                                     .getKeyEventList()
                                     .stream()
                                     .map(ProtobufEventFactory::from)
                                     .toList();
        // in the transaction of whoever calls the alias: one of its own would commit that
        var states = uni.append(DSL.using(connection, SQLDialect.H2), events, List.of());
        return KeyStates.newBuilder()
                        .addAllKeyStates(states.stream().map(KeyState::toKeyState_).toList())
                        .build()
                        .toByteArray();
    }

    /**
     * @param kel the log that the context writes to
     */
    static void appendValidations(DSLContext dsl, KEL kel, EventCoordinates coordinates,
                                  Map<EventCoordinates, JohnHancock> validations) {
        if (validations.isEmpty()) {
            return;
        }
        final var identBytes = b64(coordinates.getIdentifier().toIdent());
        // One at a time, so that what is stored is still there when the one to keep has been chosen
        UniKERLDirect.lock(dsl, identBytes, kel.getDigestAlgorithm());

        Record1<Long> id;
        try {
            id = dsl.insertInto(COORDINATES)
                    .set(COORDINATES.DIGEST, b64(coordinates.getDigest().getBytes()))
                    .set(COORDINATES.IDENTIFIER,
                         dsl.select(IDENTIFIER.ID).from(IDENTIFIER).where(IDENTIFIER.PREFIX.eq(identBytes)))
                    .set(COORDINATES.ILK, coordinates.getIlk())
                    .set(COORDINATES.SEQUENCE_NUMBER, coordinates.getSequenceNumber().toBigInteger())
                    .returningResult(COORDINATES.ID)
                    .fetchOne();
        } catch (DataAccessException e) {
            // Already exists
            id = dsl.select(COORDINATES.ID)
                    .from(COORDINATES)
                    .join(IDENTIFIER)
                    .on(IDENTIFIER.PREFIX.eq(b64(coordinates.getIdentifier().toIdent())))
                    .where(COORDINATES.IDENTIFIER.eq(IDENTIFIER.ID))
                    .and(COORDINATES.DIGEST.eq(b64(coordinates.getDigest().getBytes())))
                    .and(COORDINATES.SEQUENCE_NUMBER.eq(coordinates.getSequenceNumber().toBigInteger()))
                    .and(COORDINATES.ILK.eq(coordinates.getIlk()))
                    .fetchOne();
            if (id == null) {
                log.info("Not found!: {}", coordinates.getIdentifier());
            }
        }
        if (id == null) {
            log.info("Not inserted!: {}", coordinates.getIdentifier());
        }
        var result = new AtomicInteger();
        var l = id.value1();
        validations.forEach((coords, signature) -> {
            var validator = b64(coords.toEventCoords());
            var stored = dsl.select(VALIDATION.SIGNATURE)
                            .from(VALIDATION)
                            .where(VALIDATION.FOR.eq(l))
                            .and(VALIDATION.VALIDATOR.eq(validator))
                            .fetchOne(r -> signature(r.value1()));
            var kept = ReceivedSignatures.validation(kel, coordinates, coords, stored, signature);
            if (!kept.equals(stored)) {
                var vRec = dsl.newRecord(VALIDATION);
                vRec.setFor(l);
                vRec.setValidator(validator);
                vRec.setSignature(b64(kept.toSig()));
                result.accumulateAndGet(vRec.merge(), Integer::sum);
            }
        });
        log.info("Inserted validations: {} out of : {} for event: {}", result.get(), validations.size(), coordinates);
    }

    public static String compress(byte[] input) {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (var out = new Base64OutputStream(baos);
             GZIPOutputStream gzos = new GZIPOutputStream(out);
             ByteArrayInputStream bais = new ByteArrayInputStream(input)) {
            bais.transferTo(gzos);
            gzos.finish();
            gzos.flush();
            baos.flush();
            out.flush();
            baos.flush();
        } catch (IOException e) {
            throw new IllegalStateException("unable to compress input bytes", e);
        }
        return baos.toString();
    }

    public static byte[] decompress(String input) {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (Base64InputStream b64 = new Base64InputStream(
        new ByteArrayInputStream(input.getBytes(Charset.defaultCharset())));
             GZIPInputStream gis = new GZIPInputStream(b64)) {
            gis.transferTo(baos);
            baos.flush();
        } catch (IOException e) {
            throw new IllegalStateException("unable to decompress input bytes", e);
        }
        return baos.toByteArray();
    }

    public static void initialize(DSLContext dsl) {
        dsl.transaction(ctx -> {
            var context = DSL.using(ctx);
            final var ecNone = EventCoordinates.NONE;

            context.mergeInto(IDENTIFIER)
                   .using(context.selectOne())
                   .on(IDENTIFIER.ID.eq(0L))
                   .whenNotMatchedThenInsert(IDENTIFIER.ID, IDENTIFIER.PREFIX)
                   .values(0L, b64(ecNone.getIdentifier().toIdent()))
                   .execute();

            var bNone = b64(ecNone.getDigest().getBytes());
            context.mergeInto(EVENT)
                   .using(context.selectOne())
                   .on(EVENT.COORDINATES.eq(0L))
                   .whenNotMatchedThenInsert(EVENT.COORDINATES, EVENT.DIGEST, EVENT.CONTENT)
                   .values(0L, bNone, compress(new byte[0]))
                   .execute();

            context.mergeInto(COORDINATES)
                   .using(context.selectOne())
                   .on(COORDINATES.ID.eq(0L))
                   .whenNotMatchedThenInsert(COORDINATES.ID, COORDINATES.DIGEST, COORDINATES.IDENTIFIER,
                                             COORDINATES.SEQUENCE_NUMBER, COORDINATES.ILK)
                   .values(0L, bNone, 0L, ecNone.getSequenceNumber().toBigInteger(), ecNone.getIlk())
                   .execute();
        });
    }

    public static void initializeKERL(Connection connection) {
        initialize(DSL.using(connection, SQLDialect.H2));
    }

    @Override
    public Attachment getAttachment(EventCoordinates coordinates) {
        var resolved = dsl.select(COORDINATES.ID)
                          .from(COORDINATES)
                          .join(IDENTIFIER)
                          .on(IDENTIFIER.PREFIX.eq(b64(coordinates.getIdentifier().toIdent())))
                          .where(COORDINATES.IDENTIFIER.eq(IDENTIFIER.ID))
                          .and(COORDINATES.DIGEST.eq(b64(coordinates.getDigest().getBytes())))
                          .and(COORDINATES.SEQUENCE_NUMBER.eq(coordinates.getSequenceNumber().toBigInteger()))
                          .and(COORDINATES.ILK.eq(coordinates.getIlk()))
                          .and(COORDINATES.SEQUENCE_NUMBER.eq(coordinates.getSequenceNumber().toBigInteger()))
                          .fetchOne();
        if (resolved == null) {
            return null;
        }

        var seals = dsl.select(ATTACHMENT.SEAL)
                       .from(ATTACHMENT)
                       .where(ATTACHMENT.FOR.eq(resolved.value1()))
                       // not as they arrived: readers compare the answers of several members
                       .orderBy(ATTACHMENT.SEAL)
                       .fetch()
                       .stream()
                       .map(r -> {
                           try {
                               return Seal.from(Sealed.parseFrom(b64(r.value1())));
                           } catch (InvalidProtocolBufferException e) {
                               log.error("Error deserializing seal: {}", e);
                               return null;
                           }
                       })
                       .filter(Objects::nonNull)
                       .toList();

        record receipt(int witness, Sig signature) {
        }
        var receipts = dsl.select(RECEIPT.WITNESS, RECEIPT.SIGNATURE)
                          .from(RECEIPT)
                          .where(RECEIPT.FOR.eq(resolved.value1()))
                          .fetch()
                          .stream()
                          .map(r -> {
                              try {
                                  return new receipt(r.value1(), Sig.parseFrom(b64(r.value2())));
                              } catch (InvalidProtocolBufferException e) {
                                  log.error("Error deserializing signature witness: {}", e);
                                  return null;
                              }
                          })
                          .filter(Objects::nonNull)
                          .collect(Collectors.toMap(r -> r.witness, r -> JohnHancock.from(r.signature)));
        return new AttachmentImpl(seals, receipts);
    }

    @Override
    public DigestAlgorithm getDigestAlgorithm() {
        return digestAlgorithm;
    }

    @Override
    public KeyEvent getKeyEvent(Digest digest) {
        var result = dsl.select(EVENT.CONTENT, COORDINATES.ILK)
                        .from(EVENT)
                        .join(COORDINATES)
                        .on(COORDINATES.ID.eq(EVENT.COORDINATES))
                        .where(EVENT.DIGEST.eq(b64(digest.getBytes())))
                        .fetchOptional()
                        .map(r -> toKeyEvent(decompress(r.value1()), r.value2()))
                        .orElse(null);
        log.info("Get key event: {} result: {}", digest, result);
        return result;
    }

    @Override
    public KeyEvent getKeyEvent(EventCoordinates coordinates) {
        var result = dsl.select(EVENT.CONTENT, COORDINATES.ILK)
                        .from(EVENT)
                        .join(COORDINATES)
                        .on(EVENT.COORDINATES.eq(COORDINATES.ID))
                        .join(IDENTIFIER)
                        .on(IDENTIFIER.PREFIX.eq(b64(coordinates.getIdentifier().toIdent())))
                        .where(COORDINATES.IDENTIFIER.eq(IDENTIFIER.ID))
                        .and(COORDINATES.DIGEST.eq(b64(coordinates.getDigest().getBytes())))
                        .and(COORDINATES.SEQUENCE_NUMBER.eq(coordinates.getSequenceNumber().toBigInteger()))
                        .and(COORDINATES.ILK.eq(coordinates.getIlk()))
                        .and(COORDINATES.SEQUENCE_NUMBER.eq(coordinates.getSequenceNumber().toBigInteger()))
                        .fetchOptional()
                        .map(r -> toKeyEvent(decompress(r.value1()), r.value2()))
                        .orElse(null);
        log.info("Get key event: {} result: {}", coordinates, result);
        return result;
    }

    @Override
    public KeyState getKeyState(EventCoordinates coordinates) {
        var result = dsl.select(EVENT.CURRENT_STATE)
                        .from(EVENT)
                        .join(COORDINATES)
                        .on(EVENT.COORDINATES.eq(COORDINATES.ID))
                        .join(IDENTIFIER)
                        .on(IDENTIFIER.PREFIX.eq(b64(coordinates.getIdentifier().toIdent())))
                        .where(COORDINATES.IDENTIFIER.eq(IDENTIFIER.ID))
                        .and(COORDINATES.DIGEST.eq(b64(coordinates.getDigest().getBytes())))
                        .and(COORDINATES.SEQUENCE_NUMBER.eq(coordinates.getSequenceNumber().toBigInteger()))
                        .and(COORDINATES.ILK.eq(coordinates.getIlk()))
                        // the event that stands for none has no state
                        .and(EVENT.CURRENT_STATE.isNotNull())
                        .fetchOptional()
                        .map(r -> {
                            try {
                                return new KeyStateImpl(decompress(r.value1()));
                            } catch (InvalidProtocolBufferException e) {
                                log.warn("Cannot decode key state: {}", coordinates, e);
                                return null;
                            }
                        })
                        .orElse(null);
        log.info("Get key state coordinates: {} result: {}", coordinates, result != null);
        return result;
    }

    @Override
    public KeyState getKeyState(Identifier identifier, ULong sequenceNumber) {
        var current = getKeyState(identifier);
        if (current == null || sequenceNumber.compareTo(current.getSequenceNumber()) > 0) {
            // anything stored beyond the current state has been superseded
            return null;
        }
        var states = dsl.select(EVENT.CURRENT_STATE)
                        .from(EVENT)
                        .join(COORDINATES)
                        .on(EVENT.COORDINATES.eq(COORDINATES.ID))
                        .join(IDENTIFIER)
                        .on(IDENTIFIER.PREFIX.eq(b64(identifier.toIdent())))
                        .where(COORDINATES.IDENTIFIER.eq(IDENTIFIER.ID))
                        .and(COORDINATES.SEQUENCE_NUMBER.eq(sequenceNumber.toBigInteger()))
                        .fetch();
        if (states.size() > 1) {
            // A rotation superseded an interaction at this sequence number: follow the log back from the current state
            var coordinates = current.getCoordinates();
            while (sequenceNumber.compareTo(coordinates.getSequenceNumber()) < 0) {
                coordinates = getKeyEvent(coordinates).getPrevious();
            }
            return getKeyState(coordinates);
        }
        if (states.isEmpty()) {
            return null;
        }
        try {
            return new KeyStateImpl(decompress(states.getFirst().value1()));
        } catch (InvalidProtocolBufferException e) {
            log.warn("Cannot decode key state for: {} sequence number: {}", identifier, sequenceNumber, e);
            return null;
        }
    }

    @Override
    public KeyState getKeyState(Identifier identifier) {
        final var identBytes = b64(identifier.toIdent());
        var result = dsl.select(EVENT.CURRENT_STATE)
                        .from(EVENT)
                        .join(CURRENT_KEY_STATE)
                        .on(EVENT.COORDINATES.eq(CURRENT_KEY_STATE.CURRENT))
                        .join(IDENTIFIER)
                        .on(IDENTIFIER.PREFIX.eq(identBytes))
                        .where(CURRENT_KEY_STATE.IDENTIFIER.eq(IDENTIFIER.ID))
                        .fetchOptional()
                        .map(r -> {
                            try {
                                return new KeyStateImpl(decompress(r.value1()));
                            } catch (InvalidProtocolBufferException e) {
                                log.warn("Cannot decode key state: {}", identifier, e);
                                return null;
                            }
                        })
                        .orElse(null);
        log.info("Get key state: {} result: {}", identifier, result != null);
        return result;
    }

    @Override
    public Map<EventCoordinates, JohnHancock> getValidations(EventCoordinates coordinates) {
        var resolved = dsl.select(COORDINATES.ID)
                          .from(COORDINATES)
                          .join(IDENTIFIER)
                          .on(IDENTIFIER.PREFIX.eq(b64(coordinates.getIdentifier().toIdent())))
                          .where(COORDINATES.IDENTIFIER.eq(IDENTIFIER.ID))
                          .and(COORDINATES.DIGEST.eq(b64(coordinates.getDigest().getBytes())))
                          .and(COORDINATES.SEQUENCE_NUMBER.eq(coordinates.getSequenceNumber().toBigInteger()))
                          .and(COORDINATES.ILK.eq(coordinates.getIlk()))
                          .and(COORDINATES.SEQUENCE_NUMBER.eq(coordinates.getSequenceNumber().toBigInteger()))
                          .fetchOne();
        if (resolved == null) {
            log.warn("Cannot resolve validations: {}", coordinates);
            return Collections.emptyMap();
        }

        // Anybody can add a validation, so none of them may keep the others from being read
        var validations = new HashMap<EventCoordinates, JohnHancock>();
        dsl.select(VALIDATION.VALIDATOR, VALIDATION.SIGNATURE)
           .from(VALIDATION)
           .where(VALIDATION.FOR.eq(resolved.value1()))
           .orderBy(VALIDATION.VALIDATOR)
           .fetch()
           .forEach(r -> {
               try {
                   validations.putIfAbsent(EventCoordinates.from(EventCoords.parseFrom(b64(r.value1()))),
                                           JohnHancock.from(Sig.parseFrom(b64(r.value2()))));
               } catch (InvalidProtocolBufferException | RuntimeException e) {
                   log.error("Cannot read a validation of: {}", coordinates, e);
               }
           });
        log.trace("Resolve validations: {} result: {}", coordinates, validations);
        return validations;
    }
}
