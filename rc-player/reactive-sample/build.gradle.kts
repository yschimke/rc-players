// An experiment, never published: rows of a reactive database driving Remote Compose, bound in the
// client and composed on the server. See README.md here.
plugins {
  id("composeai.base-conventions")
  id("composeai.jvm-conventions")
  id("composeai.testballoon-conventions")
  alias(libs.plugins.kotlin.jvm)
  alias(libs.plugins.compose.multiplatform)
  alias(libs.plugins.compose.compiler)
}

dependencies {
  implementation(project(":rc-creation-bridge"))
  implementation(project(":rc-creation-compose-ui"))
  implementation(project(":rc-player-compose"))
  implementation(libs.kotlinx.coroutines.core)
  implementation(libs.kotlinx.serialization.json)
  implementation(libs.ktor.client.cio)
  implementation(libs.ktor.server.cio)
  implementation(libs.ktor.server.websockets)
  @Suppress("DEPRECATION") implementation(compose.desktop.currentOs)
  @Suppress("DEPRECATION") implementation(compose.foundation)

  testImplementation(kotlin("test"))
  testImplementation(libs.jetbrains.compose.ui.test)
}

// The measurements need a live server: -Prc.reactive.spacetime=ws://127.0.0.1:3000 and/or
// -Prc.reactive.convex=ws://127.0.0.1:3210. Without one they are skipped.
tasks.withType<Test>().configureEach {
  for (name in listOf("rc.reactive.spacetime", "rc.reactive.convex", "rc.reactive.out")) providers
    .gradleProperty(name)
    .orNull
    ?.let { systemProperty(name, it) }
  testLogging.showStandardStreams = true
}
