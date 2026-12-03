# Native Android development preview

Independent Notify API, not ntfy. Native Kotlin/Compose client: explicit HTTPS token connection, single topic, session inbox, long polling and publishing. No cloud relay, automatic URL execution, persisted credentials, background delivery, or production acceptance. The separate debug application ID com.goreecloud.notify.independent.preview avoids existing NTFY packages. FLAG_SECURE blocks screenshots on supported Android surfaces. Real-device and HTTPS-server acceptance remain required. No official icon is claimed.

GoreeCloud UI source module is vendored unchanged from https://github.com/GoreeCloud/gc-ui/tree/605bfb29ae6c83ecc75896b0abcda330fe193401/android/material3-expressive/gc-ui-compose under MIT (separate LICENSE). Canonical Lagoon accent, expressive theme, no invented palette. Sync to a reviewed upstream commit before future releases. Motion is conservatively reduced in this preview. No MIPS integrations beyond the source UI adapter are claimed.

Build with verified Gradle 9.4.1, JDK 17+ and Android SDK 37.1: from android run gradle --offline :app:testDebugUnitTest :app:assembleDebug. Offline builds require cached dependencies. No APK publication, release signing or installation is implied.

Lifecycle policy: disconnect and clear the token, inbox and draft on Activity STOP, including backgrounding or recreation. A canceled network call may remain in progress until its configured timeout; cancellation cannot undo an already-accepted publication. Session generations prevent stale publish completions from updating the next session. No background service or device acceptance is claimed.

Account login preview: optional username/password authentication uses HTTPS POST /v1/session with standard Basic authentication, accepts the issued expiring bearer token, and attempts DELETE /v1/session on foreground exit/disconnect. Requires the server password-session feature (PR 11); the token mode remains independent. No credential persistence or automatic refresh. Revocation is best effort; a canceled or failed login may have created a server session that expires after 30 minutes. No physical-device or production acceptance.
