plugins {
    id("com.android.library")
}

android {
    namespace = "com.dynamicworld.systemstate"
    compileSdk = 37

    defaultConfig {
        minSdk = 26
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

}

// The module is included by several otherwise independent Gradle roots.
// Keep their intermediates isolated so parallel app builds cannot share or
// overwrite one another's systemstate output directory.
layout.buildDirectory.set(rootProject.layout.buildDirectory.dir("systemstate"))

dependencies {
    implementation("androidx.core:core-ktx:1.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.7.3")
}
