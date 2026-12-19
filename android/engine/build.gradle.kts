plugins {
    alias(libs.plugins.android.library)
}

android {
    namespace = "dev.ambience.engine"
    compileSdk {
        version = release(37) { minorApiLevel = 1 }
    }
    defaultConfig { minSdk = 29 }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    api(project(":dsp"))
    implementation(libs.kotlinx.coroutines.android)
    testImplementation(libs.junit)
}
