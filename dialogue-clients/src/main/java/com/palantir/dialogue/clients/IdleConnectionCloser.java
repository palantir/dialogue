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

import com.google.common.annotations.Beta;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Closes the idle pooled connections of the clients created through factories that were given this closer with
 * {@link DialogueClients.ReloadingFactory#withIdleConnectionCloser(IdleConnectionCloser)}.
 * <p>
 * Use it when a caller learns that the pooled connections to a service are probably dead, e.g. because a request
 * failed at once on a connection that the server closed when it restarted. Dialogue reuses a pooled connection without
 * a check while it is idle for less than the server's keep-alive timeout, so otherwise each dead connection fails the
 * next request that uses it.
 * <p>
 * Requests in flight are not affected, and new connections are opened as requests need them. Clients for the same
 * service can share a connection pool even when they were created through different factories, so this can also close
 * the idle connections of such clients.
 */
@Beta
public final class IdleConnectionCloser {
    private final Set<Registration> registrations = ConcurrentHashMap.newKeySet();

    private IdleConnectionCloser() {}

    public static IdleConnectionCloser create() {
        return new IdleConnectionCloser();
    }

    /** Closes the idle pooled connections of the registered clients. Does nothing if no client is registered. */
    public void closeIdleConnections() {
        for (Registration registration : registrations) {
            registration.cache().closeIdleConnections(registration.channelName());
        }
    }

    void register(ChannelCache cache, String channelName) {
        registrations.add(new Registration(cache, channelName));
    }

    private record Registration(ChannelCache cache, String channelName) {}
}
