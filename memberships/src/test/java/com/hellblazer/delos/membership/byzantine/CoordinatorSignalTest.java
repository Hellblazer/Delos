/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.membership.byzantine;

import com.hellblazer.delos.membership.byzantine.ByzantineIntelligenceCoordinatorTest.TestProvider;
import com.hellblazer.delos.membership.byzantine.ByzantineIntelligenceCoordinatorTest.TestResponseHandler;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.stereotomy.identifier.Identifier;
import com.hellblazer.delos.stereotomy.identifier.SelfAddressingIdentifier;
import com.hellblazer.delos.utils.Utils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;

/**
 * What the coordinator makes of signals that come late, grow or go away
 */
class CoordinatorSignalTest {

    private final TestResponseHandler              responses   = new TestResponseHandler();
    private final ByzantineIntelligenceCoordinator coordinator = new ByzantineIntelligenceCoordinator(
    IntelligenceConfig.builder()
                      .defaultPollInterval(Duration.ofMillis(20))
                      .layerPollIntervals(java.util.Map.of())
                      .warningThreshold(0.5)
                      .criticalThreshold(0.8)
                      .responseCooldown(Duration.ofMillis(1))
                      .signalDeduplicationWindow(Duration.ofMinutes(10))
                      .build(), responses, ByzantineIntelligenceMetrics.noOp());

    private static void await(String what, BooleanSupplier condition) {
        assertTrue(Utils.waitForCondition(10_000, condition::getAsBoolean), what);
    }

    @AfterEach
    void close() {
        coordinator.close();
    }

    /** The DHT registers its provider when it starts, which can be after the coordinator did */
    @Test
    void aProviderRegisteredAfterTheStartIsPolled() {
        coordinator.start();
        var provider = new TestProvider("THOTH");
        provider.addMemberState(Identifier.NONE, 0.9);

        coordinator.registerProvider(provider);
        coordinator.registerProvider(provider);

        await("not polled", () -> responses.criticalCalls.get() == 1);
    }

    /** A signal below the thresholds was remembered as seen, and hid the same one for 30 seconds when it grew */
    @Test
    void aSignalThatGrowsIsAnswered() {
        var provider = new TestProvider("FIREFLIES");
        provider.addMemberState(Identifier.NONE, 0.2);
        coordinator.registerProvider(provider);
        coordinator.start();
        await("not tracked", () -> coordinator.getTrackedMemberCount() == 1);
        assertFalse(Utils.waitForCondition(200, () -> responses.warningCalls.get() > 0));

        provider.addMemberState(Identifier.NONE, 0.6);
        await("no warning", () -> responses.warningCalls.get() == 1);

        provider.addMemberState(Identifier.NONE, 0.9);
        await("not critical", () -> responses.criticalCalls.get() == 1);
        assertFalse(Utils.waitForCondition(200, () -> responses.criticalCalls.get() > 1), "answered twice");
    }

    /** The state of a layer was kept when the layer had nothing against the member any more */
    @Test
    void aLayerThatWithdrawsItsSignalCountsNoLonger() {
        var fireflies = new TestProvider("FIREFLIES");
        var thoth = new TestProvider("THOTH");
        fireflies.addMemberState(Identifier.NONE, 0.45);
        thoth.addMemberState(Identifier.NONE, 0.3);
        coordinator.registerProvider(fireflies);
        coordinator.registerProvider(thoth);
        coordinator.start();
        await("not both", () -> coordinator.getMemberProfile(Identifier.NONE)
                                           .filter(p -> p.getAllLayerStates().size() == 2)
                                           .isPresent());

        fireflies.reset();
        await("still counted", () -> coordinator.getMemberProfile(Identifier.NONE)
                                                .filter(p -> p.getAllLayerStates().keySet().equals(
                                                java.util.Set.of("THOTH")))
                                                .isPresent());

        thoth.reset();
        await("still tracked", () -> coordinator.getTrackedMemberCount() == 0);
    }

    /** Members in one process can share a coordinator, and then each has a DHT that reports as the same layer */
    @Test
    void providersOfOneLayerDoNotWithdrawWhatAnotherReports() {
        var reports = new TestProvider("THOTH");
        var less = new TestProvider("THOTH");
        reports.addMemberState(Identifier.NONE, 0.4);
        less.addMemberState(Identifier.NONE, 0.1);
        for (var provider : java.util.List.of(new TestProvider("THOTH"), reports, less, new TestProvider("THOTH"))) {
            coordinator.registerProvider(provider);
        }
        coordinator.start();
        BooleanSupplier highest = () -> coordinator.getMemberProfile(Identifier.NONE)
                                                   .flatMap(p -> p.getLayerState("THOTH"))
                                                   .filter(state -> state.anomalyScore() == 0.4)
                                                   .isPresent();
        await("not reported", highest);
        assertFalse(Utils.waitForCondition(500, 1, () -> !highest.getAsBoolean()), "withdrawn");

        reports.reset();
        await("still the highest", () -> coordinator.getMemberProfile(Identifier.NONE)
                                                    .flatMap(p -> p.getLayerState("THOTH"))
                                                    .filter(state -> state.anomalyScore() == 0.1)
                                                    .isPresent());
        less.reset();
        await("still tracked", () -> coordinator.getTrackedMemberCount() == 0);
    }

    /** A view that is closed throws. The member stayed pending, and those after it were not looked at */
    @Test
    void aHandlerThatThrowsIsAskedAgain() {
        var others = java.util.List.of(new SelfAddressingIdentifier(DigestAlgorithm.DEFAULT.getLast()),
                                       new SelfAddressingIdentifier(DigestAlgorithm.DEFAULT.getOrigin()));
        var asked = new java.util.concurrent.ConcurrentHashMap<Identifier, Integer>();
        var throwing = new ResponseHandler() {
            @Override
            public CompletableFuture<Boolean> handleCritical(Identifier memberId, MemberRiskProfile profile) {
                asked.merge(memberId, 1, Integer::sum);
                throw new IllegalStateException("closed");
            }

            @Override
            public CompletableFuture<Void> handleWarning(Identifier memberId, MemberRiskProfile profile) {
                return CompletableFuture.completedFuture(null);
            }
        };
        var provider = new TestProvider("THOTH");
        others.forEach(id -> provider.addMemberState(id, 0.9));
        try (var second = new ByzantineIntelligenceCoordinator(
        IntelligenceConfig.builder()
                          .defaultPollInterval(Duration.ofMillis(20))
                          .layerPollIntervals(java.util.Map.of())
                          .responseCooldown(Duration.ofMillis(1))
                          .signalDeduplicationWindow(Duration.ofMillis(1))
                          .build(), throwing, ByzantineIntelligenceMetrics.noOp())) {
            second.registerProvider(provider);
            second.start();
            await("not asked again", () -> others.stream().allMatch(id -> asked.getOrDefault(id, 0) > 2));
        }
    }
}
