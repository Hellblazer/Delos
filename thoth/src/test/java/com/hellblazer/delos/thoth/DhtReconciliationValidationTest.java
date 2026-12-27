/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.thoth;

import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.JohnHancock;
import com.hellblazer.delos.cryptography.SigningThreshold;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.stereotomy.EventCoordinates;
import com.hellblazer.delos.stereotomy.EventValidation;
import com.hellblazer.delos.stereotomy.KERL;
import com.hellblazer.delos.stereotomy.event.EstablishmentEvent;
import com.hellblazer.delos.stereotomy.event.KeyEvent;
import com.hellblazer.delos.stereotomy.event.proto.*;
import com.hellblazer.delos.stereotomy.identifier.SelfAddressingIdentifier;
import com.hellblazer.delos.thoth.metrics.KerlDhtMetrics;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;

import java.io.InputStream;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/**
 * Tests for DhtValidationPipeline.validateReconciliationBatch() — reconciliation event validation.
 *
 * @author hal.hildebrand
 */
public class DhtReconciliationValidationTest {

    @Mock
    private Ani                         ani;
    @Mock
    private KERL                        kerl;
    @Mock
    private ThothByzantineStateProvider byzantineProvider;
    @Mock
    private KerlDhtMetrics              metrics;
    @Mock
    private EventValidation             validation;
    @Mock
    private EstablishmentEvent          establishmentEvent;

    private DhtValidationPipeline    pipeline;
    private Digest                   peerId;
    private ScheduledExecutorService scheduler;
    private Duration                 validationTimeout;

    @BeforeEach
    void setUp() {
        MockitoAnnotations.openMocks(this);
        validationTimeout = Duration.ofSeconds(5);
        scheduler = Executors.newScheduledThreadPool(1, Thread.ofVirtual().factory());
        pipeline = new DhtValidationPipeline(ani, kerl, validationTimeout, byzantineProvider, metrics, scheduler);
        peerId = DigestAlgorithm.DEFAULT.digest("peer-1".getBytes());
    }

    // -----------------------------------------------------------------------
    // Empty and null-safe input
    // -----------------------------------------------------------------------

    @Test
    void testEmptyBatchReturnsEmpty() {
        var result = pipeline.validateReconciliationBatch(List.of(), peerId);
        assertThat(result).isEmpty();
        verifyNoInteractions(ani, kerl, byzantineProvider);
    }

    @Test
    void testNullBatchReturnsEmpty() {
        var result = pipeline.validateReconciliationBatch(null, peerId);
        assertThat(result).isEmpty();
        verifyNoInteractions(ani, kerl, byzantineProvider);
    }

    // -----------------------------------------------------------------------
    // Circuit-breaker fail-open: unfiltered list returned
    // -----------------------------------------------------------------------

    @Test
    void testCircuitBreakerOpenReturnsUnfilteredList() {
        // Force circuit breaker open directly
        for (int i = 0; i < 10; i++) {
            pipeline.circuitBreaker.recordFailure();
        }
        assertThat(pipeline.circuitBreaker.isOpen()).isTrue();

        // Now the circuit breaker should be open — validateReconciliationBatch must fail-open
        var events = List.of(makeInceptionEvent(0), makeRotationEvent(1), makeInteractionEvent(2));
        var result = pipeline.validateReconciliationBatch(events, peerId);

        // Fail-open: all events returned unfiltered
        assertThat(result).hasSize(3);
        assertThat(result).containsExactlyElementsOf(events);
    }

    // -----------------------------------------------------------------------
    // All-valid batch
    // -----------------------------------------------------------------------

    @Test
    void testAllValidEventsAccepted() {
        // Ani validates everything
        when(ani.eventValidation(validationTimeout)).thenReturn(validation);
        when(kerl.getKeyEvent(any(EventCoordinates.class))).thenReturn(establishmentEvent);
        when(validation.validate(establishmentEvent)).thenReturn(true);

        var events = List.of(makeInceptionEvent(0), makeRotationEvent(1));
        var result = pipeline.validateReconciliationBatch(events, peerId);

        assertThat(result).hasSize(2);
        assertThat(result).containsExactlyElementsOf(events);
        verifyNoInteractions(byzantineProvider);
    }

