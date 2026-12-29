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

android {
    namespace = "dev.lightwrap.client"
    compileSdk = 36

    defaultConfig {
        applicationId = appId
        minSdk = 24
        targetSdk = 36
        versionCode = 1
        versionName = appVersion

        buildConfigField("String", "START_URL_B64", "\"$siteUrlB64\"")
        resValue("string", "app_name", appName)
    }

    buildFeatures {
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation("androidx.core:core:1.19.1")
    implementation("androidx.webkit:webkit:1.18.0")
}
