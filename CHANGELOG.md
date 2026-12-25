# Changelog

## Unreleased

### Added
- `send` now generates a UUID v4 `idempotency_key` when `SendParams` has none (null or empty) and reuses it on every retry of that call, so SDK retries cannot send a duplicate email. A key you set is sent unchanged. The caller's `SendParams` is not modified.
- The server errors `409 idempotency_in_progress` and `422 idempotency_key_reused` are not retried and are thrown with the server code.
