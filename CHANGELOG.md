# Changelog

All notable changes to Tendril. The section of the version being built becomes the "What's New" text of the plugin.

## [0.24.3]
### Editor performance
- Unknown and unused Spring property checks wait for a pause in typing. Large projects and files get a longer pause automatically.
- Config usage checks reuse searches across value edits. Editing unrelated YAML or properties files keeps the Spring navigation index intact.
- Settings → Tools → Tendril now has separate controls for both checks, automatic mode and session statistics.

## [0.24.2]
### Performance
- Editing YAML or properties files reuses keys from unchanged files for navigation and Spring config imports.
- Config lookups reuse module dependencies until the project structure changes.
- Editing pom.xml no longer triggers a service map rebuild or a fresh search for enum message keys.

## [0.24.1]
### Performance
- The Recordings window refreshes once for a burst of events and rests while it is hidden.
- Typing in a method body no longer searches the project for `@EnableScheduling` again.
- Connections to the running application release their threads at once, and saved service maps of other projects no longer stay in memory.

## [0.24.0]
### Recordings
- Overview shows request counts, P95 latency, errors and recent durations. Open Analysis to explore Insights, SQL Explorer, Service Map and Channels.
- Request Flow links recorded calls across services using existing trace or correlation headers. Inspect JSON as a tree and compare responses side by side.
- Filter recordings with presets and saved searches. Compare SQL totals with a baseline and jump to repository code when available.

### Messaging
- Messages shows adapter diagnostics, direction, Kafka consumer groups, partitions and offsets. Compose or edit text messages for Kafka and RabbitMQ.
- Capture Spring JMS listener traffic and JmsTemplate.convertAndSend calls, including ActiveMQ, and observe Spring Cloud Stream functional channels.
- Restart applications with the updated recorder to enable the new capture features.

### Endpoints and HTTP
- Mark favorites, revisit recent endpoints and see the latest recorded status and duration.
- Collections groups requests into folders with environment variables, session Bearer tokens, response value extraction and sequential runs. Import Postman folders and requests with raw bodies.

## [0.23.2]
### Feign clients
- Generate Client URLs writes the `url` with an empty default, such as `${feign.client.cash-credit.url:}`. Where the key is missing the application still starts, and the client is called by its name through service discovery.

## [0.23.1]
### Feign clients
- Generate Client URLs only touches clients without a `url`. Clients of the same name with different urls are no longer a conflict.
- When no address is known, the configuration gets a dummy such as `http://replace-with-original-url/cash-credit` to replace, and the row is selected.
- It also works when the name is not in the configuration files, when there are only profile files or a `bootstrap.yml`, and when another value is in the way of the key.

## [0.23.0]
### Feign clients
- Feign methods are compared with the endpoint they call, and what does not fit is marked in the code: a path or verb the service does not have, a missing context path, parameters or a body one side needs and the other does not send, request fields the service drops, response fields that never arrive, enum constants the client cannot read, and types that do not match.
- The other side is read from the linked projects (open or saved) or, for a service that is not linked, from its OpenAPI document. A quick fix opens the called endpoint.
- Check Contracts in the More menu of the outgoing calls, in a client's context menu and in Find Action lists every difference, and the services that could not be checked with the reason.
- Find Service Calls also finds the application `orders` for a client named `DOMAIN.SUBDOMAIN.orders`, and by a host such as `orders.shop.svc.cluster.local`.

## [0.22.0]
### Feign clients
- Generate Client URLs gives the clients of each service name one `url`, such as `${feign.client.cash-credit.url}`, and adds the key to the application's YAML or properties files. A name read from `${….name}` gets its `.url` beside it.
- A preview shows the key and address of every service before anything is written. Start it from the More menu or a client in Endpoints, with Alt+Enter on `@FeignClient`, or from Find Action.
- Each run writes `tendril-feign-report.yml` with the changes, conflicts and skipped services.
### Performance
- Editing a configuration file with many keys of your own no longer searches the whole project for each of them after every change (800 classes, 240 keys: 0.2 s instead of 1.7 s).
- Finding the addresses of Feign clients that only have a name is much faster in large configurations (200 clients: 0.5 s instead of 4.3 s).

## [0.21.1]
### Recordings
- Combine path searches with HTTP method, status, duration, handler, client, flow and SQL filters.
- Set a SQL baseline and compare execution counts and elapsed time across requests.
- Replay results list changed JSON paths and ignore object key order.

## [0.21.0]
### Recordings
- Timeline shows SQL totals and links remote requests using existing W3C trace headers. The SQL tab flags repeated SELECT statements as possible N+1 queries.
- Generate Test can omit response assertions, ignore JSON keys and extract a request fixture.
- The application selector reports recorder queue occupancy and lost events. Versioned events remain compatible with legacy recorders.

### Spring Beans and App Data
- Select a bean to see its dependencies, consumers and cycles.
- Redis ignores stale search and selection responses.

## [0.20.2]
### Performance
- Typing a comment or blank space between members, or anything in a YAML, properties or HTML file, no longer makes the plugin rebuild its picture of the project's beans, endpoints, entities and configuration classes
- Finding which beans fit which injection points is much faster in large projects (1500 beans: 0.3 s instead of 2.3 s), and highlighting passes no longer wait for each other while they do it, which could hold up a keystroke
- Editing a message bundle no longer searches the code for every key of the file after each change
- A string in an enum constant is looked up as a message key only in files that call `getMessage`, and only in projects with message bundles, instead of following its getter through the whole project
### Recordings
- The recording you are reading stays, in the list and in the details, when newer ones push it out of the last N kept, until you select another
- Arriving recordings no longer scroll the list back to the selected one; a list scrolled down stays on the rows it shows. Messages has the "new recordings" link too
- Fixed: the Timeline and Generate Test mixed in Feign calls of another application, or of the run before a restart, that happened to have the same flow number
- A body the recorder cut off at 64 KB says so in its caption ("first 64 KB"), and a binary one that it is Base64. A cut-off request or message is no longer sent again or put into a test, and a cut-off response no longer becomes a broken mock
- The replay result no longer says "different body" for what the recorder hid (`***`), cut off or recorded as binary, and it names the headers it was sent without, such as Authorization. Republishing a message leaves hidden headers out instead of sending `***`
- Leaving a replayed recording goes back to the tab that was open before the replay
- Calls to hosts such as `order_service` show their host, and sending them again asks first as for any other host
- The whole address is in the tooltip of a row and of the details' title; "Open as .http" leaves a binary body out, with a note

