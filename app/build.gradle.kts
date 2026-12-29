plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}
android {
    namespace = "com.paxios.sync"
    compileSdk = 35
    defaultConfig {
        applicationId = "com.paxios.sync"
        minSdk = 26
        targetSdk = 35
        versionCode = 125
        versionName = "1.60" // Fix Telegram birthday correction, pause auto-scroll and faster transfer progress
        ndk { abiFilters += listOf("arm64-v8a") }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures { compose = true; buildConfig = true }
    signingConfigs {
        create("stableDebug") {
            val keystorePath = System.getenv("PEOPLESYNC_KEYSTORE_PATH")
                ?: error("PEOPLESYNC_KEYSTORE_PATH is required for stable APK signing")
            storeFile = file(keystorePath)
            storePassword = System.getenv("PEOPLESYNC_KEYSTORE_PASSWORD")
                ?: error("PEOPLESYNC_KEYSTORE_PASSWORD is required")
            keyAlias = System.getenv("PEOPLESYNC_KEY_ALIAS")
                ?: error("PEOPLESYNC_KEY_ALIAS is required")
            keyPassword = System.getenv("PEOPLESYNC_KEY_PASSWORD")
                ?: error("PEOPLESYNC_KEY_PASSWORD is required")
        }
    }
    buildTypes {
        getByName("debug") {
            signingConfig = signingConfigs.getByName("stableDebug")
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }
    defaultConfig.buildConfigField("String", "TELEGRAM_API_ID", "\"${providers.gradleProperty("telegramApiId").orElse("").get()}\"")
    defaultConfig.buildConfigField("String", "TELEGRAM_API_HASH", "\"${providers.gradleProperty("telegramApiHash").orElse("").get()}\"")
}
kotlin {
    jvmToolchain(17)
}
dependencies {
    implementation("com.github.tdlibx:td:1.8.56")
    implementation("com.googlecode.libphonenumber:libphonenumber:8.13.55")
    implementation(platform("androidx.compose:compose-bom:2024.12.01"))
    implementation("androidx.activity:activity-compose:1.10.0")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    debugImplementation("androidx.compose.ui:ui-tooling")
}
