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

package com.palantir.conjure.java.dialogue.serde;

import com.fasterxml.jackson.core.JsonGenerationException;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.CaffeineSpec;
import com.github.benmanes.caffeine.cache.LoadingCache;
import com.google.common.base.Suppliers;
import com.google.common.base.Throwables;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.Lists;
import com.google.common.net.HttpHeaders;
import com.palantir.dialogue.BinaryRequestBody;
import com.palantir.dialogue.BodySerDe;
import com.palantir.dialogue.Deserializer;
import com.palantir.dialogue.ExceptionDeserializerArgs;
import com.palantir.dialogue.ExceptionDeserializerArgs.ErrorExceptionPair;
import com.palantir.dialogue.RequestBody;
import com.palantir.dialogue.Response;
import com.palantir.dialogue.Serializer;
import com.palantir.dialogue.TypeMarker;
import com.palantir.dialogue.UnencodableRequestBodyException;
import com.palantir.logsafe.Preconditions;
import com.palantir.logsafe.SafeArg;
import com.palantir.logsafe.UnsafeArg;
import com.palantir.logsafe.exceptions.SafeIllegalArgumentException;
import com.palantir.logsafe.exceptions.SafeRuntimeException;
import com.palantir.logsafe.exceptions.SafeUncheckedIoException;
import com.palantir.logsafe.logger.SafeLogger;
import com.palantir.logsafe.logger.SafeLoggerFactory;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import org.jspecify.annotations.Nullable;

/** Package private internal API. */
final class ConjureBodySerDe implements BodySerDe {

    private static final SafeLogger log = SafeLoggerFactory.get(ConjureBodySerDe.class);
    private final List<Encoding> encodingsSortedByWeight;
    private final Encoding defaultEncoding;
    private final Deserializer<InputStream> binaryInputStreamDeserializer;
    private final Deserializer<Optional<InputStream>> optionalBinaryInputStreamDeserializer;
    private final Deserializer<Void> emptyBodyDeserializer;
    private final LoadingCache<Type, Serializer<?>> serializers;
    private final LoadingCache<Type, Deserializer<?>> deserializers;

    /**
     * Selects the first (based on input order) of the provided encodings that
     * {@link Encoding#supportsContentType supports} the serialization format {@link HttpHeaders#ACCEPT accepted}
     * by a given request, or the first serializer if no such serializer can be found.
     */
    ConjureBodySerDe(
            List<WeightedEncoding> rawEncodings,
            EmptyContainerDeserializer emptyContainerDeserializer,
            CaffeineSpec cacheSpec) {
        List<WeightedEncoding> encodings = decorateEncodings(rawEncodings);
        this.encodingsSortedByWeight = sortByWeight(encodings);
        Preconditions.checkArgument(encodings.size() > 0, "At least one Encoding is required");
        this.defaultEncoding = encodings.get(0).encoding();
        this.binaryInputStreamDeserializer = withoutErrors(new EncodingDeserializerRegistry<>(
                ImmutableList.of(BinaryEncoding.INSTANCE), emptyContainerDeserializer, BinaryEncoding.MARKER));
        this.optionalBinaryInputStreamDeserializer = withoutErrors(new EncodingDeserializerRegistry<>(
                ImmutableList.of(BinaryEncoding.INSTANCE), emptyContainerDeserializer, BinaryEncoding.OPTIONAL_MARKER));
        this.emptyBodyDeserializer = withoutErrors(new EmptyBodyDeserializer());
        // Class unloading: Not supported, Jackson keeps strong references to the types
        // it sees: https://github.com/FasterXML/jackson-databind/issues/489
        this.serializers = Caffeine.from(cacheSpec)
                .build(type -> new EncodingSerializerRegistry<>(
                        defaultEncoding, encodingsSortedByWeight, TypeMarker.of(type)));
        this.deserializers = Caffeine.from(cacheSpec)
                .build(type -> withoutErrors(new EncodingDeserializerRegistry<>(
                        encodingsSortedByWeight, emptyContainerDeserializer, TypeMarker.of(type))));
    }

