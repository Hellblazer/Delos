/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.thoth;

import com.hellblazer.delos.bloomFilters.BloomFilter;
import com.hellblazer.delos.bloomFilters.BloomFilter.DigestBloomFilter;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.JohnHancock;
import com.hellblazer.delos.cryptography.proto.Sig;
import com.hellblazer.delos.stereotomy.DigestKERL;
import com.hellblazer.delos.stereotomy.EventCoordinates;
import com.hellblazer.delos.stereotomy.KERL;
import com.hellblazer.delos.stereotomy.db.UniKERLDirect;
import com.hellblazer.delos.stereotomy.event.DelegatedRotationEvent;
import com.hellblazer.delos.stereotomy.event.EstablishmentEvent;
import com.hellblazer.delos.stereotomy.event.InteractionEvent;
import com.hellblazer.delos.stereotomy.event.KeyEvent;
import com.hellblazer.delos.stereotomy.event.RotationEvent;
import com.hellblazer.delos.stereotomy.event.proto.*;
import com.hellblazer.delos.stereotomy.event.protobuf.AttachmentEventImpl;
import com.hellblazer.delos.stereotomy.event.protobuf.ProtobufEventFactory;
import com.hellblazer.delos.stereotomy.identifier.Identifier;
import com.hellblazer.delos.stereotomy.processing.Delegations;
import com.hellblazer.delos.thoth.proto.Holdings;
import com.hellblazer.delos.thoth.proto.Position;
import com.hellblazer.delos.thoth.proto.Update;
import com.google.protobuf.InvalidProtocolBufferException;
import org.h2.jdbcx.JdbcConnectionPool;
import org.jooq.Condition;
import org.jooq.DSLContext;
import org.jooq.Record2;
import org.jooq.Record4;
import org.jooq.SQLDialect;
import org.jooq.Select;
import org.jooq.impl.DSL;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.hellblazer.delos.utils.Entropy;

import java.math.BigInteger;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static com.hellblazer.delos.stereotomy.schema.tables.Attachment.ATTACHMENT;
import static com.hellblazer.delos.stereotomy.schema.tables.Coordinates.COORDINATES;
import static com.hellblazer.delos.stereotomy.schema.tables.Event.EVENT;
import static com.hellblazer.delos.stereotomy.schema.tables.Identifier.IDENTIFIER;
import static com.hellblazer.delos.stereotomy.schema.tables.Receipt.RECEIPT;
import static com.hellblazer.delos.stereotomy.schema.tables.Validation.VALIDATION;
import static com.hellblazer.delos.utils.Utils.b64;

/**
 * Represents the replicated KERL logic
 * <p>
 * Reconciliation goes over the stored events in one order: by the digest that places the identifier on the rings, then
 * the sequence number, then the digest that the event's coordinates name. A member asks about one stretch of it at a time, with a filter over
 * what it holds there, and is answered with what it lacks of that stretch, in order. Where a stretch or an answer ends,
 * the next request starts, and after the end of the order comes its start.
 *
 * @author hal.hildebrand
 */
public class KerlSpace {
    /** The events that one request asks about, at most */
    static final int PAGE_EVENTS      = 256;
    /** The identifiers that either side looks at for one request, at most */
    static final int PAGE_IDENTIFIERS = 1024;
    /** The events that one request is answered from, at most */
    static final int MAX_EXAMINED     = 4096;
    /**
     * The endorsements, seals and validations of one event that a filter describes, at most. The rest is not
     * reconciled
     */
    static final int MAX_PARTS        = 8192;
    /** A request asks about no further event once its filter has this many elements */
    static final int PAGE_ELEMENTS    = 2 * MAX_PARTS;
    /** What an answer carries, at most, unless it is one item that is larger */
    static final int MAX_REPLY_BYTES  = 2 * 1024 * 1024;
    /** What one item may be: gRPC takes in 4 MiB in one message */
    static final int MAX_ITEM_BYTES   = 4 * 1024 * 1024 - 64 * 1024;
    /**
     * The validations that come with an event which the partner does not have, if not all of them do, at most. The
     * answers that a log is gathered from are few, and are for its events
     */
    static final int MAX_FIRST_BYTES  = 16 * 1024;
    /** The answers that the whole log of one identifier is gathered from, at most */
    static final int MAX_LOG_REPLIES  = 8;
    /** The rotations of one identifier that are tried in an update, however much is stored between them and the fork */
    static final int MAX_TRIES        = 8;
    /** How much is done for more rotations than that, for each event of the identifier that has come */
    static final int MAX_WORK         = 8;
    /** What the event of a position is, at most: the base64 of a digest of any algorithm */
    static final int MAX_EVENT_TEXT   = 128;

