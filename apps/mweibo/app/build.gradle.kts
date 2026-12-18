plugins {
    id("com.android.application") version "7.4.2"
    id("org.jetbrains.kotlin.android") version "1.8.22"
    id("com.google.devtools.ksp") version "1.8.22-1.0.11"
}

tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>().configureEach {
    kotlinOptions {
        jvmTarget = "11"
    }
}

android {
    namespace = "com.phoneuse.mweibo"
    compileSdk = 33

    defaultConfig {
        testInstrumentationRunner = "com.phoneuse.mweibo.data.SearchVisibilityInstrumentation"
        applicationId = "com.phoneuse.mweibo"
        minSdk = 21
        targetSdk = 33
        versionCode = 1
        versionName = "1.0"
    }

    if (providers.gradleProperty("appReliabilityInstrumentation").orNull == "true") {
        defaultConfig.testInstrumentationRunner = "com.phoneuse.mweibo.data.ReliabilityInstrumentation"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }

    kotlinOptions {
        jvmTarget = "11"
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
        // Live Literals embed the build machine's absolute source paths in DEX.
        useLiveLiterals = false
    }

    sourceSets {
        getByName("androidTest") { java.srcDir("../../search/src/androidTest/kotlin") }
        getByName("test") { java.srcDir("../../search/src/test/kotlin") }
        getByName("main") {
            java.srcDirs("src/main/kotlin")
            java.srcDir("../../search/src/main/kotlin")
        }
    }

    // Disable Java compilation for pure Kotlin project
    tasks.withType<JavaCompile>().configureEach {
        enabled = false
    }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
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
}
