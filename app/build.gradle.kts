@file:Suppress("UnstableApiUsage")

plugins {
    id("com.android.application")
    id("com.google.devtools.ksp")
    id("kotlin-parcelize")
    id("org.jetbrains.kotlin.plugin.compose")
    id("io.github.takahirom.roborazzi")
}

setupApp()

android {
    compileOptions {
        isCoreLibraryDesugaringEnabled = true
    }
    bundle {
        language {
            enableSplit = false
        }
    }
    buildFeatures {
        buildConfig = true
        viewBinding = true
        aidl = true
        compose = true
    }
    namespace = "xyz.nekobyte.nekobox"
    defaultConfig {
        for ((name, fallback) in mapOf(
            "POSTHOG_PROJECT_TOKEN" to "",
            "POSTHOG_HOST" to "https://us.i.posthog.com",
            "SENTRY_DSN" to "",
        )) {
            val value = (
                providers.environmentVariable(name).orNull
                    ?: requireLocalProperties().getProperty(name, fallback)
                ).trim()
            require(value.none { it.isISOControl() }) { "$name contains control characters" }
            require(name != "POSTHOG_PROJECT_TOKEN" || !value.startsWith("phx_")) {
                "POSTHOG_PROJECT_TOKEN requires a project ingestion key, not a personal API key"
            }
            val escaped = value.replace("\\", "\\\\").replace("\"", "\\\"")
            buildConfigField("String", name, "\"$escaped\"")
        }
    }
    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
    }
    sourceSets.getByName("androidTest").assets.directories.add("$projectDir/schemas")
    // Only the oss flavor, the GitHub release, installs its updates (src/oss); the others open the release page.
    for (flavor in listOf("fdroid", "play", "preview")) sourceSets.getByName(flavor).kotlin.directories.add("src/releasePage/java")
    testOptions {
        unitTests {
            isIncludeAndroidResources = true
            isReturnDefaultValues = true
            // BackupEnvelopeTest holds a backup at the 16 MiB restore limit in several forms at once.
            all { it.maxHeapSize = "1g" }
        }
    }
    androidResources {
        generateLocaleConfig = true
    }
}

ksp {
    arg("room.incremental", "true")
    arg("room.schemaLocation", "$projectDir/schemas")
}

dependencies {
    implementation(fileTree("libs"))

    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
    implementation("androidx.core:core-ktx:1.19.1")
    implementation("androidx.recyclerview:recyclerview:1.4.0")
    implementation("androidx.activity:activity-ktx:1.13.0")
    implementation("androidx.fragment:fragment:1.9.1")
    implementation("androidx.browser:browser:1.10.0")
    implementation("androidx.swiperefreshlayout:swiperefreshlayout:1.2.0")
    implementation("androidx.constraintlayout:constraintlayout:2.2.2")
    implementation("androidx.preference:preference-ktx:1.2.1")
    implementation("androidx.appcompat:appcompat:1.8.0")
    implementation("androidx.work:work-runtime:2.12.0")
    implementation("androidx.work:work-multiprocess:2.12.0")
    implementation("androidx.profileinstaller:profileinstaller:1.4.1")

    implementation("com.google.android.material:material:1.14.0")
    implementation("com.google.code.gson:gson:2.15.0")

    // Bundle the scanner model for offline use without Google Play Services.
    implementation("androidx.camera:camera-core:1.7.0")
    implementation("androidx.camera:camera-camera2:1.7.0")
    implementation("androidx.camera:camera-lifecycle:1.7.0")
    implementation("androidx.camera:camera-view:1.7.0")
    implementation("com.google.mlkit:barcode-scanning:17.3.0")
    // ZXing generates QR codes; ML Kit only scans them.
    implementation("com.google.zxing:core:3.5.4")

    implementation(platform("io.github.rosemoe:editor-bom:0.24.7"))
    implementation("io.github.rosemoe:editor")
    implementation("io.github.rosemoe:language-textmate")
    // TextMate exposes JDT nullability annotations in its public signatures.
    compileOnly("org.eclipse.jdt:org.eclipse.jdt.annotation:2.4.100")

    // Minimal SDK modules; automatic capture is configured explicitly.
    implementation("com.posthog:posthog:7.4.0")
    implementation("io.sentry:sentry-android-core:8.66.0")
    implementation("com.squareup.okhttp3:okhttp:5.5.1")
    implementation("org.yaml:snakeyaml:2.7")
    implementation("com.jakewharton:process-phoenix:3.0.0")
    implementation("com.esotericsoftware:kryo:5.7.1")
    implementation("me.zhanghai.android.fastscroll:library:1.3.0")

    // Screens move to Compose one at a time (About first); the XML palettes stay the source of their colors.
    implementation(platform("androidx.compose:compose-bom:2026.12.00"))
    implementation("androidx.compose.material3:material3")
    implementation("androidx.activity:activity-compose:1.13.0")
    // The main window's back stack (ui/MainShell.kt); its destinations host the screens' fragments.
    implementation("androidx.navigation3:navigation3-runtime:1.2.2")
    implementation("androidx.navigation3:navigation3-ui:1.2.2")
    // Liquid glass in Compose, pinned and reached only through ui/compose/NekoGlass.kt.
    implementation("io.github.kyant0:backdrop:2.0.2")

    implementation("androidx.room:room-runtime:2.8.5")
    ksp("androidx.room:room-compiler:2.8.5")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.11.0")
    testImplementation("org.robolectric:robolectric:4.18.1")
    testImplementation("androidx.compose.ui:ui-test-junit4")
    testImplementation("io.github.takahirom.roborazzi:roborazzi:1.81.0")
    testImplementation("io.github.takahirom.roborazzi:roborazzi-compose:1.81.0")
    debugImplementation("androidx.compose.ui:ui-test-manifest")

    androidTestImplementation("androidx.test.ext:junit:1.3.0")
    androidTestImplementation("androidx.test:runner:1.7.0")
    androidTestImplementation("androidx.room:room-testing:2.8.5")
    androidTestImplementation(platform("androidx.compose:compose-bom:2026.12.00"))
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")

    constraints {
        // room-migration 2.8.5 ships serializers compiled against kotlinx-serialization
        // 1.8.1 (JVM default methods). The transitive core from savedstate/lifecycle is
        // older and lands in the app APK, so the test APK's copy is dropped and the
        // migration tests die with AbstractMethodError unless the app resolves at least 1.8.1.
        implementation("org.jetbrains.kotlinx:kotlinx-serialization-core:1.13.0")
    }

    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.1.5")
}
