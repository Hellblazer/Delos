/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.thoth;

import com.hellblazer.delos.bloomFilters.BloomFilter;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.JohnHancock;
import com.hellblazer.delos.cryptography.SignatureAlgorithm;
import com.hellblazer.delos.cryptography.Signer;
import com.hellblazer.delos.stereotomy.EventCoordinates;
import com.hellblazer.delos.stereotomy.KeyCoordinates;
import com.hellblazer.delos.stereotomy.KeyState;
import com.hellblazer.delos.stereotomy.event.AttachmentEvent;
import com.hellblazer.delos.stereotomy.event.Seal.EventSeal;
import com.hellblazer.delos.stereotomy.event.AttachmentEvent.AttachmentImpl;
import com.hellblazer.delos.stereotomy.event.EstablishmentEvent;
import com.hellblazer.delos.stereotomy.event.proto.KeyEventWithAttachmentAndValidations_;
import com.hellblazer.delos.stereotomy.event.proto.KeyEvent_;
import com.hellblazer.delos.stereotomy.event.proto.Validation_;
import com.hellblazer.delos.stereotomy.event.proto.Validations;
import com.hellblazer.delos.stereotomy.event.protobuf.ProtobufEventFactory;
import com.hellblazer.delos.stereotomy.services.proto.ProtoKERLAdapter;
import com.hellblazer.delos.cryptography.proto.Digeste;
import com.hellblazer.delos.stereotomy.event.proto.EventCoords;
import com.hellblazer.delos.thoth.proto.Holdings;
import com.hellblazer.delos.thoth.proto.Position;
import com.hellblazer.delos.thoth.proto.Update;
import org.joou.ULong;
import com.hellblazer.delos.stereotomy.StereotomyImpl;
import com.hellblazer.delos.stereotomy.caching.CachingKERL;
import com.hellblazer.delos.stereotomy.db.UniKERLDirectPooled;
import com.hellblazer.delos.stereotomy.event.KeyEvent;
import com.hellblazer.delos.stereotomy.identifier.spec.IdentifierSpecification;
import com.hellblazer.delos.stereotomy.identifier.spec.InteractionSpecification;
import com.hellblazer.delos.stereotomy.identifier.spec.RotationSpecification;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import com.hellblazer.delos.stereotomy.processing.Delegations;
import liquibase.Liquibase;
import liquibase.database.core.H2Database;
import com.google.protobuf.ByteString;
import com.google.protobuf.UnknownFieldSet;
import liquibase.database.jvm.JdbcConnection;
import liquibase.resource.ClassLoaderResourceAccessor;
import org.h2.jdbcx.JdbcConnectionPool;
import org.jooq.DSLContext;
import org.jooq.SQLDialect;
import org.jooq.Select;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;

import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What one member sends another so that both hold the same key logs */
public class KerlSpaceReconcileTest {
    private static final DigestAlgorithm ALGORITHM = DigestAlgorithm.DEFAULT;
    /** What gRPC takes in one message, which the in process transport of the tests does not check */
    private static final int             MESSAGE   = 4 * 1024 * 1024;
    private static final Position        START     = Position.getDefaultInstance();

    private final List<Node> nodes = new ArrayList<>();
    private       SecureRandom entropy;

