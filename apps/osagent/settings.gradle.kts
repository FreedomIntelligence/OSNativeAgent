pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "OsNativeAgent"
include(":app")
include(":alarm")
project(":alarm").projectDir = file("../alarm/app")
include(":notes")
project(":notes").projectDir = file("../notes/app")
include(":collections")
project(":collections").projectDir = file("../collections/app")
