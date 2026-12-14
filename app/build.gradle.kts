import java.util.Properties

plugins {
    id("com.android.application")
}

android {
    namespace = "com.akram.spenmemo"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.akram.spenmemo"
        minSdk = 34
        targetSdk = 36
        versionCode = 5
        versionName = "2.1.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    signingConfigs {
        val signingProps = Properties().apply {
            val propsFile = rootProject.file("keystore/signing.properties")
            if (propsFile.exists()) {
                propsFile.inputStream().use { load(it) }
            }
        }
        val keystorePath = System.getenv("SPENMEMO_STORE_FILE")
            ?: signingProps.getProperty("storeFile")
            ?: "keystore/spenmemo-release.jks"
        val keystoreFile = rootProject.file(keystorePath)
        val releaseStorePassword = System.getenv("SPENMEMO_STORE_PASSWORD")
            ?: signingProps.getProperty("storePassword")
        val releaseKeyAlias = System.getenv("SPENMEMO_KEY_ALIAS")
            ?: signingProps.getProperty("keyAlias")
        val releaseKeyPassword = System.getenv("SPENMEMO_KEY_PASSWORD")
            ?: signingProps.getProperty("keyPassword")

        if (
            keystoreFile.exists() &&
            !releaseStorePassword.isNullOrBlank() &&
            !releaseKeyAlias.isNullOrBlank() &&
            !releaseKeyPassword.isNullOrBlank()
        ) {
            create("release") {
                storeFile = keystoreFile
                storePassword = releaseStorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.findByName("release")
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
        debug {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

dependencies {
    val inkVersion = "1.0.0"

    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.documentfile:documentfile:1.0.1")

    implementation("androidx.ink:ink-authoring:$inkVersion")
    implementation("androidx.ink:ink-brush:$inkVersion")
    implementation("androidx.ink:ink-strokes:$inkVersion")
    implementation("androidx.ink:ink-geometry:$inkVersion")
    implementation("androidx.ink:ink-rendering:$inkVersion")
    implementation("androidx.input:input-motionprediction:1.0.1")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
