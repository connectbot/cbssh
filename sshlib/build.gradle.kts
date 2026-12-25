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

import com.vanniktech.maven.publish.DeploymentValidation
import org.jetbrains.dokka.gradle.engine.parameters.VisibilityModifier
import org.jetbrains.dokka.gradle.formats.DokkaFormatPlugin
import org.jetbrains.dokka.gradle.internal.InternalDokkaGradlePluginApi
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.io.ByteArrayOutputStream

plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.publish)
    alias(libs.plugins.dokka)
    alias(libs.plugins.metalava)
    alias(libs.plugins.kover)
    alias(libs.plugins.cyclonedx)
    `java-library`
}

apply(from = rootProject.file("gradle/publication-staging.gradle.kts"))

dependencies {
    // Public API dependencies
    api(libs.kotlinx.coroutines.core)

    // Internal dependencies
    implementation(project(":protocol"))
    implementation(kotlin("stdlib"))
    implementation(libs.kstatemachine)
    implementation(libs.ktor.network)
    implementation(libs.slf4j.api)
    implementation(libs.tink) {
        // X25519 and Ed25519Sign's seed-based key derivation do not use protobuf.
        exclude(group = "com.google.protobuf", module = "protobuf-java")
    }
    implementation(libs.kyber)
    // Override Kyber's transitive Keccak version to support Java 17.
    implementation(libs.keccak)
    implementation(libs.jbcrypt)

    // Unit tests
    testImplementation(kotlin("test"))
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.equalsverifier)
    testImplementation(libs.mockk)
    testImplementation(libs.conscrypt.test)
    testImplementation(libs.bouncycastle.test)

    // Integration test dependencies
    testImplementation(libs.junit.jupiter.api)
    testImplementation(libs.junit.jupiter.params)
    testImplementation(libs.testcontainers.junit.jupiter)
    testImplementation(libs.testcontainers)
    testImplementation(libs.logback.classic)
    testRuntimeOnly(libs.junit.jupiter.engine)
}

val testJdkVersion = providers.gradleProperty("jdkVersion").map(String::toInt).orElse(17)

tasks.test {
    useJUnitPlatform()
    maxHeapSize = "1g"
    javaLauncher.set(
        javaToolchains.launcherFor {
            languageVersion.set(JavaLanguageVersion.of(testJdkVersion.get()))
        },
    )
}

val tlaModelDirectory = layout.projectDirectory.dir("src/test/resources/tla")
val tlaStateDirectory = layout.buildDirectory.dir("tla/states")
val tla2toolsJar = providers.gradleProperty("tla2toolsJar")
    .orElse(providers.environmentVariable("TLA2TOOLS_JAR"))

listOf(
    "Ssh" to ("SshClientStateMachine" to "SshStateMachineTlaGenerator"),
    "Sftp" to ("SftpClientStateMachine" to "SftpStateMachineTlaGenerator"),
).forEach { (type, config) ->
    val (modelName, generatorClass) = config
    tasks.register<JavaExec>("generate${type}StateMachineTla") {
        group = "verification"
        description = "Regenerates the TLA+ lifecycle model from $modelName"
        dependsOn(tasks.testClasses)
        classpath = sourceSets.test.get().runtimeClasspath
        mainClass.set("org.connectbot.sshlib.protocol.$generatorClass")
        args(tlaModelDirectory.file("${modelName}Generated.tla").asFile.absolutePath)
    }
}

// TLC 1.8 writes trace exploration modules beside the checked specification.
val clearFormalEvidence = tasks.register<Delete>("clearFormalEvidence") {
    delete(layout.buildDirectory.dir("tla/evidence"), layout.buildDirectory.dir("tla/coverage"))
}

val prepareTlaModels = tasks.register<Sync>("prepareTlaModels") {
    from(tlaModelDirectory)
    into(layout.buildDirectory.dir("tla/models"))
}

