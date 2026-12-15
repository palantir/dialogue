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

import com.google.common.collect.Iterables;
import com.palantir.conjure.java.api.config.service.ProxyConfiguration;
import com.palantir.conjure.java.api.config.service.UserAgent;
import com.palantir.conjure.java.client.config.ClientConfiguration;
import com.palantir.conjure.java.client.config.ClientConfigurations;
import com.palantir.dialogue.Channel;
import com.palantir.dialogue.Request;
import com.palantir.dialogue.TestConfigurations;
import com.palantir.dialogue.TestEndpoint;
import com.palantir.dialogue.core.DialogueChannel;
import io.undertow.Undertow;
import io.undertow.util.Headers;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

final class ApacheProxyUserAgentTest {
    private final List<String> connectUserAgents = new CopyOnWriteArrayList<>();
    private Undertow proxyServer;
    private ClientConfiguration conf;

    @BeforeEach
    void beforeEach() {
        proxyServer = Undertow.builder()
                .setHandler(exchange -> {
                    connectUserAgents.add(exchange.getRequestHeaders().getFirst(Headers.USER_AGENT));
                    exchange.setStatusCode(403);
                    exchange.endExchange();
                })
                .addHttpListener(0, null)
                .build();
        proxyServer.start();
        int proxyPort = ((InetSocketAddress)
                        Iterables.getOnlyElement(proxyServer.getListenerInfo()).getAddress())
                .getPort();
        conf = ClientConfiguration.builder()
                .from(TestConfigurations.create("https://localhost"))
                .userAgent(UserAgent.of(UserAgent.Agent.of("my-service", "1.2.3")))
                .proxy(ClientConfigurations.createProxySelector(ProxyConfiguration.of("localhost:" + proxyPort)))
                .build();
    }

    @AfterEach
    void afterEach() {
        proxyServer.stop();
    }

    @Test
    void connect_uses_client_user_agent_by_default() throws Exception {
        execute(ApacheHttpClientChannels.create(conf, "proxy-user-agent"));

        assertThat(connectUserAgents).containsExactly("my-service/1.2.3");
    }

    @Test
    void explicit_proxy_user_agent_overrides_client_user_agent() throws Exception {
        ApacheHttpClientChannels.CloseableClient client = ApacheHttpClientChannels.clientBuilder()
                .clientConfiguration(conf)
                .clientName("proxy-user-agent")
                .proxyUserAgent("proxy-agent/1.0.0")
                .build();

        execute(DialogueChannel.builder()
                .channelName("proxy-user-agent")
                .clientConfiguration(conf)
                .factory(args -> ApacheHttpClientChannels.createSingleUri(args, client))
                .build());

        assertThat(connectUserAgents).containsExactly("proxy-agent/1.0.0");
    }

    private static void execute(Channel channel) throws Exception {
        channel.execute(TestEndpoint.GET, Request.builder().build()).get().close();
    }
}
