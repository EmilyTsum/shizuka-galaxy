plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
}

android {
    namespace = "dev.shizuka.galaxy"
    compileSdk = 35

    defaultConfig {
        applicationId = "dev.shizuka.galaxy"
        minSdk = 29
        targetSdk = 35
        versionCode = 120
        versionName = "1.1.10"
    }

    signingConfigs {
        val keystorePath = System.getenv("SHIZUKA_KEYSTORE")?.takeIf { it.isNotBlank() }
        val keystoreFile = keystorePath?.let(::file)?.takeIf { it.isFile }
        if (keystoreFile != null) {
            create("release") {
                storeFile = keystoreFile
                storePassword = System.getenv("SHIZUKA_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("SHIZUKA_KEY_ALIAS")
                keyPassword = System.getenv("SHIZUKA_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            // The same APK is the app_process classpath for the root helper
            // and the CLI, so entry points must not be renamed or removed.
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            // Use persistent release signing when SHIZUKA_KEYSTORE is provided; otherwise fall back to debug.
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures {
        buildConfig = true
    }
    testOptions {
        unitTests.all {
            // Real-library checks run only when the stock file is supplied.
            it.environment("SHIZUKA_ROOT", rootDir.absolutePath)
            for (name in listOf(
                "SHIZUKA_STOCK_GSL",
                "SHIZUKA_STOCK_DIR",
                "SHIZUKA_STOCK_NVM",
                "SHIZUKA_QLEA_STOCK_DIR",
                "SHIZUKA_SOURCE_NVM",
                "SHIZUKA_BOARD_NVMS",
                "SHIZUKA_FOLD8_ROM_DIR",
                "SHIZUKA_APT_JSON",
            )) {
                providers.environmentVariable(name).orNull?.let { value -> it.environment(name, value) }
            }
            it.testLogging {
                events("failed", "skipped")
            }
        }
    }
    packaging {
        resources.excludes += "META-INF/DEPENDENCIES"
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

// OneUIProject replaces these AndroidX modules, as in its official template.
configurations.configureEach {
    exclude(group = "androidx.appcompat", module = "appcompat")
    exclude(group = "androidx.core", module = "core")
    exclude(group = "androidx.drawerlayout", module = "drawerlayout")
    exclude(group = "androidx.viewpager", module = "viewpager")
    exclude(group = "androidx.fragment", module = "fragment")
    exclude(group = "androidx.customview", module = "customview")
    exclude(group = "androidx.coordinatorlayout", module = "coordinatorlayout")
    exclude(group = "com.android.support", module = "support-compat")
}

dependencies {
    implementation(libs.oneui.design)
    implementation(libs.sesl.appcompat)
    implementation(libs.sesl.material)
    implementation(libs.sesl.recyclerview)
    implementation(libs.sesl.preference)
    // Bluetooth.apk patch on the device (dexlib2 + smali/baksmali, same version as apktool 3.0.3).
    // Only the ANTLR runtime is used; the ANTLR tool, StringTemplate and the CLI parser are not.
    implementation(libs.smali) {
        exclude(group = "org.antlr", module = "antlr")
        exclude(group = "org.antlr", module = "stringtemplate")
        exclude(group = "com.beust", module = "jcommander")
    }
    implementation(libs.smali.baksmali) {
        exclude(group = "com.beust", module = "jcommander")
    }
    // MiniDebugInfo (.gnu_debugdata, xz) symbols for locating QLEA hook sites in other libbluetooth_jni.so builds.
    implementation(libs.xz)
    testImplementation(libs.junit)
    // Real org.json for JVM tests (android.jar only has stubs).
    testImplementation(libs.orgjson)
}
