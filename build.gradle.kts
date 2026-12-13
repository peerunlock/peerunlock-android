import java.security.MessageDigest

plugins {
    id("com.android.application") version "8.10.1"
    id("org.jetbrains.kotlin.android") version "2.2.10"
    id("org.jetbrains.kotlin.plugin.compose") version "2.2.10"
}

val releaseVersion = providers.fileContents(layout.projectDirectory.file("VERSION")).asText.get().removeSuffix("\n")
val releaseCode = providers.fileContents(layout.projectDirectory.file("VERSION_CODE")).asText.get().removeSuffix("\n")
require(Regex("""[0-9]+\.[0-9]+\.[0-9]+""").matches(releaseVersion)) { "Expected VERSION in X.Y.Z form" }
require(Regex("[1-9][0-9]*").matches(releaseCode) && (releaseCode.toLongOrNull() ?: 0L) in 1L..2100000000L) {
    "Expected VERSION_CODE in the Android release range"
}

val mobileSha256 = "45537d744b3c2d883bfc4c9ad142211af8f76a1e624a48e8f93ea8ed2d8398fb"
val nativeInput = layout.buildDirectory.dir("peerunlock-mobile")
val mobileArchive by configurations.creating {
    isCanBeConsumed = false
    isCanBeResolved = true
    isTransitive = false
}

val unpackMobile by tasks.registering(Sync::class) {
    val contents = mobileArchive.elements.map { archive ->
        val file = archive.single().asFile
        val digest = MessageDigest.getInstance("SHA-256").digest(file.readBytes())
        check(digest.joinToString("") { "%02x".format(it) } == mobileSha256) { "Invalid PeerUnlock mobile archive digest" }
        tarTree(resources.gzip(file))
    }
    from(contents) {
        include("kotlin/**", "jniLibs/**")
    }
    from(contents) {
        include("LICENSES.txt", "licenses/**")
        into("assets/peerunlock-mobile")
    }
    into(nativeInput)
}

android {
    namespace = "org.peerunlock.android"
    compileSdk = 35
    buildToolsVersion = "35.0.0"
    defaultConfig {
        applicationId = "org.peerunlock.android"
        minSdk = 30
        targetSdk = 35
        versionCode = releaseCode.toInt()
        versionName = releaseVersion
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        ndk { abiFilters += listOf("arm64-v8a", "x86_64") }
    }
    buildTypes.getByName("debug").signingConfig = null
    buildTypes.getByName("release") {
        isDebuggable = false
        vcsInfo { include = false } // The workflow records the tagged commit alongside the APK.
        signingConfig = null
    }
    sourceSets.getByName("main") {
        java.srcDir(nativeInput.map { it.dir("kotlin") })
        jniLibs.srcDir(nativeInput.map { it.dir("jniLibs") })
        assets.srcDir(nativeInput.map { it.dir("assets") })
    }
    buildFeatures { compose = true }
    // AGP encrypts its dependency report with per-build randomness.
    dependenciesInfo { includeInApk = false }
    packaging.jniLibs {
        useLegacyPackaging = true
        keepDebugSymbols += "**/*.so"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
kotlin { jvmToolchain(17) }
tasks.named("preBuild") { dependsOn(unpackMobile) }

dependencies {
    mobileArchive("org.peerunlock:peerunlock-mobile:0.1.3@tar.gz")
    implementation(platform("androidx.compose:compose-bom:2025.05.01"))
    implementation("androidx.compose.material3:material3")
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.lifecycle:lifecycle-viewmodel-ktx:2.8.7")
    implementation("net.java.dev.jna:jna:5.17.0@aar")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    testImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test:runner:1.6.2")
}
