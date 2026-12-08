plugins {
    id("com.android.application")
}

android {
    namespace = "io.encryptedcicada.rakulens"
    compileSdk = 36

    defaultConfig {
        applicationId = "io.encryptedcicada.rakulens"
        minSdk = 28
        targetSdk = 36
        versionCode = 2
        versionName = "0.2.0"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    buildFeatures {
        // BuildConfig.VERSION_NAME is sent to the host in Hello.
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    // Session, negotiation and framing (pure Kotlin, tested on the JVM).
    implementation(project(":core"))
}
