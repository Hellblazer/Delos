/*
 * Copyright (c) 2022, salesforce.com, inc.
 * All rights reserved.
 * SPDX-License-Identifier: BSD-3-Clause
 * For full license text, see the LICENSE file in the repo root or https://opensource.org/licenses/BSD-3-Clause
 */
package com.hellblazer.delos.gorgoneion;

import com.google.protobuf.Any;
import com.google.protobuf.ByteString;
import com.google.protobuf.Empty;
import com.google.protobuf.Timestamp;
import com.hellblazer.delos.archipelago.Router;
import com.hellblazer.delos.archipelago.RouterImpl.CommonCommunications;
import com.hellblazer.delos.context.Context;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.JohnHancock;
import com.hellblazer.delos.cryptography.Signer;
import com.hellblazer.delos.cryptography.Verifier;
import com.hellblazer.delos.cryptography.Verifier.DefaultVerifier;
import com.hellblazer.delos.cryptography.proto.Digeste;
import com.hellblazer.delos.gorgoneion.comm.GorgoneionMetrics;
import com.hellblazer.delos.gorgoneion.comm.admissions.AdmissionsServer;
import com.hellblazer.delos.gorgoneion.comm.admissions.AdmissionsService;
import com.hellblazer.delos.gorgoneion.comm.endorsement.Endorsement;
import com.hellblazer.delos.gorgoneion.comm.endorsement.EndorsementClient;
import com.hellblazer.delos.gorgoneion.comm.endorsement.EndorsementServer;
import com.hellblazer.delos.gorgoneion.comm.endorsement.EndorsementService;
import com.hellblazer.delos.gorgoneion.proto.*;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.ring.SliceIterator;
import com.hellblazer.delos.stereotomy.EventCoordinates;
import com.hellblazer.delos.stereotomy.KeyState;
import com.hellblazer.delos.stereotomy.Unanswered;
import com.hellblazer.delos.stereotomy.event.EstablishmentEvent;
import com.hellblazer.delos.stereotomy.event.proto.EventCoords;
import com.hellblazer.delos.stereotomy.event.proto.Ident;
import com.hellblazer.delos.stereotomy.event.proto.KERL_;
import com.hellblazer.delos.stereotomy.event.proto.Validation_;
import com.hellblazer.delos.stereotomy.event.proto.Validations;
import com.hellblazer.delos.stereotomy.event.protobuf.ProtobufEventFactory;
import com.hellblazer.delos.stereotomy.identifier.Identifier;
import com.hellblazer.delos.stereotomy.identifier.SelfAddressingIdentifier;
import com.hellblazer.delos.stereotomy.processing.KerlValidationException;
import com.hellblazer.delos.stereotomy.processing.KerlValidator;
import com.hellblazer.delos.stereotomy.services.proto.ProtoEventObserver;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.StreamObserver;
import org.joou.ULong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.time.Instant;
import java.io.Closeable;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.*;
import java.util.function.BiFunction;
import java.util.function.Predicate;

import static com.hellblazer.delos.stereotomy.event.protobuf.ProtobufEventFactory.digestOf;

/**
 * Gorgoneion - Byzantine fault-tolerant identity admission service for Delos.
 * <p>
 * Gorgoneion orchestrates the decentralized bootstrapping of process identities using
 * KERI (Key Event Receipt Infrastructure) and Byzantine consensus. It provides a federation
 * framework for transforming trusted attestations into trusted KERI identifiers, enabling
 * secure identity establishment across trust boundaries.
 * </p>
 *
 * <h2>Architecture</h2>
 * <p>
 * The service consists of two primary communication channels:
 * <ul>
 *   <li><b>Admissions</b> - Handles initial applications and final registration (apply/register)</li>
 *   <li><b>Endorsement</b> - Coordinates BFT consensus among members (endorse/validate/enroll)</li>
 * </ul>
 * </p>
 *
 * <h2>Protocol Flow</h2>
 * <ol>
 *   <li><b>Apply Phase</b>: Client submits KERL → Server generates nonce with BFT endorsements</li>
 *   <li><b>Attestation Phase</b>: Client gets external attestation using nonce (AWS, GCP, Azure, etc.)</li>
 *   <li><b>Register Phase</b>: Client submits credentials → Server validates with BFT subset</li>
 *   <li><b>Notarization Phase</b>: Server distributes validated KERL to BFT subset for publication</li>
 * </ol>
 *
 * <h2>Thread Safety and Lifecycle</h2>
 * <ul>
 *   <li>Thread-safe: All public methods are safe for concurrent access</li>
 *   <li>Resources: Creates a scheduled executor service for BFT communication rounds</li>
 *   <li>Cleanup: Call {@link #close()} to shutdown executor and release resources</li>
 *   <li>Shutdown: Waits up to 30 seconds for graceful termination before forcing shutdown</li>
 * </ul>
 *
 * <h2>Byzantine Fault Tolerance</h2>
 * <ul>
 *   <li>BFT subset: Deterministically selected based on identifier digest</li>
 *   <li>Majority requirement: 3f+1 model (tolerates f Byzantine failures)</li>
 *   <li>Signature verification: All nonces, credentials, and validations cryptographically verified</li>
 *   <li>Replay prevention: only the identifier that credentials are for can register with them, while the nonce is young.
 *       The router has to prove who the caller is. If it does not, whoever has the credentials can use them. Each member
 *       refuses in addition what it has taken before</li>
 * </ul>
 *
 * <h2>Usage Example (Builder Pattern - Recommended)</h2>
 * <pre>{@code
 * var gorgoneion = Gorgoneion.builder()
 *     .verifier(attestationVerifier)
 *     .provisioner(myProvisioner)
 *     .parameters(params)
 *     .member(member)
 *     .context(context)
 *     .observer(observer)
 *     .router(router)                    // Sets both admissions and endorsement routers
 *     .metrics(metrics)                  // Optional, defaults to null
 *     .build();
 *
 * try {
 *     // Service is now running and handling admission requests
 * } finally {
 *     gorgoneion.close();
 * }
 * }</pre>
 *
 * @author hal.hildebrand
 * @see Parameters
 * @see CredentialValidator
 * @see ReplayCache
 */
public class Gorgoneion implements Closeable {

    /**
     * Creates a new builder for constructing Gorgoneion instances.
     * <p>
     * The builder provides a fluent API for configuring all Gorgoneion parameters
     * with sensible defaults for optional values:
     * <ul>
     *   <li>{@code metrics} - defaults to {@code null} (no metrics collection)</li>
     *   <li>{@code endorsementRouter} - defaults to the admissions router</li>
     * </ul>
     * </p>
     *
     * @return a new Builder instance
     */
    public static Builder builder() {
        return new Builder();
    }

