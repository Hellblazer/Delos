/*
 * Copyright (c) 2021, salesforce.com, inc.
 * All rights reserved.
 * SPDX-License-Identifier: BSD-3-Clause
 * For full license text, see the LICENSE file in the repo root or https://opensource.org/licenses/BSD-3-Clause
 */
package com.hellblazer.delos.choam;

import com.hellblazer.delos.choam.proto.Assemble;
import com.hellblazer.delos.choam.proto.Block;
import com.hellblazer.delos.choam.proto.CertifiedBlock;
import com.hellblazer.delos.choam.proto.Executions;
import com.hellblazer.delos.choam.proto.Join;
import com.hellblazer.delos.choam.support.HashedBlock;
import com.hellblazer.delos.cryptography.Digest;
import org.joou.ULong;

import java.util.Map;
import java.util.function.BooleanSupplier;

/**
 * Producer interface for CHOAM block production. Implementations are responsible for creating
 * blocks of different types (genesis, checkpoint, executions, etc.) and publishing them to the
 * committee.
 *
 * @author hal.hildebrand
 */
public interface BlockProducer {
    /** @return the block with all that came with it if this member's chain has it, else null. Some of its certifications may not be valid */
    CertifiedBlock certified(ULong height, Digest hash);

    /**
     * Make the checkpoint a view begins with. A member makes one at a time, so this waits for one it is still making for an
     * earlier view.
     *
     * @param wanted whether the checkpoint is still needed. It is not waited for any longer than that
     * @return the block, or null if it is no longer wanted, or cannot be made and the member has failed
     */
    Block checkpoint(BooleanSupplier wanted);

    void onFailure();

    Block produce(ULong height, Digest prev, Assemble assemble, HashedBlock checkpoint);

    Block produce(ULong height, Digest prev, Executions executions, HashedBlock checkpoint);

    void publish(Digest hash, CertifiedBlock cb, boolean beacon);

    /** @param draw what this committee has drawn for the next view, see {@link CommitteeDraw} */
    Block reconfigure(Map<Digest, Join> joining, Digest nextViewId, Digest draw, HashedBlock previous,
                      HashedBlock checkpoint);
}
