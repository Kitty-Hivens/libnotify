@file:OptIn(ExperimentalAbiValidation::class)

import org.jetbrains.kotlin.gradle.ExperimentalKotlinGradlePluginApi
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.dsl.ReturnValueCheckerMode
import org.jetbrains.kotlin.gradle.dsl.abi.ExperimentalAbiValidation
import java.util.UUID

plugins {
    alias(libs.plugins.kotlin.jvm)
    `java-library`
    // vanniktech: applies maven-publish + signing, targets the new Central
    // Portal. Replaces the bare `maven-publish` + hand-rolled publishing block.
    alias(libs.plugins.mavenPublish)
    // Declared so the `signing { }` type-safe accessor + useGpgCmd() resolve
    // (vanniktech applies signing transitively, but that doesn't generate the
    // Kotlin DSL accessor for this script). Idempotent.
    `signing`
}

val osName = System.getProperty("os.name").lowercase()

// SmokeMain lives in the TEST source set (src/test) so it stays OUT of the
// published library jar yet keeps `internal` access to the backends -- it
// reaches ObjcBindings, which only the test compilation is a friend of. The
// test runtime classpath already carries the slf4j-simple binding
// (testRuntimeOnly), so runSmoke reuses it rather than a dedicated
// configuration. Same shape as libtray.
tasks.register<JavaExec>("runSmoke") {
    group = "verification"
    description = "Post a few system notifications and print activation events. Ctrl-C to exit."
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("dev.hivens.libnotify.SmokeMainKt")
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    // macOS pins NSUserNotificationCenter delivery to the Cocoa main run
    // loop on OS thread 0. Without `-XstartOnFirstThread` the JVM main
    // thread is a worker thread AppKit never pumps, so notifications are
    // enqueued but never delivered and the activation delegate never
    // fires. The flag makes JVM main == OS thread 0 == Cocoa main thread.
    if (osName.contains("mac")) {
        jvmArgs("-XstartOnFirstThread")
    }
    // Show INFO-level logs so the smoke harness surfaces backend
    // diagnostics (D-Bus server name, NIM/Notify ids, GetLastError on
    // failure paths). Default slf4j-simple level is INFO already, but the
    // system property makes the intent explicit and future-proofs against
    // the default flipping in a newer release.
    systemProperty("org.slf4j.simpleLogger.defaultLogLevel", "info")
    systemProperty("org.slf4j.simpleLogger.showDateTime", "true")
    systemProperty("org.slf4j.simpleLogger.dateTimeFormat", "HH:mm:ss.SSS")
    standardInput = System.`in`
    // Don't fail the build if a developer aborts the smoke with Ctrl-C --
    // SIGINT exits the JVM with code 130, JavaExec treats that as failure.
    isIgnoreExitValue = true
}

group = "dev.hivens"
// Version comes from the git tag at CI time via `-PappVersion=<tag>`;
// falls back to `git describe` for local development.
version = providers.gradleProperty("appVersion")
    .orElse(providers.exec {
        commandLine("git", "describe", "--tags", "--always", "--dirty")
        isIgnoreExitValue = true
    }.standardOutput.asText.map { it.trim().ifEmpty { "0.0.0-SNAPSHOT" } })
    .getOrElse("0.0.0-SNAPSHOT")

