import java.time.LocalDate
import java.util.Properties

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.android.kotlin.multiplatform.library)
    alias(libs.plugins.compose.multiplatform)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.sqldelight)
}

abstract class GenerateBuildInfoTask : DefaultTask() {
    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @get:Input
    abstract val trackingHint: Property<String>

    /** erdetdekning.no map layer key; empty leaves the coverage overlay without tiles. */
    @get:Input
    abstract val erdetdekningMapKey: Property<String>

    /**
     * Commit to stamp into the build. CI checks out a pull request as GitHub's own merge commit,
     * which exists on no branch, so the workflow passes the pushed commit instead; locally this is
     * just HEAD.
     */
    @get:Input
    abstract val describedRef: Property<String>

    private fun execGit(vararg args: String): String {
        return try {
            val process = ProcessBuilder(*args)
                .redirectErrorStream(true)
                .start()
            val output = process.inputStream.bufferedReader().readText().trim()
            process.waitFor()
            output
        } catch (e: Exception) {
            logger.warn("Failed to execute '${args.joinToString(" ")}': ${e.message}")
            ""
        }
    }

    @TaskAction
    fun generate() {
        val ref = describedRef.get()
        val gitCommitCount = execGit("git", "rev-list", "--count", ref).ifEmpty { "0" }
        val gitShortSha = execGit("git", "rev-parse", "--short", ref).ifEmpty { "unknown" }
        val buildDate = LocalDate.now().toString()

        val dir = outputDir.get().asFile.resolve("no/synth/where")
        dir.mkdirs()
        dir.resolve("BuildInfo.kt").writeText(
            """
            |package no.synth.where
            |
            |object BuildInfo {
            |    const val GIT_COMMIT_COUNT = "$gitCommitCount"
            |    const val GIT_SHORT_SHA = "$gitShortSha"
            |    const val BUILD_DATE = "$buildDate"
            |    const val VERSION_INFO = "$gitCommitCount.$gitShortSha $buildDate"
            |    const val TRACKING_HINT = "${trackingHint.get()}"
            |    const val ERDETDEKNING_MAP_KEY = "${erdetdekningMapKey.get()}"
            |}
            """.trimMargin()
        )
    }
}

val localPropertiesFile = rootProject.file("local.properties")
val trackingSecret = providers.environmentVariable("TRACKING_HINT").orElse(
    providers.provider {
        val props = Properties()
        if (localPropertiesFile.exists()) props.load(localPropertiesFile.inputStream())
        props.getProperty("TRACKING_HINT")
            ?: throw GradleException(
                "TRACKING_HINT is not set!\n" +
                    "Add it to local.properties:\n" +
                    "  TRACKING_HINT=your-secret-key\n" +
                    "Or set it as an environment variable.\n" +
                    "Generate a key with: openssl rand -base64 32"
            )
    }
)

// Optional, unlike TRACKING_HINT, so forks, Dependabot and CodeQL build without it.
val erdetdekningMapKeySource = providers.environmentVariable("ERDETDEKNING_MAP_KEY").orElse(
    providers.provider {
        val props = Properties()
        if (localPropertiesFile.exists()) props.load(localPropertiesFile.inputStream())
        props.getProperty("ERDETDEKNING_MAP_KEY").orEmpty()
    }
)

val generateBuildInfo = tasks.register<GenerateBuildInfoTask>("generateBuildInfo") {
    outputDir.set(layout.buildDirectory.dir("generated/buildinfo"))
    trackingHint.set(trackingSecret)
    erdetdekningMapKey.set(erdetdekningMapKeySource)
    describedRef.set(
        providers.environmentVariable("BUILD_GIT_SHA")
            .orNull?.trim()?.takeIf { it.isNotEmpty() } ?: "HEAD"
    )
    outputs.upToDateWhen { false }
}

// Gradle 9.7 turns "task consumes generated output without declaring a dependency" into a build
// failure. The Android lint model/analysis tasks read SQLDelight-generated sources; wire them after
// the generators so `./gradlew build` (which runs lint) passes. Over-declaring is safe (ordering only).
tasks.matching {
    it.name.startsWith("lintAnalyze") || (it.name.startsWith("generate") && it.name.endsWith("LintModel"))
}.configureEach {
    dependsOn(tasks.matching { it.name.startsWith("generate") && it.name.contains("WhereDatabase") })
}

