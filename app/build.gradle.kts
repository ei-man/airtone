// AGP 9 provides Kotlin support built in; applying org.jetbrains.kotlin.android
// on top of it is an error. The Compose compiler is still a separate plugin.
import com.android.build.api.artifact.SingleArtifact
import java.util.zip.ZipFile

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    // Renders screens to PNGs on the JVM (ScreenRenderTest), by hand only.
    alias(libs.plugins.roborazzi)
}

val sideBySide = providers.gradleProperty("sideBySide").isPresent
val appVersion = providers.gradleProperty("appVersion").get()
val appCode = run {
    require(appVersion.matches(Regex("""[0-9]{1,6}\.[0-9]{1,2}\.[0-9]{1,2}"""))) {
        "Expected X.Y.Z with minor and patch in 0..99, got $appVersion"
    }
    val (major, minor, patch) = appVersion.split('.').map(String::toLong)
    val code = major * 10_000 + minor * 100 + patch
    require(code in 1..2_100_000_000L) { "Invalid Android version code $code for $appVersion" }
    code.toInt()
}

tasks.register("printVersionCode") {
    val code = appCode
    doLast { println(code) }
}

// Resolve once through Gradle's cache instead of fetching the SDK from Maven in each test JVM.
val robolectricSdk = configurations.create("robolectricSdk") { isCanBeConsumed = false }

