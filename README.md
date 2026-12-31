# Tendril

See what your Spring Boot application actually does. Trace requests, inspect SQL, replay calls, mock dependencies and generate tests in IntelliJ IDEA. Supports Java and Kotlin without an Ultimate subscription.

[Development roadmap](ROADMAP.md)

| | |
|---|---|
| **Configuration** | Completion in `application*.yml` and `.properties`; unknown and missing-key inspections; navigation both ways between a key and the code that reads it (profiles and modules aware) |
| **Beans** | Gutter icons between injection points and bean definitions; missing, ambiguous and circular bean inspections |
| **Spring Data JPA** | Completion, navigation and rename for entities, attributes and parameters inside `@Query`; unknown entity / attribute and parameter-binding inspections |
| **Endpoints** | Incoming endpoints and outgoing Feign clients in one window, with the address each client resolves to per profile; focus mode; copy as cURL; open an endpoint or a Feign call in Swagger UI; an API Docs tab that shows OpenAPI documents (own, called services, spec files) with Send Request, Go to Source and Generate Feign Client (an operation, a tag or a selection, into an existing interface or a new client, with record or class DTOs in `request` / `response` packages, headers and `@SpringQueryMap`) |
| **HTTP client** | `.http` files with a run arrow per request, or send straight from an endpoint or a Feign call; `{{variables}}`, `http-client.env.json` |
| **Running application** | Actuator window (health, beans, mappings, env, loggers, conditions); Scheduled Tasks window with next and last runs and Run Now; Recordings of incoming requests, Feign calls and Rabbit/Kafka input, with replay, paused and resumed while the application runs; mocked responses for Feign clients and endpoints; links and fixes in the "APPLICATION FAILED TO START" report; logger names in the console go to the class and change its level |

See [CHANGELOG.md](CHANGELOG.md) for what each release contains.

## Inspect recorded traffic

- In **Endpoints → Incoming**, hover a route to send a request, copy its URL, see recordings or toggle a favorite. Use **All** to switch to **Favorites** or the 20 most recently used endpoints. The latest status and duration match by method and route across recorded applications.
- In **Recordings → Overview**, select a peak duration to open that request. Counts cover the recordings still in memory across all applications. A slow request takes at least 500 ms. The slow SQL filter measures total time per template within a request.
- Use **Filters** to complete a partial token or save a search in the project workspace (up to 15 per tab). Avoid saving sensitive query strings. Quick links replace the current filters.
- **SQL** initially lists the most expensive templates first. Choose **Sort by count** to see repeated queries, **Hide templates** for a compact report, or **Controller** to visit the request handler. **Timeline** shows the longest outgoing call. **Replay result** compares elapsed times as well as responses.

### Explore recorded traffic

**Overview → Summary** shows P95 latency and the last 50 request durations. In **Overview → Analysis**, choose a view and double-click a row or press Enter to open the associated recording or local source when available.

| View | What it measures |
|---|---|
| Insights | Repeated method, URL and body within a flow, possible N+1, SQL totals ≥ 500 ms, responses ≥ 1 MiB, arrays with at least 100 elements and no common paging parameters, and ≥ 30% errors over the last 10–50 requests per process. Unobserved endpoints come from the local service snapshot. Each finding needs review. |
| SQL Explorer | Totals and weighted averages by template across retained requests. Set a baseline, clear the request list and run another workload to compare total milliseconds. Repository opens a captured repository or DAO frame from the most expensive request when available. Proxy-only stacks may lack this information. |
| Service Map | Live outbound calls grouped by source and destination with counts, average time and errors. Source rows come from the local Feign snapshot. The diagram shows the first five filtered edges. |
| Channels | Counts per transport, exchange and destination. Open the latest event in a group to inspect it. |

Select **Request Flow** or press Alt+F on an incoming request. Expand calls to see linked services. Matching uses existing W3C trace headers or a unique matching request/correlation ID, HTTP method, path and time window. No headers are injected. Only messages sharing the application and flow are attached. A star marks the longest call or cumulative SQL template time per request. **JSON tree** (Alt+J) expands complete JSON payloads. **Compare previous** opens the IDE diff against the preceding retained text response for the same method and route.

