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
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.SettableFuture;
import com.palantir.callcontext.CallContextScope;
import com.palantir.callcontext.RetryContext;
import com.palantir.conjure.java.client.config.ClientConfiguration;
import com.palantir.dialogue.EndpointChannel;
import com.palantir.dialogue.Request;
import com.palantir.dialogue.RequestBody;
import com.palantir.dialogue.Response;
import com.palantir.dialogue.TestEndpoint;
import com.palantir.dialogue.TestResponse;
import com.palantir.dialogue.core.DialogueClientMetrics.RequestRetryDiagnosticRequests_Result;
import com.palantir.dialogue.core.DialogueClientMetrics.RequestRetryDiagnosticRetries_Result;
import com.palantir.logsafe.SafeArg;
import com.palantir.logsafe.SafeLoggable;
import com.palantir.tritium.metrics.registry.DefaultTaggedMetricRegistry;
import com.palantir.tritium.metrics.registry.TaggedMetricRegistry;
import java.io.IOException;
import java.io.OutputStream;
import java.net.SocketTimeoutException;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import org.jmock.lib.concurrent.DeterministicScheduler;
import org.junit.jupiter.api.Test;

final class RetryingChannelDiagnosticMetricsTest {
    private static final String CHANNEL_NAME = "diagnostic-channel";
    private static final Request REQUEST = Request.builder().build();

    private final EndpointChannel delegate = mock(EndpointChannel.class);
    private final TaggedMetricRegistry registry = new DefaultTaggedMetricRegistry();
    private final DeterministicScheduler scheduler = new DeterministicScheduler();

    @Test
    void records_all_retries_after_marker_only_when_logical_request_completes() {
        SettableFuture<Response> finalAttempt = SettableFuture.create();
        when(delegate.execute(REQUEST))
                .thenReturn(Futures.immediateFuture(exhaustedResponse(503)))
                .thenReturn(Futures.immediateFuture(new TestResponse().code(503)))
                .thenReturn(Futures.immediateFailedFuture(new IOException("retryable failure")))
                .thenReturn(finalAttempt);
        EndpointChannel retryer = retryer(3, Duration.ZERO);

        ListenableFuture<Response> result = retryer.execute(REQUEST);

        verify(delegate, times(4)).execute(REQUEST);
        assertThat(result).isNotDone();
        assertDiagnosticMetrics(0, 0, 0, 0);

        TestResponse success = new TestResponse().code(204);
        finalAttempt.set(success);

        assertThat(result).succeedsWithin(Duration.ZERO).isSameAs(success);
        assertDiagnosticMetrics(3, 1, 0, 0);
        assertThat(Responses.hasRetriesExhaustedHeader(success)).isFalse();

        // A new logical call does not inherit the preceding call's diagnostic state.
        assertThat(retryer.execute(REQUEST)).succeedsWithin(Duration.ZERO).isSameAs(success);
        assertDiagnosticMetrics(3, 1, 0, 0);
    }

    @Test
    void repeated_exhaustion_markers_record_all_retries_until_max_retries() {
        TestResponse terminalResponse = exhaustedResponse(503);
        when(delegate.execute(REQUEST))
                .thenReturn(Futures.immediateFuture(exhaustedResponse(503)))
                .thenReturn(Futures.immediateFuture(exhaustedResponse(503)))
                .thenReturn(Futures.immediateFuture(exhaustedResponse(503)))
                .thenReturn(Futures.immediateFuture(terminalResponse));

        ListenableFuture<Response> result = retryer(3, Duration.ZERO).execute(REQUEST);

        assertThat(result).succeedsWithin(Duration.ZERO).isSameAs(terminalResponse);
        verify(delegate, times(4)).execute(REQUEST);
        assertDiagnosticMetrics(0, 0, 3, 1);
    }

