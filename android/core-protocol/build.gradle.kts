plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
}

kotlin {
    jvmToolchain(21)
}

dependencies {
    api(libs.kotlinx.serialization.json)
    api(libs.bouncycastle.prov)
    api(libs.bouncycastle.pkix)

    testImplementation(libs.junit)
}
