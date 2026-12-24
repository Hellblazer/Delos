/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.ethereal;

import com.google.protobuf.ByteString;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.membership.SigningMember;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.stereotomy.StereotomyImpl;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;

import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

/**
 * Four members, and what tests of a waiting unit need of them
 *
 * @author hal.hildebrand
 */
final class TestMembers {

    static List<SigningMember> four() throws NoSuchAlgorithmException {
        return of(4);
    }

    static List<SigningMember> of(int size) throws NoSuchAlgorithmException {
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 7, 8, 9 });
        var stereotomy = new StereotomyImpl(new MemKeyStore(), new MemKERL(DigestAlgorithm.DEFAULT), entropy);
        return IntStream.range(0, size)
                        .mapToObj(_ -> stereotomy.newIdentifier())
                        .map(ControlledIdentifierMember::new)
                        .map(e -> (SigningMember) e)
                        .toList();
    }

    /** A level 1 unit of member 1, its parents being units no one has sent */
    static Unit childOfUnsentUnits(List<SigningMember> members) {
        var parents = new Unit[4];
        for (var creator = 1; creator < 4; creator++) {
            parents[creator] = PreUnit.newFreeUnit((short) creator, 0, new Unit[4], 0, ByteString.EMPTY,
                                                   DigestAlgorithm.DEFAULT, members.get(creator));
        }
        return PreUnit.newFreeUnit((short) 1, 0, parents, 1, ByteString.EMPTY, DigestAlgorithm.DEFAULT, members.get(1));
    }

    static Adder adder(Ethereal ethereal, int epoch) throws ReflectiveOperationException {
        var field = Ethereal.class.getDeclaredField("epochs");
        field.setAccessible(true);
        return ((Ethereal.epoch) ((Map<?, ?>) field.get(ethereal)).get(epoch)).adder();
    }
}