java {
    // Source / target Java 22 -- Project Panama (java.lang.foreign)
    // finalized as JEP 454. Compiles with any JDK >= 22 in the build
    // environment; CI uses Temurin 22, the maintainer's local install
    // is Liberica 25 (compatible). No toolchain auto-provision plugin --
    // contributors install their own JDK rather than have Gradle
    // download one transparently.
    sourceCompatibility = JavaVersion.VERSION_22
    targetCompatibility = JavaVersion.VERSION_22
    // No withSourcesJar()/withJavadocJar() here -- the vanniktech plugin
    // builds and publishes the sources + javadoc jars itself; declaring
    // them again would double-register the artifacts.
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_22)
        // Explicit API mode: this is a library, every public symbol must
        // declare its visibility and carry an explicit return type. Keeps
        // the published surface deliberate rather than accidental.
        // (Configured via the `kotlin { explicitApi() }` call below.)
        freeCompilerArgs.addAll(
            "-jvm-default=enable",  // Generate Java 8+ default methods for interface APIs.
            // Not -Xjdk-release=22, though it would pin Kotlin to the JDK 22 class
            // library. With it the compiler loses the polymorphic signature of
            // MethodHandle.invokeExact and emits a plain varargs call, so every
            // native call in this library fails at run time with
            // WrongMethodTypeException. CI compiles on JDK 22, which is where the
            // floor the README promises is enforced.
        )
        // Every warning is an error. Warnings pile up unseen behind the
        // build cache (a cached compile replays without re-emitting them);
        // as errors they fail the compile, so none caches green.
        allWarningsAsErrors.set(true)
    }
    explicitApi()
    // Kotlin 2.5's unused return value checker stays on for the published
    // code, where a dropped answer is a defect somebody else gets to find, and
    // is off for the tests, which call a thing to see that it does not throw
    // and have no use for what it returned. The main code says ignoringFailure
    // where it means to drop a failure.
    @OptIn(ExperimentalKotlinGradlePluginApi::class)
    returnValueCheckerModeForTests.set(ReturnValueCheckerMode.Disabled)
    // The public API as a committed text dump (api/). check fails when the
    // compiled API drifts from it, so every API change shows up in review as a
    // diff of that file. Accept a deliberate change with updateKotlinAbi.
    abiValidation()
}

tasks.named("check") {
    dependsOn("checkKotlinAbi")
}

tasks.withType<JavaCompile>().configureEach {
    options.release.set(22)
}

// How many tests ran, printed on every run, with a ceiling on how many may skip
// and the classes that must run. Without it a suite that skipped itself into
// silence looks exactly like one that passed: Gradle prints totals only when
// something fails. The integration suite skips on purpose where its platform is
// not the host's, so its limits depend on where it runs:
//   - Linux runs everything but PlatformSmokeIT, hence one allowed skip.
//   - Windows and macOS skip the bus suite and run PlatformSmokeIT, on CI only.
//     A count cannot guard that, the bus-free knownGap tests always run there,
//     so the smoke test is required by name.
// The unit suite skips off Linux too: DBusLayoutTest needs libdbus, and
// IconFilesTest checks POSIX permissions and the session's tmpfs.
// Raise a limit deliberately with -PmaxSkippedTests when a gap is real.
val hostIsLinux = osName.contains("linux")
val onCi = providers.environmentVariable("CI").orNull == "true"
tasks.withType<Test>().configureEach {
    val integration = name == "integrationTest"
    val maxSkipped = providers.gradleProperty("maxSkippedTests").map { it.toInt() }.getOrElse(
        when {
            // Off Linux: DBusLayoutTest's two, plus the one or two in
            // IconFilesTest that need POSIX permissions and XDG_RUNTIME_DIR.
            !integration -> if (hostIsLinux) 0 else 4
            hostIsLinux -> 1
            else -> Int.MAX_VALUE
        },
    )
    val mustRun = if (integration && !hostIsLinux && onCi) listOf("PlatformSmokeIT") else emptyList()
    // Inputs, because they decide whether the task passes and Gradle keys its
    // cache on inputs alone: a lowered ceiling must not be served an old green.
    inputs.property("libnotifyMaxSkipped", maxSkipped)
    inputs.property("libnotifyMustRun", mustRun)
    val xmlDir = reports.junitXml.outputLocation
    val label = path
    doLast {
        var total = 0
        var skipped = 0
        val names = mutableListOf<String>()
        val ranClasses = mutableSetOf<String>()
        val head = Regex("<testsuite\\b[^>]*")
        val case = Regex("<testcase name=\"([^\"]*)\" classname=\"([^\"]*)\"[^>]*>(\\s*<skipped)?")
        fun count(text: String, attribute: String): Int =
            Regex("\\b$attribute=\"(\\d+)\"").find(text)?.groupValues?.get(1)?.toInt() ?: 0
        for (f in xmlDir.get().asFile.listFiles().orEmpty()) {
            if (!f.name.endsWith(".xml")) continue
            val text = f.readText()
            val suite = head.find(text) ?: continue
            total += count(suite.value, "tests")
            skipped += count(suite.value, "skipped")
            for (m in case.findAll(text)) {
                val className = m.groupValues[2].substringAfterLast('.')
                if (m.groupValues[3].isNotEmpty()) {
                    names += className + " > " + m.groupValues[1]
                } else {
                    ranClasses += className
                }
            }
        }
        val ran = total - skipped
        logger.lifecycle("$label: $ran of $total tests ran, $skipped skipped")
        val missing = mustRun.filterNot { it in ranClasses }
        if (skipped > maxSkipped || missing.isNotEmpty()) {
            throw GradleException(
                "$label ran $ran and skipped $skipped tests: at most $maxSkipped may skip, and " +
                    "${missing.ifEmpty { listOf("nothing") }.joinToString()} had to run but did not. " +
                    "Something the suite needs is missing rather than the suite passing.\n" +
                    names.sorted().joinToString("\n") { "  $it" },
            )
        }
    }
}

