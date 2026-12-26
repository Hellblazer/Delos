/*
 * Copyright (c) 2021, salesforce.com, inc.
 * All rights reserved.
 * SPDX-License-Identifier: BSD-3-Clause
 * For full license text, see the LICENSE file in the repo root or https://opensource.org/licenses/BSD-3-Clause
 */
package com.hellblazer.delos.stereotomy;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.hellblazer.delos.cryptography.*;
import com.hellblazer.delos.cryptography.Signer.SignerImpl;
import com.hellblazer.delos.cryptography.cert.BcX500NameDnImpl;
import com.hellblazer.delos.cryptography.cert.CertExtension;
import com.hellblazer.delos.cryptography.cert.CertificateWithPrivateKey;
import com.hellblazer.delos.cryptography.cert.Certificates;
import com.hellblazer.delos.stereotomy.KERL.EventWithAttachments;
import com.hellblazer.delos.stereotomy.StereotomyKeyStore.UnconfirmedRotation;
import com.hellblazer.delos.stereotomy.event.*;
import com.hellblazer.delos.stereotomy.event.AttachmentEvent.AttachmentImpl;
import com.hellblazer.delos.stereotomy.event.InceptionEvent.ConfigurationTrait;
import com.hellblazer.delos.stereotomy.event.Seal.EventSeal;
import com.hellblazer.delos.stereotomy.event.proto.KeyState_;
import com.hellblazer.delos.stereotomy.event.protobuf.ProtobufEventFactory;
import com.hellblazer.delos.stereotomy.identifier.BasicIdentifier;
import com.hellblazer.delos.stereotomy.identifier.Identifier;
import com.hellblazer.delos.stereotomy.identifier.SelfAddressingIdentifier;
import com.hellblazer.delos.stereotomy.identifier.spec.IdentifierSpecification;
import com.hellblazer.delos.stereotomy.identifier.spec.InteractionSpecification;
import com.hellblazer.delos.stereotomy.identifier.spec.RotationSpecification;
import com.hellblazer.delos.stereotomy.identifier.spec.RotationSpecification.Builder;
import com.hellblazer.delos.stereotomy.processing.InvalidKeyEventException;
import com.hellblazer.delos.stereotomy.processing.KeyStateProcessor;
import com.hellblazer.delos.stereotomy.processing.UnmetSigningThresholdException;
import com.hellblazer.delos.stereotomy.processing.UnmetWitnessThresholdException;
import org.joou.ULong;
import com.hellblazer.delos.stereotomy.processing.KeyEventProcessor;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.security.KeyPair;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.locks.ReentrantLock;

import static com.hellblazer.delos.cryptography.SigningThreshold.unweighted;
import static com.hellblazer.delos.stereotomy.identifier.QualifiedBase64Identifier.qb64;

/**
 * Direct mode implementation of a Stereotomy controller. This controller keeps its own KEL/KERL and does not cooperate
 * with other controllers
 *
 * @author hal.hildebrand
 */
public class StereotomyImpl implements Stereotomy {
    private static final Logger             log = LoggerFactory.getLogger(StereotomyImpl.class);
    // What is sent at once is well below the 4 MB of a gRPC message and the 2 MB of a transaction, with the states that
    // come back
    private static final int                MAX_UNCONFIRMED       = 1_000;
    private static final int                MAX_UNCONFIRMED_BYTES = 1024 * 1024;
    final                EventFactory       eventFactory;
    final                KERL.AppendKERL    kerl;
    private final        SecureRandom       entropy;
    private final        StereotomyKeyStore keyStore;
    // One for all handles of an identifier, as they share its keys and its rotation that is not confirmed. An entry goes
    // when the last of the handles has
    private final        Cache<Identifier, ReentrantLock> locks = Caffeine.newBuilder().weakValues().build();

    public StereotomyImpl(StereotomyKeyStore keyStore, KERL.AppendKERL kerl, SecureRandom entropy) {
        this(keyStore, kerl, entropy, new ProtobufEventFactory());
    }

    public StereotomyImpl(StereotomyKeyStore keyStore, KERL.AppendKERL kerl, SecureRandom entropy,
                          EventFactory eventFactory) {
        this.keyStore = keyStore;
        this.entropy = entropy;
        this.eventFactory = eventFactory;
        this.kerl = kerl;
    }

    @Override
    public <D extends Identifier> BoundIdentifier<D> bindingOf(EventCoordinates coordinates) {
        KeyState lookup = kerl.getKeyState(coordinates);
        return new ControlledIdentifierImpl<>(lookup);
    }

