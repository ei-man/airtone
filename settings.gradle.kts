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

// Modules are added as each milestone introduces them; see AGENTS.md.
include(":app")
include(":native")
include(":core:model")
include(":core:discovery")
include(":core:dlna")
include(":core:protocol")
include(":core:audio")
