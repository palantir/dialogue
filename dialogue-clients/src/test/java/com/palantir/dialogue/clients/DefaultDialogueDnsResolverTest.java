/*
 * (c) Copyright 2024 Palantir Technologies Inc. All rights reserved.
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

import com.google.common.collect.ImmutableSet;
import com.palantir.dialogue.clients.DefaultDialogueDnsResolver.AddressLookup;
import com.palantir.logsafe.exceptions.SafeNullPointerException;
import com.palantir.tritium.metrics.registry.DefaultTaggedMetricRegistry;
import com.palantir.tritium.metrics.registry.TaggedMetricRegistry;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.Locale;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class DefaultDialogueDnsResolverTest {

    @Test
    void nullInput() {
        assertThatThrownBy(() -> resolve(null))
                .isInstanceOf(SafeNullPointerException.class)
                .hasMessageContaining("hostname is required");
    }

    @Test
    void localhost() throws UnknownHostException {
        assertThat(resolve("localhost")).contains(InetAddress.getByAddress("localhost", new byte[] {127, 0, 0, 1}));
    }

    @Test
    void ipv4() throws UnknownHostException {
        assertThat(resolve("127.0.0.1")).containsExactly(InetAddress.getByAddress(new byte[] {127, 0, 0, 1}));
    }

    @Test
    void ipv6_brackets() throws UnknownHostException {
        assertThat(resolve("[::1]"))
                .containsExactly(InetAddress.getByAddress(new byte[] {0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1}));
    }

    @Test
    void ipv6_noBrackets() throws UnknownHostException {
        assertThat(resolve("[::1]"))
                .containsExactly(InetAddress.getByAddress(new byte[] {0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1}));
    }

    @Test
    void malformedIpv6_brackets() {
        assertThat(resolve("[::z]")).isEmpty();
    }

    @Test
    void malformedIpv6_noBrackets() {
        assertThat(resolve("::z")).isEmpty();
    }

    @Test
    void unknown_host() {
        assumeThat(System.getProperty("os.name").toLowerCase(Locale.ROOT).startsWith("linux"))
                .describedAs("GAI Error Strings are only defined for Linux environments")
                .isTrue();

        TaggedMetricRegistry registry = new DefaultTaggedMetricRegistry();
        DefaultDialogueDnsResolver resolver =
                new DefaultDialogueDnsResolver(InetAddress::getAllByName, new NonexistentHostnames(), registry);

        String badHost = UUID.randomUUID() + ".palantir.com";

        assertThat(resolver.resolveDetailed(badHost)).hasValue(ImmutableSet.of());
        ClientDnsMetrics metrics = ClientDnsMetrics.of(registry);
        assertThat(metrics.failure("EAI_NONAME").getCount()).isEqualTo(1);
    }

    @Test
    void unknown_host_from_cache() {
        TaggedMetricRegistry registry = new DefaultTaggedMetricRegistry();
        DefaultDialogueDnsResolver resolver =
                new DefaultDialogueDnsResolver(InetAddress::getAllByName, new NonexistentHostnames(), registry);
        ClientDnsMetrics metrics = ClientDnsMetrics.of(registry);

        String badHost = UUID.randomUUID() + ".palantir.com";
        ImmutableSet<InetAddress> result = resolver.resolve(badHost);

        assertThat(result).isEmpty();
        assertThat(metrics.failure("EAI_NONAME").getCount()).isEqualTo(1);

        // should resolve from cache
        assertThat(resolver.resolveDetailed(badHost)).hasValue(ImmutableSet.of());
        assertThat(metrics.failure("CACHED_EAI_NONAME").getCount()).isEqualTo(1);
    }

    @Test
    void cached_failure_after_nonexistent() {
        NonexistentHostnames nonexistentHostnames = new NonexistentHostnames();
        resolver(DefaultDialogueDnsResolverTest::nonexistent, nonexistentHostnames)
                .resolveDetailed("host");
        DefaultDialogueDnsResolver cached =
                resolver(DefaultDialogueDnsResolverTest::cachedFailure, nonexistentHostnames);

        assertThat(cached.resolveDetailed("host")).hasValue(ImmutableSet.of());
        assertThat(cached.resolveDetailed("host")).hasValue(ImmutableSet.of());
    }

    @Test
    void cached_failure_of_other_host() {
        NonexistentHostnames nonexistentHostnames = new NonexistentHostnames();
        resolver(DefaultDialogueDnsResolverTest::nonexistent, nonexistentHostnames)
                .resolveDetailed("host");

        assertThat(resolver(DefaultDialogueDnsResolverTest::cachedFailure, nonexistentHostnames)
                        .resolveDetailed("other"))
                .isEmpty();
    }

    @Test
    void cached_failure_after_temporary_failure() {
        NonexistentHostnames nonexistentHostnames = new NonexistentHostnames();
        resolver(DefaultDialogueDnsResolverTest::nonexistent, nonexistentHostnames)
                .resolveDetailed("host");
        resolver(DefaultDialogueDnsResolverTest::temporaryFailure, nonexistentHostnames)
                .resolveDetailed("host");

        assertThat(resolver(DefaultDialogueDnsResolverTest::cachedFailure, nonexistentHostnames)
                        .resolveDetailed("host"))
                .isEmpty();
    }

    @Test
    void cached_failure_after_success() {
        NonexistentHostnames nonexistentHostnames = new NonexistentHostnames();
        resolver(DefaultDialogueDnsResolverTest::nonexistent, nonexistentHostnames)
                .resolveDetailed("host");
        resolver(DefaultDialogueDnsResolverTest::loopback, nonexistentHostnames).resolveDetailed("host");

        assertThat(resolver(DefaultDialogueDnsResolverTest::cachedFailure, nonexistentHostnames)
                        .resolveDetailed("host"))
                .isEmpty();
    }

    private static ImmutableSet<InetAddress> resolve(String hostname) {
        return resolver(InetAddress::getAllByName, new NonexistentHostnames()).resolve(hostname);
    }

    private static DefaultDialogueDnsResolver resolver(
            AddressLookup lookup, NonexistentHostnames nonexistentHostnames) {
        return new DefaultDialogueDnsResolver(lookup, nonexistentHostnames, new DefaultTaggedMetricRegistry());
    }

    private static InetAddress[] loopback(String _hostname) {
        return new InetAddress[] {InetAddress.getLoopbackAddress()};
    }

    private static InetAddress[] nonexistent(String hostname) throws UnknownHostException {
        throw new UnknownHostException(hostname + ": Name or service not known");
    }

    private static InetAddress[] temporaryFailure(String hostname) throws UnknownHostException {
        throw new UnknownHostException(hostname + ": Temporary failure in name resolution");
    }

    private static InetAddress[] cachedFailure(String hostname) throws UnknownHostException {
        throw new UnknownHostException(hostname);
    }
}