    @Override
    public ControlledIdentifier<SelfAddressingIdentifier> commit(DelegatedInceptionEvent delegation,
                                                                 AttachmentEvent commitment) {
        List<KeyState> ks = kerl.append(Collections.singletonList(delegation), Collections.singletonList(commitment));
        if (ks == null || ks.isEmpty() || ks.getFirst() == null) {
            throw new IllegalStateException("Unable to append event: " + delegation.getCoordinates());
        }
        var cid = new ControlledIdentifierImpl<SelfAddressingIdentifier>(ks.getFirst());
        log.info("New delegated identifier: {} coordinates: {}", cid.getIdentifier(), cid.getCoordinates());
        return cid;
    }

    @Override
    public <D extends Identifier> ControlledIdentifier<D> controlOf(D identifier) {
        KeyState lookup = kerl.getKeyState(identifier);
        return new ControlledIdentifierImpl<>(lookup);
    }

    @Override
    public DigestAlgorithm digestAlgorithm() {
        return kerl.getDigestAlgorithm();
    }

    @Override
    public KeyState getKeyState(EventCoordinates eventCoordinates) {
        return kerl.getKeyState(eventCoordinates);
    }

    @Override
    public Verifier getVerifier(KeyCoordinates coordinates) {
        KeyState state = getKeyState(coordinates);
        return new Verifier.DefaultVerifier(state.getKeys());
    }

    @Override
    public DelegatedInceptionEvent newDelegatedIdentifier(Identifier controller,
                                                          IdentifierSpecification.Builder<SelfAddressingIdentifier> specification) {
        return (DelegatedInceptionEvent) inception(controller, specification);
    }

    @Override
    public ControlledIdentifier<SelfAddressingIdentifier> newIdentifier() {
        return newIdentifier(IdentifierSpecification.newBuilder());
    }

    @Override
    public <T extends Identifier> ControlledIdentifier<T> newIdentifier(Identifier controller,
                                                                        IdentifierSpecification.Builder<T> spec) {
        var event = inception(controller, spec);
        KeyState ks = kerl.append(event);
        if (ks == null) {
            throw new IllegalStateException("Unable to append event: " + event.getCoordinates());
        }
        var cid = new ControlledIdentifierImpl<T>(ks);
        log.info("New {} identifier: {} coordinates: {}", spec.getWitnesses().isEmpty() ? "Private" : "Public",
                 cid.getIdentifier(), cid.getCoordinates());
        return cid;
    }

    @Override
    public <T extends Identifier> ControlledIdentifier<T> newIdentifier(IdentifierSpecification.Builder<T> spec) {
        return newIdentifier(Identifier.NONE, spec);
    }

    private Optional<KeyPair> getKeyPair(KeyCoordinates keyCoords) {
        return keyStore.getKey(keyCoords);
    }

    private Optional<KeyPair> getKeyPair(int keyIndex, EstablishmentEvent lastEstablishmentEvent) {
        if (lastEstablishmentEvent == null) {
            return Optional.empty();
        }
        KeyCoordinates keyCoords = KeyCoordinates.of(lastEstablishmentEvent, keyIndex);
        return getKeyPair(keyCoords);
    }

    private EstablishmentEvent getLastEstablishingEvent(KeyState state) {
        KeyEvent ke = kerl.getKeyEvent(state.getLastEstablishmentEvent());
        return (EstablishmentEvent) ke;
    }

    private Signer getSigner(KeyState state) {
        var signers = new PrivateKey[state.getKeys().size()];
        EstablishmentEvent e = getLastEstablishingEvent(state);
        for (int i = 0; i < signers.length; i++) {
            Optional<KeyPair> keyPair = getKeyPair(i, e);
            if (keyPair.isEmpty()) {
                log.warn("Key pair: {} is unavailable: {}", state.getCoordinates(), state.getLastEstablishmentEvent());
                return null;
            }
            signers[i] = keyPair.get().getPrivate();
        }
        return new Signer.SignerImpl(signers, state.getSequenceNumber());
    }

