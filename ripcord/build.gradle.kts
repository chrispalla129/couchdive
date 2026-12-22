plugins { id("com.android.application") }

// The phone app the TV app carries and hands out. It only connects to a TV, so it stays small.
android {
    namespace = "inc.fun.ripcord"
    compileSdk = 37
    dependenciesInfo { includeInApk = false }
    defaultConfig {
        applicationId = "io.github.chrispalla129.ripcord"
        minSdk = 30
        targetSdk = 37
        // 1.2.3 becomes 10203.
        versionName = providers.gradleProperty("appVersion").get()
        versionCode = versionName!!.split(".").fold(0) { code, part -> code * 100 + part.toInt() }
    }
    sourceSets.named("main") { kotlin.directories.add("../kernel/phone/src") }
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
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
            // Phones refuse an unsigned app, so without a release key this uses the debug one.
            signingConfig = signingConfigs.getByName(if (releaseStore != null) "release" else "debug")
        }
    }
}

dependencies {
    implementation("com.google.zxing:core:3.5.3")
    testImplementation("junit:junit:4.13.2")
}