    /**
     * Builder for creating Gorgoneion instances with a fluent API.
     * <p>
     * Required parameters (must be set before calling {@link #build()}):
     * <ul>
     *   <li>{@link #verifier(Predicate)} - attestation verification predicate</li>
     *   <li>{@link #provisioner(BiFunction)} - provisioning data generator</li>
     *   <li>{@link #parameters(Parameters)} - configuration parameters</li>
     *   <li>{@link #member(ControlledIdentifierMember)} - local member identity</li>
     *   <li>{@link #context(Context)} - membership context</li>
     *   <li>{@link #observer(ProtoEventObserver)} - KERL event observer</li>
     *   <li>{@link #router(Router)} or {@link #admissionsRouter(Router)} - GRPC router</li>
     * </ul>
     * </p>
     * <p>
     * Optional parameters with defaults:
     * <ul>
     *   <li>{@link #metrics(GorgoneionMetrics)} - defaults to {@code null}</li>
     *   <li>{@link #endorsementRouter(Router)} - defaults to admissions router</li>
     * </ul>
     * </p>
     */
    public static class Builder {
        private Predicate<SignedAttestation>          verifier;
        private BiFunction<Credentials, Validations, Any> provisioner;
        private Parameters                            parameters;
        private ControlledIdentifierMember            member;
        private Context<Member>                       context;
        private ProtoEventObserver                    observer;
        private Router                                admissionsRouter;
        private Router                                endorsementRouter;
        private GorgoneionMetrics                     metrics;

        private Builder() {
        }

        /**
         * Sets the attestation verifier predicate.
         * <p>
         * This predicate validates external attestations (e.g., AWS, GCP, Azure signatures).
         * Return {@code true} if the attestation is valid, {@code false} otherwise.
         * </p>
         *
         * @param verifier the attestation verification predicate (required)
         * @return this builder
         */
        public Builder verifier(Predicate<SignedAttestation> verifier) {
            this.verifier = verifier;
            return this;
        }

        /**
         * Sets the provisioner function.
         * <p>
         * This function generates provisioning data after successful credential validation.
         * It receives the validated credentials and BFT validations, and returns
         * application-specific provisioning data wrapped in {@link Any}.
         * </p>
         *
         * @param provisioner the provisioning data generator (required)
         * @return this builder
         */
        public Builder provisioner(BiFunction<Credentials, Validations, Any> provisioner) {
            this.provisioner = provisioner;
            return this;
        }

        /**
         * Sets the configuration parameters.
         *
         * @param parameters the Gorgoneion configuration (required)
         * @return this builder
         * @see Parameters
         */
        public Builder parameters(Parameters parameters) {
            this.parameters = parameters;
            return this;
        }

        /**
         * Sets the local member identity.
         * <p>
         * The member must be a controlled identifier with valid signing keys
         * for participating in BFT consensus.
         * </p>
         *
         * @param member the local member identity (required)
         * @return this builder
         */
        public Builder member(ControlledIdentifierMember member) {
            this.member = member;
            return this;
        }

        /**
         * Sets the membership context for BFT operations.
         *
         * @param context the membership context (required)
         * @return this builder
         */
        public Builder context(Context<Member> context) {
            this.context = context;
            return this;
        }

        /**
         * Sets the KERL event observer.
         * <p>
         * The observer receives validated KERLs for publication to the unified log.
         * </p>
         *
         * @param observer the event observer (required)
         * @return this builder
         */
        public Builder observer(ProtoEventObserver observer) {
            this.observer = observer;
            return this;
        }

        /**
         * Sets a single router for both admissions and endorsement channels.
         * <p>
         * This is a convenience method equivalent to calling both
         * {@link #admissionsRouter(Router)} and {@link #endorsementRouter(Router)}
         * with the same router.
         * </p>
         *
         * @param router the GRPC router for both channels (required)
         * @return this builder
         */
        public Builder router(Router router) {
            this.admissionsRouter = router;
            this.endorsementRouter = router;
            return this;
        }

        /**
         * Sets the router for client-facing admissions operations.
         * <p>
         * Handles apply/register requests from clients.
         * </p>
         *
         * @param admissionsRouter the GRPC router for admissions (required)
         * @return this builder
         */
        public Builder admissionsRouter(Router admissionsRouter) {
            this.admissionsRouter = admissionsRouter;
            return this;
        }

        /**
         * Sets the router for BFT consensus operations.
         * <p>
         * Handles endorse/validate/enroll requests between BFT members.
         * If not set, defaults to the admissions router.
         * </p>
         *
         * @param endorsementRouter the GRPC router for endorsement (optional)
         * @return this builder
         */
        public Builder endorsementRouter(Router endorsementRouter) {
            this.endorsementRouter = endorsementRouter;
            return this;
        }

        /**
         * Sets the metrics collector.
         * <p>
         * If not set, defaults to {@code null} (no metrics collection).
         * </p>
         *
         * @param metrics the metrics collector (optional)
         * @return this builder
         */
        public Builder metrics(GorgoneionMetrics metrics) {
            this.metrics = metrics;
            return this;
        }

        /**
         * Builds a new Gorgoneion instance with the configured parameters.
         *
         * @return a new Gorgoneion instance
         * @throws NullPointerException if any required parameter is null
         * @throws IllegalStateException if admissionsRouter is not set
         */
        public Gorgoneion build() {
            Objects.requireNonNull(verifier, "verifier is required");
            Objects.requireNonNull(provisioner, "provisioner is required");
            Objects.requireNonNull(parameters, "parameters is required");
            Objects.requireNonNull(member, "member is required");
            Objects.requireNonNull(context, "context is required");
            Objects.requireNonNull(observer, "observer is required");
            if (admissionsRouter == null) {
                throw new IllegalStateException("admissionsRouter is required (use router() or admissionsRouter())");
            }

            // Default endorsementRouter to admissionsRouter if not set
            var effectiveEndorsementRouter = endorsementRouter != null ? endorsementRouter : admissionsRouter;

            return new Gorgoneion(verifier, provisioner, parameters, member, context,
                                  observer, admissionsRouter, metrics, effectiveEndorsementRouter);
        }
    }
    public static final Logger log = LoggerFactory.getLogger(Gorgoneion.class);

    @SuppressWarnings("unused")
    private final CommonCommunications<?, AdmissionsService>            admissionsComm;
    private final Context<Member>                                       context;
    private final CommonCommunications<Endorsement, EndorsementService> endorsementComm;
    private final ControlledIdentifierMember                            member;
    private final GorgoneionMetrics                                     metrics;
    private final ProtoEventObserver                                    observer;
    private final Parameters                                            parameters;
    private final Predicate<SignedAttestation>                          verifier;
    private final ScheduledExecutorService                              scheduler;
    /**
     * Provisioner contract: Generates provisioning data for successfully validated credentials.
     *
     * <p>Contract:
     * <ul>
     *   <li>Called after credential validation succeeds and validations are collected from BFT quorum.
     *   <li>Input credentials have been validated as authentic and match expected KERL chain.
     *   <li>Validations parameter contains consensus signatures from BFT members confirming the credentials.
     *   <li>Must return an Any message containing provisioning details for the newly admitted member.
     *   <li>Should be idempotent: applying same valid (credentials, validations) pair should yield same result.
     *   <li>Should not throw checked exceptions; if provisioning fails, return an error message wrapped in Any or empty Any.
     *   <li>Null return value is treated as provisioning failure and results in no provisioning data being returned.
     * </ul>
     *
     * <p>Usage:
     * Invoked in two paths:
     * <ul>
     *   <li>Single-member context (line 326): Direct provision after local validation.
     *   <li>Multi-member context (line 355): After gathering BFT quorum validations via notarization.
     * </ul>
     */
    private final BiFunction<Credentials, Validations, Any>             provisioner;
    private final Endorse                                               service = new Endorse();
    private final ReplayCache                                           replayCache;
    private final CredentialValidator                                   credentialValidator;

