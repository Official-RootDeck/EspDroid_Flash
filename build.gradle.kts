// Top-level build file where you can add configuration options common to all sub-projects/modules.
plugins {
  alias(libs.plugins.android.application) apply false
  alias(libs.plugins.android.library) apply false
  alias(libs.plugins.kotlin.compose) apply false
}

subprojects {
  tasks.withType<Test>().configureEach {
    val envDir = System.getenv("ROBOLECTRIC_DEPENDENCY_DIR")
    if (!envDir.isNullOrBlank() && file(envDir).exists()) {
      systemProperty("robolectric.offline", "true")
      systemProperty("robolectric.dependency.dir", envDir)
    }
  }
}