    private static <T> Deserializer<T> withoutErrors(Deserializer<T> deserializer) {
        return new ErrorDecodingDeserializer<>(deserializer, ImmutableMap.of());
    }

    /**
     * Wraps a deserializer this already returns, so error responses throw the endpoint's exceptions. It wraps the
     * cached deserializer rather than building a new one, which also keeps it from being collected while the binding is
     * in use.
     */
    private static <T> Deserializer<T> withErrors(Deserializer<T> deserializer, ExceptionDeserializerArgs<T> args) {
        if (args.errorNameToExceptionTypeMarkers().isEmpty()) {
            return deserializer;
        }
        return new ErrorDecodingDeserializer<>(deserializer, args.errorNameToExceptionTypeMarkers());
    }

    private static List<WeightedEncoding> decorateEncodings(List<WeightedEncoding> input) {
        return input.stream()
                .map(weightedEncoding -> WeightedEncoding.of(
                        new LazilyInitializedEncoding(new TracedEncoding(weightedEncoding.encoding())),
                        weightedEncoding.weight()))
                .collect(ImmutableList.toImmutableList());
    }

    @SuppressWarnings("for-rollout:BoxingComparator")
    private ImmutableList<Encoding> sortByWeight(List<WeightedEncoding> encodings) {
        // Use list.sort which guarantees a stable sort, so the original order is preserved
        // when weights are equal.
        List<WeightedEncoding> mutableEncodings = new ArrayList<>(encodings);
        mutableEncodings.sort(Comparator.comparing(WeightedEncoding::weight).reversed());
        return ImmutableList.copyOf(Lists.transform(mutableEncodings, WeightedEncoding::encoding));
    }

    @Override
    @SuppressWarnings("unchecked")
    public <T> Serializer<T> serializer(TypeMarker<T> token) {
        return (Serializer<T>) serializers.get(token.getType());
    }

    @Override
    @SuppressWarnings("unchecked")
    public <T> Deserializer<T> deserializer(TypeMarker<T> token) {
        return (Deserializer<T>) deserializers.get(token.getType());
    }

    @Override
    public <T> Deserializer<T> deserializer(ExceptionDeserializerArgs<T> exceptionDeserializerArgs) {
        return withErrors(deserializer(exceptionDeserializerArgs.returnType()), exceptionDeserializerArgs);
    }

    @Override
    public Deserializer<Void> emptyBodyDeserializer() {
        return emptyBodyDeserializer;
    }

    @Override
    public Deserializer<Void> emptyBodyDeserializer(ExceptionDeserializerArgs<Void> exceptionDeserializerArgs) {
        return withErrors(emptyBodyDeserializer, exceptionDeserializerArgs);
    }

    @Override
    public Deserializer<InputStream> inputStreamDeserializer() {
        return binaryInputStreamDeserializer;
    }

    @Override
    public Deserializer<InputStream> inputStreamDeserializer(
            ExceptionDeserializerArgs<InputStream> exceptionDeserializerArgs) {
        return withErrors(binaryInputStreamDeserializer, exceptionDeserializerArgs);
    }

    @Override
    public Deserializer<Optional<InputStream>> optionalInputStreamDeserializer() {
        return optionalBinaryInputStreamDeserializer;
    }

    @Override
    public Deserializer<Optional<InputStream>> optionalInputStreamDeserializer(
            ExceptionDeserializerArgs<Optional<InputStream>> exceptionDeserializerArgs) {
        return withErrors(optionalBinaryInputStreamDeserializer, exceptionDeserializerArgs);
    }

    @Override
    public RequestBody serialize(BinaryRequestBody value) {
        Preconditions.checkNotNull(value, "A BinaryRequestBody value is required");
        return new RequestBody() {

            @Override
            public void writeTo(OutputStream output) throws IOException {
                value.write(output);
            }

            @Override
            public String contentType() {
                return BinaryEncoding.CONTENT_TYPE;
            }

            @Override
            public boolean repeatable() {
                return value.repeatable();
            }

            @Override
            public void close() {
                try {
                    value.close();
                } catch (IOException | RuntimeException e) {
                    log.warn("Failed to close BinaryRequestBody {}", UnsafeArg.of("body", value), e);
                }
            }
        };
    }

