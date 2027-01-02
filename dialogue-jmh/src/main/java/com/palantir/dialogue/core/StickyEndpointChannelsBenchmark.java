/*
 * (c) Copyright 2027 Palantir Technologies Inc. All rights reserved.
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

import com.palantir.conjure.java.dialogue.serde.DefaultConjureRuntime;
import com.palantir.dialogue.Channel;
import com.palantir.dialogue.ConjureRuntime;
import com.palantir.dialogue.EndpointChannel;
import com.palantir.dialogue.EndpointChannelFactory;
import com.palantir.dialogue.TestConfigurations;
import com.palantir.dialogue.TestEndpoint;
import com.palantir.dialogue.example.SampleServiceBlocking;
import com.palantir.logsafe.exceptions.SafeIllegalStateException;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.Warmup;

@State(Scope.Benchmark)
@Warmup(iterations = 5, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(2)
@OutputTimeUnit(TimeUnit.SECONDS)
@BenchmarkMode(Mode.Throughput)
@SuppressWarnings("DesignForExtension")
public class StickyEndpointChannelsBenchmark {
    private final ConjureRuntime runtime = DefaultConjureRuntime.builder().build();
    private final Supplier<Channel> stickyChannels = DialogueChannel.builder()
            .channelName("sticky")
            .clientConfiguration(TestConfigurations.create("https://localhost"))
            .factory(_args -> (_endpoint, _request) -> {
                throw new SafeIllegalStateException("Binding an endpoint should not send a request");
            })
            .build()
            .stickyChannels();
    private final EndpointChannelFactory session = (EndpointChannelFactory) stickyChannels.get();

    @Benchmark
    public EndpointChannel bindEndpoint() {
        return session.endpoint(TestEndpoint.GET);
    }

    @Benchmark
    public SampleServiceBlocking createStickyClient() {
        return SampleServiceBlocking.of(stickyChannels.get(), runtime);
    }
}
