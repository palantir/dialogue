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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.common.collect.ImmutableList;
import com.google.common.net.HttpHeaders;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.palantir.dialogue.Channel;
import com.palantir.dialogue.Endpoint;
import com.palantir.dialogue.Request;
import com.palantir.dialogue.RequestBody;
import com.palantir.dialogue.Response;
import com.palantir.dialogue.TestEndpoint;
import com.palantir.dialogue.TestResponse;
import com.palantir.dialogue.UnencodableRequestBodyException;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;

class RequestContentTypeNegotiationChannelTest {

    private static final String JSON = "application/json";
    private static final String SMILE = "application/x-jackson-smile";
    private static final String CBOR = "application/cbor";
    private static final ImmutableList<String> SUPPORTED = ImmutableList.of(SMILE, JSON, CBOR);

    private final Set<String> unencodable = ConcurrentHashMap.newKeySet();
    private final RecordingChannel delegate = new RecordingChannel();
    private final ChannelState hostState = new ChannelState();
    private final Channel channel = RequestContentTypeNegotiationChannel.create(delegate, hostState);
    private final List<NegotiableBody> bodies = new ArrayList<>();

    @Test
    void sendsDefaultUntilServerAdvertises() {
        delegate.respond(new TestResponse());
        delegate.respond(new TestResponse());
        execute(request());
        execute(request());
        assertThat(delegate.sentContentTypes).containsExactly(JSON, JSON);
    }

    @Test
    void switchesToPreferredAdvertisedContentType() {
        delegate.respond(new TestResponse().withHeader(HttpHeaders.ACCEPT, "application/json, " + SMILE + ", " + CBOR));
        delegate.respond(new TestResponse());
        delegate.respond(new TestResponse());
        execute(request());
        execute(request());
        execute(request());
        assertThat(delegate.sentContentTypes).containsExactly(JSON, SMILE, SMILE);
    }

    @Test
    void staysOnDefaultWhenServerOnlyAcceptsDefault() {
        delegate.respond(new TestResponse().withHeader(HttpHeaders.ACCEPT, JSON));
        delegate.respond(new TestResponse());
        execute(request());
        execute(request());
        assertThat(delegate.sentContentTypes).containsExactly(JSON, JSON);
    }

    @Test
    void ignoresParametersAndWildcards() {
        delegate.respond(new TestResponse()
                .withHeader(HttpHeaders.ACCEPT, "*/*, application/*, Application/X-Jackson-Smile;q=0.5"));
        delegate.respond(new TestResponse());
        execute(request());
        execute(request());
        // Smile is the only concrete match, and JSON is not advertised
        assertThat(delegate.sentContentTypes).containsExactly(JSON, SMILE);
    }

    @Test
    void fallsBackAndDisablesOnUnsupportedMediaType() {
        delegate.respond(new TestResponse().withHeader(HttpHeaders.ACCEPT, SMILE));
        TestResponse rejected = unsupportedMediaType();
        delegate.respond(rejected);
        TestResponse retried = new TestResponse();
        delegate.respond(retried);
        delegate.respond(new TestResponse().withHeader(HttpHeaders.ACCEPT, SMILE));
        delegate.respond(new TestResponse());

        execute(request());
        assertThat(execute(request())).isSameAs(retried);
        assertThat(rejected.isClosed()).isTrue();
        execute(request());
        execute(request());
        assertThat(delegate.sentContentTypes).containsExactly(JSON, SMILE, JSON, JSON, JSON);
    }

    @Test
    void returnsUnsupportedMediaTypeWithoutConjureErrorToCaller() throws IOException {
        delegate.respond(new TestResponse().withHeader(HttpHeaders.ACCEPT, SMILE));
        String proxyError = "{\"message\":\"Unsupported Content-Encoding\"}";
        delegate.respond(TestResponse.withBody(proxyError).code(415));
        delegate.respond(new TestResponse());

        execute(request());
        Response rejected = execute(request());
        assertThat(rejected.code()).isEqualTo(415);
        assertThat(new String(rejected.body().readAllBytes(), StandardCharsets.UTF_8))
                .isEqualTo(proxyError);
        rejected.close();
        execute(request());
        // Nothing was resent, and negotiation is still enabled
        assertThat(delegate.sentContentTypes).containsExactly(JSON, SMILE, SMILE);
    }

    @Test
    void doesNotNegotiateFormatsTheSpecificationDoesNotDefine() {
        delegate.respond(new TestResponse().withHeader(HttpHeaders.ACCEPT, CBOR + ", " + JSON));
        delegate.respond(new TestResponse());

        execute(request(ImmutableList.of(CBOR, JSON)));
        execute(request(ImmutableList.of(CBOR, JSON)));
        assertThat(delegate.sentContentTypes).containsExactly(JSON, JSON);
    }

