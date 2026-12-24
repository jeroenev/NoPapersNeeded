import org.gradle.jvm.toolchain.JavaLanguageVersion
import org.jetbrains.compose.desktop.application.dsl.TargetFormat
import org.jetbrains.compose.desktop.application.tasks.AbstractJPackageTask

plugins {
    id("org.jetbrains.kotlin.jvm")
    id("npn.toolchain")
    alias(libs.plugins.composeMultiplatform)
    alias(libs.plugins.composeCompiler)
}

// The JDK that jlink/jpackage bundle as the app's runtime: the build JDK, which is newer than the
// bytecode target (see libs.versions.toml), so the desktop app gets current AWT/HiDPI fixes. It
// must be a toolchain JDK, not the system JVM: a system JDK without jlink/jpackage fails
// compose.desktop's checkRuntime.
val runtimeJdk =
    javaToolchains.launcherFor {
        languageVersion.set(JavaLanguageVersion.of(libs.versions.jdk.get()))
    }

dependencies {
    implementation(projects.cli)
    implementation(projects.composeApp)
    implementation(projects.core)
    implementation(compose.desktop.currentOs)
    implementation(libs.compose.components.resources)
    implementation(libs.kotlinx.coroutines.swing)

    testImplementation(kotlin("test"))
    testImplementation(libs.kotlinx.coroutines.test)
}

tasks.test {
    useJUnit()
}

val npnAppName = "no-papers-needed"
val npnVersion = NpnVersion.of(project)
val npnAppVersion = npnVersion.name
// The channel the AppImage's embedded update info names: AppImageUpdate resolves `latest` to the
// newest stable release and `latest-pre` to the newest pre-release. 0.x is the beta channel
// (release.yml), so a beta AppImage follows pre-releases; Gear Lever and the classic AppImageUpdate
// only know `latest` and read any other value as a tag name, which leaves a beta AppImage to the
// app's own update banner.
val appImageChannel = if (npnVersion.major == 0) "latest-pre" else "latest"
val npnDisplayName = "No papers needed"
// The maker, as every package names it: the .deb's Maintainer, the .rpm's Packager, the MSI's
// manufacturer. jpackage's default is "Unknown".
val npnVendor = "Jeroen Evens"
// The address the .deb's Maintainer field carries; jpackage has no other way to set it.
val npnMaintainerEmail = "usual-filter-even@duck.com"
val npnFlatpakId = "io.github.jeroenev.NoPapersNeeded"
val npnDescription = "Personal paperless document library"
val npnMainClass = "dev.npn.desktop.MainKt"

// GNOME (and other Wayland/X11 shells) identify a window by its WM_CLASS and look up the
// matching .desktop entry to decide which taskbar icon to show; the window's own icon is
// not used for that. AWT derives WM_CLASS from the main class with dots turned into
// dashes, so every desktop entry we ship has to advertise that exact string as
// StartupWMClass, or the taskbar falls back to a generic icon.
val npnWmClass = npnMainClass.replace('.', '-')

// Rendered from design/branding/icon.svg by `mise icons`. They live in the resource
// dir so the same PNG is both the jpackage icon and the runtime window icon.
val npnIconPng = layout.projectDirectory.file("src/main/resources/icon.png")
val npnIconIco = layout.projectDirectory.file("src/main/resources/icon.ico")

// Files jpackage puts in the app image beside the app, which finds them through
// compose.application.resources.dir: the bundled rclone on every host, and on Windows the bundled
// Tesseract (stageAppResources below).
val isWindowsHost = System.getProperty("os.name").startsWith("Windows")
val windowsAppResources = layout.buildDirectory.dir("tesseract-windows/app-resources")
val appResources = layout.buildDirectory.dir("app-resources")

