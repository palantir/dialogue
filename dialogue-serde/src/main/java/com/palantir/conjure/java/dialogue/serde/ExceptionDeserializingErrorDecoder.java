/*
 * (c) Copyright 2025 Palantir Technologies Inc. All rights reserved.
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

package com.palantir.conjure.java.dialogue.serde;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.google.common.annotations.VisibleForTesting;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.net.HttpHeaders;
import com.google.common.primitives.Longs;
import com.palantir.conjure.java.api.errors.AbstractSerializableError;
import com.palantir.conjure.java.api.errors.QosException;
import com.palantir.conjure.java.api.errors.QosReason;
import com.palantir.conjure.java.api.errors.QosReasons;
import com.palantir.conjure.java.api.errors.QosReasons.QosResponseDecodingAdapter;
import com.palantir.conjure.java.api.errors.RemoteException;
import com.palantir.conjure.java.api.errors.SerializableError;
import com.palantir.conjure.java.api.errors.UnknownRemoteException;
import com.palantir.conjure.java.dialogue.serde.Encoding.Deserializer;
import com.palantir.dialogue.ExceptionDeserializerArgs.ErrorExceptionPair;
import com.palantir.dialogue.Response;
import com.palantir.dialogue.TypeMarker;
import com.palantir.logsafe.Arg;
import com.palantir.logsafe.SafeArg;
import com.palantir.logsafe.SafeLoggable;
import com.palantir.logsafe.UnsafeArg;
import com.palantir.logsafe.exceptions.SafeExceptions;
import com.palantir.logsafe.exceptions.SafeRuntimeException;
import com.palantir.logsafe.logger.SafeLogger;
import com.palantir.logsafe.logger.SafeLoggerFactory;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Type;
import java.net.MalformedURLException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import org.jspecify.annotations.Nullable;

/**
 * Extracts the error from a {@link Response}.
 * <p>If the response body is an error, and the error's name is one of the errors registered for the endpoint, this
 * class attempts to deserialize the {@link Response} body as JSON, to the error type, and returns the corresponding
 * exception. Otherwise, it returns a {@link RemoteException}, or an {@link UnknownRemoteException} if the
 * {@link Response} does not adhere to the expected format.
 *
 * <p>Errors are only resolved when an error response arrives: most endpoints never see most of their errors, so binding
 * an endpoint doesn't build anything for them. Jackson caches what it builds for each error type in the shared mapper.
 */
final class ExceptionDeserializingErrorDecoder {
    private static final SafeLogger log = SafeLoggerFactory.get(ExceptionDeserializingErrorDecoder.class);
    // Errors are currently expected to be JSON objects. See
    // https://palantir.github.io/conjure/#/docs/spec/wire?id=_55-conjure-errors. As there is greater adoption of
    // endpoint associated errors and larger parameters, we may be interested in supporting SMILE/CBOR for more
    // performant handling of larger paramater payloads.
    private static final Encoding JSON_ENCODING = Encodings.json();
    private static final Deserializer<NamedError> NAMED_ERROR_DESERIALIZER =
            JSON_ENCODING.deserializer(TypeMarker.of(NamedError.class));
    private static final Deserializer<SerializableError> SERIALIZABLE_ERROR_DESERIALIZER =
            JSON_ENCODING.deserializer(TypeMarker.of(SerializableError.class));

    private ExceptionDeserializingErrorDecoder() {}

    static boolean isError(Response response) {
        return 300 <= response.code() && response.code() <= 599;
    }

    /** Returns the exception for an error response, given the endpoint's errors by name, which may be empty. */
    static RuntimeException decode(Response response, ImmutableMap<String, ErrorExceptionPair<?, ?>> errors) {
        if (log.isDebugEnabled()) {
            log.debug("Received an error response", diagnosticArgs(response));
        }
        RuntimeException result = decodeInternal(response, errors);
        result.addSuppressed(diagnostic(response));
        return result;
    }

