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

import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.Iterables;
import com.palantir.conjure.java.api.config.service.ServiceConfiguration;
import com.palantir.conjure.java.config.ssl.SslSocketFactories;
import com.palantir.conjure.java.serialization.ObjectMappers;
import com.palantir.dialogue.TestConfigurations;
import com.palantir.dialogue.clients.DialogueClients;
import com.palantir.dialogue.example.SampleObject;
import com.palantir.dialogue.example.SampleServiceBlocking;
import com.palantir.refreshable.Refreshable;
import io.undertow.Undertow;
import io.undertow.server.HttpServerExchange;
import io.undertow.server.handlers.BlockingHandler;
import io.undertow.util.Headers;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Predicate;
import javax.net.ssl.SSLContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class RequestContentTypeNegotiationIntegrationTest {

    private static final String JSON = "application/json";
    private static final String SMILE = "application/x-jackson-smile";
    private static final ObjectMapper JSON_MAPPER = ObjectMappers.newServerJsonMapper();
    private static final ObjectMapper SMILE_MAPPER = ObjectMappers.newServerSmileMapper();

    private final List<String> requestContentTypes = new CopyOnWriteArrayList<>();
    private final List<SampleObject> requestBodies = new CopyOnWriteArrayList<>();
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
        assertThat(requestBodies).containsExactly(SampleObject.of(0), SampleObject.of(1), SampleObject.of(2));
    }

    @Test
    void falls_back_to_json_when_server_rejects_smile() {
        SampleServiceBlocking client = client(JSON::equals);

        for (int i = 0; i < 3; i++) {
            assertThat(call(client, i)).isEqualTo(SampleObject.of(i));
        }
        // The rejected SMILE request is transparently resent as JSON, then negotiation stays off
        assertThat(requestContentTypes).containsExactly(JSON, SMILE, JSON, JSON);
        assertThat(requestBodies).containsExactly(SampleObject.of(0), SampleObject.of(1), SampleObject.of(2));
    }

    private static SampleObject call(SampleServiceBlocking client, int value) {
        return client.objectToObject(
                OffsetDateTime.now(ZoneOffset.UTC), "path", ImmutableList.of(), SampleObject.of(value));
    }

    /**
     * Starts a server that advertises JSON and SMILE request bodies, but only parses the ones {@code parseable}
     * allows, answering 415 otherwise.
     */
    private SampleServiceBlocking client(Predicate<String> parseable) {
        SSLContext sslContext = SslSocketFactories.createSslContext(TestConfigurations.SSL_CONFIG);
        undertow = Undertow.builder()
                .addHttpsListener(
                        0, "localhost", sslContext, new BlockingHandler(exchange -> handle(exchange, parseable)))
                .build();
        undertow.start();
        Undertow.ListenerInfo listenerInfo = Iterables.getOnlyElement(undertow.getListenerInfo());
        ServiceConfiguration serviceConfig = ServiceConfiguration.builder()
                .security(TestConfigurations.SSL_CONFIG)
                .addUris(String.format(
                        "https://localhost:%d/", ((InetSocketAddress) listenerInfo.getAddress()).getPort()))
                .build();
        return DialogueClients.create(Refreshable.only(null))
                .withUserAgent(TestConfigurations.AGENT)
                .getNonReloading(SampleServiceBlocking.class, serviceConfig);
    }

    private void handle(HttpServerExchange exchange, Predicate<String> parseable) throws IOException {
        String contentType = exchange.getRequestHeaders().getFirst(Headers.CONTENT_TYPE);
        requestContentTypes.add(contentType);
        exchange.getResponseHeaders().put(Headers.ACCEPT, JSON + ", " + SMILE);
        if (!parseable.test(contentType)) {
            exchange.setStatusCode(415);
            return;
        }
        ObjectMapper mapper = SMILE.equals(contentType) ? SMILE_MAPPER : JSON_MAPPER;
        SampleObject body = mapper.readValue(exchange.getInputStream(), SampleObject.class);
        requestBodies.add(body);
        exchange.getResponseHeaders().put(Headers.CONTENT_TYPE, JSON);
        exchange.getResponseSender().send(JSON_MAPPER.writeValueAsString(body));
    }
}
