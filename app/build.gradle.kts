import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.ksp)
    alias(libs.plugins.hilt)
}

val localProps = Properties().apply {
    val file = rootProject.file("local.properties")
    if (file.exists()) file.inputStream().use(::load)
}

/** Reads a build setting from -P / gradle.properties first, then local.properties. */
fun setting(name: String): String =
    (providers.gradleProperty(name).orNull ?: localProps.getProperty(name) ?: "").trim()

fun quoted(value: String): String = "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

android {
    namespace = "app.ptgallery"
    compileSdk = 36
    buildToolsVersion = "36.0.0"

    defaultConfig {
        applicationId = "app.ptgallery"
        minSdk = 26
        targetSdk = 36
        versionCode = 14
        versionName = "1.10.1"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        // 32-bit x86 devices are practically non-existent; skipping it saves about 30 MB.
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86_64") }

        // Credentials come only from non-committed files. Blank means "ask the user in the app".
        val apiId = setting("telegram_api_id").toIntOrNull() ?: 0
        buildConfigField("int", "TELEGRAM_API_ID", apiId.toString())
        buildConfigField("String", "TELEGRAM_API_HASH", quoted(setting("telegram_api_hash")))

        // Where the in-app updater looks for newer releases.
        buildConfigField("String", "UPDATE_REPOSITORY", quoted("pravinkumar2k02/CloudGallery"))
    }

    val storeFilePath = setting("ptg.release.storeFile")
    if (storeFilePath.isNotEmpty()) {
        signingConfigs.create("release") {
            storeFile = file(storeFilePath)
            storePassword = setting("ptg.release.storePassword")
            keyAlias = setting("ptg.release.keyAlias")
            keyPassword = setting("ptg.release.keyPassword")
        }
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
            val fake = setting("ptg.fakeTelegram").equals("true", ignoreCase = true)
            buildConfigField("boolean", "FAKE_TELEGRAM", fake.toString())
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            // Hard-coded: the fake implementation is not even compiled into release builds.
            buildConfigField("boolean", "FAKE_TELEGRAM", "false")
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            if (storeFilePath.isNotEmpty()) signingConfig = signingConfigs.getByName("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    androidResources {
        noCompress += "tflite"
    }

    packaging {
        resources {
            excludes += setOf(
                "/META-INF/{AL2.0,LGPL2.1}",
                "/META-INF/DEPENDENCIES",
                "META-INF/versions/9/OSGI-INF/MANIFEST.MF",
            )
        }
    }

    testOptions {
        unitTests {
            isIncludeAndroidResources = true
        }
    }

    sourceSets {
        // Fakes and the test harness are shared by JVM tests and on-device tests (debug only).
        getByName("testDebug").java.srcDir("src/sharedTest/java")
        getByName("androidTest") {
            java.srcDir("src/sharedTest/java")
            assets.srcDir("$projectDir/schemas")
        }
    }

    lint {
        abortOnError = true
        warningsAsErrors = false
        checkDependencies = true
        // targetSdk 36 is deliberate: targeting API 37 needs a newer Android Gradle Plugin than
        // this toolchain (8.13). Revisit together with that upgrade. See README.md.
        disable += "OldTargetApi"
        // Versions are pinned deliberately (see gradle/libs.versions.toml), so "a newer version
        // exists" notices are reviewed at upgrade time instead of on every build.
        disable += listOf("GradleDependency", "NewerVersionAvailable", "AndroidGradlePluginVersion")
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
        freeCompilerArgs.addAll(
            "-opt-in=kotlinx.coroutines.ExperimentalCoroutinesApi",
            "-opt-in=androidx.compose.material3.ExperimentalMaterial3Api",
            "-opt-in=androidx.compose.foundation.ExperimentalFoundationApi",
        )
    }
}

ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
    arg("room.generateKotlin", "true")
}

dependencies {
    implementation(project(":core-common"))
    implementation(project(":core-crypto"))

    implementation(libs.coroutines.android)
    implementation(libs.serialization.json)

    implementation(libs.core.ktx)
    implementation(libs.activity.compose)
    implementation(libs.fragment.ktx)
    implementation(libs.lifecycle.runtime.compose)
    implementation(libs.navigation.compose)

    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.ui.graphics)
    implementation(libs.compose.foundation)
    implementation(libs.compose.material3)
    implementation(libs.compose.material3.navsuite)
    implementation(libs.compose.icons.extended)
    debugImplementation(libs.compose.ui.test.manifest)

    implementation(libs.hilt.android)
    ksp(libs.hilt.compiler)
    ksp(libs.androidx.hilt.compiler)
    implementation(libs.androidx.hilt.work)
    implementation(libs.androidx.hilt.viewmodel.compose)

    implementation(libs.room.runtime)
    implementation(libs.room.ktx)
    ksp(libs.room.compiler)
    implementation(libs.sqlite.ktx)
    implementation(libs.sqlcipher)

    implementation(libs.work.runtime)
    implementation(libs.datastore.preferences)
    implementation(libs.biometric)
    implementation(libs.exifinterface)
    implementation(libs.media3.exoplayer)
    implementation(libs.media3.ui)
    implementation(libs.coil.compose)
    implementation(libs.coil.video)

    implementation(libs.mlkit.face)
    implementation(libs.litert)
    implementation(libs.libphonenumber)
    implementation(libs.tdl.android)

    testImplementation(libs.junit)
    testImplementation(libs.coroutines.test)
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.test.core)
    // Compose screen tests on the JVM (Robolectric).
    testImplementation(platform(libs.compose.bom))
    testImplementation(libs.compose.ui.test.junit4)

    androidTestImplementation(platform(libs.compose.bom))
    androidTestImplementation(libs.compose.ui.test.junit4)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.rules)
    androidTestImplementation(libs.androidx.test.core)
    androidTestImplementation(libs.androidx.test.junit)
    androidTestImplementation(libs.espresso.core)
    androidTestImplementation(libs.coroutines.test)
    androidTestImplementation(libs.room.testing)
}