    /**
     * Creates a Gorgoneion service with shared router for both admissions and endorsement.
     * <p>
     * This constructor delegates to the dual-router constructor, using the same router
     * for both communication channels. Suitable for simple deployments where a single
     * network router handles all traffic.
     * </p>
     *
     * @param verifier    predicate to verify external attestations (e.g., AWS, GCP signatures)
     * @param provisioner function to generate provisioning data after successful admission
     * @param parameters  configuration parameters (timeouts, clock, KERL)
     * @param member      the local member identity (must be controlled identifier with signing capability)
     * @param context     the membership context for BFT operations
     * @param observer    event observer for publishing validated KERLs to unified log
     * @param router      the GRPC router for both admissions and endorsement channels
     * @param metrics     metrics collector for monitoring admission operations
     * @throws NullPointerException if any parameter is null
     * @deprecated Use {@link #builder()} instead for clearer API and optional parameter defaults.
     */
    @Deprecated(since = "2026.02", forRemoval = false)
    public Gorgoneion(Predicate<SignedAttestation> verifier, BiFunction<Credentials, Validations, Any> provisioner,
                      Parameters parameters, ControlledIdentifierMember member, Context<Member> context,
                      ProtoEventObserver observer, Router router, GorgoneionMetrics metrics) {
        this(verifier, provisioner, parameters, member, context, observer, router, metrics, router);
    }

    /**
     * Get the replay cache for metrics monitoring.
     * <p>
     * Provides access to the internal replay cache for observing cache statistics
     * such as hit rate, eviction rate, and current size. Useful for operational
     * monitoring and capacity planning.
     * </p>
     *
     * @return the replay cache instance (never null)
     */
    public ReplayCache getReplayCache() {
        return replayCache;
    }

    /**
     * Creates a Gorgoneion service with separate routers for admissions and endorsement.
     * <p>
     * This is the primary constructor that initializes the full service infrastructure:
     * <ul>
     *   <li>Creates replay cache for nonce deduplication</li>
     *   <li>Initializes credential validator for timestamp and signature verification</li>
     *   <li>Establishes admissions communication channel for client-facing operations</li>
     *   <li>Establishes endorsement communication channel for BFT consensus</li>
     *   <li>Starts scheduled executor for BFT communication rounds</li>
     * </ul>
     * </p>
     *
     * <h3>Preconditions</h3>
     * <ul>
     *   <li>Member must be a controlled identifier with valid signing keys</li>
     *   <li>Context must contain at least 1 member</li>
     *   <li>KERL must be initialized in parameters</li>
     *   <li>Routers must be properly configured with MTLS</li>
     * </ul>
     *
     * <h3>Resources Created</h3>
     * <ul>
     *   <li>ScheduledExecutorService (virtual thread pool) - shutdown via {@link #close()}</li>
     *   <li>ReplayCache (Caffeine cache) - automatic TTL-based cleanup</li>
     *   <li>GRPC server channels - managed by router lifecycle</li>
     * </ul>
     *
     * @param verifier          predicate to verify external attestations (e.g., AWS, GCP signatures)
     * @param provisioner       function to generate provisioning data after successful admission
     * @param parameters        configuration parameters (timeouts, clock, KERL, digest algorithm)
     * @param member            the local member identity (must be controlled identifier with signing capability)
     * @param context           the membership context for BFT subset calculation and member lookup
     * @param observer          event observer for publishing validated KERLs to unified log
     * @param admissionsRouter  the GRPC router for client-facing admissions operations (apply/register)
     * @param metrics           metrics collector for monitoring admission operations
     * @param endorsementRouter the GRPC router for BFT consensus operations (endorse/validate/enroll)
     * @throws NullPointerException if any parameter is null
     * @deprecated Use {@link #builder()} instead for clearer API and optional parameter defaults.
     */
    @Deprecated(since = "2026.02", forRemoval = false)
    public Gorgoneion(Predicate<SignedAttestation> verifier, BiFunction<Credentials, Validations, Any> provisioner,
                      Parameters parameters, ControlledIdentifierMember member, Context<Member> context,
                      ProtoEventObserver observer, Router admissionsRouter, GorgoneionMetrics metrics,
                      Router endorsementRouter) {
        this.verifier = verifier;
        this.member = member;
        this.context = context;
        this.parameters = parameters;
        this.observer = observer;
        this.provisioner = provisioner;
        this.metrics = metrics;
        this.scheduler = Executors.newScheduledThreadPool(1, Thread.ofVirtual().factory());
        this.replayCache = new ReplayCache(parameters.replayCacheSize(), parameters.maxDuration(),
                                           parameters.clockSkewTolerance());
        this.credentialValidator = new CredentialValidator(context, parameters, member.getId());

        admissionsComm = admissionsRouter.create(member, context.getId(), new Admit(), ":admissions",
                                                 r -> new AdmissionsServer(admissionsRouter.getClientIdentityProvider(),
                                                                           r, metrics));
        endorsementComm = endorsementRouter.create(member, context.getId(), service, ":endorsement",
                                                   r -> new EndorsementServer(
                                                   endorsementRouter.getClientIdentityProvider(), r, metrics),
                                                   EndorsementClient.getCreate(metrics),
                                                   Endorsement.getLocalLoopback(member, service));
    }

    /**
     * Gracefully shuts down the Gorgoneion service and releases all resources.
     * <p>
     * This method performs an orderly shutdown:
     * <ol>
     *   <li>Checks if already shutdown (idempotent)</li>
     *   <li>Initiates executor service shutdown</li>
     *   <li>Waits up to 30 seconds for running tasks to complete</li>
     *   <li>Forces shutdown if timeout exceeded</li>
     *   <li>Interrupts current thread if interrupted during wait</li>
     * </ol>
     * </p>
     *
     * <h3>Thread Safety</h3>
     * <p>Safe to call from multiple threads. Only the first call initiates shutdown.</p>
     *
     * <h3>Blocking Behavior</h3>
     * <p>This method blocks for up to 30 seconds waiting for graceful shutdown.
     * If tasks are still running after 30 seconds, forces immediate termination.</p>
     *
     * <h3>Exception Handling</h3>
     * <p>If interrupted during shutdown wait, this method:
     * <ul>
     *   <li>Forces immediate shutdown via shutdownNow()</li>
     *   <li>Restores the thread's interrupt status</li>
     *   <li>Does not throw InterruptedException (swallows it after cleanup)</li>
     * </ul>
     * </p>
     *
     * @see java.io.Closeable#close()
     */
    @Override
    public void close() {
        if (!scheduler.isShutdown()) {
            log.debug("Shutting down scheduler on: {}", member.getId());
            scheduler.shutdown();
            try {
                if (!scheduler.awaitTermination(30, TimeUnit.SECONDS)) {
                    log.warn("Scheduler did not terminate within timeout, forcing shutdown on: {}", member.getId());
                    scheduler.shutdownNow();
                }
            } catch (InterruptedException e) {
                log.warn("Interrupted while waiting for scheduler termination on: {}", member.getId());
                scheduler.shutdownNow();
                Thread.currentThread().interrupt();
            }
        }
    }

