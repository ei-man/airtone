plugins {
    alias(libs.plugins.kotlin.jvm)
}

// Pure JVM: domain types only, no Android dependencies. This keeps the
// protocol-level logic unit-testable on the JVM without a device.
//
// Both compilers are pinned to 17 explicitly rather than via jvmToolchain(17):
// no JDK 17 is installed (the build runs on Studio's JBR 25), and Android
// cannot dex bytecode newer than 17. Setting only the Java side would leave
// Kotlin on the daemon's JDK and fail Gradle's JVM-target validation.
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