### HTTP collections

In **Endpoints → Collections**, save entries such as `Orders/Create` and `Orders/Read` with Ctrl+S. Send with Ctrl+Enter. **Run folder** sends saved requests in list order and stops on errors, redirects or changes of origin. History holds 100 session results. Select an environment defined in the project's HTTP environment files. Saved text is plain workspace data. Keep secrets in variables and use `Authorization: Bearer {{bearer}}` for the session token.

Put `# @capture id /data/id` before the first request line to extract a JSON scalar for the next request, such as `GET {{baseUrl}}/orders/{{id}}`. Postman import supports nested folders, raw URLs, headers and raw bodies. Scripts, authentication settings, collection variables and multipart bodies are not imported. Review custom headers, bodies and URLs before saving.

## When Messages is empty

Open **Recordings → Messages → Diagnostics**. Start the application with the current recorder and allow one heartbeat (about 15 seconds) after startup. Each connected application reports the Spring adapters installed in that process. The report includes no payloads, bean names or broker addresses.

- **listener** and **batch** mean the recorder attached to a listener container factory. **producer** means it attached to a Spring KafkaTemplate or RabbitTemplate. These indicators do not confirm broker connectivity or actual traffic.
- **no hooks** means the adapter loaded but no supported bean has been instrumented yet. **failed** means an installation step failed. Check the Spring library version and custom factories.
- Resume paused recording, clear filters with **All**, then send or receive a new message through that application. **Sent** and **Received** filter direction. A RabbitMQ publish is recorded before broker confirmation. Kafka sends are recorded on the producer callback.
- Direct broker clients and traffic handled only by other processes are outside these Spring adapters. The recorder does not browse broker history.

**New message** and **Edit and send** open the Kafka/RabbitMQ text editor. Check the target application and routing before sending. Kafka recordings show partition, offset and consumer group when available. Additional read-only adapters observe Spring JMS listener containers and JmsTemplate.convertAndSend (including ActiveMQ) and Spring Cloud Stream functional channels named like orders-in-0 and orders-out-0. A channel event confirms local processing only. Binder-level recordings may also appear.

Run `./gradlew :recorder:brokerTest` for embedded Kafka and ActiveMQ broker tests and a Spring Integration channel test. Broker libraries are isolated from the agent.

## Generate Feign client URLs

Clients without a `url` get one that is read from the configuration, under a key made from their `name`. Clients with the same service name share one key; clients that have a `url` are left alone.

1. In **Endpoints**, open the Feign clients and choose **More → Generate Client URLs…**. Right-click a client, or press Alt+Enter on its `@FeignClient`, to do it for one service only.
2. Check the key and address of each service. Where no address is known, a dummy such as `http://replace-with-original-url/cash-credit` is filled in: replace it here, fill all of them from a pattern such as `http://gateway/{name}`, or search the configuration for `replace-with-original-url` later.
3. **Apply** changes the clients and the configuration files together; one undo takes both back. The result is in `tendril-feign-report.yml` in the project folder.

| `name` in the client | Generated `url` |
|---|---|
| `${feign.client.cash-credit.name}` | `${feign.client.cash-credit.url:}` |
| `DOMAIN.SUBDOMAIN.cash-credit` | `${feign.client.domain.subdomain.cash-credit.url:}` |

A client with a `url` calls that address directly, without service discovery or load balancing. The generated `url` has an empty default (the `:` at the end): where the key is missing, the application still starts and the client goes by its `name`, through service discovery. That includes tests whose own `application.yml` replaces the main one.

## Check Feign contracts

Tendril compares each Feign method with the endpoint it calls and marks what will fail or lose data at runtime.