    private static final Pattern BASE64 = Pattern.compile("[A-Za-z0-9_-]*");

    private static final Logger             log = LoggerFactory.getLogger(KerlSpace.class);
    private final        JdbcConnectionPool connectionPool;
    private final        Digest             member;
    private final        DigestAlgorithm    algorithm;
    private final        Appending          appending;
    // one batch at a time: batches often have the same identifiers
    private final        ReentrantLock      updating = new ReentrantLock();

    public KerlSpace(JdbcConnectionPool connectionPool, Digest member, DigestAlgorithm algorithm) {
        this(connectionPool, member, algorithm, Appending.AT_ONCE);
    }

    /** @param appending - what has come is appended through this */
    KerlSpace(JdbcConnectionPool connectionPool, Digest member, DigestAlgorithm algorithm,
              Appending appending) {
        this.appending = appending;
        this.connectionPool = connectionPool;
        this.member = member;
        this.algorithm = algorithm;
    }

    /**
     * An answer is believed only in what it says of the stretch that was asked about, and only with a position that a
     * request can repeat without growing.
     *
     * @return where the request after this one starts: where the answer stopped, if it did not get to the end of the
     * stretch that was asked for, else the end of that stretch, or the start of the order after its end
     */
    static Position next(Holdings asked, Update answer, DigestAlgorithm algorithm) {
        var end = asked.hasThrough() ? asked.getThrough() : null;
        var reached = answer.hasReached() ? bounded(answer.getReached(), algorithm) : null;
        if (reached != null && !precedes(reached, asked.getAfter()) && (end == null || !precedes(end, reached))) {
            return reached;
        }
        return end == null ? Position.getDefaultInstance() : end;
    }

    /** @return the request for all that another member has of one identifier */
    static Holdings whole(Digest placement, double fpr) {
        var identifier = Position.newBuilder().setIdentifier(b64(placement.getBytes()));
        return Holdings.newBuilder()
                       .setAfter(identifier)
                       .setThrough(identifier.clone().setSequenceNumber(-1L))
                       .setHave(new DigestBloomFilter(Entropy.nextBitsStreamLong(), 100, fpr).toBff())
                       .build();
    }

    /** The query for the next identifiers in the order, between two positions */
    static Select<Record2<Long, String>> identifiers(DSLContext dsl, Position after, Position through) {
        return dsl.select(IDENTIFIER.ID, IDENTIFIER.PLACEMENT)
                  .from(IDENTIFIER)
                  .where(IDENTIFIER.PLACEMENT.ge(after.getIdentifier()))
                  .and(through == null ? DSL.noCondition() : IDENTIFIER.PLACEMENT.le(through.getIdentifier()))
                  .orderBy(IDENTIFIER.PLACEMENT)
                  .limit(PAGE_IDENTIFIERS);
    }

