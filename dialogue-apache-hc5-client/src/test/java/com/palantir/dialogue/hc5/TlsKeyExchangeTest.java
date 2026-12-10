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
import static org.assertj.core.api.Assumptions.assumeThat;

import com.palantir.conjure.java.api.config.service.TlsKeyExchangeMode;
import com.palantir.conjure.java.client.config.ClientConfiguration;
import com.palantir.conjure.java.config.ssl.SslSocketFactories;
import com.palantir.dialogue.Channel;
import com.palantir.dialogue.Request;
import com.palantir.dialogue.Response;
import com.palantir.dialogue.TestConfigurations;
import com.palantir.dialogue.TestEndpoint;
import com.palantir.logsafe.exceptions.SafeIllegalStateException;
import io.undertow.Undertow;
import io.undertow.server.handlers.ResponseCodeHandler;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import org.apache.hc.client5.http.ssl.DefaultHostnameVerifier;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * Verifies that Dialogue clients apply the configured {@link TlsKeyExchangeMode} to their TLS connections. The mode
 * itself is implemented, and unit tested, by {@link com.palantir.conjure.java.client.config.TlsKeyExchangeModes}.
 */
final class TlsKeyExchangeTest {

    private static final String HYBRID = "X25519MLKEM768";

    // IANA TLS Supported Groups registry values.
    private static final int X25519_ID = 0x001D;
    private static final int SECP256R1_ID = 0x0017;
    private static final int SECP384R1_ID = 0x0018;
    private static final int SECP256R1MLKEM768_ID = 0x11EB;
    private static final int X25519MLKEM768_ID = 0x11EC;
    private static final int SECP384R1MLKEM1024_ID = 0x11ED;

    private static final int TLS_V1_3_ID = 0x0304;

    private static final int SUPPORTED_GROUPS_EXTENSION = 10;
    private static final int SUPPORTED_VERSIONS_EXTENSION = 43;
    private static final int KEY_SHARE_EXTENSION = 51;

    @Test
    void upgrade_classical_setsClassicalAllowlist() throws IOException {
        assumeNamedGroupsSupported();
        SSLContext sslContext = SslSocketFactories.createSslContext(TestConfigurations.SSL_CONFIG);
        Undertow undertow = Undertow.builder()
                .addHttpsListener(0, "localhost", sslContext, new ResponseCodeHandler(200))
                .build();
        undertow.start();
        try {
            int port = ((InetSocketAddress) undertow.getListenerInfo().get(0).getAddress()).getPort();
            // Simulates a JVM whose defaults prefer the hybrid group. JSSE accepts names it doesn't recognize here,
            // so this works on JDKs that predate JEP 527.
            SSLSocketFactory socketFactory = new NamedGroupsSocketFactory(
                    sslContext.getSocketFactory(), new String[] {HYBRID, "x25519", "secp256r1"});
            DialogueTlsSocketStrategy strategy = strategy(socketFactory, TlsKeyExchangeMode.CLASSICAL);

            try (Socket plain = new Socket(InetAddress.getLoopbackAddress(), port);
                    SSLSocket upgraded = strategy.upgrade(plain, "localhost", port, null, null)) {
                assertThat(upgraded.getSession().isValid()).isTrue();
                assertThat(getNamedGroups(upgraded.getSSLParameters()))
                        .containsExactly("x25519", "secp384r1", "secp256r1");
            }
        } finally {
            undertow.stop();
        }
    }

    @Test
    void clientHello_preferPq_sendsPqBeforeClassicalWithDualKeyShares() throws Exception {
        assumeHybridGroupEnabledByDefault();
        Map<Integer, ByteBuffer> extensions = captureClientHelloExtensions(TlsKeyExchangeMode.PREFER_PQ);
        assertThat(supportedGroups(extensions.get(SUPPORTED_GROUPS_EXTENSION)))
                .containsExactly(
                        X25519MLKEM768_ID,
                        SECP384R1MLKEM1024_ID,
                        SECP256R1MLKEM768_ID,
                        X25519_ID,
                        SECP384R1_ID,
                        SECP256R1_ID);
        assertThat(keyShareGroups(extensions.get(KEY_SHARE_EXTENSION))).containsExactly(X25519MLKEM768_ID, X25519_ID);
        assertThat(supportedVersions(extensions.get(SUPPORTED_VERSIONS_EXTENSION)))
                .contains(TLS_V1_3_ID)
                .hasSizeGreaterThan(1);
    }

