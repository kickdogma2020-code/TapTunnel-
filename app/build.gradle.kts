// import com.google.gms.googleservices.GoogleServicesPlugin.MissingGoogleServicesStrategy
import java.io.File
import java.net.HttpURLConnection
import java.net.URI
import java.security.MessageDigest
import java.util.zip.ZipFile

plugins {
  alias(libs.plugins.android.application)
  alias(libs.plugins.kotlin.compose)
  alias(libs.plugins.kotlin.serialization)
  // alias(libs.plugins.google.devtools.ksp)
  alias(libs.plugins.secrets)
  // alias(libs.plugins.google.services)
}

val useSingBoxLx: Boolean = providers.gradleProperty("useSingBoxLx")
  .map { it.trim().equals("true", ignoreCase = true) }
  .getOrElse(true)

val libboxLxVersion = "1.14.12-lx.65"
val libboxLxTag = "v$libboxLxVersion"
val libboxLxFileName = "libbox-$libboxLxVersion.aar"
val libboxLxDownloadUrl =
  "https://github.com/Leadaxe/sing-box-lx/releases/download/$libboxLxTag/$libboxLxFileName"
val libboxLxExpectedSha256 = "061ace92be1cb9204bd9c237f66d8f4e52c8ec8ec836471e9ccf25fa448e41ed"
val libboxLxOutputFile = layout.projectDirectory.file("libs/$libboxLxFileName")

abstract class DownloadLibboxTask : DefaultTask() {
  @get:Input
  abstract val downloadUrl: Property<String>

  @get:Input
  abstract val expectedSha256: Property<String>

  @get:OutputFile
  abstract val outputFile: RegularFileProperty

