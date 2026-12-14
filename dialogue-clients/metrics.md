# Metrics

## Dialogue Apache Hc5 Client

`com.palantir.dialogue:dialogue-apache-hc5-client`

### dialogue.client
Dialogue client response metrics provided by the Apache client channel.
- `dialogue.client.response.leak` (meter): Rate that responses are garbage collected without being closed. This should only occur in the case of a programming error.
  - `client-name`
  - `client-type` values (`apache-hc5`)
  - `service-name`
  - `endpoint`
- `dialogue.client.server.timing.overhead` (timer): Difference in request time reported by the client and by the server. This metric is only reported when the remote server provides a `Server-Timing` response header with a timing value for `server`.
  - `client-name`
  - `client-type` values (`apache-hc5`)
- `dialogue.client.create` (meter): Marked every time a new client is created.
  - `client-name`
  - `client-type` values (`apache-hc5`)
- `dialogue.client.close` (meter): Marked every time an Apache client is successfully closed and any underlying resources released (e.g. connections and background threads).
  - `client-name`
  - `client-type` values (`apache-hc5`)
- `dialogue.client.connection.create` (timer): Reports the time spent creating a new connection. This includes both connecting the socket and the full TLS handshake.
  - `client-name`
  - `client-type` values (`apache-hc5`)
  - `result` values (`success`,`failure`): Describes whether or not a connection was successfully established.
  - `address`: Describes the DNS address resolution strategy used for this connection.
    - `pre-resolved`: Pre-resolved addresses used for DNS-based node discovery.
    - `dns-lookup`: Standard dns-lookup immediately prior to connection creation.
- `dialogue.client.connection.connect` (timer): Reports the time spent within `socket.connect`. This does not include TLS.
  - `client-name`
  - `client-type` values (`apache-hc5`)
  - `result` values (`success`,`failure`): Describes whether or not a connection was successfully established.
  - `address`: Describes the DNS address resolution strategy used for this connection.
    - `pre-resolved`: Pre-resolved addresses used for DNS-based node discovery.
    - `dns-lookup`: Standard dns-lookup immediately prior to connection creation.
- `dialogue.client.connection.closed.partially-consumed-response` (meter): Reports the rate that connections are closed due to response closure prior to response data being fully exhausted. When this occurs, subsequent requests must create new handshakes, incurring latency and CPU overhead due to handshakes.
  - `client-name`
  - `client-type` values (`apache-hc5`)
- `dialogue.client.connection.create.error` (meter): Rate that connections have failed to be created (e.g. connection timeout, no route to host).
  - `client-name`
  - `client-type` values (`apache-hc5`)
  - `cause`
- `dialogue.client.connection.resolution.error` (meter): Rate that connections have failed due to host resolution.
  - `client-name`
  - `client-type` values (`apache-hc5`)
- `dialogue.client.connection.insecure.cipher` (meter): Meter describing the use of insecure ciphers to connect to this server.
  - `client-name`
  - `client-type` values (`apache-hc5`)
  - `cipher`: The insecure cipher used to connect to this server

### dialogue.client.pool
Connection pool metrics from the dialogue Apache client.
- `dialogue.client.pool.size` tagged `client-name`, `state` (gauge): Number of connections in the client connection pool in states `idle`, `pending`, and `leased`.

## Dialogue Clients

`com.palantir.dialogue:dialogue-clients`

### client.dns
Dialogue DNS metrics.
- `client.dns.tasks` (counter): Number of active Dialogue DNS update background tasks currently scheduled.
  - `kind`: Describes the type of component polling for DNS updates.
- `client.dns.refresh` (timer): Measures the time taken to complete a full pass polling for DNS updates.
  - `kind`: Describes the type of component polling for DNS updates.
- `client.dns.lookup` (meter): DNS resolver query metrics, on a per-hostname basis.
  - `result`
    - `success`: DNS resolution succeeded using `InetAddress.getAllByName`.
    - `fallback`: DNS resolution using the primary mechanism failed, however addresses were available in the fallback cache.
    - `failure`: No addresses could be resolved for the given hostname. Also recorded when the hostname does not exist (EAI_NONAME), which clears any fallback addresses.
- `client.dns.failure` (meter): DNS resolver query failures.
  - `error-type`: Describes the error type returned by getaddrinfo() when lookup fails.

### client.uri
Dialogue URI parsing metrics.
- `client.uri.invalid` tagged `channel-name` (meter): Meter which is incremented any time an invalid URI is read.

## Dialogue Core

`com.palantir.dialogue:dialogue-core`

