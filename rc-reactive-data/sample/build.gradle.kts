plugins {
  id("composeai.base-conventions")
  id("composeai.jvm-conventions")
  id("composeai.testballoon-conventions")
  id("org.jetbrains.kotlin.jvm")
  alias(libs.plugins.compose.multiplatform)
  id("org.jetbrains.kotlin.plugin.compose")
}

// `:rc-reactive-data-sample` — a live list of sessions from SpacetimeDB, and the tests of the whole
// path. Not published. See docs/design/RC_REACTIVE_DATA.md.
kotlin {
  compilerOptions {
    optIn.addAll(
      "ee.schimke.composeai.rccreation.bridge.ExperimentalRcCreationApi",
      "ee.schimke.composeai.rcdata.ExperimentalRcStructuredData",
      "ee.schimke.composeai.rcplayer.compose.ExperimentalRcPlayerApi",
      "ee.schimke.composeai.rcplayer.protocol.ExperimentalRcWireExtension",
    )
  }
}

dependencies {
  implementation(project(":rc-creation-bridge"))
  implementation(project(":rc-creation-compose-ui"))
  implementation(project(":rc-reactive-data-creation"))
  implementation(project(":rc-reactive-data-compose"))
  implementation(libs.kotlinx.serialization.json)
  implementation(libs.ktor.client.cio)
  testImplementation(kotlin("test"))
  testImplementation(libs.jetbrains.compose.ui.test)
  @Suppress("DEPRECATION") testImplementation(compose.desktop.currentOs)
}

// `SpacetimeTest` runs against a database: `-Prc.reactive.spacetime=ws://127.0.0.1:3111`.
tasks.withType<Test>().configureEach {
  providers.gradleProperty("rc.reactive.spacetime").orNull?.let {
    systemProperty("rc.reactive.spacetime", it)
  }
  providers.gradleProperty("rc.reactive.measure").orNull?.let {
    systemProperty("rc.reactive.measure", it)
  }
}