    @Test
    void records_non_retryable_response_as_failure_without_propagating_historical_marker() {
        TestResponse terminalResponse = new TestResponse().code(400);
        when(delegate.execute(REQUEST))
                .thenReturn(Futures.immediateFuture(exhaustedResponse(503)))
                .thenReturn(Futures.immediateFuture(terminalResponse));

        ListenableFuture<Response> result = retryer(2, Duration.ZERO).execute(REQUEST);

        assertThat(result).succeedsWithin(Duration.ZERO).isSameAs(terminalResponse);
        verify(delegate, times(2)).execute(REQUEST);
        assertDiagnosticMetrics(0, 0, 1, 1);
        assertThat(Responses.hasRetriesExhaustedHeader(terminalResponse)).isFalse();
    }

    @Test
    void terminal_throwable_records_diagnostic_failure_and_preserves_original_exception() {
        IOException failure = new IOException("terminal failure");
        when(delegate.execute(REQUEST))
                .thenReturn(Futures.immediateFuture(exhaustedResponse(503)))
                .thenReturn(Futures.immediateFailedFuture(failure));

        ListenableFuture<Response> result = retryer(1, Duration.ZERO).execute(REQUEST);

        assertThat(result)
                .failsWithin(Duration.ZERO)
                .withThrowableThat()
                .havingCause()
                .isSameAs(failure);
        assertThat(failure.getSuppressed())
                .singleElement()
                .isInstanceOfSatisfying(
                        SafeLoggable.class,
                        diagnostic -> assertThat(diagnostic.getArgs())
                                .containsExactly(SafeArg.of(Responses.RETRIES_EXHAUSTED, "true")));
        verify(delegate, times(2)).execute(REQUEST);
        assertDiagnosticMetrics(0, 0, 1, 1);
    }

    @Test
    void non_retryable_throwable_after_retry_budget_is_not_marked_exhausted() {
        SocketTimeoutException failure = new SocketTimeoutException("read timed out");
        when(delegate.execute(REQUEST))
                .thenReturn(Futures.immediateFuture(exhaustedResponse(503)))
                .thenReturn(Futures.immediateFailedFuture(failure));

        assertThat(retryer(1, Duration.ZERO).execute(REQUEST))
                .failsWithin(Duration.ZERO)
                .withThrowableThat()
                .havingCause()
                .isSameAs(failure);

        verify(delegate, times(2)).execute(REQUEST);
        assertThat(failure.getSuppressed()).isEmpty();
        assertDiagnosticMetrics(0, 0, 1, 1);
    }

    @Test
    void retries_without_incoming_marker_do_not_record_diagnostics_even_when_exhausted() {
        TestResponse terminalResponse = new TestResponse().code(503);
        when(delegate.execute(REQUEST))
                .thenReturn(Futures.immediateFuture(new TestResponse().code(503)))
                .thenReturn(Futures.immediateFuture(terminalResponse));

        ListenableFuture<Response> result = retryer(1, Duration.ZERO).execute(REQUEST);

        assertThat(result).succeedsWithin(Duration.ZERO).satisfies(response -> {
            assertThat(response.code()).isEqualTo(503);
            assertThat(Responses.hasRetriesExhaustedHeader(response)).isTrue();
            assertThat(response.attachments()).isSameAs(terminalResponse.attachments());
        });
        verify(delegate, times(2)).execute(REQUEST);
        assertThat(Responses.hasRetriesExhaustedHeader(terminalResponse)).isFalse();
        assertDiagnosticMetrics(0, 0, 0, 0);
    }

    @Test
    void marker_without_subsequent_retry_does_not_record_diagnostics() {
        TestResponse terminalResponse = exhaustedResponse(400);
        when(delegate.execute(REQUEST)).thenReturn(Futures.immediateFuture(terminalResponse));

        ListenableFuture<Response> result = retryer(1, Duration.ZERO).execute(REQUEST);

        assertThat(result).succeedsWithin(Duration.ZERO).isSameAs(terminalResponse);
        verify(delegate).execute(REQUEST);
        assertDiagnosticMetrics(0, 0, 0, 0);
    }

