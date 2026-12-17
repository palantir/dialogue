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

import com.codahale.metrics.Counter;
import com.codahale.metrics.Histogram;
import com.codahale.metrics.Meter;
import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.Suppliers;
import com.google.common.util.concurrent.FutureCallback;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.ListeningScheduledExecutorService;
import com.google.common.util.concurrent.MoreExecutors;
import com.google.common.util.concurrent.SettableFuture;
import com.google.common.util.concurrent.ThreadFactoryBuilder;
import com.palantir.callcontext.RetryContext;
import com.palantir.conjure.java.client.config.ClientConfiguration;
import com.palantir.dialogue.Endpoint;
import com.palantir.dialogue.EndpointChannel;
import com.palantir.dialogue.HttpMethod;
import com.palantir.dialogue.Request;
import com.palantir.dialogue.RequestBody;
import com.palantir.dialogue.Response;
import com.palantir.dialogue.core.DialogueClientMetrics.RequestRetryCount_Result;
import com.palantir.dialogue.core.DialogueClientMetrics.RequestRetryDiagnosticRequests_Result;
import com.palantir.dialogue.core.DialogueClientMetrics.RequestRetryDiagnosticRetries_Result;
import com.palantir.dialogue.futures.DialogueFutures;
import com.palantir.logsafe.SafeArg;
import com.palantir.logsafe.exceptions.SafeRuntimeException;
import com.palantir.logsafe.logger.SafeLogger;
import com.palantir.logsafe.logger.SafeLoggerFactory;
import com.palantir.tracing.DetachedSpan;
import com.palantir.tracing.TagTranslator;
import com.palantir.tracing.Tracers;
import com.palantir.tritium.metrics.MetricRegistries;
import com.palantir.tritium.metrics.registry.SharedTaggedMetricRegistries;
import com.palantir.tritium.metrics.registry.TaggedMetricRegistry;
import java.io.IOException;
import java.io.OutputStream;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.time.Duration;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.function.BiFunction;
import java.util.function.DoubleSupplier;
import java.util.function.Function;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;

/** Retries failed requests by scheduling them onto a ScheduledExecutorService after an exponential backoff. */
final class RetryingChannel implements EndpointChannel {

    private static final SafeLogger log = SafeLoggerFactory.get(RetryingChannel.class);
    private static final String SCHEDULER_NAME = "dialogue-RetryingChannel-scheduler";

    /*
     * Shared single thread executor is reused between all retrying channels. If it becomes oversaturated
     * we may wait longer than expected before resuming requests, but this is an
     * edge case where services are already operating in a degraded state and we should not
     * spam servers.
     */
    @SuppressWarnings("deprecation") // Singleton registry for a singleton executor
    static final Supplier<ScheduledExecutorService> sharedScheduler =
            Suppliers.memoize(() -> DialogueExecutors.newSharedSingleThreadScheduler(MetricRegistries.instrument(
                    SharedTaggedMetricRegistries.getSingleton(),
                    new ThreadFactoryBuilder()
                            .setNameFormat(SCHEDULER_NAME + "-%d")
                            .setDaemon(true)
                            .build(),
                    SCHEDULER_NAME)));

    @SuppressWarnings("UnnecessaryLambda") // no allocations
    private static final BiFunction<Endpoint, Response, Throwable> qosThrowable = (_endpoint, response) ->
            new SafeRuntimeException("Received retryable response", SafeArg.of("status", response.code()));

    @SuppressWarnings("UnnecessaryLambda") // no allocations
    private static final BiFunction<Endpoint, Response, Throwable> serverErrorThrowable =
            (endpoint, response) -> new SafeRuntimeException(
                    "Received server error, but http method is safe to retry",
                    SafeArg.of("status", response.code()),
                    SafeArg.of("method", endpoint.httpMethod()));

