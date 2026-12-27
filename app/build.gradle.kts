import com.android.build.api.variant.ApplicationVariant
import com.android.build.api.variant.BuildConfigField
import com.google.firebase.crashlytics.buildtools.gradle.CrashlyticsExtension
import mihon.gradle.Config
import mihon.gradle.extensions.composeUiTests
import mihon.gradle.getCurrentTime
import mihon.gradle.getLatestCommitCount
import mihon.gradle.getLatestCommitSha
import mihon.gradle.getLatestCommitTime
import mihon.gradle.tasks.ReplaceShortcutsPlaceholderTask
import java.io.FileInputStream
import java.util.Properties

plugins {
    alias(mihonx.plugins.android.application)
    alias(mihonx.plugins.compose)
    alias(mihonx.plugins.spotless)

    alias(libs.plugins.metro)
    alias(libs.plugins.aboutLibraries)
    alias(libs.plugins.androidx.baselineProfile)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.apollo)
    alias(libs.plugins.roborazzi) // RK: screenshot tests
}

if (Config.includeTelemetry) {
    pluginManager.apply {
        apply(libs.plugins.google.services.get().pluginId)
        apply(libs.plugins.firebase.crashlytics.get().pluginId)
    }
}

// RK: the licences screen reads a dependency's POM, which the forks' releases have none of
aboutLibraries {
    collect {
        configPath = layout.projectDirectory.dir("aboutlibraries")
    }
}

// RK --> AGP-native release signing (adapted from Mihon "Sign APK with AGP", upstream 6552ffe31).
// The release build is signed with the real key when it's available (CI secrets under unseensnick/*,
// or a local keystore.properties); see the signingConfigs block in android {}.
val keystorePropertiesFile = layout.settingsDirectory.file("keystore.properties").asFile
// RK <--

