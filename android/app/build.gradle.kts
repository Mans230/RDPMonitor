plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.plugin.serialization")
}

val releaseSigningNames = listOf(
    "ANDROID_KEYSTORE_PATH", "ANDROID_KEYSTORE_PASSWORD", "ANDROID_KEY_ALIAS", "ANDROID_KEY_PASSWORD"
)
val releaseSigning = releaseSigningNames.associateWith { name ->
    providers.gradleProperty(name).orElse(providers.environmentVariable(name)).orNull?.takeIf { it.isNotBlank() }
}

android {
    val googleOnly = providers.gradleProperty("googleOnly").orNull == "true"
    // Public Android app identifiers only. No Firebase admin key or services file in this project.
    val fcmAppId = providers.gradleProperty("fcmAppId").orNull.orEmpty()
    val fcmProjectId = providers.gradleProperty("fcmProjectId").orNull.orEmpty()
    val fcmApiKey = providers.gradleProperty("fcmApiKey").orNull.orEmpty()
    val push = googleOnly && listOf(fcmAppId, fcmProjectId, fcmApiKey).any { it.isNotBlank() }
    if (push) {
        require(fcmAppId.matches(Regex("1:[0-9]+:android:[a-f0-9]+")))
        require(fcmProjectId.matches(Regex("[a-z][a-z0-9-]{4,28}[a-z0-9]")))
        require(fcmApiKey.matches(Regex("A[A-Za-z0-9_-]{38}")))
    }
    if (googleOnly) {
        require(!providers.gradleProperty("googleWebClientId").orNull.isNullOrBlank())
        val googleAssets = rootProject.file("../relay/.local/google-assets")
        require(googleAssets.resolve("endpoint.json").isFile())
        sourceSets.getByName("debug").assets.srcDir(googleAssets)
        sourceSets.getByName("debug").manifest.srcFile("src/google/AndroidManifest.xml")
    }
    val direct = providers.gradleProperty("directPhone").orNull == "true"
    if (direct) {
        val assetsDir = rootProject.file("../relay/.local/direct-assets")
        require(assetsDir.resolve("direct.json").isFile())
        sourceSets.getByName("debug").assets.srcDir(assetsDir)
    }
    if (providers.gradleProperty("relayOrigin").orNull == "https://localhost:8788") {
        sourceSets.getByName("debug").res.srcDir(rootProject.file("../relay/.local/debug-res"))
    }
    namespace = "io.github.mans230.rdpmonitor"
    compileSdk = 36
    defaultConfig {
        buildConfigField("boolean", "GOOGLE_PUSH", "false")
        buildConfigField("boolean", "GOOGLE_MONITOR", "false")
        buildConfigField("boolean", "DIRECT_PHONE", "false")
        applicationId = "io.github.mans230.rdpmonitor"
        minSdk = 26
        val relay = providers.gradleProperty("relayOrigin").getOrElse("")
        require(relay.isEmpty() || relay.matches(Regex("https://[a-zA-Z0-9.-]+(:[0-9]{1,5})?")))
        buildConfigField("String", "RELAY_ORIGIN", "\"$relay\"")
        targetSdk = 36
        versionCode = providers.gradleProperty("versionCode").map { it.toInt() }.getOrElse(22)
        versionName = providers.gradleProperty("versionName").getOrElse("0.14.1")
        buildConfigField("String", "GOOGLE_WEB_CLIENT_ID", "\"" + providers.gradleProperty("googleWebClientId").getOrElse("").replace("\\", "\\\\").replace("\"", "\\\"") + "\"")
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    signingConfigs {
        create("release") {
            releaseSigning["ANDROID_KEYSTORE_PATH"]?.let { storeFile = rootProject.file(it) }
            storePassword = releaseSigning["ANDROID_KEYSTORE_PASSWORD"]
            keyAlias = releaseSigning["ANDROID_KEY_ALIAS"]
            keyPassword = releaseSigning["ANDROID_KEY_PASSWORD"]
        }
    }
    buildTypes {
        debug {
            applicationIdSuffix = ".dev"
            buildConfigField("boolean", "DIRECT_PHONE", direct.toString())
        }
        release {
            isMinifyEnabled = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.getByName("release")
        }
    }
    // Private Google builds must keep the registered .dev package and its OAuth signing identity.
    if (googleOnly) {
        buildTypes.create("personal") {
            initWith(buildTypes.getByName("release"))
            applicationIdSuffix = ".dev"
            signingConfig = signingConfigs.getByName("debug")
            isDebuggable = false
            isMinifyEnabled = true
            isShrinkResources = true
            matchingFallbacks += "release"
        }
        sourceSets.getByName("personal").apply {
            assets.srcDir(rootProject.file("../relay/.local/google-assets"))
            if (direct) assets.srcDir(rootProject.file("../relay/.local/direct-assets"))
            manifest.srcFile("src/google/AndroidManifest.xml")
        }
    }
    buildTypes.configureEach {
        if (name == "debug" || name == "personal") {
            buildConfigField("boolean", "GOOGLE_PUSH", push.toString())
            buildConfigField("boolean", "GOOGLE_MONITOR", googleOnly.toString())
            if (name == "personal") buildConfigField("boolean", "DIRECT_PHONE", direct.toString())
            manifestPlaceholders["googlePushEnabled"] = push.toString()
            if (push) {
                resValue("string", "google_app_id", fcmAppId)
                resValue("string", "gcm_defaultSenderId", fcmAppId.split(':')[1])
                resValue("string", "project_id", fcmProjectId)
                resValue("string", "google_api_key", fcmApiKey)
            }
        }
    }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    buildFeatures { compose = true; buildConfig = true }
    testOptions {
        unitTests.isReturnDefaultValues = true
        unitTests.isIncludeAndroidResources = true
        unitTests.all {
            it.maxHeapSize = "3g"
            // Shared Actions runners can hit Maven Central's rate limit on SDK checksums.
            val sdkRepo = if (providers.environmentVariable("GITHUB_ACTIONS").orNull == "true")
                "https://maven-central.storage-download.googleapis.com/maven2"
            else "https://repo.maven.apache.org/maven2"
            it.systemProperty("robolectric.dependency.repo.url", sdkRepo)
        }
    }
}

tasks.configureEach {
    if (name == "preReleaseBuild") {
        doFirst {
            val missing = releaseSigningNames.filter { releaseSigning[it] == null }
            check(missing.isEmpty()) {
                "Release signing requires these environment variables or Gradle properties: ${missing.joinToString()}"
            }
            check(rootProject.file(releaseSigning.getValue("ANDROID_KEYSTORE_PATH")!!).isFile) {
                "Release signing keystore does not exist: ANDROID_KEYSTORE_PATH"
            }
        }
    }
}

kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }
dependencies {
    val bom = platform("androidx.compose:compose-bom:2025.10.01")
    implementation(bom)
    implementation("com.airbnb.android:lottie-compose:6.7.1")
    implementation("androidx.core:core-ktx:1.17.0")
    implementation("androidx.work:work-runtime:2.10.5")
    implementation("androidx.activity:activity-compose:1.11.0")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.9.4")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.9.4")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.browser:browser:1.9.0")
    implementation("androidx.credentials:credentials:1.6.0")
    implementation("androidx.credentials:credentials-play-services-auth:1.6.0")
    implementation("com.google.android.libraries.identity.googleid:googleid:1.2.1")
    implementation("com.google.firebase:firebase-messaging:25.0.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-play-services:1.10.2")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.9.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("androidx.work:work-testing:2.10.5")
    testImplementation("org.robolectric:robolectric:4.18.1")
    testImplementation("androidx.compose.ui:ui-test-junit4")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
    debugImplementation("androidx.compose.ui:ui-tooling")
}
