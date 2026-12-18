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

import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.LoadingCache;
import com.palantir.dialogue.Endpoint;

/**
 * {@link ChannelState} provider for per-endpoint channels like the endpoint concurrency limiter.
 * This object is held in the per-host state, and can be used to look up a {@link ChannelState}
 * scoped to an individual {@link Endpoint}.
 * {@link Endpoint} state is held in a weak-keyed cache, equivalent to the one used in
 * {@link ChannelToEndpointChannel}.
 * {@link Endpoint} objects are usually enums, which will never be garbage collected, however it's possible
 * that callers may build an endpoint instances on a per-call basis, so the weak-keyed map is defensive
 * against short-lived endpoints.
 * We don't use the same map because the {@link ChannelToEndpointChannel} retains full channel state which
 * may or may not be designed to be reused across reloads, and we aim to be more precise with state that is
 * kept across uri changes.
 */
record EndpointChannelState(LoadingCache<Endpoint, ChannelState> cache) {
    private static final ChannelState.Key<EndpointChannelState> KEY =
            new ChannelState.Key<>(EndpointChannelState.class);

    /** Returns the per-endpoint state held in {@code hostState}. */
    static EndpointChannelState of(ChannelState hostState) {
        return hostState.getState(KEY, EndpointChannelState::create);
    }

    ChannelState get(Endpoint endpoint) {
        return cache.get(endpoint);
    }

    private static EndpointChannelState create() {
        return new EndpointChannelState(
                Caffeine.newBuilder().weakKeys().maximumSize(10_000).build(_key -> new ChannelState()));
    }
}
