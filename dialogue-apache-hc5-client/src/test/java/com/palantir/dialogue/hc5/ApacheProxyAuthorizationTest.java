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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.common.base.Throwables;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.Iterables;
import com.google.common.io.ByteStreams;
import com.palantir.conjure.java.api.config.service.BasicCredentials;
import com.palantir.conjure.java.client.config.ClientConfiguration;
import com.palantir.conjure.java.client.config.HttpsProxies;
import com.palantir.conjure.java.config.ssl.SslSocketFactories;
import com.palantir.dialogue.Channel;
import com.palantir.dialogue.Request;
import com.palantir.dialogue.RequestBody;
import com.palantir.dialogue.Response;
import com.palantir.dialogue.TestConfigurations;
import com.palantir.dialogue.TestEndpoint;
import com.palantir.dialogue.core.DialogueChannel;
import io.undertow.Undertow;
import io.undertow.server.HttpHandler;
import io.undertow.server.HttpServerExchange;
import io.undertow.server.handlers.BlockingHandler;
import io.undertow.server.handlers.ConnectHandler;
import io.undertow.server.handlers.ResponseCodeHandler;
import io.undertow.util.Headers;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.SocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import javax.net.ssl.SSLContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Exercises a real CONNECT tunnel to an HTTPS target through a proxy that expects credentials on the first CONNECT
 * instead of answering with a 407 challenge.
 */
final class ApacheProxyAuthorizationTest {
    private static final String REQUEST_BODY = "Hello, World";
    private static final Request REQUEST = Request.builder()
            .body(new RequestBody() {
                @Override
                public void writeTo(OutputStream output) throws IOException {
                    output.write(REQUEST_BODY.getBytes(StandardCharsets.UTF_8));
                }

                @Override
                public String contentType() {
                    return "text/plain";
                }

                @Override
                public boolean repeatable() {
                    return true;
                }

                @Override
                public void close() {}
            })
            .build();

    private final List<Optional<String>> connectAuthorizations = new CopyOnWriteArrayList<>();
    private final List<Optional<String>> targetProxyAuthorizations = new CopyOnWriteArrayList<>();
    private volatile HttpHandler proxyHandler;
    private volatile boolean closeTargetConnections;

    private Undertow server;
    private Undertow proxyServer;
    private int serverPort;
    private int proxyPort;
    private int httpsProxyPort;

    @BeforeEach
    void beforeEach() {
        SSLContext sslContext = SslSocketFactories.createSslContext(TestConfigurations.SSL_CONFIG);
        server = Undertow.builder()
                .setHandler(new BlockingHandler(exchange -> {
                    targetProxyAuthorizations.add(header(exchange, Headers.PROXY_AUTHORIZATION_STRING));
                    String body =
                            new String(ByteStreams.toByteArray(exchange.getInputStream()), StandardCharsets.UTF_8);
                    assertThat(body).isEqualTo(REQUEST_BODY);
                    if (closeTargetConnections) {
                        exchange.setPersistent(false);
                    }
                    exchange.getResponseSender().send("server");
                }))
                .addHttpsListener(0, null, sslContext)
                .build();
        server.start();
        serverPort = ((InetSocketAddress)
                        Iterables.getOnlyElement(server.getListenerInfo()).getAddress())
                .getPort();
        proxyServer = Undertow.builder()
                .setHandler(exchange -> {
                    connectAuthorizations.add(header(exchange, Headers.PROXY_AUTHORIZATION_STRING));
                    proxyHandler.handleRequest(exchange);
                })
                .addHttpListener(0, null)
                .addHttpsListener(0, null, sslContext)
                .build();
        proxyServer.start();
        proxyPort = proxyPort("http");
        httpsProxyPort = proxyPort("https");
    }

    @AfterEach
    void afterEach() {
        try {
            server.stop();
        } finally {
            proxyServer.stop();
        }
    }

    @Test
    void sends_credential_on_first_connect_without_a_challenge() throws Exception {
        sendsCredentialOnFirstConnect(proxySelector(proxyPort, false));
    }

    @Test
    void sends_credential_on_first_connect_without_a_challenge_httpsProxy() throws Exception {
        sendsCredentialOnFirstConnect(proxySelector(httpsProxyPort, true));
    }

    private void sendsCredentialOnFirstConnect(ProxySelector proxySelector) throws Exception {
        proxyHandler = tunnel();
        Channel channel = channel(config(proxySelector, 0), () -> "Bearer token-1");

        assertSuccess(channel);

        assertThat(connectAuthorizations).containsExactly(Optional.of("Bearer token-1"));
        assertThat(targetProxyAuthorizations)
                .as("credential is not sent through the tunnel to the target")
                .containsExactly(Optional.empty());
    }

