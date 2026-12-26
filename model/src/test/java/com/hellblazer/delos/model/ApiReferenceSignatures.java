/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.model;

import com.chiralbehaviors.tron.Fsm;
import com.google.protobuf.ByteString;
import com.google.protobuf.Message;
import com.hellblazer.delos.archipelago.Router;
import com.hellblazer.delos.choam.CHOAM;
import com.hellblazer.delos.choam.Founding;
import com.hellblazer.delos.choam.Parameters;
import com.hellblazer.delos.choam.Session;
import com.hellblazer.delos.choam.proto.Join;
import com.hellblazer.delos.choam.proto.Transaction;
import com.hellblazer.delos.context.Context;
import com.hellblazer.delos.context.ViewChange;
import com.hellblazer.delos.cryptography.*;
import com.hellblazer.delos.cryptography.proto.Digeste;
import com.hellblazer.delos.delphinius.Oracle;
import com.hellblazer.delos.ethereal.Config;
import com.hellblazer.delos.ethereal.DataSource;
import com.hellblazer.delos.ethereal.Ethereal;
import com.hellblazer.delos.ethereal.Processor;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.membership.SigningMember;
import com.hellblazer.delos.state.Mutator;
import com.hellblazer.delos.state.SqlStateMachine;
import com.hellblazer.delos.state.proto.*;
import com.hellblazer.delos.stereotomy.*;
import com.hellblazer.delos.stereotomy.identifier.Identifier;
import com.hellblazer.delos.stereotomy.identifier.spec.IdentifierSpecification;
import com.hellblazer.delos.stereotomy.identifier.spec.RotationSpecification;
import org.joou.ULong;

import java.io.File;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * A call for each method that the "Key Methods" listings of docs/API_REFERENCE.md name. Compiled, never run: a listed
 * method that is renamed, removed or changes type breaks the build
 */
@SuppressWarnings({ "unused", "rawtypes", "unchecked" })
final class ApiReferenceSignatures {
    void choam(Digest id, Parameters.ProducerParameters producer, Context<? extends Member> context, SigningMember member,
               Router router, SqlStateMachine state, Function<Map<Digest, Join>, List<Transaction>> genesis,
               ViewChange change) {
        Parameters.Builder b = Parameters.newBuilder();
        b = b.setGenesisViewId(id);
        b = b.setFounding(new Founding(List.of(id), b.settings(genesis), id));
        b = b.setFoundWithoutStore(true);
        b = b.setGossipDuration(Duration.ZERO);
        b = b.setSubmitTimeout(Duration.ZERO);
        b = b.setProducer(producer);
        Parameters.ProducerParameters.newBuilder().setMaxBatchByteSize(1).setMaxBatchCount(1).setBatchInterval(Duration.ZERO);
        var r = Parameters.RuntimeParameters.newBuilder();
        r = r.setContext(context);
        r = r.setMember(member);
        r = r.setCommunications(router);
        r = r.setProcessor(state.getExecutor());
        r = r.setRestorer(state.getBootstrapper());
        r = r.setCheckpointer(state.getCheckpointer());
        r = r.setGenesisData(genesis);
        Parameters.RuntimeParameters rp = r.build();
        Parameters p = b.build(rp);
        CHOAM choam = new CHOAM(p);
        choam.start();
        choam.stop();
        boolean active = choam.active();
        Session session = choam.getSession();
        choam.rotateViewKeys(change);
    }

    void session(Session session, Message m) throws Exception {
        CompletableFuture<Object> a = session.submit(m, Duration.ZERO);
        CompletableFuture<Object> b = session.submit(m, 1, Duration.ZERO);
        int n = session.submitted();
        session.cancelAll();
    }

    void sql(Digest id, File dir, Session session, Batch batch, BatchUpdate update, Call call, Migration migration)
    throws Exception {
        var state = new SqlStateMachine(id, "url", new Properties(), dir);
        SqlStateMachine.TxnExec exec = state.getExecutor();
        Function<ULong, File> checkpointer = state.getCheckpointer();
        var bootstrapper = state.getBootstrapper();
        Mutator mutator = state.getMutator(session);
        java.sql.Connection c = state.newConnection();
        SqlStateMachine.Current current = state.getCurrentBlock();
        state.close();
        CompletableFuture<int[]> a = mutator.execute(batch, Duration.ZERO);
        CompletableFuture<int[]> b = mutator.execute(update, Duration.ZERO);
        CompletableFuture<?> d = mutator.execute(call, Duration.ZERO);
        CompletableFuture<Boolean> e = mutator.execute(migration, Duration.ZERO);
        CompletableFuture<int[]> f = mutator.execute(batch, 0, Duration.ZERO);
        CompletableFuture<int[]> g2 = mutator.execute(update, 0, Duration.ZERO);
        CompletableFuture<?> h = mutator.execute(call, 0, Duration.ZERO);
        CompletableFuture<Boolean> i = mutator.execute(migration, 0, Duration.ZERO);
        Batch s = Mutator.batch("a", "b");
        BatchUpdate u = mutator.batchOf("sql", List.of(List.of(1)));
        Call k = mutator.call("sql", 1, 2);
        Migration g = Mutator.update(Mutator.changeLog(ByteString.EMPTY, "root"));
    }

