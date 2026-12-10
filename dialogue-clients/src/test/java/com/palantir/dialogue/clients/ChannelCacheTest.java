/*
 * (c) Copyright 2020 Palantir Technologies Inc. All rights reserved.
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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.common.collect.ImmutableSet;
import com.google.common.collect.Iterables;
import com.palantir.conjure.java.api.config.service.ServiceConfiguration;
import com.palantir.conjure.java.api.config.service.TlsKeyExchangeMode;
import com.palantir.conjure.java.dialogue.serde.DefaultConjureRuntime;
import com.palantir.dialogue.TestConfigurations;
import com.palantir.dialogue.core.DialogueDnsResolver;
import com.palantir.dialogue.example.SampleServiceBlocking;
import com.palantir.dialogue.hc5.ApacheHttpClientChannels;
import com.palantir.logsafe.exceptions.SafeIllegalStateException;
import io.undertow.Undertow;
import io.undertow.server.HttpHandler;
import io.undertow.server.handlers.BlockingHandler;
import java.io.IOException;
import java.net.InetAddress;
import java.net.Socket;
import java.net.UnknownHostException;
import java.nio.ByteBuffer;
import java.security.KeyManagementException;
import java.security.NoSuchAlgorithmException;
import java.security.Provider;
import java.security.SecureRandom;
import java.util.List;
import java.util.Map;
import javax.net.ssl.KeyManager;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLContextSpi;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLEngineResult;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLServerSocketFactory;
import javax.net.ssl.SSLSession;
import javax.net.ssl.SSLSessionContext;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class ChannelCacheTest {

    private final ChannelCache cache = ChannelCache.createEmptyCache();
    private final ServiceConfiguration serviceConf = ServiceConfiguration.builder()
            .security(TestConfigurations.SSL_CONFIG)
            .build();

    private Undertow undertow;
    private String uri;
    private HttpHandler undertowHandler;

    @BeforeEach
    public void before() {
        undertow = Undertow.builder()
                .addHttpListener(
                        0, "localhost", new BlockingHandler(exchange -> undertowHandler.handleRequest(exchange)))
                .build();
        undertow.start();

        Undertow.ListenerInfo listenerInfo = Iterables.getOnlyElement(undertow.getListenerInfo());
        uri = String.format("%s:/%s", listenerInfo.getProtcol(), listenerInfo.getAddress());
    }

    @AfterEach
    public void after() {
        undertow.stop();
    }

    @Test
    void identical_requests_are_hits() {
        ChannelCache.ApacheCacheEntry cacheResult = cache.getApacheClient(ImmutableApacheClientRequest.builder()
                .dnsResolver(StubDnsResolver.INSTANCE)
                .serviceConf(serviceConf)
                .channelName("channelName")
                .build());

        ChannelCache.ApacheCacheEntry cacheResult2 = cache.getApacheClient(ImmutableApacheClientRequest.builder()
                .dnsResolver(StubDnsResolver.INSTANCE)
                .serviceConf(serviceConf)
                .channelName("channelName")
                .build());

        assertThat(cacheResult).isSameAs(cacheResult2);
    }

    @Test
    void different_channel_name_is_miss() {
        ChannelCache.ApacheCacheEntry cacheResult = cache.getApacheClient(ImmutableApacheClientRequest.builder()
                .dnsResolver(StubDnsResolver.INSTANCE)
                .serviceConf(serviceConf)
                .channelName("channelName")
                .build());

        ChannelCache.ApacheCacheEntry cacheResult2 = cache.getApacheClient(ImmutableApacheClientRequest.builder()
                .dnsResolver(StubDnsResolver.INSTANCE)
                .serviceConf(serviceConf)
                .channelName("channelName2")
                .build());

        assertThat(cacheResult).isNotSameAs(cacheResult2);
        assertThat(cache.toString()).contains("apacheCache.size=2");
    }

    @Test
    void different_dns_resolver_new_instance() {
        ChannelCache.ApacheCacheEntry cacheResult = cache.getApacheClient(ImmutableApacheClientRequest.builder()
                .dnsResolver(StubDnsResolver.INSTANCE)
                .serviceConf(serviceConf)
                .channelName("channelName")
                .build());

        ChannelCache.ApacheCacheEntry cacheResult2 = cache.getApacheClient(ImmutableApacheClientRequest.builder()
                .dnsResolver(_hostname -> ImmutableSet.of())
                .serviceConf(serviceConf)
                .channelName("channelName")
                .build());

        assertThat(cacheResult).isNotSameAs(cacheResult2);
    }

    @Test
    void different_tls_key_exchange_mode_new_instance() {
        ChannelCache.ApacheCacheEntry cacheResult = cache.getApacheClient(ImmutableApacheClientRequest.builder()
                .dnsResolver(StubDnsResolver.INSTANCE)
                .serviceConf(serviceConf)
                .channelName("channelName")
                .build());

        ChannelCache.ApacheCacheEntry cacheResult2 = cache.getApacheClient(ImmutableApacheClientRequest.builder()
                .dnsResolver(StubDnsResolver.INSTANCE)
                .serviceConf(ServiceConfiguration.builder()
                        .from(serviceConf)
                        .tlsKeyExchangeMode(TlsKeyExchangeMode.CLASSICAL)
                        .build())
                .channelName("channelName")
                .build());

        assertThat(cacheResult).isNotSameAs(cacheResult2);
        assertThat(cache.toString()).contains("apacheCache.size=1");
        assertThat(cacheResult.conf().tlsKeyExchangeMode()).isEmpty();
        assertThat(cacheResult2.conf().tlsKeyExchangeMode()).contains(TlsKeyExchangeMode.CLASSICAL);
    }

    @Test
    void new_config_evicts_client_but_old_one_is_still_usable() {
        ChannelCache.ApacheCacheEntry cacheResult = cache.getApacheClient(ImmutableApacheClientRequest.builder()
                .dnsResolver(StubDnsResolver.INSTANCE)
                .serviceConf(serviceConf)
                .channelName("channelName")
                .build());

        ChannelCache.ApacheCacheEntry cacheResult2 = cache.getApacheClient(ImmutableApacheClientRequest.builder()
                .dnsResolver(StubDnsResolver.INSTANCE)
                .serviceConf(ServiceConfiguration.builder()
                        .from(serviceConf)
                        .enableHttp2(false)
                        .build())
                .channelName("channelName")
                .build());

        assertThat(cacheResult).isNotSameAs(cacheResult2);
        assertThat(cache.toString()).contains("apacheCache.size=1");

        undertowHandler = exchange -> {
            exchange.setStatusCode(200);
        };

        // Some clients might still be using this channel even though we're evicting it from the cache, so it's
        // important that the evicted client is still usable. Otherwise, we get support tickets like PDS-118523
        // where outgoing requests fail with 'Connection pool shut down'
        SampleServiceBlocking evictedClient = sampleServiceBlocking(cacheResult.client());
        evictedClient.voidToVoid();

        SampleServiceBlocking client2 = sampleServiceBlocking(cacheResult2.client());
        client2.voidToVoid();
    }

    @Test
    void custom_security_provider_without_pq_rejects_strict_pq_and_allows_other_modes() {
        Provider classicalProvider = new ClassicalOnlyProvider();

        assertThatThrownBy(() -> cache.getApacheClient(ImmutableApacheClientRequest.builder()
                        .dnsResolver(StubDnsResolver.INSTANCE)
                        .serviceConf(ServiceConfiguration.builder()
                                .from(serviceConf)
                                .tlsKeyExchangeMode(TlsKeyExchangeMode.STRICT_PQ)
                                .build())
                        .securityProvider(classicalProvider)
                        .channelName("channelName")
                        .build()))
                .isInstanceOf(SafeIllegalStateException.class)
                .hasMessageContaining("STRICT_PQ")
                .hasMessageContaining("TestClassicalProvider");

        ChannelCache.ApacheCacheEntry preferPqEntry = cache.getApacheClient(ImmutableApacheClientRequest.builder()
                .dnsResolver(StubDnsResolver.INSTANCE)
                .serviceConf(ServiceConfiguration.builder()
                        .from(serviceConf)
                        .tlsKeyExchangeMode(TlsKeyExchangeMode.PREFER_PQ)
                        .build())
                .securityProvider(classicalProvider)
                .channelName("channelName")
                .build());
        assertThat(preferPqEntry.conf().tlsKeyExchangeMode()).contains(TlsKeyExchangeMode.PREFER_PQ);

        // A failed reload to STRICT_PQ must leave the existing cached entry intact.
        assertThatThrownBy(() -> cache.getApacheClient(ImmutableApacheClientRequest.builder()
                        .dnsResolver(StubDnsResolver.INSTANCE)
                        .serviceConf(ServiceConfiguration.builder()
                                .from(serviceConf)
                                .tlsKeyExchangeMode(TlsKeyExchangeMode.STRICT_PQ)
                                .build())
                        .securityProvider(classicalProvider)
                        .channelName("channelName")
                        .build()))
                .isInstanceOf(SafeIllegalStateException.class)
                .hasMessageContaining("TestClassicalProvider");

        ChannelCache.ApacheCacheEntry afterFailedReload = cache.getApacheClient(ImmutableApacheClientRequest.builder()
                .dnsResolver(StubDnsResolver.INSTANCE)
                .serviceConf(ServiceConfiguration.builder()
                        .from(serviceConf)
                        .tlsKeyExchangeMode(TlsKeyExchangeMode.PREFER_PQ)
                        .build())
                .securityProvider(classicalProvider)
                .channelName("channelName")
                .build());
        assertThat(afterFailedReload).isSameAs(preferPqEntry);

        ChannelCache.ApacheCacheEntry classicalEntry = cache.getApacheClient(ImmutableApacheClientRequest.builder()
                .dnsResolver(StubDnsResolver.INSTANCE)
                .serviceConf(ServiceConfiguration.builder()
                        .from(serviceConf)
                        .tlsKeyExchangeMode(TlsKeyExchangeMode.CLASSICAL)
                        .build())
                .securityProvider(classicalProvider)
                .channelName("channelName")
                .build());
        assertThat(classicalEntry.conf().tlsKeyExchangeMode()).contains(TlsKeyExchangeMode.CLASSICAL);
    }

    private SampleServiceBlocking sampleServiceBlocking(ApacheHttpClientChannels.CloseableClient apache) {
        return SampleServiceBlocking.of(
                ApacheHttpClientChannels.createSingleUri(uri, apache),
                DefaultConjureRuntime.builder().build());
    }

    private enum StubDnsResolver implements DialogueDnsResolver {
        INSTANCE;

        @Override
        public ImmutableSet<InetAddress> resolve(String hostname) {
            try {
                return ImmutableSet.copyOf(InetAddress.getAllByName(hostname));
            } catch (UnknownHostException ignored) {
                return ImmutableSet.of();
            }
        }
    }

    /**
     * An unregistered TLS {@link Provider} whose {@link SSLEngine} only advertises TLS 1.2 (never
     * {@code X25519MLKEM768}) and whose {@link SSLSocketFactory} is distinct from the JVM default provider's class,
     * so tests can verify that {@link ChannelCache} probes the explicit provider directly even on PQ-capable JDKs.
     */
    private static final class ClassicalOnlyProvider extends Provider {
        ClassicalOnlyProvider() {
            super("TestClassicalProvider", "1.0", "Classical-only TLS provider for testing");
            putService(
                    new Service(
                            this,
                            "SSLContext",
                            "TLS",
                            ClassicalOnlySslContextSpi.class.getName(),
                            List.of(),
                            Map.of()) {
                        @Override
                        public Object newInstance(Object _constructorParameter) throws NoSuchAlgorithmException {
                            return new ClassicalOnlySslContextSpi(SSLContext.getInstance("TLS"));
                        }
                    });
        }
    }

    private static final class ClassicalOnlySslContextSpi extends SSLContextSpi {
        private final SSLContext delegate;

        ClassicalOnlySslContextSpi(SSLContext delegate) {
            this.delegate = delegate;
        }

        @Override
        protected void engineInit(KeyManager[] km, TrustManager[] tm, SecureRandom sr) throws KeyManagementException {
            delegate.init(km, tm, sr);
        }

        @Override
        protected SSLSocketFactory engineGetSocketFactory() {
            SSLSocketFactory delegateFactory = delegate.getSocketFactory();
            return new SSLSocketFactory() {
                @Override
                public String[] getDefaultCipherSuites() {
                    return delegateFactory.getDefaultCipherSuites();
                }

                @Override
                public String[] getSupportedCipherSuites() {
                    return delegateFactory.getSupportedCipherSuites();
                }

                @Override
                public Socket createSocket(Socket socket, String host, int port, boolean autoClose) throws IOException {
                    return delegateFactory.createSocket(socket, host, port, autoClose);
                }

                @Override
                public Socket createSocket(String host, int port) throws IOException {
                    return delegateFactory.createSocket(host, port);
                }

                @Override
                public Socket createSocket(String host, int port, InetAddress localHost, int localPort)
                        throws IOException {
                    return delegateFactory.createSocket(host, port, localHost, localPort);
                }

                @Override
                public Socket createSocket(InetAddress host, int port) throws IOException {
                    return delegateFactory.createSocket(host, port);
                }

                @Override
                public Socket createSocket(InetAddress address, int port, InetAddress localAddress, int localPort)
                        throws IOException {
                    return delegateFactory.createSocket(address, port, localAddress, localPort);
                }
            };
        }

        @Override
        protected SSLServerSocketFactory engineGetServerSocketFactory() {
            return delegate.getServerSocketFactory();
        }

        @Override
        protected SSLEngine engineCreateSSLEngine() {
            return new Tls12OnlySslEngine(delegate.createSSLEngine());
        }

        @Override
        protected SSLEngine engineCreateSSLEngine(String host, int port) {
            return new Tls12OnlySslEngine(delegate.createSSLEngine(host, port));
        }

        @Override
        protected SSLSessionContext engineGetServerSessionContext() {
            return delegate.getServerSessionContext();
        }

        @Override
        protected SSLSessionContext engineGetClientSessionContext() {
            return delegate.getClientSessionContext();
        }
    }

    private static final class Tls12OnlySslEngine extends SSLEngine {
        private final SSLEngine delegate;

        Tls12OnlySslEngine(SSLEngine delegate) {
            this.delegate = delegate;
        }

        @Override
        public void setSSLParameters(SSLParameters params) {
            params.setProtocols(new String[] {"TLSv1.2"});
            delegate.setSSLParameters(params);
        }

        @Override
        public SSLParameters getSSLParameters() {
            return delegate.getSSLParameters();
        }

        @Override
        public SSLEngineResult wrap(ByteBuffer[] srcs, int offset, int length, ByteBuffer dst) throws SSLException {
            return delegate.wrap(srcs, offset, length, dst);
        }

        @Override
        public SSLEngineResult unwrap(ByteBuffer src, ByteBuffer[] dsts, int offset, int length) throws SSLException {
            return delegate.unwrap(src, dsts, offset, length);
        }

        @Override
        public Runnable getDelegatedTask() {
            return delegate.getDelegatedTask();
        }

        @Override
        public void closeInbound() throws SSLException {
            delegate.closeInbound();
        }

        @Override
        public boolean isInboundDone() {
            return delegate.isInboundDone();
        }

        @Override
        public void closeOutbound() {
            delegate.closeOutbound();
        }

        @Override
        public boolean isOutboundDone() {
            return delegate.isOutboundDone();
        }

        @Override
        public String[] getSupportedCipherSuites() {
            return delegate.getSupportedCipherSuites();
        }

        @Override
        public String[] getEnabledCipherSuites() {
            return delegate.getEnabledCipherSuites();
        }

        @Override
        public void setEnabledCipherSuites(String[] suites) {
            delegate.setEnabledCipherSuites(suites);
        }

        @Override
        public String[] getSupportedProtocols() {
            return delegate.getSupportedProtocols();
        }

        @Override
        public String[] getEnabledProtocols() {
            return delegate.getEnabledProtocols();
        }

        @Override
        public void setEnabledProtocols(String[] protocols) {
            delegate.setEnabledProtocols(protocols);
        }

        @Override
        public SSLSession getSession() {
            return delegate.getSession();
        }

        @Override
        public void beginHandshake() throws SSLException {
            delegate.beginHandshake();
        }

        @Override
        public SSLEngineResult.HandshakeStatus getHandshakeStatus() {
            return delegate.getHandshakeStatus();
        }

        @Override
        public void setUseClientMode(boolean mode) {
            delegate.setUseClientMode(mode);
        }

        @Override
        public boolean getUseClientMode() {
            return delegate.getUseClientMode();
        }

        @Override
        public void setNeedClientAuth(boolean need) {
            delegate.setNeedClientAuth(need);
        }

        @Override
        public boolean getNeedClientAuth() {
            return delegate.getNeedClientAuth();
        }

        @Override
        public void setWantClientAuth(boolean want) {
            delegate.setWantClientAuth(want);
        }

        @Override
        public boolean getWantClientAuth() {
            return delegate.getWantClientAuth();
        }

        @Override
        public void setEnableSessionCreation(boolean flag) {
            delegate.setEnableSessionCreation(flag);
        }

        @Override
        public boolean getEnableSessionCreation() {
            return delegate.getEnableSessionCreation();
        }
    }
}