  private fun sha256Hex(file: File): String {
    val digest = MessageDigest.getInstance("SHA-256")
    file.inputStream().use { input ->
      val buffer = ByteArray(64 * 1024)
      while (true) {
        val read = input.read(buffer)
        if (read <= 0) break
        digest.update(buffer, 0, read)
      }
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
  }

  @TaskAction
  fun downloadAndVerify() {
    val dest = outputFile.get().asFile
    val want = expectedSha256.get().lowercase().trim()
    if (dest.exists()) {
      val currentSha = sha256Hex(dest)
      if (currentSha == want) {
        logger.lifecycle("libbox-lx AAR cached and SHA-256 verified: ${dest.name}")
        return
      }
      logger.warn("Cached ${dest.name} SHA-256 mismatch ($currentSha != $want), re-downloading…")
      dest.delete()
    }

    dest.parentFile?.mkdirs()
    val tmp = File(dest.parentFile, "${dest.name}.tmp")
    if (tmp.exists()) tmp.delete()

    var currentUrl = downloadUrl.get()
    var redirects = 0
    var connection: HttpURLConnection
    while (true) {
      connection = (URI.create(currentUrl).toURL().openConnection() as HttpURLConnection).apply {
        instanceFollowRedirects = false
        connectTimeout = 20_000
        readTimeout = 120_000
        setRequestProperty("User-Agent", "TapTunnel-Gradle/1.0")
      }
      val code = connection.responseCode
      if (code in 300..399) {
        val location = connection.getHeaderField("Location")
          ?: throw GradleException("Redirect without Location header for $currentUrl")
        connection.disconnect()
        currentUrl = URI(currentUrl).resolve(location).toString()
        redirects++
        if (redirects > 8) throw GradleException("Too many redirects downloading $currentUrl")
      } else if (code in 200..299) {
        break
      } else {
        connection.disconnect()
        throw GradleException("Failed to download libbox-lx AAR ($currentUrl): HTTP $code")
      }
    }

    try {
      connection.inputStream.use { input ->
        tmp.outputStream().use { out ->
          input.copyTo(out, bufferSize = 64 * 1024)
        }
      }
    } finally {
      connection.disconnect()
    }

    val actualSha = sha256Hex(tmp)
    if (actualSha != want) {
      tmp.delete()
      throw GradleException(
        "SHA-256 verification failed for ${dest.name}! Expected $want, got $actualSha",
      )
    }
    if (!tmp.renameTo(dest)) {
      tmp.copyTo(dest, overwrite = true)
      tmp.delete()
    }
    logger.lifecycle("Downloaded and verified ${dest.name} (${dest.length()} bytes, SHA-256 OK)")
  }
}

val downloadLibboxLx by tasks.registering(DownloadLibboxTask::class) {
  downloadUrl.set(libboxLxDownloadUrl)
  expectedSha256.set(libboxLxExpectedSha256)
  outputFile.set(libboxLxOutputFile)
}

if (useSingBoxLx) {
  tasks.matching { it.name == "preBuild" }.configureEach {
    dependsOn(downloadLibboxLx)
  }
}

android {
 packaging {
 jniLibs {
 useLegacyPackaging = true
 }
 }
  namespace = "com.example"
  compileSdk { version = release(36) { minorApiLevel = 1 } }

  defaultConfig {
   ndk {
   abiFilters.add("arm64-v8a")
   }
    applicationId = "com.aistudio.taptunnel.qwmzrk"
    minSdk = 24
    targetSdk = 36
    versionCode = 4
    versionName = "4.0"

    testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    buildConfigField("boolean", "IS_SING_BOX_LX", useSingBoxLx.toString())
  }

  // Do not remove or modify these signingConfigs. They are necessary for building, installing,
  // and updating Android apps in AI Studio.
  signingConfigs {
    create("release") {
      val keystorePath = System.getenv("KEYSTORE_PATH") ?: "${rootDir}/my-upload-key.jks"
      storeFile = file(keystorePath)
      storePassword = System.getenv("STORE_PASSWORD")
      keyAlias = "upload"
      keyPassword = System.getenv("KEY_PASSWORD")
    }
    create("debugConfig") {
      storeFile = file("${rootDir}/debug.keystore")
      storePassword = "android"
      keyAlias = "androiddebugkey"
      keyPassword = "android"
    }
  }

  buildTypes {
    release {
      isCrunchPngs = false
      isMinifyEnabled = false
      proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
      // Do not remove or modify this signingConfig assignment. It is necessary for Android apps in
      // AI Studio.
      signingConfig = signingConfigs.getByName("release")
    }
    debug {
      // Do not remove or modify this signingConfig assignment. It is necessary for Android apps in
      // AI Studio.
      signingConfig = signingConfigs.getByName("debugConfig")
    }
  }
  compileOptions {
    sourceCompatibility = JavaVersion.VERSION_11
    targetCompatibility = JavaVersion.VERSION_11
  }
  buildFeatures {
    compose = true
    buildConfig = true
  }
  testOptions { unitTests { isIncludeAndroidResources = true } }
  dependenciesInfo {
    includeInApk = false
    includeInBundle = true
  }
}

// Configure the Secrets Gradle Plugin to use .env and .env.example files
// to match the convention used in Web projects.
secrets {
  propertiesFileName = ".env"
  defaultPropertiesFileName = ".env.example"
  ignoreList.add("FIREBASE_APPCHECK_DEBUG_TOKEN")
}

// googleServices { missingGoogleServicesStrategy = MissingGoogleServicesStrategy.WARN }

// Some unused dependencies are commented out below instead of being removed.
// This makes it easy to add them back in the future if needed.
dependencies {
  implementation(platform(libs.androidx.compose.bom))
  // implementation(platform(libs.firebase.bom))
  // implementation(libs.accompanist.permissions)
  implementation(libs.androidx.activity.compose)
  // implementation(libs.androidx.camera.camera2)
  // implementation(libs.androidx.camera.core)
  // implementation(libs.androidx.camera.lifecycle)
  // implementation(libs.androidx.camera.view)
  implementation(libs.androidx.compose.material.icons.core)
  implementation(libs.androidx.compose.material.icons.extended)
  implementation(libs.androidx.compose.material3)
  implementation(libs.androidx.compose.ui)
  implementation(libs.androidx.compose.ui.graphics)
  implementation(libs.androidx.compose.ui.tooling.preview)
  implementation(libs.androidx.core.ktx)
  implementation(libs.androidx.datastore.preferences)
  implementation(libs.androidx.lifecycle.runtime.compose)
  implementation(libs.androidx.lifecycle.runtime.ktx)
  implementation(libs.androidx.lifecycle.viewmodel.compose)
  implementation(libs.androidx.navigation.compose)
  // implementation(libs.androidx.room.ktx)
  // implementation(libs.androidx.room.runtime)
  // implementation(libs.coil.compose)
  // implementation(libs.converter.moshi)
  // implementation(libs.firebase.ai)
  // Uncomment to use Firestore:
  // implementation(libs.firebase.firestore)

  // Uncomment ALL FOUR of the following dependencies together to use Firebase Auth and Google
  // Sign-In via Credential Manager:
  // implementation(libs.firebase.auth)
  // implementation(libs.androidx.credentials)
  // implementation(libs.androidx.credentials.play.services)
  // implementation(libs.googleid)
  // implementation(libs.firebase.appcheck.recaptcha)
  // implementation(libs.firebase.appcheck.debug)
  implementation(libs.kotlinx.coroutines.android)
  implementation(libs.kotlinx.coroutines.core)
  implementation(libs.kotlinx.serialization.json)
  // implementation(libs.logging.interceptor)
  // implementation(libs.moshi.kotlin)
  implementation(libs.okhttp)
  // implementation(libs.play.services.location)
  // implementation(libs.retrofit)
  // Commented out: conflicts with libbox-android's bundled gomobile runtime (duplicate go.Seq classes)
  // implementation(libs.psiphon.tunnel)
  // implementation(libs.hevtunnel)
  if (useSingBoxLx) {
    implementation(files(libboxLxOutputFile) { builtBy(downloadLibboxLx) })
  } else {
    implementation(libs.libbox.android)
  }
  testImplementation(libs.androidx.compose.ui.test.junit4)
  testImplementation(libs.androidx.core)
  testImplementation(libs.androidx.junit)
  testImplementation(libs.junit)
  testImplementation(libs.kotlinx.coroutines.test)
  testImplementation(libs.robolectric)
  androidTestImplementation(platform(libs.androidx.compose.bom))
  androidTestImplementation(libs.androidx.compose.ui.test.junit4)
  androidTestImplementation(libs.androidx.espresso.core)
  androidTestImplementation(libs.androidx.junit)
  androidTestImplementation(libs.androidx.runner)
  debugImplementation(libs.androidx.compose.ui.test.manifest)
  debugImplementation(libs.androidx.compose.ui.tooling)
  // "ksp"(libs.androidx.room.compiler)
  // "ksp"(libs.moshi.kotlin.codegen)
}

tasks.register("verifyDebugApkAbi") {
  dependsOn("assembleDebug")
  val apkFile = layout.buildDirectory.file("outputs/apk/debug/app-debug.apk")
  doLast {
    val file = apkFile.get().asFile
    if (!file.exists()) {
      throw GradleException("APK not found: ${file.absolutePath}")
    }
    val abis = sortedSetOf<String>()
    val arm64Libs = mutableListOf<String>()
    ZipFile(file).use { zip ->
      val entries = zip.entries()
      while (entries.hasMoreElements()) {
        val entry = entries.nextElement()
        if (entry.name.startsWith("lib/") && entry.name.endsWith(".so")) {
          val parts = entry.name.split('/')
          if (parts.size >= 3) {
            abis.add(parts[1])
            if (parts[1] == "arm64-v8a") {
              arm64Libs.add("${parts[2]} (${entry.size} bytes)")
            }
          }
        }
      }
    }
    println("APK: ${file.name} (${file.length()} bytes / ${"%.2f".format(file.length() / (1024.0 * 1024.0))} MB)")
    println("ABIs in APK: $abis")
    println("arm64-v8a libs: $arm64Libs")
    if (abis != setOf("arm64-v8a")) {
      throw GradleException("Expected ONLY arm64-v8a in APK, found: $abis")
    }
  }
}

