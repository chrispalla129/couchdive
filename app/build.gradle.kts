plugins { id("com.android.application") }

/** Puts the Ripcord phone app inside this one, so the TV can hand it out. */
abstract class BundleRipcord : DefaultTask() {
    @get:InputFile abstract val apk: RegularFileProperty
    @get:OutputDirectory abstract val assets: DirectoryProperty
    @TaskAction fun copy() { apk.get().asFile.copyTo(assets.file("ripcord.apk").get().asFile, overwrite = true) }
}

val abis = listOf("arm64-v8a", "armeabi-v7a")
val splitAbis = providers.gradleProperty("splitAbis").isPresent // Also builds one smaller APK per processor type.

androidComponents.onVariants { variant ->
    // Development builds keep Joyride's old ID, so they install over earlier ones without losing the sign-in.
    if (variant.buildType != "release") variant.applicationId.set("inc.fun.joyride.debug")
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
    if (splitAbis) packaging.jniLibs.excludes += "lib/x86*/**" // The universal APK would include them.
    defaultConfig {
        applicationId = "io.github.chrispalla129.couchdive"
        minSdk = 30
        targetSdk = 37
        // 1.2.3 becomes 10203.
        versionName = providers.gradleProperty("appVersion").get()
        versionCode = versionName!!.split(".").fold(0) { code, part -> code * 100 + part.toInt() }
        // -Pemulator=x86 also runs on Android TV emulators.
        if (!splitAbis) ndk { abiFilters += abis + listOfNotNull(providers.gradleProperty("emulator").orNull) }
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    splits.abi {
        isEnable = splitAbis
        reset()
        include(*abis.toTypedArray())
        isUniversalApk = true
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
    val releaseStore = providers.environmentVariable("RELEASE_STORE").orNull
    if (releaseStore != null) {
        signingConfigs.create("release") {
            storeFile = file(releaseStore)
            storePassword = providers.environmentVariable("RELEASE_PASSWORD").get()
            keyAlias = "couchdive"
            keyPassword = storePassword
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            if (releaseStore != null) signingConfig = signingConfigs.getByName("release")
        }
        // Optimized like release, but installs over the debug app (same ID and key) and keeps its sign-in.
        create("tv") {
            initWith(getByName("release"))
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