    /**
     * The query for the next events of one identifier. It is ordered and bounded by the columns of the index on the
     * coordinates, so that it reads what it returns and not the whole log.
     *
     * @param after   the position that the events follow, or null to start with the identifier's first
     * @param through the last position, or null to go on to the identifier's last
     */
    static Select<Record4<Long, BigInteger, String, String>> page(DSLContext dsl, long identifier, Position after,
                                                                  Position through, int limit) {
        return dsl.select(EVENT.COORDINATES, COORDINATES.SEQUENCE_NUMBER, COORDINATES.DIGEST, EVENT.DIGEST)
                  .from(COORDINATES)
                  .join(EVENT)
                  .on(EVENT.COORDINATES.eq(COORDINATES.ID))
                  .where(COORDINATES.IDENTIFIER.eq(identifier))
                  .and(after == null ? DSL.noCondition() : follows(after))
                  .and(through == null ? DSL.noCondition() : reaches(through))
                  .orderBy(COORDINATES.IDENTIFIER, COORDINATES.SEQUENCE_NUMBER, COORDINATES.DIGEST)
                  .limit(limit);
    }

    /**
     * @return the position with its three fields only, or null if a request that repeated it could be of any size
     */
    private static Position bounded(Position position, DigestAlgorithm algorithm) {
        var identifier = position.getIdentifier();
        var event = position.getEvent();
        var placement = (algorithm.digestLength() * 4 + 2) / 3;
        if (!identifier.isEmpty() && identifier.length() != placement || event.length() > MAX_EVENT_TEXT
        || !BASE64.matcher(identifier).matches() || !BASE64.matcher(event).matches()) {
            return null;
        }
        return Position.newBuilder()
                       .setIdentifier(identifier)
                       .setSequenceNumber(position.getSequenceNumber())
                       .setEvent(event)
                       .build();
    }

    private static boolean precedes(Position a, Position b) {
        var order = a.getIdentifier().compareTo(b.getIdentifier());
        if (order == 0) {
            order = Long.compareUnsigned(a.getSequenceNumber(), b.getSequenceNumber());
        }
        if (order == 0) {
            order = a.getEvent().compareTo(b.getEvent());
        }
        return order < 0;
    }

    // the bound on the sequence number alone is where the index starts and stops
    private static Condition follows(Position position) {
        var sequenceNumber = sequenceNumber(position);
        return COORDINATES.SEQUENCE_NUMBER.ge(sequenceNumber)
                                          .and(COORDINATES.SEQUENCE_NUMBER.gt(sequenceNumber)
                                                                          .or(COORDINATES.DIGEST.gt(
                                                                          position.getEvent())));
    }

    private static Condition reaches(Position position) {
        var sequenceNumber = sequenceNumber(position);
        return COORDINATES.SEQUENCE_NUMBER.le(sequenceNumber)
                                          .and(COORDINATES.SEQUENCE_NUMBER.lt(sequenceNumber)
                                                                          .or(COORDINATES.DIGEST.le(
                                                                          position.getEvent())));
    }

    private static BigInteger sequenceNumber(Position position) {
        return new BigInteger(Long.toUnsignedString(position.getSequenceNumber()));
    }

