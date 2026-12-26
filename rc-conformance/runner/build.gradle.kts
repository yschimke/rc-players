plugins {
  id("composeai.base-conventions")
  id("composeai.jvm-conventions")
  id("composeai.testballoon-conventions")
  alias(libs.plugins.kotlin.jvm)
  alias(libs.plugins.kotlin.serialization)
  `maven-publish`
}

// `:rc-conformance-runner` — what every conformance lane shares: the gold and result formats, the
// timeline loop, the comparators, the raster metric and the reports. It knows no player and no test
// framework, and must stay that way: another project's player is measured with this same code.
//
//   * `corpus/`  — the gold model and the result model. Knows the format.
//   * `runner/`  — the timeline loop and check evaluation. Talks to a player only through
//                  `ConformanceEngine`.

group = "ee.schimke.composeai"

version = "0.0.0-prototype"

kotlin { explicitApi() }

dependencies {
  api(libs.kotlinx.serialization.json)

  testImplementation(kotlin("test"))
}

java { withSourcesJar() }

// A prototype: only to a directory in the build, never to Maven Central. See
// docs/design/RC_CONFORMANCE_SUITE.md.
publishing {
  publications.register<MavenPublication>("prototype") { from(components["java"]) }
  repositories.maven(rootProject.layout.buildDirectory.dir("conformance-repo")) {
    name = "conformancePrototype"
  }
}
