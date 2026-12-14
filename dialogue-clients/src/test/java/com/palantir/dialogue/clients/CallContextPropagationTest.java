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

package com.palantir.dialogue.clients;

import static org.assertj.core.api.Assertions.assertThat;

import com.codahale.metrics.Meter;
import com.google.common.collect.Iterables;
import com.palantir.callcontext.CallContext;
import com.palantir.callcontext.CallContextScope;
import com.palantir.conjure.java.api.config.service.PartialServiceConfiguration;
import com.palantir.conjure.java.api.config.service.ServiceConfiguration;
import com.palantir.conjure.java.api.config.service.ServicesConfigBlock;
import com.palantir.conjure.java.config.ssl.SslSocketFactories;
import com.palantir.dialogue.TestConfigurations;
import com.palantir.dialogue.clients.DialogueClients.ReloadingFactory;
import com.palantir.dialogue.example.SampleServiceBlocking;
import com.palantir.refreshable.Refreshable;
import com.palantir.tritium.metrics.registry.DefaultTaggedMetricRegistry;
import com.palantir.tritium.metrics.registry.TaggedMetricRegistry;
import io.undertow.Undertow;
import io.undertow.server.HttpServerExchange;
import io.undertow.server.handlers.BlockingHandler;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicReference;
import javax.net.ssl.SSLContext;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

final class CallContextPropagationTest {

    // Simulates an internal library (e.g. request-priority) that only depends on call-context and keeps its Key
    // private.
    private enum RequestPriority {
        HIGH,
        NORMAL,
        BACKGROUND;

        private static final CallContext.Key<RequestPriority> KEY = CallContext.Key.create("request-priority");

        static final CallContext.HeaderPropagator PROPAGATOR = CallContext.HeaderPropagator.forHeader(
                KEY,
                "X-Request-Priority",
                priority -> priority.name().toLowerCase(Locale.ROOT),
                RequestPriority::tryParse);

        @Nullable
        static RequestPriority get(CallContext context) {
            return context.get(KEY);
        }

        CallContext attachTo(CallContext context) {
            return context.with(KEY, this);
        }

        @Nullable
        private static RequestPriority tryParse(String raw) {
            try {
                return RequestPriority.valueOf(raw.toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException e) {
                return null;
            }
        }
    }

    // Simulates a sensitive value that should only be sent to explicitly opted-in downstreams.
    private static final CallContext.Key<String> ATTRIBUTION_KEY = CallContext.Key.create("attribution-key");
    private static final CallContext.HeaderPropagator ATTRIBUTION_PROPAGATOR =
            CallContext.HeaderPropagator.forHeader(ATTRIBUTION_KEY, "X-Attribution-Key", value -> value, raw -> raw);

    private Undertow undertow;
    private ServicesConfigBlock scb;
    private final AtomicReference<CallContext> receivedContext = new AtomicReference<>();

    @BeforeEach
    void before() {
        SSLContext sslContext = SslSocketFactories.createSslContext(TestConfigurations.SSL_CONFIG);
        undertow = Undertow.builder()
                .addHttpsListener(0, "localhost", sslContext, new BlockingHandler(this::handleRequest))
                .build();
        undertow.start();
        scb = ServicesConfigBlock.builder()
                .defaultSecurity(TestConfigurations.SSL_CONFIG)
                .putServices(
                        "test-service",
                        PartialServiceConfiguration.builder()
                                .addUris(getUri(undertow))
                                .build())
                .build();
    }

    @AfterEach
    void after() {
        if (undertow != null) {
            undertow.stop();
        }
    }

    private void handleRequest(HttpServerExchange exchange) {
        CallContext inbound = CallContext.empty()
                .decodeFromRequest(
                        List.of(RequestPriority.PROPAGATOR, ATTRIBUTION_PROPAGATOR),
                        exchange,
                        (req, header) -> req.getRequestHeaders().getFirst(header));
        receivedContext.set(inbound);
        exchange.setStatusCode(204);
    }

    @Test
    void does_not_propagate_by_default() {
        ReloadingFactory factory =
                DialogueClients.create(Refreshable.only(scb)).withUserAgent(TestConfigurations.AGENT);
        SampleServiceBlocking client = factory.get(SampleServiceBlocking.class, "test-service");

        try (CallContextScope ignored = RequestPriority.HIGH
                .attachTo(CallContext.empty())
                .with(ATTRIBUTION_KEY, "secret-cost-center")
                .attach()) {
            client.voidToVoid();
        }

        assertThat(RequestPriority.get(receivedContext.get())).isNull();
        assertThat(receivedContext.get().get(ATTRIBUTION_KEY)).isNull();
    }

