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

rootProject.name = "AirTone"

include(":app")
include(":native")
include(":core:model")
include(":core:discovery")
include(":core:dlna")
include(":core:protocol")
include(":core:audio")
include(":tools:e2e:music")