    private static RuntimeException decodeInternal(
            Response response, ImmutableMap<String, ErrorExceptionPair<?, ?>> errors) {
        // Check if the response code indicates an error, and if so, handle it accordingly.
        int code = response.code();
        switch (code) {
            case 308 -> {
                Optional<String> location = response.getFirstHeader(HttpHeaders.LOCATION);
                if (location.isPresent()) {
                    String locationHeader = location.get();
                    try {
                        UnknownRemoteException remoteException = new UnknownRemoteException(code, "");
                        remoteException.initCause(
                                QosException.retryOther(qosReason(response), new URL(locationHeader)));
                        return remoteException;
                    } catch (MalformedURLException e) {
                        log.error(
                                "Failed to parse location header for QosException.RetryOther",
                                UnsafeArg.of("locationHeader", locationHeader),
                                e);
                    }
                } else {
                    log.error("Retrieved HTTP status code 308 without Location header, cannot perform "
                            + "redirect. This appears to be a server-side protocol violation.");
                }
            }
            case 429 -> {
                return response.getFirstHeader(HttpHeaders.RETRY_AFTER)
                        .map(Longs::tryParse)
                        .map(Duration::ofSeconds)
                        .map(duration -> QosException.throttle(qosReason(response), duration))
                        .orElseGet(() -> QosException.throttle(qosReason(response)));
            }
            case 503 -> {
                return QosException.unavailable(qosReason(response));
            }
        }

        byte[] body;
        try (InputStream bodyStream = response.body()) {
            body = bodyStream.readAllBytes();
        } catch (NullPointerException | IOException e) {
            UnknownRemoteException exception = new UnknownRemoteException(code, "<unparseable>");
            exception.initCause(e);
            return exception;
        }

        String stringBody = null;
        if (log.isDebugEnabled()) {
            stringBody = new String(body, StandardCharsets.UTF_8);
            log.debug("Read error response body", UnsafeArg.of("body", stringBody));
        }

        Optional<String> contentType = response.getFirstHeader(HttpHeaders.CONTENT_TYPE);
        if (contentType.isEmpty() || !Encodings.matchesContentType(JSON_ENCODING.getContentType(), contentType.get())) {
            if (stringBody == null) {
                // Only convert to string if we haven't already done so
                stringBody = new String(body, StandardCharsets.UTF_8);
            }
            if (log.isDebugEnabled()) {
                log.debug(
                        "Error response body had missing or non-JSON content-type, cannot deserialize error",
                        UnsafeArg.of("contentType", contentType.orElse("<missing>")),
                        UnsafeArg.of("body", stringBody));
            }
            return new UnknownRemoteException(code, stringBody);
        }

        try {
            return jsonExceptionFromBody(body, code, errors);
        } catch (Exception e) {
            if (stringBody == null) {
                // Only convert to string if we haven't already done so
                stringBody = new String(body, StandardCharsets.UTF_8);
            }
            UnknownRemoteException unknownRemoteException = new UnknownRemoteException(code, stringBody);
            unknownRemoteException.initCause(e);
            return unknownRemoteException;
        }
    }

    private static RemoteException jsonExceptionFromBody(
            byte[] body, int code, ImmutableMap<String, ErrorExceptionPair<?, ?>> errors) throws IOException {
        String errorName = extractErrorName(body);
        if (errorName == null) {
            // Per the Conjure spec, errorName is required. We fall back to creating a RemoteException to handle
            // legacy errors that used a "message" field instead of "errorName".
            log.debug("Could not find errorName field in error response body - falling back to RemoteException");
            return createRemoteException(body, code);
        }
        ErrorExceptionPair<?, ?> error = errors.get(errorName);
        if (error == null) {
            if (log.isDebugEnabled()) {
                log.debug(
                        "No deserializer found for error name - falling back to RemoteException",
                        SafeArg.of("errorName", errorName));
            }
            return createRemoteException(body, code);
        }
        // Attempt to deserialize the error using the deserializer for the specific exception type.
        try {
            return deserializeException(error, body, code);
        } catch (Exception e) {
            // If we're unable to deserialize the error as JSON, throw a RemoteException.
            if (log.isDebugEnabled()) {
                log.debug(
                        "Failed to deserialize error response as exception - falling back to RemoteException",
                        SafeArg.of("errorName", errorName),
                        e);
            }
            return createRemoteException(body, code);
        }
    }

