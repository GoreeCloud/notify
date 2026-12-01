# Native command-line client

Build on Linux: go build -o notify ./cmd/notify

Keep a generated 64-character token in an owner-only file outside source control (mode 0600). Never pass the token as a command-line argument. Publish reads message from standard input, allowing callers to pipe a file or securely composed text. Example:

    printf '%s' 'Local test notification' | ./notify publish -topic family -token-file /path/to/private/token
    ./notify read -topic family -token-file /path/to/private/token -after 0 -limit 50

Use -origin https://your-approved-notify-domain for remote TLS; the default numeric loopback is for development only. No redirect following or environment proxy. System certificate verification remains enabled. Output is compact JSON. Store cursors only after successfully processing a batch. The preview does not automatically retry, persist a cursor, or implement interactive account management.

For bounded live retrieval, pass -after CURSOR -wait 10 with read. Process returned events before saving next_cursor. Reissue deliberately; no automatic retry.

Publish may pass -idempotency-key CLIENT_EVENT_KEY, using the exact same content and token on a deliberate retry within the retained window. No automatic retry; deduplication is bounded by server retention. See idempotency.md.
