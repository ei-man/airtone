plugins {
    alias(libs.plugins.kotlin.jvm)
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
    sourceSets.test {
        kotlin.srcDir("src/testShared/kotlin")
    }
}

dependencies {
    api(project(":core:model"))
    testImplementation(libs.junit)
}

tasks.test {
    // An ordinary test run skips Docker. Never reuse that result for an interop run.
    inputs.property("shairport", providers.environmentVariable("AIRTONE_SHAIRPORT").isPresent)
}
