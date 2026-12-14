plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "io.github.solberlight.scarletnexus"
    compileSdk = 35
    ndkVersion = "27.3.13750724"
    buildToolsVersion = "35.0.0"
    defaultConfig {
        applicationId = "io.github.solberlight.scarletnexus"
        minSdk = 29
        targetSdk = 35
        versionCode = 5
        versionName = "0.3"
        ndk { abiFilters += "arm64-v8a" }
        // Profiling from adb (simpleperf) only in development builds: SNPORT_PROFILEABLE=1.
        manifestPlaceholders["profileable"] = (System.getenv("SNPORT_PROFILEABLE") == "1").toString()
        val isLazy = System.getenv("SNPORT_LAZY_JIT") != "0"
        buildConfigField("boolean", "LAZY_JIT", isLazy.toString())
    }
    buildFeatures { buildConfig = true }
    packaging { jniLibs { useLegacyPackaging = true } }
    val ks = System.getenv("SNPORT_KEYSTORE")
    signingConfigs {
        if (ks != null) create("own") {
            storeFile = file(ks)
            storePassword = System.getenv("SNPORT_KEYSTORE_PASSWORD")
            keyAlias = System.getenv("SNPORT_KEY_ALIAS")
            keyPassword = System.getenv("SNPORT_KEY_PASSWORD")
        }
    }
    buildTypes {
        getByName("debug") { isDebuggable = true }
        getByName("release") {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName(if (ks != null) "own" else "debug")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    // QR code for the Steam sign-in (Apache-2.0)
    implementation("com.google.zxing:core:3.5.3")
    // On-device Steam authentication and SteamPipe depot downloads.
    implementation("in.dragonbra:javasteam:1.6.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.1")
    implementation("org.bouncycastle:bcprov-jdk18on:1.78.1")
    implementation("com.squareup.zstd:zstd-kmp-okio:0.4.0")
    implementation("com.squareup.okio:okio:3.16.0")
}