compose.desktop {
    application {
        mainClass = npnMainClass

        // Use the toolchain runtime JDK (foojay-provisioned) for jlink/jpackage.
        javaHome =
            runtimeJdk
                .get()
                .metadata.installationPath.asFile.absolutePath

        // Skiko, the bundled SQLite driver and JNA load native libraries from the classpath. JDK 24+
        // warns about that unless native access is granted, and later releases will refuse it.
        jvmArgs("--enable-native-access=ALL-UNNAMED")

        // 8-byte instead of 12-byte object headers (JEP 519, a product option since JDK 25): a
        // smaller heap and better cache use for the many small objects Compose and the index
        // allocate.
        jvmArgs("-XX:+UseCompactObjectHeaders")

        nativeDistributions {
            // jlink strips the runtime to a minimal module set. FileKit's Linux file picker
            // uses dbus-java, which needs com.sun.security.auth.module.UnixSystem from
            // jdk.security.auth; without it the app crashes when opening a file dialog.
            // java.sql and jdk.unsupported are commonly needed by JVM libraries too. jdk.net has
            // the socket option the command line's socket checks its client's user with.
            modules("jdk.security.auth", "java.sql", "jdk.unsupported", "jdk.net")

            // Windows formats only. The Linux .deb is built by the packageDeb task below
            // instead of by the plugin: the plugin appends its own --resource-dir after
            // freeArgs, so a custom .desktop template can never win, and without one the
            // installed entry has no StartupWMClass. See the task for details.
            targetFormats(TargetFormat.Msi, TargetFormat.Exe)
            packageName = npnAppName
            packageVersion = npnAppVersion
            description = npnDescription
            // jpackage defaults the vendor to "Unknown", which becomes the .deb Maintainer and the
            // MSI manufacturer (what Windows shows as the publisher).
            vendor = npnVendor
            licenseFile.set(rootProject.file("LICENSE"))
            appResourcesRootDir.set(appResources)
            linux {
                shortcut = true
                iconFile.set(npnIconPng)
            }
            windows {
                menuGroup = "No Papers Needed"
                shortcut = true
                // Fixed per-app GUID so MSI upgrades replace prior installs instead of stacking.
                upgradeUuid = "8757e6c9-527e-412d-99a5-548042266c22"
                // Multi-resolution .ico (16-256 px). Building the MSI downloads WiX tooling at
                // build time (needs network), like appimagetool for AppImage.
                iconFile.set(npnIconIco)
            }
        }
    }
}

// createDistributable's output, in a directory of its own: the jpackage app image, with the bundled
// runtime and the launcher.
val distributableAppImages = "compose/binaries/main/app"
val distributableAppImage = layout.buildDirectory.dir("$distributableAppImages/$npnAppName")

// --- JDK AOT cache --------------------------------------------------------
// Every package is built from this copy of the app image, which carries a cache of the classes a
// start loads (DEVELOPMENT.md, "The AOT cache"). Making it runs the app once;
// -Pnpn.aot.skip=true packages the app without it, for a quick local build, never for a release.
val aotAppImages = "aot/app"
val trainAotCache =
    tasks.register<TrainAotCacheTask>("trainAotCache") {
        group = "compose desktop"
        description = "Adds a JDK AOT cache, recorded by running the app on the demo library, to the app image."
        dependsOn("createDistributable")
        appImages.set(layout.buildDirectory.dir(distributableAppImages))
        library.set(rootProject.layout.projectDirectory.dir("design/demo-library/library"))
        appName.set(npnAppName)
        outDir.set(layout.buildDirectory.dir(aotAppImages))
    }
val aotSkip =
    providers
        .gradleProperty("npn.aot.skip")
        .map { it.toBoolean() }
        .getOrElse(false)
val packagedAppImages = if (aotSkip) distributableAppImages else aotAppImages
val packagedAppImage = layout.buildDirectory.dir("$packagedAppImages/$npnAppName")
val createPackagedAppImage: Any = if (aotSkip) "createDistributable" else trainAotCache

// The plugin builds the Windows installers from createDistributable's own image. It registers and
// configures their tasks after this script, so this waits until the plugin is done.
afterEvaluate {
    tasks.withType<AbstractJPackageTask>().named { it == "packageMsi" || it == "packageExe" }.configureEach {
        dependsOn(createPackagedAppImage)
        appImage.set(layout.buildDirectory.dir(packagedAppImages))
    }
}

// Every Linux package ships the one desktop entry template (linux/), so they share its categories
// and StartupWMClass; each fills in how it starts the app and names its icon.
fun desktopEntry(
    name: String,
    exec: String,
    icon: String,
) = tasks.register<RenderTemplateTask>(name) {
    template.set(layout.projectDirectory.file("linux/$npnAppName.desktop"))
    tokens.putAll(
        mapOf(
            "NAME" to npnDisplayName,
            "COMMENT" to npnDescription,
            "EXEC" to exec,
            "ICON" to icon,
            "WM_CLASS" to npnWmClass,
        ),
    )
    outFile.set(layout.buildDirectory.file("desktop-entries/$name.desktop"))
}

