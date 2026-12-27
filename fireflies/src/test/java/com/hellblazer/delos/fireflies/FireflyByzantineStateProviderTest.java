/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.fireflies;

import com.hellblazer.delos.context.DynamicContext;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.fireflies.View.Participant;
import com.hellblazer.delos.membership.byzantine.IntelligenceConfig;
import com.hellblazer.delos.stereotomy.identifier.SelfAddressingIdentifier;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;

import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * Tests for FireflyByzantineStateProvider.
 */
class FireflyByzantineStateProviderTest {

    private static final short RING_COUNT = 5;

    @Mock
    private View view;

    @Mock
    private DynamicContext<Participant> context;

    private FireflyByzantineStateProvider provider;

    @BeforeEach
    void setUp() {
        MockitoAnnotations.openMocks(this);
        when(view.getContext()).thenReturn(context);
        when(context.getRingCount()).thenReturn(RING_COUNT);
        when(view.getShunnedMembers()).thenReturn(Set.of());
        // Return fresh stream each time (streams can only be consumed once)
        when(view.getBannedMembers()).thenReturn(Set.of());
        when(view.getAccusedMembers()).thenAnswer(inv -> Stream.empty());

        provider = new FireflyByzantineStateProvider(view);
    }

    @Test
    void shouldReturnFirefliesLayerName() {
        assertThat(provider.getLayerName()).isEqualTo(IntelligenceConfig.LAYER_FIREFLIES);
    }

    @Test
    void shouldReturnEmptyMapWhenNoAnomalies() {
        var states = provider.getMemberAnomalyStates();

        assertThat(states).isEmpty();
    }

    /** They did not answer in time, which is no sign of anything worse */
    @Test
    void shouldNotReportSilentMembers() {
        var shunned = DigestAlgorithm.DEFAULT.digest("shunned");
        var id = DigestAlgorithm.DEFAULT.digest("accused");
        var accused = mock(Participant.class);
        when(accused.getId()).thenReturn(id);
        when(accused.getIdentifier()).thenReturn(new SelfAddressingIdentifier(id));
        when(accused.getAccusationCount()).thenReturn((int) RING_COUNT);
        when(view.getShunnedMembers()).thenReturn(Set.of(shunned));
        when(view.getAccusedMembers()).thenAnswer(_ -> Stream.of(accused));
        when(context.getMember(id)).thenReturn(accused);

        assertThat(provider.getMemberAnomalyStates()).isEmpty();
        assertThat(provider.getMemberState(new SelfAddressingIdentifier(shunned))).isEmpty();
        assertThat(provider.getMemberState(new SelfAddressingIdentifier(id))).isEmpty();
        assertThat(provider.getTrackedMemberCount()).isZero();
    }

    @Test
    void shouldReportBannedMembersWithMaxScore() {
        var banned = DigestAlgorithm.DEFAULT.digest("banned");
        when(view.getShunnedMembers()).thenReturn(Set.of(banned, DigestAlgorithm.DEFAULT.digest("silent")));
        when(view.getBannedMembers()).thenReturn(Set.of(banned));

        var identifier = new SelfAddressingIdentifier(banned);
        var states = provider.getMemberAnomalyStates();
        assertThat(states).containsOnlyKeys(identifier);
        assertThat(provider.getTrackedMemberCount()).isEqualTo(1);
        for (var state : List.of(states.get(identifier), provider.getMemberState(identifier).orElseThrow())) {
            assertThat(state.anomalyScore()).isEqualTo(1.0);
            assertThat(state.activeSignals()).containsExactly("SHUNNED");
            assertThat(state.layerName()).isEqualTo(IntelligenceConfig.LAYER_FIREFLIES);
        }
    }

    @Test
    void shouldRejectNullView() {
        assertThatThrownBy(() -> new FireflyByzantineStateProvider(null))
            .isInstanceOf(NullPointerException.class)
            .hasMessageContaining("view");
    }
}