    @Test
    void resendsOriginalWhenNegotiatedBodyCannotBeEncoded() {
        delegate.respond(new TestResponse().withHeader(HttpHeaders.ACCEPT, SMILE));
        delegate.fail(() -> {
            unencodable.add(SMILE);
            return new UnencodableRequestBodyException(SMILE, null);
        });
        TestResponse resent = new TestResponse();
        delegate.respond(resent);
        delegate.respond(new TestResponse());

        execute(request());
        assertThat(execute(request())).isSameAs(resent);
        execute(request());
        assertThat(delegate.sentContentTypes).containsExactly(JSON, SMILE, JSON, JSON);
    }

    @Test
    void propagatesOtherFailuresOfNegotiatedBody() {
        delegate.respond(new TestResponse().withHeader(HttpHeaders.ACCEPT, SMILE));
        IOException failure = new IOException("Connection reset");
        delegate.fail(() -> {
            // Another request of the same type failing to encode must not make this one look resendable
            unencodable.add(SMILE);
            return failure;
        });

        execute(request());
        assertThatThrownBy(() -> execute(request())).hasRootCause(failure);
        assertThat(delegate.sentContentTypes).containsExactly(JSON, SMILE);
    }

    @Test
    void doesNotResendWhenOriginalFailsAfterUnsupportedMediaType() {
        delegate.respond(new TestResponse().withHeader(HttpHeaders.ACCEPT, SMILE));
        delegate.respond(unsupportedMediaType());
        IOException failure = new IOException("Connection reset");
        delegate.fail(() -> {
            unencodable.add(SMILE);
            return failure;
        });

        execute(request());
        assertThatThrownBy(() -> execute(request())).hasRootCause(failure);
        assertThat(delegate.sentContentTypes).containsExactly(JSON, SMILE, JSON);
    }

    @Test
    void ignoresAdvertisementsWithNothingToNegotiate() {
        delegate.respond(new TestResponse().withHeader(HttpHeaders.ACCEPT, "*/*"));
        delegate.respond(new TestResponse().withHeader(HttpHeaders.ACCEPT, JSON));
        delegate.respond(new TestResponse().withHeader(HttpHeaders.ACCEPT, JSON + ", " + SMILE + ";q=0"));
        delegate.respond(new TestResponse().withHeader(HttpHeaders.ACCEPT, JSON + ", " + SMILE));
        delegate.respond(new TestResponse());
        for (int i = 0; i < 5; i++) {
            execute(request());
        }
        assertThat(delegate.sentContentTypes).containsExactly(JSON, JSON, JSON, JSON, SMILE);
    }

    @Test
    void doesNotNegotiateWithExplicitContentLengthHeader() {
        delegate.respond(new TestResponse().withHeader(HttpHeaders.ACCEPT, SMILE));
        delegate.respond(new TestResponse());
        execute(request());
        execute(Request.builder()
                .from(request())
                .putHeaderParams(HttpHeaders.CONTENT_LENGTH, "2")
                .build());
        assertThat(delegate.sentContentTypes).containsExactly(JSON, JSON);
    }

    @Test
    void disabledBySystemProperty() {
        System.setProperty(RequestContentTypeNegotiationChannel.DISABLED_PROPERTY, "true");
        try {
            assertThat(RequestContentTypeNegotiationChannel.create(delegate, new ChannelState()))
                    .isSameAs(delegate);
        } finally {
            System.clearProperty(RequestContentTypeNegotiationChannel.DISABLED_PROPERTY);
        }
    }

    @Test
    void readsEveryAcceptFieldLine() {
        delegate.respond(new TestResponse().withHeader(HttpHeaders.ACCEPT, JSON).withHeader(HttpHeaders.ACCEPT, SMILE));
        delegate.respond(new TestResponse());
        execute(request());
        execute(request());
        assertThat(delegate.sentContentTypes).containsExactly(JSON, SMILE);
    }

    @Test
    void hostsAndEndpointsLearnIndependently() {
        RecordingChannel otherHost = new RecordingChannel();
        Channel otherHostChannel = RequestContentTypeNegotiationChannel.create(otherHost, new ChannelState());
        delegate.respond(new TestResponse().withHeader(HttpHeaders.ACCEPT, SMILE));
        delegate.respond(new TestResponse());
        delegate.respond(new TestResponse());
        otherHost.respond(new TestResponse());

        execute(request());
        execute(request());
        Futures.getUnchecked(otherHostChannel.execute(TestEndpoint.POST, request()));
        Futures.getUnchecked(channel.execute(TestEndpoint.PUT, request()));
        assertThat(delegate.sentContentTypes).containsExactly(JSON, SMILE, JSON);
        assertThat(otherHost.sentContentTypes).containsExactly(JSON);
    }