// --- Linux .deb and .rpm packaging ---------------------------------------
// Built here by running jpackage on the app image, not by the Compose plugin, which cannot pass
// jpackage our desktop entry template (see PackageLinuxInstallerTask). jpackage's built-in one has
// no StartupWMClass, so the shell would not match the running window to the installed entry and
// would show a generic taskbar icon. The .rpm needs `rpmbuild` on the host (the `rpm` package on
// Debian/Ubuntu).

// jpackage fills in the installed launcher and icon paths itself.
val jpackageDesktopEntry = desktopEntry("jpackageDesktopEntry", "APPLICATION_LAUNCHER", "APPLICATION_ICON")

val jpackageResourceDir = layout.buildDirectory.dir("jpackage-resources")

// Packaging from an app image does not reuse the icon inside it, so the icon goes here too, or the
// entry falls back to the default Java coffee cup.
val prepareJPackageResources =
    tasks.register<Sync>("prepareJPackageResources") {
        group = "compose desktop"
        description = "Stages the jpackage overrides for the Linux desktop entry and its icon."
        from(jpackageDesktopEntry) { rename(".*", "$npnAppName.desktop") }
        from(npnIconPng) { rename(".*", "$npnAppName.png") }
        into(jpackageResourceDir)
    }

fun PackageLinuxInstallerTask.packageAs(type: String) {
    group = "compose desktop"
    description = "Builds a Linux .$type from the jpackage app-image output."
    dependsOn(createPackagedAppImage, prepareJPackageResources)

    packageType.set(type)
    appImageSrc.set(packagedAppImage)
    resourceDir.set(jpackageResourceDir)
    licenseFile.set(rootProject.layout.projectDirectory.file("LICENSE"))
    jpackageTool.set(
        runtimeJdk
            .get()
            .metadata.installationPath
            .file("bin/jpackage")
            .asFile.absolutePath,
    )
    appName.set(npnAppName)
    appVersion.set(npnAppVersion)
    appDescription.set(npnDescription)
    appVendor.set(npnVendor)
    maintainerEmail.set(npnMaintainerEmail)
    destinationDir.set(layout.buildDirectory.dir("compose/binaries/main/$type"))
}

tasks.register<PackageLinuxInstallerTask>("packageDeb") { packageAs("deb") }
tasks.register<PackageLinuxInstallerTask>("packageRpm") { packageAs("rpm") }

// The plugin has no Linux target format of its own now, so it does not register
// `packageDistributionForCurrentOS` there; on Linux, use `packageDeb` and `packageRpm`.
// On Windows the plugin still owns that task and produces the .msi/.exe.

// --- AppImage packaging ---------------------------------------------------
// appimagetool wraps the app image; it is downloaded into build/appimagetool/ (needs network), not
// next to the AppImage: the workflows publish every *.AppImage in build/appimage/. It is a tagged
// release, pinned by hash: the release job runs this binary, so it must be the bytes that were
// reviewed, never whatever the rolling "continuous" release holds that day. To bump it, take the
// SHA-256 GitHub lists for the asset on the release page. The runtime every AppImage starts with
// is pinned the same way: left to itself, appimagetool downloads the "continuous" one.
val appImageArch = "x86_64"
val appImageToolVersion = "1.9.1"
val appImageToolUrl =
    "https://github.com/AppImage/appimagetool/releases/download/$appImageToolVersion/appimagetool-$appImageArch.AppImage"
val appImageToolSha256 = "ed4ce84f0d9caff66f50bcca6ff6f35aae54ce8135408b3fa33abfc3cb384eb0"
val appImageRuntimeVersion = "20251108"
val appImageRuntimeUrl =
    "https://github.com/AppImage/type2-runtime/releases/download/$appImageRuntimeVersion/runtime-$appImageArch"
val appImageRuntimeSha256 = "2fca8b443c92510f1483a883f60061ad09b46b978b2631c807cd873a47ec260d"

val downloadAppImageTool =
    tasks.register<DownloadAppImageToolTask>("downloadAppImageTool") {
        url.set(appImageToolUrl)
        sha256.set(appImageToolSha256)
        outFile.set(layout.buildDirectory.file("appimagetool/appimagetool.AppImage"))
    }

