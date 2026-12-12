<p align="right">
<a href="https://autorelease.general.dmz.palantir.tech/palantir/dialogue"><img src="https://img.shields.io/badge/Perform%20an-Autorelease-success.svg" alt="Autorelease"></a>
</p>

# Dialogue [![License](https://img.shields.io/badge/License-Apache%202.0-lightgrey.svg)](https://opensource.org/licenses/Apache-2.0)

_Dialogue is a client-side library for HTTP-based RPC, designed to work well with [Conjure](https://palantir.github.io/conjure)-defined APIs._

## Features

- **ConcurrencyLimiters**: additive increase multiplicative decrease (AIMD) concurrency limiters ensure bursty traffic doesn't overload upstream servers.
- **Client-side node selection**: by making load balancing decisions in the client, Dialogue avoids the necessity for an L7 proxy (and its associated latency penalty).
- **Queue**: in the case where all nodes are limited (e.g. during a spike in traffic), requests are added to a FIFO queue and processed as soon as the one of the ConcurrencyLimiters has capacity.
- **Retries**: requests are retried a constant number of times, if possible.
- **Live reloading**: uris can be added or removed without losing ConcurrencyLimiter or node selection states.
- **Content decoding**: JSON, [SMILE](https://github.com/FasterXML/jackson-dataformats-binary/tree/master/smile) and [CBOR](https://github.com/FasterXML/jackson-dataformats-binary/tree/master/cbor) are supported by default, with user-defined encodings also supported.
- **Streaming**: requests and responses are streamed without buffering the entire body into memory.

## Observability

- **Zipkin-style tracing**: internal operations are instrumented using Zipkin-style [tracing-java spans](https://github.com/palantir/tracing-java), and `X-B3-TraceId` headers are propagated
- **Metrics**: Timers, meters, and gauges are defined using [metric-schema](https://github.com/palantir/dialogue/blob/develop/dialogue-core/src/main/metrics/dialogue-core-metrics.yml) and stored in a [Tritium TaggedMetricRegistry](https://github.com/palantir/tritium).
- **Structured logging**: SLF4J logs are designed to be rendered as JSON, with every parameter declaratively named.

## Usage

Dialogue works best with Conjure-generated client bindings, i.e. for a given Conjure-defined `FooService`, the
[conjure-java](https://github.com/palantir/conjure-java) code generator produces two java interfaces:
`FooServiceBlocking` and `FooServiceAsync`. See the [conjure-java generated client bindings][] section below for more
details.

### Request encoding

Dialogue starts with JSON. If an endpoint advertises `application/x-jackson-smile` in an `Accept` response header,
Dialogue can send subsequent repeatable JSON bodies as SMILE when the serializer prefers it.
If the server rejects SMILE with HTTP 415, Dialogue resends the request once as JSON and keeps using JSON for that
base URI and endpoint for the life of the channel, even after DNS changes.

Set `-Ddialogue.request-content-type-negotiation.disabled=true` before creating channels to disable negotiation.

### Production usage

Your server framework should provide an abstraction to create clients that handle uri live-reloading and reuse connection pools. For example, in Witchcraft, you can create a `FooServiceBlocking` like so:

```java
FooServiceBlocking fooService = witchcraft.conjureClients().client(FooServiceBlocking.class, "foo-service").get();

// network call:
List<Item> items = fooService.getItems();
```

The non-blocking instance can be constructed similarly:

```java
FooServiceAsync fooService = witchcraft.conjureClients().client(FooServiceAsync.class, "foo-service").get();

ListenableFuture<List<Item>> items = fooService.getItems();
```

### Under the hood

If the Witchcraft method above is not available, you can construct clients manually using a factory provided by
`com.palantir.dialogue:dialogue-clients`.

```java
DialogueClients.ReloadingFactory clients = DialogueClients.create(servicesConfigBlockRefreshable).withUserAgent(agent);

FooServiceBlocking client = clients.get(FooServiceBlocking.class, "foo-service");
FooServiceAsync client2 = clients.get(FooServiceAsync.class, "foo-service");
```

It's important to construct the ReloadingFactory _once_ for the lifetime of your JVM, and construct all clients from
this single clientfactory instance. This ensures that underlying Apache connection pools are reused correctly, and that
many clients all talking to the same URI will share the same concurrency limiter.

This abstraction uses [Apache HttpClient](https://hc.apache.org/httpcomponents-client-ga/) under the hood, as it is a reliable and performant HTTP client. (See alternatives below.)

_It is possible to construct a `DialogueChannel` manually which allows you to use alternative raw clients such as OkHttp
instead of Apache._

[conjure-java generated client bindings]: #conjure-java-generated-client-bindings
## conjure-java generated client bindings

Dialogue works best with generated client bindings, i.e. for a given Conjure-defined `FooService`, the [conjure-java](https://github.com/palantir/conjure-java) code generator can produce two java interfaces: `FooServiceBlocking` and `FooServiceAsync`. Generating these at compile-time means that making a request involves zero reflection - all serializers and deserializers are already set up in advance, so that zero efficiency compromises are made. A sample `getThing` endpoint with some path params, query params and a request body looks like this:

```java
@Override
public ListenableFuture<Thing> getThing(
        AuthHeader authHeader, String pathParam, List<ResourceIdentifier> queryKey, MyRequest body) {
    Request.Builder _request = Request.builder();
    _request.putHeaderParams("Authorization", plainSerDe.serializeBearerToken(authHeader.getBearerToken()));
    _request.putPathParams("path", plainSerDe.serializeString(pathParam));
    for (ResourceIdentifier queryKeyElement : queryKey) {
        _request.putQueryParams("queryKey", plainSerDe.serializeRid(queryKeyElement));
    }
    _request.body(myRequestSerializer.serialize(body));
    return runtime.clients()
            .call(channel, DialogueSampleEndpoints.getThing, _request.build(), thingDeserializer);
}
```

## Blocking or async

Of the two generated interfaces `FooServiceBlocking` and `FooServiceAsync`, the blocking version is usually appropriate for 98% of use-cases, and results in much simpler control flow and error-handling. The async version returns Guava [`ListenableFutures`](https://github.com/google/guava/wiki/ListenableFutureExplained), making it a lot more fiddly to use. `Futures.addCallback` and `FluentFuture` are your friends here.

[dialogue-annotations-processor generated client bindings]: #dialogue-annotations-processor-generated-client-bindings

## dialogue-annotations-processor generated client bindings

``dialogue-annotations-processor`` is a retrofit replacement for use-cases where a service needs to talk to a
non-conjure server.

To set up the annotation, simply add (make sure you are
using [gradle-processors](https://github.com/palantir/gradle-processors)):

```gradle
dependencies {
    annotationProcessor 'com.palantir.dialogue:dialogue-annotations-processor'
    implementation 'com.palantir.dialogue:dialogue-annotations'
}
```

Next, create an annotated interface that describes the service you need to talk to, appropriately annotated
with ``@DialogueService``:

```java
import com.palantir.dialogue.DialogueService;
import com.palantir.dialogue.HttpMethod;
import com.palantir.dialogue.RequestBody;
import com.palantir.dialogue.Response;
import com.palantir.dialogue.annotations.Request;
import java.util.OptionalInt;
import java.util.UUID;

@DialogueService(MyServiceDialogueServiceFactory.class)
public interface MyService {

    @Request(method = HttpMethod.POST, path = "/params/{myPathParam}/{myPathParam2}", accept=MyCustomResponseDeserializer.class)
    MyCustomResponse params(
            @Request.QueryParam("q") String query,
            // Path parameter variable name must match the request path component
            @Request.PathParam UUID myPathParam,
            @Request.PathParam(encoder = MyCustomParamTypeEncoder.class) MyCustomParamType myPathParam2,
            // converts a custom type into a Multimap<String, String>
            @Request.QueryMap(encoder = MyCustomQueryTypeEncoder.class) MyCustomQueryParamType myCustomQueryParam,
            @Request.Header("Custom-Header") int requestHeaderValue,
            // Headers can be optional
            @Request.Header("Custom-Optional-Header") OptionalInt maybeRequestHeaderValue,
            // converts a custom type into a Multimap<String, String>
            @Request.HeaderMap(encoder = MyCustomHeaderTypeEncoder.class) MyCustomHeaderParamType myCustomHeaderParam,
            // Custom encoding classes may be provided for the request and response.
            @Request.Body(MySerializableTypeBodySerializer.class) MySerializableType body);
}
```

Features:

* Async request handling: simply make your method return ```ListenableFuture<Foo>```.
* Custom parameter types: ```@Request.(Header|PathParam|QueryParam)(encoder=MyCustomParamTypeEncoder.class)```.
* Custom serialization/deserialization: add ```@Request.Body(MySerializableTypeBodySerializer.class)```
  or ```@Request(accept=MyCustomResponseDeserializer.class)```.
* Custom serialization from ```Map```, ```Multimap```, and custom types into query parameters and header parameters. This functions
  similarly to the Feign ```QueryMap``` and ```HeaderMap``` features, but with added control of customizing the serialization.
* Authentication: builtin ```Authorization``` header handling if an annotated method has an ```AuthHeader``` parameter.

See more examples [on how to define clients](dialogue-annotations-example/src/main/java/com/palantir/myservice/example/MyService.java) and [use the generated code](dialogue-annotations-example/src/test/java/com/palantir/myservice/example/MyServiceIntegrationTest.java).

## Design

Dialogue is built around the `Channel` abstraction, with many different internal implementations that often add a little bit of behaviour and then delegate to another inner Channel.

```java
public interface Channel {
    ListenableFuture<Response> execute(Endpoint endpoint, Request request);
}
```

For example, the [TraceEnrichingChannel](dialogue-core/src/main/java/com/palantir/dialogue/core/TraceEnrichingChannel.java) just augments the request with zipkin-style tracing headers and then calls a delegate.

_This API is influenced by gRPC's [Java library](https://github.com/grpc/grpc-java), which has a similar [Channel](https://github.com/grpc/grpc-java/blob/master/api/src/main/java/io/grpc/Channel.java) concept._

## Behaviour

### Concurrency limits

Every request passes through a pair of [AIMD](https://en.wikipedia.org/wiki/Additive_increase/multiplicative_decrease)
concurrency limiters. There are two types of concurrency limiter: per-host, and per-endpoint. Each concurrency limiter
operates in conjunction with a queue to stage pending requests until a permit becomes available.

#### Limiter Diagram

```
+---------+   +---------------+    +---------------+    +----------------------+    +-----------------------------+    +-------------------------------+
| Request +-->+ Request Queue +--->+ Node Selector +--->+ Host Limiter (node0) +--->+ Endpoint Queue(node0,ping)  +--->+ Endpoint Limiter(node0,ping)  +--------+
+---------+   +---------------+    +---------------+    +----------------------+    +-----------------------------+    +-------------------------------+        |
                                                   |                           |                                                                                |
                                                   |                           |    +-----------------------------+    +-------------------------------+        |
                                                   |                           +--->+ Endpoint Queue(node0,hello) +--->+ Endpoint Limiter(node0,hello) +------v v
                                                   |                                +-----------------------------+    +-------------------------------+   +--+-+---------+
                                                   |                                                                                                       | HTTP Request |
                                                   |                                                                                                       +--+-+---------+
                                                   |    +----------------------+    +-----------------------------+    +-------------------------------+      ^ ^
                                                   +--->+ Host Limiter (node1) +--->+ Endpoint Queue(node1,ping)  +--->+ Endpoint Limiter(node1,ping)  +------+ |
                                                        +----------------------+    +-----------------------------+    +-------------------------------+        |
                                                                               |                                                                                |
                                                                               |    +-----------------------------+    +-------------------------------+        |
                                                                               +--->+ Endpoint Queue(node1,hello) +--->+ Endpoint Limiter(node1,hello) +--------+
                                                                                    +-----------------------------+    +-------------------------------+
```

#### Host limits

Each host has a concurrency limiter which protects servers by stopping requests getting out the door on the client-side.
Permits are decreased after receiving 308 or 501-599 response, or encountering a network error (`IOException`).
429 or 500 responses have no change. Otherwise, permits are increased.

Host limits are based on failures that indicate the target host overall is in a degraded state.

#### Endpoint limits

Each endpoint has a concurrency limiter which is distinct for each host. This allows servers to provide per-endpoint
backpressure in the form of 429 status QoS responses. Permits are decreased after receiving a 429 or 500 response code.
501-599 responses have no change. Otherwise, permits are increased.

Endpoint limits are based on failures that are coupled to an individual endpoint.

#### Queue timeout

As shown above, requests that arrive while every relevant concurrency limiter is exhausted wait in a FIFO queue until
a permit becomes available. The **queue timeout** bounds how long a request may wait *in the queue* — distinct from the
read timeout, which only starts once a request has been dispatched to a host.

When a request exceeds the queue timeout it fails immediately to the caller (it is **not** retried), and the
`dialogue.client.request.queue.timeout` counter (tagged `channel-name`) is incremented. Time spent waiting in the queue
is recorded by the `dialogue.client.request.queued.time` timer.

Configure it in code via `withQueueTimeout(Duration)` on the client factory, or per service via the `queue-timeout` field
of `ServiceConfiguration`. When both are set, the per-service
`queue-timeout` wins; the code-supplied value is used only when the service-configuration field is absent.

The default queue timeout is 8 hours. This is deliberately long: it only fails requests that are stuck behind a
dependency that has been unavailable for hours, rather than letting them wait indefinitely. Choosing a different value
trades tolerance of bursts for faster failure:

- **Lower it** to shed load and fail fast when a dependency is saturated, rather than letting requests
  accumulate in the queue. Deep queues consume memory, add latency to every request behind them, and can turn a brief
  dependency blip into a long recovery once the backlog drains. Failing fast is preferable when a late response is
  worthless to the caller.
- **Raise it** when callers would rather wait out a long dependency outage than see errors — for example background
  tasks, or endpoints where completing late is still useful.

You can inspect observed queue times (`dialogue.client.request.queued.time`) to check your services current
queueing behavior and better select a value, if needed.

Requests that callers cancel while still queued are counted by `dialogue.client.request.queue.cancelled`. A steady rate
of these means callers give up before their requests leave the queue, and a queue timeout shorter than their budget would
fail those requests fast instead.

### Node selection strategies
When configured with multiple uris, Dialogue has several strategies for choosing which upstream to route requests to.
The default strategy is `PIN_UNTIL_ERROR`, although users can choose alternatives such as `ROUND_ROBIN` when building a ClientConfiguration
object. Note that the choice of an appropriate strategy usually depends on the _upstream_ server's behaviour, i.e. if its
performance relies heavily on warm caches, or if successive requests must land on the same node to successfully complete
a transaction. To solve this problem without needing code changes in all clients, servers can recommend a
NodeSelectionStrategy (see below).

### Server-recommended node selection strategies
Servers can inform clients of their recommended strategies by including the
`Node-Selection-Strategy` response header. Values are separated by commas and are ordered by preference. See [available strategies](dialogue-core/src/main/java/com/palantir/dialogue/core/DialogueNodeSelectionStrategy.java).
```
Node-Selection-Strategy: BALANCED,PIN_UNTIL_ERROR
```
When the header is present, it takes precedence over user-selected strategies. Servers are free to omit this value.

### NodeSelectionStrategy.ROUND_ROBIN
Used to balance requests across many servers better than the
default PIN_UNTIL_ERROR. The actual algorithm has evolved from naive Round Robin, then to Random Selection and now
makes smarter decisions based on stats about each host (see
[BalancedNodeSelectionStrategyChannel.java](dialogue-core/src/main/java/com/palantir/dialogue/core/BalancedNodeSelectionStrategyChannel.java)). This fixes a dramatic failure
mode when a single server is very slow (this can be seen empirically in the simulations). Note that unlike concurrency limiters, this node selection strategy never *prevents* a request getting out the door,
it just *ranks* hosts to try to deliver the best possible client-perceived response time (and success rate).

Specifically, it keeps track of the number of in flight requests for each host, and also records every failure it sees for each host. A
request is then routed to the host with the lowest `inflight + 10*recent_failures`.

The ROUND_ROBIN strategy is _not_ appropriate for transactional use cases where successive requests must land on the
same node, and it's also not optimal for use-cases where there are many nodes and cache affinity is very important.

### Sticky requests

Dialogue channels can be configured to stick to a single host: after the first request is successfully executed on a host,
all subsequent requests will be routed to the same host. This strategy is useful for transactional workflows,
where all requests tied to a particular transaction may need to be executed on the same host.

The implementation reuses the same [limiter pipeline](#limiter-diagram), with some adjustments (simplified to show a single host/endpoint only):

```
Sticky Request +-->+Per Sticky Channel queue+-->+Per Sticky Channel Limiter+-->+Node Selector+--->+Host Limiter (node0)+-->+Endpoint Queue(node0,ping)+-->+Endpoint Limiter(node0,ping)
```

Each sticky channel gets its own queue. If a sticky channel has no requests in-flight, ``Host Limiter`` is sidestepped (the request is let through regardless of current concurrency limits).
This means there is a potential for many low-bandwidth sticky channels to compete with regular channels.

### TLS key exchange

On JDKs with [JEP 527](https://openjdk.org/jeps/527) (JDK 27+, and JDK 25 with the backport), or when using a
post-quantum-capable security `Provider` via `withSecurityProvider`, TLS 1.3 connections can use the post-quantum
hybrid key exchange group `X25519MLKEM768`. Each client uses one `TlsKeyExchangeMode`, fixed when it is built;
Dialogue never falls back from one mode to another automatically.

Each mode configures an explicit allowlist of TLS named groups (JSSE silently ignores named groups that the runtime or
provider does not implement):

| Mode | TLS versions | Named groups allowlist | Handshakes fail against |
|---|---|---|---|
| `PREFER_PQ` (default) | as configured (TLS 1.3 and 1.2) | post-quantum groups (`X25519MLKEM768`, `SecP384r1MLKEM1024`, `SecP256r1MLKEM768`, `MLKEM1024`, `MLKEM768`) followed by classical groups (`x25519`, `secp384r1`, `secp256r1`); sends key shares for `X25519MLKEM768` and `x25519` | servers and middleboxes that cannot handle large ClientHello messages ([tldr.fail](https://tldr.fail)) |
| `STRICT_PQ` | TLS 1.3 only | post-quantum groups only (`X25519MLKEM768`, `SecP384r1MLKEM1024`, `SecP256r1MLKEM768`, `MLKEM1024`, `MLKEM768`) | any server without post-quantum support (including TLS 1.2-only servers) |
| `CLASSICAL` | as configured (TLS 1.3 and 1.2) | classical groups only (`x25519`, `secp384r1`, `secp256r1`) | servers that only accept post-quantum key exchange |

In `PREFER_PQ` mode, connections use post-quantum key exchange with servers that support it, and classical key
exchange with servers that do not. Handshakes through broken middleboxes often only fail once the handshake timeout
expires; clients that connect through such infrastructure should use `CLASSICAL`. `STRICT_PQ` requires the active TLS
provider (the JVM's default provider, or the `Provider` passed to `withSecurityProvider`) to implement
`X25519MLKEM768`, and building a client in that mode fails otherwise.

All three modes set their named group allowlist on each connection, so they apply regardless of the JVM's default
named groups or the `jdk.tls.namedGroups` system property; use `CLASSICAL` rather than `jdk.tls.namedGroups` to avoid
post-quantum key exchange. On runtimes or providers without post-quantum support, unrecognized post-quantum groups are
ignored, so `PREFER_PQ` clients use classical key exchange.

The default is `PREFER_PQ`. A future release may tighten the default to `STRICT_PQ`, so clients that need classical key
exchange should configure `CLASSICAL` explicitly.

The mode can be configured for all services, and for a single service, in a `ServicesConfigBlock`. A mode configured
for a service takes precedence over the mode configured for all services:

```yaml
# Applies to every service without its own mode.
tls-key-exchange-mode: CLASSICAL
services:
  my-service:
    uris:
      - https://my-service.example.com:8443/api
  my-other-service:
    uris:
      - https://my-other-service.example.com:8443/api
    tls-key-exchange-mode: STRICT_PQ
```

Changing either mode in live-reloading configuration rebuilds the affected clients, so new connections use the new
mode. Setting the mode for all services is the quickest way to move every client off a mode, for example from
`STRICT_PQ` to `PREFER_PQ`, or from `PREFER_PQ` to `CLASSICAL`, without configuring each service. Note that if
rebuilding a client fails during a live reload (for example, reloading from `PREFER_PQ` to `STRICT_PQ` on JDK 21
without a post-quantum security provider), the refreshable logs the failure and does not apply the new configuration,
so the client continues using its previously built channel and mode (e.g., classical key exchange) until a valid
configuration is applied.

Clients built from a `ClientConfiguration` use its mode instead, which can be set in code:

```java
ClientConfiguration conf = ClientConfiguration.builder()
        .from(ClientConfigurations.of(serviceConfiguration))
        .tlsKeyExchangeMode(TlsKeyExchangeMode.CLASSICAL)
        .build();
```

## Supported Per-Endpoint Conjure Tags

* `dialogue-disable-endpoint-concurrency-limiting`: Opts a single endpoint out of per-endpoint concurrency limiting, however per-host concurrency limiting continues to apply!
* `prefer-compressed-response`: Forces requests to always include `Accept-Encoding: gzip`, rather than attempting to opt out of response compression for in-environment requests. This usually shouldn't be used because compression can be much more expensive than network transfer.
* `compress-request`: Request bodies are gzip compressed. This requires prior knowledge that the receiving server handles `Content-Encoding: gzip` request bodies.

## Alternative HTTP clients

Dialogue is not coupled to a single HTTP client library - this repo contains implementations based on [OkHttp](https://square.github.io/okhttp/), Java's [HttpURLConnection](https://docs.oracle.com/javase/8/docs/api/java/net/HttpURLConnection.html), the new Java11 HttpClient as well as the aforementioned [Apache HttpClient](https://hc.apache.org/httpcomponents-client-ga/).  We endorse the Apache client because it performed the best in our benchmarks and affords granular control over connection pools.

## History

Dialogue is the product of years of learning from operating thousands of Java servers across hundreds of deployments. [Previous incarnations](https://github.com/palantir/conjure-java-runtime) relied on Feign, Retrofit2 and OkHttp.

## Contributing

For instructions on how to set up your local development environment, check out the
[CONTRIBUTING.md](./CONTRIBUTING.md).
