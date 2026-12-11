plugins {
    id("com.android.application")
    // FCM ONLY in v3.0.0: the google-services plugin reads
    // app/google-services.json (project ping-chat-fcda6) so FirebaseApp can
    // initialise for push receiving. No other Firebase service is used —
    // the data layer is Supabase (see below).
    id("com.google.gms.google-services")
    id("org.jetbrains.kotlin.plugin.serialization")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.mdhasibulislam.pingchat"
    compileSdk = 37

    defaultConfig {
        applicationId = "com.mdhasibulislam.pingchat"
        minSdk = 24
        targetSdk = 37
        // v3.0.0: full backend move from Firebase to the NEW Supabase
        // project (tjsalnhtuqqigyhvgpnb). Same package name, so this
        // installs over v2.0.9 — but Supabase Auth is a separate system,
        // so users must register fresh accounts.
        versionCode = 33
        versionName = "3.2.11"

        // WebRTC native libs only ship arm64-v8a + armeabi-v7a — the x86
        // ABIs bloat the APK with libs no phone uses (2026-12-05: this
        // replaces the audit's "splits" suggestion, which would break
        // the CI single-APK artifact + APKPure flow).
        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a")
        }
    }

    // Signing (2026-12-11): release builds are signed ONLY with the
    // owner's real release keystore, supplied through environment
    // variables (locally) or CI secrets (GitHub Actions) — never from
    // a file committed to this repo, and never with the public debug
    // key. Required for any release task:
    //   KEYSTORE_PATH, KEYSTORE_PASSWORD, KEY_ALIAS, KEY_PASSWORD
    // If a release task is requested without them, configuration
    // fails with a clear error instead of silently producing an APK
    // anyone could re-sign. Debug builds are unaffected: they use
    // app/debug.keystore when that (git-ignored) file exists locally,
    // otherwise the standard auto-generated debug key.
    // See "Release signing" in README.md for keystore creation steps.
    signingConfigs {
        getByName("debug") {
            val localDebugKeystore = file("debug.keystore")
            if (localDebugKeystore.exists()) {
                storeFile = localDebugKeystore
                storePassword = "android"
                keyAlias = "androiddebugkey"
                keyPassword = "android"
            }
            // No local file: leave AGP's default debug signing config
            // (auto-generated ~/.android/debug.keystore) untouched.
        }
        create("release") {
            val keystorePath = System.getenv("KEYSTORE_PATH")?.takeIf { it.isNotBlank() }
            val keystorePassword = System.getenv("KEYSTORE_PASSWORD")?.takeIf { it.isNotBlank() }
            val keyAliasEnv = System.getenv("KEY_ALIAS")?.takeIf { it.isNotBlank() }
            val keyPasswordEnv = System.getenv("KEY_PASSWORD")?.takeIf { it.isNotBlank() }
            val missing = listOfNotNull(
                "KEYSTORE_PATH".takeIf { keystorePath == null },
                "KEYSTORE_PASSWORD".takeIf { keystorePassword == null },
                "KEY_ALIAS".takeIf { keyAliasEnv == null },
                "KEY_PASSWORD".takeIf { keyPasswordEnv == null }
            )
            val releaseRequested = gradle.startParameter.taskNames.any { task ->
                task.contains("release", ignoreCase = true) ||
                    task == "build" || task.endsWith(":build")
            }
            if (missing.isNotEmpty() && releaseRequested) {
                throw GradleException(
                    "Release signing is not configured: missing environment " +
                        "variable(s) ${missing.joinToString(", ")}. Release builds " +
                        "are never signed with the public debug key. Create your own " +
                        "release keystore and set KEYSTORE_PATH, KEYSTORE_PASSWORD, " +
                        "KEY_ALIAS and KEY_PASSWORD (in CI: the GitHub Actions " +
                        "secrets described in README.md, \"Release signing\"). " +
                        "Debug builds (assembleDebug) do not need them."
                )
            }
            if (missing.isEmpty()) {
                storeFile = file(keystorePath!!)
                storePassword = keystorePassword
                keyAlias = keyAliasEnv
                keyPassword = keyPasswordEnv
            }
            // Missing + no release task (lintDebug, testDebugUnitTest,
            // assembleDebug, IDE sync): leave the config empty so those
            // keep working; a release task fails above, before building.
        }
    }

    buildTypes {
        release {
            signingConfig = signingConfigs.getByName("release")
            // M11 (v3.2.8): R8 minification ON for release builds (was off —
            // the audit's M11). Keep rules live in proguard-rules.pro.
            // shrinkResources stays OFF: Coil + WebRTC load resources in
            // ways the shrinker cannot always see, and a missing drawable
            // at runtime is worse than a bigger APK.
            isMinifyEnabled = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
        isCoreLibraryDesugaringEnabled = true
    }
    buildFeatures {
        compose = true
        // v3.2.2: BuildConfig is read for the real version string
        // (SettingsScreen About row/dialog) instead of a hardcoded one.
        buildConfig = true
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2026.09.00")
    implementation(composeBom)
    androidTestImplementation(composeBom)

    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.navigation:navigation-compose:2.7.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.6")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.6")
    // App foreground/background for presence (online / lastSeen).
    implementation("androidx.lifecycle:lifecycle-process:2.8.6")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.1")
    // Task.await() for FirebaseMessaging.token (push token save).
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-play-services:1.10.1")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.9.0")
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.1.4")

    // Supabase (Auth + Database + Realtime + Storage) — NEW project
    // tjsalnhtuqqigyhvgpnb ("hasibulialam's Project"). Ktor needs a real
    // HTTP engine on Android: without ktor-client-okhttp the Supabase
    // client crashes at startup ("Failed to find HTTP client engine").
    // Version must match the Ktor version supabase-kt 3.9.0 uses (3.6.0).
    implementation("io.ktor:ktor-client-okhttp:3.6.0")
    implementation("io.github.jan-tennert.supabase:auth-kt:3.9.0")
    implementation("io.github.jan-tennert.supabase:postgrest-kt:3.9.0")
    implementation("io.github.jan-tennert.supabase:realtime-kt:3.9.0")
    implementation("io.github.jan-tennert.supabase:storage-kt:3.9.0")

    // Firebase Cloud Messaging ONLY (push receiving). Config comes from
    // app/google-services.json (project ping-chat-fcda6); that file is
    // public client config and is committed on purpose. No Firebase Auth,
    // Firestore or Storage in v3.0.0. The Firebase BoM below only pins
    // the firebase-messaging version — it adds no other Firebase service.
    implementation(platform("com.google.firebase:firebase-bom:35.2.0"))
    implementation("com.google.firebase:firebase-messaging")

    // Google Sign-In (ID token -> Supabase signInWith(IDToken)).
    // Works once the Google provider is enabled in the Supabase console
    // for the new project — the Web client ID lives in SupabaseClient.kt.
    implementation("com.google.android.gms:play-services-auth:21.2.0")

    // Avatar images.
    implementation("io.coil-kt:coil-compose:2.7.0")

    // QR codes on the public profile (Share profile, v3.1.0). ZXing core
    // is free (Apache 2.0), pure Java, no Android dependency — only the
    // QRCodeWriter is used, rendered into a Bitmap by hand.
    implementation("com.google.zxing:core:3.5.3")

    // WebRTC audio/video calls (kept from v1.0.5).
    // NOTE: org.webrtc:google-webrtc is NO LONGER on Maven Central (Google
    // deprecated the JCenter distribution) — verified 404 on 2026-11-17.
    // The official replacement is Google's resumed distribution at
    // github.com/webrtc-sdk/android, published as io.github.webrtc-sdk:android
    // on Maven Central (POM + AAR verified HTTP 200 for 144.7559.09).
    // Same org.webrtc.* API, so all standard WebRTC Android code works.
    implementation("io.github.webrtc-sdk:android:144.7559.09")

    testImplementation("junit:junit:4.13.2")

    debugImplementation("androidx.compose.ui:ui-tooling")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
}
