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

import java.io.IOException;

/**
 * Supplies the {@code Proxy-Authorization} value for each CONNECT, sent before the proxy asks for it. Use this
 * instead of static proxy credentials when the credential changes over time, or when the proxy expects it on the
 * first CONNECT rather than answering with a 407 challenge.
 * <p>
 * The provider is only called when a tunnel is opened. Pooled tunnels are reused without calling it again.
 */
public interface ProxyAuthorizationProvider {

    /**
     * Returns the full header value, including the scheme, for example {@code Bearer <token>}. Called on every
     * CONNECT, so cache expensive credentials. An {@link IOException} fails the request as retryable.
     */
    String proxyAuthorization() throws IOException;

    /**
     * Called with the rejected value when the proxy answered a CONNECT with 407, so that the next
     * {@link #proxyAuthorization()} can return a fresh value. The request fails with
     * {@link ProxyConnectRefusedException}, which Dialogue's retries treat like any other {@link IOException}. An
     * exception thrown here is attached to that failure as suppressed rather than replacing it.
     */
    default void onProxyAuthorizationRejected(String _rejectedValue) {}
}
