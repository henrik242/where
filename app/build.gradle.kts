import com.android.build.api.instrumentation.AsmClassVisitorFactory
import com.android.build.api.instrumentation.ClassContext
import com.android.build.api.instrumentation.ClassData
import com.android.build.api.instrumentation.InstrumentationParameters
import com.android.build.api.instrumentation.InstrumentationScope
import java.time.LocalDate
import java.util.Properties
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.google.services)
    alias(libs.plugins.firebase.crashlytics)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

// CI checks out a pull request as GitHub's own merge commit, so plain HEAD stamps the build with a
// sha that exists on no branch: `git show` cannot find it, and neither can anyone reading it off a
// crash report or a screenshot. BUILD_GIT_SHA lets the workflow name the commit that was actually
// pushed instead. Unset locally, where HEAD is already the right answer.
val describedGitRef = providers.environmentVariable("BUILD_GIT_SHA")
    .orNull?.trim()?.takeIf { it.isNotEmpty() } ?: "HEAD"

val gitCommitCount = providers.exec {
    commandLine("git", "rev-list", "--count", describedGitRef)
}.standardOutput.asText.map { it.trim().ifEmpty { "0" } }.orElse("0")

val gitShortSha = providers.exec {
    commandLine("git", "rev-parse", "--short", describedGitRef)
}.standardOutput.asText.map { it.trim().ifEmpty { "unknown" } }.orElse("unknown")

android {
    namespace = "no.synth.where"
    compileSdk {
        version = release(37) { minorApiLevel = 1 }
    }

    signingConfigs {
        getByName("debug") {
            // CI runners are ephemeral, so AGP would generate a fresh debug keystore every run and
            // installs over an earlier CI build would fail. Use a fixed keystore when one is
            // provided. Local builds set nothing and keep AGP's own ~/.android/debug.keystore.
            val debugStore = System.getenv("DEBUG_STORE_FILE")?.let { rootProject.file(it) }
            val debugStorePassword = System.getenv("DEBUG_STORE_PASSWORD")
            val debugKeyAlias = System.getenv("DEBUG_KEY_ALIAS")
            val debugKeyPassword = System.getenv("DEBUG_KEY_PASSWORD")

            if (debugStore != null) {
                // Asking for a fixed keystore and not getting one is an error, not a fallback:
                // silently signing with a generated key produces an APK that looks fine and then
                // refuses to install over any other build.
                val missing = buildList {
                    if (!debugStore.exists()) add("DEBUG_STORE_FILE (${debugStore.path} does not exist)")
                    if (debugStorePassword.isNullOrBlank()) add("DEBUG_STORE_PASSWORD")
                    if (debugKeyAlias.isNullOrBlank()) add("DEBUG_KEY_ALIAS")
                    if (debugKeyPassword.isNullOrBlank()) add("DEBUG_KEY_PASSWORD")
                }
                if (missing.isNotEmpty()) {
                    error("DEBUG_STORE_FILE is set, so debug builds must use that keystore, but " +
                        "these are missing or empty: ${missing.joinToString(", ")}")
                }
                storeFile = debugStore
                storePassword = debugStorePassword
                keyAlias = debugKeyAlias
                keyPassword = debugKeyPassword
            }
        }

        create("release") {
            val localProperties = Properties()
            val localPropertiesFile = rootProject.file("local.properties")
            if (localPropertiesFile.exists()) {
                localProperties.load(localPropertiesFile.inputStream())
            }

            val storeFile = System.getenv("SIGNING_STORE_FILE")?.let { rootProject.file(it) }
                ?: localProperties.getProperty("SIGNING_STORE_FILE")?.let { rootProject.file(it) }
            val storePassword = System.getenv("SIGNING_STORE_PASSWORD")
                ?: localProperties.getProperty("SIGNING_STORE_PASSWORD")
            val keyAlias = System.getenv("SIGNING_KEY_ALIAS")
                ?: localProperties.getProperty("SIGNING_KEY_ALIAS")
            val keyPassword = System.getenv("SIGNING_KEY_PASSWORD")
                ?: localProperties.getProperty("SIGNING_KEY_PASSWORD")

            if (storeFile?.exists() == true && !storePassword.isNullOrBlank() && !keyAlias.isNullOrBlank() && !keyPassword.isNullOrBlank()) {
                this.storeFile = storeFile
                this.storePassword = storePassword
                this.keyAlias = keyAlias
                this.keyPassword = keyPassword
            }
        }
    }

    defaultConfig {
        applicationId = "no.synth.where"
        minSdk = 33
        // Do not remove targetSdk: without it AGP silently falls back to minSdk, which drops
        // newer platform battery protections (e.g. the Android 15 dataSync 6h cap).
        targetSdk = 37

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        val commitCount = gitCommitCount.get()
        val shortSha = gitShortSha.get()
        val buildDate = LocalDate.now().toString()

        versionCode = commitCount.toInt()
        versionName = "$commitCount.$shortSha $buildDate"

        buildConfigField("String", "GIT_COMMIT_COUNT", "\"$commitCount\"")
        buildConfigField("String", "GIT_SHORT_SHA", "\"$shortSha\"")
        buildConfigField("String", "BUILD_DATE", "\"$buildDate\"")
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
            signingConfig = signingConfigs.getByName("debug")
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            signingConfig = signingConfigs.getByName("release")
            ndk {
                debugSymbolLevel = "FULL"
            }
            // Upload native symbols to Crashlytics so NDK crash traces are symbolicated.
            configure<com.google.firebase.crashlytics.buildtools.gradle.CrashlyticsExtension> {
                nativeSymbolUploadEnabled = true
            }
        }
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }
    lint {
        abortOnError = false
    }
    testOptions {
        unitTests.isReturnDefaultValues = true
        unitTests.isIncludeAndroidResources = true
        unitTests.all { test ->
            test.testLogging {
                showStandardStreams = true
                events("passed", "failed", "skipped")
            }
            test.exclude("no/synth/where/integration/**")
        }
    }
}

