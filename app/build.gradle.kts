import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "org.ts6native.app"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.gemispeak"
        minSdk = 26
        targetSdk = 34
        versionCode = 100
        versionName = "1.0.0"

        ndk {
            abiFilters += listOf("arm64-v8a")
        }
    }

    signingConfigs {
        create("release") {
            val ks = rootProject.file("keystore/gemispeak-akagizen.jks")
            val storePass = System.getenv("GEMISPEAK_STORE_PASS")
            val keyPass = System.getenv("GEMISPEAK_KEY_PASS")
            if (ks.exists() && !storePass.isNullOrBlank() && !keyPass.isNullOrBlank()) {
                storeFile = ks
                storePassword = storePass
                keyAlias = System.getenv("GEMISPEAK_KEY_ALIAS") ?: "AkagiZen"
                keyPassword = keyPass
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            val relSigning = signingConfigs.getByName("release")
            if (relSigning.storeFile != null) {
                signingConfig = relSigning
            }
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
        debug {
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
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
        resources {
            excludes += setOf(
                "META-INF/DEPENDENCIES",
                "META-INF/LICENSE",
                "META-INF/LICENSE.txt",
                "META-INF/NOTICE",
                "META-INF/NOTICE.txt",
                "META-INF/versions/9/OSGI-INF/MANIFEST.MF",
                "META-INF/INDEX.LIST",
            )
        }
    }

    lint {
        abortOnError = false
    }

    applicationVariants.all {
        val buildTypeName = buildType.name
        val baseVer = versionName.removeSuffix("-$buildTypeName")
        outputs.all {
            if (this is com.android.build.gradle.internal.api.BaseVariantOutputImpl) {
                val ts = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
                outputFileName = "GemiSpeak-v${baseVer}-${buildTypeName}-${ts}.apk"
            }
        }
    }
}

dependencies {
    implementation(project(":ts6-proto"))

    val composeBom = platform("androidx.compose:compose-bom:2024.09.03")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.6")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.6")

    // Android WebRTC SDK（预留：下一步兼容 TS6 P2P 视频直播与屏幕共享）
    implementation("io.github.webrtc-sdk:android:125.6422.06.1")

    // 复用 ts3-android-client 验证过的纯 Java 协议栈与 Opus 编解码
    implementation(fileTree("libs") { include("*.jar") })
}
