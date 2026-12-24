import java.io.OutputStream
import java.security.DigestInputStream
import org.gradle.api.artifacts.result.ResolvedArtifactResult
import java.net.URI
import java.security.MessageDigest
import java.util.HexFormat
import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.compose)
}

val keyDir = rootProject.file("signing/private/ytab")
android {
    namespace = "de.ytab.app"
    compileSdk {
        version = release(libs.versions.sdkMajor.get().toInt()) {
            minorApiLevel = libs.versions.sdkMinor.get().toInt()
        }
    }
    buildToolsVersion = libs.versions.buildTools.get()
    defaultConfig {
        applicationId = "de.ytab.app"
        minSdk = libs.versions.minSdk.get().toInt()
        targetSdk = 37
        versionCode = 24
        versionName = "0.11.5"
        ndk { abiFilters += "arm64-v8a" }
    }
    signingConfigs {
        if (keyDir.resolve("password").exists()) create("local") {
            storeFile = keyDir.resolve("release.p12")
            storePassword = keyDir.resolve("password").readText().trim()
            keyAlias = "ytab"
            keyPassword = storePassword
        }
    }
    buildTypes {
        debug { applicationIdSuffix = ".debug" }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            signingConfig = signingConfigs.findByName("local")
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "rules.pro")
        }
    }
    buildFeatures { compose = true }
    androidResources { localeFilters += listOf("de", "en", "es", "fr") }
    packaging { jniLibs.useLegacyPackaging = false }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
dependencies {
    implementation(libs.media3.datasource)
    implementation(project(":core-model"))
    implementation(project(":engine-playback"))
    implementation(libs.activity)
    implementation(libs.android.core)
    constraints { libs.bundles.runtimePins.get().forEach { implementation(it) } }
    implementation(libs.compose.ui)
    implementation(libs.compose.foundation)
    implementation(libs.compose.material)
    implementation(libs.compose.icons)
    implementation(libs.coil.compose)
    implementation(libs.coil.okhttp)
    implementation(libs.lifecycle.runtime)
    implementation(libs.lifecycle.viewmodel)
    implementation(libs.media3.ui)
    implementation(libs.media3.surface)
    testImplementation(libs.junit)
    testRuntimeOnly(libs.launcher)
}

// Keep cacheable artifact transforms independent of the Gradle script and Project.
object RuntimeArtifacts {
    private fun File.hasRuntimeContent(): Boolean = ZipFile(this).use { archive ->
        val entries = archive.entries().asSequence()
        if (entries.any { it.name.endsWith(".class") || it.name.startsWith("jni/") ||
                it.name.startsWith("assets/") || (it.name.startsWith("res/") && !it.isDirectory) }) return true
        val jar = archive.getEntry("classes.jar") ?: return false
        ZipInputStream(archive.getInputStream(jar)).use { classes ->
            generateSequence { classes.nextEntry }.any { it.name.endsWith(".class") }
        }
    }

    // These are the reviewed main artifact licenses. The bundled notices also cover embedded code.
    private fun ModuleComponentIdentifier.license(): String = when {
        group == "io.github.biolend83" && module == "castwire" -> "AGPL-3.0"
        group == "androidx.datastore" && module == "datastore-preferences-external-protobuf" -> "BSD-3-Clause"
        group.startsWith("androidx.") || group in setOf(
            "com.google.accompanist", "com.google.guava", "com.google.errorprone", "com.google.j2objc", "com.squareup.okhttp3", "com.squareup.okio",
            "io.coil-kt.coil3", "io.github.dokar3", "org.conscrypt", "org.jetbrains",
            "org.jetbrains.compose.foundation", "org.jetbrains.compose.ui", "org.jetbrains.kotlin",
            "org.jetbrains.kotlinx", "org.jspecify",
        ) -> "Apache-2.0"
        else -> error("Review license and notices for $displayName before packaging")
    }

    // AndroidX is addressed by build ID. Central may serve different binaries for one snapshot name.
    private fun File.sha256(): String {
        val digest = MessageDigest.getInstance("SHA-256")
        DigestInputStream(inputStream(), digest).use { it.transferTo(OutputStream.nullOutputStream()) }
        return HexFormat.of().formatHex(digest.digest())
    }

