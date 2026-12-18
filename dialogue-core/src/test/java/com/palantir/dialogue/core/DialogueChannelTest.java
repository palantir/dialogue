/*
 * (c) Copyright 2019 Palantir Technologies Inc. All rights reserved.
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
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.codahale.metrics.Meter;
import com.codahale.metrics.Timer;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableSet;
import com.google.common.collect.Iterables;
import com.google.common.collect.ListMultimap;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.SettableFuture;
import com.palantir.conjure.java.api.config.service.ServiceConfiguration;
import com.palantir.conjure.java.api.config.service.UserAgent;
import com.palantir.conjure.java.api.config.ssl.SslConfiguration;
import com.palantir.conjure.java.client.config.ClientConfiguration;
import com.palantir.conjure.java.client.config.ClientConfigurations;
import com.palantir.conjure.java.client.config.NodeSelectionStrategy;
import com.palantir.conjure.java.dialogue.serde.DefaultConjureRuntime;
import com.palantir.deadlines.DeadlineExpiredException;
import com.palantir.deadlines.Deadlines;
import com.palantir.dialogue.Channel;
import com.palantir.dialogue.Endpoint;
import com.palantir.dialogue.EndpointChannel;
import com.palantir.dialogue.HttpMethod;
import com.palantir.dialogue.Request;
import com.palantir.dialogue.RequestBody;
import com.palantir.dialogue.Response;
import com.palantir.dialogue.TestEndpoint;
import com.palantir.dialogue.TestResponse;
import com.palantir.dialogue.TypeMarker;
import com.palantir.dialogue.core.DialogueClientMetrics.RequestRetryDiagnosticRequests_Result;
import com.palantir.dialogue.core.DialogueClientMetrics.RequestRetryDiagnosticRetries_Result;
import com.palantir.logsafe.exceptions.SafeIllegalArgumentException;
import com.palantir.logsafe.exceptions.SafeIllegalStateException;
import com.palantir.logsafe.exceptions.SafeIoException;
import com.palantir.logsafe.exceptions.SafeNullPointerException;
import com.palantir.logsafe.exceptions.SafeRuntimeException;
import com.palantir.refreshable.Refreshable;
import com.palantir.refreshable.SettableRefreshable;
import com.palantir.tracing.CloseableTracer;
import com.palantir.tracing.TestTracing;
import com.palantir.tritium.metrics.registry.DefaultTaggedMetricRegistry;
import com.palantir.tritium.metrics.registry.TaggedMetricRegistry;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Paths;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.zip.GZIPInputStream;
import org.assertj.core.data.Percentage;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.Mockito;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.stubbing.Answer;

@SuppressWarnings("DirectInvocationOnMock")
@ExtendWith(MockitoExtension.class)
public final class DialogueChannelTest {

    public static final UserAgent USER_AGENT = UserAgent.of(UserAgent.Agent.of("foo", "1.0.0"));
    private static final SslConfiguration SSL_CONFIG = SslConfiguration.of(
            Paths.get("src/test/resources/trustStore.jks"), Paths.get("src/test/resources/keyStore.jks"), "keystore");
    private static final ClientConfiguration stubConfig = ClientConfiguration.builder()
            .from(ClientConfigurations.of(ServiceConfiguration.builder()
                    .addUris("http://localhost")
                    .security(SSL_CONFIG)
                    .build()))
            .nodeSelectionStrategy(NodeSelectionStrategy.ROUND_ROBIN)
            .userAgent(USER_AGENT)
            .build();

    @Mock
    private Channel mockChannel;

    private Endpoint endpoint = TestEndpoint.POST;

    @Mock
    private Response response;

    private Request request = Request.builder().build();
    private DialogueChannel channel;

    @BeforeEach
    public void before() {
        channel = DialogueChannel.builder()
                .channelName("my-channel")
                .clientConfiguration(stubConfig)
                .factory(_args -> mockChannel)
                .build();

        ListenableFuture<Response> expectedResponse = Futures.immediateFuture(response);
        lenient().when(mockChannel.execute(eq(endpoint), any())).thenReturn(expectedResponse);
    }

    @Test
    public void testRequestMakesItThrough() throws ExecutionException, InterruptedException {
        assertThat(channel.execute(endpoint, request).get()).isNotNull();
    }

    @ParameterizedTest
    @CsvSource({"true, true", "false, false", ", false"})
    void exhaustion_header_is_read_even_when_retries_are_disabled(@Nullable String header, boolean exhausted)
            throws ExecutionException, InterruptedException {
        TestResponse finalResponse = new TestResponse().code(503);
        if (header != null) {
            finalResponse.withHeader("Dialogue-Retries-Exhausted", header);
        }
        when(mockChannel.execute(eq(endpoint), any())).thenReturn(Futures.immediateFuture(finalResponse));
        channel = DialogueChannel.builder()
                .channelName("my-channel")
                .clientConfiguration(ClientConfiguration.builder()
                        .from(stubConfig)
                        .maxNumRetries(0)
                        .build())
                .factory(_args -> mockChannel)
                .build();

        Response result = channel.execute(endpoint, request).get();

        assertThat(result).isSameAs(finalResponse);
        assertThat(Responses.hasRetriesExhaustedHeader(result)).isEqualTo(exhausted);
        assertThat(finalResponse.isClosed()).isFalse();
        verify(mockChannel).execute(eq(endpoint), any());
    }

    @Test
    void exhaustion_header_records_diagnostics_without_preventing_retry()
            throws ExecutionException, InterruptedException {
        TestResponse exhaustedResponse = new TestResponse().code(503);
        exhaustedResponse.withHeader(Responses.RETRIES_EXHAUSTED, "true");
        TestResponse success = new TestResponse().code(204);
        when(mockChannel.execute(eq(endpoint), any()))
                .thenReturn(Futures.immediateFuture(exhaustedResponse))
                .thenReturn(Futures.immediateFuture(success));
        TaggedMetricRegistry metrics = new DefaultTaggedMetricRegistry();
        channel = DialogueChannel.builder()
                .channelName("my-channel")
                .clientConfiguration(ClientConfiguration.builder()
                        .from(stubConfig)
                        .maxNumRetries(1)
                        .backoffSlotSize(Duration.ZERO)
                        .taggedMetricRegistry(metrics)
                        .build())
                .factory(_args -> mockChannel)
                .build();

        assertThat(channel.execute(endpoint, request).get()).isSameAs(success);

        verify(mockChannel, times(2)).execute(eq(endpoint), any());
        assertThat(exhaustedResponse.isClosed()).isTrue();
        assertThat(Responses.hasRetriesExhaustedHeader(success)).isFalse();
        DialogueClientMetrics dialogueMetrics = DialogueClientMetrics.of(metrics);
        assertThat(dialogueMetrics
                        .requestRetryDiagnosticRetries()
                        .channelName("my-channel")
                        .result(RequestRetryDiagnosticRetries_Result.SUCCESS)
                        .build()
                        .getCount())
                .isEqualTo(1);
        assertThat(dialogueMetrics
                        .requestRetryDiagnosticRequests()
                        .channelName("my-channel")
                        .result(RequestRetryDiagnosticRequests_Result.SUCCESS)
                        .build()
                        .getCount())
                .isEqualTo(1);
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 501})
    void rejectsInvalidExponentialRampInitialLimit(int initialLimit) {
        assertThatThrownBy(() -> DialogueChannel.builder()
                        .channelName("my-channel")
                        .clientConfiguration(stubConfig)
                        .factory(_args -> mockChannel)
                        .concurrencyLimiterExponentialRamp(initialLimit)
                        .build())
                .isInstanceOf(SafeIllegalArgumentException.class)
                .hasMessageContaining("must be within the supported range");
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 500})
    void acceptsValidExponentialRampInitialLimit(int initialLimit) {
        assertThatCode(() -> DialogueChannel.builder()
                        .channelName("my-channel")
                        .clientConfiguration(stubConfig)
                        .factory(_args -> mockChannel)
                        .concurrencyLimiterExponentialRamp(initialLimit)
                        .build())
                .doesNotThrowAnyException();
    }

    @Test
    public void bad_channel_throwing_an_exception_still_returns_a_future() {
        Channel badUserImplementation = new Channel() {
            @Override
            public ListenableFuture<Response> execute(Endpoint _endpoint, Request _request) {
                throw new IllegalStateException("Always throw");
            }
        };

        channel = DialogueChannel.builder()
                .channelName("my-channel")
                .clientConfiguration(stubConfig)
                .factory(_args -> badUserImplementation)
                .build();

        // this should never throw
        ListenableFuture<Response> future = channel.execute(endpoint, request);

        // only when we access things do we allow exceptions
        assertThatThrownBy(() -> Futures.getUnchecked(future)).hasCauseInstanceOf(IllegalStateException.class);
    }

    @Test
    public void testRequestBodyRequiresContentType() {
        ListenableFuture<Response> req = channel.execute(
                endpoint,
                Request.builder()
                        .body(new RequestBody() {
                            @Override
                            public void writeTo(OutputStream _output) {}

                            @Override
                            @SuppressWarnings("NullAway")
                            public String contentType() {
                                // Null values are not allowed -- this should fail
                                return null;
                            }

                            @Override
                            public boolean repeatable() {
                                return false;
                            }

                            @Override
                            public void close() {}
                        })
                        .build());
        assertThat(req)
                .failsWithin(Duration.ZERO)
                .withThrowableThat()
                .withRootCauseInstanceOf(SafeNullPointerException.class)
                .withMessageContaining("contentType is required");
    }

    @Test
    public void bad_channel_throwing_an_error_still_returns_a_future() {
        Channel badUserImplementation = new Channel() {
            @Override
            public ListenableFuture<Response> execute(Endpoint _endpoint, Request _request) {
                throw new NoClassDefFoundError("something is broken");
            }
        };

        channel = DialogueChannel.builder()
                .channelName("my-channel")
                .clientConfiguration(stubConfig)
                .factory(_args -> badUserImplementation)
                .build();

        // this should never throw
        ListenableFuture<Response> future = channel.execute(endpoint, request);

        // only when we access things do we allow exceptions
        assertThatThrownBy(() -> Futures.getUnchecked(future)).hasCauseInstanceOf(NoClassDefFoundError.class);
    }

    @Test
    public void when_thread_is_interrupted_no_calls_to_delegate() {
        Channel delegate = mock(Channel.class);

        channel = DialogueChannel.builder()
                .channelName("my-channel")
                .clientConfiguration(stubConfig)
                .factory(_args -> delegate)
                .build();

        Thread.currentThread().interrupt();
        ListenableFuture<Response> future = channel.execute(endpoint, request);

        assertThat(future).isDone();
        assertThat(future).isNotCancelled();
        verifyNoInteractions(delegate);
    }

    @Test
    void test_queue_rejection_is_not_retried() {
        when(mockChannel.execute(any(), any())).thenReturn(SettableFuture.create());
        channel = DialogueChannel.builder()
                .channelName("my-channel")
                .clientConfiguration(stubConfig)
                .factory(_args -> mockChannel)
                .random(new Random(123456L))
                .maxQueueSize(1)
                .build();
        // Saturate the concurrency limiter
        int initialConcurrencyLimit = 20;
        for (int i = 0; i < initialConcurrencyLimit; i++) {
            ListenableFuture<Response> running = channel.execute(endpoint, request);
            assertThat(running).isNotDone();
        }
        // Queue a request
        ListenableFuture<Response> queued = channel.execute(endpoint, request);
        assertThat(queued).isNotDone();
        // Next request should be rejected.
        ListenableFuture<Response> rejected = channel.execute(endpoint, request);
        assertThat(rejected).isDone();
        assertThatThrownBy(rejected::get)
                .hasRootCauseExactlyInstanceOf(SafeRuntimeException.class)
                .hasMessageContaining("queue is full");
    }

    static class ThrowingOutputStream extends OutputStream {
        private final Supplier<IOException> supplier;

        ThrowingOutputStream(Supplier<IOException> supplier) {
            this.supplier = supplier;
        }

        @Override
        public void write(int _byte) throws IOException {
            throw supplier.get();
        }

        @Override
        public void write(byte[] _buf, int _off, int _len) throws IOException {
            throw supplier.get();
        }
    }

    private ListenableFuture<Response> makeStructuredRequestToClosedConnection(Supplier<IOException> failure) {
        AtomicInteger channelInteractions = new AtomicInteger();
        channel = DialogueChannel.builder()
                .channelName("my-channel")
                .clientConfiguration(stubConfig)
                .factory(_args -> (_endpoint, currentRequest) -> {
                    int interactions = channelInteractions.incrementAndGet();
                    if (interactions > 1) {
                        return Futures.immediateFuture(new TestResponse()
                                .code(204)
                                .withHeader("Interactions", Integer.toString(interactions)));
                    }
                    Optional<RequestBody> body = currentRequest.body();
                    assertThat(body).isPresent();
                    try {
                        body.get().writeTo(new ThrowingOutputStream(failure));
                    } catch (IOException e) {
                        return Futures.immediateFailedFuture(e);
                    }
                    throw new AssertionError("Expected an exception");
                })
                .random(new Random(123456L))
                .maxQueueSize(1)
                .build();
        RequestBody defaultStructuredBody = DefaultConjureRuntime.builder()
                .build()
                .bodySerDe()
                .serializer(new TypeMarker<List<String>>() {})
                .serialize(ImmutableList.of("test"));
        return channel.execute(
                endpoint, Request.builder().body(defaultStructuredBody).build());
    }

    @Test
    void test_serialization_socket_error_is_retried() {
        ListenableFuture<Response> result =
                makeStructuredRequestToClosedConnection(() -> new SocketException("broken pipe"));
        assertThat(result).succeedsWithin(Duration.ofSeconds(2)).satisfies(res -> {
            assertThat(res.code()).isEqualTo(204);
            assertThat(res.getFirstHeader("Interactions"))
                    .as("Expected retries")
                    .hasValue("2");
        });
    }

    @Test
    void test_serialization_socket_timeout_is_not_retried() {
        ListenableFuture<Response> result =
                makeStructuredRequestToClosedConnection(() -> new SocketTimeoutException("oops"));
        assertThat(result).as("Socket timeouts should not be retried").failsWithin(Duration.ofSeconds(2));
    }

    @Test
    void constructing_a_client_with_zero_uris_causes_immediate_failures() {
        channel = DialogueChannel.builder()
                .channelName("my-channel")
                .clientConfiguration(ClientConfiguration.builder()
                        .from(stubConfig)
                        .uris(Collections.emptyList())
                        .build())
                .factory(_args -> mockChannel)
                .build();
        ListenableFuture<Response> future = channel.execute(endpoint, request);
        assertThatThrownBy(future::get).hasRootCauseInstanceOf(SafeIllegalStateException.class);
    }

    @Test
    void constructing_a_client_with_unresolvable_uris_causes_retries() {
        String channelName = "my-channel";
        int maxRetries = 2;
        TaggedMetricRegistry metrics = new DefaultTaggedMetricRegistry();
        DialogueClientMetrics dialogueClientMetrics = DialogueClientMetrics.of(metrics);
        Meter retries = dialogueClientMetrics
                .requestRetry()
                .channelName(channelName)
                .reason("SafeUnknownHostException")
                .build();
        channel = DialogueChannel.builder()
                .channelName(channelName)
                .clientConfiguration(ClientConfiguration.builder()
                        .from(stubConfig)
                        .uris(ImmutableList.of("http://localhost:8163"))
                        .taggedMetricRegistry(metrics)
                        .maxNumRetries(maxRetries)
                        .backoffSlotSize(Duration.ZERO)
                        .build())
                .factory(_args -> mockChannel)
                // No resolved targets, despite uris in the ClientConfiguration, simulating no DNS results.
                .uris(Refreshable.only(ImmutableList.of()))
                .build();
        ListenableFuture<Response> future = channel.execute(endpoint, request);
        assertThatThrownBy(future::get).hasRootCauseInstanceOf(SafeUnknownHostException.class);
        assertThat(retries.getCount()).isEqualTo(maxRetries);
    }

    @Test
    void client_response_timer_includes_retries() throws ExecutionException, InterruptedException {
        String channelName = "my-channel";
        int maxRetries = 2;
        int sleepPerAttemptMillis = 300;

        TaggedMetricRegistry metrics = new DefaultTaggedMetricRegistry();
        DialogueClientMetrics dialogueClientMetrics = DialogueClientMetrics.of(metrics);
        Meter retries = dialogueClientMetrics
                .requestRetry()
                .channelName(channelName)
                .reason("SafeIoException")
                .build();

        ClientMetrics clientMetrics = ClientMetrics.of(metrics);
        Timer responseTimer = clientMetrics
                .response()
                .channelName(channelName)
                .serviceName(endpoint.serviceName())
                .endpoint(endpoint.endpointName())
                .status("success")
                .build();

        AtomicInteger channelInteractions = new AtomicInteger();
        channel = DialogueChannel.builder()
                .channelName(channelName)
                .clientConfiguration(ClientConfiguration.builder()
                        .from(stubConfig)
                        .taggedMetricRegistry(metrics)
                        .maxNumRetries(maxRetries)
                        .backoffSlotSize(Duration.ZERO)
                        .build())
                .factory(_args -> (_endpoint, _currentRequest) -> {
                    int interactions = channelInteractions.incrementAndGet();
                    if (interactions > maxRetries) {
                        return Futures.immediateFuture(new TestResponse()
                                .code(204)
                                .withHeader("Interactions", Integer.toString(interactions)));
                    }
                    return Futures.submit(
                            () -> {
                                Thread.sleep(sleepPerAttemptMillis);
                                throw new SafeIoException("FAILED");
                            },
                            Executors.newSingleThreadExecutor());
                })
                .build();

        ListenableFuture<Response> future =
                channel.execute(endpoint, Request.builder().build());
        assertThat(future.get()).isInstanceOf(TestResponse.class);
        assertThat(future.get().getFirstHeader("Interactions")).hasValue(String.valueOf(maxRetries + 1));

        // The request is retried twice, and thus the timer should include the time taken for all attempts.
        assertThat(retries.getCount()).isEqualTo(maxRetries);
        assertThat(responseTimer.getCount()).isEqualTo(1);
        assertThat(responseTimer.getSnapshot().get95thPercentile())
                .isCloseTo(((double) sleepPerAttemptMillis) * maxRetries * 1_000_000, Percentage.withPercentage(20.0));
    }

    @Test
    void client_response_timer_includes_queued_time() throws ExecutionException, InterruptedException {
        String channelName = "my-channel";
        int sleepPerAttemptMillis = 300;

        TaggedMetricRegistry metrics = new DefaultTaggedMetricRegistry();
        DialogueClientMetrics dialogueClientMetrics = DialogueClientMetrics.of(metrics);
        Timer queuedTime = dialogueClientMetrics.requestQueuedTime(channelName);

        ClientMetrics clientMetrics = ClientMetrics.of(metrics);
        Timer responseTimer = clientMetrics
                .response()
                .channelName(channelName)
                .serviceName(endpoint.serviceName())
                .endpoint(endpoint.endpointName())
                .status("success")
                .build();
        AtomicInteger channelInteractions = new AtomicInteger();
        channel = DialogueChannel.builder()
                .channelName(channelName)
                .clientConfiguration(ClientConfiguration.builder()
                        .from(stubConfig)
                        .taggedMetricRegistry(metrics)
                        .build())
                .factory(_args -> (_endpoint, _currentRequest) -> {
                    int interactions = channelInteractions.incrementAndGet();
                    return Futures.submit(
                            () -> {
                                Thread.sleep(sleepPerAttemptMillis);
                                return new TestResponse()
                                        .code(204)
                                        .withHeader("Interactions", Integer.toString(interactions));
                            },
                            Executors.newSingleThreadExecutor());
                })
                .build();

        // Fill the concurrency limiter
        int initialConcurrencyLimit = 20;
        for (int i = 0; i < initialConcurrencyLimit; i++) {
            ListenableFuture<Response> running = channel.execute(endpoint, request);
            assertThat(running).isNotDone();
        }

        ListenableFuture<Response> futureQueued = channel.execute(endpoint, request);

        assertThat(futureQueued.get()).isInstanceOf(TestResponse.class);
        assertThat(futureQueued.get().getFirstHeader("Interactions")).hasValue("21");

        // One request will have been queued, for roughly the time it takes to respond
        assertThat(queuedTime.getCount()).isEqualTo(1);
        assertThat(queuedTime.getSnapshot().get95thPercentile())
                .isCloseTo((double) sleepPerAttemptMillis * 1_000_000, Percentage.withPercentage(20.0));

        // We'll however see the response timer include the queued time, and account for twice the response time
        assertThat(responseTimer.getCount()).isEqualTo(21);
        assertThat(responseTimer.getSnapshot().get99thPercentile())
                .isCloseTo(((double) sleepPerAttemptMillis) * 2 * 1_000_000, Percentage.withPercentage(20.0));
    }

    @Test
    void test_cached_host_channel_state_retained_when_reloaded() throws Exception {
        Response unavailable = mock(Response.class);
        when(unavailable.code()).thenReturn(503);
        SettableFuture<Response> responseFuture = SettableFuture.create();
        responseFuture.set(unavailable);
        when(mockChannel.execute(any(), any())).thenReturn(responseFuture);

        SettableRefreshable<List<TargetUri>> targetUrisRefreshable = Refreshable.create(
                ImmutableList.of(TargetUri.of("http://localhost:9998"), TargetUri.of("http://localhost:9999")));

        TaggedMetricRegistry metrics = new DefaultTaggedMetricRegistry();
        channel = DialogueChannel.builder()
                .channelName("my-channel")
                .clientConfiguration(ClientConfiguration.builder()
                        .from(stubConfig)
                        .uris(ImmutableList.of("http://localhost:9998", "http://localhost:9999"))
                        .taggedMetricRegistry(metrics)
                        .maxNumRetries(1)
                        .backoffSlotSize(Duration.ZERO)
                        .build())
                .factory(_args -> mockChannel)
                .uris(targetUrisRefreshable)
                .maxQueueSize(1)
                .build();

        // force a bunch of failed requests to drive down the concurrency limit
        for (int i = 0; i < 20; ++i) {
            ListenableFuture<Response> future = channel.execute(endpoint, request);
            assertThat(future.get().code()).isEqualTo(503);
        }

        // AIMD should have shrunk the window to 1 concurrent request now
        // simulate a DNS change to force channel re-creation, which should re-use the existing AIMD state
        targetUrisRefreshable.update(ImmutableList.of(TargetUri.of("http://localhost:9998")));

        when(mockChannel.execute(any(), any())).thenReturn(SettableFuture.create());

        // First request should start executing
        ListenableFuture<Response> started = channel.execute(endpoint, request);
        assertThat(started).isNotDone();

        // Next request should queue
        ListenableFuture<Response> queued = channel.execute(endpoint, request);
        assertThat(queued).isNotDone();

        // Next request should be rejected as the queue is full, and concurrency limits have dropped too low,
        // even after the channel was reloaded
        ListenableFuture<Response> rejected = channel.execute(endpoint, request);
        assertThat(rejected).isDone();
        assertThatThrownBy(rejected::get)
                .hasRootCauseExactlyInstanceOf(SafeRuntimeException.class)
                .hasMessageContaining("queue is full");
    }

    @Test
    void nice_tostring() {
        DialogueChannelFactory factory = _args -> mockChannel;
        channel = DialogueChannel.builder()
                .channelName("my-channel")
                .clientConfiguration(stubConfig)
                .factory(factory)
                .build();
        DialogueChannel channel2 = DialogueChannel.builder()
                .channelName("my-channel")
                .clientConfiguration(stubConfig)
                .factory(factory)
                .build();
        System.out.println(channel);
        assertThat(channel.toString())
                .describedAs("It's important we can differentiate two instances built from the same config!")
                .isNotEqualTo(channel2.toString());
    }

    @ParameterizedTest
    @EnumSource(NodeSelectionStrategy.class)
    public void test_can_request_sticky_token_with_single_uri(NodeSelectionStrategy nodeSelectionStrategy)
            throws ExecutionException {
        test_can_use_sticky_attachments_impl(nodeSelectionStrategy, ImmutableList.of("http://localhost"));
    }

    @ParameterizedTest
    @EnumSource(NodeSelectionStrategy.class)
    public void test_can_request_sticky_token_with_many_uris(NodeSelectionStrategy nodeSelectionStrategy)
            throws ExecutionException {
        test_can_use_sticky_attachments_impl(
                nodeSelectionStrategy,
                ImmutableList.of("http://localhost", "http" + "://localhost2", "http" + "://localhost3"));
    }

    private void test_can_use_sticky_attachments_impl(
            NodeSelectionStrategy nodeSelectionStrategy, ImmutableList<String> uris) throws ExecutionException {
        String uriHeader = "uri";
        DialogueChannelFactory factory = args -> {
            mockChannel = Mockito.mock(Channel.class);
            lenient().when(mockChannel.execute(eq(endpoint), any())).thenAnswer((Answer<ListenableFuture<Response>>)
                    _invocation ->
                            Futures.immediateFuture(TestResponse.withBody(null).withHeader(uriHeader, args.uri())));
            return mockChannel;
        };
        channel = DialogueChannel.builder()
                .channelName("my-channel")
                .clientConfiguration(ClientConfiguration.builder()
                        .uris(uris)
                        .from(stubConfig)
                        .nodeSelectionStrategy(nodeSelectionStrategy)
                        .build())
                .factory(factory)
                .random(new Random(1L))
                .build();

        request = createRequestWithAddExecutedOnAttachment();
        response = Futures.getDone(channel.execute(endpoint, request));
        String expectedUri = response.getFirstHeader(uriHeader).get();

        Consumer<Request> stickyTarget = StickyAttachments.copyStickyTarget(response);

        request = Request.builder().build();
        stickyTarget.accept(request);
        response = Futures.getDone(channel.execute(endpoint, request));
        assertThat(response.getFirstHeader(uriHeader)).hasValue(expectedUri);
    }

    private Request createRequestWithAddExecutedOnAttachment() {
        Request newRequest = Request.builder().build();
        StickyAttachments.requestStickyToken(newRequest);
        return newRequest;
    }

    @Test
    @TestTracing(snapshot = true)
    public void traces_on_retries() throws Exception {
        when(response.code()).thenReturn(429);
        try (Response response = channel.execute(endpoint, request).get()) {
            assertThat(response.code()).isEqualTo(429);
        }
    }

    @Test
    @TestTracing(snapshot = true)
    public void traces_on_success() throws Exception {
        when(response.code()).thenReturn(200);
        try (Response response = channel.execute(endpoint, request).get()) {
            assertThat(response.code()).isEqualTo(200);
        }
    }

    @Test
    public void test_request_gzip_by_default() {
        channel = DialogueChannel.builder()
                .channelName("my-channel")
                .clientConfiguration(stubConfig)
                .factory(_args -> (_endpoint, req) -> {
                    // Reflect request headers to the response for easy verification
                    when(response.headers()).thenReturn(req.headerParams());
                    return Futures.immediateFuture(response);
                })
                .build();
        ListenableFuture<Response> future = channel.execute(endpoint, request);
        ListMultimap<String, String> reflectedRequestHeaders =
                Futures.getUnchecked(future).headers();
        String acceptEncoding = Iterables.getOnlyElement(reflectedRequestHeaders.get("Accept-Encoding"));
        assertThat(acceptEncoding).isEqualTo("gzip");
    }

    @Test
    public void test_accepts_identity_with_range() {
        channel = DialogueChannel.builder()
                .channelName("my-channel")
                .clientConfiguration(stubConfig)
                .factory(_args -> (_endpoint, req) -> {
                    // Reflect request headers to the response for easy verification
                    when(response.headers()).thenReturn(req.headerParams());
                    return Futures.immediateFuture(response);
                })
                .build();
        ListenableFuture<Response> future = channel.execute(
                endpoint,
                Request.builder().putHeaderParams("Range", "bytes 1-3").build());
        ListMultimap<String, String> reflectedRequestHeaders =
                Futures.getUnchecked(future).headers();
        String acceptEncoding = Iterables.getOnlyElement(reflectedRequestHeaders.get("Accept-Encoding"));
        assertThat(acceptEncoding).isEqualTo("identity");
        String requestRange = Iterables.getOnlyElement(reflectedRequestHeaders.get("Range"));
        assertThat(requestRange).isEqualTo("bytes 1-3");
    }

    @Test
    public void test_allows_custom_accept_with_range_request() {
        channel = DialogueChannel.builder()
                .channelName("my-channel")
                .clientConfiguration(stubConfig)
                .factory(_args -> (_endpoint, req) -> {
                    // Reflect request headers to the response for easy verification
                    when(response.headers()).thenReturn(req.headerParams());
                    return Futures.immediateFuture(response);
                })
                .build();
        ListenableFuture<Response> future = channel.execute(
                endpoint,
                Request.builder()
                        .putHeaderParams("Range", "bytes 1-3")
                        .putHeaderParams("Accept-Encoding", "foo")
                        .build());
        ListMultimap<String, String> reflectedRequestHeaders =
                Futures.getUnchecked(future).headers();
        String acceptEncoding = Iterables.getOnlyElement(reflectedRequestHeaders.get("Accept-Encoding"));
        assertThat(acceptEncoding).isEqualTo("foo");
        String requestRange = Iterables.getOnlyElement(reflectedRequestHeaders.get("Range"));
        assertThat(requestRange).isEqualTo("bytes 1-3");
    }

    @Test
    public void negotiated_request_bodies_are_compressed() throws IOException {
        Endpoint compressed = new Endpoint() {
            @Override
            public HttpMethod httpMethod() {
                return HttpMethod.POST;
            }

            @Override
            public String serviceName() {
                return "service";
            }

            @Override
            public String endpointName() {
                return "endpoint";
            }

            @Override
            public String version() {
                return "1.2.3";
            }

            @Override
            public Set<String> tags() {
                return ImmutableSet.of("compress-request");
            }
        };
        List<Request> sent = new ArrayList<>();
        channel = DialogueChannel.builder()
                .channelName("my-channel")
                .clientConfiguration(stubConfig)
                .factory(_args -> (_endpoint, req) -> {
                    sent.add(req);
                    return Futures.immediateFuture(
                            new TestResponse().withHeader("Accept", "application/json, application/x-jackson-smile"));
                })
                .build();
        EndpointChannel endpointChannel = channel.endpoint(compressed);
        Futures.getUnchecked(endpointChannel.execute(
                Request.builder().body(new NegotiableBody("application/json")).build()));
        Futures.getUnchecked(endpointChannel.execute(
                Request.builder().body(new NegotiableBody("application/json")).build()));

        assertThat(sent).hasSize(2);
        Request negotiated = sent.get(1);
        assertThat(negotiated.headerParams().get("Content-Encoding")).containsExactly("gzip");
        RequestBody body = negotiated.body().orElseThrow();
        assertThat(body.contentType()).isEqualTo("application/x-jackson-smile");
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        body.writeTo(bytes);
        try (InputStream decompressed = new GZIPInputStream(new ByteArrayInputStream(bytes.toByteArray()))) {
            assertThat(decompressed.readAllBytes())
                    .asString(StandardCharsets.UTF_8)
                    .isEqualTo("application/x-jackson-smile");
        }
    }

    @Test
    void expired_deadline_prevents_json_resend_after_415() throws Exception {
        assertSmileFailureDoesNotOutliveDeadline(
                new NegotiableBody("application/json"),
                (_smileRequest, smileResponse) -> smileResponse.set(new TestResponse().code(415)));
    }

    @Test
    void expired_deadline_prevents_json_resend_after_unencodable_smile() throws Exception {
        assertSmileFailureDoesNotOutliveDeadline(
                new UnencodableSmileBody("application/json", new AtomicBoolean()), (smileRequest, smileResponse) -> {
                    try {
                        smileRequest.body().orElseThrow().writeTo(OutputStream.nullOutputStream());
                        smileResponse.set(new TestResponse().code(200));
                    } catch (IOException | RuntimeException e) {
                        smileResponse.setException(e);
                    }
                });
    }

    private void assertSmileFailureDoesNotOutliveDeadline(
            RequestBody body, BiConsumer<Request, SettableFuture<Response>> smileTransport) throws Exception {
        String json = "application/json";
        String smile = "application/x-jackson-smile";
        List<String> attempts = new CopyOnWriteArrayList<>();
        List<Request> smileRequests = new CopyOnWriteArrayList<>();
        SettableFuture<Response> rejection = SettableFuture.create();
        channel = DialogueChannel.builder()
                .channelName("my-channel")
                .clientConfiguration(ClientConfiguration.builder()
                        .from(stubConfig)
                        .maxNumRetries(0)
                        .build())
                .deadlineEnforcement(Optional.of(true))
                .factory(_args -> (_endpoint, req) -> {
                    String type = req.body().orElseThrow().contentType();
                    attempts.add(type);
                    if (smile.equals(type)) {
                        smileRequests.add(req);
                        return rejection;
                    }
                    return Futures.immediateFuture(new TestResponse().code(200).withHeader("Accept", smile));
                })
                .build();
        Request post = Request.builder().body(body).build();
        Futures.getUnchecked(channel.execute(endpoint, post));
        try (CloseableTracer ignored = CloseableTracer.startSpan("test")) {
            Request inbound =
                    Request.builder().putHeaderParams("Expect-Within", "0.25").build();
            Deadlines.parseFromRequest(
                    Optional.empty(),
                    inbound,
                    (req, name) -> req.headerParams().get(name).stream().findFirst(),
                    Deadlines.Enforcement.ENFORCE);
            ListenableFuture<Response> result = channel.execute(endpoint, post);
            assertThat(attempts).containsExactly(json, smile);
            Thread.sleep(500);
            // Transports can complete responses on threads without the caller's trace, which carries the deadline.
            Thread transport = new Thread(() -> smileTransport.accept(smileRequests.get(0), rejection));
            transport.start();
            transport.join();
            assertThatThrownBy(result::get).hasCauseInstanceOf(DeadlineExpiredException.class);
            assertThat(attempts).containsExactly(json, smile);
        }
    }

    @Test
    public void smile_rejection_survives_dns_changes_but_advertisements_do_not() throws IOException {
        String uri = "http://example.com/api";
        TargetUri first = TargetUri.of(uri, InetAddress.getByName("192.0.2.1"));
        TargetUri second = TargetUri.of(uri, InetAddress.getByName("192.0.2.2"));
        SettableRefreshable<List<TargetUri>> targets = Refreshable.create(ImmutableList.of(first));
        List<String> sent = new ArrayList<>();
        String json = "application/json";
        String smile = "application/x-jackson-smile";
        channel = DialogueChannel.builder()
                .channelName("my-channel")
                .clientConfiguration(ClientConfiguration.builder()
                        .from(stubConfig)
                        .uris(ImmutableList.of(uri))
                        .build())
                .uris(targets)
                .factory(_args -> (_endpoint, req) -> {
                    String type = req.body().orElseThrow().contentType();
                    sent.add(type);
                    return Futures.immediateFuture(new TestResponse()
                            .code(smile.equals(type) ? 415 : 200)
                            .withHeader("Accept", smile));
                })
                .build();
        Request post = Request.builder().body(new NegotiableBody(json)).build();
        Futures.getUnchecked(channel.execute(endpoint, post));
        targets.update(ImmutableList.of(second));
        Futures.getUnchecked(channel.execute(endpoint, post));
        Futures.getUnchecked(channel.execute(endpoint, post));
        assertThat(sent).containsExactly(json, json, smile, json);

        targets.update(ImmutableList.of(first));
        Futures.getUnchecked(channel.execute(endpoint, post));
        Futures.getUnchecked(channel.execute(endpoint, post));
        assertThat(sent).containsExactly(json, json, smile, json, json, json);
    }

    @Test
    public void negotiation_is_learned_per_host_and_through_direct_execute() {
        Map<String, List<String>> sentContentTypes = new ConcurrentHashMap<>();
        channel = DialogueChannel.builder()
                .channelName("my-channel")
                .clientConfiguration(ClientConfiguration.builder()
                        .from(stubConfig)
                        .uris(ImmutableList.of("http://advertising", "http://json-only"))
                        .build())
                .factory(args -> (_endpoint, req) -> {
                    String host = args.uri().substring("http://".length());
                    sentContentTypes
                            .computeIfAbsent(host, _host -> new CopyOnWriteArrayList<>())
                            .add(req.body().orElseThrow().contentType());
                    TestResponse result = new TestResponse();
                    return Futures.immediateFuture(
                            host.equals("advertising")
                                    ? result.withHeader("Accept", "application/json, application/x-jackson-smile")
                                    : result);
                })
                .build();
        for (int i = 0;
                i < 100
                        && (sentContentTypes
                                                .getOrDefault("advertising", List.of())
                                                .size()
                                        < 3
                                || sentContentTypes
                                                .getOrDefault("json-only", List.of())
                                                .size()
                                        < 3);
                i++) {
            Futures.getUnchecked(channel.execute(
                    endpoint,
                    Request.builder()
                            .body(new NegotiableBody("application/json"))
                            .build()));
        }
        assertThat(sentContentTypes.get("advertising"))
                .hasSizeGreaterThanOrEqualTo(3)
                .startsWith("application/json")
                .containsOnlyOnce("application/json");
        assertThat(sentContentTypes.get("json-only"))
                .hasSizeGreaterThanOrEqualTo(3)
                .containsOnly("application/json");
    }

    /** Writes its content type as the body. */
    private static final class NegotiableBody implements RequestBody {
        private static final ImmutableList<String> SUPPORTED =
                ImmutableList.of("application/x-jackson-smile", "application/json");
        private final String contentType;

        NegotiableBody(String contentType) {
            this.contentType = contentType;
        }

        @Override
        public void writeTo(OutputStream output) throws IOException {
            output.write(contentType.getBytes(StandardCharsets.UTF_8));
        }

        @Override
        public String contentType() {
            return contentType;
        }

        @Override
        public boolean repeatable() {
            return true;
        }

        @Override
        public List<String> supportedContentTypes() {
            return SUPPORTED;
        }

        @Override
        public Optional<RequestBody> withContentType(String value) {
            return SUPPORTED.contains(value) ? Optional.of(new NegotiableBody(value)) : Optional.empty();
        }

        @Override
        public void close() {}
    }

    /** Fails to write SMILE, after which it stops offering SMILE, as serializers do for values SMILE can't encode. */
    private static final class UnencodableSmileBody implements RequestBody {
        private final String contentType;
        private final AtomicBoolean smileFailed;

        UnencodableSmileBody(String contentType, AtomicBoolean smileFailed) {
            this.contentType = contentType;
            this.smileFailed = smileFailed;
        }

        @Override
        public void writeTo(OutputStream output) throws IOException {
            if (contentType.equals("application/x-jackson-smile")) {
                smileFailed.set(true);
                throw new IOException("Cannot encode as SMILE");
            }
            output.write(contentType.getBytes(StandardCharsets.UTF_8));
        }

        @Override
        public String contentType() {
            return contentType;
        }

        @Override
        public boolean repeatable() {
            return true;
        }

        @Override
        public List<String> supportedContentTypes() {
            return smileFailed.get() ? ImmutableList.of("application/json") : NegotiableBody.SUPPORTED;
        }

        @Override
        public Optional<RequestBody> withContentType(String value) {
            return supportedContentTypes().contains(value)
                    ? Optional.of(new UnencodableSmileBody(value, smileFailed))
                    : Optional.empty();
        }

        @Override
        public void close() {}
    }
}
