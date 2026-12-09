/*
 * (c) Copyright 2024 Palantir Technologies Inc. All rights reserved.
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

import static org.assertj.core.api.Assertions.assertThat;

import com.google.common.collect.ListMultimap;
import com.google.common.primitives.UnsignedBytes;
import com.palantir.dialogue.Endpoint;
import com.palantir.dialogue.HttpMethod;
import com.palantir.dialogue.PathTemplate;
import com.palantir.dialogue.Request;
import com.palantir.dialogue.TestEndpoint;
import com.palantir.dialogue.UrlBuilder;
import com.palantir.dialogue.core.BaseUrl;
import java.net.InetAddress;
import java.net.URI;
import java.net.URL;
import java.net.UnknownHostException;
import java.util.Comparator;
import java.util.Map;
import java.util.stream.Stream;
import org.apache.hc.core5.http.ClassicHttpRequest;
import org.apache.hc.core5.http.Header;
import org.apache.hc.core5.http.io.support.ClassicRequestBuilder;
import org.apache.hc.core5.net.URIAuthority;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

class ApacheHttpClientBlockingChannelTest {

    @ParameterizedTest
    @ValueSource(strings = {"GET", "PUT", "POST"})
    void createRequest(String method) throws Exception {

        ApacheHttpClientBlockingChannel.RequestFactory factory =
                new ApacheHttpClientBlockingChannel.RequestFactory(new URL("https://www.example.local/foo/api"));
        Endpoint endpoint = new Endpoint() {
            private final PathTemplate pathTemplate = PathTemplate.builder()
                    .fixed("fixed")
                    .variable("endpoint")
                    .variable("index")
                    .build();

            @Override
            public HttpMethod httpMethod() {
                return HttpMethod.valueOf(method);
            }

            @Override
            public String serviceName() {
                return "testService";
            }

            @Override
            public String endpointName() {
                return "testEndpoint";
            }

            @Override
            public String version() {
                return "1.2.3";
            }

            @Override
            public void renderPath(ListMultimap<String, String> params, UrlBuilder url) {
                pathTemplate.fill(params, url);
            }
        };

        Request request = Request.builder()
                .pathParams(Map.of("fixed", "bar", "endpoint", "café/tea", "index", "42"))
                .putHeaderParams("X-Example", "one", "two")
                .putQueryParams("q", "a+b")
                .putQueryParams("test", "true")
                .putQueryParams("q", "two")
                .build();

        ClassicHttpRequest httpRequest = factory.create(endpoint, request);
        assertThat(httpRequest.getMethod()).isEqualTo(method);
        assertThat(httpRequest.getHeaders("X-Example"))
                .extracting(Header::getValue)
                .containsExactly("one", "two");
        assertThat(httpRequest.getPath())
                .isEqualTo(httpRequest.getRequestUri())
                .isEqualTo("/foo/api/fixed/caf%C3%A9%2Ftea/42?q=a%2Bb&q=two&test=true");
        assertThat(httpRequest.getUri())
                .isEqualTo(URI.create(
                        "https://www.example.local/foo/api/fixed/caf%C3%A9%2Ftea/42?q=a%2Bb&q=two&test=true"));
    }

    @ParameterizedTest
    @CsvSource({
        "http://example.local, example.local, -1,",
        "https://example.local, example.local, -1,",
        "https://localhost:1234, localhost, 1234,",
        "https://127.0.0.1, 127.0.0.1, -1,",
        "https://[0:0:0:0:0:ffff:c0a8:0102], 0:0:0:0:0:ffff:c0a8:0102, -1,",
        "https://[0000:0000:0000:0000:0000:ffff:c0a8:0102], 0000:0000:0000:0000:0000:ffff:c0a8:0102, -1,",
        "https://[::1], ::1, -1,",
        "https://[::ffff:c0a8:102], ::ffff:c0a8:102, -1,",
        "https://127.0.0.1:1234, 127.0.0.1, 1234,",
        "https://[::1]:1234, ::1, 1234,",
        "https://www.example.local, www.example.local, -1,",
        "https://www.example.local:443, www.example.local, 443,",
        "https://www.example.local/path/to/foo/bar, www.example.local, -1,",
        "https://www.example.local/path/to/foo/bar?baz=quux&hello=world#hash-octothorpe, www.example.local, -1,",
        "https://user@www.example.local:8443/path/to/foo/bar?baz=quux&hello=world#hash-octothorpe ,"
                + " www.example.local, 8443, user",
        "https://user@[::1]:8443/path/to/foo/bar?baz=quux&hello=world#hash-octothorpe , ::1, 8443, user",
        "https://user@[0000:0000:0000:0000:0000:ffff:c0a8:0102]:8443/path/to/foo/bar?baz=quux&hello=world#an-octothorpe"
                + " , 0000:0000:0000:0000:0000:ffff:c0a8:0102, 8443, user",
        "https://user:slash%2Fslash@www.example.local, www.example.local, -1, user:slash%2Fslash",
        "http://localhost:59845/?REQUEST=GetCapabilities&SERVICE=WMS, localhost, 59845, ",
        "http://localhost:59845?REQUEST=GetCapabilities&SERVICE=WMS, localhost, 59845, ",
    })
    void parseAuthority(URL url, String expectedHost, int expectedPort, String expectedUserInfo) throws Exception {
        assertThat(ApacheHttpClientBlockingChannel.parseAuthority(url))
                .isEqualTo(URIAuthority.create(url.toURI().getRawAuthority()))
                .isEqualTo(URIAuthority.create(url.getAuthority()))
                .satisfies(authority -> {
                    assertThat(authority.getHostName())
                            .usingComparator(hostComparator)
                            .isEqualTo(expectedHost)
                            .isEqualTo(url.getHost());
                    assertThat(authority.getPort()).isEqualTo(expectedPort).isEqualTo(url.getPort());
                    assertThat(authority.getUserInfo())
                            .isEqualTo(expectedUserInfo)
                            .isEqualTo(url.getUserInfo());
                });
    }

    @ParameterizedTest
    @MethodSource("requestTargets")
    void getPathStartsWithSlash(URL base, Request request, String expectedPath) {
        ClassicHttpRequest httpRequest =
                new ApacheHttpClientBlockingChannel.RequestFactory(base).create(TestEndpoint.GET, request);
        assertThat(httpRequest.getPath()).isEqualTo(expectedPath);
        assertThat(httpRequest.getRequestUri()).isEqualTo(expectedPath);
    }

    private static Stream<Arguments> requestTargets() {
        Request empty = Request.builder().build();
        Request wms = wmsRequest();
        String wmsPath = "/?REQUEST=GetCapabilities&SERVICE=WMS";
        return Stream.of(
                Arguments.of("https://192.168.1.1", empty, "/"),
                Arguments.of("https://192.168.1.1/", empty, "/"),
                Arguments.of("https://localhost", empty, "/"),
                Arguments.of("https://localhost/", empty, "/"),
                Arguments.of("https://localhost/", wms, wmsPath),
                Arguments.of("https://localhost:12345", empty, "/"),
                Arguments.of("https://localhost:12345", wms, wmsPath),
                Arguments.of("https://localhost:12345/", wms, wmsPath),
                Arguments.of(
                        "https://www.example.local/path/to/foo/bar",
                        Request.builder()
                                .putQueryParams("baz", "quux")
                                .putQueryParams("hello", "world")
                                .build(),
                        "/path/to/foo/bar?baz=quux&hello=world"),
                Arguments.of("https://[::1]", empty, "/"));
    }

    private static Request wmsRequest() {
        return Request.builder()
                .putQueryParams("REQUEST", "GetCapabilities")
                .putQueryParams("SERVICE", "WMS")
                .build();
    }

    @ParameterizedTest
    @CsvSource({
        "http://localhost:12345/?REQUEST=GetCapabilities&SERVICE=WMS , http://localhost:12345 , ",
        "https://localhost:12345/?REQUEST=GetCapabilities&SERVICE=WMS , https://localhost:12345/ ,  ",
        "https://localhost:12345/api?REQUEST=GetCapabilities&SERVICE=WMS , https://localhost:12345/api ,  ",
        "https://localhost:12345/api?REQUEST=GetCapabilities&SERVICE=WMS , https://localhost:12345/api/ , ",
    })
    void noPathQueryString(URL expectedUrl, String base) throws Exception {
        Request wmsRequest = wmsRequest();
        URL baseUrl = new URL(base);
        Endpoint wmsEndpoint = new Endpoint() {
            private final PathTemplate pathTemplate = PathTemplate.builder()
                    .variable("REQUEST")
                    .variable("SERVICE")
                    .build();

            @Override
            public HttpMethod httpMethod() {
                return HttpMethod.GET;
            }

            @Override
            public String serviceName() {
                return "testService";
            }

            @Override
            public String endpointName() {
                return "testEndpoint";
            }

            @Override
            public String version() {
                return "1.2.3";
            }

            @Override
            public void renderPath(ListMultimap<String, String> params, UrlBuilder url) {
                pathTemplate.fill(params, url);
            }
        };
        URL target = BaseUrl.of(baseUrl).render(wmsEndpoint, wmsRequest);

        ClassicHttpRequest expectedRequest = ClassicRequestBuilder.create(
                        wmsEndpoint.httpMethod().name())
                .setUri(target.toString())
                .build();

        ClassicHttpRequest request =
                new ApacheHttpClientBlockingChannel.RequestFactory(baseUrl).create(wmsEndpoint, wmsRequest);
        assertThat(request.getMethod()).isEqualTo(wmsEndpoint.httpMethod().toString());
        assertThat(request.getUri())
                .isEqualTo(expectedUrl.toURI())
                .isEqualTo(expectedRequest.getUri())
                .asString()
                .isEqualTo(expectedUrl.toString());
        assertThat(request.getPath()).isEqualTo(expectedUrl.getFile()).isEqualTo(expectedRequest.getPath());
    }

    @Test
    void testHostComparator() {
        assertThat("www.example.local")
                .usingComparator(hostComparator)
                .isEqualTo("www.example.local")
                .isNotEqualTo("www.example.com");
        assertThat("127.0.0.1")
                .usingComparator(hostComparator)
                .isEqualTo("127.0.0.1")
                .isNotEqualTo("127.0.0.2");
        assertThat("::1")
                .usingComparator(hostComparator)
                .isEqualTo("::1")
                .isEqualTo("[::1]")
                .isEqualTo("[0000:0000:0000:0000:0000:0000:0000:0001]")
                .isNotEqualTo("[::2]")
                .isNotEqualTo("127.0.0.1");
        assertThat("::ffff:c0a8:102")
                .usingComparator(hostComparator)
                .isEqualTo("::ffff:c0a8:102")
                .isEqualTo("[0000:0000:0000:0000:0000:ffff:c0a8:0102]")
                .isNotEqualTo("::ffff:c0a8:101")
                .isNotEqualTo("[::ffff:c0a8:101]");
    }

    private static final Comparator<? super String> hostComparator = (host1, host2) -> {
        if (host1.equals(host2)) {
            return 0;
        }
        // treat IPv6 addresses with and without brackets as equivalent
        InetAddress address1 = tryGetAddress(host1);
        InetAddress address2 = tryGetAddress(host2);
        if (address1 != null && address2 != null) {
            return UnsignedBytes.lexicographicalComparator().compare(address1.getAddress(), address2.getAddress());
        }
        return host1.compareTo(host2);
    };

    private static InetAddress tryGetAddress(String host) {
        try {
            return InetAddress.getByName(host);
        } catch (UnknownHostException e) {
            return null;
        }
    }
}
