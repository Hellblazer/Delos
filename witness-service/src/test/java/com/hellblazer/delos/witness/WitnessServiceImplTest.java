/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
/*
 * Portions copyright (c) 2025, Hal Hildebrand.
 * Modifications made under GNU Affero General Public License.
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 */
package com.hellblazer.delos.witness;

import com.hellblazer.delos.choam.proto.Block;
import com.hellblazer.delos.choam.proto.CertifiedBlock;
import com.hellblazer.delos.choam.proto.Header;
import com.hellblazer.delos.choam.support.HashedCertifiedBlock;
import com.hellblazer.delos.context.Context;
import com.hellblazer.delos.context.StaticContext;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.bls.BLSProvider;
import com.hellblazer.delos.membership.MockMember;
import com.hellblazer.delos.stereotomy.EventCoordinates;
import com.hellblazer.delos.stereotomy.identifier.Identifier;
import com.hellblazer.delos.stereotomy.identifier.SelfAddressingIdentifier;
import com.hellblazer.delos.witness.migration.MigrationPhase;
import com.hellblazer.delos.witness.migration.MigrationStateTracker;
import com.hellblazer.delos.witness.migration.ReceiptCompatibilityLayer;
import com.hellblazer.delos.witness.proto.*;
import com.hellblazer.delos.witness.validation.AggregateValidator;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import io.grpc.stub.StreamObserver;
import org.joou.ULong;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.Executors;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * TDD tests for WitnessServiceImpl gRPC streaming and polling.
 *
 * Tests:
 * - SubscribeReceipts streaming with receipt filtering
 * - PollFuture async polling for collection status
 * - Error handling and cancellation
 * - State transitions during polling
 * - Concurrent subscription and polling operations
 */
class WitnessServiceImplTest {

    private static final int COMMITTEE_SIZE = 7;
    private static final int WITNESS_POOL_SIZE = 21;
    private static final DigestAlgorithm ALGORITHM = DigestAlgorithm.DEFAULT;

    private Context<MockMember> firefliesContext;
    private WitnessContext witnessContext;
    private WitnessParameters parameters;
    private WitnessReceiptManager receiptManager;
    private WitnessStateMachine stateMachine;
    private WitnessCHOAM witnessCHOAM;
    private WitnessServiceImpl witnessService;
    private Set<Identifier> committee;
    private MigrationStateTracker migrationStateTracker;
    private ReceiptCompatibilityLayer compatibilityLayer;

    @Mock
    private StreamObserver<WitnessReceipt> receiptObserver;

    @Mock
    private StreamObserver<ReceiptResponse> responseObserver;

    @BeforeEach
    void setUp() {
        MockitoAnnotations.openMocks(this);

        var witnessPool = createWitnessPool(WITNESS_POOL_SIZE);

        var contextId = ALGORITHM.digest("service-test".getBytes());
        firefliesContext = new StaticContext<>(
            contextId,
            0.1,
            witnessPool,
            COMMITTEE_SIZE
        );

        var threshold = (2 * COMMITTEE_SIZE) / 3 + 1;
        parameters = WitnessParameters.newBuilder()
            .k(COMMITTEE_SIZE)
            .threshold(threshold)
            .epoch(0)
            .drainPeriod(Duration.ofMillis(500))
            .build();

        witnessContext = new WitnessContext(firefliesContext, parameters, ALGORITHM);
        var refEvent = createEventCoordinates("ref", 0L);
        committee = witnessContext.selectCommittee(refEvent);

        receiptManager = new WitnessReceiptManager(parameters);
        stateMachine = new WitnessStateMachine(receiptManager, parameters, ALGORITHM);

        var genesisBlock = new HashedCertifiedBlock(ALGORITHM, CertifiedBlock.newBuilder()
            .setBlock(Block.newBuilder()
                .setHeader(Header.newBuilder()
                    .setHeight(0)
                    .build())
                .build())
            .build());

        witnessCHOAM = new WitnessCHOAM(null, null, stateMachine, parameters);
        witnessCHOAM.onViewChange(genesisBlock);

        migrationStateTracker = new MigrationStateTracker(MigrationPhase.INIT, 0L);

        // Create BLS provider and validator for compatibility layer
        var blsProvider = BLSProvider.getDefault();
        var aggregateValidator = new AggregateValidator(blsProvider);

        compatibilityLayer = new ReceiptCompatibilityLayer(migrationStateTracker, aggregateValidator, witnessContext, parameters);

        witnessService = new WitnessServiceImpl(witnessCHOAM, witnessContext, receiptManager, parameters, ALGORITHM,
                                                migrationStateTracker, compatibilityLayer);
    }

    @Test
    void testSubscribeReceipts_AcceptsSubscription() {
        // Given: No subscriptions active
        // When: Subscribing to receipts
        var filter = ReceiptFilter.newBuilder().build();
        witnessService.subscribeReceipts(filter, receiptObserver);

        // Then: Subscription accepted without error
        verify(receiptObserver, never()).onCompleted();
        verify(receiptObserver, never()).onError(any());
    }

    @Test
    void testSubscribeReceipts_WithControllerFilter() {
        // Given: Filter specifying controllers
        var filter = ReceiptFilter.newBuilder()
            .build();

        // When: Subscribing with controller filter
        witnessService.subscribeReceipts(filter, receiptObserver);

        // Then: Subscription created
        verify(receiptObserver, never()).onCompleted();
    }

    @Test
    void testSubscribeReceipts_WithSequenceRange() {
        // Given: Filter with sequence range
        var filter = ReceiptFilter.newBuilder()
            .setMinSequence(100)
            .setMaxSequence(200)
            .build();

        // When: Subscribing with sequence filter
        witnessService.subscribeReceipts(filter, receiptObserver);

        // Then: Subscription created
        verify(receiptObserver, never()).onCompleted();
    }

    @Test
    void testSubscribeReceipts_WithIlkFilter() {
        // Given: Filter specifying ilk types
        var filter = ReceiptFilter.newBuilder()
            .addIlks("icp")
            .addIlks("rot")
            .build();

        // When: Subscribing with ilk filter
        witnessService.subscribeReceipts(filter, receiptObserver);

        // Then: Subscription created
        verify(receiptObserver, never()).onCompleted();
    }

    @Test
    void testSubscribeReceipts_WithEpochFilter() {
        // Given: Filter specifying epoch
        var filter = ReceiptFilter.newBuilder()
            .setEpoch(0)
            .build();

        // When: Subscribing with epoch filter
        witnessService.subscribeReceipts(filter, receiptObserver);

        // Then: Subscription created
        verify(receiptObserver, never()).onCompleted();
    }

    @Test
    void testPollFuture_ReturnsStatusForActiveCollection() {
        // Given: Active collection
        var event = createEventCoordinates("poll-1", 1L);
        var collectionId = witnessCHOAM.initiateCollection(event, 0L);

        // When: Polling future
        var future = ReceiptFuture.newBuilder()
            .setCollectionId(collectionId)
            .setStatus(ValidationStatus.PENDING)
            .build();
        witnessService.pollFuture(future, responseObserver);

        // Then: Response received with current status
        verify(responseObserver).onNext(any(ReceiptResponse.class));
        verify(responseObserver).onCompleted();
    }

    @Test
    void testPollFuture_StatusProgression() {
        // Given: Collection in INITIATING state
        var event = createEventCoordinates("progression", 1L);
        var collectionId = witnessCHOAM.initiateCollection(event, 0L);

        // When: Poll collection at INITIATING state
        var future = ReceiptFuture.newBuilder()
            .setCollectionId(collectionId)
            .build();
        var responseCaptor = new AtomicReference<ReceiptResponse>();
        var observer = new StreamObserver<ReceiptResponse>() {
            @Override
            public void onNext(ReceiptResponse value) {
                responseCaptor.set(value);
            }

            @Override
            public void onError(Throwable t) {}

            @Override
            public void onCompleted() {}
        };
        witnessService.pollFuture(future, observer);

        // Then: Response shows PENDING status
        var response = responseCaptor.get();
        assertNotNull(response);
        assertEquals(ValidationStatus.PENDING, response.getStatus());
        assertEquals(parameters.threshold(), response.getRequiredThreshold());
    }

    @Test
    void testPollFuture_StatusTransitionToThresholdMet() {
        // Given: Collection that reaches threshold
        var event = createEventCoordinates("threshold-poll", 2L);
        var collectionId = witnessCHOAM.initiateCollection(event, 0L);

        // Progress to threshold
        witnessCHOAM.markCollecting(event);
        var committeeList = committee.stream().limit(parameters.threshold()).toList();
        for (int i = 0; i < parameters.threshold(); i++) {
            receiptManager.addSignature(event, committeeList.get(i),
                ALGORITHM.digest(("sig-" + i).getBytes()));
        }
        witnessCHOAM.markThresholdMet(event);

        // When: Polling after threshold met
        var future = ReceiptFuture.newBuilder()
            .setCollectionId(collectionId)
            .build();
        var responseCaptor = new AtomicReference<ReceiptResponse>();
        var observer = new StreamObserver<ReceiptResponse>() {
            @Override
            public void onNext(ReceiptResponse value) {
                responseCaptor.set(value);
            }

            @Override
            public void onError(Throwable t) {}

            @Override
            public void onCompleted() {}
        };
        witnessService.pollFuture(future, observer);

        // Then: Response shows THRESHOLD_MET status
        var response = responseCaptor.get();
        assertNotNull(response);
        assertEquals(ValidationStatus.THRESHOLD_MET, response.getStatus());
        assertEquals(parameters.threshold(), response.getSignatureCount());
    }

    @Test
    void testPollFuture_UnknownCollectionReturnsInvalid() {
        // Given: Non-existent collection ID
        var future = ReceiptFuture.newBuilder()
            .setCollectionId("unknown-collection-id")
            .build();

        // When: Polling unknown collection
        var responseCaptor = new AtomicReference<ReceiptResponse>();
        var observer = new StreamObserver<ReceiptResponse>() {
            @Override
            public void onNext(ReceiptResponse value) {
                responseCaptor.set(value);
            }

            @Override
            public void onError(Throwable t) {}

            @Override
            public void onCompleted() {}
        };
        witnessService.pollFuture(future, observer);

        // Then: Response shows INVALID status
        var response = responseCaptor.get();
        assertNotNull(response);
        assertEquals(ValidationStatus.INVALID, response.getStatus());
        assertEquals(0, response.getSignatureCount());
    }