    @Test
    void static_credentials_are_never_sent_when_the_proxy_does_not_challenge() throws Exception {
        proxyHandler = tunnel();
        ClientConfiguration conf = ClientConfiguration.builder()
                .from(config(proxySelector(proxyPort, false), 0))
                .proxyCredentials(BasicCredentials.of("", "token-1"))
                .build();

        assertSuccess(ApacheHttpClientChannels.create(conf, "static-credentials"));

        assertThat(connectAuthorizations).containsExactly(Optional.empty());
    }

    @Test
    void each_new_tunnel_gets_the_current_credential() throws Exception {
        proxyHandler = tunnel();
        closeTargetConnections = true;
        AtomicInteger tokens = new AtomicInteger();
        Channel channel =
                channel(config(proxySelector(proxyPort, false), 0), () -> "Bearer token-" + tokens.incrementAndGet());

        assertSuccess(channel);
        assertSuccess(channel);

        assertThat(connectAuthorizations).containsExactly(Optional.of("Bearer token-1"), Optional.of("Bearer token-2"));
    }

    @Test
    void pooled_tunnel_is_reused_without_a_new_credential() throws Exception {
        proxyHandler = tunnel();
        AtomicInteger tokens = new AtomicInteger();
        Channel channel =
                channel(config(proxySelector(proxyPort, false), 0), () -> "Bearer token-" + tokens.incrementAndGet());

        assertSuccess(channel);
        assertSuccess(channel);

        assertThat(connectAuthorizations).containsExactly(Optional.of("Bearer token-1"));
    }

    @Test
    void rejected_credential_is_reported_and_the_retry_uses_a_fresh_one() throws Exception {
        proxyHandler = exchange -> {
            if (header(exchange, Headers.PROXY_AUTHORIZATION_STRING).equals(Optional.of("Bearer expired"))) {
                exchange.getResponseHeaders().put(Headers.PROXY_AUTHENTICATE, "Basic realm=\"test\"");
                exchange.setStatusCode(407);
                exchange.endExchange();
                return;
            }
            tunnel().handleRequest(exchange);
        };
        List<String> rejected = new CopyOnWriteArrayList<>();
        ProxyAuthorizationProvider provider = new ProxyAuthorizationProvider() {
            private volatile String token = "Bearer expired";

            @Override
            public String proxyAuthorization() {
                return token;
            }

            @Override
            public void onProxyAuthorizationRejected(String rejectedValue) {
                rejected.add(rejectedValue);
                token = "Bearer fresh";
            }
        };
        Channel channel = channel(config(proxySelector(proxyPort, false), 1), provider);

        assertSuccess(channel);

        assertThat(rejected).containsExactly("Bearer expired");
        assertThat(connectAuthorizations).containsExactly(Optional.of("Bearer expired"), Optional.of("Bearer fresh"));
    }

    @Test
    void rejected_credential_fails_with_refusal_once_retries_are_exhausted() throws Exception {
        proxyHandler = exchange -> {
            exchange.setStatusCode(407);
            exchange.getResponseSender().send("denied");
        };
        Channel channel = channel(config(proxySelector(proxyPort, false), 0), () -> "Bearer token-1");

        ProxyConnectRefusedException refusal = refusal(channel);

        assertThat(refusal.responseBody()).isEqualTo("denied");
        assertThat(targetProxyAuthorizations).as("target was never reached").isEmpty();
    }

    @Test
    void failing_rejection_handler_does_not_hide_the_refusal() throws Exception {
        proxyHandler = exchange -> {
            exchange.setStatusCode(407);
            exchange.endExchange();
        };
        RuntimeException handlerFailure = new RuntimeException("handler failed");
        ProxyAuthorizationProvider provider = new ProxyAuthorizationProvider() {
            @Override
            public String proxyAuthorization() {
                return "Bearer token-1";
            }

            @Override
            public void onProxyAuthorizationRejected(String _rejectedValue) {
                throw handlerFailure;
            }
        };
        Channel channel = channel(config(proxySelector(proxyPort, false), 0), provider);

        ProxyConnectRefusedException refusal = refusal(channel);

        assertThat(refusal.getSuppressed()).contains(handlerFailure);
    }

    @Test
    void other_refusals_are_returned_as_the_proxys_response_and_not_retried() throws Exception {
        proxyHandler = exchange -> {
            exchange.setStatusCode(403);
            exchange.getResponseSender().send("denied");
        };
        Channel channel = channel(config(proxySelector(proxyPort, false), 2), () -> "Bearer token-1");

        try (Response response = channel.execute(TestEndpoint.POST, REQUEST).get()) {
            assertThat(response.code()).isEqualTo(403);
        }

        assertThat(connectAuthorizations).containsExactly(Optional.of("Bearer token-1"));
        assertThat(targetProxyAuthorizations).as("target was never reached").isEmpty();
    }

