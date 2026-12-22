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

package com.palantir.dialogue.core;

import com.github.benmanes.caffeine.cache.Ticker;
import com.palantir.conjure.java.client.config.ClientConfiguration;
import com.palantir.conjure.java.client.config.ClientConfiguration.ClientQoS;
import com.palantir.logsafe.DoNotLog;
import com.palantir.logsafe.Preconditions;
import com.palantir.logsafe.SafeArg;
import com.palantir.logsafe.exceptions.SafeIllegalArgumentException;
import com.palantir.random.SafeThreadLocalRandom;
import com.palantir.refreshable.Refreshable;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Random;
import java.util.concurrent.ScheduledExecutorService;
import org.immutables.value.Value;

/** Private class to centralize validation of params necessary to construct a dialogue channel. */
@SuppressWarnings("for-rollout:DangerousImmutablesToStringDoNotLog")
@DoNotLog
@Value.Immutable
interface Config {

    Duration DEFAULT_QUEUE_TIMEOUT = Duration.ofHours(8);

    String channelName();

    DialogueChannelFactory channelFactory();

    ClientConfiguration rawConfig();

    @Value.Derived
    default ClientConfiguration clientConf() {
        return rawConfig();
    }

    @Value.Default
    default Refreshable<List<TargetUri>> uris() {
        return Refreshable.only(rawConfig().uris().stream().map(TargetUri::of).toList());
    }

    @Value.Derived
    default boolean isConcurrencyLimitingEnabled() {
        return rawConfig().clientQoS() == ClientQoS.ENABLED;
    }

    @Value.Default
    default Random random() {
        return SafeThreadLocalRandom.get();
    }

    @Value.Default
    default ScheduledExecutorService scheduler() {
        return RetryingChannel.sharedScheduler.get();
    }

    @Value.Default
    default Ticker ticker() {
        return Ticker.systemTicker();
    }

    @Value.Default
    default int maxQueueSize() {
        return 100_000;
    }

    OptionalInt overrideSingleHostIndex();

    @Value.Default
    default Optional<Boolean> deadlineEnforcement() {
        return Optional.empty();
    }

    @Value.Default
    default Optional<Duration> queueTimeout() {
        return rawConfig().queueTimeout().or(() -> Optional.of(DEFAULT_QUEUE_TIMEOUT));
    }

    /**
     * Initial limit for the exponential-ramp concurrency limiter, between
     * {@value ExponentialRampConcurrencyLimiter#MIN_INITIAL_LIMIT} and
     * {@value ExponentialRampConcurrencyLimiter#MAX_INITIAL_LIMIT} inclusive, or empty to use the default limiter.
     */
    OptionalInt concurrencyLimiterExponentialRamp();

    /**
     * Whether a retry after a {@code Qos-Due-To: custom} response avoids the host that sent it, under the BALANCED
     * node selection strategy.
     */
    @Value.Default
    default boolean retryCustomQosOnOtherHosts() {
        return false;
    }

    @Value.Check
    default void check() {
        concurrencyLimiterExponentialRamp().ifPresent(ExponentialRampConcurrencyLimiter::checkInitialLimit);
        Preconditions.checkArgument(maxQueueSize() > 0, "maxQueueSize must be positive");
        Preconditions.checkArgument(rawConfig().userAgent().isPresent(), "userAgent must be specified");
        Preconditions.checkArgument(
                rawConfig().retryOnSocketException() == ClientConfiguration.RetryOnSocketException.ENABLED,
                "Retries on socket exceptions cannot be disabled without disabling retries entirely.");

        if (uris().get().size() > 1 && overrideSingleHostIndex().isPresent()) {
            throw new SafeIllegalArgumentException(
                    "overrideHostIndex is only permitted when there is a single uri",
                    SafeArg.of("numUris", rawConfig().uris().size()));
        }
    }
}