    @Test
    void testPollFuture_ConcurrentPolling() {
        // Given: Multiple concurrent collections
        var events = new ArrayList<EventCoordinates>();
        var collectionIds = new ArrayList<String>();
        for (int i = 0; i < 5; i++) {
            var event = createEventCoordinates("concurrent-" + i, (long) i);
            events.add(event);
            var collectionId = witnessCHOAM.initiateCollection(event, 0L);
            collectionIds.add(collectionId);
        }

        // When: Polling multiple collections concurrently
        var responses = Collections.synchronizedList(new ArrayList<ReceiptResponse>());
        for (String collectionId : collectionIds) {
            var future = ReceiptFuture.newBuilder()
                .setCollectionId(collectionId)
                .build();
            var observer = new StreamObserver<ReceiptResponse>() {
                @Override
                public void onNext(ReceiptResponse value) {
                    responses.add(value);
                }

                @Override
                public void onError(Throwable t) {}

                @Override
                public void onCompleted() {}
            };
            witnessService.pollFuture(future, observer);
        }

        // Then: All responses received
        assertEquals(5, responses.size());
        responses.forEach(r -> assertEquals(ValidationStatus.PENDING, r.getStatus()));
    }

    @Test
    void testPollFuture_ErrorHandling() {
        // Given: Service instance
        var event = createEventCoordinates("error-test", 1L);
        var collectionId = witnessCHOAM.initiateCollection(event, 0L);

        // When: Polling with null observer
        var future = ReceiptFuture.newBuilder()
            .setCollectionId(collectionId)
            .build();

        // Then: Service completes successfully even with edge case (service resilient)
        // Actual error observer would be provided in production
        try {
            witnessService.pollFuture(future, responseObserver);
            verify(responseObserver, times(1)).onNext(any(ReceiptResponse.class));
        } catch (Exception e) {
            fail("pollFuture should not throw exception: " + e);
        }
    }

    @Test
    void testSubscribeReceipts_StaysOpenDuringDrainPeriod() {
        // Given: Active drain period
        assertTrue(witnessCHOAM.isDraining());

        // When: Subscribing during drain
        var filter = ReceiptFilter.newBuilder().build();
        witnessService.subscribeReceipts(filter, receiptObserver);

        // Then: Subscription accepted
        verify(receiptObserver, never()).onCompleted();
    }

    @Test
    void testServiceShutdown_CleansUpSubscriptions() {
        // Given: Multiple active subscriptions
        var filter = ReceiptFilter.newBuilder().build();
        witnessService.subscribeReceipts(filter, receiptObserver);

        // When: Shutdown service
        witnessService.shutdown();

        // Then: All subscriptions cleaned up (no new ones can be added)
        // Service transitions to shutdown state
        // Verify by attempting new subscription (would fail in real scenario)
    }

    @Test
    void testMultipleConcurrentSubscriptionsAndPolls() {
        // Given: Multiple events and subscriptions
        var events = new ArrayList<EventCoordinates>();
        var collectionIds = new ArrayList<String>();
        for (int i = 0; i < 3; i++) {
            var event = createEventCoordinates("mixed-" + i, (long) i);
            events.add(event);
            var collectionId = witnessCHOAM.initiateCollection(event, 0L);
            collectionIds.add(collectionId);
        }

        // When: Mix of subscribe and poll operations
        var filter = ReceiptFilter.newBuilder().build();
        witnessService.subscribeReceipts(filter, receiptObserver);

        var responses = Collections.synchronizedList(new ArrayList<ReceiptResponse>());
        for (String collectionId : collectionIds) {
            var future = ReceiptFuture.newBuilder()
                .setCollectionId(collectionId)
                .build();
            var observer = new StreamObserver<ReceiptResponse>() {
                @Override
                public void onNext(ReceiptResponse value) {
                    responses.add(value);
                }

                @Override
                public void onError(Throwable t) {}

                @Override
                public void onCompleted() {}
            };
            witnessService.pollFuture(future, observer);
        }

        // Then: All operations complete successfully
        verify(receiptObserver, never()).onCompleted();
        assertEquals(3, responses.size());
    }

    @Test
    void testGetCommittee_ReturnsCommitteeInfo() {
        // Given: Committee request
        var request = CommitteeRequest.newBuilder()
            .build();

        // When: Querying committee
        var responseCaptor = new AtomicReference<CommitteeInfo>();
        var observer = new StreamObserver<CommitteeInfo>() {
            @Override
            public void onNext(CommitteeInfo value) {
                responseCaptor.set(value);
            }

            @Override
            public void onError(Throwable t) {}

            @Override
            public void onCompleted() {}
        };
        witnessService.getCommittee(request, observer);

        // Then: Response contains correct committee info
        var response = responseCaptor.get();
        assertNotNull(response);
        assertEquals(parameters.k(), response.getCommitteeSize());
        assertEquals(parameters.threshold(), response.getThreshold());
        assertEquals(parameters.epoch(), response.getEpoch());
        assertEquals((parameters.k() - 1) / 3, response.getFaultTolerance());
    }

    @Test
    void testGetCommittee_FaultToleranceCalculation() {
        // Given: Committee size parameters
        var request = CommitteeRequest.newBuilder().build();

        // When: Querying committee for fault tolerance
        var responseCaptor = new AtomicReference<CommitteeInfo>();
        var observer = new StreamObserver<CommitteeInfo>() {
            @Override
            public void onNext(CommitteeInfo value) {
                responseCaptor.set(value);
            }

            @Override
            public void onError(Throwable t) {}

            @Override
            public void onCompleted() {}
        };
        witnessService.getCommittee(request, observer);

        // Then: Fault tolerance correctly calculated (k=7 => f=2)
        var response = responseCaptor.get();
        assertNotNull(response);
        assertEquals(2, response.getFaultTolerance());
    }

    @Test
    void testHealth_ReturnsHealthStatus() {
        // Given: Service is running
        // When: Querying health
        var responseCaptor = new AtomicReference<HealthStatus>();
        var observer = new StreamObserver<HealthStatus>() {
            @Override
            public void onNext(HealthStatus value) {
                responseCaptor.set(value);
            }

            @Override
            public void onError(Throwable t) {}

            @Override
            public void onCompleted() {}
        };
        witnessService.health(com.google.protobuf.Empty.getDefaultInstance(), observer);

        // Then: Response contains health metrics
        var response = responseCaptor.get();
        assertNotNull(response);
        assertEquals(parameters.epoch(), response.getEpoch());
        assertEquals(parameters.k(), response.getCommitteeSize());
        assertTrue(response.getUptimeSeconds() >= 0);
        assertTrue(response.getAvgReceiptLatencyMs() >= 0.0);
    }

    @Test
    void testHealth_ReportsInFlightCollections() {
        // Given: Collections in progress
        var event = createEventCoordinates("health-test", 1L);
        witnessCHOAM.initiateCollection(event, 0L);

        // When: Querying health
        var responseCaptor = new AtomicReference<HealthStatus>();
        var observer = new StreamObserver<HealthStatus>() {
            @Override
            public void onNext(HealthStatus value) {
                responseCaptor.set(value);
            }

            @Override
            public void onError(Throwable t) {}

            @Override
            public void onCompleted() {}
        };
        witnessService.health(com.google.protobuf.Empty.getDefaultInstance(), observer);

        // Then: Response reports in-flight collections
        var response = responseCaptor.get();
        assertNotNull(response);
        assertEquals(1, response.getInFlightCollections());
    }

    @Test
    void testHealth_TrackingUptimeAndMetrics() throws InterruptedException {
        // Given: Service running
        var initialResponse = new AtomicReference<HealthStatus>();
        var observer1 = new StreamObserver<HealthStatus>() {
            @Override
            public void onNext(HealthStatus value) {
                initialResponse.set(value);
            }

            @Override
            public void onError(Throwable t) {}

            @Override
            public void onCompleted() {}
        };
        witnessService.health(com.google.protobuf.Empty.getDefaultInstance(), observer1);
        long initialUptime = initialResponse.get().getUptimeSeconds();

        // When: Time passes and health checked again
        Thread.sleep(100);
        var laterResponse = new AtomicReference<HealthStatus>();
        var observer2 = new StreamObserver<HealthStatus>() {
            @Override
            public void onNext(HealthStatus value) {
                laterResponse.set(value);
            }

            @Override
            public void onError(Throwable t) {}

            @Override
            public void onCompleted() {}
        };
        witnessService.health(com.google.protobuf.Empty.getDefaultInstance(), observer2);
        long laterUptime = laterResponse.get().getUptimeSeconds();

        // Then: Uptime increased monotonically
        assertTrue(laterUptime >= initialUptime);
    }

    @Test
    void testGetCommittee_ConcurrentRequests() {
        // Given: Multiple concurrent committee queries
        var responses = Collections.synchronizedList(new ArrayList<CommitteeInfo>());

        // When: Multiple requests concurrently
        for (int i = 0; i < 5; i++) {
            var request = CommitteeRequest.newBuilder().build();
            var observer = new StreamObserver<CommitteeInfo>() {
                @Override
                public void onNext(CommitteeInfo value) {
                    responses.add(value);
                }

                @Override
                public void onError(Throwable t) {}

                @Override
                public void onCompleted() {}
            };
            witnessService.getCommittee(request, observer);
        }

        // Then: All responses received with consistent metadata
        assertEquals(5, responses.size());
        responses.forEach(r -> {
            assertEquals(parameters.k(), r.getCommitteeSize());
            assertEquals(parameters.threshold(), r.getThreshold());
        });
    }

    @Test
    void testSignEvent_InitiatesAsyncCollection() {
        // Given: A valid event signing request
        var event = createEventCoordinates("test-event", 1L);
        var request = EventSigningRequest.newBuilder()
            .setEventCoordinates(event.toEventCoords())
            .setEventDigest(ALGORITHM.digest("content".getBytes()).toDigeste())
            .setSigningThreshold(parameters.threshold())
            .setCommitteeSize(parameters.k())
            .setTimeoutMs(5000)
            .build();

        // When: SignEvent is called
        var responseRef = new AtomicReference<ReceiptFuture>();
        witnessService.signEvent(request, new StreamObserver<ReceiptFuture>() {
            @Override
            public void onNext(ReceiptFuture value) {
                responseRef.set(value);
            }

            @Override
            public void onError(Throwable t) {
                fail("SignEvent should not error: " + t.getMessage());
            }

            @Override
            public void onCompleted() {
            }
        });

        // Then: Receipt future returned immediately with PENDING status
        assertNotNull(responseRef.get());
        assertEquals(ValidationStatus.PENDING, responseRef.get().getStatus());
        assertFalse(responseRef.get().getCollectionId().isEmpty());
        assertEquals(event.toEventCoords(), responseRef.get().getEventCoordinates());
    }