    // Helper methods removed - replaced by collectAsync() pattern

    private MemberSignature endorse(Nonce request) {
        return MemberSignature.newBuilder()
                              .setId(member.getId().toDigeste())
                              .setSignature(member.sign(request.toByteString()).toSig())
                              .build();
    }

    /**
     * Compute the expected BFT subset for an identifier and return their member digests.
     * Delegates to CredentialValidator for consistent BFT subset calculation.
     *
     * @param ident The identifier to compute subset for
     * @return Set of Digest IDs that are valid signers for this identifier
     */
    private Set<Digest> expectedBftSigners(Ident ident) {
        return credentialValidator.expectedBftSigners(ident);
    }

    private void enroll(Notarization request) {
        if (observer == null) {
            log.error("KERL observer is null, cannot publish notarization on: {}", member.getId());
            return;
        }
        log.trace("Enrolling notarization with KERL events: {} on: {}", request.getKerl().getEventsCount(), member.getId());
        observer.publish(request.getKerl(), Collections.singletonList(request.getValidations()));
    }

    private Establishment establish(Credentials credentials, Validations validations) {
        Any provisioning = null;
        try {
            provisioning = provisioner.apply(credentials, validations);
            if (provisioning == null) {
                log.warn("Provisioner returned null for credentials with {} validations", validations.getValidationsCount());
                provisioning = Any.getDefaultInstance();
            }
        } catch (Exception e) {
            log.error("Provisioner failed to generate provisioning data: {}", e.getMessage(), e);
            provisioning = Any.getDefaultInstance();
        }
        return Establishment.newBuilder()
                            .setValidations(validations)
                            .setProvisioning(provisioning)
                            .buildPartial();
    }

    private SignedNonce generateNonce(KERL_ application) {
        final var identifier = identifier(application);
        if (identifier == null) {
            throw new IllegalArgumentException("No identifier");
        }
        log.info("Generating nonce for: {} contacting: {} on: {}", identifier, identifier, member.getId());
        var now = parameters.clock().instant();
        final var ident = identifier.toIdent();
        var nonce = Nonce.newBuilder()
                         .setMember(ident)
                         .setIssuer(member.getId().toDigeste())
                         .setNoise(parameters.digestAlgorithm().random().toDigeste())
                         .setTimestamp(Timestamp.newBuilder().setSeconds(now.getEpochSecond()).setNanos(now.getNano()))
                         .build();

        var successors = context.size() == 1 ? Collections.singletonList(member)
                                             : context.bftSubset(digestOf(ident, parameters.digestAlgorithm()));
        final var majority = context.quorum();
        final var redirecting = new SliceIterator<>("Nonce Endorsement", member, successors, endorsementComm,
                                                    scheduler);

        // An endorsement that does not verify would take the place of one that does, and the nonce would be refused
        final var signed = nonce.toByteString();
        final var endorsers = ConcurrentHashMap.<Digest>newKeySet();
        var endorsementsFuture = redirecting.collectAsync(
            link -> {
                log.info("Request signing nonce for: {} contacting: {} on: {}", identifier, link.getMember().getId(),
                         member.getId());
                var endorsement = link.endorse(nonce, parameters.registrationTimeout());
                if (!endorsedBy(link.getMember(), endorsement, signed) || !endorsers.add(link.getMember().getId())) {
                    return null;
                }
                // Only what was checked: the applicant refuses a nonce with anything else in it
                return MemberSignature.newBuilder()
                                      .setId(link.getMember().getId().toDigeste())
                                      .setSignature(JohnHancock.from(endorsement.getSignature()).toSig())
                                      .build();
            },
            Objects::nonNull,
            majority,
            parameters.frequency(),
            parameters.registrationTimeout()
        );

        try {
            var endorsements = endorsementsFuture.get();
            log.info("Generated nonce for: {} signatures: {} on: {}", identifier, endorsements.size(), member.getId());
            return SignedNonce.newBuilder()
                              .addSignatures(MemberSignature.newBuilder()
                                                            .setId(member.getId().toDigeste())
                                                            .setSignature(member.sign(nonce.toByteString()).toSig())
                                                            .build())
                              .setNonce(nonce)
                              .addAllSignatures(endorsements)
                              .build();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.error("Nonce generation interrupted for identifier: {} on: {}", identifier, member.getId(), e);
            return null;
        } catch (ExecutionException e) {
            var cause = e.getCause();
            log.error("Nonce generation failed for identifier: {} on: {}", identifier, member.getId(), cause);
            if (cause instanceof StatusRuntimeException sre) {
                throw sre;
            }
            throw new StatusRuntimeException(Status.ABORTED.withDescription(
                "Cannot gather required nonce endorsements on: %s".formatted(member.getId())).withCause(cause));
        }
    }

    private Identifier identifier(KERL_ kerl) {
        if (ProtobufEventFactory.from(kerl.getEvents(kerl.getEventsCount() - 1))
                                .event() instanceof EstablishmentEvent establishment) {
            return establishment.getIdentifier();
        }
        return null;
    }

    private CompletableFuture<Validations> notarize(Credentials credentials, Validations validations) {
        final var kerl = credentials.getAttestation().getAttestation().getKerl();
        final var identifier = identifier(kerl);
        if (identifier == null) {
            throw new IllegalArgumentException("No identifier");
        }

        var notarization = Notarization.newBuilder()
                                       .setKerl(credentials.getAttestation().getAttestation().getKerl())
                                       .setValidations(validations)
                                       .build();

        var successors = context.bftSubset(digestOf(identifier.toIdent(), parameters.digestAlgorithm()));
        final var majority = context.quorum();
        SliceIterator<Endorsement> redirecting = new SliceIterator<>("Enrollment", member, successors, endorsementComm,
                                                                     scheduler);

        // Use collectAsync for cleaner async quorum collection
        // Note: Return the member ID as a unique identifier per successful call.
        // Using Empty.getDefaultInstance() would cause all successes to be deduplicated
        // in the collected set, resulting in only 1 counted success.
        return redirecting.collectAsync(
            link -> {
                log.info("Enrolling: {} contacting: {} on: {}", identifier, link.getMember().getId(), member.getId());
                link.enroll(notarization, parameters.registrationTimeout());
                return link.getMember().getId();  // Unique per member
            },
            memberId -> memberId != null,
            majority,
            parameters.frequency(),
            parameters.registrationTimeout()
        ).thenApply(completed -> {
            // Also enroll locally on the coordinating member to publish to its own KERL
            try {
                enroll(notarization);
            } catch (Exception e) {
                log.error("Failed to enroll notarization locally for: {} on: {}", identifier, member.getId(), e);
            }
            return validations;
        }).exceptionally(e -> {
            var cause = e.getCause() != null ? e.getCause() : e;
            log.error("Enrollment failed for: {} on: {} - {}", identifier, member.getId(), cause.getMessage(), cause);
            throw new CompletionException(new StatusRuntimeException(
                Status.ABORTED.withDescription("Cannot complete enrollment: " + cause.getMessage()).withCause(cause)));
        });
    }

