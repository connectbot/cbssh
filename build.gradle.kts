/*
 * Copyright 2019 Kenny Root
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

import net.researchgate.release.ReleaseExtension
import org.gradle.api.tasks.SourceSetContainer
import org.gradle.api.tasks.testing.Test

plugins {
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.dokka) apply false
    alias(libs.plugins.spotless)
    alias(libs.plugins.release)
    alias(libs.plugins.publish) apply false
    alias(libs.plugins.kover)
    alias(libs.plugins.cyclonedx)
    alias(libs.plugins.sonarqube)
}

allprojects {
    group = "org.connectbot.sshlib"

    repositories {
        google()
        mavenCentral()
    }

    // Gradle delegates DEFLATE to its runtime JDK. An incremental build
    // after switching JDKs must produce the same archives as a clean one.
    tasks.withType<Jar>().matching { it.name == "jar" }.configureEach {
        inputs.property("archiveRuntime", providers.systemProperty("java.runtime.version"))
        inputs.property("archiveVendor", providers.systemProperty("java.vendor"))
    }

    tasks.withType<Test>().configureEach {
        systemProperty("junit.platform.discovery.issue.severity.critical", "WARNING")
    }
}

dependencies {
    kover(project(":sshlib-webauthn"))
    kover(project(":protocol"))
    kover(project(":sshlib"))
}

tasks.register("stageMavenPublication") {
    group = "publishing"
    description = "Stages both Maven modules for isolated attestation and publication"
    dependsOn(":protocol:stageMavenPublication", ":sshlib:stageMavenPublication", ":sshlib-webauthn:stageMavenPublication")
}

// Only data crosses into the isolated SonarCloud workflow. Never ship Gradle caches
// or scanner configuration alongside these reports and compiled classes.
val stageSonarInputs = tasks.register<Sync>("stageSonarInputs") {
    group = "verification"
    description = "Stages bytecode, dependency JARs, and coverage for isolated SonarCloud analysis"
    into(layout.buildDirectory.dir("sonar-inputs"))
    from(layout.buildDirectory.file("reports/kover/report.xml")) {
        into("reports/kover")
    }
    from(layout.buildDirectory.file("reports/python/coverage.xml")) {
        into("reports/python")
    }
    doFirst {
        check(layout.buildDirectory.file("reports/kover/report.xml").get().asFile.isFile)
        check(layout.buildDirectory.file("reports/python/coverage.xml").get().asFile.isFile)
    }
}

subprojects {
    val module = name
    pluginManager.withPlugin("org.jetbrains.dokka") {
        // Keep Dokka's Jackson dependencies aligned on a release with the security fixes.
        dependencies.add("dokkaPlugin", dependencies.platform(libs.jackson.bom))
    }

    pluginManager.withPlugin("java") {
        val sourceSets = extensions.getByType<SourceSetContainer>()
        val stageModule = tasks.register<Sync>("stageSonarModuleInputs") {
            group = "verification"
            description = "Stages module bytecode and dependency JARs for isolated SonarCloud analysis"
            into(layout.buildDirectory.dir("sonar-inputs"))
            for (sourceSetName in listOf("main", "test")) {
                val sources = sourceSets.named(sourceSetName)
                dependsOn(sources.map { it.classesTaskName })
                from(sources.map { it.output.classesDirs }) {
                    include("**/*.class")
                    into("classes/$module/$sourceSetName")
                }
                from(sources.map { it.compileClasspath.filter { file -> file.extension == "jar" } }) {
                    into("libraries/$module/$sourceSetName")
                }
            }
        }
        stageSonarInputs.configure {
            from(stageModule)
        }
    }
}

configure<ReleaseExtension> {
    tagTemplate.set("v\${version}")
    preTagCommitMessage.set("chore(release): ")
    tagCommitMessage.set("Release ")
    newVersionCommitMessage.set("chore(release): start ")
    buildTasks.set(listOf("build"))

    git {
        requireBranch.set("^(main|release/.+|release-work/.+)$")
        commitVersionFileOnly.set(true)
        if (providers.gradleProperty("cbssh.release.noPush").isPresent) {
            pushToRemote.set(false)
        }
    }
}

