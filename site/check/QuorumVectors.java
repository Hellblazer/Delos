// Copyright (c) 2026, Hal Hildebrand. All rights reserved. GNU Affero General Public License
// For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
// This file is part of the Delos Distributed Systems Framework.

// The quorums of Delos for groups of 4 to 400:
//   java -cp CLASSPATH_OF_ETHEREAL check/QuorumVectors.java > quorums.txt && node check/quorums.mjs quorums.txt
import com.hellblazer.delos.context.Context;
import com.hellblazer.delos.ethereal.Config;

public class QuorumVectors {
    public static void main(String[] args) {
        for (int n = 4; n <= 400; n++) {
            System.out.println("V " + n + " " + Context.toleranceLevel(n, 3) + " " + Config.quorum(n, 3));
        }
    }
}
