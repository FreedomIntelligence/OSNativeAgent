plugins {
    id("com.android.application")
    id("com.google.devtools.ksp")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.dynamicworld.ticketbooking"
    compileSdk = 37
    sourceSets.getByName("test").kotlin.srcDir("../../search/src/test/kotlin")

    defaultConfig {
        applicationId = "com.dynamicworld.ticketbooking"
        minSdk = 26
        targetSdk = 37
        versionCode = 2
        versionName = "1.0.2"

        testInstrumentationRunner = "com.dynamicworld.ticketbooking.FlightWatchInstrumentation"
    }

    if (providers.gradleProperty("keywordSearchInstrumentation").orNull == "true") {
        defaultConfig.testInstrumentationRunner = "com.dynamicworld.search.KeywordSearchInstrumentation"
    }

    if (providers.gradleProperty("commerceReliabilityInstrumentation").orNull == "true") {
        defaultConfig.testInstrumentationRunner = "com.dynamicworld.ticketbooking.CommerceReliabilityInstrumentation"
    }

    if (providers.gradleProperty("travelDocumentInstrumentation").orNull == "true") {
        defaultConfig.testInstrumentationRunner = "com.dynamicworld.ticketbooking.TravelDocumentInstrumentation"
    }

    buildTypes {
        debug {
            isDebuggable = true
            isMinifyEnabled = false
        }
        release {
            isMinifyEnabled = false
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


    buildFeatures {
        compose = true
    }

    sourceSets {
        getByName("main") {
            assets.srcDir("../../shared-appfunction-assets")
        }
    }


    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

dependencies {
    implementation(project(":pricealerts"))
    implementation(project(":systemstate"))
    implementation(project(":dynamicworld"))
    implementation(project(":designsystem"))
    implementation(project(":paymentprotocol"))
    // Compose
    implementation("androidx.activity:activity-compose:1.8.2")
    implementation("androidx.compose.ui:ui:1.6.0")
    implementation("androidx.compose.ui:ui-tooling-preview:1.6.0")
    implementation("androidx.compose.material3:material3:1.1.2")
    implementation("androidx.compose.foundation:foundation:1.6.0")
    implementation("androidx.compose.material:material-icons-extended:1.6.0")

    // Lifecycle
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.7.0")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.7.0")

    // Room
    implementation("androidx.room:room-runtime:2.8.4")
    implementation("androidx.room:room-ktx:2.8.4")
    ksp("androidx.room:room-compiler:2.8.4")

    // Coroutines
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.7.3")

    // Core Android
    implementation("androidx.core:core-ktx:1.12.0")

    // Gson for JSON serialization
    implementation("com.google.code.gson:gson:2.10.1")

    // Navigation
    implementation("androidx.navigation:navigation-compose:2.7.6")

    // Pure world-transition policy tests run without an emulator.
    testImplementation("junit:junit:4.13.2")
}
