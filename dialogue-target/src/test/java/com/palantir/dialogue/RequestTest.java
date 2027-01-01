/*
 * (c) Copyright 2020 Palantir Technologies Inc. All rights reserved.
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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.AssertionsForClassTypes.assertThatThrownBy;
import static org.assertj.guava.api.Assertions.assertThat;

import com.google.common.collect.ImmutableListMultimap;
import com.google.common.collect.ImmutableMultimap;
import com.palantir.logsafe.exceptions.SafeNullPointerException;
import com.palantir.tokens.auth.AuthHeader;
import com.palantir.tokens.auth.BearerToken;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;

public final class RequestTest {

    @Test
    public void testRequestHeaderInsensitivity() {
        Request request = Request.builder().putHeaderParams("Foo", "bar").build();
        assertThat(request.headerParams())
                .containsKeys("foo")
                .containsKeys("FOO")
                .containsKeys("Foo");
    }

    @Test
    public void testHeadersAreRedacted() {
        String sentinel = "shouldnotbelogged";
        BearerToken token = BearerToken.valueOf(sentinel);
        Request request = Request.builder()
                .putHeaderParams("authorization", AuthHeader.of(token).toString())
                .putHeaderParams("other", token.toString())
                .build();
        assertThat(request).asString().doesNotContain(sentinel);
    }

    @Test
    void from_method_copies_headers_no_mutation() {
        Request request1 =
                Request.builder().putHeaderParams("Authorization", "foo").build();
        Request request2 = Request.builder().from(request1).build();
        assertThat(request2.headerParams())
                .describedAs("Re-using the exact same underlying instance is a safe optimization because Requests are"
                        + " immutable")
                .isSameAs(request1.headerParams());
    }

    @Test
    void from_method_copies_headers_with_mutation() {
        Request request1 = Request.builder()
                .putHeaderParams("Authorization", "foo")
                .putHeaderParams("accept-encoding", "bar")
                .build();
        Request request2 = Request.builder()
                .from(request1)
                .putHeaderParams("accept-encoding", "baz") // TODO(dfox): I don't think users will like this behaviour
                .putHeaderParams("another-header", "another-value")
                .build();
        assertThat(request2.headerParams())
                .describedAs("We should preserve the Authorization header from request1, but we changed")
                .isEqualTo(ImmutableMultimap.<String, String>builder()
                        .put("Authorization", "foo")
                        .putAll("accept-encoding", "bar", "baz")
                        .putAll("another-header", "another-value")
                        .build());
    }

    @Test
    void from_after_bulk_header_writes_supports_further_appends() {
        Request original = Request.builder().putHeaderParams("A", "base").build();
        Request derived = Request.builder()
                .putHeaderParams("X", "old1", "old2")
                .from(original)
                .putHeaderParams("Y", "new")
                .build();

        assertThat(derived.headerParams()).isEqualTo(ImmutableListMultimap.of("A", "base", "Y", "new"));
        assertThat(original.headerParams()).isEqualTo(ImmutableListMultimap.of("A", "base"));
    }

    @Test
    void derived_requests_preserve_header_order_and_first_spelling() {
        Request original = Request.builder()
                .putHeaderParams("z", "last")
                .putHeaderParams("X-Example", "first")
                .build();
        Request derived = Request.builder()
                .from(original)
                .putHeaderParams("x-example", "second")
                .putHeaderParams("a", "before")
                .putHeaderParams("X-EXAMPLE", "third")
                .build();

        assertThat(derived.headerParams().containsKey("X-examplE")).isTrue();
        assertThat(derived.headerParams().get("x-Example")).containsExactly("first", "second", "third");
        List<String> entries = new ArrayList<>();
        derived.headerParams().forEach((key, value) -> entries.add(key + "=" + value));
        assertThat(entries)
                .containsExactly("a=before", "X-Example=first", "X-Example=second", "X-Example=third", "z=last");
        assertThat(derived.attachments()).isSameAs(original.attachments());
        assertThat(original.headerParams().get("x-example")).containsExactly("first");
        assertThatThrownBy(() -> derived.headerParams().put("other", "value"))
                .isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> derived.headerParams().get("X-Example").clear())
                .isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void repeated_header_additions_match_case_insensitive_multimap() {
        Request request = Request.builder().build();
        Map<String, List<String>> expected = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        for (int index = 0; index < 64; index++) {
            String key = (index % 2 == 0 ? "Name-" : "name-") + (index * 7 % 13);
            String value = Integer.toString(index);
            expected.computeIfAbsent(key, _key -> new ArrayList<>()).add(value);
            request =
                    Request.builder().from(request).putHeaderParams(key, value).build();

            assertThat(request.headerParams().asMap()).isEqualTo(expected);
            assertThat(request.headerParams().size()).isEqualTo(index + 1);
            List<String> actual = new ArrayList<>();
            request.headerParams().forEach((name, entry) -> actual.add(name + "=" + entry));
            List<String> ordered = new ArrayList<>();
            expected.forEach((name, values) -> values.forEach(entry -> ordered.add(name + "=" + entry)));
            assertThat(actual).isEqualTo(ordered);
        }
    }

    @Test
    void reusing_builder_does_not_modify_built_headers() {
        Request.Builder builder = Request.builder().putHeaderParams("X", "one", "two");
        Request first = builder.build();
        Request second = builder.putHeaderParams("x", "three").build();
        Request third =
                builder.headerParams(ImmutableListMultimap.of("Y", "other")).build();

        assertThat(first.headerParams()).isEqualTo(ImmutableListMultimap.of("X", "one", "X", "two"));
        assertThat(second.headerParams()).isEqualTo(ImmutableListMultimap.of("X", "one", "X", "two", "X", "three"));
        assertThat(third.headerParams()).isEqualTo(ImmutableListMultimap.of("Y", "other"));
    }

    @Test
    void bulk_appends_preserve_earlier_headers_and_independent_attempts() {
        Request request = Request.builder().putHeaderParams("A", "common").build();
        Request first = Request.builder()
                .from(request)
                .putHeaderParams("a", "first")
                .putAllHeaderParams(ImmutableListMultimap.of("A", "second", "Z", "last"))
                .build();
        Request retry =
                Request.builder().from(request).putHeaderParams("a", "retry").build();

        assertThat(first.headerParams())
                .isEqualTo(ImmutableListMultimap.of("A", "common", "A", "first", "A", "second", "Z", "last"));
        assertThat(retry.headerParams()).isEqualTo(ImmutableListMultimap.of("A", "common", "A", "retry"));
        assertThat(request.headerParams()).isEqualTo(ImmutableListMultimap.of("A", "common"));
    }

    @Test
    void from_method_query_param_mutation() {
        Request request1 = Request.builder().build();
        Request request2 = Request.builder()
                .from(request1)
                .queryParams(ImmutableListMultimap.of("a", "A1", "a", "A2", "b", "B"))
                .build();

        System.out.println(request2.queryParams());
    }

    @Test
    void request_body_rejects_null() {
        assertThatThrownBy(() ->
                        Request.builder().body((Optional<RequestBody>) null).build())
                .isExactlyInstanceOf(SafeNullPointerException.class);
    }

    @Test
    void request_body_accepts_empty() {
        Request request1 = Request.builder().body(Optional.empty()).build();
        assertThat(request1.body()).isEmpty();
    }
}
