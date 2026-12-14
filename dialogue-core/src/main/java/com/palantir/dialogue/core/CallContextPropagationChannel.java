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

import com.google.common.collect.ImmutableList;
import com.google.common.util.concurrent.ListenableFuture;
import com.palantir.callcontext.CallContext;
import com.palantir.dialogue.EndpointChannel;
import com.palantir.dialogue.Request;
import com.palantir.dialogue.Response;
import org.jspecify.annotations.Nullable;

/**
 * Encodes an allowlisted set of {@link CallContext.WireKey}s from {@link CallContext#current()} onto outbound
 * requests.
 */
final class CallContextPropagationChannel implements EndpointChannel {

    private final EndpointChannel delegate;
    private final ImmutableList<CallContext.WireKey<?>> keys;

    static EndpointChannel create(EndpointChannel delegate, ImmutableList<CallContext.WireKey<?>> keys) {
        if (keys.isEmpty()) {
            return delegate;
        }
        return new CallContextPropagationChannel(delegate, keys);
    }

    private CallContextPropagationChannel(EndpointChannel delegate, ImmutableList<CallContext.WireKey<?>> keys) {
        this.delegate = delegate;
        this.keys = keys;
    }

    @Override
    public ListenableFuture<Response> execute(Request request) {
        CallContext context = CallContext.current();
        if (context == CallContext.empty()) {
            return delegate.execute(request);
        }
        LazyRequestHeaderWriter writer = new LazyRequestHeaderWriter(request);
        context.encodeToRequest(keys, writer, LazyRequestHeaderWriter::setHeader);
        return delegate.execute(writer.buildOrOriginal());
    }

    @Override
    public String toString() {
        return "CallContextPropagationChannel{keys=" + keys + ", delegate=" + delegate + '}';
    }

    private static final class LazyRequestHeaderWriter {
        private final Request original;

        private Request.@Nullable Builder builder;

        private LazyRequestHeaderWriter(Request original) {
            this.original = original;
        }

        void setHeader(String headerName, String headerValue) {
            if (builder == null) {
                builder = Request.builder().from(original);
            }
            builder.putHeaderParams(headerName, headerValue);
        }

        Request buildOrOriginal() {
            return builder == null ? original : builder.build();
        }
    }
}