fun TaskContainer.registerTlcCheck(
    name: String,
    description: String,
    configFile: String,
    tlaFile: String,
    stateSubdir: String? = null,
    configure: (JavaExec.() -> Unit)? = null,
): TaskProvider<JavaExec> = register<JavaExec>(name) {
    group = "verification"
    this.description = description
    mainClass.set("tlc2.TLC")
    dependsOn(prepareTlaModels, clearFormalEvidence)
    workingDir(prepareTlaModels.map { it.destinationDir })

    val metaDir = if (stateSubdir != null) {
        tlaStateDirectory.get().dir(stateSubdir).asFile.absolutePath
    } else {
        tlaStateDirectory.get().asFile.absolutePath
    }

    args(
        "-workers",
        "1",
        "-metadir",
        metaDir,
        "-config",
        configFile,
        tlaFile,
    )
    jvmArgs("-XX:+UseParallelGC")

    doFirst {
        val jarPath = tla2toolsJar.orNull
            ?: throw GradleException(
                "Set -Ptla2toolsJar=/path/to/tla2tools.jar or TLA2TOOLS_JAR to run TLC",
            )
        classpath = files(jarPath)
    }

    configure?.invoke(this)
    // Counterexample tasks validate their exit code and named failure first.
    val marker = layout.buildDirectory.file("tla/evidence/$configFile")
    doLast {
        marker.get().asFile.apply {
            parentFile.mkdirs()
            writeText(workingDir.resolve(configFile).readText())
        }
    }
}

fun TaskContainer.registerTlcCounterexampleCheck(
    name: String,
    description: String,
    configFile: String,
    tlaFile: String,
    stateSubdir: String,
    expectedViolation: String,
    failureMessage: String,
    successMessage: String,
): TaskProvider<JavaExec> {
    val outputStream = ByteArrayOutputStream()
    return registerTlcCheck(
        name = name,
        description = description,
        configFile = configFile,
        tlaFile = tlaFile,
        stateSubdir = stateSubdir,
    ) {
        standardOutput = outputStream
        errorOutput = outputStream
        isIgnoreExitValue = true
        doFirst {
            outputStream.reset()
        }
        doLast {
            val output = outputStream.toString(Charsets.UTF_8)
            logger.lifecycle(output)
            val exitValue = executionResult.get().exitValue
            if (exitValue != 12 || expectedViolation !in output || "State 1:" !in output) {
                throw GradleException("$failureMessage; exit=$exitValue")
            }
            logger.lifecycle(successMessage)
        }
    }
}

tasks.registerTlcCheck(
    name = "checkSshStateMachineTla",
    description = "Checks the generated SSH lifecycle model with TLC",
    configFile = "SshClientStateMachine.cfg",
    tlaFile = "SshClientStateMachine.tla",
)

listOf(
    "OnPath" to "SshClientStateMachineOnPath.cfg",
    "HostilePeer" to "SshClientStateMachineHostilePeer.cfg",
).forEach { (profile, configFile) ->
    tasks.registerTlcCheck(
        name = "checkSshStateMachine${profile}Tla",
        description = "Checks the generated SSH lifecycle model with the $profile hostile environment",
        configFile = configFile,
        tlaFile = "SshClientStateMachine.tla",
        stateSubdir = "ssh-${profile.lowercase()}",
    )
}

tasks.registerTlcCounterexampleCheck(
    name = "checkSshStateMachineUnsafeProofTla",
    description = "Requires TLC to find a hostile KEX counterexample when proof verification is disabled",
    configFile = "SshClientStateMachineUnsafeProof.cfg",
    tlaFile = "SshClientStateMachine.tla",
    stateSubdir = "ssh-unsafe-proof",
    expectedViolation = "Invariant HostileKexReplyRequiresPossessionProof is violated",
    failureMessage = "Expected TLC to find the disabled-proof counterexample",
    successMessage = "Expected disabled-proof counterexample found; treating it as success.",
)

