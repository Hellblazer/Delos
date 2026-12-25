/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.thoth;

import com.google.protobuf.InvalidProtocolBufferException;
import com.hellblazer.delos.bloomFilters.BloomFilter;
import com.hellblazer.delos.bloomFilters.BloomFilter.DigestBloomFilter;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.JohnHancock;
import com.hellblazer.delos.cryptography.proto.Biff;
import com.hellblazer.delos.stereotomy.DigestKERL;
import com.hellblazer.delos.stereotomy.EventCoordinates;
import com.hellblazer.delos.stereotomy.KERL;
import com.hellblazer.delos.stereotomy.event.KeyEvent;
import com.hellblazer.delos.stereotomy.event.proto.*;
import com.hellblazer.delos.stereotomy.event.protobuf.AttachmentEventImpl;
import com.hellblazer.delos.stereotomy.event.protobuf.ProtobufEventFactory;
import com.hellblazer.delos.thoth.proto.Intervals;
import com.hellblazer.delos.thoth.proto.Update;
import org.h2.jdbcx.JdbcConnectionPool;
import org.jooq.DSLContext;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.joou.ULong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.locks.ReentrantLock;

import static com.hellblazer.delos.stereotomy.schema.tables.Attachment.ATTACHMENT;
import static com.hellblazer.delos.stereotomy.schema.tables.Coordinates.COORDINATES;
import static com.hellblazer.delos.stereotomy.schema.tables.Event.EVENT;
import static com.hellblazer.delos.stereotomy.schema.tables.Receipt.RECEIPT;
import static com.hellblazer.delos.stereotomy.schema.tables.Validation.VALIDATION;
import static com.hellblazer.delos.thoth.schema.tables.IdentifierLocationHash.IDENTIFIER_LOCATION_HASH;
import static com.hellblazer.delos.thoth.schema.tables.Pending.PENDING;
import static com.hellblazer.delos.utils.Utils.b64;

/**
 * Represents the replicated KERL logic
 *
 * @author hal.hildebrand
 */
public class KerlSpace {
    /** How many events wait for the one before them, at most; the oldest is dropped, and arrives again */
    static final int MAX_PENDING       = 2048;
    /** An event with what belongs to it that is larger than this does not wait */
    static final int MAX_PENDING_BYTES = 32 * 1024;
    /** What a reply carries, at most, below what gRPC takes in one message; the rest goes in later rounds */
    static final int MAX_REPLY_BYTES   = 2 * 1024 * 1024;

    private static final Logger             log = LoggerFactory.getLogger(KerlSpace.class);
    private final        JdbcConnectionPool connectionPool;
    private final        Digest             member;
    private final        DigestAlgorithm    algorithm;
    // Predecessors send updates at any time, and their events often have the same identifiers
    private final        ReentrantLock      updating = new ReentrantLock();

    public KerlSpace(JdbcConnectionPool connectionPool, Digest member, DigestAlgorithm algorithm) {
        this.connectionPool = connectionPool;
        this.member = member;
        this.algorithm = algorithm;
    }

    /**
     * Answer the bloom filter of what is held for the identifiers in the combined intervals: the events, and each
     * endorsement, seal and validation of them, as well as what still waits for the event before it
     *
     * @param seed      - the seed for the bloom filter's hash generator
     * @param intervals - the combined intervals containing the identifier location hashes.
     * @param fpr       - the false positive rate for the bloom filter
     * @return the bloom filter of Digests bounded by the identifier location hash intervals
     */
    public Biff populate(long seed, CombinedIntervals intervals, double fpr) {
        var elements = new ArrayList<Digest>();
        try (var connection = connectionPool.getConnection()) {
            var dsl = DSL.using(connection, SQLDialect.H2);
            held(intervals, dsl).values().forEach(held -> {
                elements.add(element("event", held.digest()));
                elements.addAll(held.parts());
            });
            dsl.selectFrom(PENDING).fetch().forEach(r -> addWaiting(r.getItem(), elements));
        } catch (SQLException e) {
            log.error("Unable populate bloom filter, cannot acquire JDBC connection on: {}", member, e);
        }
        // sized by what goes into it: an identifier's log has any number of events
        DigestBloomFilter bff = new DigestBloomFilter(seed, Math.max(elements.size(), 100), fpr);
        elements.forEach(bff::add);
        return bff.toBff();
    }