### client
General client metrics produced by dialogue. These metrics are meant to be applicable to all conjure clients without being implementation-specific.
- `client.response` tagged `channel-name`, `service-name`, `endpoint`, `status` (timer): Request time split by status and endpoint (measured as the time taken by the dialogue client method call,
including retries, as well as queued time).
Possible status values are:
* success: 2xx requests, always excludes time spent reading the response body.
* failure:
  - QoS failures (429, 308, 503)
  - 500 requests
  - IOExceptions

- `client.deprecations` tagged `service-name` (meter): Rate of deprecated endpoints being invoked.

### dialogue.balanced
Instrumentation for BalancedChannel internals.
- `dialogue.balanced.score` tagged `channel-name`, `hostIndex` (gauge): The score that the BalancedChannel currently assigns to each host (computed based on inflight requests and recent failures). Requests are routed to the channel with the lowest score. (Note if there are >10 nodes this metric will not be recorded).

### dialogue.client
Dialogue-specific metrics that are not necessarily applicable to other client implementations.
- `dialogue.client.response.leak` tagged `client-name`, `service-name`, `endpoint` (meter): Rate that responses are garbage collected without being closed. This should only occur in the case of a programming error.
- `dialogue.client.request.retry` tagged `channel-name`, `reason` (meter): Rate at which the RetryingChannel retries requests (across all endpoints).
- `dialogue.client.request.retry.count` (histogram): Distribution of failed attempt counts per request. The value recorded is the number of failed attempts
before the terminal result. For "success", this equals the number of retries before a 2xx response.
For "failure" (retries exhausted), this equals maxRetries + 1 since the final attempt also failed.
For "non-retryable", this is the number of retryable failures before receiving a non-retryable response
(e.g. 4xx), or 0 if the request itself was not retryable (e.g. non-repeatable body).

  - `channel-name`
  - `result` values (`success`,`failure`,`non-retryable`)
- `dialogue.client.request.retry.exhausted` tagged `channel-name`, `reason` (counter): Count of requests that exhaust all retry attempts without receiving a successful response. The reason is
populated with the reason for which the last retry has failed.

- `dialogue.client.requests.queued` tagged `channel-name` (counter): Number of queued requests waiting to execute.
- `dialogue.client.requests.endpoint.queued` tagged `channel-name`, `service-name`, `endpoint` (counter): Number of queued requests waiting to execute for a specific endpoint due to server QoS.
- `dialogue.client.requests.sticky.queued` tagged `channel-name` (counter): Number of sticky queued requests waiting to try to be executed.
- `dialogue.client.request.queue.timeout` tagged `channel-name` (counter): Count of requests that are failed due to queue timeout.
- `dialogue.client.request.queue.cancelled` tagged `channel-name` (counter): Count of requests that are cancelled by the caller while waiting in the queue.
- `dialogue.client.request.queued.time` tagged `channel-name` (timer): Time spent waiting in the queue before execution.
- `dialogue.client.request.endpoint.queued.time` tagged `channel-name`, `service-name`, `endpoint` (timer): Time spent waiting in the queue before execution on a specific endpoint due to server QoS.
- `dialogue.client.request.sticky.queued.time` tagged `channel-name` (timer): Time spent waiting in the sticky queue before execution attempt.
- `dialogue.client.create` tagged `client-name`, `client-type` (meter): Marked every time a new client is created.
- `dialogue.client.reload` tagged `client-name`, `client-type` (meter): Marked every time a clients targets are reloaded, including initial creation.
- `dialogue.client.request.retry.diagnostic.retries` (meter): Retries scheduled after an attempt returned `Dialogue-Retries-Exhausted: true`, i.e. retries that
enforcing do-not-retry would have prevented. Includes retries cancelled during backoff, matching the
counting point of request.retry. Recorded when the logical request completes, since the outcome
isn't known before then, so counts lag by the request's duration. The result is the outcome of the logical
request. For "success" (a 2xx response), the retries rescued a request that enforcing do-not-retry would have
failed. For "failure" (any other outcome, including exhausted retries, a non-retryable response, an exception,
or cancellation), the scheduled retries did not rescue the request.

  - `channel-name`
  - `result` values (`success`,`failure`)
- `dialogue.client.request.retry.diagnostic.requests` (meter): Logical requests that scheduled at least one retry after an attempt returned `Dialogue-Retries-Exhausted: true`,
including retries cancelled during backoff. For "success", enforcing do-not-retry would have failed the request
instead. For "failure", it would have failed anyway, with fewer scheduled retries. Dividing
request.retry.diagnostic.retries by this metric for the same result gives the average scheduled retries per
affected request.

  - `channel-name`
  - `result` values (`success`,`failure`)