    private final ListeningScheduledExecutorService scheduler;
    private final EndpointChannel delegate;
    private final Endpoint endpoint;
    private final String channelName;
    private final int maxRetries;
    private final ClientConfiguration.ServerQoS serverQoS;
    private final ClientConfiguration.RetryOnTimeout retryOnTimeout;
    private final Duration backoffSlotSize;
    private final DoubleSupplier jitter;
    private final Supplier<Meter> retryDueToServerError;
    private final Supplier<Meter> retryDueToQosResponse;
    private final Function<Throwable, Meter> retryDueToThrowable;
    private final Supplier<Histogram> retryCountSuccessHistogram;
    private final Supplier<Histogram> retryCountFailureHistogram;
    private final Supplier<Histogram> retryCountNonRetryableHistogram;
    private final Supplier<Counter> exhaustedDueToServerError;
    private final Supplier<Counter> exhaustedDueToQosResponse;
    private final Function<Throwable, Counter> exhaustedDueToThrowable;
    private final Supplier<Meter> diagnosticRetriesSuccess;
    private final Supplier<Meter> diagnosticRetriesFailure;
    private final Supplier<Meter> diagnosticRequestsSuccess;
    private final Supplier<Meter> diagnosticRequestsFailure;

    static EndpointChannel create(Config cf, EndpointChannel channel, Endpoint endpoint) {
        ClientConfiguration clientConf = cf.clientConf();
        if (clientConf.maxNumRetries() == 0) {
            return new RetryContextObserverChannel(channel);
        }

        return new RetryingChannel(
                channel,
                endpoint,
                cf.channelName(),
                clientConf.taggedMetricRegistry(),
                clientConf.maxNumRetries(),
                clientConf.backoffSlotSize(),
                clientConf.serverQoS(),
                clientConf.retryOnTimeout(),
                cf.scheduler(),
                cf.random()::nextDouble);
    }

    @VisibleForTesting
    RetryingChannel(
            TaggedMetricRegistry metrics,
            EndpointChannel delegate,
            Endpoint endpoint,
            String channelName,
            int maxRetries,
            Duration backoffSlotSize,
            ClientConfiguration.ServerQoS serverQoS,
            ClientConfiguration.RetryOnTimeout retryOnTimeout) {
        this(
                delegate,
                endpoint,
                channelName,
                metrics,
                maxRetries,
                backoffSlotSize,
                serverQoS,
                retryOnTimeout,
                sharedScheduler.get(),
                () -> ThreadLocalRandom.current().nextDouble());
    }

