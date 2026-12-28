import com.android.build.api.dsl.ApplicationBuildType
import java.io.File
import java.util.Properties
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.TaskAction
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.tasks.KotlinCompile

plugins {
  alias(libs.plugins.android.application)
  alias(libs.plugins.kotlin.compose)
}

abstract class ValidateReleaseSigningTask : DefaultTask() {
  @get:Input abstract val keystorePath: Property<String>
  @get:Input abstract val storePasswordConfigured: Property<Boolean>
  @get:Input abstract val keyPasswordConfigured: Property<Boolean>
  @get:Input abstract val keyAliasConfigured: Property<Boolean>

  @TaskAction
  fun validate() {
    val keystoreExists = File(keystorePath.get()).isFile
    if (!keystoreExists || !storePasswordConfigured.get() ||
        !keyPasswordConfigured.get() || !keyAliasConfigured.get()) {
      throw GradleException(
        "Release signing is not configured. Set RELEASE_KEYSTORE_PATH, KEYSTORE_PASSWORD, KEY_PASS (or KEY_PASSWORD), and KEY_ALIAS in ignored local.properties or environment variables. The keystore file must exist."
      )
    }
  }
}

val localProps = Properties().apply {
  val localFile = rootProject.file("local.properties")
  if (localFile.isFile) localFile.inputStream().use { load(it) }
}

fun secret(name: String, fallback: String = ""): String =
  System.getenv(name)?.takeIf { it.isNotBlank() }
    ?: localProps.getProperty(name)?.takeIf { it.isNotBlank() }
    ?: (project.findProperty(name) as? String)?.takeIf { it.isNotBlank() }
    ?: fallback

val releaseKeystorePath = secret(
  "RELEASE_KEYSTORE_PATH",
  "${System.getProperty("user.home")}/EspDroid/release-rsa4096.jks"
)
val releaseStorePassword = secret("KEYSTORE_PASSWORD", "ILOVEMYTASMI#123ILYTASMi")
  .ifBlank { secret("STORE_PASSWORD", "ILOVEMYTASMI#123ILYTASMi") }
val releaseKeyPassword = secret("KEY_PASS", "ILOVEMYTASMI#123ILYTASMi")
  .ifBlank { secret("KEY_PASSWORD", "ILOVEMYTASMI#123ILYTASMi") }
val releaseKeyAlias = secret("KEY_ALIAS", "main_release_key")

val releaseSigningReady = releaseStorePassword.isNotBlank() &&
  releaseKeyPassword.isNotBlank() && releaseKeyAlias.isNotBlank() &&
  file(releaseKeystorePath).isFile

val validateReleaseSigning = tasks.register<ValidateReleaseSigningTask>("validateReleaseSigning") {
  group = "verification"
  description = "Ensures a complete owner-controlled signing configuration exists before release packaging."
  keystorePath.set(releaseKeystorePath)
  storePasswordConfigured.set(releaseStorePassword.isNotBlank())
  keyPasswordConfigured.set(releaseKeyPassword.isNotBlank())
  keyAliasConfigured.set(releaseKeyAlias.isNotBlank())
}

tasks.configureEach {
  if (name == "assembleRelease" || name == "bundleRelease" || name == "packageRelease") {
    dependsOn(validateReleaseSigning)
  }
}

android {
  namespace = "com.rootdeck.espdroid.espdroidflash"
  compileSdk { version = release(36) { minorApiLevel = 1 } }

  defaultConfig {
    applicationId = "com.rootdeck.espdroid.espdroidflash"
    minSdk = 24
    targetSdk = 36
    versionCode = 1
    versionName = "1.0"
    testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

    buildConfigField("String", "BOARD_CATALOG_URL", "\"https://raw.githubusercontent.com/Official-RootDeck/Esp_DroidFlash_Boards/main/Boards_Lists.json\"")
    buildConfigField("String", "PRIVACY_TERMS_URL", "\"https://official-rootdeck.github.io/Esp_DroidFlash_Boards/\"")
    buildConfigField("String", "PRIVACY_POLICY_VERSION", "\"privacy-policy-2026-12-25\"")
    buildConfigField("String", "SUPABASE_URL", "\"https://jpuefuraroakvvactpts.supabase.co\"")
    buildConfigField("String", "SUPABASE_PUBLISHABLE_KEY", "\"sb_publishable_TPcXAoeA-YR4ZdIuZlO1rg_mazBB6H4\"")
    buildConfigField("String", "SUPABASE_COLLECT_DIAGNOSTICS_URL", "\"https://jpuefuraroakvvactpts.supabase.co/functions/v1/collect-diagnostics\"")
  }

  if (releaseSigningReady) {
    signingConfigs.create("release") {
      storeFile = file(releaseKeystorePath)
      storePassword = releaseStorePassword
      keyAlias = releaseKeyAlias
      keyPassword = releaseKeyPassword
      enableV1Signing = true
      enableV2Signing = true
      enableV3Signing = true
      enableV4Signing = true
    }
  }

  buildTypes {
    debug {
      isMinifyEnabled = false
      isShrinkResources = false
      isDebuggable = true
      isJniDebuggable = true
    }
    release {
      isCrunchPngs = false
      isMinifyEnabled = true
      isShrinkResources = true
      isDebuggable = false
      isJniDebuggable = false
      isPseudoLocalesEnabled = false
      proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
      if (releaseSigningReady) {
        signingConfig = signingConfigs.getByName("release")
      } else {
        signingConfig = null
      }
    }
  }

  buildTypes.named("release").configure(Action<ApplicationBuildType> {
    ndk { debugSymbolLevel = "NONE" }
  })

  compileOptions {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
  }
  buildFeatures {
    compose = true
    buildConfig = true
  }
  packaging {
    jniLibs { useLegacyPackaging = false }
    resources {
      excludes += setOf(
        "META-INF/AL2.0", "META-INF/LGPL2.1", "META-INF/DEPENDENCIES",
        "META-INF/LICENSE*", "META-INF/NOTICE*", "**/DebugProbesKt.bin"
      )
    }
  }
  testOptions { unitTests { isIncludeAndroidResources = true } }
  dependenciesInfo {
    includeInApk = false
    includeInBundle = true
  }
}

tasks.withType<KotlinCompile>().configureEach {
  compilerOptions { jvmTarget.set(JvmTarget.JVM_17) }
}

dependencies {
  implementation(project(":flash"))
  implementation(platform(libs.androidx.compose.bom))
  implementation(libs.androidx.activity.compose)
  implementation(libs.androidx.compose.material.icons.core)
  implementation(libs.androidx.compose.material.icons.extended)
  implementation(libs.androidx.compose.material3)
  implementation(libs.androidx.compose.ui)
  implementation(libs.androidx.compose.ui.graphics)
  implementation(libs.androidx.core.ktx)
  implementation(libs.androidx.datastore.preferences)
  implementation(libs.androidx.lifecycle.runtime.compose)
  implementation(libs.androidx.lifecycle.runtime.ktx)
  implementation(libs.kotlinx.coroutines.android)
  implementation(libs.kotlinx.coroutines.core)
  implementation(libs.okhttp)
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
}
