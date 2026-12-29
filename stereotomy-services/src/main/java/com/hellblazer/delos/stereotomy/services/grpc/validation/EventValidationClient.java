/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.stereotomy.services.grpc.validation;

import com.google.common.util.concurrent.ListenableFuture;
import com.google.protobuf.BoolValue;
import com.hellblazer.delos.archipelago.ManagedServerChannel;
import com.hellblazer.delos.archipelago.ServerConnectionCache.CreateClientCommunications;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.stereotomy.event.proto.KeyEvent_;
import com.hellblazer.delos.stereotomy.services.grpc.StereotomyMetrics;
import com.hellblazer.delos.stereotomy.services.grpc.proto.KeyEventContext;
import com.hellblazer.delos.stereotomy.services.grpc.proto.ValidatorGrpc;
import com.hellblazer.delos.stereotomy.services.grpc.proto.ValidatorGrpc.ValidatorFutureStub;
import com.hellblazer.delos.stereotomy.services.proto.ProtoEventValidation;

import java.io.IOException;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

/**
 * @author hal.hildebrand
 */
public class EventValidationClient implements EventValidationService {

    private final ManagedServerChannel channel;
    private final ValidatorFutureStub  client;
    private final StereotomyMetrics    metrics;
    private final Duration             timeout;

    /** @param timeout - how long a call waits for its answer */
    public EventValidationClient(ManagedServerChannel channel, Duration timeout, StereotomyMetrics metrics) {
        this.channel = channel;
        this.client = channel.wrap(ValidatorGrpc.newFutureStub(channel));
        this.metrics = metrics;
        this.timeout = timeout;
    }

    public static CreateClientCommunications<EventValidationService> getCreate(Duration timeout,
                                                                               StereotomyMetrics metrics) {
        return (c) -> {
            return new EventValidationClient(c, timeout, metrics);
        };

    }

    public static EventValidationService getLocalLoopback(ProtoEventValidation service, Member member) {
        return new EventValidationService() {

            @Override
            public void close() throws IOException {
            }

            @Override
            public Member getMember() {
                return member;
            }

            @Override
            public CompletableFuture<Boolean> validate(KeyEvent_ event) {
                return service.validate(event);
            }
        };
    }

    @Override
    public void close() {
        channel.release();
    }

    @Override
    public Member getMember() {
        return channel.getMember();
    }

    @Override
    public CompletableFuture<Boolean> validate(KeyEvent_ event) {
        var start = metrics == null ? 0L : System.nanoTime();
        var request = KeyEventContext.newBuilder().setKeyEvent(event).build();
        if (metrics != null) {
            metrics.recordOutboundBandwidth(request.getSerializedSize());
            metrics.recordOutboundValidatorRequest(request.getSerializedSize());
        }
        CompletableFuture<Boolean> f = new CompletableFuture<>();
        ListenableFuture<BoolValue> result = client.withDeadlineAfter(timeout.toNanos(), TimeUnit.NANOSECONDS)
                                                   .validate(request);
        result.addListener(() -> {
            boolean success;
            try {
                success = result.get().getValue();
            } catch (InterruptedException e) {
                f.completeExceptionally(e);
                return;
            } catch (ExecutionException e) {
                f.completeExceptionally(e.getCause());
                return;
            }
            if (metrics != null) {
                metrics.recordValidatorClientDuration(System.nanoTime() - start);
            }
            f.complete(success);
        }, r -> r.run());
        return f;
    }

}
