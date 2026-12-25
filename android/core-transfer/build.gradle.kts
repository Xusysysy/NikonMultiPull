plugins {
    alias(libs.plugins.android.library)
}

android {
    namespace = "dev.nikonmultipull.transfer"
    compileSdk = 36
    defaultConfig { minSdk = 26 }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    testOptions { unitTests.isReturnDefaultValues = true }
}

dependencies {
    implementation(project(":core-ptpip"))
    implementation(project(":core-storage"))
    implementation(project(":core-data"))
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.coroutines.android)
    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    // 集成测试用 Fake 相机（core-ptpip 主源集已包含 FakePtpCamera）
}
