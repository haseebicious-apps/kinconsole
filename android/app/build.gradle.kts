plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

android {
    namespace = "io.github.haseebicious.kinconsole"
    compileSdk = 36
    buildToolsVersion = "35.0.0"

    defaultConfig {
        minSdk = 30
        targetSdk = 35
        versionCode = 1
        versionName = "1.0.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        vectorDrawables {
            useSupportLibrary = true
        }
    }

    flavorDimensions += "role"
    productFlavors {
        create("parent") {
            dimension = "role"
            applicationId = "io.github.haseebicious.kinconsole.parent"
            manifestPlaceholders["appRole"] = "parent"
            buildConfigField("String", "APP_ROLE", "\"parent\"")
        }
        create("agent") {
            dimension = "role"
            applicationId = "io.github.haseebicious.kinconsole.agent"
            manifestPlaceholders["appRole"] = "agent"
            buildConfigField("String", "APP_ROLE", "\"agent\"")
        }
    }

    signingConfigs {
        create("release") {
            val keystorePath = System.getenv("KEYSTORE_PATH")
            if (!keystorePath.isNullOrBlank()) {
                storeFile = file(keystorePath)
                storePassword = System.getenv("KEYSTORE_PASSWORD")
                keyAlias = System.getenv("KEY_ALIAS")
                keyPassword = System.getenv("KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        debug {
            isMinifyEnabled = false
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            if (!System.getenv("KEYSTORE_PATH").isNullOrBlank()) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }

    // Required when using org.lsposed.hiddenapibypass and clean reproducible APKs
    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }

    buildFeatures {
        compose = true
        buildConfig = true
        aidl = true
    }

    packaging {
        resources {
            excludes += setOf(
                "/META-INF/{AL2.0,LGPL2.1}",
                "META-INF/INDEX.LIST",
                "META-INF/io.netty.versions.properties",
                "META-INF/DEPENDENCIES",
                "META-INF/versions/9/OSGI-INF/MANIFEST.MF",
            )
        }
    }

    lint {
        abortOnError = false
        checkReleaseBuilds = false
    }
}

kotlin {
    jvmToolchain(21)
}

dependencies {
    implementation(project(":core-protocol"))

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.datastore.preferences)

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons.extended)

    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)

    implementation(libs.webrtc.android)
    implementation(libs.okhttp)

    // Parent-only dependencies (embedded Hotspot Direct TLS WS server + QR renderer)
    "parentImplementation"(libs.netty.handler)
    "parentImplementation"(libs.netty.codec.http)
    "parentImplementation"(libs.zxing.core)

    // Agent-only dependencies (Shizuku UserService + HiddenApiBypass + WorkManager + CameraX/ZXing QR scanner)
    "agentImplementation"(libs.shizuku.api)
    "agentImplementation"(libs.shizuku.provider)
    "agentImplementation"(libs.hiddenapibypass)
    "agentImplementation"(libs.androidx.work.runtime.ktx)
    "agentImplementation"(libs.zxing.core)
    "agentImplementation"(libs.camerax.core)
    "agentImplementation"(libs.camerax.camera2)
    "agentImplementation"(libs.camerax.lifecycle)
    "agentImplementation"(libs.camerax.view)

    testImplementation(libs.junit)
}
