/*
 * Copyright (c) 2020, salesforce.com, inc.
 * All rights reserved.
 * SPDX-License-Identifier: BSD-3-Clause
 * For full license text, see the LICENSE file in the repo root or https://opensource.org/licenses/BSD-3-Clause
 */
package com.hellblazer.delos.archipelago;

import com.netflix.concurrency.limits.Limiter;
import com.netflix.concurrency.limits.limit.FixedLimit;
import com.netflix.concurrency.limits.grpc.client.ConcurrencyLimitClientInterceptor;
import com.netflix.concurrency.limits.grpc.client.GrpcClientLimiterBuilder;
import com.netflix.concurrency.limits.grpc.client.GrpcClientRequestContext;
import com.hellblazer.delos.comm.grpc.ClientContextSupplier;
import com.hellblazer.delos.cryptography.ssl.CertificateValidator;
import io.grpc.ClientInterceptor;
import io.grpc.ManagedChannel;
import io.grpc.Status;
import io.grpc.netty.NettyChannelBuilder;
import io.netty.channel.ChannelOption;
import io.netty.handler.ssl.ClientAuth;

import java.net.SocketAddress;
import java.time.Duration;
import java.util.List;

/**
 * @author hal.hildebrand
 */
public class MtlsClient {

    /**
     * To a host that is cut off a system tries again after 1, 3, 7 and 15 seconds. If the host comes back right after one of
     * these, all calls wait for the next, so the try is given up before the pauses get longer than a few seconds. Calls then
     * fail at once, and the next one connects again, see {@link ServerConnectionCache}. This is without the handshake, which
     * comes after. It is as long as a call of Fireflies waits, and not shorter: a member to which calls fail is accused at
     * once, so the members would remove one that is cut off sooner.
     */
    static final  Duration       CONNECT_TIMEOUT = Duration.ofSeconds(5);

    private final ManagedChannel channel;

    public MtlsClient(SocketAddress address, ClientAuth clientAuth, String alias, ClientContextSupplier supplier,
                      CertificateValidator validator) {
        this(address, clientAuth, alias, supplier, validator, List.of());
    }

    MtlsClient(SocketAddress address, ClientAuth clientAuth, String alias, ClientContextSupplier supplier,
               CertificateValidator validator, List<ClientInterceptor> interceptors) {

        // Not one that adapts to the time of the answers: quick and slow services share the connection
        Limiter<GrpcClientRequestContext> limiter = new GrpcClientLimiterBuilder().limit(
        FixedLimit.of(RouterImpl.MAX_CALLS)).blockOnLimit(false).build();
        channel = NettyChannelBuilder.forAddress(address)
                                     //                                     .executor(executor)
                                     .withOption(ChannelOption.TCP_NODELAY, true)
                                     .withOption(ChannelOption.CONNECT_TIMEOUT_MILLIS,
                                                 (int) CONNECT_TIMEOUT.toMillis())
                                     .sslContext(supplier.forClient(clientAuth, alias, validator, MtlsServer.TL_SV1_3))
                                     .intercept(interceptors)
                                     .intercept(new ConcurrencyLimitClientInterceptor(limiter,
                                                                                      () -> Status.RESOURCE_EXHAUSTED.withDescription(
                                                                                      "Client side concurrency limit exceeded")))
                                     .build();

    }

    public ManagedChannel getChannel() {
        return channel;
    }

    public void stop() {
        channel.shutdown();
    }
}