    @VisibleForTesting
    RetryingChannel(
            EndpointChannel delegate,
            Endpoint endpoint,
            String channelName,
            TaggedMetricRegistry metrics,
            int maxRetries,
            Duration backoffSlotSize,
            ClientConfiguration.ServerQoS serverQoS,
            ClientConfiguration.RetryOnTimeout retryOnTimeout,
            ScheduledExecutorService scheduler,
            DoubleSupplier jitter) {
        this.delegate = delegate;
        this.endpoint = endpoint;
        this.channelName = channelName;
        this.maxRetries = maxRetries;
        this.backoffSlotSize = backoffSlotSize;
        this.serverQoS = serverQoS;
        this.retryOnTimeout = retryOnTimeout;
        this.scheduler = instrument(scheduler, metrics);
        this.jitter = jitter;
        DialogueClientMetrics dialogueClientMetrics = DialogueClientMetrics.of(metrics);
        this.retryDueToServerError = Suppliers.memoize(() -> dialogueClientMetrics
                .requestRetry()
                .channelName(channelName)
                .reason("serverError")
                .build());
        this.retryDueToQosResponse = Suppliers.memoize(() -> dialogueClientMetrics
                .requestRetry()
                .channelName(channelName)
                .reason("qosResponse")
                .build());
        this.retryDueToThrowable = throwable -> dialogueClientMetrics
                .requestRetry()
                .channelName(channelName)
                .reason(throwable.getClass().getSimpleName())
                .build();
        this.retryCountSuccessHistogram = Suppliers.memoize(() -> dialogueClientMetrics
                .requestRetryCount()
                .channelName(channelName)
                .result(RequestRetryCount_Result.SUCCESS)
                .build());
        this.retryCountFailureHistogram = Suppliers.memoize(() -> dialogueClientMetrics
                .requestRetryCount()
                .channelName(channelName)
                .result(RequestRetryCount_Result.FAILURE)
                .build());
        this.retryCountNonRetryableHistogram = Suppliers.memoize(() -> dialogueClientMetrics
                .requestRetryCount()
                .channelName(channelName)
                .result(RequestRetryCount_Result.NON_RETRYABLE)
                .build());
        this.exhaustedDueToServerError = Suppliers.memoize(() -> dialogueClientMetrics
                .requestRetryExhausted()
                .channelName(channelName)
                .reason("serverError")
                .build());
        this.exhaustedDueToQosResponse = Suppliers.memoize(() -> dialogueClientMetrics
                .requestRetryExhausted()
                .channelName(channelName)
                .reason("qosResponse")
                .build());
        this.exhaustedDueToThrowable = throwable -> dialogueClientMetrics
                .requestRetryExhausted()
                .channelName(channelName)
                .reason(throwable.getClass().getSimpleName())
                .build();
        this.diagnosticRetriesSuccess = Suppliers.memoize(() -> dialogueClientMetrics
                .requestRetryDiagnosticRetries()
                .channelName(channelName)
                .result(RequestRetryDiagnosticRetries_Result.SUCCESS)
                .build());
        this.diagnosticRetriesFailure = Suppliers.memoize(() -> dialogueClientMetrics
                .requestRetryDiagnosticRetries()
                .channelName(channelName)
                .result(RequestRetryDiagnosticRetries_Result.FAILURE)
                .build());
        this.diagnosticRequestsSuccess = Suppliers.memoize(() -> dialogueClientMetrics
                .requestRetryDiagnosticRequests()
                .channelName(channelName)
                .result(RequestRetryDiagnosticRequests_Result.SUCCESS)
                .build());
        this.diagnosticRequestsFailure = Suppliers.memoize(() -> dialogueClientMetrics
                .requestRetryDiagnosticRequests()
                .channelName(channelName)
                .result(RequestRetryDiagnosticRequests_Result.FAILURE)
                .build());
    }

    @Override
    public ListenableFuture<Response> execute(Request request) {
        Optional<SafeRuntimeException> debugStacktrace = log.isDebugEnabled()
                ? Optional.of(new SafeRuntimeException("Exception for stacktrace"))
                : Optional.empty();
        return new RetryingCallback(endpoint, request, debugStacktrace).execute();
    }

    @Override
    public String toString() {
        return "RetryingChannel{maxRetries=" + maxRetries + ", serverQoS=" + serverQoS + " delegate=" + delegate + '}';
    }

    private enum RetryingCallbackTranslator implements TagTranslator<RetryingCallback> {
        INSTANCE;

        @Override
        public <T> void translate(TagAdapter<T> sink, T target, RetryingCallback data) {
            sink.tag(target, "serviceName", data.endpoint.serviceName());
            sink.tag(target, "endpointName", data.endpoint.endpointName());
            sink.tag(target, "failures", Integer.toString(data.failures));
            sink.tag(target, "channel", data.channelName());
        }
    }

    private final class RetryingCallback {
        private final Endpoint endpoint;
        private final Request request;
        private final Optional<SafeRuntimeException> callsiteStacktrace;

        @Nullable
        private final RetryContext retryContext;

        private final DetachedSpan span = DetachedSpan.start("Dialogue-RetryingChannel");
        private int failures = 0;
        // Set once any attempt reports that retries were already exhausted at or below the server; later retries
        // are diagnostic.
        private boolean sawRetriesExhausted = false;
        private int diagnosticRetries = 0;

