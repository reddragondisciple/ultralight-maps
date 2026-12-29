import java.io.File
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

// Реальные ключи и пароли в репозитории не хранятся: файл ~/.android/ultralight-release.properties
// (chmod 600) или переменные окружения ULTRALIGHT_RELEASE_*. Путь к файлу можно переопределить
// через -Pultralight.releaseSigningProperties=/path/to/file.
val releaseSigningPropsFile: File = providers.gradleProperty("ultralight.releaseSigningProperties")
    .map { File(it) }
    .orElse(File(System.getProperty("user.home"), ".android/ultralight-release.properties"))
    .get()
val releaseSigningProps = Properties().apply {
    if (releaseSigningPropsFile.isFile) {
        releaseSigningPropsFile.inputStream().use { load(it) }
    }
}
val releaseSigningValue: (String, String) -> String? = { name, env ->
    releaseSigningProps.getProperty(name)?.takeIf { it.isNotBlank() }
        ?: System.getenv(env)?.takeIf { it.isNotBlank() }
}

android {
    namespace = "dev.ultralightmaps.app"
    compileSdk = 37

    defaultConfig {
        applicationId = "dev.ultralightmaps.app"
        minSdk = 26
        targetSdk = 37
        versionCode = 1
        versionName = "0.1.0"
    }

    signingConfigs {
        val storeFileValue = releaseSigningValue("storeFile", "ULTRALIGHT_RELEASE_STORE_FILE")
        val storePasswordValue = releaseSigningValue("storePassword", "ULTRALIGHT_RELEASE_STORE_PASSWORD")
        val keyAliasValue = releaseSigningValue("keyAlias", "ULTRALIGHT_RELEASE_KEY_ALIAS")
        val keyPasswordValue = releaseSigningValue("keyPassword", "ULTRALIGHT_RELEASE_KEY_PASSWORD")
        if (storeFileValue != null && storePasswordValue != null &&
            keyAliasValue != null && keyPasswordValue != null
        ) {
            create("release") {
                storeFile = File(storeFileValue)
                storePassword = storePasswordValue
                keyAlias = keyAliasValue
                keyPassword = keyPasswordValue
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.findByName("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2026.09.00"))
    implementation("androidx.activity:activity-compose:1.13.1")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.11.1")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("org.maplibre.gl:android-sdk:13.8.1")
    implementation("net.java.dev.jna:jna:5.15.0@aar")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")

    debugImplementation("androidx.compose.ui:ui-tooling")

    testImplementation("junit:junit:4.13.2")
}
