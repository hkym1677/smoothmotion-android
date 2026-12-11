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

    lint {
        // The toolchain and Media3 are pinned on purpose to what the library is
        // tested against (see gradle/libs.versions.toml and docs/TRAPS.md,
        // "Media3 version"). Upstream ci.yml runs ./gradlew check, so without
        // this the version-currency warnings would fail the whole build.
        disable += setOf("GradleDependency", "NewerVersionAvailable", "AndroidGradlePluginVersion")
        // Do not fail on lint findings we have not triaged yet; the device is
        // what decides. Remove once :app has its own lint baseline.
        warningsAsErrors = false
        abortOnError = false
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
