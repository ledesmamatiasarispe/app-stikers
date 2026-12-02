import java.util.Properties

plugins {
    id("com.android.application")
}

// Clave permanente de firma: vive FUERA del repositorio (~/.android-keys). Sin ella no se pueden
// publicar actualizaciones que el teléfono acepte.
val signingProps = Properties().apply {
    val f = file(System.getProperty("user.home") + "/.android-keys/botdestickers.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}

android {
    namespace = "com.stickerbot.app"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.stickerbot.app"
        minSdk = 30
        targetSdk = 36
        versionCode = 18
        versionName = "1.17"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        ndk { abiFilters += listOf("arm64-v8a", "x86_64") }
    }
    signingConfigs {
        create("permanente") {
            if (signingProps.isNotEmpty()) {
                storeFile = file(signingProps.getProperty("storeFile"))
                storePassword = signingProps.getProperty("storePassword")
                keyAlias = signingProps.getProperty("keyAlias")
                keyPassword = signingProps.getProperty("keyPassword")
            }
        }
    }
    buildTypes {
        // La de depuración se instala al lado de la oficial (otro paquete, ícono naranja) para probar sin tocarla.
        debug {
            applicationIdSuffix = ".prueba"
            versionNameSuffix = " prueba"
        }
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName(if (signingProps.isNotEmpty()) "permanente" else "debug")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    packaging {
        jniLibs { useLegacyPackaging = false }
    }
}

dependencies {
    implementation(files("libs/wacore.aar"))
    implementation("androidx.activity:activity-ktx:1.11.0")
    implementation("androidx.appcompat:appcompat:1.8.0")
    implementation("com.google.android.material:material:1.14.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.9.4")
    implementation("androidx.lifecycle:lifecycle-service:2.9.4")
    implementation("androidx.core:core-ktx:1.17.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    implementation("androidx.media3:media3-exoplayer:1.11.1")
    implementation("androidx.media3:media3-ui:1.11.1")

    androidTestImplementation("androidx.test:runner:1.7.0")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
}
