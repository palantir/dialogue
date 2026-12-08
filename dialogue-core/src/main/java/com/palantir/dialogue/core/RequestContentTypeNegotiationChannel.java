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

import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.LoadingCache;
import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.Ascii;
import com.google.common.base.Splitter;
import com.google.common.base.Throwables;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableListMultimap;
import com.google.common.collect.ImmutableSet;
import com.google.common.collect.ListMultimap;
import com.google.common.net.HttpHeaders;
import com.google.common.util.concurrent.FutureCallback;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.palantir.dialogue.Channel;
import com.palantir.dialogue.Endpoint;
import com.palantir.dialogue.Request;
import com.palantir.dialogue.RequestBody;
import com.palantir.dialogue.Response;
import com.palantir.dialogue.ResponseAttachments;
import com.palantir.dialogue.UnencodableRequestBodyException;
import com.palantir.dialogue.futures.DialogueFutures;
import com.palantir.logsafe.Preconditions;
import com.palantir.logsafe.SafeArg;
import com.palantir.logsafe.logger.SafeLogger;
import com.palantir.logsafe.logger.SafeLoggerFactory;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.SequenceInputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * Sends request bodies to one host in the client's most preferred content type that the host accepts, for example
 * {@code application/x-jackson-smile} instead of {@code application/json}.
 *
 * <p>Servers advertise the request content types an endpoint accepts with an {@code Accept} response header
 * (RFC 9110 section 12.5.1). Only the content types the Conjure wire specification defines for request bodies, JSON
 * and Smile, are negotiated. What a host advertises applies only to that host and endpoint, and is kept in the host's
 * {@link ChannelState} so it survives the host channel being rebuilt. Until a response advertises a content type the
 * client prefers over the one it sends, bodies are sent as they are. That first useful advertisement is kept for the
 * life of the client. Advertisements of only wildcards or of the content type already sent, for example from a
 * proxy, are ignored.
 *
 * <p>If the host rejects a negotiated body with {@code 415 Unsupported Media Type} and the
 * {@code Conjure:UnsupportedMediaType} error, which servers only send before invoking the endpoint, the request is
 * resent to it in the original content type and negotiation stays disabled for that host and endpoint, ignoring any
 * later advertisements. Any other 415 is returned to the caller. Servers that parse every body as the default content
 * type without checking its {@code Content-Type} answer a negotiated body some other way, so a server must only
 * advertise an encoding if every server behind its URI accepts it. If the negotiated body throws
 * {@link UnencodableRequestBodyException}, the request is resent in the original content type.
 */
final class RequestContentTypeNegotiationChannel implements Channel {

    private static final SafeLogger log = SafeLoggerFactory.get(RequestContentTypeNegotiationChannel.class);

    @VisibleForTesting
    static final String DISABLED_PROPERTY = "dialogue.request-content-type-negotiation.disabled";

    private static final ChannelState.Key<HostState> KEY = new ChannelState.Key<>(HostState.class);
    private static final int UNSUPPORTED_MEDIA_TYPE = 415;
    /**
     * The Conjure error a server sends when it rejects a request body's content type before invoking the endpoint. A
     * bare 415 may come from a proxy or concern the request's Content-Encoding, so it is not enough to resend.
     */
    private static final Pattern UNSUPPORTED_MEDIA_TYPE_ERROR =
            Pattern.compile("\"errorName\"\\s*:\\s*\"Conjure:UnsupportedMediaType\"");
    /** Conjure error bodies are small, a rejection is recognized from at most this many bytes. */
    private static final int MAX_ERROR_PREFIX_BYTES = 8 * 1024;
    /** Content types the Conjure wire specification defines for structured request bodies. */
    private static final ImmutableSet<String> NEGOTIABLE_CONTENT_TYPES =
            ImmutableSet.of("application/json", "application/x-jackson-smile");

    private static final Splitter ACCEPT_SPLITTER =
            Splitter.on(',').trimResults().omitEmptyStrings();
    private static final Splitter PARAMETER_SPLITTER = Splitter.on(';').trimResults();
    /** RFC 9110 section 12.4.2 weights allow up to three decimal places. */
    private static final Pattern ZERO_WEIGHT = Pattern.compile("0(\\.0{0,3})?");

    private final Channel delegate;
    private final HostState state;

    private RequestContentTypeNegotiationChannel(Channel delegate, HostState state) {
        this.delegate = Preconditions.checkNotNull(delegate, "Channel is required");
        this.state = state;
    }

    static Channel create(Channel delegate, ChannelState channelState) {
        if (Boolean.getBoolean(DISABLED_PROPERTY)) {
            return delegate;
        }
        return new RequestContentTypeNegotiationChannel(delegate, channelState.getState(KEY, HostState::create));
    }

