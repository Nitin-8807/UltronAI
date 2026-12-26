plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}
android {
    namespace = "com.ultron.agent"
    compileSdk = 35
    defaultConfig {
        applicationId = "com.ultron.agent"
        minSdk = 26
        targetSdk = 35
        versionCode = 14
        versionName = "11.5-hybrid"
        ndk { abiFilters += listOf("arm64-v8a") } // Vivo Y31 Snapdragon 662
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures { compose = true }
    packaging { resources { excludes += "/META-INF/{AL2.0,LGPL2.1}" } }
}
dependencies {
    implementation("androidx.core:core-ktx:1.15.0")
    implementation(platform("androidx.compose:compose-bom:2025.02.00"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.activity:activity-compose:1.10.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("io.github.ljcamargo:llamacpp-kotlin:0.5.3")
    implementation("com.github.k2-fsa:sherpa-onnx:v1.13.5")
    implementation("com.github.topjohnwu.libsu:core:6.0.0")
}