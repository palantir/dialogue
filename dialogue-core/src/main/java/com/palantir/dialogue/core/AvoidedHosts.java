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

import com.google.common.collect.ImmutableList;
import com.palantir.dialogue.Request;
import com.palantir.dialogue.RequestAttachmentKey;
import com.palantir.dialogue.Response;
import com.palantir.dialogue.ResponseAttachmentKey;
import com.palantir.dialogue.core.BalancedScoreTracker.ChannelScoreInfo;
import org.jspecify.annotations.Nullable;

/**
 * Records the hosts that rejected one call with a {@code Qos-Due-To: custom} response, so that
 * {@link BalancedNodeSelectionStrategyChannel} can send that call's retries elsewhere. A custom QoS response means the
 * rejection is a property of the request (for example a per-user quota on that node), so it is deliberately ignored
 * by host scores and concurrency limits, and it says nothing about how that host will treat other requests.
 *
 * When {@link Config#retryCustomQosOnOtherHosts()} is enabled, {@link BalancedNodeSelectionStrategyChannel} marks each
 * custom QoS response with the host that sent it. When {@link RetryingChannel} retries such a response, it records
 * that host on the request, and it removes the record when the call completes. Calls that never get a marked response
 * don't create a record, so nothing here happens unless the setting is enabled.
 */
final class AvoidedHosts {
    private static final RequestAttachmentKey<AvoidedHosts> AVOIDED_HOSTS =
            RequestAttachmentKey.create(AvoidedHosts.class);
    private static final ResponseAttachmentKey<ChannelScoreInfo> SENT_BY =
            ResponseAttachmentKey.create(ChannelScoreInfo.class);

    // The attempts of a call run one after another, so there is only one writer at a time. The field is volatile so
    // that the next attempt sees what the previous one recorded, which may have happened on another thread.
    private volatile ImmutableList<ChannelScoreInfo> hosts = ImmutableList.of();

    private AvoidedHosts() {}

    /** Called when {@code host} sends a custom QoS response. */
    static void markSentBy(Response response, ChannelScoreInfo host) {
        response.attachments().put(SENT_BY, host);
    }

    /**
     * Makes the rest of the call avoid the host that sent {@code response}. Returns false and does nothing if the
     * response wasn't marked by {@link #markSentBy}.
     */
    static boolean avoidSender(Request request, Response response) {
        ChannelScoreInfo host = response.attachments().getOrDefault(SENT_BY, null);
        if (host == null) {
            return false;
        }
        AvoidedHosts avoidedHosts = get(request);
        if (avoidedHosts == null) {
            avoidedHosts = new AvoidedHosts();
            request.attachments().put(AVOIDED_HOSTS, avoidedHosts);
        }
        avoidedHosts.add(host);
        return true;
    }

    static void detach(Request request) {
        request.attachments().remove(AVOIDED_HOSTS);
    }

    static @Nullable AvoidedHosts get(Request request) {
        return request.attachments().getOrDefault(AVOIDED_HOSTS, null);
    }

    boolean contains(ChannelScoreInfo host) {
        return hosts.contains(host);
    }

    private void add(ChannelScoreInfo host) {
        ImmutableList<ChannelScoreInfo> current = hosts;
        if (!current.contains(host)) {
            hosts = ImmutableList.<ChannelScoreInfo>builderWithExpectedSize(current.size() + 1)
                    .addAll(current)
                    .add(host)
                    .build();
        }
    }
}
