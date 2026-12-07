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

import com.google.common.collect.ImmutableSet;
import com.palantir.logsafe.Preconditions;
import com.palantir.logsafe.Safe;
import com.palantir.logsafe.SafeArg;
import com.palantir.logsafe.UnsafeArg;
import com.palantir.logsafe.logger.SafeLogger;
import com.palantir.logsafe.logger.SafeLoggerFactory;
import com.palantir.tritium.metrics.registry.TaggedMetricRegistry;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.Objects;
import java.util.Optional;

final class DefaultDialogueDnsResolver implements DetailedDialogueDnsResolver {
    private static final SafeLogger log = SafeLoggerFactory.get(DefaultDialogueDnsResolver.class);
    // Shared by every resolver because the JVM caches failed lookups process-wide.
    private static final NonexistentHostnames NONEXISTENT_HOSTNAMES = new NonexistentHostnames();

    private final AddressLookup lookup;
    private final NonexistentHostnames nonexistentHostnames;
    private final ClientDnsMetrics metrics;

    DefaultDialogueDnsResolver(TaggedMetricRegistry registry) {
        this(InetAddress::getAllByName, NONEXISTENT_HOSTNAMES, registry);
    }

    DefaultDialogueDnsResolver(
            AddressLookup lookup, NonexistentHostnames nonexistentHostnames, TaggedMetricRegistry registry) {
        this.lookup = lookup;
        this.nonexistentHostnames = nonexistentHostnames;
        this.metrics = ClientDnsMetrics.of(registry);
    }

    @Override
    public Optional<ImmutableSet<InetAddress>> resolveDetailed(String hostname) {
        Preconditions.checkNotNull(hostname, "hostname is required");
        try {
            InetAddress[] addresses = lookup.getAllByName(hostname);
            nonexistentHostnames.remove(hostname);
            return Optional.of(ImmutableSet.copyOf(addresses));
        } catch (UnknownHostException e) {
            GaiError gaiError = extractGaiError(e, hostname);
            if (log.isDebugEnabled()) {
                log.debug(
                        "Unknown host '{}'. {}: {}",
                        SafeArg.of("gaiErrorType", gaiError.name()),
                        SafeArg.of("gaiErrorMessage", gaiError.errorMessage()),
                        UnsafeArg.of("hostname", hostname),
                        e);
            }
            metrics.failure(gaiError.name()).mark();
            return switch (gaiError) {
                case EAI_NONAME -> {
                    nonexistentHostnames.add(hostname);
                    yield Optional.of(ImmutableSet.of());
                }
                case CACHED_EAI_NONAME -> Optional.of(ImmutableSet.of());
                case CACHED -> Optional.empty();
                default -> {
                    nonexistentHostnames.remove(hostname);
                    yield Optional.empty();
                }
            };
        }
    }

    interface AddressLookup {
        /** Must fail like {@link InetAddress#getAllByName}, because failures are classified by their message. */
        InetAddress[] getAllByName(String hostname) throws UnknownHostException;
    }

    // these strings were taken from glibc-2.39, but likely have not changed in quite a while
    // strings may be different on BSD systems like macos
    // TODO(dns): update this list to try to match against known strings on other platforms
    private enum GaiError {
        EAI_ADDRFAMILY("Address family for hostname not supported"),
        EAI_AGAIN("Temporary failure in name resolution"),
        EAI_BADFLAGS("Bad value for ai_flags"),
        EAI_FAIL("Non-recoverable failure in name resolution"),
        EAI_FAMILY("ai_family not supported"),
        EAI_MEMORY("Memory allocation failure"),
        EAI_NODATA("No address associated with hostname"),
        EAI_NONAME("Name or service not known"),
        EAI_SERVICE("Servname not supported for ai_socktype"),
        EAI_SOCKTYPE("ai_socktype not supported"),
        EAI_SYSTEM("System error"),
        EAI_INPROGRESS("Processing request in progress"),
        EAI_CANCELED("Request canceled"),
        EAI_NOTCANCELED("Request not canceled"),
        EAI_ALLDONE("All requests done"),
        EAI_INTR("Interrupted by a signal"),
        EAI_IDN_ENCODE("Parameter string not correctly encoded"),
        EAI_OVERFLOW("Result too large for supplied buffer"),
        CACHED(),
        CACHED_EAI_NONAME(),
        UNKNOWN();

        private final Optional<String> errorMessage;

        GaiError() {
            this.errorMessage = Optional.empty();
        }

        GaiError(String errorMessage) {
            this.errorMessage = Optional.of(errorMessage);
        }

        @Safe
        String errorMessage() {
            return errorMessage.orElseGet(this::name);
        }
    }

    private GaiError extractGaiError(UnknownHostException exception, String requestedHostname) {
        if (exception.getMessage() == null) {
            return GaiError.UNKNOWN;
        }

        try {
            if (Objects.equals(requestedHostname, exception.getMessage())) {
                // The JVM caches failed lookups process-wide without their cause, so use the last uncached result.
                return nonexistentHostnames.contains(requestedHostname) ? GaiError.CACHED_EAI_NONAME : GaiError.CACHED;
            }

            for (GaiError error : GaiError.values()) {
                if (error.errorMessage.isPresent() && exception.getMessage().contains(error.errorMessage.get())) {
                    return error;
                }
            }
            return GaiError.UNKNOWN;
        } catch (Exception e) {
            return GaiError.UNKNOWN;
        }
    }
}
