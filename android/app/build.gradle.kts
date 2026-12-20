import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    val keystoreProps = Properties()
    val localKeystorePropsFile = rootProject.file("keystore.properties")
    val homeKeystorePropsFile = file("${System.getProperty("user.home")}/.p2pbeam/keystore/keystore.properties")
    when {
        localKeystorePropsFile.isFile -> localKeystorePropsFile.inputStream().use { keystoreProps.load(it) }
        homeKeystorePropsFile.isFile -> homeKeystorePropsFile.inputStream().use { keystoreProps.load(it) }
    }
    val releaseStorePath = System.getenv("P2PBEAM_KEYSTORE_FILE")?.takeIf { it.isNotBlank() }
        ?: keystoreProps.getProperty("storeFile")?.takeIf { it.isNotBlank() }
    val releaseStorePassword = System.getenv("P2PBEAM_KEYSTORE_PASSWORD")?.takeIf { it.isNotBlank() }
        ?: keystoreProps.getProperty("storePassword")?.takeIf { it.isNotBlank() }
    val releaseKeyAlias = System.getenv("P2PBEAM_KEY_ALIAS")?.takeIf { it.isNotBlank() }
        ?: keystoreProps.getProperty("keyAlias")?.takeIf { it.isNotBlank() }
    val releaseKeyPassword = System.getenv("P2PBEAM_KEY_PASSWORD")?.takeIf { it.isNotBlank() }
        ?: keystoreProps.getProperty("keyPassword")?.takeIf { it.isNotBlank() }
    val hasReleaseKeystore = !releaseStorePath.isNullOrBlank() &&
        file(releaseStorePath).isFile &&
        !releaseStorePassword.isNullOrBlank() &&
        !releaseKeyAlias.isNullOrBlank() &&
        !releaseKeyPassword.isNullOrBlank()

    namespace = "dev.p2pbeam.app"
    compileSdk = 36

    defaultConfig {
        applicationId = "dev.p2pbeam.app"
        minSdk = 26
        targetSdk = 36
        versionCode = 81
        versionName = "0.6.24-slim"
        resourceConfigurations += listOf("en", "th")

        ndk {
            abiFilters += listOf("arm64-v8a")
        }

        externalNativeBuild {
            cmake {
                arguments += listOf("-DANDROID_STL=c++_shared")
            }
        }
    }

    buildFeatures {
        buildConfig = true
    }

    flavorDimensions += "distribution"
    productFlavors {
        create("github") {
            dimension = "distribution"
            buildConfigField("Boolean", "ENABLE_IN_APP_UPDATER", "true")
        }
        create("play") {
            dimension = "distribution"
            buildConfigField("Boolean", "ENABLE_IN_APP_UPDATER", "false")
        }
    }

    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
        resources {
            excludes += listOf(
                "META-INF/*.kotlin_module",
                "META-INF/*.version",
                "META-INF/LICENSE*",
                "META-INF/NOTICE*",
                "DebugProbesKt.bin",
                "kotlin/**"
            )
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
        }
    }

    signingConfigs {
        if (hasReleaseKeystore) {
            create("release") {
                storeFile = file(releaseStorePath!!)
                storePassword = releaseStorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
                enableV1Signing = true
                enableV2Signing = true
                enableV3Signing = true
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            signingConfig = if (hasReleaseKeystore) {
                signingConfigs.getByName("release")
            } else {
                signingConfigs.getByName("debug")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencyLocking {
    lockFile.set(rootProject.file("gradle.lockfile"))
}

configurations.configureEach {
    if (name in setOf(
            "githubReleaseRuntimeClasspath",
            "githubReleaseCompileClasspath",
            "githubDebugRuntimeClasspath",
            "githubDebugCompileClasspath",
            "playReleaseRuntimeClasspath",
            "playReleaseCompileClasspath",
            "playDebugRuntimeClasspath",
            "playDebugCompileClasspath"
        )
    ) {
        resolutionStrategy.activateDependencyLocking()
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.biometric:biometric:1.1.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.camera:camera-core:1.3.4")
    implementation("androidx.camera:camera-camera2:1.3.4")
    implementation("androidx.camera:camera-lifecycle:1.3.4")
    implementation("androidx.camera:camera-view:1.3.4")
    implementation("com.google.zxing:core:3.5.3")
}
