/*
 * (c) Copyright 2020 Palantir Technologies Inc. All rights reserved.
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

import com.google.common.collect.Iterables;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.MoreExecutors;
import com.google.common.util.concurrent.ThreadFactoryBuilder;
import com.palantir.conjure.java.api.config.service.ServiceConfiguration;
import com.palantir.conjure.java.client.config.ClientConfiguration;
import com.palantir.conjure.java.client.config.ClientConfigurations;
import com.palantir.conjure.java.dialogue.serde.DefaultConjureRuntime;
import com.palantir.dialogue.Channel;
import com.palantir.dialogue.Clients;
import com.palantir.dialogue.Endpoint;
import com.palantir.dialogue.Request;
import com.palantir.dialogue.Response;
import com.palantir.dialogue.TestConfigurations;
import com.palantir.dialogue.TestEndpoint;
import com.palantir.dialogue.TestResponse;
import com.palantir.dialogue.clients.DialogueClients;
import com.palantir.dialogue.example.SampleServiceBlocking;
import com.palantir.dialogue.hc5.ApacheHttpClientChannels;
import com.palantir.refreshable.Refreshable;
import com.palantir.tracing.Tracers;
import com.palantir.tritium.metrics.MetricRegistries;
import com.palantir.tritium.metrics.registry.DefaultTaggedMetricRegistry;
import com.palantir.tritium.metrics.registry.TaggedMetricRegistry;
import io.undertow.Undertow;
import io.undertow.server.handlers.ResponseCodeHandler;
import java.io.IOException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;
import org.openjdk.jmh.annotations.Threads;
import org.openjdk.jmh.annotations.Warmup;
import org.openjdk.jmh.runner.Runner;
import org.openjdk.jmh.runner.options.Options;
import org.openjdk.jmh.runner.options.OptionsBuilder;

@State(Scope.Benchmark)
@Warmup(iterations = 32, time = 500, timeUnit = TimeUnit.MILLISECONDS)
@Measurement(iterations = 16, time = 500, timeUnit = TimeUnit.MILLISECONDS)
@Fork(value = 1)
@OutputTimeUnit(TimeUnit.SECONDS)
@BenchmarkMode(Mode.Throughput)
@SuppressWarnings({"VisibilityModifier", "DesignForExtension"})
public class EndToEndBenchmark {

    private static final Request request = Request.builder().build();
    private static final Clients clientUtils =
            DefaultConjureRuntime.builder().build().clients();

    private Undertow undertow;
    private ExecutorService blockingExecutor;
    private ApacheHttpClientChannels.CloseableClient closeableApache;
    private Channel apacheChannel;

    private SampleServiceBlocking blocking;
    private SampleServiceBlocking zeroNetworkDialogue;
    private SampleServiceBlocking unboundLoopback;
    private SampleServiceBlocking unboundZeroNetwork;

    @Setup
    @SuppressWarnings({"UnnecessaryMethodReference", "RedundantMethodReference"}) // Exercise Channel.execute below.
    public void before() {
        undertow = Undertow.builder()
                .addHttpListener(0, "localhost", new ResponseCodeHandler(200))
                .build();
        undertow.start();

        TaggedMetricRegistry metrics = new DefaultTaggedMetricRegistry();

        blockingExecutor = Tracers.wrap(
                "dialogue-blocking-channel",
                Executors.newCachedThreadPool(MetricRegistries.instrument(
                        metrics,
                        new ThreadFactoryBuilder()
                                .setNameFormat("dialogue-blocking-channel-%d")
                                .setDaemon(true)
                                .build(),
                        "dialogue-blocking-channel")));

        DialogueClients.ReloadingFactory clients = DialogueClients.create(Refreshable.only(null))
                .withUserAgent(TestConfigurations.AGENT)
                .withTaggedMetrics(metrics)
                .withBlockingExecutor(blockingExecutor);

        ServiceConfiguration serviceConf = ServiceConfiguration.builder()
                .addUris(getUri(undertow))
                .security(TestConfigurations.SSL_CONFIG)
                .build();

        blocking = clients.getNonReloading(SampleServiceBlocking.class, serviceConf);

        ClientConfiguration clientConf = ClientConfiguration.builder()
                .from(ClientConfigurations.of(serviceConf))
                .taggedMetricRegistry(metrics)
                .userAgent(TestConfigurations.AGENT)
                .build();
        closeableApache = ApacheHttpClientChannels.clientBuilder()
                .executor(blockingExecutor)
                .clientConfiguration(clientConf)
                .clientName("clientName")
                .build();
        apacheChannel =
                ApacheHttpClientChannels.createSingleUri(serviceConf.uris().get(0), closeableApache);

        Channel zeroNetworkChannel = DialogueChannel.builder()
                .channelName("goFast")
                .clientConfiguration(clientConf)
                .factory(_uri -> InstantChannel.INSTANCE)
                .buildNonLiveReloading();
        // Older clients repeatedly call Channel.execute(endpoint, request) with the same endpoint instance.
        // Expose only Channel so the generated benchmark client uses that path.
        Channel loopback = clients.getNonReloadingChannel("loopback", clientConf);
        DefaultConjureRuntime runtime = DefaultConjureRuntime.builder().build();
        unboundLoopback = SampleServiceBlocking.of(loopback::execute, runtime);
        unboundZeroNetwork = SampleServiceBlocking.of(zeroNetworkChannel::execute, runtime);
        zeroNetworkDialogue = SampleServiceBlocking.of(zeroNetworkChannel, runtime);
    }

    @TearDown
    public void after() throws IOException {
        undertow.stop();
        MoreExecutors.shutdownAndAwaitTermination(RetryingChannel.sharedScheduler.get(), 1, TimeUnit.SECONDS);
        MoreExecutors.shutdownAndAwaitTermination(blockingExecutor, 1, TimeUnit.SECONDS);
        closeableApache.close();
    }

    @Threads(4)
    @Benchmark
    public void dialogueBlocking() {
        blocking.voidToVoid();
    }

    @Threads(1)
    @Benchmark
    public void setZeroNetworkDialogue() {
        zeroNetworkDialogue.voidToVoid();
    }

    @Threads(4)
    @Benchmark
    public void unboundLoopback() {
        unboundLoopback.stringToVoid("item-0123456789");
    }

    @Threads(4)
    @Benchmark
    public void unboundZeroNetwork() {
        unboundZeroNetwork.stringToVoid("item-0123456789");
    }

    @Threads(4)
    @Benchmark
    public void rawApacheBlocking() {
        clientUtils.block(apacheChannel.execute(TestEndpoint.GET, request)).close();
    }

    private static String getUri(Undertow undertow) {
        Undertow.ListenerInfo listenerInfo = Iterables.getOnlyElement(undertow.getListenerInfo());
        return String.format("%s:/%s", listenerInfo.getProtcol(), listenerInfo.getAddress());
    }

    public static void main(String[] _args) throws Exception {
        Options opt = new OptionsBuilder()
                .include(EndToEndBenchmark.class.getSimpleName())
                .jvmArgsPrepend("-Xmx1024m", "-Xms1024m", "-XX:+CrashOnOutOfMemoryError")
                // .addProfiler(GCProfiler.class)
                .build();
        new Runner(opt).run();
    }

    private enum InstantChannel implements Channel {
        INSTANCE;

        @Override
        public ListenableFuture<Response> execute(Endpoint _endpoint, Request _request) {
            return Futures.immediateFuture(new TestResponse().code(200));
        }
    }
}
