/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.fireflies;

import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.fireflies.View.Participant;
import com.hellblazer.delos.membership.byzantine.ByzantineStateProvider;
import com.hellblazer.delos.membership.byzantine.IntelligenceConfig;
import com.hellblazer.delos.membership.byzantine.LayerAnomalyState;
import com.hellblazer.delos.stereotomy.identifier.Identifier;
import com.hellblazer.delos.stereotomy.identifier.SelfAddressingIdentifier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.util.*;

/**
 * ByzantineStateProvider implementation for the Fireflies membership layer.
 * <p>
 * Reports the members that were shunned for what they did, see {@link View#shun}, with the highest score. Members that are
 * accused or were given up on are not reported: they did not answer in time, as one that is slow, cut off or stopped does
 * not. The coordinator would take the report of this layer alone for proof, and have them shunned for good.
 * </p>
 * <p>
 * <b>Thread Safety</b>:
 * This implementation is thread-safe for concurrent polling by the coordinator.
 * All returned maps are snapshots that don't reflect subsequent changes.
 * </p>
 *
 * @author hal.hildebrand
 * @see ByzantineStateProvider
 * @see View
 */
public class FireflyByzantineStateProvider implements ByzantineStateProvider {

    private static final Logger log = LoggerFactory.getLogger(FireflyByzantineStateProvider.class);

    private final View view;

    /**
     * Create a provider wrapping the given View.
     *
     * @param view The Fireflies view to monitor
     */
    public FireflyByzantineStateProvider(View view) {
        this.view = Objects.requireNonNull(view, "view cannot be null");
    }

    @Override
    public String getLayerName() {
        return IntelligenceConfig.LAYER_FIREFLIES;
    }

    @Override
    public Map<Identifier, LayerAnomalyState> getMemberAnomalyStates() {
        var now = Instant.now();
        var result = new HashMap<Identifier, LayerAnomalyState>();
        view.getBannedMembers().forEach(id -> result.put(new SelfAddressingIdentifier(id), shunned(id, now)));
        log.trace("getMemberAnomalyStates returning {} entries", result.size());
        return Collections.unmodifiableMap(result);
    }

    @Override
    public Optional<LayerAnomalyState> getMemberState(Identifier memberId) {
        return memberId instanceof SelfAddressingIdentifier said && view.getBannedMembers().contains(said.getDigest())
               ? Optional.of(shunned(said.getDigest(), Instant.now())) : Optional.empty();
    }

    @Override
    public int getTrackedMemberCount() {
        return view.getBannedMembers().size();
    }

    /** Nothing is kept here */
    @Override
    public void reset() {
    }

    private static LayerAnomalyState shunned(Digest member, Instant timestamp) {
        return new LayerAnomalyState(IntelligenceConfig.LAYER_FIREFLIES, 1.0, timestamp, List.of("SHUNNED"),
                                     "Member %s was shunned for what it did".formatted(member));
    }
}
