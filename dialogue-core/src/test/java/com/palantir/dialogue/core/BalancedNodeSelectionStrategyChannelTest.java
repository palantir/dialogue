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

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.github.benmanes.caffeine.cache.Ticker;
import com.google.common.collect.ImmutableList;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.MoreExecutors;
import com.google.common.util.concurrent.SettableFuture;
import com.palantir.conjure.java.api.errors.QosReason;
import com.palantir.conjure.java.api.errors.QosReason.DueTo;
import com.palantir.conjure.java.api.errors.QosReasons;
import com.palantir.dialogue.Endpoint;
import com.palantir.dialogue.Request;
import com.palantir.dialogue.Response;
import com.palantir.dialogue.TestEndpoint;
import com.palantir.dialogue.TestResponse;
import com.palantir.dialogue.TestResponseQosEncoder;
import com.palantir.dialogue.core.LimitedChannel.LimitEnforcement;
import com.palantir.logsafe.exceptions.SafeIoException;
import com.palantir.tritium.metrics.registry.DefaultTaggedMetricRegistry;
import java.time.Duration;
import java.util.Optional;
import java.util.Random;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@SuppressWarnings("DirectInvocationOnMock")
@ExtendWith(MockitoExtension.class)
class BalancedNodeSelectionStrategyChannelTest {
    private Random random = new Random(12388544234L);

    @Mock
    LimitedChannel chan1;

    @Mock
    LimitedChannel chan2;

    @Mock
    LimitedChannel chan3;

    private Request request = Request.builder().build();
    private Endpoint endpoint = TestEndpoint.GET;
    private BalancedNodeSelectionStrategyChannel channel;
    private BalancedNodeSelectionStrategyChannel rttChannel;

    @Mock
    Ticker clock;

    @BeforeEach
    public void before() {
        channel = new BalancedNodeSelectionStrategyChannel(
                ImmutableList.of(chan1, chan2), random, clock, new DefaultTaggedMetricRegistry(), "channelName", true);
        rttChannel = new BalancedNodeSelectionStrategyChannel(
                ImmutableList.of(chan1, chan2), random, clock, new DefaultTaggedMetricRegistry(), "channelName", false);
    }

    @Test
    void when_one_channel_is_in_use_prefer_the_other() {
        set200(chan1);
        SettableFuture<Response> settableFuture = SettableFuture.create();
        when(chan2.maybeExecute(any(), any(), eq(LimitEnforcement.DEFAULT_ENABLED)))
                .thenReturn(Optional.of(settableFuture));

        for (int i = 0; i < 200; i++) {
            channel.maybeExecute(endpoint, request, LimitEnforcement.DEFAULT_ENABLED);
        }
        verify(chan1, times(199)).maybeExecute(eq(endpoint), any(), eq(LimitEnforcement.DEFAULT_ENABLED));
        verify(chan2, times(1)).maybeExecute(eq(endpoint), any(), eq(LimitEnforcement.DEFAULT_ENABLED));
    }

    @Test
    void when_both_channels_are_free_we_get_roughly_fair_tiebreaking() {
        set200(chan1);
        set200(chan2);

        for (int i = 0; i < 200; i++) {
            channel.maybeExecute(endpoint, request, LimitEnforcement.DEFAULT_ENABLED);
        }
        verify(chan1, times(99)).maybeExecute(eq(endpoint), any(), eq(LimitEnforcement.DEFAULT_ENABLED));
        verify(chan2, times(101)).maybeExecute(eq(endpoint), any(), eq(LimitEnforcement.DEFAULT_ENABLED));
    }

    @Test
    void when_channels_refuse_try_all_then_give_up() {
        when(chan1.maybeExecute(any(), any(), eq(LimitEnforcement.DEFAULT_ENABLED)))
                .thenReturn(Optional.empty());
        when(chan2.maybeExecute(any(), any(), eq(LimitEnforcement.DEFAULT_ENABLED)))
                .thenReturn(Optional.empty());

        assertThat(channel.maybeExecute(endpoint, request, LimitEnforcement.DEFAULT_ENABLED))
                .isNotPresent();
        verify(chan1, times(1)).maybeExecute(eq(endpoint), any(), eq(LimitEnforcement.DEFAULT_ENABLED));
        verify(chan2, times(1)).maybeExecute(eq(endpoint), any(), eq(LimitEnforcement.DEFAULT_ENABLED));
    }

