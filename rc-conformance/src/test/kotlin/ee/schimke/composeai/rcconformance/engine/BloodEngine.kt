package ee.schimke.composeai.rcconformance.engine

import ee.schimke.composeai.rcconformance.corpus.Check
import ee.schimke.composeai.rcconformance.corpus.Gold
import ee.schimke.composeai.rcconformance.corpus.Step
import ee.schimke.composeai.rcconformance.runner.ConformanceEngine
import ee.schimke.composeai.rcconformance.runner.ConformanceSession
import ee.schimke.composeai.rcconformance.runner.Observation
import ee.schimke.composeai.rcconformance.runner.UnsupportedStepKind
import ee.schimke.composeai.rcconformance.runner.toRgba
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.nio.file.Files
import javax.imageio.ImageIO
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

/**
 * Conformance engine for the experimental Blood Remote Compose player (`rc-player-blood`).
 *
 * Drives a single persistent `rc-player-blood --conformance-daemon` child process over
 * line-delimited JSON across all golds in the corpus.
 */
public class BloodEngine(private val playerBinary: File, private val specDir: File) :
  ConformanceEngine {
  override val name: String = "blood"

  override val version: String = "blood-0.0.25"

  private val daemon = BloodDaemonClient(playerBinary)

  init {
    require(playerBinary.canExecute()) {
      "the Blood player binary is not executable at $playerBinary; " +
        "build it with `blood build rc_player_blood.main -o build/rc-player-blood` in rc-player-blood"
    }
  }

  override fun <T> withSession(gold: Gold, block: (ConformanceSession) -> T): T =
    BloodSession(gold, daemon, specDir).use { block(it) }

  public companion object {
    public fun defaultBinary(): File {
      System.getProperty("rc.bloodPlayer")?.let(::File)?.takeIf(File::canExecute)?.let {
        return it
      }
      val env = System.getenv("RC_BLOOD_PLAYER")?.let(::File)
      if (env != null && env.canExecute()) return env
      val built = File("rc-player-blood/build/rc-player-blood")
      if (built.canExecute()) return built
      val tmp = File("/tmp/rc-player-blood")
      if (tmp.canExecute()) return tmp
      return built
    }
  }
}

private const val BLOOD_MILLIS_PER_SECOND = 1000.0
private const val BLOOD_FRAMES_PER_SECOND = 60.0

private class BloodDaemonClient(private val binary: File) {
  private var process: Process? = null
  private var writer: BufferedWriter? = null
  private var reader: BufferedReader? = null

  init {
    Runtime.getRuntime().addShutdownHook(Thread { close() })
  }

  @Synchronized
  fun execute(job: JsonObject): JsonObject {
    ensureStarted()
    val payload = job.toString()
    val w = writer ?: error("blood conformance daemon stdin unavailable")
    val r = reader ?: error("blood conformance daemon stdout unavailable")
    w.write(payload)
    w.newLine()
    w.flush()
    val line =
      r.readLine()
        ?: run {
          val exit = process?.waitFor()
          close()
          error("blood conformance daemon exited unexpectedly (exit=$exit)")
        }
    return Json.parseToJsonElement(line).jsonObject
  }

  private fun ensureStarted() {
    val p = process
    if (p != null && p.isAlive) return
    close()
    val pb = ProcessBuilder(binary.absolutePath, "--conformance-daemon")
    pb.redirectError(ProcessBuilder.Redirect.INHERIT)
    val started = pb.start()
    process = started
    writer = BufferedWriter(OutputStreamWriter(started.outputStream, Charsets.UTF_8))
    reader = BufferedReader(InputStreamReader(started.inputStream, Charsets.UTF_8))
  }

  @Synchronized
  fun close() {
    runCatching { writer?.close() }
    runCatching { reader?.close() }
    runCatching { process?.destroy() }
    writer = null
    reader = null
    process = null
  }
}