    @Override
    public ListenableFuture<Response> execute(Endpoint endpoint, Request request) {
        Optional<RequestBody> maybeBody = request.body();
        if (maybeBody.isEmpty()) {
            return delegate.execute(endpoint, request);
        }
        RequestBody body = maybeBody.get();
        List<String> supported = body.supportedContentTypes();
        // Bodies must be repeatable so the original can be resent if the server rejects the negotiated one. Explicit
        // headers describe the original body.
        if (supported.isEmpty() || !body.repeatable() || hasBodyHeaders(request)) {
            return delegate.execute(endpoint, request);
        }
        EndpointState endpointState = state.endpoints.get(endpoint);
        if (endpointState.disabled) {
            return delegate.execute(endpoint, request);
        }
        ImmutableList<String> accepted = endpointState.acceptedContentTypes;
        if (accepted == null) {
            if (endpointState.observed == null) {
                endpointState.observed = new Negotiation(supported, body.contentType());
            }
            return DialogueFutures.addDirectCallback(delegate.execute(endpoint, request), endpointState.acceptObserver);
        }
        String preferred = endpointState.preferredContentType(supported, accepted);
        if (preferred == null || preferred.equals(body.contentType())) {
            return delegate.execute(endpoint, request);
        }
        return executeNegotiated(endpoint, endpointState, request, body, preferred);
    }

    private static boolean hasBodyHeaders(Request request) {
        return request.headerParams().containsKey(HttpHeaders.CONTENT_TYPE)
                || request.headerParams().containsKey(HttpHeaders.CONTENT_LENGTH);
    }

    @SuppressWarnings("ReferenceEquality") // withContentType may return the original body
    private ListenableFuture<Response> executeNegotiated(
            Endpoint endpoint, EndpointState endpointState, Request request, RequestBody body, String preferred) {
        Optional<RequestBody> maybeNegotiatedBody = body.withContentType(preferred);
        if (maybeNegotiatedBody.isEmpty()) {
            return delegate.execute(endpoint, request);
        }
        RequestBody negotiatedBody = maybeNegotiatedBody.get();
        Request negotiated =
                Request.builder().from(request).body(negotiatedBody).build();
        ListenableFuture<Response> sent = delegate.execute(endpoint, negotiated);
        if (negotiatedBody != body) {
            // The caller only closes the original body, which shares nothing with this one once its attempt is done.
            DialogueFutures.addDirectListener(sent, negotiatedBody::close);
        }
        // The fallbacks only apply to the negotiated attempt, never to the resent original.
        ListenableFuture<Response> attempt =
                DialogueFutures.catchingAllAsync(sent, RequestContentTypeNegotiationChannel::resendIfUnencodable);
        return DialogueFutures.transformAsync(
                attempt,
                response -> response == ResendOriginal.INSTANCE
                        ? delegate.execute(endpoint, request)
                        : fallbackIfUnsupported(endpoint, endpointState, response, request, preferred));
    }

    /** Only this attempt's own body failing to encode is safe to resend, the server cannot have parsed it. */
    private static ListenableFuture<Response> resendIfUnencodable(Throwable throwable) {
        for (Throwable cause : Throwables.getCausalChain(throwable)) {
            if (cause instanceof UnencodableRequestBodyException) {
                return ResendOriginal.FUTURE;
            }
        }
        return Futures.immediateFailedFuture(throwable);
    }