val downloadAppImageRuntime =
    tasks.register<DownloadAppImageToolTask>("downloadAppImageRuntime") {
        url.set(appImageRuntimeUrl)
        sha256.set(appImageRuntimeSha256)
        outFile.set(layout.buildDirectory.file("appimagetool/runtime-$appImageArch"))
    }

val appImageDesktopEntry = desktopEntry("appImageDesktopEntry", npnAppName, npnAppName)

val packageAppImage =
    tasks.register<PackageAppImageTask>("packageAppImage") {
        group = "compose desktop"
        description = "Builds a Linux AppImage from the jpackage app-image output."
        dependsOn(createPackagedAppImage)

        appName.set(npnAppName)
        desktopEntry.set(appImageDesktopEntry.flatMap { it.outFile })
        arch.set(appImageArch)
        // AppImageUpdate (and launchers such as Gear Lever) fetch the .zsync of the release the
        // update info names, and the release has to upload it next to the AppImage.
        updateInfo.set(
            "gh-releases-zsync|jeroenev|NoPapersNeeded|$appImageChannel|" +
                "$npnAppName-*-$appImageArch.AppImage.zsync",
        )
        appImageSrc.set(packagedAppImage)
        appImageTool.set(downloadAppImageTool.flatMap { it.outFile })
        runtimeFile.set(downloadAppImageRuntime.flatMap { it.outFile })
        iconFile.set(npnIconPng)
        appDir.set(layout.buildDirectory.dir("appimage/AppDir"))
        outFile.set(layout.buildDirectory.file("appimage/$npnAppName-$npnAppVersion-$appImageArch.AppImage"))
        // appimagetool names the .zsync after the AppImage it writes.
        zsyncFile.set(layout.file(outFile.map { it.asFile.resolveSibling("${it.asFile.name}.zsync") }))
    }

// --- Bundled Tesseract (Windows) -------------------------------------------
// Desktop OCR shells out to the `tesseract` CLI (TesseractCliEngine). Linux users install it with
// their package manager and the Flatpak builds it in, but almost no Windows machine has one, so a
// Windows build ships its own: tesseract.exe and the DLLs it links, taken from the UB Mannheim
// installer (upstream publishes no Windows binaries; this is the build its docs point to), plus
// the fast models of every language the app UI is translated into. Compose copies the "windows"
// folder of the app resources into the app image, where AppEnvironment.desktop.kt finds it.
val tesseractWindowsInstallerUrl =
    "https://github.com/UB-Mannheim/tesseract/releases/download/v5.4.0.20240606/tesseract-ocr-w64-setup-5.4.0.20240606.exe"
val tesseractWindowsInstallerSha256 = "c885fff6998e0608ba4bb8ab51436e1c6775c2bafc2559a19b423e18678b60c9"

// tesseract.exe and the DLLs it loads, transitively: every import in the installer's own
// folder (the rest are Windows system DLLs). Recompute when bumping the installer, e.g. with
// `objdump -p` on the extracted files; the CI smoke test fails if one is missing.
val tesseractWindowsFiles =
    listOf(
        "tesseract.exe",
        "libarchive-13.dll",
        "libb2-1.dll",
        "libbz2-1.dll",
        "libcrypto-3-x64.dll",
        "libdeflate.dll",
        "libexpat-1.dll",
        "libgcc_s_seh-1.dll",
        "libgif-7.dll",
        "libiconv-2.dll",
        "libjbig-0.dll",
        "libjpeg-8.dll",
        "libleptonica-6.dll",
        "libLerc.dll",
        "liblz4.dll",
        "liblzma-5.dll",
        "libopenjp2-7.dll",
        "libpng16-16.dll",
        "libsharpyuv-0.dll",
        "libstdc++-6.dll",
        "libtesseract-5.dll",
        "libtiff-6.dll",
        "libwebp-7.dll",
        "libwebpmux-3.dll",
        "libwinpthread-1.dll",
        "libzstd.dll",
        "zlib1.dll",
    )

