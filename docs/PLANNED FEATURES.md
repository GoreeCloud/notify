# Planned features

These are not release claims.

| Priority | Capability | Acceptance |
| --- | --- | --- |
| Critical | Account authentication and Android login | Merged server and Android login; production throttling and HTTPS device verification remain |
| Critical | Per-topic cursor and retention isolation | Implemented topic-local IDs and quotas in this PR; explicit migration and recovery acceptance remain |
| Critical | Backup and key lifecycle | Restore into isolated environment; key rotation, loss and rollback procedures |
| High | Android background delivery | Explicit consent and permissions; lifecycle, reboot, battery and delivery tests |
| High | Native Linux Qt Quick client | Compile, package, run and test against independent API |
| High | Scheduling, attachments, actions and acknowledgments | Authenticated scoped operations, limits, durable state and no unsafe automatic action execution |
| High | Multi-topic inbox and filtering | Access isolation, bounded concurrent subscriptions, reconnect and gap behavior |
| High | MIPS | Verified contracts, least privilege and enforcement evidence |
| High | Isolated HTTPS container deployment | Health, private data, network boundaries, backup and rollback |
| Later | ntfy migration | Compatibility fixture, loss/duplicate checks, tested restore and rollback before authorized cutover |

Offline key rotation copy is implemented in this change; scheduling, key custody and production recovery acceptance remain.

Storage migration copy implemented locally; operator recovery and client cursor reset acceptance pending.

Multi-topic foreground subscriptions implemented in this change; background delivery and device acceptance remain.

Saved scoped-token connection is implemented in this change; account refresh and device/background qualification remain.