    @Test
    void clientHello_strictPq_offersOnlyPqGroupsAndTls13() throws Exception {
        assumeHybridGroupEnabledByDefault();
        Map<Integer, ByteBuffer> extensions = captureClientHelloExtensions(TlsKeyExchangeMode.STRICT_PQ);
        assertThat(supportedGroups(extensions.get(SUPPORTED_GROUPS_EXTENSION)))
                .containsExactly(X25519MLKEM768_ID, SECP384R1MLKEM1024_ID, SECP256R1MLKEM768_ID);
        assertThat(keyShareGroups(extensions.get(KEY_SHARE_EXTENSION))).containsExactly(X25519MLKEM768_ID);
        assertThat(supportedVersions(extensions.get(SUPPORTED_VERSIONS_EXTENSION)))
                .containsExactly(TLS_V1_3_ID);
    }

    /**
     * The JVM's named groups (from the JDK defaults, or jdk.tls.namedGroups) may exclude the PQ groups, or order the
     * groups differently; PREFER_PQ still applies the PQ-before-classical allowlist, with key shares for
     * X25519MLKEM768 and x25519.
     */
    @Test
    void clientHello_preferPq_overridesJvmNamedGroups() throws Exception {
        assumeHybridGroupEnabledByDefault();
        SSLSocketFactory jvmConfiguredFactory = new NamedGroupsSocketFactory(
                SslSocketFactories.createSslSocketFactory(TestConfigurations.SSL_CONFIG),
                new String[] {"secp256r1", "x25519"});
        Map<Integer, ByteBuffer> extensions =
                captureClientHelloExtensions(jvmConfiguredFactory, TlsKeyExchangeMode.PREFER_PQ);
        assertThat(supportedGroups(extensions.get(SUPPORTED_GROUPS_EXTENSION)))
                .containsExactly(
                        X25519MLKEM768_ID,
                        SECP384R1MLKEM1024_ID,
                        SECP256R1MLKEM768_ID,
                        X25519_ID,
                        SECP384R1_ID,
                        SECP256R1_ID);
        assertThat(keyShareGroups(extensions.get(KEY_SHARE_EXTENSION))).containsExactly(X25519MLKEM768_ID, X25519_ID);
    }

    /** STRICT_PQ offers only the PQ allowlist even if the JVM's named groups exclude them. */
    @Test
    void clientHello_strictPq_overridesJvmNamedGroups() throws Exception {
        assumeHybridGroupEnabledByDefault();
        SSLSocketFactory jvmConfiguredFactory = new NamedGroupsSocketFactory(
                SslSocketFactories.createSslSocketFactory(TestConfigurations.SSL_CONFIG),
                new String[] {"secp256r1", "x25519"});
        Map<Integer, ByteBuffer> extensions =
                captureClientHelloExtensions(jvmConfiguredFactory, TlsKeyExchangeMode.STRICT_PQ);
        assertThat(supportedGroups(extensions.get(SUPPORTED_GROUPS_EXTENSION)))
                .containsExactly(X25519MLKEM768_ID, SECP384R1MLKEM1024_ID, SECP256R1MLKEM768_ID);
        assertThat(keyShareGroups(extensions.get(KEY_SHARE_EXTENSION))).containsExactly(X25519MLKEM768_ID);
    }

