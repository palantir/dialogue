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

import static com.palantir.dialogue.core.Benchmark.DEFAULT_ENDPOINT;
import static org.assertj.core.api.Assertions.assertThat;

import com.codahale.metrics.Meter;
import com.google.common.base.Stopwatch;
import com.google.common.base.Suppliers;
import com.palantir.dialogue.Channel;
import com.palantir.dialogue.Endpoint;
import com.palantir.dialogue.EndpointChannel;
import com.palantir.dialogue.HttpMethod;
import com.palantir.dialogue.Response;
import com.palantir.dialogue.TestResponse;
import com.palantir.dialogue.core.Benchmark.ScheduledRequest;
import com.palantir.tracing.Observability;
import com.palantir.tracing.Tracer;
import com.palantir.tracing.Tracers;
import java.io.IOException;
import java.lang.annotation.Inherited;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.TestInfo;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.knowm.xchart.XYChart;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Simulates client heuristics defined in {@link Strategy} against {@link SimulationServer} nodes. These don't
 * actually bind to ports, they just schedule responses to return at some point. All scheduling happens on the
 * deterministic scheduler in {@link Simulation} (on the main thread), so hours of requests can be simulated instantly.
 *
 * These simulations only reveal characteristics and emergent behaviour of the clients - they can't be used to
 * compare how efficient (in terms of CPU or allocations) clients are - a dedicated microbenchmarking harness should
 * be used for this instead.
 *
 * We have the following goals.
 * <ol>
 *     <li>Minimize user-perceived failures
 *     <li>Minimize user-perceived mean response time
 *     <li>Minimize total server CPU time spent
 * </ol>
 *
 * Heuristics should work sensibly for a variety of server response times (incl 1ms, 10ms, 100ms and 1s).
 * We usually have O(10) upstream nodes. Live-reloading node list shouldn't go crazy.
 *
 * The following scenarios are important for clients to handle.
 * <ol>
 *     <li>Normal operation: some node is maybe 10-20% slower (e.g. maybe it's further away)
 *     <li>Fast failures (500/503/429) with revert: upgrading one node means everything gets insta 500'd (also 503 /
 *     429)
 *     <li>Slow failures (500/503/429) with revert: upgrading one node means all requests get slow and also return
 *     bad errors
 *     <li>Drastic slowdown with revert: One node suddenly starts taking 10 seconds to return (but not throwing errors)
 *     <li>All nodes return 500s briefly (ideally clients could queue up if they're willing to wait)
 *     <li>Black hole: one node just starts accepting requests but never returning responses
 * </ol>
 */
@Execution(ExecutionMode.CONCURRENT)
final class SimulationTest {
    private static final Logger log = LoggerFactory.getLogger(SimulationTest.class);

    @SuppressWarnings("for-rollout:deprecation")
    @Inherited
    @Retention(RetentionPolicy.RUNTIME)
    @EnumSource(Strategy.class)
    @ParameterizedTest(
            name = ParameterizedTest.DISPLAY_NAME_PLACEHOLDER + "[" + ParameterizedTest.ARGUMENTS_PLACEHOLDER + "]")
    @interface SimulationCase {}

    private Strategy st;

    private final Simulation simulation = new Simulation();
    private Supplier<Map<String, SimulationServer>> servers;
    private Benchmark.BenchmarkResult result;

    @SimulationCase
    public void simplest_possible_case(Strategy strategy) {
        // real servers don't scale like this - see later tests
        servers = servers(
                SimulationServer.builder()
                        .serverName("fast")
                        .simulation(simulation)
                        .handler(h -> h.response(200).responseTime(Duration.ofMillis(600)))
                        .build(),
                SimulationServer.builder()
                        .serverName("medium")
                        .simulation(simulation)
                        .handler(h -> h.response(200).responseTime(Duration.ofMillis(800)))
                        .build(),
                SimulationServer.builder()
                        .serverName("slightly_slow")
                        .simulation(simulation)
                        .handler(h -> h.response(200).responseTime(Duration.ofMillis(1000)))
                        .build());

        st = strategy;
        result = Benchmark.builder()
                .simulation(simulation)
                .requestsPerSecond(11)
                .sendUntil(Duration.ofMinutes(20))
                .clients(10, _i -> strategy.getChannel(simulation, servers))
                .abortAfter(Duration.ofHours(1))
                .run();
    }

    @SimulationCase
    public void slowdown_and_error_thresholds(Strategy strategy) {
        Endpoint getEndpoint = SimulationUtils.endpoint("endpoint", HttpMethod.GET);
        int errorThreshold = 40;
        int slowdownThreshold = 30;
        servers = servers(
                SimulationServer.builder()
                        .serverName("fast")
                        .simulation(simulation)
                        .handler(
                                getEndpoint,
                                h -> h.respond200UntilCapacity(500, errorThreshold)
                                        .linearResponseTime(Duration.ofMillis(600), slowdownThreshold))
                        .build(),
                SimulationServer.builder()
                        .serverName("medium")
                        .simulation(simulation)
                        .handler(
                                getEndpoint,
                                h -> h.respond200UntilCapacity(500, errorThreshold)
                                        .linearResponseTime(Duration.ofMillis(800), slowdownThreshold))
                        .build(),
                SimulationServer.builder()
                        .serverName("slightly_slow")
                        .simulation(simulation)
                        .handler(
                                getEndpoint,
                                h -> h.respond200UntilCapacity(500, errorThreshold)
                                        .linearResponseTime(Duration.ofMillis(1000), slowdownThreshold))
                        .build());

        st = strategy;
        result = Benchmark.builder()
                .simulation(simulation)
                .requestsPerSecond(500)
                .sendUntil(Duration.ofSeconds(20))
                .clients(10, _i -> strategy.getChannel(simulation, servers))
                .endpoints(getEndpoint)
                .abortAfter(Duration.ofMinutes(10))
                .run();
    }

    @SimulationCase
    public void slow_503s_then_revert(Strategy strategy) {
        int capacity = 60;
        servers = servers(
                SimulationServer.builder()
                        .serverName("fast")
                        .simulation(simulation)
                        .handler(h -> h.response(200).linearResponseTime(Duration.ofMillis(60), capacity))
                        .build(),
                SimulationServer.builder()
                        .serverName("slow_failures_then_revert")
                        .simulation(simulation)
                        .handler(h -> h.response(200).linearResponseTime(Duration.ofMillis(60), capacity))
                        .until(Duration.ofSeconds(3), "slow 503s")
                        .handler(h -> h.response(503).linearResponseTime(Duration.ofSeconds(1), capacity))
                        .until(Duration.ofSeconds(10), "revert")
                        .handler(h -> h.response(200).linearResponseTime(Duration.ofMillis(60), capacity))
                        .build());

        st = strategy;
        result = Benchmark.builder()
                .simulation(simulation)
                .requestsPerSecond(200)
                .sendUntil(Duration.ofSeconds(15)) // something weird happens at 1811... bug in DeterministicScheduler?
                .clients(10, _i -> strategy.getChannel(simulation, servers))
                .abortAfter(Duration.ofMinutes(10))
                .run();
    }

    @SimulationCase
    public void fast_503s_then_revert(Strategy strategy) {
        servers = servers(
                SimulationServer.builder()
                        .serverName("normal")
                        .simulation(simulation)
                        .handler(h -> h.response(200).responseTime(Duration.ofMillis(120)))
                        .build(),
                SimulationServer.builder()
                        .serverName("fast_503s_then_revert")
                        .simulation(simulation)
                        .handler(h -> h.response(200).responseTime(Duration.ofMillis(120)))
                        .until(Duration.ofSeconds(3), "fast 503s")
                        .handler(h -> h.response(503).responseTime(Duration.ofNanos(10)))
                        .until(Duration.ofMinutes(1), "revert")
                        .handler(h -> h.response(200).responseTime(Duration.ofMillis(120)))
                        .build());

        st = strategy;
        result = Benchmark.builder()
                .simulation(simulation)
                .requestsPerSecond(500)
                .sendUntil(Duration.ofSeconds(90))
                .clients(10, _i -> strategy.getChannel(simulation, servers))
                .abortAfter(Duration.ofMinutes(10))
                .run();
    }

    @SimulationCase
    public void fast_400s_then_revert(Strategy strategy) {
        servers = servers(
                SimulationServer.builder()
                        .serverName("normal")
                        .simulation(simulation)
                        .handler(h -> h.response(200).responseTime(Duration.ofMillis(120)))
                        .build(),
                SimulationServer.builder()
                        .serverName("fast_400s_then_revert")
                        .simulation(simulation)
                        .handler(h -> h.response(200).responseTime(Duration.ofMillis(120)))
                        .until(Duration.ofSeconds(3), "fast 400s")
                        .handler(h -> h.response(400).responseTime(Duration.ofMillis(20)))
                        .until(Duration.ofSeconds(30), "revert")
                        .handler(h -> h.response(200).responseTime(Duration.ofMillis(120)))
                        .build());

        st = strategy;
        result = Benchmark.builder()
                .simulation(simulation)
                .requestsPerSecond(100)
                .sendUntil(Duration.ofMinutes(1))
                .clients(10, _i -> strategy.getChannel(simulation, servers))
                .abortAfter(Duration.ofMinutes(10))
                .run();
    }

    @SimulationCase
    public void custom_qos_from_one_node(Strategy strategy) {
        customQosFromOneNode(strategy, false);
    }

    @SimulationCase
    public void custom_qos_from_one_node_retry_on_other_hosts(Strategy strategy) {
        customQosFromOneNode(strategy, true);
    }

    private void customQosFromOneNode(Strategy strategy, boolean retryCustomQosOnOtherHosts) {
        // Servers can enforce quotas per user on each node, and reject with 'Qos-Due-To: custom' when a user is over
        // its quota. Here this client's user is over its quota on one node only, so a retry on any other node would
        // succeed. Custom QoS responses don't affect host scores, and they come back fast, so that node keeps looking
        // like the best choice for first attempts. The other nodes are busy: each client has about 25 requests in
        // flight to each of them, while the rejecting node has almost none.
        servers = servers(
                SimulationServer.builder()
                        .serverName("over_quota")
                        .simulation(simulation)
                        .handler(h -> h.response(
                                        _server -> new TestResponse().code(429).withHeader("Qos-Due-To", "custom"))
                                .responseTime(Duration.ofMillis(1)))
                        .build(),
                SimulationServer.builder()
                        .serverName("normal1")
                        .simulation(simulation)
                        .handler(h -> h.response(200).responseTime(Duration.ofMillis(500)))
                        .build(),
                SimulationServer.builder()
                        .serverName("normal2")
                        .simulation(simulation)
                        .handler(h -> h.response(200).responseTime(Duration.ofMillis(500)))
                        .build());

        st = strategy;
        result = Benchmark.builder()
                .simulation(simulation)
                .requestsPerSecond(1000)
                .sendUntil(Duration.ofMinutes(1))
                .clients(
                        10,
                        _i -> retryCustomQosOnOtherHosts
                                ? strategy.getChannelRetryingCustomQosOnOtherHosts(simulation, servers)
                                : strategy.getChannel(simulation, servers))
                .abortAfter(Duration.ofMinutes(10))
                .run();
    }

    @SimulationCase
    public void short_outage_on_one_node(Strategy strategy) {
        servers = servers(
                SimulationServer.builder()
                        .serverName("stable")
                        .simulation(simulation)
                        .handler(h -> h.response(200).responseTime(Duration.ofSeconds(2)))
                        .build(),
                SimulationServer.builder()
                        .serverName("has_short_outage")
                        .simulation(simulation)
                        .handler(h -> h.response(200).responseTime(Duration.ofSeconds(2)))
                        .until(Duration.ofSeconds(30), "20s_outage")
                        .handler(h -> h.response(500).responseTime(Duration.ofNanos(10)))
                        .until(Duration.ofSeconds(50), "revert")
                        .handler(h -> h.response(200).responseTime(Duration.ofSeconds(2)))
                        .build());

        st = strategy;
        result = Benchmark.builder()
                .simulation(simulation)
                .requestsPerSecond(20)
                .sendUntil(Duration.ofSeconds(80))
                .client(strategy.getChannel(simulation, servers))
                .abortAfter(Duration.ofMinutes(3))
                .run();
    }

    @SimulationCase
    public void drastic_slowdown(Strategy strategy) {
        int capacity = 60;
        servers = servers(
                SimulationServer.builder()
                        .serverName("fast")
                        .simulation(simulation)
                        .handler(h -> h.response(200).linearResponseTime(Duration.ofMillis(60), capacity))
                        .build(),
                SimulationServer.builder()
                        .serverName("fast_then_slow_then_fast")
                        .simulation(simulation)
                        .handler(h -> h.response(200).linearResponseTime(Duration.ofMillis(60), capacity))
                        .until(Duration.ofSeconds(3), "slow 200s")
                        .handler(h -> h.response(200).linearResponseTime(Duration.ofSeconds(10), capacity))
                        .until(Duration.ofSeconds(10), "revert")
                        .handler(h -> h.response(200).linearResponseTime(Duration.ofMillis(60), capacity))
                        .build());

        st = strategy;
        result = Benchmark.builder()
                .simulation(simulation)
                .requestsPerSecond(200)
                .sendUntil(Duration.ofSeconds(20))
                .clients(10, _i -> strategy.getChannel(simulation, servers))
                .abortAfter(Duration.ofMinutes(10))
                .run();
    }

    @SimulationCase
    public void all_nodes_500(Strategy strategy) {
        servers = servers(
                SimulationServer.builder()
                        .serverName("node1")
                        .simulation(simulation)
                        .handler(h -> h.response(500).responseTime(Duration.ofMillis(600)))
                        .until(Duration.ofSeconds(10), "revert badness")
                        .handler(h -> h.response(200).responseTime(Duration.ofMillis(600)))
                        .build(),
                SimulationServer.builder()
                        .serverName("node2")
                        .simulation(simulation)
                        .handler(h -> h.response(500).responseTime(Duration.ofMillis(600)))
                        .until(Duration.ofSeconds(10), "revert badness")
                        .handler(h -> h.response(200).responseTime(Duration.ofMillis(600)))
                        .build());

        st = strategy;
        result = Benchmark.builder()
                .simulation(simulation)
                .requestsPerSecond(100)
                .sendUntil(Duration.ofSeconds(20))
                .clients(10, _i -> strategy.getChannel(simulation, servers))
                .abortAfter(Duration.ofMinutes(10))
                .run();
    }

    @SimulationCase
    public void black_hole(Strategy strategy) {
        servers = servers(
                SimulationServer.builder()
                        .serverName("node1")
                        .simulation(simulation)
                        .handler(h -> h.response(200).responseTime(Duration.ofMillis(600)))
                        .build(),
                SimulationServer.builder()
                        .serverName("node2_black_hole")
                        .simulation(simulation)
                        .handler(h -> h.response(200).responseTime(Duration.ofMillis(600)))
                        .until(Duration.ofSeconds(3), "black hole")
                        .handler(h -> h.response(200).responseTime(Duration.ofDays(1)))
                        .build());

        st = strategy;
        result = Benchmark.builder()
                .simulation(simulation)
                .requestsPerSecond(200)
                .sendUntil(Duration.ofSeconds(10))
                .abortAfter(Duration.ofSeconds(30)) // otherwise the test never terminates!
                .clients(10, _i -> strategy.getChannel(simulation, servers))
                .run();
    }

    @SimulationCase
    public void one_endpoint_dies_on_each_server(Strategy strategy) {
        Endpoint endpoint1 = SimulationUtils.endpoint("e1", HttpMethod.POST);
        Endpoint endpoint2 = SimulationUtils.endpoint("e2", HttpMethod.POST);

        servers = servers(
                SimulationServer.builder()
                        .serverName("server_where_e1_breaks")
                        .simulation(simulation)
                        .handler(endpoint1, h -> h.response(200).responseTime(Duration.ofMillis(600)))
                        .handler(endpoint2, h -> h.response(200).responseTime(Duration.ofMillis(600)))
                        .until(Duration.ofSeconds(3), "e1 breaks")
                        .handler(endpoint1, h -> h.response(500).responseTime(Duration.ofMillis(600)))
                        .handler(endpoint2, h -> h.response(200).responseTime(Duration.ofMillis(600)))
                        .build(),
                SimulationServer.builder()
                        .serverName("server_where_e2_breaks")
                        .simulation(simulation)
                        .handler(endpoint1, h -> h.response(200).responseTime(Duration.ofMillis(600)))
                        .handler(endpoint2, h -> h.response(200).responseTime(Duration.ofMillis(600)))
                        .until(Duration.ofSeconds(3), "e2 breaks")
                        .handler(endpoint1, h -> h.response(200).responseTime(Duration.ofMillis(600)))
                        .handler(endpoint2, h -> h.response(500).responseTime(Duration.ofMillis(600)))
                        .build());

        st = strategy;
        result = Benchmark.builder()
                .simulation(simulation)
                .requestsPerSecond(250)
                .sendUntil(Duration.ofSeconds(10))
                .abortAfter(Duration.ofMinutes(1))
                .clients(10, _i -> strategy.getChannel(simulation, servers))
                .endpoints(endpoint1, endpoint2)
                .abortAfter(Duration.ofMinutes(10))
                .run();
    }

    @SimulationCase
    public void live_reloading(Strategy strategy) {
        int capacity = 60;
        servers = liveReloadingServers(
                beginAt(
                        Duration.ZERO,
                        SimulationServer.builder()
                                .serverName("always_on")
                                .simulation(simulation)
                                .handler(h -> h.response(200).linearResponseTime(Duration.ofMillis(600), capacity))
                                .build()),
                beginAt(
                        Duration.ZERO,
                        SimulationServer.builder()
                                .serverName("always_broken")
                                .simulation(simulation)
                                .handler(h -> h.response(500).linearResponseTime(Duration.ofMillis(600), capacity))
                                .build()),
                beginAt(
                        Duration.ofSeconds(5),
                        SimulationServer.builder()
                                .serverName("added_halfway")
                                .simulation(simulation)
                                .handler(h -> h.response(200).linearResponseTime(Duration.ofMillis(600), capacity))
                                .build()));

        st = strategy;
        result = Benchmark.builder()
                .simulation(simulation)
                .requestsPerSecond(250)
                .sendUntil(Duration.ofSeconds(10))
                .clients(10, _i -> strategy.getChannel(simulation, servers))
                .abortAfter(Duration.ofMinutes(10))
                .run();
    }

    @SimulationCase
    public void uncommon_flakes(Strategy strategy) {
        servers = servers(
                SimulationServer.builder()
                        .serverName("fast0")
                        .simulation(simulation)
                        .handler(h -> h.response(respond500AtRate(.01D)).responseTime(Duration.ofNanos(1000)))
                        .build(),
                SimulationServer.builder()
                        .serverName("fast1")
                        .simulation(simulation)
                        .handler(h -> h.response(respond500AtRate(.01D)).responseTime(Duration.ofNanos(1000)))
                        .build());

        st = strategy;
        result = Benchmark.builder()
                .simulation(simulation)
                .requestsPerSecond(1000)
                .sendUntil(Duration.ofSeconds(10))
                .clients(10, _i -> strategy.getChannel(simulation, servers))
                .abortAfter(Duration.ofSeconds(10))
                .run();
    }

    /**
     * This simulates an alta client, which might load up some keys and then lookup each key in order to build a big
     * response for the user. The goal is 100% client-perceived success here, because building up half the response
     * is no good.
     */
    @SimulationCase
    public void one_big_spike(Strategy strategy) {
        oneBigSpike(strategy, false);
    }

    @SimulationCase
    public void one_big_spike_exponential_ramp(Strategy strategy) {
        oneBigSpike(strategy, true);
    }

    private void oneBigSpike(Strategy strategy, boolean exponentialRampEnabled) {
        int capacity = 100;
        servers = servers(
                SimulationServer.builder()
                        .serverName("node1")
                        .simulation(simulation)
                        .handler(h -> h.respond200UntilCapacity(429, capacity).responseTime(Duration.ofMillis(150)))
                        .build(),
                SimulationServer.builder()
                        .serverName("node2")
                        .simulation(simulation)
                        .handler(h -> h.respond200UntilCapacity(429, capacity).responseTime(Duration.ofMillis(150)))
                        .build());

        st = strategy;
        result = Benchmark.builder()
                .simulation(simulation)
                .requestsPerSecond(30_000) // fire off a ton of requests very quickly
                .numRequests(1000)
                .client(strategy.getChannel(simulation, servers, exponentialRampEnabled))
                .abortAfter(Duration.ofSeconds(10))
                .run();
    }

    /**
     * Many independent clients ramping simultaneously against a shared, capacity-limited downstream. This is the
     * pathological case raised in review for {@link ExponentialRampConcurrencyLimiter}: N clients all start at the
     * initial limit at the same instant (e.g. a DNS change spins up fresh {@code ChannelState}s across the fleet) and
     * ramp in lockstep. Because the ramp is exponential and congestion feedback (429) only arrives a round-trip later,
     * aggregate in-flight can overshoot the server's capacity before any client observes a drop, and the whole herd
     * then backs off together. We compare against AIMD - whose gentler ramp overshoots less - to see how much extra
     * shedding the herd induces and whether it converges to a lower limit.
     */
    @SimulationCase
    public void thundering_herd(Strategy strategy) {
        thunderingHerd(strategy, false);
    }

    @SimulationCase
    public void thundering_herd_exponential_ramp(Strategy strategy) {
        thunderingHerd(strategy, true);
    }

    private void thunderingHerd(Strategy strategy, boolean exponentialRampEnabled) {
        // Aggregate capacity of 1000 across two nodes. With 10 clients each starting at the initial limit of 20
        // (aggregate 200), there is real spare capacity to discover (fair share ~100/client), but because the whole
        // herd ramps at once the exponential doublings (aggregate ~200 -> 400 -> 800 -> 1600) overshoot the shared
        // 1000 capacity in a single round trip before any 429 feedback returns. AIMD creeps up ~1 permit/round-trip
        // and approaches capacity gently. This exposes how much extra shedding the synchronized ramp induces.
        int numClients = 10;
        int capacityPerNode = 500;
        servers = servers(
                SimulationServer.builder()
                        .serverName("node1")
                        .simulation(simulation)
                        .handler(h ->
                                h.respond200UntilCapacity(429, capacityPerNode).responseTime(Duration.ofMillis(150)))
                        .build(),
                SimulationServer.builder()
                        .serverName("node2")
                        .simulation(simulation)
                        .handler(h ->
                                h.respond200UntilCapacity(429, capacityPerNode).responseTime(Duration.ofMillis(150)))
                        .build());

        st = strategy;
        result = Benchmark.builder()
                .simulation(simulation)
                .requestsPerSecond(30_000) // fire the whole burst within a few ms so every client ramps at once
                .numRequests(10_000)
                .clients(numClients, _i -> strategy.getChannel(simulation, servers, exponentialRampEnabled))
                .abortAfter(Duration.ofSeconds(60))
                .run();
    }

    /**
     * A burst of load followed by a long tail of light load, against an effectively infinite-capacity server
     * (constant latency at any concurrency, never emits QoS/errors).
     */
    @SimulationCase
    public void burst_then_low_load(Strategy strategy) {
        burstThenLowLoad(strategy, false);
    }

    @SimulationCase
    public void burst_then_low_load_exponential_ramp(Strategy strategy) {
        burstThenLowLoad(strategy, true);
    }

    private void burstThenLowLoad(Strategy strategy, boolean exponentialRampEnabled) {
        servers = servers(SimulationServer.builder()
                .serverName("high_capacity")
                .simulation(simulation)
                // Constant response time regardless of concurrency => no capacity cliff, no QoS, no errors.
                .handler(h -> h.response(200).responseTime(Duration.ofMillis(100)))
                .build());

        Channel client = strategy.getChannel(simulation, servers, exponentialRampEnabled);

        Benchmark builder = Benchmark.builder().simulation(simulation);
        // Two endpoint channels over the *same* client channel, so the burst and the trailing low load share
        // limiter state but get their own client-perceived latency histograms in the report.
        EndpointChannel burstChannel = builder.addEndpointChannel("burst", DEFAULT_ENDPOINT, client);
        EndpointChannel lowLoadChannel = builder.addEndpointChannel("lowload", DEFAULT_ENDPOINT, client);

        int burstSize = 1000;
        Duration burstInterval = Duration.ofNanos(1000); // ~all fired within 1ms
        long burstWindowNanos = burstInterval.toNanos() * burstSize;

        int lowLoadCount = 200;
        Duration lowLoadInterval = Duration.ofMillis(100); // ~10 rps trickle, never saturates the limit
        long lowLoadStartNanos = burstWindowNanos + Duration.ofSeconds(1).toNanos();

        Stream<ScheduledRequest> burst =
                builder.infiniteRequests(burstInterval, () -> burstChannel).limit(burstSize);
        Stream<ScheduledRequest> lowLoad = builder.infiniteRequests(lowLoadInterval, () -> lowLoadChannel)
                .limit(lowLoadCount)
                .map(req -> ImmutableScheduledRequest.builder()
                        .from(req)
                        .number(burstSize + req.number())
                        .sendTimeNanos(lowLoadStartNanos + req.sendTimeNanos())
                        .build());

        st = strategy;
        result = builder.mergeRequestStreams(burst, lowLoad)
                .stopWhenNumReceived(burstSize + lowLoadCount)
                .abortAfter(Duration.ofMinutes(5))
                .run();
    }

    @SimulationCase
    void server_side_rate_limits(Strategy strategy) {
        double totalRateLimit = .1;
        int numServers = 4;
        int numClients = 2;
        double perServerRateLimit = totalRateLimit / numServers;

        servers = servers(IntStream.range(0, numServers)
                .mapToObj(i -> {
                    Meter requestRate = new Meter(simulation.codahaleClock());
                    Function<SimulationServer, Response> responseFunc = _s -> {
                        if (requestRate.getOneMinuteRate() < perServerRateLimit) {
                            requestRate.mark();
                            return new TestResponse().code(200);
                        } else {
                            return new TestResponse().code(429);
                        }
                    };
                    return SimulationServer.builder()
                            .serverName("node" + i)
                            .simulation(simulation)
                            .handler(h -> h.response(responseFunc).responseTime(Duration.ofSeconds(200)))
                            .build();
                })
                .toArray(SimulationServer[]::new));

        st = strategy;
        // Requests in this scenario legitimately queue for days, so the queue timeout must outlast abortAfter.
        Duration queueTimeout = Duration.ofDays(365);
        result = Benchmark.builder()
                .simulation(simulation)
                .requestsPerSecond(totalRateLimit)
                .sendUntil(Duration.ofMinutes(25_000))
                .clients(numClients, _i -> strategy.getChannelWithQueueTimeout(simulation, servers, queueTimeout))
                .abortAfter(Duration.ofHours(1_000))
                .run();
    }

    @SimulationCase
    void server_side_rate_limits_with_sticky_clients_steady_vs_bursty_client(Strategy strategy) {
        // 1 server
        // 2 types of clients sharing a DialogueChannel
        //   - client that sends a request once a second
        //   - client that burst sends 10k requests instantly
        // Assuming:
        //   * server concurrency limit of 1
        //   * 5ms to serve a request
        //
        // Serving the bursty client by itself would take 50s. That is fine for that client, because it
        // is trying to do a lot. However, we should not make the slow-and-steady client wait 50s to send it's request.
        int numServers = 1;
        int concurrencyLimit = 1;
        Duration responseTime = Duration.ofMillis(5);

        Duration benchmarkDuration = Duration.ofMinutes(1);

        Duration timeBetweenSlowAndSteadyRequests = Duration.ofSeconds(1);
        long numSlowAndSteady = benchmarkDuration.toNanos() / timeBetweenSlowAndSteadyRequests.toNanos();
        assertThat(numSlowAndSteady).isEqualTo(60);

        Duration timeBetweenBurstRequests = Duration.ofNanos(50);
        long numBurst = 10_000;

        long totalNumRequests = numSlowAndSteady + numBurst;
        assertThat(totalNumRequests).isEqualTo(10060);

        servers = servers(IntStream.range(0, numServers)
                .mapToObj(i -> SimulationServer.builder()
                        .serverName("node" + i)
                        .simulation(simulation)
                        .handler(h ->
                                h.respond200UntilCapacity(429, concurrencyLimit).responseTime(responseTime))
                        .build())
                .toArray(SimulationServer[]::new));

        Supplier<Channel> stickyChannelSupplier = strategy.getSticky2NonReloading(simulation, servers.get());

        Benchmark builder = Benchmark.builder().simulation(simulation);
        EndpointChannel slowAndSteadyChannel =
                builder.addEndpointChannel("slowAndSteady", DEFAULT_ENDPOINT, stickyChannelSupplier.get());
        EndpointChannel oneShotBurstChannel =
                builder.addEndpointChannel("oneShotBurst", DEFAULT_ENDPOINT, stickyChannelSupplier.get());

        Stream<ScheduledRequest> slowAndSteadyChannelRequests = builder.infiniteRequests(
                        timeBetweenSlowAndSteadyRequests, () -> slowAndSteadyChannel)
                .limit(numSlowAndSteady);

        Stream<ScheduledRequest> oneShotBurstChannelRequests = builder.infiniteRequests(
                        timeBetweenBurstRequests, () -> oneShotBurstChannel)
                .limit(numBurst);

        st = strategy;
        result = builder.mergeRequestStreams(slowAndSteadyChannelRequests, oneShotBurstChannelRequests)
                .stopWhenNumReceived(totalNumRequests)
                .abortAfter(benchmarkDuration.plus(Duration.ofMinutes(1)))
                .run();
    }

    @SimulationCase
    void server_side_rate_limits_with_sticky_clients_fairness_across_multiple_clients(Strategy strategy) {
        int numServers = 1;
        int numClients = 10;
        Duration responseTime = Duration.ofMillis(150);
        int concurrencyLimit = 2;

        servers = servers(IntStream.range(0, numServers)
                .mapToObj(i -> SimulationServer.builder()
                        .serverName("node" + i)
                        .simulation(simulation)
                        .handler(h ->
                                h.respond200UntilCapacity(429, concurrencyLimit).responseTime(responseTime))
                        .build())
                .toArray(SimulationServer[]::new));

        Supplier<Channel> stickyChannelSupplier = strategy.getSticky2NonReloading(simulation, servers.get());

        st = strategy;
        result = Benchmark.builder()
                .simulation(simulation)
                .requestsPerSecond(30)
                .sendUntil(Duration.ofMinutes(1))
                .clients(numClients, _i -> stickyChannelSupplier.get())
                .abortAfter(Duration.ofMinutes(2))
                .run();
    }

    private Function<SimulationServer, Response> respond500AtRate(double rate) {
        Random random = new Random(4 /* Chosen by fair dice roll. Guaranteed to be random. */);
        return _server -> {
            if (random.nextDouble() <= rate) {
                return new TestResponse().code(500);
            }
            return new TestResponse().code(200);
        };
    }

    private Supplier<Map<String, SimulationServer>> servers(SimulationServer... values) {
        return Suppliers.memoize(
                () -> Arrays.stream(values).collect(Collectors.toMap(SimulationServer::toString, Function.identity())));
    }

    /** Use the {@link #beginAt} method to simulate live-reloads. */
    private Supplier<Map<String, SimulationServer>> liveReloadingServers(
            Supplier<Optional<SimulationServer>>... serverSuppliers) {
        return () -> Arrays.stream(serverSuppliers)
                .map(Supplier::get)
                .<SimulationServer>mapMulti(Optional::ifPresent)
                .collect(Collectors.toMap(SimulationServer::toString, Function.identity()));
    }

    private Supplier<Optional<SimulationServer>> beginAt(Duration beginTime, SimulationServer server) {
        boolean[] enabled = {false};
        return () -> {
            if (simulation.clock().read() >= beginTime.toNanos()) {
                if (!enabled[0]) {
                    enabled[0] = true;
                    simulation.events().event("new server: " + server);
                }
                return Optional.of(server);
            } else {
                return Optional.empty();
            }
        };
    }

    @AfterEach
    public void after(TestInfo testInfo) throws IOException {
        Stopwatch after = Stopwatch.createStarted();
        Duration serverCpu = Duration.ofNanos(
                MetricNames.globalServerTimeNanos(simulation.taggedMetrics()).getCount());
        long clientMeanNanos = (long) result.clientHistogram().getMean();
        double clientMeanMillis = TimeUnit.NANOSECONDS.toMillis(clientMeanNanos);

        // intentionally using tabs so that opening report.txt with 'cat' aligns columns nicely
        StringBuilder longSummaryBuilder = new StringBuilder();
        longSummaryBuilder.append(String.format(
                "success=%s%%\tclient_mean=%-15s\tserver_cpu=%-15s\tclient_received=%s/%s\tserver_resps=%s\tcodes=%s\n",
                result.successPercentage(),
                Duration.of(clientMeanNanos, ChronoUnit.NANOS),
                serverCpu,
                result.numReceived(),
                result.numSent(),
                result.numGlobalResponses(),
                result.statusCodes()));
        result.perEndpointHistograms()
                .forEach((name, snapshot) -> longSummaryBuilder.append(String.format(
                        "client=%s\tclient_mean=%-15s\n",
                        name, Duration.of((long) snapshot.getMean(), ChronoUnit.NANOS))));

        String longSummary = longSummaryBuilder.toString();

        String testName = testInfo.getTestMethod().get().getName();
        boolean exponentialRamp = testName.endsWith("_exponential_ramp");
        String reportTestName =
                exponentialRamp ? testName.substring(0, testName.length() - "_exponential_ramp".length()) : testName;
        String methodName = reportTestName + "[" + st + "]" + (exponentialRamp ? "_exponential_ramp" : "");
        writeReportFiles(longSummary, clientMeanMillis, serverCpu, methodName);

        assertThat(result.responsesLeaked())
                .describedAs("There should be no unclosed responses")
                .isZero();
        log.warn("after() ({} ms)", after.elapsed(TimeUnit.MILLISECONDS));
    }

    private void writeReportFiles(String longSummary, double clientMeanMillis, Duration serverCpu, String methodName)
            throws IOException {
        Path txt = Paths.get("src/test/resources/txt/" + methodName + ".txt");
        String pngPath = "src/test/resources/" + methodName + ".png";
        String onDisk = Files.exists(txt) ? new String(Files.readAllBytes(txt), StandardCharsets.UTF_8) : "";

        boolean txtChanged = !longSummary.equals(onDisk);

        if (System.getenv().containsKey("CI")) { // only strict on CI, locally we just overwrite
            assertThat(onDisk)
                    .describedAs("Run tests locally to update checked-in file: %s", txt)
                    .isEqualTo(longSummary);
            assertThat(Paths.get(pngPath)).exists();
        } else if (txtChanged || !Files.exists(Paths.get(pngPath))) {
            // only re-generate PNGs if the txt file changed (as they're slow af)
            List<XYChart> charts = new ArrayList<>();
            Stopwatch sw = Stopwatch.createStarted();
            Files.write(
                    txt,
                    longSummary.getBytes(StandardCharsets.UTF_8),
                    StandardOpenOption.CREATE,
                    StandardOpenOption.TRUNCATE_EXISTING);

            XYChart activeRequestsPerServerNode =
                    simulation.metricsReporter().chart(MetricNames.serverActiveRequestsPattern());
            activeRequestsPerServerNode.setTitle(String.format(
                    "%s success=%s%% client_mean=%.1f ms server_cpu=%s",
                    st, result.successPercentage(), clientMeanMillis, serverCpu));
            charts.add(activeRequestsPerServerNode);

            // Github UIs don't let you easily diff pngs that are stored in git lfs. We just keep around the .prev.png
            // on disk to aid local iteration.
            if (Files.exists(Paths.get(pngPath))) {
                Path previousPng = Paths.get(pngPath.replaceAll("\\.png", "\\.prev.png"));
                Files.deleteIfExists(previousPng);
                Files.move(Paths.get(pngPath), previousPng);
            }

            charts.add(simulation.metricsReporter().chart(MetricNames.serverRequestMeterPattern()));

            charts.addAll(simulation.metricsReporter().charts(MetricNames.perClientEndpointResponseTimerPattern()));

            // charts.add(simulation.metrics().chart(Pattern.compile("(responseClose|globalResponses)")));

            SimulationMetricsReporter.png(pngPath, charts);
            log.info("Generated {} ({} ms)", pngPath, sw.elapsed(TimeUnit.MILLISECONDS));
        }
    }

    @SuppressWarnings("for-rollout:deprecation")
    @BeforeEach
    public void before() {
        // purely a perf-optimization
        simulation.metricsReporter().onlyRecordMetricsFor(MetricNames::reportedMetricsPredicate);

        Tracer.setSampler(() -> false);
        Tracer.initTrace(Observability.DO_NOT_SAMPLE, Tracers.randomId());
    }

    @AfterAll
    public static void afterClass() throws IOException {
        SimulationReport.regenerate();
    }
}