        private RetryingCallback(
                Endpoint endpoint, Request request, Optional<SafeRuntimeException> callsiteStacktrace) {
            this.endpoint = endpoint;
            this.request = trackNonRepeatableBodyConsumption(request);
            this.callsiteStacktrace = callsiteStacktrace;
            this.retryContext = RetryContext.current().orElse(null);
        }

        ListenableFuture<Response> execute() {
            ListenableFuture<Response> result = wrap(delegate.execute(request));
            DialogueFutures.addDirectCallback(result, new FutureCallback<>() {
                @Override
                public void onSuccess(@Nullable Response response) {
                    markDiagnosticMetrics(Responses.isSuccess(response));
                    if (failures > 0) {
                        span.complete(RetryingCallbackTranslator.INSTANCE, RetryingCallback.this);
                    }

                    if (requestCanBeRetried() && Responses.isSuccess(response)) {
                        retryCountSuccessHistogram.get().update(failures);
                    } else if (failures > maxRetries) {
                        // Means we got a retryable failure response, but retries were exhausted
                        retryCountFailureHistogram.get().update(failures);
                    } else {
                        retryCountNonRetryableHistogram.get().update(failures);
                    }
                }

                @Override
                public void onFailure(Throwable _throwable) {
                    markDiagnosticMetrics(false);
                    if (requestCanBeRetried()) {
                        retryCountFailureHistogram.get().update(failures);
                    }
                    if (failures > 0) {
                        span.complete(RetryingCallbackTranslator.INSTANCE, RetryingCallback.this);
                    }
                }
            });
            return result;
        }

        private void markDiagnosticMetrics(boolean success) {
            if (diagnosticRetries > 0) {
                (success ? diagnosticRetriesSuccess : diagnosticRetriesFailure)
                        .get()
                        .mark(diagnosticRetries);
                (success ? diagnosticRequestsSuccess : diagnosticRequestsFailure)
                        .get()
                        .mark();
            }
        }

        private boolean requestCanBeRetried() {
            // If the request body is empty, we can retry the request.
            if (request.body().isEmpty()) {
                return true;
            }

            RequestBody body = request.body().get();
            if (body instanceof ConsumptionTrackingRequestBody consumptionTrackingRequestBody) {
                return consumptionTrackingRequestBody.requestBodyCanBeRetried();
            }
            return body.repeatable();
        }

        private ListenableFuture<Response> wrap(ListenableFuture<Response> input) {
            ListenableFuture<Response> result = input;
            result = DialogueFutures.transformAsync(result, this::handleHttpResponse);
            result = DialogueFutures.catchingAllAsync(result, this::handleThrowable);
            return result;
        }

        private ListenableFuture<Response> handleHttpResponse(Response response) {
            boolean hasExhaustedHeader = Responses.hasRetriesExhaustedHeader(response);
            sawRetriesExhausted |= hasExhaustedHeader;
            boolean canRetryRequest = requestCanBeRetried();
            if (canRetryRequest && isRetryableQosStatus(response)) {
                return incrementFailuresAndMaybeRetry(
                        response, qosThrowable, retryDueToQosResponse.get(), exhaustedDueToQosResponse.get());
            }

            if (canRetryRequest && Responses.isInternalServerError(response) && safeToRetry(endpoint.httpMethod())) {
                return incrementFailuresAndMaybeRetry(
                        response, serverErrorThrowable, retryDueToServerError.get(), exhaustedDueToServerError.get());
            }

            if (hasExhaustedHeader && retryContext != null) {
                retryContext.recordRetriesExhausted();
            }
            return Futures.immediateFuture(response);
        }

