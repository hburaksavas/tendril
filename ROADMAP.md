# Tendril roadmap

Checked items have been implemented and verified. See [README](README.md) for setup and usage.

## P0 — Reliability
- [x] Keep the latest Redis search and key selection when responses arrive out of order.
- [x] Report recorder queue pressure and rejected or failed deliveries in the IDE.

## P1 — Architecture and diagnostics
- [x] Separate independent UI components from the large tool window files.
- [x] Version recorder events and verify compatibility with shared fixtures.
- [x] Extend the request waterfall with SQL diagnostics and source navigation.
- [x] Flag possible N+1 queries with execution counts and timing.

## P2 — Developer workflows
- [x] Extend generated integration tests with configurable assertions, dynamic fields and fixtures.
- [x] Visualize Spring bean dependencies, consumers and cycles.

## P3 — Multiple services
- [x] Correlate cross-service requests and show connected spans.

## Documentation
- [x] Update the README with runtime workflows, setup and limitations.