### dialogue.concurrencylimiter
Instrumentation for the ConcurrencyLimitedChannel
- `dialogue.concurrencylimiter.max` tagged `channel-name`, `hostIndex` (gauge): The maximum number of concurrent requests which are currently permitted. Additively increases with successes and multiplicatively decreases with failures.
- `dialogue.concurrencylimiter.in-flight` tagged `channel-name`, `hostIndex` (gauge): The number of concurrent requests which are currently running.

### dialogue.nodeselection
Instrumentation for which node selection strategy is used
- `dialogue.nodeselection.strategy` tagged `channel-name`, `strategy` (meter): Marked every time the node selection strategy changes

### dialogue.pinuntilerror
Instrumentation for the PIN_UNTIL_ERROR node selection strategy.
- `dialogue.pinuntilerror.success` tagged `channel-name`, `hostIndex` (meter): Meter of the requests that were successfully made, tagged by the index of the inner channel. (Note if there are >10 nodes this metric will not be recorded).
- `dialogue.pinuntilerror.nextNode` tagged `channel-name`, `reason` (meter): Marked every time we switch to a new node, includes the reason why we switched (limited, responseCode, throwable).
- `dialogue.pinuntilerror.reshuffle` tagged `channel-name` (meter): Marked every time we reshuffle all the nodes.

### dialogue.roundrobin
Instrumentation for the ROUND_ROBIN node selection strategy (currently implemented by BalancedChannel).
- `dialogue.roundrobin.success` tagged `channel-name`, `hostIndex` (meter): Meter of the requests that were successfully made, tagged by the index of the host. (Note if there are >10 nodes this metric will not be recorded).

## Call Context

`com.palantir.callcontext:call-context`

### callcontext.deadline
Metrics for deadlines stored in the call context.
- `callcontext.deadline.expired` (meter): Marked every time a deadline expiration is reached
  - `cause`
    - `internal`: A deadline expiration was caused by an internal process, such as a server's inability to meet its own internal deadline even though a client provided ample time.
    - `external`: A deadline expiration was caused due to the inability to meet an externally provided deadline, such as a server being unable to complete required work before a client-provided deadline elapses.
  - `intent`: Describes the intent (or not) to propagate an expired deadline on further RPC calls.
    - `throw`: Enforcement was enabled for this trace at the time the deadline expiration was reached, and an exception was thrown.
    - `propagate`: Deadline propagation was enabled for this trace at the time the deadline expiration was reached. This means that further RPC calls will still potentially propagate an expired deadline value.
    - `propagate-already-expired`: Deadline propagation was enabled for this trace, but the deadline had already expired by the time it was first received.
  - `budget`: Records the original deadline budget bucket at the time of a deadline expiration.
    - `sub-100ms`: Original deadline budget was less than 100 milliseconds.
    - `sub-1s`: Original deadline budget was less than 1 second.
    - `sub-10s`: Original deadline budget was less than 10 seconds.
    - `sub-100s`: Original deadline budget was less than 100 seconds.
    - `above-100s`: Original deadline budget was 100 seconds or more.
- `callcontext.deadline.divergence` (meter): Marked when the call context and the trace disagree on a request's deadline. Each mark is a read whose deadline changes once deadlines are read from the call context instead of the trace.
  - `kind`
    - `context-only`: The call context has a deadline and the trace doesn't, for example because the code started a new trace.
    - `trace-only`: The trace has a deadline and the call context doesn't.
    - `different`: Both have a deadline, but their remaining times differ by more than 100 ms.

## Conjure Java Jackson Serialization

`com.palantir.conjure.java.runtime:conjure-java-jackson-serialization`

### json.parser
Metrics produced instrumented Jackson components.
- `json.parser.string.length` tagged `format` (histogram): Histogram describing the length of strings parsed from input.

## Deadlines

`com.palantir.deadlines:deadlines`

### deadline
Metrics for deadlines.
- `deadline.expired` (meter): Marked every time a deadline expiration is reached
  - `cause`
    - `internal`: A deadline expiration was caused by an internal process, such as a server's inability to meet its own internal deadline even though a client provided ample time.
    - `external`: A deadline expiration was caused due to the inability to meet an externally provided deadline, such as a server being unable to complete required work before a client-provided deadline elapses.
  - `intent`: Describes the intent (or not) to propagate an expired deadline on further RPC calls.
    - `throw`: Enforcement was enabled for this trace at the time the deadline expiration was reached, and an exception was thrown.
    - `propagate`: Deadline propagation was enabled for this trace at the time the deadline expiration was reached. This means that further RPC calls will still potentially propagate an expired deadline value.
    - `propagate-already-expired`: Deadline propagation was enabled for this trace, but the deadline had already expired by the time it was first received.
    - `ignore`: Deadline propagation was disabled for this trace at the time the deadline expiration was reached. This means that further RPC calls will not propagate an expired deadline value any more.
  - `budget`: Records the original deadline budget bucket at the time of a deadline expiration.
    - `sub-100ms`: Original deadline budget was less than 100 milliseconds.
    - `sub-1s`: Original deadline budget was less than 1 second.
    - `sub-10s`: Original deadline budget was less than 10 seconds.
    - `sub-100s`: Original deadline budget was less than 100 seconds.
    - `above-100s`: Original deadline budget was 100 seconds or more.

