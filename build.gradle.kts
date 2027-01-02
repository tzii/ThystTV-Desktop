import org.jetbrains.compose.desktop.application.dsl.TargetFormat
import org.apache.tools.ant.filters.FixCrLfFilter
import org.gradle.api.tasks.bundling.Zip

plugins {
    kotlin("jvm") version "2.5.0"
    kotlin("plugin.compose") version "2.5.0"
    id("org.jetbrains.compose") version "1.13.0"
}
version = "0.10.0"
kotlin { jvmToolchain(21) }

val windows = configurations.create("windowsRuntime") {
    isCanBeConsumed = false
    isCanBeResolved = true
    extendsFrom(configurations.implementation.get())
    val base = configurations.runtimeClasspath.get().attributes
    base.keySet().forEach { key ->
        @Suppress("UNCHECKED_CAST")
        val typed = key as org.gradle.api.attributes.Attribute<Any>
        base.getAttribute(typed)?.let { attributes.attribute(typed, it) }
    }
}

configurations.configureEach {
    exclude(group = "org.jetbrains.skiko", module = "skiko-awt-runtime-all")
    exclude(group = "org.jetbrains.compose.material", module = "material-icons-extended")
    exclude(group = "org.jetbrains.compose.material", module = "material-icons-extended-desktop")
}

dependencies {
    implementation("org.jetbrains.compose.foundation:foundation-desktop:1.13.0")
    implementation("org.jetbrains.compose.material3:material3-desktop:1.13.0")
    implementation("org.jetbrains.compose.ui:ui-desktop:1.13.0")
    implementation("org.openani.mediamp:mediamp-mpv:0.6.0")
    implementation("net.java.dev.jna:jna:5.19.1")
    implementation("net.java.dev.jna:jna-platform:5.19.1")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.13.0")
    val os = System.getProperty("os.name").lowercase()
    val platform = when {
        os.startsWith("windows") -> "windows-x64"
        os.startsWith("linux") -> "linux-x64"
        else -> error("First spike supports Windows and Linux x64 build hosts")
    }
    runtimeOnly("org.jetbrains.compose.desktop:desktop-jvm-$platform:1.13.0")
    runtimeOnly("org.jetbrains.skiko:skiko-awt-runtime-$platform:0.156.1")
    runtimeOnly("org.openani.mediamp:mediamp-mpv-runtime-$platform:0.6.0")
    add(windows.name, "org.jetbrains.compose.desktop:desktop-jvm-windows-x64:1.13.0")
    add(windows.name, "org.jetbrains.skiko:skiko-awt-runtime-windows-x64:0.156.1")
    add(windows.name, "org.openani.mediamp:mediamp-mpv-runtime-windows-x64:0.6.0")
    testImplementation(kotlin("test"))
}

compose.desktop {
    application {
        mainClass = "thysttv.MainKt"
        jvmArgs += "-Dskiko.rendering.windows.direct3DSynchronousLiveResize=true"
        nativeDistributions {
            targetFormats(TargetFormat.Msi)
            packageName = "ThystTV Desktop"
            packageVersion = project.version.toString()
            modules("java.desktop", "java.logging", "java.management", "java.net.http", "jdk.crypto.ec", "jdk.httpserver", "jdk.management", "jdk.unsupported")
        }
    }
}

tasks.processResources {
    val version = project.version.toString()
    inputs.property("version", version)
    filesMatching("thysttv-version.txt") { expand("version" to version) }
}

// mpv and FFmpeg from MediaMP, with the two FFmpeg files of player-libs/build.sh in place of its own.
val ownPlayerFiles = layout.buildDirectory.dir("player-libs")
fun isPlayerRuntime(file: File) = file.name.startsWith("mediamp-mpv-runtime-")
val windowsPlayer = tasks.register<Sync>("windowsPlayer") {
    into(layout.buildDirectory.dir("player"))
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE // The first one stays.
    from(ownPlayerFiles) { include("avcodec-62.dll", "avfilter-11.dll", "FFMPEG-LICENSE.txt", "DAV1D-LICENSE.txt") }
    from(windows.elements.map { files -> files.map { it.asFile }.filter(::isPlayerRuntime).map(::zipTree) }) { include("*.dll") }
}