    private <D extends Identifier> InceptionEvent inception(Identifier delegatingIdentifier,
                                                            IdentifierSpecification.Builder<D> spec) {
        IdentifierSpecification.Builder<D> specification = spec.clone();

        var initialKeyPair = specification.getSignatureAlgorithm().generateKeyPair(entropy);
        // a key that is its own identifier can't be rotated
        KeyPair nextKeyPair = BasicIdentifier.class.equals(specification.getDerivation()) ? null
                                                                                          : specification.getSignatureAlgorithm()
                                                                                                         .generateKeyPair(
                                                                                                         entropy);

        specification.addKey(initialKeyPair.getPublic())
                     .setSigningThreshold(unweighted(1))
                     .setSigner(new Signer.SignerImpl(initialKeyPair.getPrivate(), ULong.valueOf(0)));

        if (nextKeyPair != null) {
            specification.setNextKeys(List.of(nextKeyPair.getPublic()));
        }

        InceptionEvent event = eventFactory.inception(delegatingIdentifier, specification.build());

        KeyCoordinates keyCoordinates = KeyCoordinates.of(event, 0);

        keyStore.storeKey(keyCoordinates, initialKeyPair);
        if (nextKeyPair != null) {
            keyStore.storeNextKey(keyCoordinates, nextKeyPair);
        }
        return event;
    }

    private InteractionEvent interaction(KeyState state, InteractionSpecification.Builder spec) {
        InteractionSpecification.Builder specification = spec.clone();
        var identifier = state.getIdentifier();

        EstablishmentEvent le = getLastEstablishingEvent(state);
        KeyCoordinates currentKeyCoordinates = KeyCoordinates.of(le, 0);

        Optional<KeyPair> keyPair = keyStore.getKey(currentKeyCoordinates);

        if (keyPair.isEmpty()) {
            log.warn("Key pair for identifier not found in keystore: {}", identifier);
        }

        specification.setPriorEventDigest(state.getDigest())
                     .setLastEvent(state.getCoordinates())
                     .setIdentifier(identifier)
                     .setSigner(new SignerImpl(keyPair.get().getPrivate(), state.getSequenceNumber()));

        return (InteractionEvent) eventFactory.interaction(specification.build());
    }

    /**
     * The state to build the next event on: the last rotation, and after it the interactions that were made here. Another
     * handle may have extended the log since the state was read, or a rotation may have superseded it. A store that lags
     * behind the state does not replace it. Interactions that only the log has were made by someone else who has the
     * key. To go on from these would make them the controller's own.
     */
    private KeyState latest(KeyState state) {
        var stored = head(state.getIdentifier());
        var kept = keyStore.getInteractions(state.getIdentifier());
        if (stored != null && !kept.isEmpty() && stored.getDigest()
                                                       .equals(kept.getLast().hash(kerl.getDigestAlgorithm()))) {
            return stored;
        }
        var establishment = stored != null && state.getIdentifier().equals(stored.getIdentifier())
                            && stored.getLastEstablishmentEvent()
                                     .getSequenceNumber()
                                     .compareTo(state.getLastEstablishmentEvent().getSequenceNumber()) > 0
                            ? stored.getLastEstablishmentEvent() : state.getLastEstablishmentEvent();
        var latest = kerl.getKeyState(establishment);
        if (latest == null) {
            if (state.getCoordinates().equals(establishment)) {
                return state;
            }
            // what the state has after that may not be the controller's
            throw new IllegalStateException("Unable to find the last establishment event: " + establishment);
        }
        var known = stored == null || !stored.getLastEstablishmentEvent().equals(establishment)
                    || stored.getDigest().equals(latest.getDigest());
        for (var own : kept) {
            if (latest.getDigest().equals(own.getPriorEventDigest())) { // or it was before the rotation
                latest = new KeyStateProcessor(kerl).apply(latest, own);
                known |= stored != null && stored.getDigest().equals(latest.getDigest());
            }
        }
        if (!known) {
            log.warn("The log of: {} has interactions up to: {} that were not made here. Either someone else has the "
                     + "current key or this key store is not up to date. The next rotation removes them",
                     state.getIdentifier(), stored.getCoordinates());
        }
        return latest;
    }

    /**
     * @return the state of the identifier in the log, or null if it has none or its replicas do not agree on one. Whoever
     * has the current key can bring that about, and it must not stop the rotation that ends it
     */
    private KeyState head(Identifier identifier) {
        try {
            return kerl.getKeyState(identifier);
        } catch (RuntimeException e) {
            if (!(e instanceof Unanswered)) {
                throw e;
            }
            log.warn("The log does not tell the state of: {}", identifier, e);
            return null;
        }
    }

    /** @return the interactions made here that lead to the event with the digest, the first one first */
    private List<InteractionEvent> leadingTo(Identifier identifier, Digest digest) {
        var chain = new ArrayDeque<InteractionEvent>();
        for (var own : keyStore.getInteractions(identifier).reversed()) {
            if (own.hash(kerl.getDigestAlgorithm()).equals(digest)) {
                chain.addFirst(own);
                digest = own.getPriorEventDigest();
            }
        }
        return List.copyOf(chain);
    }

