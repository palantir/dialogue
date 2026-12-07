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
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assumptions.assumeThat;

import com.palantir.conjure.java.api.config.service.PartialServiceConfiguration;
import com.palantir.conjure.java.api.config.service.ServiceConfiguration;
import com.palantir.conjure.java.api.config.service.ServiceConfigurationFactory;
import com.palantir.conjure.java.api.config.service.ServicesConfigBlock;
import com.palantir.conjure.java.api.config.service.TlsKeyExchangeMode;
import com.palantir.conjure.java.client.config.ClientConfiguration;
import com.palantir.conjure.java.client.config.ClientConfigurations;
import com.palantir.conjure.java.config.ssl.SslSocketFactories;
import com.palantir.dialogue.TestConfigurations;
import com.palantir.dialogue.clients.DialogueClients.ReloadingFactory;
import com.palantir.dialogue.example.SampleServiceBlocking;
import com.palantir.refreshable.Refreshable;
import com.palantir.refreshable.SettableRefreshable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Verifies that a {@link TlsKeyExchangeMode} configured for the service in a {@link ServicesConfigBlock}, on a
 * {@link ClientConfiguration}, or with
 * {@link ReloadingFactory#withTlsKeyExchangeMode} reaches the clients a factory builds, using an HTTPS server that
 * only accepts classical key exchange groups: {@link TlsKeyExchangeMode#STRICT_PQ} clients cannot connect to it,
 * while other clients can.
 */
class TlsKeyExchangeModeTest {

    private static final String SERVICE = "test-service";

    private final ExecutorService executor = Executors.newCachedThreadPool();
    private SSLServerSocket server;

    @BeforeEach
    void before() throws IOException {
        SSLContext sslContext = SslSocketFactories.createSslContext(TestConfigurations.SSL_CONFIG);
        assumeThat(namedGroups(sslContext.getDefaultSSLParameters()))
                .as("Requires a JDK with the X25519MLKEM768 named group (JEP 527)")
                .isNotNull()
                .anySatisfy(group -> assertThat(group).isEqualToIgnoringCase("X25519MLKEM768"));

        server = (SSLServerSocket)
                sslContext.getServerSocketFactory().createServerSocket(0, 50, InetAddress.getLoopbackAddress());
        SSLParameters serverParameters = server.getSSLParameters();
        setNamedGroups(serverParameters, new String[] {"x25519", "secp256r1"});
        server.setSSLParameters(serverParameters);
        executor.execute(this::acceptConnections);
    }

    @AfterEach
    void after() throws IOException {
        if (server != null) {
            server.close();
        }
        executor.shutdownNow();
    }

    @Test
    void default_mode_connects_to_classical_server() {
        factory(scb(Optional.empty())).get(SampleServiceBlocking.class, SERVICE).voidToVoid();
    }

    @Test
    void factory_classical_mode_connects_to_classical_server() {
        factory(scb(Optional.empty()))
                .withTlsKeyExchangeMode(TlsKeyExchangeMode.CLASSICAL)
                .get(SampleServiceBlocking.class, SERVICE)
                .voidToVoid();
    }

    @Test
    void factory_strict_pq_reloading_client_cannot_connect_to_classical_server() {
        SampleServiceBlocking client = factory(scb(Optional.empty()))
                .withTlsKeyExchangeMode(TlsKeyExchangeMode.STRICT_PQ)
                .get(SampleServiceBlocking.class, SERVICE);
        assertFailsTlsHandshake(client::voidToVoid);
    }

    @Test
    void factory_strict_pq_non_reloading_service_configuration_client_cannot_connect_to_classical_server() {
        ServicesConfigBlock scb = scb(Optional.empty());
        ServiceConfiguration serviceConfig = ServiceConfigurationFactory.of(scb).get(SERVICE);
        SampleServiceBlocking client = factory(scb)
                .withTlsKeyExchangeMode(TlsKeyExchangeMode.STRICT_PQ)
                .getNonReloading(SampleServiceBlocking.class, serviceConfig);
        assertFailsTlsHandshake(client::voidToVoid);
    }

    @Test
    void factory_strict_pq_applies_to_client_configuration_without_mode() {
        ServicesConfigBlock scb = scb(Optional.empty());
        ClientConfiguration clientConfig = clientConfiguration(scb, Optional.empty());
        SampleServiceBlocking client = factory(scb)
                .withTlsKeyExchangeMode(TlsKeyExchangeMode.STRICT_PQ)
                .getNonReloading(SampleServiceBlocking.class, clientConfig);
        assertFailsTlsHandshake(client::voidToVoid);
    }

    @Test
    void client_configuration_mode_takes_precedence_over_factory() {
        ServicesConfigBlock scb = scb(Optional.empty());
        factory(scb)
                .withTlsKeyExchangeMode(TlsKeyExchangeMode.STRICT_PQ)
                .getNonReloading(
                        SampleServiceBlocking.class,
                        clientConfiguration(scb, Optional.of(TlsKeyExchangeMode.CLASSICAL)))
                .voidToVoid();

        SampleServiceBlocking strict = factory(scb)
                .withTlsKeyExchangeMode(TlsKeyExchangeMode.CLASSICAL)
                .getNonReloading(
                        SampleServiceBlocking.class,
                        clientConfiguration(scb, Optional.of(TlsKeyExchangeMode.STRICT_PQ)));
        assertFailsTlsHandshake(strict::voidToVoid);
    }

    @Test
    void strict_pq_and_default_clients_from_one_factory_do_not_share_settings() {
        ReloadingFactory defaultFactory = factory(scb(Optional.empty()));
        ReloadingFactory strictFactory = defaultFactory.withTlsKeyExchangeMode(TlsKeyExchangeMode.STRICT_PQ);

        assertFailsTlsHandshake(strictFactory.get(SampleServiceBlocking.class, SERVICE)::voidToVoid);
        defaultFactory.get(SampleServiceBlocking.class, SERVICE).voidToVoid();
    }

    @Test
    void service_config_strict_pq_cannot_connect_to_classical_server() {
        ServicesConfigBlock scb = scb(Optional.of(TlsKeyExchangeMode.STRICT_PQ));
        ReloadingFactory factory = factory(scb);
        assertFailsTlsHandshake(factory.get(SampleServiceBlocking.class, SERVICE)::voidToVoid);
        assertFailsTlsHandshake(factory.getNonReloading(
                SampleServiceBlocking.class, ServiceConfigurationFactory.of(scb).get(SERVICE))::voidToVoid);
    }

    @Test
    void service_config_classical_connects_to_classical_server() {
        factory(scb(Optional.of(TlsKeyExchangeMode.CLASSICAL)))
                .get(SampleServiceBlocking.class, SERVICE)
                .voidToVoid();
    }

    @Test
    void service_config_takes_precedence_over_factory() {
        factory(scb(Optional.of(TlsKeyExchangeMode.CLASSICAL)))
                .withTlsKeyExchangeMode(TlsKeyExchangeMode.STRICT_PQ)
                .get(SampleServiceBlocking.class, SERVICE)
                .voidToVoid();

        SampleServiceBlocking strict = factory(scb(Optional.of(TlsKeyExchangeMode.STRICT_PQ)))
                .withTlsKeyExchangeMode(TlsKeyExchangeMode.CLASSICAL)
                .get(SampleServiceBlocking.class, SERVICE);
        assertFailsTlsHandshake(strict::voidToVoid);
    }

    @Test
    void service_config_mode_change_reloads_client() {
        SettableRefreshable<ServicesConfigBlock> refreshable =
                Refreshable.create(scb(Optional.of(TlsKeyExchangeMode.STRICT_PQ)));
        SampleServiceBlocking client = DialogueClients.create(refreshable)
                .withUserAgent(TestConfigurations.AGENT)
                .get(SampleServiceBlocking.class, SERVICE);
        assertFailsTlsHandshake(client::voidToVoid);

        refreshable.update(scb(Optional.of(TlsKeyExchangeMode.PREFER_PQ)));
        client.voidToVoid();

        refreshable.update(scb(Optional.of(TlsKeyExchangeMode.STRICT_PQ)));
        assertFailsTlsHandshake(client::voidToVoid);

        refreshable.update(scb(Optional.empty()));
        client.voidToVoid();
    }

    private static void assertFailsTlsHandshake(ThrowingCallable callable) {
        assertThatThrownBy(callable).hasRootCauseInstanceOf(SSLException.class);
    }

    private static ReloadingFactory factory(ServicesConfigBlock scb) {
        return DialogueClients.create(Refreshable.only(scb)).withUserAgent(TestConfigurations.AGENT);
    }

    private ServicesConfigBlock scb(Optional<TlsKeyExchangeMode> mode) {
        return ServicesConfigBlock.builder()
                .defaultSecurity(TestConfigurations.SSL_CONFIG)
                .putServices(
                        SERVICE,
                        PartialServiceConfiguration.builder()
                                .addUris(uri())
                                .maxNumRetries(0)
                                .tlsKeyExchangeMode(mode)
                                .build())
                .build();
    }

    private ClientConfiguration clientConfiguration(ServicesConfigBlock scb, Optional<TlsKeyExchangeMode> mode) {
        return ClientConfiguration.builder()
                .from(ClientConfigurations.of(
                        ServiceConfigurationFactory.of(scb).get(SERVICE)))
                .tlsKeyExchangeMode(mode)
                .build();
    }

    private String uri() {
        return "https://localhost:" + server.getLocalPort();
    }

    /** Completes TLS handshakes and answers every HTTP request with an empty 204 response. */
    private void acceptConnections() {
        while (!server.isClosed()) {
            Socket accepted;
            try {
                accepted = server.accept();
            } catch (IOException e) {
                return;
            }
            executor.execute(() -> respond((SSLSocket) accepted));
        }
    }

    private static void respond(SSLSocket socket) {
        try (socket) {
            socket.startHandshake();
            InputStream in = socket.getInputStream();
            // Read the request headers; requests from these tests have no body.
            int matched = 0;
            byte[] terminator = "\r\n\r\n".getBytes(StandardCharsets.US_ASCII);
            while (matched < terminator.length) {
                int read = in.read();
                if (read < 0) {
                    return;
                }
                matched = read == terminator[matched] ? matched + 1 : (read == terminator[0] ? 1 : 0);
            }
            OutputStream out = socket.getOutputStream();
            out.write("HTTP/1.1 204 No Content\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
            out.flush();
        } catch (IOException e) {
            // Expected for clients that fail the handshake.
        }
    }

    // SSLParameters#getNamedGroups and #setNamedGroups were added in JDK 20, but tests compile against release 17.
    private static String @Nullable [] namedGroups(SSLParameters parameters) {
        try {
            MethodHandle getter = MethodHandles.publicLookup()
                    .findVirtual(SSLParameters.class, "getNamedGroups", MethodType.methodType(String[].class));
            return (String[]) getter.invokeExact(parameters);
        } catch (NoSuchMethodException e) {
            return null;
        } catch (Throwable t) {
            throw new RuntimeException(t);
        }
    }

    private static void setNamedGroups(SSLParameters parameters, String[] namedGroups) {
        try {
            MethodHandle setter = MethodHandles.publicLookup()
                    .findVirtual(
                            SSLParameters.class, "setNamedGroups", MethodType.methodType(void.class, String[].class));
            setter.invokeExact(parameters, namedGroups);
        } catch (Throwable t) {
            throw new RuntimeException(t);
        }
    }
}
