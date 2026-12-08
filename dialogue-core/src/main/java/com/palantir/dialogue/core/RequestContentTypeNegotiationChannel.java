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
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableListMultimap;
import com.google.common.collect.ListMultimap;
import com.google.common.net.HttpHeaders;
import com.google.common.util.concurrent.FutureCallback;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.palantir.dialogue.Endpoint;
import com.palantir.dialogue.EndpointChannel;
import com.palantir.dialogue.Request;
import com.palantir.dialogue.RequestBody;
import com.palantir.dialogue.Response;
import com.palantir.dialogue.ResponseAttachments;
import com.palantir.dialogue.futures.DialogueFutures;
import com.palantir.logsafe.Preconditions;
import com.palantir.logsafe.SafeArg;
import com.palantir.logsafe.logger.SafeLogger;
import com.palantir.logsafe.logger.SafeLoggerFactory;
import java.io.InputStream;
import java.util.List;
import java.util.Optional;
import org.jspecify.annotations.Nullable;

/**
 * Sends request bodies in the client's most preferred content type that the server accepts, for example
 * {@code application/x-jackson-smile} instead of {@code application/json}.
 *
 * <p>Servers advertise the request content types an endpoint accepts with an {@code Accept} response header
 * (RFC 9110 section 12.5.1). Until a response for this endpoint carries one, bodies are sent as they are. The first
 * advertisement is kept for the life of the channel.
 *
 * <p>If the server rejects a negotiated body with {@code 415 Unsupported Media Type}, the request is resent in the
 * original content type and negotiation stays disabled for this endpoint. Servers that parse every body as the default
 * content type without checking its {@code Content-Type} answer a negotiated body some other way, so a server must only
 * advertise an encoding if every server behind the same URIs accepts it. If the negotiated body cannot be encoded and
 * the body stops offering that content type, the request is resent in the original content type.
 */
final class RequestContentTypeNegotiationChannel implements EndpointChannel {

    private static final SafeLogger log = SafeLoggerFactory.get(RequestContentTypeNegotiationChannel.class);

    @VisibleForTesting
    static final String DISABLED_PROPERTY = "dialogue.request-content-type-negotiation.disabled";

    private static final int UNSUPPORTED_MEDIA_TYPE = 415;
    private static final Splitter ACCEPT_SPLITTER =
            Splitter.on(',').trimResults().omitEmptyStrings();

    private final EndpointChannel delegate;
    private final Endpoint endpoint;
    private final FutureCallback<Response> acceptObserver = new AcceptObserver();

    /** Content types the server accepts for this endpoint, or null until the server advertises them. */
    private volatile @Nullable ImmutableList<String> acceptedContentTypes;

    /** The content type chosen for the most recent {@link RequestBody#supportedContentTypes()}. */
    private volatile @Nullable Negotiation negotiation;

    /** Set once the server has rejected a negotiated content type. */
    private volatile boolean disabled;

    private RequestContentTypeNegotiationChannel(EndpointChannel delegate, Endpoint endpoint) {
        this.delegate = Preconditions.checkNotNull(delegate, "Channel is required");
        this.endpoint = Preconditions.checkNotNull(endpoint, "Endpoint is required");
    }

    static EndpointChannel create(EndpointChannel delegate, Endpoint endpoint) {
        if (Boolean.getBoolean(DISABLED_PROPERTY)) {
            return delegate;
        }
        return new RequestContentTypeNegotiationChannel(delegate, endpoint);
    }

    @Override
    public ListenableFuture<Response> execute(Request request) {
        Optional<RequestBody> maybeBody = request.body();
        if (disabled || maybeBody.isEmpty()) {
            return delegate.execute(request);
        }
        RequestBody body = maybeBody.get();
        List<String> supported = body.supportedContentTypes();
        // Bodies must be repeatable so the original can be resent if the server rejects the negotiated one.
        if (supported.isEmpty() || !body.repeatable() || request.headerParams().containsKey(HttpHeaders.CONTENT_TYPE)) {
            return delegate.execute(request);
        }
        ImmutableList<String> accepted = acceptedContentTypes;
        if (accepted == null) {
            return DialogueFutures.addDirectCallback(delegate.execute(request), acceptObserver);
        }
        String preferred = cachedPreferredContentType(supported, accepted);
        if (preferred == null || preferred.equals(body.contentType())) {
            return delegate.execute(request);
        }
        return executeNegotiated(request, body, preferred);
    }