## [0.20.1]
### Recordings
- Fixed: after a replay, picking another recording (or the new recording the replay made) left the Request and Response tabs blank: the Replay result tab, hidden for a recording that was not replayed, stayed on screen over them

## [0.20.0]

### JSON
- "Open as JSON Tab" in the context menu of every body Tendril shows (recorded requests, responses and messages, HTTP responses, App Data values, Redis values): the JSON opens in a tab of the IDE's JSON editor, with folding, structure view, search, JSONPath and formatting. With a part selected, only that part opens. The tab is named after where the JSON came from (`POST /orders response`, a queue, a Redis key) and holds a copy
- "Create DTO from JSON…" next to it, and in the editor of any JSON file: writes a Java record, a Java class with Lombok's `@Data` or Kotlin data classes into a package you choose, with a preview. Nested objects become nested types named after their field, the elements of an array are merged into one type (a field some of them lack is nullable in Kotlin), names such as `order_id` or `class` become valid fields with `@JsonProperty`, and dates, date-times and UUIDs in strings get `LocalDate`, `LocalDateTime` / `OffsetDateTime` and `UUID`. The class name is suggested from where the JSON came from (`GET /orders/7 response` → `OrderResponse`)
- "Open Embedded JSON" in the same menus: JSON held in the string at the caret (`"payload": "{\"id\":1}"`), also as Base64 or hex inside it, opens formatted in a JSON tab. In a JSON file or an editable value (a Redis value), editing the tab writes the JSON back into the string, escaped on one line, while the tab is valid JSON. "Open as JSON Tab" also opens a whole body sent as a JSON string, Base64 (recorded messages) or hex (`0x…` database and Redis values) as the JSON it holds
- "Open as Table" (and "Open Array as Table" in JSON files, for the array the caret is in): a JSON array opens as rows and columns in the App Data result grid, to sort by any column, filter, see a value in full and copy rows as CSV, TSV or JSON. Nested objects become `address.city` columns (three levels), arrays and deeper objects stay in one cell; an object holding one array (a page of results) shows that array. Up to 10,000 elements
- "JSON Path and Value" submenu in the same menus: Copy JSONPath (`$.items[2].price`, `$['odd key']`) and Copy JSON Pointer (`/items/2/price`) of the value at the caret (on a member's name, its value), Copy Value (an object or array formatted, a string without its quotes), and Open Value in Tab for an object or array. A body that is cut off still gives the path up to where it goes
- "JSON Conversions" submenu in the same menus, on the selection or the whole text: Format, Minify and Sort Keys (numbers kept as written), Escape and Unescape (in a JSON file they replace the text, in a body Tendril shows they copy), and Copy as Java String, Kotlin String, YAML, `.http` body or cURL data. A body carrying JSON as a string, Base64 or hex converts too
- A body the recorder cut off at 64 KB still opens as JSON: Open as JSON Tab closes it off (a cut string is closed, a member left without a value gets null, the open objects and arrays are closed) and marks where it stops with a "… cut off here" entry, under a "(cut off)" title. Open as Table shows the rows that are there as "First N elements", and Create DTO from JSON uses what is there
- `.http` request bodies that start with `{` or `[` are JSON: highlighting, error marks and folding, with `{{variables}}` accepted in values, inside strings and as names. "Format JSON Body" in the editor menu formats the body under the caret and keeps its variables

### Recordings
- New "Pause Recording" / "Resume Recording" in the Recordings tab row (and Find Action, so it can have a shortcut): switches recording off and on in every running application of the project at once, without a restart. While paused the recorder passes everything straight through and costs the application nothing; mocks still answer. An application that starts or restarts while paused is paused as it connects. The status reads "Paused", and names any application whose recorder is too old to be switched
- The recorder costs the application nothing while the IDE is not listening (closed, or behind): requests, Feign calls and messages pass straight through, with no copying, counting or JSON. Recording starts again within a few seconds of the IDE answering
- While recording, the application's threads only copy what an event needs; the JSON is written on the recorder's own thread. The SQL tab's templates are worked out there too, instead of with two regular expressions on every JDBC execution
- Events waiting for the IDE hold at most 8 MB; beyond that (or 500 events) new ones are dropped instead of held in memory
- Events reach the IDE over one kept-open connection, without the delayed-ACK stall that made the recorder fall behind and drop events under load
- Feign responses are no longer read into memory by the recorder: they go back to the caller as they came, and the recording keeps a copy of the first 64 KB the caller reads (sent once the body is read or closed). Streamed responses (`Response`, `InputStream`) reach the caller as they arrive
- Rabbit and Kafka messages, received and sent, are copied when they pass and written as JSON on the recorder's thread, not the listener's or sender's
- SQL recording no longer goes through reflection for every call on a prepared statement (`setInt`, `setString`, ...): about 24 bytes and 0.2 µs per statement, from 160 bytes and 0.5 µs
- The HTTP filter no longer uses Spring's `OncePerRequestFilter` (which builds an attribute name and sets an attribute on every request): with nothing to record and nothing mocked it does not look at the request at all. `RecorderFootprintTest` fails if the idle recorder starts allocating on the application's threads again
- Fixed: with the recorder attached, async endpoints (`CompletableFuture`, `Callable`, `DeferredResult`, `StreamingResponseBody`) answered with an empty body
- Fixed: the recorder held every response back until it was complete, so server-sent events and other streams reached the client only when they ended (a client waiting on them timed out). Responses now go to the client as the application writes them, with the application's own headers; the recording keeps a copy of the first 64 KB
- Fixed: an endpoint mock answered in every running application that served its path, so a BFF and the backend it calls (often the same paths) both answered with it. An endpoint mock named after a controller method now answers only in the application that has that method

## [0.19.0]

### Recordings
- Messages the application sends are recorded too: what `RabbitTemplate` publishes (with its exchange and routing key, in the flow of the request that sent it) and what `KafkaTemplate` sends (with the partition and offset the broker gave it, or the error). The Messages tab marks each message sent or received.
- Spring Boot 3.4 to 4.1 are supported: the recorder's tests run with the libraries of Spring Boot 3.4, 3.5 and 4.1 (Spring Kafka 4, Spring AMQP 4, Jackson 3). A test generated from a recording uses the `@AutoConfigureMockMvc` and Jackson of the project's Spring Boot.
- After an application context closes, its recordings no longer point the IDE to a control port nothing answers.
- Messages from `@RabbitListener` methods are recorded again with Spring AMQP 3.x: the recorder looked for the listener advice where Spring AMQP 2.x kept it, and silently recorded nothing.
- Batch `@KafkaListener` methods are recorded too, and an application's own Kafka interceptor keeps getting its `success`, `failure` and thread-state calls.

### Memory
- The Spring Boot configuration metadata is read once and shared by every module and IDE window with the same libraries, instead of a copy per module (over a megabyte each).

## [0.18.2]

### Messages
- A key in an enum constant, `USER_NOT_FOUND("error.user.not-found")`, is a message key when code passes it to `getMessage` (`code.getKey()`, `code.key`): Ctrl+Click to its entries, completion, and a warning when no bundle defines it. Java and Kotlin.

## [0.18.1]

### Recordings
- An application that sends recordings counts as connected even when its periodic announcement did not arrive: every recording says where the IDE reaches it, so the status no longer stays on Waiting while recordings come in, and App Data, Run Now and new messages reach it
- The recorder keeps announcing the application after a failed announcement instead of stopping for good
- Problems are no longer silent: the IDE log notes each application that connects and events it refused or could not place (wrong token, unknown project), and the application's console says once when the IDE refused its recordings

### Messages
- An empty `messages.properties` (there only so Spring Boot sets up the `MessageSource`) no longer makes every key of the locale files "missing in messages.properties"
- Only string literals in code and `#{…}` in templates count as using a key: a key such as `1000` is no longer "used" by every `1000` number, identifier or comment in the project

## [0.18.0]

### Recordings
- Several applications of one project can run with the recorder at once (one IDE window, several services): each is tracked on its own, named by `spring.application.name` (else its main class) and its HTTP port. When more than one is running, a chooser in the Recordings and App Data title bars picks the one App Data, scheduled runs and new messages go to
- A recorded message is republished through the application that recorded it, whichever is chosen; mocked responses are sent to every running application
- Recordings show which application recorded them when several have
- The SQL tab of incoming requests is filled without extra setup: SQL recording is on whenever the recorder is. Switch it off with "Record the SQL of incoming requests" in Settings | Tools | Tendril | Recorder or `tendril.recorder.sql=false` in the application
- New "Add Recorder to Run Configuration…" (Recordings | Set Up the Recorder): lists the Application, Spring Boot, Kotlin and Maven run configurations with whether the recorder is on, and switches it with one click
- Fixed: picking another recording while one was open could leave its request and response unshown

## [0.17.0]

### Configuration
- `spring.config.import` is followed: files brought in with `classpath:`, `file:` or a path relative to the importing file (with `optional:`) get completion, navigation and inspections like `application*.yml`, and their values count for the chosen profile. An import in a profile's file or document belongs to that profile, profile variants of an imported file (`extra-dev.yml`) are read, imports of imported files are followed, and a `configtree:` directory gives one key per file
- The `@Value` inlay hint names the environment variable that overrides the key (`env SERVER_PORT`), and the deployment file that sets it when one does
- Environment variables in `docker-compose.yml`, Kubernetes manifests and Helm charts (`environment:` maps and `NAME=value` lists, `env:` lists with `name`/`value`): Ctrl+Click opens the configuration key or the code it sets; a name meant for Spring Boot that sets no key is reported, with a rename to the closest key's variable
- Alt+Enter "Document '…' in additional metadata" on a key in `@Value("${…}")` or on an unknown key in a config file: writes it with its type, default and a description to `META-INF/additional-spring-configuration-metadata.json`. The project's own metadata file is read from the sources, so the key is known at once, without a build
- New inspection: a custom key (one the unknown-key warning was told to ignore) that no code reads any more, with a fix that removes it
- A key read with `env.getProperty("…")`, `@ConditionalOnProperty`, a `${…}` placeholder in another value or into a map field no longer counts as unknown

### App Data

- New App Data tool window (SQL, JPQL and Redis tabs) that works through the running application's recorder agent.
- SQL: the schema of the application's `DataSource` (tables, views, columns, indexes), native SQL with `:name` and `?` parameters, results as a table. Read-only by default: only queries run, on a read-only connection that is rolled back; Allow Writes asks before each change.
- The schema tree shows tables, views, columns (type, NOT NULL, primary key in bold, the table a foreign key points to) and indexes with their icons, and filters tables by name. Double-click a table for its rows; its context menu counts rows, writes a SELECT, INSERT or UPDATE for it with a parameter per column, or copies a name.
- Results: sort by any column (numbers as numbers, NULL first), filter rows by text, select cells like a spreadsheet and copy them with Ctrl+C, copy rows as CSV, TSV, JSON or SQL INSERT statements, and double-click a cell to see it in full (JSON indented). When a query has more than 500 rows, Load More Rows runs it again for up to 10,000.
- Run Query in App: a Run icon in the gutter (and right-click | Run Query in App) on every query in the code: Spring Data `@Query` (`#{#entityName}` filled in), `@NamedQuery` and `@NamedNativeQuery`, and the statement given to `EntityManager.createQuery` / `createNativeQuery`, `JdbcTemplate`, `NamedParameterJdbcTemplate` or `JdbcClient.sql`, constants and concatenated constants included. JPQL runs through the application's `EntityManager`, SQL through its `DataSource`; parameters are asked for. JPQL results show entities by attribute, with associations as `Type#id` and unloaded collections marked.
- Redis: search keys by pattern (SCAN), with the number of keys in the database; see strings, hashes, lists, sets and sorted sets with their TTLs and the memory they take; values that are not text are read with the application's own serializers. Create keys of every type; edit strings, hash fields, list items and sorted set scores; add and remove fields, items and members; set or remove TTLs; delete a key, or every key matching a pattern after confirming how many. JSON strings are shown indented and saved back on one line when they were stored that way.

### Messages
- `MessageSource` keys: completion and Ctrl+Click to every locale for `getMessage("…")`, `new DefaultMessageSourceResolvable("…")`, `{key}` in constraint messages and Thymeleaf `#{key}`; a gutter icon on a key in `messages*.properties` lists the code and templates that use it. Bundles come from `spring.messages.basename` (`messages` by default) and `ValidationMessages`
- New inspections: a key that another locale of the bundle lacks, a key nothing uses (keys built from a prefix such as `"status." + code` and Spring's own codes such as `NotNull.user.name` count as used), and a key in code that no bundle defines

## [0.16.1]

### Compatibility
- No internal IntelliJ API is used any more, so the plugin passes the Plugin Verifier. Logger links in the console are no longer underlined on hover

## [0.16.0]

### Scheduled Tasks
- A Scheduled Tasks window lists every `@Scheduled` method by class, with how often it runs (cron, fixed rate, fixed delay, initial delay, `timeUnit`, placeholders resolved for the chosen profile) and its next run; `cron = "-"` shows as disabled and repeated `@Scheduled` annotations are all read
- While the application runs, the next and last run come from Actuator `/scheduledtasks`; a failed last run is shown in red and its exception appears below the list when the task is selected
- Run Now (toolbar, right-click in the window, or Run Scheduled Task Now in the editor) runs the method at once inside the application through the recorder, on its own thread and through the task Spring registered for it, so proxies and `@Transactional` apply. A disabled task is called on its bean. The result, the duration or the exception, appears as a notification
- New inspection: `@Scheduled` with no `@EnableScheduling` anywhere (directly or through a meta-annotation), with a quick fix that adds it to the `@SpringBootApplication` class
- The `@Scheduled` inlay hint now respects `timeUnit` (`fixedDelay = 1, timeUnit = HOURS` showed as 1 ms) and shows a method that only has an initial delay

## [0.15.1]

### API Docs
- A clearer detail page: the operation's method and path as a title, its summary, tags and operationId under it, and Send Request, Go to Source and Generate Feign Client as buttons, as in a recording's details
- Parameters, the request body and the responses are captioned sections; parameters and schema fields are tables with Name, Type and Description columns, nested fields indented under their parent, and examples sit in a shaded box

## [0.15.0]

### API Docs: Generate Feign Client
- Right-click an operation, a tag or a selection (or use the link in the details) and choose Generate Feign Client: the operations become Feign methods with their path, query and header parameters, request body and response type
- Write to an existing Feign client, to any interface picked with Choose…, or to a new client in a package picked from the project; a method name the interface has already gets a number
- Request and response classes are made from the document's schemas (`$ref`, `allOf`, nested objects, arrays, maps, enums, dates, UUIDs): records, or classes (Lombok `@Data` when the project has Lombok, else getters and setters); Kotlin projects get data classes
- They go to `request` and `response` packages next to the client, created as needed (or to one package of your choice). A class that is there already is kept and the summary says so; classes of the same name elsewhere in the project are used instead only when asked
- Query parameters can go into one object passed with `@SpringQueryMap` (operations with two or more; the object is a class with getters, which is what Feign reads). Header parameters become `@RequestHeader`; an `Authorization` header parameter is offered when the document declares security
- A new client gets `name`, `path` (the base path of the document's server) and, when chosen, `url = "${service.url:<address of the document>}"`
- Expand All and Collapse All in the toolbar; a tag you close stays closed when the list is filtered or reloaded

### Create Feign Client Method
- With no Spring Boot application class or Feign client in the project, a new client is written to the first module with Java sources

### One profile for every window
- The Spring profile is chosen in the status bar ("Profile: dev"), for every window at once: Feign and application addresses, inlay hints, API documents and messaging destinations follow it. It lists every profile of the config files and is hidden in a project that has none. The profile list in the Outgoing tab is gone

### Recordings
- One top bar: whether the application is connected and the recorder setup menu sit in the tab row, next to the tabs
- Messages has the same top row as the other tabs: a filter by destination, routing key or exchange, an Errors Only toggle (listeners that failed) and the clear button
- The line under a recording's title starts with the time and no longer repeats the handler, which is in the list row and behind Go to Controller

## [0.14.1]

### Recordings
- Each tab clears its own recordings: Incoming, Outgoing and Messages have a clear button next to their filters, and the Clear all button is gone. After asking, it removes only what the tab held when asked; recordings that arrive meanwhile stay
- "Errors only" is a toggle button next to the path filter instead of a checkbox, so the filter keeps its width in a narrow list

### API Docs
- When no document loads, the window says so in three short lines (No API document, what to do, Try again and Add address links) and gives them the whole window. The status line shows the first sentence of the reason; the whole explanation is in its tooltip

## [0.14.0]

### Performance
- Recordings no longer freeze when many recordings are kept: with 500 in a tab, losing the selected recording to a newer one took about 360 ms on the UI thread and now takes about 1 ms, and new recordings no longer make the list measure every row

### Narrow windows
- Recordings rows stay on one line. When the list is narrow the handler (or, for outgoing calls, the time) drops out first, the route is shortened in the middle, and the columns still line up; what was dropped is in the row's tooltip
- The actions of the selected recording stay on one line: the ones that do not fit go into a More menu
- Endpoints, Outgoing and API Docs rows fit the window instead of scrolling sideways: the method name or summary is shortened or dropped first, then the path. A Feign client without an address keeps its "Set address" link
- API Docs has a single top row (reload, document, filter, and the address actions in a menu). In a narrow window the operations and the details sit one above the other; Send request and Go to source are links in the details

### Less on screen
- Counts are gone from group rows and status lines. A status line shows only when something needs doing (a Feign client without an address, an old copy of an API document) or while a filter hides rows ("3 of 10 endpoints"); the totals and the base address are in the tab tooltips
- Recordings: setting up the recorder (Maven run configuration, agent argument) moved to a menu at the right of the toolbar and stays in the empty lists. "Keep last" moved to Settings | Tendril | Recorder. The connection state is a coloured dot and a word, with the port in its tooltip
- Recordings: the path filter and "Errors only" share one row; the route filter and "new recordings" get a row only while they apply
- Recordings: the "Replay result" tab appears once something is replayed. A request or response without headers shows only its body
- Actuator: the Beans and Mappings tabs are gone (the project's beans and endpoints have their own windows), Refresh is no longer in the window title as well, and a single application context no longer adds a level to the Conditions tree
- Outgoing: "Write http-client.env.json" moved to a menu, the profile list has no label. Mocks: Open and Delete moved to the context menu (and the double click, Enter and Delete keys), Show Folder to a menu. Batch Jobs: no Go to Declaration button (double click or Enter)

### One look across the windows
- Actuator rows are drawn like the other windows: a health status and a logger's level sit in a coloured chip, details in a column of their own that is shortened in a narrow window. A logger's detail only says the level it was set to, when it was set
- Batch Jobs has the same top row as the other windows, with a filter by job, step or component; its rows are shortened in a narrow window like the others
- Every window's top row has the same height and padding

## [0.13.3]

### HTTP client
- Hosts on the "No proxy for" list of the IDE's manual proxy settings are reached directly, by the `.http` panel, the Recordings replay and API Docs. The list may be separated by commas, semicolons (as copied from Windows) or spaces, and may hold `*.domain`, `.domain`, `host:port`, `<local>` and IPv4 ranges such as `10.0.0.0/8`
- While a request waits, the panel says whether it went directly or through which proxy
- While a request waits, a spinner covers the response part with the seconds counted

### API Docs
- A Feign address that several clients call shows as one short entry, `orders-api +4  host`, in the source list; its tooltip names all the clients
- While a document loads, a spinner covers the operations with the seconds counted

## [0.13.2]

### HTTP client
- Requests from the `.http` panel and the Recordings replay, and API Docs downloads, go through the IDE's own HTTP stack (`HttpURLConnection`) instead of `java.net.http`. Behind a company proxy this brings Windows integrated proxy login (NTLM, Kerberos), the IDE's auto-detect and PAC settings, and plain HTTP/1.1, where requests to external Feign services used to time out
- A timeout says whether the request went through a proxy or directly; a proxy that refuses the tunnel is named as such

## [0.13.1]

### HTTP client
- A failed request says what went wrong instead of a bare "ConnectException": the host cannot be resolved (VPN, DNS), nothing answers at the port, no connection within 10 s (firewall, proxy), no response within 60 s, a TLS problem, or an `https://` address on a plain HTTP port
- While a request waits, its seconds are counted and Cancel abandons it
- Requests use the IDE's proxy settings explicitly, credentials included

### API Docs
- Documents are fetched through the IDE's proxy settings (with the proxy login) and certificates, as the `.http` panel does, so the `/v3/api-docs` of a service behind a company proxy loads. A failure is worded the same way; a 407 points to the HTTP Proxy settings

## [0.13.0]

### HTTP client
- A `.http` file shows the response of its request below the text, in the same tab, instead of the separate HTTP Response window. The tab is just the editor until a request is sent (Ctrl+Enter or the gutter arrow); the response part can be closed with its × and comes back with the next request
- The environment choice moved to the top of the `.http` tab, shown when the project has `http-client.env.json` files

### Mocks
- An edit to a mock file reaches the application as you type, without saving or Reload: an unsaved file is read from its editor once its JSON reads as a mock again, and a half-typed edit keeps the last saved one. A new or deleted file is picked up the same way, and one changed outside the IDE when the IDE sees the change

### Endpoints
- The request generated for an endpoint fills the query from a DTO, record or data class parameter that Spring binds from it (no annotation, or `@ModelAttribute`): `?customerNo=0&name=string`, nested objects as `address.city=…`. An unannotated simple parameter becomes a query parameter too, and a `Pageable` gives `page=0&size=20`
- `@RequestHeader` parameters of an endpoint become headers of its `.http` request and cURL command, as `X-Tenant-Id: {{X_Tenant_Id}}` or the header's `defaultValue`

### API Docs
- A document that takes long to build (springdoc's first `/v3/api-docs` request in a large application) is waited for up to 3 minutes instead of 10 seconds

## [0.12.0]

### Endpoints
- "Open in Swagger UI" on an endpoint opens the project's Swagger UI (springdoc-openapi or springfox) on that operation: `swagger-ui.html#/<tag>/<operationId>`, with the tag and operation id taken from `@Tag` / `@Operation` or springdoc's defaults (`order-controller`, the method name). `springdoc.swagger-ui.path`, the server port and context path come from the config files of the chosen profile
- The same on a Feign call or client opens the Swagger UI of the service it calls, at the client's address; when the called mapping is in this project too, the page opens on its operation

### API Docs
- A new API Docs tab in the Spring Endpoints window shows an OpenAPI 3 document inside the IDE: the application's own `/v3/api-docs` (`springdoc.api-docs.path`), the `/v3/api-docs` of each service a Feign client calls, addresses you add, and `openapi.yaml` / `.json` spec files in the project
- Operations are listed by tag; the selected one shows its parameters, request body and responses with their schemas (`$ref`, `allOf`, `oneOf` resolved) and a sample JSON body
- Send Request opens the operation as a `.http` request with `{{placeholders}}` for path, query and header parameters and a sample body; Go to Source opens the controller method that serves it, or for a called service the Feign method that calls it
- The last copy of a fetched document is kept, so it can still be read while the application is stopped

## [0.11.0]

### Startup failures
- The "APPLICATION FAILED TO START" report in the Run and Debug consoles links to what it is about: the class and the field or parameter that asked for a bean, the missing bean type, each candidate of an ambiguous injection and each bean of a cycle, configuration keys, the `Origin:` position of a value that does not bind, and the port in use. The same goes for `Could not resolve placeholder` and a DataSource without `url`
- A link with a fix opens a short list: annotate the missing class (or an implementation of the missing interface that is no bean) with `@Component`; mark one of several candidates as `@Primary`; add a missing key to `application.properties` / `.yml` with the caret on its value, or go to the key and to the code that reads it
- Port in use: stop the run of this IDE that holds the port (also when `spring-boot:run` forked it), or set `server.port` to the next free port. Otherwise the list names the process that listens on it
- Fixes that change code are offered for Java classes; Kotlin classes get the navigation

### Console logs
- The logger column of Spring Boot's console lines (`o.s.b.w.embedded.tomcat.TomcatWebServer`, `c.e.order.OrderService`) is a quiet link, underlined on hover. A click goes to the class, also when Logback shortened the package names; a name several classes could stand for lists them
- The same list changes the logger's level: in the running application through Actuator `/loggers` (with its current level shown, and a reset to the parent's level), or as `logging.level.<logger>` in `application.properties` / `.yml`, changing the key when it is there already

## [0.10.1]

### Fixes
- The Batch Jobs tool window has its own icon

## [0.10.0]

### Batch Jobs
- New Batch Jobs tool window, shown in projects that use Spring Batch: every `Job` bean with the steps it runs (`start`, `next`, `from`, `to`), each step with its reader, processor, writer or tasklet, and the steps no job links to. Enter or a double-click goes to the declaration

### Recordings
- HTTP recordings take one row when they fit: method, route, status (or "Failed") and "mocked", the handler (incoming) or the destination host (outgoing), time and duration. In a narrow list they wrap to two lines, and long routes are shortened in the middle so the last segment stays visible
- A replay result stays with its recording: replaying one and selecting another keeps each one's result, and coming back shows it. The action is now "Replay request" and its tab "Replay result"
- When the details panel is narrow, "Mock This Response" and "Generate Test" move into "More actions"
- "Clear all recordings…" asks first and shows how many incoming, outgoing and message recordings will go. Recordings that arrive while the dialog is open are kept
- Incoming and Outgoing tabs (here and in Endpoints) have names and their own icons

### Endpoints
- Incoming: the handler column shows only the method name, since the controller is already the group
- Outgoing: each Feign client shows its name and the address for the selected profile, without configuration keys or unresolved placeholders. A client with no address shows "No address" with a "Set address…" link (or Enter) that opens its address editor

### Other
- HTTP Response: the duration is shown at normal contrast after the status, and the size is shown in grey. The tool window has its own icon
- Spring Actuator: a late answer from a previous address or refresh no longer replaces what the current view shows. Editing the address asks for Enter before anything loads
- Settings: the Feign section has "Client addresses" and "Additional address patterns" labels, and the built-in patterns sit under "Show built-in patterns"

## [0.9.1]

### Fixes
- Profile groups (`spring.profiles.group.production: proddb, prodmq`) and their members are offered as profiles even without an `application-production.yml`: in the Feign Clients profile chooser and in `spring.profiles.active` completion. Choosing a group already applied its members

## [0.9.0]

### Mocked responses
- Right-click | Mock Response inside a Feign client method or a controller handler: a mock file under `.tendril/mocks` with a sample body built from the return type (DTOs, records, Kotlin data classes, collections, `ResponseEntity`, `Optional`, `Mono`), opened for editing
- While the application runs with the recorder, a Feign call that matches a mock is answered by it without reaching the service (matched by client method, whatever the address, Eureka or load balancer), and a request that matches an endpoint mock is answered without reaching the controller
- A mock can narrow what it answers (the end of the path, query parameters, headers, and for Feign a text the body contains), wait before answering (`delayMs`), and for Feign fail like the network would (`fault`: `timeout` or `refused`) to exercise retries, circuit breakers and fallbacks
- "Mock This Response" on a recorded Feign call or request turns what the service or controller returned into a mock
- Mocks tab in the Recordings window: every mock with a switch, all mocks on or off at once, and whether the application holds them. Edits apply when the file is saved, and a restarted application gets the mocks again on its own
- Recordings answered by a mock are marked "mocked"

### Feign clients from the backend
- Right-click | Create Feign Client Method… inside a controller handler: the Feign method that calls it is written into an open project (the BFF), or into this one, in the client that already calls this service (found by name or by a local address on the backend's port) or in a new one
- The method follows the endpoint: path (below the client's `path`, context path included), path variables, query parameters (optional ones nullable), headers, body, an object of query parameters as `@SpringQueryMap`, `Pageable`; `ResponseEntity`, `Optional`, `Mono` and futures are unwrapped, `Flux` becomes a list. Server-side parameters (request, principal, model) are left out
- The backend classes the endpoint uses are copied as DTOs: records (classes before Java 16) or Kotlin data classes with their JSON names, enums with their constants, superclass fields included; a class of that name already in the project is used instead
- A new client gets `name` from `spring.application.name`, `path` from the context path, and, when the project's clients give addresses, `url = "${service.url:http://localhost:port}"`. A method that calls the endpoint already is pointed out
- Java or Kotlin, as the client or the project is written; imports are added and the code is formatted

### Test messages
- Right-click | Send Test Message inside a `@KafkaListener` or `@RabbitListener` method (or a `@KafkaHandler` / `@RabbitHandler` of a class-level listener): a dialog with the topic or queue read from the annotation (placeholders resolved from the config, `@QueueBinding` exchange and key) and a sample payload built from the parameter type, past `@Header`, `Acknowledgment`, `Channel`, and inside `Message<T>` / `ConsumerRecord<K, V>`
- The message is sent through the running application with its own connection settings (SASL, SSL), so nothing is configured in the IDE. Kafka records go out as the bytes written, not encoded again by a `JsonSerializer`, with the `__TypeId__` header a `JsonDeserializer` expects (optional)
- Batch listeners take a JSON array, one message per element; the last payload, key and headers are kept per listener. What the listener did shows in Recordings | Messages

### Tests from recordings
- "Generate Test" on a recorded request writes a `@SpringBootTest` + `MockMvc` test into the controller module's test folder, in the controller's language (Java or Kotlin): the recorded request is sent again (method, path and query, context path, headers, body) and the recorded status and body are expected (`content().json(...)`, lenient)
- The Feign calls made while serving the request become `@MockitoBean` stubs (`@MockBean` before Boot 3.4) returning what they returned, read into the method's return type with the application's `ObjectMapper` (`Optional` and `ResponseEntity` included); several calls of one method return in order
- What the test cannot do by itself is written as a comment: headers the recorder masked, Feign calls that failed (to stub with `willThrow`), secret fields masked in the response

### Requests
- Generated `.http` requests and cURL commands get a fuller sample body from the request DTO: `@JsonProperty` names, `@JsonIgnore` and `transient` fields left out, records and Kotlin data classes, generics, one sample element per list, superclass fields
- A Feign method's body is found without `@RequestBody` too, as Feign does; cURL puts the body on one line
- A Feign `@SpringQueryMap` / `@QueryMap` parameter fills the query of the generated request with its fields (superclass fields, `@feign.Param` names, sample values); a `Map` becomes `{{query}}`

## [0.8.0]

### Service calls across projects
- Link the other projects of a system (backend, BFF, React frontend) under Settings | Tools | Tendril, picked from the recently opened projects or as a folder
- Right-click | Find Service Calls inside a controller handler or a Feign method shows the chain across them: which `fetch` calls of the frontend, which Feign calls of the BFF and the endpoints that make them call it, and what it calls in turn; double-click opens the code, in the window of its project when that is open
- A BFF endpoint knows the Feign calls it makes through the services, interfaces and private methods it calls (Java and Kotlin)
- Feign calls find their service by address (local port, or a host named like `spring.application.name`) or by client name, then the endpoint by method and path including the context path; a call no linked application serves is matched by path only, and says so
- `fetch` calls are read from the frontend's files, with base addresses from `.env` (`REACT_APP_*`, `VITE_*`) or a constant of the file, and the method from the options
- A linked project open in another window is read live; a closed one from what Tendril saved in the background the last time it was open (`~/.tendril/service-map`)

## [0.7.2]

### Performance
- Typing no longer rebuilds the project-wide models (beans, config keys and the code that reads them, endpoints, Feign clients, JPA entities): they are rebuilt only when declarations change (classes, members, annotations, signatures), not on edits inside method, constructor or initializer bodies. The JPA model was rebuilt on any edit in any file, config files included
- Config files and profiles are found by file type instead of by going through every file name the IDE has indexed (all open projects, libraries and the JDK); the profile list is no longer rebuilt on code edits
- The profile a YAML document belongs to is computed once per change of its file, not on every value lookup (used by inlay hints, Feign addresses and navigation)
- The Feign gutter icon checks annotations only instead of building the whole client for every method of every interface, repositories included; clicking it resolves the address off the UI thread
- Search Everywhere's Endpoints tab no longer holds a blocking read action, and navigation from it and from the Beans window happens off the UI thread

### Fixes
- Bean, config, endpoint and Feign models now also follow changes in Kotlin code (they only followed Java edits) and library changes

## [0.7.1]

### Fixes
- The profile list of the Endpoints and Feign windows no longer shows profiles from other open projects or from libraries
- The profile list only offers profiles that change an address (of a Feign client, or the application's port or context path)
- Feign addresses in a multi-module project are read from the config of the client's own application module, including `spring.profiles.active`
- With "Default" and no active profile, an address that only profile files define comes from one profile, the first by name, and its source says which; values are no longer mixed from several profiles or picked in index order

## [0.7.0]

### Spring Data JPA
- `@Query` strings know your entities (Java and Kotlin, jakarta and javax): completion of entity names, of attributes after `alias.` (through joins and embeddables) and of `:parameter` names; Ctrl+Click to the entity, attribute or method parameter; renaming one of them updates the query
- Inspection: unknown entity or attribute in a JPQL `@Query`. Inherited attributes, `#{#entityName}` and Hibernate's `id`, `size` and subtype attributes are understood; native queries are not checked against entities
- Inspection: `@Query` parameters that are not bound (`:name` or `?n` with no method parameter, named and positional mixed) or not used, in JPQL and native queries; `Pageable`, `Sort` and SpEL parameters are taken into account

### Changed
- HTTP Response: response headers fold behind a "Show headers (n)" toggle (open by default for up to three headers), the body gets the rest of the window
- Feign clients show their address on a second line; the profile chooser is labelled
- Recordings: larger request summary, status and duration moved to the facts line, selected row in bold

## [0.6.0]

### Recordings
- Filter the list by path or show only failed requests; "Show Route Recordings" in the Endpoints context menu lists the recordings of one endpoint, and "Go to Controller" opens the handler of a recording
- SQL tab for incoming requests (opt-in, `tendril.recorder.sql=true`): count and total time of the JDBC prepared statements run while serving the request, per statement template; bound parameters are not collected

## [0.5.0]

### Changed
- Tool windows use the IDE's own tab strip and lighter chrome: hairlines instead of boxes, headers and body of a request or response in one view, link-style actions in Recordings
- Incoming and Outgoing are icon tabs with tooltips; the Endpoints list is always grouped by controller
- Actuator: the address is read from the config files (`management.server.port`, `management.endpoints.web.base-path`) instead of a fixed default, and empty states are one short line
- The Spring Beans tool window is switched off for now; bean gutter icons and inspections are unchanged

### Fixes
- Send Request from the Endpoints window no longer logs a "Write-unsafe context" error
- Endpoints and Actuator tool window icons turn white when selected in dark themes
- The "Keep last" field of Recordings shows three-digit numbers

## [0.4.0]

### Endpoints
- Addresses resolve without choosing a profile: `spring.profiles.active` of the default config is used, and `spring.profiles.group.*` (comma list or YAML list, nested) pulls in the config files of the group's members
- Incoming endpoints are grouped by controller by default
- Requests open in a real `.http` editor tab (Ctrl+Enter or the gutter arrow); the response shows in the new HTTP Response window, which also holds the environment choice
- A commented `# Authorization: Bearer {{token}}` line no longer asks for a token

### Recordings
- The number of recordings kept per tab is set in the window (was fixed at 10)
- Request body and response are formatted JSON; request headers and response headers have tabs of their own
- Details no longer jump back to the top while the window refreshes; clicking below the last row no longer selects it

### Spring resources
- A `.sql` path in an annotation (`@Value("classpath:db/seed.sql")`, `@Sql`, ...) is a link to the file, and a gutter icon in the `.sql` file lists where it is used

## [0.3.0]

### Recordings
- "Attach the Tendril recorder" checkbox in the Tendril section of every Java-based run configuration (Application, Spring Boot, JUnit, Kotlin, ...), no Maven needed. The agent argument is added when the application starts, not written into the VM options

## [0.2.0]

### Inlay hints (Java and Kotlin, each switchable under Settings | Editor | Inlay Hints)
- `@Value("${...}")` shows the value the key has in the config files of the chosen profile (values of keys that look like secrets are hidden)
- `@FeignClient` shows the address it resolves to
- `@Scheduled` shows the next run of a `cron` expression, or how often a `fixedRate` / `fixedDelay` fires
- `@Transactional` shows propagation, access mode and any isolation, timeout or `rollbackFor`

### Inspections
- `@Transactional` that Spring does not apply: on a private, static or final method or in a final class, a call to a transactional method of the same class (the proxy is bypassed), and a checked exception leaving the method without `rollbackFor` (with a quick fix)

### Recordings
- Timeline tab for incoming requests: the Feign calls made while serving the request, on one time axis, with the time spent in the application itself

### Fixes
- The code-to-config gutter icon no longer logs an error when clicked (uses the platform's target presentation renderer)

## [0.1.0]

First release.

### Configuration
- Completion for properties and values in `application*.yml` and `.properties`, from the Spring Boot metadata of the project's libraries and the project's own `@ConfigurationProperties` / `@Value` keys
- Unknown-key warning that can be ignored per key or per prefix; the ignore list is editable under Settings | Tools | Tendril
- Navigation both ways between yml/properties keys and the Java or Kotlin code that reads them, aware of profiles and of the module that owns the file
- Required `@ConfigurationProperties` values (`@NotBlank` and friends) that no config file defines are flagged before the application fails to start

### Beans
- Bean model with stereotypes, `@Bean` methods, Spring Data repositories and Lombok constructor injection
- Gutter icons from an injection point to its bean and back; inspections for missing, ambiguous and circular beans and for field injection
- Spring Beans tool window

### Endpoints and Feign
- Endpoints tool window (incoming): focus mode, grouping by controller, copy as URL or cURL, open as `.http`
- Feign clients (outgoing) with the address each one resolves to per profile: from the `url` attribute, from well-known config keys or SimpleDiscovery instances, or from a table in the settings
- Ctrl+Click between a `@FeignClient` url placeholder or service name and the config that defines it
- Search Everywhere tab for endpoints

### HTTP client
- `.http` and `.rest` files with highlighting, a run arrow per request and Ctrl+Enter; `@name = value` and `http-client.env.json` variables
- Request section at the bottom of the endpoints window; responses with status, time, formatted body and headers

### Running application
- Actuator tool window: health, beans, mappings, environment, loggers (change a level) and conditions
- Recordings: a bundled agent records incoming requests, Feign calls and Rabbit/Kafka listener input of an application started with `spring-boot:run`; replay requests, republish messages
- "Add Recorder to Maven Run Configuration"

### Kotlin
- Everything above works from Kotlin sources: inspections, gutter icons, references and completion run on UAST