    private CompletableFuture<Establishment> registerAsync(Credentials request) {
        final var kerl = request.getAttestation().getAttestation().getKerl();
        final var identifier = identifier(kerl);
        if (identifier == null) {
            return CompletableFuture.failedFuture(new IllegalArgumentException("No identifier"));
        }
        log.debug("Validating credentials for: {} nonce signatures: {} on: {}", identifier,
                  request.getNonce().getSignaturesCount(), member.getId());

        var successors = context.bftSubset(digestOf(identifier.toIdent(), parameters.digestAlgorithm()));
        if (context.size() == 1) {
            final var validation = verificationOf(request);
            if (validation == null) {
                return CompletableFuture.failedFuture(
                new StatusRuntimeException(Status.UNAUTHENTICATED.withDescription("Invalid credentials")));
            }
            var validations = Validations.newBuilder().setCoordinates(coordinates(kerl)).addValidations(validation).build();
            enroll(Notarization.newBuilder().setKerl(kerl).setValidations(validations).build());
            return CompletableFuture.completedFuture(establish(request, validations));
        }
        final var majority = context.quorum();
        final var redirecting = new SliceIterator<>("Credential verification", member, successors, endorsementComm,
                                                    scheduler);

        // The members that enroll the applicant count only the validations that verify, so the others are left out here
        final var event = (EstablishmentEvent) ProtobufEventFactory.from(kerl.getEvents(kerl.getEventsCount() - 1))
                                                                   .event();
        final var validators = ConcurrentHashMap.<Digest>newKeySet();
        return redirecting.collectAsync(
            link -> {
                log.debug("Validating credentials for: {} contacting: {} on: {}", identifier, link.getMember().getId(),
                          member.getId());
                var validation = link.validate(request, parameters.registrationTimeout());
                return validatedBy(link.getMember(), validation, event) && validators.add(link.getMember().getId())
                       ? validation : null;
            },
            Objects::nonNull,
            majority,
            parameters.frequency(),
            parameters.registrationTimeout()
        ).thenApply(verifications -> {
            log.debug("Validated credentials for: {} verifications: {} on: {}", identifier, verifications.size(),
                      member.getId());
            return Validations.newBuilder()
                              .setCoordinates(coordinates(kerl))
                              .addAllValidations(verifications)
                              .build();
        }).thenCompose(v -> notarize(request, v))
          .thenApply(v -> establish(request, v));
    }

    private static EventCoords coordinates(KERL_ kerl) {
        return ProtobufEventFactory.from(kerl.getEvents(kerl.getEventsCount() - 1))
                                   .event()
                                   .getCoordinates()
                                   .toEventCoords();
    }

    private boolean endorsedBy(Member endorser, MemberSignature endorsement, ByteString signed) {
        if (endorsement != null && endorser.getId().equals(Digest.from(endorsement.getId()))
        && credentialValidator.verifySignature(endorser.getId(), JohnHancock.from(endorsement.getSignature()),
                                               signed)) {
            return true;
        }
        log.warn("Invalid nonce endorsement from: {} on: {}", endorser.getId(), member.getId());
        return false;
    }

    private boolean validatedBy(Member validator, Validation_ validation, EstablishmentEvent event) {
        if (validation == null) {
            return false; // refused by its verifier
        }
        if (validator.getId().equals(validatorOf(validation, event))) {
            return true;
        }
        log.warn("Invalid validation of: {} from: {} on: {}", event.getIdentifier(), validator.getId(), member.getId());
        return false;
    }

    /**
     * @return the member that made the validation, or null if none did
     */
    private Digest validatorOf(Validation_ validation, EstablishmentEvent event) {
        var validator = EventCoordinates.from(validation.getValidator());
        if (!(validator.getIdentifier() instanceof SelfAddressingIdentifier id) || !context.isMember(id.getDigest())) {
            log.warn("Invalid validation of: {}, validator: {} is not a member on: {}", event.getIdentifier(),
                     validator.getIdentifier(), member.getId());
            return null;
        }
        // Nothing signs the coordinates, so the sender of a notarization chooses them. The signature has to be by the
        // validator's current keys, and the coordinates have to name those keys
        var current = parameters.kerl().getKeyState(id);
        var stated = parameters.kerl().getKeyState(validator);
        if (current == null || current.getKeys().isEmpty() || stated == null || !stated.getLastEstablishmentEvent()
                                                                                       .equals(
                                                                                       current.getLastEstablishmentEvent())) {
            log.warn("Invalid validation of: {}, validator: {} keys are not current on: {}", event.getIdentifier(),
                     validator, member.getId());
            return null;
        }
        if (!new DefaultVerifier(current.getKeys()).verify(JohnHancock.from(validation.getSignature()),
                                                           event.getSignedBytes())) {
            log.warn("Invalid validation of: {}, signature of: {} is invalid on: {}", event.getIdentifier(), validator,
                     member.getId());
            return null;
        }
        return id.getDigest();
    }

    private Establishment register(Credentials request) {
        try {
            return registerAsync(request).get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.error("Credential registration interrupted for identifier: {} on: {}",
                      identifier(request.getAttestation().getAttestation().getKerl()), member.getId(), e);
            return null;
        } catch (ExecutionException e) {
            log.error("Credential registration failed for identifier: {} on: {}",
                      identifier(request.getAttestation().getAttestation().getKerl()), member.getId(), e.getCause());
            throw new StatusRuntimeException(Status.INTERNAL.withCause(e.getCause()));
        }
    }

    private Validation_ validate(Credentials credentials) {
        // The validation is of the applicant's current establishment event, the last of its chain: that is the event
        // the notarization is verified against
        final var kerl = credentials.getAttestation().getAttestation().getKerl();
        var event = (EstablishmentEvent) ProtobufEventFactory.from(kerl.getEvents(kerl.getEventsCount() - 1)).event();
        Signer signer = member.getIdentifier().getSigner();
        var johnHancock = signer.sign(event.getSignedBytes());
        log.info("Signed credentials for: {} on: {}", event.getIdentifier(), member.getId());
        var validation = Validation_.newBuilder()
                                    .setValidator(member.getIdentifier().getCoordinates().toEventCoords())
                                    .setSignature(johnHancock.toSig())
                                    .build();
        return validation;
    }

    private Validation_ verificationOf(Credentials credentials) {
        if (verifier.test(credentials.getAttestation())) {
            return validate(credentials);
        }
        return null;
    }

