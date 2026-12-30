/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.archipelago;

import com.google.protobuf.Any;
import com.hellblazer.delos.test.proto.TestItGrpc;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.netty.GrpcSslContexts;
import io.netty.handler.ssl.ClientAuth;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.net.ssl.SSLException;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * @author hal.hildebrand
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
public class ConnectTimeoutTest {

    /** Else a call made while a host is cut off lasts for as long as it may, though the host is back meanwhile */
    @Test
    public void aCallToAHostThatTakesNoConnectionsFailsSoon() throws Exception {
        var held = new ArrayList<Socket>();
        try (var server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            var address = new InetSocketAddress(server.getInetAddress(), server.getLocalPort());
            fill(address, held);
            var client = new MtlsClient(address, ClientAuth.REQUIRE, "test", (_, _, _, _) -> {
                try {
                    return GrpcSslContexts.forClient().build();
                } catch (SSLException e) {
                    throw new IllegalStateException(e);
                }
            }, null);
            try {
                var stub = TestItGrpc.newBlockingStub(client.getChannel()).withDeadlineAfter(30, TimeUnit.SECONDS);
                var from = System.nanoTime();
                var failure = assertThrows(StatusRuntimeException.class, () -> stub.ping(Any.getDefaultInstance()));
                var took = System.nanoTime() - from;
                assertEquals(Status.Code.UNAVAILABLE, failure.getStatus().getCode(), failure.toString());
                assertTrue(took < 2 * MtlsClient.CONNECT_TIMEOUT.toNanos(), "took: " + took);
            } finally {
                client.getChannel().shutdownNow();
            }
        } finally {
            for (var socket : held) {
                socket.close();
            }
        }
    }

    /** Nobody accepts, so with the queue full the system answers no other try to connect */
    private static void fill(InetSocketAddress address, List<Socket> held) throws IOException {
        for (int i = 0; i < 50; i++) {
            var socket = new Socket();
            held.add(socket);
            try {
                socket.connect(address, 300);
            } catch (SocketTimeoutException e) {
                return;
            }
        }
        throw new IllegalStateException("All connections were taken");
    }
}
