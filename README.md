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
