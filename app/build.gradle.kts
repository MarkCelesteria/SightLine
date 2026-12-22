plugins {
    id("com.android.application") version "9.5.3"
    id("org.jetbrains.kotlin.plugin.compose") version "2.4.0"
}
android {
    namespace = "dev.sightline"
    compileSdk { version = release(37) { minorApiLevel = 1 } }
    defaultConfig {
        applicationId = "dev.sightline"
        minSdk = 26
        targetSdk = 37
        versionCode = providers.gradleProperty("buildNumber").orElse("2").get().toInt()
        versionName = "0.1." + versionCode
        buildConfigField("String", "REPO", "\"" + providers.gradleProperty("repo").orElse("").get() + "\"")
    }
    buildFeatures { compose = true; buildConfig = true }
    androidResources { noCompress += "task" }
}
dependencies {
    implementation("androidx.activity:activity-compose:1.13.1")
    implementation("androidx.compose.foundation:foundation:1.13.1")
    for (module in listOf("camera2","lifecycle","view"))
        implementation("androidx.camera:camera-$module:1.7.0")
    implementation("org.opencv:opencv:5.1.0")
    // Last release compatible with Android 8 (1.3+ requires API 28).
    implementation("com.google.mediapipe:tasks-vision:1.2.3")
    testImplementation("junit:junit:4.13.2")
}