tasks.register<Zip>("windowsPortable") {
    dependsOn(tasks.jar)
    doFirst {
        val missing = listOf("avcodec-62.dll", "avfilter-11.dll").filterNot { ownPlayerFiles.get().file(it).asFile.isFile }
        require(missing.isEmpty()) { "build/player-libs needs $missing. Build them with player-libs/build.sh, or download \"player-libs\" from a CI run." }
    }
    archiveFileName.set("ThystTV-Desktop-$version-Windows-x64-preview.zip")
    into("ThystTV Desktop") {
        from(tasks.jar) { into("app") }
        val artifacts = windows.incoming.artifacts.resolvedArtifacts
        fun isAndroidx(artifact: org.gradle.api.artifacts.result.ResolvedArtifactResult): Boolean =
            (artifact.id.componentIdentifier as? org.gradle.api.artifacts.component.ModuleComponentIdentifier)
                ?.group?.startsWith("androidx.") == true
        // AndroidX runtime and JetBrains metadata-forwarder jars can share a filename.
        from(artifacts.map { it.filterNot(::isAndroidx).map { artifact -> artifact.file }.filterNot(::isPlayerRuntime) }) { into("app") }
        from(windowsPlayer) { into("player") }
        from(artifacts.map { it.filter(::isAndroidx).map { artifact -> artifact.file } }) {
            into("app")
            rename { name -> "androidx-$name" }
        }
        providers.gradleProperty("windowsPlayerHostDir").orNull?.let { dir ->
            require(file("$dir/ThystTV.PlayerHost.exe").isFile) { "windowsPlayerHostDir must contain the Windows player host" }
            from(dir) { into("player-host"); exclude("**/*.pdb") }
        }
        // cmd.exe can miss labels in files with Unix line endings.
        fun CopySpec.windowsLines() = filter(mapOf("eol" to FixCrLfFilter.CrLf.newInstance("crlf")), FixCrLfFilter::class.java)
        from(files("packaging/Start-ThystTV.cmd", "packaging/Measure-ThystTV.ps1")) { windowsLines() }
        from("packaging/install-update.cmd") { into("app"); windowsLines() }
        from("LICENSE", "README.md", "THIRD-PARTY.md", "ANDROID-PARITY.md", "WINDOWS-QA.md", "PERFORMANCE-QA.md")
        providers.gradleProperty("windowsJreDir").orNull?.let { dir ->
            require(file("$dir/bin/java.exe").isFile) { "windowsJreDir must point to a Windows JRE root" }
            from(dir) { into("runtime") }
        }
    }
}

val onWindows = System.getProperty("os.name").startsWith("Windows")
tasks.withType<JavaExec>().configureEach {
    if (onWindows) {
        dependsOn(windowsPlayer)
        systemProperty("thysttv.player", layout.buildDirectory.dir("player").get().asFile.absolutePath)
    }
}

tasks.test {
    if (onWindows) {
        dependsOn(windowsPlayer)
        systemProperty("thysttv.player", layout.buildDirectory.dir("player").get().asFile.absolutePath)
    }
    // Classes are independent; each fork gets its own JVM and Skiko cache.
    maxParallelForks = (Runtime.getRuntime().availableProcessors() / 4).coerceIn(1, 4)
    maxHeapSize = "768m"
    inputs.property("nativeSmoke", providers.environmentVariable("THYSTTV_NATIVE_SMOKE").orElse("0"))
    inputs.property("liveSmoke", providers.environmentVariable("THYSTTV_LIVE_SMOKE").orElse("0"))
    inputs.property("playerHostSmoke", providers.environmentVariable("THYSTTV_PLAYER_HOST").orElse(""))
    systemProperty("jdk.http.auth.tunneling.disabledSchemes", "") // As main() does.
    systemProperty("skiko.data.path", layout.buildDirectory.dir("test-skiko").get().asFile.absolutePath)
}
