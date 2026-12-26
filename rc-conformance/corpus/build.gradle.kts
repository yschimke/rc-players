import java.io.File

plugins {
  id("composeai.base-conventions")
  `java-library`
  `maven-publish`
}

// `:rc-conformance-corpus` — the golds and their font as one jar, so another project can depend on
// a version of the corpus instead of checking a branch out beside its own.
//
// The corpus still isn't in this repository: the jar is packed from the checkout `rc.specDir` names
// (see `:rc-conformance`), and building it without one fails.

// The corpus has a version of its own, because upstream revises it on its own schedule.
group = "ee.schimke.composeai"

version = providers.gradleProperty("rc.corpusVersion").getOrElse("0.0.0-prototype")

val specDir =
  providers
    .gradleProperty("rc.specDir")
    .orElse(providers.environmentVariable("RC_SPEC_DIR"))
    .orElse(
      rootProject.layout.projectDirectory
        .dir(
          "../rc-players-conformance-spec/third_party/rc-conformance-spec/compose/remote/specification/conformance",
        )
        .asFile
        .absolutePath,
    )

abstract class CorpusIndex : DefaultTask() {
  @get:InputDirectory
  @get:PathSensitive(PathSensitivity.RELATIVE)
  abstract val gold: DirectoryProperty

  @get:OutputFile abstract val index: RegularFileProperty

  @TaskAction
  fun write() {
    val root = gold.get().asFile
    val paths =
      root
        .walkTopDown()
        .filter { it.name.endsWith(".gold.json") }
        .map { "gold/" + it.relativeTo(root).invariantSeparatorsPath }
        .sorted()
        .toList()
    check(paths.isNotEmpty()) { "no golds in $root" }
    index.get().asFile.writeText(paths.joinToString("\n", postfix = "\n"))
  }
}

val corpusIndex =
  tasks.register<CorpusIndex>("corpusIndex") {
    gold.set(layout.dir(specDir.map { File(it, "gold") }))
    index.set(layout.buildDirectory.file("corpus/index.txt"))
  }

tasks.jar {
  into("rc-conformance-corpus") {
    from(corpusIndex)
    from(specDir) { include("gold/**/*.gold.json", "fonts/**") }
  }
}

publishing {
  publications.register<MavenPublication>("prototype") { from(components["java"]) }
  repositories.maven(rootProject.layout.buildDirectory.dir("conformance-repo")) {
    name = "conformancePrototype"
  }
}
