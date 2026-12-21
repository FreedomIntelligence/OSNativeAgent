plugins {
    id("com.android.application")
}

android {
    namespace = "org.osnative.alarm"
    compileSdk = 37

    defaultConfig {
        applicationId = "org.osnative.alarm"
        minSdk = 28
        targetSdk = 37
        versionCode = 1
        versionName = "1.0.0"

        testInstrumentationRunner = providers.gradleProperty("alarmTestInstrumentationRunner")
            .getOrElse("androidx.test.runner.AndroidJUnitRunner")
    }

    buildTypes {
        debug {
            isDebuggable = true
            isMinifyEnabled = false
        }
        release {
            isMinifyEnabled = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    sourceSets.getByName("main").assets.srcDir("../../shared-appfunction-assets")

    packaging {
        resources.excludes += "/META-INF/{AL2.0,LGPL2.1}"
    }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
}
