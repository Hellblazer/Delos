/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */

import com.hellblazer.delos.context.Context;
import com.hellblazer.delos.context.DynamicContextImpl;
import com.hellblazer.delos.context.StaticContext;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.membership.MockMember;

import java.util.ArrayList;

/**
 * Prints what the Java chooses: members, rings, context, key, then the indices of the members chosen, in ring order.
 */
void main() {
    var algorithm = DigestAlgorithm.DEFAULT;
    for (int n : new int[] { 1, 2, 3, 4, 5, 6, 7, 9, 10, 13, 16, 20, 24, 30, 50, 100, 300, 1000 }) {
        for (int c = 0; c < 3; c++) {
            var id = algorithm.digest("context " + c);
            var members = new ArrayList<MockMember>();
            for (int i = 0; i < n; i++) {
                members.add(new MockMember(algorithm.digest("member " + i)));
            }
            var fixed = new StaticContext<>(id, 0.1, members, 3);
            var live = new DynamicContextImpl<MockMember>(id, Math.max(4, n), 0.1, 3);
            live.activate(members);
            for (int k = 0; k < (n > 100 ? 5 : 40); k++) {
                // every fourth point is the id of a member
                var key = k % 4 == 3 ? members.get(k % n).getId() : algorithm.digest("key " + k);
                var chosen = new ArrayList<>(fixed.bftSubset(key));
                if (!chosen.equals(new ArrayList<>(live.bftSubset(key)))) {
                    throw new AssertionError("static and dynamic differ");
                }
                IO.println(n + " " + fixed.getRingCount() + " " + c + " " + k + " " + String.join(",",
                    chosen.stream().map(m -> "" + members.indexOf(m)).toList()));
            }
        }
    }
}
