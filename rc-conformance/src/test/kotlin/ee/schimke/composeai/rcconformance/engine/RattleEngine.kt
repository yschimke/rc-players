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
import java.time.Instant
import java.util.Base64
import javax.imageio.ImageIO
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject

/**
 * Conformance engine for the Rattle Remote Compose player (`rc-player-rattle`).
 *
 * Drives a single persistent `rc-player-rattle --conformance-daemon` subprocess over a compact
 * tab-delimited line protocol on stdin and line-delimited JSON on stdout.
 */
public class RattleEngine(private val playerBinary: File) : ConformanceEngine {
  override val name: String = "rattle"

  override val version: String = "rattle-0.1.0"

  private val daemon = RattleDaemonClient(playerBinary)

  init {
    require(playerBinary.canExecute()) {
      "the Rattle conformance worker binary is not executable at $playerBinary; " +
        "build it with `bash rc-player-rattle/scripts/build.sh`"
    }
  }

  override fun <T> withSession(gold: Gold, block: (ConformanceSession) -> T): T =
    RattleSession(gold, daemon).use { block(it) }

  public companion object {
    public fun defaultBinary(): File {
      System.getProperty("rc.rattlePlayer")?.let(::File)?.takeIf(File::canExecute)?.let {
        return it
      }
      val env = System.getenv("RC_RATTLE_PLAYER")?.let(::File)
      if (env != null && env.canExecute()) return env
      val defaultBuilt = File("/tmp/rattle-build/rc-player-rattle")
      if (defaultBuilt.canExecute()) return defaultBuilt
      return defaultBuilt
    }
  }
}

private const val RATTLE_MILLIS_PER_SECOND = 1000.0
private const val RATTLE_FRAMES_PER_SECOND = 60.0

private class RattleDaemonClient(private val binary: File) {
  private var process: Process? = null
  private var writer: BufferedWriter? = null
  private var reader: BufferedReader? = null

  init {
    Runtime.getRuntime().addShutdownHook(Thread { close() })
  }

  @Synchronized
  fun execute(lines: List<String>): JsonObject {
    ensureStarted()
    val w = writer ?: error("rattle conformance daemon stdin unavailable")
    val r = reader ?: error("rattle conformance daemon stdout unavailable")
    for (line in lines) {
      w.write(line)
      w.newLine()
    }
    w.write("END_JOB")
    w.newLine()
    w.flush()
    val response =
      r.readLine()
        ?: run {
          val exit = process?.waitFor()
          close()
          error("rattle conformance daemon exited unexpectedly (exit=$exit)")
        }
    return Json.parseToJsonElement(response).jsonObject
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
    try {
      writer?.close()
    } catch (_: Throwable) {}
    try {
      reader?.close()
    } catch (_: Throwable) {}
    try {
      process?.destroy()
    } catch (_: Throwable) {}
    writer = null
    reader = null
    process = null
  }
}

