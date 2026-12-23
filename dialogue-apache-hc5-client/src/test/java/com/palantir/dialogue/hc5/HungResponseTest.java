/*
 * (c) Copyright 2026 Palantir Technologies Inc. All rights reserved.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.palantir.dialogue.hc5;

import static org.assertj.core.api.Assertions.assertThat;

import com.codahale.metrics.Meter;
import com.google.common.collect.Iterables;
import com.palantir.conjure.java.client.config.ClientConfiguration;
import com.palantir.conjure.java.config.ssl.SslSocketFactories;
import com.palantir.dialogue.Channel;
import com.palantir.dialogue.Request;
import com.palantir.dialogue.Response;
import com.palantir.dialogue.TestConfigurations;
import com.palantir.dialogue.TestEndpoint;
import io.undertow.Undertow;
import io.undertow.server.HttpHandler;
import io.undertow.server.HttpServerExchange;
import io.undertow.server.handlers.BlockingHandler;
import io.undertow.util.Headers;
import io.undertow.util.HttpString;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.Base64;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** Closing a response must not wait for a server which is slow to finish writing it, or never does. */
public final class HungResponseTest {

    private static final Duration READ_TIMEOUT = Duration.ofSeconds(5);
    private static final Duration MAX_CLOSE_DURATION = Duration.ofSeconds(2);
    private static final String TLS_SESSION_ID = "TlsSessionId";

    @ParameterizedTest
    @CsvSource({"0,false", "0,true", "1,false", "1,true"})
    public void server_stops_writing(int bytesBeforeHang, boolean chunked) throws Exception {
        CountDownLatch testComplete = new CountDownLatch(1);
        assertClosesPromptly(testComplete, chunked, out -> {
            for (int i = 0; i < bytesBeforeHang; i++) {
                out.write(7);
            }
            out.flush();
            testComplete.await();
        });
    }

    @ParameterizedTest
    @CsvSource({"false", "true"})
    public void server_trickles_data(boolean chunked) throws Exception {
        CountDownLatch testComplete = new CountDownLatch(1);
        // Each individual read succeeds quickly, but the response as a whole takes a long time.
        assertClosesPromptly(testComplete, chunked, out -> {
            // Bounded so that a regression fails the test rather than hanging it.
            for (int i = 0; i < 500 && !testComplete.await(20, TimeUnit.MILLISECONDS); i++) {
                out.write(7);
                out.flush();
            }
        });
    }

    private static void assertClosesPromptly(CountDownLatch testComplete, boolean chunked, BodyWriter firstResponse)
            throws Exception {
        AtomicInteger requests = new AtomicInteger();
        Undertow server = startServer(exchange -> {
            putSessionId(exchange);
            if (requests.getAndIncrement() == 0) {
                if (!chunked) {
                    exchange.getResponseHeaders().put(Headers.CONTENT_LENGTH, "1000");
                }
                firstResponse.write(exchange.getOutputStream());
            }
        });
        try {
            ClientConfiguration conf = clientConfiguration(server);
            Meter closedConnections = DialogueClientMetrics.of(conf.taggedMetricRegistry())
                    .connectionClosedPartiallyConsumedResponse("client");
            Channel channel = ApacheHttpClientChannels.create(conf, "client");

            Response hung = execute(channel);
            assertThat(hung.code()).isEqualTo(200);
            long beforeClose = System.nanoTime();
            hung.close();
            assertThat(Duration.ofNanos(System.nanoTime() - beforeClose)).isLessThan(MAX_CLOSE_DURATION);
            assertThat(closedConnections.getCount()).isOne();

            try (Response next = execute(channel)) {
                assertThat(next.code()).isEqualTo(200);
                assertThat(next.body()).isEmpty();
                assertThat(next.getFirstHeader(TLS_SESSION_ID))
                        .as("The connection to the hung response must not be reused")
                        .isNotEqualTo(hung.getFirstHeader(TLS_SESSION_ID));
            }
        } finally {
            testComplete.countDown();
            server.stop();
        }
    }

    @Test
    public void reused_connection_keeps_configured_read_timeout() throws Exception {
        AtomicInteger requests = new AtomicInteger();
        Undertow server = startServer(exchange -> {
            putSessionId(exchange);
            if (requests.getAndIncrement() > 0) {
                // Much longer than close is willing to wait, but well within the read timeout.
                Thread.sleep(1_000);
            }
            exchange.getOutputStream().write(new byte[300]);
        });
        try {
            ClientConfiguration conf = clientConfiguration(server);
            Channel channel = ApacheHttpClientChannels.create(conf, "client");

            Response unread = execute(channel);
            unread.close();

            try (Response next = execute(channel)) {
                assertThat(next.body()).hasBinaryContent(new byte[300]);
                assertThat(next.getFirstHeader(TLS_SESSION_ID))
                        .as("Small responses are drained so that the connection can be reused")
                        .isEqualTo(unread.getFirstHeader(TLS_SESSION_ID));
            }
        } finally {
            server.stop();
        }
    }

    private static Response execute(Channel channel) throws Exception {
        return channel.execute(TestEndpoint.POST, Request.builder().build()).get();
    }

    private static void putSessionId(HttpServerExchange exchange) {
        exchange.getResponseHeaders()
                .put(
                        HttpString.tryFromString(TLS_SESSION_ID),
                        Base64.getEncoder()
                                .encodeToString(
                                        exchange.getConnection().getSslSession().getId()));
    }

    private static ClientConfiguration clientConfiguration(Undertow server) {
        int port = ((InetSocketAddress)
                        Iterables.getOnlyElement(server.getListenerInfo()).getAddress())
                .getPort();
        return ClientConfiguration.builder()
                .from(TestConfigurations.create("https://localhost:" + port))
                .readTimeout(READ_TIMEOUT)
                .build();
    }

    private static Undertow startServer(HttpHandler handler) {
        Undertow server = Undertow.builder()
                .setHandler(new BlockingHandler(handler))
                .addHttpsListener(0, null, SslSocketFactories.createSslContext(TestConfigurations.SSL_CONFIG))
                .build();
        server.start();
        return server;
    }

    private interface BodyWriter {
        void write(OutputStream out) throws Exception;
    }
}