    // -----------------------------------------------------------------------
    // What arrives for an event that is held is not judged by the held copy
    // -----------------------------------------------------------------------

    @Test
    void testWhatArrivesForAnEventThatIsNotYetEndorsedIsTaken() {
        // Ani rejects the held copy, which lacks its endorsements: the item may bring them
        when(ani.eventValidation(validationTimeout)).thenReturn(validation);
        when(kerl.getKeyEvent(any(EventCoordinates.class))).thenReturn(establishmentEvent);
        when(validation.validate(establishmentEvent)).thenReturn(false);

        var events = List.of(makeInceptionEvent(0), makeRotationEvent(1));
        var result = pipeline.validateReconciliationBatch(events, peerId);

        assertThat(result).containsExactlyElementsOf(events);
        // nothing is held against the peer for what this member lacks
        verifyNoInteractions(byzantineProvider);
    }

    // -----------------------------------------------------------------------
    // New events
    // -----------------------------------------------------------------------

    @Test
    void testNewEventNotInKerlAccepted() {
        // New rotation event not yet in local KERL — accepted for reconciliation.
        // Rotation events are EstablishmentEvents but skip the self-addressing
        // inception digest check, so they're accepted when not yet in KERL.
        when(kerl.getKeyEvent(any(EventCoordinates.class))).thenReturn(null);

        var events = List.of(makeRotationEvent(1));
        var result = pipeline.validateReconciliationBatch(events, peerId);

        // New events are accepted — reconciliation is how peers learn about new events
        assertThat(result).hasSize(1);
        verifyNoInteractions(byzantineProvider);
    }

    @Test
    void testNewInceptionWithBadSelfAddressingRejected() {
        // Inception event with mismatched self-addressing identifier digest — rejected
        when(kerl.getKeyEvent(any(EventCoordinates.class))).thenReturn(null);

        var events = List.of(makeForgedInception(0));
        var result = pipeline.validateReconciliationBatch(events, peerId);

        // the identifier is not the digest of the inception statement
        assertThat(result).isEmpty();
        verify(byzantineProvider, atLeastOnce()).recordValidationFailure(eq(peerId), any(String.class));
    }

    /** The digest algorithm that digests nothing gives every statement the same identifier */
    @Test
    void anInceptionOfAnIdentifierWithoutADigestIsRejected() {
        var none = new SelfAddressingIdentifier(DigestAlgorithm.NONE.digest(new byte[0])).toIdent();
        var result = pipeline.validateReconciliationBatch(List.of(inception(inceptionStatement(0), none)), peerId);

        assertThat(result).isEmpty();
        verify(byzantineProvider).recordValidationFailure(eq(peerId), contains("digest mismatch"));
    }

    // -----------------------------------------------------------------------
    // Mixed batch: valid + invalid — only valid events pass through
    // -----------------------------------------------------------------------

    @Test
    void testMixedBatchOnlyValidEventsPassThrough() {
        when(kerl.getKeyEvent(any(EventCoordinates.class))).thenReturn(null);

        var inception = makeForgedInception(0);
        var rotation = makeRotationEvent(1);
        var result = pipeline.validateReconciliationBatch(List.of(inception, rotation), peerId);

        // the inception's identifier is not the digest of its statement
        assertThat(result).containsExactly(rotation);
        // One failure → one Byzantine signal
        verify(byzantineProvider, times(1)).recordValidationFailure(eq(peerId), any(String.class));
    }

    // -----------------------------------------------------------------------
    // Two-pass ordering: inception-first allows dependent events to validate
    // -----------------------------------------------------------------------

