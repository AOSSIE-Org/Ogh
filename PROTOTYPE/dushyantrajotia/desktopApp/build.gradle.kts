import java.net.URI
import java.util.Properties

plugins {
    kotlin("jvm")
    id("org.jetbrains.compose")
    id("org.jetbrains.kotlin.plugin.compose")
}

val appVersionName = providers.environmentVariable("APP_VERSION_NAME")
    .orElse("0.1.0")
    .get()

fun normalizePublicRepositoryUrl(raw: String): String {
    val trimmed = raw.trim().removeSuffix(".git").trimEnd('/')
    if (trimmed.isEmpty()) return ""
    if (trimmed.startsWith("git@")) {
        val (host, path) = trimmed.removePrefix("git@").split(":", limit = 2)
        return if (host.isNotBlank() && path.isNotBlank()) "https://$host/$path" else ""
    }
    return runCatching {
        val uri = URI(trimmed)
        val scheme = uri.scheme?.lowercase()
        val host = uri.host
        if (scheme !in setOf("http", "https", "ssh") || host.isNullOrBlank()) return@runCatching ""
        val targetScheme = if (scheme == "ssh") "https" else scheme
        val port = if (uri.port > 0 && scheme != "ssh") ":${uri.port}" else ""
        val path = uri.rawPath.orEmpty().removeSuffix(".git").trimEnd('/')
        "$targetScheme://$host$port$path"
    }.getOrDefault("")
}

val repositoryUrlFromGit = providers.exec {
    commandLine("git", "remote", "get-url", "origin")
    isIgnoreExitValue = true
}.standardOutput.asText.map(::normalizePublicRepositoryUrl).getOrElse("")

val appRepositoryUrl = providers.environmentVariable("APP_REPOSITORY_URL")
    .orElse(repositoryUrlFromGit)
    .map(::normalizePublicRepositoryUrl)
    .get()

val generatedResourcesDir = layout.buildDirectory.dir("generated/ogh-desktop/resources")

val generateDesktopBuildMetadata by tasks.registering {
    val outputDir = generatedResourcesDir
    inputs.property("versionName", appVersionName)
    inputs.property("repositoryUrl", appRepositoryUrl)
    outputs.dir(outputDir)
    doLast {
        val target = outputDir.get().file("ogh-desktop.properties").asFile
        target.parentFile.mkdirs()
        target.outputStream().use { fileOut ->
            Properties().apply {
                setProperty("versionName", appVersionName)
                setProperty("repositoryUrl", appRepositoryUrl)
            }.store(fileOut, "Generated Ogh desktop build metadata")
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

sourceSets {
    main {
        resources.srcDir(generatedResourcesDir)
    }
}

tasks.named("processResources") {
    dependsOn(generateDesktopBuildMetadata)
}

dependencies {
    implementation(project(":shared"))
    implementation(compose.desktop.currentOs)
    implementation("org.jetbrains.compose.material3:material3:1.11.0-alpha07")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-swing:1.11.0")

    testImplementation(kotlin("test"))
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.11.0")
}

compose.desktop {
    application {
        mainClass = "org.aossie.ogh.desktop.MainKt"
        nativeDistributions {
            packageName = "Ogh"
            packageVersion = appVersionName.substringBefore("-").ifBlank { "0.1.0" }
            description = "Local-first live streaming application"
            vendor = "AOSSIE"
        }
    }
}
