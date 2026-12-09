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

package com.palantir.dialogue;

import com.google.common.collect.ImmutableList;
import com.palantir.logsafe.Arg;
import com.palantir.logsafe.Preconditions;
import com.palantir.logsafe.Safe;
import com.palantir.logsafe.SafeArg;
import com.palantir.logsafe.SafeLoggable;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * Thrown by {@link RequestBody#writeTo(java.io.OutputStream)} when its content cannot be written as its
 * {@link RequestBody#contentType()}, even though the same content can be written as another of its
 * {@link RequestBody#supportedContentTypes()}. Callers may resend the body it was derived from.
 *
 * <p>The server may still receive what was written before this is thrown, so it must not be thrown unless that cannot
 * be parsed as a complete body, empty bodies included. For example, a SMILE body that has written its header but no
 * complete value.
 */
public final class UnencodableRequestBodyException extends RuntimeException implements SafeLoggable {
    private static final String MESSAGE = "Request body cannot be written as its content type";

    private final String contentType;
    private final List<Arg<?>> args;

    public UnencodableRequestBodyException(@Safe String contentType, @Nullable Throwable cause) {
        super(MESSAGE + ": {contentType=" + contentType + '}', cause);
        this.contentType = Preconditions.checkNotNull(contentType, "contentType is required");
        this.args = ImmutableList.of(SafeArg.of("contentType", contentType));
    }

    /** The content type the body could not be written as. */
    @Safe
    public String contentType() {
        return contentType;
    }

    @Override
    public String getLogMessage() {
        return MESSAGE;
    }

    @Override
    public List<Arg<?>> getArgs() {
        return args;
    }
}
