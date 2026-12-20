import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.util.Properties

plugins {
  alias(libs.plugins.android.application)
  alias(libs.plugins.compose.compiler)
}

val localProps = Properties().apply {
  val file = rootProject.file("local.properties")
  if (file.isFile) {
    file.inputStream().use(::load)
  }
}

fun configPath(key: String): String? =
  providers.gradleProperty(key).orNull
    ?: localProps.getProperty(key)?.takeIf { it.isNotBlank() }

val scarletStageDir: File = configPath("scarletnx.stage")?.let(::file)
  ?: rootProject.file("build/native/stage")

val keystorePropertiesFile: File = rootProject.file("key.properties")
val keystoreProperties = Properties().apply {
  if (keystorePropertiesFile.isFile) {
    keystorePropertiesFile.inputStream().use(::load)
  }
}

android {
  namespace = "nini22p.libraryparty_launcher"
  compileSdk = 36
  defaultConfig {
    applicationId = "nini22p.libraryparty_launcher"
    minSdk = 24
    targetSdk = 36
    versionCode = 1
    versionName = "1.0.0"
    ndk {
      abiFilters += listOf("arm64-v8a")
    }
  }

  signingConfigs {
    if (keystorePropertiesFile.isFile) {
      create("release") {
        keyAlias = keystoreProperties.getProperty("keyAlias")?.takeIf { it.isNotBlank() }
          ?: error("keyAlias is missing in key.properties")
        keyPassword = keystoreProperties.getProperty("keyPassword")?.takeIf { it.isNotBlank() }
          ?: error("keyPassword is missing in key.properties")
        storeFile = keystoreProperties.getProperty("storeFile")?.takeIf { it.isNotBlank() }
          ?.let(rootProject::file)
          ?: error("storeFile is missing in key.properties")
        storePassword = keystoreProperties.getProperty("storePassword")?.takeIf { it.isNotBlank() }
          ?: error("storePassword is missing in key.properties")
      }
    }
  }

  buildTypes {
    release {
      isMinifyEnabled = false
      proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
      if (keystorePropertiesFile.isFile) {
        signingConfig = signingConfigs.getByName("release")
      }
    }
  }
  compileOptions {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
  }
  buildFeatures {
    compose = true
    aidl = false
    buildConfig = true
    shaders = false
  }

  sourceSets.named("main") {
    java.directories.add(File(scarletStageDir, "java").absolutePath)
    jniLibs.directories.add(File(scarletStageDir, "lib").absolutePath)
  }

  packaging {
    jniLibs {
      // Required so libscarletnx-run.so is extracted into nativeLibraryDir and executable as a child process
      useLegacyPackaging = true
      // Replaced by this launcher's Compose UI
      excludes += "**/libmain.so"
    }
    resources {
      excludes += "/META-INF/{AL2.0,LGPL2.1}"
    }
  }
}

kotlin {
  compilerOptions {
    jvmTarget.set(JvmTarget.JVM_17)
  }
}

dependencies {
  val composeBom = platform(libs.androidx.compose.bom)
  implementation(composeBom)
  androidTestImplementation(composeBom)

  // Core Android dependencies
  implementation(libs.androidx.core.ktx)
  implementation(libs.androidx.lifecycle.runtime.ktx)
  implementation(libs.androidx.lifecycle.runtime.compose)
  implementation(libs.androidx.activity.compose)

  // Compose
  implementation(libs.androidx.compose.ui)
  implementation(libs.androidx.compose.ui.tooling.preview)
  implementation(libs.androidx.compose.material3)
  // Tooling
  debugImplementation(libs.androidx.compose.ui.tooling)
  // Instrumented tests
  androidTestImplementation(libs.androidx.compose.ui.test.junit4)
  debugImplementation(libs.androidx.compose.ui.test.manifest)

  // Local tests: jUnit, coroutines, Android runner
  testImplementation(libs.junit)
  testImplementation(libs.kotlinx.coroutines.test)

  // Instrumented tests: jUnit rules and runners
  androidTestImplementation(libs.androidx.test.core)
  androidTestImplementation(libs.androidx.test.ext.junit)
  androidTestImplementation(libs.androidx.test.runner)
  androidTestImplementation(libs.androidx.test.espresso.core)
}
