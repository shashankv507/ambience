plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
}

kotlin { jvmToolchain(17) }

dependencies {
    api(project(":dsp"))
    testImplementation(libs.junit)
}

tasks.test {
    // Golden vectors from scripts/export_golden_measurement.py (ADR_003).
    systemProperty("golden.dir", rootProject.file("../golden").absolutePath)
    maxHeapSize = "2g"
}