1. Link the called projects under **Settings → Tools → Tendril** and open each of them once with this version. A project that is closed later is read as it was last saved. Applications in other modules of the same project need no link.
2. Open a Feign client. Differences are marked on the method, the parameter or the return type; Alt+Enter opens the called endpoint.
3. **Endpoints → Outgoing → More → Check Contracts** checks all clients at once. For services that are not linked it reads `/v3/api-docs` from the address of the client.

Reported: unknown paths and verbs, missing or unread query parameters, required headers, a missing or unread body, request fields the service does not know, required fields that are not sent, response fields that never arrive, enum constants the client lacks, and mismatched types. Response fields the client simply leaves out are not reported.

The JSON shape comes from the code, so types with custom serializers, `@JsonTypeInfo`, `@JsonValue` and the like are not compared, and neither are responses when the project has a `ResponseBodyAdvice` or a Feign `Decoder` of its own. Settings made on an `ObjectMapper` bean in code are not seen. When an application maps endpoints on interfaces or with router functions, its missing paths are not reported.

## Investigate a request

1. Start the application with the Tendril recorder. For a custom launch, choose **Recordings → Copy Agent Argument**, add the copied argument to the JVM options and restart the application.
2. Exercise an endpoint and select the request under **Incoming**. Open **Timeline** for Feign calls and aggregate SQL time. Use the source action to jump to the controller.
3. Check **SQL** for counts and elapsed time per template. A SELECT executed at least five times is marked as a possible N+1. Loops and retries can also cause repeats. SQL summaries have no individual start times.
4. Choose **Generate Test** to create a Java or Kotlin MockMvc test with recorded Feign stubs. You can skip the response body assertion, name JSON keys to omit at every nesting level, or extract the request body into a local variable. Review the generated assertions before committing.

### Narrow down recordings

Combine filters in the search field. Each condition must match. The remaining text searches the path, outgoing host or message destination. Hover over the field for examples.

| Search | Matches |
|---|---|
| `/orders method:POST status:5xx min:250ms` | Failed POSTs to paths containing /orders that took at least 250 ms |
| `handler:Order has:n+1` | Handlers containing Order with a repeated SELECT |
| `client:Billing status:404` | Billing client calls returning 404 |
| `flow:3 has:mock` | Mocked calls on flow 3. Flow numbers can repeat across application runs. |
| `orders has:error` | Failed calls or messages matching orders |

Use `has:sql` to find requests with SQL summaries. In **SQL**, choose **Set SQL baseline**, then select another request. The report shows current minus baseline totals and matches exact SQL templates, listing the largest absolute time changes first. A missing SQL summary cannot establish that a request ran zero queries. **Clear baseline** removes the snapshot.

After replay, **Replay result** lists up to 20 added, removed or changed JSON paths using JSON Pointer syntax. Object key order is ignored, array positions matter and a recorded `"***"` matches any present value. Binary and truncated recordings skip the path report.

### Multiple applications

Run the services in the same IDE project. Timeline links a Feign call to a unique incoming recording in another application when both carry the same W3C version 00 trace and parent span IDs. Remote bars use recorded wall clocks. Tendril does not inject headers. Missing headers, ambiguous retries and evicted recordings can leave gaps.

The application selector shows queue occupancy and cumulative lost events from the latest recorder heartbeat. Lost events include rejected enqueues, serialization and delivery failures, discarded backlog and failed announcements. Requests skipped before capture are outside this count. The IDE accepts protocol v1 and legacy unversioned events.

### Explore dependencies and data

Select a bean in **Spring Beans** to see candidate dependencies (→), possible consumers (←) and detected eager cycles. These edges come from source analysis. Conditional beans can differ at runtime.

In **App Data → Redis**, the latest search and key selection take precedence over late replies.

### SQL capture

Incoming HTTP recordings carry SQL summaries by default. To turn them off, clear "Record the SQL of incoming requests" in Settings | Tools | Tendril | Recorder, or set `tendril.recorder.sql=false` in the application configuration. The SQL tab counts synchronous JDBC prepared-statement executions and shows total execution time by template. It does not collect bound parameters. Complex SQL text may be omitted. Replay the request and inspect the new incoming recording to compare counts and timings.