kotlin {
    compilerOptions {
        freeCompilerArgs.add("-Xexpect-actual-classes")
    }

    // MapLibre Compose desktop renders through the Java FFM API and is built for Java 25 bytecode,
    // so the JVM compilation runs on a JDK 25 toolchain. The Android target keeps its own JVM_21
    // jvmTarget (the dexer accepts bytecode from a newer compiler JDK), so this does not disturb it.
    jvmToolchain(25)

    jvm {
        compilerOptions {
            jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_21)
        }
    }

    android {
        namespace = "no.synth.where.shared"
        compileSdk {
            version = release(37) { minorApiLevel = 1 }
        }
        minSdk = 33

        compilerOptions {
            jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_21)
        }

        androidResources {
            enable = true
        }
    }

    listOf(iosArm64(), iosSimulatorArm64()).forEach { target ->
        target.binaries.framework {
            baseName = "Shared"
            isStatic = true
        }
    }

    sourceSets {
        commonMain {
            kotlin.srcDir(generateBuildInfo.map { it.outputs.files.singleFile })
        }
        commonMain.dependencies {
            api(libs.kotlinx.serialization.json)
            api(libs.ktor.client.core)
            api(libs.ktor.client.websockets)
            implementation(libs.sqldelight.coroutines.extensions)
            api(libs.androidx.datastore.preferences)
            implementation(libs.compose.material3)
            implementation(libs.kmp.zip)
            api(libs.compose.components.resources)
            implementation(libs.maplibre.compose)
            api(libs.maplibre.compose.location)
            api(libs.jetbrains.navigation.compose)
            api(libs.jetbrains.lifecycle.viewmodel.compose)
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation(libs.kotlinx.coroutines.test)
            implementation(libs.ktor.client.mock)
        }
        jvmTest.dependencies {
            // Compose UI tests on the desktop JVM (skiko for the host OS).
            implementation(libs.compose.ui.test)
            implementation(compose.desktop.currentOs)
        }
        jvmMain.dependencies {
            api(libs.ktor.client.okhttp)
            implementation(libs.sqldelight.sqlite.driver)
            implementation(libs.kotlinx.coroutines.core)
            // Metal render runtime for the desktop map (Apple Silicon).
            runtimeOnly(libs.maplibre.compose.runtime.metal.macos.arm64)
        }
        androidMain.dependencies {
            // compose.material3 redirects android to an androidx material3 built against an older
            // compose; pin the one that matches composeBom so this module compiles against it too.
            implementation(libs.androidx.material3)
            api(libs.ktor.client.okhttp)
            api(libs.timber)
            implementation(libs.play.services.location)
            api(project.dependencies.platform(libs.firebase.bom))
            api(libs.firebase.crashlytics)
            // Captures native (maplibre-native) crashes, which the JVM reporter misses.
            api(libs.firebase.crashlytics.ndk)
            implementation(libs.sqldelight.android.driver)
            runtimeOnly(libs.maplibre.compose.runtime.vulkan.android)
        }
        iosMain.dependencies {
            implementation(libs.ktor.client.darwin)
            implementation(libs.sqldelight.native.driver)
        }
    }
}

// The shared suite is the only place the navigation, geometry and heading logic is tested, so make
// its results legible in a CI log rather than a silent pass whose test count nobody can see.
tasks.withType<Test>().configureEach {
    testLogging {
        showStandardStreams = true
        events("passed", "failed", "skipped")
    }
}

compose.resources {
    publicResClass = true
    packageOfResClass = "no.synth.where.resources"
}

sqldelight {
    databases {
        create("WhereDatabase") {
            packageName.set("no.synth.where.data.db")
            // Adopts an existing Room database, so the migration path (v1->v4, matching the old
            // Room ALTER TABLEs) is checked by explicit tests rather than SQLDelight .db snapshots.
            verifyMigrations.set(false)
        }
    }
}
