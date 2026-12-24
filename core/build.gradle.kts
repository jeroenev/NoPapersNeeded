plugins {
    id("npn.kmp-module")
    alias(libs.plugins.kotlinxSerialization)
    alias(libs.plugins.ksp)
    alias(libs.plugins.kover)
    alias(libs.plugins.room3)
}

// Kover instruments the tests only when coverage is asked for, `-Pnpn.coverage=true` (CI's pushes,
// for composeApp's report, which takes in core's): instrumented, every test run is slower, and only
// the report reads what it records. Same switch in composeApp.
kover {
    currentProject {
        instrumentation {
            disabledForAll.set(providers.gradleProperty("npn.coverage").map { !it.toBoolean() }.orElse(true))
        }
    }
}

// The model prices AI spend estimates fall back on (ModelPrices in buildSrc): a committed snapshot
// of models.dev's catalog, compiled into the app, so a build never fetches prices and every build of
// a commit prices alike. `./gradlew :core:updateModelPrices` refreshes it; review its diff.
val modelPriceSnapshot = layout.projectDirectory.file("pricing/models-dev.tsv")
val generateModelPriceSnapshot =
    tasks.register<GenerateModelPriceSnapshotTask>("generateModelPriceSnapshot") {
        snapshot.set(modelPriceSnapshot)
        outDir.set(layout.buildDirectory.dir("generated/modelPrices/commonMain/kotlin"))
    }
tasks.register<UpdateModelPricesTask>("updateModelPrices") {
    group = "npn"
    description = "Rewrites core/pricing/models-dev.tsv from models.dev's live catalog."
    url.set("https://models.dev/api.json")
    // models.dev's id of every provider the app prices (AiPriceTables.catalogId).
    providers.set(listOf("anthropic", "deepseek", "google", "mistral", "openai", "opencode-go", "openrouter"))
    snapshot.set(modelPriceSnapshot)
}

kotlin {
    // `jvmShared` is what Android and desktop have in common beyond commonMain: java.nio and
    // java.security. The direct-filesystem library implementation lives there so Android's
    // library storage is the very same class the desktop app runs, not a port of it.
    applyDefaultHierarchyTemplate {
        common {
            group("jvmShared") {
                withJvm()
                withAndroidTarget()
            }
        }
    }

    android {
        namespace = "dev.npn.core"

        // Runs commonTest against the Android target on a host JVM, and gives androidMain code
        // (tree uris, MLKit wrappers) a test source set it never had. Without it, everything in
        // commonTest is only ever verified through the `desktop` target.
        withHostTest {}
        withDeviceTest {}
    }

    sourceSets {
        // The hierarchy template matches the `desktop` jvm target but not the AGP multiplatform
        // library target, so the Android edge into `jvmShared` is drawn by hand.
        val jvmSharedMain = getByName("jvmSharedMain")
        jvmSharedMain.dependencies {
            compileOnly(libs.jna)
        }
        androidMain.get().dependsOn(jvmSharedMain)

        commonMain {
            kotlin.srcDir(generateModelPriceSnapshot.flatMap { it.outDir })
        }
        commonMain.dependencies {
            implementation(libs.kotlinx.coroutines.core)
            implementation(libs.kotlinx.serialization.json)
            implementation(libs.kotlinx.datetime)
            implementation(libs.room3.runtime)
            implementation(libs.sqlite.bundled)
            implementation(libs.ktor.client.core)
        }
        androidMain.dependencies {
            implementation(project.dependencies.variantOf(libs.jna) { artifactType("aar") })
            implementation(libs.androidx.core.ktx)
            implementation(libs.androidx.documentfile)
            implementation(libs.pdfbox.android)
            implementation(libs.mlkit.text.recognition)
            implementation(libs.ktor.client.okhttp)
        }
        getByName("desktopMain") {
            dependencies {
                implementation(libs.jna)
                implementation(libs.pdfbox)
                implementation(libs.ktor.client.cio)
                // Email import is desktop-only: Android never sees Jakarta Mail on its classpath, nor
                // the HTML parser that reads an HTML-only email's text for its PDF.
                implementation(libs.angus.mail)
                implementation(libs.jsoup)
            }
        }
    }
}

room3 {
    schemaDirectory("$projectDir/schemas")
}

dependencies {
    add("kspAndroid", libs.room3.compiler)
    add("kspDesktop", libs.room3.compiler)
    // The email transport's tests against a real IMAP server, in-process. GreenMail brings its own
    // copy of the Angus implementation; the one the app ships is the one tested.
    addProvider<MinimalExternalModuleDependency, ExternalModuleDependency>(
        "desktopTestImplementation",
        libs.greenmail,
    ) {
        exclude(group = "org.eclipse.angus", module = "jakarta.mail")
    }
}

// Lint's model lists every component's source directories, KSP's output among them, but AGP does
// not order the test components' lint tasks after KSP; Gradle then refuses a build that runs both,
// such as a local `compileDeviceTests :androidApp:lintDebug` (CI runs them separately).
tasks.matching { it.name.endsWith("LintModel") || it.name.startsWith("lintAnalyze") }.configureEach {
    mustRunAfter(tasks.matching { it.name.startsWith("ksp") })
}

