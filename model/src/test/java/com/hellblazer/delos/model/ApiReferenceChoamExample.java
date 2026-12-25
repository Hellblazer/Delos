/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.model;

import com.hellblazer.delos.archipelago.Router;
import com.hellblazer.delos.choam.CHOAM;
import com.hellblazer.delos.choam.Founding;
import com.hellblazer.delos.choam.Parameters;
import com.hellblazer.delos.choam.Parameters.MvStoreBuilder;
import com.hellblazer.delos.choam.proto.Transaction;
import com.hellblazer.delos.context.Context;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.fireflies.View;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.membership.SigningMember;
import com.hellblazer.delos.state.SqlStateMachine;

import java.util.List;

/**
 * The CHOAM example of docs/API_REFERENCE.md, compiled and not run: ApiReferenceClusterExamplesTest runs the same
 * sequence. The text between "// example:choam" and "// end:choam" is the document's block;
 * ApiReferenceSyncTest fails when the two differ
 */
final class ApiReferenceChoamExample {

    static void choam(List<Digest> founders, Digest nonce, SigningMember member, Context<? extends Member> context, View view,
                      Router router, SqlStateMachine state, List<Transaction> genesis, MvStoreBuilder store) {
        // example:choam
        var params = Parameters.newBuilder().setMvBuilder(store); // a founder needs a store that outlives it
        params.getProducer().ethereal().setSigner(member); // the key this node signs consensus units with

        // Who forms the first block: at least four members. Set it last, as it names the other settings and the genesis data.
        // The nonce tells one group of these members from the next. Work this out once for a group that is to last, and give
        // every node that one: see Founding.toProto and Founding.from
        params.setFounding(new Founding(founders, params.settings(joins -> genesis), nonce));

        var choam = new CHOAM(params.build(Parameters.RuntimeParameters.newBuilder()
                                                                      .setContext(context)   // view.getContext()
                                                                      .setMember(member)
                                                                      .setCommunications(router)
                                                                      .setProcessor(state.getExecutor()) // SqlStateMachine
                                                                      .setRestorer(state.getBootstrapper())
                                                                      .setCheckpointer(state.getCheckpointer())
                                                                      .setGenesisData(joins -> genesis) // List<Transaction>
                                                                      .build()));
        // CHOAM learns the membership from the View's view changes: register before view.start
        view.register("choam", choam::rotateViewKeys);
        choam.start();

        // Use it (via Session - see below)
        // end:choam
    }
}
