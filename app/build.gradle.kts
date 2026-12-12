import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

// Release signing is read from keystore.properties (git-ignored). See README "Signed release builds".
val keystoreProps = rootProject.file("keystore.properties").takeIf { it.exists() }?.let { f ->
    Properties().apply { f.inputStream().use { load(it) } }
}

android {
    namespace = "com.mysecurepass"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.mysecurepass"
        minSdk = 26 // Android 8.0: Autofill framework, modern Keystore
        targetSdk = 35
        versionCode = 300
        versionName = "3.0.0"
        resourceConfigurations += listOf("en")
    }

    signingConfigs {
        if (keystoreProps != null) create("release") {
            storeFile = file(keystoreProps.getProperty("storeFile"))
            storePassword = keystoreProps.getProperty("storePassword")
            keyAlias = keystoreProps.getProperty("keyAlias")
            keyPassword = keystoreProps.getProperty("keyPassword")
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            if (keystoreProps != null) signingConfig = signingConfigs.getByName("release")
        }
        debug {
            applicationIdSuffix = ".debug"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    buildFeatures {
        compose = true
        buildConfig = false
    }
    packaging {
        resources.excludes += listOf("/META-INF/{AL2.0,LGPL2.1}", "DebugProbesKt.bin", "kotlin-tooling-metadata.json")
    }
    lint {
        // False positive under Kotlin 2: every flagged produceState does assign `value` in its lambda.
        disable += "ProduceStateDoesNotAssignValue"
    }
    dependenciesInfo {
        // No dependency metadata blob in the APK (privacy; F-Droid friendly).
        includeInApk = false
        includeInBundle = false
    }
}

// Releases are always signed: fail before compiling rather than leave an unsigned APK behind.
tasks.matching { it.name == "preReleaseBuild" }.configureEach {
    doFirst {
        if (keystoreProps == null) {
            throw GradleException("Release builds must be signed. Create keystore.properties in the project root (see README, \"Signed release builds\").")
        }
    }
}

// Publishes the signed release APK at the repository root under a stable, versionless name, so the
// download link (README, portfolio) never changes between versions: ./gradlew exportReleaseApk
tasks.register("exportReleaseApk") {
    group = "distribution"
    description = "Builds the signed release APK and copies it to <root>/MySecurePass.apk"
    dependsOn("assembleRelease")
    val apk = layout.buildDirectory.file("outputs/apk/release/app-release.apk")
    val target = rootProject.file("MySecurePass.apk")
    doLast {
        apk.get().asFile.copyTo(target, overwrite = true)
        println("Signed APK: $target")
    }
}

dependencies {
    implementation(project(":core"))

    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.lifecycle.process)
    implementation(libs.androidx.navigation.compose)
    implementation(libs.androidx.biometric)
    implementation(libs.androidx.profileinstaller)
    implementation(libs.androidx.splashscreen)
    implementation(libs.androidx.credentials) // Credential Manager provider: passkeys + passwords (Android 14+)
    implementation(libs.androidx.autofill) // Inline (keyboard) autofill suggestions (Android 11+)

    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.foundation)
    implementation(libs.compose.material3)
    implementation(libs.compose.material.icons.extended)
    implementation(libs.compose.ui.tooling.preview)
    debugImplementation(libs.compose.ui.tooling)

    implementation(libs.zxcvbn)
    implementation(libs.argon2kt)
    implementation(libs.zxing.core)

    testImplementation(libs.junit)
}
