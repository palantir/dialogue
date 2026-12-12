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
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.MissingNode;
import com.fasterxml.jackson.databind.util.RawValue;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.Iterables;
import com.google.common.util.concurrent.Futures;
import com.palantir.conjure.java.api.config.service.ServiceConfiguration;
import com.palantir.conjure.java.client.config.ClientConfigurations;
import com.palantir.conjure.java.config.ssl.SslSocketFactories;
import com.palantir.conjure.java.dialogue.serde.DefaultConjureRuntime;
import com.palantir.conjure.java.serialization.ObjectMappers;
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
import com.palantir.dialogue.example.SampleObject;
import com.palantir.dialogue.example.SampleServiceBlocking;
import com.palantir.refreshable.Refreshable;
import io.undertow.Undertow;
import io.undertow.server.HttpServerExchange;
import io.undertow.server.handlers.BlockingHandler;
import io.undertow.util.Headers;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Predicate;
import java.util.zip.GZIPInputStream;
import javax.net.ssl.SSLContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class RequestContentTypeNegotiationIntegrationTest {

    private static final String JSON = "application/json";
    private static final String SMILE = "application/x-jackson-smile";
    private static final ObjectMapper JSON_MAPPER = ObjectMappers.newServerJsonMapper();
    private static final ObjectMapper SMILE_MAPPER = ObjectMappers.newServerSmileMapper();

    private final List<String> requestContentTypes = new CopyOnWriteArrayList<>();
    private final List<JsonNode> requestBodies = new CopyOnWriteArrayList<>();
    private final List<String> requestContentEncodings = new CopyOnWriteArrayList<>();
    private Undertow undertow;

    @AfterEach
    void after() {
        if (undertow != null) {
            undertow.stop();
        }
    }

    @Test
    void switches_to_smile_once_server_advertises_it() {
        SampleServiceBlocking client = client(_contentType -> true);

        for (int i = 0; i < 3; i++) {
            assertThat(call(client, i)).isEqualTo(SampleObject.of(i));
        }
        assertThat(requestContentTypes).containsExactly(JSON, SMILE, SMILE);
        assertThat(requestBodies)
                .containsExactly(tree(SampleObject.of(0)), tree(SampleObject.of(1)), tree(SampleObject.of(2)));
    }

    @Test
    void falls_back_to_json_when_server_rejects_smile() {
        SampleServiceBlocking client = client(JSON::equals);

        for (int i = 0; i < 4; i++) {
            assertThat(call(client, i)).isEqualTo(SampleObject.of(i));
        }
        // The rejected SMILE request is transparently resent as JSON, and every later request is JSON even though
        // the server keeps advertising SMILE
        assertThat(requestContentTypes).containsExactly(JSON, SMILE, JSON, JSON, JSON);
        assertThat(requestBodies)
                .containsExactly(
                        tree(SampleObject.of(0)),
                        tree(SampleObject.of(1)),
                        tree(SampleObject.of(2)),
                        tree(SampleObject.of(3)));
    }

    @Test
    void resends_as_json_when_smile_cannot_encode_body() {
        EndpointChannel endpoint = endpoint(startServer(_contentType -> true), TestEndpoint.POST);
        Serializer<Map<String, Object>> serializer =
                DefaultConjureRuntime.builder().build().bodySerDe().serializer(new TypeMarker<>() {});

        send(endpoint, serializer.serialize(Map.of("value", 1)));
        // SMILE cannot write raw values, so the attempt fails and the request is resent as JSON
        send(endpoint, serializer.serialize(Map.of("raw", new RawValue("2"))));
        send(endpoint, serializer.serialize(Map.of("value", 3)));

        // The SMILE attempt failed to encode, so the type no longer offers SMILE
        assertThat(serializer.serialize(Map.of()).supportedContentTypes()).doesNotContain(SMILE);
        // The failed SMILE attempt never reaches the server as a complete request
        assertThat(requestContentTypes).containsExactly(JSON, JSON, JSON);
        assertThat(requestBodies)
                .containsExactly(tree(Map.of("value", 1)), tree(Map.of("raw", 2)), tree(Map.of("value", 3)));
    }

    @Test
    void failed_smile_write_cannot_complete_a_fixed_length_request_before_the_json_resend() throws IOException {
        EndpointChannel endpoint = endpoint(startServer(_contentType -> true), TestEndpoint.POST);
        Serializer<Integer> serializer =
                DefaultConjureRuntime.builder().build().bodySerDe().serializer(new TypeMarker<>() {});
        send(endpoint, serializer.serialize(1));

        RequestBody json = spy(serializer.serialize(2));
        RequestBody smile = mock(RequestBody.class);
        doReturn(Optional.of(smile)).when(json).withContentType(SMILE);
        when(smile.contentType()).thenReturn(SMILE);
        when(smile.repeatable()).thenReturn(true);
        byte[] encoded = SMILE_MAPPER.writeValueAsBytes(2);
        when(smile.contentLength()).thenReturn(OptionalLong.of(encoded.length));
        doAnswer(invocation -> {
                    OutputStream output = invocation.getArgument(0);
                    output.write(encoded);
                    output.flush();
                    doReturn(List.of(JSON)).when(json).supportedContentTypes();
                    throw new IOException("Failed after writing the last byte");
                })
                .when(smile)
                .writeTo(any());

        send(endpoint, json);
        verify(smile).writeTo(any());
        assertThat(requestContentTypes).containsExactly(JSON, JSON);
        assertThat(requestBodies).containsExactly(tree(1), tree(2));
    }

    @Test
    void resends_as_json_when_smile_rejects_a_string() {
        EndpointChannel endpoint = endpoint(startServer(_contentType -> true), TestEndpoint.POST);
        Serializer<Map<String, Object>> serializer =
                DefaultConjureRuntime.builder().build().bodySerDe().serializer(new TypeMarker<>() {});
        // SMILE cannot write unpaired surrogates, JSON escapes them
        String unpaired = "x\uD800y";

        send(endpoint, serializer.serialize(Map.of("value", 1)));
        send(endpoint, serializer.serialize(Map.of("value", unpaired)));
        send(endpoint, serializer.serialize(Map.of("value", 3)));

        assertThat(serializer.serialize(Map.of()).supportedContentTypes()).doesNotContain(SMILE);
        assertThat(requestContentTypes).containsExactly(JSON, JSON, JSON);
        assertThat(requestBodies)
                .containsExactly(tree(Map.of("value", 1)), tree(Map.of("value", unpaired)), tree(Map.of("value", 3)));
    }

    @Test
    void resends_optional_body_as_json_when_smile_cannot_encode_it() {
        EndpointChannel endpoint = endpoint(startServer(_contentType -> true), TestEndpoint.POST);
        Serializer<Optional<Map<String, Object>>> serializer =
                DefaultConjureRuntime.builder().build().bodySerDe().serializer(new TypeMarker<>() {});

        send(endpoint, serializer.serialize(Optional.of(Map.of("value", 1))));
        send(endpoint, serializer.serialize(Optional.of(Map.of("raw", new RawValue("2")))));

        // A complete empty SMILE attempt would also reach the endpoint, as an empty optional
        assertThat(requestContentTypes).containsExactly(JSON, JSON);
        assertThat(requestBodies).containsExactly(tree(Map.of("value", 1)), tree(Map.of("raw", 2)));
    }

    @Test
    void compressed_bodies_fall_back_to_json_when_server_rejects_smile() {
        EndpointChannel endpoint = endpoint(startServer(JSON::equals), CompressedEndpoint.POST);
        Serializer<Map<String, Object>> serializer =
                DefaultConjureRuntime.builder().build().bodySerDe().serializer(new TypeMarker<>() {});

        send(endpoint, serializer.serialize(Map.of("value", 1)));
        send(endpoint, serializer.serialize(Map.of("value", 2)));

        assertThat(requestContentTypes).containsExactly(JSON, SMILE, JSON);
        assertThat(requestContentEncodings).containsExactly("gzip", "gzip", "gzip");
        assertThat(requestBodies).containsExactly(tree(Map.of("value", 1)), tree(Map.of("value", 2)));
    }

    @Test
    void compressed_bodies_resend_as_json_when_smile_cannot_encode_them() {
        EndpointChannel endpoint = endpoint(startServer(_contentType -> true), CompressedEndpoint.POST);
        Serializer<Map<String, Object>> serializer =
                DefaultConjureRuntime.builder().build().bodySerDe().serializer(new TypeMarker<>() {});

        send(endpoint, serializer.serialize(Map.of("value", 1)));
        send(endpoint, serializer.serialize(Map.of("raw", new RawValue("2"))));
        send(endpoint, serializer.serialize(Map.of("value", 3)));

        // Closing the compressor of the failed SMILE attempt does not complete it either
        assertThat(requestContentTypes).containsExactly(JSON, JSON, JSON);
        assertThat(requestBodies)
                .containsExactly(tree(Map.of("value", 1)), tree(Map.of("raw", 2)), tree(Map.of("value", 3)));
    }

    private EndpointChannel endpoint(ServiceConfiguration serviceConfig, Endpoint endpoint) {
        Channel channel = DialogueClients.create(Refreshable.only(null))
                .withUserAgent(TestConfigurations.AGENT)
                .getNonReloadingChannel("test", ClientConfigurations.of(serviceConfig));
        return ((EndpointChannelFactory) channel).endpoint(endpoint);
    }

    private static void send(EndpointChannel endpoint, RequestBody body) {
        try (Response response = Futures.getUnchecked(
                endpoint.execute(Request.builder().body(body).build()))) {
            assertThat(response.code()).isEqualTo(200);
        }
    }

    private static JsonNode tree(Object value) {
        return JSON_MAPPER.valueToTree(value);
    }

    private static SampleObject call(SampleServiceBlocking client, int value) {
        return client.objectToObject(
                OffsetDateTime.now(ZoneOffset.UTC), "path", ImmutableList.of(), SampleObject.of(value));
    }

    /**
     * Starts a server that advertises JSON and SMILE request bodies, but only parses the ones {@code parseable}
     * allows, rejecting others with 415.
     */
    private SampleServiceBlocking client(Predicate<String> parseable) {
        return DialogueClients.create(Refreshable.only(null))
                .withUserAgent(TestConfigurations.AGENT)
                .getNonReloading(SampleServiceBlocking.class, startServer(parseable));
    }

    private ServiceConfiguration startServer(Predicate<String> parseable) {
        SSLContext sslContext = SslSocketFactories.createSslContext(TestConfigurations.SSL_CONFIG);
        undertow = Undertow.builder()
                .addHttpsListener(
                        0, "localhost", sslContext, new BlockingHandler(exchange -> handle(exchange, parseable)))
                .build();
        undertow.start();
        Undertow.ListenerInfo listenerInfo = Iterables.getOnlyElement(undertow.getListenerInfo());
        return ServiceConfiguration.builder()
                .security(TestConfigurations.SSL_CONFIG)
                // Without retries, every fallback to JSON must happen within one attempt
                .maxNumRetries(0)
                .addUris(String.format(
                        "https://localhost:%d/", ((InetSocketAddress) listenerInfo.getAddress()).getPort()))
                .build();
    }

    private void handle(HttpServerExchange exchange, Predicate<String> parseable) throws IOException {
        String contentType = exchange.getRequestHeaders().getFirst(Headers.CONTENT_TYPE);
        if (exchange.getRequestHeaders().contains(Headers.CONTENT_ENCODING)) {
            requestContentEncodings.add(exchange.getRequestHeaders().getFirst(Headers.CONTENT_ENCODING));
        }
        if (!parseable.test(contentType)) {
            requestContentTypes.add(contentType);
            exchange.setStatusCode(415);
            exchange.getResponseHeaders().put(Headers.ACCEPT, JSON);
            return;
        }
        exchange.getResponseHeaders().put(Headers.ACCEPT, JSON + ", " + SMILE);
        byte[] raw;
        try {
            raw = exchange.getInputStream().readAllBytes();
        } catch (IOException e) {
            // An aborted request never reaches the endpoint
            return;
        }
        // Every complete request reaches the endpoint, even one whose body has no value, which conjure servers read
        // as an empty optional
        requestContentTypes.add(contentType);
        ObjectMapper mapper = SMILE.equals(contentType) ? SMILE_MAPPER : JSON_MAPPER;
        String contentEncoding = exchange.getRequestHeaders().getFirst(Headers.CONTENT_ENCODING);
        InputStream input = "gzip".equals(contentEncoding)
                ? new GZIPInputStream(new ByteArrayInputStream(raw))
                : new ByteArrayInputStream(raw);
        JsonNode body = mapper.readTree(input);
        requestBodies.add(body == null ? MissingNode.getInstance() : body);
        exchange.getResponseHeaders().put(Headers.CONTENT_TYPE, JSON);
        exchange.getResponseSender().send(JSON_MAPPER.writeValueAsString(body));
    }

    private enum CompressedEndpoint implements Endpoint {
        POST;

        @Override
        public HttpMethod httpMethod() {
            return HttpMethod.POST;
        }

        @Override
        public void renderPath(Map<String, String> _params, UrlBuilder _url) {}

        @Override
        public String serviceName() {
            return "service";
        }

        @Override
        public String endpointName() {
            return "compressed";
        }

        @Override
        public String version() {
            return "1.0.0";
        }

        @Override
        public Set<String> tags() {
            return Set.of("compress-request");
        }
    }
}
