plugins {
    alias(libs.plugins.kotlin.jvm)
}

// Pure JVM like core:model: UPnP is plain HTTP, XML and UDP, and keeping it
// off Android means the parser, the SOAP client and the stream server are all
// tested with the JDK alone. Pinned to 17 for the same reason as core:model.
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
    api(project(":core:model"))
    testImplementation(libs.junit)
}