android {
    namespace = "com.airtone"
    compileSdk = libs.versions.compileSdk.get().toInt()
    // Without it the release build looks for AGP's default NDK, and ships the native library unstripped if it's missing.
    ndkVersion = libs.versions.ndk.get()

    defaultConfig {
        applicationId = "com.airtone"
        manifestPlaceholders["appLabel"] = "@string/app_name"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        minSdk = libs.versions.minSdk.get().toInt()
        targetSdk = libs.versions.targetSdk.get().toInt()
        versionName = appVersion
        versionCode = appCode

        ndk {
            abiFilters += "arm64-v8a"
        }
    }

    /**
     * `foss` adds a volume-key AccessibilityService, which Play policy rules out:
     * `play` must not contain that code at all, so it lives in a flavour source set.
     */
    flavorDimensions += "distribution"
    productFlavors {
        create("play") {
            dimension = "distribution"
            // For x86 Chromebooks; a bundle gives each device only its own.
            ndk {
                abiFilters += "x86_64"
            }
        }
        create("foss") {
            dimension = "distribution"
            versionNameSuffix = "-foss"
            proguardFile("src/foss/proguard-rules.pro")
        }
    }

    // From the environment (CI secrets) or ~/.secrets/airtone/signing.env locally;
    // without it, release builds are unsigned and debug builds use the debug key.
    val localSigningEnv = providers.fileContents(
        layout.file(providers.systemProperty("user.home").map { File(it, ".secrets/airtone/signing.env") }),
    ).asText.orNull?.lineSequence()
        ?.map(String::trim)
        ?.filter { it.isNotEmpty() && !it.startsWith('#') && '=' in it }
        ?.associate { line ->
            val (k, v) = line.removePrefix("export ").split('=', limit = 2)
            k.trim() to v.trim().removeSurrounding("\"").removeSurrounding("'")
        }
        .orEmpty()
    val keystore = providers.environmentVariable("AIRTONE_KEYSTORE").orNull ?: localSigningEnv["AIRTONE_KEYSTORE"]
    val keystorePassword = providers.environmentVariable("AIRTONE_KEYSTORE_PASSWORD").orNull
        ?: localSigningEnv["AIRTONE_KEYSTORE_PASSWORD"]
    if (keystore != null && keystorePassword != null) {
        signingConfigs.create("release") {
            storeFile = file(keystore)
            storePassword = keystorePassword
            keyAlias = "airtone"
            keyPassword = keystorePassword
        }
    }

    buildTypes {
        release {
            signingConfig = signingConfigs.findByName("release")
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
        if (sideBySide) {
            for (type in listOf("fast", "optimized")) {
                create(type) {
                    initWith(getByName("release"))
                    matchingFallbacks += "release"
                    signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
                    isMinifyEnabled = type == "optimized"
                    isShrinkResources = isMinifyEnabled
                }
            }
        }
        debug {
            signingConfigs.findByName("release")?.let { signingConfig = it }
            // For the emulator.
            ndk {
                abiFilters += "x86_64"
            }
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

        unitTests.all { test ->
            val sdk = robolectricSdk.incoming.files
            test.inputs.files(sdk).withPathSensitivity(PathSensitivity.NAME_ONLY)
            test.doFirst { test.systemProperty("robolectric.dependency.dir", sdk.singleFile.parent) }

            // Robolectric fakes a FileDescriptor through JDK internals. Without this
            // the first Android call fails with "Failed to interact with raw
            // FileDescriptor internals; perhaps JRE has changed?".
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

    // `SpeakerGroupTest` plays to the same fake receiver as `RaopSessionTest`.
    sourceSets.getByName("test").kotlin.srcDir("../core/protocol/src/testShared/kotlin")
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

/**
 * Fails the build if Play's release bundle carries any `foss`-only code,
 * manifest declaration, resource string, or Sponsor link.
 */
abstract class CheckPlayReleasePolicy : DefaultTask() {
    @get:InputFile
    abstract val bundle: RegularFileProperty

    @TaskAction
    fun verify() {
        val hits = mutableListOf<String>()
        ZipFile(bundle.get().asFile).use { zip ->
            val entries = zip.entries()
            while (entries.hasMoreElements()) {
                val entry = entries.nextElement()
                val name = entry.name
                val checkable = (name.startsWith("base/dex/") ||
                    name.startsWith("base/manifest/") ||
                    name.startsWith("base/res/") ||
                    name == "base/resources.pb") &&
                    name != "base/res/raw/privacy_policy.md"
                if (!checkable) continue
                val text = zip.getInputStream(entry).use { it.readBytes().toString(Charsets.ISO_8859_1) }
                FORBIDDEN_PLAY_TOKENS.forEach { token ->
                    if (text.contains(token, ignoreCase = true)) {
                        hits += "$name matches '$token'"
                    }
                }
            }
        }
        if (hits.isNotEmpty()) {
            throw GradleException("Play bundle policy check failed:\n" + hits.joinToString("\n"))
        }
    }

    private companion object {
        // Avoid bare "accessibilityservice": Compose UI reads AccessibilityServiceInfo for TalkBack.
        val FORBIDDEN_PLAY_TOKENS = listOf(
            "Purchase simulator",
            "simulated_access",
            "project_media",
            "shizuku",
            "accessibilityservice;",
            "volumekeyaccessibility",
            "bind_accessibility_service",
            "github.com/sponsors",
        )
    }
}

val checkPlayReleasePolicy = tasks.register<CheckPlayReleasePolicy>("checkPlayReleasePolicy")

androidComponents {
    val simulatePurchases = providers.gradleProperty("simulatePurchases").isPresent
    onVariants(selector().withFlavor("distribution" to "foss")) { variant ->
        if (sideBySide && variant.buildType != "release") {
            variant.applicationId.set("com.airtone.foss")
            variant.manifestPlaceholders.put("appLabel", "AirTone Foss")
        }
    }
    onVariants(selector().withFlavor("distribution" to "play")) { variant ->
        val simulator = variant.buildType != "release" && (sideBySide || simulatePurchases)
        if (simulator) {
            variant.applicationId.set("com.airtone.simulator")
            variant.manifestPlaceholders.put("appLabel", "AirTone Play")
        }
        val backend = if (simulator) "simulator" else "googlePlay"
        variant.sources.kotlin?.addStaticSourceDirectory("src/$backend/kotlin")
    }
    onVariants { variant ->
        variant.sources.res?.addGeneratedSourceDirectory(copyPrivacyPolicy, CopyPrivacyPolicy::resources)
        if (variant.name == "playRelease") {
            checkPlayReleasePolicy.configure {
                bundle.set(variant.artifacts.get(SingleArtifact.BUNDLE))
            }
        }
    }
}

dependencies {
    "playImplementation"(libs.play.billing)
    androidTestImplementation(libs.junit)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.uiautomator)
    implementation(project(":native"))
    implementation(project(":core:model"))
    implementation(project(":core:discovery"))
    implementation(project(":core:dlna"))
    implementation(project(":core:audio"))
    implementation(project(":core:protocol"))

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.datastore.preferences)
    implementation(libs.kotlinx.coroutines.android)

    // foss only: Play policy reads setting the capture app op as circumventing permissions.
    "fossImplementation"(libs.shizuku.api)
    "fossImplementation"(libs.shizuku.provider)

    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.material3)
    // Not transitive from material3; Icons.* resolve from here.
    implementation(libs.compose.material.icons.core)
    debugImplementation(libs.compose.ui.tooling.preview)
    debugImplementation(libs.compose.ui.tooling)

    testImplementation(libs.junit)

    // Robolectric draws the screens on the JVM and Roborazzi writes PNGs; see ScreenRenderTest.
    testImplementation(platform(libs.compose.bom))
    testImplementation(libs.robolectric)
    robolectricSdk(libs.android.test.sdk)
    testImplementation(libs.roborazzi)
    testImplementation(libs.roborazzi.compose)
    testImplementation(libs.compose.ui.test.junit4)
    testImplementation(libs.androidx.test.junit)
    // The Compose test rule's activity; debug only, so it never reaches a release.
    debugImplementation(libs.compose.ui.test.manifest)
}