android {
    namespace = "eu.kanade.tachiyomi"

    defaultConfig {
        // RK --> Reikai identity. app.reikai is the fork's own id, named the way the other Mihon
        // forks name theirs; the namespace above stays eu.kanade.tachiyomi, which upstream shares, so
        // source classes and installed extensions still resolve. Android treats this as a different
        // app from eu.kanade.tachiyomi.y2k, so it installs beside an older build instead of over it;
        // the release notes carry the backup-and-restore steps. versionCode still only ever climbs,
        // so later releases upgrade this one in place.
        applicationId = "app.reikai"

        // versionCode also climbs mid-cycle when a preference migration needs it, since a migration is a
        // no-op until the shipped versionCode reaches its gate (see CLAUDE.md). Each migration's own
        // `version` names its gate. 0.5.2 shipped as 206 and this cycle has climbed to 216, so the next
        // migration takes 217+. versionName tracks the last shipped release until the next cycle is cut.
        versionCode = 216
        versionName = "0.5.2"
        // RK <--

        buildConfigField("boolean", "TELEMETRY_INCLUDED", "${Config.includeTelemetry}")
        buildConfigField("boolean", "UPDATER_ENABLED", "${Config.enableUpdater}")

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    // RK --> sign release with the real key when available, reconfiguring the "debug" signing config
    // that the release buildType references. Gated on REIKAI_GITHUB_RELEASE (set only by release.yml /
    // nightly.yml, which also pass the keystore secrets), so the unsigned PR build (build_check.yml)
    // never reads a keystore that isn't there. Adapted from Mihon's MIHON_GITHUB_RELEASE gate (upstream
    // 50d0e8ae0). Locally a keystore.properties signs; with neither, "debug" stays the default debug key.
    if (System.getenv("REIKAI_GITHUB_RELEASE").toBoolean()) {
        signingConfigs {
            named("debug") {
                storeFile = file(System.getenv("storeFile"))
                storePassword = System.getenv("storePassword")
                keyAlias = System.getenv("keyAlias")
                keyPassword = System.getenv("keyPassword")
            }
        }
    } else if (keystorePropertiesFile.exists()) {
        val keystoreProperties = FileInputStream(keystorePropertiesFile).use { Properties().apply { load(it) } }
        signingConfigs {
            named("debug") {
                storeFile = file(keystoreProperties.getProperty("storeFile"))
                storePassword = keystoreProperties.getProperty("storePassword")
                keyAlias = keystoreProperties.getProperty("keyAlias")
                keyPassword = keystoreProperties.getProperty("keyPassword")
            }
        }
    }
    // RK <--

    buildTypes {
        val debug = getByName("debug") {
            applicationIdSuffix = ".dev" // RK: matches upstream, so this block stays diffable
            isPseudoLocalesEnabled = true
        }
        val release = getByName("release") {
            isMinifyEnabled = true
            isShrinkResources = true

            // RK --> signed with the real key when CI secrets or a local keystore.properties are
            // present (see the signingConfigs block above), else debug-signed. The release variant
            // carries no applicationIdSuffix, so it ships as plain app.reikai, matching upstream.
            // RK <--
            signingConfig = debug.signingConfig

            isProfileable = true

            proguardFiles("proguard-android-optimize.txt", "proguard-rules.pro")
        }

        val commonMatchingFallbacks = listOf(release.name)

        create("foss") {
            initWith(release)

            applicationIdSuffix = ".foss"

            matchingFallbacks.addAll(commonMatchingFallbacks)
        }
        create("nightly") {
            initWith(release)

            applicationIdSuffix = ".debug"

            matchingFallbacks.addAll(commonMatchingFallbacks)
        }
        create("benchmark") {
            initWith(release)

            versionNameSuffix = "-benchmark"
            applicationIdSuffix = ".benchmark"

            matchingFallbacks.addAll(commonMatchingFallbacks)
        }

        if (Config.includeTelemetry) {
            configureEach {
                configure<CrashlyticsExtension> {
                    mappingFileUploadEnabled = Config.uploadCrashlyticsMapping
                }
            }
        }
    }

    sourceSets {
        // RK: nightly has its own launcher icon in src/nightly/res; benchmark (unpublished) still
        // borrows the debug icon. Adding src/debug/res to nightly too would duplicate every
        // ic_launcher* resource and fail mergeNightlyResources.
        getByName("benchmark").res.directories.add("src/debug/res")
    }

    splits {
        abi {
            isEnable = true
            isUniversalApk = true
            reset()
            include("armeabi-v7a", "arm64-v8a", "x86", "x86_64")
        }
    }

    packaging {
        jniLibs {
            // RK --> compress native libraries in the APK. Stored uncompressed they are 35 MB of the
            // arm64 APK against 14 MB compressed; an APK fetched from GitHub on every update is worth
            // more small than the few MB Android saves by running them straight from the APK.
            useLegacyPackaging = true
            // RK <--
            keepDebugSymbols += listOf(
                "libandroidx.graphics.path",
                "libarchive-jni",
                "libconscrypt_jni",
                "libimagedecoder",
                "libquickjs",
                "libsqlite3x",
            )
                .map { "**/$it.so" }
        }
        resources {
            excludes += setOf(
                "kotlin-tooling-metadata.json",
                "LICENSE.txt",
                "META-INF/**/*.properties",
                "META-INF/**/LICENSE.txt",
                "META-INF/*.properties",
                "META-INF/*.version",
                "META-INF/DEPENDENCIES",
                "META-INF/LICENSE",
                "META-INF/NOTICE",
                "META-INF/README.md",
            )
        }
    }

    dependenciesInfo {
        includeInApk = Config.includeDependencyInfo
        includeInBundle = Config.includeDependencyInfo
    }

    buildFeatures {
        viewBinding = true
        buildConfig = true
        aidl = true
    }

    lint {
        abortOnError = true // RK: CI runs lintDebug; only errors past the baseline fail it
        checkReleaseBuilds = false
        // RK --> the library modules are checked through the app; see docs/dev/testing.md
        checkDependencies = true
        baseline = file("lint-baseline.xml")
        // RK <--
    }
}

kotlin {
    compilerOptions {
        freeCompilerArgs.addAll(
            "-opt-in=androidx.compose.animation.ExperimentalAnimationApi",
            "-opt-in=androidx.compose.animation.graphics.ExperimentalAnimationGraphicsApi",
            "-opt-in=androidx.compose.foundation.ExperimentalFoundationApi",
            "-opt-in=androidx.compose.foundation.layout.ExperimentalLayoutApi",
            "-opt-in=androidx.compose.material3.ExperimentalMaterial3Api",
            "-opt-in=androidx.compose.material3.ExperimentalMaterial3ExpressiveApi",
            "-opt-in=androidx.compose.ui.ExperimentalComposeUiApi",
            "-opt-in=coil3.annotation.ExperimentalCoilApi",
            "-opt-in=kotlinx.coroutines.ExperimentalCoroutinesApi",
            "-opt-in=kotlinx.coroutines.FlowPreview",
            "-opt-in=kotlinx.coroutines.InternalCoroutinesApi",
            "-opt-in=kotlinx.serialization.ExperimentalSerializationApi",
        )
    }
}

baselineProfile {
    baselineProfileOutputDir = "baselineProfiles"
    mergeIntoMain = true
}

dependencies {
    baselineProfile(projects.baselineProfile)

    implementation(projects.i18n)
    implementation(projects.icons.customMaterialSymbols)
    implementation(projects.icons.materialSymbols)
    implementation(projects.icons.simpleIcons)
    implementation(projects.core.archive)
    implementation(projects.core.common)
    implementation(projects.core.metro)
    implementation(projects.core.navigation)
    implementation(projects.coreMetadata)
    implementation(projects.sourceApi)
    implementation(projects.sourceLocal)
    implementation(projects.data)
    implementation(projects.domain)
    implementation(projects.presentationCore)
    implementation(projects.presentationWidget)
    implementation(projects.telemetry)
    implementation(projects.translateMlkit) // RK: on-device translation, a no-op in FOSS builds
    implementation(libs.onnxruntime.android) // RK: the manga page models, run on the device

    // RK: Glance for the unified manga + novel updates home-screen widget (hosted in the app module
    // because it needs the novel query/cover types that live here; presentation-widget can't see them)
    implementation(libs.androidx.glance.appWidget)

    // Compose
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.compose.foundation)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.animation)
    implementation(libs.androidx.compose.animationGraphics)
    debugImplementation(libs.androidx.compose.uiTooling)
    implementation(libs.androidx.compose.uiToolingPreview)
    implementation(libs.androidx.compose.uiUtil)
    implementation(libs.androidx.navigationEvent)

    implementation(libs.androidx.interpolator)

    implementation(libs.androidx.paging.runtime)
    implementation(libs.androidx.paging.compose)

    implementation(libs.androidx.palette) // RK: cover seed colours for the details and reader theming

    implementation(libs.kotlin.reflect)

    implementation(libs.bundles.kotlinx.coroutines)

    implementation(libs.kotlinx.datetime)

    // RK --> IReader novel extensions compile against IReader's own API. Pinned: later versions add
    // copies of eu.kanade.tachiyomi classes that clash with source-api. Koin is excluded, since
    // Reikai uses Metro and only an unused IReader bypass module needs it.
    implementation(libs.ireader.sourceApi) {
        exclude(group = "io.insert-koin")
    }
    // The host builds IReader's clients with the Ktor upstream IReader pins, which extensions link
    // against (browse-and-sources.md), decoding JSON with Gson as IReader's own client does.
    implementation(libs.ireader.ktor.okhttp)
    implementation(libs.ireader.ktor.contentNegotiation)
    implementation(libs.ireader.ktor.gson)
    // RK <--

    // AndroidX libraries
    implementation(libs.androidx.annotation)
    implementation(libs.androidx.appCompat)
    implementation(libs.androidx.biometric)
    implementation(libs.androidx.constraintLayout)
    implementation(libs.androidx.core)
    implementation(libs.androidx.coreSplashScreen)
    // RK: MediaSession + media-style notification for novel read-aloud (TTS) background playback
    implementation(libs.androidx.media)
    implementation(libs.androidx.recyclerView)
    implementation(libs.androidx.viewPager)
    implementation(libs.androidx.profileInstaller)

    implementation(libs.bundles.androidx.lifecycle)
    implementation(libs.bundles.androidx.navigation3)
    implementation(libs.androidx.compose.runtimeRetain) // RK: retain, for the result bus

    // Job scheduling
    implementation(libs.androidx.work)

    // RxJava
    implementation(libs.rxJava)

    // Networking
    implementation(libs.bundles.okhttp)
    implementation(libs.okio)
    implementation(libs.conscrypt) // TLS 1.3 support for Android < 10

    // Data serialization (JSON, protobuf, xml)
    implementation(libs.bundles.serialization)

    // HTML parser
    implementation(libs.jsoup)

    // Disk
    implementation(libs.diskLruCache) // RK: PagePreviewCache still uses it
    implementation(libs.unifile)

    // Preferences
    implementation(libs.androidx.preference)

    // Dependency injection
    implementation(libs.injekt)
    implementation(libs.metro.runtime)
    implementation(libs.metrox.viewmodel)
    implementation(libs.metrox.viewmodel.compose)

    // RK: headless QuickJS (dokar3) for the LN plugin host (reikai.novel.host)
    implementation(libs.quickjs.kt)

    // Image loading
    implementation(libs.bundles.coil)
    implementation(libs.subsamplingScaleImageView) {
        exclude(module = "image-decoder")
    }
    implementation(libs.image.decoder)

    implementation(libs.webgpuviewer)

    // UI libraries
    implementation(libs.material)
    implementation(libs.photoView)
    implementation(libs.directionalViewPager) {
        exclude(group = "androidx.viewpager", module = "viewpager")
    }
    implementation(libs.composeRichEditor)
    implementation(libs.aboutLibraries.compose)
    implementation(libs.composeMaterialMotion)
    implementation(libs.swipe)
    implementation(libs.composeWebview)
    implementation(libs.composeGrid)
    implementation(libs.reorderable)
    implementation(libs.vico.compose.m3) // RK: Statistics charts (status, score, reading time)
    implementation(libs.bundles.markdown)
    implementation(libs.materialKolor)
    implementation(libs.colorpicker.compose) // RK: the Custom theme's color picker

    // Logging
    implementation(libs.logcat)

    // Shizuku
    implementation(libs.bundles.shizuku)

    // String similarity
    implementation(libs.stringSimilarity)

    // GraphQL generation
    implementation(libs.apollo)
    implementation(libs.apollo.adapters)

    // Tests
    testImplementation(libs.bundles.test)
    testRuntimeOnly(libs.junit.platform.launcher)

    // RK: the instrumented suite under src/androidTest (on-device only).
    androidTestImplementation(libs.androidx.test.junit)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.bundles.sqldelight) // RK: isolated reader fixture

    // For detecting memory leaks; see https://square.github.io/leakcanary/
    // debugImplementation(libs.leakCanary.android)
    implementation(libs.leakCanary.plumber)

    testImplementation(libs.kotlinx.coroutines.test)
    // RK: swaps Dispatchers for the tests, see MockIoDispatcher.kt; the versions mockk brings
    testImplementation(libs.byteBuddy.core)
    testImplementation(libs.byteBuddy.agent)

    // RK: in-memory SQLite (pure-JVM) for the tests that need a real database and the app's own
    // classes, such as the backup models. Test-only, never ships; the app reaches the database only
    // through :data, so the SQLDelight runtime those tests compile against is test-only here too.
    testImplementation(libs.sqldelight.sqliteDriver)
    testImplementation(libs.bundles.sqldelight)
    // RK: the production SQLDelight driver over Robolectric's SQLite, for the tests that pin how its
    // transactions nest (ChapterTombstoneTransactionTest); the bundled driver has no desktop natives here.
    testImplementation(libs.androidx.sqlite.framework)

    // RK: screenshot comparison for the Compose UI tests, see docs/dev/testing.md
    testImplementation(libs.roborazzi)
}