    /**
     * Validates the complete KERL event chain using KerlValidator.
     * Delegates to the unified validation service for:
     * - KERL starts with InceptionEvent
     * - Event signatures against prior state
     * - Sequence number monotonicity
     * - KERL ends with EstablishmentEvent
     * <p>
     * A chain that is valid in itself is still refused if this member's KERL knows that its keys have since been
     * rotated out.
     *
     * @param kerl the KERL protobuf containing the event chain
     * @return the final KeyState after validating all events
     * @throws StatusRuntimeException if validation fails
     */
    private KeyState validateChain(KERL_ kerl) throws StatusRuntimeException {
        try {
            var validator = new KerlValidator(parameters.kerl());
            var presented = validator.validateChain(kerl);
            refuseConflicting(kerl, presented);
            return presented;
        } catch (KerlValidationException e) {
            log.warn("KERL validation failed: {} (type: {})", e.getMessage(), e.getFailureType());
            // Map validation exceptions to appropriate gRPC status codes using type-safe discrimination
            if (e.isAuthenticationFailure()) {
                throw new StatusRuntimeException(Status.UNAUTHENTICATED.withDescription(e.getMessage()));
            } else if (e.isPreconditionFailure()) {
                throw new StatusRuntimeException(Status.FAILED_PRECONDITION.withDescription(e.getMessage()));
            } else {
                throw new StatusRuntimeException(Status.INVALID_ARGUMENT.withDescription(e.getMessage()));
            }
        } catch (RuntimeException e) {
            throw refusal(e);
        }
    }

    /**
     * A log that cannot be read may hold a rotation of the keys presented, so this is not a yes. Nothing is wrong with
     * the request either, so it can be made again.
     */
    private RuntimeException refusal(RuntimeException failure) {
        if (failure instanceof Unanswered) {
            log.warn("Cannot read the key log on: {}", member.getId(), failure);
            return new StatusRuntimeException(
            Status.UNAVAILABLE.withDescription("The key log cannot be read now, try again"));
        }
        return failure;
    }

    /**
     * The presented chain is valid in itself, but whoever holds a retired key can make such a chain, and of any length.
     * If the identifier is known here, the chain has to include the establishment event whose keys are current here.
     */
    private void refuseConflicting(KERL_ kerl, KeyState presented) {
        var known = parameters.kerl().getKeyState(presented.getIdentifier());
        if (known == null || known.getKeys().isEmpty()) {
            return; // unknown here: a KERL service answers a state without keys rather than null
        }
        // conflicting events can share coordinates, so compare the events themselves
        var current = parameters.kerl().getKeyEvent(known.getLastEstablishmentEvent());
        var index = known.getLastEstablishmentEvent().getSequenceNumber().intValue();
        var same = current != null && index < kerl.getEventsCount() && Arrays.equals(current.getSignedBytes(),
                                                                                     ProtobufEventFactory.from(
                                                                                     kerl.getEvents(index))
                                                                                                         .event()
                                                                                                         .getSignedBytes());
        if (!same) {
            throw new StatusRuntimeException(Status.FAILED_PRECONDITION.withDescription(
            "KERL has been superseded for: %s".formatted(presented.getIdentifier())));
        }
    }

    private boolean validate(Credentials credentials, Digest from) {
        // Wrapper method: calls validateCredentials with full nonce and attestation validation
        return validateCredentials(credentials, from);
    }

    private static ReplayCache.NonceKey nonceKey(Credentials credentials) {
        var nonce = credentials.getNonce().getNonce();
        return new ReplayCache.NonceKey(Digest.from(nonce.getNoise()), Digest.from(nonce.getIssuer()),
                                        nonce.getTimestamp());
    }

    private boolean validateCredentials(Credentials credentials, Digest from) {
        if (!isAuthentic(credentials, from, parameters.maxDuration())) {
            return false;
        }
        // Each member knows only the nonces that were used with it. So that credentials are of no use to anybody else at any
        // member, they are taken only from the one that they are for. The router has to prove who that is. The other
        // members are asked by a member, and so this is not a part of isAuthentic: see Endorse.requireMember
        if (!(identifier(credentials.getAttestation().getAttestation().getKerl()) instanceof SelfAddressingIdentifier sai)
        || !sai.getDigest().equals(from)) {
            log.warn("Invalid credentials, they are for another one than: {} on: {}", from, member.getId());
            return false;
        }
        // Replay attack prevention, last: only authenticated credentials may occupy the cache or use up a nonce
        if (!replayCache.tryAdmit(nonceKey(credentials))) {
            log.warn("Replay attack detected: duplicate credential nonce from: {} on: {}", from, member.getId());
            return false;
        }
        return true;
    }

