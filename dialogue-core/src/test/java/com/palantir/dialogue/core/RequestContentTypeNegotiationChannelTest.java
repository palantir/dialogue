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
import com.google.common.collect.ListMultimap;
import com.google.common.net.HttpHeaders;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.palantir.dialogue.Channel;
import com.palantir.dialogue.Endpoint;
import com.palantir.dialogue.Request;
import com.palantir.dialogue.RequestBody;
import com.palantir.dialogue.Response;
import com.palantir.dialogue.ResponseAttachments;
import com.palantir.dialogue.TestEndpoint;
import com.palantir.dialogue.TestResponse;
import java.io.IOException;
import java.io.InputStream;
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
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

class RequestContentTypeNegotiationChannelTest {

    private static final String JSON = "application/json";
    private static final String SMILE = "application/x-jackson-smile";
    private static final String CBOR = "application/cbor";
    private static final ImmutableList<String> SUPPORTED = ImmutableList.of(SMILE, JSON, CBOR);

    private final Set<String> unavailable = ConcurrentHashMap.newKeySet();
    private final Set<String> unencodable = ConcurrentHashMap.newKeySet();
    private boolean smileCannotEncode;
    private final RecordingChannel delegate = new RecordingChannel();
    private final ChannelState hostState = new ChannelState();
    private final ChannelState baseUriState = new ChannelState();
    private final Channel channel = RequestContentTypeNegotiationChannel.create(delegate, hostState, baseUriState);

    @Test
    void sendsBodiesAsTheyAreUntilServerAdvertisesSmile() {
        delegate.respond(new TestResponse());
        delegate.respond(new TestResponse().withHeader(HttpHeaders.ACCEPT, JSON + ", " + SMILE));
        delegate.respond(new TestResponse());
        delegate.respond(new TestResponse());
        for (int i = 0; i < 4; i++) {
            execute(request());
        }
        assertThat(delegate.sentContentTypes).containsExactly(JSON, JSON, SMILE, SMILE);
    }

    @Test
    void learnsWithoutCopyingResponseHeaders() {
        HeaderCountingResponse jsonOnly =
                new HeaderCountingResponse(new TestResponse().withHeader(HttpHeaders.ACCEPT, JSON));
        HeaderCountingResponse advertising =
                new HeaderCountingResponse(new TestResponse().withHeader(HttpHeaders.ACCEPT, SMILE));
        delegate.respond(jsonOnly);
        delegate.respond(advertising);
        delegate.respond(new TestResponse());
        for (int i = 0; i < 3; i++) {
            execute(request());
        }
        assertThat(delegate.sentContentTypes).containsExactly(JSON, JSON, SMILE);
        assertThat(jsonOnly.headerMapCalls).isZero();
        assertThat(advertising.headerMapCalls).isZero();
    }

    @Test
    void ignoresAdvertisementsWithoutSmile() {
        delegate.respond(new TestResponse().withHeader(HttpHeaders.ACCEPT, "*/*, application/*"));
        delegate.respond(new TestResponse().withHeader(HttpHeaders.ACCEPT, JSON + ", " + CBOR));
        delegate.respond(new TestResponse().withHeader(HttpHeaders.ACCEPT, JSON + ", " + SMILE + ";q=0"));
        delegate.respond(new TestResponse().withHeader(HttpHeaders.ACCEPT, "Application/X-Jackson-Smile ;q=0.5"));
        delegate.respond(new TestResponse());
        for (int i = 0; i < 5; i++) {
            execute(request());
        }
        assertThat(delegate.sentContentTypes).containsExactly(JSON, JSON, JSON, JSON, SMILE);
    }

    @Test
    void sendsBodiesAsTheyAreForTheLifeOfTheClientOnceServerRejectsSmile() {
        delegate.respond(new TestResponse().withHeader(HttpHeaders.ACCEPT, SMILE));
        TestResponse rejected = unsupportedMediaType();
        delegate.respond(rejected);
        TestResponse resent = new TestResponse().withHeader(HttpHeaders.ACCEPT, SMILE);
        delegate.respond(resent);
        delegate.respond(new TestResponse().withHeader(HttpHeaders.ACCEPT, SMILE));
        delegate.respond(new TestResponse());

        execute(request());
        assertThat(execute(request())).isSameAs(resent);
        assertThat(rejected.isClosed()).isTrue();
        // Later advertisements may come from other servers behind the same address
        execute(request());
        execute(request());
        assertThat(delegate.sentContentTypes).containsExactly(JSON, SMILE, JSON, JSON, JSON);
    }

