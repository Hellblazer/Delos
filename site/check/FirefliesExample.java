/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */

import com.hellblazer.delos.archipelago.*;
import com.hellblazer.delos.context.*;
import com.hellblazer.delos.cryptography.*;
import com.hellblazer.delos.fireflies.*;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.stereotomy.*;
import com.hellblazer.delos.stereotomy.identifier.SelfAddressingIdentifier;
import com.hellblazer.delos.stereotomy.mem.*;

import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

// The example of fireflies.html, which shows the parts between the marks
// page
static final MemKERL log = new MemKERL(DigestAlgorithm.DEFAULT);
static final Stereotomy stereotomy =
    new StereotomyImpl(new MemKeyStore(), log, new SecureRandom());

record Node(View.Seed seed, Router router, View view) {}

Node node() {
    var identity = stereotomy.newIdentifier();
    var member = new ControlledIdentifierMember(identity);
    var router = new LocalServer("example", member)
        .router(ServerConnectionCache.newBuilder());
    router.start();
    DynamicContext<View.Participant> context = DynamicContext
        .<View.Participant>newBuilder().setCardinality(5).build();
    var view = new View(context, member, "0",
        EventValidation.NONE, Verifiers.from(log), router,
        Parameters.newBuilder().build(),
        DigestAlgorithm.DEFAULT, null);
    return new Node(new View.Seed(identity.getIdentifier(), "0"),
                    router, view);
}
// end

void main() throws Exception {
// page
var gossip = Duration.ofMillis(20);
var first = node();
first.view.register("app", change -> System.out.println(
    change.context().size() + " members, "
    + change.joining().size() + " joined, "
    + change.leaving().size() + " left"));
first.view.start(() -> {}, gossip, List.of());

var others = new ArrayList<Node>();
for (int i = 0; i < 4; i++) {
    var next = node();
    next.view.start(() -> {}, gossip, List.of(first.seed));
    others.add(next);
}
// end
    await(first, 5);
// page

// later: one member stops
var last = others.getLast();
last.view.stop();
last.router.close(Duration.ZERO);
// end
    await(first, 4);
    System.exit(0);
}

void await(Node node, int size) throws InterruptedException {
    for (int i = 0; i < 400 && node.view.getContext().size() != size; i++) {
        Thread.sleep(100);
    }
    Thread.sleep(500);
}
