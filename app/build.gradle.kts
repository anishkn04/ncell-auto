import java.io.File
import java.util.Properties
import java.util.zip.ZipFile

plugins { id("com.android.application") }

// CI signs the finished APK with apksigner. Gradle never needs the CI keystore.
val externalSigning = providers.gradleProperty("ncell.externalSigning").orNull == "true"
val signingProperties = Properties()
val signingFile = rootProject.file("keystore.properties")
if (!externalSigning && signingFile.isFile) signingFile.inputStream().use { signingProperties.load(it) }
val signingKeys = listOf("storeFile", "storePassword", "keyAlias", "keyPassword")
val releaseSigningReady = signingKeys.all { !signingProperties.getProperty(it).isNullOrBlank() } &&
    rootProject.file(signingProperties.getProperty("storeFile", "missing")).isFile
if (gradle.startParameter.taskNames.any { it.contains("release", ignoreCase = true) } && !releaseSigningReady && !externalSigning) {
    throw GradleException("Release signing is not configured. Run scripts/setup-keys.sh (Linux) or scripts\\setup-keys.ps1 (Windows) first.")
}

val appVersionName = providers.gradleProperty("ncell.version").get().trim()
val versionParts = appVersionName.split('.').mapNotNull { it.toIntOrNull() }
require(versionParts.size == 3 && versionParts.all { it >= 0 } && versionParts[1] < 100 && versionParts[2] < 100) {
    "ncell.version in gradle.properties must be X.Y.Z with Y,Z < 100 (got '$appVersionName')"
}
// Keep the fork revision increasing across upstream upgrades. auto.4 shipped as 10106.
val revision = providers.gradleProperty("ncell.revision").get().toInt()
require(revision in 4..2_099_989_898) { "Invalid Ncell Auto revision" }

