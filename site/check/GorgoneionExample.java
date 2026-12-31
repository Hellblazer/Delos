// Copyright (c) 2026, Hal Hildebrand. All rights reserved. GNU Affero General Public License
// For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
// This file is part of the Delos Distributed Systems Framework.

// The example of the Gorgoneion page. The page shows the parts between "page" and "end".
//   java -cp CLASSPATH_OF_GORGONEION_CLIENT check/GorgoneionExample.java
import com.google.protobuf.Any;
import com.google.protobuf.StringValue;
import com.hellblazer.delos.archipelago.*;
import com.hellblazer.delos.context.DynamicContext;
import com.hellblazer.delos.cryptography.*;
import com.hellblazer.delos.gorgoneion.*;
import com.hellblazer.delos.gorgoneion.client.*;
import com.hellblazer.delos.gorgoneion.client.client.comm.Admissions;
import com.hellblazer.delos.gorgoneion.client.client.comm.AdmissionsClient;
import com.hellblazer.delos.gorgoneion.comm.admissions.*;
import com.hellblazer.delos.gorgoneion.proto.*;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.stereotomy.*;
import com.hellblazer.delos.stereotomy.event.proto.AttachmentEvent;
import com.hellblazer.delos.stereotomy.event.proto.KERL_;
import com.hellblazer.delos.stereotomy.event.proto.KeyEvent_;
import com.hellblazer.delos.stereotomy.event.proto.Validations;
import com.hellblazer.delos.stereotomy.mem.*;
import com.hellblazer.delos.stereotomy.services.proto.ProtoEventObserver;
import io.grpc.stub.StreamObserver;

import java.security.SecureRandom;
import java.time.*;
import java.util.*;
import java.util.function.Predicate;

public class GorgoneionExample {
    static final MemKERL       kerl    = new MemKERL(DigestAlgorithm.DEFAULT);
    static final Set<Member>   enrolled = Collections.synchronizedSet(new HashSet<>());

// page
static final Any TOKEN =
    Any.pack(StringValue.of("a shared secret"));

static final Predicate<SignedAttestation> verifier =
    signed -> signed.getAttestation().getAttestation()
                    .equals(TOKEN);

static Gorgoneion admitting(ControlledIdentifierMember member,
                            DynamicContext<Member> context,
                            ProtoEventObserver observer,
                            Router router) {
    return Gorgoneion.builder()
        .member(member)
        .context(context)
        .router(router)
        .parameters(Parameters.newBuilder()
                              .setKerl(kerl).build())
        .verifier(verifier)
        .provisioner((credentials, validations) ->
            Any.pack(StringValue.of("welcome")))
        .observer(observer)
        .build();
}
// end
    static ProtoEventObserver store(Member member) {
        return new ProtoEventObserver() {
            public void publish(KERL_ log, List<Validations> validations) {
                enrolled.add(member);
            }

            public void publishAttachments(List<AttachmentEvent> attachments) {
            }

            public void publishEvents(List<KeyEvent_> events, List<Validations> validations) {
            }
        };
    }

    static String apply(int down, boolean known, boolean twice) throws Exception {
        enrolled.clear();
        var stereotomy = new StereotomyImpl(new MemKeyStore(), kerl, new SecureRandom());
        var name = UUID.randomUUID().toString();
        DynamicContext<Member> context = DynamicContext.newBuilder().setCardinality(10).build();
        var members = new ArrayList<ControlledIdentifierMember>();
        for (int i = 0; i < 10; i++) {
            members.add(new ControlledIdentifierMember(stereotomy.newIdentifier()));
            context.activate(members.get(i));
        }
        var joiner = new ControlledIdentifierMember(stereotomy.newIdentifier());
        var ident = joiner.getIdentifier().getIdentifier().toIdent();
        var validators = context.bftSubset(DigestAlgorithm.DEFAULT.digest(ident.toByteString()));
        var stopped = validators.stream().limit(down).toList();
        var contact = members.stream().filter(m -> !validators.contains(m)).findFirst().orElseThrow();
        var routers = new ArrayList<Router>();
        for (var m : members) {
            if (stopped.contains(m)) {
                continue;
            }
            var router = new LocalServer(name, m).router(ServerConnectionCache.newBuilder().setTarget(2));
            routers.add(router);
            admitting(m, context, store(m), router);
            router.start();
        }
        var router = new LocalServer(name, joiner).router(ServerConnectionCache.newBuilder().setTarget(2));
        routers.add(router);
        AdmissionsService none = new AdmissionsService() {
            public void apply(KERL_ a, Digest f, StreamObserver<SignedNonce> o, long s) {
            }

            public void register(Credentials c, Digest f, StreamObserver<Establishment> o, long s) {
            }
        };
        var admissions = router.create(joiner, context.getId(), none, ":admissions",
                                       r -> new AdmissionsServer(router.getClientIdentityProvider(), r, null),
                                       AdmissionsClient.getCreate(null), Admissions.getLocalLoopback(joiner));
        router.start();
        var link = admissions.connect(contact);
        var credentials = new Credentials[1];
        var watched = new Admissions() {
            public SignedNonce apply(KERL_ a, Duration t) { return link.apply(a, t); }
            public Establishment register(Credentials c, Duration t) { credentials[0] = c; return link.register(c, t); }
            public Member getMember() { return link.getMember(); }
            public void close() { }
        };
// page
var client = new GorgoneionClient(joiner, nonce -> TOKEN,
                                  Clock.systemUTC(), watched);
var result = client.apply(Duration.ofSeconds(10));
// end
        var said = down + " down: " + result.getClass().getSimpleName() + ", quorum " + context.quorum() + " of " + validators.size();
        if (result instanceof BootstrapResult.Success s) {
            said += ", validations " + s.establishment().getValidations().getValidationsCount() + ", stored by " + enrolled.size()
            + ", " + s.establishment().getProvisioning().unpack(StringValue.class).getValue();
            if (twice) {
                said += "; again: " + client.retryRegistration(credentials[0], Duration.ofSeconds(10));
            }
        } else {
            said += " " + result;
        }
        routers.forEach(r -> r.close(Duration.ZERO));
        return said;
    }

    public static void main(String[] args) throws Exception {
        for (int down = 0; down < 3; down++) {
            System.out.println(apply(down, true, down == 0));
        }
        System.exit(0);
    }
}
