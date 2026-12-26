/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.thoth;

/**
 * As its parent, with the bias of a network that bears faulty replicas. There a log is read from answers that differ
 *
 * @author hal.hildebrand
 */
public class DelegationSealFaultsTest extends DelegationSealDhtTest {
    @Override
    protected int getBias() {
        return 3;
    }

    @Override
    protected int getCardinality() {
        return 7;
    }
}
