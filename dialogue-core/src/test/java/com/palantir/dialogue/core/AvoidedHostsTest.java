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

import com.github.benmanes.caffeine.cache.Ticker;
import com.palantir.dialogue.Request;
import com.palantir.dialogue.TestResponse;
import com.palantir.dialogue.core.BalancedScoreTracker.ChannelScoreInfo;
import com.palantir.tritium.metrics.registry.DefaultTaggedMetricRegistry;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;

class AvoidedHostsTest {
    private final List<ChannelScoreInfo> hosts = new BalancedScoreTracker(
                    3, new Random(1L), Ticker.systemTicker(), new DefaultTaggedMetricRegistry(), "channelName")
            .channelStats();
    private final Request request = Request.builder().build();

    @Test
    void an_unmarked_response_does_not_create_a_record() {
        assertThat(AvoidedHosts.avoidSender(request, new TestResponse().code(429)))
                .isFalse();
        assertThat(AvoidedHosts.get(request)).isNull();
    }

    @Test
    void records_each_host_that_sent_a_marked_response() {
        assertThat(AvoidedHosts.avoidSender(request, sentBy(hosts.get(2)))).isTrue();
        AvoidedHosts avoidedHosts = AvoidedHosts.get(request);
        assertThat(avoidedHosts).isNotNull();
        assertThat(hosts).filteredOn(avoidedHosts::contains).containsExactly(hosts.get(2));

        assertThat(AvoidedHosts.avoidSender(request, sentBy(hosts.get(0)))).isTrue();
        assertThat(AvoidedHosts.avoidSender(request, sentBy(hosts.get(2)))).isTrue();
        assertThat(AvoidedHosts.get(request)).as("one record per call").isSameAs(avoidedHosts);
        assertThat(hosts).filteredOn(avoidedHosts::contains).containsExactly(hosts.get(0), hosts.get(2));
    }

    @Test
    void detach_removes_the_record() {
        AvoidedHosts.avoidSender(request, sentBy(hosts.get(0)));
        AvoidedHosts.detach(request);
        assertThat(AvoidedHosts.get(request)).isNull();
    }

    private static TestResponse sentBy(ChannelScoreInfo host) {
        TestResponse response = new TestResponse().code(429);
        AvoidedHosts.markSentBy(response, host);
        return response;
    }
}
