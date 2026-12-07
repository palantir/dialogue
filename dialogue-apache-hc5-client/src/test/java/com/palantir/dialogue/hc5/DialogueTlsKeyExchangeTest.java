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
import com.palantir.logsafe.exceptions.SafeIllegalArgumentException;
import com.palantir.logsafe.exceptions.SafeIllegalStateException;
import io.undertow.Undertow;
import io.undertow.server.handlers.ResponseCodeHandler;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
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
import javax.net.ssl.SSLHandshakeException;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import org.apache.hc.client5.http.ssl.DefaultHostnameVerifier;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

final class DialogueTlsKeyExchangeTest {

    private static final String HYBRID = DialogueTlsKeyExchange.X25519MLKEM768;
    private static final String SECP256R1_MLKEM768 = "SecP256r1MLKEM768";

    // IANA TLS Supported Groups registry values.
    private static final int X25519_ID = 0x001D;
    private static final int SECP256R1_ID = 0x0017;
    private static final int X25519MLKEM768_ID = 0x11EC;

    private static final int TLS_V1_3_ID = 0x0304;

    private static final int SUPPORTED_GROUPS_EXTENSION = 10;
    private static final int SUPPORTED_VERSIONS_EXTENSION = 43;
    private static final int KEY_SHARE_EXTENSION = 51;

    @Test
    void preferPqNamedGroups_putsHybridThenX25519First() {
        assertThat(DialogueTlsKeyExchange.preferPqNamedGroups(new String[] {"secp256r1", "x25519", HYBRID, "x448"}))
                .containsExactly(HYBRID, "x25519", "secp256r1", "x448");
    }

    @Test
    void preferPqNamedGroups_addsMissingGroups() {
        assertThat(DialogueTlsKeyExchange.preferPqNamedGroups(new String[] {"secp256r1"}))
                .containsExactly(HYBRID, "x25519", "secp256r1");
        assertThat(DialogueTlsKeyExchange.preferPqNamedGroups(new String[0])).containsExactly(HYBRID, "x25519");
    }

    @Test
    void preferPqNamedGroups_keepsOtherHybridGroupsInOrder() {
        assertThat(DialogueTlsKeyExchange.preferPqNamedGroups(
                        new String[] {"secp256r1", SECP256R1_MLKEM768, "x25519", HYBRID}))
                .containsExactly(HYBRID, "x25519", "secp256r1", SECP256R1_MLKEM768);
    }

    @Test
    void preferPqNamedGroups_isCaseInsensitive() {
        assertThat(DialogueTlsKeyExchange.preferPqNamedGroups(new String[] {"X25519", "x25519mlkem768", "secp256r1"}))
                .containsExactly(HYBRID, "x25519", "secp256r1");
    }

    @Test
    void classicalNamedGroups_removesAllHybridGroups() {
        assertThat(DialogueTlsKeyExchange.classicalNamedGroups(
                        new String[] {SECP256R1_MLKEM768, "x25519", "x25519mlkem768", "secp256r1"}))
                .containsExactly("x25519", "secp256r1");
    }

    @Test
    void classicalNamedGroups_noOpWhenAbsent() {
        assertThat(DialogueTlsKeyExchange.classicalNamedGroups(new String[] {"x25519", "secp256r1"}))
                .containsExactly("x25519", "secp256r1");
    }

    @Test
    void apply_preferPq_putsHybridThenX25519First() throws SSLHandshakeException {
        SSLParameters parameters = parametersWithNamedGroups("secp256r1", "x25519");
        DialogueTlsKeyExchange.apply(parameters, TlsKeyExchangeMode.PREFER_PQ);
        assertThat(DialogueTlsKeyExchange.getNamedGroups(parameters)).containsExactly(HYBRID, "x25519", "secp256r1");
    }

    @Test
    void apply_preferPq_leavesUnsetNamedGroupsUnset() throws SSLHandshakeException {
        // Doesn't require JDK 20+: a new SSLParameters has no named groups, and older runtimes also report null.
        SSLParameters parameters = new SSLParameters();
        DialogueTlsKeyExchange.apply(parameters, TlsKeyExchangeMode.PREFER_PQ);
        assertThat(DialogueTlsKeyExchange.getNamedGroups(parameters)).isNull();
    }