    // RemoteExceptions constructible from a serializable error MUST have a constructor that takes such an error as the
    // first argument and an integer http status code as the second argument.
    private static RemoteException deserializeException(ErrorExceptionPair<?, ?> error, byte[] body, int code)
            throws IOException {
        AbstractSerializableError<?> serializableError =
                JSON_ENCODING.deserializer(error.errorType()).deserialize(new ByteArrayInputStream(body));
        try {
            return (RemoteException) exceptionClass(error.exceptionType().getType())
                    .getConstructor(serializableError.getClass(), int.class)
                    .newInstance(serializableError, code);
        } catch (ReflectiveOperationException e) {
            throw new SafeRuntimeException(
                    "Failed to construct exception using a constructor which has an AbstractSerializableError as "
                            + "the first argument and an integer http status code as the second argument",
                    e,
                    SafeArg.of("exceptionType", error.exceptionType().getType()),
                    SafeArg.of("error", serializableError.getClass().getSimpleName()));
        }
    }

    // Uses the registered class when there is one, since looking it up by name only finds classes that dialogue-serde's
    // class loader can see.
    private static Class<?> exceptionClass(Type exceptionType) throws ClassNotFoundException {
        if (exceptionType instanceof Class<?> exceptionClass) {
            return exceptionClass;
        }
        return Class.forName(exceptionType.getTypeName());
    }

    private static RemoteException createRemoteException(byte[] body, int code) throws IOException {
        SerializableError serializableError =
                SERIALIZABLE_ERROR_DESERIALIZER.deserialize(new ByteArrayInputStream(body));
        return new RemoteException(serializableError, code);
    }

    static ResponseDiagnostic diagnostic(Response response) {
        return new ResponseDiagnostic(diagnosticArgs(response));
    }

    static ImmutableList<Arg<?>> diagnosticArgs(Response response) {
        ImmutableList.Builder<Arg<?>> args = ImmutableList.<Arg<?>>builder().add(SafeArg.of("status", response.code()));
        recordHeader(HttpHeaders.SERVER, response, args);
        recordHeader(HttpHeaders.CONTENT_TYPE, response, args);
        recordHeader(HttpHeaders.CONTENT_LENGTH, response, args);
        recordHeader(HttpHeaders.CONNECTION, response, args);
        recordHeader(HttpHeaders.DATE, response, args);
        recordHeader("x-envoy-response-flags", response, args);
        recordHeader("x-envoy-response-code-details", response, args);
        recordHeader("Response-Flags", response, args);
        recordHeader("Response-Code-Details", response, args);
        // Retries were already exhausted at or below the server; servers read this to tell their own callers.
        recordHeader("Dialogue-Retries-Exhausted", response, args);
        // Set by this client rather than the server, when it has exhausted its own retries.
        recordHeader("Dialogue-Retries-Failed-Attempts", response, args);
        recordHeader("Dialogue-Retries-Duration-Millis", response, args);
        return args.build();
    }

    private static void recordHeader(String header, Response response, ImmutableList.Builder<Arg<?>> args) {
        response.getFirstHeader(header).ifPresent(server -> args.add(SafeArg.of(header, server)));
    }

    @VisibleForTesting
    static final class ResponseDiagnostic extends RuntimeException implements SafeLoggable {

        @VisibleForTesting
        static final String SAFE_MESSAGE = "Response Diagnostic Information";

        private final ImmutableList<Arg<?>> args;

        ResponseDiagnostic(ImmutableList<Arg<?>> args) {
            super(SafeExceptions.renderMessage(SAFE_MESSAGE, args.toArray(new Arg<?>[0])));
            this.args = args;
        }

        @Override
        public String getLogMessage() {
            return SAFE_MESSAGE;
        }

        @Override
        public List<Arg<?>> getArgs() {
            return args;
        }

        @Override
        @SuppressWarnings("UnsynchronizedOverridesSynchronized") // nop
        public Throwable fillInStackTrace() {
            // no-op: stack trace generation is expensive, this type exists
            // to simply associate diagnostic information with a failure.
            return this;
        }
    }

    private static QosReason qosReason(Response response) {
        return QosReasons.parseFromResponse(response, DialogueQosResponseDecodingAdapter.INSTANCE);
    }

    private enum DialogueQosResponseDecodingAdapter implements QosResponseDecodingAdapter<Response> {
        INSTANCE;

        @Override
        public Optional<String> getFirstHeader(Response response, String headerName) {
            return response.getFirstHeader(headerName);
        }
    }

    private static @Nullable String extractErrorName(byte[] body) {
        try {
            NamedError namedError = NAMED_ERROR_DESERIALIZER.deserialize(new ByteArrayInputStream(body));
            if (namedError == null) {
                return null;
            }
            return namedError.errorName();
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    record NamedError(@JsonProperty("errorName") String errorName) {}
}
