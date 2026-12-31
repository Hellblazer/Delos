// Copyright (c) 2026, Hal Hildebrand. All rights reserved. GNU Affero General Public License
// For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
// This file is part of the Delos Distributed Systems Framework.

// The example of the Thoth page. The page shows the parts between "page" and "end".
//   java -cp CLASSPATH_OF_THOTH check/ThothExample.java
import com.hellblazer.delos.archipelago.*;
import com.hellblazer.delos.context.DynamicContext;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.stereotomy.*;
import com.hellblazer.delos.stereotomy.mem.*;
import com.hellblazer.delos.thoth.KerlDHT;
import org.h2.jdbcx.JdbcConnectionPool;

import java.security.SecureRandom;
import java.time.Duration;
import java.util.*;

public class ThothExample {
// page
static final DigestAlgorithm digests = DigestAlgorithm.DEFAULT;

record Node(ControlledIdentifierMember member, Router router,
            KerlDHT dht) {}

static Node node(ControlledIdentifierMember member,
                 DynamicContext<Member> context) {
    var router = new LocalServer("example", member)
        .router(ServerConnectionCache.newBuilder());
    var pool = JdbcConnectionPool.create(
        "jdbc:h2:mem:" + member.getId(), "", "");
    var dht = new KerlDHT(Duration.ofMillis(5), context, member,
                          pool, digests, router,
                          Duration.ofSeconds(5), 0.0125, null);
    router.start();
    dht.start(Duration.ofMillis(100));
    return new Node(member, router, dht);
}
// end

    public static void main(String[] args) throws Exception {
// page
var local = new StereotomyImpl(new MemKeyStore(),
    new MemKERL(digests), new SecureRandom());
DynamicContext<Member> context = DynamicContext.newBuilder()
    .setCardinality(5).build();
var members = new ArrayList<ControlledIdentifierMember>();
for (int i = 0; i < 5; i++) {
    var member = new ControlledIdentifierMember(
        local.newIdentifier());
    members.add(member);
    context.activate(member);
}
var nodes = members.stream().map(m -> node(m, context)).toList();
// end
// page
var controller = new StereotomyImpl(new MemKeyStore(),
    nodes.get(0).dht().asKERL(), new SecureRandom());
var identifier = controller.newIdentifier();
identifier.rotate();

var kerl = nodes.get(1).dht().asKERL();
var state = kerl.getKeyState(identifier.getIdentifier());
System.out.println("event " + state.getSequenceNumber());
// end
        var ident = identifier.getIdentifier();
        var replicas = context.bftSubset(digests.digest(ident.toIdent().toByteString()));
        System.out.println(context.getRingCount() + " rings, " + replicas.size() + " replicas, quorum " + context.quorum());
        // stop replicas one after another, and rotate after each
        var running = new ArrayList<>(nodes);
        for (int down = 1; down <= 2; down++) {
            var gone = running.stream().filter(n -> replicas.contains(n.member()) && n != nodes.get(0) && n != nodes.get(1)).findFirst().orElseThrow();
            running.remove(gone);
            gone.dht().stop();
            gone.router().close(Duration.ZERO);
            try {
                identifier.rotate();
                nodes.get(1).dht().clearCache();
                System.out.println(down + " down: event " + kerl.getKeyState(ident).getSequenceNumber());
            } catch (Exception e) {
                System.out.println(down + " down: " + e.getClass().getSimpleName() + ": " + e.getMessage());
            }
        }
        System.exit(0);
    }
}
