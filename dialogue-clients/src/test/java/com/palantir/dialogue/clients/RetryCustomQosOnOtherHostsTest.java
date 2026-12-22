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

import com.google.common.collect.Iterables;
import com.palantir.conjure.java.api.config.service.HumanReadableDuration;
import com.palantir.conjure.java.api.config.service.PartialServiceConfiguration;
import com.palantir.conjure.java.api.config.service.ServiceConfiguration;
import com.palantir.conjure.java.api.config.service.ServiceConfigurationFactory;
import com.palantir.conjure.java.api.config.service.ServicesConfigBlock;
import com.palantir.conjure.java.client.config.ClientConfiguration;
import com.palantir.conjure.java.client.config.ClientConfigurations;
import com.palantir.conjure.java.client.config.NodeSelectionStrategy;
import com.palantir.conjure.java.config.ssl.SslSocketFactories;
import com.palantir.dialogue.Channel;
import com.palantir.dialogue.TestConfigurations;
import com.palantir.dialogue.clients.DialogueClients.ReloadingFactory;
import com.palantir.dialogue.example.SampleServiceBlocking;
import com.palantir.refreshable.Refreshable;
import io.undertow.Undertow;
import io.undertow.server.HttpHandler;
import io.undertow.util.HttpString;
import java.net.InetSocketAddress;
import java.util.concurrent.atomic.AtomicInteger;
import javax.net.ssl.SSLContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class RetryCustomQosOnOtherHostsTest {
    private static final String SERVICE = "test-service";

    private final AtomicInteger rejections = new AtomicInteger();
    private Undertow rejectingServer;
    private Undertow acceptingServer;
    private ServicesConfigBlock scb;

    @BeforeEach
    void before() {
        rejectingServer = startServer(exchange -> {
            rejections.incrementAndGet();
            exchange.setStatusCode(429);
            exchange.getResponseHeaders().put(HttpString.tryFromString("Qos-Due-To"), "custom");
        });
        acceptingServer = startServer(exchange -> exchange.setStatusCode(204));
        scb = ServicesConfigBlock.builder()
                .defaultSecurity(TestConfigurations.SSL_CONFIG)
                .putServices(
                        SERVICE,
                        PartialServiceConfiguration.builder()
                                .addUris(getUri(rejectingServer), getUri(acceptingServer))
                                .backoffSlotSize(HumanReadableDuration.milliseconds(0))
                                .build())
                .build();
    }

    @AfterEach
    void after() {
        rejectingServer.stop();
        acceptingServer.stop();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void retries_avoid_the_host_that_sent_a_custom_qos_response(boolean direct) {
        ReloadingFactory factory = DialogueClients.create(Refreshable.only(scb))
                .withUserAgent(TestConfigurations.AGENT)
                .withDnsNodeDiscovery(false)
                .withNodeSelectionStrategy(NodeSelectionStrategy.ROUND_ROBIN)
                .withRetryCustomQosOnOtherHosts(true);
        SampleServiceBlocking client = direct
                ? factory.getNonReloading(
                        SampleServiceBlocking.class,
                        ClientConfiguration.builder()
                                .from(ClientConfigurations.of(
                                        ServiceConfigurationFactory.of(scb).get(SERVICE)))
                                .nodeSelectionStrategy(NodeSelectionStrategy.ROUND_ROBIN)
                                .build())
                : factory.get(SampleServiceBlocking.class, SERVICE);

        // Without the setting, retries often return to the rejecting host, so this many calls would catch it.
        for (int i = 0; i < 40; i++) {
            rejections.set(0);
            client.voidToVoid();
            assertThat(rejections.get())
                    .as("call %s should not be retried on the host that rejected it", i)
                    .isLessThanOrEqualTo(1);
        }
    }

    @Test
    void enabling_does_not_share_cached_channels_with_clients_that_have_not() {
        ChannelCache cache = ChannelCache.createEmptyCache();
        ImmutableReloadingParams params = ImmutableReloadingParams.builder()
                .scb(Refreshable.only(scb))
                .userAgent(TestConfigurations.AGENT)
                .dnsNodeDiscovery(false)
                .build();
        ServiceConfiguration serviceConf = ServiceConfigurationFactory.of(scb).get(SERVICE);
        Channel channel = cache.getNonReloadingChannel(params, serviceConf, SERVICE);

        assertThat(cache.getNonReloadingChannel(params.withRetryCustomQosOnOtherHosts(true), serviceConf, SERVICE))
                .isNotSameAs(channel);
    }

    private static Undertow startServer(HttpHandler handler) {
        SSLContext sslContext = SslSocketFactories.createSslContext(TestConfigurations.SSL_CONFIG);
        Undertow undertow = Undertow.builder()
                .addHttpsListener(0, "localhost", sslContext, handler)
                .build();
        undertow.start();
        return undertow;
    }

    private static String getUri(Undertow undertow) {
        Undertow.ListenerInfo listenerInfo = Iterables.getOnlyElement(undertow.getListenerInfo());
        return String.format(
                "%s://localhost:%d",
                listenerInfo.getProtcol(), ((InetSocketAddress) listenerInfo.getAddress()).getPort());
    }
}