    /**
     * Whether the applicant has made these credentials: a majority has endorsed the nonce, and the present keys of the
     * applicant have signed it and the attestation. The key log alone does not show that, as anyone can have it.
     *
     * @param maxAge how old the nonce and the attestation can be
     */
    private boolean isAuthentic(Credentials credentials, Digest from, Duration maxAge) {
        var sn = credentials.getNonce();
        final var issuer = Digest.from(sn.getNonce().getIssuer());
        if (!credentialValidator.isMember(issuer)) {
            log.warn("Invalid credential nonce, non existent issuer: {} from: {} on: {}", issuer, from,
                     member.getId());
            return false;
        }
        // NOTE: We do NOT check from.equals(issuer) here because in the client registration flow:
        // - 'from' is the CLIENT making the registration request
        // - 'issuer' is the SERVER that originally issued the nonce during apply()
        // The client legitimately received the nonce from a server and is now registering.
        // The issuer being a valid context member is sufficient; signature verification
        // ensures the nonce was properly endorsed by the BFT subset.
        if (!credentialValidator.hasValidNoise(sn.getNonce().getNoise())) {
            log.warn("Invalid credential nonce, missing noise from: {} on: {}", from, member.getId());
            return false;
        }
        var nonceTimestamp = sn.getNonce().getTimestamp();
        var nInstant = CredentialValidator.toInstant(nonceTimestamp);
        if (!credentialValidator.isTimestampValid(nInstant, maxAge)) {
            log.warn("Invalid credential nonce, invalid timestamp: {} (tolerance: {}ms) from: {} on: {}", nInstant,
                     parameters.clockSkewTolerance().toMillis(), from, member.getId());
            return false;
        }

        final var serialized = sn.getNonce().toByteString();
        var expectedSigners = credentialValidator.expectedBftSigners(sn.getNonce().getMember());
        // Use CredentialValidator for signature counting with BFT subset enforcement
        var count = credentialValidator.countValidSignatures(sn.getSignaturesList(), expectedSigners, serialized);

        if (!credentialValidator.hasMajority(count)) {
            log.warn("Invalid credential nonce, no majority signature: {} required >= {} from: {} on: {}", count,
                     credentialValidator.getRequiredMajority(), from, member.getId());
            return false;
        }

        log.info("Valid credential nonce for: {} from: {} on: {}", Identifier.from(sn.getNonce().getMember()), from,
                 member.getId());

        var sa = credentials.getAttestation();
        final var kerl = sa.getAttestation().getKerl();

        // ISSUE #1 FIX: Validate entire KERL chain before attestation signature checks
        KeyState validatedState;
        try {
            validatedState = validateChain(kerl);
        } catch (StatusRuntimeException e) {
            log.warn("KERL chain validation failed for credentials from: {} - {}", from, e.getStatus().getDescription());
            if (e.getStatus().getCode() == Status.Code.UNAVAILABLE) {
                throw e; // nothing is wrong with the credentials
            }
            return false;
        }

        var identifier = identifier(kerl);
        if (identifier == null) {
            log.warn("Invalid credential attestation, invalid identifier from: {} on: {}", from, member.getId());
            return false;
        }

        // 'from' is not compared with the identifier here: it is the member that validates if that asks. A registration
        // compares it, see validateCredentials()

        var m = Identifier.from(sn.getNonce().getMember());
        if (!m.equals(identifier)) {
            log.warn("Invalid credential attestation, identifier: {} not equal to nonce member: {} from: {} on: {}",
                     identifier, m, from, member.getId());
            return false;
        }

        var attestationTimestamp = sa.getAttestation().getTimestamp();
        var aInstant = CredentialValidator.toInstant(attestationTimestamp);
        // Validate attestation timestamp and ensure it's not before the nonce timestamp
        if (!credentialValidator.isTimestampValid(aInstant, maxAge) ||
            !credentialValidator.isTimestampAtOrAfter(attestationTimestamp, nonceTimestamp)) {
            log.warn("Invalid credential attestation, invalid timestamp: {} (tolerance: {}ms) for: {} from: {} on: {}",
                     aInstant, parameters.clockSkewTolerance().toMillis(), identifier, from, member.getId());
            return false;
        }

        // Validate attestation signature using final state's keys (ISSUE #9 FIX: Handle null with logging)
        if (validatedState.getLastEstablishmentEvent() != null) {
            // Get the establishment event (inception or last rotation)
            var establishment = ProtobufEventFactory.from(
                kerl.getEvents(validatedState.getLastEstablishmentEvent().getSequenceNumber().intValue())).event();

            if (establishment instanceof EstablishmentEvent est) {
                final var verifier = new Verifier.DefaultVerifier(est.getKeys());
                if (!verifier.verify(JohnHancock.from(sa.getAttestation().getNonce()), sn.toByteString())) {
                    log.warn("Invalid credential attestation, invalid nonce signature for: {} from: {} on: {}",
                             identifier, from, member.getId());
                    return false;
                }
                if (!verifier.verify(JohnHancock.from(sa.getSignature()),
                                     sa.getAttestation().toByteString())) {
                    log.warn("Invalid credential attestation, invalid attestation signature for: {} from: {} on: {}",
                             identifier, from, member.getId());
                    return false;
                }
            } else {
                log.warn("Invalid credential attestation, final event is not EstablishmentEvent for: {} from: {} on: {}",
                         identifier, from, member.getId());
                return false;
            }
        } else {
            log.warn("Invalid credential attestation, no establishment event in validated state for: {} from: {} on: {}",
                     identifier, from, member.getId());
            return false;
        }

        log.info("Valid credential attestation for: {} from: {} on: {}", identifier, from, member.getId());
        return true;
    }

    private class Admit implements AdmissionsService {

        @Override
        public void apply(KERL_ request, Digest from, StreamObserver<SignedNonce> responseObserver,
                          long start) {
            try {
                if (!validate(request, from)) {
                    log.warn("Invalid application from: {} on: {}", from, member.getId());
                    responseObserver.onError(
                    new StatusRuntimeException(Status.UNAUTHENTICATED.withDescription("Invalid application")));
                    return;
                }
            } catch (StatusRuntimeException sre) {
                responseObserver.onError(sre);
                return;
            }
            SignedNonce sn;
            try {
                sn = generateNonce(request);
            } catch (StatusRuntimeException sre) {
                responseObserver.onError(sre);
                return;
            }

            if (sn == null) {
                responseObserver.onError(
                new StatusRuntimeException(Status.UNAUTHENTICATED.withDescription("Invalid application")));
            } else {
                responseObserver.onNext(sn);
                responseObserver.onCompleted();
            }
        }

        @Override
        public void register(Credentials request, Digest from, StreamObserver<Establishment> responseObserver,
                             long start) {
            RuntimeException refusal = null;
            try {
                if (!Gorgoneion.this.validate(request, from)) {
                    refusal = new StatusRuntimeException(Status.UNAUTHENTICATED.withDescription("Invalid credentials"));
                }
            } catch (RuntimeException e) {
                refusal = refusal(e);
            }
            if (refusal != null) {
                log.warn("Invalid credentials from: {} on: {}", from, member.getId());
                responseObserver.onError(refusal);
                if (start > 0 && metrics != null) {
                    metrics.recordRegisterDuration(System.nanoTime() - start);
                }
                return;
            }
            // Start async registration without blocking the gRPC handler thread
            // Use scheduler executor to ensure response is sent on a proper executor thread
            CompletableFuture<Establishment> registration;
            try {
                registration = Gorgoneion.this.registerAsync(request);
            } catch (RuntimeException e) {
                registration = CompletableFuture.failedFuture(refusal(e));
            }
            registration.whenCompleteAsync((establishment, throwable) -> {
                if (throwable != null) {
                    // the applicant tries again with the same credentials
                    replayCache.forget(nonceKey(request));
                    // Unwrap CompletionException to get the real cause
                    var cause = throwable;
                    while (cause instanceof CompletionException && cause.getCause() != null) {
                        cause = cause.getCause();
                    }
                    if (cause instanceof StatusRuntimeException sre) {
                        responseObserver.onError(sre);
                    } else {
                        log.error("Registration failed with unexpected exception: {}", cause.getMessage(), cause);
                        responseObserver.onError(
                        new StatusRuntimeException(Status.INTERNAL.withDescription(
                            cause.getMessage() != null ? cause.getMessage() : "Registration failed")));
                    }
                } else if (establishment == null) {
                    responseObserver.onError(
                    new StatusRuntimeException(Status.UNAUTHENTICATED.withDescription("Invalid credentials")));
                } else {
                    responseObserver.onNext(establishment);
                    responseObserver.onCompleted();
                }
                if (start > 0 && metrics != null) {
                    metrics.recordRegisterDuration(System.nanoTime() - start);
                }
            }, scheduler);
        }

