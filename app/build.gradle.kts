plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val yonuxKeystore = rootProject.file("secrets/yonux-release.jks")

android {
    namespace = "io.yonuxos"
    compileSdk = 35
    ndkVersion = "28.0.13004108"

    defaultConfig {
        applicationId = "io.yonuxos"
        minSdk = 26
        targetSdk = 28
        versionCode = 4
        versionName = "0.2.2"

        ndk {
            abiFilters += listOf("arm64-v8a")
        }

        externalNativeBuild {
            cmake {
                arguments += listOf("-DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON")
                cFlags += listOf("-O3")
                cppFlags += listOf("-O3", "-std=c++17")
            }
        }

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    flavorDimensions += "executionModel"
    productFlavors {
        create("sideloadApi28") {
            dimension = "executionModel"
            targetSdk = 28
            isDefault = true
            buildConfigField("String", "EXECUTION_MODEL", "\"sideloadApi28\"")
        }
        create("modernApi35") {
            dimension = "executionModel"
            targetSdk = 35
            buildConfigField("String", "EXECUTION_MODEL", "\"modernApi35\"")
        }
    }

    signingConfigs {
        create("yonuxRelease") {
            if (yonuxKeystore.exists()) {
                storeFile = yonuxKeystore
                storePassword = System.getenv("YONUX_STORE_PASSWORD") ?: "yonuxdevpass"
                keyAlias = "yonux"
                keyPassword = System.getenv("YONUX_KEY_PASSWORD") ?: "yonuxdevpass"
            }
        }
    }

    buildTypes {
        getByName("debug") {
            isMinifyEnabled = false
        }
        getByName("release") {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            if (yonuxKeystore.exists()) {
                signingConfig = signingConfigs.getByName("yonuxRelease")
            }
        }
    }

    buildFeatures {
        aidl = true
        buildConfig = true
    }

    lint {
        // Intentional for sideloadApi28 (SELinux untrusted_app_27 direct execve() without PRoot).
        disable += "ExpiredTargetSdkVersion"
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    packaging {
        jniLibs {
            // Required so native libraries/loaders remain executable from filesystem.
            useLegacyPackaging = true
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

dependencies {
    implementation(project(":terminal-view"))
    implementation(project(":lorie"))
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.activity:activity-ktx:1.9.1")
    implementation("com.google.android.material:material:1.12.0")
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