    void digest(Digest d, Digeste de) {
        Digest a = DigestAlgorithm.DEFAULT.digest(new byte[0]);
        byte[] bytes = d.getBytes();
        DigestAlgorithm alg = d.getAlgorithm();
        Digeste out = d.toDigeste();
        Digest from = Digest.from(de);
        String q = QualifiedBase64.qb64(d);
        Digest parsed = QualifiedBase64.digest(q);
        boolean eq = d.equals(a);
        int c = d.compareTo(a);
    }

    void signing(Signer signer, Verifier verifier) {
        JohnHancock a = signer.sign(new byte[0], new byte[0]);
        JohnHancock b = signer.sign("s");
        SignatureAlgorithm alg = signer.algorithm();
        boolean x = verifier.verify(a, new byte[0]);
        boolean y = verifier.verify(b, "s");
    }

    <T extends Member> void context(Context<T> context, Digest d) {
        Digest id = context.getId();
        var all = context.allMembers();
        T m = context.getMember(d);
        boolean is = context.isMember(d);
        int size = context.size();
        int card = context.cardinality();
        short rings = context.getRingCount();
        int tolerance = context.toleranceLevel();
        int majority = context.majority();
        SequencedSet<T> subset = context.bftSubset(d);
    }

    <T extends Identifier> void stereotomy(Stereotomy stereotomy, IdentifierSpecification.Builder<T> spec, T identifier,
                                           EventCoordinates coordinates, KeyCoordinates keys,
                                           RotationSpecification.Builder rotation) {
        var a = stereotomy.newIdentifier();
        ControlledIdentifier<T> b = stereotomy.newIdentifier(spec);
        ControlledIdentifier<T> c = stereotomy.controlOf(identifier);
        KeyState k = stereotomy.getKeyState(coordinates);
        Verifier v = stereotomy.getVerifier(keys);
        b.rotate();
        b.rotate(rotation);
        Signer signer = b.getSigner();
        var kerl = b.getKerl();
    }

    <C, T> void tron(C context, Class<T> transitions, Enum<?> initial, T next) {
        Fsm<C, T> fsm = Fsm.construct(context, transitions, initial, true);
        T t = fsm.getTransitions();
        T current = fsm.getCurrentState();
        T previous = fsm.getPreviousState();
        C c = fsm.getContext();
        T pushed = fsm.push(next);
        T popped = fsm.pop();
    }

    void oracle(Oracle oracle, Oracle.Assertion assertion, Oracle.Subject subject, Oracle.Object object,
                Oracle.Relation relation) throws Exception {
        CompletableFuture<Oracle.Asserted> a = oracle.add(assertion);
        CompletableFuture<ULong> d = oracle.delete(assertion);
        oracle.map(subject, subject);
        oracle.map(relation, relation);
        oracle.map(object, object);
        boolean x = oracle.check(assertion);
        boolean y = oracle.check(assertion, ULong.valueOf(1));
        List<Oracle.Subject> e = oracle.expand(object);
        List<Oracle.Subject> r = oracle.read(object, object);
        Oracle.Namespace ns = Oracle.namespace("n");
        Oracle.Subject s = ns.subject("s");
        Oracle.Object o = ns.object("o", relation);
        Oracle.Relation rl = ns.relation("r");
        Oracle.Assertion as = s.assertion(o);
    }

    void ethereal(Config.Builder config, SigningMember member, DataSource ds, Verifier[] verifiers) {
        Config c = Config.newBuilder().setnProc((short) 4).setPid((short) 0).setSigner(member).build();
        BiConsumer<List<ByteString>, Boolean> blocker = (units, last) -> {
        };
        Consumer<Integer> epoch = e -> {
        };
        var ethereal = new Ethereal(c, 1, ds, blocker, epoch, "label", verifiers);
        ethereal.start();
        ethereal.stop();
        ethereal.completeIt();
        Processor processor = ethereal.processor();
        ByteString data = ds.getData();
    }
}
