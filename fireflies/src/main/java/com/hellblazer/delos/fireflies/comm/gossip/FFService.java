/*
 * Copyright (c) 2022, salesforce.com, inc.
 * All rights reserved.
 * SPDX-License-Identifier: BSD-3-Clause
 * For full license text, see the LICENSE file in the repo root or https://opensource.org/licenses/BSD-3-Clause
 */
package com.hellblazer.delos.fireflies.comm.gossip;

import com.hellblazer.delos.fireflies.proto.Rotated;
import com.hellblazer.delos.fireflies.proto.KeyEventsAfter;
import com.hellblazer.delos.fireflies.proto.Estranged;
import com.hellblazer.delos.fireflies.proto.Gossip;
import com.hellblazer.delos.fireflies.proto.SayWhat;
import com.hellblazer.delos.fireflies.proto.State;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.stereotomy.event.proto.KERL_;

/**
 * @author hal.hildebrand
 */
public interface FFService {

    KERL_ keyEvents(KeyEventsAfter request, Digest from);

    Estranged reconcile(Estranged request, Digest from);

    void rotated(Rotated notice, Digest from);

    Gossip rumors(SayWhat request, Digest from);

    void update(State request, Digest from);

}