    private static final class EncodingSerializerRegistry<T> implements Serializer<T> {

        private static final SafeLogger log = SafeLoggerFactory.get(EncodingSerializerRegistry.class);

        private final EncodingSerializerContainer<T> defaultEncoding;
        /** All encodings, most preferred first. Includes {@link #defaultEncoding}. */
        private final ImmutableList<EncodingSerializerContainer<T>> encodings;

        /** Content types of the encodings that can still write this type, empty if there is no choice. */
        private volatile ImmutableList<String> supportedContentTypes;

        private final TypeMarker<T> token;

        EncodingSerializerRegistry(
                Encoding defaultEncoding, List<Encoding> encodingsSortedByWeight, TypeMarker<T> token) {
            this.token = token;
            this.defaultEncoding = new EncodingSerializerContainer<>(defaultEncoding, token);
            this.encodings = encodingsSortedByWeight.stream()
                    .map(encoding -> encoding.equals(defaultEncoding)
                            ? this.defaultEncoding
                            : new EncodingSerializerContainer<>(encoding, token))
                    .collect(ImmutableList.toImmutableList());
            this.supportedContentTypes = supportedContentTypes(encodings);
        }

        private static <T> ImmutableList<String> supportedContentTypes(
                ImmutableList<EncodingSerializerContainer<T>> encodings) {
            ImmutableList<String> contentTypes = encodings.stream()
                    .filter(container -> container.encodable)
                    .map(container -> container.encoding.getContentType())
                    .collect(ImmutableList.toImmutableList());
            return contentTypes.size() > 1 ? contentTypes : ImmutableList.of();
        }

        /** Stops offering {@code container}, so callers fall back to the next most preferred encoding. */
        synchronized void markUnencodable(EncodingSerializerContainer<T> container) {
            if (container.encodable) {
                container.encodable = false;
                supportedContentTypes = supportedContentTypes(encodings);
                log.info(
                        "Failed to encode a request body, the type is sent in other encodings from now on",
                        SafeArg.of("contentType", container.encoding.getContentType()),
                        SafeArg.of("type", token));
            }
        }

        @Override
        public RequestBody serialize(T value) {
            Preconditions.checkNotNull(value, "cannot serialize null value");
            return new EncodedRequestBody<>(this, defaultEncoding, value);
        }

        /** Returns the container for {@code contentType}, or null if it is unknown or cannot encode this type. */
        @SuppressWarnings("ForLoopReplaceableByForEach") // performance sensitive code avoids iterator allocation
        @Nullable
        EncodingSerializerContainer<T> container(String contentType) {
            for (int i = 0; i < encodings.size(); i++) {
                EncodingSerializerContainer<T> container = encodings.get(i);
                if (container.encoding.getContentType().equals(contentType)) {
                    return container.encodable ? container : null;
                }
            }
            return null;
        }
    }

    private static final class EncodedRequestBody<T> implements RequestBody {

        private final EncodingSerializerRegistry<T> registry;
        private final EncodingSerializerContainer<T> encoding;
        private final T value;

        EncodedRequestBody(EncodingSerializerRegistry<T> registry, EncodingSerializerContainer<T> encoding, T value) {
            this.registry = registry;
            this.encoding = encoding;
            this.value = value;
        }

        @Override
        public void writeTo(OutputStream output) throws IOException {
            if (encoding == registry.defaultEncoding) {
                encoding.serializer().serialize(value, output);
                return;
            }
            try {
                encoding.serializer().serialize(value, output);
            } catch (IOException | RuntimeException e) {
                if (isUnsupportedByEncoding(e)) {
                    // SMILE and CBOR cannot write raw values, which a type may hold in any of its values. Stop
                    // offering this encoding for the type so the caller resends in the default one.
                    registry.markUnencodable(encoding);
                } else if (!isRejectedByGenerator(e)) {
                    throw e;
                }
                // Generators reject some values the default encoding writes, for example SMILE rejects strings
                // with unpaired surrogates, so only this value is resent in the default encoding. Either way the
                // SMILE generator has written its header and no complete value, which the server cannot parse.
                throw new UnencodableRequestBodyException(contentType(), e);
            }
        }

