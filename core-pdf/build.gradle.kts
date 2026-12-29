plugins {
    alias(libs.plugins.library)
}
android {
    namespace = "com.inkslate.pdf"
    compileSdk = 37
    defaultConfig {
        minSdk = 33
    }
    testOptions {
        unitTests.isIncludeAndroidResources = true
        unitTests.all {
            it.systemProperty("inkslate.samples", it.name)
            it.systemProperty("robolectric.dependency.repo.url", "https://repo.maven.apache.org/maven2")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }
}
dependencies {
    implementation(project(":core-canvas"))
    implementation(libs.coroutines.core)
    implementation(libs.pdfbox)
    testImplementation(libs.junit)
    testImplementation(libs.robolectric)
    testImplementation(libs.pdfbox.test)
}
