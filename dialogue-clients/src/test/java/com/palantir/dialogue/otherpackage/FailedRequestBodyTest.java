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

package com.palantir.dialogue.otherpackage;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import com.fasterxml.jackson.annotation.JsonValue;
import com.google.common.collect.ImmutableSet;
import com.google.common.collect.Iterables;
import com.google.common.util.concurrent.Futures;
import com.palantir.conjure.java.api.config.service.ServiceConfiguration;
import com.palantir.conjure.java.client.config.ClientConfiguration;
import com.palantir.conjure.java.client.config.ClientConfigurations;
import com.palantir.conjure.java.config.ssl.SslSocketFactories;
import com.palantir.conjure.java.dialogue.serde.DefaultConjureRuntime;
import com.palantir.dialogue.Channel;
import com.palantir.dialogue.Endpoint;
import com.palantir.dialogue.EndpointChannel;
import com.palantir.dialogue.EndpointChannelFactory;
import com.palantir.dialogue.HttpMethod;
import com.palantir.dialogue.Request;
import com.palantir.dialogue.RequestBody;
import com.palantir.dialogue.Response;
import com.palantir.dialogue.Serializer;
import com.palantir.dialogue.TestConfigurations;
import com.palantir.dialogue.TestEndpoint;
import com.palantir.dialogue.TypeMarker;
import com.palantir.dialogue.UrlBuilder;
import com.palantir.dialogue.clients.DialogueClients;
import com.palantir.refreshable.Refreshable;
import io.undertow.Undertow;
import io.undertow.server.HttpServerExchange;
import io.undertow.server.handlers.BlockingHandler;
import io.undertow.server.handlers.HttpContinueReadHandler;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import javax.net.ssl.SSLContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class FailedRequestBodyTest {

    /** What the server read for each request: the body length, or -1 if the request was aborted. */
    private final List<Integer> received = new CopyOnWriteArrayList<>();

    private Undertow undertow;

    @AfterEach
    void after() {
        if (undertow != null) {
            undertow.stop();
        }
    }

    @Test
    void server_never_receives_a_complete_request_when_the_body_fails_to_write() {
        EndpointChannel endpoint = endpoint(startServer());
        Serializer<Optional<FailsToSerialize>> serializer =
                DefaultConjureRuntime.builder().build().bodySerDe().serializer(new TypeMarker<>() {});

        // Wait for the server to start reading before serialization fails, even though the body writes no bytes.
        assertThatThrownBy(() -> Futures.getUnchecked(endpoint.execute(Request.builder()
                        .putHeaderParams("Expect", "100-continue")
                        .body(serializer.serialize(Optional.of(new FailsToSerialize())))
                        .build())))
                .hasRootCauseInstanceOf(IllegalStateException.class);

        // A complete empty body would invoke the endpoint with Optional.empty(). All three attempts must abort.
        await().atMost(Duration.ofSeconds(5))
                .untilAsserted(() -> assertThat(received).containsExactly(-1, -1, -1));
    }

    @Test
    void server_never_receives_a_complete_compressed_request_when_the_body_fails_to_write() {
        EndpointChannel endpoint = endpoint(startServer(), CompressedPost.INSTANCE);

        assertThatThrownBy(() -> Futures.getUnchecked(endpoint.execute(
                        Request.builder().body(new FailsAfterWriting()).build())))
                .hasRootCauseInstanceOf(IllegalStateException.class);

        // Closing the compressor writes a valid gzip stream, which must not reach the server as a complete request
        await().atMost(Duration.ofSeconds(5))
                .untilAsserted(() -> assertThat(received).containsExactly(-1));

        // A body that succeeds still completes the request once the compressor finishes
        try (Response response = Futures.getUnchecked(endpoint.execute(
                Request.builder().body(new FailsAfterWriting(false)).build()))) {
            assertThat(response.code()).isEqualTo(200);
        }
        assertThat(received).last().isNotEqualTo(-1);
    }

    @Test
    void server_sees_an_aborted_request_when_the_body_fails_after_writing() {
        EndpointChannel endpoint = endpoint(startServer());

        assertThatThrownBy(() -> Futures.getUnchecked(endpoint.execute(
                        Request.builder().body(new FailsAfterWriting()).build())))
                .hasRootCauseInstanceOf(IllegalStateException.class);
        // The written bytes reach the server, but never as a complete request
        await().atMost(Duration.ofSeconds(5))
                .untilAsserted(() -> assertThat(received).containsExactly(-1));

        // The client recovers on a new connection
        try (Response response = Futures.getUnchecked(endpoint.execute(
                Request.builder().body(new FailsAfterWriting(false)).build()))) {
            assertThat(response.code()).isEqualTo(200);
        }
        assertThat(received).containsExactly(-1, FailsAfterWriting.SIZE);
    }

    private EndpointChannel endpoint(ServiceConfiguration serviceConfig) {
        return endpoint(serviceConfig, TestEndpoint.POST);
    }

    private EndpointChannel endpoint(ServiceConfiguration serviceConfig, Endpoint endpoint) {
        Channel channel = DialogueClients.create(Refreshable.only(null))
                .withUserAgent(TestConfigurations.AGENT)
                .getNonReloadingChannel(
                        "test",
                        ClientConfiguration.builder()
                                .from(ClientConfigurations.of(serviceConfig))
                                .maxNumRetries(2)
                                .build());
        return ((EndpointChannelFactory) channel).endpoint(endpoint);
    }

    private ServiceConfiguration startServer() {
        SSLContext sslContext = SslSocketFactories.createSslContext(TestConfigurations.SSL_CONFIG);
        undertow = Undertow.builder()
                .addHttpsListener(
                        0, "localhost", sslContext, new HttpContinueReadHandler(new BlockingHandler(this::handle)))
                .build();
        undertow.start();
        Undertow.ListenerInfo listenerInfo = Iterables.getOnlyElement(undertow.getListenerInfo());
        return ServiceConfiguration.builder()
                .security(TestConfigurations.SSL_CONFIG)
                .addUris(String.format(
                        "https://localhost:%d/", ((InetSocketAddress) listenerInfo.getAddress()).getPort()))
                .build();
    }

    private void handle(HttpServerExchange exchange) {
        try {
            received.add(exchange.getInputStream().readAllBytes().length);
        } catch (IOException e) {
            received.add(-1);
        }
    }

    private static final class FailsAfterWriting implements RequestBody {
        private static final int SIZE = 64 * 1024;
        private final boolean fail;

        FailsAfterWriting() {
            this(true);
        }

        FailsAfterWriting(boolean fail) {
            this.fail = fail;
        }

        @Override
        public void writeTo(OutputStream output) throws IOException {
            // Zeros compress to less than a socket buffer, so the server may never see the request at all.
            byte[] bytes = new byte[SIZE];
            new Random(1).nextBytes(bytes);
            output.write(bytes);
            if (fail) {
                throw new IllegalStateException("bug while writing");
            }
        }

        @Override
        public String contentType() {
            return "application/octet-stream";
        }

        @Override
        public boolean repeatable() {
            return true;
        }

        @Override
        public void close() {}
    }

    private enum CompressedPost implements Endpoint {
        INSTANCE;

        @Override
        public void renderPath(Map<String, String> params, UrlBuilder url) {
            TestEndpoint.POST.renderPath(params, url);
        }

        @Override
        public HttpMethod httpMethod() {
            return HttpMethod.POST;
        }

        @Override
        public String serviceName() {
            return TestEndpoint.POST.serviceName();
        }

        @Override
        public String endpointName() {
            return TestEndpoint.POST.endpointName();
        }

        @Override
        public String version() {
            return TestEndpoint.POST.version();
        }

        @Override
        public Set<String> tags() {
            return ImmutableSet.of("compress-request");
        }
    }

    private static final class FailsToSerialize {
        @JsonValue
        @SuppressWarnings("DoNotCallSuggester") // Jackson calls it
        String value() {
            throw new IllegalStateException("bug in a serializer");
        }
    }
}