tasks.registerTlcCheck(
    name = "checkSftpStateMachineTla",
    description = "Checks the generated SFTP lifecycle model with TLC",
    configFile = "SftpClientStateMachine.cfg",
    tlaFile = "SftpClientStateMachine.tla",
)

val checkSshTerrapinStrictTla = tasks.registerTlcCheck(
    name = "checkSshTerrapinStrictTla",
    description = "Proves that strict KEX prevents the modeled Terrapin prefix truncation attack",
    configFile = "SshTerrapinStrict.cfg",
    tlaFile = "SshTerrapin.tla",
    stateSubdir = "terrapin-strict",
)

val checkSshTerrapinNonStrictTla = tasks.registerTlcCounterexampleCheck(
    name = "checkSshTerrapinNonStrictTla",
    description = "Requires TLC to find the modeled Terrapin counterexample without failing the build",
    configFile = "SshTerrapinNonStrict.cfg",
    tlaFile = "SshTerrapin.tla",
    stateSubdir = "terrapin-non-strict",
    expectedViolation = "Invariant NoTerrapin is violated",
    failureMessage = "Expected TLC to find the non-strict Terrapin counterexample",
    successMessage = "Expected non-strict Terrapin counterexample found; treating it as success.",
)

tasks.register("checkSshTerrapinTla") {
    group = "verification"
    description = "Checks strict Terrapin resistance and the expected non-strict counterexample"
    dependsOn(checkSshTerrapinStrictTla, checkSshTerrapinNonStrictTla)
}

tasks.register("generateTla") {
    group = "verification"
    description = "Regenerates all TLA+ formal models (SSH and SFTP)"
    dependsOn("generateSshStateMachineTla", "generateSftpStateMachineTla")
}

