import java.net.URI
plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    val releaseStoreFile = System.getenv("RELEASE_STORE_FILE")
    val releaseStorePassword = System.getenv("RELEASE_STORE_PASSWORD")
    val releaseKeyAlias = System.getenv("RELEASE_KEY_ALIAS")
    val releaseKeyPassword = System.getenv("RELEASE_KEY_PASSWORD")
    val hasReleaseSigning = listOf(
        releaseStoreFile,
        releaseStorePassword,
        releaseKeyAlias,
        releaseKeyPassword
    ).all { !it.isNullOrBlank() }

    namespace = "jp.hiyori.app"
    compileSdk = 36

    defaultConfig {
        applicationId = "jp.hiyori.app"
        minSdk = 28
        targetSdk = 36
        versionCode = 117
        versionName = "0.13.68"

        // The first test device is Pixel 9 (64-bit ARM). Avoid packaging
        // unused x86 and 32-bit native runtimes into this test APK.
        ndk {
            abiFilters += "arm64-v8a"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    signingConfigs {
        if (hasReleaseSigning) {
            create("release") {
                storeFile = file(releaseStoreFile!!)
                storePassword = releaseStorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
            }
        }
    }

    buildTypes {
        getByName("release") {
            isMinifyEnabled = false
            if (hasReleaseSigning) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2024.12.01"))
    implementation("androidx.activity:activity-compose:1.10.0")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("com.google.mlkit:genai-prompt:1.0.0-beta4")
    implementation("com.google.mlkit:genai-text-to-speech:1.0.0-alpha1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.26.0")
    implementation("com.google.mediapipe:tasks-audio:1.2.2")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.8.1")
    implementation("jp.hiroshiba.voicevoxcore:voicevoxcore-android:0.17.0")
    debugImplementation("androidx.compose.ui:ui-tooling")
    testImplementation("junit:junit:4.13.2")
}


/**
 * Downloads the pinned VOICEVOX CORE runtime, Tsumugi VVM, and OpenJTalk dictionary.
 * Binary assets are fetched during CI builds rather than committed to Git.
 */
tasks.register("downloadVoicevoxAssets") {
    doLast {
        val downloadDir = layout.buildDirectory.dir("voicevox-downloads").get().asFile
        downloadDir.mkdirs()

        fun download(url: String, destination: File) {
            if (destination.exists() && destination.length() > 0L) return
            destination.parentFile?.mkdirs()
            val temporary = File(destination.parentFile, destination.name + ".part")
            temporary.delete()
            URI(url).toURL().openStream().use { input ->
                temporary.outputStream().use { output -> input.copyTo(output) }
            }
            check(temporary.length() > 0L) { "Empty VOICEVOX download: $url" }
            check(temporary.renameTo(destination)) { "Could not save VOICEVOX asset: ${destination.name}" }
        }

        val coreVersion = "0.17.0"
        val onnxVersion = "1.23.2"
        val coreZip = File(downloadDir, "voicevox-java-packages-$coreVersion.zip")
        download(
            "https://github.com/VOICEVOX/voicevox_core/releases/download/$coreVersion/java_packages.zip",
            coreZip
        )
        val mavenLocalDir = File(System.getProperty("user.home"), ".m2/repository")
        copy { from(zipTree(coreZip)); into(mavenLocalDir) }

        val runtimeName = "voicevox_onnxruntime-android-arm64-$onnxVersion"
        val runtimeArchive = File(downloadDir, "$runtimeName.tgz")
        download(
            "https://github.com/VOICEVOX/onnxruntime-builder/releases/download/voicevox_onnxruntime-$onnxVersion/$runtimeName.tgz",
            runtimeArchive
        )
        copy {
            from(tarTree(runtimeArchive)) {
                include("$runtimeName/lib/libvoicevox_onnxruntime.so")
            }
            eachFile { path = sourceName }
            includeEmptyDirs = false
            into(file("src/main/jniLibs/arm64-v8a"))
        }

        val rawDir = file("src/main/res/raw")
        rawDir.mkdirs()
        download(
            "https://github.com/VOICEVOX/voicevox_vvm/releases/download/$coreVersion/0.vvm",
            File(rawDir, "voicevox_tsumugi.vvm")
        )
        download(
            "https://raw.githubusercontent.com/0266st/VOICEVOX_TTS_Engine_For_Android/7121048b2ac868505892b37285533fee817fe7fb/app/src/main/res/raw/open_jtalk_dict.zip",
            File(rawDir, "voicevox_open_jtalk.zip")
        )
    }
}