    fun index(artifacts: Set<ResolvedArtifactResult>, expected: String): List<String> {
        val mutableArtifacts = artifacts.mapNotNull { artifact ->
            val id = artifact.id.componentIdentifier as ModuleComponentIdentifier
            if (id.group.startsWith("androidx.") || !id.version.endsWith("-SNAPSHOT")) null
            else "${artifact.file.sha256()}  ${id.group}:${id.module}:${id.version}"
        }.sorted()
        check(mutableArtifacts == expected.trim().lines().filter(String::isNotBlank)) {
            "Review changed runtime snapshots before updating gradle/runtime-snapshots.sha256:\n" +
                mutableArtifacts.joinToString("\n")
        }
        return artifacts.filter { it.file.hasRuntimeContent() }.map { artifact ->
            val id = artifact.id.componentIdentifier as ModuleComponentIdentifier
            "${id.group}:${id.module}:${id.version}:${id.license()}"
        }.distinct().sorted()
    }
}

@CacheableTask
abstract class RuntimeIndex : DefaultTask() {
    @get:Input abstract val modules: ListProperty<String>
    @get:Input abstract val sourceUrl: Property<String>
    @get:InputFile @get:PathSensitive(PathSensitivity.NONE) abstract val gpl: RegularFileProperty
    @get:InputFile @get:PathSensitive(PathSensitivity.NONE) abstract val ejs: RegularFileProperty
    @get:InputDirectory @get:PathSensitive(PathSensitivity.RELATIVE) abstract val notices: DirectoryProperty
    @get:OutputDirectory abstract val assets: DirectoryProperty

    @TaskAction
    fun generate() {
        val root = assets.get().asFile.resolve("about")
        root.deleteRecursively()
        root.mkdirs()
        val source = sourceUrl.get()
        if (source.isNotEmpty()) {
            val url = URI(source)
            require(url.scheme == "https" && url.host != null && url.userInfo == null && url.query == null)
        }
        root.resolve("source.txt").writeText(source)
        root.resolve("modules.txt").writeText(modules.get().joinToString("\n"))
        val notice = notices.file("sources.tsv").get().asFile.readLines()
            .single { it.startsWith("OkHttp-PSL-NOTICE.txt\t") }.split('\t')[2]
        require(notice.startsWith("https://raw.githubusercontent.com/") && notice.endsWith("/NOTICE"))
        root.resolve("psl-source.txt").writeText(notice.removeSuffix("NOTICE") + "public_suffix_list.dat")
        gpl.get().asFile.copyTo(root.resolve("GPL-3.0.txt"))
        notices.asFileTree.matching { include("*.txt") }.forEach { it.copyTo(root.resolve(it.name)) }
        val header = ejs.get().asFile.readText().substringBefore("*/")
        require(header.startsWith("/*!") && header.length < 32768 && "Bundled dependencies:" in header)
        root.resolve("EJS-NOTICE.txt").writeText(
            header.lineSequence().drop(1).joinToString("\n") { it.removePrefix(" * ").removeSuffix(" *") }
        )
    }
}

androidComponents.onVariants { variant ->
    val resolved = configurations.named("${variant.name}RuntimeClasspath").get()
        .incoming.artifactView { componentFilter { it is ModuleComponentIdentifier } }.artifacts
    val pins = providers.fileContents(rootProject.layout.projectDirectory.file("gradle/runtime-snapshots.sha256")).asText
    val task = tasks.register<RuntimeIndex>("generate${variant.name.replaceFirstChar(Char::uppercaseChar)}RuntimeIndex") {
        modules.set(resolved.resolvedArtifacts.zip(pins) { artifacts, expected ->
            RuntimeArtifacts.index(artifacts, expected)
        })
        sourceUrl.set(providers.gradleProperty("ytabSourceUrl").orElse(""))
        gpl.set(rootProject.layout.projectDirectory.file("LICENSE"))
        ejs.set(rootProject.layout.projectDirectory.file("engine-youtube/src/main/assets/ejs/lib.min.js"))
        notices.set(rootProject.layout.projectDirectory.dir("docs/licenses"))
        assets.set(layout.buildDirectory.dir("generated/about/${variant.name}"))
    }
    variant.sources.assets?.addGeneratedSourceDirectory(task, RuntimeIndex::assets)
}

tasks.withType<Test>().configureEach { useJUnitPlatform() }
