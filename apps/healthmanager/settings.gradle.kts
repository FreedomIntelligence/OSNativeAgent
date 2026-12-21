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

rootProject.name = "HealthManager"
include(":app")
include(":systemstate")
project(":systemstate").projectDir = file("../systemstate")
include(":designsystem")
project(":designsystem").projectDir = file("../designsystem")
