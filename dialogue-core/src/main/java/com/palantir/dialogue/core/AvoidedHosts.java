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

import com.palantir.dialogue.Request;
import com.palantir.dialogue.RequestAttachmentKey;
import org.jspecify.annotations.Nullable;

/**
 * Records the hosts that rejected one call with a {@code Qos-Due-To: custom} response, so that
 * {@link BalancedNodeSelectionStrategyChannel} can send that call's retries elsewhere. A custom QoS response means the
 * rejection is a property of the request (for example a per-user quota on that node), so it is deliberately ignored
 * by host scores and concurrency limits, and it says nothing about how that host will treat other requests.
 *
 * {@link RetryingChannel} attaches a fresh instance when a call starts and removes it when the call completes, so the
 * record only affects node selection for that call.
 */
final class AvoidedHosts {
    private static final RequestAttachmentKey<AvoidedHosts> KEY = RequestAttachmentKey.create(AvoidedHosts.class);
    private static final int NO_HOST = -1;

    // The attempts of a call run one after another, so there is only one writer at a time. The fields are volatile
    // so that the next attempt sees what the previous one recorded, which may have happened on another thread.
    private volatile @Nullable BalancedNodeSelectionStrategyChannel owner;
    private volatile int lastHost = NO_HOST;
    private volatile long hosts;

    private AvoidedHosts() {}

    static AvoidedHosts attach(Request request) {
        AvoidedHosts avoidedHosts = new AvoidedHosts();
        request.attachments().put(KEY, avoidedHosts);
        return avoidedHosts;
    }

    static void detach(Request request) {
        request.attachments().remove(KEY);
    }

    static @Nullable AvoidedHosts get(Request request) {
        return request.attachments().getOrDefault(KEY, null);
    }

    /**
     * Returns the indexes of the hosts to avoid, as a bitmask. Hosts recorded by a different channel are ignored,
     * because host indexes are only meaningful within one node selection channel.
     */
    long hosts(BalancedNodeSelectionStrategyChannel channel) {
        return owner == channel ? hosts : 0;
    }

    /** Called when {@code channel} sends the call to the host at {@code hostIndex}. */
    void sentTo(BalancedNodeSelectionStrategyChannel channel, int hostIndex) {
        if (owner != channel) {
            hosts = 0;
            owner = channel;
        }
        lastHost = hostIndex;
    }

    /** Called when the host the call was last sent to responded with a custom QoS response. */
    void avoidLastHost() {
        int host = lastHost;
        if (host != NO_HOST && host < Long.SIZE) {
            hosts |= 1L << host;
        }
    }

    static boolean contains(long hosts, int hostIndex) {
        return hostIndex < Long.SIZE && (hosts & (1L << hostIndex)) != 0;
    }
}
