plugins { id("com.android.application"); id("org.jetbrains.kotlin.android") }
val vc = (project.findProperty("vc") as String?)?.toInt() ?: 1
android {
    namespace = "fr.amnconseil.vigilis"
    compileSdk = 34
    defaultConfig {
        applicationId = "fr.amnconseil.vigilis"
        minSdk = 29; targetSdk = 34
        versionCode = vc; versionName = "2.0.$vc"
        buildConfigField("String", "UPDATE_URL",
            "\"https://github.com/aambp/android_cam/releases/latest/download/version.json\"")
    }
    signingConfigs {
        create("release") {
            val ks = file(System.getenv("KEYSTORE_PATH") ?: "vigilis.keystore")
            if (ks.exists() && ks.length() > 0) {
                storeFile = ks
                storePassword = System.getenv("KEYSTORE_PASS") ?: ""
                keyAlias = "vigilis"
                keyPassword = System.getenv("KEYSTORE_PASS") ?: ""
            }
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            val rel = signingConfigs.getByName("release")
            signingConfig = if (rel.storeFile != null) rel else signingConfigs.getByName("debug")
        }
    }
    buildFeatures { buildConfig = true; compose = true }
    composeOptions { kotlinCompilerExtensionVersion = "1.5.14" }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    kotlinOptions { jvmTarget = "17" }
}
dependencies {
    val cx = "1.3.4"
    implementation("androidx.camera:camera-camera2:$cx")
    implementation("androidx.camera:camera-lifecycle:$cx")
    implementation("androidx.camera:camera-video:$cx")
    implementation("androidx.camera:camera-view:$cx")
    implementation("androidx.lifecycle:lifecycle-service:2.8.4")
    implementation("androidx.core:core-ktx:1.13.1")
    implementation(platform("androidx.compose:compose-bom:2024.06.00"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.activity:activity-compose:1.9.0")
}