    @Test
    void propagates_only_opted_in_propagators_and_supports_opt_out() {
        ReloadingFactory baseFactory =
                DialogueClients.create(Refreshable.only(scb)).withUserAgent(TestConfigurations.AGENT);

        SampleServiceBlocking priorityOnlyClient = baseFactory
                .withCallContextPropagator(RequestPriority.PROPAGATOR)
                .get(SampleServiceBlocking.class, "test-service");
        ReloadingFactory bothKeysFactory = baseFactory
                .withCallContextPropagator(RequestPriority.PROPAGATOR)
                .withCallContextPropagator(ATTRIBUTION_PROPAGATOR);
        SampleServiceBlocking bothKeysClient = bothKeysFactory.get(SampleServiceBlocking.class, "test-service");
        SampleServiceBlocking optedOutClient =
                bothKeysFactory.withoutCallContextPropagators().get(SampleServiceBlocking.class, "test-service");

        try (CallContextScope ignored = RequestPriority.BACKGROUND
                .attachTo(CallContext.empty())
                .with(ATTRIBUTION_KEY, "team-42")
                .attach()) {
            priorityOnlyClient.voidToVoid();
            assertThat(RequestPriority.get(receivedContext.get())).isEqualTo(RequestPriority.BACKGROUND);
            assertThat(receivedContext.get().get(ATTRIBUTION_KEY))
                    .as("non-opted-in sensitive key must not be sent")
                    .isNull();

            bothKeysClient.voidToVoid();
            assertThat(RequestPriority.get(receivedContext.get())).isEqualTo(RequestPriority.BACKGROUND);
            assertThat(receivedContext.get().get(ATTRIBUTION_KEY))
                    .as("chained opt-in calls are additive")
                    .isEqualTo("team-42");

            optedOutClient.voidToVoid();
            assertThat(RequestPriority.get(receivedContext.get()))
                    .as("withoutCallContextPropagators clears inherited propagators")
                    .isNull();
            assertThat(receivedContext.get().get(ATTRIBUTION_KEY)).isNull();
        }
    }

    @Test
    void deduplicates_propagators_for_channel_cache_reuse() {
        TaggedMetricRegistry registry = new DefaultTaggedMetricRegistry();
        ReloadingFactory baseFactory = DialogueClients.create(Refreshable.only(scb))
                .withUserAgent(TestConfigurations.AGENT)
                .withTaggedMetrics(registry);
        ServiceConfiguration serviceConf = ServiceConfiguration.builder()
                .security(TestConfigurations.SSL_CONFIG)
                .addUris(getUri(undertow))
                .build();

        SampleServiceBlocking withDuplicate = baseFactory
                .withCallContextPropagators(
                        List.of(RequestPriority.PROPAGATOR, ATTRIBUTION_PROPAGATOR, RequestPriority.PROPAGATOR))
                .getNonReloading(SampleServiceBlocking.class, serviceConf);
        SampleServiceBlocking withoutDuplicate = baseFactory
                .withCallContextPropagator(RequestPriority.PROPAGATOR)
                .withCallContextPropagator(ATTRIBUTION_PROPAGATOR)
                .getNonReloading(SampleServiceBlocking.class, serviceConf);

        long channelCreations = registry.getMetrics().entrySet().stream()
                .filter(entry -> entry.getKey().safeName().equals("dialogue.client.create")
                        && "dialogue-channel-non-reloading"
                                .equals(entry.getKey().safeTags().get("client-type"))
                        && entry.getValue() instanceof Meter)
                .mapToLong(entry -> ((Meter) entry.getValue()).getCount())
                .sum();
        assertThat(channelCreations)
                .as("duplicate propagators share the same cached DialogueChannel")
                .isEqualTo(1);

        try (CallContextScope ignored = RequestPriority.HIGH
                .attachTo(CallContext.empty())
                .with(ATTRIBUTION_KEY, "team-42")
                .attach()) {
            withDuplicate.voidToVoid();
            assertThat(RequestPriority.get(receivedContext.get())).isEqualTo(RequestPriority.HIGH);
            assertThat(receivedContext.get().get(ATTRIBUTION_KEY)).isEqualTo("team-42");

            withoutDuplicate.voidToVoid();
            assertThat(RequestPriority.get(receivedContext.get())).isEqualTo(RequestPriority.HIGH);
            assertThat(receivedContext.get().get(ATTRIBUTION_KEY)).isEqualTo("team-42");
        }
    }

    private static String getUri(Undertow server) {
        Undertow.ListenerInfo listenerInfo = Iterables.getOnlyElement(server.getListenerInfo());
        return String.format(
                "%s://localhost:%d",
                listenerInfo.getProtcol(), ((InetSocketAddress) listenerInfo.getAddress()).getPort());
    }
}
