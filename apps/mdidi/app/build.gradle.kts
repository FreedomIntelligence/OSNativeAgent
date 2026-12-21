plugins {
    id("com.android.application") version "9.3.0"
    id("org.jetbrains.kotlin.plugin.compose") version "2.2.10"
}

android {
    namespace = "com.phoneuse.mdidi"
    compileSdk = 37

    defaultConfig {
        testInstrumentationRunner = "com.phoneuse.mdidi.data.SearchVisibilityInstrumentation"
        applicationId = "com.phoneuse.mdidi"
        minSdk = 21
        targetSdk = 37
        versionCode = 1
        versionName = "1.0"
    }

    if (providers.gradleProperty("appReliabilityInstrumentation").orNull == "true") {
        defaultConfig.testInstrumentationRunner = "com.phoneuse.mdidi.data.ReliabilityInstrumentation"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    packagingOptions {
        jniLibs {
            useLegacyPackaging = true
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    buildFeatures {
        compose = true
    }

    composeOptions {
        kotlinCompilerExtensionVersion = "1.4.8"
    }

    sourceSets {
        getByName("androidTest") { kotlin.srcDir("../../search/src/androidTest/kotlin") }
        getByName("test") { kotlin.srcDir("../../search/src/test/kotlin") }
        getByName("main") {
            java.srcDirs("src/main/kotlin")
            kotlin.srcDir("../../search/src/main/kotlin")
            assets.srcDir("../../shared-appfunction-assets")
        }
    }
}

dependencies {
    // Compose
    implementation("androidx.activity:activity-compose:1.7.2")
    implementation("androidx.compose.ui:ui:1.4.3")
    implementation("androidx.compose.material3:material3:1.1.1")
    implementation("androidx.compose.foundation:foundation:1.4.3")
    implementation("androidx.compose.material:material-icons-extended:1.4.3")

    // Navigation Compose
    implementation("androidx.navigation:navigation-compose:2.6.0")

    // Lifecycle
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.6.1")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.6.1")

    // Coroutines
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.7.1")

    // Core Android
    implementation("androidx.core:core-ktx:1.10.1")

    // Gson
    implementation("com.google.code.gson:gson:2.10.1")

    // Coil (image loading)
    implementation("io.coil-kt:coil-compose:2.4.0")

    testImplementation("junit:junit:4.13.2")
}
