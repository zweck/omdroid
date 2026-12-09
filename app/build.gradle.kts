import java.nio.file.Files
import java.security.MessageDigest
import java.util.Properties
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.TaskAction

plugins {
    alias(libs.plugins.android.application)
}

// Delta overlays on the desktop guest image (docs/omarchy/image-updates-formats.md,
// section 2): rootfs/overlays/rootfs-<versionCode>.tar.zst, written by the packager.
// Each one is built against rootfs.bin, so only the omdroid flavour carries them (the
// tensorfold APK ships rootfs-agent.bin, another base). The directory may be missing
// or empty: then the list is empty and the APK applies no overlay.
val guestImageOverlaysDir = rootProject.file("rootfs/overlays")
val guestImageOverlayName = Regex("""rootfs-(\d+)\.tar\.zst""")
val guestImageOverlayNames: List<String> =
    (guestImageOverlaysDir.listFiles() ?: emptyArray())
        .filter { it.isFile && guestImageOverlayName.matches(it.name) }
        .sortedBy { guestImageOverlayName.matchEntire(it.name)!!.groupValues[1].toLong() }
        .map { it.name }

android {
    namespace = "com.phoshdroid.app"
    compileSdk { version = release(37) { minorApiLevel = 2 } }

    // A candidate can boot a separate guest while retaining the reference root.
    // Keep release builds on the normal path; this override is for local tests.
    val candidateDistro = providers.gradleProperty("omdroidTestDistro").orElse("omarchy").get()
    require(candidateDistro.matches(Regex("omarchy(?:-[a-z0-9-]+)?"))) { "Invalid test guest name" }
    buildFeatures.buildConfig = true

    defaultConfig {
        applicationId = "com.phoshdroid.app"
        minSdk = 31
        targetSdk = 35
        versionCode = 37
        versionName = "0.0.37-alpha"
        buildConfigField("String", "GUEST_DISTRO", "\"omarchy\"")

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        // The guest image this flavour ships. The asset name is the only thing that
        // differs: an agent APK carries the headless image, the desktop APK the full
        // one (see the asset staging further down and "Guest images" in
        // docs/omarchy/ARCHITECTURE.md).
        buildConfigField("String", "GUEST_IMAGE_ASSET", "\"rootfs.bin\"")
        buildConfigField("long", "GUEST_IMAGE_REQUIRED_BYTES", "6_500_000_000L")
        // The overlays on that image the launcher applies, ascending by versionCode,
        // comma-separated; empty when there are none (GuestImageOverlay.parseList).
        buildConfigField("String", "GUEST_IMAGE_OVERLAYS", "\"${guestImageOverlayNames.joinToString(",")}\"")
    }

    buildFeatures {
        // GUEST_IMAGE_ASSET / GUEST_IMAGE_REQUIRED_BYTES travel in BuildConfig, so the
        // launcher and the extractor never hard-code an asset name.
        buildConfig = true
    }

    flavorDimensions += "product"
    productFlavors {
        // Default Omdroid APK: desktop mode (LauncherActivity) plus headless TensorFold
        // mode (TensorFoldActivity) as a second launcher entry.
        create("omdroid") {
            dimension = "product"
            isDefault = true
        }
        // Standalone TensorFold APK: own applicationId, adaptive icon and label, with
        // TensorFoldActivity as the sole launcher entry and desktop mode stripped.
        create("tensorfold") {
            dimension = "product"
            applicationId = "com.phoshdroid.tensorfold"
            // The standalone app has its own release line: the APK must report the version
            // of the release it was published under, not Omdroid's. versionCode stays in
            // step so an update still replaces an older install in place.
            versionCode = 107
            versionName = "0.1.16-alpha"
            // Omdroid Agent ships the headless guest image, not the desktop one
            // (rootfs/package-omarchy-rootfs.sh --variant agent): ~980 MB extracted,
            // so the free-space precheck is a third of the desktop's.
            buildConfigField("String", "GUEST_IMAGE_ASSET", "\"rootfs-agent.bin\"")
            buildConfigField("long", "GUEST_IMAGE_REQUIRED_BYTES", "3_000_000_000L")
            // The overlays are built against rootfs.bin; the agent image has no chain.
            buildConfigField("String", "GUEST_IMAGE_OVERLAYS", "\"\"")
        }
    }

    androidResources {
        noCompress += listOf("zst", "gz", "tar", "bin")
    }

    buildTypes {
        debug {
            buildConfigField("String", "GUEST_DISTRO", "\"$candidateDistro\"")
        }
        release {
            isMinifyEnabled = false
            // Sign release with the debug keystore so `gradlew assembleRelease`
            // produces an installable APK out of the box. Replace with a real
            // signing config before publishing to a store.
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    lint {
        // Current lint supports the compiler metadata. A successful task must
        // mean the host report contains no errors.
        abortOnError = true
        checkReleaseBuilds = false
        // Only lint our own sources, not the transitive submodule outputs.
        checkDependencies = false
    }

    compileOptions {
        isCoreLibraryDesugaringEnabled = true
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    packaging {
        resources.excludes += "/META-INF/{AL2.0,LGPL2.1}"
        jniLibs.useLegacyPackaging = true
    }

    testOptions {
        unitTests.isIncludeAndroidResources = true
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

// The guest scripts travel with the APK (R3 H13). Keep this list identical to the
// "Applying overlay" block in rootfs/package-omarchy-rootfs.sh: the same guest
// scripts, fake-proc/, the UI-mode installer and the vendored Omamobile tree,
// installed into the guest's /etc/phoshdroid/.
// GuestOverlay.sync then rewrites whatever differs under
// <prefix>/var/lib/proot-distro/installed-rootfs/omarchy before a session starts,
// so an APK update reaches an existing install without wiping app data.
val guestOverlayAssetDir = layout.buildDirectory.dir("generated/guestOverlay/guest-overlay")
val guestOverlayManifest = layout.buildDirectory.file("generated/guestOverlay/guest-overlay.manifest")

val syncGuestOverlay =
    tasks.register<Sync>("syncGuestOverlay") {
        from(rootProject.file("rootfs/overlay/etc/phoshdroid")) {
            // Android's asset merger drops these too; they must not enter the manifest.
            exclude("**/__pycache__/**", "**/*.pyc", "**/node_modules/**")
            // Only the built static bundle (index.html, assets/, README.md) ships inside the APK.
            exclude(
                "ai/web/src/**",
                "ai/web/scripts/**",
                "ai/web/verify/**",
                "ai/web/package.json",
                "ai/web/package-lock.json",
                "ai/web/tsconfig.json",
                "ai/web/vite.config.ts",
            )
            include("start.sh", "session-child.sh", "omarchy-plugin-index.sh", "fit-x11.py", "omarchy-watch.py")
            include("bwrap-shim.sh")
            include("omdroid-ui.sh")
            include("omdroid-backgrounds.sh")
            include("omdroid-text-focus-run.sh")
            include("omdroid-text-focus-a11y-run.sh")
            include("omdroid-rootd.py", "sudo", "omdroid_root.py", "fakeroot", "yay")
            include("omdroid-repair-links.sh", "hardlinks.txt")
            // The currently packaged Arch Linux ARM mirror list, installed over the
            // image's stale 2020 copy by bin/omdroid-net-prep.py at session start.
            include("pacman-mirrorlist")
            include("omamobile/**")
            include("backgrounds/**")
            include("fake-proc/**")
            include("lib/**")
            // The passive text-focus sensor (docs/omarchy/ime-text-focus.md): the
            // aarch64 binary built by rootfs/build-text-focus.sh, installed at
            // /etc/phoshdroid/bin. GuestOverlay only marks .sh and .py files
            // executable, so omdroid-text-focus-run.sh chmods the binary itself.
            include("bin/**")
            include("packages/**")
            // R11 per-feature trees, each with an optional session-start.sh hook that
            // start.sh runs (mem: memory and software GPU, share: Android storage,
            // complete: Omarchy features under Android, audio: native output controls),
            // plus ai (headless TensorFold entry: omdroid-ai.sh, qwen-demo-server.py,
            // models.json, bin/vulkan_tf, bin/llama-server, bin/licenses/ + bin/README.md),
            // synced recursively into /etc/phoshdroid/ai/ on cold start. GuestOverlay marks
            // ai/bin/vulkan_tf and ai/bin/llama-server 0755.
            include("mem/**", "share/**", "complete/**", "audio/**", "ai/**")
        }
        into(guestOverlayAssetDir.map { it.dir("etc/phoshdroid") })
        inputs.file(rootProject.file("rootfs/package-desktop.py"))
        outputs.file(guestOverlayManifest)
        doLast {
            val root = guestOverlayAssetDir.get().asFile
            providers.exec {
                commandLine("python3", rootProject.file("rootfs/package-desktop.py"), "--prepare-overlay", root)
            }.result.get().assertNormalExitValue()
            val entries = root.walkTopDown().filter { it.isFile }.sortedBy { it.relativeTo(root).invariantSeparatorsPath }
            guestOverlayManifest.get().asFile.bufferedWriter().use { output ->
                output.appendLine("omdroid-overlay-v1")
                entries.forEach { file ->
                    val path = file.relativeTo(root).invariantSeparatorsPath
                    require(path.none { it == '\t' || it == '\n' || it == '\r' })
                    val digest = MessageDigest.getInstance("SHA-256")
                    file.inputStream().use { input ->
                        val buffer = ByteArray(65536)
                        while (true) {
                            val count = input.read(buffer)
                            if (count < 0) break
                            digest.update(buffer, 0, count)
                        }
                    }
                    val sha = digest.digest().joinToString("") { "%02x".format(it) }
                    output.appendLine("$sha\t${file.length()}\t$path")
                }
            }
        }
    }

// The registered dir is an asset ROOT, so it is the generated tree's parent: the
// APK then carries assets/guest-overlay/etc/phoshdroid/..., the path
// GuestOverlay.ASSET_ROOT reads. Every task that reads the assets (each variant's
// merge/package, and lint's report model) must wait for the copy, or Gradle
// flags an implicit dependency on the task's output.
//
// Both guest images are generated files in src/main/assets (gitignored): rootfs.bin
// is the Omarchy desktop guest and rootfs-agent.bin the headless agent guest
// (rootfs/package-omarchy-rootfs.sh --variant full|agent). An APK carries exactly
// one of them — together they are over a gigabyte — so each flavour stages the
// assets it ships; the agent APK also leaves the desktop payload out, because
// only LauncherActivity installs desktop.bin and the tensorfold manifest removes
// that activity. rootfs-agent.bin is verified before the tensorfold assets are
// merged, so a missing or wrong image fails the build.
val desktopGuestImage = "rootfs.bin"
val agentGuestImage = "rootfs-agent.bin"
val stagedGuestAssetsRoot = layout.buildDirectory.dir("generated/guestAssets")

val stageOmdroidAssets =
    tasks.register<Sync>("stageOmdroidAssets") {
        from(layout.projectDirectory.dir("src/main/assets")) {
            exclude(agentGuestImage)
        }
        into(stagedGuestAssetsRoot.map { it.dir("omdroid") })
    }

val stageTensorfoldAssets =
    tasks.register<Sync>("stageTensorfoldAssets") {
        from(layout.projectDirectory.dir("src/main/assets")) {
            // The standalone agent carries its own guest-runtime.properties in
            // src/tensorfold/assets/ (cohort=none) instead of inheriting the
            // desktop graphics cohort from src/main/assets/.
            exclude(desktopGuestImage, "desktop.bin", "desktop.properties", "guest-runtime.properties")
        }
        into(stagedGuestAssetsRoot.map { it.dir("tensorfold") })
    }

android.sourceSets.getByName("omdroid").assets.directories.add(stagedGuestAssetsRoot.get().dir("omdroid").asFile.absolutePath)
android.sourceSets.getByName("tensorfold").assets.directories.add(stagedGuestAssetsRoot.get().dir("tensorfold").asFile.absolutePath)

// The overlays travel like the guest scripts: copied into a generated asset root, so
// the APK carries assets/rootfs-<versionCode>.tar.zst next to rootfs.bin. Same name
// rule as GUEST_IMAGE_OVERLAYS above, so the list and the assets cannot disagree; a
// missing rootfs/overlays is no source, not a failure.
val guestImageOverlayAssetsRoot = layout.buildDirectory.dir("generated/guestImageOverlays")
val syncGuestImageOverlays =
    tasks.register<Sync>("syncGuestImageOverlays") {
        from(guestImageOverlaysDir) {
            include { !it.isDirectory && guestImageOverlayName.matches(it.name) }
        }
        into(guestImageOverlayAssetsRoot)
    }
android.sourceSets.getByName("omdroid").assets.srcDir(guestImageOverlayAssetsRoot.get().asFile.absolutePath)

val guestOverlayAssetsRoot = layout.buildDirectory.dir("generated/guestOverlay")
android.sourceSets.getByName("main").assets.directories.apply {
    clear()
    add(guestOverlayAssetsRoot.get().asFile.absolutePath)
}

tasks.matching {
    (it.name.startsWith("merge") && it.name.endsWith("Assets")) ||
        (it.name.startsWith("package") && it.name.endsWith("Assets")) ||
        it.name.contains("lint", ignoreCase = true)
}.configureEach {
    dependsOn(syncGuestOverlay, stageOmdroidAssets, stageTensorfoldAssets, syncGuestImageOverlays)
}

// A wrong agent image must fail here, not on the phone. The script asserts the
// headless runtime is present (python3, the ai tree, fake-proc, the Vulkan loader
// and the freedreno ICD with its dependencies) and that no desktop payload
// survives (cage, Hyprland, Quickshell, Chromium, fonts).
val verifyTensorfoldGuestImage =
    tasks.register<Exec>("verifyTensorfoldGuestImage") {
        group = "verification"
        description = "Asserts assets/rootfs-agent.bin is the headless agent guest image."
        // The guest images are gitignored build outputs and CI neither builds nor ships an APK,
        // so the verifier runs only when an image is actually present. A present-but-wrong image
        // still fails the build: that is the case this task exists for.
        val imageFile =
            layout.projectDirectory.file("src/main/assets/$agentGuestImage").asFile
        onlyIf {
            val present = imageFile.isFile
            if (!present) {
                logger.lifecycle(
                    "verifyTensorfoldGuestImage: $agentGuestImage is not present " +
                        "(gitignored build output; CI does not assemble APKs) - skipping verification",
                )
            }
            present
        }
        commandLine(
            "bash",
            rootProject.file("rootfs/verify-agent-image.sh").absolutePath,
            imageFile.absolutePath,
        )
        outputs.upToDateWhen { false }
    }

// The baked prefix seed (docs/omarchy/tools/bake-prefix-state.py): the agent instructions' prefilled
// KV state, so the FIRST engine start of an install restores it instead of prefilling 982 tokens
// (~90 s on the Fold). It is ~290 MB, so only the Agent APK carries it - this asset root is
// registered for the tensorfold source set alone, and the desktop APK's assets are untouched.
//
// An absent seed (CI, a fresh checkout, rootfs/prefix-seed is gitignored) is no seed, not a
// failure. A present seed is verified here - bytes and sha256 against its manifest, and its prompt
// digest against this tree's own warmup_system_prompt() - because a stale seed is 290 MB of weight
// that can never be loaded. Stale: skipped with a loud warning. Corrupt: a build error.
val prefixSeedDir = rootProject.file("rootfs/prefix-seed")
val stagedPrefixSeedRoot = layout.buildDirectory.dir("generated/guestPrefixSeed")
val prefixSeedVerifyReport = stagedPrefixSeedRoot.map { it.file("verify.properties") }

val stageGuestPrefixSeed =
    tasks.register("stageGuestPrefixSeed") {
        group = "build"
        description = "Stages the baked prefix seed as a tensorfold asset, or skips it when it is stale."
        inputs.files(
            rootProject.file("docs/omarchy/tools/bake-prefix-state.py"),
            rootProject.file("rootfs/overlay/etc/phoshdroid/ai/prefix_state_key.py"),
            rootProject.file("rootfs/overlay/etc/phoshdroid/ai/qwen-demo-server.py"),
            rootProject.file("rootfs/overlay/etc/phoshdroid/ai/models.json"),
        )
        // The seed directory is NOT an input: it is a gitignored build output that may be absent
        // (CI, a fresh checkout), and an input that must exist would fail the build there. The task
        // always runs (outputs.upToDateWhen) and reports what it found.
        outputs.dir(stagedPrefixSeedRoot)
        // A gate that goes "up to date" is not a gate.
        outputs.upToDateWhen { false }
        doLast {
            val out = stagedPrefixSeedRoot.get().asFile
            out.deleteRecursively()
            val assets = File(out, "assets")
            assets.mkdirs()
            val report = prefixSeedVerifyReport.get().asFile
            val present =
                prefixSeedDir.isDirectory &&
                    (prefixSeedDir.listFiles() ?: emptyArray()).any { it.isDirectory && File(it, "seed.properties").isFile }
            if (!present) {
                logger.lifecycle(
                    "stageGuestPrefixSeed: no baked prefix seed in rootfs/prefix-seed (gitignored build " +
                        "input; docs/omarchy/tools/bake-prefix-state.py) - the Agent APK ships none and a " +
                        "first engine start prefills the system prompt",
                )
                return@doLast
            }
            val command =
                listOf(
                    "python3",
                    rootProject.file("docs/omarchy/tools/bake-prefix-state.py").absolutePath,
                    "--tree",
                    rootProject.projectDir.absolutePath,
                    "--seed-dir",
                    prefixSeedDir.absolutePath,
                    "--verify-only",
                    "--report",
                    report.absolutePath,
                )
            val process = ProcessBuilder(command).redirectErrorStream(true).start()
            val output = process.inputStream.bufferedReader().readText()
            val exit = process.waitFor()
            output.trim().lines().filter { it.isNotBlank() }.forEach { logger.lifecycle("stageGuestPrefixSeed: $it") }
            val values = Properties()
            if (report.isFile) report.inputStream().use { values.load(it) }
            when (values.getProperty("status", "corrupt")) {
                "ok" -> Unit
                "stale" -> {
                    logger.warn(
                        "stageGuestPrefixSeed: NOT shipping the baked prefix seed - " +
                            "${values.getProperty("message")}. Re-bake it with " +
                            "docs/omarchy/tools/bake-prefix-state.py; until then the first engine start " +
                            "prefills the system prompt.",
                    )
                    return@doLast
                }
                else -> throw GradleException(
                    "the baked prefix seed is unusable (exit $exit): ${values.getProperty("message") ?: output.trim()}",
                )
            }
            // Android's asset merger skips any directory whose name starts with a dot, and the guest
            // path runs through .cache, so the asset tree keeps only <model>/<name> and
            // GuestPrefixSeed.assetPath maps the guest path back to it. Staging the guest path
            // verbatim ships a manifest whose files are not in the APK - measured on this round: the
            // manifest arrived, the 290 MB seed did not.
            val guestSeedDir = "home/omarchy/.cache/omdroid/engine-kv-seed"
            val stagedModels = values.getProperty("models", "").split(",").filter { it.isNotBlank() }
            // AGP's ignoreAssetsPattern includes `.*`: an asset file or directory whose name starts
            // with a dot is dropped without a word, which is how the first build shipped the seed
            // manifest and none of the seed. Fail here instead, before the copy, on any dotted
            // component of a staged asset path.
            for (model in stagedModels) {
                for (name in listOf("prefix.bin", "seed.properties")) {
                    val assetPath = "$model/$name"
                    if (assetPath.split('/').any { it.startsWith(".") }) {
                        throw GradleException(
                            "stageGuestPrefixSeed: the seed asset path $assetPath has a dot component, and the " +
                                "Android asset merger drops those silently: GuestPrefixSeed.assetPath must map the " +
                                "guest path to a dotless asset path",
                        )
                    }
                }
            }
            for (model in stagedModels) {
                val source = File(prefixSeedDir, model)
                val target = File(assets, "guest-prefix-seed/$model")
                target.mkdirs()
                for (name in listOf("prefix.bin", "seed.properties")) {
                    File(source, name).copyTo(File(target, name), overwrite = true)
                }
            }
            // The manifest the app reads (GuestPrefixSeed.MANIFEST_ASSET) and verifies on the phone:
            // the same format as the guest overlay one, so one reader covers both. Its paths are the
            // GUEST paths the app installs to, not the asset paths.
            val entries =
                stagedModels.flatMap { model ->
                    listOf("prefix.bin", "seed.properties").map { name ->
                        "$guestSeedDir/$model/$name" to File(File(assets, "guest-prefix-seed/$model"), name)
                    }
                }
            File(assets, "guest-prefix-seed.manifest").bufferedWriter().use { writer ->
                writer.appendLine("omdroid-overlay-v1")
                for ((path, file) in entries) {
                    require(path.none { it == '\t' || it == '\n' || it == '\r' })
                    val digest = MessageDigest.getInstance("SHA-256")
                    file.inputStream().use { input ->
                        val buffer = ByteArray(65536)
                        while (true) {
                            val count = input.read(buffer)
                            if (count < 0) break
                            digest.update(buffer, 0, count)
                        }
                    }
                    val sha = digest.digest().joinToString("") { "%02x".format(it) }
                    writer.appendLine("$sha\t${file.length()}\t$path")
                }
            }
            val bytes = entries.sumOf { (_, file) -> file.length() }
            logger.lifecycle(
                "stageGuestPrefixSeed: shipping ${entries.size} seed file(s), $bytes bytes, prompt " +
                    "${values.getProperty("digest")} (${values.getProperty("models")})",
            )
        }
    }

android.sourceSets
    .getByName("tensorfold")
    .assets.directories.add(stagedPrefixSeedRoot.get().dir("assets").asFile.absolutePath)

// Every consumer of the tensorfold assets needs the staging task, not just the merge: lint's
// analysis and report-model tasks read the same directory, and without the dependency Gradle
// refuses the build with "uses this output of task ':app:stageGuestPrefixSeed' without declaring
// an explicit or implicit dependency" whenever the staged directory is not already on disk (a
// clean tree, or CI). Lint gets the staging task only: it must not depend on the guest image check.
tasks.matching {
    it.name.startsWith("mergeTensorfold") && it.name.endsWith("Assets")
}.configureEach {
    dependsOn(verifyTensorfoldGuestImage, stageGuestPrefixSeed)
}

tasks.matching {
    it.name.startsWith("lint") || it.name.contains("LintReportModel")
}.configureEach {
    dependsOn(stageGuestPrefixSeed)
}

// 0.0.36 was built and published with only rootfs.bin in the APK: LauncherActivity opened
// assets/desktop.properties, the read threw, the "Desktop update failed" path refused to
// boot, and the only thing that caught it was the APK being 105 MB smaller than the
// previous release. verifyTensorfoldGuestImage covers the agent flavour; the desktop
// flavour had no equivalent. This is it.
//
// The gate runs before the omdroid assets are merged or packaged and fails the build,
// naming the file and the command that produces it. It reads the STAGED tree - what the
// APK actually carries - so a regression in stageOmdroidAssets' excludes fails here too
// instead of on a phone.
//
// Like verifyTensorfoldGuestImage it runs only when the guest image is present: rootfs.bin,
// bootstrap.bin, desktop.bin and the overlays are gitignored build outputs and CI assembles
// no APK, so a checkout without them is not a packaging attempt. A present rootfs.bin with
// an incomplete set beside it always fails.
val omdroidGuestImage = "rootfs.bin"

// asset -> minimum bytes + what to run when it is missing or short.
val omdroidRequiredAssets: List<Triple<String, Long, String>> =
    listOf(
        Triple("rootfs.bin", 900_000_000L, "run rootfs/package-omarchy-rootfs.sh"),
        // The locked prefix is compressed to ~22 MB; its exact size and hash
        // are checked against host-prefix.properties below.
        Triple("bootstrap.bin", 20_000_000L, "run rootfs/build-bootstrap.sh"),
        Triple("desktop.bin", 10_000_000L, "run rootfs/package-desktop.py"),
        Triple("guest-update.bin", 1L, "run rootfs/package-omarchy-rootfs.sh"),
        Triple("models.json", 1L, "it is source-controlled, so a missing copy means the tree is wrong"),
    )

val verifyOmdroidAssets =
    tasks.register("verifyOmdroidAssets") {
        group = "verification"
        description = "Fails the omdroid build when a guest asset is missing, truncated or malformed."
        dependsOn(stageOmdroidAssets, syncGuestOverlay, syncGuestImageOverlays)

        val sourceAssetsDir = layout.projectDirectory.dir("src/main/assets")
        val stagedAssetsDir = stagedGuestAssetsRoot.map { it.dir("omdroid") }
        val overlayManifestFile = guestOverlayManifest
        val shippedOverlaysDir = guestImageOverlaysDir
        val stagedOverlaysDir = guestImageOverlayAssetsRoot
        val overlayFileName = guestImageOverlayName
        val guestImageFile = layout.projectDirectory.file("src/main/assets/$omdroidGuestImage")
        // A gate that goes "up to date" is not a gate.
        outputs.upToDateWhen { false }
        onlyIf {
            val present = guestImageFile.asFile.isFile
            if (!present) {
                logger.lifecycle(
                    "verifyOmdroidAssets: $omdroidGuestImage is not present (gitignored build output; " +
                        "CI assembles no APK) - skipping. Run rootfs/package-omarchy-rootfs.sh to package for real.",
                )
            }
            present
        }

        doLast {
            val source = sourceAssetsDir.asFile
            val staged = stagedAssetsDir.get().asFile
            val problems = mutableListOf<String>()

            fun verifyLockedArchive(asset: String, manifest: String) {
                val metadata = File(staged, manifest)
                if (!metadata.isFile) {
                    problems += "$manifest is missing from the staged omdroid assets: rebuild $asset"
                    return
                }
                val values = Properties()
                metadata.inputStream().use { values.load(it) }
                val payload = File(staged, asset)
                val bytes = values.getProperty("bytes")?.toLongOrNull()
                val expected = values.getProperty("sha256", "")
                if (values.getProperty("format") != "1" || bytes == null || bytes <= 0 ||
                    !Regex("[0-9a-f]{64}").matches(expected)
                ) {
                    problems += "$manifest is malformed: rebuild $asset and its manifest together"
                    return
                }
                if (!payload.isFile || payload.length() != bytes) {
                    problems += "$asset size does not match $manifest: rebuild the archive and manifest together"
                    return
                }
                val digest = MessageDigest.getInstance("SHA-256")
                payload.inputStream().use { input ->
                    val buffer = ByteArray(256 * 1024)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        digest.update(buffer, 0, count)
                    }
                }
                if (digest.digest().joinToString("") { "%02x".format(it) } != expected) {
                    problems += "$asset sha256 does not match $manifest: rebuild the archive and manifest together"
                }
            }

            verifyLockedArchive("bootstrap.bin", "host-prefix.properties")
            verifyLockedArchive("guest-update.bin", "guest-update.properties")

            for ((asset, minimumBytes, remedy) in omdroidRequiredAssets) {
                val sourceFile = File(source, asset)
                val sourceLength = if (sourceFile.isFile) sourceFile.length() else -1L
                if (sourceLength < minimumBytes) {
                    val state =
                        if (sourceLength < 0) "is missing"
                        else "is $sourceLength bytes, under the $minimumBytes byte floor"
                    problems += "app/src/main/assets/$asset $state: $remedy"
                    continue
                }
                val stagedFile = File(staged, asset)
                if (!stagedFile.isFile || stagedFile.length() != sourceLength) {
                    problems += "$asset did not reach the staged omdroid assets " +
                        "(app/build/generated/guestAssets/omdroid/): stageOmdroidAssets dropped it"
                }
            }

            // LauncherActivity reads this before every session through DesktopUpdate.Manifest.read:
            // format=1, a 64-hex sha256 that must match desktop.bin, and a 40-hex commit. Any of
            // those wrong and the desktop update throws, which refuses the boot.
            val propertiesFile = File(staged, "desktop.properties")
            if (!propertiesFile.isFile) {
                problems += "app/src/main/assets/desktop.properties is missing: run rootfs/package-desktop.py"
            } else {
                val values = Properties()
                propertiesFile.inputStream().use { values.load(it) }
                val format = values.getProperty("format")
                val expectedDigest = values.getProperty("sha256", "")
                val commit = values.getProperty("commit", "")
                val digestShape = Regex("[0-9a-f]{64}")
                if (format != "1") {
                    problems += "app/src/main/assets/desktop.properties has format=$format, expected format=1: " +
                        "run rootfs/package-desktop.py"
                }
                if (!digestShape.matches(expectedDigest)) {
                    problems += "app/src/main/assets/desktop.properties has no 64-hex sha256= entry: " +
                        "run rootfs/package-desktop.py"
                }
                if (!Regex("[0-9a-f]{40}").matches(commit)) {
                    problems += "app/src/main/assets/desktop.properties has no 40-hex commit= entry: " +
                        "run rootfs/package-desktop.py"
                }
                val payloadFile = File(staged, "desktop.bin")
                if (digestShape.matches(expectedDigest) && payloadFile.isFile) {
                    val actual =
                        MessageDigest.getInstance("SHA-256").run {
                            payloadFile.inputStream().use { input ->
                                val buffer = ByteArray(256 * 1024)
                                while (true) {
                                    val count = input.read(buffer)
                                    if (count < 0) break
                                    update(buffer, 0, count)
                                }
                            }
                            digest().joinToString("") { "%02x".format(it) }
                        }
                    if (actual != expectedDigest) {
                        problems += "app/src/main/assets/desktop.properties sha256 does not match desktop.bin " +
                            "(manifest $expectedDigest, payload $actual): run rootfs/package-desktop.py so the " +
                            "pair is written together"
                    }
                }
            }

            // Written by syncGuestOverlay. Empty or absent means GuestOverlay has nothing to
            // sync and an existing install keeps the previous session's guest scripts.
            val overlayManifest = overlayManifestFile.get().asFile
            if (!overlayManifest.isFile || overlayManifest.length() == 0L) {
                problems += "the guest overlay manifest (${overlayManifest.name}) is missing or empty: " +
                    ":app:syncGuestOverlay produces it"
            }

            // Every overlay the build will ship: named rootfs-<versionCode>.tar.zst (the rule
            // GUEST_IMAGE_OVERLAYS and syncGuestImageOverlays use) and not truncated, and it must
            // reach the staged overlay root. No directory is legal: an APK ships an empty list.
            val shippedOverlays = shippedOverlaysDir.listFiles()?.filter { it.isFile } ?: emptyList()
            val stagedOverlays = stagedOverlaysDir.get().asFile
            for (overlay in shippedOverlays) {
                if (!overlayFileName.matches(overlay.name)) {
                    problems += "rootfs/overlays/${overlay.name} does not parse as rootfs-<versionCode>.tar.zst: " +
                        "an overlay the build cannot list is one the APK never applies " +
                        "(rootfs/image-update.py diff names it for the versionCode it targets)"
                } else if (overlay.length() < 1024L) {
                    problems += "rootfs/overlays/${overlay.name} is ${overlay.length()} bytes, under the 1 KB floor: " +
                        "the overlay was truncated, rebuild it with rootfs/image-update.py diff"
                } else {
                    val stagedOverlay = File(stagedOverlays, overlay.name)
                    if (!stagedOverlay.isFile || stagedOverlay.length() != overlay.length()) {
                        problems += "rootfs/overlays/${overlay.name} did not reach the staged overlay assets " +
                            "(app/build/generated/guestImageOverlays/): syncGuestImageOverlays dropped it"
                    }
                }
            }

            if (problems.isNotEmpty()) {
                throw GradleException(
                    buildString {
                        appendLine(
                            "The omdroid assets are incomplete and this APK would not boot " +
                                "(0.0.36 shipped exactly that):",
                        )
                        problems.forEach { appendLine("  - $it") }
                    },
                )
            }
            val sizes = omdroidRequiredAssets.joinToString(", ") { (asset, _, _) -> "$asset ${File(source, asset).length()}" }
            logger.lifecycle(
                "verifyOmdroidAssets: $sizes; desktop.properties matches desktop.bin; " +
                    "${shippedOverlays.size} image overlay(s)",
            )
        }
    }

// Anything that merges or packages the omdroid assets waits for the gate. Tensorfold tasks
// never depend on it: that flavour legitimately ships no desktop payload.
tasks.matching {
    (it.name.startsWith("mergeOmdroid") && it.name.endsWith("Assets")) ||
        (it.name.startsWith("packageOmdroid") && it.name.endsWith("Assets")) ||
        it.name.startsWith("bundleOmdroid") ||
        it.name.startsWith("assembleOmdroid")
}.configureEach {
    dependsOn(verifyOmdroidAssets)
}

abstract class VerifyBootstrapAssetsTask : DefaultTask() {
    @get:Internal
    abstract val hostPrefixManifest: RegularFileProperty

    @get:Internal
    abstract val bootstrapPayload: RegularFileProperty

    @get:Internal
    abstract val desktopGuestImage: RegularFileProperty

    @get:Internal
    abstract val agentGuestImage: RegularFileProperty

    @TaskAction
    fun verify() {
        val problems = mutableListOf<String>()
        val manifestFile = hostPrefixManifest.get().asFile
        val payloadFile = bootstrapPayload.get().asFile
        val presentGuestImages =
            listOf(desktopGuestImage.get().asFile, agentGuestImage.get().asFile)
                .filter { it.isFile }
                .map { it.name }

        val hex64 = Regex("[0-9a-f]{64}")
        var expectedBytes: Long? = null
        var expectedSha256 = ""

        if (!manifestFile.isFile) {
            problems += "${manifestFile.name} is missing (${manifestFile.path}): run ./rootfs/build-bootstrap.sh"
        } else {
            val values = Properties()
            manifestFile.inputStream().use { values.load(it) }
            val format = values.getProperty("format")
            val bytes = values.getProperty("bytes")?.toLongOrNull()
            val expandedBytes = values.getProperty("expanded_bytes")?.toLongOrNull()
            val sha256 = values.getProperty("sha256", "")
            if (format != "1" || bytes == null || bytes <= 0L ||
                expandedBytes == null || expandedBytes <= 0L || !hex64.matches(sha256)
            ) {
                problems +=
                    "${manifestFile.name} is malformed (format=$format, bytes=$bytes, " +
                        "expanded_bytes=$expandedBytes, sha256=$sha256): rebuild with ./rootfs/build-bootstrap.sh"
            } else {
                expectedBytes = bytes
                expectedSha256 = sha256
            }
        }

        if (!payloadFile.isFile) {
            if (presentGuestImages.isNotEmpty()) {
                problems +=
                    "${payloadFile.name} is missing while ${presentGuestImages.joinToString(", ")} is present: " +
                        "run ./rootfs/build-bootstrap.sh"
            } else if (problems.isEmpty()) {
                logger.lifecycle(
                    "verifyBootstrapAssets: ${payloadFile.name} is not present (gitignored build output; " +
                        "CI assembles no APK) - host-prefix.properties format verified, skipping payload hash check",
                )
            }
        } else if (expectedBytes != null) {
            val actualBytes = payloadFile.length()
            val digest = MessageDigest.getInstance("SHA-256")
            payloadFile.inputStream().use { input ->
                val buffer = ByteArray(256 * 1024)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    digest.update(buffer, 0, count)
                }
            }
            val actualSha256 = digest.digest().joinToString("") { "%02x".format(it) }
            if (actualBytes != expectedBytes || actualSha256 != expectedSha256) {
                problems +=
                    "${payloadFile.name} does not match ${manifestFile.name}:\n" +
                        "      manifest: bytes=$expectedBytes sha256=$expectedSha256\n" +
                        "      actual:   bytes=$actualBytes sha256=$actualSha256\n" +
                        "      Rebuild both together with ./rootfs/build-bootstrap.sh (or copy matching " +
                        "bootstrap.bin and host-prefix.properties as a pair)."
            } else {
                logger.lifecycle(
                    "verifyBootstrapAssets: ${payloadFile.name} matches ${manifestFile.name} " +
                        "(bytes=$actualBytes sha256=${actualSha256.take(12)}...)",
                )
            }
        }

        if (problems.isNotEmpty()) {
            throw GradleException(
                buildString {
                    appendLine("Host prefix asset verification failed (HostRuntimeUpdate would abort at startup):")
                    problems.forEach { appendLine("  - $it") }
                },
            )
        }
    }
}

abstract class VerifyGuestRuntimeRequirementTask : DefaultTask() {
    @get:Input
    abstract val variantName: Property<String>

    @get:Input
    abstract val expectNoCohort: Property<Boolean>

    @get:Internal
    abstract val runtimeManifest: RegularFileProperty

    @get:Internal
    abstract val forbiddenStagedManifest: RegularFileProperty

    @get:Internal
    abstract val guestImage: RegularFileProperty

    private fun sniffTarCodec(archive: File): String? {
        val magic = ByteArray(4)
        val count = archive.inputStream().use { it.read(magic) }
        return when {
            count == 4 &&
                magic[0] == 0x28.toByte() &&
                magic[1] == 0xB5.toByte() &&
                magic[2] == 0x2F.toByte() &&
                magic[3] == 0xFD.toByte() -> "--zstd"
            count >= 2 &&
                magic[0] == 0x1F.toByte() &&
                magic[1] == 0x8B.toByte() -> "-z"
            else -> null
        }
    }

    private fun runTar(vararg args: String): ByteArray {
        val proc = ProcessBuilder("tar", *args).start()
        val stdout = proc.inputStream.readBytes()
        val stderr = proc.errorStream.bufferedReader().readText()
        val exit = proc.waitFor()
        if (exit != 0) {
            throw GradleException("tar ${args.joinToString(" ")} failed (exit $exit): $stderr")
        }
        return stdout
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    @TaskAction
    fun verify() {
        val variant = variantName.get()
        val requireNoCohort = expectNoCohort.get()
        val manifestFile = runtimeManifest.get().asFile
        val imageFile = guestImage.get().asFile
        val problems = mutableListOf<String>()
        val hex64 = Regex("[0-9a-f]{64}")
        val versionShape = Regex("[A-Za-z0-9.+_-]+")

        if (forbiddenStagedManifest.isPresent) {
            val forbidden = forbiddenStagedManifest.get().asFile
            if (forbidden.exists()) {
                problems +=
                    "staged $variant assets contain ${forbidden.path}; exclude src/main/assets/guest-runtime.properties " +
                        "so the $variant manifest cannot collide with the desktop cohort"
            }
        }

        var version = ""
        var expectedManifestSha = ""
        var expectedTargetId = ""
        var manifestValid = false

        if (!manifestFile.isFile) {
            problems += "$variant guest-runtime.properties is missing at ${manifestFile.path}"
        } else {
            val values = Properties()
            manifestFile.inputStream().use { values.load(it) }
            val format = values.getProperty("format")
            val cohort = values.getProperty("cohort")
            if (format != "1") {
                problems += "$variant guest-runtime.properties has format=$format, expected format=1"
            } else if (requireNoCohort) {
                if (cohort != "none") {
                    problems +=
                        "$variant guest-runtime.properties must declare cohort=none (found cohort=${cohort ?: "<absent>"}): " +
                            "the standalone agent carries no desktop graphics cohort"
                } else {
                    if (values.getProperty("graphics_version") != null ||
                        values.getProperty("graphics_manifest_sha256") != null
                    ) {
                        problems +=
                            "$variant guest-runtime.properties declares cohort=none and must not also set " +
                                "graphics_version or graphics_manifest_sha256"
                    }
                    val target = values.getProperty("target_id")
                    if (target != null && !hex64.matches(target)) {
                        problems += "$variant guest-runtime.properties has invalid target_id='$target' (expected 64-hex)"
                    }
                    manifestValid = problems.isEmpty()
                }
            } else {
                if (cohort != null && cohort != "graphics") {
                    problems +=
                        "$variant guest-runtime.properties has cohort='$cohort', expected graphics (or omitted): " +
                            "the desktop flavour must require its graphics cohort"
                } else {
                    version = values.getProperty("graphics_version", "")
                    expectedManifestSha = values.getProperty("graphics_manifest_sha256", "")
                    expectedTargetId = values.getProperty("target_id", "")
                    if (!versionShape.matches(version)) {
                        problems += "$variant guest-runtime.properties has invalid graphics_version='$version'"
                    }
                    if (!hex64.matches(expectedManifestSha)) {
                        problems += "$variant guest-runtime.properties has invalid graphics_manifest_sha256='$expectedManifestSha'"
                    }
                    if (!hex64.matches(expectedTargetId)) {
                        problems += "$variant guest-runtime.properties has invalid target_id='$expectedTargetId'"
                    }
                    manifestValid = problems.isEmpty()
                }
            }
        }

        if (manifestValid) {
            if (!imageFile.isFile) {
                logger.lifecycle(
                    "verify${variant.replaceFirstChar { it.uppercase() }}RuntimeAssets: ${imageFile.name} is not present " +
                        "(gitignored build output; CI assembles no APK) - guest-runtime.properties verified, skipping archive check",
                )
            } else {
                val codec = sniffTarCodec(imageFile)
                if (codec == null) {
                    problems += "${imageFile.name} is neither a zstd nor a gzip tar archive"
                } else {
                    val memberMap = LinkedHashMap<String, String>()
                    val listing = String(runTar(codec, "-tf", imageFile.absolutePath), Charsets.UTF_8)
                    for (raw in listing.lineSequence()) {
                        if (raw.isBlank()) continue
                        val normalized = raw.removePrefix("./").trimStart('/').trimEnd('/')
                        memberMap.putIfAbsent(normalized, raw)
                    }

                    if (requireNoCohort) {
                        for (requiredBinary in listOf("usr/bin/bash", "usr/bin/python3")) {
                            if (requiredBinary !in memberMap) {
                                problems +=
                                    "${imageFile.name} is missing required headless binary '$requiredBinary' " +
                                        "(checked by GuestRuntimeCompatibility cohort=none): rebuild with " +
                                        "./rootfs/package-omarchy-rootfs.sh --variant agent"
                            }
                        }
                    } else {
                        val descKey = "var/lib/pacman/local/omdroid-graphics-runtime-$version/desc"
                        val manifestKey = "usr/share/omdroid/graphics-runtime.json"
                        val targetKey = "usr/share/omdroid/runtime-target"

                        val rawDesc = memberMap[descKey]
                        val rawManifest = memberMap[manifestKey]
                        val rawTarget = memberMap[targetKey]
                        if (rawDesc == null) {
                            problems +=
                                "${imageFile.name} is missing '$descKey' required by $variant guest-runtime.properties " +
                                    "(graphics_version=$version): rebuild image and guest-runtime.properties together"
                        }
                        if (rawManifest == null) {
                            problems +=
                                "${imageFile.name} is missing '$manifestKey' required by $variant guest-runtime.properties"
                        }
                        if (rawTarget == null) {
                            problems +=
                                "${imageFile.name} is missing '$targetKey' required by $variant guest-runtime.properties"
                        }

                        val toExtract = listOfNotNull(rawDesc, rawManifest, rawTarget)
                        if (toExtract.isNotEmpty()) {
                            val extractDir = Files.createTempDirectory("omdroid-verify-runtime-").toFile()
                            try {
                                runTar(
                                    *buildList {
                                        add(codec)
                                        add("-xf")
                                        add(imageFile.absolutePath)
                                        add("-C")
                                        add(extractDir.absolutePath)
                                        addAll(toExtract)
                                    }.toTypedArray(),
                                )
                                if (rawDesc != null) {
                                    val descText = File(extractDir, descKey).readText(Charsets.UTF_8)
                                    val fields =
                                        descText.trim().split("\n\n").associate { block ->
                                            val lines = block.lines()
                                            lines.first() to lines.drop(1)
                                        }
                                    if (fields["%NAME%"] != listOf("omdroid-graphics-runtime") ||
                                        fields["%VERSION%"] != listOf(version) ||
                                        fields["%ARCH%"] != listOf("aarch64")
                                    ) {
                                        problems +=
                                            "${imageFile.name} '$descKey' metadata does not match $variant guest-runtime.properties " +
                                                "(expected omdroid-graphics-runtime/$version/aarch64, found " +
                                                "${fields["%NAME%"]}/${fields["%VERSION%"]}/${fields["%ARCH%"]})"
                                    }
                                }
                                if (rawManifest != null) {
                                    val actualManifestSha = sha256Hex(File(extractDir, manifestKey).readBytes())
                                    if (actualManifestSha != expectedManifestSha) {
                                        problems +=
                                            "${imageFile.name} '$manifestKey' sha256 does not match $variant guest-runtime.properties:\n" +
                                                "      manifest: $expectedManifestSha\n" +
                                                "      actual:   $actualManifestSha"
                                    }
                                }
                                if (rawTarget != null) {
                                    val actualTarget = File(extractDir, targetKey).readText(Charsets.UTF_8).trim()
                                    if (actualTarget != expectedTargetId) {
                                        problems +=
                                            "${imageFile.name} '$targetKey' does not match $variant guest-runtime.properties:\n" +
                                                "      manifest: $expectedTargetId\n" +
                                                "      actual:   $actualTarget"
                                    }
                                }
                            } finally {
                                extractDir.deleteRecursively()
                            }
                        }
                    }

                    if (problems.isEmpty()) {
                        logger.lifecycle(
                            "verify${variant.replaceFirstChar { it.uppercase() }}RuntimeAssets: " +
                                "${imageFile.name} is consistent with $variant guest-runtime.properties",
                        )
                    }
                }
            }
        }

        if (problems.isNotEmpty()) {
            throw GradleException(
                buildString {
                    appendLine("Guest runtime requirement verification failed for '$variant':")
                    problems.forEach { appendLine("  - $it") }
                },
            )
        }
    }
}

val verifyBootstrapAssets =
    tasks.register<VerifyBootstrapAssetsTask>("verifyBootstrapAssets") {
        group = "verification"
        description = "Verifies host-prefix.properties matches bootstrap.bin (size and sha256) for every product flavour."
        hostPrefixManifest.set(layout.projectDirectory.file("src/main/assets/host-prefix.properties"))
        bootstrapPayload.set(layout.projectDirectory.file("src/main/assets/bootstrap.bin"))
        desktopGuestImage.set(layout.projectDirectory.file("src/main/assets/$desktopGuestImage"))
        agentGuestImage.set(layout.projectDirectory.file("src/main/assets/$agentGuestImage"))
        outputs.upToDateWhen { false }
    }

val verifyTensorfoldRuntimeAssets =
    tasks.register<VerifyGuestRuntimeRequirementTask>("verifyTensorfoldRuntimeAssets") {
        group = "verification"
        description = "Verifies tensorfold guest-runtime.properties (cohort=none) is consistent with rootfs-agent.bin."
        dependsOn(stageTensorfoldAssets)
        variantName.set("tensorfold")
        expectNoCohort.set(true)
        runtimeManifest.set(layout.projectDirectory.file("src/tensorfold/assets/guest-runtime.properties"))
        forbiddenStagedManifest.set(stagedGuestAssetsRoot.map { it.file("tensorfold/guest-runtime.properties") })
        guestImage.set(layout.projectDirectory.file("src/main/assets/$agentGuestImage"))
        outputs.upToDateWhen { false }
    }

val verifyOmdroidRuntimeAssets =
    tasks.register<VerifyGuestRuntimeRequirementTask>("verifyOmdroidRuntimeAssets") {
        group = "verification"
        description = "Verifies omdroid guest-runtime.properties graphics cohort matches rootfs.bin."
        dependsOn(stageOmdroidAssets)
        variantName.set("omdroid")
        expectNoCohort.set(false)
        runtimeManifest.set(stagedGuestAssetsRoot.map { it.file("omdroid/guest-runtime.properties") })
        guestImage.set(layout.projectDirectory.file("src/main/assets/$desktopGuestImage"))
        outputs.upToDateWhen { false }
    }

tasks.matching {
    (it.name.startsWith("mergeTensorfold") && it.name.endsWith("Assets")) ||
        (it.name.startsWith("packageTensorfold") && it.name.endsWith("Assets")) ||
        it.name.startsWith("bundleTensorfold") ||
        it.name.startsWith("assembleTensorfold")
}.configureEach {
    dependsOn(verifyBootstrapAssets, verifyTensorfoldRuntimeAssets)
}

tasks.matching {
    (it.name.startsWith("mergeOmdroid") && it.name.endsWith("Assets")) ||
        (it.name.startsWith("packageOmdroid") && it.name.endsWith("Assets")) ||
        it.name.startsWith("bundleOmdroid") ||
        it.name.startsWith("assembleOmdroid")
}.configureEach {
    dependsOn(verifyBootstrapAssets, verifyOmdroidRuntimeAssets)
}

tasks.matching { it.name == "check" }.configureEach {
    dependsOn(verifyBootstrapAssets, verifyTensorfoldRuntimeAssets, verifyOmdroidRuntimeAssets)
}

// Product flavours split AGP's generated debug lint task into `lintOmdroidDebug` and
// `lintTensorfoldDebug`. Provide the `:app:lintDebug` aggregate gate so CI and local
// verification keep working unchanged across both flavours.
// Serialize the two lintAnalyze tasks: AGP 8.7.3's GradleDetector/TomlUtilities shares a
// non-thread-safe map across in-process workers and throws ConcurrentModificationException
// when two flavour lintAnalyze tasks run concurrently.
afterEvaluate {
    tasks.findByName("lintAnalyzeTensorfoldDebug")?.mustRunAfter("lintAnalyzeOmdroidDebug")
    tasks.findByName("lintReportTensorfoldDebug")?.mustRunAfter("lintReportOmdroidDebug")
    if (tasks.findByName("lintDebug") == null) {
        tasks.register("lintDebug") {
            group = "verification"
            description = "Runs Android Lint on all debug product flavours."
            dependsOn(tasks.matching { it.name == "lintOmdroidDebug" || it.name == "lintTensorfoldDebug" })
        }
    }
}

// guava:24.1-jre (pulled in by termux-shared) and androidx.* both bring ListenableFuture.
// Replace the standalone artifact with the empty conflict-avoidance stub so guava wins.
configurations.all {
    resolutionStrategy.eachDependency {
        if (requested.group == "com.google.guava" && requested.name == "listenablefuture") {
            useVersion("9999.0-empty-to-avoid-conflict-with-guava")
        }
    }
}

dependencies {
    // Embedded Termux still supports older Android releases. The host starts at
    // API 31, so use current compatible libraries without editing its templates.
    constraints {
        implementation(libs.guava)
        implementation(libs.commons.io)
        implementation(libs.hidden.api.bypass)
        implementation(libs.androidx.window)
        implementation(libs.androidx.annotation)
    }
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.1.5")
    implementation(libs.androidx.core.ktx)
    implementation(libs.material)
    implementation(libs.androidx.preference.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.activity.ktx)
    implementation(libs.androidx.constraintlayout)
    implementation(libs.commons.compress)
    // zstd-compressed guest image (rootfs.bin from R10). The AAR carries the four
    // Android ABIs - every bundled .so is 16 KB LOAD-aligned (readelf -lW: 0x4000)
    // and needs only libc/libm/libdl - while the plain jar gives the JVM unit tests
    // the same decoder with its linux/amd64 native.
    implementation("com.github.luben:zstd-jni:${libs.versions.zstdJni.get()}@aar")
    testImplementation(libs.zstd.jni)
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.coroutines.android)

    // Termux modules
    implementation(project(":terminal-emulator"))
    implementation(project(":termux-shared"))
    // termux-x11-app converted to library module so we can embed it in the same APK
    implementation(project(":termux-x11-app"))

    testImplementation(libs.junit5.api)
    testRuntimeOnly(libs.junit5.engine)
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
    testImplementation(libs.mockk)
    testImplementation(libs.robolectric)
    testImplementation(libs.kotlinx.coroutines.test)
}

tasks.withType<Test> {
    useJUnitPlatform()
}
