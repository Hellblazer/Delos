/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.choam;

import com.hellblazer.delos.choam.support.HashedBlock;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

/**
 * What a committee draws from the values of all its members, and what follows from it: the committee after the next one, and
 * the values of the members of the next. A draw is known only after the keys of the next committee are settled, and
 * neither those nor any transaction has a part in it. The hash of a block would depend on both, so that whoever adds the
 * last of them could try one after the other until the result suits it. The value of a single member would not do for a
 * draw: that member knows it from the beginning of the view, in time to make a key for the next one that suits it.
 *
 * @author hal.hildebrand
 */
final class CommitteeDraw {
    private static final byte[] CUT    = "delos.choam.committee-cut".getBytes(StandardCharsets.UTF_8);
    private static final byte[] VALUES = "delos.choam.member-values".getBytes(StandardCharsets.UTF_8);

    private CommitteeDraw() {
    }

    /** What was drawn for the view that the block begins. There was no committee to draw before the genesis: its hash */
    static Digest of(HashedBlock view) {
        return view.block.hasReconfigure() && view.block.getReconfigure().hasDraw() ? Digest.from(
        view.block.getReconfigure().getDraw()) : view.hash;
    }

    /** Where the rings are cut to pick the next committee */
    static Digest cut(Digest draw, DigestAlgorithm algorithm) {
        return derive(CUT, draw, algorithm);
    }

    /** What the values of the members in the view depend on, besides their keys */
    static Digest seed(Digest draw, DigestAlgorithm algorithm) {
        return derive(VALUES, draw, algorithm);
    }

    private static Digest derive(byte[] use, Digest draw, DigestAlgorithm algorithm) {
        var bytes = draw.getBytes();
        return algorithm.digest(ByteBuffer.allocate(use.length + bytes.length).put(use).put(bytes).array());
    }
}
