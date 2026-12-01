# Native Android development preview

Independent Notify API, not ntfy. Native Kotlin/Compose client: explicit HTTPS token connection, single topic, session inbox, long polling and publishing. No cloud relay, automatic URL execution, persisted credentials, background delivery, or production acceptance. The separate debug application ID com.goreecloud.notify.independent.preview avoids existing NTFY packages. FLAG_SECURE blocks screenshots on supported Android surfaces. Real-device and HTTPS-server acceptance remain required. No official icon is claimed.

GoreeCloud UI source module is vendored unchanged from https://github.com/GoreeCloud/gc-ui/tree/605bfb29ae6c83ecc75896b0abcda330fe193401/android/material3-expressive/gc-ui-compose under MIT (separate LICENSE). Canonical Lagoon accent, expressive theme, no invented palette. Sync to a reviewed upstream commit before future releases. Motion is conservatively reduced in this preview. No MIPS integrations beyond the source UI adapter are claimed.

Build with verified Gradle 9.4.1, JDK 17+ and Android SDK 37.1: from android run gradle --offline :app:testDebugUnitTest :app:assembleDebug. Offline builds require cached dependencies. No APK publication, release signing or installation is implied.
