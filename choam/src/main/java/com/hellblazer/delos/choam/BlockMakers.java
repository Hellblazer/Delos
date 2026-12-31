/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.choam;

import com.google.protobuf.ByteString;
import com.google.protobuf.InvalidProtocolBufferException;
import com.hellblazer.delos.choam.proto.Certification;
import com.hellblazer.delos.choam.proto.CertifiedBlock;
import com.hellblazer.delos.cryptography.Digest;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.stream.Collectors;

/**
 * Tells of a new block which members are about to have it without gossip, as they make the blocks of its view. A seat in
 * the committee is no sign of that: a member that begins a view late misses its end, and unless it gets the blocks at once,
 * it begins each view after it late as well. So only those count that have certified this block, another shortly before it,
 * or a later one, in the same view. A block is published as soon as enough have certified it, so one that keeps up can be
 * missing from some.
 * <p>
 * One that has certified a block still needs the certifications of others. If these end the view first, it is left without,
 * and gets the last blocks in the next rounds of gossip. None is taken to have the one that ends the view, so that goes
 * to any.
 * <p>
 * A block is genuine if enough of its certifications are. The others may be made up, and name any that have a seat. Those
 * then get this block and the next few in the rounds.
 */
class BlockMakers implements Function<ByteString, Predicate<Digest>> {
    /** So many blocks a member that keeps up may be missing from. With 2, or none, more is sent, and with 32 hardly less */
    static final int RECENT = 8;

    private final Predicate<Digest> seated;
    private final Map<Digest, Long> certified = new HashMap<>();
    private       Long              view;

    /** @param seated whether a member has a seat in the committee of the present view */
    BlockMakers(Predicate<Digest> seated) {
        this.seated = seated;
    }

    @Override
    public Predicate<Digest> apply(ByteString message) {
        try {
            return makersOf(CertifiedBlock.parseFrom(message))::contains;
        } catch (InvalidProtocolBufferException e) {
            return _ -> false;
        }
    }

    private synchronized Set<Digest> makersOf(CertifiedBlock block) {
        if (block.getBlock().hasGenesis() || block.getBlock().hasReconfigure()) {
            return Set.of();
        }
        var makers = block.getCertificationsList()
                          .stream()
                          .map(BlockMakers::by)
                          .filter(Objects::nonNull)
                          .filter(seated)
                          .collect(Collectors.toCollection(HashSet::new));
        var header = block.getBlock().getHeader();
        var height = header.getHeight();
        if (view == null || Long.compareUnsigned(header.getLastReconfig(), view) > 0) {
            view = header.getLastReconfig();
            certified.clear();
        }
        if (header.getLastReconfig() == view) {
            makers.forEach(m -> certified.merge(m, height, Math::max));
            certified.values().removeIf(last -> last < height - RECENT);
            makers.addAll(certified.keySet());
        }
        return makers;
    }

    /** @return who gave the certification, or null if that cannot be read. A block with such a one can be genuine */
    private static Digest by(Certification certification) {
        try {
            return Digest.from(certification.getId());
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