// The tessdata_fast models a Windows build bundles, one per UI language: tessdata-fast.txt.
val tessdataFastBaseUrl = "https://github.com/tesseract-ocr/tessdata_fast/raw/4.1.0"
val tessdataFastModelList = layout.projectDirectory.file("tessdata-fast.txt")
val tessdataFastModels = providers.fileContents(tessdataFastModelList).asText.map(TessdataModels::parse)

// BundledTessdataTest holds the Flatpak manifest's models and OcrLanguages.BUNDLED to that same
// list. It reads the files from the project directory, its working directory.
tasks.test {
    inputs.files(tessdataFastModelList, "flatpak/$npnFlatpakId.yml")
    systemProperty("npn.tessdataFastBaseUrl", tessdataFastBaseUrl)
}

val prepareWindowsTesseract =
    tasks.register<PrepareWindowsTesseractTask>("prepareWindowsTesseract") {
        group = "compose desktop"
        description = "Stages the Tesseract binary and language models that Windows builds bundle."
        installerUrl.set(tesseractWindowsInstallerUrl)
        installerSha256.set(tesseractWindowsInstallerSha256)
        files.set(tesseractWindowsFiles)
        modelBaseUrl.set(tessdataFastBaseUrl)
        models.set(tessdataFastModels)
        downloadDir.set(layout.buildDirectory.dir("tesseract-windows/downloads"))
        outDir.set(windowsAppResources)
    }

// --- Linux tarball (Flatpak input) -------------------------------------------
// The jpackage app image plus the files a desktop install needs, in the layout the Flatpak
// manifest (desktopApp/flatpak/) installs from: app/ is the app image, share/ holds the
// desktop entry, metainfo and icon. `mise package-flatpak` builds from the staged directory;
// releases publish the tarball, which is what Flathub builds from.
val linuxBundleName = "$npnAppName-$npnAppVersion-linux-x86_64"

// The release date is the built commit's, which keeps the tarball reproducible.
val renderMetainfo =
    tasks.register<RenderTemplateTask>("renderMetainfo") {
        template.set(layout.projectDirectory.file("flatpak/$npnFlatpakId.metainfo.xml"))
        tokens.put("VERSION", npnAppVersion)
        tokens.put(
            "DATE",
            providers
                .exec { commandLine("git", "log", "-1", "--format=%cs") }
                .standardOutput.asText
                .map { it.trim() },
        )
        outFile.set(layout.buildDirectory.file("linux-bundle/metainfo/$npnFlatpakId.metainfo.xml"))
    }

val flatpakDesktopEntry = desktopEntry("flatpakDesktopEntry", npnAppName, npnFlatpakId)

val linuxBundleStage = layout.buildDirectory.dir("linux-bundle/stage")

val stageLinuxBundle =
    tasks.register<Sync>("stageLinuxBundle") {
        group = "compose desktop"
        description = "Stages the app image with its desktop entry, metainfo and icon."
        dependsOn(createPackagedAppImage)
        into(linuxBundleStage)
        // jlink leaves the runtime's legal notices read-only, so the copy cannot overwrite them.
        doFirst { (this as Sync).destinationDir.deleteRecursively() }
        from(packagedAppImage) { into("app") }
        from(flatpakDesktopEntry) {
            rename(".*", "$npnFlatpakId.desktop")
            into("share")
        }
        from(renderMetainfo) { into("share") }
        from(npnIconPng) {
            rename(".*", "$npnFlatpakId.png")
            into("share")
        }
    }

// Reads the archive back for the check below.
interface InjectedArchives {
    @get:Inject
    val archives: ArchiveOperations
}

tasks.register<Tar>("packageLinuxTarball") {
    group = "compose desktop"
    description = "Builds the Linux .tar.gz that Flathub builds the Flatpak from."
    from(stageLinuxBundle) { into(linuxBundleName) }
    compression = Compression.GZIP
    archiveFileName.set("$linuxBundleName.tar.gz")
    destinationDirectory.set(layout.buildDirectory.dir("linux-bundle"))
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
    // Flathub copies app/ with the modes this archive stores, so a launcher or JDK helper stored
    // without its execute bit is an app that cannot start (or start Tesseract). Gradle's archives
    // store fixed modes (0644 for every file) unless told to keep the staged ones; the check below
    // fails the task if an executable lost its bit anyway.
    useFileSystemPermissions()

    val archives = objects.newInstance<InjectedArchives>().archives
    val archive = destinationDirectory.file(archiveFileName)
    val stage = linuxBundleStage
    val into = linuxBundleName
    val launcher = "app/bin/$npnAppName"
    doLast { ArchiveModes.requireExecutablesKept(archives.tarTree(archive), stage.get().asFile, into, launcher) }
}