sonar {
    properties {
        property("sonar.projectName", "ConnectBot SSH Library")
        property("sonar.projectKey", "connectbot_cbssh")
        property("sonar.organization", "connectbot")
        property("sonar.host.url", "https://sonarcloud.io")
        property("sonar.coverage.jacoco.xmlReportPaths", "build/reports/kover/report.xml")
        property("sonar.python.coverage.reportPaths", "build/reports/python/coverage.xml")
        property("sonar.coverage.exclusions", "testapp/**")
        property("sonar.exclusions", "**/build/generated/**")
        property("sonar.issue.ignore.multicriteria", "cognitiveComplexityConnection,cognitiveComplexitySftp,cognitiveComplexityTransport")
        property("sonar.issue.ignore.multicriteria.cognitiveComplexityConnection.ruleKey", "kotlin:S3776")
        property(
            "sonar.issue.ignore.multicriteria.cognitiveComplexityConnection.resourceKey",
            "**/src/main/kotlin/org/connectbot/sshlib/client/SshConnection.kt",
        )
        property("sonar.issue.ignore.multicriteria.cognitiveComplexitySftp.ruleKey", "kotlin:S3776")
        property(
            "sonar.issue.ignore.multicriteria.cognitiveComplexitySftp.resourceKey",
            "**/src/main/kotlin/org/connectbot/sshlib/client/sftp/SftpDispatcher.kt",
        )
        property("sonar.issue.ignore.multicriteria.cognitiveComplexityTransport.ruleKey", "kotlin:S3776")
        property(
            "sonar.issue.ignore.multicriteria.cognitiveComplexityTransport.resourceKey",
            "**/src/main/kotlin/org/connectbot/sshlib/transport/KtorTcpTransport.kt",
        )
    }
}

val spotlessRatchetRef = providers.provider {
    val baseRef = providers.environmentVariable("GITHUB_BASE_REF").orNull
        ?.takeIf { it.isNotBlank() }
    val refName = providers.environmentVariable("GITHUB_REF_NAME").orNull
        ?.takeIf { it.isNotBlank() }

    when {
        baseRef != null -> "origin/$baseRef"
        refName != null && refName.startsWith("release/") -> "origin/$refName"
        else -> "origin/main"
    }
}.get()

spotless {
    ratchetFrom = spotlessRatchetRef

    java {
        ratchetFrom = "" // Check all project-owned Java, including unchanged probes.
        target("*/src/**/*.java")
        // The Bouncy Castle extraction is verified byte for byte in CI.
        val crypto = "sshlib/src/main/java/org/connectbot/sshlib/crypto"
        targetExclude("$crypto/Poly1305Core.java", "$crypto/Poly1305Pack.java", "$crypto/sntrup/**")
        // 1.28 is the last release for JDK 17. JDK 25 requires at least 1.30.
        googleJavaFormat(if (JavaVersion.current().isCompatibleWith(JavaVersion.VERSION_21)) "1.30.0" else "1.28.0").aosp()
    }

    kotlin {
        target("**/src/**/*.kt")
        ktlint("1.8.0")
        licenseHeaderFile("spotless/license-header.txt")
    }

    kotlinGradle {
        target("**/*.gradle.kts")
        ktlint("1.8.0")
    }

    yaml {
        target(".github/**/*.yml", ".github/**/*.yaml")
        trimTrailingWhitespace()
        endWithNewline()
    }

    format("xml") {
        target("**/*.xml")
        targetExclude("**/.idea/**/*.xml", "**/bin/**/*.xml", "**/build/**/*.xml", "**/.worktrees/**/*.xml")
        trimTrailingWhitespace()
        endWithNewline()
    }

    format("toml") {
        target("**/*.toml")
        trimTrailingWhitespace()
        endWithNewline()
    }

    format("misc") {
        target(listOf("**/*.md", "**/.gitignore", "**/.gitattributes", "**/.editorconfig"))
        trimTrailingWhitespace()
        endWithNewline()
    }
}

// Start the Lean parser once for the whole tree. Ordinary builds do not need Lean.
for (mode in listOf("Apply", "Check")) {
    val leanFormat = tasks.register<Exec>("leanFormat$mode") {
        group = if (mode == "Check") "verification" else "formatting"
        description = "$mode Lean source formatting with the pinned Lean parser and pretty-printer"
        val sources = fileTree(".") { include("*/src/**/*.lean", "spotless/*.lean") }
        executable(providers.environmentVariable("LEAN").orElse("lean").get())
        args("-DwarningAsError=true", "--run", "spotless/LeanFormat.lean", "--${mode.lowercase()}")
        args(sources.files.map { relativePath(it) }.sorted())
    }
    if (providers.environmentVariable("LEAN").isPresent) {
        tasks.named("spotless$mode") { dependsOn(leanFormat) }
    }
}
