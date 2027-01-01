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

import com.github.benmanes.caffeine.cache.Ticker;
import com.google.common.collect.ImmutableList;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.palantir.dialogue.Request;
import com.palantir.dialogue.Response;
import com.palantir.dialogue.TestEndpoint;
import com.palantir.dialogue.TestResponse;
import com.palantir.dialogue.core.LimitedChannel.LimitEnforcement;
import com.palantir.random.SafeThreadLocalRandom;
import com.palantir.tritium.metrics.registry.DefaultTaggedMetricRegistry;
import java.util.List;
import java.util.Optional;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;

@State(Scope.Thread)
@SuppressWarnings({"VisibilityModifier", "DesignForExtension"})
public class NodeSelectionHeaderBenchmark {
    private static final Request REQUEST = Request.builder().build();
    private static final ListenableFuture<Response> BALANCED = response("BALANCED");

    @Param({
        "BALANCED",
        "PIN_UNTIL_ERROR",
        "PIN_UNTIL_ERROR_WITHOUT_RESHUFFLE",
        "BALANCED, PIN_UNTIL_ERROR",
        " bALaNCed ",
        "UNKNOWN, ,BALANCED",
        ", , "
    })
    public String header;

    private LimitedChannel channel;
    private boolean alternate;

    @Setup
    public void before() {
        ListenableFuture<Response> configured = response(header);
        // Alternate with BALANCED to exercise both steady state and strategy changes on the same channel.
        LimitedChannel delegate = (_endpoint, _request, _limit) -> {
            alternate = !alternate;
            return Optional.of(alternate ? configured : BALANCED);
        };
        channel = new NodeSelectionStrategyChannel(
                NodeSelectionStrategyChannel::getFirstKnownStrategy,
                DialogueNodeSelectionStrategy.BALANCED,
                "benchmark",
                SafeThreadLocalRandom.get(),
                Ticker.systemTicker(),
                new DefaultTaggedMetricRegistry(),
                ImmutableList.of(delegate, delegate));
    }

    private static ListenableFuture<Response> response(String value) {
        return Futures.immediateFuture(new TestResponse().code(200).withHeader("Node-Selection-Strategy", value));
    }

    @Benchmark
    public Optional<ListenableFuture<Response>> reusedChannel() {
        return channel.maybeExecute(TestEndpoint.POST, REQUEST, LimitEnforcement.DEFAULT_ENABLED);
    }

    @Benchmark
    public List<DialogueNodeSelectionStrategy> parse() {
        return DialogueNodeSelectionStrategy.fromHeader(header);
    }
}
