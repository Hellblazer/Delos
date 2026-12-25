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
import java.util.Objects;
import java.util.concurrent.locks.ReentrantLock;
import java.util.stream.Stream;

import static com.hellblazer.delos.stereotomy.schema.tables.Coordinates.COORDINATES;
import static com.hellblazer.delos.stereotomy.schema.tables.Event.EVENT;
import static com.hellblazer.delos.stereotomy.schema.tables.Identifier.IDENTIFIER;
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
     * Answer the bloom filter encoding the key events contained within the combined intervals
     *
     * @param seed      - the seed for the bloom filter's hash generator
     * @param intervals - the combined intervals containing the identifier location hashes.
     * @param fpr       - the false positive rate for the bloom filter
     * @return the bloom filter of Digests bounded by the identifier location hash intervals
     */
    public Biff populate(long seed, CombinedIntervals intervals, double fpr) {
        List<Digest> digests = Collections.emptyList();
        try (var connection = connectionPool.getConnection()) {
            var dsl = DSL.using(connection, SQLDialect.H2);
            digests = eventDigestsIn(intervals, dsl).toList();
        } catch (SQLException e) {
            log.error("Unable populate bloom filter, cannot acquire JDBC connection on: {}", member, e);
        }
        // sized by what goes into it: an identifier's log has any number of events
        DigestBloomFilter bff = new DigestBloomFilter(seed, Math.max(digests.size(), 100), fpr);
        digests.forEach(d -> {
            log.trace("Adding reconcile digest: {} on: {}", d, member);
            bff.add(d);
        });
        return bff.toBff();
    }

    /**
     * Reconcile the intervals for our partner
     *
     * @param intervals - the relevant intervals of identifiers and the event digests of these identifiers the partner
     *                  already have
     * @param kerl
     * @return the Update.Builder of missing key events, based on the supplied intervals
     */
    public Update.Builder reconcile(Intervals intervals, DigestKERL kerl) {
        var biff = BloomFilter.from(intervals.getHave());
        var update = Update.newBuilder();
        try (var connection = connectionPool.getConnection()) {
            var dsl = DSL.using(connection, SQLDialect.H2);
            intervals.getIntervalsList()
                     .stream()
                     .map(KeyInterval::new)
                     .flatMap(i -> eventDigestsIn(i, dsl))
                     .peek(d -> log.trace("reconcile digest: {} on: {}", d, member))
                     .filter(d -> !biff.contains(d))
                     .peek(d -> log.trace("filtered reconcile digest: {} on: {}", d, member))
                     .map(d -> {
                         try {
                             return event(d, dsl, kerl);
                         } catch (RuntimeException e) {
                             log.error("Cannot send: {} on: {}", d, member, e);
                             return null;
                         }
                     })
                     .filter(Objects::nonNull)
                     .forEach(update::addEvents);
        } catch (SQLException e) {
            log.error("Unable to provide estimated cardinality, cannot acquire JDBC connection on: {}", member, e);
            throw new IllegalStateException(
            "Unable to provide estimated cardinality, cannot acquire JDBC connection on:" + member, e);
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

    private KeyEventWithAttachmentAndValidations_ event(Digest d, DSLContext dsl, DigestKERL kerl) {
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

    private Stream<Digest> eventDigestsIn(CombinedIntervals intervals, DSLContext dsl) {
        return intervals.intervals().flatMap(interval -> eventDigestsIn(interval, dsl));
    }

    private Stream<Digest> eventDigestsIn(KeyInterval interval, DSLContext dsl) {
        var begin = b64(interval.getBegin().getBytes());
        var end = b64(interval.getEnd().getBytes());
        return dsl.select(EVENT.DIGEST)
                  .from(EVENT)
                  .join(COORDINATES)
                  .on(EVENT.COORDINATES.eq(COORDINATES.ID))
                  .join(IDENTIFIER)
                  .on(COORDINATES.IDENTIFIER.eq(IDENTIFIER.ID))
                  .join(IDENTIFIER_LOCATION_HASH)
                  .on(IDENTIFIER.ID.eq(IDENTIFIER_LOCATION_HASH.IDENTIFIER))
                  .where(IDENTIFIER_LOCATION_HASH.DIGEST.ge(begin))
                  .and(IDENTIFIER_LOCATION_HASH.DIGEST.le(end))
                  .stream()
                  .map(r -> new Digest(algorithm, b64(r.value1())))
                  .filter(Objects::nonNull);
    }

    /** An item, its event, and the row it waits in, if it has waited */
    private record Arrival(Long row, KeyEventWithAttachmentAndValidations_ item, KeyEvent event) {
    }
}
