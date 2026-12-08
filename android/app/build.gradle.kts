import org.gradle.api.DefaultTask
import java.util.Properties
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.process.ExecOperations
import java.io.File
import javax.inject.Inject

plugins {
    alias(libs.plugins.android.application)
    // AGP 9 has built-in Kotlin: org.jetbrains.kotlin.android is deliberately NOT applied (README records this).
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

// ---------------------------------------------------------------------------------------------------------
// Rust JNI library: `cargo ndk` is called DIRECTLY (not through scripts/build-rust.sh: from PowerShell or an
// IDE `bash` can resolve to the WSL launcher). Gradle 9 has no `project.exec`, hence ExecOperations.
// -PskipRust=true skips it (CI without Rust; the app then fails at loadLibrary on a device, which
// OpenTalkApp catches; no unit test loads the native library).
// -PrustAbis=arm64-v8a,x86_64,armeabi-v7a selects the ABIs (default arm64-v8a,x86_64).
// ---------------------------------------------------------------------------------------------------------
abstract class BuildRustJni @Inject constructor(private val exec: ExecOperations) : DefaultTask() {
    /** android/rust sources, desktop core sources the crate includes with #[path], and Cargo.lock. */
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val sources: ConfigurableFileCollection

    @get:Input
    abstract val abis: ListProperty<String>

    @get:Input
    abstract val ndkDir: Property<String>

    @get:Input
    abstract val skip: Property<Boolean>

    /** Extra directories (cargo's linker toolchain, e.g. a MinGW `bin` on Windows) put in front of PATH, `File.pathSeparator` separated. */
    @get:Input
    abstract val extraToolPath: Property<String>

    @get:Internal
    abstract val rustDir: DirectoryProperty

    @get:Internal
    abstract val cargoTargetDir: DirectoryProperty

    @get:OutputDirectory
    abstract val outDir: DirectoryProperty

    @TaskAction
    fun build() {
        if (skip.get()) {
            logger.lifecycle("buildRustJni skipped (-PskipRust=true)")
            return
        }
        val home = File(System.getProperty("user.home"))
        val cargoBin = File(home, ".cargo/bin")
        val extraPath = (listOf(cargoBin) + extraToolPath.get().split(File.pathSeparator).filter { it.isNotBlank() }.map(::File))
            .filter { it.isDirectory }
            .joinToString(File.pathSeparator) { it.absolutePath }
        val exe = listOf("cargo.exe", "cargo").map { File(cargoBin, it) }.firstOrNull { it.isFile }?.absolutePath ?: "cargo"
        val args = mutableListOf(exe, "ndk")
        abis.get().forEach { args += listOf("-t", it) }
        args += listOf("-o", outDir.get().asFile.absolutePath, "build", "--release")
        exec.exec {
            workingDir = rustDir.get().asFile
            commandLine(args)
            val path = System.getenv("PATH") ?: ""
            environment("PATH", if (extraPath.isEmpty()) path else extraPath + File.pathSeparator + path)
            environment("ANDROID_NDK_HOME", ndkDir.get())
            environment("CARGO_TARGET_DIR", cargoTargetDir.get().asFile.absolutePath)
        }
    }
}

val skipRust = providers.gradleProperty("skipRust").map { it.toBoolean() }.orElse(false)
val rustAbis = providers.gradleProperty("rustAbis").map { it.split(",").map(String::trim).filter(String::isNotEmpty) }
    .orElse(listOf("arm64-v8a", "x86_64"))
val repoRoot = rootProject.layout.projectDirectory.dir("..")

val buildRustJni = tasks.register<BuildRustJni>("buildRustJni") {
    group = "build"
    description = "Builds libopentalk_android.so for the selected ABIs with cargo ndk"
    rustDir.set(rootProject.layout.projectDirectory.dir("rust"))
    sources.from(
        rootProject.fileTree("rust") {
            exclude("target/**", "jniLibs/**")
        },
        repoRoot.dir("src/core").asFileTree,
        repoRoot.dir("src/llm").asFileTree,
        repoRoot.file("src/stt/registry.rs"),
    )
    abis.set(rustAbis)
    skip.set(skipRust)
    // -PrustExtraPath=<dir>[;<dir>] or the OPENTALK_RUST_EXTRA_PATH environment variable (see android/README.md); the
    // inherited PATH is used as is when neither is set.
    extraToolPath.set(providers.gradleProperty("rustExtraPath").orElse(providers.environmentVariable("OPENTALK_RUST_EXTRA_PATH")).orElse(""))
    cargoTargetDir.set(layout.buildDirectory.dir("rust-target"))
    outDir.set(layout.buildDirectory.dir("rustJniLibs"))
}

// Release signing: read from the git-ignored `keystore.properties` next to settings.gradle.kts (see README "Install on a
// phone"). Without it the release APK stays unsigned.
val releaseSigning: Properties? = rootProject.file("keystore.properties").takeIf { it.isFile }?.let { f ->
    Properties().apply { f.inputStream().use { load(it) } }
}

android {
    namespace = "com.opentalk.android"
    compileSdk = 36
    ndkVersion = "28.2.13676358"

    defaultConfig {
        applicationId = "com.opentalk.android"
        minSdk = 29
        targetSdk = 36
        versionCode = 1
        versionName = "0.1.0"
        ndk { abiFilters += rustAbis.get() }
        vectorDrawables.useSupportLibrary = false
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    signingConfigs {
        if (releaseSigning != null) {
            create("release") {
                storeFile = file(releaseSigning.getProperty("storeFile"))
                storePassword = releaseSigning.getProperty("storePassword")
                keyAlias = releaseSigning.getProperty("keyAlias")
                keyPassword = releaseSigning.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            if (releaseSigning != null) signingConfig = signingConfigs.getByName("release")
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    packaging {
        jniLibs.useLegacyPackaging = false // uncompressed + 16 KB aligned
        resources.excludes += setOf("/META-INF/{AL2.0,LGPL2.1}", "/META-INF/LICENSE*", "/META-INF/DEPENDENCIES")
    }

    lint {
        abortOnError = true
        checkDependencies = false
        warningsAsErrors = false
        lintConfig = file("lint.xml")
    }

    testOptions {
        unitTests {
            isReturnDefaultValues = false
            isIncludeAndroidResources = true
            all {
                it.maxHeapSize = "1g"
                it.systemProperty("opentalk.testdata", rootProject.file("testdata").absolutePath)
                it.systemProperty("opentalk.repoRoot", rootProject.file("..").absolutePath)
            }
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
        freeCompilerArgs.addAll("-opt-in=kotlin.RequiresOptIn", "-jvm-default=enable")
    }
}

androidComponents {
    onVariants { variant ->
        // The supported AGP 9 path: the generated directory carries the task dependency by itself.
        variant.sources.jniLibs?.addGeneratedSourceDirectory(buildRustJni, BuildRustJni::outDir)
    }
}

buildRustJni.configure {
    ndkDir.set(androidComponents.sdkComponents.ndkDirectory.map { it.asFile.absolutePath })
}

// Lint-style guard (PLAN 4.10): only LogcatSink.kt may touch android.util.Log / println.
val checkNoRawLog = tasks.register("checkNoRawLog") {
    group = "verification"
    description = "Fails when any Kotlin file except LogcatSink.kt uses android.util.Log or println("
    val sources = layout.projectDirectory.dir("src").asFileTree.matching { include("**/*.kt") }
    inputs.files(sources)
    doLast {
        val offenders = sources.files.filter { it.name != "LogcatSink.kt" }.filter { f ->
            f.readLines().any { line ->
                val code = line.trim()
                !code.startsWith("//") && !code.startsWith("*") && !code.startsWith("/*") &&
                    (Regex("""(^|[^A-Za-z0-9_.])android\.util\.Log""").containsMatchIn(code) || Regex("""(^|[^A-Za-z0-9_.])println\(""").containsMatchIn(code))
            }
        }
        if (offenders.isNotEmpty()) {
            throw GradleException(
                "android.util.Log / println( is only allowed in LogcatSink.kt (use OtLog):\n" +
                    offenders.joinToString("\n") { " - ${it.relativeTo(projectDir)}" },
            )
        }
    }
}
tasks.matching { it.name == "check" }.configureEach { dependsOn(checkNoRawLog) }

dependencies {
    val composeBom = platform(libs.compose.bom)
    implementation(composeBom)
    androidTestImplementation(composeBom)
    implementation(libs.compose.ui)
    implementation(libs.compose.ui.graphics)
    implementation(libs.compose.ui.tooling.preview)
    implementation(libs.compose.foundation)
    implementation(libs.compose.material3)
    implementation(libs.compose.material.icons.extended)
    debugImplementation(libs.compose.ui.tooling)

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.lifecycle.service)
    implementation(libs.androidx.navigation.compose)
    implementation(libs.androidx.dynamicanimation)

    implementation(libs.okhttp)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.okhttp.mockwebserver3)
    testImplementation(libs.okhttp.mockwebserver3.junit4)
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.test.core)
    testImplementation(libs.androidx.test.ext.junit)
}
