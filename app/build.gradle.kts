// AGP 9 provides Kotlin support built in; applying org.jetbrains.kotlin.android
// on top of it is an error. The Compose compiler is still a separate plugin.
plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    // Renders the screens to PNGs on the JVM; see ScreenRenderTest. Only ever
    // used by hand while working on the UI — it adds no assertion to `test`.
    alias(libs.plugins.roborazzi)
}

android {
    namespace = "com.airtone"
    compileSdk = libs.versions.compileSdk.get().toInt()

    defaultConfig {
        applicationId = "com.airtone"
        minSdk = libs.versions.minSdk.get().toInt()
        targetSdk = libs.versions.targetSdk.get().toInt()
        versionCode = 1
        versionName = "0.1.0"

        ndk {
            abiFilters += listOf("arm64-v8a", "x86_64")
        }
    }

    /**
     * Two distributions that differ in one capability.
     *
     * `foss` ships an AccessibilityService that intercepts volume keys globally,
     * which is the only way to control the receiver while the app being captured
     * is in the foreground. Play policy restricts accessibility APIs to genuine
     * accessibility tools, so `play` must not contain that code at all — not
     * merely disable it. Keeping it in a flavour source set means the Play APK
     * has no accessibility service, no manifest entry, and nothing to explain.
     */
    flavorDimensions += "distribution"
    productFlavors {
        create("play") {
            dimension = "distribution"
        }
        create("foss") {
            dimension = "distribution"
            versionNameSuffix = "-foss"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
        debug {
            applicationIdSuffix = ".debug"
        }
    }

    buildFeatures {
        compose = true
        // Off by default since AGP 8; `foss` declares one interface, for the
        // Shizuku user service.
        aidl = true
    }

    testOptions {
        // Robolectric renders the real layout, so it needs the real resources.
        unitTests.isIncludeAndroidResources = true

        // Robolectric reaches into JDK internals to fake a FileDescriptor,
        // which the module system has refused since JDK 16: without these the
        // very first Android API call dies with "Failed to interact with raw
        // FileDescriptor internals; perhaps JRE has changed?", which names
        // neither the module nor the flag that fixes it.
        unitTests.all { test ->
            test.jvmArgs(
                "--add-exports=java.base/jdk.internal.access=ALL-UNNAMED",
                "--add-opens=java.base/java.io=ALL-UNNAMED",
                "--add-opens=java.base/java.lang=ALL-UNNAMED",
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

// jvmTarget is inherited from compileOptions.targetCompatibility above.

/**
 * Puts the repository's PRIVACY.md into the app as `R.raw.privacy_policy`, so
 * the policy Play links to and the one shown in Settings are the same file.
 */
abstract class CopyPrivacyPolicy : DefaultTask() {
    @get:InputFile
    abstract val policy: RegularFileProperty

    @get:OutputDirectory
    abstract val resources: DirectoryProperty

    @TaskAction
    fun copy() {
        val raw = resources.get().dir("raw").asFile.apply { mkdirs() }
        policy.get().asFile.copyTo(raw.resolve("privacy_policy.md"), overwrite = true)
    }
}

val copyPrivacyPolicy = tasks.register<CopyPrivacyPolicy>("copyPrivacyPolicy") {
    policy.set(rootProject.layout.projectDirectory.file("PRIVACY.md"))
}

androidComponents {
    onVariants { variant ->
        variant.sources.res?.addGeneratedSourceDirectory(copyPrivacyPolicy, CopyPrivacyPolicy::resources)
    }
}

dependencies {
    implementation(project(":native"))
    implementation(project(":core:model"))
    implementation(project(":core:discovery"))
    implementation(project(":core:dlna"))
    implementation(project(":core:audio"))

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.datastore.preferences)
    implementation(libs.kotlinx.coroutines.android)

    // foss only, for the same reason the accessibility service is: Play policy
    // reads setting the capture app op as circumventing the permission framework.
    "fossImplementation"(libs.shizuku.api)
    "fossImplementation"(libs.shizuku.provider)

    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.ui.graphics)
    implementation(libs.compose.material3)
    // Not transitive from material3; Icons.* resolve from here.
    implementation(libs.compose.material.icons.core)
    implementation(libs.compose.ui.tooling.preview)
    debugImplementation(libs.compose.ui.tooling)

    testImplementation(libs.junit)

    // The UI render loop: Robolectric draws the screen on the JVM and Roborazzi
    // writes it out as a PNG, so a layout change can be looked at in a second
    // or two instead of a build, an install and a screenshot. See
    // ScreenRenderTest.
    testImplementation(platform(libs.compose.bom))
    testImplementation(libs.robolectric)
    testImplementation(libs.roborazzi)
    testImplementation(libs.roborazzi.compose)
    testImplementation(libs.compose.ui.test.junit4)
    testImplementation(libs.androidx.test.junit)
    // Supplies the ComponentActivity the Compose test rule hosts its content
    // in. debug-only because that is the manifest the unit tests are built
    // against, and it must not reach a release APK.
    debugImplementation(libs.compose.ui.test.manifest)
}
