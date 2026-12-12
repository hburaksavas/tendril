# Tendril — Roadmap

Tendril adds Spring Boot tooling to IntelliJ IDEA without an Ultimate subscription.
Target: IntelliJ IDEA 2025.3+ (unified distribution). Stack: Kotlin, IntelliJ Platform Gradle Plugin 2.x.

Open work, in the order it is planned. What has shipped is in [CHANGELOG.md](CHANGELOG.md).

## JSON tools
Goal: anything one needs to do with JSON data is a click away, wherever Tendril shows it.
- [x] Open as JSON: request, response and message bodies of recordings, App Data result cells, HTTP responses and Redis values open in a tab of the IDE's own JSON editor, so folding, structure view, search and JSONPath come with it
- [x] DTO from JSON: a Java record, Lombok class or Kotlin data class (nested types included) generated from pasted JSON or from a body Tendril shows; `@JsonProperty` where a name is not a valid identifier, dates and UUIDs recognised as `java.time` / `UUID`, the elements of a list merged into one type
- [x] JSON inside JSON: a string field that holds JSON (`"payload": "{\"id\":1}"`) opens as JSON with one click and is written back escaped; Base64 bodies (Kafka and Rabbit messages, `bytea` / `BLOB` columns) are decoded and opened as JSON
- [x] JSON array as a table: an array of objects opens in the App Data result grid (sort, filter, copy as CSV / TSV, value viewer), nested fields as `address.city` columns
- [x] Copy path and value: the path at the caret as JSONPath (`$.items[2].price`) or JSON Pointer; copy a subtree, or open it in a tab of its own
- [x] Quick conversions in one menu: format, minify, sort keys; escape / unescape and copy as a Java or Kotlin string literal; convert to YAML; copy as a `.http` body or a cURL `-d` argument

## JSON in recordings, HTTP requests, mocks and tests
The JSON tools where Tendril records, sends and answers requests.
- [x] Open a cut body as JSON anyway: the first 64 KB the recorder keeps of a large body is closed off so it can still be browsed as a tree, with a mark where it was cut
- [ ] JSON in `.http` request bodies: highlighting, error marks, folding and formatting, with `{{variable}}` placeholders accepted
- [ ] Mocks on JSON fields: conditions on a field (`$.type == "VIP"`) as well as `bodyContains`, and response bodies that use the request's fields (`{"id": {{request.$.id}}}`)
- [ ] Field-level assertions in tests generated from a recording: choose the fields to check (`jsonPath("$.x").value(...)`) instead of comparing the whole body, leaving out timestamps and generated IDs