// androidx.core 1.18+ calls WindowInsets.Type.systemOverlays() whenever insets are created, which
// crashes on devices that report API 34 but lack the method. Route the call through a guard.
abstract class SystemOverlaysGuard : AsmClassVisitorFactory<InstrumentationParameters.None> {
    override fun isInstrumentable(classData: ClassData) =
        classData.className == "androidx.core.view.WindowInsetsCompat\$TypeImpl34"

    override fun createClassVisitor(classContext: ClassContext, nextClassVisitor: ClassVisitor) =
        object : ClassVisitor(Opcodes.ASM9, nextClassVisitor) {
            override fun visitMethod(
                access: Int, name: String?, descriptor: String?, signature: String?, exceptions: Array<out String>?,
            ) = object : MethodVisitor(Opcodes.ASM9, super.visitMethod(access, name, descriptor, signature, exceptions)) {
                override fun visitMethodInsn(opcode: Int, owner: String, name: String, desc: String, isItf: Boolean) {
                    val guarded = owner == "android/view/WindowInsets\$Type" && name == "systemOverlays"
                    val target = if (guarded) "no/synth/where/compat/WindowInsetsTypeCompat" else owner
                    super.visitMethodInsn(opcode, target, name, desc, isItf)
                }
            }
        }
}

androidComponents {
    onVariants { variant ->
        variant.instrumentation.transformClassesWith(SystemOverlaysGuard::class.java, InstrumentationScope.ALL) {}
    }
}

afterEvaluate {
    val debugUnitTest = tasks.named<Test>("testDebugUnitTest").get()
    tasks.register<Test>("integrationTest") {
        group = "verification"
        description = "Runs integration tests against the real remote services"
        dependsOn("compileDebugUnitTestKotlin")
        testClassesDirs = debugUnitTest.testClassesDirs
        classpath = debugUnitTest.classpath
        filter { includeTestsMatching("no.synth.where.integration.*") }
        outputs.upToDateWhen { false }
        testLogging {
            showStandardStreams = true
            events("passed", "failed", "skipped")
        }
    }
}

// Installs and launches on one device: ANDROID_SERIAL, else the first USB device, else any device.
tasks.register("runDebug") {
    group = "install"
    dependsOn("assembleDebug")
    val adbPath = androidComponents.sdkComponents.adb.map { it.asFile.path }
    val apk = layout.buildDirectory.file("outputs/apk/debug/app-debug.apk")
    val serialEnv = providers.environmentVariable("ANDROID_SERIAL")
    doLast {
        fun adb(vararg args: String) = ProcessBuilder(adbPath.get(), *args).redirectErrorStream(true).start()
            .run { inputStream.bufferedReader().readText().also { check(waitFor() == 0) { it } } }
        val devices = adb("devices", "-l").lines().filter { " device " in it }
        val serial = serialEnv.orNull
            ?: (devices.find { "usb:" in it } ?: devices.firstOrNull() ?: error("No device")).substringBefore(" ")
        adb("-s", serial, "install", "-r", "-d", apk.get().asFile.path)
        adb("-s", serial, "shell", "am", "start", "-n", "no.synth.where.debug/no.synth.where.MainActivity")
    }
}

dependencies {
    implementation(project(":shared"))
    runtimeOnly(libs.maplibre.compose.runtime.vulkan.android)

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.browser)
    implementation(libs.material)
    implementation(libs.androidx.activity.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.ui)
    implementation(libs.androidx.ui.graphics)
    implementation(libs.androidx.ui.tooling.preview)
    implementation(libs.androidx.material3)
    // Shared brings in the JetBrains navigation redirect; this pins Android to the newer androidx patch.
    implementation(libs.androidx.navigation.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.play.services.location)
    implementation(libs.sqldelight.android.driver)
    debugImplementation(libs.androidx.ui.tooling)
    testImplementation(libs.junit)
    testImplementation(libs.ktor.client.mock)
    testImplementation(libs.androidx.ui.test.junit4)
    testImplementation(libs.robolectric)
    testImplementation(libs.mockk)
    testImplementation(libs.mockk.android)
    debugImplementation(libs.androidx.ui.test.manifest)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)
    testImplementation(libs.androidx.core)
}