    /**
     * Reconcile the intervals for our partner
     *
     * @param intervals - the relevant intervals of identifiers and what the partner already has of them
     * @param kerl
     * @return the Update.Builder of the events that the partner lacks something of, each log from its earliest such
     *         event, no more than fits in one message
     */
    public Update.Builder reconcile(Intervals intervals, DigestKERL kerl) {
        BloomFilter<Digest> have = BloomFilter.from(intervals.getHave());
        var update = Update.newBuilder();
        try (var connection = connectionPool.getConnection()) {
            var dsl = DSL.using(connection, SQLDialect.H2);
            var logs = new LinkedHashMap<Long, List<Held>>();
            intervals.getIntervalsList()
                     .stream()
                     .map(KeyInterval::new)
                     .flatMap(i -> held(new CombinedIntervals(i), dsl).values().stream())
                     .forEach(h -> logs.computeIfAbsent(h.identifier(), _ -> new ArrayList<>()).add(h));
            // another order for every request, so that what does not fit this time is not always the same
            var order = new ArrayList<>(logs.values());
            Collections.shuffle(order, new Random(intervals.getHave().getSeed()));
            var size = 0;
            for (var events : order) {
                events.sort(Comparator.comparing(Held::sequenceNumber));
                for (var held : events) {
                    var item = missing(held, have, kerl);
                    if (item == null) {
                        continue;
                    }
                    if (size > 0 && size + item.getSerializedSize() > MAX_REPLY_BYTES) {
                        return update;
                    }
                    size += item.getSerializedSize();
                    update.addEvents(item);
                }
            }
        } catch (SQLException e) {
            log.error("Unable to reconcile, cannot acquire JDBC connection on: {}", member, e);
            throw new IllegalStateException("Unable to reconcile, cannot acquire JDBC connection on:" + member, e);
        }
        return update;
    }

    /**
     * Take what another member has sent. Each item is checked as an append to the log is, and one that the log does not
     * take is dropped, on its own. One whose predecessor is not there yet waits for it.
     *
     * @param events the events, each with its attachment and validations
     * @param kerl   the log they are appended to
     */
    public void update(List<KeyEventWithAttachmentAndValidations_> events, KERL.AppendKERL kerl) {
        if (events.isEmpty()) {
            log.trace("No events to update on: {}", member);
            return;
        }

        log.trace("Events to update: {} on: {}", events.size(), member);

        // before taking a connection, as appending to the key log takes another
        updating.lock();
        try (var connection = connectionPool.getConnection()) {
            var dsl = DSL.using(connection, SQLDialect.H2);
            var arrivals = new ArrayList<Arrival>();
            dsl.selectFrom(PENDING)
               .orderBy(PENDING.ID)
               .fetch()
               .forEach(r -> read(r.getId(), r.getItem(), arrivals));
            events.forEach(item -> read(null, item, arrivals));
            // so that one pass takes a log from where it stands to its end
            arrivals.sort(Comparator.comparing(a -> a.event().getSequenceNumber()));
            arrivals.forEach(arrival -> take(dsl, arrival, kerl));
            var excess = dsl.select(PENDING.ID)
                            .from(PENDING)
                            .orderBy(PENDING.ID.desc())
                            .offset(MAX_PENDING)
                            .limit(1)
                            .fetchOne(PENDING.ID);
            if (excess != null) {
                dsl.deleteFrom(PENDING).where(PENDING.ID.le(excess)).execute();
            }
        } catch (SQLException e) {
            log.error("Unable to update events, cannot acquire JDBC connection on: {}", member, e);
            throw new IllegalStateException("Unable to update events, cannot acquire JDBC connection on: " + member, e);
        } finally {
            updating.unlock();
        }
    }

    private void read(Long row, byte[] item, List<Arrival> arrivals) {
        try {
            read(row, KeyEventWithAttachmentAndValidations_.parseFrom(item), arrivals);
        } catch (InvalidProtocolBufferException e) {
            log.error("Cannot deserialize pending item: {} on: {}", row, member, e);
        }
    }

    private void read(Long row, KeyEventWithAttachmentAndValidations_ item, List<Arrival> arrivals) {
        try {
            var event = ProtobufEventFactory.from(item.getEvent());
            if (event != null && event.getCoordinates() != null) {
                arrivals.add(new Arrival(row, item, event));
                return;
            }
            log.warn("Discarding an item without an event on: {}", member);
        } catch (RuntimeException e) {
            log.warn("Discarding an item that cannot be read on: {}", member, e);
        }
    }

