import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

// versionCode is derived from versionName (major * 10000 + minor * 100 +
// patch) so installed builds can be told apart and downgrades blocked
// without hand-bumping a second number.
val appVersionName = "1.0.1"
val appVersionCode = appVersionName.split(".").let {
    it[0].toInt() * 10_000 + it[1].toInt() * 100 + it[2].toInt()
}

// Release signing lives outside git: keystore/keystore.properties holds
// storeFile (relative to the root), storePassword, keyAlias, keyPassword.
// Without it, assembleRelease still builds, just unsigned (CI without secrets).
val keystoreProperties = Properties().apply {
    rootProject.file("keystore/keystore.properties").takeIf { it.exists() }?.inputStream()?.use(::load)
}

android {
    namespace = "com.lumen.tv"
    // Latest stable platform available in the SDK (verified via sdkmanager).
    compileSdk = 36

    defaultConfig {
        applicationId = "com.lumen.tv"
        // Verified at build time: AGP manifest merger fails if any pinned
        // dependency declares a higher minSdk.
        minSdk = 24
        targetSdk = 36
        versionCode = appVersionCode
        versionName = appVersionName

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        vectorDrawables {
            useSupportLibrary = true
        }
    }

    signingConfigs {
        create("release") {
            keystoreProperties["storeFile"]?.let { storeFile = rootProject.file(it.toString()) }
            storePassword = keystoreProperties["storePassword"]?.toString()
            keyAlias = keystoreProperties["keyAlias"]?.toString()
            keyPassword = keystoreProperties["keyPassword"]?.toString()
        }
    }

    buildTypes {
        release {
            signingConfig = signingConfigs.getByName("release")
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    compileOptions {
        // java.time needs API 26; desugaring backports it to minSdk 24.
        isCoreLibraryDesugaringEnabled = true
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlin {
        // Compile on JDK 21 (matching the Gradle daemon / Robolectric
        // requirement); bytecode target stays JVM 17 for desugaring.
        jvmToolchain(21)
        compilerOptions {
            jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
        }
    }
    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
    testOptions {
        unitTests {
            isIncludeAndroidResources = true
        }
    }
}

// All versions live in gradle/libs.versions.toml; the compileSdk-36
// constraint behind them is documented there.
dependencies {
    coreLibraryDesugaring(libs.desugar.jdk.libs)

    implementation(platform(libs.compose.bom))
    androidTestImplementation(platform(libs.compose.bom))

    implementation(libs.core.ktx)
    implementation(libs.activity.compose)
    implementation(libs.tv.material)
    implementation(libs.tv.foundation)
    implementation(libs.lifecycle.viewmodel.compose)
    implementation(libs.lifecycle.runtime.compose)
    implementation(libs.navigation.compose)
    implementation(libs.kotlinx.coroutines.android)

    implementation(libs.okhttp)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.coil.compose)
    implementation(libs.coil.network.okhttp)
    implementation(libs.coil.network.cache.control)
    implementation(libs.datastore.preferences)
    // QR rendering for the pairing verify URL (pure-Java core, no camera dep).
    implementation(libs.zxing.core)
    // Progressive H.264/AAC MP4 playback (verified minCompileSdk=36 across all three AARs).
    implementation(libs.media3.exoplayer)
    implementation(libs.media3.ui)
    implementation(libs.media3.datasource.okhttp)

    testImplementation(libs.junit)
    testImplementation(libs.androidx.test.core)
    testImplementation(libs.mockwebserver)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.datastore.preferences.core)
    testImplementation(libs.robolectric)
}
