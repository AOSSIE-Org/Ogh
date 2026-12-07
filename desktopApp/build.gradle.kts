import org.jetbrains.compose.desktop.application.dsl.TargetFormat

plugins {
    kotlin("jvm")
    id("org.jetbrains.compose")
    id("org.jetbrains.kotlin.plugin.compose")
}

val appVersionName = providers.environmentVariable("APP_VERSION_NAME")
    .orElse("0.1.0")
    .get()
val desktopPackageVersion = Regex("""\d+\.\d+\.\d+""")
    .find(appVersionName.removePrefix("v"))
    ?.value
    ?: "0.1.0"

val repositoryUrlFromGit = providers.exec {
    commandLine("git", "remote", "get-url", "origin")
    isIgnoreExitValue = true
}.standardOutput.asText.map { raw ->
    val remote = raw.trim()
    when {
        remote.isEmpty() -> ""
        remote.startsWith("git@") -> {
            val (host, path) = remote.removePrefix("git@").split(":", limit = 2)
            "https://$host/$path"
        }
        else -> remote
    }.removeSuffix(".git").trimEnd('/')
}

val buildMetadataDir = layout.buildDirectory.dir("generated/source/metadata/kotlin")

val generateBuildMetadata by tasks.registering {
    val versionProp = providers.provider { appVersionName }
    val repoUrlProp = providers.environmentVariable("APP_REPOSITORY_URL")
        .map { it.trim().trimEnd('/') }
        .orElse(repositoryUrlFromGit)
        .orElse("")
    inputs.property("versionName", versionProp)
    inputs.property("repoUrl", repoUrlProp)
    outputs.dir(buildMetadataDir)

    doLast {
        val outDir = buildMetadataDir.get().asFile.resolve("org/aossie/ogh/desktop")
        outDir.mkdirs()
        fun escapeKotlinString(value: String): String = value
            .replace("\\", "\\\\")
            .replace("\"", "\\\"")
            .replace("$", "\\$")
        val version = escapeKotlinString(versionProp.get())
        val repoUrl = escapeKotlinString(repoUrlProp.get())
        outDir.resolve("BuildMetadata.kt").writeText(
            """
            package org.aossie.ogh.desktop

            internal object BuildMetadata {
                const val VERSION_NAME: String = "$version"
                const val REPO_URL: String = "$repoUrl"
            }
            """.trimIndent() + "\n",
        )
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
    sourceSets.main {
        kotlin.srcDir(generateBuildMetadata.map { buildMetadataDir })
    }
}

dependencies {
    implementation(project(":shared"))
    implementation(compose.desktop.currentOs)
    implementation("org.jetbrains.compose.material3:material3:1.11.0-alpha07")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-swing:1.11.0")
    implementation("org.json:json:20260522")

    testImplementation(kotlin("test"))
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.11.0")
}

compose.desktop {
    application {
        mainClass = "org.aossie.ogh.desktop.MainKt"

        nativeDistributions {
            targetFormats(TargetFormat.Deb, TargetFormat.AppImage, TargetFormat.Dmg, TargetFormat.Msi)
            packageName = "Ogh"
            packageVersion = desktopPackageVersion
            description = "Local-first cross-platform live streaming application"
            vendor = "AOSSIE"
        }
    }
}