dependencies {
    // SLF4J only -- consumers wire their own backend. The library logs at
    // DEBUG/INFO/WARN; nothing should fire at ERROR in normal operation
    // (failures degrade by returning null/false, not by throwing).
    api(libs.slf4j.api)
    implementation(libs.solibfinder)

    testImplementation(platform("org.junit:junit-bom:${libs.versions.junit.get()}"))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
    testRuntimeOnly(libs.slf4j.simple)
    testImplementation(libs.kotest.assertions)
}

tasks.test {
    useJUnitPlatform()
    // Native code under test will eventually want this; harmless on tests
    // that don't reach Panama.
    jvmArgs("--enable-native-access=ALL-UNNAMED")
}

// Black-box tests against the public API, on a private dbus-daemon with a fake
// notification server. The address goes into the worker's environment before it
// starts, so libdbus can never reach the desktop's real session bus from here.
// One worker per class: libdbus caches the bus address per process, and a class
// may kill its bus.
testing {
    suites {
        register<JvmTestSuite>("integrationTest") {
            useJUnitJupiter(libs.versions.junit)
            dependencies {
                implementation(project())
                implementation(libs.kotest.assertions)
                runtimeOnly(libs.slf4j.simple)
            }
            targets.configureEach {
                testTask.configure {
                    jvmArgs("--enable-native-access=ALL-UNNAMED")
                    forkEvery = 1
                    maxParallelForks = 1
                    systemProperty("org.slf4j.simpleLogger.defaultLogLevel", "error")
                    // The suite tests the system's libdbus and dbus-daemon, which no
                    // task input captures, so a cached or up-to-date result proves
                    // nothing about this machine or this tag.
                    outputs.cacheIf { false }
                    outputs.upToDateWhen { false }
                    doFirst {
                        val bus = "unix:abstract=libnotify-it-${UUID.randomUUID()}"
                        (this as Test).environment("DBUS_SESSION_BUS_ADDRESS", bus)
                    }
                }
            }
        }
    }
}

tasks.named("check") {
    dependsOn(testing.suites.named("integrationTest"))
}

// ── GraalVM native image ─────────────────────────────────────────────────────
//
// The jar ships its own reachability metadata, generated from the code by
// NativeImageMetadataTest. These tasks are what proves it: the platform's check
// program, built as a native image against the library jar and that metadata,
// then run. A foreign call shape or an upcall target added without updating the
// metadata fails here instead of in a consumer's native build.
//
// Needs GraalVM: GRAALVM_HOME, or a GraalVM JAVA_HOME. Not part of `check`,
// since an image takes a few minutes to build.
val nativeCheckMain = when {
    hostIsLinux -> "dev.hivens.libnotify.it.linux.LinuxNativeCheckKt"
    // Windows and macOS take the same steps through the same public API.
    osName.contains("windows") || osName.contains("mac") -> "dev.hivens.libnotify.it.platform.PlatformNativeCheckKt"
    else -> null
}
val graalHome = providers.environmentVariable("GRAALVM_HOME").orElse(providers.environmentVariable("JAVA_HOME"))
val nativeCheckImage = layout.buildDirectory.file(
    if (osName.contains("windows")) "native-check/libnotify-check.exe" else "native-check/libnotify-check",
)
val integrationTestSources = sourceSets.named("integrationTest")

// What the check programs run on. The test frameworks are deliberately out:
// their jars carry native-image metadata of their own, which would cover for a
// gap in the library's.
val nativeCheckRuntime: Configuration = configurations.create("nativeCheckRuntime") {
    extendsFrom(configurations.runtimeClasspath.get())
}

