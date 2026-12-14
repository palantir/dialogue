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

import com.google.common.collect.ImmutableList;
import com.google.common.util.concurrent.Futures;
import com.palantir.callcontext.CallContext;
import com.palantir.callcontext.CallContextScope;
import com.palantir.dialogue.EndpointChannel;
import com.palantir.dialogue.Request;
import com.palantir.dialogue.TestResponse;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

final class CallContextPropagationChannelTest {

    private static final CallContext.Key<String> PRIORITY_KEY = CallContext.Key.create("priority");
    private static final CallContext.HeaderPropagator PRIORITY =
            CallContext.HeaderPropagator.forHeader(PRIORITY_KEY, "X-Request-Priority", value -> value, raw -> raw);
    private static final CallContext.Key<String> ATTRIBUTION_KEY = CallContext.Key.create("attribution");
    private static final CallContext.HeaderPropagator ATTRIBUTION =
            CallContext.HeaderPropagator.forHeader(ATTRIBUTION_KEY, "X-Attribution-Key", value -> value, raw -> raw);

    @Test
    void create_returns_delegate_unchanged_when_no_propagators_configured() {
        EndpointChannel delegate = _request -> Futures.immediateFuture(new TestResponse());
        assertThat(CallContextPropagationChannel.create(delegate, ImmutableList.of()))
                .isSameAs(delegate);
    }

    @Test
    void propagates_only_allowlisted_keys() {
        AtomicReference<Request> captured = new AtomicReference<>();
        EndpointChannel channel = CallContextPropagationChannel.create(
                request -> {
                    captured.set(request);
                    return Futures.immediateFuture(new TestResponse());
                },
                ImmutableList.of(PRIORITY));

        try (CallContextScope ignored = CallContext.empty()
                .with(PRIORITY_KEY, "high")
                .with(ATTRIBUTION_KEY, "internal-cost-center")
                .attach()) {
            assertThat(channel.execute(Request.builder().build())).isDone();
        }

        assertThat(captured.get().headerParams().get("X-Request-Priority")).containsExactly("high");
        assertThat(captured.get().headerParams().get("X-Attribution-Key")).isEmpty();
    }

    @Test
    void passes_original_request_through_when_context_is_empty_or_key_absent() {
        AtomicReference<Request> captured = new AtomicReference<>();
        EndpointChannel channel = CallContextPropagationChannel.create(
                request -> {
                    captured.set(request);
                    return Futures.immediateFuture(new TestResponse());
                },
                ImmutableList.of(PRIORITY));

        Request original = Request.builder().build();
        assertThat(channel.execute(original)).isDone();
        assertThat(captured.get()).as("empty context avoids copying request").isSameAs(original);

        try (CallContextScope ignored = CallContext.empty()
                .with(ATTRIBUTION_KEY, "internal-cost-center")
                .attach()) {
            assertThat(channel.execute(original)).isDone();
        }
        assertThat(captured.get())
                .as("absent allowlisted key avoids copying request")
                .isSameAs(original);
    }

    @Test
    void explicit_request_header_wins_case_insensitively_without_duplicating() {
        AtomicReference<Request> captured = new AtomicReference<>();
        EndpointChannel channel = CallContextPropagationChannel.create(
                request -> {
                    captured.set(request);
                    return Futures.immediateFuture(new TestResponse());
                },
                ImmutableList.of(PRIORITY, ATTRIBUTION));

        Request explicit = Request.builder()
                .putHeaderParams("x-request-priority", "explicit-override")
                .build();
        try (CallContextScope ignored = CallContext.empty()
                .with(PRIORITY_KEY, "from-context")
                .with(ATTRIBUTION_KEY, "team-42")
                .attach()) {
            assertThat(channel.execute(explicit)).isDone();
        }

        assertThat(captured.get().headerParams().get("X-Request-Priority"))
                .as("explicit request header wins case-insensitively without being duplicated")
                .containsExactly("explicit-override");
        assertThat(captured.get().headerParams().get("X-Attribution-Key"))
                .as("other propagated headers are still added")
                .containsExactly("team-42");
    }

    @Test
    void isolates_throwing_propagator_without_failing_request_or_blocking_other_propagators() {
        CallContext.Key<String> brokenKey = CallContext.Key.create("broken");
        CallContext.HeaderPropagator broken = CallContext.HeaderPropagator.forHeader(
                brokenKey,
                "X-Broken",
                _value -> {
                    throw new IllegalStateException("encoder failure");
                },
                raw -> raw);

        AtomicReference<Request> captured = new AtomicReference<>();
        EndpointChannel channel = CallContextPropagationChannel.create(
                request -> {
                    captured.set(request);
                    return Futures.immediateFuture(new TestResponse());
                },
                ImmutableList.of(broken, PRIORITY));

        try (CallContextScope ignored = CallContext.empty()
                .with(brokenKey, "bad")
                .with(PRIORITY_KEY, "high")
                .attach()) {
            assertThat(channel.execute(Request.builder().build())).isDone();
        }

        assertThat(captured.get().headerParams().get("X-Broken")).isEmpty();
        assertThat(captured.get().headerParams().get("X-Request-Priority")).containsExactly("high");
    }
}
