plugins {
  id("composeai.base-conventions")
  id("composeai.jvm-conventions")
  id("composeai.testballoon-conventions")
  alias(libs.plugins.kotlin.jvm)
  `maven-publish`
}

// `:rc-conformance-testballoon` — `rcConformanceSuite`, which registers a conformance corpus as a
// TestBalloon suite with a named test for each check. See docs/design/RC_CONFORMANCE_SUITE.md.

group = "ee.schimke.composeai"

version = "0.0.0-prototype"

kotlin { explicitApi() }

dependencies {
  api(project(":rc-conformance-runner"))
  api(libs.testballoon.framework.core)
  // What JUnit Platform reports as skipped.
  implementation(libs.opentest4j)

  testImplementation(kotlin("test"))
}

java { withSourcesJar() }

// A prototype: only to a directory in the build, never to Maven Central.
publishing {
  publications.register<MavenPublication>("prototype") { from(components["java"]) }
  repositories.maven(rootProject.layout.buildDirectory.dir("conformance-repo")) {
    name = "conformancePrototype"
  }
}