    @Test
    void clientHello_classical_offersOnlyClassicalGroups() throws Exception {
        assumeHybridGroupEnabledByDefault();
        Map<Integer, ByteBuffer> extensions = captureClientHelloExtensions(TlsKeyExchangeMode.CLASSICAL);
        assertThat(supportedGroups(extensions.get(SUPPORTED_GROUPS_EXTENSION)))
                .containsExactly(X25519_ID, SECP384R1_ID, SECP256R1_ID);
        assertThat(keyShareGroups(extensions.get(KEY_SHARE_EXTENSION))).containsExactly(X25519_ID, SECP384R1_ID);
    }

    @ParameterizedTest
    @EnumSource(TlsKeyExchangeMode.class)
    void handshake_succeedsAgainstServerWithDefaultGroups(TlsKeyExchangeMode mode) throws Exception {
        assumeHybridGroupEnabledByDefault();
        assertThat(handshake(null, mode)).isEqualTo("TLSv1.3");
    }

    @ParameterizedTest
    @EnumSource(
            value = TlsKeyExchangeMode.class,
            names = {"PREFER_PQ", "STRICT_PQ"})
    void handshake_succeedsAgainstServerRequiringHybridGroup(TlsKeyExchangeMode mode) throws Exception {
        assumeHybridGroupEnabledByDefault();
        assertThat(handshake(new String[] {HYBRID}, mode)).isEqualTo("TLSv1.3");
    }

    @ParameterizedTest
    @EnumSource(
            value = TlsKeyExchangeMode.class,
            names = {"PREFER_PQ", "STRICT_PQ"})
    void handshake_succeedsAgainstServerRequiringHybridGroupWhenJvmExcludesIt(TlsKeyExchangeMode mode)
            throws Exception {
        assumeHybridGroupEnabledByDefault();
        SSLSocketFactory jvmConfiguredFactory = new NamedGroupsSocketFactory(
                SslSocketFactories.createSslContext(TestConfigurations.SSL_CONFIG)
                        .getSocketFactory(),
                new String[] {"x25519", "secp256r1"});
        assertThat(handshake(jvmConfiguredFactory, new String[] {HYBRID}, mode)).isEqualTo("TLSv1.3");
    }

    @Test
    void handshake_classical_failsAgainstServerRequiringHybridGroup() {
        assumeHybridGroupEnabledByDefault();
        assertThatThrownBy(() -> handshake(new String[] {HYBRID}, TlsKeyExchangeMode.CLASSICAL))
                .isInstanceOf(SSLException.class)
                .hasMessageContaining("Received fatal alert");
    }

    @ParameterizedTest
    @EnumSource(
            value = TlsKeyExchangeMode.class,
            names = {"PREFER_PQ", "CLASSICAL"})
    void handshake_fallsBackAgainstServerWithoutHybridGroup(TlsKeyExchangeMode mode) throws Exception {
        assumeHybridGroupEnabledByDefault();
        assertThat(handshake(new String[] {"x25519", "secp256r1"}, mode)).isEqualTo("TLSv1.3");
    }

    @Test
    void handshake_strictPq_failsAgainstServerWithoutHybridGroup() {
        assumeHybridGroupEnabledByDefault();
        // The server rejects the ClientHello with a fatal alert; JSSE servers send unexpected_message.
        assertThatThrownBy(() -> handshake(new String[] {"x25519", "secp256r1"}, TlsKeyExchangeMode.STRICT_PQ))
                .isInstanceOf(SSLException.class)
                .hasMessageContaining("Received fatal alert");
    }

    @ParameterizedTest
    @EnumSource(
            value = TlsKeyExchangeMode.class,
            names = {"PREFER_PQ", "CLASSICAL"})
    void handshake_tls12OnlyServer_succeedsInNonStrictModes(TlsKeyExchangeMode mode) throws Exception {
        assertThat(handshakeWithServerProtocols(new String[] {"TLSv1.2"}, mode)).isEqualTo("TLSv1.2");
    }

    @Test
    void handshake_tls12OnlyServer_strictPqFails() {
        assertThatThrownBy(() -> handshakeWithServerProtocols(new String[] {"TLSv1.2"}, TlsKeyExchangeMode.STRICT_PQ))
                .isInstanceOf(SSLException.class);
    }

