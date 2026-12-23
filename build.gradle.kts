// The Python plugin: Python on the device, shipped as its own Android app.
//
// It carries a CPython that RUNS on Android (tools/python-runtime), one set of libraries per ABI. Those bytes are
// NOT in this repository: `tools/python-runtime/fetch-python-android.sh` stages them, and this module packages
// whatever that left behind, as one APK per ABI that has anything staged. Building without them produces an APK
// that installs and reports "no Python for this device".
import java.util.Properties

plugins {
    // Puts the Kotlin Gradle plugin on the classpath at CodeAssist's Kotlin version; AGP's built-in Kotlin
    // compiles with it. The SPI jars carry that version's metadata, which an older compiler rejects.
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.android.application)
    // The packages screen is a @Composable.
    alias(libs.plugins.kotlin.compose)
}

/** Where `fetch-python-android.sh` put its output. Override with `-Ppython.runtime.dir=...`. */
val runtimeOut: File = providers.gradleProperty("python.runtime.dir").orNull?.let(::File)
    ?: rootProject.file("tools/python-runtime/build/out")
val runtimeLibs = File(runtimeOut, "jniLibs")
val generatedAssetsDir: File = layout.buildDirectory.dir("generated/python/assets").get().asFile

/** The ABIs Python was staged for; python.org builds these two. `-Ppython.abis=arm64-v8a` narrows the set. */
val allAbis = listOf("arm64-v8a", "x86_64")
val stagedAbis: List<String> = (providers.gradleProperty("python.abis").orNull
    ?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() } ?: allAbis)
    .filter { File(runtimeLibs, "$it/libpythonlaunch.so").isFile }

/**
 * Packs one staged directory into an archive the plugin reads back through its classloader, which can open a
 * named entry but cannot list a directory. Assets are not split by ABI, so every APK carries both ABIs' modules
 * (about 2 MB for the one it does not use) and the plugin unpacks the one matching the device.
 */
fun packAssets(taskName: String, dir: String) = tasks.register<Zip>(taskName) {
    from(File(runtimeOut, "assets/$dir"))
    archiveFileName.set("python-$dir.zip")
    destinationDirectory.set(generatedAssetsDir)
    // Stored: the APK compresses its own entries.
    entryCompression = ZipEntryCompression.STORED
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
    onlyIf {
        File(runtimeOut, "assets/$dir").isDirectory.also {
            if (!it) logger.warn("No Python at $runtimeOut -- run tools/python-runtime/fetch-python-android.sh first.")
        }
    }
}

val packTasks = listOf(packAssets("packPythonCommon", "common")) +
    allAbis.map { packAssets("packPython_$it", it) }

android {
    namespace = "dev.codeassist.python"
    compileSdk = 36

    defaultConfig {
        applicationId = "dev.codeassist.python"
        // The IDE's own floor: this code runs inside the IDE's process.
        minSdk = 26
        targetSdk = 36
        versionCode = 2
        versionName = "1.1.0"
    }

    // Signed with the IDE's upload key when one is configured (a gitignored keystore.properties at the repo
    // root), as the other plugins are; with none the release variant is left unsigned.
    signingConfigs {
        val keystoreProps = Properties().apply {
            val f = rootProject.file("keystore.properties")
            if (f.exists()) f.inputStream().use { load(it) }
        }
        fun signingValue(key: String, name: String): String? =
            keystoreProps.getProperty(key) ?: (findProperty(name) as String?) ?: System.getenv(name)

        val storeFileResolved = signingValue("storeFile", "RELEASE_STORE_FILE")?.let { rootProject.file(it) }
        if (storeFileResolved != null && storeFileResolved.exists()) {
            create("release") {
                storeFile = storeFileResolved
                storePassword = signingValue("storePassword", "RELEASE_STORE_PASSWORD")
                keyAlias = signingValue("keyAlias", "RELEASE_KEY_ALIAS")
                keyPassword = signingValue("keyPassword", "RELEASE_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        // Never minify a plugin: the IDE loads the entry points by the names in the packaged manifest.
        getByName("debug") { isMinifyEnabled = false }
        getByName("release") {
            isMinifyEnabled = false
            signingConfig = signingConfigs.findByName("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    // A separate APK for each ABI that has Python staged, named like `python-plugin-arm64-v8a-debug.apk`.
    splits {
        abi {
            isEnable = stagedAbis.isNotEmpty()
            reset()
            include(*stagedAbis.toTypedArray())
            isUniversalApk = providers.gradleProperty("python.universalApk").isPresent
        }
    }

    sourceSets["main"].jniLibs.srcDir(runtimeLibs)
    // Produced by the pack tasks. AGP refuses a Provider here, so the ordering is a task dependency below.
    sourceSets["main"].assets.srcDir(generatedAssetsDir)

    packaging {
        jniLibs {
            // The interpreter has to exist as a FILE to be run: left in the APK it is mapped straight out of the
            // archive, which gives a child process nothing to exec.
            useLegacyPackaging = true
            keepDebugSymbols += "**/*.so"
        }
    }
}

tasks.named("preBuild") { dependsOn(packTasks) }

// JUnit 5, like the rest of this build. AGP defaults a unit test task to JUnit 4.
tasks.withType<Test>().configureEach { useJUnitPlatform() }

dependencies {
    // The SPI and the Kotlin, coroutines and Compose versions the IDE provides, as one coordinate.
    compileOnly(platform(libs.codeassist.plugin.bom))
    testImplementation(platform(libs.codeassist.plugin.bom))
    // Compiled against, never bundled: the IDE's classloader is the parent of the plugin's.
    val spi = listOf(
        "plugin-api", "plugin-ui-api", "platform-core", "build-api", "language-api", "lsp-api", "analysis-api",
        "project-model-api", "vfs-api",
    )
    for (module in spi) {
        compileOnly("com.github.tyron12233.CodeAssist:$module")
        testImplementation("com.github.tyron12233.CodeAssist:$module")
    }
    compileOnly(libs.kotlinx.coroutines.core)
    compileOnly(libs.androidx.compose.runtime)
    compileOnly(libs.androidx.compose.foundation)
    compileOnly(libs.androidx.compose.ui)
    compileOnly(libs.androidx.compose.material3)

    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
    testImplementation(libs.kotlinx.coroutines.core)
    // Android's own org.json is a stub in a unit test.
    testImplementation(libs.org.json)
    // The Compose compiler insists on a runtime wherever it compiles, test sources included.
    testImplementation(libs.androidx.compose.runtime)
}

// As CodeAssist compiles its own Kotlin: against the JDK 17 API, which is what ART offers a plugin.
tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>().configureEach {
    compilerOptions { freeCompilerArgs.add("-Xjdk-release=17") }
}