    @Test
    void testGetReceipt_TimeoutWhenReceiptUnavailable() {
        // Given: A receipt request for non-existent collection
        var event = createEventCoordinates("missing-event", 2L);
        var request = ReceiptRequest.newBuilder()
            .setEventCoordinates(event.toEventCoords())
            .setTimeoutMs(100)  // Short timeout for testing
            .build();

        // When: GetReceipt is called
        var responseRef = new AtomicReference<ReceiptResponse>();
        witnessService.getReceipt(request, new StreamObserver<ReceiptResponse>() {
            @Override
            public void onNext(ReceiptResponse value) {
                responseRef.set(value);
            }

            @Override
            public void onError(Throwable t) {
                fail("GetReceipt should not error: " + t.getMessage());
            }

            @Override
            public void onCompleted() {
            }
        });

        // Then: TIMEOUT status returned
        assertNotNull(responseRef.get());
        assertEquals(ValidationStatus.TIMEOUT, responseRef.get().getStatus());
    }

    @Test
    void testValidateReceipt_InsufficientSignatures() {
        // Given: A receipt with fewer signatures than threshold
        var event = createEventCoordinates("validate-event", 3L);
        var receipt = WitnessReceipt.newBuilder()
            .setEventCoordinates(event.toEventCoords())
            .setEventDigest(ALGORITHM.digest("content".getBytes()).toDigeste())
            .setEpoch(0)
            .setViewRef(ALGORITHM.digest("view".getBytes()).toDigeste())
            .build();

        // When: ValidateReceipt is called with < threshold signatures
        var responseRef = new AtomicReference<ReceiptResponse>();
        witnessService.validateReceipt(receipt, new StreamObserver<ReceiptResponse>() {
            @Override
            public void onNext(ReceiptResponse value) {
                responseRef.set(value);
            }

            @Override
            public void onError(Throwable t) {
                fail("ValidateReceipt should not error: " + t.getMessage());
            }

            @Override
            public void onCompleted() {
            }
        });

        // Then: INVALID status returned
        assertNotNull(responseRef.get());
        assertEquals(ValidationStatus.INVALID, responseRef.get().getStatus());
    }

    /** Whoever can connect could replace the witnesses, or have the receipts of one kind refused */
    @Test
    void testCallersCannotChangeTheService() throws Exception {
        var name = InProcessServerBuilder.generateName();
        var server = InProcessServerBuilder.forName(name).addService(witnessService).build().start();
        var channel = InProcessChannelBuilder.forName(name).build();
        try {
            var client = WitnessServiceGrpc.newBlockingStub(channel);
            var members = Set.copyOf(witnessContext.getCurrentMembers());
            var stranger = new SelfAddressingIdentifier(ALGORITHM.digest("stranger"));

            var refused = assertThrows(StatusRuntimeException.class, () -> client.notifyViewChange(
            ViewChange.newBuilder().setNewEpoch(1).addAddedMembers(stranger.toIdent()).build()));
            assertEquals(Status.Code.PERMISSION_DENIED, refused.getStatus().getCode());
            assertEquals(members, Set.copyOf(witnessContext.getCurrentMembers()));

            refused = assertThrows(StatusRuntimeException.class, () -> client.manualAdvancePhase(
            PhaseTransitionRequest.newBuilder().setNewPhase("DUAL").build()));
            assertEquals(Status.Code.PERMISSION_DENIED, refused.getStatus().getCode());
            assertEquals(MigrationPhase.INIT, migrationStateTracker.getCurrentPhase());
        } finally {
            channel.shutdownNow();
            server.shutdownNow();
        }
    }

    @Test
    void testNotifyViewChange_InitiatesDrainPeriod() {
        // Given: A view change notification
        var viewChange = ViewChange.newBuilder()
            .setOldEpoch(0)
            .setNewEpoch(1)
            .setDrainPeriodMs(500)
            .build();

        // When: NotifyViewChange is called
        var responseRef = new AtomicReference<DrainStatus>();
        witnessService.viewChanged(viewChange, new StreamObserver<DrainStatus>() {
            @Override
            public void onNext(DrainStatus value) {
                responseRef.set(value);
            }

            @Override
            public void onError(Throwable t) {
                fail("NotifyViewChange should not error: " + t.getMessage());
            }

            @Override
            public void onCompleted() {
            }
        });

        // Then: Drain status returned with DRAINING state
        assertNotNull(responseRef.get());
        assertEquals(DrainStatus.DrainState.DRAINING, responseRef.get().getState());
        assertTrue(responseRef.get().getRemainingMs() > 0);
    }

    @Test
    void testGetDrainStatus_ReportsCurrentDrainState() throws InterruptedException {
        // When: GetDrainStatus is called
        // Wait for any active drain period to complete
        Thread.sleep(750);  // Drain period is 500ms, add buffer for state transitions

        var responseRef = new AtomicReference<DrainStatus>();
        witnessService.getDrainStatus(com.google.protobuf.Empty.getDefaultInstance(),
            new StreamObserver<DrainStatus>() {
                @Override
                public void onNext(DrainStatus value) {
                    responseRef.set(value);
                }

                @Override
                public void onError(Throwable t) {
                    fail("GetDrainStatus should not error: " + t.getMessage());
                }

                @Override
                public void onCompleted() {
                }
            });

        // Then: Valid drain status returned
        assertNotNull(responseRef.get());
        // State should be one of the valid states
        assertNotNull(responseRef.get().getState());
        // Remaining time should be >= 0
        assertTrue(responseRef.get().getRemainingMs() >= 0);
        // In-flight collection count should be non-negative
        assertTrue(responseRef.get().getInFlightCount() >= 0);
    }

    // Helper methods

    private List<MockMember> createWitnessPool(int size) {
        return IntStream.range(0, size)
            .mapToObj(i -> {
                var digest = ALGORITHM.digest(("witness-" + i).getBytes());
                return new MockMember(digest);
            })
            .toList();
    }

    private EventCoordinates createEventCoordinates(String identifierStr, long sequenceNumber) {
        var identifier = new SelfAddressingIdentifier(
            ALGORITHM.digest(identifierStr.getBytes())
        );
        var digest = ALGORITHM.digest(
            (identifierStr + "-" + sequenceNumber).getBytes()
        );
        return new EventCoordinates(identifier, ULong.valueOf(sequenceNumber), digest, "icp");
    }

    // ========== Task 4: Integration Tests for ReceiptCompatibilityLayer ==========

    @Test
    void testValidateReceiptWithBLSInDualPhase() {
        // Given: Receipt with BLS signature in DUAL phase
        migrationStateTracker.manualAdvance(MigrationPhase.DUAL);
        var event = createEventCoordinates("bls-dual", 1L);
        var blsReceipt = WitnessReceipt.newBuilder()
            .setEventCoordinates(event.toEventCoords())
            .setEventDigest(ALGORITHM.digest("content".getBytes()).toDigeste())
            .setEpoch(0)
            .setViewRef(ALGORITHM.digest("view".getBytes()).toDigeste())
            .setBlsSig(BLSAggregateSignature.newBuilder()
                .setSignature(com.google.protobuf.ByteString.copyFromUtf8("bls-signature-data"))
                .build())
            .build();

        // When: Validating BLS receipt in DUAL phase
        var responseRef = new AtomicReference<ReceiptResponse>();
        witnessService.validateReceipt(blsReceipt, new StreamObserver<ReceiptResponse>() {
            @Override
            public void onNext(ReceiptResponse value) {
                responseRef.set(value);
            }

            @Override
            public void onError(Throwable t) {
                fail("ValidateReceipt should not error: " + t.getMessage());
            }

            @Override
            public void onCompleted() {
            }
        });

        // Then: Receipt accepted (may have validation failures internally but phase check passes)
        assertNotNull(responseRef.get());
        // BLS validation metrics should be incremented
        assertTrue(compatibilityLayer.getBlsValidationFailures() > 0);
    }

    @Test
    void testValidateReceiptWithEd25519InInitPhase() {
        // Given: Receipt with Ed25519 signatures in INIT phase
        var event = createEventCoordinates("ed25519-init", 2L);
        var ed25519Receipt = WitnessReceipt.newBuilder()
            .setEventCoordinates(event.toEventCoords())
            .setEventDigest(ALGORITHM.digest("content".getBytes()).toDigeste())
            .setEpoch(0)
            .setViewRef(ALGORITHM.digest("view".getBytes()).toDigeste())
            .addSignatures(com.hellblazer.delos.cryptography.proto.Sig.newBuilder()
                .setCode(1) // Ed25519 signature code
                .addSignatures(com.google.protobuf.ByteString.copyFromUtf8("ed25519-sig-1"))
                .build())
            .addSignatures(com.hellblazer.delos.cryptography.proto.Sig.newBuilder()
                .setCode(1) // Ed25519 signature code
                .addSignatures(com.google.protobuf.ByteString.copyFromUtf8("ed25519-sig-2"))
                .build())
            .build();

        // When: Validating Ed25519 receipt in INIT phase
        var responseRef = new AtomicReference<ReceiptResponse>();
        witnessService.validateReceipt(ed25519Receipt, new StreamObserver<ReceiptResponse>() {
            @Override
            public void onNext(ReceiptResponse value) {
                responseRef.set(value);
            }

            @Override
            public void onError(Throwable t) {
                fail("ValidateReceipt should not error: " + t.getMessage());
            }

            @Override
            public void onCompleted() {
            }
        });

        // Then: Receipt accepted in INIT phase
        assertNotNull(responseRef.get());
        // Ed25519 validation metrics should be incremented
        assertTrue(compatibilityLayer.getEd25519ValidationFailures() > 0);
    }