    @Test
    void learnedStateSurvivesRebuildingTheHostChannel() {
        delegate.respond(new TestResponse().withHeader(HttpHeaders.ACCEPT, SMILE));
        delegate.respond(new TestResponse());
        execute(request());
        Futures.getUnchecked(
                RequestContentTypeNegotiationChannel.create(delegate, hostState).execute(TestEndpoint.POST, request()));
        assertThat(delegate.sentContentTypes).containsExactly(JSON, SMILE);
    }

    @Test
    void closesNegotiatedBodyOnceItsAttemptCompletes() {
        delegate.respond(new TestResponse().withHeader(HttpHeaders.ACCEPT, SMILE));
        delegate.respond(new TestResponse());
        execute(request());
        execute(request());
        assertThat(bodies).hasSize(3);
        assertThat(bodies.get(1).closed).as("original").isFalse();
        assertThat(bodies.get(2).closed).as("negotiated").isTrue();
    }

    @Test
    void doesNotNegotiateWithExplicitContentTypeHeader() {
        delegate.respond(new TestResponse().withHeader(HttpHeaders.ACCEPT, SMILE));
        delegate.respond(new TestResponse());
        execute(request());
        execute(Request.builder()
                .from(request())
                .putHeaderParams(HttpHeaders.CONTENT_TYPE, JSON)
                .build());
        assertThat(delegate.sentContentTypes).containsExactly(JSON, JSON);
    }

    @Test
    void doesNotNegotiateNonRepeatableBodies() {
        delegate.respond(new TestResponse().withHeader(HttpHeaders.ACCEPT, SMILE));
        delegate.respond(new TestResponse());
        execute(request());
        execute(Request.builder().body(new NegotiableBody(JSON, false)).build());
        assertThat(delegate.sentContentTypes).containsExactly(JSON, JSON);
    }

    @Test
    void parseAccept() {
        assertThat(RequestContentTypeNegotiationChannel.parseAccept(ImmutableList.of(
                        "application/json, application/x-jackson-smile ;q=1, ,text/*, */*, application/cbor; Q=0.000")))
                .containsExactly(JSON, SMILE);
        assertThat(RequestContentTypeNegotiationChannel.parseAccept(ImmutableList.of("application/cbor;q=0.001")))
                .isEmpty();
        assertThat(RequestContentTypeNegotiationChannel.parseAccept(ImmutableList.of("Application/X-Jackson-Smile")))
                .containsExactly(SMILE);
        assertThat(RequestContentTypeNegotiationChannel.parseAccept(ImmutableList.of(JSON, SMILE)))
                .containsExactly(JSON, SMILE);
    }

    private Response execute(Request request) {
        return Futures.getUnchecked(channel.execute(TestEndpoint.POST, request));
    }

    private Request request() {
        return request(SUPPORTED);
    }

    private Request request(List<String> supported) {
        return Request.builder().body(new NegotiableBody(JSON, true, supported)).build();
    }

    private static TestResponse unsupportedMediaType() {
        return TestResponse.withBody(
                        "{\"errorCode\":\"INVALID_ARGUMENT\",\"errorName\":\"Conjure:UnsupportedMediaType\","
                                + "\"errorInstanceId\":\"00000000-0000-0000-0000-000000000000\",\"parameters\":{}}")
                .code(415);
    }

    private final class NegotiableBody implements RequestBody {
        private final String contentType;
        private final boolean repeatable;
        private final List<String> supported;

        private boolean closed;

        NegotiableBody(String contentType, boolean repeatable) {
            this(contentType, repeatable, SUPPORTED);
        }

        NegotiableBody(String contentType, boolean repeatable, List<String> supported) {
            this.contentType = contentType;
            this.repeatable = repeatable;
            this.supported = supported;
            bodies.add(this);
        }

        @Override
        public void writeTo(OutputStream _output) {}

        @Override
        public String contentType() {
            return contentType;
        }

        @Override
        public boolean repeatable() {
            return repeatable;
        }

        @Override
        public List<String> supportedContentTypes() {
            return supported;
        }

        @Override
        public Optional<RequestBody> withContentType(String value) {
            return supported.contains(value) && !unencodable.contains(value)
                    ? Optional.of(new NegotiableBody(value, repeatable, supported))
                    : Optional.empty();
        }

        @Override
        public void close() {
            closed = true;
        }
    }

    private static final class RecordingChannel implements Channel {
        private final Queue<Supplier<ListenableFuture<Response>>> responses = new ArrayDeque<>();
        private final List<String> sentContentTypes = new ArrayList<>();

        void respond(Response response) {
            responses.add(() -> Futures.immediateFuture(response));
        }

        void fail(Supplier<Throwable> failure) {
            responses.add(() -> Futures.immediateFailedFuture(failure.get()));
        }

        @Override
        public ListenableFuture<Response> execute(Endpoint _endpoint, Request request) {
            sentContentTypes.add(request.body().orElseThrow().contentType());
            return responses.remove().get();
        }
    }
}