    @Test
    void returnsUnsupportedMediaTypeOfResentRequestToCaller() {
        delegate.respond(new TestResponse().withHeader(HttpHeaders.ACCEPT, SMILE));
        delegate.respond(unsupportedMediaType());
        TestResponse rejectedAgain = unsupportedMediaType();
        delegate.respond(rejectedAgain);

        execute(request());
        assertThat(execute(request())).isSameAs(rejectedAgain);
        assertThat(delegate.sentContentTypes).containsExactly(JSON, SMILE, JSON);
    }

    @Test
    void propagatesFailuresOfSmileAttempts() {
        delegate.respond(new TestResponse().withHeader(HttpHeaders.ACCEPT, SMILE));
        IOException failure = new IOException("Connection reset");
        delegate.fail(failure);

        execute(request());
        assertThatThrownBy(() -> execute(request())).hasRootCause(failure);
        assertThat(delegate.sentContentTypes).containsExactly(JSON, SMILE);
    }

    @Test
    void propagatesConnectionFailuresWhileWritingSmile() {
        delegate.respond(new TestResponse().withHeader(HttpHeaders.ACCEPT, SMILE));
        execute(request());
        IOException failure = new IOException("Connection reset");
        delegate.connectionFailure = failure;

        assertThatThrownBy(() -> execute(request())).hasRootCause(failure);
        assertThat(delegate.sentContentTypes).containsExactly(JSON, SMILE);
    }

    @Test
    void propagatesConnectionFailuresWhileAnotherRequestStopsTheTypeOfferingSmile() {
        delegate.respond(new TestResponse().withHeader(HttpHeaders.ACCEPT, SMILE));
        execute(request());
        IOException failure = new IOException("Connection reset");
        // Another request of the same type fails to encode while this one is written
        delegate.connectionFailure = failure;
        delegate.beforeWrite = () -> unencodable.add(SMILE);

        assertThatThrownBy(() -> execute(request())).hasRootCause(failure);
        assertThat(delegate.sentContentTypes).containsExactly(JSON, SMILE);
    }

    @Test
    void resendsBodyAsItIsWhenItCannotEncodeItsValueAsSmile() {
        delegate.respond(new TestResponse().withHeader(HttpHeaders.ACCEPT, SMILE));
        TestResponse resent = new TestResponse();
        delegate.respond(resent);
        delegate.respond(new TestResponse());

        execute(request());
        smileCannotEncode = true;
        assertThat(execute(request())).isSameAs(resent);
        // The body no longer offers SMILE
        execute(request());
        assertThat(delegate.sentContentTypes).containsExactly(JSON, SMILE, JSON, JSON);
    }

    @Test
    void sendsBodyAsItIsWhenItCannotBeWrittenAsSmile() {
        delegate.respond(new TestResponse().withHeader(HttpHeaders.ACCEPT, SMILE));
        delegate.respond(new TestResponse());
        execute(request());
        unavailable.add(SMILE);
        execute(request());
        assertThat(delegate.sentContentTypes).containsExactly(JSON, JSON);
    }

    @Test
    void ignoresBodiesThatDoNotPreferSmile() {
        // For example a type that can no longer be written as SMILE, or a client that prefers JSON
        for (List<String> supported : List.of(ImmutableList.of(JSON, CBOR), ImmutableList.of(JSON, SMILE))) {
            HeaderCountingResponse advertising =
                    new HeaderCountingResponse(new TestResponse().withHeader(HttpHeaders.ACCEPT, SMILE));
            delegate.respond(advertising);
            delegate.respond(new TestResponse());
            execute(request(supported));
            execute(request(supported));
            assertThat(advertising.headerCalls).as("%s", supported).isZero();
        }
        assertThat(delegate.sentContentTypes).containsExactly(JSON, JSON, JSON, JSON);
    }

