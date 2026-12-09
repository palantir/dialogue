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

import com.palantir.logsafe.Preconditions;
import java.io.IOException;
import org.apache.hc.core5.http.ClassicHttpRequest;
import org.apache.hc.core5.http.ClassicHttpResponse;
import org.apache.hc.core5.http.HttpEntity;
import org.apache.hc.core5.http.HttpException;
import org.apache.hc.core5.http.HttpHeaders;
import org.apache.hc.core5.http.HttpStatus;
import org.apache.hc.core5.http.Method;
import org.apache.hc.core5.http.ParseException;
import org.apache.hc.core5.http.io.HttpClientConnection;
import org.apache.hc.core5.http.io.HttpResponseInformationCallback;
import org.apache.hc.core5.http.io.entity.EntityUtils;
import org.apache.hc.core5.http.protocol.HttpContext;

/**
 * Adds the provider's credential to every CONNECT. Apache's challenge-driven proxy authentication can't do this,
 * and ConnectExec strips {@code Proxy-Authorization} from the CONNECT before it reaches the executor.
 */
final class ProxyAuthorizingHttpRequestExecutor extends RequestNotSentDetectingHttpRequestExecutor {
    private static final int MAX_RESPONSE_BODY_LENGTH = 4096;

    private final ProxyAuthorizationProvider provider;

    ProxyAuthorizingHttpRequestExecutor(ProxyAuthorizationProvider provider) {
        this.provider = Preconditions.checkNotNull(provider, "ProxyAuthorizationProvider is required");
    }

    @Override
    public ClassicHttpResponse execute(
            ClassicHttpRequest request,
            HttpClientConnection conn,
            HttpResponseInformationCallback informationCallback,
            HttpContext context)
            throws IOException, HttpException {
        if (!Method.CONNECT.isSame(request.getMethod())) {
            return super.execute(request, conn, informationCallback, context);
        }
        String proxyAuthorization =
                Preconditions.checkNotNull(provider.proxyAuthorization(), "proxyAuthorization returned null");
        request.setHeader(HttpHeaders.PROXY_AUTHORIZATION, proxyAuthorization);
        ClassicHttpResponse response = super.execute(request, conn, informationCallback, context);
        // Other refusals keep Apache's behaviour of returning the proxy's response as the target's, so a 403 is
        // still not retried while a 407 is retried with the provider's fresh value.
        if (response.getCode() != HttpStatus.SC_PROXY_AUTHENTICATION_REQUIRED) {
            return response;
        }
        ProxyConnectRefusedException refusal = new ProxyConnectRefusedException(readBody(response.getEntity()));
        try {
            provider.onProxyAuthorizationRejected(proxyAuthorization);
        } catch (RuntimeException e) {
            refusal.addSuppressed(e);
        }
        throw refusal;
    }

    /** An unreadable body must not hide the refusal. */
    private static String readBody(HttpEntity entity) {
        if (entity == null) {
            return "";
        }
        try {
            return EntityUtils.toString(entity, MAX_RESPONSE_BODY_LENGTH);
        } catch (IOException | ParseException | IllegalArgumentException e) {
            // An unknown charset throws IllegalArgumentException, not ParseException.
            return "";
        }
    }
}
