rootProject.name = "xmusic-unified"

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
        gradlePluginPortal()
    }
}

include(":base")
include(":net")
include(":connect")
include(":audio")
include(":personalization")
include(":audiomood")
include(":offload")
include(":player")
include(":ui")
include(":ml")
include(":apps:desktop")
include(":apps:android")