    @Test
    void unavailable_proxy_is_retried() throws Exception {
        AtomicInteger connects = new AtomicInteger();
        proxyHandler = exchange -> {
            if (connects.getAndIncrement() == 0) {
                exchange.setStatusCode(503);
                exchange.endExchange();
                return;
            }
            tunnel().handleRequest(exchange);
        };
        Channel channel = channel(config(proxySelector(proxyPort, false), 1), () -> "Bearer token-1");

        assertSuccess(channel);

        assertThat(connects).hasValue(2);
    }

    @Test
    void credential_failure_is_retried() throws Exception {
        proxyHandler = tunnel();
        AtomicInteger calls = new AtomicInteger();
        Channel channel = channel(config(proxySelector(proxyPort, false), 1), () -> {
            if (calls.getAndIncrement() == 0) {
                throw new IOException("credential unavailable");
            }
            return "Bearer token-1";
        });

        assertSuccess(channel);

        assertThat(connectAuthorizations).containsExactly(Optional.of("Bearer token-1"));
    }

    @Test
    void cannot_combine_with_static_proxy_credentials() {
        ClientConfiguration conf = ClientConfiguration.builder()
                .from(config(proxySelector(proxyPort, false), 0))
                .proxyCredentials(BasicCredentials.of("user", "password"))
                .build();

        assertThatThrownBy(() -> ApacheHttpClientChannels.clientBuilder()
                        .clientConfiguration(conf)
                        .clientName("both")
                        .proxyAuthorization(() -> "Bearer token-1")
                        .build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("proxyAuthorization cannot be combined with proxyCredentials");
    }

    private ClientConfiguration config(ProxySelector proxySelector, int maxNumRetries) {
        return ClientConfiguration.builder()
                .from(TestConfigurations.create("https://localhost:" + serverPort))
                .maxNumRetries(maxNumRetries)
                .backoffSlotSize(Duration.ofMillis(1))
                .proxy(proxySelector)
                .build();
    }

    private static Channel channel(ClientConfiguration conf, ProxyAuthorizationProvider provider) {
        ApacheHttpClientChannels.CloseableClient client = ApacheHttpClientChannels.clientBuilder()
                .clientConfiguration(conf)
                .clientName("proxy-authorization")
                .proxyAuthorization(provider)
                .build();
        return DialogueChannel.builder()
                .channelName("proxy-authorization")
                .clientConfiguration(conf)
                .factory(args -> ApacheHttpClientChannels.createSingleUri(args, client))
                .build();
    }

    private static void assertSuccess(Channel channel) throws Exception {
        try (Response response = channel.execute(TestEndpoint.POST, REQUEST).get()) {
            assertThat(response.code()).isEqualTo(200);
            assertThat(response.body()).hasContent("server");
        }
    }

    private static ProxyConnectRefusedException refusal(Channel channel) throws InterruptedException {
        ExecutionException failure;
        try (Response response = channel.execute(TestEndpoint.POST, REQUEST).get()) {
            throw new AssertionError("Expected the CONNECT to be refused, got status " + response.code());
        } catch (ExecutionException e) {
            failure = e;
        }
        return Throwables.getCausalChain(failure).stream()
                .filter(ProxyConnectRefusedException.class::isInstance)
                .map(ProxyConnectRefusedException.class::cast)
                .findFirst()
                .orElseThrow(() -> new AssertionError("Expected ProxyConnectRefusedException", failure));
    }

    private static HttpHandler tunnel() {
        return new ConnectHandler(ResponseCodeHandler.HANDLE_500);
    }

    private static Optional<String> header(HttpServerExchange exchange, String name) {
        return Optional.ofNullable(exchange.getRequestHeaders().getFirst(name));
    }

    private int proxyPort(String scheme) {
        return proxyServer.getListenerInfo().stream()
                .filter(info -> info.getProtcol().equals(scheme))
                .map(info -> ((InetSocketAddress) info.getAddress()).getPort())
                .findFirst()
                .orElseThrow();
    }

    private static ProxySelector proxySelector(int port, boolean httpsProxy) {
        return new ProxySelector() {
            @Override
            public List<Proxy> select(URI _uri) {
                InetSocketAddress addr = InetSocketAddress.createUnresolved("localhost", port);
                return ImmutableList.of(httpsProxy ? HttpsProxies.create(addr) : new Proxy(Proxy.Type.HTTP, addr));
            }

            @Override
            public void connectFailed(URI _uri, SocketAddress _sa, IOException _ioe) {}
        };
    }
}
