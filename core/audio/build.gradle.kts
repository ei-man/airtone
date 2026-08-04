plugins {
    alias(libs.plugins.android.library)
}

android {
    namespace = "com.airtone.audio"
    compileSdk = libs.versions.compileSdk.get().toInt()

    defaultConfig {
        minSdk = libs.versions.minSdk.get().toInt()
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    api(project(":core:protocol"))
    implementation(project(":native"))
    implementation(libs.kotlinx.coroutines.android)

    testImplementation(libs.junit)
}