    @Test
    void clientBuilder_strictPq_buildsWhenJvmExcludesHybridGroup() throws IOException {
        assumeHybridGroupEnabledByDefault();
        ApacheHttpClientChannels.clientBuilder()
                .clientConfiguration(classicalOnlyConfiguration(TlsKeyExchangeMode.STRICT_PQ))
                .clientName("test")
                .build()
                .close();
    }

    @Test
    void clientBuilder_strictPq_failsWithoutJdkSupport() {
        assumeHybridGroupDisabledByDefault();
        ClientConfiguration conf = ClientConfiguration.builder()
                .from(TestConfigurations.create("https://localhost"))
                .tlsKeyExchangeMode(TlsKeyExchangeMode.STRICT_PQ)
                .build();
        assertThatThrownBy(() -> ApacheHttpClientChannels.clientBuilder()
                        .clientConfiguration(conf)
                        .clientName("test")
                        .build())
                .isInstanceOf(SafeIllegalStateException.class)
                .hasMessageContaining("STRICT_PQ");
        assertThatThrownBy(() -> ApacheHttpClientChannels.create(conf, "test"))
                .isInstanceOf(SafeIllegalStateException.class)
                .hasMessageContaining("STRICT_PQ");
    }

    @Test
    void clientBuilder_strictPq_customSocketFactory_skipsDefaultProviderCheck() throws IOException {
        assumeHybridGroupDisabledByDefault();
        ClientConfiguration conf = classicalOnlyConfiguration(TlsKeyExchangeMode.STRICT_PQ);
        ApacheHttpClientChannels.clientBuilder()
                .clientConfiguration(conf)
                .clientName("test")
                .build()
                .close();
    }

    @Test
    void clientBuilder_defaultAndClassical_buildWithoutHybridGroup() throws Exception {
        assumeNamedGroupsSupported();
        ClientConfiguration conf = classicalOnlyConfiguration(TlsKeyExchangeMode.CLASSICAL);
        for (ClientConfiguration candidate : List.of(
                conf,
                ClientConfiguration.builder()
                        .from(conf)
                        .tlsKeyExchangeMode(Optional.empty())
                        .build())) {
            ApacheHttpClientChannels.clientBuilder()
                    .clientConfiguration(candidate)
                    .clientName("test")
                    .build()
                    .close();
        }
    }

    private static ClientConfiguration classicalOnlyConfiguration(TlsKeyExchangeMode mode) {
        return ClientConfiguration.builder()
                .from(TestConfigurations.create("https://localhost"))
                .sslSocketFactory(new NamedGroupsSocketFactory(
                        SslSocketFactories.createSslSocketFactory(TestConfigurations.SSL_CONFIG),
                        new String[] {"x25519", "secp256r1"}))
                .tlsKeyExchangeMode(mode)
                .build();
    }

    @Test
    void clientBuilder_strictPq_executesRequest() throws Exception {
        assumeHybridGroupEnabledByDefault();
        SSLContext sslContext = SslSocketFactories.createSslContext(TestConfigurations.SSL_CONFIG);
        Undertow undertow = Undertow.builder()
                .addHttpsListener(0, "localhost", sslContext, new ResponseCodeHandler(200))
                .build();
        undertow.start();
        try {
            int port = ((InetSocketAddress) undertow.getListenerInfo().get(0).getAddress()).getPort();
            String uri = "https://localhost:" + port;
            try (ApacheHttpClientChannels.CloseableClient client = ApacheHttpClientChannels.clientBuilder()
                    .clientConfiguration(ClientConfiguration.builder()
                            .from(TestConfigurations.create(uri))
                            .tlsKeyExchangeMode(TlsKeyExchangeMode.STRICT_PQ)
                            .build())
                    .clientName("test")
                    .build()) {
                assertThat(get(uri, client)).isEqualTo(200);
            }
        } finally {
            undertow.stop();
        }
    }

    private static int get(String uri, ApacheHttpClientChannels.CloseableClient client) throws Exception {
        Channel channel = ApacheHttpClientChannels.createSingleUri(uri, client);
        try (Response response =
                channel.execute(TestEndpoint.GET, Request.builder().build()).get(10, TimeUnit.SECONDS)) {
            return response.code();
        }
    }