    private ListenableFuture<Response> executeNegotiated(Request request, RequestBody body, String preferred) {
        Optional<RequestBody> negotiatedBody = body.withContentType(preferred);
        if (negotiatedBody.isEmpty()) {
            return delegate.execute(request);
        }
        Request negotiated =
                Request.builder().from(request).body(negotiatedBody.get()).build();
        // The fallbacks only apply to the negotiated attempt, never to the resent original.
        ListenableFuture<Response> attempt = DialogueFutures.catchingAllAsync(
                delegate.execute(negotiated), throwable -> resendIfUnencodable(throwable, body, preferred));
        return DialogueFutures.transformAsync(
                attempt,
                response -> response == ResendOriginal.INSTANCE
                        ? delegate.execute(request)
                        : fallbackIfUnsupported(response, request, preferred));
    }

    private @Nullable String cachedPreferredContentType(List<String> supported, ImmutableList<String> accepted) {
        Negotiation current = negotiation;
        if (current != null && current.supported.equals(supported)) {
            return current.preferred;
        }
        String preferred = preferredContentType(supported, accepted);
        negotiation = new Negotiation(supported, preferred);
        return preferred;
    }

    /** The negotiated body failed to encode, which it signals by no longer offering the content type. */
    private static ListenableFuture<Response> resendIfUnencodable(
            Throwable throwable, RequestBody original, String contentType) {
        return original.withContentType(contentType).isEmpty()
                ? ResendOriginal.FUTURE
                : Futures.immediateFailedFuture(throwable);
    }

    private ListenableFuture<Response> fallbackIfUnsupported(Response response, Request original, String rejected) {
        if (response.code() != UNSUPPORTED_MEDIA_TYPE) {
            return Futures.immediateFuture(response);
        }
        response.close();
        if (!disabled) {
            disabled = true;
            log.info(
                    "Server rejected a request content type it advertised, disabling request content type "
                            + "negotiation for this endpoint",
                    SafeArg.of("serviceName", endpoint.serviceName()),
                    SafeArg.of("endpointName", endpoint.endpointName()),
                    SafeArg.of("contentType", rejected));
        }
        return delegate.execute(original);
    }

    /** Returns the first {@code supported} content type the server accepts, or null if none match. */
    @VisibleForTesting
    @SuppressWarnings("ForLoopReplaceableByForEach") // performance sensitive code avoids iterator allocation
    static @Nullable String preferredContentType(List<String> supported, List<String> accepted) {
        for (int i = 0; i < supported.size(); i++) {
            String candidate = supported.get(i);
            for (int j = 0; j < accepted.size(); j++) {
                if (candidate.equalsIgnoreCase(accepted.get(j))) {
                    return candidate;
                }
            }
        }
        return null;
    }

    /** Parses an {@code Accept} header value into bare media types, dropping parameters. */
    @VisibleForTesting
    static ImmutableList<String> parseAccept(String headerValue) {
        ImmutableList.Builder<String> result = ImmutableList.builder();
        for (String mediaRange : ACCEPT_SPLITTER.split(headerValue)) {
            int parametersIndex = mediaRange.indexOf(';');
            String mediaType = (parametersIndex < 0 ? mediaRange : mediaRange.substring(0, parametersIndex)).trim();
            // Wildcards say nothing about which encodings the server can actually parse.
            if (!mediaType.isEmpty() && !mediaType.contains("*")) {
                result.add(mediaType);
            }
        }
        return result.build();
    }

    @Override
    public String toString() {
        return "RequestContentTypeNegotiationChannel{" + delegate + '}';
    }

    private final class AcceptObserver implements FutureCallback<Response> {
        @Override
        public void onSuccess(Response response) {
            if (acceptedContentTypes != null) {
                return;
            }
            // Avoid Response.headers(), which may copy every header of every response until a server advertises.
            Optional<String> accept = response.getFirstHeader(HttpHeaders.ACCEPT);
            if (accept.isPresent()) {
                acceptedContentTypes = parseAccept(accept.get());
            }
        }

        @Override
        public void onFailure(Throwable _throwable) {}
    }

    /** Marks a negotiated attempt that must be resent in the original content type, never returned to callers. */
    private static final class ResendOriginal implements Response {
        private static final Response INSTANCE = new ResendOriginal();
        private static final ListenableFuture<Response> FUTURE = Futures.immediateFuture(INSTANCE);

        @Override
        public InputStream body() {
            return InputStream.nullInputStream();
        }

        @Override
        public int code() {
            return 0;
        }

        @Override
        public ListMultimap<String, String> headers() {
            return ImmutableListMultimap.of();
        }

        @Override
        public ResponseAttachments attachments() {
            return ResponseAttachments.create();
        }

        @Override
        public void close() {}
    }

    private static final class Negotiation {
        private final List<String> supported;
        private final @Nullable String preferred;

        Negotiation(List<String> supported, @Nullable String preferred) {
            this.supported = supported;
            this.preferred = preferred;
        }
    }
}