dependencies {
    nativeCheckRuntime(libs.slf4j.simple)
}

val nativeCheckBuild = tasks.register<Exec>("nativeCheckBuild") {
    group = "verification"
    description = "Build this platform's check program as a GraalVM native image."
    dependsOn(tasks.named("integrationTestClasses"))
    // Locals, not script-level vals: the configuration cache cannot carry
    // references to the build script object into a task action.
    val classpath = files(tasks.jar, integrationTestSources.map { it.output }, nativeCheckRuntime)
    val image = nativeCheckImage
    val home = graalHome
    val main = nativeCheckMain
    val windows = osName.contains("windows")
    inputs.files(classpath)
    inputs.property("graalvmHome", home.orElse(""))
    // The whole directory: the build writes libawt and its companions next to
    // the executable, and a missing one has to trigger a rebuild.
    outputs.dir(layout.buildDirectory.dir("native-check"))
    onlyIf("a check program for this OS") { main != null }
    doFirst {
        val homeDir = home.orNull
            ?: throw GradleException("neither GRAALVM_HOME nor JAVA_HOME is set, point GRAALVM_HOME at a GraalVM")
        val nativeImage = File(homeDir, if (windows) "bin/native-image.cmd" else "bin/native-image")
        check(nativeImage.exists()) { "no native-image at $nativeImage, set GRAALVM_HOME to a GraalVM" }
        (this as Exec).commandLine(
            nativeImage.absolutePath,
            "--enable-native-access=ALL-UNNAMED",
            "-cp", classpath.asPath,
            "-o", image.get().asFile.absolutePath.removeSuffix(".exe"),
            checkNotNull(main),
        )
    }
}

tasks.register<Exec>("nativeCheck") {
    group = "verification"
    description = "Run this platform's check program as a GraalVM native image."
    dependsOn(nativeCheckBuild)
    val main = nativeCheckMain
    onlyIf("a check program for this OS") { main != null }
    val image = nativeCheckImage
    // Beside the build's own output directory, not inside it: a bundle written
    // into it would leave nativeCheckBuild's output changed and rebuild the
    // image on the next run.
    val bundleDir = layout.buildDirectory.dir("native-check-app")
    val linux = hostIsLinux
    val mac = osName.contains("mac")
    doFirst {
        // On macOS the image goes into a minimal .app first. NSUserNotification
        // gives a notification center only to a process with a bundle
        // identifier, and a native image is a bare executable: the JVM gets one
        // from the JDK's own Info.plist, which is why the same program passes
        // under the agent and would get null from Notifier.create here. A real
        // consumer ships a bundle, so this is what one looks like, and the
        // backend's foreign calls get exercised instead of skipped. Inline
        // rather than a function of the build script, which the configuration
        // cache cannot carry into a task action.
        val executable = if (!mac) {
            image.get().asFile
        } else {
            val built = image.get().asFile
            val bundle = File(bundleDir.get().asFile, "${built.name}.app")
            val macOsDir = File(bundle, "Contents/MacOS")
            macOsDir.mkdirs()
            // The image's companion libraries load from beside the executable.
            built.parentFile.listFiles().orEmpty()
                .filter { it.isFile }
                .forEach { it.copyTo(File(macOsDir, it.name), overwrite = true).setExecutable(true) }
            File(bundle, "Contents/Info.plist").writeText(
                """
                <?xml version="1.0" encoding="UTF-8"?>
                <!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
                <plist version="1.0">
                <dict>
                  <key>CFBundleIdentifier</key><string>dev.hivens.libnotify.check</string>
                  <key>CFBundleExecutable</key><string>${built.name}</string>
                  <key>CFBundleName</key><string>libnotify native check</string>
                  <key>CFBundlePackageType</key><string>APPL</string>
                  <key>CFBundleVersion</key><string>1</string>
                  <key>LSUIElement</key><true/>
                </dict>
                </plist>
                """.trimIndent() + "\n",
            )
            File(macOsDir, built.name)
        }
        (this as Exec).commandLine(executable.absolutePath)
        // An address of the shape TestBus insists on, so a check run by hand
        // cannot post to the desktop's session bus. The program starts the
        // daemon on it itself.
        if (linux) environment("DBUS_SESSION_BUS_ADDRESS", "unix:abstract=libnotify-it-${UUID.randomUUID()}")
    }
}

