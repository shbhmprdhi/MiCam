import com.google.gms.googleservices.GoogleServicesPlugin.MissingGoogleServicesStrategy
import java.util.Properties

plugins {
  alias(libs.plugins.android.application)
  alias(libs.plugins.kotlin.compose)
  alias(libs.plugins.google.devtools.ksp)
  alias(libs.plugins.secrets)
  alias(libs.plugins.google.services)
  alias(libs.plugins.kotlin.serialization)
}

val localKeystoreProps = Properties().apply {
  val f = rootProject.file("keystore.properties")
  if (f.exists()) f.inputStream().use { load(it) }
}

fun signingProp(envName: String, legacyEnvName: String, propKey: String): String? =
  System.getenv(envName)?.takeIf { it.isNotBlank() }
    ?: System.getenv(legacyEnvName)?.takeIf { it.isNotBlank() }
    ?: localKeystoreProps.getProperty(propKey)?.takeIf { it.isNotBlank() }

val resolvedVersionCode: Int =
  (project.findProperty("versionCode") as String?)?.toIntOrNull() ?: 1
val resolvedVersionName: String =
  (project.findProperty("versionName") as String?)?.takeIf { it.isNotBlank() } ?: "1.0.0"
val resolvedAbiFilter: String =
  (project.findProperty("abiFilter") as String?)?.takeIf { it.isNotBlank() } ?: "arm64-v8a"

