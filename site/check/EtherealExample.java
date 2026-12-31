// Copyright (c) 2026, Hal Hildebrand. All rights reserved. GNU Affero General Public License
// For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
// This file is part of the Delos Distributed Systems Framework.

// The example of the Ethereal page. The page shows the parts between "page" and "end".
//   java -cp CLASSPATH_OF_ETHEREAL check/EtherealExample.java
import com.google.protobuf.ByteString;
import com.hellblazer.delos.archipelago.*;
import com.hellblazer.delos.cryptography.*;
import com.hellblazer.delos.ethereal.*;
import com.hellblazer.delos.ethereal.memberships.ChRbcGossip;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.stereotomy.*;
import com.hellblazer.delos.stereotomy.mem.*;

import java.security.SecureRandom;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.stream.*;

public class EtherealExample {
    static final List<Runnable> closing = new CopyOnWriteArrayList<>();

// page
static List<String> ordered(int pid, List<Member> members,
                            Router router) {
    var mine = new ConcurrentLinkedQueue<ByteString>();
    var ordered = new CopyOnWriteArrayList<String>();
    var member = (ControlledIdentifierMember) members.get(pid);
    for (int i = 0; i < 10; i++) {
        var item = "member " + pid + " item " + i;
        mine.add(ByteString.copyFromUtf8(item));
    }
    var config = Config.newBuilder()
        .setnProc((short) members.size()).setPid((short) pid)
        .setSigner(member).setNumberOfEpochs(-1).build();
    DataSource source = () ->
        mine.isEmpty() ? ByteString.EMPTY : mine.poll();
    var ethereal = new Ethereal(config, 1024 * 1024, source,
        (block, last) -> block.stream()
            .filter(item -> !item.isEmpty())
            .forEach(item -> ordered.add(item.toStringUtf8())),
        epoch -> {}, "member " + pid,
        members.toArray(Verifier[]::new));
    ethereal.whenLost(mine::addAll);
    var gossip = new ChRbcGossip(
        DigestAlgorithm.DEFAULT.digest("log"), member,
        members, ethereal.processor(), router, null,
        Executors.newSingleThreadScheduledExecutor());
    ethereal.start();
    router.start();
    gossip.start(Duration.ofMillis(10));
// end
        closing.add(() -> {
            gossip.stop();
            ethereal.stop();
            router.close(Duration.ZERO);
        });
// page
    return ordered;
}
// end

    static void run(int size, int running) throws Exception {
        var stereotomy = new StereotomyImpl(new MemKeyStore(), new MemKERL(DigestAlgorithm.DEFAULT), new SecureRandom());
        var members = IntStream.range(0, size)
                               .mapToObj(i -> (Member) new ControlledIdentifierMember(stereotomy.newIdentifier())).toList();
        var name = UUID.randomUUID().toString();
        var all = IntStream.range(0, running)
                           .mapToObj(i -> ordered(i, members, new LocalServer(name, (ControlledIdentifierMember) members.get(i))
                                                 .router(ServerConnectionCache.newBuilder()))).toList();
        for (int i = 0; i < 100 && all.stream().anyMatch(o -> o.size() < running * 10); i++) {
            Thread.sleep(100);
        }
        var first = all.getFirst();
        System.out.println(running + " of " + size + " running: " + all.stream().map(List::size).toList() + " items, the same order: "
                           + all.stream().allMatch(first::equals) + " " + first.stream().limit(5).toList());
        closing.forEach(Runnable::run);
        closing.clear();
    }

    public static void main(String[] args) throws Exception {
        run(4, 4);
        run(4, 3);
        run(4, 2);
        System.exit(0);
    }
}
