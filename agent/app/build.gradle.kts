plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
}

android {
    namespace = "org.myemo.weagent"
    compileSdk = 34

    defaultConfig {
        applicationId = "org.myemo.weagent"
        minSdk = 24
        targetSdk = 34
        versionCode = 1
        versionName = "1.0.0"
    }

    buildTypes {
        debug { isMinifyEnabled = false }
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

    packaging {
        resources { excludes += setOf("META-INF/{AL2.0,LGPL2.1}", "META-INF/*.kotlin_module") }
    }

    sourceSets {
        getByName("main") { java.srcDirs("src/main/kotlin") }
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.blankj.utilcodex)
    implementation(libs.okhttp)

    // 中文 OCR 兜底（对应个微版 libmlkit_google_ocr_pipeline.so + 中文模型）。
    // assists-base 已整体移除：节点树、手势、输入、截图全部走 Android 原生 API。
    implementation(libs.mlkit.text.chinese)
}
