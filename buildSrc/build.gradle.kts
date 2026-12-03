plugins {
    `java-gradle-plugin`
    `kotlin-dsl`
}

// buildSrc is a separate Gradle build, so the root settings.gradle.kts repositories do not apply.
repositories {
    google()
    mavenCentral()
    gradlePluginPortal()
}

dependencies {
    implementation("com.android.tools.build:gradle:9.5.3")
    implementation("org.jetbrains.kotlin:kotlin-gradle-plugin:2.4.21")
    implementation("org.jetbrains.kotlin:compose-compiler-gradle-plugin:2.4.21")
    implementation("io.github.takahirom.roborazzi:roborazzi-gradle-plugin:1.81.0")
}