private class RattleSession(private val gold: Gold, private val daemon: RattleDaemonClient) :
  ConformanceSession, AutoCloseable {
  private var width = gold.parameters.rattleInt("width", 400)
  private var height = gold.parameters.rattleInt("height", 400)
  private val density = gold.parameters.rattleFloat("density", 1f)
  private val animationsEnabled = gold.parameters.rattleBool("animation_enabled", true)

  private var clock = 0.0
  private var wallClockMillis: Long? =
    (gold.parameters["fixedTimestamp"] as? JsonPrimitive)?.content?.let { ts ->
      try {
        Instant.parse(ts).toEpochMilli()
      } catch (_: Throwable) {
        null
      }
    }
  private var theme: Int? = null
  private val pendingSteps = mutableListOf<PendingStep>()
  private val requested = mutableListOf<FrameSpec>()

  private val workingDirectory: File = Files.createTempDirectory("rc-conformance-rattle").toFile()

  private var batchFrames: Map<String, JsonObject>? = null

  private val rasterFrameIds: Set<String> =
    gold.checks.filter { it.probe == "raster" }.mapTo(mutableSetOf()) { it.at }

  private val valueTargets: Map<String, List<String>> =
    gold.checks
      .mapNotNull { check ->
        val bucket = rattleBucketName(check.key) ?: return@mapNotNull null
        val target = check.target ?: return@mapNotNull null
        bucket to target
      }
      .groupBy({ it.first }, { it.second })
      .mapValues { (_, targets) -> targets.distinct() }

  private class PendingStep(
    val kind: String,
    val x: Float,
    val y: Float,
    val dx: Float,
    val dy: Float,
    val at: Double,
  )

  private class FrameSpec(
    val id: String,
    val width: Int,
    val height: Int,
    val time: Double,
    val wallClockMillis: Long?,
    val theme: Int?,
    val resetDoc: Boolean,
    val captureRaster: Boolean,
    val repaint: Boolean,
    val paintFrames: Int,
    val animationsEnabled: Boolean?,
    val newSteps: List<PendingStep>,
  )

  override fun execute(step: Step, onCapture: (String) -> Unit) {
    when (step.kind) {
      "paint" -> {
        step.float("animation_time_seconds")?.let { clock = it.toDouble() }
        val frames = step.int("frames", 1).coerceAtLeast(0)
        val shouldRepaint = frames > 0 && step.bool("repaint", true)
        request(
          step.id,
          repaint = shouldRepaint,
          paintFrames = if (shouldRepaint) frames else 0,
          animationsEnabled = step.optionalBool("animation_enabled"),
        )
      }
      "resize" -> {
        width = step.int("width", width)
        height = step.int("height", height)
        val frames = step.int("frames", 1).coerceAtLeast(0)
        val shouldRepaint = frames > 0 && step.bool("repaint", true)
        request(
          step.id,
          repaint = shouldRepaint,
          paintFrames = if (shouldRepaint) frames else 0,
          animationsEnabled = step.optionalBool("animation_enabled"),
        )
      }
      "settle" -> request(step.id, repaint = false, paintFrames = 0)
      "advance_time" -> {
        clock += step.int("advance_millis", 0) / RATTLE_MILLIS_PER_SECOND
        request(step.id)
      }
      "time" -> {
        step.float("seconds")?.let { clock = it.toDouble() }
        request(step.id)
      }
      "frame_sequence" -> frameSequence(step, onCapture)
      "clock_snapshot" -> {
        val clk = step.obj("clock") ?: throw UnsupportedStepKind("clock_snapshot(no clock)")
        wallClockMillis = extractWallClockMillis(clk)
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

  private fun extractWallClockMillis(clk: JsonObject): Long {
    fun number(key: String): Double? = (clk[key] as? JsonPrimitive)?.content?.toDoubleOrNull()
    return number("timestamp_millis")?.toLong()
      ?: number("continuous_seconds")?.let { (it * RATTLE_MILLIS_PER_SECOND).toLong() }
      ?: run {
        val hour = number("hour") ?: throw UnsupportedStepKind("clock_snapshot($clk)")
        val seconds = hour * 3_600 + (number("minute") ?: 0.0) * 60 + (number("second") ?: 0.0)
        (seconds * RATTLE_MILLIS_PER_SECOND).toLong()
      }
  }

  private fun Step.optionalBool(key: String): Boolean? =
    (raw[key] as? JsonPrimitive)?.content?.toBooleanStrictOrNull()

  private var lastTouchX = 0f
  private var lastTouchY = 0f

  private fun gesture(step: Step) {
    clock += step.int("advance_millis", 0) / RATTLE_MILLIS_PER_SECOND
    val x = step.float("x") ?: if (step.kind == "touch_up") lastTouchX else 0f
    val y = step.float("y") ?: if (step.kind == "touch_up") lastTouchY else 0f
    if (step.kind == "touch_down" || step.kind == "touch_drag" || step.kind == "touch_up") {
      lastTouchX = x
      lastTouchY = y
    }
    pendingSteps +=
      PendingStep(
        kind = step.kind,
        x = x,
        y = y,
        dx = step.float("dx") ?: 0f,
        dy = step.float("dy") ?: 0f,
        at = clock,
      )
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
        pendingSteps +=
          PendingStep(
            kind = "click",
            x = number("x")?.toFloat() ?: 0f,
            y = number("y")?.toFloat() ?: 0f,
            dx = 0f,
            dy = 0f,
            at = clock,
          )
        request(step.id)
      }
      else -> throw UnsupportedStepKind("trigger(${trigger["type"]})")
    }
  }

  private fun frameSequence(step: Step, onCapture: (String) -> Unit) {
    val baseMillis = step.float("base_time_millis")?.toLong()
    val captures = step.ints("capture").toSet()
    for (frame in 0..step.int("total_frames", 0)) {
      clock = frame / RATTLE_FRAMES_PER_SECOND
      if (baseMillis != null) {
        wallClockMillis =
          baseMillis + (frame * RATTLE_MILLIS_PER_SECOND / RATTLE_FRAMES_PER_SECOND).toLong()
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
    paintFrames: Int = if (repaint) 1 else 0,
    animationsEnabled: Boolean? = null,
  ) {
    requested +=
      FrameSpec(
        id = id,
        width = width,
        height = height,
        time = clock,
        wallClockMillis = wallClockMillis,
        theme = theme,
        resetDoc = resetDoc,
        captureRaster = id in rasterFrameIds,
        repaint = repaint,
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
      "float_array",
      "float_array:dynamic",
      "float_array:data",
      "matrix" -> scalar(check)
      "ops:count" -> recordField(check.at, "ops_count")
      "ops:counts" -> opsCounts(check)
      "ops:present",
      "ops:absent" -> recordField(check.at, "ops_present")
      "ops:component_count" -> recordField(check.at, "component_count")
      "ops:distinct_ids" -> recordField(check.at, "distinct_ids")
      "draw_log:commands" -> recordField(check.at, "draw_log_commands")
      "records:paths" -> recordField(check.at, "paths")
      "records:tweens" -> recordField(check.at, "tweens")
      "records:impulses" -> recordField(check.at, "impulses")
      "records:uniforms" -> recordField(check.at, "uniforms")
      "records:semantics" -> recordField(check.at, "semantics")
      "records:animation_specs" -> recordField(check.at, "animation_specs")
      "records:component_bindings" -> recordField(check.at, "component_bindings")
      "trace:branches" -> recordField(check.at, "branches")
      "trace:handled" -> frameField(check.at, "handled")
      "trace:host_actions" -> frameField(check.at, "host_actions")
      else -> Observation.NotImplemented
    }

  private fun frameField(stepId: String, key: String): Observation =
    frameEntry(stepId)?.get(key)?.let(Observation::Value) ?: Observation.NotImplemented

  private fun scalar(check: Check): Observation {
    val target = check.target ?: return Observation.NotImplemented
    val bucketName = rattleBucketName(check.key) ?: return Observation.NotImplemented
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
        ?: error("could not decode Rattle PNG for ${gold.name} step $stepId")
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
    val docFile = File(workingDirectory, "doc.rc")
    docFile.writeBytes(Base64.getDecoder().decode(gold.documentBase64))

    val lines = mutableListOf<String>()
    lines += "DOC\t${docFile.absolutePath}"
    lines += "OUT\t${workingDirectory.absolutePath}"
    lines += "TEXT_METRICS\t${gold.textMetrics}"
    lines += "DENSITY\t$density"
    lines += "ANIM_ENABLED\t${if (animationsEnabled) 1 else 0}"
    valueTargets.forEach { (bucket, targets) ->
      targets.forEach { t -> lines += "TARGET\t$bucket\t$t" }
    }
    requested.forEach { frame ->
      frame.newSteps.forEach { s ->
        lines += "STEP\t${s.kind}\t${s.x}\t${s.y}\t${s.dx}\t${s.dy}\t${s.at}"
      }
      val wallStr = frame.wallClockMillis?.toString() ?: "none"
      val themeStr = frame.theme?.toString() ?: "none"
      val animStr =
        when (frame.animationsEnabled) {
          true -> "1"
          false -> "0"
          null -> "none"
        }
      lines +=
        "FRAME\t${frame.id}\t${frame.width}\t${frame.height}\t${frame.time}\t$wallStr\t$themeStr\t" +
          "${if (frame.resetDoc) 1 else 0}\t${if (frame.captureRaster) 1 else 0}\t" +
          "${if (frame.repaint) 1 else 0}\t${frame.paintFrames}\t$animStr"
    }

    val response = daemon.execute(lines)
    (response["error"] as? JsonPrimitive)?.content?.let { err ->
      error("rattle: ${gold.name} error -- $err")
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

private fun rattleBucketName(probe: String): String? =
  when (probe) {
    "float" -> "floats"
    "int" -> "integers"
    "text" -> "texts"
    "color" -> "colors"
    "float_array",
    "float_array:dynamic" -> "float_arrays"
    "float_array:data" -> "float_arrays_data"
    "matrix" -> "matrices"
    else -> null
  }

private fun JsonObject.rattleInt(key: String, default: Int): Int =
  (this[key] as? JsonPrimitive)?.intOrNull ?: default

private fun JsonObject.rattleFloat(key: String, default: Float): Float =
  (this[key] as? JsonPrimitive)?.floatOrNull ?: default

private fun JsonObject.rattleBool(key: String, default: Boolean): Boolean =
  (this[key] as? JsonPrimitive)?.booleanOrNull ?: default
