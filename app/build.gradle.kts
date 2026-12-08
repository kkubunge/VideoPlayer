import java.net.URI

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.plugin.serialization")
}

android {
    namespace = "com.aiutil.videoplayer"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.aiutil.videoplayer"
        minSdk = 24
        targetSdk = 35
        // CI가 실행 번호를 넘겨준다. 올라가야 안드로이드가 '업데이트'로 취급한다.
        val ciVersionCode = (project.findProperty("versionCode") as String?)?.toIntOrNull() ?: 1
        val ciVersionName = (project.findProperty("versionName") as String?)?.takeIf { it.isNotBlank() } ?: "1.0.0"
        val buildId = (project.findProperty("buildId") as String?)?.takeIf { it.isNotBlank() } ?: "local"

        versionCode = ciVersionCode
        versionName = ciVersionName

        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a")
        }

        buildConfigField("String", "BUILD_ID", "\"$buildId\"")
        buildConfigField("String", "GITHUB_REPO", "\"kkubunge/VideoPlayer\"")
        buildConfigField("String", "APK_ASSET_NAME", "\"VideoPlayer-debug.apk\"")
    }

    signingConfigs {
        getByName("debug") {
            val fixedKeystore = rootProject.file("app/debug.keystore")
            if (fixedKeystore.exists()) {
                storeFile = fixedKeystore
                storePassword = "android"
                keyAlias = "androiddebugkey"
                keyPassword = "android"
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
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
        buildConfig = true
    }

    packaging {
        resources.excludes += "/META-INF/{AL2.0,LGPL2.1}"
    }
}

dependencies {
    val sherpaAar = file("libs/sherpa-onnx-2.0.3.aar")
    if (!sherpaAar.exists() || sherpaAar.length() < 1_000_000L) {
        sherpaAar.parentFile?.mkdirs()
        val tmpAar = file("libs/sherpa-onnx-2.0.3.aar.tmp")
        val aarUrl = "https://github.com/k2-fsa/sherpa-onnx/releases/download/v2.0.3/sherpa-onnx-2.0.3.aar"
        println("sherpa-onnx AAR 다운로드 중: $aarUrl")
        URI.create(aarUrl).toURL().openStream().use { input ->
            tmpAar.outputStream().use { output -> input.copyTo(output) }
        }
        if (sherpaAar.exists()) sherpaAar.delete()
        tmpAar.renameTo(sherpaAar)
    }

    implementation(files("libs/sherpa-onnx-2.0.3.aar"))
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")

    implementation(platform("androidx.compose:compose-bom:2024.12.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")

    // Media3 ExoPlayer (동영상·오디오·자막·HLS/DASH 재생)
    implementation("androidx.media3:media3-exoplayer:1.5.0")
    implementation("androidx.media3:media3-exoplayer-hls:1.5.0")
    implementation("androidx.media3:media3-exoplayer-dash:1.5.0")
    implementation("androidx.media3:media3-ui:1.5.0")
    implementation("androidx.media3:media3-common:1.5.0")
    implementation("androidx.media3:media3-session:1.5.0")

    // Google ML Kit 온디바이스 언어 감지 및 번역
    implementation("com.google.mlkit:translate:17.0.3")
    implementation("com.google.mlkit:language-id:17.0.6")

    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-play-services:1.9.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.apache.commons:commons-compress:1.27.1")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")

    debugImplementation(platform("androidx.compose:compose-bom:2024.12.01"))
    debugImplementation("androidx.compose.ui:ui-tooling")
}