private class BloodSession(
  private val gold: Gold,
  private val daemon: BloodDaemonClient,
  private val specDir: File,
) : ConformanceSession, AutoCloseable {
  private var width = gold.parameters.bloodInt("width", 400)
  private var height = gold.parameters.bloodInt("height", 400)
  private val density = gold.parameters.bloodFloat("density", 1f)
  private val animationsEnabled = gold.parameters.bloodBool("animation_enabled", true)

  private var clock = 0.0
  private var wallClock: JsonObject? = null
  private var theme: Int? = null
  private val pendingSteps = mutableListOf<JsonObject>()
  private val requested = mutableListOf<FrameSpec>()

  private val workingDirectory: File = Files.createTempDirectory("rc-conformance-blood").toFile()

  private var batchFrames: Map<String, JsonObject>? = null

  private val rasterFrameIds: Set<String> =
    gold.checks.filter { it.probe == "raster" }.mapTo(mutableSetOf()) { it.at }

  private val valueTargets: Map<String, List<String>> =
    gold.checks
      .mapNotNull { check ->
        val bucket = bloodBucketName(check.key) ?: return@mapNotNull null
        val target = check.target ?: return@mapNotNull null
        bucket to target
      }
      .groupBy({ it.first }, { it.second })
      .mapValues { (_, targets) -> targets.distinct() }

  private class FrameSpec(
    val id: String,
    val width: Int,
    val height: Int,
    val time: Double,
    val wallClock: JsonObject?,
    val theme: Int?,
    val resetDoc: Boolean,
    val captureRaster: Boolean,
    val repaint: Boolean,
    val measure: Boolean,
    val paintFrames: Int,
    val animationsEnabled: Boolean?,
    val newSteps: List<JsonObject>,
  )

  override fun execute(step: Step, onCapture: (String) -> Unit) {
    when (step.kind) {
      "paint" -> {
        step.float("animation_time_seconds")?.let { clock = it.toDouble() }
        val frames = step.int("frames", 1).coerceAtLeast(0)
        val shouldRepaint = frames > 0 && step.bool("repaint", true)
        val shouldMeasure = step.bool("measure", true)
        request(
          step.id,
          repaint = shouldRepaint,
          measure = shouldMeasure,
          paintFrames = if (shouldRepaint) frames else 0,
          animationsEnabled = step.optionalBool("animation_enabled"),
        )
      }
      "resize" -> {
        width = step.int("width", width)
        height = step.int("height", height)
        val frames = step.int("frames", 1).coerceAtLeast(0)
        val shouldRepaint = frames > 0 && step.bool("repaint", true)
        val shouldMeasure = step.bool("measure", true)
        request(
          step.id,
          repaint = shouldRepaint,
          measure = shouldMeasure,
          paintFrames = if (shouldRepaint) frames else 0,
          animationsEnabled = step.optionalBool("animation_enabled"),
        )
      }
      "settle" -> request(step.id, repaint = false, measure = false, paintFrames = 0)
      "advance_time" -> {
        clock += step.int("advance_millis", 0) / BLOOD_MILLIS_PER_SECOND
        request(step.id)
      }
      "time" -> {
        step.float("seconds")?.let { clock = it.toDouble() }
        request(step.id)
      }
      "frame_sequence" -> frameSequence(step, onCapture)
      "clock_snapshot" -> {
        wallClock = step.obj("clock")
        request(step.id, resetDoc = true, paintFrames = 2)
      }
      "theme" -> {
        theme = step.int("theme", -1)
        request(step.id)
      }
      "click",
      "longPress",
      "doubleClick",
      "touch_down",
      "touch_drag",
      "touch_up" -> gesture(step)
      "trigger" -> trigger(step)
      else -> throw UnsupportedStepKind(step.kind)
    }
  }

  private fun Step.optionalBool(key: String): Boolean? =
    (raw[key] as? JsonPrimitive)?.content?.toBooleanStrictOrNull()

  private fun gesture(step: Step) {
    clock += step.int("advance_millis", 0) / BLOOD_MILLIS_PER_SECOND
    val eventTime = clock
    pendingSteps += buildJsonObject {
      put("kind", step.kind)
      step.float("x")?.let { put("x", it) }
      step.float("y")?.let { put("y", it) }
      step.float("dx")?.let { put("dx", it) }
      step.float("dy")?.let { put("dy", it) }
      put("at", eventTime)
    }
    request(step.id, repaint = step.bool("repaint", true))
  }

  private fun trigger(step: Step) {
    val trigger = step.obj("trigger") ?: throw UnsupportedStepKind("trigger(no payload)")
    fun number(key: String): Double? = (trigger[key] as? JsonPrimitive)?.content?.toDoubleOrNull()
    when ((trigger["type"] as? JsonPrimitive)?.content) {
      "resize" -> {
        width = number("width")?.toInt() ?: width
        height = number("height")?.toInt() ?: height
        request(step.id)
      }
      "click" -> {
        pendingSteps += buildJsonObject {
          put("kind", "click")
          number("x")?.let { put("x", it) }
          number("y")?.let { put("y", it) }
          put("at", clock)
        }
        request(step.id)
      }
      else -> throw UnsupportedStepKind("trigger(${trigger["type"]})")
    }
  }

  private fun frameSequence(step: Step, onCapture: (String) -> Unit) {
    val baseMillis = step.float("base_time_millis")?.toLong()
    val captures = step.ints("capture").toSet()
    for (frame in 0..step.int("total_frames", 0)) {
      clock = frame / BLOOD_FRAMES_PER_SECOND
      if (baseMillis != null) {
        val frameWall =
          baseMillis + (frame * BLOOD_MILLIS_PER_SECOND / BLOOD_FRAMES_PER_SECOND).toLong()
        wallClock = buildJsonObject { put("timestamp_millis", frameWall) }
      }
      val id = "frame_$frame"
      request(id)
      if (captures.isEmpty() || frame in captures) onCapture(id)
    }
  }

  private fun request(
    id: String,
    resetDoc: Boolean = false,
    repaint: Boolean = true,
    measure: Boolean = true,
    paintFrames: Int = if (repaint) 1 else 0,
    animationsEnabled: Boolean? = null,
  ) {
    requested +=
      FrameSpec(
        id = id,
        width = width,
        height = height,
        time = clock,
        wallClock = wallClock,
        theme = theme,
        resetDoc = resetDoc,
        captureRaster = id in rasterFrameIds,
        repaint = repaint,
        measure = measure,
        paintFrames = paintFrames,
        animationsEnabled = animationsEnabled,
        newSteps = pendingSteps.toList(),
      )
    pendingSteps.clear()
    batchFrames = null
  }

  override fun observe(check: Check): Observation =
    when (check.key) {
      "raster" -> raster(check.at)
      "tree" ->
        frameEntry(check.at)?.get("tree")?.let(Observation::Value) ?: Observation.NotImplemented
      "float",
      "int",
      "text",
      "color",
      "matrix",
      "float_array",
      "float_array:dynamic",
      "float_array:data" -> scalar(check)
      "particles" -> recordField(check.at, "particles")
      "ops:count" -> recordField(check.at, "ops_count")
      "ops:counts" -> opsCounts(check)
      "ops:present",
      "ops:absent" -> recordField(check.at, "ops_present")
      "draw_log:commands" -> recordField(check.at, "draw_log_commands")
      "ops:component_count" -> recordField(check.at, "component_count")
      "ops:total_glyphs" -> recordField(check.at, "total_glyphs")
      "ops:distinct_ids" -> recordField(check.at, "distinct_ids")
      "trace:handled" ->
        frameEntry(check.at)?.get("input_handled")?.let(Observation::Value)
          ?: Observation.NotImplemented
      "trace:host_actions" -> recordField(check.at, "host_actions")
      "trace:branches" -> recordField(check.at, "branches")
      "records:animation_specs",
      "records:anchor_runs",
      "records:glyph_runs",
      "records:impulses",
      "records:component_bindings",
      "records:components",
      "records:semantics",
      "records:paths",
      "records:tweens",
      "records:uniforms",
      "relation:anchor_runs" ->
        check.channel?.let { recordField(check.at, it) } ?: Observation.NotImplemented
      else -> Observation.NotImplemented
    }

  private fun scalar(check: Check): Observation {
    val target = check.target ?: return Observation.NotImplemented
    val bucketName = bloodBucketName(check.key) ?: return Observation.NotImplemented
    val values =
      frameEntry(check.at)?.get("values") as? JsonObject ?: return Observation.NotImplemented
    val bucket = values[bucketName] as? JsonObject ?: return Observation.NotImplemented
    val value = bucket[target] ?: return Observation.NotImplemented
    return Observation.Value(value)
  }

  private fun recordField(stepId: String, key: String): Observation {
    val records =
      frameEntry(stepId)?.get("records") as? JsonObject ?: return Observation.NotImplemented
    return records[key]?.let(Observation::Value) ?: Observation.NotImplemented
  }

  private fun opsCounts(check: Check): Observation {
    val records =
      frameEntry(check.at)?.get("records") as? JsonObject ?: return Observation.NotImplemented
    val raw = records["ops_counts"] as? JsonObject ?: return Observation.NotImplemented
    val expectedKeys = (check.expect as? JsonObject)?.keys.orEmpty()
    return Observation.Value(
      buildJsonObject {
        raw.forEach { (k, v) -> put(k, v) }
        expectedKeys.forEach { k -> if (k !in raw) put(k, JsonPrimitive(0)) }
      },
    )
  }

  private fun raster(stepId: String): Observation {
    ensureBatch()
    val png = File(workingDirectory, "$stepId.png")
    if (!png.isFile) return Observation.NotImplemented
    val decoded =
      ImageIO.read(ByteArrayInputStream(png.readBytes()))
        ?: error("could not decode Blood PNG for ${gold.name} step $stepId")
    val rgba = decoded.toRgba()
    return Observation.Raster(rgba.width, rgba.height, rgba.rgba)
  }

  private fun frameEntry(stepId: String): JsonObject? = ensureBatch()[stepId]

  private fun ensureBatch(): Map<String, JsonObject> {
    batchFrames?.let {
      return it
    }
    if (requested.isEmpty()) {
      batchFrames = emptyMap()
      return emptyMap()
    }
    val job = buildJsonObject {
      put("document", gold.documentBase64)
      put("output", workingDirectory.absolutePath)
      put("fontPath", corpusFont(specDir).absolutePath)
      put("textMetrics", gold.textMetrics)
      put("density", density)
      put("animationsEnabled", animationsEnabled)
      if (valueTargets.isNotEmpty()) {
        put(
          "values",
          buildJsonObject {
            valueTargets.forEach { (bucket, targets) ->
              put(bucket, buildJsonArray { targets.forEach { add(JsonPrimitive(it)) } })
            }
          },
        )
      }
      put(
        "frames",
        buildJsonArray {
          requested.forEach { frame ->
            add(
              buildJsonObject {
                put("id", frame.id)
                put("width", frame.width)
                put("height", frame.height)
                put("time", frame.time)
                frame.wallClock?.let { put("wall_clock", it) }
                frame.theme?.let { put("theme", it) }
                put("reset_doc", frame.resetDoc)
                put("capture_raster", frame.captureRaster)
                put("repaint", frame.repaint)
                put("measure", frame.measure)
                put("paint_frames", frame.paintFrames)
                frame.animationsEnabled?.let { put("animations_enabled", it) }
                if (frame.newSteps.isNotEmpty()) {
                  put("new_steps", buildJsonArray { frame.newSteps.forEach { add(it) } })
                }
              },
            )
          }
        },
      )
    }
    val response = daemon.execute(job)
    (response["error"] as? JsonPrimitive)?.content?.let { err ->
      System.err.println("blood: ${gold.name} error -- $err")
    }
    val frames =
      response["frames"]
        ?.jsonArray
        .orEmpty()
        .mapNotNull { it as? JsonObject }
        .associateBy { (it["id"] as? JsonPrimitive)?.content ?: "" }
    batchFrames = frames
    return frames
  }

  override fun close() {
    workingDirectory.deleteRecursively()
  }
}

private fun bloodBucketName(probe: String): String? =
  when (probe) {
    "float" -> "floats"
    "int" -> "integers"
    "text" -> "texts"
    "color" -> "colors"
    "matrix" -> "matrices"
    "float_array",
    "float_array:dynamic" -> "float_arrays_dynamic"
    "float_array:data" -> "float_arrays_data"
    else -> null
  }

private fun JsonObject.bloodInt(key: String, default: Int): Int =
  (this[key] as? JsonPrimitive)?.intOrNull ?: default

private fun JsonObject.bloodFloat(key: String, default: Float): Float =
  (this[key] as? JsonPrimitive)?.floatOrNull ?: default

private fun JsonObject.bloodBool(key: String, default: Boolean): Boolean =
  (this[key] as? JsonPrimitive)?.booleanOrNull ?: default