    @Test
    void cancellation_before_first_retry_dispatch_counts_scheduled_retry() {
        when(delegate.execute(REQUEST)).thenReturn(Futures.immediateFuture(exhaustedResponse(503)));

        ListenableFuture<Response> result = retryer(1, Duration.ofSeconds(1)).execute(REQUEST);

        assertThat(result).isNotDone();
        assertDiagnosticMetrics(0, 0, 0, 0);
        assertThat(result.cancel(true)).isTrue();
        assertDiagnosticMetrics(0, 0, 1, 1);

        scheduler.tick(10, TimeUnit.SECONDS);

        verify(delegate).execute(REQUEST);
        assertDiagnosticMetrics(0, 0, 1, 1);
    }

    @Test
    void records_exhaustion_in_call_context_on_exhausted_response() {
        when(delegate.execute(REQUEST))
                .thenReturn(Futures.immediateFuture(new TestResponse().code(503)))
                .thenReturn(Futures.immediateFuture(new TestResponse().code(503)))
                .thenReturn(Futures.immediateFuture(new TestResponse().code(503)));

        RetryContext retryContext = RetryContext.create();
        try (CallContextScope ignored = retryContext.attach()) {
            assertThat(retryer(2, Duration.ZERO).execute(REQUEST)).succeedsWithin(Duration.ZERO);
        }

        assertThat(retryContext.isRetriesExhausted()).isTrue();
    }

    @Test
    void records_exhaustion_in_call_context_on_exhausted_throwable() {
        when(delegate.execute(REQUEST))
                .thenReturn(Futures.immediateFailedFuture(new IOException("attempt 1")))
                .thenReturn(Futures.immediateFailedFuture(new IOException("attempt 2")));

        RetryContext retryContext = RetryContext.create();
        try (CallContextScope ignored = retryContext.attach()) {
            assertThat(retryer(1, Duration.ZERO).execute(REQUEST)).failsWithin(Duration.ZERO);
        }

        assertThat(retryContext.isRetriesExhausted()).isTrue();
    }

    @Test
    void does_not_record_exhaustion_when_retry_recovers_after_exhausted_marker() {
        when(delegate.execute(REQUEST))
                .thenReturn(Futures.immediateFuture(exhaustedResponse(503)))
                .thenReturn(Futures.immediateFuture(new TestResponse().code(204)));

        RetryContext retryContext = RetryContext.create();
        try (CallContextScope ignored = retryContext.attach()) {
            assertThat(retryer(1, Duration.ZERO).execute(REQUEST)).succeedsWithin(Duration.ZERO);
        }

        assertThat(retryContext.isRetriesExhausted()).isFalse();
    }

    @Test
    void records_exhaustion_from_non_retryable_response_with_header() {
        when(delegate.execute(REQUEST)).thenReturn(Futures.immediateFuture(exhaustedResponse(400)));

        RetryContext retryContext = RetryContext.create();
        try (CallContextScope ignored = retryContext.attach()) {
            assertThat(retryer(1, Duration.ZERO).execute(REQUEST)).succeedsWithin(Duration.ZERO);
        }

        assertThat(retryContext.isRetriesExhausted()).isTrue();
    }

