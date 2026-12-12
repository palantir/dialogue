/*
 * (c) Copyright 2019 Palantir Technologies Inc. All rights reserved.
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

import java.io.Closeable;
import java.io.IOException;
import java.io.OutputStream;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;

public interface RequestBody extends Closeable {

    /** The content of this request body, possibly empty. */
    void writeTo(OutputStream output) throws IOException;

    /** A HTTP/Conjure content type (e.g., "application/json") indicating the type of content. */
    String contentType();

    /** Returns <pre>true</pre> if {@link #writeTo(OutputStream)} may be invoked multiple times. */
    boolean repeatable();

    /** Returns the content length, if known. */
    default OptionalLong contentLength() {
        return OptionalLong.empty();
    }

    /**
     * Content types this body can be written as using {@link #withContentType(String)}, most preferred first. When
     * non-empty, this includes {@link #contentType()}. Empty when the body can only be written as
     * {@link #contentType()}. The returned list is immutable, though later calls may return a different one.
     *
     * <p>Channels use this to switch to a more efficient request encoding once the server advertises support for it.
     */
    default List<String> supportedContentTypes() {
        return List.of();
    }

    /**
     * Returns a body with the same content written as {@code contentType}, or empty if {@code contentType} is not one of
     * the {@link #supportedContentTypes()}. Returns this body if it is already written as {@code contentType}.
     *
     * <p>The returned body is valid until this body is closed, and closing this body releases both. Writing it leaves
     * this body writable, so a caller can still send this body if the server rejects the returned one.
     *
     * <p>If the requested encoding cannot represent the value, the writer can remove that encoding from this
     * body's {@link #supportedContentTypes()} before throwing. This allows the channel to retry the original
     * body after aborting the failed write. A transport failure does not indicate an unsupported encoding.
     */
    default Optional<RequestBody> withContentType(String contentType) {
        return Optional.empty();
    }

    /**
     * Closes this {@link RequestBody} and releases all resources. Calling {@link #close()} should never throw,
     * preferring to catch and log.
     */
    @Override
    void close();
}
