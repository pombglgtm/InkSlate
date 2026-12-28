plugins {
    alias(libs.plugins.jvm)
    alias(libs.plugins.serialization)
}
kotlin { jvmToolchain(21) }
dependencies {
    implementation(libs.cbor)
    testImplementation(libs.junit)
    testImplementation(libs.kotlin.test)
}
