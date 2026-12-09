plugins {
    id("com.android.application") version "8.10.1"
    id("org.jetbrains.kotlin.android") version "2.2.10"
    id("org.jetbrains.kotlin.plugin.compose") version "2.2.10"
}

val archive = providers.environmentVariable("PEERUNLOCK_MOBILE_ARCHIVE")
    .map { file(it) }.orElse(layout.projectDirectory.file("vendor/peerunlock-mobile-android.tar.gz").asFile)
val nativeInput = layout.buildDirectory.dir("peerunlock-mobile")

val unpackMobile by tasks.registering(Sync::class) {
    inputs.file(archive)
    from(tarTree(resources.gzip(archive.get()))) {
        include("kotlin/**", "jniLibs/**")
    }
    from(tarTree(resources.gzip(archive.get()))) {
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
        minSdk = 28
        targetSdk = 35
        versionCode = 1
        versionName = "0.1-dev"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        ndk { abiFilters += listOf("arm64-v8a", "x86_64") }
    }
    if (providers.gradleProperty("unsignedDebug").isPresent) {
        buildTypes.getByName("debug").signingConfig = null
    }
    sourceSets.getByName("main") {
        java.srcDir(nativeInput.map { it.dir("kotlin") })
        jniLibs.srcDir(nativeInput.map { it.dir("jniLibs") })
        assets.srcDir(nativeInput.map { it.dir("assets") })
    }
    buildFeatures { compose = true }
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