    /**
     * The state to build the next event on, once a rotation that was not confirmed is in the log. A replica that holds
     * this rotation refuses whatever else follows the same event.
     */
    private KeyState settled(KeyState state) {
        return latest(finish(state.getIdentifier()).orElse(state));
    }

    /**
     * Append the rotation of the identifier that was not confirmed, if there is one
     *
     * @return the state after the rotation, or empty if there is none or the log has refused it
     */
    private Optional<KeyState> finish(Identifier identifier) {
        var attempt = keyStore.getUnconfirmed(identifier).orElse(null);
        if (attempt == null) {
            return Optional.empty();
        }
        var replaced = replacedBy(attempt.rotation());
        if (replaced == null) {
            throw new IllegalStateException(
            "Unable to find the state before: " + attempt.rotation().getCoordinates());
        }
        try {
            return Optional.of(append(attempt, replaced));
        } catch (InvalidKeyEventException | UnmetSigningThresholdException | UnmetWitnessThresholdException e) {
            log.info("Rotation: {} is refused", attempt.rotation().getCoordinates(), e);
            return Optional.empty();
        }
    }

    /** @return a state with the keys that the rotation replaces, or null if the log does not have it */
    private KeyState replacedBy(RotationEvent rotation) {
        var own = leadingTo(rotation.getIdentifier(), rotation.getPriorEventDigest());
        return kerl.getKeyState(own.isEmpty() ? rotation.getPrevious() : own.getFirst().getPrevious());
    }

    /**
     * Append a rotation, and forget the keys it replaces with the interactions that were made with them. The interactions before it come with it if the log does not have
     * them, as it may have others in their place. Unless the log accepts or refuses it, the rotation is kept,
     * and is appended again before any other event of the identifier. It is kept with the keys, so that this holds when
     * the process stops as well.
     *
     * @param replaced the state the rotation was built on
     */
    private KeyState append(UnconfirmedRotation attempt, KeyState replaced) {
        var identifier = attempt.rotation().getIdentifier();
        keyStore.storeUnconfirmed(attempt);
        KeyState state;
        try {
            state = append(before(attempt.rotation()), attempt.rotation(), attempt.attachments());
        } catch (InvalidKeyEventException | UnmetSigningThresholdException | UnmetWitnessThresholdException e) {
            keyStore.removeUnconfirmed(identifier);
            throw e;
        }
        retireKeys(replaced);
        // the log may have had the rotation before, and those after it are still needed
        keyStore.removeInteractions(identifier, replacedWith(attempt.rotation()));
        keyStore.removeUnconfirmed(identifier);
        return state;
    }

    /**
     * @return whether the log has the event that this one follows, or empty if its replicas do not agree on that. To
     * bring an event that they have does no harm, and a rotation is what makes them agree
     */
    private Optional<Boolean> precedes(KeyEvent event) {
        try {
            var previous = kerl.getKeyState(event.getPrevious());
            return Optional.of(previous != null && previous.getDigest().equals(event.getPriorEventDigest()));
        } catch (RuntimeException e) {
            if (!(e instanceof Unanswered)) {
                throw e;
            }
            log.info("The log does not tell what it has at: {}", event.getPrevious(), e);
            return Optional.empty();
        }
    }

    /** @return the interactions kept here that were made with the keys that the rotation replaces, or earlier ones */
    private List<InteractionEvent> replacedWith(RotationEvent rotation) {
        return keyStore.getInteractions(rotation.getIdentifier())
                       .stream()
                       .filter(own -> own.getSequenceNumber().compareTo(rotation.getSequenceNumber()) <= 0)
                       .toList();
    }

    /** @return the interactions made here that lead to the event and that the log does not have, the first one first */
    private List<InteractionEvent> before(KeyEvent event) {
        var lacking = new ArrayDeque<InteractionEvent>();
        List<InteractionEvent> own = null;
        var step = 1;
        for (var next = event; ; next = lacking.getFirst()) {
            var precedes = precedes(next);
            if (precedes.orElse(false)) {
                break;
            }
            if (own == null) {
                own = leadingTo(event.getIdentifier(), event.getPriorEventDigest());
            }
            if (lacking.size() == own.size()) {
                break;
            }
            // each question without an answer can take as long as the log may take to give one
            step = precedes.isPresent() ? 1 : step * 2;
            for (int i = 0; i < step && lacking.size() < own.size(); i++) {
                lacking.addFirst(own.get(own.size() - 1 - lacking.size()));
            }
        }
        return List.copyOf(lacking);
    }

