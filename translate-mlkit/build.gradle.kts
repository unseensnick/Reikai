import mihon.gradle.Config

plugins {
    alias(mihonx.plugins.android.library)
    alias(mihonx.plugins.spotless)
}

android {
    namespace = "reikai.translate.mlkit"

    sourceSets {
        getByName("main") {
            // Google's on-device translation, or a stand-in that offers none, so a FOSS build carries no Google code
            if (Config.includeMlKit) {
                kotlin.directories.add("src/mlkit/kotlin")
            } else {
                kotlin.directories.add("src/noop/kotlin")
            }
        }
    }
}

dependencies {
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.logcat)

    testImplementation(libs.bundles.test)
    testImplementation(libs.kotlinx.coroutines.test)
    testRuntimeOnly(libs.junit.platform.launcher)

    if (Config.includeMlKit) {
        implementation(libs.mlkit.translate)
        implementation(libs.mlkit.language.id)
        implementation(libs.mlkit.genai.prompt)
    }
}