    private static DialogueTlsSocketStrategy strategy(SSLSocketFactory socketFactory, TlsKeyExchangeMode mode) {
        return new DialogueTlsSocketStrategy(
                socketFactory,
                TlsProtocols.get(),
                socketFactory.getDefaultCipherSuites(),
                new DefaultHostnameVerifier(),
                mode);
    }

    /** Captures the first TLS record sent by a client in the given mode, and parses its ClientHello extensions. */
    private static Map<Integer, ByteBuffer> captureClientHelloExtensions(TlsKeyExchangeMode mode) throws Exception {
        return captureClientHelloExtensions(
                SslSocketFactories.createSslContext(TestConfigurations.SSL_CONFIG)
                        .getSocketFactory(),
                mode);
    }

    /** Captures the first TLS record sent by a client using the given socket factory and mode. */
    private static Map<Integer, ByteBuffer> captureClientHelloExtensions(
            SSLSocketFactory clientSocketFactory, TlsKeyExchangeMode mode) throws Exception {
        DialogueTlsSocketStrategy strategy = strategy(clientSocketFactory, mode);
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            // Capture the first TLS record from the client, then hang up without responding.
            Future<byte[]> clientHello = executor.submit(() -> {
                try (Socket accepted = server.accept()) {
                    DataInputStream in = new DataInputStream(accepted.getInputStream());
                    byte[] header = new byte[5];
                    in.readFully(header);
                    byte[] record = new byte[((header[3] & 0xFF) << 8) | (header[4] & 0xFF)];
                    in.readFully(record);
                    return record;
                }
            });

            try (Socket plain = new Socket(InetAddress.getLoopbackAddress(), server.getLocalPort())) {
                assertThatThrownBy(() -> strategy.upgrade(plain, "localhost", server.getLocalPort(), null, null))
                        .isInstanceOf(IOException.class);
            }

            return clientHelloExtensions(clientHello.get(10, TimeUnit.SECONDS));
        } finally {
            executor.shutdownNow();
        }
    }

    /** Performs a handshake against a server restricted to {@code serverProtocols}. */
    private static String handshakeWithServerProtocols(String[] serverProtocols, TlsKeyExchangeMode mode)
            throws Exception {
        return handshake(
                SslSocketFactories.createSslContext(TestConfigurations.SSL_CONFIG)
                        .getSocketFactory(),
                serverProtocols,
                null,
                mode);
    }

    /**
     * Performs a handshake from a client in the given mode with a server using the given named groups, or the JVM
     * defaults if null, returning the negotiated protocol.
     */
    private static String handshake(String @Nullable [] serverNamedGroups, TlsKeyExchangeMode mode) throws Exception {
        return handshake(
                SslSocketFactories.createSslContext(TestConfigurations.SSL_CONFIG)
                        .getSocketFactory(),
                serverNamedGroups,
                mode);
    }

    /** Performs a handshake as {@link #handshake(String[], TlsKeyExchangeMode)}, from the given socket factory. */
    private static String handshake(
            SSLSocketFactory clientSocketFactory, String @Nullable [] serverNamedGroups, TlsKeyExchangeMode mode)
            throws Exception {
        return handshake(clientSocketFactory, null, serverNamedGroups, mode);
    }

    private static String handshake(
            SSLSocketFactory clientSocketFactory,
            String @Nullable [] serverProtocols,
            String @Nullable [] serverNamedGroups,
            TlsKeyExchangeMode mode)
            throws Exception {
        SSLContext sslContext = SslSocketFactories.createSslContext(TestConfigurations.SSL_CONFIG);
        DialogueTlsSocketStrategy strategy = strategy(clientSocketFactory, mode);
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try (SSLServerSocket server = (SSLServerSocket)
                sslContext.getServerSocketFactory().createServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            if (serverProtocols != null || serverNamedGroups != null) {
                SSLParameters serverParameters = server.getSSLParameters();
                if (serverProtocols != null) {
                    serverParameters.setProtocols(serverProtocols);
                }
                if (serverNamedGroups != null) {
                    setNamedGroups(serverParameters, serverNamedGroups);
                }
                server.setSSLParameters(serverParameters);
            }
            Future<?> serverHandshake = executor.submit(() -> {
                try (SSLSocket accepted = (SSLSocket) server.accept()) {
                    accepted.startHandshake();
                    // Wait for the client to finish its side of the handshake before closing.
                    return accepted.getInputStream().read();
                }
            });

            String protocol;
            try (Socket plain = new Socket(InetAddress.getLoopbackAddress(), server.getLocalPort());
                    SSLSocket upgraded = strategy.upgrade(plain, "localhost", server.getLocalPort(), null, null)) {
                protocol = upgraded.getSession().getProtocol();
                upgraded.getOutputStream().write(1);
                upgraded.getOutputStream().flush();
            }
            serverHandshake.get(10, TimeUnit.SECONDS);
            return protocol;
        } finally {
            executor.shutdownNow();
        }
    }

    /** Skips the current test unless the JVM's default named groups include the hybrid group (JEP 527). */
    private static void assumeHybridGroupEnabledByDefault() {
        assumeNamedGroupsSupported();
        String[] defaults = getNamedGroups(SslSocketFactories.createSslContext(TestConfigurations.SSL_CONFIG)
                .getDefaultSSLParameters());
        assumeThat(defaults).isNotNull().anySatisfy(group -> assertThat(group).isEqualToIgnoringCase(HYBRID));
    }

    /**
     * Skips the current test if the JVM's default named groups include the hybrid group, so it only runs on JDKs that
     * do not implement X25519MLKEM768 (or on which it cannot be configured).
     */
    private static void assumeHybridGroupDisabledByDefault() {
        String[] defaults = getNamedGroups(SslSocketFactories.createSslContext(TestConfigurations.SSL_CONFIG)
                .getDefaultSSLParameters());
        if (defaults != null) {
            assumeThat(defaults).noneSatisfy(group -> assertThat(group).isEqualToIgnoringCase(HYBRID));
        }
    }

    /**
     * Invokes {@code SSLParameters#getNamedGroups}, returning null if the runtime does not support it. The method was
     * added in JDK 20, but tests compile against release 17.
     */
    private static String @Nullable [] getNamedGroups(SSLParameters parameters) {
        Method method;
        try {
            method = SSLParameters.class.getMethod("getNamedGroups");
        } catch (NoSuchMethodException e) {
            return null;
        }
        try {
            return (String[]) method.invoke(parameters);
        } catch (IllegalAccessException | InvocationTargetException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Invokes {@code SSLParameters#setNamedGroups}, which was added in JDK 20. */
    private static void setNamedGroups(SSLParameters parameters, String[] namedGroups) {
        try {
            SSLParameters.class.getMethod("setNamedGroups", String[].class).invoke(parameters, (Object) namedGroups);
        } catch (NoSuchMethodException | IllegalAccessException | InvocationTargetException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Parses a ClientHello handshake message into its extensions, keyed by extension type. */
    private static Map<Integer, ByteBuffer> clientHelloExtensions(byte[] handshake) {
        ByteBuffer buffer = ByteBuffer.wrap(handshake);
        assertThat(buffer.get()).as("handshake type").isEqualTo((byte) 1);
        skip(buffer, 3); // handshake length
        skip(buffer, 2 + 32); // legacy_version, random
        skip(buffer, buffer.get() & 0xFF); // legacy_session_id
        skip(buffer, buffer.getShort() & 0xFFFF); // cipher_suites
        skip(buffer, buffer.get() & 0xFF); // legacy_compression_methods
        ByteBuffer extensions = slice(buffer, buffer.getShort() & 0xFFFF);
        Map<Integer, ByteBuffer> result = new HashMap<>();
        while (extensions.hasRemaining()) {
            int type = extensions.getShort() & 0xFFFF;
            result.put(type, slice(extensions, extensions.getShort() & 0xFFFF));
        }
        return result;
    }

    private static List<Integer> supportedGroups(ByteBuffer extension) {
        return uint16List(slice(extension, extension.getShort() & 0xFFFF));
    }

    private static List<Integer> supportedVersions(ByteBuffer extension) {
        return uint16List(slice(extension, extension.get() & 0xFF));
    }

    private static List<Integer> keyShareGroups(ByteBuffer extension) {
        ByteBuffer shares = slice(extension, extension.getShort() & 0xFFFF);
        List<Integer> result = new ArrayList<>();
        while (shares.hasRemaining()) {
            result.add(shares.getShort() & 0xFFFF);
            skip(shares, shares.getShort() & 0xFFFF); // key_exchange
        }
        return result;
    }

    private static List<Integer> uint16List(ByteBuffer buffer) {
        List<Integer> result = new ArrayList<>();
        while (buffer.hasRemaining()) {
            result.add(buffer.getShort() & 0xFFFF);
        }
        return result;
    }

    private static ByteBuffer slice(ByteBuffer buffer, int length) {
        ByteBuffer slice = buffer.slice();
        slice.limit(length);
        skip(buffer, length);
        return slice;
    }

    private static void skip(ByteBuffer buffer, int length) {
        buffer.position(buffer.position() + length);
    }

    /** Skips the current test on runtimes without {@code SSLParameters#getNamedGroups}, which was added in JDK 20. */
    private static void assumeNamedGroupsSupported() {
        try (SSLSocket unconnected =
                (SSLSocket) SslSocketFactories.createSslSocketFactory(TestConfigurations.SSL_CONFIG)
                        .createSocket()) {
            assumeThat(getNamedGroups(unconnected.getSSLParameters())).isNotNull();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * Returns sockets whose named groups are preconfigured, as if set by {@code jdk.tls.namedGroups}. If the named
     * groups are null, unconnected sockets are unsupported, as for {@code SSLSocketFactory} implementations that
     * don't override {@link javax.net.SocketFactory#createSocket()}.
     */
    private static final class NamedGroupsSocketFactory extends SSLSocketFactory {
        private final SSLSocketFactory delegate;
        private final String @Nullable [] namedGroups;

        NamedGroupsSocketFactory(SSLSocketFactory delegate, String @Nullable [] namedGroups) {
            this.delegate = delegate;
            this.namedGroups = namedGroups;
        }

        private Socket configure(Socket socket) {
            if (namedGroups == null) {
                return socket;
            }
            SSLSocket sslSocket = (SSLSocket) socket;
            SSLParameters parameters = sslSocket.getSSLParameters();
            setNamedGroups(parameters, namedGroups);
            sslSocket.setSSLParameters(parameters);
            return sslSocket;
        }

        @Override
        public Socket createSocket() throws IOException {
            if (namedGroups == null) {
                return super.createSocket();
            }
            return configure(delegate.createSocket());
        }

        @Override
        public Socket createSocket(Socket socket, String host, int port, boolean autoClose) throws IOException {
            return configure(delegate.createSocket(socket, host, port, autoClose));
        }

        @Override
        public Socket createSocket(String host, int port) throws IOException {
            return configure(delegate.createSocket(host, port));
        }

        @Override
        public Socket createSocket(String host, int port, InetAddress localHost, int localPort) throws IOException {
            return configure(delegate.createSocket(host, port, localHost, localPort));
        }

        @Override
        public Socket createSocket(InetAddress host, int port) throws IOException {
            return configure(delegate.createSocket(host, port));
        }

        @Override
        public Socket createSocket(InetAddress address, int port, InetAddress localAddress, int localPort)
                throws IOException {
            return configure(delegate.createSocket(address, port, localAddress, localPort));
        }

        @Override
        public String[] getDefaultCipherSuites() {
            return delegate.getDefaultCipherSuites();
        }

        @Override
        public String[] getSupportedCipherSuites() {
            return delegate.getSupportedCipherSuites();
        }
    }
}