// The same check program on the JVM under the GraalVM tracing agent, writing
// what it observed to build/native-agent. The JDK entries for AWT and ImageIO
// differ per platform, and this is how they are recorded on each one. CI
// uploads the output. Run with a GraalVM as the Gradle JVM.
tasks.register<JavaExec>("nativeAgentRun") {
    group = "verification"
    description = "Run this platform's check program on the JVM under the native-image agent."
    val main = nativeCheckMain
    onlyIf("a check program for this OS") { main != null }
    classpath = files(integrationTestSources.map { it.runtimeClasspath })
    mainClass.set(main ?: "none")
    val output = layout.buildDirectory.dir("native-agent").get().asFile.absolutePath
    jvmArgs("--enable-native-access=ALL-UNNAMED", "-agentlib:native-image-agent=config-output-dir=$output")
    val linux = hostIsLinux
    doFirst {
        if (linux) {
            (this as JavaExec).environment("DBUS_SESSION_BUS_ADDRESS", "unix:abstract=libnotify-it-${UUID.randomUUID()}")
        }
    }
}

tasks.withType<Jar>().configureEach {
    manifest {
        attributes(
            "Implementation-Title" to "libnotify",
            "Implementation-Version" to project.version,
            "Implementation-Vendor" to "Kitty-Hivens",
        )
    }
}

// Maven Central publishing via the vanniktech plugin (new Central Portal,
// central.sonatype.com). It builds the sources + javadoc jars, signs every
// artifact, assembles the deployment bundle, and uploads it to the Central
// Portal Publisher API.
//
// Secrets come from ~/.gradle/gradle.properties or env -- NEVER commit them:
//   mavenCentralUsername / mavenCentralPassword : Central Portal user token
//       (Central Portal -> Account -> Generate User Token), NOT the login.
//   signingInMemoryKey / signingInMemoryKeyPassword (+ optional ...KeyId) :
//       the ASCII-armored GPG private key + its passphrase.
//
// Publish: push a vX.Y.Z tag and .github/workflows/publish.yml does the rest,
// passing the tag as -PappVersion and signing with the key CI holds. From a
// workstation the same release is `./gradlew publishToMavenCentral
// -PappVersion=X.Y.Z --no-configuration-cache`, signing through the keyring.
// Pass the version either way: gradle.properties pins appVersion to a
// SNAPSHOT, so the git-describe fallback above never gets to run.
// automaticRelease then carries the deployment all the way through instead of
// leaving it VALIDATED in the portal waiting for a manual Publish click.
mavenPublishing {
    publishToMavenCentral(automaticRelease = true)
    // -PskipSigning is for publishing to mavenLocal or from JitPack, where no
    // key is unlocked and signing, which runs for every repository, would stop
    // the publish outright. Central refuses an unsigned upload, so the switch
    // cannot ship anything unsigned.
    if (!providers.gradleProperty("skipSigning").isPresent) signAllPublications()
    coordinates("dev.hivens", "libnotify", project.version.toString())
    pom {
        name.set("libnotify")
        description.set("Cross-platform desktop notifications for JVM 22+ via Project Panama.")
        url.set("https://github.com/Kitty-Hivens/libnotify")
        licenses {
            license {
                name.set("Apache-2.0")
                url.set("https://www.apache.org/licenses/LICENSE-2.0.txt")
            }
        }
        developers {
            developer {
                id.set("kitty-hivens")
                name.set("Kitty-Hivens")
            }
        }
        scm {
            url.set("https://github.com/Kitty-Hivens/libnotify")
            connection.set("scm:git:https://github.com/Kitty-Hivens/libnotify.git")
        }
    }
}

signing {
    // Local release signs through the gpg keyring: BouncyCastle's in-memory
    // reader chokes on modern GnuPG secret-key exports ("checksum mismatch"),
    // so we hand signing to the gpg command. CI can still inject an in-memory
    // key via signingInMemoryKey (vanniktech handles that), in which case we
    // leave signing to it and skip useGpgCmd.
    if (!providers.gradleProperty("signingInMemoryKey").isPresent &&
        System.getenv("ORG_GRADLE_PROJECT_signingInMemoryKey") == null
    ) {
        useGpgCmd()
    }
}