        private ListenableFuture<Response> handleThrowable(Throwable clientSideThrowable) {
            boolean retryable = requestCanBeRetried() && shouldAttemptToRetry(clientSideThrowable);
            if (++failures <= maxRetries) {
                if (retryable) {
                    callsiteStacktrace.ifPresent(clientSideThrowable::addSuppressed);
                    Meter retryReason = retryDueToThrowable.apply(clientSideThrowable);
                    long backoffNanoseconds = failures <= 1 ? 0 : getBackoffNanoseconds();
                    infoLogRetry(backoffNanoseconds, OptionalInt.empty(), clientSideThrowable);
                    return scheduleRetry(retryReason, backoffNanoseconds);
                } else if (log.isDebugEnabled()) {
                    callsiteStacktrace.ifPresent(clientSideThrowable::addSuppressed);
                    if (log.isDebugEnabled()) {
                        log.debug(
                                "Not attempting to retry failure. channel: {}, service: {}, endpoint: {}",
                                SafeArg.of("channelName", channelName),
                                SafeArg.of("serviceName", endpoint.serviceName()),
                                SafeArg.of("endpoint", endpoint.endpointName()),
                                clientSideThrowable);
                    }
                }
            } else {
                // Retries exhausted due to throwable
                exhaustedDueToThrowable.apply(clientSideThrowable).inc();
                if (retryable) {
                    RetriesExhausted.addDiagnostic(clientSideThrowable);
                    if (retryContext != null) {
                        retryContext.recordRetriesExhausted();
                    }
                }
            }
            return Futures.immediateFailedFuture(clientSideThrowable);
        }

        private ListenableFuture<Response> incrementFailuresAndMaybeRetry(
                Response response,
                BiFunction<Endpoint, Response, Throwable> failureSupplier,
                Meter retryMeter,
                Counter exhaustedCounter) {
            // We've made a request which has failed, so we apply a floor of a single failure if there are no
            // proxy upstream request attempts. Otherwise, if the proxy has reported upstream request attempts,
            // those are considered as well. When the proxy makes a single request, that is considered part of
            // our initial request to the proxy -- we're counting for total failures sending requests to
            // the upstream server.
            int proxyUpstreamRequestAttempts = Responses.getProxyUpstreamRequestAttempts(response);
            if (proxyUpstreamRequestAttempts > 1) {
                log.info(
                        "Received a Proxy-Upstream-Request-Attempts response header "
                                + "indicating retries have already occurred",
                        SafeArg.of("proxyUpstreamRequestAttempts", proxyUpstreamRequestAttempts));
            }
            failures = failures + Math.max(1, proxyUpstreamRequestAttempts);
            if (failures <= maxRetries) {
                response.close();
                Throwable throwableToLog = log.isTraceEnabled() ? failureSupplier.apply(endpoint, response) : null;
                long backoffNanos = Responses.isRetryOther(response) ? 0 : getBackoffNanoseconds();
                infoLogRetry(backoffNanos, OptionalInt.of(response.code()), throwableToLog);
                return scheduleRetry(retryMeter, backoffNanos);
            }
            exhaustedCounter.inc();
            infoLogRetriesExhausted(response);
            if (retryContext != null) {
                retryContext.recordRetriesExhausted();
            }
            // not closing response because ConjureBodySerde will need to deserialize it
            return Futures.immediateFuture(RetriesExhausted.withHeader(response));
        }

