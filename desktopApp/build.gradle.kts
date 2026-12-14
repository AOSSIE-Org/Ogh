import java.util.Properties

plugins {
    kotlin("jvm")
    id("org.jetbrains.compose")
    id("org.jetbrains.kotlin.plugin.compose")
}

val appVersionName = providers.environmentVariable("APP_VERSION_NAME")
    .orElse("0.1.0")
    .get()

val repositoryUrlFromGit = providers.exec {
    commandLine("git", "remote", "get-url", "origin")
    isIgnoreExitValue = true
}.standardOutput.asText.map { raw ->
    val remote = raw.trim()
    if (remote.isEmpty()) {
        ""
    } else {
        when {
            remote.startsWith("git@") -> {
                val (host, path) = remote.removePrefix("git@").split(":", limit = 2)
                "https://$host/$path"
            }
            else -> remote
        }.removeSuffix(".git").trimEnd('/')
    }
}.getOrElse("")

val appRepositoryUrl = providers.environmentVariable("APP_REPOSITORY_URL")
    .orElse(repositoryUrlFromGit)
    .get()
    .trim()
    .removeSuffix(".git")
    .trimEnd('/')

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
