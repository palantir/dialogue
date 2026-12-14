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

    private static final CallContext.WireKey<String> PRIORITY =
            CallContext.WireKey.create("priority", "X-Request-Priority", value -> value, raw -> raw);
    private static final CallContext.WireKey<String> ATTRIBUTION =
            CallContext.WireKey.create("attribution", "X-Attribution-Key", value -> value, raw -> raw);

    @Test
    void create_returns_delegate_unchanged_when_no_keys_configured() {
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
                .with(PRIORITY, "high")
                .with(ATTRIBUTION, "internal-cost-center")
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

        try (CallContextScope ignored =
                CallContext.empty().with(ATTRIBUTION, "internal-cost-center").attach()) {
            assertThat(channel.execute(original)).isDone();
        }
        assertThat(captured.get())
                .as("absent allowlisted key avoids copying request")
                .isSameAs(original);
    }
}