    @Test
    void sendsBodiesThatAreNotJsonAsTheyAre() {
        Request cbor = Request.builder()
                .body(new NegotiableBody(CBOR, true, ImmutableList.of(SMILE, CBOR, JSON)))
                .build();
        HeaderCountingResponse advertising =
                new HeaderCountingResponse(new TestResponse().withHeader(HttpHeaders.ACCEPT, SMILE));
        delegate.respond(advertising);
        delegate.respond(new TestResponse());
        execute(cbor);
        execute(cbor);
        assertThat(advertising.headerCalls).isZero();
        assertThat(delegate.sentContentTypes).containsExactly(CBOR, CBOR);
    }

    @Test
    void doesNotNegotiateWithExplicitBodyHeaders() {
        delegate.respond(new TestResponse().withHeader(HttpHeaders.ACCEPT, SMILE));
        delegate.respond(new TestResponse());
        delegate.respond(new TestResponse());
        execute(request());
        for (String header : List.of(HttpHeaders.CONTENT_TYPE, HttpHeaders.CONTENT_LENGTH)) {
            execute(Request.builder()
                    .from(request())
                    .putHeaderParams(header, "2")
                    .build());
        }
        assertThat(delegate.sentContentTypes).containsExactly(JSON, JSON, JSON);
    }

    @Test
    void doesNotNegotiateNonRepeatableBodies() {
        delegate.respond(new TestResponse().withHeader(HttpHeaders.ACCEPT, SMILE));
        delegate.respond(new TestResponse());
        execute(request());
        execute(Request.builder()
                .body(new NegotiableBody(JSON, false, SUPPORTED))
                .build());
        assertThat(delegate.sentContentTypes).containsExactly(JSON, JSON);
    }

    @Test
    void hostsAndEndpointsLearnIndependently() {
        RecordingChannel otherHost = new RecordingChannel();
        Channel otherHostChannel =
                RequestContentTypeNegotiationChannel.create(otherHost, new ChannelState(), new ChannelState());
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
    void rejectionOverridesAnotherAddressButDoesNotAffectOtherBaseUrisOrEndpoints() {
        Channel anotherAddress =
                RequestContentTypeNegotiationChannel.create(delegate, new ChannelState(), baseUriState);
        Channel anotherBase =
                RequestContentTypeNegotiationChannel.create(delegate, new ChannelState(), new ChannelState());
        for (Channel target : List.of(channel, anotherAddress, anotherBase)) {
            delegate.respond(new TestResponse().withHeader(HttpHeaders.ACCEPT, SMILE));
            Futures.getUnchecked(target.execute(TestEndpoint.POST, request()));
        }
        delegate.respond(new TestResponse().withHeader(HttpHeaders.ACCEPT, SMILE));
        Futures.getUnchecked(channel.execute(TestEndpoint.PUT, request()));

        delegate.respond(unsupportedMediaType());
        delegate.respond(new TestResponse());
        execute(request());
        delegate.respond(new TestResponse());
        Futures.getUnchecked(anotherAddress.execute(TestEndpoint.POST, request()));
        delegate.respond(new TestResponse());
        Futures.getUnchecked(anotherBase.execute(TestEndpoint.POST, request()));
        delegate.respond(new TestResponse());
        Futures.getUnchecked(channel.execute(TestEndpoint.PUT, request()));
        assertThat(delegate.sentContentTypes).containsExactly(JSON, JSON, JSON, JSON, SMILE, JSON, JSON, SMILE, SMILE);
    }

    @Test
    void learnedStateSurvivesRebuildingTheHostChannel() {
        delegate.respond(new TestResponse().withHeader(HttpHeaders.ACCEPT, SMILE));
        delegate.respond(new TestResponse());
        execute(request());
        Futures.getUnchecked(RequestContentTypeNegotiationChannel.create(delegate, hostState, baseUriState)
                .execute(TestEndpoint.POST, request()));
        assertThat(delegate.sentContentTypes).containsExactly(JSON, SMILE);
    }

    @Test
    void canBeDisabled() {
        assertThat(RequestContentTypeNegotiationChannel.create(delegate, hostState, baseUriState, true))
                .isSameAs(delegate);
        assertThat(RequestContentTypeNegotiationChannel.create(delegate, hostState, baseUriState, false))
                .isNotSameAs(delegate);
    }

    @Test
    void advertisesSmile() {
        assertThat(RequestContentTypeNegotiationChannel.advertisesSmile(JSON + ", " + SMILE))
                .isTrue();
        assertThat(RequestContentTypeNegotiationChannel.advertisesSmile(" , Application/X-Jackson-Smile ;q=1"))
                .isTrue();
        assertThat(RequestContentTypeNegotiationChannel.advertisesSmile(SMILE + ";q=0.001"))
                .isTrue();
        assertThat(RequestContentTypeNegotiationChannel.advertisesSmile(SMILE + "; Q=0.0000"))
                .isFalse();
        assertThat(RequestContentTypeNegotiationChannel.advertisesSmile(JSON + ";note=\"foo, " + SMILE + ", bar\""))
                .isFalse();
        assertThat(RequestContentTypeNegotiationChannel.advertisesSmile(SMILE + ";q=bogus"))
                .isFalse();
        assertThat(RequestContentTypeNegotiationChannel.advertisesSmile(SMILE + ";q = 0"))
                .isFalse();
        assertThat(RequestContentTypeNegotiationChannel.advertisesSmile(SMILE + ";version=2"))
                .isFalse();
        assertThat(RequestContentTypeNegotiationChannel.advertisesSmile("*/*, application/*, " + JSON))
                .isFalse();
        assertThat(RequestContentTypeNegotiationChannel.advertisesSmile("")).isFalse();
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
        return new TestResponse().code(415);
    }

    private final class NegotiableBody implements RequestBody {
        private final String contentType;
        private final boolean repeatable;
        private final List<String> supported;

        NegotiableBody(String contentType, boolean repeatable, List<String> supported) {
            this.contentType = contentType;
            this.repeatable = repeatable;
            this.supported = supported;
        }

        @Override
        public void writeTo(OutputStream output) throws IOException {
            output.write(contentType.getBytes(StandardCharsets.UTF_8));
            if (contentType.equals(SMILE) && smileCannotEncode) {
                unencodable.add(SMILE);
                throw new IOException("Cannot encode value as SMILE");
            }
        }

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
            return supported.stream()
                    .filter(value -> !unencodable.contains(value))
                    .toList();
        }

        @Override
        public Optional<RequestBody> withContentType(String value) {
            return supported.contains(value) && !unavailable.contains(value)
                    ? Optional.of(new NegotiableBody(value, repeatable, supported))
                    : Optional.empty();
        }

        @Override
        public void close() {}
    }

