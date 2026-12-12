plugins {
    alias(libs.plugins.android.application)
}

android {
    namespace = "com.airtone.music"
    compileSdk = libs.versions.compileSdk.get().toInt()
    defaultConfig {
        minSdk = libs.versions.minSdk.get().toInt()
        targetSdk = libs.versions.targetSdk.get().toInt()
    }
    // Separate UIDs so Android's per-app capture can distinguish the two tones.
    flavorDimensions += "pitch"
    productFlavors {
        for (pitch in listOf("low", "high")) {
            create(pitch) {
                dimension = "pitch"
                applicationIdSuffix = ".$pitch"
                manifestPlaceholders["title"] = "A Test $pitch"
            }
        }
    }
}
