plugins { id("com.android.application") }
android {
    namespace = "org.mobileclaw.notifications"
    compileSdk = 37
    defaultConfig {
        applicationId = "org.mobileclaw.notifications"
        minSdk = 28
        targetSdk = 37
        versionCode = 1
        versionName = "1.0"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