android {
  namespace = "com.example"
  compileSdk { version = release(37) { minorApiLevel = 0 } }

  defaultConfig {
    applicationId = "com.aistudio.micam.kxqmzp"
    minSdk = 24
    targetSdk = 37
    versionCode = resolvedVersionCode
    versionName = resolvedVersionName

    ndk {
      abiFilters.clear()
      abiFilters.addAll(resolvedAbiFilter.split(",").map { it.trim() }.filter { it.isNotEmpty() })
    }

    testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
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
    val ciKeystorePath = signingProp("ANDROID_KEYSTORE_PATH", "SIGNING_KEYSTORE_PATH", "storeFile")
    val ciStorePassword = signingProp("ANDROID_KEYSTORE_PASSWORD", "SIGNING_STORE_PASSWORD", "storePassword")
    val ciKeyAlias = signingProp("ANDROID_KEY_ALIAS", "SIGNING_KEY_ALIAS", "keyAlias")
    val ciKeyPassword = signingProp("ANDROID_KEY_PASSWORD", "SIGNING_KEY_PASSWORD", "keyPassword")
    val ciKeystoreFile = ciKeystorePath?.let { rootProject.file(it) }
    create("ci") {
      if (ciKeystoreFile != null && ciKeystoreFile.exists() &&
        ciStorePassword != null && ciKeyAlias != null && ciKeyPassword != null
      ) {
        storeFile = ciKeystoreFile
        storePassword = ciStorePassword
        keyAlias = ciKeyAlias
        keyPassword = ciKeyPassword
      }
    }
    val localStorePath = localKeystoreProps.getProperty("storeFile")?.takeIf { it.isNotBlank() }
    val localStorePassword = localKeystoreProps.getProperty("storePassword")?.takeIf { it.isNotBlank() }
    val localKeyAlias = localKeystoreProps.getProperty("keyAlias")?.takeIf { it.isNotBlank() }
    val localKeyPassword = localKeystoreProps.getProperty("keyPassword")?.takeIf { it.isNotBlank() }
    val localStoreFile = localStorePath?.let { rootProject.file(it) }
    create("localRelease") {
      if (localStoreFile != null && localStoreFile.exists() &&
        localStorePassword != null && localKeyAlias != null && localKeyPassword != null
      ) {
        storeFile = localStoreFile
        storePassword = localStorePassword
        keyAlias = localKeyAlias
        keyPassword = localKeyPassword
      }
    }
  }

  val hasCiSigning = listOf(
    signingProp("ANDROID_KEYSTORE_PATH", "SIGNING_KEYSTORE_PATH", "storeFile"),
    signingProp("ANDROID_KEYSTORE_PASSWORD", "SIGNING_STORE_PASSWORD", "storePassword"),
    signingProp("ANDROID_KEY_ALIAS", "SIGNING_KEY_ALIAS", "keyAlias"),
    signingProp("ANDROID_KEY_PASSWORD", "SIGNING_KEY_PASSWORD", "keyPassword")
  ).all { it != null } &&
    signingProp("ANDROID_KEYSTORE_PATH", "SIGNING_KEYSTORE_PATH", "storeFile")
      ?.let { rootProject.file(it).exists() } == true

  val hasLocalReleaseSigning =
    rootProject.file("keystore.properties").exists() &&
      localKeystoreProps.getProperty("storeFile")?.takeIf { it.isNotBlank() }
        ?.let { rootProject.file(it).exists() } == true &&
      localKeystoreProps.getProperty("storePassword")?.isNotBlank() == true &&
      localKeystoreProps.getProperty("keyAlias")?.isNotBlank() == true &&
      localKeystoreProps.getProperty("keyPassword")?.isNotBlank() == true

  val hasLocalDebugKeystore =
    signingConfigs.getByName("debugConfig").storeFile?.exists() == true

  buildTypes {
    release {
      isCrunchPngs = true
      isDebuggable = false
      isMinifyEnabled = true
      isShrinkResources = true
      proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
      // Preserves AI Studio release signing when CI env vars / keystore.properties are absent.
      signingConfig = if (hasCiSigning) {
        signingConfigs.getByName("ci")
      } else {
        signingConfigs.getByName("release")
      }
    }
    debug {
      isMinifyEnabled = false
      isShrinkResources = false
      // 1) Local gitignored keystore.properties (if storeFile exists) -> seamless USB/Stable upgrades
      // 2) AI Studio local debug.keystore (if present on disk) -> debugConfig
      // 3) CI runners (no local debug.keystore) -> AGP built-in debug signing config
      signingConfig = when {
        hasLocalReleaseSigning -> signingConfigs.getByName("localRelease")
        hasLocalDebugKeystore -> signingConfigs.getByName("debugConfig")
        else -> signingConfigs.getByName("debug")
      }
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
  androidResources {
    localeFilters += listOf("en")
  }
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

googleServices { missingGoogleServicesStrategy = MissingGoogleServicesStrategy.WARN }

// Some unused dependencies are commented out below instead of being removed.
// This makes it easy to add them back in the future if needed.
dependencies {
  implementation(platform(libs.androidx.compose.bom))
  // implementation(platform(libs.firebase.bom))
  // implementation(libs.accompanist.permissions)
  implementation(libs.androidx.activity.compose)
  implementation(libs.androidx.browser)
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
  implementation(libs.androidx.core.splashscreen)
  implementation(libs.androidx.metrics.performance)
  implementation(libs.androidx.datastore)
  implementation(libs.androidx.lifecycle.runtime.compose)
  implementation(libs.androidx.lifecycle.runtime.ktx)
  implementation(libs.androidx.lifecycle.viewmodel.compose)
  implementation(libs.androidx.navigation.compose)
  implementation(libs.androidx.room.ktx)
  implementation(libs.androidx.room.runtime)
  implementation(libs.coil.compose)
  // implementation(libs.converter.moshi)
  // implementation(libs.firebase.ai)
  // implementation(libs.firebase.firestore)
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
  implementation(libs.tink.android)
  implementation(libs.androidx.media3.exoplayer)
  implementation(libs.androidx.media3.ui)
  // implementation(libs.androidx.media3.transformer)
  // implementation(libs.androidx.media3.muxer)
  implementation(libs.mediapipe.tasks.vision)
  implementation(libs.androidx.work.runtime.ktx)
  // implementation(libs.play.services.location)
  // implementation(libs.retrofit)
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
  "ksp"(libs.androidx.room.compiler)
  // "ksp"(libs.moshi.kotlin.codegen)
}
