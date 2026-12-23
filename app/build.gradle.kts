plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "id.keuangansaya.app"
    compileSdk = 35

    defaultConfig {
        applicationId = "id.keuangansaya.app"
        minSdk = 26
        targetSdk = 35
        versionCode = (System.getenv("GITHUB_RUN_NUMBER") ?: "1").toInt()
        versionName = "1.0." + (System.getenv("GITHUB_RUN_NUMBER") ?: "0")
    }

    // Kunci tanda tangan tetap: wajib sama di setiap build agar APK baru bisa
    // memperbarui aplikasi lama tanpa menghapus data. Simpan repo ini PRIVAT.
    signingConfigs {
        create("pribadi") {
            storeFile = file("keystore/keuangan.jks")
            storePassword = "keuangansaya123"
            keyAlias = "keuangan"
            keyPassword = "keuangansaya123"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("pribadi")
        }
        debug {
            signingConfig = signingConfigs.getByName("pribadi")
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
        buildConfig = true
    }
    lint {
        checkReleaseBuilds = false
        abortOnError = false
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.activity:activity-ktx:1.9.3")
    implementation("androidx.webkit:webkit:1.12.1")
    implementation("androidx.biometric:biometric:1.1.0")
    implementation("androidx.work:work-runtime-ktx:2.9.1")
    // Pengenal teks (OCR) yang berjalan sepenuhnya di HP, model ikut di dalam APK
    implementation("com.google.mlkit:text-recognition:16.0.1")
    // Membaca data kesehatan (Samsung Health -> Health Connect), di HP saja
    implementation("androidx.health.connect:connect-client:1.1.0-alpha11")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
}