    @Test
    void a_single_4xx_doesnt_move_the_needle() {
        when(chan1.maybeExecute(any(), any(), eq(LimitEnforcement.DEFAULT_ENABLED)))
                .thenReturn(http(400))
                .thenReturn(http(200));
        when(chan2.maybeExecute(any(), any(), eq(LimitEnforcement.DEFAULT_ENABLED)))
                .thenReturn(http(200));

        for (long start = clock.read();
                clock.read() < start + Duration.ofSeconds(10).toNanos();
                incrementClockBy(Duration.ofMillis(50))) {
            channel.maybeExecute(endpoint, request, LimitEnforcement.DEFAULT_ENABLED);
            assertThat(channel.getScoresForTesting())
                    .describedAs("A single 400 at the beginning isn't enough to impact scores", channel)
                    .containsExactly(0, 0);
        }

        verify(chan1, times(99)).maybeExecute(eq(endpoint), any(), eq(LimitEnforcement.DEFAULT_ENABLED));
        verify(chan2, times(101)).maybeExecute(eq(endpoint), any(), eq(LimitEnforcement.DEFAULT_ENABLED));
    }

    @Test
    void constant_4xxs_do_eventually_move_the_needle_but_we_go_back_to_fair_distribution() {
        when(chan1.maybeExecute(any(), any(), eq(LimitEnforcement.DEFAULT_ENABLED)))
                .thenReturn(http(400));
        when(chan2.maybeExecute(any(), any(), eq(LimitEnforcement.DEFAULT_ENABLED)))
                .thenReturn(http(200));

        for (int i = 0; i < 11; i++) {
            rttChannel.maybeExecute(endpoint, request, LimitEnforcement.DEFAULT_ENABLED);
            assertThat(rttChannel.getScoresForTesting())
                    .describedAs("%s %s: Scores not affected yet %s", i, Duration.ofNanos(clock.read()), rttChannel)
                    .containsExactly(0, 0);
            incrementClockBy(Duration.ofMillis(50));
        }
        rttChannel.maybeExecute(endpoint, request, LimitEnforcement.DEFAULT_ENABLED);
        assertThat(rttChannel.getScoresForTesting())
                .describedAs("%s: Constant 4xxs did move the needle %s", Duration.ofNanos(clock.read()), rttChannel)
                .containsExactly(1, 0);

        incrementClockBy(Duration.ofSeconds(5));

        assertThat(rttChannel.getScoresForTesting())
                .describedAs(
                        "%s: We quickly forget about 4xxs and go back to fair shuffling %s",
                        Duration.ofNanos(clock.read()), rttChannel)
                .containsExactly(0, 0);
    }

    @ParameterizedTest
    @EnumSource(LimitEnforcement.class)
    public void skiplimits_passthrough(LimitEnforcement limitEnforcement) {
        when(chan1.maybeExecute(any(), any(), eq(limitEnforcement))).thenReturn(http(200));
        assertThat(channel.maybeExecute(endpoint, request, limitEnforcement)).isPresent();
    }

    @Test
    public void stickyToken_requests_maintain_scores() throws ExecutionException {
        SettableFuture<Response> initialRequestFuture = SettableFuture.create();
        SettableFuture<Response> stickyRequestFuture = SettableFuture.create();
        when(chan2.maybeExecute(any(), any(), eq(LimitEnforcement.DEFAULT_ENABLED)))
                .thenReturn(Optional.of(initialRequestFuture))
                .thenReturn(Optional.of(stickyRequestFuture));

        request = Request.builder().build();
        StickyAttachments.requestStickyToken(request);
        ListenableFuture<Response> responseFuture = channel.maybeExecute(
                        endpoint, request, LimitEnforcement.DEFAULT_ENABLED)
                .get();

        assertThat(channel.getScoresForTesting())
                .describedAs("initial request maintains scores")
                .containsExactly(0, 1);

        initialRequestFuture.set(TestResponse.withBody(null));
        Consumer<Request> requestConsumer = StickyAttachments.copyStickyTarget(Futures.getDone(responseFuture));

        assertThat(channel.getScoresForTesting())
                .describedAs("complete initial request updates scores")
                .containsExactly(0, 0);

        request = Request.builder().build();
        requestConsumer.accept(request);
        assertThat(StickyAttachments.maybeExecuteOnSticky(null, endpoint, request, LimitEnforcement.DEFAULT_ENABLED))
                .isPresent();

        assertThat(channel.getScoresForTesting())
                .describedAs("Follow on request maintains scores")
                .containsExactly(0, 1);
        stickyRequestFuture.set(TestResponse.withBody(null));
        assertThat(channel.getScoresForTesting())
                .describedAs("Complete follow on request updates scores")
                .containsExactly(0, 0);
    }