    @Test
    void apply_classical_removesHybridGroups() throws SSLHandshakeException {
        SSLParameters parameters = parametersWithNamedGroups(HYBRID, "x25519", "secp256r1");
        DialogueTlsKeyExchange.apply(parameters, TlsKeyExchangeMode.CLASSICAL);
        assertThat(DialogueTlsKeyExchange.getNamedGroups(parameters)).containsExactly("x25519", "secp256r1");
    }

    @Test
    void apply_classical_throwsWithOnlyHybridGroups() {
        SSLParameters parameters = parametersWithNamedGroups(HYBRID, SECP256R1_MLKEM768);
        assertThatThrownBy(() -> DialogueTlsKeyExchange.apply(parameters, TlsKeyExchangeMode.CLASSICAL))
                .isInstanceOf(SSLHandshakeException.class)
                .hasMessageContaining("CLASSICAL");
    }

    @Test
    void apply_classical_leavesUnsetNamedGroupsUnset() throws SSLHandshakeException {
        SSLParameters parameters = new SSLParameters();
        DialogueTlsKeyExchange.apply(parameters, TlsKeyExchangeMode.CLASSICAL);
        assertThat(DialogueTlsKeyExchange.getNamedGroups(parameters)).isNull();
    }

    @Test
    void strictPqNamedGroups_putsHybridFirstAndKeepsOtherHybridGroups() {
        assertThat(DialogueTlsKeyExchange.strictPqNamedGroups(
                        new String[] {"x25519", SECP256R1_MLKEM768, "secp256r1", "x25519mlkem768", "ffdhe2048"}))
                .containsExactly(HYBRID, SECP256R1_MLKEM768);
    }

    @Test
    void strictPqNamedGroups_addsHybridGroup() {
        assertThat(DialogueTlsKeyExchange.strictPqNamedGroups(new String[] {"x25519", "secp256r1"}))
                .containsExactly(HYBRID);
        assertThat(DialogueTlsKeyExchange.strictPqNamedGroups(new String[0])).containsExactly(HYBRID);
    }

    @Test
    void apply_strictPq_putsHybridFirstAndKeepsOtherHybridGroups() throws SSLHandshakeException {
        SSLParameters parameters =
                parametersWithNamedGroups("x25519", "secp256r1mlkem768", "secp256r1", HYBRID, "ffdhe2048");
        DialogueTlsKeyExchange.apply(parameters, TlsKeyExchangeMode.STRICT_PQ);
        assertThat(DialogueTlsKeyExchange.getNamedGroups(parameters)).containsExactly(HYBRID, "secp256r1mlkem768");
    }

    @Test
    void apply_strictPq_addsHybridGroupWhenJvmExcludesIt() throws SSLHandshakeException {
        SSLParameters parameters = parametersWithNamedGroups("x25519", "secp256r1");
        DialogueTlsKeyExchange.apply(parameters, TlsKeyExchangeMode.STRICT_PQ);
        assertThat(DialogueTlsKeyExchange.getNamedGroups(parameters)).containsExactly(HYBRID);
    }

    @Test
    void apply_strictPq_setsHybridGroupWhenNamedGroupsUnset() throws SSLHandshakeException {
        assumeNamedGroupsSupported();
        SSLParameters parameters = new SSLParameters();
        DialogueTlsKeyExchange.apply(parameters, TlsKeyExchangeMode.STRICT_PQ);
        assertThat(DialogueTlsKeyExchange.getNamedGroups(parameters)).containsExactly(HYBRID);
    }

    @Test
    void supportedProtocols_strictPq_restrictsToTls13() {
        assertThat(DialogueTlsKeyExchange.supportedProtocols(
                        new String[] {"TLSv1.3", "TLSv1.2"}, TlsKeyExchangeMode.STRICT_PQ))
                .containsExactly("TLSv1.3");
    }

    @Test
    void supportedProtocols_strictPq_throwsWithoutTls13() {
        assertThatThrownBy(() -> DialogueTlsKeyExchange.supportedProtocols(
                        new String[] {"TLSv1.2"}, TlsKeyExchangeMode.STRICT_PQ))
                .isInstanceOf(SafeIllegalArgumentException.class);
    }

    @ParameterizedTest
    @EnumSource(
            value = TlsKeyExchangeMode.class,
            names = {"PREFER_PQ", "CLASSICAL"})
    void supportedProtocols_otherModes_unchanged(TlsKeyExchangeMode mode) {
        assertThat(DialogueTlsKeyExchange.supportedProtocols(new String[] {"TLSv1.3", "TLSv1.2"}, mode))
                .containsExactly("TLSv1.3", "TLSv1.2");
    }

