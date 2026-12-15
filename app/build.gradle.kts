plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.vantagecontrol.app"
    compileSdk = 35
    defaultConfig {
        applicationId = "com.vantagecontrol.app"
        minSdk = 26
        // Raising this to 37+ turns on Android 17's local network protection: the app would then
        // need to declare and request ACCESS_LOCAL_NETWORK before it can reach the controller.
        targetSdk = 35
        // CI sets BUILD_NUMBER so every release can install over the previous one.
        val build = System.getenv("BUILD_NUMBER")?.toIntOrNull() ?: 1
        versionCode = build
        versionName = "1.0.$build"
    }
    // Two apps from the same code. "home" is MyVantage (same app id as before, so it keeps updating).
    // "remote" is RemoteVantage: its own app id, so it installs alongside, with a preset remote address
    // and home/away switching.
    flavorDimensions += "edition"
    productFlavors {
        create("home") {
            dimension = "edition"
            resValue("string", "app_name", "MyVantage")
            buildConfigField("boolean", "REMOTE", "false")
            buildConfigField("String", "DEFAULT_REMOTE_HOST", "\"\"")
        }
        create("remote") {
            dimension = "edition"
            applicationId = "com.vantagecontrol.remote"
            resValue("string", "app_name", "RemoteVantage")
            buildConfigField("boolean", "REMOTE", "true")
            buildConfigField("String", "DEFAULT_REMOTE_HOST", "\"\"")
        }
    }
    signingConfigs {
        // Release signing comes from environment variables (GitHub Actions secrets).
        // Without them the release build is signed with the local debug key.
        val ks = System.getenv("KEYSTORE_FILE")
        if (ks != null) create("release") {
            storeFile = file(ks)
            storePassword = System.getenv("KEYSTORE_PASSWORD")
            keyAlias = System.getenv("KEY_ALIAS") ?: "myvantage"
            keyPassword = System.getenv("KEYSTORE_PASSWORD")
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures { compose = true; buildConfig = true }
    testOptions { unitTests.isReturnDefaultValues = true }
}

dependencies {
    val bom = platform("androidx.compose:compose-bom:2024.12.01")
    implementation(bom)
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-process:2.8.7")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.security:security-crypto:1.1.0-alpha06")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
}