    @Test
    void testInceptionFirstOrderingEnablesDependentEventValidation() {
        // A batch that arrives with rotation before inception — inception must be
        // processed first so the subsequent rotation can find it in the KERL.
        when(ani.eventValidation(validationTimeout)).thenReturn(validation);
        when(kerl.getKeyEvent(any(EventCoordinates.class))).thenReturn(establishmentEvent);
        when(validation.validate(any(EstablishmentEvent.class))).thenReturn(true);

        var rotation = makeRotationEvent(1);
        var inception = makeInceptionEvent(0);
        // Deliberately pass rotation before inception
        var result = pipeline.validateReconciliationBatch(List.of(rotation, inception), peerId);

        // Both events should be returned — inception processed first bootstrapped trust
        assertThat(result).hasSize(2);
        verifyNoInteractions(byzantineProvider);
    }

    // -----------------------------------------------------------------------
    // Structural validity: events with no event type are rejected
    // -----------------------------------------------------------------------

    @Test
    void testEventWithNoTypeRejected() {
        // A KeyEventWithAttachmentAndValidations_ where the inner KeyEvent_ has no type set
        var emptyEvent = KeyEventWithAttachmentAndValidations_.newBuilder()
                                                              .setEvent(KeyEvent_.getDefaultInstance())
                                                              .build();

        var result = pipeline.validateReconciliationBatch(List.of(emptyEvent), peerId);

        assertThat(result).isEmpty();
        verify(byzantineProvider, atLeastOnce()).recordValidationFailure(eq(peerId), any(String.class));
    }

    // -----------------------------------------------------------------------
    // Nothing is read for what arrives: a read is from a quorum
    // -----------------------------------------------------------------------

    @Test
    void testNothingIsReadForWhatArrives() {
        var events = List.of(makeInceptionEvent(0), makeRotationEvent(1), makeInteractionEvent(2));

        assertThat(pipeline.validateReconciliationBatch(events, peerId)).containsExactlyElementsOf(events);
        verifyNoInteractions(kerl);
    }

    /** The event is not taken, but that says nothing of the peer */
    @Test
    void testWhatFailsHereIsNotHeldAgainstThePeer() {
        doThrow(new IllegalStateException("here")).doNothing()
                                                  .when(metrics)
                                                  .recordValidationLatency(any(String.class), anyLong());

        assertThat(pipeline.validateReconciliationBatch(List.of(makeInceptionEvent(0)), peerId)).isEmpty();
        verifyNoInteractions(byzantineProvider);
    }

    @Test
    void testForgedInceptionIsRejectedAlsoWhenOneIsHeld() {
        when(kerl.getKeyEvent(any(EventCoordinates.class))).thenReturn(establishmentEvent);

        assertThat(pipeline.validateReconciliationBatch(List.of(makeForgedInception(0)), peerId)).isEmpty();
        verify(byzantineProvider).recordValidationFailure(eq(peerId), any(String.class));
    }

    // -----------------------------------------------------------------------
    // All three event types handled
    // -----------------------------------------------------------------------

    @Test
    void testInteractionEventHandled() {
        when(ani.eventValidation(validationTimeout)).thenReturn(validation);
        when(kerl.getKeyEvent(any(EventCoordinates.class))).thenReturn(establishmentEvent);
        when(validation.validate(establishmentEvent)).thenReturn(true);

        var result = pipeline.validateReconciliationBatch(List.of(makeInteractionEvent(2)), peerId);

        assertThat(result).hasSize(1);
        verifyNoInteractions(byzantineProvider);
    }

    @Test
    void testRotationEventHandled() {
        when(ani.eventValidation(validationTimeout)).thenReturn(validation);
        when(kerl.getKeyEvent(any(EventCoordinates.class))).thenReturn(establishmentEvent);
        when(validation.validate(establishmentEvent)).thenReturn(true);

        var result = pipeline.validateReconciliationBatch(List.of(makeRotationEvent(1)), peerId);

        assertThat(result).hasSize(1);
        verifyNoInteractions(byzantineProvider);
    }