    @BeforeEach
    public void before() throws Exception {
        entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 6, 6, 6 });
    }

    @AfterEach
    public void after() {
        nodes.forEach(n -> n.pool.dispose());
        nodes.clear();
    }

    /** The filter of what a member holds is sized by its events, not by the identifiers they belong to */
    @Test
    public void aLongLogDoesNotBlindTheFilter() throws Exception {
        var node = node();
        node.hold(log(800));

        BloomFilter<Digest> have = BloomFilter.from(node.populate(42, START, 0.00125).getHave());
        var claimed = 0;
        for (int i = 0; i < 2000; i++) {
            if (have.contains(ALGORITHM.digest("an event it lacks " + i))) {
                claimed++;
            }
        }
        assertTrue(claimed < 40, "claims to have %s of 2000 events that it lacks".formatted(claimed));
    }

    /** A message that the store cannot take whole must not stop those after it */
    @Test
    public void aBadMessageDoesNotStopLaterOnes() throws Exception {
        var node = node();
        var bad = log(1).getFirst();
        var one = Validation_.newBuilder()
                             .setValidator(validator().toEventCoords())
                             .setSignature(signature().toSig())
                             .build();
        var twice = Validations.newBuilder()
                               .setCoordinates(bad.getCoordinates().toEventCoords())
                               .addValidations(one)
                               .addValidations(one)
                               .build();
        node.take(List.of(item(bad).toBuilder().setValidations(twice).build()));

        var good = log(3);
        node.take(good.stream().map(this::item).toList());
        node.holds(good);
    }

    /** Events with false interactions to replace, and rotations that are not valid: the interactions are checked once */
    @Test
    public void rotationsThatAreNotValidAreTriedOnce() throws Exception {
        var keys = new MemKeyStore();
        var source = new MemKERL(ALGORITHM);
        var owner = new StereotomyImpl(keys, source, entropy).newIdentifier();
        var inception = source.getKeyEvent(owner.getCoordinates());
        var key = keys.getKey(KeyCoordinates.of(owner.getLastEstablishingEvent(), 0)).orElseThrow();
        owner.seal(InteractionSpecification.newBuilder());
        owner.seal(InteractionSpecification.newBuilder());
        owner.rotate();
        var own = source.kerl(owner.getIdentifier()).stream().map(e -> e.event()).toList();
        var node = node();
        node.hold(List.of(inception, ProtobufEventFactory.INSTANCE.interaction(
        InteractionSpecification.newBuilder()
                                .setPriorEventDigest(inception.hash(ALGORITHM))
                                .setLastEvent(inception.getCoordinates())
                                .setIdentifier(owner.getIdentifier())
                                .addAllSeals(List.of(EventSeal.construct(owner.getIdentifier(), ALGORITHM.digest("x"), 0)))
                                .setSigner(new Signer.SignerImpl(key.getPrivate(), ULong.MIN))
                                .build())));
        var batches = new AtomicInteger();
        var counted = new CachingKERL(f -> f.apply(node.kerl)) {
            @Override
            public List<KeyState> append(List<KeyEvent> events, List<AttachmentEvent> attachments) {
                batches.incrementAndGet();
                return super.append(events, attachments);
            }
        };

        var rotation = own.getLast().toKeyEvent_().getRotation().toBuilder();
        rotation.getCommonBuilder()
                .getAuthenticationBuilder()
                .setSignatures(0, ByteString.copyFrom(new byte[64]));
        var items = new ArrayList<>(own.subList(1, 3).stream().map(this::item).toList());
        items.addAll(Collections.nCopies(50, item(ProtobufEventFactory.toKeyEvent(rotation.build()))));
        node.space.update(items, counted);
        assertEquals(1, batches.get());
        assertEquals(1, node.kerl.getKeyState(owner.getIdentifier()).getSequenceNumber().intValue());

        node.space.update(own.stream().map(this::item).toList(), counted);
        assertEquals(source.getKeyState(owner.getIdentifier()), node.kerl.getKeyState(owner.getIdentifier()));
    }

    /** A rotation of a delegate without its seal gives way to the one that has it, and does not take its place */
    @Test
    public void aSealedRotationTakesThePlaceOfAnother() throws Exception {
        var keys = new MemKeyStore();
        var source = new MemKERL(ALGORITHM);
        var delegate = new StereotomyImpl(keys, source, entropy).newIdentifier()
                                                                .newIdentifier(IdentifierSpecification.newBuilder());
        var inception = source.getKeyEvent(delegate.getCoordinates());
        var at = KeyCoordinates.of((EstablishmentEvent) inception, 0);
        var stolen = new MemKeyStore();
        stolen.storeKey(at, keys.getKey(at).orElseThrow());
        stolen.storeNextKey(at, keys.getNextKey(at).orElseThrow());
        var falseOne = new StereotomyImpl(stolen, source, entropy).controlOf(delegate.getIdentifier())
                                                                  .delegateRotate(RotationSpecification.newBuilder());
        var own = delegate.delegateRotate(RotationSpecification.newBuilder());
        assertEquals(own.getCoordinates(), falseOne.getCoordinates());

        var sealed = new HashSet<>(List.of(inception.hash(ALGORITHM), falseOne.hash(ALGORITHM)));
        var node = node((_, _, event) -> sealed.contains(event.hash(ALGORITHM)) ? Optional.of(
        new Delegations.Place(event.getSequenceNumber(), 0)) : Optional.empty());
        node.hold(List.of(inception, falseOne));
        assertEquals(falseOne.hash(ALGORITHM), node.kerl.getKeyState(delegate.getIdentifier()).getDigest());

        sealed.remove(falseOne.hash(ALGORITHM));
        sealed.add(own.hash(ALGORITHM));
        node.take(List.of(item(own)));
        assertEquals(own.hash(ALGORITHM), node.kerl.getKeyState(delegate.getIdentifier()).getDigest());

        node.take(List.of(item(falseOne)));
        assertEquals(own.hash(ALGORITHM), node.kerl.getKeyState(delegate.getIdentifier()).getDigest());
    }

    /** An item that cannot be read is dropped, and the rest of the message is taken */
    @Test
    public void anUnreadableItemDoesNotHoldBackTheOthers() throws Exception {
        var node = node();
        var good = log(3);
        var items = new ArrayList<KeyEventWithAttachmentAndValidations_>();
        items.add(KeyEventWithAttachmentAndValidations_.getDefaultInstance());
        items.add(item(good.get(0)).toBuilder()
                                   .setValidations(Validations.newBuilder()
                                                              .addValidations(Validation_.getDefaultInstance()))
                                   .build());
        items.add(item(good.get(1)));
        items.add(KeyEventWithAttachmentAndValidations_.newBuilder()
                                                       .setEvent(KeyEvent_.getDefaultInstance())
                                                       .build());
        items.add(item(good.get(2)));
        node.take(items);
        node.holds(good);
    }

    /** An item that fails as it is applied does not hold back the others */
    @Test
    public void anItemThatFailsAsItIsAppliedDoesNotHoldBackTheOthers() throws Exception {
        var node = node();
        var refused = log(1).getFirst();
        var good = log(1).getFirst();
        // a digest without its hash, which is found out only when the validation is read
        var unreadable = EventCoords.newBuilder().setDigest(Digeste.newBuilder().setType(1)).build();
        var bad = item(refused).toBuilder()
                               .setValidations(Validations.newBuilder()
                                                          .addValidations(
                                                          Validation_.newBuilder().setValidator(unreadable)))
                               .build();

        node.take(List.of(bad, item(good)));

        node.holds(List.of(good));
        assertNull(node.kerl.getKeyEvent(refused.getCoordinates()));
    }

    /** An event whose predecessor is not there is not held up for it, and is taken when it comes again */
    @Test
    public void anEventAheadOfItsPredecessorIsDropped() throws Exception {
        var node = node();
        var events = log(10);
        var validator = validator();
        // each with a validation, which the log would keep even of an event that it does not take
        var signature = Validation_.newBuilder().setValidator(validator.toEventCoords()).setSignature(
        signature().toSig()).build();
        var items = events.stream()
                          .map(e -> item(e).toBuilder()
                                           .setValidations(Validations.newBuilder().addValidations(signature))
                                           .build())
                          .toList();

        node.take(items.subList(5, 10));

        events.forEach(e -> assertNull(node.kerl.getKeyEvent(e.getCoordinates())));
        events.forEach(e -> assertTrue(node.kerl.getValidations(e.getCoordinates()).isEmpty()));
        node.take(items);
        node.holds(events);
        events.forEach(e -> assertEquals(1, node.kerl.getValidations(e.getCoordinates()).size()));
    }

    /** What was dropped comes again, also when its predecessor came another way */
    @Test
    public void aPredecessorThatArrivesAnotherWayDoesNotStrandWhatFollows() throws Exception {
        var source = node();
        var replica = node();
        var events = log(10);
        source.hold(events);
        replica.take(events.subList(5, 10).stream().map(this::item).toList());
        replica.hold(events.subList(0, 5));

        converge(source, replica);

        replica.holds(events);
    }

    /** A request is about one stretch of the order, however much is held */
    @Test
    public void aRequestDescribesOneStretch() throws Exception {
        var node = node();
        node.hold(log(1000));

        var holdings = node.populate(1, START, 0.001);

        assertTrue(holdings.getHave().getSerializedSize() < 1024,
                   "a filter of %s bytes".formatted(holdings.getHave().getSerializedSize()));
        assertEquals(KerlSpace.PAGE_EVENTS - 1, holdings.getThrough().getSequenceNumber());
        var next = node.populate(1, holdings.getThrough(), 0.001);
        assertEquals(2 * KerlSpace.PAGE_EVENTS - 1, next.getThrough().getSequenceNumber());
    }

    /** One stretch after another, the whole order is gone through */
    @Test
    public void whatIsMissingAnywhereInTheOrderIsFound() throws Exception {
        var source = node();
        var replica = node();
        var logs = List.of(log(200), log(200), log(200));
        for (var events : logs) {
            source.hold(events);
            replica.hold(events.subList(0, 190));
        }

        var rounds = converge(source, replica);

        logs.forEach(replica::holds);
        assertTrue(rounds <= 4, "%s rounds".formatted(rounds));
    }

    /** A log is not cut short because the filter claims an event that the member cannot have */
    @Test
    public void aWrongClaimInTheFilterDoesNotCutALogShort() throws Exception {
        var source = node();
        var replica = node();
        var events = log(200);
        var other = log(150);
        source.hold(events);
        source.hold(other);
        replica.hold(events.subList(0, 1));
        replica.hold(other);

        var rounds = 0;
        while (replica.kerl.getKeyEvent(events.getLast().getCoordinates()) == null && rounds < 100) {
            // a filter that claims one event in four of those that are not held
            exchange(source, replica, ++rounds, 0.25);
        }

        assertTrue(rounds <= 12, "%s rounds".formatted(rounds));
    }

    /** The next request starts where the answer stopped, or else after the stretch that was asked about */
    @Test
    public void theNextRequestStartsWhereTheAnswerStopped() {
        var after = position("b", 2);
        var through = position("d", 0);
        var asked = Holdings.newBuilder().setAfter(after).setThrough(through).build();
        var toTheEnd = Holdings.newBuilder().setAfter(after).build();
        var whole = Update.getDefaultInstance();

        assertEquals(through, next(asked, whole));
        assertEquals(START, next(toTheEnd, whole));
        assertEquals(position("c", 1), next(asked, reached(position("c", 1))));
        assertEquals(position("e", 1), next(toTheEnd, reached(position("e", 1))));
        // not yet answered
        assertEquals(after, next(asked, reached(after)));
        // what is outside of what was asked about is not believed
        assertEquals(through, next(asked, reached(position("e", 1))));
        assertEquals(through, next(asked, reached(position("a", 1))));
    }

    /** A request repeats the position that an answer gave, so only one of a bounded size is taken */
    @Test
    public void aPositionOfAnySizeIsNotTaken() {
        var toTheEnd = Holdings.newBuilder().setAfter(START).build();
        var huge = "z".repeat(MESSAGE - 1024);
        var good = position("c", 1);

        assertEquals(START, next(toTheEnd, reached(Position.newBuilder().setIdentifier(huge).build())));
        assertEquals(START, next(toTheEnd, reached(good.toBuilder().setEvent(huge).build())));
        assertEquals(START, next(toTheEnd, reached(good.toBuilder().setIdentifier("not a digest").build())));
        // what the position carries besides its fields is left behind
        var carrying = good.toBuilder()
                           .setUnknownFields(UnknownFieldSet.newBuilder()
                                                            .addField(99, UnknownFieldSet.Field.newBuilder()
                                                                                               .addLengthDelimited(
                                                                                               ByteString.copyFromUtf8(
                                                                                               huge))
                                                                                               .build())
                                                            .build())
                           .build();
        assertEquals(good, next(toTheEnd, reached(carrying)));
    }

    /** A page is read from the index: in the middle of a long log, and across identifiers, not the whole of either */
    @Test
    public void aPageReadsAboutAPage() throws Exception {
        var node = node();
        try (var connection = node.pool.getConnection()) {
            var dsl = DSL.using(connection, SQLDialect.H2);
            // coordinates and events name each other: both go in before either is checked
            dsl.execute("set referential_integrity false");
            dsl.execute("""
                        insert into stereotomy.identifier(prefix, placement)
                        select 'p' || x, 'p' || lpad(x, 42, '0') from system_range(1, 20000)""");
            var identifier = dsl.fetchValue("select id from stereotomy.identifier where prefix = 'p1'");
            dsl.execute("""
                        insert into stereotomy.coordinates(identifier, digest, sequence_number, ilk)
                        select ?, 'd' || x, x, 'ixn' from system_range(1, 50000)""", identifier);
            dsl.execute("""
                        insert into stereotomy.event(coordinates, digest, content)
                        select id, 'e' || id, 'x' from stereotomy.coordinates where identifier = ?""", identifier);
            dsl.execute("set referential_integrity true");
            dsl.execute("analyze");

            var middle = Position.newBuilder().setSequenceNumber(25_000).setEvent("d25000").build();
            var events = KerlSpace.page(dsl, ((Number) identifier).longValue(), middle, null, 257);
            assertEquals(257, events.fetch().size());
            readsAtMost(dsl, events, 600);

            var after = Position.newBuilder().setIdentifier("p" + "0".repeat(37) + "10000").build();
            var identifiers = KerlSpace.identifiers(dsl, after, null);
            assertEquals(KerlSpace.PAGE_IDENTIFIERS, identifiers.fetch().size());
            readsAtMost(dsl, identifiers, KerlSpace.PAGE_IDENTIFIERS + 10);
        }
    }

    private Position next(Holdings asked, Update answer) {
        return KerlSpace.next(asked, answer, ALGORITHM);
    }

    private void readsAtMost(DSLContext dsl, Select<?> query, int rows) {
        var plan = dsl.fetch("explain analyze " + dsl.renderInlined(query)).get(0).get(0, String.class);
        var scanned = Pattern.compile("scanCount: (\\d+)").matcher(plan).results().map(r -> Long.parseLong(r.group(1))).toList();
        assertFalse(scanned.isEmpty(), plan);
        scanned.forEach(count -> assertTrue(count <= rows, "scanned %s rows:\n%s".formatted(count, plan)));
    }

    /** What one message cannot take does not hold back what follows it, and no message is larger than gRPC takes */
    @Test
    public void anItemTooLargeForOneMessageDoesNotHoldBackTheOthers() throws Exception {
        var source = node();
        var replica = node();
        var events = log(3);
        source.hold(events);
        var validations = invented(6_000);
        source.kerl.appendValidations(events.get(1).getCoordinates(), validations);
        var whole = new ProtoKERLAdapter(source.kerl).getValidations(events.get(1).getCoordinates().toEventCoords());
        assertTrue(whole.getSerializedSize() > MESSAGE, "of only %s bytes".formatted(whole.getSerializedSize()));

        converge(source, replica);

        replica.holds(events);
        // nor is it left out itself: what one message cannot take comes with later ones
        assertSame(source, replica, events);
        assertTrue(silent(source, replica));
    }

    /** Up to {@link KerlSpace#MAX_PARTS}, whoever fills up an event does not keep a partner from its good validations */
    @Test
    public void aValidationAmongManyInventedOnesArrives() throws Exception {
        var source = node();
        var replica = node();
        var event = log(1).getFirst();
        source.hold(List.of(event));
        replica.hold(List.of(event));
        var validations = invented(6_000);
        var good = validator();
        var signature = signature();
        validations.put(good, signature);
        source.kerl.appendValidations(event.getCoordinates(), validations);

        var holdings = replica.populate(1, START, 0.001);
        var one = source.answer(holdings).getEvents(0).getValidations().getValidationsList();
        var other = source.answer(holdings).getEvents(0).getValidations().getValidationsList();
        assertTrue(one.size() < validations.size());
        assertNotEquals(new HashSet<>(one), new HashSet<>(other), "which ones come is left to chance");

        // each message brings others
        assertTrue(converge(source, replica) <= 5);
        assertEquals(signature, replica.kerl.getValidations(event.getCoordinates()).get(good));
    }

    /** An attachment that takes most of a message does not keep the validations out, nor is it sent for ever */
    @Test
    public void validationsArriveBesideALargeAttachment() throws Exception {
        var source = node();
        var replica = node();
        var events = log(3);
        source.hold(events);
        replica.hold(events.subList(0, 1));
        var event = events.getFirst();
        var large = new JohnHancock(SignatureAlgorithm.DEFAULT, new byte[700], ULong.MIN);
        source.endorse((EstablishmentEvent) event,
                       IntStream.range(0, 4_000).boxed().collect(Collectors.toMap(i -> i, _ -> large)));
        source.kerl.appendValidations(event.getCoordinates(), invented(3_000));

        converge(source, replica);

        assertSame(source, replica, events);
        assertTrue(silent(source, replica));
    }

    /** The answers that a log is gathered from are few, so what others add to its events must not fill them */
    @Test
    public void aLogOfEventsWithManyValidationsIsGatheredAtOnce() throws Exception {
        var source = node();
        var replica = node();
        var events = log(12);
        source.hold(events);
        events.forEach(e -> source.kerl.appendValidations(e.getCoordinates(), invented(5_500)));

        var identifier = events.getFirst().getIdentifier();
        var whole = KerlSpace.whole(ALGORITHM.digest(identifier.toIdent().toByteString()), 0.001);
        replica.take(source.answer(whole).getEventsList());

        replica.holds(events);
    }

    private Map<EventCoordinates, JohnHancock> invented(int count) {
        var validator = validator();
        var large = new JohnHancock(SignatureAlgorithm.DEFAULT, new byte[700], ULong.MIN);
        var validations = new LinkedHashMap<EventCoordinates, JohnHancock>();
        for (int i = 0; i < count; i++) {
            validations.put(new EventCoordinates(validator.getIdentifier(), ULong.valueOf(i), validator.getDigest(),
                                                 validator.getIlk()), large);
        }
        return validations;
    }

    /** An answer is made with one connection, as the others of a pool may be busy with other answers */
    @Test
    public void anAnswerTakesOneConnection() throws Exception {
        var source = node();
        var replica = node();
        source.hold(log(3));
        var holdings = replica.populate(1, START, 0.001);
        source.pool.setMaxConnections(1);
        source.pool.setLoginTimeout(2);

        assertEquals(3, source.answer(holdings).getEventsCount());
    }

    /** A forged validation that came first gives way to the one that verifies */
    @Test
    public void aForgedValidationGivesWayToTheGenuineOne() throws Exception {
        var source = node();
        var replica = node();
        var keys = new MemKERL(ALGORITHM);
        var witness = new StereotomyImpl(new MemKeyStore(), keys, entropy).newIdentifier();
        var validator = keys.getKeyEvent(witness.getCoordinates());
        var event = log(1).getFirst();
        var genuine = witness.getSigner().sign(event.getSignedBytes());
        for (var node : List.of(source, replica)) {
            node.hold(List.of(validator, event));
        }
        source.kerl.appendValidations(event.getCoordinates(), Map.of(witness.getCoordinates(), genuine));
        replica.kerl.appendValidations(event.getCoordinates(), Map.of(witness.getCoordinates(), signature()));

        converge(source, replica);

        assertSame(source, replica, List.of(event));
        assertTrue(silent(source, replica) && silent(replica, source), "they still have things to tell each other");
    }

    /** Nothing signs the number of a signature, so whoever passes it on can change that */
    @Test
    public void aSignatureWithAnotherNumberIsTheSame() throws Exception {
        var source = node();
        var replica = node();
        var event = log(1).getFirst();
        var validator = validator();
        var signature = signature();
        for (var node : List.of(source, replica)) {
            var received = new JohnHancock(signature.getAlgorithm(), signature.getBytes(),
                                           ULong.valueOf(node == source ? 1 : 2));
            node.hold(List.of(event));
            node.kerl.appendValidations(event.getCoordinates(), Map.of(validator, received));
            node.endorse((EstablishmentEvent) event, received);
        }

        assertSame(source, replica, List.of(event));
        assertTrue(silent(source, replica) && silent(replica, source), "they still have things to tell each other");
    }

    /** Each has validations that the other lacks, and they stop when both have all */
    @Test
    public void validatorsThatTwoMembersHoldInPartAreBrought() throws Exception {
        var source = node();
        var replica = node();
        var event = log(1).getFirst();
        source.hold(List.of(event));
        replica.hold(List.of(event));
        var validations = new LinkedHashMap<EventCoordinates, JohnHancock>();
        for (int i = 0; i < 100; i++) {
            validations.put(validator(), signature());
        }
        var all = new ArrayList<>(validations.entrySet());
        all.subList(0, 90).forEach(e -> source.kerl.appendValidations(event.getCoordinates(),
                                                                       Map.of(e.getKey(), e.getValue())));
        all.subList(20, 100).forEach(e -> replica.kerl.appendValidations(event.getCoordinates(),
                                                                          Map.of(e.getKey(), e.getValue())));

        converge(source, replica);
        converge(replica, source);

        assertEquals(100, replica.kerl.getValidations(event.getCoordinates()).size());
        assertEquals(100, source.kerl.getValidations(event.getCoordinates()).size());
        assertTrue(silent(source, replica) && silent(replica, source), "they still have things to tell each other");
    }

    /** A committee of validators signs one event */
    @Test
    public void manyValidatorsOfOneEventAreCopied() throws Exception {
        var source = node();
        var replica = node();
        var event = log(1).getFirst();
        source.hold(List.of(event));
        var validations = new LinkedHashMap<EventCoordinates, JohnHancock>();
        for (int i = 0; i < 40; i++) {
            validations.put(validator(), signature());
        }
        source.kerl.appendValidations(event.getCoordinates(), validations);

        converge(source, replica);

        assertSame(source, replica, List.of(event));
    }

    /** Every member ends with the validations and endorsements of every event, not only of the first */
    @Test
    public void validationsAndEndorsementsAreCopiedWithTheirEvents() throws Exception {
        var source = node();
        var replica = node();
        var events = rotations(20);
        source.hold(events);
        events.forEach(e -> endorseAndValidate(source, e));

        var rounds = converge(source, replica);

        assertSame(source, replica, events);
        assertTrue(rounds <= 3, "%s rounds".formatted(rounds));
    }

    /** What is added to an event after a member has the event still reaches that member */
    @Test
    public void whatIsAddedToAnEventLaterIsCopiedToo() throws Exception {
        var source = node();
        var replica = node();
        var events = rotations(3);
        source.hold(events);
        replica.hold(events);
        events.forEach(e -> endorseAndValidate(source, e));

        converge(source, replica);

        assertSame(source, replica, events);
    }

    /** A member that lacks many events is not sent them two at a time */
    @Test
    public void aLongLogIsCopiedInAFewRounds() throws Exception {
        var source = node();
        var replica = node();
        var events = log(200);
        source.hold(events);

        var rounds = converge(source, replica);

        replica.holds(events);
        assertTrue(rounds <= 4, "%s rounds".formatted(rounds));
    }

    @ParameterizedTest
    @ValueSource(ints = { 2, 7 })
    public void replicasThatEachHoldAPartEndWithTheSame(int members) throws Exception {
        var logs = List.of(rotations(6), log(12), rotations(3));
        var replicas = new ArrayList<Node>();
        var order = new Random(0x1638);
        for (int i = 0; i < members; i++) {
            replicas.add(node());
        }
        var validator = validator();
        var validation = signature();
        var endorsement = signature();
        for (var events : logs) {
            // every member holds a log up to some event, the first one all of it, and some of what belongs to them
            for (int i = 0; i < members; i++) {
                var replica = replicas.get(i);
                var held = events.subList(0, i == 0 ? events.size() : order.nextInt(events.size() + 1));
                replica.hold(held);
                for (var event : held) {
                    if (order.nextBoolean()) {
                        replica.kerl.appendValidations(event.getCoordinates(), Map.of(validator, validation));
                    }
                    if (event instanceof EstablishmentEvent establishment && order.nextBoolean()) {
                        replica.endorse(establishment, endorsement);
                    }
                }
            }
        }

        var quiet = false;
        for (int round = 0; round < 50 && !quiet; round++) {
            var asking = new ArrayList<>(replicas);
            Collections.shuffle(asking, order);
            for (var replica : asking) {
                var others = replicas.stream().filter(r -> r != replica).toList();
                exchange(others.get(order.nextInt(others.size())), replica, order.nextLong(), 0.0125);
            }
            quiet = true;
            for (var from : replicas) {
                for (var to : replicas) {
                    quiet &= from == to || silent(from, to);
                }
            }
        }

        assertTrue(quiet, "the replicas still have things to tell each other");
        for (var events : logs) {
            for (var replica : replicas.subList(1, members)) {
                assertSame(replicas.getFirst(), replica, events);
            }
        }
    }

    /** One request and its answer, as in a round of reconciliation */
    private Update exchange(Node source, Node replica, long seed, double fpr) throws Exception {
        var holdings = replica.populate(seed, replica.cursor, fpr);
        var answer = source.answer(holdings);
        assertTrue(answer.getSerializedSize() <= MESSAGE, "a message of %s bytes".formatted(answer.getSerializedSize()));
        replica.cursor = next(holdings, answer);
        replica.take(answer.getEventsList());
        return answer;
    }

    /**
     * @return the number of the last request that brought anything, when a whole pass through the order has brought
     * nothing
     */
    private int converge(Node source, Node replica) throws Exception {
        var last = 0;
        var pass = 0;
        for (int round = 1; round <= 500; round++) {
            if (exchange(source, replica, round, 0.001).getEventsCount() > 0) {
                last = round;
            }
            if (replica.cursor.equals(START)) {
                if (last <= pass) {
                    return last;
                }
                pass = round;
            }
        }
        throw new AssertionError("the replica never has what the source has");
    }

    /** @return whether a whole pass through the order brings nothing */
    private boolean silent(Node from, Node to) throws Exception {
        var position = START;
        for (int round = 0; round < 500; round++) {
            var holdings = to.populate(round, position, 0.000001);
            var answer = from.answer(holdings);
            if (answer.getEventsCount() > 0) {
                return false;
            }
            position = next(holdings, answer);
            if (position.equals(START)) {
                return true;
            }
        }
        throw new AssertionError("the pass never ends");
    }

    private Position position(String identifier, long sequenceNumber) {
        // the width of a digest
        return Position.newBuilder().setIdentifier(identifier.repeat(43)).setSequenceNumber(sequenceNumber).build();
    }

    private Update reached(Position position) {
        return Update.newBuilder().setReached(position).build();
    }

    private void assertSame(Node source, Node replica, List<KeyEvent> events) {
        var one = new ProtoKERLAdapter(source.kerl);
        var other = new ProtoKERLAdapter(replica.kerl);
        for (var event : events) {
            var coordinates = event.getCoordinates().toEventCoords();
            var at = "at: %s".formatted(event.getSequenceNumber());
            assertEquals(one.getKeyEvent(coordinates), other.getKeyEvent(coordinates), at);
            assertEquals(one.getValidations(coordinates), other.getValidations(coordinates), at);
            assertEquals(one.getAttachment(coordinates), other.getAttachment(coordinates), at);
            assertEquals(one.getKeyState(coordinates), other.getKeyState(coordinates), at);
        }
        var identifier = events.getFirst().getIdentifier().toIdent();
        assertEquals(one.getKERL(identifier), other.getKERL(identifier));
    }

    private void endorseAndValidate(Node node, KeyEvent event) {
        node.kerl.appendValidations(event.getCoordinates(), Map.of(validator(), signature()));
        node.endorse((EstablishmentEvent) event, signature());
    }

    private KeyEventWithAttachmentAndValidations_ item(KeyEvent event) {
        return KeyEventWithAttachmentAndValidations_.newBuilder().setEvent(event.toKeyEvent_()).build();
    }

    private JohnHancock signature() {
        var signer = new Signer.SignerImpl(SignatureAlgorithm.DEFAULT.generateKeyPair(entropy).getPrivate(),
                                           ULong.valueOf(0));
        return signer.sign(ALGORITHM.getOrigin().toDigeste().toByteString());
    }

    private EventCoordinates validator() {
        return log(1).getFirst().getCoordinates();
    }

    /** One identifier's log: its inception and the rotations after it */
    private List<KeyEvent> rotations(int length) {
        var source = new MemKERL(ALGORITHM);
        var identifier = new StereotomyImpl(new MemKeyStore(), source, entropy).newIdentifier();
        var events = new ArrayList<KeyEvent>();
        events.add(source.getKeyEvent(identifier.getCoordinates()));
        for (int i = 1; i < length; i++) {
            identifier.rotate();
            events.add(source.getKeyEvent(identifier.getCoordinates()));
        }
        return events;
    }

    /** One identifier's log: its inception and the interactions after it */
    private List<KeyEvent> log(int length) {
        var source = new MemKERL(ALGORITHM);
        var identifier = new StereotomyImpl(new MemKeyStore(), source, entropy).newIdentifier();
        var events = new ArrayList<KeyEvent>();
        events.add(source.getKeyEvent(identifier.getCoordinates()));
        for (int i = 1; i < length; i++) {
            identifier.seal(InteractionSpecification.newBuilder());
            events.add(source.getKeyEvent(identifier.getCoordinates()));
        }
        return events;
    }

    private Node node() throws Exception {
        return node(Delegations.NOT_CHECKED);
    }

    private Node node(Delegations delegations) throws Exception {
        var node = new Node(delegations);
        nodes.add(node);
        return node;
    }

    private static class Node {
        private final JdbcConnectionPool pool;
        private final CachingKERL        kerl;
        private final KerlSpace          space;
        private       Position            cursor = START;

        private Node(Delegations delegations) throws Exception {
            pool = JdbcConnectionPool.create("jdbc:h2:mem:%s;DB_CLOSE_DELAY=-1".formatted(UUID.randomUUID()), "", "");
            try (var connection = pool.getConnection()) {
                var database = new H2Database();
                database.setConnection(new JdbcConnection(connection));
                try (var liquibase = new Liquibase("/initialize-thoth.xml", new ClassLoaderResourceAccessor(),
                                                   database)) {
                    liquibase.update((String) null);
                }
            }
            var direct = new UniKERLDirectPooled(pool, ALGORITHM, delegations);
            kerl = new CachingKERL(f -> {
                try (var k = direct.create()) {
                    return f.apply(k);
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            });
            space = new KerlSpace(pool, ALGORITHM.getOrigin(), ALGORITHM);
        }

        private Holdings populate(long seed, Position after, double fpr) {
            return space.populate(seed, after, _ -> true, fpr);
        }

        private void endorse(EstablishmentEvent event, JohnHancock signature) {
            endorse(event, Map.of(0, signature));
        }

        private void endorse(EstablishmentEvent event, Map<Integer, JohnHancock> signatures) {
            kerl.append(List.of(ProtobufEventFactory.INSTANCE.attachment(event, new AttachmentImpl(signatures))));
        }

        private void hold(List<KeyEvent> events) {
            events.forEach(kerl::append);
        }

        private Update answer(Holdings holdings) {
            return space.reconcile(holdings, _ -> true);
        }

        private void take(List<KeyEventWithAttachmentAndValidations_> items) {
            try {
                space.update(items, kerl);
            } catch (RuntimeException e) {
                // what matters is what the log holds afterwards
                LoggerFactory.getLogger(KerlSpaceReconcileTest.class).warn("Message not taken", e);
            }
        }

        private void holds(List<KeyEvent> events) {
            events.forEach(e -> assertNotNull(kerl.getKeyEvent(e.getCoordinates()),
                                              "lacks: %s".formatted(e.getCoordinates())));
        }
    }
}