    private ListenableFuture<Response> fallbackIfUnsupported(
            Endpoint endpoint, EndpointState endpointState, Response response, Request original, String rejected) {
        if (response.code() != UNSUPPORTED_MEDIA_TYPE) {
            return Futures.immediateFuture(response);
        }
        byte[] prefix;
        try {
            prefix = response.body().readNBytes(MAX_ERROR_PREFIX_BYTES);
        } catch (IOException e) {
            response.close();
            return Futures.immediateFailedFuture(e);
        }
        if (!UNSUPPORTED_MEDIA_TYPE_ERROR
                .matcher(new String(prefix, StandardCharsets.UTF_8))
                .find()) {
            return Futures.immediateFuture(new PrefixedResponse(response, prefix));
        }
        response.close();
        if (!endpointState.disabled) {
            endpointState.disabled = true;
            log.info(
                    "Server rejected a request content type it advertised, disabling request content type "
                            + "negotiation for this host and endpoint",
                    SafeArg.of("serviceName", endpoint.serviceName()),
                    SafeArg.of("endpointName", endpoint.endpointName()),
                    SafeArg.of("contentType", rejected));
        }
        return delegate.execute(endpoint, original);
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

    /**
     * Parses {@code Accept} field values into the lower case media types that may be negotiated, dropping parameters,
     * types marked not acceptable, and types the Conjure wire specification does not define for request bodies.
     */
    @VisibleForTesting
    static ImmutableList<String> parseAccept(List<String> fieldValues) {
        ImmutableList.Builder<String> result = ImmutableList.builder();
        for (String fieldValue : fieldValues) {
            for (String mediaRange : ACCEPT_SPLITTER.split(fieldValue)) {
                List<String> parts = PARAMETER_SPLITTER.splitToList(mediaRange);
                String mediaType = parts.get(0);
                // Only formats the wire specification defines are negotiated, and wildcards say nothing about which
                // encodings the server can actually parse.
                String normalized = Ascii.toLowerCase(mediaType);
                if (NEGOTIABLE_CONTENT_TYPES.contains(normalized) && !isNotAcceptable(parts)) {
                    result.add(normalized);
                }
            }
        }
        return result.build();
    }

    /** Returns true if the media range parameters include {@code q=0}, which marks the type as not acceptable. */
    private static boolean isNotAcceptable(List<String> parts) {
        for (int i = 1; i < parts.size(); i++) {
            String parameter = parts.get(i);
            if (parameter.length() > 2
                    && parameter.regionMatches(true, 0, "q=", 0, 2)
                    && ZERO_WEIGHT.matcher(parameter.substring(2)).matches()) {
                return true;
            }
        }
        return false;
    }

    @Override
    public String toString() {
        return "RequestContentTypeNegotiationChannel{" + delegate + '}';
    }

    /**
     * Negotiation state for each endpoint of one host. Endpoints are usually enums, the weak keys guard against
     * callers creating endpoints per call.
     */
    private record HostState(LoadingCache<Endpoint, EndpointState> endpoints) {
        private static HostState create() {
            return new HostState(
                    Caffeine.newBuilder().weakKeys().maximumSize(10_000).build(_endpoint -> new EndpointState()));
        }
    }

    private static final class EndpointState {
        private final FutureCallback<Response> acceptObserver = new AcceptObserver(this);

        /** Content types the host accepts for this endpoint, or null until it advertises something useful. */
        private volatile @Nullable ImmutableList<String> acceptedContentTypes;

        /** The content type chosen for the most recent {@link RequestBody#supportedContentTypes()}. */
        private volatile @Nullable Negotiation negotiation;

        /**
         * The content types of the first negotiable body sent, which tell the {@link AcceptObserver} whether an
         * advertisement is useful. Only the content types are kept, never the body.
         */
        private volatile @Nullable Negotiation observed;

        /** Set once the host has rejected a negotiated content type. */
        private volatile boolean disabled;

        @Nullable
        String preferredContentType(List<String> supported, ImmutableList<String> accepted) {
            Negotiation current = negotiation;
            if (current != null && current.supported.equals(supported)) {
                return current.preferred;
            }
            String preferred = RequestContentTypeNegotiationChannel.preferredContentType(supported, accepted);
            negotiation = new Negotiation(supported, preferred);
            return preferred;
        }
    }

    private static final class AcceptObserver implements FutureCallback<Response> {
        private final EndpointState state;

        AcceptObserver(EndpointState state) {
            this.state = state;
        }

        @Override
        public void onSuccess(Response response) {
            Negotiation sent = state.observed;
            // Avoid Response.headers() unless the response advertises, it may copy every header of every response.
            if (state.acceptedContentTypes != null
                    || sent == null
                    || response.getFirstHeader(HttpHeaders.ACCEPT).isEmpty()) {
                return;
            }
            ImmutableList<String> parsed = parseAccept(response.headers().get(HttpHeaders.ACCEPT));
            String preferred = preferredContentType(sent.supported, parsed);
            if (preferred != null && !preferred.equalsIgnoreCase(sent.preferred)) {
                state.acceptedContentTypes = parsed;
            }
        }

        @Override
        public void onFailure(Throwable _throwable) {}
    }

    /** A response whose body starts with bytes already read from the delegate's body. */
    private static final class PrefixedResponse implements Response {
        private final Response delegate;
        private final InputStream body;

        PrefixedResponse(Response delegate, byte[] prefix) {
            this.delegate = delegate;
            this.body = new SequenceInputStream(new ByteArrayInputStream(prefix), delegate.body());
        }

        @Override
        public InputStream body() {
            return body;
        }

        @Override
        public int code() {
            return delegate.code();
        }

        @Override
        public ListMultimap<String, String> headers() {
            return delegate.headers();
        }

        @Override
        public Optional<String> getFirstHeader(String header) {
            return delegate.getFirstHeader(header);
        }

        @Override
        public ResponseAttachments attachments() {
            return delegate.attachments();
        }

        @Override
        public void close() {
            delegate.close();
        }

        @Override
        public String toString() {
            return "PrefixedResponse{delegate=" + delegate + '}';
        }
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

    /** A body's {@link RequestBody#supportedContentTypes()} and the content type to send for them. */
    private static final class Negotiation {
        private final List<String> supported;
        private final @Nullable String preferred;

        Negotiation(List<String> supported, @Nullable String preferred) {
            this.supported = supported;
            this.preferred = preferred;
        }
    }
}
