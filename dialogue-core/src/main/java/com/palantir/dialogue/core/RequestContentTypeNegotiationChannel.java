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

import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.Splitter;
import com.google.common.net.HttpHeaders;
import com.google.common.util.concurrent.FutureCallback;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.palantir.dialogue.Channel;
import com.palantir.dialogue.Endpoint;
import com.palantir.dialogue.Request;
import com.palantir.dialogue.RequestBody;
import com.palantir.dialogue.Response;
import com.palantir.dialogue.futures.DialogueFutures;
import com.palantir.logsafe.Preconditions;
import com.palantir.logsafe.SafeArg;
import com.palantir.logsafe.logger.SafeLogger;
import com.palantir.logsafe.logger.SafeLoggerFactory;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;

/**
 * Sends request bodies to one host as SMILE instead of JSON once the host advertises that an endpoint accepts SMILE,
 * as the Conjure wire specification allows.
 *
 * <p>Servers advertise the request content types an endpoint accepts with an {@code Accept} response header
 * (RFC 9110 section 12.5.1). Bodies are only sent as SMILE if they rank it ahead of their own content type. If the host
 * answers a SMILE body with {@code 415 Unsupported Media Type}, which servers only send before invoking the endpoint,
 * the request is resent as it was, and the endpoint is sent bodies as they are for the life of the client. Servers
 * behind one address that disagree would otherwise make the client alternate between content types.
 *
 * <p>Bodies that fail to write as SMILE fail the attempt, and the body no longer offers SMILE when it is retried.
 */
final class RequestContentTypeNegotiationChannel implements Channel {

    private static final SafeLogger log = SafeLoggerFactory.get(RequestContentTypeNegotiationChannel.class);

    private static final String DISABLED_PROPERTY = "dialogue.request-content-type-negotiation.disabled";
    private static final String SMILE = "application/x-jackson-smile";
    private static final int UNSUPPORTED_MEDIA_TYPE = 415;
    private static final ChannelState.Key<EndpointState> KEY = new ChannelState.Key<>(EndpointState.class);

    private static final Splitter MEDIA_RANGE_SPLITTER =
            Splitter.on(',').trimResults().omitEmptyStrings();
    private static final Splitter PARAMETER_SPLITTER = Splitter.on(';').trimResults();
    /** RFC 9110 section 12.4.2 weights allow up to three decimal places, more zeros are still zero. */
    private static final Pattern ZERO_WEIGHT = Pattern.compile("[qQ]=0(\\.0*)?");

    private final Channel delegate;
    private final EndpointChannelState endpoints;

    private RequestContentTypeNegotiationChannel(Channel delegate, EndpointChannelState endpoints) {
        this.delegate = Preconditions.checkNotNull(delegate, "Channel is required");
        this.endpoints = endpoints;
    }

    static Channel create(Channel delegate, ChannelState hostState) {
        return create(delegate, hostState, Boolean.getBoolean(DISABLED_PROPERTY));
    }

    @VisibleForTesting
    static Channel create(Channel delegate, ChannelState hostState, boolean disabled) {
        return disabled
                ? delegate
                : new RequestContentTypeNegotiationChannel(delegate, EndpointChannelState.of(hostState));
    }

    @Override
    public ListenableFuture<Response> execute(Endpoint endpoint, Request request) {
        Optional<RequestBody> maybeBody = request.body();
        if (maybeBody.isEmpty()) {
            return delegate.execute(endpoint, request);
        }
        RequestBody body = maybeBody.get();
        // Bodies must be repeatable so they can be resent if the host rejects SMILE, and explicit headers describe the
        // original body.
        if (!prefersSmile(body.supportedContentTypes(), body.contentType())
                || !body.repeatable()
                || hasBodyHeaders(request)) {
            return delegate.execute(endpoint, request);
        }
        EndpointState state = endpoints.get(endpoint).getState(KEY, EndpointState::new);
        return switch (state.negotiation.get()) {
            case UNKNOWN -> DialogueFutures.addDirectCallback(delegate.execute(endpoint, request), state);
            case SMILE -> executeSmile(endpoint, request, body, state);
            case REJECTED -> delegate.execute(endpoint, request);
        };
    }

