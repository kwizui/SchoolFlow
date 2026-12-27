import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.ksp)
    alias(libs.plugins.hilt)
    alias(libs.plugins.room)
}

val localAiKeys = Properties().apply {
    val f = rootProject.file("local_ai_keys.properties")
    if (f.isFile) f.inputStream().use { load(it) }
}
fun debugAiKey(name: String): String =
    (localAiKeys.getProperty(name) ?: System.getenv(name) ?: "")
        .trim()
        .replace("\\", "\\\\")
        .replace("\"", "\\\"")

android {
    namespace = "app.schoolflow"
    compileSdk = 37
    buildToolsVersion = "37.0.0"

    defaultConfig {
        applicationId = "app.schoolflow"
        minSdk = 28
        targetSdk = 37
        versionCode = 93
        versionName = "2.9.0-beta"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        val gitCommit = runCatching {
            val proc = ProcessBuilder("git", "rev-parse", "--short", "HEAD")
                .directory(rootProject.projectDir)
                .redirectErrorStream(true)
                .start()
            proc.inputStream.bufferedReader().readText().trim().takeIf { proc.waitFor() == 0 && it.matches(Regex("[0-9a-fA-F]{6,12}")) }
        }.getOrNull() ?: "local"
        buildConfigField("String", "GIT_COMMIT", "\"$gitCommit\"")
        buildConfigField("String", "GOOGLE_WEB_CLIENT_ID", "\"${debugAiKey("GOOGLE_WEB_CLIENT_ID")}\"")
        buildConfigField("String", "MESH_OAUTH_CLIENT_ID", "\"${debugAiKey("MESH_OAUTH_CLIENT_ID")}\"")
        buildConfigField("String", "MESH_OAUTH_REDIRECT_URI", "\"${debugAiKey("MESH_OAUTH_REDIRECT_URI").ifBlank { "schoolflow://oauth/mesh" }}\"")
        buildConfigField("String", "MESH_OAUTH_SCOPES", "\"${debugAiKey("MESH_OAUTH_SCOPES").ifBlank { "openid+profile+snils+birthday+contacts" }}\"")
        buildConfigField("String", "MYSCHOOL_OAUTH_CLIENT_ID", "\"${debugAiKey("MYSCHOOL_OAUTH_CLIENT_ID")}\"")
        buildConfigField("String", "MYSCHOOL_OAUTH_REDIRECT_URI", "\"${debugAiKey("MYSCHOOL_OAUTH_REDIRECT_URI").ifBlank { "schoolflow://oauth/myschool" }}\"")
    }
    flavorDimensions += "edition"
    productFlavors {
        val standardServerUrl = debugAiKey("SCHOOLFLOW_STANDARD_SERVER_URL").ifBlank { "https://api.example.com" }
        val developerServerUrl = debugAiKey("SCHOOLFLOW_DEVELOPER_SERVER_URL").ifBlank { "https://dev-api.example.com" }
        create("standard") {
            dimension = "edition"
            buildConfigField("boolean", "IS_DEVELOPER_EDITION", "false")
            buildConfigField("String", "EDITION_NAME", "\"Standard Edition\"")
            buildConfigField("String", "DEFAULT_SERVER_URL", "\"$standardServerUrl\"")
            buildConfigField("String", "SERVER_ENVIRONMENT", "\"Production\"")
            manifestPlaceholders["usesCleartextTraffic"] = (!standardServerUrl.startsWith("https://", ignoreCase = true)).toString()
        }
        create("developer") {
            dimension = "edition"
            applicationIdSuffix = ".dev"
            versionNameSuffix = "-dev"
            buildConfigField("boolean", "IS_DEVELOPER_EDITION", "true")
            buildConfigField("String", "EDITION_NAME", "\"Developer Edition\"")
            buildConfigField("String", "DEFAULT_SERVER_URL", "\"$developerServerUrl\"")
            buildConfigField("String", "SERVER_ENVIRONMENT", "\"Development\"")
            manifestPlaceholders["usesCleartextTraffic"] = (!developerServerUrl.startsWith("https://", ignoreCase = true)).toString()
        }
    }
    androidResources {
        // Keep 100% of School Flow's Russian & English localization while stripping
        // ~75 unused third-party AndroidX library translations.
        localeFilters += listOf("ru", "en")
    }
    val sharedDebugKeystore = rootProject.file("debug.keystore")
    if (sharedDebugKeystore.isFile) {
        signingConfigs {
            getByName("debug") {
                storeFile = sharedDebugKeystore
            }
        }
    }
    buildTypes {
        getByName("debug") {
            manifestPlaceholders["usesCleartextTraffic"] = "true"
            buildConfigField("String", "GEMINI_API_KEY_1", "\"${debugAiKey("GEMINI_API_KEY_1")}\"")
            buildConfigField("String", "GEMINI_API_KEY_2", "\"${debugAiKey("GEMINI_API_KEY_2")}\"")
            buildConfigField("String", "GEMINI_API_KEY_3", "\"${debugAiKey("GEMINI_API_KEY_3")}\"")
            buildConfigField("String", "MESH_OAUTH_CLIENT_SECRET", "\"${debugAiKey("MESH_OAUTH_CLIENT_SECRET")}\"")
            buildConfigField("String", "MYSCHOOL_OAUTH_CLIENT_SECRET", "\"${debugAiKey("MYSCHOOL_OAUTH_CLIENT_SECRET")}\"")
        }
        getByName("release") {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            signingConfig = signingConfigs.getByName("debug")
            // Public release builds NEVER embed secret API keys or OAuth client secrets.
            buildConfigField("String", "GEMINI_API_KEY_1", "\"\"")
            buildConfigField("String", "GEMINI_API_KEY_2", "\"\"")
            buildConfigField("String", "GEMINI_API_KEY_3", "\"\"")
            buildConfigField("String", "MESH_OAUTH_CLIENT_SECRET", "\"\"")
            buildConfigField("String", "MYSCHOOL_OAUTH_CLIENT_SECRET", "\"\"")
        }
    }
    val isBundleTask = gradle.startParameter.taskNames.any { it.contains("bundle", ignoreCase = true) }
    if (isBundleTask) {
        defaultConfig {
            ndk {
                // Keep 100% support for Android 9-17 phones/tablets/emulators (arm64-v8a, armeabi-v7a, x86_64).
                abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86_64")
            }
        }
    }
    splits {
        abi {
            isEnable = !isBundleTask
            reset()
            include("arm64-v8a", "armeabi-v7a", "x86_64")
            isUniversalApk = true
        }
    }
    packaging {
        dex {
            // Compress classes.dex in APK packaging (minSdk 28+ supports compressed dex transparently).
            useLegacyPackaging = true
        }
        jniLibs {
            // Compress multi-ABI native libraries inside APK while preserving 100% device ABI support;
            // Android extracts only the single host ABI on installation, shrinking both APK & install footprint.
            useLegacyPackaging = true
            excludes += setOf("**/x86/**")
        }
        resources {
            excludes += setOf(
                "META-INF/LICENSE*",
                "META-INF/NOTICE*",
                "META-INF/AL2.0",
                "META-INF/LGPL2.1",
                "META-INF/DEPENDENCIES",
                "META-INF/INDEX.LIST",
                "META-INF/*.version",
                "META-INF/androidx/**",
                "**/*.proto",
                "play-services-*.properties",
                "firebase-*.properties",
                "transport-*.properties",
                "DebugProbesKt.bin",
                "kotlin-tooling-metadata.json",
                "kotlin/**/*.kotlin_builtins"
            )
        }
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    bundle {
        language { enableSplit = false }
        density { enableSplit = true }
        abi { enableSplit = true }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
composeCompiler {
    stabilityConfigurationFiles.add(layout.projectDirectory.file("compose_stability.conf"))
}
room { schemaDirectory("$projectDir/schemas") }
dependencies {
    implementation(libs.androidx.core)
    implementation(libs.activity.compose)
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.foundation)
    implementation(libs.compose.animation)
    implementation(libs.compose.material)
    debugImplementation(libs.compose.preview)
    debugImplementation(libs.compose.tooling)
    implementation(libs.navigation.compose)
    implementation(libs.lifecycle.compose)
    implementation(libs.lifecycle.viewmodel)
    implementation(libs.room.runtime)
    ksp(libs.room.compiler)
    implementation(libs.hilt.android)
    ksp(libs.hilt.compiler)
    implementation(libs.datastore.preferences)
    implementation(libs.kotlinx.serialization)
    implementation(libs.kotlinx.coroutines)
    implementation(libs.okhttp)
    implementation(libs.credentials)
    implementation(libs.credentials.play.services)
    implementation(libs.googleid)
    implementation(libs.androidx.browser)
    implementation(libs.androidx.work)
    implementation(libs.tesseract4android)
    implementation(libs.zxing.core)
    testImplementation(libs.junit)
    androidTestImplementation(libs.android.test.uiautomator)
    androidTestImplementation(libs.android.test.runner)
    androidTestImplementation(libs.android.test.junit)
    androidTestImplementation(platform(libs.compose.bom))
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
}