        @Override
        public String contentType() {
            return encoding.encoding.getContentType();
        }

        @Override
        public boolean repeatable() {
            return true;
        }

        @Override
        public List<String> supportedContentTypes() {
            return registry.supportedContentTypes;
        }

        @Override
        public Optional<RequestBody> withContentType(String contentType) {
            EncodingSerializerContainer<T> container = registry.container(contentType);
            if (container == null) {
                return Optional.empty();
            }
            return Optional.of(container == encoding ? this : new EncodedRequestBody<>(registry, container, value));
        }

        @Override
        public void close() {
            // nop
        }

        @Override
        public String toString() {
            return "EncodedRequestBody{contentType=" + contentType() + '}';
        }
    }

    /**
     * Returns true if the failure comes from the encoding being unable to write the value, which Jackson binary
     * generators signal with {@link UnsupportedOperationException}, often wrapped. Bugs and stream failures fail
     * every encoding alike, so they are not the encoding's fault.
     */
    private static boolean isUnsupportedByEncoding(Throwable throwable) {
        for (Throwable cause : Throwables.getCausalChain(throwable)) {
            if (cause instanceof UnsupportedOperationException) {
                return true;
            }
        }
        return false;
    }

    /**
     * Returns true if a generator rejected the value it was asked to write. Unlike stream failures, the same value may
     * still be written by another encoding.
     */
    private static boolean isRejectedByGenerator(Throwable throwable) {
        for (Throwable cause : Throwables.getCausalChain(throwable)) {
            if (cause instanceof JsonGenerationException) {
                return true;
            }
        }
        return false;
    }

    private static final class EncodingSerializerContainer<T> {

        private final Encoding encoding;
        /**
         * Created on first use by {@link LazilyInitializedEncoding}, so encodings other than the default cost nothing
         * until a server advertises support for them.
         */
        private final Encoding.Serializer<T> serializer;

        /** Cleared once this encoding fails to write a value of the type, which only happens to some values. */
        private volatile boolean encodable = true;

        EncodingSerializerContainer(Encoding encoding, TypeMarker<T> token) {
            this.encoding = encoding;
            this.serializer = encoding.serializer(token);
        }

        Encoding.Serializer<T> serializer() {
            return serializer;
        }
    }

    private static final class EncodingDeserializerRegistry<T> implements Deserializer<T> {

        private static final SafeLogger log = SafeLoggerFactory.get(EncodingDeserializerRegistry.class);
        private final ImmutableList<EncodingDeserializerContainer<T>> encodings;
        private final Optional<String> acceptValue;
        private final Supplier<Optional<T>> emptyInstance;
        private final TypeMarker<T> token;

        EncodingDeserializerRegistry(List<Encoding> encodings, EmptyContainerDeserializer empty, TypeMarker<T> token) {
            this.encodings = encodings.stream()
                    .map(encoding -> new EncodingDeserializerContainer<>(encoding, token))
                    .collect(ImmutableList.toImmutableList());
            this.token = token;
            this.emptyInstance = Suppliers.memoize(() -> empty.tryGetEmptyInstance(token));
            // Encodings are applied to the accept header in the order of preference based on the provided list.
            this.acceptValue =
                    Optional.of(encodings.stream().map(Encoding::getContentType).collect(Collectors.joining(", ")));
        }