## Editor performance

Under **Settings → Tools → Tendril → Editor performance**, you can turn off unknown Spring property warnings and unused custom property warnings independently for YAML and properties files. IntelliJ’s inspection profile must also enable each check.

While you edit, Tendril waits for 350 ms of inactivity before running these checks. Automatic mode extends the pause to 900 ms for files of at least 16,384 characters or projects with at least 20 modules or 50 discovered Spring config files. Turn off automatic mode to use the shorter pause everywhere. Explicit batch inspections run immediately.

Choose **Refresh statistics** to see the project session’s config index builds and their total time, key searches, cached lookups and deferred checks. The counters stay in memory and contain no keys or values. Index build time includes background work, so it cannot be used as a measure of typing latency.

## Requirements

IntelliJ IDEA 2025.3 or later (build 253+). The Maven integration of the recorder needs the bundled Maven plugin; everything else works without it.

## Installing

Until Tendril is on the JetBrains Marketplace, install it from the zip:

1. Download `tendril-<version>.zip` from the [latest release](https://github.com/hburaksavas/tendril/releases/latest) (do not unpack it).
2. In IntelliJ IDEA open **Settings | Plugins**, click the gear icon, choose **Install Plugin from Disk...** and select the zip.
3. Restart the IDE when asked.

To update, install the newer zip the same way; it replaces the old version.

## Building

```
./gradlew buildPlugin     # build/distributions/tendril-<version>.zip
./gradlew test            # unit, light-fixture and recorder tests
./gradlew runIde          # a sandbox IDE with the plugin
```

To use a local IntelliJ IDEA installation, add `-PtendrilLocalIde=/path/to/idea` to the Gradle command. With the remaining dependencies cached, add `--offline` to build without downloading dependencies.

`recorder/` is a separate module: the agent jar that records a running application. It is built and bundled into the plugin
by `buildPlugin`; its tests run with `./gradlew :recorder:test`. What the recorder costs the application is measured by
`RecorderOverheadBenchmark`: run it with `TENDRIL_BENCH=1` and `TENDRIL_BENCH_SCENARIO=off`, `away`, `receiving` or
`sql` (cost per JDBC statement), one scenario per run; each appends to `recorder/build/recorder-benchmark.txt`.
`RecorderFootprintTest`, part of the normal tests, checks that the idle recorder allocates nothing on the application's
threads and that a recorded SQL statement costs only its wrapper.

To try everything, open the sample project from the `tendril-playground` repository (a Java and a Kotlin Spring Boot app
that contain one example of each feature, including deliberately wrong code for the inspections).

## Releasing

The version lives in `gradle.properties` (`pluginVersion`). To release:

1. Move the finished entries of `CHANGELOG.md` from *Unreleased* to a new `## [x.y.z]` section.
2. Set `pluginVersion` to `x.y.z`, commit.
3. Tag and push: `git tag vx.y.z && git push --tags`.

The `Release` workflow builds and tests the tag, attaches the plugin zip to a GitHub release, and, when the
repository has the secrets below, signs the plugin and publishes it to the JetBrains Marketplace. A version with a suffix
(`0.2.0-beta.1`) goes to the matching Marketplace channel and is marked as a pre-release on GitHub.

| Secret | Purpose |
|---|---|
| `PUBLISH_TOKEN` | JetBrains Marketplace token |
| `CERTIFICATE_CHAIN`, `PRIVATE_KEY`, `PRIVATE_KEY_PASSWORD` | plugin signing ([how to create them](https://plugins.jetbrains.com/docs/intellij/plugin-signing.html)) |

Without them the workflow still produces the zip and the GitHub release.

## Continuous integration

`Build` runs the tests and builds the plugin on every push and pull request. `Verify` (manual, and weekly) runs the
IntelliJ Plugin Verifier against the recommended IDE versions, which catches use of APIs that changed.
