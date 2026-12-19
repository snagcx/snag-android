plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "app.stillwater.android"
    compileSdk = 35
    defaultConfig {
        applicationId = "app.stillwater.android"
        minSdk = 26 // java.time without desugaring
        targetSdk = 35
        versionCode = 1
        versionName = "1.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        // Local dev: the emulator reaches the host's API at 10.0.2.2. Override with -PsnagApiUrl / -PsnagAppKey.
        buildConfigField("String", "SNAG_API_URL", "\"${(project.findProperty("snagApiUrl") as String?) ?: "http://10.0.2.2:8010"}\"")
        buildConfigField("String", "SNAG_APP_KEY", "\"${(project.findProperty("snagAppKey") as String?) ?: ""}\"")
        testInstrumentationRunnerArguments["snagSecretKey"] = (project.findProperty("snagSecretKey") as String?) ?: ""
        testInstrumentationRunnerArguments["snagAppId"] = (project.findProperty("snagAppId") as String?) ?: ""
        testInstrumentationRunnerArguments["snagApiUrl"] = (project.findProperty("snagApiUrl") as String?) ?: "http://10.0.2.2:8010"
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    implementation(project(":snag"))
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.icons)
    implementation(libs.play.billing)
    implementation(libs.install.referrer)

    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.okhttp)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
}