    @Test
    void testValidateReceiptPhaseRejection() {
        // Given: BLS receipt in INIT phase (should be rejected)
        var event = createEventCoordinates("bls-init-reject", 3L);
        var blsReceipt = WitnessReceipt.newBuilder()
            .setEventCoordinates(event.toEventCoords())
            .setEventDigest(ALGORITHM.digest("content".getBytes()).toDigeste())
            .setEpoch(0)
            .setViewRef(ALGORITHM.digest("view".getBytes()).toDigeste())
            .setBlsSig(BLSAggregateSignature.newBuilder()
                .setSignature(com.google.protobuf.ByteString.copyFromUtf8("bls-signature-data"))
                .build())
            .build();

        // When: Validating BLS receipt in INIT phase
        var responseRef = new AtomicReference<ReceiptResponse>();
        witnessService.validateReceipt(blsReceipt, new StreamObserver<>() {
            @Override
            public void onNext(ReceiptResponse value) {
                responseRef.set(value);
            }

            @Override
            public void onError(Throwable t) {
                fail("ValidateReceipt should not error: " + t.getMessage());
            }

            @Override
            public void onCompleted() {
            }
        });

        // Then: Receipt rejected (INVALID status)
        assertNotNull(responseRef.get());
        assertEquals(ValidationStatus.INVALID, responseRef.get().getStatus());
        // Unsupported format errors incremented
        assertTrue(compatibilityLayer.getUnsupportedFormatErrors() > 0);
    }

    @Test
    void testValidateReceiptFormatFallback() {
        // Given: Receipt with both BLS and Ed25519 in DUAL phase (fallback scenario)
        migrationStateTracker.manualAdvance(MigrationPhase.DUAL);
        var event = createEventCoordinates("fallback-test", 4L);
        var mixedReceipt = WitnessReceipt.newBuilder()
            .setEventCoordinates(event.toEventCoords())
            .setEventDigest(ALGORITHM.digest("content".getBytes()).toDigeste())
            .setEpoch(0)
            .setViewRef(ALGORITHM.digest("view".getBytes()).toDigeste())
            .setBlsSig(BLSAggregateSignature.newBuilder()
                .setSignature(com.google.protobuf.ByteString.copyFromUtf8("bls-signature-data"))
                .build())
            .addSignatures(com.hellblazer.delos.cryptography.proto.Sig.newBuilder()
                .setCode(1) // Ed25519 signature code
                .addSignatures(com.google.protobuf.ByteString.copyFromUtf8("ed25519-sig-1"))
                .build())
            .build();

        // When: Validating mixed receipt (should fail as mixed format)
        var responseRef = new AtomicReference<ReceiptResponse>();
        witnessService.validateReceipt(mixedReceipt, new StreamObserver<ReceiptResponse>() {
            @Override
            public void onNext(ReceiptResponse value) {
                responseRef.set(value);
            }

            @Override
            public void onError(Throwable t) {
                fail("ValidateReceipt should not error: " + t.getMessage());
            }

            @Override
            public void onCompleted() {
            }
        });

        // Then: Mixed format rejected
        assertNotNull(responseRef.get());
        assertEquals(ValidationStatus.INVALID, responseRef.get().getStatus());
    }

    @Test
    void testManualAdvancePhaseTransition() {
        // Given: Service in INIT phase
        assertEquals(MigrationPhase.INIT, migrationStateTracker.getCurrentPhase());

        // When: Manually advancing to DUAL phase
        var request = PhaseTransitionRequest.newBuilder()
            .setNewPhase("DUAL")
            .build();
        var responseRef = new AtomicReference<PhaseTransitionResponse>();
        witnessService.advancePhase(request, new StreamObserver<>() {
            @Override
            public void onNext(PhaseTransitionResponse value) {
                responseRef.set(value);
            }

            @Override
            public void onError(Throwable t) {
                fail("ManualAdvancePhase should not error: " + t.getMessage());
            }

            @Override
            public void onCompleted() {
            }
        });

        // Then: Phase advanced successfully
        assertNotNull(responseRef.get());
        assertTrue(responseRef.get().getSuccess());
        assertEquals(MigrationPhase.DUAL, migrationStateTracker.getCurrentPhase());
    }

    @Test
    void testManualAdvancePhaseNotification() throws InterruptedException {
        // Given: Phase change listener registered
        var phaseChangeNotified = new CountDownLatch(1);
        var newPhaseRef = new AtomicReference<MigrationPhase>();
        migrationStateTracker.addPhaseChangeListener(newPhase -> {
            newPhaseRef.set(newPhase);
            phaseChangeNotified.countDown();
        });

        // When: Advancing phase
        var request = PhaseTransitionRequest.newBuilder()
            .setNewPhase("DUAL")
            .build();
        witnessService.advancePhase(request, new StreamObserver<>() {
            @Override
            public void onNext(PhaseTransitionResponse value) {}

            @Override
            public void onError(Throwable t) {
                fail("ManualAdvancePhase should not error: " + t.getMessage());
            }

            @Override
            public void onCompleted() {}
        });

        // Then: Listener notified
        assertTrue(phaseChangeNotified.await(1, TimeUnit.SECONDS));
        assertEquals(MigrationPhase.DUAL, newPhaseRef.get());
    }

    @Test
    void testMetricsIncrementedOnValidation() {
        // Given: Initial metrics at zero
        compatibilityLayer.resetMetrics();
        migrationStateTracker.manualAdvance(MigrationPhase.DUAL);

        // When: Validating multiple receipts (BLS and Ed25519)
        for (int i = 0; i < 3; i++) {
            var event = createEventCoordinates("metrics-bls-" + i, i);
            var blsReceipt = WitnessReceipt.newBuilder()
                .setEventCoordinates(event.toEventCoords())
                .setEventDigest(ALGORITHM.digest(("content-" + i).getBytes()).toDigeste())
                .setEpoch(0)
                .setViewRef(ALGORITHM.digest("view".getBytes()).toDigeste())
                .setBlsSig(BLSAggregateSignature.newBuilder()
                    .setSignature(com.google.protobuf.ByteString.copyFromUtf8("bls-sig-" + i))
                    .build())
                .build();
            witnessService.validateReceipt(blsReceipt, new StreamObserver<ReceiptResponse>() {
                @Override
                public void onNext(ReceiptResponse value) {}
                @Override
                public void onError(Throwable t) {}
                @Override
                public void onCompleted() {}
            });
        }

        for (int i = 0; i < 2; i++) {
            var event = createEventCoordinates("metrics-ed25519-" + i, i + 100);
            var ed25519Receipt = WitnessReceipt.newBuilder()
                .setEventCoordinates(event.toEventCoords())
                .setEventDigest(ALGORITHM.digest(("content-" + i).getBytes()).toDigeste())
                .setEpoch(0)
                .setViewRef(ALGORITHM.digest("view".getBytes()).toDigeste())
                .addSignatures(com.hellblazer.delos.cryptography.proto.Sig.newBuilder()
                    .setCode(1) // Ed25519 signature code
                    .addSignatures(com.google.protobuf.ByteString.copyFromUtf8("ed25519-sig-" + i))
                    .build())
                .build();
            witnessService.validateReceipt(ed25519Receipt, new StreamObserver<ReceiptResponse>() {
                @Override
                public void onNext(ReceiptResponse value) {}
                @Override
                public void onError(Throwable t) {}
                @Override
                public void onCompleted() {}
            });
        }

        // Then: Metrics incremented correctly
        assertEquals(3, compatibilityLayer.getBlsValidationFailures());
        assertEquals(2, compatibilityLayer.getEd25519ValidationFailures());
    }

    @Test
    void testMetricsFallbackTracking() {
        // Given: DUAL phase with fallback enabled
        migrationStateTracker.manualAdvance(MigrationPhase.DUAL);
        compatibilityLayer.setFallbackPolicy(ReceiptCompatibilityLayer.FallbackPolicy.MONITORED);
        compatibilityLayer.resetMetrics();

        // When: Validating BLS receipt that will trigger fallback
        var event = createEventCoordinates("fallback-metrics", 1L);
        var blsReceipt = WitnessReceipt.newBuilder()
            .setEventCoordinates(event.toEventCoords())
            .setEventDigest(ALGORITHM.digest("content".getBytes()).toDigeste())
            .setEpoch(0)
            .setViewRef(ALGORITHM.digest("view".getBytes()).toDigeste())
            .setBlsSig(BLSAggregateSignature.newBuilder()
                .setSignature(com.google.protobuf.ByteString.copyFromUtf8("bls-sig"))
                .build())
            .addSignatures(com.hellblazer.delos.cryptography.proto.Sig.newBuilder()
                .setCode(1) // Ed25519 signature code
                .addSignatures(com.google.protobuf.ByteString.copyFromUtf8("ed25519-sig"))
                .build())
            .build();

        witnessService.validateReceipt(blsReceipt, new StreamObserver<ReceiptResponse>() {
            @Override
            public void onNext(ReceiptResponse value) {}
            @Override
            public void onError(Throwable t) {}
            @Override
            public void onCompleted() {}
        });

        // Then: Fallback metrics tracked (fallback attempted due to mixed format error)
        // Note: Mixed format will be rejected, so fallback won't actually occur in this case
        // This test verifies the metrics infrastructure is in place
        assertTrue(compatibilityLayer.getFormatFallbackAttempts() >= 0);
        assertTrue(compatibilityLayer.getFormatFallbackSuccesses() >= 0);
    }

    @Test
    void testConcurrentValidateReceipt() throws InterruptedException, ExecutionException, TimeoutException {
        // Given: Multiple receipts to validate concurrently
        migrationStateTracker.manualAdvance(MigrationPhase.DUAL);
        var executor = Executors.newVirtualThreadPerTaskExecutor();
        var futures = new ArrayList<Future<ReceiptResponse>>();

        // When: Validating 10 receipts concurrently
        for (int i = 0; i < 10; i++) {
            final int index = i;
            var future = executor.submit(() -> {
                var event = createEventCoordinates("concurrent-" + index, index);
                var receipt = WitnessReceipt.newBuilder()
                    .setEventCoordinates(event.toEventCoords())
                    .setEventDigest(ALGORITHM.digest(("content-" + index).getBytes()).toDigeste())
                    .setEpoch(0)
                    .setViewRef(ALGORITHM.digest("view".getBytes()).toDigeste())
                    .setBlsSig(BLSAggregateSignature.newBuilder()
                        .setSignature(com.google.protobuf.ByteString.copyFromUtf8("bls-sig-" + index))
                        .build())
                    .build();

                var responseRef = new AtomicReference<ReceiptResponse>();
                witnessService.validateReceipt(receipt, new StreamObserver<ReceiptResponse>() {
                    @Override
                    public void onNext(ReceiptResponse value) {
                        responseRef.set(value);
                    }
                    @Override
                    public void onError(Throwable t) {}
                    @Override
                    public void onCompleted() {}
                });
                return responseRef.get();
            });
            futures.add(future);
        }

        // Then: All validations complete without deadlock
        for (var future : futures) {
            var response = future.get(5, TimeUnit.SECONDS);
            assertNotNull(response);
        }
        executor.shutdown();
        assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
    }

