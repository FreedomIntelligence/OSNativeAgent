plugins {
    id("com.android.application")
}

android {
    namespace = "org.osnative.agent"
    compileSdk = 37

    defaultConfig {
        applicationId = "org.osnative.agent"
        minSdk = 28
        targetSdk = 37
        versionCode = 1
        versionName = "1.0.0"
        testInstrumentationRunner = providers.gradleProperty("testInstrumentationRunner")
            .getOrElse("org.osnative.agent.gui.GuiContractInstrumentation")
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

    sourceSets.getByName("main").assets.srcDir(
        rootProject.file("../../src/osnativeworld/benchmark/fixtures"),
    )
    // The Android Adapter and every harness consume the same frozen system-tool
    // contract. Packaging the reviewed Skill contract prevents schema drift.
    sourceSets.getByName("main").assets.srcDir(
        rootProject.file("../../runtime/dsh-osnative/skills/os-system-tools"),
    )

    packaging {
        resources.excludes += "/META-INF/{AL2.0,LGPL2.1}"
    }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
}
