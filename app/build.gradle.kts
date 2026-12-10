import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.android.application)
}

android {
    namespace = "io.github.ivorisnoob.smoothmotion.player"
    compileSdk = 36

    defaultConfig {
        applicationId = "io.github.ivorisnoob.smoothmotion.player"
        minSdk = 24
        targetSdk = 36
        versionCode = 1
        versionName = providers.gradleProperty("smoothmotion.version").get()
    }

    // Single Activity + ViewBinding; no Compose, no Hilt (docs/TRAPS.md keeps
    // the surface small so the runtime traps stay visible).
    buildFeatures {
        viewBinding = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
}

kotlin {
    compilerOptions {
        jvmTarget = JvmTarget.JVM_11
    }
}

dependencies {
    // Local module dependency: the whole point of building in this fork is to
    // skip JitPack. smoothmotion-ui brings smoothmotion-media3, media3-ui.
    implementation(project(":smoothmotion-ui"))
    implementation(libs.androidx.activity)
}