        @SuppressWarnings({"FutureReturnValueIgnored", "CheckReturnValue"})
        private ListenableFuture<Response> scheduleRetry(Meter meter, long backoffNanoseconds) {
            if (sawRetriesExhausted) {
                diagnosticRetries++;
            }
            meter.mark();
            if (backoffNanoseconds <= 0) {
                return wrap(delegate.execute(request));
            }
            DetachedSpan backoffSpan = span.childDetachedSpan("retry-backoff");
            // Code beyond this line implements the following without risking leaking responses:
            // ListenableScheduledFuture<ListenableFuture<Response>> scheduled = scheduler.schedule(
            //     () -> {
            //         backoffSpan.complete(RetryingCallbackTranslator.INSTANCE, this);
            //         return delegate.execute(request);
            //     }, backoffNanoseconds, TimeUnit.NANOSECONDS);
            // return wrap(DialogueFutures.transformAsync(scheduled, input -> input));
            SettableFuture<Response> responseFuture = SettableFuture.create();
            // Scheduler future must not be cancelled, otherwise responses will leak.
            scheduler.schedule(
                    () -> {
                        backoffSpan.complete(RetryingCallbackTranslator.INSTANCE, this);
                        if (responseFuture.isDone()) {
                            return;
                        }
                        ListenableFuture<Response> delegateResult = delegate.execute(request);
                        DialogueFutures.addDirectCallback(delegateResult, new FutureCallback<>() {
                            @Override
                            public void onSuccess(@Nullable Response result) {
                                if (result != null && !responseFuture.set(result)) {
                                    result.close();
                                }
                            }

                            @Override
                            public void onFailure(Throwable throwable) {
                                if (delegateResult.isCancelled()) {
                                    responseFuture.cancel(false);
                                } else if (!responseFuture.setException(throwable)) {
                                    log.info("Response future completed before delegate threw", throwable);
                                }
                            }
                        });
                        DialogueFutures.addDirectListener(responseFuture, () -> {
                            if (responseFuture.isCancelled()) {
                                delegateResult.cancel(false);
                            }
                        });
                    },
                    backoffNanoseconds,
                    TimeUnit.NANOSECONDS);
            return wrap(responseFuture);
        }

        private long getBackoffNanoseconds() {
            if (failures == 0) {
                return 0L;
            }
            int upperBound = (int) Math.pow(2, failures - 1);
            return Math.round(backoffSlotSize.toNanos() * jitter.getAsDouble() * upperBound);
        }

        private boolean isRetryableQosStatus(Response response) {
            return switch (serverQoS) {
                case AUTOMATIC_RETRY -> Responses.isRetryableQos(response);
                case PROPAGATE_429_and_503_TO_CALLER ->
                    Responses.isQosStatus(response)
                            && !Responses.isTooManyRequests(response)
                            && !Responses.isUnavailable(response)
                            && Responses.isRetryableQos(response);
            };
        }

        private boolean shouldAttemptToRetry(Throwable throwable) {
            if (retryOnTimeout == ClientConfiguration.RetryOnTimeout.DISABLED) {
                if (throwable instanceof SocketTimeoutException socketTimeout) {
                    // non-connect timeouts should not be retried

                    return socketTimeout.getMessage() != null
                            // String matches CJR RemotingOkHttpCall.shouldRetry
                            && socketTimeout.getMessage().contains("connect timed out");
                }
                if (isEtimedoutException(throwable)) {
                    return false;
                }
            }
            // Only retry IOExceptions. Other failures, particularly RuntimeException and Error are not
            // meant to be recovered from.
            return throwable instanceof IOException;
        }

        private void infoLogRetriesExhausted(Response response) {
            if (log.isInfoEnabled()) {
                SafeRuntimeException stacktrace = callsiteStacktrace.orElse(null);
                log.info(
                        "Exhausted {} retries, returning last received response with "
                                + "status {}, channel: {}, service: {}, endpoint: {}",
                        SafeArg.of("retries", maxRetries),
                        SafeArg.of("status", response.code()),
                        SafeArg.of("channelName", channelName),
                        SafeArg.of("serviceName", endpoint.serviceName()),
                        SafeArg.of("endpoint", endpoint.endpointName()),
                        stacktrace);
            }
        }

        private void infoLogRetry(long backoffNanoseconds, OptionalInt responseStatus, @Nullable Throwable throwable) {
            if (log.isDebugEnabled()) {
                log.debug(
                        "Retrying call after failure {}/{} backoff: {}, channel: {}, service: {}, endpoint: {}, "
                                + "status: {}",
                        SafeArg.of("failures", failures),
                        SafeArg.of("maxRetries", maxRetries),
                        SafeArg.of("backoffMillis", TimeUnit.NANOSECONDS.toMillis(backoffNanoseconds)),
                        SafeArg.of("channelName", channelName),
                        SafeArg.of("serviceName", endpoint.serviceName()),
                        SafeArg.of("endpoint", endpoint.endpointName()),
                        SafeArg.of("status", responseStatus.isPresent() ? responseStatus.getAsInt() : null),
                        throwable);
            }
        }

