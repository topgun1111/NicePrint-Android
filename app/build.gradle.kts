plugins {
    id("com.android.application") version "8.8.2"
    id("org.jetbrains.kotlin.android") version "2.1.10"
}

android {
    namespace = "io.github.topgun1111.niceprint"
    compileSdk = 35
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
        }
    }
    defaultConfig {
        applicationId = "io.github.topgun1111.niceprint"
        minSdk = 26
        targetSdk = 34
        versionCode = providers.environmentVariable("NICEPRINT_VERSION_CODE").orNull?.toInt() ?: 2000
        versionName = providers.environmentVariable("NICEPRINT_VERSION_NAME").orNull ?: "0.2.0"
        testInstrumentationRunner = "io.github.topgun1111.niceprint.WorkspaceSmoke"
    }
}

kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }
dependencies { testImplementation("junit:junit:4.13.2") }