        @Override
        public T deserialize(Response response) {
            boolean closeResponse = true;
            try {
                if (response.code() == 204) {
                    // TODO(dfox): what if we get a 204 for a non-optional type???
                    // TODO(dfox): support http200 & body=null
                    // TODO(dfox): what if we were expecting an empty list but got {}?
                    Optional<T> maybeEmptyInstance = emptyInstance.get();
                    if (maybeEmptyInstance.isPresent()) {
                        return maybeEmptyInstance.get();
                    }
                    throw new SafeRuntimeException(
                            "Unable to deserialize non-optional response type from 204", SafeArg.of("type", token));
                }

                Optional<String> contentType = response.getFirstHeader(HttpHeaders.CONTENT_TYPE);
                if (!contentType.isPresent()) {
                    throw new SafeIllegalArgumentException(
                            "Response is missing Content-Type header",
                            SafeArg.of("received", response.headers().keySet()));
                }
                Encoding.Deserializer<T> deserializer = getResponseDeserializer(contentType.get());
                T deserialized = deserializer.deserialize(response.body());
                // deserializer has taken on responsibility for closing the response body
                closeResponse = false;
                return deserialized;
            } catch (IOException e) {
                throw new SafeUncheckedIoException(
                        "Failed to deserialize response stream",
                        e,
                        SafeArg.of("contentType", response.getFirstHeader(HttpHeaders.CONTENT_TYPE)),
                        SafeArg.of("type", token));
            } finally {
                if (closeResponse) {
                    response.close();
                }
            }
        }

        @Override
        public Optional<String> accepts() {
            return acceptValue;
        }

        /** Returns the {@link EncodingDeserializerContainer} to use to deserialize the request body. */
        @SuppressWarnings("ForLoopReplaceableByForEach")
        // performance sensitive code avoids iterator allocation
        Encoding.Deserializer<T> getResponseDeserializer(String contentType) {
            for (int i = 0; i < encodings.size(); i++) {
                EncodingDeserializerContainer<T> container = encodings.get(i);
                if (container.encoding.supportsContentType(contentType)) {
                    return container.deserializer;
                }
            }
            return throwingDeserializer(contentType);
        }

        private Encoding.Deserializer<T> throwingDeserializer(String contentType) {
            return new Encoding.Deserializer<T>() {
                @Override
                public T deserialize(InputStream input) {
                    try {
                        input.close();
                    } catch (RuntimeException | IOException e) {
                        log.warn("Failed to close InputStream", e);
                    }
                    throw new SafeRuntimeException(
                            "Unsupported Content-Type",
                            SafeArg.of("received", contentType),
                            SafeArg.of("supportedEncodings", encodings));
                }
            };
        }
    }

    /** Effectively just a pair. */
    private static final class EncodingDeserializerContainer<T> {

        private final Encoding encoding;
        private final Encoding.Deserializer<T> deserializer;

        EncodingDeserializerContainer(Encoding encoding, TypeMarker<T> token) {
            this.encoding = encoding;
            this.deserializer = encoding.deserializer(token);
        }

        @Override
        public String toString() {
            return "EncodingDeserializerContainer{encoding=" + encoding + ", deserializer=" + deserializer + '}';
        }
    }

    private static final class EmptyBodyDeserializer implements Deserializer<Void> {
        @Override
        @SuppressWarnings("NullAway") // empty body is a special case
        public Void deserialize(Response response) {
            // We should not fail if a server that previously returned nothing starts returning a response
            try (Response unused = response) {
                return null;
            }
        }

        @Override
        public Optional<String> accepts() {
            return Optional.empty();
        }

        @Override
        public String toString() {
            return "EmptyBodyDeserializer{}";
        }
    }

    /**
     * Throws the exception for error responses, decoding them with the endpoint's errors, and leaves every other
     * response to the deserializer it wraps. Every deserializer {@link ConjureBodySerDe} returns is one of these.
     */
    private static final class ErrorDecodingDeserializer<T> implements Deserializer<T> {
        private final Deserializer<T> delegate;
        private final ImmutableMap<String, ErrorExceptionPair<?, ?>> errors;

        ErrorDecodingDeserializer(Deserializer<T> delegate, ImmutableMap<String, ErrorExceptionPair<?, ?>> errors) {
            this.delegate = delegate;
            this.errors = errors;
        }

        @Override
        public T deserialize(Response response) {
            if (ExceptionDeserializingErrorDecoder.isError(response)) {
                try (Response unused = response) {
                    throw ExceptionDeserializingErrorDecoder.decode(response, errors);
                }
            }
            return delegate.deserialize(response);
        }

        @Override
        public Optional<String> accepts() {
            return delegate.accepts();
        }
    }
}
