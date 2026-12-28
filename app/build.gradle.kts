plugins {
    alias(libs.plugins.application)
    alias(libs.plugins.compose)
}
android {
    namespace = "com.inkslate.notes"
    compileSdk {
        version = release(37) { minorApiLevel = 1 }
    }
    defaultConfig {
        minSdk = 33
        targetSdk = 35
        applicationId = "com.inkslate.notes"
        versionCode = 1
        versionName = "0.1.0-m1"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }
    buildFeatures { compose = true }
}
dependencies {
    implementation(project(":core-canvas"))
    implementation(project(":core-storage"))
    implementation(project(":core-pdf"))
    implementation(platform(libs.compose.bom))
    implementation(libs.ui)
    implementation(libs.foundation)
    implementation(libs.material3)
    implementation(libs.icons)
    implementation(libs.adaptive.base)
    implementation(libs.adaptive.layout)
    implementation(libs.adaptive.navigation)
    implementation(libs.graphics)
    implementation(libs.prediction)
    implementation(libs.core.ktx)
    implementation(libs.activity)
    implementation(libs.lifecycle.runtime)
    implementation(libs.lifecycle.viewmodel)
    implementation(libs.coroutines.android)
    implementation(libs.room.runtime)
    testImplementation(libs.junit)
    testImplementation(libs.coroutines.test)
}
