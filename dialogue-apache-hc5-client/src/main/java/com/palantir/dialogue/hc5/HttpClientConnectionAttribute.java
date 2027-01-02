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

package com.palantir.dialogue.hc5;

import org.apache.hc.core5.http.io.HttpClientConnection;
import org.apache.hc.core5.http.protocol.HttpContext;
import org.jspecify.annotations.Nullable;

/** Exposes the connection used by an exchange, which {@code ExecRuntime} does not provide access to. */
final class HttpClientConnectionAttribute {

    private static final String ATTRIBUTE = "dialogueHttpClientConnection";

    static void set(HttpContext context, HttpClientConnection connection) {
        context.setAttribute(ATTRIBUTE, connection);
    }

    /**
     * Returns the connection most recently used with this context. Connections are pooled, so callers must not modify
     * the result after the exchange has released its endpoint.
     */
    @Nullable
    static HttpClientConnection get(HttpContext context) {
        Object result = context.getAttribute(ATTRIBUTE);
        if (result instanceof HttpClientConnection connection) {
            return connection;
        }
        return null;
    }

    private HttpClientConnectionAttribute() {}
}
