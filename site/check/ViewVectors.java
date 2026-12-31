/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */

import com.hellblazer.delos.context.DynamicContextImpl;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.fireflies.View;
import com.hellblazer.delos.membership.MockMember;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.Random;

/**
 * Prints what the Java answers. For a group with some members stopped: members, rings, votes that a view needs, group,
 * the stopped members, the observers, and for each stopped member who accuses it on each ring.
 */
void main() throws Exception {
    var algorithm = DigestAlgorithm.DEFAULT;
    var majority = View.class.getDeclaredMethod("viewMajority", int.class, int.class);
    majority.setAccessible(true);
    var random = new Random(666);
    for (int c = 0; c < 300; c++) {
        int n = 4 + random.nextInt(c % 10 == 0 ? 60 : 16);
        var members = new ArrayList<MockMember>();
        for (int i = 0; i < n; i++) {
            members.add(new MockMember(algorithm.digest("member " + i)));
        }
        var context = new DynamicContextImpl<MockMember>(algorithm.digest("context " + c), n, 0.1, 3);
        context.activate(members);
        var stopped = new HashSet<MockMember>();
        for (int i = 1 + random.nextInt(Math.min(6, n - 1)); i > 0; i--) {
            stopped.add(members.get(random.nextInt(n)));
        }
        var line = new StringBuilder(n + " " + context.getRingCount() + " "
                                     + majority.invoke(null, context.getRingCount(), context.toleranceLevel()) + " " + c + " ");
        line.append(String.join(",", stopped.stream().map(m -> "" + members.indexOf(m)).toList())).append(' ');
        line.append(String.join(",", context.bftSubset(algorithm.digest("view " + c)).stream().map(m -> "" + members.indexOf(m)).toList()));
        for (var s : stopped) {
            line.append(' ').append(members.indexOf(s)).append(':');
            for (int r = 0; r < context.getRingCount(); r++) {
                line.append(r == 0 ? "" : ",").append(members.indexOf(context.predecessor(r, s, m -> !stopped.contains(m))));
            }
        }
        IO.println(line);
    }
}
