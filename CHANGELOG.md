# Changelog

## Development foundation — 2026-12-13
Initial selected Notifo topic and policy source; original bounded routing, pure delivery-policy adapter and offline CLI; executable regression fixture. No network delivery or production deployment.

Local qualification: exact upstream manifest 8/8; 52 executable assertions; three CLI exit outcomes; SDK 10.0.405 isolated offline. Hosted verification separately required.

## Development increment — durable events
Original PostgreSQL schema and internal functions: atomic event/outbox creation, scoped idempotency and commit-ordered replay, fenced leases and bounded retries. Local PostgreSQL 16.16 fixture passed concurrency, role denial and abrupt database termination/recovery. No actual provider or service deployment.