composeUiTests() // RK

// RK --> reference images sit beside the tests; CI compares them, see docs/dev/testing.md
roborazzi {
    outputDir.set(file("src/test/screenshots"))
}
// RK <--

apollo {
    val schemaBasePath = "src/main/graphql/mihon/graphql"
    // RK: Reikai's own operations (novel variants, Fill from tracker) sit in a second source root so
    // upstream's .graphql files stay verbatim.
    val reikaiBasePath = "src/main/graphql/reikai/graphql"
    service("anilist") {
        packageName.set("mihon.graphql.anilist")
        val srcDir = "$schemaBasePath/anilist"
        srcDir(file(srcDir))
        srcDir(file("$reikaiBasePath/anilist")) // RK

        introspection {
            endpointUrl.set("https://graphql.anilist.co")
            schemaFile.set(file("$srcDir/anilist.graphqls"))
        }

        // ISO 3166-1 alpha-2 country code
        mapScalarToKotlinString("CountryCode")
    }

    service("kitsu") {
        packageName.set("mihon.graphql.kitsu")
        val srcDir = "$schemaBasePath/kitsu"
        srcDir(file(srcDir))
        srcDir(file("$reikaiBasePath/kitsu")) // RK
        android.defaultConfig.versionCode

        introspection {
            // Kitsu doesn't like requests without a UA
            headers.put(
                "User-Agent",
                "Mihon v${android.defaultConfig.versionName} (${android.defaultConfig.applicationId})",
            )
            endpointUrl.set("https://kitsu.app/api/graphql")
            schemaFile.set(file("$srcDir/kitsu.graphqls"))
        }

        // A date, expressed as an ISO8601 string
        mapScalarToKotlinString("Date")
        // An ISO 8601-encoded datetime
        mapScalar("ISO8601DateTime", "kotlin.time.Instant", "com.apollographql.adapter.core.KotlinInstantAdapter")
        // A loose key-value map in GraphQL
        mapScalar(
            "Map",
            "kotlin.collections.Map<String, Any?>",
            "mihon.graphql.kitsu.adapter.KitsuMapAdapter",
        )
    }

    service("shikimori") {
        packageName.set("mihon.graphql.shikimori")
        val srcDir = "$schemaBasePath/shikimori"
        srcDir(file(srcDir))
        srcDir(file("$reikaiBasePath/shikimori")) // RK

        introspection {
            endpointUrl.set("https://shikimori.io/api/graphql")
            schemaFile.set(file("$srcDir/shikimori.graphqls"))
        }

        // An ISO 8601-encoded date
        mapScalarToKotlinString("ISO8601Date")
    }

    service("suwayomi") {
        packageName.set("mihon.graphql.suwayomi")
        val srcDir = "$schemaBasePath/suwayomi"
        srcDir(file(srcDir))

        introspection {
            endpointUrl.set("http://localhost:4567/api/graphql")
            schemaFile.set(file("$srcDir/suwayomi.graphqls"))
        }
    }
}