    /** @param before - the events that lead to this one, if the log does not have them */
    private KeyState append(List<InteractionEvent> before, KeyEvent event, List<AttachmentEvent> attachments) {
        KeyState state;
        if (before.isEmpty() && attachments.isEmpty()) {
            state = kerl.append(event);
        } else {
            var events = new ArrayList<KeyEvent>(before);
            events.add(event);
            var states = kerl.append(events, attachments);
            state = states == null || states.size() < events.size() ? null : states.getLast();
        }
        if (state == null) {
            throw new IllegalStateException("Unable to append event: " + event.getCoordinates());
        }
        return state;
    }

    /**
     * Append an interaction. It is kept with the keys before that, as it may reach some replicas even if this fails, and
     * the next event has to follow it. If the log refuses it, someone else has used the key: a rotation is what helps.
     * What is kept has to be good, as no rotation would be taken after it.
     *
     * @param state the state it follows
     */
    private KeyState append(KeyState state, InteractionEvent interaction, List<AttachmentEvent> attachments) {
        new KeyEventProcessor(kerl).process(state, interaction);
        var before = before(interaction);
        if (before.size() >= MAX_UNCONFIRMED
        || Stream.concat(before.stream(), Stream.of(interaction)).mapToLong(e -> e.toKeyEvent_().getSerializedSize()).sum()
        > MAX_UNCONFIRMED_BYTES) {
            throw new IllegalStateException(
            "Too much to append at once: %s with: %s interactions before it that the log does not have".formatted(
            interaction.getCoordinates(), before.size()));
        }
        keyStore.storeInteraction(interaction);
        try {
            return append(before, interaction, attachments);
        } catch (InvalidKeyEventException | UnmetSigningThresholdException | UnmetWitnessThresholdException e) {
            keyStore.removeInteractions(interaction.getIdentifier(), List.of(interaction));
            throw e;
        }
    }

    private <I extends Identifier> ControlledIdentifier<I> newIdentifier(ControlledIdentifierImpl<?> delegator,
                                                                         IdentifierSpecification.Builder<I> spec) {
        log.warn("New identifier, controller: {}", delegator.getIdentifier());
        // The delegated inception
        var event = inception(delegator.getIdentifier(), spec);

        // Seal we need to verify the inception, based on the delegated inception
        // location
        var seals = InteractionSpecification.newBuilder()
                                            .addAllSeals(List.of(EventSeal.construct(event.getIdentifier(), event.hash(
                                            kerl.getDigestAlgorithm()), event.getSequenceNumber().longValue())));

        // Interaction event with the seal
        kerl.append(event);
        delegator.setState(settled(delegator.getState()));
        var interaction = interaction(delegator.getState(), seals);
        // Attachment of the interaction event, verifying the delegated inception
        var attachment = eventFactory.attachment(event, new AttachmentImpl(
        EventSeal.construct(interaction.getIdentifier(), interaction.hash(kerl.getDigestAlgorithm()),
                            interaction.getSequenceNumber().longValue())));
        delegator.setState(append(delegator.getState(), interaction, Collections.singletonList(attachment)));
        var delegatedState = kerl.append(event);
        if (delegatedState == null) {
            log.warn("Unable to append inception event for identifier: {}", event.getIdentifier());
            return null;
        }

        // Finally, the new delegated identifier
        ControlledIdentifier<I> cid = new ControlledIdentifierImpl<>(delegatedState);

        log.info("New {} delegator: {} identifier: {} coordinates: {}",
                 spec.getWitnesses().isEmpty() ? "Private" : "Public", cid.getDelegatingIdentifier().get(),
                 cid.getIdentifier(), cid.getCoordinates());
        return cid;
    }

    private KeyState rotate(KeyState state) {
        return rotate(state, RotationSpecification.newBuilder());
    }

    private KeyState rotate(KeyState state, RotationSpecification.Builder spec) {
        var delegatingIdentifier = state.getDelegatingIdentifier();
        return (delegatingIdentifier.isEmpty() || delegatingIdentifier.get().equals(Identifier.NONE))
               ? rotateUndelegated(state, spec) : rotateDelegated(state, spec);
    }

