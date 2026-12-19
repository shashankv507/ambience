plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
}

kotlin { jvmToolchain(17) }

dependencies {
    api(libs.kotlinx.serialization.json)
    testImplementation(libs.junit)
}

tasks.test {
    // Golden vectors exported by scripts/export_golden.py (ADR_003): Kotlin must match Python.
    systemProperty("golden.dir", rootProject.file("../golden").absolutePath)
}