    @Test
    void retry_avoids_a_host_that_sent_a_custom_qos_response_when_scores_tie() {
        rejectWithCustomQos(chan1).set(true);
        rejectWithCustomQos(chan2).set(true);

        for (int i = 0; i < 20; i++) {
            Request retried = Request.builder().build();
            sendAndAvoidSender(retried);
            channel.maybeExecute(endpoint, retried, LimitEnforcement.DEFAULT_ENABLED);

            verify(chan1, times(1)).maybeExecute(eq(endpoint), any(), eq(LimitEnforcement.DEFAULT_ENABLED));
            verify(chan2, times(1)).maybeExecute(eq(endpoint), any(), eq(LimitEnforcement.DEFAULT_ENABLED));
            clearInvocations(chan1, chan2);
        }
    }

    @Test
    void avoiding_a_host_does_not_affect_scores_or_other_requests() {
        AtomicBoolean idleHostAccepts = rejectWithCustomQos(chan1);
        AtomicBoolean busyHostAccepts = acceptWithPendingResponse(chan2);
        send(busyHostAccepts, 1);
        idleHostAccepts.set(true);
        busyHostAccepts.set(true);

        Request retried = Request.builder().build();
        sendAndAvoidSender(retried);
        assertThat(channel.getScoresForTesting())
                .as("a custom QoS response does not change the score of the host that sent it")
                .containsExactly(0, 1);

        clearInvocations(chan1, chan2);
        assertThat(channel.maybeExecute(endpoint, Request.builder().build(), LimitEnforcement.DEFAULT_ENABLED))
                .isPresent();
        verify(chan1, times(1)).maybeExecute(eq(endpoint), any(), eq(LimitEnforcement.DEFAULT_ENABLED));
        verify(chan2, never()).maybeExecute(any(), any(), any());

        channel.maybeExecute(endpoint, retried, LimitEnforcement.DEFAULT_ENABLED);
        assertThat(channel.getScoresForTesting())
                .as("only the call that got the custom QoS response moves to the busy host")
                .containsExactly(0, 2);
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 11, 100})
    void retry_avoids_the_host_however_busy_the_other_hosts_are(int otherHostInflight) {
        AtomicBoolean avoidedHostAccepts = rejectWithCustomQos(chan1);
        AtomicBoolean otherHostAccepts = acceptWithPendingResponse(chan2);
        send(otherHostAccepts, otherHostInflight);

        Request retried = Request.builder().build();
        avoidedHostAccepts.set(true);
        sendAndAvoidSender(retried);

        otherHostAccepts.set(true);
        assertThat(channel.maybeExecute(endpoint, retried, LimitEnforcement.DEFAULT_ENABLED))
                .isPresent();
        assertThat(channel.getScoresForTesting()).containsExactly(0, otherHostInflight + 1);
    }

    @Test
    void retry_prefers_the_avoided_host_to_a_host_with_recent_failures() {
        AtomicBoolean avoidedHostAccepts = rejectWithCustomQos(chan1);
        AtomicBoolean failingHostAccepts = failWithIoException(chan2);
        send(failingHostAccepts, 2);
        avoidedHostAccepts.set(true);
        failingHostAccepts.set(true);
        assertThat(channel.getScoresForTesting()).containsExactly(0, 20);

        Request retried = Request.builder().build();
        sendAndAvoidSender(retried);
        clearInvocations(chan1, chan2);

        // The avoided host ranks as 0 + 10, ahead of the failing host's 20.
        assertThat(channel.maybeExecute(endpoint, retried, LimitEnforcement.DEFAULT_ENABLED))
                .isPresent();
        verify(chan1, times(1)).maybeExecute(eq(endpoint), any(), eq(LimitEnforcement.DEFAULT_ENABLED));
        verify(chan2, never()).maybeExecute(any(), any(), any());
    }

    @Test
    void retry_skips_a_host_over_the_give_up_threshold_and_still_tries_an_avoided_host() {
        channel = new BalancedNodeSelectionStrategyChannel(
                ImmutableList.of(chan1, chan2, chan3),
                random,
                clock,
                new DefaultTaggedMetricRegistry(),
                "channelName",
                true);
        AtomicBoolean avoidedHostAccepts = rejectWithCustomQos(chan1);
        AtomicBoolean refusingHostAccepts = acceptWithPendingResponse(chan2);
        AtomicBoolean busyHostAccepts = acceptWithPendingResponse(chan3);
        send(busyHostAccepts, 13);
        send(refusingHostAccepts, 6);

        Request retried = Request.builder().build();
        avoidedHostAccepts.set(true);
        sendAndAvoidSender(retried);
        clearInvocations(chan1, chan2, chan3);

        // For this retry the hosts are ordered 6, 13, then the avoided host. The host with 6 in flight refuses and
        // sets the give-up threshold to 12, so the host at 13 is skipped.
        busyHostAccepts.set(true);
        assertThat(channel.maybeExecute(endpoint, retried, LimitEnforcement.DEFAULT_ENABLED))
                .isPresent();
        verify(chan1, times(1)).maybeExecute(eq(endpoint), any(), eq(LimitEnforcement.DEFAULT_ENABLED));
        verify(chan3, never()).maybeExecute(any(), any(), any());
    }

    @Test
    void response_is_only_published_after_the_sender_has_been_marked() throws ExecutionException {
        SettableFuture<Response> transport = SettableFuture.create();
        // Observe the transport completing before it runs the balanced channel's listeners.
        CompletableFuture<Void> transportCompleted = new CompletableFuture<>();
        transport.addListener(() -> transportCompleted.complete(null), MoreExecutors.directExecutor());
        when(chan1.maybeExecute(any(), any(), any())).thenReturn(Optional.of(transport));

        ListenableFuture<Response> result = channel.maybeExecute(endpoint, request, LimitEnforcement.DEFAULT_ENABLED)
                .orElseThrow();
        CompletableFuture<Boolean> publishedEarly = transportCompleted.thenApply(_unused -> result.isDone());
        transport.set(new TestResponse().code(429).withHeader("Qos-Due-To", "custom"));

        assertThat(publishedEarly.join()).isFalse();
        assertThat(AvoidedHosts.avoidSender(request, Futures.getDone(result))).isTrue();
    }

    @ParameterizedTest
    @CsvSource({
        "429, CUSTOM, true",
        "503, CUSTOM, true",
        "429, UNKNOWN, false",
        "503, UNKNOWN, false",
        "429, , false",
        "503, , false",
        "500, , false",
        "200, , false",
    })
    void only_custom_qos_responses_are_marked_with_the_host_that_sent_them(
            int status, @Nullable DueTo dueTo, boolean expectMarked) {
        TestResponse response = new TestResponse().code(status);
        if (dueTo != null) {
            QosReasons.encodeToResponse(
                    QosReason.builder().reason("reason").dueTo(dueTo).build(),
                    response,
                    TestResponseQosEncoder.INSTANCE);
        }
        lenient()
                .when(chan1.maybeExecute(any(), any(), eq(LimitEnforcement.DEFAULT_ENABLED)))
                .thenReturn(Optional.of(Futures.immediateFuture(response)));
        lenient()
                .when(chan2.maybeExecute(any(), any(), eq(LimitEnforcement.DEFAULT_ENABLED)))
                .thenReturn(Optional.of(Futures.immediateFuture(response)));

        channel.maybeExecute(endpoint, request, LimitEnforcement.DEFAULT_ENABLED);

        assertThat(AvoidedHosts.avoidSender(request, response)).isEqualTo(expectMarked);
    }

    @Test
    void custom_qos_responses_are_not_marked_when_disabled() {
        channel = new BalancedNodeSelectionStrategyChannel(
                ImmutableList.of(chan1, chan2), random, clock, new DefaultTaggedMetricRegistry(), "channelName", false);
        TestResponse response = new TestResponse().code(429);
        QosReasons.encodeToResponse(
                QosReason.builder().reason("reason").dueTo(DueTo.CUSTOM).build(),
                response,
                TestResponseQosEncoder.INSTANCE);
        lenient()
                .when(chan1.maybeExecute(any(), any(), eq(LimitEnforcement.DEFAULT_ENABLED)))
                .thenReturn(Optional.of(Futures.immediateFuture(response)));
        lenient()
                .when(chan2.maybeExecute(any(), any(), eq(LimitEnforcement.DEFAULT_ENABLED)))
                .thenReturn(Optional.of(Futures.immediateFuture(response)));

        channel.maybeExecute(endpoint, request, LimitEnforcement.DEFAULT_ENABLED);

        assertThat(AvoidedHosts.avoidSender(request, response)).isFalse();
    }

    /**
     * Sends {@code retried} to the best host, which must reject it with a custom QoS response, and avoids that host for
     * the rest of the call, as {@link RetryingChannel} does.
     */
    private void sendAndAvoidSender(Request retried) {
        Optional<ListenableFuture<Response>> maybe =
                channel.maybeExecute(endpoint, retried, LimitEnforcement.DEFAULT_ENABLED);
        assertThat(maybe).isPresent();
        assertThat(maybe.get()).isDone();
        assertThat(AvoidedHosts.avoidSender(retried, Futures.getUnchecked(maybe.get())))
                .isTrue();
    }

    private static AtomicBoolean acceptWithPendingResponse(LimitedChannel chan) {
        AtomicBoolean accepts = new AtomicBoolean();
        when(chan.maybeExecute(any(), any(), eq(LimitEnforcement.DEFAULT_ENABLED)))
                .thenAnswer(_invocation ->
                        accepts.get() ? Optional.of(SettableFuture.<Response>create()) : Optional.empty());
        return accepts;
    }

    private static AtomicBoolean rejectWithCustomQos(LimitedChannel chan) {
        AtomicBoolean accepts = new AtomicBoolean();
        when(chan.maybeExecute(any(), any(), eq(LimitEnforcement.DEFAULT_ENABLED)))
                .thenAnswer(_invocation -> {
                    if (!accepts.get()) {
                        return Optional.empty();
                    }
                    TestResponse response = new TestResponse().code(429);
                    QosReasons.encodeToResponse(
                            QosReason.builder()
                                    .reason("per-user-quota")
                                    .dueTo(DueTo.CUSTOM)
                                    .build(),
                            response,
                            TestResponseQosEncoder.INSTANCE);
                    return Optional.of(Futures.immediateFuture(response));
                });
        return accepts;
    }

    private static AtomicBoolean failWithIoException(LimitedChannel chan) {
        AtomicBoolean accepts = new AtomicBoolean();
        when(chan.maybeExecute(any(), any(), eq(LimitEnforcement.DEFAULT_ENABLED)))
                .thenAnswer(_invocation -> accepts.get()
                        ? Optional.of(Futures.immediateFailedFuture(new SafeIoException("connection refused")))
                        : Optional.empty());
        return accepts;
    }

    /** Sends {@code count} new requests while only the given host accepts them. */
    private void send(AtomicBoolean hostAccepts, int count) {
        hostAccepts.set(true);
        for (int i = 0; i < count; i++) {
            assertThat(channel.maybeExecute(endpoint, Request.builder().build(), LimitEnforcement.DEFAULT_ENABLED))
                    .isPresent();
        }
        hostAccepts.set(false);
    }

    private static void set200(LimitedChannel chan) {
        when(chan.maybeExecute(any(), any(), eq(LimitEnforcement.DEFAULT_ENABLED)))
                .thenReturn(http(200));
    }

    private static Optional<ListenableFuture<Response>> http(int value) {
        return Optional.of(Futures.immediateFuture(new TestResponse().code(value)));
    }

    private void incrementClockBy(Duration duration) {
        long before = clock.read();
        when(clock.read()).thenReturn(before + duration.toNanos());
    }
}