android {
    namespace = "com.ncell.mod"
    compileSdk = 36
    defaultConfig {
        applicationId = "dev.anishkn.ncell.auto"
        minSdk = 26
        targetSdk = 36
        versionCode = 10102 + revision
        versionName = "$appVersionName-auto.$revision"
    }
    signingConfigs {
        if (releaseSigningReady) create("release") {
            storeFile = rootProject.file(signingProperties.getProperty("storeFile"))
            storePassword = signingProperties.getProperty("storePassword")
            keyAlias = signingProperties.getProperty("keyAlias")
            keyPassword = signingProperties.getProperty("keyPassword")
            enableV1Signing = false
            enableV2Signing = true
            enableV3Signing = true
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            signingConfig = signingConfigs.findByName("release")
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
    }
    packaging {
        resources {
            // Remove this Kotlin metadata exclusion if the app later needs Kotlin reflection.
            excludes += setOf(
                "kotlin/**",
                "META-INF/com/android/build/gradle/app-metadata.properties",
                "META-INF/version-control-info.textproto"
            )
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    compilerOptions {
        freeCompilerArgs.addAll(
            "-Xno-param-assertions",
            "-Xno-call-assertions",
            "-Xno-receiver-assertions",
        )
    }
}

// Re-deflate release APK entries with 7z ultra-deflate (RFC 1951 standard Deflate, identical
// runtime decompression speed on Android) while keeping resources.arsc uncompressed and
// 4-byte aligned, then re-sign with APK Signature Scheme v2 + v3.
val recompressReleaseApk = tasks.register("recompressReleaseApk") {
    val apkFile = layout.buildDirectory.file("outputs/apk/release/app-release.apk")
    val workDir = layout.buildDirectory.dir("tmp/recompressReleaseApk")
    val ksFilePath = if (releaseSigningReady) rootProject.file(signingProperties.getProperty("storeFile")).absolutePath else ""
    val ksPass = if (releaseSigningReady) signingProperties.getProperty("storePassword") else ""
    val ksAlias = if (releaseSigningReady) signingProperties.getProperty("keyAlias") else ""
    val keyPass = if (releaseSigningReady) signingProperties.getProperty("keyPassword") else ""
    val sdkDirProvider = androidComponents.sdkComponents.sdkDirectory
    val btVer = android.buildToolsVersion

    doLast {
        val apk = apkFile.get().asFile
        if (!apk.isFile || ksFilePath.isEmpty()) return@doLast

        fun runProc(cmd: List<String>, dir: File? = null, env: Map<String, String> = emptyMap()): Int {
            val pb = ProcessBuilder(cmd).redirectErrorStream(true)
            if (dir != null) pb.directory(dir)
            pb.environment().putAll(env)
            val p = pb.start()
            val out = p.inputStream.bufferedReader().readText()
            val code = p.waitFor()
            if (code != 0) throw GradleException("Command failed ($code): ${cmd.first()}\n$out")
            return code
        }

        val has7z = try {
            ProcessBuilder("7z", "i").redirectErrorStream(true).start().waitFor() == 0
        } catch (_: Throwable) {
            false
        }
        if (!has7z) {
            logger.lifecycle("recompressReleaseApk: 7z not found on PATH; skipping ultra-deflate step.")
            return@doLast
        }

        val isWin = System.getProperty("os.name").lowercase().contains("win")
        val btDir = File(sdkDirProvider.get().asFile, "build-tools/$btVer")
        val zipalign = File(btDir, if (isWin) "zipalign.exe" else "zipalign")
        val apksigner = File(btDir, if (isWin) "apksigner.bat" else "apksigner")
        if (!zipalign.isFile || !apksigner.isFile) {
            throw GradleException("Missing zipalign/apksigner in ${btDir.absolutePath}")
        }

        val tmp = workDir.get().asFile
        tmp.deleteRecursively()
        val unpacked = File(tmp, "unpacked").apply { mkdirs() }

        ZipFile(apk).use { zf ->
            val entries = zf.entries()
            while (entries.hasMoreElements()) {
                val e = entries.nextElement()
                if (e.isDirectory) continue
                val name = e.name
                if (name.startsWith("META-INF/") && (name.endsWith(".SF") || name.endsWith(".RSA") || name.endsWith(".EC") || name == "META-INF/MANIFEST.MF")) {
                    continue
                }
                val dst = File(unpacked, name)
                dst.parentFile?.mkdirs()
                zf.getInputStream(e).use { input -> dst.outputStream().use { input.copyTo(it) } }
            }
        }

        val repacked = File(tmp, "repacked.zip")
        val aligned = File(tmp, "aligned.apk")
        val signed = File(tmp, "signed.apk")

        // Deflate everything except resources.arsc (must remain uncompressed on Android 11+)
        runProc(listOf("7z", "a", "-tzip", "-mx=9", "-mfb=258", "-mpass=15", repacked.absolutePath, ".", "-x!resources.arsc"), dir = unpacked)
        if (File(unpacked, "resources.arsc").isFile) {
            runProc(listOf("7z", "a", "-tzip", "-mx=0", repacked.absolutePath, "resources.arsc"), dir = unpacked)
        }

        runProc(listOf(zipalign.absolutePath, "-f", "-p", "4", repacked.absolutePath, aligned.absolutePath))
        runProc(
            listOf(
                apksigner.absolutePath, "sign",
                "--ks", ksFilePath,
                "--ks-key-alias", ksAlias,
                "--ks-pass", "env:NCELL_KS_PASS",
                "--key-pass", "env:NCELL_KEY_PASS",
                "--v1-signing-enabled", "false",
                "--v2-signing-enabled", "true",
                "--v3-signing-enabled", "true",
                "--out", signed.absolutePath,
                aligned.absolutePath,
            ),
            env = mapOf("NCELL_KS_PASS" to ksPass, "NCELL_KEY_PASS" to keyPass),
        )
        runProc(listOf(apksigner.absolutePath, "verify", signed.absolutePath))

        val before = apk.length()
        val after = signed.length()
        if (after in 1 until before) {
            signed.copyTo(apk, overwrite = true)
            logger.lifecycle("recompressReleaseApk: ${before}B -> ${after}B (saved ${before - after}B)")
        }
        tmp.deleteRecursively()
    }
}

tasks.matching { it.name == "assembleRelease" }.configureEach {
    finalizedBy(recompressReleaseApk)
}

dependencies {
    implementation("androidx.work:work-runtime:2.10.1")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
