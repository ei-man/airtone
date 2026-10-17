plugins {
    alias(libs.plugins.kotlin.jvm)
}

// Pure JVM, so it is unit-testable without a device.
//
// Both compilers target 17 explicitly, not via jvmToolchain(17): no JDK 17 is
// installed, and Android can't dex newer bytecode.
java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    implementation(libs.kotlinx.coroutines.core)
    testImplementation(libs.junit)
}