    /** The test JVM doesn't set jdk.tls.namedGroups, so its defaults include the hybrid group iff the JDK has it. */
    @Test
    void probeX25519MlKem768Support_matchesJvmDefaults() {
        String[] defaults =
                DialogueTlsKeyExchange.getNamedGroups(SslSocketFactories.createSslContext(TestConfigurations.SSL_CONFIG)
                        .getDefaultSSLParameters());
        boolean enabledByDefault =
                defaults != null && Arrays.stream(defaults).anyMatch(group -> group.equalsIgnoreCase(HYBRID));
        assertThat(DialogueTlsKeyExchange.probeX25519MlKem768Support()).isEqualTo(enabledByDefault);
    }

    @Test
    void offersNamedGroup_falseForTruncatedOrUnexpectedRecords() {
        assertThat(DialogueTlsKeyExchange.offersNamedGroup(ByteBuffer.allocate(0), X25519MLKEM768_ID))
                .isFalse();
        // A handshake record header, truncated before the ClientHello.
        assertThat(DialogueTlsKeyExchange.offersNamedGroup(
                        ByteBuffer.wrap(new byte[] {22, 3, 1, 0, 10, 1}), X25519MLKEM768_ID))
                .isFalse();
        // An alert record.
        assertThat(DialogueTlsKeyExchange.offersNamedGroup(
                        ByteBuffer.wrap(new byte[] {21, 3, 3, 0, 2, 2, 40}), X25519MLKEM768_ID))
                .isFalse();
    }

    @Test
    void checkSupported_strictPq_throwsWithoutJdkSupport() {
        assertThatThrownBy(() -> DialogueTlsKeyExchange.checkSupported(TlsKeyExchangeMode.STRICT_PQ, "test", false))
                .isInstanceOf(SafeIllegalStateException.class)
                .hasMessageContaining("STRICT_PQ");
    }

    @ParameterizedTest
    @EnumSource(
            value = TlsKeyExchangeMode.class,
            names = {"PREFER_PQ", "CLASSICAL"})
    void checkSupported_otherModes_allowMissingJdkSupport(TlsKeyExchangeMode mode) {
        DialogueTlsKeyExchange.checkSupported(mode, "test", false);
    }

    @ParameterizedTest
    @EnumSource(TlsKeyExchangeMode.class)
    void checkSupported_allModes_acceptJdkSupport(TlsKeyExchangeMode mode) {
        DialogueTlsKeyExchange.checkSupported(mode, "test", true);
    }

