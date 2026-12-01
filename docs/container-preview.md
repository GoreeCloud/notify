# Restricted container preparation

Development-only Compose definition; no runtime acceptance, DNS, reverse proxy or production rollout is implied.

The server binds to host loopback only and uses host networking to preserve that existing security boundary. Host networking is Linux-specific and reduces network isolation; use only on an isolated development machine after checking port 8080 availability. No host port publication or external route is configured. A future production design must use an isolated bridge network and independently verified TLS proxy, limits and domain.

Build requires an independently verified digest-pinned Go 1.27-compatible builder image. No image is pulled by these documentation instructions. The final image is scratch with a static binary, numeric nonroot UID/GID 65532, read-only root filesystem, no capabilities, bounded CPU/memory/PIDs and explicit mounts. Ensure the chosen container runtime maps that UID correctly; the private data directory must be 0700 and config file 0600 and accessible by the mapped UID. Never chmod private data broadly. Check SELinux policy where applicable.

Review configuration with docker compose --env-file /private/notify.env -f deploy/compose.yaml config (sanitize output). Build and run only on an isolated authorized host. Confirm localhost health and API tests, persistent restart, privilege boundaries, backup and restored-copy replay before any public route. Stop the preview without deleting host data; keep the previous image and tested backup. No ntfy service, host configuration, or production DNS is changed by this repository.
