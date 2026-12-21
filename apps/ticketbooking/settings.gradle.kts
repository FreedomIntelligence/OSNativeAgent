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

rootProject.name = "TicketBooking"
include(":app")
include(":systemstate")
project(":systemstate").projectDir = file("../systemstate")
include(":dynamicworld")
project(":dynamicworld").projectDir = file("../dynamicworld")
include(":designsystem")
project(":designsystem").projectDir = file("../designsystem")
include(":paymentprotocol")
project(":paymentprotocol").projectDir = file("../paymentprotocol")

include(":pricealerts")
project(":pricealerts").projectDir = file("../pricealerts")