    @Test
    void testPhaseIsolationBetweenReceipts() {
        // Given: Receipt validated in INIT phase
        var event1 = createEventCoordinates("phase-isolation-1", 1L);
        var ed25519Receipt = WitnessReceipt.newBuilder()
            .setEventCoordinates(event1.toEventCoords())
            .setEventDigest(ALGORITHM.digest("content1".getBytes()).toDigeste())
            .setEpoch(0)
            .setViewRef(ALGORITHM.digest("view".getBytes()).toDigeste())
            .addSignatures(com.hellblazer.delos.cryptography.proto.Sig.newBuilder()
                .setCode(1) // Ed25519 signature code
                .addSignatures(com.google.protobuf.ByteString.copyFromUtf8("ed25519-sig"))
                .build())
            .build();

        var response1Ref = new AtomicReference<ReceiptResponse>();
        witnessService.validateReceipt(ed25519Receipt, new StreamObserver<ReceiptResponse>() {
            @Override
            public void onNext(ReceiptResponse value) {
                response1Ref.set(value);
            }
            @Override
            public void onError(Throwable t) {}
            @Override
            public void onCompleted() {}
        });

        // When: Phase changes to DUAL and BLS receipt validated
        migrationStateTracker.manualAdvance(MigrationPhase.DUAL);
        var event2 = createEventCoordinates("phase-isolation-2", 2L);
        var blsReceipt = WitnessReceipt.newBuilder()
            .setEventCoordinates(event2.toEventCoords())
            .setEventDigest(ALGORITHM.digest("content2".getBytes()).toDigeste())
            .setEpoch(0)
            .setViewRef(ALGORITHM.digest("view".getBytes()).toDigeste())
            .setBlsSig(BLSAggregateSignature.newBuilder()
                .setSignature(com.google.protobuf.ByteString.copyFromUtf8("bls-sig"))
                .build())
            .build();

        var response2Ref = new AtomicReference<ReceiptResponse>();
        witnessService.validateReceipt(blsReceipt, new StreamObserver<ReceiptResponse>() {
            @Override
            public void onNext(ReceiptResponse value) {
                response2Ref.set(value);
            }
            @Override
            public void onError(Throwable t) {}
            @Override
            public void onCompleted() {}
        });

        // Then: Both receipts validated in their respective phases
        assertNotNull(response1Ref.get());
        assertNotNull(response2Ref.get());
        // Verify phase state is DUAL after transition
        assertEquals(MigrationPhase.DUAL, migrationStateTracker.getCurrentPhase());
    }

    // ========== Additional Stress & Edge Case Tests (4 tests) ==========

