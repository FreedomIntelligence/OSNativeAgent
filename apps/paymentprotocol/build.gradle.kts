plugins {
    id("com.android.library")
}

android {
    namespace = "com.dynamicworld.paymentprotocol"
    compileSdk = 37

    defaultConfig {
        minSdk = 26
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

// Every product App is an independent Gradle root. Keep this shared contract's
// outputs inside that root so concurrent benchmark builds cannot overwrite it.
layout.buildDirectory.set(rootProject.layout.buildDirectory.dir("paymentprotocol"))
