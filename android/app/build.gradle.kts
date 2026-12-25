plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.ksp)
}

android {
    namespace = "dev.nikonmultipull.app"
    compileSdk = 36
    defaultConfig {
        applicationId = "dev.nikonmultipull.app"
        minSdk = 26
        // PROMPT 要求 targetSdk 35；本机 SDK 仅安装 android-36，AGP 9 默认要求 targetSdk 与 compileSdk 对齐，
        // 这里显式指定 35（见 README「与 PROMPT 的差异」）
        targetSdk = 35
        versionCode = 1
        versionName = "0.1.0"
    }
    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }
    buildFeatures { compose = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    packaging { resources.excludes += setOf("META-INF/{AL2.0,LGPL2.1}") }
}

dependencies {
    implementation(project(":core-ptpip"))
    implementation(project(":core-storage"))
    implementation(project(":core-data"))
    implementation(project(":core-discovery"))
    implementation(project(":core-transfer"))
    implementation(project(":feature-cameras"))
    implementation(project(":feature-settings"))
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.lifecycle.service)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons.extended)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.room.runtime)
    implementation(libs.androidx.room.ktx)
    ksp(libs.androidx.room.compiler)
    implementation(libs.androidx.datastore.preferences)
    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
}