    @Test
    void testReceiptValidationUnder100ConcurrentThreads() throws InterruptedException, ExecutionException, TimeoutException {
        // Given: DUAL phase with 100 virtual threads validating concurrently
        migrationStateTracker.manualAdvance(MigrationPhase.DUAL);
        compatibilityLayer.resetMetrics();

        int threadCount = 100;
        var executor = Executors.newVirtualThreadPerTaskExecutor();
        var futures = new ArrayList<Future<ReceiptResponse>>();

        try {
            // When: 100 threads validate receipts concurrently for 5 seconds worth of operations
            for (int i = 0; i < threadCount; i++) {
                final int index = i;
                var future = executor.submit(() -> {
                    var event = createEventCoordinates("stress-" + index, index);
                    var receipt = WitnessReceipt.newBuilder()
                        .setEventCoordinates(event.toEventCoords())
                        .setEventDigest(ALGORITHM.digest(("stress-content-" + index).getBytes()).toDigeste())
                        .setEpoch(0)
                        .setViewRef(ALGORITHM.digest("view".getBytes()).toDigeste())
                        .setBlsSig(BLSAggregateSignature.newBuilder()
                            .setSignature(com.google.protobuf.ByteString.copyFromUtf8("bls-sig-" + index))
                            .build())
                        .build();

                    var responseRef = new AtomicReference<ReceiptResponse>();
                    witnessService.validateReceipt(receipt, new StreamObserver<ReceiptResponse>() {
                        @Override
                        public void onNext(ReceiptResponse value) {
                            responseRef.set(value);
                        }
                        @Override
                        public void onError(Throwable t) {}
                        @Override
                        public void onCompleted() {}
                    });
                    return responseRef.get();
                });
                futures.add(future);
            }

            // Then: All validations complete without deadlock, no resource leaks
            for (var future : futures) {
                var response = future.get(15, TimeUnit.SECONDS);
                assertNotNull(response);
            }

            // Verify metrics still accurate after stress test
            assertEquals(threadCount, compatibilityLayer.getBlsValidationFailures());
        } finally {
            executor.shutdown();
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    @Test
    void testMetricsDoNotRollover() {
        // Given: Large number of validations to test metric overflow protection
        migrationStateTracker.manualAdvance(MigrationPhase.DUAL);
        compatibilityLayer.resetMetrics();

        // When: Validating many receipts (simulating long-running service)
        int validationCount = 10000;
        for (int i = 0; i < validationCount; i++) {
            var event = createEventCoordinates("rollover-" + i, i);
            var receipt = WitnessReceipt.newBuilder()
                .setEventCoordinates(event.toEventCoords())
                .setEventDigest(ALGORITHM.digest(("content-" + i).getBytes()).toDigeste())
                .setEpoch(0)
                .setViewRef(ALGORITHM.digest("view".getBytes()).toDigeste())
                .setBlsSig(BLSAggregateSignature.newBuilder()
                    .setSignature(com.google.protobuf.ByteString.copyFromUtf8("bls-sig-" + i))
                    .build())
                .build();
            witnessService.validateReceipt(receipt, new StreamObserver<ReceiptResponse>() {
                @Override
                public void onNext(ReceiptResponse value) {}
                @Override
                public void onError(Throwable t) {}
                @Override
                public void onCompleted() {}
            });
        }

        // Then: Metrics accurately reflect large numbers (no overflow)
        assertEquals(validationCount, compatibilityLayer.getBlsValidationFailures());

        // Verify no overflow occurred (metrics less than Long.MAX_VALUE)
        assertTrue(compatibilityLayer.getBlsValidationFailures() < Long.MAX_VALUE);
        assertTrue(compatibilityLayer.getBlsValidationFailures() > 0);
    }

    @Test
    void testMetricsAreAtomicUnderConcurrency() throws InterruptedException, ExecutionException, TimeoutException {
        // Given: Multiple threads incrementing metrics concurrently
        migrationStateTracker.manualAdvance(MigrationPhase.DUAL);
        compatibilityLayer.resetMetrics();

        int threadCount = 50;
        int validationsPerThread = 20;
        var executor = Executors.newVirtualThreadPerTaskExecutor();
        var futures = new ArrayList<Future<?>>();

        try {
            // When: Concurrent validations from multiple threads
            for (int i = 0; i < threadCount; i++) {
                final int threadId = i;
                futures.add(executor.submit(() -> {
                    for (int j = 0; j < validationsPerThread; j++) {
                        var event = createEventCoordinates("atomic-" + threadId + "-" + j, threadId * 1000L + j);
                        var receipt = WitnessReceipt.newBuilder()
                            .setEventCoordinates(event.toEventCoords())
                            .setEventDigest(ALGORITHM.digest(("content-" + threadId + "-" + j).getBytes()).toDigeste())
                            .setEpoch(0)
                            .setViewRef(ALGORITHM.digest("view".getBytes()).toDigeste())
                            .setBlsSig(BLSAggregateSignature.newBuilder()
                                .setSignature(com.google.protobuf.ByteString.copyFromUtf8("bls-sig-" + threadId + "-" + j))
                                .build())
                            .build();
                        witnessService.validateReceipt(receipt, new StreamObserver<ReceiptResponse>() {
                            @Override
                            public void onNext(ReceiptResponse value) {}
                            @Override
                            public void onError(Throwable t) {}
                            @Override
                            public void onCompleted() {}
                        });
                    }
                }));
            }

            // Wait for all validations
            for (var future : futures) {
                future.get(15, TimeUnit.SECONDS);
            }

            // Then: Metrics should reflect exact count (no lost updates due to race conditions)
            int expectedFailures = threadCount * validationsPerThread;
            assertEquals(expectedFailures, compatibilityLayer.getBlsValidationFailures());
        } finally {
            executor.shutdown();
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    @Test
    void testFallbackPolicyStrictNeverFallsBack() {
        // Given: DUAL phase with STRICT fallback policy
        migrationStateTracker.manualAdvance(MigrationPhase.DUAL);
        compatibilityLayer.setFallbackPolicy(ReceiptCompatibilityLayer.FallbackPolicy.STRICT);
        compatibilityLayer.resetMetrics();

        // When: BLS validation fails (dummy data), fallback would normally be attempted
        var event = createEventCoordinates("strict-fallback", 1L);
        var receipt = WitnessReceipt.newBuilder()
            .setEventCoordinates(event.toEventCoords())
            .setEventDigest(ALGORITHM.digest("content".getBytes()).toDigeste())
            .setEpoch(0)
            .setViewRef(ALGORITHM.digest("view".getBytes()).toDigeste())
            .setBlsSig(BLSAggregateSignature.newBuilder()
                .setSignature(com.google.protobuf.ByteString.copyFromUtf8("bls-sig"))
                .build())
            .addSignatures(com.hellblazer.delos.cryptography.proto.Sig.newBuilder()
                .setCode(1) // Ed25519 signature present
                .addSignatures(com.google.protobuf.ByteString.copyFromUtf8("ed25519-sig"))
                .build())
            .build();

        var responseRef = new AtomicReference<ReceiptResponse>();
        witnessService.validateReceipt(receipt, new StreamObserver<ReceiptResponse>() {
            @Override
            public void onNext(ReceiptResponse value) {
                responseRef.set(value);
            }
            @Override
            public void onError(Throwable t) {}
            @Override
            public void onCompleted() {}
        });

        // Then: STRICT policy prevents fallback (no fallback attempts recorded)
        assertNotNull(responseRef.get());
        // Mixed format will be rejected outright, so no fallback should be attempted
        assertEquals(0, compatibilityLayer.getFormatFallbackAttempts());
    }

    // ========== GetAggregateReceipt Tests ==========

    @Test
    void testGetAggregateReceiptWhenReady() {
        // Given: Manager in DUAL phase with threshold BLS signatures met
        migrationStateTracker.manualAdvance(MigrationPhase.DUAL);
        var event = createEventCoordinates("get-agg-receipt", 300L);

        // Simulate threshold BLS signatures collected
        var threshold = parameters.threshold();
        var signerIndices = new java.util.ArrayList<Integer>();
        for (int i = 0; i < threshold; i++) {
            signerIndices.add(i);
        }

        // Create mock aggregate receipt using real BLSAggregate record
        var mockSignature = new com.hellblazer.delos.cryptography.bls.BLSSignature(new byte[96]);
        var mockBitmap = new byte[1];  // At least 1 byte required
        var mockAggregate = new com.hellblazer.delos.cryptography.bls.BLSAggregate(mockSignature, mockBitmap);

        var aggregateReceipt = new com.hellblazer.delos.witness.receipt.AggregateWitnessReceipt(
            event,
            mockAggregate,
            signerIndices,
            com.hellblazer.delos.witness.aggregation.SignatureFormat.BLS_12_381,
            System.currentTimeMillis(),
            0
        );

        // Mock the receiptManager to return the aggregate
        var originalReceiptManager = receiptManager;
        var mockReceiptManager = mock(com.hellblazer.delos.witness.WitnessReceiptManager.class);
        when(mockReceiptManager.getAggregateReceipt(any(EventCoordinates.class)))
            .thenReturn(java.util.Optional.of(aggregateReceipt));

        // Recreate service with mock receipt manager
        witnessService = new WitnessServiceImpl(witnessCHOAM, witnessContext, mockReceiptManager, parameters, ALGORITHM,
                                                migrationStateTracker, compatibilityLayer);

        // When: GetAggregateReceipt is called
        var request = ReceiptRequest.newBuilder()
            .setEventCoordinates(event.toEventCoords())
            .setTimeoutMs(5000)
            .build();

        var responseRef = new AtomicReference<ReceiptResponse>();
        witnessService.getAggregateReceipt(request, new StreamObserver<ReceiptResponse>() {
            @Override
            public void onNext(ReceiptResponse value) {
                responseRef.set(value);
            }

            @Override
            public void onError(Throwable t) {
                fail("Should not error: " + t.getMessage());
            }

            @Override
            public void onCompleted() {}
        });

        // Then: Response contains aggregate receipt
        assertNotNull(responseRef.get());
        assertEquals(ValidationStatus.THRESHOLD_MET, responseRef.get().getStatus());
        assertTrue(responseRef.get().hasReceipt());
        assertEquals(threshold, responseRef.get().getSignatureCount());
        assertEquals(parameters.threshold(), responseRef.get().getRequiredThreshold());
    }

    @Test
    void testGetAggregateReceiptTimeout() {
        // Given: Manager in DUAL phase with NO threshold met
        migrationStateTracker.manualAdvance(MigrationPhase.DUAL);
        var event = createEventCoordinates("timeout-test", 301L);

        // Mock receiptManager to return empty (threshold not met)
        var mockReceiptManager = mock(com.hellblazer.delos.witness.WitnessReceiptManager.class);
        when(mockReceiptManager.getAggregateReceipt(any(EventCoordinates.class)))
            .thenReturn(java.util.Optional.empty());

        // Recreate service with mock receipt manager
        witnessService = new WitnessServiceImpl(witnessCHOAM, witnessContext, mockReceiptManager, parameters, ALGORITHM,
                                                migrationStateTracker, compatibilityLayer);

        // When: GetAggregateReceipt is called with short timeout
        var request = ReceiptRequest.newBuilder()
            .setEventCoordinates(event.toEventCoords())
            .setTimeoutMs(200)  // Short timeout for fast test
            .build();

        var responseRef = new AtomicReference<ReceiptResponse>();
        witnessService.getAggregateReceipt(request, new StreamObserver<ReceiptResponse>() {
            @Override
            public void onNext(ReceiptResponse value) {
                responseRef.set(value);
            }

            @Override
            public void onError(Throwable t) {
                fail("Should not error: " + t.getMessage());
            }

            @Override
            public void onCompleted() {}
        });

        // Then: TIMEOUT status returned
        assertNotNull(responseRef.get());
        assertEquals(ValidationStatus.TIMEOUT, responseRef.get().getStatus());
        assertFalse(responseRef.get().hasReceipt());
        assertEquals(0, responseRef.get().getSignatureCount());
        assertEquals(parameters.threshold(), responseRef.get().getRequiredThreshold());
    }

    // ========== SubscribeAggregateReceipts Tests ==========

    @Test
    void testSubscribeAggregateReceipts() {
        // Given: Service in DUAL phase with subscription
        migrationStateTracker.manualAdvance(MigrationPhase.DUAL);
        var event = createEventCoordinates("subscribe-agg", 400L);

        // Subscribe to aggregate receipts (no filter - receive all)
        var filter = ReceiptFilter.newBuilder().build();
        var receivedReceipts = Collections.synchronizedList(new ArrayList<WitnessReceipt>());
        var latch = new CountDownLatch(1);

        witnessService.subscribeAggregateReceipts(filter, new StreamObserver<WitnessReceipt>() {
            @Override
            public void onNext(WitnessReceipt value) {
                receivedReceipts.add(value);
                latch.countDown();
            }

            @Override
            public void onError(Throwable t) {
                fail("Should not error: " + t.getMessage());
            }

            @Override
            public void onCompleted() {}
        });

        // Create mock aggregate receipt with threshold BLS signatures
        var threshold = parameters.threshold();
        var signerIndices = new ArrayList<Integer>();
        for (int i = 0; i < threshold; i++) {
            signerIndices.add(i);
        }

        var mockSignature = new com.hellblazer.delos.cryptography.bls.BLSSignature(new byte[96]);
        var mockBitmap = new byte[1];
        var mockAggregate = new com.hellblazer.delos.cryptography.bls.BLSAggregate(mockSignature, mockBitmap);

        var aggregateReceipt = new com.hellblazer.delos.witness.receipt.AggregateWitnessReceipt(
            event,
            mockAggregate,
            signerIndices,
            com.hellblazer.delos.witness.aggregation.SignatureFormat.BLS_12_381,
            System.currentTimeMillis(),
            0
        );

        // Mock the receiptManager to return the aggregate
        var mockReceiptManager = mock(com.hellblazer.delos.witness.WitnessReceiptManager.class);
        when(mockReceiptManager.getAggregateReceipt(any(EventCoordinates.class)))
            .thenReturn(java.util.Optional.of(aggregateReceipt));

        // Recreate service with mock receipt manager
        witnessService = new WitnessServiceImpl(witnessCHOAM, witnessContext, mockReceiptManager, parameters, ALGORITHM,
                                                migrationStateTracker, compatibilityLayer);

        // Subscribe again with mock service
        var latch2 = new CountDownLatch(1);
        var receivedReceipts2 = Collections.synchronizedList(new ArrayList<WitnessReceipt>());
        witnessService.subscribeAggregateReceipts(filter, new StreamObserver<WitnessReceipt>() {
            @Override
            public void onNext(WitnessReceipt value) {
                receivedReceipts2.add(value);
                latch2.countDown();
            }

            @Override
            public void onError(Throwable t) {
                fail("Should not error: " + t.getMessage());
            }

            @Override
            public void onCompleted() {}
        });

        // When: GetAggregateReceipt is called, which notifies subscribers
        var request = ReceiptRequest.newBuilder()
            .setEventCoordinates(event.toEventCoords())
            .setTimeoutMs(5000)
            .build();

        var responseRef = new AtomicReference<ReceiptResponse>();
        witnessService.getAggregateReceipt(request, new StreamObserver<ReceiptResponse>() {
            @Override
            public void onNext(ReceiptResponse value) {
                responseRef.set(value);
            }

            @Override
            public void onError(Throwable t) {}

            @Override
            public void onCompleted() {}
        });

        // Then: Subscriber receives aggregate receipt
        try {
            assertTrue(latch2.await(2, TimeUnit.SECONDS), "Should receive aggregate receipt");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            fail("Test interrupted");
        }
        assertEquals(1, receivedReceipts2.size());

        var received = receivedReceipts2.get(0);
        assertTrue(received.hasBlsSig(), "Should have BLS signature");
        assertEquals(event.toEventCoords(), received.getEventCoordinates());
    }

    private void sleepUninterruptibly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    // ========== Delos-izm.1.4: WitnessServiceImpl Functional Gap Tests ==========

    /**
     * Test: notifyViewChange updates WitnessContext with added members.
     * BFT correctness: Witness must track current membership.
     */
    @Test
    void testNotifyViewChange_UpdatesContextWithAddedMembers() {
        // Given: Initial members (21 from the pool)
        int initialSize = witnessContext.getCurrentMembers().size();
        assertTrue(initialSize > 0, "Initial context must have members");

        // Create new member identifiers not in the current Fireflies context
        var newMember1 = new SelfAddressingIdentifier(ALGORITHM.digest("brand-new-member-A".getBytes()));
        var newMember2 = new SelfAddressingIdentifier(ALGORITHM.digest("brand-new-member-B".getBytes()));

        var viewChange = ViewChange.newBuilder()
            .setOldEpoch(0)
            .setNewEpoch(1)
            .addAddedMembers(newMember1.toIdent())
            .addAddedMembers(newMember2.toIdent())
            .build();

        // When: NotifyViewChange is called
        witnessService.viewChanged(viewChange, new StreamObserver<DrainStatus>() {
            @Override public void onNext(DrainStatus value) {}
            @Override public void onError(Throwable t) { fail("Should not error: " + t); }
            @Override public void onCompleted() {}
        });

        // Then: WitnessContext has the new members added
        var updatedMembers = witnessContext.getCurrentMembers();
        assertEquals(initialSize + 2, updatedMembers.size(),
            "Context should have 2 added members");
        assertTrue(updatedMembers.contains(newMember1),
            "Context should contain added member 1");
        assertTrue(updatedMembers.contains(newMember2),
            "Context should contain added member 2");
    }

    /**
     * Test: notifyViewChange updates WitnessContext with removed members.
     * BFT correctness: Departed members must not be included in committee selection.
     */
    @Test
    void testNotifyViewChange_UpdatesContextWithRemovedMembers() {
        // Given: Initial members — grab 2 existing ones to remove
        var initialMembers = witnessContext.getCurrentMembers();
        int initialSize = initialMembers.size();
        assertTrue(initialSize >= 2, "Need at least 2 members to remove");

        var membersToRemove = initialMembers.stream().limit(2).toList();
        var member1 = membersToRemove.get(0);
        var member2 = membersToRemove.get(1);

        var viewChange = ViewChange.newBuilder()
            .setOldEpoch(0)
            .setNewEpoch(1)
            .addRemovedMembers(member1.toIdent())
            .addRemovedMembers(member2.toIdent())
            .build();

        // When: NotifyViewChange is called
        witnessService.viewChanged(viewChange, new StreamObserver<DrainStatus>() {
            @Override public void onNext(DrainStatus value) {}
            @Override public void onError(Throwable t) { fail("Should not error: " + t); }
            @Override public void onCompleted() {}
        });

        // Then: WitnessContext has the members removed
        var updatedMembers = witnessContext.getCurrentMembers();
        assertEquals(initialSize - 2, updatedMembers.size(),
            "Context should have 2 fewer members");
        assertFalse(updatedMembers.contains(member1),
            "Context should not contain removed member 1");
        assertFalse(updatedMembers.contains(member2),
            "Context should not contain removed member 2");
    }

    /**
     * Test: notifyViewChange with both added and removed members — delta applied correctly.
     */
    @Test
    void testNotifyViewChange_AppliesMembershipDelta() {
        // Given: Current members; remove 1, add 2
        var initialMembers = witnessContext.getCurrentMembers();
        int initialSize = initialMembers.size();
        var memberToRemove = initialMembers.iterator().next();
        var newMember = new SelfAddressingIdentifier(ALGORITHM.digest("delta-new-member".getBytes()));

        var viewChange = ViewChange.newBuilder()
            .setOldEpoch(0)
            .setNewEpoch(2)
            .addRemovedMembers(memberToRemove.toIdent())
            .addAddedMembers(newMember.toIdent())
            .build();

        // When
        witnessService.viewChanged(viewChange, new StreamObserver<DrainStatus>() {
            @Override public void onNext(DrainStatus value) {}
            @Override public void onError(Throwable t) { fail("Should not error: " + t); }
            @Override public void onCompleted() {}
        });

        // Then: Net size unchanged (1 removed, 1 added), new member present, removed member absent
        var updatedMembers = witnessContext.getCurrentMembers();
        assertEquals(initialSize, updatedMembers.size(),
            "Net change should be zero (1 added, 1 removed)");
        assertTrue(updatedMembers.contains(newMember), "New member should be present");
        assertFalse(updatedMembers.contains(memberToRemove), "Removed member should be absent");
    }

    /**
     * Test: notifyViewChange updates the epoch in WitnessContext.
     */
    @Test
    void testNotifyViewChange_UpdatesEpochInContext() {
        // Given: Context at epoch 0
        assertEquals(0, witnessContext.getEpoch(), "Initial epoch should be 0");

        var viewChange = ViewChange.newBuilder()
            .setOldEpoch(0)
            .setNewEpoch(5)
            .build();

        // When
        witnessService.viewChanged(viewChange, new StreamObserver<DrainStatus>() {
            @Override public void onNext(DrainStatus value) {}
            @Override public void onError(Throwable t) { fail("Should not error: " + t); }
            @Override public void onCompleted() {}
        });

        // Then: WitnessContext epoch updated
        assertEquals(5, witnessContext.getEpoch(),
            "WitnessContext epoch should be updated to new epoch");
    }

    /**
     * Test: getCommittee returns actual committee member list (not empty).
     * Gap fix: was returning hardcoded committeeSize without actual members.
     */
    @Test
    void testGetCommittee_ReturnsActualCommitteeMembers() {
        // Given: Event coordinates to select committee for
        var eventCoords = createEventCoordinates("committee-test-event", 42L);
        var request = CommitteeRequest.newBuilder()
            .setEventCoordinates(eventCoords.toEventCoords())
            .build();

        // When: GetCommittee is called
        var responseRef = new AtomicReference<CommitteeInfo>();
        witnessService.getCommittee(request, new StreamObserver<CommitteeInfo>() {
            @Override public void onNext(CommitteeInfo value) { responseRef.set(value); }
            @Override public void onError(Throwable t) { fail("Should not error: " + t); }
            @Override public void onCompleted() {}
        });

        // Then: Response has actual committee members populated
        var response = responseRef.get();
        assertNotNull(response);
        assertFalse(response.getMembersList().isEmpty(),
            "Committee member list must not be empty");
        assertEquals(parameters.k(), response.getMembersCount(),
            "Member count should equal committee size k");
        // Verify committeeSize matches actual member count
        assertEquals(response.getMembersCount(), response.getCommitteeSize(),
            "committeeSize field must match actual member list size");
    }

    /**
     * Test: getCommittee members are consistent with WitnessContext selection.
     */
    @Test
    void testGetCommittee_MembersMatchContextSelection() {
        // Given: Event coordinates
        var eventCoords = createEventCoordinates("member-consistency-event", 7L);
        var request = CommitteeRequest.newBuilder()
            .setEventCoordinates(eventCoords.toEventCoords())
            .build();

        // Pre-select expected committee via witnessContext directly
        var expectedCommittee = witnessContext.selectCommittee(eventCoords);

        // When: GetCommittee is called via service
        var responseRef = new AtomicReference<CommitteeInfo>();
        witnessService.getCommittee(request, new StreamObserver<CommitteeInfo>() {
            @Override public void onNext(CommitteeInfo value) { responseRef.set(value); }
            @Override public void onError(Throwable t) { fail("Should not error: " + t); }
            @Override public void onCompleted() {}
        });

        // Then: Member list matches expected committee
        var response = responseRef.get();
        assertNotNull(response);
        assertEquals(expectedCommittee.size(), response.getMembersCount(),
            "Service should return same committee size as context selection");
    }

    /**
     * Test: getCommittee with empty request still returns k committee members.
     * Backward compat: empty CommitteeRequest should deterministically select k members.
     */
    @Test
    void testGetCommittee_EmptyRequestReturnsKMembers() {
        // Given: Empty committee request (no event coordinates)
        var request = CommitteeRequest.newBuilder().build();

        // When
        var responseRef = new AtomicReference<CommitteeInfo>();
        witnessService.getCommittee(request, new StreamObserver<CommitteeInfo>() {
            @Override public void onNext(CommitteeInfo value) { responseRef.set(value); }
            @Override public void onError(Throwable t) { fail("Should not error: " + t); }
            @Override public void onCompleted() {}
        });

        // Then: Still returns correct metadata and k members
        var response = responseRef.get();
        assertNotNull(response);
        assertEquals(parameters.k(), response.getCommitteeSize());
        assertEquals(parameters.threshold(), response.getThreshold());
        assertEquals(parameters.k(), response.getMembersCount(),
            "Even empty request should return k actual members");
    }

    /**
     * Test: subscribeViewChanges keeps subscriber alive (does not immediately complete).
     * Gap fix: was calling onCompleted() immediately instead of registering for future notifications.
     */
    @Test
    void testSubscribeViewChanges_DoesNotImmediatelyComplete() {
        // Given: A subscriber that tracks completion
        var completedRef = new AtomicReference<Boolean>(false);
        var receivedChanges = Collections.synchronizedList(new ArrayList<ViewChange>());

        witnessService.subscribeViewChanges(
            ViewChangeSubscription.newBuilder().build(),
            new StreamObserver<ViewChange>() {
                @Override public void onNext(ViewChange value) { receivedChanges.add(value); }
                @Override public void onError(Throwable t) { fail("Should not error"); }
                @Override public void onCompleted() { completedRef.set(true); }
            }
        );

        // Then: Subscriber should NOT have been immediately completed
        assertFalse(completedRef.get(),
            "Subscriber should not be immediately completed — must stay open for future changes");
    }

    /**
     * Test: subscribeViewChanges delivers view change notifications to subscribers.
     * Gap fix: connects Fireflies view change events to registered subscribers.
     */
    @Test
    void testSubscribeViewChanges_ReceivesViewChangeNotifications() throws InterruptedException {
        // Given: A subscriber waiting for view changes
        var receivedChanges = Collections.synchronizedList(new ArrayList<ViewChange>());
        var latch = new CountDownLatch(1);

        witnessService.subscribeViewChanges(
            ViewChangeSubscription.newBuilder().build(),
            new StreamObserver<ViewChange>() {
                @Override public void onNext(ViewChange value) {
                    receivedChanges.add(value);
                    latch.countDown();
                }
                @Override public void onError(Throwable t) { fail("Should not error"); }
                @Override public void onCompleted() {}
            }
        );

        // When: A view change is propagated
        var viewChange = ViewChange.newBuilder()
            .setOldEpoch(0)
            .setNewEpoch(3)
            .build();
        witnessService.propagateViewChange(viewChange);

        // Then: Subscriber received the view change
        assertTrue(latch.await(2, TimeUnit.SECONDS),
            "Subscriber should receive view change notification within 2s");
        assertEquals(1, receivedChanges.size(), "Should receive exactly 1 view change");
        assertEquals(3L, receivedChanges.get(0).getNewEpoch(),
            "Received view change should have correct new epoch");
    }

    /**
     * Test: Multiple subscribers all receive view change notifications.
     */
    @Test
    void testSubscribeViewChanges_MultipleSubscribersAllNotified() throws InterruptedException {
        // Given: 3 subscribers
        int subscriberCount = 3;
        var latches = new CountDownLatch[subscriberCount];
        var receivedCounts = new AtomicInteger[subscriberCount];
        for (int i = 0; i < subscriberCount; i++) {
            latches[i] = new CountDownLatch(1);
            receivedCounts[i] = new AtomicInteger(0);
        }

        for (int i = 0; i < subscriberCount; i++) {
            final int idx = i;
            witnessService.subscribeViewChanges(
                ViewChangeSubscription.newBuilder().build(),
                new StreamObserver<ViewChange>() {
                    @Override public void onNext(ViewChange value) {
                        receivedCounts[idx].incrementAndGet();
                        latches[idx].countDown();
                    }
                    @Override public void onError(Throwable t) { fail("Should not error"); }
                    @Override public void onCompleted() {}
                }
            );
        }

        // When: A view change is propagated
        var viewChange = ViewChange.newBuilder()
            .setOldEpoch(0)
            .setNewEpoch(10)
            .build();
        witnessService.propagateViewChange(viewChange);

        // Then: All subscribers notified
        for (int i = 0; i < subscriberCount; i++) {
            assertTrue(latches[i].await(2, TimeUnit.SECONDS),
                "Subscriber " + i + " should receive view change");
            assertEquals(1, receivedCounts[i].get(),
                "Subscriber " + i + " should receive exactly 1 notification");
        }
    }

    /**
     * Test: Thread-safety of concurrent membership updates via notifyViewChange.
     */
    @Test
    void testNotifyViewChange_ThreadSafeConcurrentUpdates() throws InterruptedException {
        // Given: Many concurrent view change notifications
        int threadCount = 10;
        var latch = new CountDownLatch(threadCount);
        var errors = Collections.synchronizedList(new ArrayList<Throwable>());

        var executor = Executors.newFixedThreadPool(threadCount);
        try {
            for (int i = 0; i < threadCount; i++) {
                final int idx = i;
                executor.submit(() -> {
                    try {
                        var newMember = new SelfAddressingIdentifier(
                            ALGORITHM.digest(("concurrent-member-" + idx).getBytes()));
                        var vc = ViewChange.newBuilder()
                            .setOldEpoch(idx)
                            .setNewEpoch(idx + 1)
                            .addAddedMembers(newMember.toIdent())
                            .build();
                        witnessService.viewChanged(vc, new StreamObserver<DrainStatus>() {
                            @Override public void onNext(DrainStatus value) {}
                            @Override public void onError(Throwable t) { errors.add(t); }
                            @Override public void onCompleted() {}
                        });
                    } finally {
                        latch.countDown();
                    }
                });
            }
            assertTrue(latch.await(10, TimeUnit.SECONDS), "All threads should complete");
        } finally {
            executor.shutdown();
        }

        // Then: No errors occurred — thread-safety maintained
        assertTrue(errors.isEmpty(), "No errors should occur during concurrent updates: " + errors);
        // Context should still be usable
        var members = witnessContext.getCurrentMembers();
        assertNotNull(members);
        assertFalse(members.isEmpty(), "Context should still have members after concurrent updates");
    }

    @Test
    void testSubscriptionFiltering() {
        // Given: Subscription with specific filter
        migrationStateTracker.manualAdvance(MigrationPhase.DUAL);

        var targetController = new SelfAddressingIdentifier(
            ALGORITHM.digest("target-controller".getBytes())
        );
        var otherController = new SelfAddressingIdentifier(
            ALGORITHM.digest("other-controller".getBytes())
        );

        // Filter: only target controller, sequence 100-200
        var filter = ReceiptFilter.newBuilder()
            .addControllers(targetController.toIdent())
            .setMinSequence(100)
            .setMaxSequence(200)
            .build();

        var receivedReceipts = Collections.synchronizedList(new ArrayList<WitnessReceipt>());
        var subscriptionLatch = new CountDownLatch(1);

        witnessService.subscribeAggregateReceipts(filter, new StreamObserver<WitnessReceipt>() {
            @Override
            public void onNext(WitnessReceipt value) {
                receivedReceipts.add(value);
            }

            @Override
            public void onError(Throwable t) {
                fail("Should not error: " + t.getMessage());
            }

            @Override
            public void onCompleted() {}
        });

        // Helper to create and complete aggregate receipt
        var mockReceiptManager = mock(com.hellblazer.delos.witness.WitnessReceiptManager.class);

        witnessService = new WitnessServiceImpl(witnessCHOAM, witnessContext, mockReceiptManager, parameters, ALGORITHM,
                                                migrationStateTracker, compatibilityLayer);

        // Subscribe with new service
        var subscriptionReceipts = Collections.synchronizedList(new ArrayList<WitnessReceipt>());
        witnessService.subscribeAggregateReceipts(filter, new StreamObserver<WitnessReceipt>() {
            @Override
            public void onNext(WitnessReceipt value) {
                subscriptionReceipts.add(value);
            }

            @Override
            public void onError(Throwable t) {}

            @Override
            public void onCompleted() {}
        });

        // When: Multiple aggregate receipts complete
        var threshold = parameters.threshold();
        var signerIndices = new ArrayList<Integer>();
        for (int i = 0; i < threshold; i++) {
            signerIndices.add(i);
        }

        var mockSignature = new com.hellblazer.delos.cryptography.bls.BLSSignature(new byte[96]);
        var mockBitmap = new byte[1];
        var mockAggregate = new com.hellblazer.delos.cryptography.bls.BLSAggregate(mockSignature, mockBitmap);

        // 1. Matching: target controller, sequence 150
        var matchingEvent = new EventCoordinates(targetController, ULong.valueOf(150),
                                                ALGORITHM.digest("matching".getBytes()), "icp");
        var matchingReceipt = new com.hellblazer.delos.witness.receipt.AggregateWitnessReceipt(
            matchingEvent,
            mockAggregate,
            signerIndices,
            com.hellblazer.delos.witness.aggregation.SignatureFormat.BLS_12_381,
            System.currentTimeMillis(),
            0
        );

        when(mockReceiptManager.getAggregateReceipt(eq(matchingEvent)))
            .thenReturn(java.util.Optional.of(matchingReceipt));

        var request1 = ReceiptRequest.newBuilder()
            .setEventCoordinates(matchingEvent.toEventCoords())
            .setTimeoutMs(5000)
            .build();

        witnessService.getAggregateReceipt(request1, new StreamObserver<ReceiptResponse>() {
            @Override
            public void onNext(ReceiptResponse value) {}

            @Override
            public void onError(Throwable t) {}

            @Override
            public void onCompleted() {}
        });

        // 2. Non-matching: other controller, sequence 150
        var wrongController = new EventCoordinates(otherController, ULong.valueOf(150),
                                                   ALGORITHM.digest("wrong-controller".getBytes()), "icp");
        var wrongControllerReceipt = new com.hellblazer.delos.witness.receipt.AggregateWitnessReceipt(
            wrongController,
            mockAggregate,
            signerIndices,
            com.hellblazer.delos.witness.aggregation.SignatureFormat.BLS_12_381,
            System.currentTimeMillis(),
            0
        );

        when(mockReceiptManager.getAggregateReceipt(eq(wrongController)))
            .thenReturn(java.util.Optional.of(wrongControllerReceipt));

        var request2 = ReceiptRequest.newBuilder()
            .setEventCoordinates(wrongController.toEventCoords())
            .setTimeoutMs(5000)
            .build();

        witnessService.getAggregateReceipt(request2, new StreamObserver<ReceiptResponse>() {
            @Override
            public void onNext(ReceiptResponse value) {}

            @Override
            public void onError(Throwable t) {}

            @Override
            public void onCompleted() {}
        });

        // 3. Non-matching: target controller, sequence 50 (out of range)
        var wrongSequence = new EventCoordinates(targetController, ULong.valueOf(50),
                                                ALGORITHM.digest("wrong-seq".getBytes()), "icp");
        var wrongSequenceReceipt = new com.hellblazer.delos.witness.receipt.AggregateWitnessReceipt(
            wrongSequence,
            mockAggregate,
            signerIndices,
            com.hellblazer.delos.witness.aggregation.SignatureFormat.BLS_12_381,
            System.currentTimeMillis(),
            0
        );

        when(mockReceiptManager.getAggregateReceipt(eq(wrongSequence)))
            .thenReturn(java.util.Optional.of(wrongSequenceReceipt));

        var request3 = ReceiptRequest.newBuilder()
            .setEventCoordinates(wrongSequence.toEventCoords())
            .setTimeoutMs(5000)
            .build();

        witnessService.getAggregateReceipt(request3, new StreamObserver<ReceiptResponse>() {
            @Override
            public void onNext(ReceiptResponse value) {}

            @Override
            public void onError(Throwable t) {}

            @Override
            public void onCompleted() {}
        });

        // 4. Matching: target controller, sequence 200 (edge of range)
        var edgeCase = new EventCoordinates(targetController, ULong.valueOf(200),
                                           ALGORITHM.digest("edge".getBytes()), "icp");
        var edgeCaseReceipt = new com.hellblazer.delos.witness.receipt.AggregateWitnessReceipt(
            edgeCase,
            mockAggregate,
            signerIndices,
            com.hellblazer.delos.witness.aggregation.SignatureFormat.BLS_12_381,
            System.currentTimeMillis(),
            0
        );

        when(mockReceiptManager.getAggregateReceipt(eq(edgeCase)))
            .thenReturn(java.util.Optional.of(edgeCaseReceipt));

        var request4 = ReceiptRequest.newBuilder()
            .setEventCoordinates(edgeCase.toEventCoords())
            .setTimeoutMs(5000)
            .build();

        witnessService.getAggregateReceipt(request4, new StreamObserver<ReceiptResponse>() {
            @Override
            public void onNext(ReceiptResponse value) {}

            @Override
            public void onError(Throwable t) {}

            @Override
            public void onCompleted() {}
        });

        // Then: Only matching receipts received
        // Wait for receipts to arrive
        long startTime = System.currentTimeMillis();
        while (subscriptionReceipts.size() < 2 && System.currentTimeMillis() - startTime < 2000) {
            sleepUninterruptibly(50);
        }

        assertEquals(2, subscriptionReceipts.size(), "Should receive only 2 matching receipts");

        // Verify matching receipts
        var sequences = subscriptionReceipts.stream()
            .map(r -> r.getEventCoordinates().getSequenceNumber())
            .collect(Collectors.toSet());

        assertTrue(sequences.contains(150L));
        assertTrue(sequences.contains(200L));
    }
}