    private void take(DSLContext dsl, Arrival arrival, KERL.AppendKERL kerl) {
        var event = arrival.event();
        try {
            if (event.getSequenceNumber().longValue() != 0 && kerl.getKeyEvent(event.getPrevious()) == null) {
                if (arrival.row() == null) {
                    hold(dsl, arrival.item());
                }
                return;
            }
            apply(arrival, kerl);
        } catch (RuntimeException e) {
            // Whatever is wrong with it, or with storing it, it must not hold back the others
            log.warn("Discarding: {} on: {}", event.getCoordinates(), member, e);
        }
        if (arrival.row() != null) {
            dsl.deleteFrom(PENDING).where(PENDING.ID.eq(arrival.row())).execute();
        }
    }

    private void hold(DSLContext dsl, KeyEventWithAttachmentAndValidations_ item) {
        var bytes = item.toByteArray();
        if (bytes.length > MAX_PENDING_BYTES) {
            return;
        }
        // nothing has checked it yet: a copy with a bad signature must not pass for the one with a good signature
        var digest = b64(algorithm.digest(bytes).getBytes());
        if (!dsl.fetchExists(PENDING, PENDING.DIGEST.eq(digest))) {
            dsl.insertInto(PENDING).set(PENDING.DIGEST, digest).set(PENDING.ITEM, bytes).execute();
        }
    }

    private void apply(Arrival arrival, KERL.AppendKERL kerl) {
        var event = arrival.event();
        var item = arrival.item();
        var coordinates = event.getCoordinates();
        var stored = kerl.getKeyEvent(coordinates);
        if (stored != null && !stored.hash(algorithm).equals(event.hash(algorithm))) {
            log.debug("Another event is at: {} on: {}", coordinates, member);
            return;
        }
        // before the event, as the log may need them to accept it
        var validations = new LinkedHashMap<EventCoordinates, JohnHancock>();
        item.getValidations()
            .getValidationsList()
            .forEach(v -> validations.put(EventCoordinates.from(v.getValidator()),
                                          JohnHancock.from(v.getSignature())));
        if (!validations.isEmpty()) {
            kerl.appendValidations(coordinates, validations);
        }
        if (stored == null) {
            kerl.append(event);
            if (kerl.getKeyEvent(coordinates) == null) {
                return;
            }
        }
        if (item.hasAttachment()) {
            kerl.append(Collections.singletonList(new AttachmentEventImpl(AttachmentEvent.newBuilder()
                                                                                         .setCoordinates(
                                                                                         coordinates.toEventCoords())
                                                                                         .setAttachment(
                                                                                         item.getAttachment())
                                                                                         .build())));
        }
    }

    /**
     * @return the event with its attachment and validations, if the filter shows that the partner lacks any of it; null
     *         if it does not, or if this one cannot be sent
     */
    private KeyEventWithAttachmentAndValidations_ missing(Held held, BloomFilter<Digest> have, DigestKERL kerl) {
        var complete = held.parts().stream().allMatch(have::contains);
        if (complete && have.contains(element("event", held.digest()))) {
            return null;
        }
        try {
            var item = event(new Digest(algorithm, b64(held.digest())), kerl);
            if (item == null || complete && have.contains(waiting(ProtobufEventFactory.from(item.getEvent())))) {
                return null;
            }
            return item;
        } catch (RuntimeException e) {
            log.error("Cannot send: {} on: {}", held.digest(), member, e);
            return null;
        }
    }

    private KeyEventWithAttachmentAndValidations_ event(Digest d, DigestKERL kerl) {
        final var builder = KeyEventWithAttachmentAndValidations_.newBuilder();
        KeyEvent event = kerl.getKeyEvent(d);
        if (event == null) {
            return null;
        }
        EventCoordinates coordinates = event.getCoordinates();
        com.hellblazer.delos.stereotomy.event.AttachmentEvent.Attachment a = kerl.getAttachment(coordinates);
        builder.setAttachment(a.toAttachemente());
        Map<EventCoordinates, JohnHancock> vs = kerl.getValidations(coordinates);
        var v = Validations.newBuilder()
                           .setCoordinates(coordinates.toEventCoords())
                           .addAllValidations(vs.entrySet()
                                                .stream()
                                                .map(e -> Validation_.newBuilder()
                                                                     .setValidator(e.getKey().toEventCoords())
                                                                     .setSignature(e.getValue().toSig())
                                                                     .build())
                                                .toList())
                           .build();
        builder.setValidations(v);
        builder.setEvent(event.toKeyEvent_());
        return builder.build();
    }

