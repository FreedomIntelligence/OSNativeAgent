plugins {
    id("com.android.application")
    id("com.google.devtools.ksp")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.dynamicworld.hotelbooking"
    compileSdk = 37
    sourceSets.getByName("test").kotlin.srcDir("../../search/src/test/kotlin")

    defaultConfig {
        applicationId = "com.dynamicworld.hotelbooking"
        testInstrumentationRunner = if (providers.gradleProperty("checkoutFeedbackInstrumentation").orNull == "true")
            "com.dynamicworld.hotelbooking.CheckoutFeedbackInstrumentation"
        else "com.dynamicworld.hotelbooking.PriceAlertInstrumentation"
        minSdk = 26
        targetSdk = 37
        versionCode = 3
        versionName = "1.0.2"
    }

    if (providers.gradleProperty("keywordSearchInstrumentation").orNull == "true") {
        defaultConfig.testInstrumentationRunner = "com.dynamicworld.search.KeywordSearchInstrumentation"
    }

    if (providers.gradleProperty("commerceDurabilityInstrumentation").orNull == "true") {
        defaultConfig.testInstrumentationRunner = "com.dynamicworld.hotelbooking.domain.HotelCommerceDurabilityInstrumentation"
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
    sourceSets.getByName("main").assets.srcDir("../../shared-appfunction-assets")

    buildFeatures {
        compose = true
    }
}

dependencies {
    implementation(project(":pricealerts"))
    implementation(project(":systemstate"))
    implementation(project(":designsystem"))
    implementation(project(":paymentprotocol"))
    testImplementation("junit:junit:4.13.2")
    implementation("androidx.core:core-ktx:1.12.0")
    implementation("androidx.activity:activity-compose:1.8.2")

    // Compose
    implementation("androidx.compose.ui:ui:1.6.0")
    implementation("androidx.compose.ui:ui-tooling-preview:1.6.0")
    implementation("androidx.compose.material3:material3:1.1.2")
    implementation("androidx.compose.foundation:foundation:1.6.0")
    implementation("androidx.compose.material:material-icons-extended:1.6.0")
    implementation("androidx.navigation:navigation-compose:2.7.6")

    // Room
    implementation("androidx.room:room-runtime:2.8.4")
    implementation("androidx.room:room-ktx:2.8.4")
    ksp("androidx.room:room-compiler:2.8.4")

    // Lifecycle
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.7.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.7.0")

    // JSON
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.6.0")

    // Gson
    implementation("com.google.code.gson:gson:2.10.1")
}
