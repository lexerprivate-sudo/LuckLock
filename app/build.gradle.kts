import java.util.Properties

plugins {
    id("com.android.application")
}

// Release signing: read keystore.properties (gitignored, present locally and
// written by CI from GitHub Secrets). Without it, assembleRelease produces
// an UNSIGNED apk — the GitHub Actions release workflow always provides it,
// so published updates always share ONE stable signing key (Android refuses
// in-place updates signed with a different key).
val keystorePropsFile = rootProject.file("keystore.properties")
val keystoreProps = Properties().apply {
    if (keystorePropsFile.exists()) {
        keystorePropsFile.inputStream().use { load(it) }
    }
}
val hasReleaseSigning = keystorePropsFile.exists()

android {
    namespace = "com.luck.applock"
    compileSdk = 35

    signingConfigs {
        create("release") {
            if (hasReleaseSigning) {
                storeFile = file(keystoreProps.getProperty("storeFile"))
                storePassword = keystoreProps.getProperty("storePassword")
                keyAlias = keystoreProps.getProperty("keyAlias")
                keyPassword = keystoreProps.getProperty("keyPassword")
            }
        }
    }

    defaultConfig {
        applicationId = "com.luck.applock"
        minSdk = 26
        targetSdk = 32
        versionCode = 14
        versionName = "1.0.13"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            if (hasReleaseSigning) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    lint {
        // Sideloaded app, not distributed on Google Play. targetSdk 32 keeps
        // the Android 12 exact-alarm behavior. Boot recovery does not depend
        // on BOOT_COMPLETED delivery: the app is directBootAware and the
        // receiver handles LOCKED_BOOT_COMPLETED.
        disable += "ExpiredTargetSdkVersion"
    }
}

// Framework-only app: no AndroidX / third-party dependencies on purpose,
// so the project builds with just the Android Gradle Plugin.
dependencies {
}