    private RotationEvent rotate(RotationSpecification.Builder spec, KeyState state, boolean delegated) {
        RotationSpecification.Builder specification = spec.clone();
        var identifier = state.getIdentifier();

        if (state.getNextKeyConfigurationDigest().isEmpty()) {
            log.warn("Identifier cannot be rotated: {}", identifier);
            return null;
        }

        EstablishmentEvent establishing = getLastEstablishingEvent(state);
        var currentKeyCoordinates = KeyCoordinates.of(establishing, 0);

        KeyPair nextKeyPair = keyStore.getNextKey(currentKeyCoordinates)
                                      .orElseThrow(() -> new IllegalArgumentException(
                                      "next key pair for identifier not found in keystore: " + currentKeyCoordinates));

        // An append that is reported as failed may still have reached some replicas. A second rotation from the same
        // event would conflict with it there, so the next attempt commits to the same key.
        var attempt = nextAttempt(establishing);
        KeyPair newNextKeyPair = keyStore.getNextKey(attempt).orElseGet(() -> {
            var generated = spec.getSignatureAlgorithm().generateKeyPair(entropy);
            keyStore.storeNextKey(attempt, generated);
            return generated;
        });

        specification.setSigningThreshold(unweighted(1))
                     .setIdentifier(identifier)
                     .setDigestAlgorithm(kerl.getDigestAlgorithm())
                     .setCurrentCoords(state.getCoordinates())
                     .setCurrentDigest(state.getDigest())
                     .setKey(nextKeyPair.getPublic())
                     .setNextKeys(List.of(newNextKeyPair.getPublic()))
                     .setSigner(new SignerImpl(nextKeyPair.getPrivate(), state.getCoordinates().getSequenceNumber()));

        if (specification.getWitnessThreshold() == 0) {
            // not specified: the number of witnesses that must witness an event stays, if that many are left
            specification.setWitnessThreshold(
            Math.min(state.getWitnessThreshold(), specification.remainingWitnesses(state.getWitnesses())));
        }

        RotationEvent event = eventFactory.rotation(specification.build(), delegated);
        KeyCoordinates nextKeyCoordinates = KeyCoordinates.of(event, 0);

        keyStore.storeKey(nextKeyCoordinates, nextKeyPair);
        keyStore.storeNextKey(nextKeyCoordinates, newNextKeyPair);
        return event;
    }

    /**
     * Where the next key of a rotation from the establishing event is kept until the rotation is in the log
     */
    private static KeyCoordinates nextAttempt(EstablishmentEvent establishing) {
        return KeyCoordinates.of(establishing, Integer.MAX_VALUE);
    }

    /**
     * Forget the keys that controlled the state before a rotation
     */
    private void retireKeys(KeyState rotated) {
        var establishing = getLastEstablishingEvent(rotated);
        var retired = KeyCoordinates.of(establishing, 0);
        keyStore.removeNextKey(nextAttempt(establishing));
        keyStore.removeKey(retired);
        keyStore.removeNextKey(retired);
    }

    private KeyState rotateDelegated(KeyState state, RotationSpecification.Builder spec) {
        var ks = append(new UnconfirmedRotation(rotate(spec, state, true), Collections.emptyList()), state);
        var delegator = ks.getDelegatingIdentifier();
        log.info("Rotated delegated: {} identifier: {} coordinates: {} old coordinates: {}", delegator.get(),
                 state.getIdentifier(), ks.getCoordinates(), state.getCoordinates());
        return ks;
    }

    private KeyState rotateUndelegated(KeyState state, RotationSpecification.Builder spec) {
        var ks = append(new UnconfirmedRotation(rotate(spec, state, false), Collections.emptyList()), state);

        log.info("Rotated identifier: {} coordinates: {} old coordinates: {}", state.getIdentifier(),
                 ks.getCoordinates(), state.getCoordinates());
        return ks;
    }

    private KeyState seal(KeyState state, InteractionSpecification.Builder spec) {
        return append(state, interaction(state, spec), Collections.emptyList());
    }

    private abstract static class AbstractCtrlId implements KeyState {

        @Override
        public Set<ConfigurationTrait> configurationTraits() {
            return getState().configurationTraits();
        }

        @Override
        public byte[] getBytes() {
            return getState().getBytes();
        }

        @Override
        public EventCoordinates getCoordinates() {
            return getState().getCoordinates();
        }

        @Override
        public Optional<Identifier> getDelegatingIdentifier() {
            return getState().getDelegatingIdentifier();
        }

        @Override
        public Digest getDigest() {
            return getState().getDigest();
        }

        @Override
        public Identifier getIdentifier() {
            return getState().getIdentifier();
        }

