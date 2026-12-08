plugins {
    alias(libs.plugins.android.library)
}

android {
    namespace = "com.airtone.protocol"
    compileSdk = libs.versions.compileSdk.get().toInt()

    defaultConfig {
        minSdk = libs.versions.minSdk.get().toInt()
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    // The fake receiver, shared with `:app`'s tests of the speaker group.
    sourceSets.getByName("test").kotlin.srcDir("src/testShared/kotlin")
}

dependencies {
    api(project(":core:model"))
    implementation(project(":native"))

    testImplementation(libs.junit)
}