    @Test
    void upgrade_classical_removesHybridGroup() throws IOException {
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
                assertThat(DialogueTlsKeyExchange.getNamedGroups(upgraded.getSSLParameters()))
                        .containsExactly("x25519", "secp256r1");
            }
        } finally {
            undertow.stop();
        }
    }

    @Test
    void clientHello_preferPq_sendsHybridAndClassicalKeyShares() throws Exception {
        assumeHybridGroupEnabledByDefault();
        Map<Integer, ByteBuffer> extensions = captureClientHelloExtensions(TlsKeyExchangeMode.PREFER_PQ);
        assertThat(supportedGroups(extensions.get(SUPPORTED_GROUPS_EXTENSION)))
                .startsWith(X25519MLKEM768_ID, X25519_ID);
        assertThat(keyShareGroups(extensions.get(KEY_SHARE_EXTENSION))).containsExactly(X25519MLKEM768_ID, X25519_ID);
        assertThat(supportedVersions(extensions.get(SUPPORTED_VERSIONS_EXTENSION)))
                .contains(TLS_V1_3_ID)
                .hasSizeGreaterThan(1);
    }

    @Test
    void clientHello_strictPq_offersOnlyHybridGroupAndTls13() throws Exception {
        assumeHybridGroupEnabledByDefault();
        Map<Integer, ByteBuffer> extensions = captureClientHelloExtensions(TlsKeyExchangeMode.STRICT_PQ);
        assertThat(supportedGroups(extensions.get(SUPPORTED_GROUPS_EXTENSION))).containsExactly(X25519MLKEM768_ID);
        assertThat(keyShareGroups(extensions.get(KEY_SHARE_EXTENSION))).containsExactly(X25519MLKEM768_ID);
        assertThat(supportedVersions(extensions.get(SUPPORTED_VERSIONS_EXTENSION)))
                .containsExactly(TLS_V1_3_ID);
    }

    /**
     * The JVM's named groups (from the JDK defaults, or jdk.tls.namedGroups) may exclude the hybrid group, or order
     * the groups differently; PREFER_PQ still offers X25519MLKEM768 then x25519, with key shares for both.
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
                .containsExactly(X25519MLKEM768_ID, X25519_ID, SECP256R1_ID);
        assertThat(keyShareGroups(extensions.get(KEY_SHARE_EXTENSION))).containsExactly(X25519MLKEM768_ID, X25519_ID);
    }

    /** STRICT_PQ offers X25519MLKEM768 even if the JVM's named groups exclude it. */
    @Test
    void clientHello_strictPq_overridesJvmNamedGroups() throws Exception {
        assumeHybridGroupEnabledByDefault();
        SSLSocketFactory jvmConfiguredFactory = new NamedGroupsSocketFactory(
                SslSocketFactories.createSslSocketFactory(TestConfigurations.SSL_CONFIG),
                new String[] {"secp256r1", "x25519"});
        Map<Integer, ByteBuffer> extensions =
                captureClientHelloExtensions(jvmConfiguredFactory, TlsKeyExchangeMode.STRICT_PQ);
        assertThat(supportedGroups(extensions.get(SUPPORTED_GROUPS_EXTENSION))).containsExactly(X25519MLKEM768_ID);
        assertThat(keyShareGroups(extensions.get(KEY_SHARE_EXTENSION))).containsExactly(X25519MLKEM768_ID);
    }

    @Test
    void clientHello_classical_omitsHybridGroups() throws Exception {
        assumeHybridGroupEnabledByDefault();
        Map<Integer, ByteBuffer> extensions = captureClientHelloExtensions(TlsKeyExchangeMode.CLASSICAL);
        assertThat(supportedGroups(extensions.get(SUPPORTED_GROUPS_EXTENSION)))
                .startsWith(X25519_ID, SECP256R1_ID)
                .doesNotContain(X25519MLKEM768_ID);
        assertThat(keyShareGroups(extensions.get(KEY_SHARE_EXTENSION))).containsExactly(X25519_ID, SECP256R1_ID);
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

    @Test
    void mode_defaultsToPreferPq() {
        ClientConfiguration conf = TestConfigurations.create("https://localhost");
        assertThat(conf.tlsKeyExchangeMode()).isEmpty();
        assertThat(DialogueTlsKeyExchange.DEFAULT_MODE).isEqualTo(TlsKeyExchangeMode.PREFER_PQ);
        assertThat(DialogueTlsKeyExchange.mode(conf)).isEqualTo(DialogueTlsKeyExchange.DEFAULT_MODE);
        for (TlsKeyExchangeMode mode : TlsKeyExchangeMode.values()) {
            assertThat(DialogueTlsKeyExchange.mode(ClientConfiguration.builder()
                            .from(conf)
                            .tlsKeyExchangeMode(mode)
                            .build()))
                    .isEqualTo(mode);
        }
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
        assumeThat(DialogueTlsKeyExchange.probeX25519MlKem768Support()).isFalse();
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
        SSLContext sslContext = SslSocketFactories.createSslContext(TestConfigurations.SSL_CONFIG);
        DialogueTlsSocketStrategy strategy = strategy(clientSocketFactory, mode);
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try (SSLServerSocket server = (SSLServerSocket)
                sslContext.getServerSocketFactory().createServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            if (serverNamedGroups != null) {
                SSLParameters serverParameters = server.getSSLParameters();
                DialogueTlsKeyExchange.setNamedGroups(serverParameters, serverNamedGroups);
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
        String[] defaults =
                DialogueTlsKeyExchange.getNamedGroups(SslSocketFactories.createSslContext(TestConfigurations.SSL_CONFIG)
                        .getDefaultSSLParameters());
        assumeThat(defaults).isNotNull().anySatisfy(group -> assertThat(group).isEqualToIgnoringCase(HYBRID));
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
            assumeThat(DialogueTlsKeyExchange.getNamedGroups(unconnected.getSSLParameters()))
                    .isNotNull();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static SSLParameters parametersWithNamedGroups(String... namedGroups) {
        assumeNamedGroupsSupported();
        SSLParameters parameters = new SSLParameters();
        DialogueTlsKeyExchange.setNamedGroups(parameters, namedGroups);
        return parameters;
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
            DialogueTlsKeyExchange.setNamedGroups(parameters, namedGroups);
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