java {
    withSourcesJar()
    toolchain {
        languageVersion = JavaLanguageVersion.of(17)
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

val gitHubUrl = "https://github.com/connectbot/cbssh"

dokka {
    moduleName.set("ConnectBot SSH Library")

    dokkaSourceSets.configureEach {
        includes.from("README.md")
        sourceLink {
            localDirectory.set(file("./"))
            remoteUrl.set(uri("$gitHubUrl/blob/main"))
            remoteLineSuffix.set("#L")
        }
    }

    pluginsConfiguration {
        html.footerMessage.set("Copyright Kenny Root")
    }
}

tasks.cyclonedxDirectBom {
    includeConfigs.set(listOf("runtimeClasspath"))
    includeLicenseText.set(true)
    jsonOutput.set(layout.buildDirectory.file("reports/cyclonedx-direct/${project.name}-bom.json"))
}

publishing {
    publications {
        withType<MavenPublication>().configureEach {
            artifact(tasks.cyclonedxDirectBom.flatMap { it.jsonOutput }) {
                classifier = "cyclonedx"
                extension = "json"
            }
        }
    }
}

mavenPublishing {
    publishToMavenCentral(automaticRelease = true, validateDeployment = DeploymentValidation.PUBLISHED)
    signAllPublications()

    pom {
        name.set("sshlib")
        description.set("ConnectBot SSH Client Library")
        inceptionYear.set("2019")
        url.set(gitHubUrl)
        licenses {
            license {
                name.set("The Apache License, Version 2.0")
                url.set("http://www.apache.org/licenses/LICENSE-2.0.txt")
                distribution.set("http://www.apache.org/licenses/LICENSE-2.0.txt")
            }
        }
        developers {
            developer {
                id.set("kruton")
                name.set("Kenny Root")
                url.set("https://github.com/kruton/")
            }
        }
        scm {
            connection.set("scm:git:$gitHubUrl.git")
            developerConnection.set("$gitHubUrl.git")
            url.set(gitHubUrl)
        }
    }
}

// BEGIN SITE DOCUMENTATION
@OptIn(InternalDokkaGradlePluginApi::class)
abstract class DokkaMarkdownPlugin : DokkaFormatPlugin(formatName = "markdown") {
    override fun DokkaFormatPlugin.DokkaFormatPluginContext.configure() {
        project.dependencies {
            dokkaPlugin(dokka("gfm-plugin"))
            formatDependencies.dokkaPublicationPluginClasspathApiOnly.dependencies.addLater(
                dokka("gfm-template-processing-plugin"),
            )
        }
    }
}

apply<DokkaMarkdownPlugin>()

val documentationSourceRef = providers.gradleProperty("docsSourceCommit").orElse("main")
val generateDocumentationOverview = tasks.register("generateDocumentationOverview") {
    val readmeFile = rootProject.layout.projectDirectory.file("README.md")
    val overview = layout.buildDirectory.file("documentation-overview.md")
    inputs.file(readmeFile)
    inputs.property("sourceRef", documentationSourceRef)
    outputs.file(overview)

    doLast {
        val sourceRef = documentationSourceRef.get()
        val readme = readmeFile.asFile.readText().replaceFirst(
            "# ConnectBot SSH Client Library",
            "# Module ConnectBot SSH Library",
        )
        val output = overview.get().asFile
        output.parentFile.mkdirs()
        output.writeText(
            Regex("\\]\\(([^)]+)\\)").replace(readme) { match ->
                val target = match.groupValues[1]
                if (target.contains(":") || target.startsWith("#")) {
                    match.value
                } else {
                    "](https://github.com/connectbot/cbssh/blob/$sourceRef/$target)"
                }
            },
        )
    }
}

dokka {
    moduleVersion.set(providers.gradleProperty("docsVersion").orElse(project.version.toString()))
    val sourceRef = documentationSourceRef.get()
    dokkaSourceSets.configureEach {
        includes.setFrom(generateDocumentationOverview)
        documentedVisibilities.set(setOf(VisibilityModifier.Public))
        perPackageOptions.configureEach {
            documentedVisibilities.set(setOf(VisibilityModifier.Public))
        }
        sourceLinks.clear()
        sourceLink {
            localDirectory.set(file("src/main"))
            remoteUrl.set(uri("https://github.com/connectbot/cbssh/blob/$sourceRef/sshlib/src/main"))
            remoteLineSuffix.set("#L")
        }
    }
    pluginsConfiguration {
        html.templatesDir.set(rootProject.file(".github/scripts/templates"))
    }
}

tasks.named("check") {
    dependsOn("dokkaGenerate")
}
// END SITE DOCUMENTATION

val verificationJava = javaToolchains.launcherFor {
    languageVersion.set(JavaLanguageVersion.of(17))
}
// Python receives a classpath string in doFirst. Depend on the file collection
// so a standalone replay also builds runtime artifacts such as :protocol:jar.
val replayClasspath = sourceSets.test.get().runtimeClasspath
listOf("Reference", "Extended", "Progress", "Mutations", "Traces", "Counterexamples", "Comparisons", "ChannelFlow", "System", "Contracts").forEach { profile ->
    tasks.register<Exec>("checkTla$profile") {
        group = "verification"
        description = "Runs isolated SSH TLC $profile checks"
        if (profile != "Extended") dependsOn(clearFormalEvidence)
        val replayKotlin = profile in setOf("Counterexamples", "ChannelFlow", "System")
        if (replayKotlin) dependsOn(replayClasspath)
        doFirst {
            commandLine(
                "python3",
                "src/test/python/check_tla.py",
                profile,
                verificationJava.get().executablePath.asFile.absolutePath,
                file(requireNotNull(tla2toolsJar.orNull) { "Set TLA2TOOLS_JAR" }).absolutePath,
            )
            if (replayKotlin) args(replayClasspath.asPath)
        }
    }
}

val recordSshTraces = tasks.register<Test>("recordSshTraces") {
    val dir = layout.buildDirectory.dir("tla/recordings")
    outputs.dir(dir)
    useJUnitPlatform()
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
    javaLauncher.set(verificationJava)
    systemProperty("ssh.trace.dir", dir.get().asFile.absolutePath)
    filter {
        includeTestsMatching("*ConnectionBackpressureTest")
        includeTestsMatching("*PacketWriterTest")
    }
}
tasks.named("checkTlaTraces") { dependsOn(recordSshTraces) }
tasks.named("checkTlaExtended") { dependsOn(recordSshTraces) }

// Compile instrumented copies outside all source sets. Only the child JVMs
// launched by the refinement checker load them ahead of the library classes.
listOf("Implementation", "Correspondence").forEach { profile ->
    tasks.register<Exec>("checkTla$profile") {
        group = "verification"
        description = "Checks Kotlin $profile traces and seeded implementation defects against TLC"
        dependsOn(replayClasspath, clearFormalEvidence)
        val compiler = configurations.named("kotlinCompilerClasspath")
        val mainClasses = layout.buildDirectory.dir("classes/kotlin/main")
        doFirst {
            commandLine(
                "python3",
                "-B",
                "src/test/python/check_tla.py",
                profile,
                verificationJava.get().executablePath.asFile.absolutePath,
                file(requireNotNull(tla2toolsJar.orNull) { "Set TLA2TOOLS_JAR" }).absolutePath,
                compiler.get().asPath,
                replayClasspath.asPath,
                mainClasses.get().asFile.absolutePath,
            )
        }
    }
}

val formalKotlin = tasks.register<Test>("formalKotlin") {
    group = "verification"
    description = "Run Kotlin witnesses for the formal requirements register"
    useJUnitPlatform()
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
    javaLauncher.set(verificationJava)
    filter {
        // PacketWriterTest and ConnectionBackpressureTest already run in recordSshTraces.
        listOf(
            "SshStateMachineFormalModelTest", "GlobalRequestStateMachineTest", "ProtocolExecutorTest", "ContinuationSchedulesTest",
            "SshClientStateMachineTest", "SshChannelStateMachineTest", "SftpStateMachineTest",
            "SshConnectionFlowTest", "SshConnectionCloseTest", "SshConnectionHandshakeTimeoutTest",
            "SshMultiFactorAuthTest", "ExtInfoNegotiationTest", "PingConnectionTest",
            "CryptoPolicyEnforcementTest", "KnownHostsVerifierTest", "HostKeyUpdateTest",
            "SshCertificateTest", "SshKeyRevocationListTest", "Socks5HandlerTest",
            "PacketIOTest", "PacketIOEtmTest", "KaitaiLengthValidationTest",
            "SessionChannelTest", "ChannelDeliveryRaceTest", "SshChannelRegistryTest",
            "ForwardingChannelTest", "ForwardingListenerTest", "SshChannelDrainTest",
            "AgentChannelTest", "AgentProtocolTest", "AgentDestinationConstraintTest",
            "SftpDispatcherTest", "SftpPacketIOTest", "SftpClientImplTest",
        ).forEach { includeTestsMatching("*.$it") }
    }
}

val channelVerifierTests = tasks.register<Exec>("testChannelRefinement") {
    group = "verification"
    description = "Test the channel refinement evidence checks"
    commandLine("python3", "-B", "src/test/channel-refinement/test_verifier.py")
}

tasks.register<Exec>("checkChannelRefinement") {
    group = "verification"
    description = "Check the compiled SSH channel request methods and their trace refinement in Lean"
    val library = tasks.named<Jar>("jar").flatMap { it.archiveFile }
    dependsOn(replayClasspath, library, channelVerifierTests)
    val compiler = configurations.named("kotlinCompilerClasspath")
    val mainClasses = layout.buildDirectory.dir("classes/kotlin/main")
    val launcher = javaToolchains.launcherFor { languageVersion.set(JavaLanguageVersion.of(25)) }
    doFirst {
        commandLine(
            "python3",
            "-B",
            "src/test/channel-refinement/verify.py",
            launcher.get().executablePath.asFile.absolutePath,
            compiler.get().asPath,
            replayClasspath.asPath,
            mainClasses.get().asFile.absolutePath,
            library.get().asFile.absolutePath,
        )
    }
}

val cryptoVerifKotlin = tasks.register<Exec>("checkCryptoVerifKotlin") {
    group = "verification"
    description = "Replay the SSH cryptographic profiles and private Kotlin mutation controls"
    dependsOn(replayClasspath)
    val compiler = configurations.named("kotlinCompilerClasspath")
    val mainClasses = layout.buildDirectory.dir("classes/kotlin/main")
    val launcher = tasks.test.get().javaLauncher
    doFirst {
        commandLine(
            "python3",
            "-B",
            "src/test/cryptoverif/witnesses.py",
            launcher.get().executablePath.asFile.absolutePath,
            compiler.get().asPath,
            replayClasspath.asPath,
            mainClasses.get().asFile.absolutePath,
        )
    }
}

val cryptoVerifProofs = tasks.register<Exec>("checkCryptoVerifProofs") {
    group = "verification"
    description = "Reproduce pinned SSH proofs and check the RFC 10042, rekey and record models"
    commandLine("python3", "-B", "src/test/cryptoverif/proofs.py")
}

val cryptoVerifTests = tasks.register<Exec>("testCryptoVerif") {
    group = "verification"
    commandLine("python3", "-B", "-m", "unittest", "discover", "-s", "src/test/cryptoverif", "-p", "test_*.py")
}

tasks.register<Exec>("checkCryptoVerif") {
    group = "verification"
    description = "Check CryptoVerif proofs and their bounded correspondence with the Kotlin client"
    dependsOn(cryptoVerifTests, cryptoVerifProofs, cryptoVerifKotlin)
    commandLine("python3", "-B", "src/test/cryptoverif/report.py")
}

val testFormalCoverage = tasks.register<Exec>("testFormalCoverage") {
    group = "verification"
    commandLine("python3", "-B", "-m", "unittest", "discover", "-s", "src/test/python", "-p", "test_*.py")
}

// CI runs these groups in separate workspaces. Keep the local aggregate on
// the same task graph so every profile contributes evidence in both modes.
val tlaModels = tasks.register("checkTlaModels") {
    group = "verification"
    description = "Check protocol models, comparisons, progress and mutations"
    dependsOn(
        "checkSshStateMachineTla",
        "checkSshStateMachineOnPathTla",
        "checkSshStateMachineUnsafeProofTla",
        "checkSftpStateMachineTla",
        "checkSshTerrapinTla",
        "checkTlaReference",
        "checkTlaComparisons",
        "checkTlaMutations",
        "checkTlaProgress",
        "checkTlaContracts",
    )
}

val tlaKotlin = tasks.register("checkTlaKotlin") {
    group = "verification"
    description = "Check implementation correspondence, replay and Kotlin observations"
    dependsOn(
        "checkTlaCounterexamples",
        "checkTlaChannelFlow",
        "checkTlaSystem",
        "checkTlaTraces",
        "checkTlaImplementation",
        formalKotlin,
        testFormalCoverage,
    )
}

val formalVerificationCoverage = tasks.register<Exec>("formalVerificationCoverage") {
    group = "verification"
    description = "Check critical protocol obligations and publish formal coverage"
    commandLine("python3", "-B", "src/test/python/formal_coverage.py")
    dependsOn("checkSshStateMachineHostilePeerTla", tlaModels, tlaKotlin, "checkTlaCorrespondence")
}

tasks.register("checkTla") {
    group = "verification"
    description = "Checks all TLA+ formal models and their Kotlin evidence"
    dependsOn(formalVerificationCoverage)
}
