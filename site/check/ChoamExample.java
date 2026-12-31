// Copyright (c) 2026, Hal Hildebrand. All rights reserved. GNU Affero General Public License
// For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
// This file is part of the Delos Distributed Systems Framework.

// The example of the CHOAM page. The page shows the parts between "page" and "end".
//   java -cp CLASSPATH_OF_CHOAM check/ChoamExample.java
import com.google.protobuf.StringValue;
import com.hellblazer.delos.archipelago.*;
import com.hellblazer.delos.choam.*;
import com.hellblazer.delos.choam.Parameters.RuntimeParameters;
import com.hellblazer.delos.choam.proto.Transaction;
import com.hellblazer.delos.context.DynamicContext;
import com.hellblazer.delos.cryptography.*;
import com.hellblazer.delos.membership.*;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.stereotomy.*;
import com.hellblazer.delos.stereotomy.mem.*;

import java.security.SecureRandom;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.stream.*;

public class ChoamExample {
// page
static class Log implements TransactionExecutor {
    final List<String> lines = new CopyOnWriteArrayList<>();

    @Override
    @SuppressWarnings({ "rawtypes", "unchecked" })
    public void execute(int index, Digest hash, Transaction tx,
                        CompletableFuture result) {
        try {
            var line = StringValue.parseFrom(tx.getContent());
            lines.add(line.getValue());
            if (result != null) { // this member submitted it
                result.complete(lines.size());
            }
        } catch (Exception e) {
            if (result != null) {
                result.completeExceptionally(e);
            }
        }
    }
}

static CHOAM member(SigningMember member, List<Member> founders,
                    DynamicContext<Member> context, Router router,
                    Log log) {
    var parameters = Parameters.newBuilder()
                               .setFoundWithoutStore(true);
    parameters.setFounding(Founding.of(founders,
        parameters.settings(joins -> List.of()),
        DigestAlgorithm.DEFAULT.digest("example")));
    parameters.getProducer().ethereal().setSigner(member);
    return new CHOAM(parameters.build(
        RuntimeParameters.newBuilder()
            .setMember(member)
            .setContext(context)
            .setCommunications(router)
            .setProcessor(log)
            .setRestorer(RuntimeParameters.NOOP_RESTORER)
            .build()));
}
// end

    public static void main(String[] args) throws Exception {
        var stereotomy = new StereotomyImpl(new MemKeyStore(), new MemKERL(DigestAlgorithm.DEFAULT), new SecureRandom());
        var members = IntStream.range(0, 4).mapToObj(i -> (Member) new ControlledIdentifierMember(stereotomy.newIdentifier())).toList();
        var name = UUID.randomUUID().toString();
        var routers = new ArrayList<Router>();
        var chains = new ArrayList<CHOAM>();
        var logs = new ArrayList<Log>();
        for (var m : members) {
            DynamicContext<Member> context = DynamicContext.newBuilder().setBias(3).setCardinality(4).build();
            members.forEach(context::activate);
            var router = new LocalServer(name, (SigningMember) m).router(ServerConnectionCache.newBuilder().setTarget(8));
            var log = new Log();
            routers.add(router);
            logs.add(log);
            chains.add(member((SigningMember) m, members, context, router, log));
        }
        routers.forEach(Router::start);
        chains.forEach(CHOAM::start);
        for (int i = 0; i < 300 && !chains.stream().allMatch(CHOAM::active); i++) {
            Thread.sleep(100);
        }
        var choam = chains.getFirst();
// page
CompletableFuture<Integer> result = choam.getSession()
    .submit(StringValue.of("hello"), Duration.ofSeconds(30));
System.out.println("line " + result.get());
// end
        for (int down = 0; down < 3; down++) {
            if (down > 0) {
                chains.get(4 - down).stop();
                routers.get(4 - down).close(Duration.ZERO);
            }
            CompletableFuture<Integer> next = choam.getSession().submit(StringValue.of(down + " down"), Duration.ofSeconds(12));
            try {
                System.out.println(down + " down: line " + next.get());
            } catch (ExecutionException e) {
                System.out.println(down + " down: " + e.getCause());
            }
            Thread.sleep(2000);
            System.out.println(logs.stream().map(l -> l.lines).toList());
        }
        System.exit(0);
    }
}
