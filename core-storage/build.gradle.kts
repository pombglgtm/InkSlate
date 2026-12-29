plugins {
    alias(libs.plugins.serialization)
    alias(libs.plugins.library)
    alias(libs.plugins.ksp)
}
android {
    namespace = "com.inkslate.storage"
    compileSdk = 37
    defaultConfig {
        minSdk = 33
    }
    testOptions {
        unitTests.isIncludeAndroidResources = true
        unitTests.all {
            it.systemProperty("robolectric.dependency.repo.url", "https://repo.maven.apache.org/maven2")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }
}
ksp { arg("room.schemaLocation", file("schemas").absolutePath) }
dependencies {
    implementation(libs.json)
    implementation(project(":core-canvas"))
    implementation(libs.room.runtime)
    implementation(libs.room.ktx)
    ksp(libs.room.compiler)
    implementation(libs.coroutines.core)
    testImplementation(libs.junit)
    testImplementation(libs.robolectric)
    testImplementation(libs.kotlin.test)
    testImplementation(libs.coroutines.test)
    testImplementation(libs.room.testing)
}