    @Test
    void non_repeatable_request_records_exhaustion_only_when_response_carries_header() {
        Request nonRepeatable = Request.builder().body(nonRepeatableBody()).build();
        when(delegate.execute(any()))
                .thenAnswer(invocation -> {
                    Request req = invocation.getArgument(0);
                    req.body().orElseThrow().writeTo(OutputStream.nullOutputStream());
                    return Futures.immediateFuture(new TestResponse().code(503));
                })
                .thenAnswer(invocation -> {
                    Request req = invocation.getArgument(0);
                    req.body().orElseThrow().writeTo(OutputStream.nullOutputStream());
                    return Futures.immediateFuture(exhaustedResponse(503));
                });

        RetryContext withoutHeader = RetryContext.create();
        try (CallContextScope ignored = withoutHeader.attach()) {
            assertThat(retryer(1, Duration.ZERO).execute(nonRepeatable)).succeedsWithin(Duration.ZERO);
        }
        assertThat(withoutHeader.isRetriesExhausted()).isFalse();

        RetryContext withHeader = RetryContext.create();
        try (CallContextScope ignored = withHeader.attach()) {
            assertThat(retryer(1, Duration.ZERO).execute(nonRepeatable)).succeedsWithin(Duration.ZERO);
        }
        assertThat(withHeader.isRetriesExhausted()).isTrue();
    }

    @Test
    void records_exhaustion_when_retry_completes_after_caller_scope_closes() {
        when(delegate.execute(REQUEST))
                .thenReturn(Futures.immediateFuture(new TestResponse().code(503)))
                .thenReturn(Futures.immediateFuture(new TestResponse().code(503)));

        RetryContext retryContext = RetryContext.create();
        ListenableFuture<Response> result;
        try (CallContextScope ignored = retryContext.attach()) {
            result = retryer(1, Duration.ofSeconds(1)).execute(REQUEST);
        }

        assertThat(result).isNotDone();
        scheduler.tick(10, TimeUnit.SECONDS);

        assertThat(result).succeedsWithin(Duration.ZERO);
        assertThat(retryContext.isRetriesExhausted()).isTrue();
    }

    private static RequestBody nonRepeatableBody() {
        return new RequestBody() {
            @Override
            public void writeTo(OutputStream _output) {}

            @Override
            public String contentType() {
                return "application/octet-stream";
            }

            @Override
            public boolean repeatable() {
                return false;
            }

            @Override
            public void close() {}
        };
    }

    private EndpointChannel retryer(int maxRetries, Duration backoffSlotSize) {
        return new RetryingChannel(
                delegate,
                TestEndpoint.GET,
                CHANNEL_NAME,
                registry,
                maxRetries,
                backoffSlotSize,
                ClientConfiguration.ServerQoS.AUTOMATIC_RETRY,
                ClientConfiguration.RetryOnTimeout.DISABLED,
                scheduler,
                () -> 1.0);
    }

    private static TestResponse exhaustedResponse(int statusCode) {
        return new TestResponse().code(statusCode).withHeader(Responses.RETRIES_EXHAUSTED, "true");
    }

    private void assertDiagnosticMetrics(
            long successRetries, long successRequests, long failureRetries, long failureRequests) {
        DialogueClientMetrics metrics = DialogueClientMetrics.of(registry);
        assertThat(metrics.requestRetryDiagnosticRetries()
                        .channelName(CHANNEL_NAME)
                        .result(RequestRetryDiagnosticRetries_Result.SUCCESS)
                        .build()
                        .getCount())
                .as("successful diagnostic retries")
                .isEqualTo(successRetries);
        assertThat(metrics.requestRetryDiagnosticRequests()
                        .channelName(CHANNEL_NAME)
                        .result(RequestRetryDiagnosticRequests_Result.SUCCESS)
                        .build()
                        .getCount())
                .as("successful diagnostic requests")
                .isEqualTo(successRequests);
        assertThat(metrics.requestRetryDiagnosticRetries()
                        .channelName(CHANNEL_NAME)
                        .result(RequestRetryDiagnosticRetries_Result.FAILURE)
                        .build()
                        .getCount())
                .as("failed diagnostic retries")
                .isEqualTo(failureRetries);
        assertThat(metrics.requestRetryDiagnosticRequests()
                        .channelName(CHANNEL_NAME)
                        .result(RequestRetryDiagnosticRequests_Result.FAILURE)
                        .build()
                        .getCount())
                .as("failed diagnostic requests")
                .isEqualTo(failureRequests);
    }
}
