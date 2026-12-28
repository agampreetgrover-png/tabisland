plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.tabisland"
    compileSdk = 36
    defaultConfig {
        applicationId = "com.tabisland"
        minSdk = 31
        targetSdk = 36
        versionCode = 3
        versionName = "0.3"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }

dependencies {
    implementation("androidx.palette:palette:1.1.0") // the colour of album art
    testImplementation("junit:junit:4.13.2")
}
