plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.tarjuman.overlay"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.taotranslate.app"
        minSdk = 26
        targetSdk = 35
        versionCode = 12
        versionName = "2.1"
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a") }
    }

    // مفتاح توقيع ثابت حتى تقدر تحدّث التطبيق فوق النسخة القديمة بدون حذفها
    signingConfigs {
        getByName("debug") {
            storeFile = file("debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }

    lint {
        checkReleaseBuilds = false
        abortOnError = false
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.work:work-runtime-ktx:2.9.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-play-services:1.8.1")

    // ترجمة فورية بدون إنترنت (نماذج الصينية/الإنجليزية/العربية تُحمَّل داخل التطبيق)
    implementation("com.google.mlkit:translate:17.0.3")
    // قراءة النص الصيني من صورة الشاشة (OCR) – مدمج، لا يحتاج خدمات Google
    implementation("com.google.mlkit:text-recognition-chinese:16.0.1")
}