    private Digest element(String... parts) {
        return algorithm.digest(String.join("|", parts));
    }

    /** An event that waits is held as it arrived, signature and all, which nothing has checked */
    private Digest waiting(KeyEvent event) {
        return element("waiting", b64(event.getBytes()));
    }

    private void addWaiting(byte[] bytes, List<Digest> elements) {
        try {
            var item = KeyEventWithAttachmentAndValidations_.parseFrom(bytes);
            var event = ProtobufEventFactory.from(item.getEvent());
            var digest = b64(event.hash(algorithm).getBytes());
            elements.add(waiting(event));
            item.getAttachment()
                .getEndorsementsMap()
                .forEach((witness, signature) -> elements.add(
                element("endorsement", digest, Integer.toString(witness), b64(signature.toByteArray()))));
            item.getAttachment()
                .getSealsList()
                .forEach(seal -> elements.add(element("seal", digest, b64(seal.toByteArray()))));
            item.getValidations()
                .getValidationsList()
                .forEach(v -> elements.add(
                element("validation", digest, b64(v.getValidator().toByteArray()),
                        b64(v.getSignature().toByteArray()))));
        } catch (InvalidProtocolBufferException | RuntimeException e) {
            log.debug("Cannot read pending item on: {}", member, e);
        }
    }

    /**
     * @return the events held for the identifiers in the intervals, keyed by the row of their coordinates
     */
    private Map<Long, Held> held(CombinedIntervals intervals, DSLContext dsl) {
        var held = new LinkedHashMap<Long, Held>();
        intervals.intervals()
                 .forEach(interval -> dsl.select(EVENT.COORDINATES, COORDINATES.IDENTIFIER,
                                                 COORDINATES.SEQUENCE_NUMBER, EVENT.DIGEST)
                                         .from(EVENT)
                                         .join(COORDINATES)
                                         .on(EVENT.COORDINATES.eq(COORDINATES.ID))
                                         .join(IDENTIFIER_LOCATION_HASH)
                                         .on(COORDINATES.IDENTIFIER.eq(IDENTIFIER_LOCATION_HASH.IDENTIFIER))
                                         .where(IDENTIFIER_LOCATION_HASH.DIGEST.ge(
                                         b64(interval.getBegin().getBytes())))
                                         .and(IDENTIFIER_LOCATION_HASH.DIGEST.le(b64(interval.getEnd().getBytes())))
                                         .forEach(r -> held.put(r.value1(),
                                                                new Held(r.value2(),
                                                                         ULong.valueOf(r.value3().toString()),
                                                                         r.value4(), new ArrayList<>()))));
        dsl.select(RECEIPT.FOR, RECEIPT.WITNESS, RECEIPT.SIGNATURE).from(RECEIPT).forEach(r -> {
            var event = held.get(r.value1());
            if (event != null) {
                event.parts().add(element("endorsement", event.digest(), r.value2().toString(), r.value3()));
            }
        });
        dsl.select(ATTACHMENT.FOR, ATTACHMENT.SEAL).from(ATTACHMENT).forEach(r -> {
            var event = held.get(r.value1());
            if (event != null) {
                event.parts().add(element("seal", event.digest(), r.value2()));
            }
        });
        dsl.select(VALIDATION.FOR, VALIDATION.VALIDATOR, VALIDATION.SIGNATURE).from(VALIDATION).forEach(r -> {
            var event = held.get(r.value1());
            if (event != null) {
                event.parts().add(element("validation", event.digest(), r.value2(), r.value3()));
            }
        });
        return held;
    }

    /** A stored event: its digest, and an element for each endorsement, seal and validation of it */
    private record Held(long identifier, ULong sequenceNumber, String digest, List<Digest> parts) {
    }

    /** An item, its event, and the row it waits in, if it has waited */
    private record Arrival(Long row, KeyEventWithAttachmentAndValidations_ item, KeyEvent event) {
    }
}
