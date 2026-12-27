plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
    `maven-publish`
    signing
}

val sdkVersion = providers.gradleProperty("snagSdkVersion").get() // gradle.properties, same as :snag
group = "cx.snag"
version = sdkVersion

android {
    namespace = "cx.snag.ads"
    compileSdk = 35
    defaultConfig {
        minSdk = 26
        consumerProguardFiles("consumer-rules.pro")
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
        freeCompilerArgs += "-opt-in=cx.snag.SnagInternalApi"
    }
    testOptions { unitTests.isReturnDefaultValues = true }
    publishing { singleVariant("release") { withSourcesJar(); withJavadocJar() } }
}

// cx.snag:snag-ads, published next to cx.snag:snag-android (same repositories, same version).
publishing {
    repositories {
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
        maven {
            name = "central"
            url = uri(rootDir.resolve("build/central"))
        }
    }
    publications {
        register<MavenPublication>("release") {
            artifactId = "snag-ads"
            pom {
                name = "Snag Ads for Android"
                description = "Ad context for Snag's server-side conversion forwarding (Meta). Adds the AD_ID permission."
                url = "https://github.com/snagcx/snag-android"
                licenses { license { name = "MIT"; url = "https://opensource.org/license/mit" } }
                developers { developer { name = "Snag"; email = "hi@snag.cx" } }
                scm { url = "https://github.com/snagcx/snag-android" }
            }
            afterEvaluate { from(components["release"]) }
        }
    }
}

signing {
    isRequired = providers.gradleProperty("signWithGpg").isPresent
    if (isRequired) {
        useGpgCmd()
        sign(publishing.publications["release"])
    }
}

dependencies {
    api(project(":snag"))
    implementation(libs.play.services.ads.identifier) // brings com.google.android.gms.permission.AD_ID
    implementation(libs.install.referrer)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
}