// The library simulation (docs/SIMULATION.md) reads how many seeds and steps to run, or the one seed
// to replay, from these: `./gradlew :core:desktopTest -Dnpn.sim.seed=1234` (or `-Pnpn.sim.seed=`)
// hands them to the test JVM, and a changed value reruns the task rather than reusing its result.
val simulationProperties =
    listOf(
        "npn.sim.seed",
        "npn.sim.seeds",
        "npn.sim.firstSeed",
        "npn.sim.steps",
        "npn.sim.traceDir",
        "npn.sim.maxReported",
        "npn.sim.budgetMinutes",
        "npn.sim.reportDir",
        "npn.sim.bisync",
    )
tasks.withType<Test>().configureEach {
    simulationProperties.forEach { key ->
        providers
            .systemProperty(key)
            .orElse(providers.gradleProperty(key))
            .orNull
            ?.let { systemProperty(key, it) }
    }
}

// The simulation's seeds are dealt over eight test classes (LibrarySimulationTest1..8) so a long
// run spreads over up to eight test JVMs, each running its seeds one after the other: seeds sharing
// a JVM slow each other down far more than they share the machine (docs/SIMULATION.md). An ordinary
// run takes at most four, so a build stays within its build slot's memory (gradle/build-slot.sh);
// `-Pnpn.test.forks=8` is the long simulation's. Gradle also caps the forks at --max-workers. Each
// test JVM gets Gradle's default heap, written out so the slot's budget does not move with Gradle.
val testForks =
    providers
        .gradleProperty("npn.test.forks")
        .map { it.toInt() }
        .orElse((Runtime.getRuntime().availableProcessors() / 2).coerceIn(1, 4))
// -Pnpn.test.jfr=<directory> (from the repository's root) records a Flight Recorder profile of each
// test JVM there, such as a simulation seed's (docs/SIMULATION.md, "Profiling a seed"); `jfr view
// hot-methods <file>` reads one.
val testRecordings = providers.gradleProperty("npn.test.jfr").map { rootDir.resolve(it) }
tasks.withType<Test>().matching { it.name == "desktopTest" }.configureEach {
    maxParallelForks = testForks.get().coerceIn(1, 8)
    maxHeapSize = "512m"
    // PackageCycleTest reads androidMain's sources too, which no classpath of this task carries.
    inputs
        .dir("src/androidMain/kotlin")
        .withPropertyName("androidMainSources")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    testRecordings.orNull?.let { dir ->
        dir.mkdirs()
        jvmArgs("-XX:StartFlightRecording=settings=profile,filename=${dir.absolutePath}/")
    }
}

// RcloneAndroidBackendsTest compares the Android engine's backends with the ones the wizard offers.
tasks.withType<Test>().matching { it.name == "desktopTest" }.configureEach {
    inputs
        .file(rootProject.layout.projectDirectory.file("androidApp/rclone/main.go"))
        .withPropertyName("androidRcloneMain")
        .withPathSensitivity(PathSensitivity.NONE)
}

// Mutation testing over the desktop target (docs/MUTATION_TESTING.md): on demand only, locally or
// through mutation.yml, never in `check`. The default packages take hours: mutation.yml runs them, split
// with -Pnpn.mutation.shard=2/6, and a laptop only a few named classes. -Pnpn.mutation.packages=a.b,c.d
// picks other packages (each with its subpackages), -Pnpn.mutation.threads the number of test processes.
val repoRoot: Directory = rootProject.layout.projectDirectory
val pitest =
    configurations.create("pitest") {
        isCanBeConsumed = false
    }