// --- Bundled rclone --------------------------------------------------------
// Cloud sync shells out to rclone, so every desktop package carries the official build for the
// host platform in its app resources, `rclone/rclone` (`rclone.exe` on Windows), where core's
// bundledRcloneBinary() looks after the NPN_RCLONE override. Pinned by hash like every download a package ships: the values are the ones
// rclone lists in the PGP-signed SHA256SUMS of the release (check its signature when bumping).
val rcloneVersion = "v1.76.0"
val rcloneSha256 =
    mapOf(
        "linux-amd64" to "b00f00b3266c3764413afe599d3ec316f6f43b3e0ea8a0bc1d186d2133e46df7",
        "linux-arm64" to "ee169016675e23a69d77240565133ff7dbc9b33d16fa8f7053d4af39f1eaeb78",
        "osx-amd64" to "4f5835733d52b818340f97b1fc0348a70461534d123363a183ca2b660219595a",
        "osx-arm64" to "e72dc90b70f4947a7b72b61bde4a4fbba5777b2874fb448951ffdde67ebd0ab7",
        "windows-amd64" to "8b4fd2737ade4e70c057ef4a49deb7cffe94b0fb9d7587c189d149823f21a1dc",
    )

val rclonePlatform: String =
    run {
        val os = System.getProperty("os.name").lowercase()
        val arch = System.getProperty("os.arch").lowercase()
        val osPart =
            when {
                os.contains("win") -> "windows"
                os.contains("mac") -> "osx"
                else -> "linux"
            }
        val archPart = if (arch.contains("aarch64") || arch.contains("arm64")) "arm64" else "amd64"
        "$osPart-$archPart"
    }
val rcloneExecutable = if (rclonePlatform.startsWith("windows")) "rclone.exe" else "rclone"

val downloadRclone =
    tasks.register<DownloadRcloneTask>("downloadRclone") {
        group = "compose desktop"
        description = "Downloads the pinned rclone build for this host and verifies its checksum."
        version.set(rcloneVersion)
        platform.set(rclonePlatform)
        // Checked when the task runs, so a host without a pinned build only fails what needs rclone.
        val platform = rclonePlatform
        val pinned = rcloneSha256[platform]
        sha256.set(providers.provider { pinned ?: throw GradleException("No pinned rclone checksum for $platform") })
        binary.set(layout.buildDirectory.file("rclone/$rcloneExecutable"))
    }

// The app resources: Compose copies `common/` and the host OS's folder into the app image (and
// every package is built from that image, the Windows installers included).
val stageAppResources =
    tasks.register<Sync>("stageAppResources") {
        group = "compose desktop"
        description = "Stages the files the app image carries beside the app: rclone, and Tesseract on Windows."
        from(downloadRclone) { into("common/rclone") }
        if (isWindowsHost) from(prepareWindowsTesseract)
        into(appResources)
    }

// Compose registers prepareAppResources after this script is evaluated, so match it by name
// lazily instead of looking it up now.
tasks.named { it == "prepareAppResources" }.configureEach { dependsOn(stageAppResources) }

// jpackage copies the app resources into the app image without their execute bits, and an installed
// package (root-owned, or a read-only AppImage) cannot get them back: give the engine its bit here,
// in the app image every Linux package is built from.
tasks.named { it == "createDistributable" }.configureEach {
    val appImage = distributableAppImage
    doLast {
        appImage
            .get()
            .asFile
            .walk()
            .filter { it.isFile && it.name == "rclone" && it.parentFile.name == "rclone" }
            .forEach { it.setExecutable(true, false) }
    }
}

// `mise hot` / `mise desktop` run from source, with no app image for the lookup to find: point the
// app at the engine this build downloaded, so the cloud pane works without rclone on PATH.
tasks.named { it == "run" || it == "hotRun" }.configureEach {
    dependsOn(downloadRclone)
    if (this is JavaExec) {
        systemProperty(
            "npn.rclone",
            layout.buildDirectory
                .file("rclone/$rcloneExecutable")
                .get()
                .asFile.path,
        )
    }
}
