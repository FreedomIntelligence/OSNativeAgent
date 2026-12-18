plugins {
    id("com.android.application")
}

android {
    namespace = "org.osnative.collections"
    compileSdk = 37
    sourceSets.getByName("main").kotlin.srcDir("../../search/src/main/kotlin")
    sourceSets.getByName("test").kotlin.srcDir("../../search/src/test/kotlin")

    defaultConfig {
        applicationId = "org.osnative.collections"
        minSdk = 28
        targetSdk = 37
        versionCode = 2
        versionName = "1.0.1"
    }

    if (providers.gradleProperty("keywordSearchInstrumentation").orNull == "true") {
        defaultConfig.testInstrumentationRunner = "com.dynamicworld.search.KeywordSearchInstrumentation"
    }

    if (providers.gradleProperty("domainReliabilityInstrumentation").orNull == "true") {
        defaultConfig.testInstrumentationRunner = "com.dynamicworld.reliability.DomainReliabilityInstrumentation"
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