## Tritium Caffeine

`com.palantir.tritium:tritium-caffeine`

### cache
Cache statistic metrics
- `cache.request` (meter): Count of cache requests
  - `cache`
  - `result` values (`hit`,`miss`)
- `cache.load` (timer): Count of successful cache loads
  - `cache`
  - `result` values (`success`,`failure`)
- `cache.eviction` tagged `cache`, `cause` (meter): Count of evicted entries
- `cache.eviction.weight` tagged `cache`, `cause` (meter): Count of evicted weights
- `cache.estimated.size` tagged `cache` (gauge): Approximate number of entries in this cache
- `cache.weighted.size` tagged `cache` (gauge): Approximate accumulated weight of entries in this cache
- `cache.maximum.size` tagged `cache` (gauge): Maximum number of cache entries cache can hold if limited
- `cache.stats.disabled` tagged `cache` (meter): Meter marked when `CaffeineCacheStats.registerCache` is called on a cache that does not record stats using `caffeineBuilder.recordStats()`.

## Tritium Metrics

`com.palantir.tritium:tritium-metrics`

### executor
Executor metrics.
- `executor.submitted` tagged `executor` (meter): A meter of the number of submitted tasks.
- `executor.running` tagged `executor` (counter): The number of running tasks.
- `executor.duration` tagged `executor` (timer): A timer of the time it took to run a task.
- `executor.queued-duration` tagged `executor` (timer): A timer of the time it took a task to start running after it was submitted.
- `executor.scheduled.overrun` tagged `executor` (counter): A gauge of the number of fixed-rate scheduled tasks that overran the scheduled rate. Applies only to scheduled executors.
- `executor.threads.created` tagged `executor` (meter): Rate that new threads are created for this executor.
- `executor.threads.running` tagged `executor` (counter): Number of live threads created by this executor.

### instrumentation
Instrumentation metrics.
- `instrumentation.invocation` (timer): A timer of the time it took to execute an invocation.
  - `service-name`
  - `endpoint`
  - `result` values (`success`,`failure`)

### jvm.gc
Java virtual machine garbage collection metrics.
- `jvm.gc.count` tagged `collector` (gauge): The total number of collections that have occurred since the JVM started.
- `jvm.gc.time` tagged `collector` (gauge): The accumulated collection elapsed time in milliseconds.
- `jvm.gc.finalizer.queue.size` (gauge): Estimate of the number of objects pending finalization. Finalizers are executed in serial on a single thread shared across the entire JVM. When a finalizer is slow and blocks execution, or objects which override `Object.finalize` are allocated more quickly than they can be freed, the JVM will run out of memory. Cleaners are recommended over implementing finalize in most scenarios.

### jvm.memory.pools
Java virtual machine memory usage metrics by memory pool.
- `jvm.memory.pools.max` tagged `memoryPool` (gauge): Gauge of the maximum number of bytes that can be used by the corresponding pool.
- `jvm.memory.pools.used` tagged `memoryPool` (gauge): Gauge of the number of bytes used by the corresponding pool.
- `jvm.memory.pools.committed` tagged `memoryPool` (gauge): Gauge of the number of bytes that the jvm has committed to use by the corresponding pool.
- `jvm.memory.pools.init` tagged `memoryPool` (gauge): Gauge of the number of bytes that the jvm initially requested to the os by the corresponding pool.
- `jvm.memory.pools.usage` tagged `memoryPool` (gauge): Gauge of the ratio of the number of bytes used to the maximum number of bytes that can be used by the corresponding pool.
- `jvm.memory.pools.used-after-gc` tagged `memoryPool` (gauge): Gauge of the number of bytes used after the last garbage collection by the corresponding pool. Note that this metrics is not supported by all implementations.

### tls
Transport layer security metrics.
- `tls.handshake` tagged `context`, `cipher`, `protocol` (meter): Measures the rate of TLS handshake by SSLContext, cipher suite, and TLS protocol. A high rate of handshake suggests that clients are not properly reusing connections, which results in additional CPU overhead and round trips.