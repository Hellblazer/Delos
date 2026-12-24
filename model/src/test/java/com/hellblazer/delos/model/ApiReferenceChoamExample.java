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
import com.hellblazer.delos.choam.Parameters;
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

    static void choam(Digest genesisViewId, SigningMember member, Context<? extends Member> context, View view,
                      Router router, SqlStateMachine state, List<Transaction> genesis) {
        // example:choam
        var params = Parameters.newBuilder().setGenesisViewId(genesisViewId).setGenerateGenesis(true);
        params.getProducer().ethereal().setSigner(member); // the key this node signs consensus units with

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
