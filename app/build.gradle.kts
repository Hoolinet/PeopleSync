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
        versionCode = 29
        versionName = "0.5.15"
        ndk { abiFilters += listOf("arm64-v8a") }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures { compose = true; buildConfig = true }
    buildTypes {
        getByName("debug") {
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
