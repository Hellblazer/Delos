/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.choam.comm;

import com.hellblazer.delos.archipelago.Link;
import com.hellblazer.delos.choam.proto.Uncertified;
import com.hellblazer.delos.choam.proto.Validations;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.membership.SigningMember;

/**
 * A committee member, as another one sends it signatures on blocks
 *
 * @author hal.hildebrand
 */
public interface BlockCertifier extends Link {
    static BlockCertifier getLocalLoopback(SigningMember member, BlockCertifierService service) {
        return new BlockCertifier() {
            @Override
            public void certify(Validations signatures) {
                service.certify(signatures, member.getId());
            }

            @Override
            public void close() {
            }

            @Override
            public Member getMember() {
                return member;
            }

            @Override
            public Validations lacking(Uncertified blocks) {
                return service.lacking(blocks, member.getId());
            }
        };
    }

    /** Send this member's own signatures */
    void certify(Validations signatures);

    /** @return the signatures the other has on these blocks, its own and those of others */
    Validations lacking(Uncertified blocks);
}