dependencies {
    pitest(libs.pitest.command.line)
}
val mutationCosts = layout.projectDirectory.file("mutation/costs.tsv")
tasks.register<MutationTestTask>("mutationTest") {
    group = "verification"
    description = "Mutation-tests core's index, app and journal packages against the desktop tests (PIT)."
    val desktopTest = tasks.named<Test>("desktopTest")
    val desktopMain = kotlin.jvm("desktop").compilations.getByName("main")
    val desktopTests = kotlin.jvm("desktop").compilations.getByName("test")
    classpath = pitest
    javaLauncher.set(desktopTest.flatMap { it.javaLauncher })
    workingDir = projectDir
    // The desktopTest task's own classpath, without that task: PIT runs the suite itself, for its
    // coverage, and taking the classpath from the task would run it a second time first.
    testClasspath.from(desktopTests.output.allOutputs, desktopTests.runtimeDependencyFiles)
    mutableCodePaths.from(desktopMain.output.classesDirs)
    sourceDirectories.from(desktopMain.allKotlinSourceSets.map { it.kotlin.srcDirs })
    targetPackages.set(
        providers
            .gradleProperty("npn.mutation.packages")
            .map { list -> list.split(',').map { it.trim() }.filter { it.isNotEmpty() } }
            .orElse(listOf("dev.npn.core.index", "dev.npn.core.app", "dev.npn.core.journal")),
    )
    targetTests.set(listOf("dev.npn.core.*"))
    // mutation.yml's reruns want a few methods of a class only.
    excludedMethods.set(
        providers.gradleProperty("npn.mutation.excludedMethods").orElse("").map { list ->
            MutationTestTask.KotlinDefaults.EXCLUDED_METHODS + list.split(',').filter { it.isNotEmpty() }
        },
    )
    excludedTestClasses.set(
        listOf(
            // Calls a paid AI endpoint when NPN_LIVE_AI is set, and is skipped otherwise.
            "dev.npn.core.ai.LiveEndpointProbeTest",
            // The library simulation runs its steps concurrently, so whether it kills a mutant can
            // change from run to run, and each run takes seconds against every mutant it covers.
            "dev.npn.core.sim.*",
        ),
    )
    threads.set(
        providers
            .gradleProperty("npn.mutation.threads")
            .map { it.toInt() }
            .orElse((Runtime.getRuntime().availableProcessors() / 2).coerceAtLeast(1)),
    )
    minionJvmArgs.set(listOf("-Xmx768m", "-Djava.awt.headless=true"))
    reportDirectory.set(layout.buildDirectory.dir("reports/pitest"))
    shard.set(providers.gradleProperty("npn.mutation.shard"))
    classCosts.set(mutationCosts)
    // -Pnpn.mutation.since=<git ref> mutates only the classes of core's main sources changed since
    // that ref (from where the branch left it): a fraction of the hours the packages take. Not a
    // measurement of the packages, so compareMutationScore is for full runs, or for two runs over the
    // same classes: -Pnpn.mutation.classes=a.b.C*,a.b.D* names them, before and after a change.
    val explicitClasses =
        providers.gradleProperty("npn.mutation.classes").map { list ->
            list.split(',').map { it.trim() }.filter { it.isNotEmpty() }
        }
    val changedClasses =
        providers.gradleProperty("npn.mutation.since").flatMap { ref ->
            providers
                .exec {
                    commandLine("git", "diff", "--name-only", "--diff-filter=AMR", "$ref...HEAD", "--", "core/src")
                    workingDir = repoRoot.asFile
                }.standardOutput.asText
                .map { changed ->
                    ChangedClassGlobs.of(changed.lines()).ifEmpty {
                        throw GradleException("No main Kotlin source in core changed since $ref: nothing to mutate.")
                    }
                }
        }
    // Neither property: the whole packages. An absent provider would unset the property, not fall
    // back to its convention, so the empty list is spelled out.
    targetClassGlobs.set(explicitClasses.orElse(changedClasses).orElse(emptyList()))
}

// What mutation.yml does with the reports (docs/MUTATION_TESTING.md). Paths are from the repository's root.
fun mutationFile(name: String) = repoRoot.file(providers.gradleProperty("npn.mutation.$name"))
val currentMutationReport = mutationFile("current").orElse(layout.buildDirectory.file("reports/pitest/mutations.xml"))
tasks.register<MergeMutationReportsTask>("mergeMutationReports") {
    description = "Joins the reports of a split mutation run, failing when a shard's is missing."
    shards.set(repoRoot.dir(providers.gradleProperty("npn.mutation.shards")))
    merged.set(mutationFile("merged"))
}
tasks.register<UpdateMutationCostsTask>("updateMutationCosts") {
    description = "Rewrites core/mutation/costs.tsv, which balances the shards, from a full run's report."
    report.set(mutationFile("report"))
    costs.set(mutationCosts)
}
tasks.register<PlanMutationRerunsTask>("planMutationReruns") {
    description = "Lists the methods two full mutation runs differ in, to run them again on both versions."
    baseline.set(mutationFile("baseline"))
    current.set(currentMutationReport)
    plan.set(mutationFile("rerunPlan"))
}

// Compares the last mutationTest report with an earlier run's mutations.xml and fails when a
// package's score dropped: ./gradlew :core:compareMutationScore -Pnpn.mutation.baseline=<file>.
// Compare runs over the same classes.
tasks.register<MutationScoreComparisonTask>("compareMutationScore") {
    group = "verification"
    description = "Fails when the mutation score of a package dropped against an earlier run's report."
    mustRunAfter("planMutationReruns")
    baseline.set(mutationFile("baseline"))
    current.set(currentMutationReport)
    rerunPlan.set(mutationFile("rerunPlan"))
    reruns.set(repoRoot.dir(providers.gradleProperty("npn.mutation.reruns")))
}

// On a fresh Windows machine PDFBox's first font lookup scans every system font to build its
// cache, which can outlast runTest's one-minute default in whichever test gets there first.
if (System.getProperty("os.name").startsWith("Windows")) {
    tasks.withType<Test>().configureEach {
        systemProperty("kotlinx.coroutines.test.default_timeout", "5m")
    }
}
