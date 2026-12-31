// Copyright (c) 2026, Hal Hildebrand. All rights reserved. GNU Affero General Public License
// For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
// This file is part of the Delos Distributed Systems Framework.

// Random graphs, and the order that Ethereal gives them. check/order.mjs compares it with js/order.js.
//   java -cp CLASSES_AND_TEST_CLASSES_OF_ETHEREAL check/OrderVectors.java > order.txt
import com.hellblazer.delos.cryptography.*;
import com.hellblazer.delos.ethereal.*;
import com.hellblazer.delos.ethereal.linear.*;

import java.io.ByteArrayInputStream;
import java.nio.ByteBuffer;
import java.util.*;

public class OrderVectors {
    static String hex(Digest d) {
        return HexFormat.of().formatHex(d.getBytes());
    }

    static final LevelValues COINS = new LevelValues() {
        public int proofLength() { return 0; }
        public byte[] prove(int epoch, int level) { return new byte[0]; }
        public Digest value(Unit u) { return DigestAlgorithm.DEFAULT.digest("value " + u.creator() + "/" + u.level()); }
    };

    public static void main(String[] args) {
        var random = new Random(666);
        for (int run = 0; run < 400; run++) {
            int n = new int[] { 4, 5, 7, 10 }[run % 4], f = (n - 1) / 3, levels = 12 + random.nextInt(8);
            var text = new StringBuilder(n + "\n");
            var names = new HashMap<String, String>();
            for (int l = 0; l < levels; l++) {
                for (int pid = 0; pid < n; pid++) {
                    text.append(pid + "-" + l + "-0");
                    if (l > 0) {
                        // a quorum, or by chance more, of the level below, and of the others the unit before that
                        var others = new ArrayList<Integer>();
                        for (int o = 0; o < n; o++) if (o != pid) others.add(o);
                        // in some graphs the members favour some of the others, so that votes are split
                        Collections.shuffle(others, run % 3 == 0 ? new Random(run * 31 + pid % 2) : random);
                        var with = new HashSet<>(others.subList(0, n - f - 1 + random.nextInt(run % 2 == 0 ? 1 : f + 1)));
                        with.add(pid);
                        for (int o = 0; o < n; o++) {
                            if (with.contains(o)) text.append(" " + o + "-" + (l - 1) + "-0");
                            else if (l > 1) text.append(" " + o + "-" + (l - 2) + "-0");
                        }
                    }
                    text.append("\n");
                }
            }
            var dag = DagReader.readDag(new ByteArrayInputStream(text.toString().getBytes()), new DagFactory.TestDagFactory());
            System.out.println("g " + n + " " + levels);
            for (int l = 0; l < levels; l++) {
                for (var u : dag.unitsOnLevel(l)) {
                    var ps = new StringJoiner(",");
                    for (var p : u.parents()) ps.add(p == null ? "-" : String.valueOf(p.level()));
                    System.out.println("u " + u.creator() + " " + u.level() + " " + hex(u.hash()) + " " + ps);
                }
            }
            var conf = Config.newBuilder().setnProc((short) n).setLevelValues(COINS).build();
            var extender = new Extender(dag, conf);
            TimingRound last = null;
            for (;;) {
                var next = extender.nextRound(last);
                if (next == null || next.equals(last)) break;
                last = next;
                var tu = next.currentTU();
                var order = new ArrayList<Integer>();
                for (int p = 0; p < n; p++) order.add(p);
                order.sort(Comparator.comparing(p -> DigestAlgorithm.DEFAULT.digest(
                    ByteBuffer.allocate(10).putLong(tu.hash().fold()).putShort((short) (int) p).array())));
                System.out.println("t " + hex(tu.hash()) + " " + String.join(",", order.stream().map(String::valueOf).toList()) + " "
                    + String.join(",", next.orderedUnits(DigestAlgorithm.DEFAULT, "").stream().map(u -> u.creator() + "-" + u.level()).toList()));
            }
        }
    }
}
