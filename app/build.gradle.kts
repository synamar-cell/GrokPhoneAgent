plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.grokphoneagent"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.grokphoneagent"
        // minSdk 30: MANAGE_EXTERNAL_STORAGE and QUERY_ALL_PACKAGES
        // are Android 11 (API 30) features.
        minSdk = 30
        targetSdk = 34
        versionCode = 4
        versionName = "0.5.0"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    sourceSets {
        // Reuse the v1 pure-Kotlin core and its tests; no copies.
        getByName("main") {
            java.srcDirs("src/main/java", "../src/main/kotlin")
        }
        getByName("test") {
            java.srcDirs("src/test/java", "../src/test/kotlin")
        }
    }
}

dependencies {
    // Framework-only app: no AndroidX, no Compose.
    testImplementation("junit:junit:4.13.2")
}