        private boolean validate(KERL_ kerl, Digest from) {
            try {
                // Use validateChain for complete validation
                KeyState validatedState = Gorgoneion.this.validateChain(kerl);

                // NOTE: We do NOT check that KERL identifier matches 'from' (RPC caller)
                // In direct client application: 'from' is the client
                // In BFT endorsement: 'from' is the member validating, not the client
                // The validateChain() call above already cryptographically verifies KERL ownership
                // through signature validation of the inception and all events.

                // Verify identifier is valid (SelfAddressingIdentifier)
                if (validatedState.getIdentifier() instanceof SelfAddressingIdentifier sai) {
                    log.info("Validated KERL for {} from: {} on: {}", sai.getDigest(), from, member.getId());
                    return true;
                } else {
                    log.warn("KERL identifier is not SelfAddressingIdentifier from: {} on: {}", from,
                             member.getId());
                    return false;
                }

            } catch (StatusRuntimeException e) {
                log.warn("KERL validation failed from: {} - {} on: {}", from, e.getStatus().getDescription(),
                         member.getId());
                if (e.getStatus().getCode() == Status.Code.UNAVAILABLE) {
                    throw e; // nothing is wrong with the application
                }
                return false;
            } catch (Exception e) {
                log.error("Error validating KERL from: {} on: {}", from, member.getId(), e);
                return false;
            }
        }

    }

    private class Endorse implements EndorsementService {

        @Override
        public MemberSignature endorse(Nonce request, Digest from) {
            if (!validate(request, from)) {
                log.warn("Invalid endorsement nonce from: {} on: {}", from, member.getId());
                throw new StatusRuntimeException(Status.UNAUTHENTICATED.withDescription("Invalid endorsement nonce"));
            }
            log.info("Endorsing nonce for: {} from: {} on: {}", Identifier.from(request.getMember()), from,
                     member.getId());
            return Gorgoneion.this.endorse(request);
        }

        @Override
        public void enroll(Notarization request, Digest from) {
            requireMember(from);
            var kerl = request.getKerl();
            var identifier = identifier(kerl);
            final boolean valid;
            try {
                valid = validate(request, identifier, kerl, from);
            } catch (RuntimeException e) {
                throw refusal(e);
            }
            if (!valid) {
                log.warn("Invalid notarization for: {} from: {} on: {}", identifier, from, member.getId());
                throw new StatusRuntimeException(Status.UNAUTHENTICATED.withDescription("Invalid notarization"));
            }
            log.info("Enrolling notarization for: {} from: {} on: {}", identifier, from, member.getId());
            Gorgoneion.this.enroll(request);
        }

        @Override
        public Validation_ validate(Credentials credentials, Digest from) {
            requireMember(from);
            // The member that asks may lie, so this is not left to it. The replay cache is: all members are asked about the
            // same nonce, and one can be asked again. They are asked one after the other, for as long as a registration can
            // take, so what the first member found recent enough is older here
            var maxAge = parameters.maxDuration().plus(parameters.registrationTimeout());
            try {
                if (!isAuthentic(credentials, from, maxAge)) {
                    throw new StatusRuntimeException(Status.UNAUTHENTICATED.withDescription("Invalid credentials"));
                }
                return verificationOf(credentials);
            } catch (StatusRuntimeException e) {
                log.warn("Invalid credentials from: {} on: {} - {}", from, member.getId(), e.getStatus().getDescription());
                throw e;
            } catch (RuntimeException e) {
                throw refusal(e);
            }
        }

        /** Applicants can reach this service too. One that has somebody else's credentials could register them here */
        private void requireMember(Digest from) {
            if (!credentialValidator.isMember(from)) {
                log.warn("Not a member: {} on: {}", from, member.getId());
                throw new StatusRuntimeException(Status.PERMISSION_DENIED.withDescription("Not a member"));
            }
        }

        private boolean validate(Nonce request, Digest from) {
            final var issuer = Digest.from(request.getIssuer());
            if (!credentialValidator.isMember(issuer)) {
                log.warn("Invalid nonce, non existent issuer: {} from: {} on: {}", issuer, from, member.getId());
                return false;
            }
            if (!from.equals(issuer)) {
                log.warn("Invalid nonce, issuer: {} not requester: {} on: {}", issuer, from, member.getId());
                return false;
            }
            if (!credentialValidator.hasValidNoise(request.getNoise())) {
                log.warn("Invalid nonce, missing noise from: {} on: {}", from, member.getId());
                return false;
            }
            if (!credentialValidator.hasValidMember(request.getMember())) {
                log.warn("Invalid nonce, missing member from: {} on: {}", from, member.getId());
                return false;
            }
            var nInstant = CredentialValidator.toInstant(request.getTimestamp());
            if (!credentialValidator.isTimestampValid(request.getTimestamp())) {
                log.warn("Invalid nonce, invalid timestamp: {} (tolerance: {}ms) from: {} on: {}", nInstant,
                         parameters.clockSkewTolerance().toMillis(), from, member.getId());
                return false;
            }

            // NOTE: We do NOT check replay cache here during nonce endorsement. The endorsement phase is part
            // of nonce generation and involves multiple BFT members signing the same nonce. The replay cache
            // is enforced during credential registration in validateCredentials() where we check if an authenticated
            // credential was already submitted. This prevents replay of finished registrations while allowing
            // legitimate nonce endorsements to proceed.

            log.info("Validated nonce from: {} on: {}", from, member.getId());
            return true;
        }

        private boolean validate(Notarization request, Identifier identifier, KERL_ kerl, Digest from) {
            if (ProtobufEventFactory.from(kerl.getEvents(kerl.getEventsCount() - 1))
                                    .event() instanceof EstablishmentEvent establishment) {
                // NOTE: The validators in the notarization are from the credential validation phase
                // We do NOT check if they're in the enrollment BFT subset because:
                // 1. They came from credential validation which has its own BFT subset
                // 2. Notarization just preserves who signed the nonce and validates their signatures
                // 3. The enrollment phase will separately collect signatures from enrollment BFT members
                // 4. What matters is: are these validators members with valid signatures? Do we have majority?
                var validators = new HashSet<Digest>();
                var unread = new HashSet<Digest>();
                RuntimeException unanswered = null;
                for (var validation : request.getValidations().getValidationsList()) {
                    try {
                        var validator = validatorOf(validation, establishment);
                        if (validator != null) {
                            validators.add(validator);
                        }
                    } catch (RuntimeException e) {
                        log.warn("Error verifying notarization signature for: {} from: {} on: {}", identifier, from,
                                 member.getId(), e);
                        if (e instanceof Unanswered) { // the validator is a member
                            unanswered = e;
                            unread.add(((SelfAddressingIdentifier) Identifier.from(
                            validation.getValidator().getIdentifier())).getDigest());
                        }
                    }
                }
                var count = validators.size();
                unread.removeAll(validators);
                if (unanswered != null && !credentialValidator.hasMajority(count) && credentialValidator.hasMajority(
                count + unread.size())) {
                    throw unanswered;
                }
                // Use CredentialValidator for consistent majority calculation
                if (!credentialValidator.hasMajority(count)) {
                    log.warn("Invalid notarization, no majority: {} required: {} for: {} from: {} on: {}", count,
                             credentialValidator.getRequiredMajority(), identifier, from, member.getId());
                    return false;
                }
                return true;
            } else {
                log.warn("Invalid notarization, invalid kerl for: {} from: {} on: {}", identifier, from,
                         member.getId());
                return false;
            }
        }
    }
}
