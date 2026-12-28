plugins {
    alias(libs.plugins.library)
}
android {
    namespace = "com.inkslate.pdf"
    compileSdk = 37
    defaultConfig {
        minSdk = 33
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }
}
