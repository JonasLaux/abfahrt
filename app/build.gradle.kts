import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "dev.wlwidget"
    compileSdk { version = release(37) { minorApiLevel = 2 } }
    defaultConfig {
        applicationId = "dev.wlwidget"
        minSdk = 26
        targetSdk = 36
        // Release builds get their version from the tag, e.g. -PversionTag=v1.2.3 -> name 1.2.3, code 10203.
        val tag = (findProperty("versionTag") as String?)?.removePrefix("v")
        val parts = tag?.split(".")?.map { it.toInt() }
        versionCode = parts?.let { (it + listOf(0, 0)).let { p -> p[0] * 10_000 + p[1] * 100 + p[2] } } ?: 1
        versionName = tag ?: "1.0"
    }
    buildFeatures { compose = true }

    // The release key lives outside the repo (see README). Without it, release builds come out unsigned.
    val signing = Properties().apply {
        file("${System.getProperty("user.home")}/.abfahrt-release/signing.properties").takeIf { it.exists() }?.reader()?.use { load(it) }
    }
    val releaseKey = if (signing.isEmpty) null else signingConfigs.create("release") {
        storeFile = file(signing.getProperty("storeFile"))
        storePassword = signing.getProperty("password")
        keyAlias = "abfahrt"
        keyPassword = signing.getProperty("password")
    }
    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = releaseKey
        }
    }
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2026.12.00"))
    implementation("androidx.compose.material3:material3")
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.glance:glance-appwidget:1.2.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20260814") // Android's org.json is stubbed in JVM tests
}
