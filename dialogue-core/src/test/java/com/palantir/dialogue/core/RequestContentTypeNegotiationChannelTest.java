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

import com.google.common.collect.ImmutableList;
import com.google.common.net.HttpHeaders;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.palantir.dialogue.EndpointChannel;
import com.palantir.dialogue.Request;
import com.palantir.dialogue.RequestBody;
import com.palantir.dialogue.Response;
import com.palantir.dialogue.TestEndpoint;
import com.palantir.dialogue.TestResponse;
import java.io.OutputStream;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Queue;
import org.junit.jupiter.api.Test;

class RequestContentTypeNegotiationChannelTest {

    private static final String JSON = "application/json";
    private static final String SMILE = "application/x-jackson-smile";
    private static final String CBOR = "application/cbor";
    private static final ImmutableList<String> SUPPORTED = ImmutableList.of(SMILE, JSON, CBOR);

    private final RecordingChannel delegate = new RecordingChannel();
    private final EndpointChannel channel = RequestContentTypeNegotiationChannel.create(delegate, TestEndpoint.POST);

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
        delegate.respond(
                new TestResponse().withHeader(HttpHeaders.ACCEPT, "*/*, application/*, Application/CBOR;q=0.5"));
        delegate.respond(new TestResponse());
        execute(request());
        execute(request());
        // CBOR is the only concrete match, and JSON is not advertised
        assertThat(delegate.sentContentTypes).containsExactly(JSON, CBOR);
    }

    @Test
    void fallsBackAndDisablesOnUnsupportedMediaType() {
        delegate.respond(new TestResponse().withHeader(HttpHeaders.ACCEPT, SMILE));
        TestResponse rejected = new TestResponse().code(415);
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
        assertThat(RequestContentTypeNegotiationChannel.parseAccept(
                        ImmutableList.of("application/json, application/x-jackson-smile ;q=1", " ,text/*", "*/*")))
                .containsExactly(JSON, SMILE);
    }

    private Response execute(Request request) {
        return Futures.getUnchecked(channel.execute(request));
    }

    private static Request request() {
        return Request.builder().body(new NegotiableBody(JSON, true)).build();
    }

    private static final class NegotiableBody implements RequestBody {
        private final String contentType;
        private final boolean repeatable;

        NegotiableBody(String contentType, boolean repeatable) {
            this.contentType = contentType;
            this.repeatable = repeatable;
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
            return SUPPORTED;
        }

        @Override
        public Optional<RequestBody> withContentType(String value) {
            return SUPPORTED.contains(value) ? Optional.of(new NegotiableBody(value, repeatable)) : Optional.empty();
        }

        @Override
        public void close() {}
    }

    private static final class RecordingChannel implements EndpointChannel {
        private final Queue<Response> responses = new ArrayDeque<>();
        private final List<String> sentContentTypes = new ArrayList<>();

        void respond(Response response) {
            responses.add(response);
        }

        @Override
        public ListenableFuture<Response> execute(Request request) {
            sentContentTypes.add(request.body().orElseThrow().contentType());
            return Futures.immediateFuture(responses.remove());
        }
    }
}
