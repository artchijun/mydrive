import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// 서명 열쇠: photo/keystore.properties (저장소에 넣지 않음, Mydrive 휴대폰 앱과 같은 열쇠). 없으면 서명하지 않은 판만 만듦
val ks = Properties().apply {
    val f = rootProject.file("keystore.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}

android {
    namespace = "kr.artchijun.myphoto"
    compileSdk = 35
    defaultConfig {
        applicationId = "kr.artchijun.myphoto"
        minSdk = 29          // 안드로이드 10 이상
        targetSdk = 35
        versionCode = 31
        versionName = "0.3.5"
        // 그림 인식 엔진은 기기 종류마다 따로 들어 있어 크다 → 요즘 휴대폰(64비트 ARM)용만 넣음 (앱 크기 46MB → 약 15MB)
        ndk { abiFilters += "arm64-v8a" }
    }
    signingConfigs {
        if (ks.getProperty("storeFile") != null) create("release") {
            storeFile = rootProject.file(ks.getProperty("storeFile"))
            storePassword = ks.getProperty("storePassword")
            keyAlias = ks.getProperty("keyAlias")
            keyPassword = ks.getProperty("keyPassword")
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfigs.findByName("release")?.let { signingConfig = it }
            // 시험용: ./gradlew assembleRelease -PshrinkTest — 출시판 그대로를 디버그 열쇠로 서명 (기기에 깔린 디버그판 위에 덮어 깔아 로그인을 지우지 않고 확인)
            if (project.hasProperty("shrinkTest")) signingConfig = signingConfigs.getByName("debug")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    testOptions { unitTests.isReturnDefaultValues = true }
}

dependencies {
    // 자동 분류: 휴대폰 안에서 도는 그림 인식 (모델을 앱에 넣음 — 약 6MB, 인터넷·구글 계정 없이 동작)
    implementation("com.google.mlkit:image-labeling:17.0.9")
    // 새 사진 자동 정리: 사진의 모습을 숫자 줄로 바꿔 폴더의 사진과 닮음을 봄 (휴대폰 안에서, 모델은 assets 에 들어 있음)
    implementation("com.google.mediapipe:tasks-vision:0.10.26")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