        @Override
        public List<PublicKey> getKeys() {
            return getState().getKeys();
        }

        @Override
        public EventCoordinates getLastEstablishmentEvent() {
            return getState().getLastEstablishmentEvent();
        }

        @Override
        public EventCoordinates getLastEvent() {
            return getState().getLastEvent();
        }

        @Override
        public Optional<Digest> getNextKeyConfigurationDigest() {
            return getState().getNextKeyConfigurationDigest();
        }

        @Override
        public ULong getSequenceNumber() {
            return getState().getSequenceNumber();
        }

        @Override
        public SigningThreshold getSigningThreshold() {
            return getState().getSigningThreshold();
        }

        @Override
        public int getWitnessThreshold() {
            return getState().getWitnessThreshold();
        }

        @Override
        public List<BasicIdentifier> getWitnesses() {
            return getState().getWitnesses();
        }

        @Override
        public boolean isDelegated() {
            return getState().isDelegated();
        }

        @Override
        public boolean isTransferable() {
            return getState().isTransferable();
        }

        abstract KeyState getState();

    }

    private class BoundControllableIdentifier<D extends Identifier> extends AbstractCtrlId
    implements BoundIdentifier<D> {
        private volatile KeyState state;

        public BoundControllableIdentifier(KeyState state) {
            this.state = state;
        }

        @Override
        public boolean equals(Object obj) {
            if (this == obj) {
                return true;
            }
            if (!super.equals(obj) || !(obj instanceof BoundControllableIdentifier<?> other)
            || !getEnclosingInstance().equals(other.getEnclosingInstance())) {
                return false;
            }
            return Objects.equals(getState(), other.getState());
        }

        @Override
        @SuppressWarnings("unchecked")
        public D getIdentifier() {
            return (D) super.getIdentifier();
        }

        @Override
        public EstablishmentEvent getLastEstablishingEvent() {
            return StereotomyImpl.this.getLastEstablishingEvent(getState());
        }

        @Override
        public Optional<Verifier> getVerifier() {
            return Optional.of(new KerlVerifier<>(getIdentifier(), kerl));
        }

        @Override
        public int hashCode() {
            final int prime = 31;
            int result = super.hashCode();
            result = prime * result + getEnclosingInstance().hashCode();
            result = prime * result + Objects.hash(getState());
            return result;
        }

        @Override
        public KeyState_ toKeyState_() {
            return getState().toKeyState_();
        }

        @Override
        KeyState getState() {
            final var current = state;
            return current;
        }

        void setState(KeyState delegatingState) {
            this.state = delegatingState;
        }

        private StereotomyImpl getEnclosingInstance() {
            return StereotomyImpl.this;
        }

    }

