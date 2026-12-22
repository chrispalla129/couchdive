plugins { id("com.android.application") }

// The phone app the TV app carries and hands out. It only connects to a TV, so it stays small.
android {
    namespace = "inc.fun.ripcord"
    compileSdk = 37
    dependenciesInfo { includeInApk = false }
    defaultConfig {
        applicationId = "inc.fun.ripcord"
        minSdk = 30
        targetSdk = 37
        versionCode = 1
        versionName = "0.1.0"
    }
    sourceSets.named("main") { kotlin.directories.add("../kernel/phone/src") }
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
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
            // Phones refuse an unsigned app, so without a release key this uses the debug one.
            signingConfig = signingConfigs.getByName(if (releaseStore != null) "prototype" else "debug")
        }
    }
}

dependencies {
    implementation("com.google.zxing:core:3.5.3")
    testImplementation("junit:junit:4.13.2")
}
