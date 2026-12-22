plugins { id("com.android.application") }

/** Puts the Ripcord phone app inside this one, so the TV can hand it out. */
abstract class BundleRipcord : DefaultTask() {
    @get:InputFile abstract val apk: RegularFileProperty
    @get:OutputDirectory abstract val assets: DirectoryProperty
    @TaskAction fun copy() { apk.get().asFile.copyTo(assets.file("ripcord.apk").get().asFile, overwrite = true) }
}
androidComponents.onVariants { variant ->
    val bundle = tasks.register<BundleRipcord>("bundle${variant.name.replaceFirstChar(Char::uppercase)}Ripcord") {
        dependsOn(":ripcord:assembleRelease")
        apk.set(rootProject.layout.projectDirectory.file("ripcord/build/outputs/apk/release/ripcord-release.apk"))
    }
    variant.sources.assets?.addGeneratedSourceDirectory(bundle, BundleRipcord::assets)
}

android {
    namespace = "inc.fun.joyride"
    compileSdk = 37
    // F-Droid requires the APK signature block to omit Play dependency metadata.
    dependenciesInfo { includeInApk = false }
    // Package native libraries unchanged so builds match with or without the NDK.
    packaging.jniLibs.keepDebugSymbols += "**/*.so"
    defaultConfig {
        applicationId = "inc.fun.joyride"
        minSdk = 30
        targetSdk = 37
        versionCode = 31
        versionName = "0.2.0"
        // -Pemulator=x86 also runs on Android TV emulators.
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a") + listOfNotNull(providers.gradleProperty("emulator").orNull) }
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    sourceSets.named("main") {
        java.directories.add("../kernel/service/src")
        kotlin.directories.add("../kernel/service/src")
        kotlin.directories.add("../kernel/phone/src")
        assets.directories.add("../kernel/runtime")
    }
    androidResources.noCompress += "apk" // Its size must be known before it's sent.
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    val releaseStore = providers.environmentVariable("SKYDROID_STORE").orNull
    if (releaseStore != null) {
        signingConfigs.create("prototype") {
            storeFile = file(releaseStore)
            storePassword = providers.environmentVariable("SKYDROID_PASSWORD").get()
            keyAlias = "skydroid"
            keyPassword = storePassword
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            if (releaseStore != null) signingConfig = signingConfigs.getByName("prototype")
        }
        debug { applicationIdSuffix = ".debug" }
        // Optimized like release, but installs over the debug app (same ID and key) and keeps its sign-in.
        create("tv") {
            initWith(getByName("release"))
            applicationIdSuffix = ".debug"
            signingConfig = signingConfigs.getByName("debug")
        }
    }
}

dependencies {
    implementation("androidx.activity:activity:1.13.0")
    implementation("androidx.browser:browser:1.10.0")
    implementation("io.github.dokar3:quickjs-kt-android:1.0.3")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    implementation("com.google.zxing:core:3.5.3")
    implementation("io.github.webrtc-sdk:android:150.7871.10")
    androidTestImplementation("androidx.test:runner:1.7.0")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20250517")
}
