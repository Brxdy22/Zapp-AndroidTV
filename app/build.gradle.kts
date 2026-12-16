import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.brxdy22.zapp"
    compileSdk = 36
    buildToolsVersion = "36.0.0"
    defaultConfig {
        applicationId = "com.brxdy22.zapp"
        minSdk = 24
        targetSdk = 34
        versionCode = 34
        versionName = "1.2"
        val url = (project.findProperty("zappUrl") as String?) ?: "http://zapp.example.invalid"
        buildConfigField("String", "ZAPP_URL", "\"$url\"")
        // Opt-in "update available" notice (off by default): GitHub owner/repo whose latest release is checked
        buildConfigField("String", "UPDATE_REPO", "\"Brxdy22/Zapp-AndroidTV\"")
    }
    // Release key lives OUTSIDE the repo. Point ZAPP_KEYSTORE_PROPS (env) or -PzappKeystoreProps
    // at a keystore.properties with storeFile (relative to that file), storePassword, keyAlias, keyPassword.
    val signProps = Properties().apply {
        val path = System.getenv("ZAPP_KEYSTORE_PROPS") ?: (project.findProperty("zappKeystoreProps") as String?)
        val f = path?.let { File(it) }
        if (f != null && f.isFile) f.inputStream().use { load(it) }
        if (f != null) setProperty("_dir", f.absoluteFile.parent)
    }
    val hasReleaseKey = listOf("storeFile", "storePassword", "keyAlias", "keyPassword").all { !signProps.getProperty(it).isNullOrBlank() }
    signingConfigs {
        if (hasReleaseKey) create("release") {
            storeFile = File(signProps.getProperty("storeFile")).let { if (it.isAbsolute) it else File(signProps.getProperty("_dir"), it.path) }
            storePassword = signProps.getProperty("storePassword")
            keyAlias = signProps.getProperty("keyAlias")
            keyPassword = signProps.getProperty("keyPassword")
            // minSdk 24 (Fire OS 6 = API 25) verifies v2; v3 for API 28+. No v1 (JAR) signing.
            enableV1Signing = false
            enableV2Signing = true
            enableV3Signing = true
        }
    }
    buildFeatures { buildConfig = true }
    buildTypes {
        release {
            // R8 off: no way to measure cold start without installing on a TV.
            isMinifyEnabled = false
            if (hasReleaseKey) signingConfig = signingConfigs.getByName("release")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    implementation("androidx.security:security-crypto:1.1.0-alpha06")
    implementation("com.google.zxing:core:3.5.3")
    implementation("androidx.tvprovider:tvprovider:1.0.0")
    implementation("androidx.work:work-runtime:2.9.1")
    // Native player (Apache-2.0). Only these four; no session/cast/ffmpeg/IMA.
    val media3 = "1.11.1"
    implementation("androidx.media3:media3-exoplayer:$media3")
    implementation("androidx.media3:media3-exoplayer-hls:$media3")
    implementation("androidx.media3:media3-ui:$media3")
    implementation("androidx.media3:media3-common:$media3")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303") // real org.json for NpCore tests (android.jar has stubs)
}

// Release builds must be signed with the external release key: fail early and clearly when it is missing.
gradle.taskGraph.whenReady {
    val wantsRelease = allTasks.any { it.project == project && it.name.matches(Regex("(assemble|package|bundle|install)Release")) }
    if (wantsRelease && android.signingConfigs.findByName("release") == null) {
        throw GradleException("Release signing key not found. Set ZAPP_KEYSTORE_PROPS (or -PzappKeystoreProps) to a keystore.properties " +
            "outside the repo with storeFile, storePassword, keyAlias, keyPassword. Debug builds (assembleDebug) need no key.")
    }
}
