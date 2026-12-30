plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.android.lint)
    alias(libs.plugins.kotlin.serialization)
}

lint {
    // Versions are pinned deliberately; see gradle/libs.versions.toml.
    disable.addAll(listOf("GradleDependency", "NewerVersionAvailable", "AndroidGradlePluginVersion"))
    // TrulyRandom concerns Android 4.3 and older; this app's minSdk is 26.
    disable.add("TrulyRandom")
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    api(project(":core-common"))
    api(libs.serialization.json)
    implementation(libs.bouncycastle)

    testImplementation(libs.junit)
    testImplementation(libs.coroutines.test)
}

tasks.withType<Test>().configureEach {
    // `-Pptg.fixtures.out=<dir>` makes InteropFixtureTest rewrite the golden files shared with the
    // Windows viewer's Rust reader (windows/ptg-core/tests/fixtures).
    providers.gradleProperty("ptg.fixtures.out").orNull?.let { systemProperty("ptg.fixtures.out", it) }
    // `-Pptg.demo.out=<dir> -Pptg.demo.media=<dir>` builds the demo vault for trying the viewer.
    providers.gradleProperty("ptg.demo.out").orNull?.let { systemProperty("ptg.demo.out", it) }
    providers.gradleProperty("ptg.demo.media").orNull?.let { systemProperty("ptg.demo.media", it) }
}