    private class ControlledIdentifierImpl<D extends Identifier> extends BoundControllableIdentifier<D>
    implements ControlledIdentifier<D> {
        private final ReentrantLock stateLock;

        public ControlledIdentifierImpl(KeyState state) {
            super(state);
            stateLock = state == null ? new ReentrantLock() : locks.get(state.getIdentifier(), _ -> new ReentrantLock());
        }

        @Override
        public SignatureAlgorithm algorithm() {
            EstablishmentEvent e = getLastEstablishingEvent();
            return SignatureAlgorithm.lookup(e.getKeys().getFirst());
        }

        @Override
        public BoundIdentifier<D> bind() {
            return new BoundControllableIdentifier<>(getState());
        }

        @Override
        public Void commit(DelegatedRotationEvent delegation, AttachmentEvent commitment) {
            stateLock.lock();
            try {
                // the log may hold the rotation already, so the state it replaces is the one it was built on
                var replaced = replacedBy(delegation);
                setState(append(new UnconfirmedRotation(delegation, Collections.singletonList(commitment)),
                                replaced == null ? getState() : replaced));
                return null;
            } finally {
                stateLock.unlock();
            }
        }

        @Override
        public DelegatedRotationEvent delegateRotate(Builder spec) {
            stateLock.lock();
            try {
                var attempt = keyStore.getUnconfirmed(getIdentifier()).orElse(null);
                if (attempt != null && attempt.rotation() instanceof DelegatedRotationEvent delegated) {
                    // the commit of this one was not confirmed, and any other would conflict with it
                    return delegated;
                }
                var state = latest(getState());
                // the keys are retired when the rotation is committed: until then the current ones are in force
                return (DelegatedRotationEvent) StereotomyImpl.this.rotate(spec, state, true);
            } finally {
                stateLock.unlock();
            }
        }

        @Override
        public boolean equals(Object obj) {
            if (this == obj) {
                return true;
            }
            if (!super.equals(obj) || !(obj instanceof @SuppressWarnings("rawtypes")ControlledIdentifierImpl other)
            || !getEnclosingInstance().equals(other.getEnclosingInstance())) {
                return false;
            }
            return Objects.equals(getState(), other.getState());
        }

        @Override
        public List<EventWithAttachments> getKerl() {
            return kerl.kerl(getIdentifier());
        }

        @Override
        public Signer getSigner() {
            var signer = StereotomyImpl.this.getSigner(getState());
            if (signer != null) {
                return signer;
            }
            // a rotation forgets the replaced keys before it sets its state, and sets that of its own handle only
            stateLock.lock();
            try {
                signer = StereotomyImpl.this.getSigner(getState());
                if (signer == null) {
                    setState(latest(getState()));
                    signer = StereotomyImpl.this.getSigner(getState());
                }
                return signer;
            } finally {
                stateLock.unlock();
            }
        }

        @Override
        public int hashCode() {
            final int prime = 31;
            int result = super.hashCode();
            result = prime * result + getEnclosingInstance().hashCode();
            result = prime * result + Objects.hash(getState());
            return result;
        }

        @Override
        public Optional<KeyPair> newEphemeral() {
            IdentifierSpecification.Builder<BasicIdentifier> builder = IdentifierSpecification.newBuilder().setBasic();
            return Optional.ofNullable(builder.getSignatureAlgorithm().generateKeyPair(entropy));
        }

        @Override
        public <I extends Identifier> ControlledIdentifier<I> newIdentifier(IdentifierSpecification.Builder<I> spec) {
            stateLock.lock();
            try {
                return StereotomyImpl.this.newIdentifier(this, spec);
            } finally {
                stateLock.unlock();
            }
        }

        @Override
        public CertificateWithPrivateKey provision(Instant validFrom, Duration valid, List<CertExtension> extensions,
                                                   SignatureAlgorithm algo) {
            stateLock.lock(); // the events shown have to end with the keys that sign
            try {
                return certificate(validFrom, valid, extensions, algo);
            } finally {
                stateLock.unlock();
            }
        }

        private CertificateWithPrivateKey certificate(Instant validFrom, Duration valid, List<CertExtension> extensions,
                                                      SignatureAlgorithm algo) {
            Signer signer = getSigner();
            KeyPair keyPair = algo.generateKeyPair(entropy);

            var signature = signer.sign(qb64(new BasicIdentifier(keyPair.getPublic())));

            var formatted = String.format("UID=%s, DC=%s", Base64.getUrlEncoder()
                                                                 .withoutPadding()
                                                                 .encodeToString(
                                                                 (getState().getIdentifier().toIdent().toByteArray())),
                                          Base64.getUrlEncoder()
                                                .withoutPadding()
                                                .encodeToString(signature.toSig().toByteArray()));
            var dn = new BcX500NameDnImpl(formatted);

            return new CertificateWithPrivateKey(
            Certificates.selfSign(false, dn, keyPair, validFrom, validFrom.plus(valid),
                                  Stream.concat(extensions.stream(), Stream.of(ShownKeys.of(getState(), kerl)))
                                        .toList()),
            keyPair.getPrivate());
        }

        @Override
        public Void rotate() {
            stateLock.lock();
            try {
                // completing a rotation that was not confirmed is the rotation asked for
                var finished = finish(getIdentifier());
                setState(finished.isPresent() ? latest(finished.get())
                                              : StereotomyImpl.this.rotate(latest(getState())));
                return null;
            } finally {
                stateLock.unlock();
            }
        }

        @Override
        public Void rotate(Builder spec) {
            stateLock.lock();
            try {
                KeyState state = StereotomyImpl.this.rotate(settled(getState()), spec);
                setState(state);
                return null;
            } finally {
                stateLock.unlock();
            }
        }

        @Override
        public EventCoordinates seal(InteractionSpecification.Builder spec) {
            stateLock.lock();
            try {
                final var state = settled(getState());
                KeyState ks = StereotomyImpl.this.seal(state, spec);
                setState(ks);
                log.info("Seal interaction identifier: {} coordinates: {} old coordinates: {}", ks.getIdentifier(),
                         state.getCoordinates(), ks.getCoordinates());
                return ks.getCoordinates();
            } finally {
                stateLock.unlock();
            }
        }

        private StereotomyImpl getEnclosingInstance() {
            return StereotomyImpl.this;
        }
    }
}