    /** Returns true if {@code supported} ranks SMILE ahead of {@code contentType}. */
    @SuppressWarnings("ForLoopReplaceableByForEach") // performance sensitive code avoids iterator allocation
    private static boolean prefersSmile(List<String> supported, String contentType) {
        for (int i = 0; i < supported.size(); i++) {
            String candidate = supported.get(i);
            if (candidate.equalsIgnoreCase(contentType)) {
                return false;
            }
            if (candidate.equalsIgnoreCase(SMILE)) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasBodyHeaders(Request request) {
        return request.headerParams().containsKey(HttpHeaders.CONTENT_TYPE)
                || request.headerParams().containsKey(HttpHeaders.CONTENT_LENGTH);
    }

    private ListenableFuture<Response> executeSmile(
            Endpoint endpoint, Request request, RequestBody body, EndpointState state) {
        Optional<RequestBody> smile = body.withContentType(SMILE);
        if (smile.isEmpty()) {
            return delegate.execute(endpoint, request);
        }
        Request negotiated = Request.builder().from(request).body(smile.get()).build();
        return DialogueFutures.transformAsync(delegate.execute(endpoint, negotiated), response -> {
            if (response.code() != UNSUPPORTED_MEDIA_TYPE) {
                return Futures.immediateFuture(response);
            }
            response.close();
            if (state.negotiation.getAndSet(Negotiation.REJECTED) != Negotiation.REJECTED) {
                log.info(
                        "Server rejected a SMILE request body it advertised, sending this host and endpoint bodies as "
                                + "they are from now on",
                        SafeArg.of("serviceName", endpoint.serviceName()),
                        SafeArg.of("endpointName", endpoint.endpointName()));
            }
            return delegate.execute(endpoint, request);
        });
    }

    /** Returns true if any {@code Accept} field line lists SMILE without marking it not acceptable. */
    @SuppressWarnings("ForLoopReplaceableByForEach") // performance sensitive code avoids iterator allocation
    private static boolean advertisesSmile(List<String> acceptLines) {
        for (int i = 0; i < acceptLines.size(); i++) {
            if (advertisesSmile(acceptLines.get(i))) {
                return true;
            }
        }
        return false;
    }

    /** Returns true if an {@code Accept} field line lists SMILE without marking it not acceptable. */
    @VisibleForTesting
    static boolean advertisesSmile(String accept) {
        for (String mediaRange : MEDIA_RANGE_SPLITTER.split(accept)) {
            List<String> parts = PARAMETER_SPLITTER.splitToList(mediaRange);
            if (parts.get(0).equalsIgnoreCase(SMILE)) {
                for (int i = 1; i < parts.size(); i++) {
                    if (ZERO_WEIGHT.matcher(parts.get(i)).matches()) {
                        return false;
                    }
                }
                return true;
            }
        }
        return false;
    }

    @Override
    public String toString() {
        return "RequestContentTypeNegotiationChannel{" + delegate + '}';
    }

    private enum Negotiation {
        /** Bodies are sent as they are until a response advertises SMILE. */
        UNKNOWN,
        SMILE,
        /** The host rejected SMILE, bodies are sent as they are for the life of the client. */
        REJECTED
    }

    /** Learns from responses to bodies sent as they are, shared by every request to the endpoint. */
    private static final class EndpointState implements FutureCallback<Response> {
        private final AtomicReference<Negotiation> negotiation = new AtomicReference<>(Negotiation.UNKNOWN);

        @Override
        public void onSuccess(Response response) {
            if (negotiation.get() == Negotiation.UNKNOWN
                    && advertisesSmile(response.headers().get(HttpHeaders.ACCEPT))) {
                // A rejection always wins, so a host that rejected SMILE is never sent it again
                negotiation.compareAndSet(Negotiation.UNKNOWN, Negotiation.SMILE);
            }
        }

        @Override
        public void onFailure(Throwable _throwable) {}
    }
}