        private String channelName() {
            return channelName;
        }
    }

    /**
     * Checks if the input is the result of a TCP level {@code ETIMEDOUT} error. This means that SYN segment did
     * not result in an ACK from the remote server, most likely because connections have been severed in an
     * exceptional/unclean way (for example, a network cable removed may have been removed).
     * <p>
     * This can be thrown when we attempt to read from existing connection sockets, which occurs after we've
     * sent a request and the remote server has begun processing.
     */
    private static boolean isEtimedoutException(Throwable throwable) {
        // https://github.com/openjdk/jdk/blob/32eb5290c207d5fda398ee09b354b8cf55b89e0c/src/hotspot/share/runtime/os.cpp#L1658
        return throwable != null
                && SocketException.class.equals(throwable.getClass())
                && "Connection timed out".equals(throwable.getMessage());
    }

    private static final class ConsumptionTrackingRequestBody implements RequestBody {
        private final RequestBody delegate;
        private volatile boolean consumed;

        ConsumptionTrackingRequestBody(RequestBody delegate) {
            this.delegate = delegate;
        }

        @Override
        public void writeTo(OutputStream output) throws IOException {
            this.consumed = true;
            delegate.writeTo(output);
        }

        @Override
        public String contentType() {
            return delegate.contentType();
        }

        @Override
        public OptionalLong contentLength() {
            return delegate.contentLength();
        }

        @Override
        public boolean repeatable() {
            return delegate.repeatable();
        }

        @Override
        public void close() {
            // Closing the body returns all resources, and the body can be considered consumed.
            this.consumed = true;
            delegate.close();
        }

        boolean requestBodyCanBeRetried() {
            return repeatable() || !consumed;
        }

        @Override
        public String toString() {
            return "ConsumptionTrackingRequestBody{" + delegate + '}';
        }
    }

    private static Request trackNonRepeatableBodyConsumption(Request request) {
        if (request.body().isEmpty() || request.body().get().repeatable()) {
            return request;
        }
        return Request.builder()
                .from(request)
                .body(new ConsumptionTrackingRequestBody(request.body().get()))
                .build();
    }

    /**
     * See https://tools.ietf.org/html/rfc7231#section-4.2.
     */
    private static boolean safeToRetry(HttpMethod httpMethod) {
        return switch (httpMethod) {
            case GET, HEAD, OPTIONS, PUT, DELETE -> true;
            case POST, PATCH -> false;
        };
    }

    private static final class RetryContextObserverChannel implements EndpointChannel {
        private final EndpointChannel delegate;

        RetryContextObserverChannel(EndpointChannel delegate) {
            this.delegate = delegate;
        }

        @Override
        public ListenableFuture<Response> execute(Request request) {
            RetryContext retryContext = RetryContext.current().orElse(null);
            ListenableFuture<Response> result = delegate.execute(request);
            if (retryContext == null) {
                return result;
            }
            return DialogueFutures.transform(result, response -> {
                if (response != null && Responses.hasRetriesExhaustedHeader(response)) {
                    retryContext.recordRetriesExhausted();
                }
                return response;
            });
        }

        @Override
        public String toString() {
            return "RetryContextObserverChannel{delegate=" + delegate + '}';
        }
    }

    private static ListeningScheduledExecutorService instrument(
            ScheduledExecutorService delegate, TaggedMetricRegistry metrics) {
        return MoreExecutors.listeningDecorator(
                Tracers.wrap(SCHEDULER_NAME, MetricRegistries.instrument(metrics, delegate, SCHEDULER_NAME)));
    }
}