val latestCommitCount = getLatestCommitCount()
val latestCommitSha = getLatestCommitSha()
val latestCommitTime = getLatestCommitTime()
val currentTime = getCurrentTime()

fun ApplicationVariant.buildConfigField(type: String, name: String, value: Provider<String>) {
    buildConfigFields?.put(name, value.map { BuildConfigField(type, it, null) })
}

androidComponents {
    onVariants { variant ->
        val isUnstableBuild = variant.buildType == "debug" || variant.buildType == "nightly"
        val buildTime = if (isUnstableBuild) currentTime else latestCommitTime

        variant.buildConfigField("String", "COMMIT_COUNT", latestCommitCount.map { "\"$it\"" })
        variant.buildConfigField("String", "COMMIT_SHA", latestCommitSha.map { "\"$it\"" })
        variant.buildConfigField("String", "BUILD_TIME", buildTime.map { "\"$it\"" })

        if (isUnstableBuild) {
            variant.outputs.forEach { output ->
                val versionName = output.versionName.get()
                output.versionName.set(latestCommitCount.map { "$versionName-$it" })
            }
        }
    }

    onVariants { variant ->
        val resSource = variant.sources.res ?: return@onVariants

        val variantName = variant.name.replaceFirstChar { it.uppercase() }
        val replaceShortcutsPlaceholderTask = tasks.register<ReplaceShortcutsPlaceholderTask>(
            "replace${variantName}ShortcutPlaceholder",
        ) {
            applicationId.set(variant.applicationId)
            shortcutsFile.set(projectDir.resolve("src/main/shortcuts.xml"))
        }
        resSource.addGeneratedSourceDirectory(replaceShortcutsPlaceholderTask) { it.outputDir }
    }

    onVariants(selector().withFlavor("default" to "standard")) {
        // Only excluding in standard flavor because this breaks
        // Layout Inspector's Compose tree
        it.packaging.resources.excludes.add("META-INF/*.version")
    }
}
