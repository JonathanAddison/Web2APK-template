import java.util.Base64

plugins {
    id("com.android.application")
}

val siteUrlB64 = providers.gradleProperty("SITE_URL_B64")
    .orElse(Base64.getEncoder().encodeToString("https://example.com".toByteArray()))
    .get()
val appName = providers.gradleProperty("APP_NAME").orElse("Site App").get()
val appId = providers.gradleProperty("APP_ID").orElse("com.example.sitewrapper").get()
val appVersion = providers.gradleProperty("APP_VERSION").orElse("1.0.0").get()
val appVersionCode = providers.gradleProperty("APP_VERSION_CODE").orElse("1").get().toInt()

val releaseKeystorePath = providers.environmentVariable("ANDROID_KEYSTORE_PATH").orNull?.takeIf { it.isNotBlank() }
val hasPersistentReleaseKey = releaseKeystorePath != null

android {
    namespace = "dev.lightwrap.client"
    // API 37 is published by the SDK Manager as android-37.0 (minor API 0).
    // Use the explicit minor API DSL so AGP resolves the installed platform directory correctly.
    // Keep targetSdk independent so API 37 runtime behavior is not opted into implicitly.
    compileSdk {
        version = release(37) {
            minorApiLevel = 0
        }
    }

    defaultConfig {
        applicationId = appId
        minSdk = 26
        targetSdk = 36
        versionCode = appVersionCode
        versionName = appVersion

        buildConfigField("String", "START_URL_B64", "\"$siteUrlB64\"")
        resValue("string", "app_name", appName)
    }

    buildFeatures {
        buildConfig = true
        // AGP 9 defaults this off; resValue("string", "app_name", ...) needs it.
        resValues = true
    }

    if (hasPersistentReleaseKey) {
        signingConfigs {
            create("siteRelease") {
                storeFile = file(releaseKeystorePath!!)
                storePassword = providers.environmentVariable("ANDROID_KEYSTORE_PASSWORD").get()
                keyAlias = providers.environmentVariable("ANDROID_KEY_ALIAS").get()
                keyPassword = providers.environmentVariable("ANDROID_KEY_PASSWORD").get()
            }
        }
    }

    buildTypes {
        getByName("release") {
            isMinifyEnabled = true
            isShrinkResources = true
            // Use a persistent keystore from GitHub Secrets when supplied.
            // Otherwise use the runner's debug key for installable testing APKs.
            signingConfig = if (hasPersistentReleaseKey) {
                signingConfigs.getByName("siteRelease")
            } else {
                signingConfigs.getByName("debug")
            }
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation("androidx.core:core:1.19.1")
    implementation("androidx.webkit:webkit:1.18.0")
    implementation("androidx.swiperefreshlayout:swiperefreshlayout:1.2.0")

    // On-device page translation: language identification is bundled (~900 KB);
    // translation language models are downloaded on demand and are not bundled in the APK.
    implementation("com.google.mlkit:language-id:17.0.6")
    implementation("com.google.mlkit:translate:17.0.3")
}
