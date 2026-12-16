plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.android.library) apply false
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.kotlin.compose) apply false
}

subprojects {
    tasks.withType<Test>().configureEach {
        testLogging.exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}

// Everything a release must pass: tools/release.sh runs it before committing,
// and the release workflow runs it again on a clean machine.
tasks.register("releaseChecks") {
    dependsOn(subprojects.filter { it.buildFile.exists() }.map { "${it.path}:test" })
    dependsOn(
        ":app:lintFossRelease",
        ":app:lintPlayRelease",
        ":core:discovery:lintDebug",
        ":core:audio:lintDebug",
        ":native:lintDebug",
        ":app:assembleFossRelease",
        ":app:bundlePlayRelease",
        ":app:checkPlayReleasePolicy",
    )
}
