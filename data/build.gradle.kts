plugins {
    alias(mihonx.plugins.android.library)
    alias(mihonx.plugins.spotless)

    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.sqldelight)
    alias(libs.plugins.metro)
}

// RK: make only the historical fixture available to the instrumented migration test.
abstract class RecoveryFixture : DefaultTask() {
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NAME_ONLY)
    abstract val database: RegularFileProperty

    @get:OutputDirectory
    abstract val assets: DirectoryProperty

    @TaskAction
    fun copyFixture() {
        database.get().asFile.copyTo(assets.file("43.db").get().asFile, overwrite = true)
    }
}

androidComponents.onVariants { variant ->
    variant.androidTest?.sources?.assets?.let { assets ->
        val fixture = tasks.register<RecoveryFixture>(
            "prepare${variant.name.replaceFirstChar(Char::uppercase)}RecoveryFixture",
        ) {
            database.set(layout.projectDirectory.file("src/main/sqldelight/43.db"))
        }
        assets.addGeneratedSourceDirectory(fixture, RecoveryFixture::assets)
    }
}

android {
    namespace = "tachiyomi.data"

    // RK: the data module's own instrumented test, ForeignKeyEnforcementTest
    defaultConfig {
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    sqldelight {
        databases {
            create("Database") {
                packageName.set("tachiyomi.data")
                dialect(libs.sqldelight.sqliteDialect338)
                module(libs.sqldelight.sqliteJsonModule)
                schemaOutputDirectory.set(project.file("./src/main/sqldelight"))
                generateAsync.set(true)
            }
        }
    }
}

// SQLDelight's generated queries return values that are fine to ignore
tasks.withType<org.jetbrains.kotlin.gradle.tasks.BaseKotlinCompile>().configureEach {
    returnValueCheckerMode = org.jetbrains.kotlin.gradle.dsl.ReturnValueCheckerMode.Check
}

kotlin {
    compilerOptions {
        optIn.add("kotlinx.serialization.ExperimentalSerializationApi")
    }
}

dependencies {
    implementation(projects.sourceApi)
    implementation(projects.domain)
    implementation(projects.core.common)
    implementation(projects.core.metro)

    implementation(libs.metro.runtime)
    implementation(libs.unifile) // RK: chapter recovery uses the same storage roots as downloads
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.kotlinx.serialization.jsonOkio)
    implementation(libs.kotlinx.serialization.protobuf)

    implementation(libs.kotlinx.datetime)

    implementation(libs.androidx.sqlite.bundled)
    implementation(libs.bundles.sqldelight)

    // RK -->
    // JVM tests for Reikai's repositories over an in-memory SQLite database. Mihon has no data tests.
    testImplementation(libs.bundles.test)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.sqldelight.sqliteDriver)
    testRuntimeOnly(libs.junit.platform.launcher)
    // The production driver's foreign-key enforcement, checked on a device (ForeignKeyEnforcementTest).
    androidTestImplementation(libs.androidx.test.junit)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.kotlinx.coroutines.core)
    // RK <--
}
