/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.choam.comm;

import com.google.protobuf.Empty;
import com.hellblazer.delos.archipelago.RoutableService;
import com.hellblazer.delos.choam.proto.BlockCertifierGrpc.BlockCertifierImplBase;
import com.hellblazer.delos.choam.proto.Uncertified;
import com.hellblazer.delos.choam.proto.Validations;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.protocols.ClientIdentity;
import io.grpc.stub.StreamObserver;

/**
 * @author hal.hildebrand
 */
public class BlockCertifierServer extends BlockCertifierImplBase {
    private final ClientIdentity                         identity;
    private final RoutableService<BlockCertifierService> router;

    public BlockCertifierServer(ClientIdentity identity, RoutableService<BlockCertifierService> router) {
        this.identity = identity;
        this.router = router;
    }

    @Override
    public void certify(Validations request, StreamObserver<Empty> responseObserver) {
        Digest from = identity.getFrom();
        if (from == null) {
            responseObserver.onError(new IllegalStateException("Member has been removed"));
            return;
        }
        router.evaluate(responseObserver, s -> {
            s.certify(request, from);
            responseObserver.onNext(Empty.getDefaultInstance());
            responseObserver.onCompleted();
        });
    }

    @Override
    public void lacking(Uncertified request, StreamObserver<Validations> responseObserver) {
        Digest from = identity.getFrom();
        if (from == null) {
            responseObserver.onError(new IllegalStateException("Member has been removed"));
            return;
        }
        router.evaluate(responseObserver, s -> {
            responseObserver.onNext(s.lacking(request, from));
            responseObserver.onCompleted();
        });
    }
}
