plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "app.hermes.companion.device"
    compileSdk = 35
    defaultConfig { minSdk = 31 }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures { compose = true }
    testOptions {
        unitTests.isIncludeAndroidResources = true
        unitTests.isReturnDefaultValues = true
    }
}

androidComponents {
    beforeVariants(selector().withBuildType("release")) { it.enableUnitTest = false }
}

dependencies {
    implementation(project(":core-model"))
    implementation(project(":data-local"))
    implementation(libs.kotlinx.coroutines.android)
    implementation(project(":core-design"))
    implementation(project(":domain"))
    implementation(libs.androidx.core.ktx)
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.material3)
    debugImplementation(libs.compose.ui.test.manifest)
    testImplementation(libs.junit)
    testImplementation(libs.robolectric)
    testImplementation(libs.compose.ui.test.junit4)
}

// Golden changes invalidate tests; recording is an explicit operation, never a cached result.
val recordCompanionGoldens = providers.environmentVariable("COMPANION_RECORD_GOLDENS").orElse("0")
tasks.withType<org.gradle.api.tasks.testing.Test>().configureEach {
    inputs.dir(layout.projectDirectory.dir("src/test/goldens")).withPropertyName("companionGoldens")
        .withPathSensitivity(org.gradle.api.tasks.PathSensitivity.RELATIVE)
    inputs.property("recordCompanionGoldens", recordCompanionGoldens)
    outputs.upToDateWhen { recordCompanionGoldens.get() != "1" }
    outputs.cacheIf { recordCompanionGoldens.get() != "1" }
}
