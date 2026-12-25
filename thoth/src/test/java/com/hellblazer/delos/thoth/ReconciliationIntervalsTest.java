/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.thoth;

import com.hellblazer.delos.context.Context;
import com.hellblazer.delos.context.DelegatedContext;
import com.hellblazer.delos.context.DynamicContext;
import com.hellblazer.delos.context.StaticContext;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.membership.SigningMember;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.stereotomy.StereotomyImpl;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import org.junit.jupiter.api.Test;

import java.security.SecureRandom;
import java.util.ArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** The intervals a member asks for are its own arcs of the rings, also where an arc wraps around the origin */
public class ReconciliationIntervalsTest {

    @Test
    public void asksForItsOwnArcs() throws Exception {
        var algorithm = DigestAlgorithm.DEFAULT;
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 6, 6, 6 });
        var stereotomy = new StereotomyImpl(new MemKeyStore(), new MemKERL(algorithm), entropy);
        DynamicContext<Member> context = DynamicContext.<Member>newBuilder().setpByz(0.1).setCardinality(7).build();
        var members = new ArrayList<SigningMember>();
        for (int i = 0; i < 7; i++) {
            members.add(new ControlledIdentifierMember(stereotomy.newIdentifier()));
            context.activate(members.getLast());
        }
        var view = new StaticContext<Member>(context);

        for (var member : members) {
            var intervals = new DhtReconciliationService(() -> true, member,
                                                         new DelegatedContext<Member>((Context<Member>) view), null,
                                                         null, null, 0.01, null, null, algorithm).keyIntervals();
            for (int i = 0; i < 500; i++) {
                var sample = algorithm.digest("sample " + i);
                var own = false;
                for (int ring = 0; ring < view.getRingCount(); ring++) {
                    var begin = view.hashFor(view.predecessor(ring, member), ring);
                    var end = view.hashFor(member, ring);
                    var afterBegin = begin.compareTo(sample) <= 0;
                    var beforeEnd = sample.compareTo(end) < 0;
                    own |= begin.compareTo(end) < 0 ? afterBegin && beforeEnd : afterBegin || beforeEnd;
                }
                assertEquals(own, intervals.test(sample), "member: %s sample: %s".formatted(member.getId(), i));
            }
        }
    }
}