    /**
     * Describe what is held of the next stretch of the wanted identifiers: the events, and each endorsement, seal and
     * validation of them
     *
     * @param seed   the seed for the bloom filter's hash generator
     * @param after  where the stretch starts
     * @param wanted whether an identifier is wanted, by the digest that places it on the rings
     * @param fpr    the false positive rate for the bloom filter
     * @return the filter and the stretch that it covers
     */
    public Holdings populate(long seed, Position after, Predicate<Digest> wanted, double fpr) {
        var holdings = Holdings.newBuilder().setAfter(after);
        var elements = new ArrayList<Digest>();
        try (var connection = connectionPool.getConnection()) {
            var dsl = DSL.using(connection, SQLDialect.H2);
            var events = new int[1];
            var through = walk(dsl, after, null, wanted, stored -> {
                if (events[0] == PAGE_EVENTS || elements.size() >= PAGE_ELEMENTS) {
                    return false;
                }
                events[0]++;
                elements.addAll(elements(dsl, stored));
                return true;
            });
            if (through != null) {
                holdings.setThrough(through);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Unable to populate, cannot acquire JDBC connection on: " + member, e);
        }
        DigestBloomFilter bff = new DigestBloomFilter(seed, Math.max(elements.size(), 100), fpr);
        elements.forEach(bff::add);
        return holdings.setHave(bff.toBff()).build();
    }

    /**
     * Answer what a partner lacks of one stretch of the identifiers that it wants
     *
     * @param holdings what the partner already holds, and of which stretch
     * @param wanted   whether the partner wants an identifier, by the digest that places it on the rings
     * @return the events that the partner lacks something of, in order, as many as fit in one message, and where the
     * answer stops if it is not at the end of the stretch
     */
    public Update reconcile(Holdings holdings, Predicate<Digest> wanted) {
        BloomFilter<Digest> have = BloomFilter.from(holdings.getHave());
        var update = Update.newBuilder();
        // one connection for all of it: a request that holds one and waits for another can starve the pool
        try (var connection = connectionPool.getConnection()) {
            var dsl = DSL.using(connection, SQLDialect.H2);
            var kerl = new UniKERLDirect(connection, algorithm);
            var size = new int[1];
            // the identifier whose log the partner stops short in
            var lacking = new long[] { -1 };
            var reached = walk(dsl, holdings.getAfter(), holdings.hasThrough() ? holdings.getThrough() : null, wanted,
                               stored -> {
                                   var elements = elements(dsl, stored);
                                   // A log is not held past an event that is not held, whatever the filter says of
                                   // what follows: it may claim anything, and one wrong claim would cut a log short
                                   var held = stored.identifier() != lacking[0] && have.contains(elements.getFirst());
                                   if (held && elements.stream().allMatch(have::contains)) {
                                       return true;
                                   }
                                   if (!held) {
                                       lacking[0] = stored.identifier();
                                   }
                                   var lacks = held ? elements.stream().filter(e -> !have.contains(e)).toList() : elements;
                                   var item = item(stored, held, lacks, dsl, kerl);
                                   if (item == null) {
                                       return true;
                                   }
                                   if (size[0] > 0 && size[0] + item.getSerializedSize() > MAX_REPLY_BYTES) {
                                       return false;
                                   }
                                   size[0] += item.getSerializedSize();
                                   update.addEvents(item);
                                   return true;
                               });
            if (reached != null) {
                update.setReached(reached);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Unable to reconcile, cannot acquire JDBC connection on: " + member, e);
        }
        return update.build();
    }

    /**
     * Take what another member has sent. Each item is checked as an append to the log is, and one that the log does not
     * take is dropped, on its own. So is one whose predecessor is not there: it is sent again, after its predecessor.
     * <p>
     * If the log has interactions that conflict with those before a rotation, the rotation is taken together with them.
     *
     * @param events the events, each with its attachment and validations
     * @param kerl   the log they are appended to
     * @return the identifiers with a rotation among the events that the log does not have now. If it is one that the log
     * lacks interactions for, all that the other member has of the identifier brings them
     */
    public Set<Identifier> update(List<KeyEventWithAttachmentAndValidations_> events, KERL.AppendKERL kerl) {
        if (events.isEmpty()) {
            log.trace("No events to update on: {}", member);
            return Collections.emptySet();
        }

        log.trace("Events to update: {} on: {}", events.size(), member);

        // so that one pass takes a log from where it stands to its end
        var arrivals = events.stream()
                             .map(this::read)
                             .filter(Objects::nonNull)
                             .sorted(Comparator.comparing(a -> a.event().getSequenceNumber()))
                             .toList();
        return appending.append(arrivals.stream().map(Arrival::event).toList(), kerl, () -> takeAll(arrivals, kerl));
    }

    private Set<Identifier> takeAll(List<Arrival> arrivals, KERL.AppendKERL kerl) {
        updating.lock();
        try {
            arrivals.forEach(arrival -> take(arrival, kerl));
            var lacking = lacking(arrivals, kerl);
            for (var identifier : lacking) {
                recover(arrivals.stream().filter(a -> a.event().getIdentifier().equals(identifier)).toList(), kerl);
            }
            return lacking.isEmpty() ? lacking : lacking(arrivals, kerl);
        } finally {
            updating.unlock();
        }
    }

    /** @return the identifiers of the rotations that the log does not have */
    private Set<Identifier> lacking(List<Arrival> arrivals, KERL.AppendKERL kerl) {
        return arrivals.stream()
                       .map(Arrival::event)
                       .filter(e -> e instanceof RotationEvent && !holds(e, kerl))
                       .map(KeyEvent::getIdentifier)
                       .collect(Collectors.toCollection(LinkedHashSet::new));
    }

    private boolean holds(KeyEvent event, KERL.AppendKERL kerl) {
        try {
            return SealedLogs.isCurrent(event, kerl);
        } catch (RuntimeException e) {
            log.warn("Cannot look up: {} on: {}", event.getCoordinates(), member, e);
            return false;
        }
    }

    /**
     * Take rotations together with the interactions that they follow, up to the first that cannot be taken. Later ones
     * follow it, and what one member sends must not be checked over and over. That of a delegate need not be followed by
     * them: the other member may have kept one that another has replaced. Anyone can send rotations of a delegate, so those
     * without a seal are left out first, and with them all that goes on from them. A delegator can seal any number of
     * rotations that do not count, so there is a limit to the work. What is left then comes again, and the same ones come
     * before it each time. So if there are more than are always tried, it begins with a random one of them. Nobody can have
     * the same ones left each time, whatever else they send
     *
     * @param arrivals what has come of one identifier, in order
     */
    private void recover(List<Arrival> arrivals, KERL.AppendKERL kerl) {
        var byDigest = new HashMap<Digest, KeyEvent>();
        arrivals.stream()
                .map(Arrival::event)
                .filter(e -> !(e instanceof DelegatedRotationEvent) || holds(e, kerl) || isSealed(e, kerl))
                .forEach(e -> byDigest.put(e.hash(algorithm), e));
        var refused = new HashSet<Digest>();
        var left = (long) MAX_WORK * arrivals.size();
        var tries = 0;
        var rotations = arrivals.stream()
                                .map(Arrival::event)
                                .filter(RotationEvent.class::isInstance)
                                .collect(Collectors.toCollection(ArrayList::new));
        if (rotations.isEmpty()) {
            return;
        }
        var identifier = rotations.getFirst().getIdentifier();
        if (rotations.size() > MAX_TRIES && rotations.getFirst() instanceof DelegatedRotationEvent) {
            Collections.rotate(rotations, -Entropy.nextBitsStreamInt(rotations.size()));
        }
        for (var rotation : rotations) {
            if (holds(rotation, kerl)) {
                continue;
            }
            var digest = rotation.hash(algorithm);
            if (!byDigest.containsKey(digest) || refused.contains(digest)) {
                continue; // the log is the same as when it was refused
            }
            if (tries++ >= MAX_TRIES && left < 0) {
                log.info("Too many rotations of: {} on: {}", identifier, member);
                return;
            }
            try {
                var chain = chain(rotation, byDigest, refused, kerl);
                left -= chain.size();
                if (chain.size() > 1 || !chain.isEmpty() && rotation instanceof DelegatedRotationEvent) {
                    kerl.append(chain, Collections.emptyList());
                }
            } catch (RuntimeException e) {
                log.warn("Discarding: {} on: {}", rotation.getCoordinates(), member, e);
            }
            if (!holds(rotation, kerl)) {
                if (rotation instanceof DelegatedRotationEvent) {
                    refused.add(digest);
                    continue;
                }
                return;
            }
            refused.clear(); // the log is another one now
            // what is attached to them, and what follows
            left -= arrivals.size();
            arrivals.forEach(a -> take(a, kerl));
        }
    }

    /**
     * @return the rotation and the interactions before it, from the last establishment event of the log on, or empty if
     * one of them is not there. For a delegate from the last one that both have, with the rotations in between, as they
     * can take the place of others
     *
     * @param refused the rotations of the delegate that this log did not take. The one that follows a rotation can decide
     *                whether it counts, but no later one can. So nothing that goes on from two of them can be taken
     */
    private List<KeyEvent> chain(KeyEvent rotation, Map<Digest, KeyEvent> byDigest, Set<Digest> refused,
                                 KERL.AppendKERL kerl) {
        var current = kerl.getKeyState(rotation.getIdentifier());
        if (current == null) {
            return Collections.emptyList();
        }
        var delegated = rotation instanceof DelegatedRotationEvent;
        var chain = new LinkedList<KeyEvent>();
        chain.add(rotation);
        var before = 0;
        while (delegated || !chain.getFirst().getPrevious().equals(current.getLastEstablishmentEvent())) {
            var digest = chain.getFirst().getPriorEventDigest();
            var previous = byDigest.get(digest);
            if (previous == null) {
                // it is not sent if this member has it
                previous = kerl.getKeyEvent(chain.getFirst().getPrevious());
                if (previous == null || !previous.hash(algorithm).equals(digest)) {
                    return Collections.emptyList();
                }
            }
            if (refused.contains(digest) && ++before == 2) {
                return Collections.emptyList();
            }
            if (delegated && previous instanceof EstablishmentEvent && holds(previous, kerl)) {
                return chain;
            }
            if (!(previous instanceof InteractionEvent || delegated && previous instanceof DelegatedRotationEvent)) {
                return Collections.emptyList();
            }
            chain.addFirst(previous);
        }
        return chain;
    }

    private boolean isSealed(KeyEvent event, KERL.AppendKERL kerl) {
        try {
            var state = kerl.getKeyState(event.getIdentifier());
            return state != null && state.getDelegatingIdentifier()
                                         .flatMap(delegator -> appending.delegations().seal(kerl, delegator, event))
                                         .isPresent();
        } catch (RuntimeException e) {
            log.warn("Cannot look for the seal of: {} on: {}", event.getCoordinates(), member, e);
            return false;
        }
    }

    private Arrival read(KeyEventWithAttachmentAndValidations_ item) {
        try {
            var event = ProtobufEventFactory.from(item.getEvent());
            if (event != null && event.getCoordinates() != null) {
                return new Arrival(item, event);
            }
            log.warn("Discarding an item without an event on: {}", member);
        } catch (RuntimeException e) {
            log.warn("Discarding an item that cannot be read on: {}", member, e);
        }
        return null;
    }

    private void take(Arrival arrival, KERL.AppendKERL kerl) {
        var event = arrival.event();
        try {
            if (event.getSequenceNumber().longValue() == 0 || kerl.getKeyEvent(event.getPrevious()) != null) {
                apply(arrival, kerl);
            }
        } catch (RuntimeException e) {
            // Whatever is wrong with it, or with storing it, it must not hold back the others
            log.warn("Discarding: {} on: {}", event.getCoordinates(), member, e);
        }
    }

    private void apply(Arrival arrival, KERL.AppendKERL kerl) {
        var event = arrival.event();
        var item = arrival.item();
        var coordinates = event.getCoordinates();
        var stored = kerl.getKeyEvent(coordinates);
        // The log decides whether one rotation of a delegated identifier takes the place of another
        var replaces = event instanceof DelegatedRotationEvent && !holds(event, kerl);
        if (stored != null && !replaces && !stored.hash(algorithm).equals(event.hash(algorithm))) {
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
        if (stored == null || replaces) {
            kerl.append(event);
            if (kerl.getKeyEvent(coordinates) == null || replaces && !holds(event, kerl)) {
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
     * Visit the stored events of the wanted identifiers that follow one position and do not follow another, in order
     *
     * @param through the last position, or null for the end of the order
     * @param visit   answers false to stop before the event that it is given
     * @return null if the walk got to the end of the stretch, else the position up to which it got
     */
    private Position walk(DSLContext dsl, Position after, Position through, Predicate<Digest> wanted,
                          Predicate<Stored> visit) {
        var identifiers = identifiers(dsl, after, through).fetch();
        var reached = after;
        var examined = 0;
        for (var identifier : identifiers) {
            var placement = identifier.value2();
            if (wanted.test(new Digest(algorithm, b64(placement)))) {
                var from = placement.equals(after.getIdentifier()) ? after : null;
                var to = through != null && placement.equals(through.getIdentifier()) ? through : null;
                int asked;
                int got;
                do {
                    // one more than a request asks about, to see that there is more
                    asked = Math.min(PAGE_EVENTS + 1, MAX_EXAMINED - examined);
                    var events = page(dsl, identifier.value1(), from, to, asked).fetch();
                    for (var event : events) {
                        if (!visit.test(new Stored(identifier.value1(), event.value1(), event.value4()))) {
                            return reached;
                        }
                        from = Position.newBuilder()
                                       .setIdentifier(placement)
                                       .setSequenceNumber(event.value2().longValue())
                                       .setEvent(event.value3())
                                       .build();
                        reached = from;
                        if (++examined == MAX_EXAMINED) {
                            return reached;
                        }
                    }
                    got = events.size();
                } while (got == asked);
            }
            // past the last of the identifier's events
            reached = Position.newBuilder().setIdentifier(placement).setSequenceNumber(-1L).build();
        }
        if (identifiers.size() < PAGE_IDENTIFIERS || through != null && identifiers.getLast()
                                                                                  .value2()
                                                                                  .equals(through.getIdentifier())) {
            return null;
        }
        return reached;
    }

    /**
     * @return what a filter holds of an event: the event, and each endorsement, seal and validation of it
     */
    private List<Digest> elements(DSLContext dsl, Stored stored) {
        var parts = new ArrayList<String>();
        dsl.select(RECEIPT.WITNESS, RECEIPT.SIGNATURE)
           .from(RECEIPT)
           .where(RECEIPT.FOR.eq(stored.coordinates()))
           .forEach(r -> parts.add("endorsement|%s|%s".formatted(r.value1(), r.value2())));
        dsl.select(ATTACHMENT.SEAL)
           .from(ATTACHMENT)
           .where(ATTACHMENT.FOR.eq(stored.coordinates()))
           .forEach(r -> parts.add("seal|%s".formatted(r.value1())));
        dsl.select(VALIDATION.VALIDATOR, VALIDATION.SIGNATURE)
           .from(VALIDATION)
           .where(VALIDATION.FOR.eq(stored.coordinates()))
           .forEach(r -> parts.add(validation(r)));
        if (parts.size() > MAX_PARTS) {
            // the same ones for every member that holds them
            Collections.sort(parts);
        }
        var elements = new ArrayList<Digest>();
        elements.add(element("event", stored.digest()));
        parts.stream().limit(MAX_PARTS).forEach(part -> elements.add(element(stored.digest(), part)));
        return elements;
    }

    /**
     * @param held  whether the partner has the event
     * @param lacks what the partner does not have of the event, as in {@link #elements(DSLContext, Stored)}
     * @return the event with its attachment and validations. If one message does not take all, as much as it does of what
     * the partner lacks. Null if there is nothing to send
     */
    private KeyEventWithAttachmentAndValidations_ item(Stored stored, boolean held, List<Digest> lacks, DSLContext dsl,
                                                       DigestKERL kerl) {
        try {
            var item = event(new Digest(algorithm, b64(stored.digest())), kerl);
            if (item == null || item.getSerializedSize() <= MAX_ITEM_BYTES) {
                return item;
            }
            log.debug("Too large to send whole: {} on: {}", stored.digest(), member);
            var attached = item.toBuilder().clearValidations().build();
            var bare = attached.toBuilder().clearAttachment().build();
            var attach = attached.getSerializedSize() <= MAX_ITEM_BYTES;
            // what is left of these is of the attachment
            var others = new HashSet<>(lacks);
            var validations = dsl.select(VALIDATION.VALIDATOR, VALIDATION.SIGNATURE)
                                 .from(VALIDATION)
                                 .where(VALIDATION.FOR.eq(stored.coordinates()))
                                 .fetch();
            validations.removeIf(row -> !others.remove(element(stored.digest(), validation(row))));
            if (held) {
                // Where they cannot go together neither is to wait for the other, which may not be taken
                attach = attach && !others.isEmpty() && (validations.isEmpty()
                                                         || attached.getSerializedSize() <= MAX_REPLY_BYTES / 2
                                                         || Entropy.nextSecureInt(2) == 0);
            }
            var less = attach ? attached : bare;
            var size = less.getSerializedSize();
            var room = (size <= MAX_REPLY_BYTES / 2 ? MAX_REPLY_BYTES : MAX_ITEM_BYTES) - size;
            if (room < 0) {
                return null;
            }
            var some = some(stored, validations, held ? room : Math.min(room, MAX_FIRST_BYTES));
            if (held && !attach && some.isEmpty()) {
                return null;
            }
            return less.toBuilder()
                       .setValidations(Validations.newBuilder()
                                                  .setCoordinates(item.getValidations().getCoordinates())
                                                  .addAllValidations(some))
                       .build();
        } catch (RuntimeException e) {
            log.error("Cannot send: {} on: {}", stored.digest(), member, e);
            return null;
        }
    }

    /**
     * Anybody can add validations to an event, so those that count may be among many. Any of those given may be in the
     * next message, and the partner has the ones it took when it asks again. Not given are those past
     * {@link #MAX_PARTS}, which no filter describes.
     *
     * @param lacking the validations that the partner lacks
     * @return as many of them as the bytes allow
     */
    private List<Validation_> some(Stored stored, List<Record2<String, String>> lacking, int bytes) {
        Entropy.secureShuffle(lacking);
        var some = new ArrayList<Validation_>();
        var left = bytes;
        for (var row : lacking) {
            Validation_ validation;
            try {
                validation = Validation_.newBuilder()
                                        .setValidator(EventCoords.parseFrom(b64(row.value1())))
                                        .setSignature(Sig.parseFrom(b64(row.value2())))
                                        .build();
                // the partner drops the whole item if it cannot read one of them
                EventCoordinates.from(validation.getValidator());
                JohnHancock.from(validation.getSignature());
            } catch (InvalidProtocolBufferException | RuntimeException e) {
                log.debug("Cannot read a validation of: {} on: {}", stored.digest(), member, e);
                continue;
            }
            left -= validation.getSerializedSize() + 8; // and its tag and length
            if (left < 0) {
                break;
            }
            some.add(validation);
        }
        return some;
    }

    private static String validation(Record2<String, String> row) {
        return "validation|%s|%s".formatted(row.value1(), row.value2());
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

    /** A stored event: the rows of its identifier and of its coordinates, and its digest */
    private record Stored(long identifier, long coordinates, String digest) {
    }

    /** An item and its event */
    private record Arrival(KeyEventWithAttachmentAndValidations_ item, KeyEvent event) {
    }

    /** Runs what appends events to a log */
    interface Appending {
        Appending AT_ONCE = new Appending() {
            @Override
            public <T> T append(List<KeyEvent> events, KERL kerl, Supplier<T> append) {
                return append.get();
            }

            @Override
            public Delegations delegations() {
                return Delegations.SAME_LOG;
            }
        };

        <T> T append(List<KeyEvent> events, KERL kerl, Supplier<T> append);

        /** @return what finds the seals during an append */
        Delegations delegations();
    }
}
