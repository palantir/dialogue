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

package com.palantir.dialogue.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import com.github.benmanes.caffeine.cache.Ticker;
import com.google.common.collect.ImmutableList;
import com.palantir.dialogue.Request;
import com.palantir.tritium.metrics.registry.DefaultTaggedMetricRegistry;
import java.util.Random;
import org.junit.jupiter.api.Test;

class AvoidedHostsTest {
    private final BalancedNodeSelectionStrategyChannel first = newChannel();
    private final BalancedNodeSelectionStrategyChannel second = newChannel();
    private final AvoidedHosts avoidedHosts =
            AvoidedHosts.attach(Request.builder().build());

    @Test
    void a_host_is_only_avoided_after_a_custom_qos_response_from_it() {
        avoidedHosts.sentTo(first, 2);
        assertThat(avoidedHosts.hosts(first)).isZero();

        avoidedHosts.avoidLastHost();
        assertThat(avoidedHosts.hosts(first)).isEqualTo(0b100);

        avoidedHosts.sentTo(first, 0);
        assertThat(avoidedHosts.hosts(first)).isEqualTo(0b100);
    }

    @Test
    void avoiding_before_balanced_sent_the_call_anywhere_does_nothing() {
        // e.g. a single-host or sticky call, which doesn't go through the balanced channel
        avoidedHosts.avoidLastHost();
        avoidedHosts.sentTo(first, 0);
        assertThat(avoidedHosts.hosts(first)).isZero();
    }

    @Test
    void hosts_recorded_by_another_channel_are_ignored() {
        avoidedHosts.sentTo(first, 0);
        avoidedHosts.avoidLastHost();
        assertThat(avoidedHosts.hosts(first)).isEqualTo(0b1);
        assertThat(avoidedHosts.hosts(second)).isZero();

        avoidedHosts.sentTo(second, 1);
        assertThat(avoidedHosts.hosts(first))
                .as("hosts from the previous channel are dropped")
                .isZero();
        avoidedHosts.avoidLastHost();
        assertThat(avoidedHosts.hosts(second)).isEqualTo(0b10);
    }

    @Test
    void hosts_beyond_index_63_are_not_recorded() {
        avoidedHosts.sentTo(first, 64);
        avoidedHosts.avoidLastHost();
        assertThat(avoidedHosts.hosts(first)).isZero();

        avoidedHosts.sentTo(first, 63);
        avoidedHosts.avoidLastHost();
        assertThat(AvoidedHosts.contains(avoidedHosts.hosts(first), 63)).isTrue();
        assertThat(AvoidedHosts.contains(-1L, 64)).isFalse();
    }

    private static BalancedNodeSelectionStrategyChannel newChannel() {
        return new BalancedNodeSelectionStrategyChannel(
                ImmutableList.of(mock(LimitedChannel.class), mock(LimitedChannel.class)),
                new Random(1L),
                Ticker.systemTicker(),
                new DefaultTaggedMetricRegistry(),
                "channelName");
    }
}
