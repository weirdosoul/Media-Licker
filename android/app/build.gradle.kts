import java.util.Properties

plugins {
    id("com.android.application")
}

// Release builds use your own key when android/keystore.properties exists
// (storeFile, storePassword, keyAlias, keyPassword); otherwise the debug key.
val keystoreProps = Properties().apply {
    val f = rootProject.file("keystore.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}

android {
    namespace = "com.zidhuxd.medialicker"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.zidhuxd.medialicker"
        minSdk = 29
        targetSdk = 35
        versionCode = 7
        versionName = "1.3.0"
        ndk {
            // Python publishes Android builds for 64-bit only.
            abiFilters += (project.findProperty("abi") as String? ?: "arm64-v8a")
        }
    }

    signingConfigs {
        create("release") {
            if (keystoreProps.isNotEmpty()) {
                storeFile = rootProject.file(keystoreProps.getProperty("storeFile"))
                storePassword = keystoreProps.getProperty("storePassword")
                keyAlias = keystoreProps.getProperty("keyAlias")
                keyPassword = keystoreProps.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.getByName(if (keystoreProps.isNotEmpty()) "release" else "debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    packaging {
        // The bundled programs must exist as real files on disk so they can be executed.
        jniLibs.useLegacyPackaging = true
    }
}

val checkNative = tasks.register("checkNative") {
    val dir = layout.projectDirectory.dir("src/main/jniLibs").asFile
    doLast {
        if (dir.walk().none { it.name == "libffmpeg.so" }) {
            throw GradleException("Native binaries missing. Run android/native/build-native.sh first.")
        }
    }
}
tasks.named("preBuild") { dependsOn(checkNative) }
