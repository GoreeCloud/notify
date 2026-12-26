plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}
android {
    namespace = "com.goreecloud.notify"
    compileSdk { version = release(37) { minorApiLevel = 1 } }
    defaultConfig {
        applicationId = "com.goreecloud.notify"
        minSdk = 26
        targetSdk = 36
        versionCode = 10
        // The build number is in the name too, because Android shows people only the name.
        versionName = "0.1.0-dev.$versionCode"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    // A development build can sit beside a future signed one and never shares its data.
    buildTypes { debug { applicationIdSuffix = ".dev" } }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    buildFeatures { compose = true; buildConfig = true }
    lint { warningsAsErrors = true; disable += setOf("GradleDependency", "NewerVersionAvailable", "AndroidGradlePluginVersion", "OldTargetApi", "UseKtx") }
}
kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17); allWarningsAsErrors.set(true) } }
dependencies {
    implementation(project(":gc-ui-compose"))
    implementation("androidx.activity:activity-compose:1.13.0")
    // Opens the sign-in page in the phone's own browser.
    implementation("androidx.browser:browser:1.10.0")
    // OpenID Connect and signature checks, Apache-2.0.
    implementation("com.nimbusds:oauth2-oidc-sdk:11.39.1")
    implementation("androidx.compose.ui:ui:1.13.0")
    implementation("androidx.compose.foundation:foundation:1.13.0")
    implementation("androidx.compose.material3:material3:1.5.0")
    testImplementation("junit:junit:4.13.2")
    // Real JSON behaviour in JVM tests; Android supplies it on the device.
    testImplementation("org.json:json:20250517")
    androidTestImplementation("androidx.test:runner:1.7.0")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
    androidTestImplementation("androidx.test.uiautomator:uiautomator:2.3.0")
}
