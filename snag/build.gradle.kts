plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    `maven-publish`
    signing
}

val sdkVersion = providers.gradleProperty("snagSdkVersion").get() // gradle.properties
group = "cx.snag"
version = sdkVersion

android {
    namespace = "cx.snag"
    compileSdk = 35
    defaultConfig {
        minSdk = 26 // java.time without desugaring
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        consumerProguardFiles("consumer-rules.pro")
        buildConfigField("String", "SDK_VERSION", "\"$sdkVersion\"")
        // Live tests against a local API (emulator reaches the host at 10.0.2.2).
        testInstrumentationRunnerArguments["snagApiUrl"] = (project.findProperty("snagApiUrl") as String?) ?: ""
        testInstrumentationRunnerArguments["snagAppKey"] = (project.findProperty("snagAppKey") as String?) ?: ""
        testInstrumentationRunnerArguments["snagSecretKey"] = (project.findProperty("snagSecretKey") as String?) ?: ""
        testInstrumentationRunnerArguments["snagAppId"] = (project.findProperty("snagAppId") as String?) ?: ""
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
    testOptions { unitTests.isReturnDefaultValues = true }
    publishing { singleVariant("release") { withSourcesJar(); withJavadocJar() } }
}

// cx.snag:snag-android. `./gradlew :snag:publishReleasePublicationToFlutterPluginRepository` copies it into the
// Flutter plugin (../flutter-sdk/android/maven), and `…ToReactNativePackageRepository` into the React Native
// package (../react-native-sdk/android/maven). They serve it to apps until it's on Maven Central.
publishing {
    repositories {
        // The repository apps install from: the contents of this repo's `maven` branch.
        maven {
            name = "github"
            url = uri(rootDir.resolve("build/maven"))
        }
        maven {
            name = "flutterPlugin"
            url = uri(rootDir.resolve("../flutter-sdk/android/maven"))
        }
        maven {
            name = "reactNativePackage"
            url = uri(rootDir.resolve("../react-native-sdk/android/maven"))
        }
        // Staging for a Maven Central upload (scripts/central-bundle.sh signs, checksums and zips it).
        maven {
            name = "central"
            url = uri(rootDir.resolve("build/central"))
        }
    }
    publications {
        register<MavenPublication>("release") {
            artifactId = "snag-android"
            pom {
                name = "Snag Android SDK"
                description = "In-app support and engagement for Android subscription apps."
                url = "https://github.com/snagcx/snag-android"
                licenses { license { name = "MIT"; url = "https://opensource.org/license/mit" } }
                developers { developer { name = "Snag"; email = "hi@snag.cx" } }
                scm { url = "https://github.com/snagcx/snag-android" }
            }
            afterEvaluate { from(components["release"]) }
        }
    }
}

// Maven Central requires signed artifacts. Only with -PsignWithGpg (uses the local `gpg` and its default key), so
// the github / Flutter / React Native publications stay unsigned as before.
signing {
    isRequired = providers.gradleProperty("signWithGpg").isPresent
    if (isRequired) {
        useGpgCmd()
        sign(publishing.publications["release"])
    }
}

dependencies {
    api(libs.kotlinx.coroutines.android) // purchaseHandler is a suspend function
    api(libs.kotlinx.serialization.json) // JsonObject is in the public API (SnagUser.attributes)
    implementation(libs.okhttp)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.process)
    implementation(libs.androidx.activity.compose)
    api(platform(libs.androidx.compose.bom))
    api(libs.androidx.compose.ui) // Color is in the public API (SnagTheme)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.icons)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.play.review) // review_prompt in-app format
    compileOnly(libs.play.billing) // offers use Play Billing when the host app includes it
    compileOnly(libs.install.referrer) // referral claims from the Play Install Referrer when the host app includes it

    testImplementation(libs.junit)
    testImplementation(libs.okhttp.mockwebserver)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.org.json) // real org.json for configJson (android.jar's is a stub in unit tests)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.core)
    androidTestImplementation(libs.okhttp)
    androidTestImplementation(libs.kotlinx.coroutines.test)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
}