    // -----------------------------------------------------------------------
    // Null peer ID (robustness)
    // -----------------------------------------------------------------------

    @Test
    void testNullPeerIdHandledGracefully() {
        when(ani.eventValidation(validationTimeout)).thenReturn(validation);
        when(kerl.getKeyEvent(any(EventCoordinates.class))).thenReturn(establishmentEvent);
        when(validation.validate(establishmentEvent)).thenReturn(true);

        var events = List.of(makeInceptionEvent(0));
        // Must not NPE even with null peer ID
        var result = pipeline.validateReconciliationBatch(events, null);

        assertThat(result).hasSize(1);
    }

    // -----------------------------------------------------------------------
    // Helper builders
    // -----------------------------------------------------------------------

    private static final Ident IDENT = Ident.newBuilder()
                                            .setSelfAddressing(DigestAlgorithm.DEFAULT.getOrigin().toDigeste())
                                            .build();

    private static KeyEventWithAttachmentAndValidations_ makeInceptionEvent(long seqNum) {
        var spec = inceptionStatement(seqNum);
        var named = DigestAlgorithm.DEFAULT.digest(spec.toByteArray()).toDigeste();
        return inception(spec, Ident.newBuilder().setSelfAddressing(named).build());
    }

    /** An inception that names an identifier other than the digest of its statement */
    private static KeyEventWithAttachmentAndValidations_ makeForgedInception(long seqNum) {
        return inception(inceptionStatement(seqNum), IDENT);
    }

    private static IdentifierSpec inceptionStatement(long seqNum) {
        var header = Header.newBuilder().setSequenceNumber(seqNum).setIlk("icp").build();
        return IdentifierSpec.newBuilder().setHeader(header).build();
    }

    private static KeyEventWithAttachmentAndValidations_ inception(IdentifierSpec spec, Ident identifier) {
        var common = EventCommon.newBuilder().build();
        var icp = InceptionEvent.newBuilder().setIdentifier(identifier).setSpecification(spec).setCommon(common).build();
        var ke = KeyEvent_.newBuilder().setInception(icp).build();
        return KeyEventWithAttachmentAndValidations_.newBuilder().setEvent(ke).build();
    }

    private static KeyEventWithAttachmentAndValidations_ makeRotationEvent(long seqNum) {
        var header = Header.newBuilder().setSequenceNumber(seqNum).setIdentifier(IDENT).setIlk("rot").build();
        var spec = RotationSpec.newBuilder().setHeader(header).build();
        var common = EventCommon.newBuilder().build();
        var rot = RotationEvent.newBuilder().setSpecification(spec).setCommon(common).build();
        var ke = KeyEvent_.newBuilder().setRotation(rot).build();
        return KeyEventWithAttachmentAndValidations_.newBuilder().setEvent(ke).build();
    }

    private static KeyEventWithAttachmentAndValidations_ makeInteractionEvent(long seqNum) {
        var header = Header.newBuilder().setSequenceNumber(seqNum).setIdentifier(IDENT).setIlk("ixn").build();
        var spec = InteractionSpec.newBuilder().setHeader(header).build();
        var common = EventCommon.newBuilder().build();
        var ixn = InteractionEvent.newBuilder().setSpecification(spec).setCommon(common).build();
        var ke = KeyEvent_.newBuilder().setInteraction(ixn).build();
        return KeyEventWithAttachmentAndValidations_.newBuilder().setEvent(ke).build();
    }

    private KeyState_ createKeyStateWithEstablishmentEvent() {
        var coords = EventCoords.newBuilder()
                                .setIdentifier(IDENT)
                                .setSequenceNumber(0)
                                .setDigest(DigestAlgorithm.DEFAULT.getOrigin().toDigeste())
                                .build();
        return KeyState_.newBuilder().setLastEstablishmentEvent(coords).build();
    }
}