    private static final class RecordingChannel implements Channel {
        private final Queue<Supplier<ListenableFuture<Response>>> responses = new ArrayDeque<>();
        private final List<String> sentContentTypes = new ArrayList<>();
        private Runnable beforeWrite = () -> {};
        private @Nullable IOException connectionFailure;

        void respond(Response response) {
            responses.add(() -> Futures.immediateFuture(response));
        }

        void fail(Throwable failure) {
            responses.add(() -> Futures.immediateFailedFuture(failure));
        }

        @Override
        public ListenableFuture<Response> execute(Endpoint _endpoint, Request request) {
            RequestBody body = request.body().orElseThrow();
            sentContentTypes.add(body.contentType());
            try {
                beforeWrite.run();
                body.writeTo(
                        connectionFailure == null
                                ? OutputStream.nullOutputStream()
                                : new OutputStream() {
                                    @Override
                                    public void write(int _value) throws IOException {
                                        throw connectionFailure;
                                    }
                                });
            } catch (IOException | RuntimeException e) {
                return Futures.immediateFailedFuture(e);
            }
            return responses.remove().get();
        }
    }

    private static final class HeaderCountingResponse implements Response {
        private final Response delegate;
        private int headerCalls;
        private int headerMapCalls;

        HeaderCountingResponse(Response delegate) {
            this.delegate = delegate;
        }

        @Override
        public InputStream body() {
            return delegate.body();
        }

        @Override
        public int code() {
            return delegate.code();
        }

        @Override
        public ListMultimap<String, String> headers() {
            headerCalls++;
            headerMapCalls++;
            return delegate.headers();
        }

        @Override
        public Optional<String> getFirstHeader(String header) {
            headerCalls++;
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
    }
}
