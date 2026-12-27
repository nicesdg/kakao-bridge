plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}
android {
    namespace = "com.injeolmi.kakaobridge"
    compileSdk = 34
    defaultConfig {
        applicationId = "com.injeolmi.kakaobridge"
        minSdk = 26
        targetSdk = 34
        versionCode = 4
        versionName = "0.3.1"
    }
    // Two builds from one codebase:
    //  - notify:  notification listener + RemoteInput reply only.
    //             No AccessibilityService in the APK at all.
    //  - control: notify features + accessibility direct control
    //             (whitelist apps only). Separate applicationId so both
    //             can be installed side by side; do NOT run both servers
    //             on the same port at once.
    flavorDimensions += "mode"
    productFlavors {
        create("notify") {
            dimension = "mode"
            versionNameSuffix = "-notify"
            buildConfigField("boolean", "ENABLE_ACCESSIBILITY", "false")
            resValue("string", "app_name", "Kakao Bridge 알림")
        }
        create("control") {
            dimension = "mode"
            applicationIdSuffix = ".control"
            versionNameSuffix = "-control"
            buildConfigField("boolean", "ENABLE_ACCESSIBILITY", "true")
            resValue("string", "app_name", "Kakao Bridge 직접제어")
        }
    }
    buildFeatures { buildConfig = true }
    signingConfigs {
        create("fixed") {
            val keystorePath = System.getenv("SIGNING_KEYSTORE_PATH")
            if (!keystorePath.isNullOrBlank()) {
                storeFile = file(keystorePath)
                storePassword = System.getenv("SIGNING_STORE_PASSWORD")
                keyAlias = System.getenv("SIGNING_KEY_ALIAS")
                keyPassword = System.getenv("SIGNING_KEY_PASSWORD")
                storeType = "PKCS12"
            }
        }
    }
    buildTypes {        debug {
            if (!System.getenv("SIGNING_KEYSTORE_PATH").isNullOrBlank()) {
                signingConfig = signingConfigs.getByName("fixed")
            }
        }
 release { isMinifyEnabled = true; proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro") } }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    kotlinOptions { jvmTarget = "17" }
}
dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("org.nanohttpd:nanohttpd:2.3.1")
    implementation("org.json:json:20240303")
}
