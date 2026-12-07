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

import com.palantir.logsafe.Arg;
import com.palantir.logsafe.SafeArg;
import com.palantir.logsafe.SafeLoggable;
import java.io.IOException;
import java.util.List;

/**
 * The proxy answered the CONNECT with a status other than 200, so the request never reached the target. Only thrown
 * by clients built with a {@link ProxyAuthorizationProvider}. Without one, Apache returns the proxy's response as if
 * the target had sent it.
 */
public final class ProxyConnectRefusedException extends IOException implements SafeLoggable {
    private static final String MESSAGE = "Proxy refused the CONNECT request";

    private final int statusCode;
    private final String responseBody;

    ProxyConnectRefusedException(int statusCode, String responseBody) {
        super(MESSAGE + ": {statusCode=" + statusCode + "}");
        this.statusCode = statusCode;
        this.responseBody = responseBody;
    }

    public int statusCode() {
        return statusCode;
    }

    /**
     * The start of the proxy's response body, which may help diagnose the refusal. Empty when the
     * response had no body or it could not be read. Not safe to log.
     */
    public String responseBody() {
        return responseBody;
    }

    @Override
    public String getLogMessage() {
        return MESSAGE;
    }

    @Override
    public List<Arg<?>> getArgs() {
        return List.of(SafeArg.of("statusCode", statusCode));
    }
}
