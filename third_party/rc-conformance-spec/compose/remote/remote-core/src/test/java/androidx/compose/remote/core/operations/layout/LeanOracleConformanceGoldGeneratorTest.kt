/*
 * Copyright 2026 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package androidx.compose.remote.core.operations.layout

import androidx.compose.remote.core.CompanionOperation
import androidx.compose.remote.core.CoreDocument
import androidx.compose.remote.core.Limits
import androidx.compose.remote.core.Operation
import androidx.compose.remote.core.Operations
import androidx.compose.remote.core.PaintContext
import androidx.compose.remote.core.RcPlatformServices
import androidx.compose.remote.core.RcProfiles
import androidx.compose.remote.core.RemoteClock
import androidx.compose.remote.core.RemoteComposeBuffer
import androidx.compose.remote.core.RemoteContext
import androidx.compose.remote.core.VariableSupport
import androidx.compose.remote.core.WireBuffer
import androidx.compose.remote.core.operations.ComponentValue
import androidx.compose.remote.core.operations.DrawContent
import androidx.compose.remote.core.operations.FloatConstant
import androidx.compose.remote.core.operations.FloatExpression
import androidx.compose.remote.core.operations.FloatFunctionDefine
import androidx.compose.remote.core.operations.Header
import androidx.compose.remote.core.operations.NamedVariable
import androidx.compose.remote.core.operations.RootContentBehavior
import androidx.compose.remote.core.operations.ShaderData
import androidx.compose.remote.core.operations.TextData
import androidx.compose.remote.core.operations.Theme
import androidx.compose.remote.core.operations.Utils
import androidx.compose.remote.core.operations.layout.animation.AnimationSpec
import androidx.compose.remote.core.operations.layout.managers.BoxLayout
import androidx.compose.remote.core.operations.layout.managers.CollapsibleColumnLayout
import androidx.compose.remote.core.operations.layout.managers.CollapsiblePriority
import androidx.compose.remote.core.operations.layout.managers.CollapsibleRowLayout
import androidx.compose.remote.core.operations.layout.managers.ColumnLayout
import androidx.compose.remote.core.operations.layout.managers.FitBoxLayout
import androidx.compose.remote.core.operations.layout.managers.FlowLayout
import androidx.compose.remote.core.operations.layout.managers.LayoutManager
import androidx.compose.remote.core.operations.layout.managers.RowLayout
import androidx.compose.remote.core.operations.layout.managers.StateLayout
import androidx.compose.remote.core.operations.layout.managers.TextLayout
import androidx.compose.remote.core.operations.layout.managers.policies.CompositionalMeasurePolicy
import androidx.compose.remote.core.operations.layout.modifiers.AlignByModifierOperation
import androidx.compose.remote.core.operations.layout.modifiers.BackgroundModifierOperation
import androidx.compose.remote.core.operations.layout.modifiers.CollapsiblePriorityModifierOperation
import androidx.compose.remote.core.operations.layout.modifiers.ComponentVisibilityOperation
import androidx.compose.remote.core.operations.layout.modifiers.DimensionConstraintsModifierOperation
import androidx.compose.remote.core.operations.layout.modifiers.DimensionModifierOperation
import androidx.compose.remote.core.operations.layout.modifiers.HeightInModifierOperation
import androidx.compose.remote.core.operations.layout.modifiers.HeightModifierOperation
import androidx.compose.remote.core.operations.layout.modifiers.OffsetModifierOperation
import androidx.compose.remote.core.operations.layout.modifiers.PaddingModifierOperation
import androidx.compose.remote.core.operations.layout.modifiers.ScrollModifierOperation
import androidx.compose.remote.core.operations.layout.modifiers.ValueFloatChangeActionOperation
import androidx.compose.remote.core.operations.layout.modifiers.ValueIntegerChangeActionOperation
import androidx.compose.remote.core.operations.layout.modifiers.WidthInModifierOperation
import androidx.compose.remote.core.operations.layout.modifiers.WidthModifierOperation
import androidx.compose.remote.core.operations.layout.modifiers.ZIndexModifierOperation
import androidx.compose.remote.core.operations.paint.PaintBundle
import androidx.compose.remote.core.operations.paint.PaintChangeAdapter
import androidx.compose.remote.core.operations.paint.PaintChanges
import androidx.compose.remote.core.operations.utilities.ArrayAccess
import androidx.compose.remote.core.operations.utilities.DataMap
import androidx.compose.remote.core.operations.utilities.easing.GeneralEasing
import androidx.compose.remote.core.types.IntegerConstant
import com.google.common.truth.Truth.assertWithMessage
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.TreeSet
import kotlin.math.roundToLong
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.JUnit4

/**
 * Generates and verifies batched RemoteCompose Conformance Format v2 (`.gold.json`) files covering
 * all 2,100 Lean 4 compositional layout oracle vectors from `lean_compositional_oracles.txt`.
 *
 * Every generated gold file:
 * - Compiles pure standard RemoteCompose binary wire opcodes (`Header.FEATURE_MEASURE_VERSION = 5`)
 *   into `document_base64`.
 * - Uses strictly `format_version: 2`, `profile: "core"`, descending negative component IDs in
 *   preorder creation order, and standard core timeline steps (`paint`, `click`, `advance_time`)
 *   and probes (`tree`, `float`, `int`).
 * - Is decoded from `document_base64` alone and verified both through a player-agnostic v2
 *   conformance runner AND directly against every single Lean exact-rational oracle expectation
 *   (including internal channels recorded in `unasserted`, such as per-decorator `drawRect`
 *   coordinates and `FADE_IN`/`FADE_OUT` intermediate `presentedAlpha`).
 *
 * Set `UPDATE_LEAN_ORACLE_GOLDS=true` (or `-DupdateLeanOracleGolds=true`) to write/update the
 * `.gold.json` files under `specification/conformance/gold/lean_oracles/`. On normal test runs,
 * every on-disk gold file is replayed and checked against the generated expectations without
 * modifying tracked files.
 */
@RunWith(JUnit4::class)
class LeanOracleConformanceGoldGeneratorTest {

    private data class OracleCase(val name: String, val spec: String, val expected: String)

    private data class UnassertedEntry(val key: String, val reason: String)

    private data class GoldBundle(
        val name: String,
        val description: String,
        val vectorCount: Int,
        val goldJson: JSONObject,
    )

    // -----------------------------------------------------------------------------------------
    // Headless v2 Conformance Runner (decodes document_base64 only, matching CONFORMANCE_FORMAT.md)
    // -----------------------------------------------------------------------------------------

    private class HarnessClock : RemoteClock {
        var context: RemoteContext? = null

        override fun millis(): Long = context?.currentTime ?: 0L

        override fun nanoTime(): Long = millis() * 1_000_000L

        override fun getZoneId(): String = "UTC"

        override fun snapshot(millis: Long?): RemoteClock.TimeSnapshot =
            RemoteClock.SYSTEM.snapshot(millis)
    }

    private class RecordingPaintContext(ctx: RemoteContext) : PaintContext(ctx) {
        var tx = 0f
        var ty = 0f
        private val txStack = ArrayList<Float>()
        private val tyStack = ArrayList<Float>()
        var saveDepth = 0
        var savePaintDepth = 0
        var saveLayerCalls = 0
        val recordedRects = ArrayList<FloatArray>()
        val recordedRectTags = ArrayList<Int>()
        var recordDraws = false

        private var currentTextSize = 16f
        private var currentColor = 0
        private val textSizeStack = ArrayList<Float>()
        private val colorStack = ArrayList<Int>()
        private val paintChanges: PaintChanges =
            object : PaintChangeAdapter() {
                override fun setTextSize(size: Float) {
                    currentTextSize = size
                }

                override fun setColor(color: Int) {
                    currentColor = color
                }
            }

        fun resetRecording() {
            tx = 0f
            ty = 0f
            txStack.clear()
            tyStack.clear()
            saveDepth = 0
            savePaintDepth = 0
            saveLayerCalls = 0
            recordedRects.clear()
            recordedRectTags.clear()
        }

        override fun save() {
            saveDepth++
            txStack.add(tx)
            tyStack.add(ty)
        }

        override fun restore() {
            saveDepth--
            if (txStack.isNotEmpty()) {
                tx = txStack.removeAt(txStack.size - 1)
                ty = tyStack.removeAt(tyStack.size - 1)
            }
        }

        override fun saveLayer(x: Float, y: Float, width: Float, height: Float) {
            saveLayerCalls++
            save()
        }

        override fun translate(translateX: Float, translateY: Float) {
            tx += translateX
            ty += translateY
        }

        override fun drawRect(left: Float, top: Float, right: Float, bottom: Float) {
            if (recordDraws) {
                recordedRects.add(floatArrayOf(tx + left, ty + top, right - left, bottom - top))
                val red = (currentColor ushr 16) and 0xFF
                recordedRectTags.add(Math.round(red * 10f / 255f))
            }
        }

        override fun savePaint() {
            savePaintDepth++
            textSizeStack.add(currentTextSize)
            colorStack.add(currentColor)
        }

        override fun restorePaint() {
            savePaintDepth--
            if (textSizeStack.isNotEmpty()) {
                currentTextSize = textSizeStack.removeAt(textSizeStack.size - 1)
            }
            if (colorStack.isNotEmpty()) {
                currentColor = colorStack.removeAt(colorStack.size - 1)
            }
        }

        override fun replacePaint(paintBundle: PaintBundle) {
            paintBundle.applyPaintChange(this, paintChanges)
        }

        override fun applyPaint(paintData: PaintBundle) {
            paintData.applyPaintChange(this, paintChanges)
        }

        override fun getText(id: Int): String? = mContext?.getText(id) ?: ""

        override fun getTextBounds(
            textId: Int,
            start: Int,
            end: Int,
            flags: Int,
            bounds: FloatArray,
        ) {
            val str = getText(textId)
            if (str.isNullOrEmpty()) {
                bounds[0] = 0f
                bounds[1] = 0f
                bounds[2] = 0f
                bounds[3] = 0f
                return
            }
            val s = start.coerceAtLeast(0)
            val e = if (end < 0 || end > str.length) str.length else end
            val count = (e - s).coerceAtLeast(0)
            val fontSize = if (currentTextSize > 0f) currentTextSize else 16f
            bounds[0] = 0f
            bounds[1] = -0.8f * fontSize
            bounds[2] = count * fontSize
            bounds[3] = 0.2f * fontSize
        }

        override fun layoutComplexText(
            textId: Int,
            start: Int,
            end: Int,
            alignment: Int,
            overflow: Int,
            maxLines: Int,
            maxWidth: Float,
            maxHeight: Float,
            letterSpacing: Float,
            lineHeightAdd: Float,
            lineHeightMultiplier: Float,
            lineBreakStrategy: Int,
            hyphenationFrequency: Int,
            justificationMode: Int,
            useUnderline: Boolean,
            strikethrough: Boolean,
            flags: Int,
        ): RcPlatformServices.ComputedTextLayout? = null

        override fun drawBitmap(
            imageId: Int,
            srcLeft: Int,
            srcTop: Int,
            srcRight: Int,
            srcBottom: Int,
            dstLeft: Int,
            dstTop: Int,
            dstRight: Int,
            dstBottom: Int,
            cdId: Int,
        ) {}

        override fun scale(scaleX: Float, scaleY: Float) {}

        override fun drawArc(
            left: Float,
            top: Float,
            right: Float,
            bottom: Float,
            startAngle: Float,
            sweepAngle: Float,
        ) {}

        override fun drawSector(
            left: Float,
            top: Float,
            right: Float,
            bottom: Float,
            startAngle: Float,
            sweepAngle: Float,
        ) {}

        override fun drawBitmap(id: Int, left: Float, top: Float, right: Float, bottom: Float) {}

        override fun drawCircle(centerX: Float, centerY: Float, radius: Float) {}

        override fun drawLine(x1: Float, y1: Float, x2: Float, y2: Float) {}

        override fun drawOval(left: Float, top: Float, right: Float, bottom: Float) {}

        override fun drawPath(id: Int, start: Float, end: Float) {}

        override fun drawRoundRect(
            left: Float,
            top: Float,
            right: Float,
            bottom: Float,
            radiusX: Float,
            radiusY: Float,
        ) {}

        override fun drawTextOnPath(textId: Int, pathId: Int, hOffset: Float, vOffset: Float) {}

        override fun drawTextRun(
            textID: Int,
            start: Int,
            end: Int,
            contextStart: Int,
            contextEnd: Int,
            x: Float,
            y: Float,
            rtl: Boolean,
        ) {}

        override fun drawComplexText(layout: RcPlatformServices.ComputedTextLayout?) {}

        override fun drawTweenPath(
            path1Id: Int,
            path2Id: Int,
            tween: Float,
            start: Float,
            stop: Float,
        ) {}

        override fun tweenPath(out: Int, path1: Int, path2: Int, tween: Float) {}

        override fun combinePath(out: Int, path1: Int, path2: Int, operation: Byte) {}

        override fun matrixScale(scaleX: Float, scaleY: Float, centerX: Float, centerY: Float) {}

        override fun matrixTranslate(translateX: Float, translateY: Float) {}

        override fun matrixSkew(skewX: Float, skewY: Float) {}

        override fun matrixRotate(rotate: Float, pivotX: Float, pivotY: Float) {}

        override fun matrixSave() {}

        override fun matrixRestore() {}

        override fun clipRect(left: Float, top: Float, right: Float, bottom: Float) {}

        override fun clipPath(pathId: Int, regionOp: Int) {}

        override fun roundedClipRect(
            left: Float,
            top: Float,
            right: Float,
            bottom: Float,
            radiusX: Float,
            radiusY: Float,
        ) {}

        override fun reset() {}

        override fun startGraphicsLayer(w: Int, h: Int) {}

        override fun setGraphicsLayer(attributes: HashMap<Int, Any>) {}

        override fun endGraphicsLayer() {}

        override fun matrixFromPath(pathId: Int, fraction: Float, vOffset: Float, flags: Int) {}

        override fun drawToBitmap(bitmapId: Int, mode: Int, color: Int) {}
    }

    private class V2HeadlessContext : RemoteContext() {
        val nameToId = HashMap<String, Int>()
        val textMap = HashMap<Int, String>()
        val recPaintContext: RecordingPaintContext = RecordingPaintContext(this)

        init {
            mPaintContext = recPaintContext
        }

        override fun loadPathData(instanceId: Int, winding: Int, floatPath: FloatArray) {}

        override fun getPathData(instanceId: Int): FloatArray? = null

        override fun loadVariableName(varName: String, varId: Int, varType: Int) {
            nameToId[varName] = varId
        }

        override fun loadColor(id: Int, color: Int) {
            mRemoteComposeState.updateColor(id, color)
        }

        override fun setNamedColorOverride(colorName: String, color: Int) {}

        override fun setNamedStringOverride(stringName: String, value: String) {}

        override fun clearNamedStringOverride(stringName: String) {}

        override fun setNamedBooleanOverride(booleanName: String, value: Boolean) {}

        override fun clearNamedBooleanOverride(booleanName: String) {}

        override fun setNamedIntegerOverride(integerName: String, value: Int) {}

        override fun clearNamedIntegerOverride(integerName: String) {}

        override fun setNamedFloatOverride(floatName: String, value: Float) {}

        override fun clearNamedFloatOverride(floatName: String) {}

        override fun setNamedLong(name: String, value: Long) {}

        override fun setNamedDataOverride(dataName: String, value: Any) {}

        override fun clearNamedDataOverride(dataName: String) {}

        override fun addCollection(id: Int, collection: ArrayAccess) {
            mRemoteComposeState.addCollection(id, collection)
        }

        override fun putDataMap(id: Int, map: DataMap) {
            mRemoteComposeState.putDataMap(id, map)
        }

        override fun getDataMap(id: Int): DataMap? = mRemoteComposeState.getDataMap(id)

        override fun runAction(id: Int, metadata: String) {}

        override fun runNamedAction(id: Int, value: Any?) {}

        override fun putObject(id: Int, value: Any) {
            mRemoteComposeState.updateObject(id, value)
        }

        override fun getObject(id: Int): Any? = mRemoteComposeState.getObject(id)

        override fun hapticEffect(type: Int) {}

        override fun loadBitmap(
            imageId: Int,
            encoding: Short,
            type: Short,
            width: Int,
            height: Int,
            bitmap: ByteArray,
        ) {}

        override fun loadText(id: Int, text: String) {
            textMap[id] = text
            mRemoteComposeState.updateData(id, text)
        }

        override fun getText(id: Int): String? = textMap[id]

        override fun setAnimationTime(time: Float) {
            super.setAnimationTime(time)
            loadFloat(ID_ANIMATION_TIME, time)
            loadFloat(ID_CONTINUOUS_SEC, time)
        }

        override fun loadFloat(id: Int, value: Float) {
            mRemoteComposeState.updateFloat(id, value)
            val listeners = mRemoteComposeState.getListeners(id)
            if (listeners != null) {
                for (vs in listeners) {
                    vs.updateVariables(this)
                    if (vs is FloatExpression) {
                        vs.apply(this)
                    }
                }
            }
        }

        override fun overrideFloat(id: Int, value: Float) {
            mRemoteComposeState.overrideFloat(id, value)
        }

        override fun loadInteger(id: Int, value: Int) {
            mRemoteComposeState.updateInteger(id, value)
        }

        override fun overrideInteger(id: Int, value: Int) {
            mRemoteComposeState.overrideInteger(id, value)
        }

        override fun overrideText(id: Int, valueId: Int) {
            val s = textMap[valueId]
            if (s != null) {
                textMap[id] = s
                mRemoteComposeState.updateData(id, s)
            }
        }

        override fun loadAnimatedFloat(id: Int, animatedFloat: FloatExpression) {
            mRemoteComposeState.cacheData(id, animatedFloat)
        }

        override fun loadShader(id: Int, value: ShaderData) {}

        override fun getFloat(id: Int): Float = mRemoteComposeState.getFloat(id)

        override fun getInteger(id: Int): Int = mRemoteComposeState.getInteger(id)

        override fun getLong(id: Int): Long = 0L

        override fun getColor(id: Int): Int = mRemoteComposeState.getColor(id)

        override fun listensTo(id: Int, variableSupport: VariableSupport) {
            mRemoteComposeState.listenToVar(id, variableSupport)
        }

        override fun getListeners(id: Int): ArrayList<VariableSupport>? =
            mRemoteComposeState.getListeners(id)

        override fun updateOps(): Int = mRemoteComposeState.getOpsToUpdate(this, currentTime)

        override fun getShader(id: Int): ShaderData? = null

        override fun addClickArea(
            id: Int,
            contentDescription: Int,
            left: Float,
            top: Float,
            right: Float,
            bottom: Float,
            metadataId: Int,
        ) {}
    }

    private class LoadedDoc(
        val doc: CoreDocument,
        val ctx: V2HeadlessContext,
        val clock: HarnessClock,
        val width: Int,
        val height: Int,
        val density: Float,
    )

    private fun decodeDocument(
        bytes: ByteArray,
        width: Int,
        height: Int,
        density: Float = 1f,
    ): LoadedDoc {
        val buffer = RemoteComposeBuffer.fromInputStream(ByteArrayInputStream(bytes))
        val fullMap: Operations.UniqueIntMap<CompanionOperation>? =
            Operations.getOperations(
                CoreDocument.DOCUMENT_API_LEVEL,
                RcProfiles.PROFILE_ANDROIDX or
                    RcProfiles.PROFILE_EXPERIMENTAL or
                    RcProfiles.PROFILE_DEPRECATED,
            )
        if (fullMap != null) {
            buffer.setVersion(
                CoreDocument.DOCUMENT_API_LEVEL,
                RcProfiles.PROFILE_ANDROIDX or
                    RcProfiles.PROFILE_EXPERIMENTAL or
                    RcProfiles.PROFILE_DEPRECATED,
                fullMap,
            )
        }
        val clock = HarnessClock()
        val doc = CoreDocument(clock)
        doc.initFromBuffer(buffer)

        assertWithMessage("Document op count must stay below MAX_OP_COUNT")
            .that(doc.numberOfOps)
            .isLessThan(Limits.MAX_OP_COUNT)

        val ctx = V2HeadlessContext()
        clock.context = ctx
        ctx.currentTime = WARM_UP_START_MILLIS
        ctx.mWidth = width.toFloat()
        ctx.mHeight = height.toFloat()
        ctx.setDensity(density)
        doc.initializeContext(ctx)
        ctx.setClock(clock)
        ctx.loadFloat(5, width.toFloat())
        ctx.loadFloat(6, height.toFloat())
        ctx.loadFloat(RemoteContext.ID_DENSITY, density)
        doc.applyDataOperations(ctx)
        return LoadedDoc(doc, ctx, clock, width, height, density)
    }

    private fun executeTimelineStep(
        loaded: LoadedDoc,
        step: JSONObject,
        onStepExecuted: ((String, LoadedDoc) -> Unit)? = null,
    ) {
        val doc = loaded.doc
        val ctx = loaded.ctx
        val kind = step.getString("kind")
        val id = step.getString("id")
        when (kind) {
            "paint" -> {
                val frames = step.optInt("frames", 2)
                if (step.has("animation_enabled")) {
                    ctx.isAnimationEnabled = step.getBoolean("animation_enabled")
                }
                val measure = step.optBoolean("measure", true)
                for (f in 0 until frames) {
                    ctx.setAnimationTime(f / 60.0f)
                    if (measure) {
                        doc.measure(ctx, 0f, ctx.mWidth, 0f, ctx.mHeight)
                    }
                    doc.paint(ctx, Theme.UNSPECIFIED)
                }
                if (step.has("animation_time_seconds")) {
                    val secs = step.getDouble("animation_time_seconds")
                    ctx.currentTime = (secs * 1000.0).roundToLong()
                    ctx.setAnimationTime(secs.toFloat())
                }
            }
            "resize" -> {
                if (step.has("animation_enabled")) {
                    ctx.isAnimationEnabled = step.getBoolean("animation_enabled")
                }
                val sw = step.getInt("width")
                val sh = step.getInt("height")
                val frames = step.optInt("frames", 2)
                ctx.mWidth = sw.toFloat()
                ctx.mHeight = sh.toFloat()
                ctx.loadFloat(5, sw.toFloat())
                ctx.loadFloat(6, sh.toFloat())
                for (f in 0 until frames) {
                    ctx.setAnimationTime(f / 60.0f)
                    doc.measure(ctx, 0f, sw.toFloat(), 0f, sh.toFloat())
                    doc.paint(ctx, Theme.UNSPECIFIED)
                }
            }
            "click" -> {
                val x = step.getDouble("x").toFloat()
                val y = step.getDouble("y").toFloat()
                val repaint = step.optBoolean("repaint", true)
                doc.onClick(ctx, x, y)
                if (repaint) {
                    doc.paint(ctx, Theme.UNSPECIFIED)
                    doc.measure(ctx, 0f, ctx.mWidth, 0f, ctx.mHeight)
                    doc.paint(ctx, Theme.UNSPECIFIED)
                }
            }
            "advance_time" -> {
                val dt = step.getLong("advance_millis")
                ctx.currentTime += dt
                ctx.setAnimationTime(ctx.currentTime / 1000f)
                doc.paint(ctx, Theme.UNSPECIFIED)
                doc.measure(ctx, 0f, ctx.mWidth, 0f, ctx.mHeight)
                doc.paint(ctx, Theme.UNSPECIFIED)
            }
            else -> error("Unsupported v2 timeline step kind: $kind")
        }
        onStepExecuted?.invoke(id, loaded)
    }

    /**
     * Replays a v2 `.gold.json` document from `document_base64` alone, evaluating every declared
     * check at its bound timeline step and asserting zero diffs and zero unexecuted steps.
     */
    private fun replayAndVerifyV2Gold(gold: JSONObject) {
        val name = gold.getString("name")
        assertWithMessage("$name format_version").that(gold.getInt("format_version")).isEqualTo(2)
        val params = gold.getJSONObject("parameters")
        val width = params.getInt("width")
        val height = params.getInt("height")
        val density = params.optDouble("density", 1.0).toFloat()
        val defaultTol = params.optDouble("tolerance", 0.01)

        val bytes = Base64.getDecoder().decode(gold.getString("document_base64"))
        val loaded = decodeDocument(bytes, width, height, density)

        val timeline = gold.getJSONArray("timeline")
        val checks = gold.getJSONArray("checks")
        val checksByStep = HashMap<String, MutableList<JSONObject>>()
        for (i in 0 until checks.length()) {
            val c = checks.getJSONObject(i)
            checksByStep.computeIfAbsent(c.getString("at")) { ArrayList() }.add(c)
        }
        val ranSteps = HashSet<String>()

        for (i in 0 until timeline.length()) {
            val step = timeline.getJSONObject(i)
            val stepId = step.getString("id")
            executeTimelineStep(loaded, step)
            ranSteps.add(stepId)

            val stepChecks = checksByStep[stepId] ?: continue
            val isSettled = step.getString("kind") == "paint" || step.getString("kind") == "resize"
            for (c in stepChecks) {
                val probe = c.getString("probe")
                val tol = if (c.has("tolerance")) c.getDouble("tolerance") else defaultTol
                when (probe) {
                    "tree" -> {
                        val expectedTree = c.getJSONArray("expect")
                        val actualTree =
                            extractTree(
                                loaded.doc,
                                if (isSettled) hostRootSize(loaded.doc, loaded.ctx) else null,
                            )
                        assertWithMessage("$name@$stepId tree node count")
                            .that(actualTree.length())
                            .isEqualTo(expectedTree.length())
                        for (ni in 0 until expectedTree.length()) {
                            val exp = expectedTree.getJSONObject(ni)
                            val act = actualTree.getJSONObject(ni)
                            val nodeCtx = "$name@$stepId node#${exp.getInt("id")}"
                            assertWithMessage("$nodeCtx id")
                                .that(act.getInt("id"))
                                .isEqualTo(exp.getInt("id"))
                            assertWithMessage("$nodeCtx kind")
                                .that(act.getString("kind"))
                                .isEqualTo(exp.getString("kind"))
                            assertWithMessage("$nodeCtx depth")
                                .that(act.getInt("depth"))
                                .isEqualTo(exp.getInt("depth"))
                            assertWithMessage("$nodeCtx isGone")
                                .that(act.getBoolean("isGone"))
                                .isEqualTo(exp.getBoolean("isGone"))
                            assertWithMessage("$nodeCtx visibility")
                                .that(act.getString("visibility"))
                                .isEqualTo(exp.getString("visibility"))
                            if (!exp.getBoolean("isGone")) {
                                assertWithMessage("$nodeCtx x")
                                    .that(act.getDouble("x"))
                                    .isWithin(tol)
                                    .of(exp.getDouble("x"))
                                assertWithMessage("$nodeCtx y")
                                    .that(act.getDouble("y"))
                                    .isWithin(tol)
                                    .of(exp.getDouble("y"))
                                assertWithMessage("$nodeCtx width")
                                    .that(act.getDouble("width"))
                                    .isWithin(tol)
                                    .of(exp.getDouble("width"))
                                assertWithMessage("$nodeCtx height")
                                    .that(act.getDouble("height"))
                                    .isWithin(tol)
                                    .of(exp.getDouble("height"))
                            }
                        }
                    }
                    "float" -> {
                        val target = c.get("target")
                        val varId =
                            when (target) {
                                is Number -> target.toInt()
                                is String ->
                                    loaded.ctx.nameToId[target]
                                        ?: error("Unknown named float '$target' in $name")
                                else -> error("Invalid float target: $target")
                            }
                        val actual = loaded.ctx.getFloat(varId).toDouble()
                        assertWithMessage("$name@$stepId float[$target]")
                            .that(actual)
                            .isWithin(tol)
                            .of(c.getDouble("expect"))
                    }
                    "int" -> {
                        val target = c.get("target")
                        val varId =
                            when (target) {
                                is Number -> target.toInt()
                                is String ->
                                    loaded.ctx.nameToId[target]
                                        ?: error("Unknown named int '$target' in $name")
                                else -> error("Invalid int target: $target")
                            }
                        val actual = loaded.ctx.getInteger(varId)
                        assertWithMessage("$name@$stepId int[$target]")
                            .that(actual)
                            .isEqualTo(c.getInt("expect"))
                    }
                    else -> error("Unsupported probe '$probe' in $name")
                }
            }
        }
        for (stepId in checksByStep.keys) {
            assertWithMessage("$name check step '$stepId' was never executed (STEP_NOT_RUN)")
                .that(ranSteps.contains(stepId))
                .isTrue()
        }
    }

    // -----------------------------------------------------------------------------------------
    // Wire Builder & Tree Extraction Helpers
    // -----------------------------------------------------------------------------------------

    private class DocBuilder(
        val width: Int,
        val height: Int,
        val density: Float = 1f,
        val densityBehavior: Int = CoreDocument.DENSITY_BEHAVIOR_PIXELS,
    ) {
        val buffer = RemoteComposeBuffer()
        val wb: WireBuffer = buffer.buffer
        private var nextCompId = -2
        private var nextVarId = 100
        private val deferredComponentValues = ArrayList<Triple<Int, Int, Int>>()

        init {
            val tags =
                shortArrayOf(
                    Header.DOC_WIDTH,
                    Header.DOC_HEIGHT,
                    Header.DOC_PROFILES,
                    Header.DOC_DENSITY_BEHAVIOR,
                    Header.FEATURE_MEASURE_VERSION,
                )
            val values =
                arrayOf<Any>(
                    width,
                    height,
                    RcProfiles.PROFILE_ANDROIDX or RcProfiles.PROFILE_EXPERIMENTAL,
                    densityBehavior,
                    LayoutManager.COMPOSITIONAL_MEASURE,
                )
            buffer.addHeader(tags, values)
        }

        fun allocCompId(): Int = nextCompId--

        fun allocVarId(): Int {
            val id = nextVarId++
            check(id < Limits.MAX_STATE_DATA) { "Exceeded MAX_STATE_DATA ($id)" }
            return id
        }

        fun namedFloat(name: String, initialValue: Float? = null): Int {
            val id = allocVarId()
            NamedVariable.apply(wb, id, NamedVariable.FLOAT_TYPE, name)
            if (initialValue != null) {
                FloatConstant.apply(wb, id, initialValue)
            }
            return id
        }

        fun floatVar(initialValue: Float): Int {
            val id = allocVarId()
            FloatConstant.apply(wb, id, initialValue)
            return id
        }

        fun namedInt(name: String, initialValue: Int): Int {
            val id = allocVarId()
            NamedVariable.apply(wb, id, NamedVariable.INT_TYPE, name)
            IntegerConstant.apply(wb, id, initialValue)
            return id
        }

        fun intVar(initialValue: Int): Int {
            val id = allocVarId()
            IntegerConstant.apply(wb, id, initialValue)
            return id
        }

        fun textData(text: String): Int {
            val id = allocVarId()
            TextData.apply(wb, id, text)
            return id
        }

        fun customVisFn(progVarName: String): Pair<Int, Int> {
            val fnId = allocVarId()
            val progId = namedFloat(progVarName, -1f)
            val a1 = allocVarId()
            val a2 = allocVarId()
            val a3 = allocVarId()
            val a4 = allocVarId()
            FloatFunctionDefine.apply(wb, fnId, intArrayOf(progId, a1, a2, a3, a4))
            DrawContent.apply(wb)
            ContainerEnd.apply(wb)
            return fnId to progId
        }

        fun addComponentValue(type: Int, compId: Int, varId: Int) {
            deferredComponentValues.add(Triple(type, compId, varId))
        }

        inline fun rootBox(
            hPos: Int = BoxLayout.START,
            vPos: Int = BoxLayout.TOP,
            block: () -> Unit,
        ) {
            RootLayoutComponent.apply(wb, allocCompId())
            BoxLayout.apply(wb, allocCompId(), -1, hPos, vPos)
            WidthModifierOperation.apply(
                wb,
                DimensionModifierOperation.Type.EXACT.ordinal,
                if (densityBehavior == CoreDocument.DENSITY_BEHAVIOR_DP) width / density
                else width.toFloat(),
            )
            HeightModifierOperation.apply(
                wb,
                DimensionModifierOperation.Type.EXACT.ordinal,
                if (densityBehavior == CoreDocument.DENSITY_BEHAVIOR_DP) height / density
                else height.toFloat(),
            )
            LayoutComponentContent.apply(wb, allocCompId())
            block()
            ContainerEnd.apply(wb) // rootBox content
            ContainerEnd.apply(wb) // rootBox
            ContainerEnd.apply(wb) // root
            for ((type, compId, varId) in deferredComponentValues) {
                ComponentValue.apply(wb, type, compId, varId)
            }
        }

        fun writeAnimDisabled() {
            AnimationSpec.apply(
                wb,
                0,
                0f,
                GeneralEasing.CUBIC_LINEAR,
                0f,
                GeneralEasing.CUBIC_LINEAR,
                AnimationSpec.packAnimation(
                    AnimationSpec.ANIMATION.FADE_IN,
                    AnimationSpec.SEQUENCE.CONCURRENT,
                ),
                AnimationSpec.packAnimation(
                    AnimationSpec.ANIMATION.FADE_OUT,
                    AnimationSpec.SEQUENCE.CONCURRENT,
                ),
            )
        }

        fun writeAnimSpec(
            animId: Int = 1,
            motDur: Float,
            motEasing: Int = GeneralEasing.CUBIC_LINEAR,
            visDur: Float = motDur,
            visEasing: Int = GeneralEasing.CUBIC_LINEAR,
            enterAnim: AnimationSpec.ANIMATION = AnimationSpec.ANIMATION.FADE_IN,
            exitAnim: AnimationSpec.ANIMATION = AnimationSpec.ANIMATION.FADE_OUT,
            enterSeq: AnimationSpec.SEQUENCE = AnimationSpec.SEQUENCE.CONCURRENT,
            exitSeq: AnimationSpec.SEQUENCE = AnimationSpec.SEQUENCE.CONCURRENT,
            enterFnId: Int = -1,
            exitFnId: Int = -1,
        ) {
            AnimationSpec.apply(
                wb,
                animId,
                motDur,
                motEasing,
                visDur,
                visEasing,
                AnimationSpec.packAnimation(enterAnim, enterSeq),
                AnimationSpec.packAnimation(exitAnim, exitSeq),
                enterFnId,
                exitFnId,
            )
        }

        fun writeClickTriggerBox(
            x: Float,
            y: Float,
            size: Float = 8f,
            actions: () -> Unit,
        ) {
            BoxLayout.apply(wb, allocCompId(), -1, BoxLayout.START, BoxLayout.TOP)
            writeAnimDisabled()
            if (x > 0f || y > 0f) {
                PaddingModifierOperation.apply(wb, x, y, 0f, 0f)
            }
            WidthModifierOperation.apply(wb, DimensionModifierOperation.Type.EXACT.ordinal, size)
            HeightModifierOperation.apply(wb, DimensionModifierOperation.Type.EXACT.ordinal, size)
            ClickModifierOperation.apply(wb)
            actions()
            ContainerEnd.apply(wb) // click
            LayoutComponentContent.apply(wb, allocCompId())
            ContainerEnd.apply(wb) // content
            ContainerEnd.apply(wb) // box
        }

        fun toBytes(): ByteArray = wb.buffer.copyOf(wb.size)
    }

    private fun writeWireMod(
        wb: WireBuffer,
        tok: String,
        scrollMaxVarId: Int? = null,
        scrollContentVarId: Int? = null,
        clickAction: (() -> Unit)? = null,
    ) {
        val parts = tok.split(":")
        when (parts[0]) {
            "P" -> {
                val ps = parts[1].split(",").map { it.toFloat() }
                PaddingModifierOperation.apply(wb, ps[0], ps[1], ps[2], ps[3])
            }
            "S" -> {
                val horiz = parts[1] == "H"
                val lo = if (parts[2] == "-") -1f else parts[2].toFloat()
                val hi = if (parts[3] == "-") -1f else parts[3].toFloat()
                val req = parts[4] == "1"
                if (req) {
                    val type =
                        if (horiz) {
                            DimensionConstraintsModifierOperation.REQUIRED_HORIZONTAL_CONSTRAINTS
                        } else {
                            DimensionConstraintsModifierOperation.REQUIRED_VERTICAL_CONSTRAINTS
                        }
                    DimensionConstraintsModifierOperation.apply(wb, type.toByte(), lo, hi)
                } else if (lo >= 0f && hi >= 0f && lo == hi) {
                    if (horiz) {
                        WidthModifierOperation.apply(
                            wb,
                            DimensionModifierOperation.Type.EXACT.ordinal,
                            lo,
                        )
                    } else {
                        HeightModifierOperation.apply(
                            wb,
                            DimensionModifierOperation.Type.EXACT.ordinal,
                            lo,
                        )
                    }
                } else {
                    if (horiz) {
                        WidthInModifierOperation.apply(wb, lo, hi)
                    } else {
                        HeightInModifierOperation.apply(wb, lo, hi)
                    }
                }
            }
            "F" -> {
                val horiz = parts[1] == "H"
                val frac = parts[2].toFloat()
                if (horiz) {
                    WidthModifierOperation.apply(
                        wb,
                        DimensionModifierOperation.Type.FILL.ordinal,
                        frac,
                    )
                } else {
                    HeightModifierOperation.apply(
                        wb,
                        DimensionModifierOperation.Type.FILL.ordinal,
                        frac,
                    )
                }
            }
            "FP" -> {
                val horiz = parts[1] == "H"
                val frac = parts[2].toFloat()
                if (horiz) {
                    WidthModifierOperation.apply(
                        wb,
                        DimensionModifierOperation.Type.FILL_PARENT_MAX_WIDTH.ordinal,
                        frac,
                    )
                } else {
                    HeightModifierOperation.apply(
                        wb,
                        DimensionModifierOperation.Type.FILL_PARENT_MAX_HEIGHT.ordinal,
                        frac,
                    )
                }
            }
            "IN" -> {
                val horiz = parts[1] == "H"
                val isMax = parts[2] == "1"
                val type =
                    if (isMax) {
                        DimensionModifierOperation.Type.INTRINSIC_MAX.ordinal
                    } else {
                        DimensionModifierOperation.Type.INTRINSIC_MIN.ordinal
                    }
                if (horiz) {
                    WidthModifierOperation.apply(wb, type, 0f)
                } else {
                    HeightModifierOperation.apply(wb, type, 0f)
                }
            }
            "O" -> {
                val os = parts[1].split(",").map { it.toFloat() }
                OffsetModifierOperation.apply(wb, os[0], os[1])
            }
            "D" -> {
                val tag = parts[1].toInt()
                BackgroundModifierOperation.apply(wb, 0, 0, 0, 0, tag / 10f, 0f, 0f, 1f, 0)
            }
            "K" -> {
                ClickModifierOperation.apply(wb)
                clickAction?.invoke()
                ContainerEnd.apply(wb)
            }
            "SC" -> {
                val dir = if (parts[1] == "H") 1 else 0
                val maxF = if (scrollMaxVarId != null) Utils.asNan(scrollMaxVarId) else 0f
                val contentF =
                    if (scrollContentVarId != null) Utils.asNan(scrollContentVarId) else 0f
                ScrollModifierOperation.apply(wb, dir, 0f, maxF, contentF)
                ContainerEnd.apply(wb)
            }
            else -> error("Unsupported wire modifier token: $tok")
        }
    }

    private fun parseAlign(s: String, horiz: Boolean): Int =
        when (s) {
            "S" -> if (horiz) RowLayout.START else ColumnLayout.TOP
            "C" -> RowLayout.CENTER
            "E" -> if (horiz) RowLayout.END else ColumnLayout.BOTTOM
            else -> error("Unknown align: $s")
        }

    private fun parseArrange(s: String, horiz: Boolean): Pair<Int, Float> =
        when {
            s == "SB" -> RowLayout.SPACE_BETWEEN to 0f
            s == "SE" -> RowLayout.SPACE_EVENLY to 0f
            s == "SA" -> RowLayout.SPACE_AROUND to 0f
            s.startsWith("A:") -> {
                val p = s.split(":")
                parseAlign(p[1], horiz) to p[2].toFloat()
            }
            else -> error("Unknown arrange: $s")
        }

    private fun parseVis(s: String): Int =
        when (s) {
            "V" -> Component.Visibility.VISIBLE
            "I" -> Component.Visibility.INVISIBLE
            "G" -> Component.Visibility.GONE
            else -> error("Unknown vis: $s")
        }

    private fun parseSeq(s: String): AnimationSpec.SEQUENCE =
        when (s) {
            "C" -> AnimationSpec.SEQUENCE.CONCURRENT
            "B" -> AnimationSpec.SEQUENCE.BEFORE
            "A" -> AnimationSpec.SEQUENCE.AFTER
            else -> error("Unknown sequence: $s")
        }

    private fun visString(c: Component): String =
        when {
            c.isGone -> "GONE"
            c.isInvisible -> "INVISIBLE"
            else -> "VISIBLE"
        }

    private fun hostRootSize(doc: CoreDocument, remote: RemoteContext): FloatArray? {
        if (doc.contentSizing == RootContentBehavior.SIZING_SCALE) return null
        return floatArrayOf(remote.mWidth, remote.mHeight)
    }

    private fun round4(v: Double): Double = Math.round(v * 10000.0) / 10000.0

    private fun round2(v: Float): Double = Math.round(v * 100.0) / 100.0

    private fun extractTree(doc: CoreDocument, rootSize: FloatArray?): JSONArray {
        data class Node(
            val id: Int,
            val kind: String,
            val depth: Int,
            val x: Float,
            val y: Float,
            val w: Float,
            val h: Float,
            val scrollX: Float,
            val scrollY: Float,
            val isGone: Boolean,
            val visibility: String,
        )

        val found = LinkedHashMap<Int, Node>()
        val seen = HashSet<Operation>()

        fun walk(op: Operation?, depth: Int) {
            if (op == null || !seen.add(op) || depth > 24) return
            var nextDepth = depth
            if (op is Component) {
                found[op.componentId] =
                    Node(
                        id = op.componentId,
                        kind = op.javaClass.simpleName,
                        depth = depth,
                        x = op.x,
                        y = op.y,
                        w = op.width,
                        h = op.height,
                        scrollX = op.scrollX,
                        scrollY = op.scrollY,
                        isGone = op.isGone,
                        visibility = visString(op),
                    )
                nextDepth = depth + 1
            }
            if (op is Container) {
                for (child in op.list) {
                    walk(child, nextDepth)
                }
            }
        }

        for (op in doc.operations) {
            walk(op, 0)
        }

        val arr = JSONArray()
        for (id in found.keys.sorted()) {
            val c = found[id]!!
            val w = if (rootSize != null && c.kind == "RootLayoutComponent") rootSize[0] else c.w
            val h = if (rootSize != null && c.kind == "RootLayoutComponent") rootSize[1] else c.h
            val obj = JSONObject()
            obj.put("id", c.id)
            obj.put("kind", c.kind)
            obj.put("depth", c.depth)
            obj.put("x", round2(c.x))
            obj.put("y", round2(c.y))
            obj.put("width", round2(w))
            obj.put("height", round2(h))
            if (c.scrollX != 0f) obj.put("scroll_x", round2(c.scrollX))
            if (c.scrollY != 0f) obj.put("scroll_y", round2(c.scrollY))
            obj.put("isGone", c.isGone)
            obj.put("visibility", c.visibility)
            arr.put(obj)
        }
        return arr
    }

    private fun buildGoldJson(
        name: String,
        description: String,
        width: Int,
        height: Int,
        density: Float = 1f,
        tolerance: Double = 0.02,
        bytes: ByteArray,
        timeline: JSONArray,
        checks: JSONArray,
        unasserted: List<UnassertedEntry> = emptyList(),
    ): JSONObject {
        val params = JSONObject()
        params.put("width", width)
        params.put("height", height)
        params.put(
            "density",
            if (density == density.toInt().toFloat()) density.toInt() else density,
        )
        params.put("tolerance", tolerance)

        val harness = JSONObject()
        harness.put("text_metrics", "ahem")

        val gold = JSONObject()
        gold.put("name", name)
        gold.put("category", CATEGORY)
        gold.put("description", description)
        gold.put("format_version", 2)
        gold.put("profile", "core")
        gold.put("parameters", params)
        gold.put("harness", harness)
        gold.put("timeline", timeline)
        gold.put("checks", checks)
        if (unasserted.isNotEmpty()) {
            val uArr = JSONArray()
            for (u in unasserted) {
                val uo = JSONObject()
                uo.put("key", u.key)
                uo.put("reason", u.reason)
                uArr.put(uo)
            }
            gold.put("unasserted", uArr)
        }
        gold.put("document_base64", Base64.getEncoder().encodeToString(bytes))
        return gold
    }

    private fun paintStep(
        id: String = "initial",
        frames: Int = 2,
        animationTimeSeconds: Double? = null,
    ): JSONObject =
        JSONObject().apply {
            put("id", id)
            put("kind", "paint")
            put("frames", frames)
            if (animationTimeSeconds != null) {
                put("animation_time_seconds", animationTimeSeconds)
            }
        }

    private fun clickStep(id: String, x: Float, y: Float, label: String? = null): JSONObject =
        JSONObject().apply {
            put("id", id)
            put("kind", "click")
            if (label != null) put("label", label)
            put("x", round2(x))
            put("y", round2(y))
        }

    private fun advanceTimeStep(id: String, deltaMs: Long, label: String? = null): JSONObject =
        JSONObject().apply {
            put("id", id)
            put("kind", "advance_time")
            if (label != null) put("label", label)
            put("advance_millis", deltaMs)
        }

    private fun treeCheck(at: String, tree: JSONArray, tolerance: Double = 0.02): JSONObject =
        JSONObject().apply {
            put("at", at)
            put("probe", "tree")
            put("expect", tree)
            put("tolerance", tolerance)
        }

    private fun floatCheck(
        at: String,
        target: String,
        expect: Double,
        tolerance: Double = 0.02,
    ): JSONObject =
        JSONObject().apply {
            put("at", at)
            put("probe", "float")
            put("target", target)
            put("expect", round4(expect))
            put("tolerance", tolerance)
        }

    private fun intCheck(at: String, target: String, expect: Int): JSONObject =
        JSONObject().apply {
            put("at", at)
            put("probe", "int")
            put("target", target)
            put("expect", expect)
        }

    // -----------------------------------------------------------------------------------------
    // Category 1: MOD_CHAIN (250 vectors -> 2 files)
    // -----------------------------------------------------------------------------------------

    private fun generateModChainBundles(cases: List<OracleCase>): List<GoldBundle> {
        val half = cases.size / 2
        return listOf(
            buildModChainBatch("lean_mod_chain_0", cases.subList(0, half), 0),
            buildModChainBatch("lean_mod_chain_1", cases.subList(half, cases.size), half),
        )
    }

    private fun buildModChainBatch(
        name: String,
        cases: List<OracleCase>,
        indexOffset: Int,
    ): GoldBundle {
        val b = DocBuilder(1000, 1000)
        val wb = b.wb
        data class Ref(
            val tc: OracleCase,
            val boxId: Int,
            val markerId: Int,
            val rxName: String,
            val ryName: String,
            val rxVar: Int,
            val ryVar: Int,
        )
        val refs = ArrayList<Ref>(cases.size)
        val varIds = ArrayList<Pair<Int, Int>>(cases.size)
        for (i in cases.indices) {
            val rxName = "c${indexOffset + i}_rx"
            val ryName = "c${indexOffset + i}_ry"
            varIds.add(b.namedFloat(rxName) to b.namedFloat(ryName))
        }

        b.rootBox {
            for ((i, tc) in cases.withIndex()) {
                val parts = tc.spec.split("|")
                val bounds = parts[0].split(",").map { it.toFloat() }
                val childDims = parts[1].split(",").map { it.toFloat() }
                val modToks = if (parts[2].isEmpty()) emptyList() else parts[2].split(";")
                val boxId = b.allocCompId()
                BoxLayout.apply(wb, boxId, -1, BoxLayout.END, BoxLayout.BOTTOM)
                WidthInModifierOperation.apply(wb, bounds[0], bounds[1])
                HeightInModifierOperation.apply(wb, bounds[2], bounds[3])
                for (m in modToks) writeWireMod(wb, m)
                LayoutComponentContent.apply(wb, b.allocCompId())
                if (childDims[0] > 0f || childDims[1] > 0f) {
                    BoxLayout.apply(wb, b.allocCompId(), -1, BoxLayout.START, BoxLayout.TOP)
                    WidthModifierOperation.apply(
                        wb,
                        DimensionModifierOperation.Type.EXACT.ordinal,
                        childDims[0],
                    )
                    HeightModifierOperation.apply(
                        wb,
                        DimensionModifierOperation.Type.EXACT.ordinal,
                        childDims[1],
                    )
                    LayoutComponentContent.apply(wb, b.allocCompId())
                    ContainerEnd.apply(wb)
                    ContainerEnd.apply(wb)
                }
                val markerId = b.allocCompId()
                BoxLayout.apply(wb, markerId, -1, BoxLayout.START, BoxLayout.TOP)
                LayoutComponentContent.apply(wb, b.allocCompId())
                ContainerEnd.apply(wb)
                ContainerEnd.apply(wb)
                ContainerEnd.apply(wb) // content
                ContainerEnd.apply(wb) // box

                val (rxVar, ryVar) = varIds[i]
                b.addComponentValue(ComponentValue.POS_ROOT_X, markerId, rxVar)
                b.addComponentValue(ComponentValue.POS_ROOT_Y, markerId, ryVar)
                refs.add(
                    Ref(
                        tc,
                        boxId,
                        markerId,
                        "c${indexOffset + i}_rx",
                        "c${indexOffset + i}_ry",
                        rxVar,
                        ryVar,
                    )
                )
            }
        }

        val bytes = b.toBytes()
        val loaded = decodeDocument(bytes, 1000, 1000)
        val initStep = paintStep("initial", frames = 2)
        executeTimelineStep(loaded, initStep)

        val checks = JSONArray()
        checks.put(
            treeCheck("initial", extractTree(loaded.doc, hostRootSize(loaded.doc, loaded.ctx)))
        )
        for (ref in refs) {
            val exp = ref.tc.expected.split(",").map { it.toFloat() }
            val box = loaded.doc.getComponent(ref.boxId) as LayoutComponent
            val marker = loaded.doc.getComponent(ref.markerId)!!
            val ctx = "${ref.tc.name} [${ref.tc.spec}]"
            assertWithMessage("$ctx w").that(box.width).isWithin(TOL).of(exp[0])
            assertWithMessage("$ctx h").that(box.height).isWithin(TOL).of(exp[1])
            assertWithMessage("$ctx contentW").that(marker.x).isWithin(TOL).of(exp[2])
            assertWithMessage("$ctx contentH").that(marker.y).isWithin(TOL).of(exp[3])
            val expRx = exp[4] + exp[2]
            val expRy = exp[5] + exp[3]
            assertWithMessage("$ctx originX+contentW")
                .that(loaded.ctx.getFloat(ref.rxVar))
                .isWithin(TOL)
                .of(expRx)
            assertWithMessage("$ctx originY+contentH")
                .that(loaded.ctx.getFloat(ref.ryVar))
                .isWithin(TOL)
                .of(expRy)
            checks.put(floatCheck("initial", ref.rxName, expRx.toDouble()))
            checks.put(floatCheck("initial", ref.ryName, expRy.toDouble()))
        }

        val gold =
            buildGoldJson(
                name = name,
                description =
                    "Lean 4 compositional modifier-chain oracles (${cases.size} vectors: " +
                        "${cases.first().name}..${cases.last().name}). Verifies outer (w, h), " +
                        "content (w, h) via END/BOTTOM marker child, and content origin via POS_ROOT_X/Y.",
                width = 1000,
                height = 1000,
                bytes = bytes,
                timeline = JSONArray().put(initStep),
                checks = checks,
            )
        return GoldBundle(name, gold.getString("description"), cases.size, gold)
    }

    // -----------------------------------------------------------------------------------------
    // Category 2: LINEAR (250 vectors -> 4 files: Row 0..1, Column 0..1)
    // -----------------------------------------------------------------------------------------

    private fun generateLinearBundles(cases: List<OracleCase>): List<GoldBundle> {
        val rows = cases.filter { it.spec.startsWith("H|") }
        val cols = cases.filter { it.spec.startsWith("V|") }
        val rHalf = rows.size / 2
        val cHalf = cols.size / 2
        return listOf(
            buildLinearBatch("lean_linear_row_0", rows.subList(0, rHalf), horiz = true),
            buildLinearBatch("lean_linear_row_1", rows.subList(rHalf, rows.size), horiz = true),
            buildLinearBatch("lean_linear_column_0", cols.subList(0, cHalf), horiz = false),
            buildLinearBatch("lean_linear_column_1", cols.subList(cHalf, cols.size), horiz = false),
        )
    }

    private fun buildLinearBatch(
        name: String,
        cases: List<OracleCase>,
        horiz: Boolean,
    ): GoldBundle {
        val b = DocBuilder(2000, 2000)
        val wb = b.wb
        val emptyTextId = b.textData("")
        val visConst =
            mapOf(
                Component.Visibility.INVISIBLE to b.intVar(Component.Visibility.INVISIBLE),
                Component.Visibility.GONE to b.intVar(Component.Visibility.GONE),
            )

        data class Ref(val tc: OracleCase, val containerId: Int, val childIds: Map<Int, Int>)
        val refs = ArrayList<Ref>(cases.size)

        b.rootBox {
            for (tc in cases) {
                val parts = tc.spec.split("|")
                val bStr = parts[1].split(",")
                val minW = bStr[0].toFloat()
                val unboundedW = bStr[1] == "-"
                val maxW = if (unboundedW) -1f else bStr[1].toFloat()
                val minH = bStr[2].toFloat()
                val unboundedH = bStr[3] == "-"
                val maxH = if (unboundedH) -1f else bStr[3].toFloat()
                val (mainPos, spacedBy) = parseArrange(parts[2], horiz)
                val crossPos = parseAlign(parts[3], !horiz)

                val containerId = b.allocCompId()
                if (horiz) {
                    RowLayout.apply(wb, containerId, -1, mainPos, crossPos, spacedBy)
                } else {
                    ColumnLayout.apply(wb, containerId, -1, crossPos, mainPos, spacedBy)
                }
                if (unboundedW) {
                    ScrollModifierOperation.apply(wb, 1, 0f, 0f, 0f)
                    ContainerEnd.apply(wb)
                    if (minW > 0f) WidthInModifierOperation.apply(wb, minW, -1f)
                } else {
                    WidthInModifierOperation.apply(wb, minW, maxW)
                }
                if (unboundedH) {
                    ScrollModifierOperation.apply(wb, 0, 0f, 0f, 0f)
                    ContainerEnd.apply(wb)
                    if (minH > 0f) HeightInModifierOperation.apply(wb, minH, -1f)
                } else {
                    HeightInModifierOperation.apply(wb, minH, maxH)
                }
                LayoutComponentContent.apply(wb, b.allocCompId())

                val childIds = LinkedHashMap<Int, Int>()
                for (it in parts[4].split(";")) {
                    val f = it.split(",")
                    val leanId = f[0].toInt()
                    val iw = f[1].toFloat()
                    val ih = f[2].toFloat()
                    val wt = if (f[3] == "-") null else f[3].toFloat()
                    val ab = if (f[4] == "-") null else f[4].toFloat()
                    val vis = parseVis(f[5])
                    val cid = b.allocCompId()
                    childIds[leanId] = cid

                    if (ab != null) {
                        TextLayout.apply(
                            wb,
                            cid,
                            -1,
                            emptyTextId,
                            0xFF000000.toInt(),
                            16f,
                            0,
                            400f,
                            -1,
                            0,
                            0,
                            1,
                        )
                    } else {
                        BoxLayout.apply(wb, cid, -1, BoxLayout.START, BoxLayout.TOP)
                    }
                    if (horiz) {
                        if (wt != null) {
                            WidthModifierOperation.apply(
                                wb,
                                DimensionModifierOperation.Type.WEIGHT.ordinal,
                                wt,
                            )
                        } else {
                            WidthModifierOperation.apply(
                                wb,
                                DimensionModifierOperation.Type.EXACT.ordinal,
                                iw,
                            )
                        }
                        HeightModifierOperation.apply(
                            wb,
                            DimensionModifierOperation.Type.EXACT.ordinal,
                            ih,
                        )
                    } else {
                        WidthModifierOperation.apply(
                            wb,
                            DimensionModifierOperation.Type.EXACT.ordinal,
                            iw,
                        )
                        if (wt != null) {
                            HeightModifierOperation.apply(
                                wb,
                                DimensionModifierOperation.Type.WEIGHT.ordinal,
                                wt,
                            )
                        } else {
                            HeightModifierOperation.apply(
                                wb,
                                DimensionModifierOperation.Type.EXACT.ordinal,
                                ih,
                            )
                        }
                    }
                    if (ab != null) {
                        AlignByModifierOperation.apply(wb, ab, 0)
                    }
                    visConst[vis]?.let { ComponentVisibilityOperation.apply(wb, it) }
                    if (ab == null) {
                        LayoutComponentContent.apply(wb, b.allocCompId())
                        ContainerEnd.apply(wb)
                    }
                    ContainerEnd.apply(wb)
                }
                ContainerEnd.apply(wb) // content
                ContainerEnd.apply(wb) // container
                refs.add(Ref(tc, containerId, childIds))
            }
        }

        val bytes = b.toBytes()
        val loaded = decodeDocument(bytes, 2000, 2000)
        val initStep = paintStep("initial", frames = 2)
        executeTimelineStep(loaded, initStep)

        for (ref in refs) {
            val container = loaded.doc.getComponent(ref.containerId)!!
            val expParts = ref.tc.expected.split("|")
            val expSize = expParts[0].split(",").map { it.toFloat() }
            val ctx = "${ref.tc.name} [${ref.tc.spec}]"
            assertWithMessage("$ctx w").that(container.width).isWithin(TOL).of(expSize[0])
            assertWithMessage("$ctx h").that(container.height).isWithin(TOL).of(expSize[1])
            val expById = HashMap<Int, List<String>>()
            if (expParts[1].isNotEmpty()) {
                for (entry in expParts[1].split(";")) {
                    val ec = entry.split(":")
                    expById[ec[0].toInt()] = ec[1].split(",")
                }
            }
            for ((leanId, cid) in ref.childIds) {
                val ch = loaded.doc.getComponent(cid)!!
                val ef = expById[leanId]
                if (ef == null) {
                    assertWithMessage("$ctx child#$leanId gone").that(ch.isGone).isTrue()
                } else {
                    assertVis("$ctx child#$leanId", ch, parseVis(ef[4]))
                    assertWithMessage("$ctx child#$leanId x")
                        .that(ch.x)
                        .isWithin(TOL)
                        .of(ef[0].toFloat())
                    assertWithMessage("$ctx child#$leanId y")
                        .that(ch.y)
                        .isWithin(TOL)
                        .of(ef[1].toFloat())
                    assertWithMessage("$ctx child#$leanId w")
                        .that(ch.width)
                        .isWithin(TOL)
                        .of(ef[2].toFloat())
                    assertWithMessage("$ctx child#$leanId h")
                        .that(ch.height)
                        .isWithin(TOL)
                        .of(ef[3].toFloat())
                }
            }
        }

        val axisLabel = if (horiz) "RowLayout" else "ColumnLayout"
        val gold =
            buildGoldJson(
                name = name,
                description =
                    "Lean 4 unified linear $axisLabel oracles (${cases.size} vectors: " +
                        "${cases.first().name}..${cases.last().name}) including weights, " +
                        "arrangements, alignBy baselines, visibility, and unbounded scroll axes.",
                width = 2000,
                height = 2000,
                bytes = bytes,
                timeline = JSONArray().put(initStep),
                checks =
                    JSONArray()
                        .put(
                            treeCheck(
                                "initial",
                                extractTree(loaded.doc, hostRootSize(loaded.doc, loaded.ctx)),
                            )
                        ),
            )
        return GoldBundle(name, gold.getString("description"), cases.size, gold)
    }

    // -----------------------------------------------------------------------------------------
    // Category 3: COLLAPSIBLE_FITBOX (150 vectors -> 3 files)
    // -----------------------------------------------------------------------------------------

    private fun generateCollapsibleFitBoxBundles(cases: List<OracleCase>): List<GoldBundle> {
        val cRow = cases.filter { it.spec.startsWith("C|H|") }
        val cCol = cases.filter { it.spec.startsWith("C|V|") }
        val fit = cases.filter { it.spec.startsWith("F|") }
        return listOf(
            buildCollapsibleBatch("lean_collapsible_row", cRow, horiz = true),
            buildCollapsibleBatch("lean_collapsible_column", cCol, horiz = false),
            buildFitBoxBatch("lean_fitbox", fit),
        )
    }

    private fun buildCollapsibleBatch(
        name: String,
        cases: List<OracleCase>,
        horiz: Boolean,
    ): GoldBundle {
        val b = DocBuilder(1000, 1000)
        val wb = b.wb
        val visConst =
            mapOf(
                Component.Visibility.INVISIBLE to b.intVar(Component.Visibility.INVISIBLE),
                Component.Visibility.GONE to b.intVar(Component.Visibility.GONE),
            )
        val prioOri = if (horiz) CollapsiblePriority.HORIZONTAL else CollapsiblePriority.VERTICAL
        data class Ref(val tc: OracleCase, val containerId: Int, val childIds: List<Int>)
        val refs = ArrayList<Ref>(cases.size)

        b.rootBox {
            for (tc in cases) {
                val parts = tc.spec.split("|")
                val limit = parts[2].toFloat()
                val sp = parts[3].toFloat()
                val containerId = b.allocCompId()
                if (horiz) {
                    CollapsibleRowLayout.apply(
                        wb,
                        containerId,
                        -1,
                        RowLayout.START,
                        RowLayout.TOP,
                        sp,
                    )
                    WidthInModifierOperation.apply(wb, 0f, limit)
                    HeightInModifierOperation.apply(wb, 0f, 1000f)
                } else {
                    CollapsibleColumnLayout.apply(
                        wb,
                        containerId,
                        -1,
                        ColumnLayout.START,
                        ColumnLayout.TOP,
                        sp,
                    )
                    WidthInModifierOperation.apply(wb, 0f, 1000f)
                    HeightInModifierOperation.apply(wb, 0f, limit)
                }
                LayoutComponentContent.apply(wb, b.allocCompId())
                val childIds = ArrayList<Int>()
                for (it in parts[4].split(";")) {
                    val f = it.split(",")
                    val iw = f[1].toFloat()
                    val ih = f[2].toFloat()
                    val pr = if (f[3] == "-") null else f[3].toFloat()
                    val vis = parseVis(f[4])
                    val wt = if (f.size > 5 && f[5] != "-") f[5].toFloat() else null
                    val minMain = if (f.size > 6 && f[6] != "-") f[6].toFloat() else null
                    val cid = b.allocCompId()
                    childIds.add(cid)
                    BoxLayout.apply(wb, cid, -1, BoxLayout.START, BoxLayout.TOP)
                    if (wt != null) {
                        if (horiz) {
                            WidthModifierOperation.apply(
                                wb,
                                DimensionModifierOperation.Type.WEIGHT.ordinal,
                                wt,
                            )
                            if (minMain != null) WidthInModifierOperation.apply(wb, minMain, -1f)
                            HeightModifierOperation.apply(
                                wb,
                                DimensionModifierOperation.Type.EXACT.ordinal,
                                ih,
                            )
                        } else {
                            WidthModifierOperation.apply(
                                wb,
                                DimensionModifierOperation.Type.EXACT.ordinal,
                                iw,
                            )
                            HeightModifierOperation.apply(
                                wb,
                                DimensionModifierOperation.Type.WEIGHT.ordinal,
                                wt,
                            )
                            if (minMain != null) HeightInModifierOperation.apply(wb, minMain, -1f)
                        }
                    } else {
                        WidthModifierOperation.apply(
                            wb,
                            DimensionModifierOperation.Type.EXACT.ordinal,
                            iw,
                        )
                        HeightModifierOperation.apply(
                            wb,
                            DimensionModifierOperation.Type.EXACT.ordinal,
                            ih,
                        )
                    }
                    if (pr != null) CollapsiblePriorityModifierOperation.apply(wb, prioOri, pr)
                    visConst[vis]?.let { ComponentVisibilityOperation.apply(wb, it) }
                    LayoutComponentContent.apply(wb, b.allocCompId())
                    ContainerEnd.apply(wb)
                    ContainerEnd.apply(wb)
                }
                ContainerEnd.apply(wb)
                ContainerEnd.apply(wb)
                refs.add(Ref(tc, containerId, childIds))
            }
        }

        val bytes = b.toBytes()
        val loaded = decodeDocument(bytes, 1000, 1000)
        val initStep = paintStep("initial", frames = 2)
        executeTimelineStep(loaded, initStep)

        for (ref in refs) {
            val expParts = ref.tc.expected.split("|")
            val expSelfHidden = expParts[0] == "1"
            val container = loaded.doc.getComponent(ref.containerId)!!
            val ctx = "${ref.tc.name} [${ref.tc.spec}]"
            assertWithMessage("$ctx selfHidden").that(container.isGone).isEqualTo(expSelfHidden)
            val expVisList = expParts[1].split(";")
            for (i in ref.childIds.indices) {
                val ch = loaded.doc.getComponent(ref.childIds[i])!!
                val ev = parseVis(expVisList[i].split(":")[1])
                assertVis("$ctx child#$i", ch, ev)
            }
        }

        val label = if (horiz) "CollapsibleRowLayout" else "CollapsibleColumnLayout"
        val gold =
            buildGoldJson(
                name = name,
                description =
                    "Lean 4 $label priority/weight collapse oracles (${cases.size} vectors: " +
                        "${cases.first().name}..${cases.last().name}).",
                width = 1000,
                height = 1000,
                bytes = bytes,
                timeline = JSONArray().put(initStep),
                checks =
                    JSONArray()
                        .put(
                            treeCheck(
                                "initial",
                                extractTree(loaded.doc, hostRootSize(loaded.doc, loaded.ctx)),
                            )
                        ),
            )
        return GoldBundle(name, gold.getString("description"), cases.size, gold)
    }

    private fun buildFitBoxBatch(name: String, cases: List<OracleCase>): GoldBundle {
        val b = DocBuilder(1000, 1000)
        val wb = b.wb
        val visConst =
            mapOf(
                Component.Visibility.INVISIBLE to b.intVar(Component.Visibility.INVISIBLE),
                Component.Visibility.GONE to b.intVar(Component.Visibility.GONE),
            )
        data class Ref(val tc: OracleCase, val containerId: Int, val childIds: Map<Int, Int>)
        val refs = ArrayList<Ref>(cases.size)

        b.rootBox {
            for (tc in cases) {
                val parts = tc.spec.split("|")
                val lim = parts[1].split(",").map { it.toFloat() }
                val containerId = b.allocCompId()
                FitBoxLayout.apply(wb, containerId, -1, BoxLayout.START, BoxLayout.TOP)
                WidthInModifierOperation.apply(wb, 0f, lim[0])
                HeightInModifierOperation.apply(wb, 0f, lim[1])
                LayoutComponentContent.apply(wb, b.allocCompId())
                val childIds = LinkedHashMap<Int, Int>()
                for (it in parts[2].split(";")) {
                    val f = it.split(",")
                    val leanId = f[0].toInt()
                    val cid = b.allocCompId()
                    childIds[leanId] = cid
                    BoxLayout.apply(wb, cid, -1, BoxLayout.START, BoxLayout.TOP)
                    WidthModifierOperation.apply(
                        wb,
                        DimensionModifierOperation.Type.EXACT.ordinal,
                        f[1].toFloat(),
                    )
                    HeightModifierOperation.apply(
                        wb,
                        DimensionModifierOperation.Type.EXACT.ordinal,
                        f[2].toFloat(),
                    )
                    visConst[parseVis(f[3])]?.let { ComponentVisibilityOperation.apply(wb, it) }
                    LayoutComponentContent.apply(wb, b.allocCompId())
                    ContainerEnd.apply(wb)
                    ContainerEnd.apply(wb)
                }
                ContainerEnd.apply(wb)
                ContainerEnd.apply(wb)
                refs.add(Ref(tc, containerId, childIds))
            }
        }

        val bytes = b.toBytes()
        val loaded = decodeDocument(bytes, 1000, 1000)
        val initStep = paintStep("initial", frames = 2)
        executeTimelineStep(loaded, initStep)

        for (ref in refs) {
            val expParts = ref.tc.expected.split("|")
            val expSelfHidden = expParts[0] == "1"
            val selId = if (expParts[1] == "-") null else expParts[1].toInt()
            val container = loaded.doc.getComponent(ref.containerId)!!
            val ctx = "${ref.tc.name} [${ref.tc.spec}]"
            assertWithMessage("$ctx selfHidden").that(container.isGone).isEqualTo(expSelfHidden)
            for ((leanId, cid) in ref.childIds) {
                val ch = loaded.doc.getComponent(cid)!!
                if (leanId == selId) {
                    assertWithMessage("$ctx selected#$leanId !gone").that(ch.isGone).isFalse()
                } else {
                    assertWithMessage("$ctx unselected#$leanId gone").that(ch.isGone).isTrue()
                }
            }
        }

        val gold =
            buildGoldJson(
                name = name,
                description =
                    "Lean 4 FitBoxLayout candidate selection oracles (${cases.size} vectors: " +
                        "${cases.first().name}..${cases.last().name}).",
                width = 1000,
                height = 1000,
                bytes = bytes,
                timeline = JSONArray().put(initStep),
                checks =
                    JSONArray()
                        .put(
                            treeCheck(
                                "initial",
                                extractTree(loaded.doc, hostRootSize(loaded.doc, loaded.ctx)),
                            )
                        ),
            )
        return GoldBundle(name, gold.getString("description"), cases.size, gold)
    }

    // -----------------------------------------------------------------------------------------
    // Category 4: ANIMATION (100 vectors -> 2 files: Geom retarget + Presence reversal)
    // -----------------------------------------------------------------------------------------

    private fun generateAnimationBundles(cases: List<OracleCase>): List<GoldBundle> {
        val geom = cases.filter { it.spec.startsWith("G|") }
        val pres = cases.filter { it.spec.startsWith("P|") }
        return listOf(
            buildAnimGeomBatch("lean_animation_geom", geom),
            buildAnimPresenceBatch("lean_animation_presence", pres),
        )
    }

    private fun buildAnimGeomBatch(name: String, cases: List<OracleCase>): GoldBundle {
        val b = DocBuilder(1000, 1000)
        val wb = b.wb
        data class Ref(
            val idx: Int,
            val tc: OracleCase,
            val xVar: Int,
            val x1: Float,
            val x2: Float,
            val tMid: Long,
            val tAfter: Long,
            val tDone: Long,
            val parentId: Int,
            val posXName: String,
            val childRootXName: String,
            val posXVar: Int,
            val childRootXVar: Int,
        )

        val xVars = IntArray(cases.size)
        val posXVars = IntArray(cases.size)
        val childRootXVars = IntArray(cases.size)
        for ((i, tc) in cases.withIndex()) {
            val v = tc.spec.split("|")[1].split(",").map { it.toFloat() }
            xVars[i] = b.floatVar(v[0])
            posXVars[i] = b.namedFloat("g${i}_pos_x")
            childRootXVars[i] = b.namedFloat("g${i}_child_root_x")
        }

        val parsed = cases.mapIndexed { i, tc ->
            val v = tc.spec.split("|")[1].split(",").map { it.toFloat() }
            Ref(
                idx = i,
                tc = tc,
                xVar = xVars[i],
                x1 = v[1],
                x2 = v[2],
                tMid = v[5].toLong(),
                tAfter = v[6].toLong(),
                tDone = v[7].toLong(),
                parentId = 0,
                posXName = "g${i}_pos_x",
                childRootXName = "g${i}_child_root_x",
                posXVar = posXVars[i],
                childRootXVar = childRootXVars[i],
            )
        }
        val retargetTimes = TreeSet<Long>().apply { parsed.forEach { add(it.tMid) } }
        val allTimes =
            TreeSet<Long>().apply {
                parsed.forEach {
                    add(it.tMid)
                    add(it.tAfter)
                    add(it.tDone)
                }
            }

        val refs = ArrayList<Ref>(cases.size)
        val btnCoords = HashMap<Long, Pair<Float, Float>>()

        b.rootBox {
            for ((i, r) in parsed.withIndex()) {
                val v = r.tc.spec.split("|")[1].split(",").map { it.toFloat() }
                val childX = v[3]
                val dur = v[4]

                // RowLayout holding [spacer(w=xVar, disabled), parent(100x50, animated)]
                RowLayout.apply(wb, b.allocCompId(), -1, RowLayout.START, RowLayout.TOP, 0f)
                b.writeAnimDisabled()
                LayoutComponentContent.apply(wb, b.allocCompId())

                BoxLayout.apply(wb, b.allocCompId(), -1, BoxLayout.START, BoxLayout.TOP)
                b.writeAnimDisabled()
                WidthModifierOperation.apply(
                    wb,
                    DimensionModifierOperation.Type.EXACT.ordinal,
                    Utils.asNan(r.xVar),
                )
                HeightModifierOperation.apply(
                    wb,
                    DimensionModifierOperation.Type.EXACT.ordinal,
                    50f,
                )
                LayoutComponentContent.apply(wb, b.allocCompId())
                ContainerEnd.apply(wb)
                ContainerEnd.apply(wb)

                val parentId = b.allocCompId()
                BoxLayout.apply(wb, parentId, -1, BoxLayout.START, BoxLayout.TOP)
                b.writeAnimSpec(animId = 100 + i, motDur = dur, visDur = dur)
                WidthModifierOperation.apply(
                    wb,
                    DimensionModifierOperation.Type.EXACT.ordinal,
                    100f,
                )
                HeightModifierOperation.apply(
                    wb,
                    DimensionModifierOperation.Type.EXACT.ordinal,
                    50f,
                )
                if (childX > 0f) {
                    PaddingModifierOperation.apply(wb, childX, 10f, 0f, 0f)
                } else {
                    PaddingModifierOperation.apply(wb, 0f, 10f, 0f, 0f)
                }
                LayoutComponentContent.apply(wb, b.allocCompId())

                val childId = b.allocCompId()
                BoxLayout.apply(wb, childId, -1, BoxLayout.START, BoxLayout.TOP)
                b.writeAnimDisabled()
                WidthModifierOperation.apply(wb, DimensionModifierOperation.Type.EXACT.ordinal, 30f)
                HeightModifierOperation.apply(
                    wb,
                    DimensionModifierOperation.Type.EXACT.ordinal,
                    20f,
                )
                LayoutComponentContent.apply(wb, b.allocCompId())
                ContainerEnd.apply(wb)
                ContainerEnd.apply(wb)

                ContainerEnd.apply(wb) // parent content
                ContainerEnd.apply(wb) // parent
                ContainerEnd.apply(wb) // row content
                ContainerEnd.apply(wb) // row

                b.addComponentValue(ComponentValue.POS_X, parentId, r.posXVar)
                b.addComponentValue(ComponentValue.POS_ROOT_X, childId, r.childRootXVar)
                refs.add(r.copy(parentId = parentId))
            }

            // Button at t=0: start all x0 -> x1 animations simultaneously
            b.writeClickTriggerBox(0f, 950f) {
                for (r in refs) {
                    ValueFloatChangeActionOperation.apply(wb, r.xVar, r.x1)
                }
            }
            btnCoords[0L] = 4f to 954f

            // One button per distinct tMid retarget timestamp
            for ((bi, t) in retargetTimes.withIndex()) {
                val bx = ((bi + 1) * 12).toFloat()
                val by = 950f
                b.writeClickTriggerBox(bx, by) {
                    for (r in refs) {
                        if (r.tMid == t) {
                            ValueFloatChangeActionOperation.apply(wb, r.xVar, r.x2)
                        }
                    }
                }
                btnCoords[t] = (bx + 4f) to (by + 4f)
            }
        }

        val bytes = b.toBytes()
        val loaded = decodeDocument(bytes, 1000, 1000)
        val timeline = JSONArray()
        val checks = JSONArray()

        val initStep = paintStep("initial", frames = 2, animationTimeSeconds = 10.0)
        timeline.put(initStep)
        executeTimelineStep(loaded, initStep)
        checks.put(
            treeCheck("initial", extractTree(loaded.doc, hostRootSize(loaded.doc, loaded.ctx)))
        )

        val startStep =
            clickStep("start_0", btnCoords[0L]!!.first, btnCoords[0L]!!.second, "start_x0_to_x1")
        timeline.put(startStep)
        executeTimelineStep(loaded, startStep)

        var prevT = 0L
        for (t in allTimes) {
            val advId = "t_${t}"
            val advStep = advanceTimeStep(advId, t - prevT, "t=$t")
            timeline.put(advStep)
            executeTimelineStep(loaded, advStep)
            prevT = t

            var sampleStepId = advId
            if (retargetTimes.contains(t)) {
                val (cx, cy) = btnCoords[t]!!
                val retId = "retarget_$t"
                val retStep = clickStep(retId, cx, cy, "retarget_at_$t")
                timeline.put(retStep)
                executeTimelineStep(loaded, retStep)
                sampleStepId = retId
            }

            for (r in refs) {
                val expParts = r.tc.expected.split("|")
                val expSamples = expParts[0].split(";")
                val expLayoutX = expParts[1].toFloat()
                val sampleIdx =
                    when (t) {
                        r.tMid -> 0
                        r.tAfter -> 1
                        r.tDone -> 2
                        else -> -1
                    }
                if (sampleIdx >= 0) {
                    val ep = expSamples[sampleIdx].split(",").map { it.toFloat() }
                    val actualPx = loaded.ctx.getFloat(r.posXVar)
                    val actualCrx = loaded.ctx.getFloat(r.childRootXVar)
                    val parentComp = loaded.doc.getComponent(r.parentId)!!
                    val ctx = "${r.tc.name} t=$t"
                    assertWithMessage("$ctx parent.POS_X").that(actualPx).isWithin(TOL).of(ep[0])
                    assertWithMessage("$ctx child.POS_ROOT_X")
                        .that(actualCrx)
                        .isWithin(TOL)
                        .of(ep[1])
                    assertWithMessage("$ctx layoutX immutable")
                        .that(parentComp.layoutX)
                        .isWithin(TOL)
                        .of(expLayoutX)
                    checks.put(floatCheck(sampleStepId, r.posXName, ep[0].toDouble()))
                    checks.put(floatCheck(sampleStepId, r.childRootXName, ep[1].toDouble()))
                }
            }
        }
        val lastStepId = timeline.getJSONObject(timeline.length() - 1).getString("id")
        checks.put(treeCheck(lastStepId, extractTree(loaded.doc, null)))

        val gold =
            buildGoldJson(
                name = name,
                description =
                    "Lean 4 dual-box ComponentAnimation geometry retargeting & child POS_ROOT_X " +
                        "propagation oracles (${cases.size} vectors).",
                width = 1000,
                height = 1000,
                bytes = bytes,
                timeline = timeline,
                checks = checks,
            )
        return GoldBundle(name, gold.getString("description"), cases.size, gold)
    }

    private fun buildAnimPresenceBatch(name: String, cases: List<OracleCase>): GoldBundle {
        val b = DocBuilder(1000, 1000)
        val wb = b.wb
        data class Ref(
            val idx: Int,
            val tc: OracleCase,
            val visVar: Int,
            val boxId: Int,
            val tRev: Long,
            val tHalf: Long,
            val tDone: Long,
        )

        val visVars = IntArray(cases.size) { b.intVar(Component.Visibility.VISIBLE) }
        val parsed = cases.mapIndexed { i, tc ->
            val v = tc.spec.split("|")[1].split(",").map { it.toFloat() }
            Ref(i, tc, visVars[i], 0, v[1].toLong(), v[2].toLong(), v[3].toLong())
        }
        val revTimes = TreeSet<Long>().apply { parsed.forEach { add(it.tRev) } }
        val allTimes =
            TreeSet<Long>().apply {
                parsed.forEach {
                    add(it.tRev)
                    add(it.tHalf)
                    add(it.tDone)
                }
            }

        val refs = ArrayList<Ref>(cases.size)
        val btnCoords = HashMap<Long, Pair<Float, Float>>()

        b.rootBox {
            for ((i, r) in parsed.withIndex()) {
                val dur = r.tc.spec.split("|")[1].split(",")[0].toFloat()
                val boxId = b.allocCompId()
                BoxLayout.apply(wb, boxId, -1, BoxLayout.START, BoxLayout.TOP)
                b.writeAnimSpec(animId = 100 + i, motDur = dur, visDur = dur)
                WidthModifierOperation.apply(
                    wb,
                    DimensionModifierOperation.Type.EXACT.ordinal,
                    100f,
                )
                HeightModifierOperation.apply(
                    wb,
                    DimensionModifierOperation.Type.EXACT.ordinal,
                    50f,
                )
                ComponentVisibilityOperation.apply(wb, r.visVar)
                LayoutComponentContent.apply(wb, b.allocCompId())
                ContainerEnd.apply(wb)
                ContainerEnd.apply(wb)
                refs.add(r.copy(boxId = boxId))
            }

            b.writeClickTriggerBox(0f, 950f) {
                for (r in refs) {
                    ValueIntegerChangeActionOperation.apply(wb, r.visVar, Component.Visibility.GONE)
                }
            }
            btnCoords[0L] = 4f to 954f

            for ((bi, t) in revTimes.withIndex()) {
                val bx = (((bi + 1) % 60) * 12).toFloat()
                val by = 950f + (((bi + 1) / 60) * 12).toFloat()
                b.writeClickTriggerBox(bx, by) {
                    for (r in refs) {
                        if (r.tRev == t) {
                            ValueIntegerChangeActionOperation.apply(
                                wb,
                                r.visVar,
                                Component.Visibility.VISIBLE,
                            )
                        }
                    }
                }
                btnCoords[t] = (bx + 4f) to (by + 4f)
            }
        }

        val bytes = b.toBytes()
        val loaded = decodeDocument(bytes, 1000, 1000)
        val timeline = JSONArray()
        val checks = JSONArray()

        val initStep = paintStep("initial", frames = 2, animationTimeSeconds = 10.0)
        timeline.put(initStep)
        executeTimelineStep(loaded, initStep)
        checks.put(
            treeCheck("initial", extractTree(loaded.doc, hostRootSize(loaded.doc, loaded.ctx)))
        )

        val exitStep =
            clickStep(
                "start_exit",
                btnCoords[0L]!!.first,
                btnCoords[0L]!!.second,
                "start_exit_fade",
            )
        timeline.put(exitStep)
        executeTimelineStep(loaded, exitStep)

        var prevT = 0L
        for (t in allTimes) {
            val advId = "t_$t"
            val advStep = advanceTimeStep(advId, t - prevT, "t=$t")
            timeline.put(advStep)
            executeTimelineStep(loaded, advStep)
            prevT = t

            // Verify pre-reversal alphaBefore directly against Lean
            for (r in refs) {
                val exp = r.tc.expected.split(",").map { it.toFloat() }
                val comp = loaded.doc.getComponent(r.boxId)!!
                if (t == r.tRev) {
                    val alphaBefore = comp.mComponentAnimation!!.presentedAlpha
                    assertWithMessage("${r.tc.name} alphaBefore")
                        .that(alphaBefore)
                        .isWithin(TOL)
                        .of(exp[0])
                }
            }

            if (revTimes.contains(t)) {
                val (cx, cy) = btnCoords[t]!!
                val revId = "reverse_$t"
                val revStep = clickStep(revId, cx, cy, "reverse_at_$t")
                timeline.put(revStep)
                executeTimelineStep(loaded, revStep)
                for (r in refs) {
                    if (t == r.tRev) {
                        val exp = r.tc.expected.split(",").map { it.toFloat() }
                        val comp = loaded.doc.getComponent(r.boxId)!!
                        val alphaAtRev = comp.mComponentAnimation!!.presentedAlpha
                        assertWithMessage("${r.tc.name} alphaAtRev (C0)")
                            .that(alphaAtRev)
                            .isWithin(TOL)
                            .of(exp[1])
                    }
                }
            }

            for (r in refs) {
                val exp = r.tc.expected.split(",").map { it.toFloat() }
                val comp = loaded.doc.getComponent(r.boxId)!!
                if (t == r.tHalf) {
                    val alphaHalf = comp.mComponentAnimation?.presentedAlpha ?: 1f
                    assertWithMessage("${r.tc.name} alphaHalf")
                        .that(alphaHalf)
                        .isWithin(TOL)
                        .of(exp[2])
                } else if (t == r.tDone) {
                    val alphaDone = comp.mComponentAnimation?.presentedAlpha ?: 1f
                    assertWithMessage("${r.tc.name} alphaDone")
                        .that(alphaDone)
                        .isWithin(TOL)
                        .of(exp[3])
                    assertWithMessage("${r.tc.name} visible at tDone").that(comp.isGone).isFalse()
                }
            }
        }
        val lastStepId = timeline.getJSONObject(timeline.length() - 1).getString("id")
        checks.put(treeCheck(lastStepId, extractTree(loaded.doc, null)))

        val gold =
            buildGoldJson(
                name = name,
                description =
                    "Lean 4 PresenceTrack C0-continuous opacity reversal oracles (${cases.size} " +
                        "vectors: VISIBLE -> GONE mid-flight reversal -> VISIBLE).",
                width = 1000,
                height = 1000,
                bytes = bytes,
                timeline = timeline,
                checks = checks,
                unasserted =
                    listOf(
                        UnassertedEntry(
                            "presented_alpha",
                            "FADE_IN/FADE_OUT intermediate presentedAlpha is internal paint-layer state with no v2 scalar probe; verified directly against Lean by JVM wire test",
                        )
                    ),
            )
        return GoldBundle(name, gold.getString("description"), cases.size, gold)
    }

    // -----------------------------------------------------------------------------------------
    // Category 5: HIT_TEST (100 vectors -> 2 files: Modifiers + Z-Order)
    // -----------------------------------------------------------------------------------------

    private fun generateHitTestBundles(cases: List<OracleCase>): List<GoldBundle> {
        val modCases = cases.filter { it.spec.startsWith("M|") }
        val zCases = cases.filter { it.spec.startsWith("Z|") }
        return listOf(
            buildHitTestModifiersBatch("lean_hit_test_modifiers", modCases),
            buildHitTestZOrderBatch("lean_hit_test_zorder", zCases),
        )
    }

    private fun buildHitTestModifiersBatch(name: String, cases: List<OracleCase>): GoldBundle {
        // 10 x 5 grid of 450x400 cells with (100, 100) inner origin offset for negative/positive
        // offsets (leaving 350x300 inner room, exceeding max HIT_TEST M dims 240x200).
        val cols = 10
        val cellW = 450
        val cellH = 400
        val marginX = 100f
        val marginY = 100f
        val docW = cols * cellW
        val docH = ((cases.size + cols - 1) / cols) * cellH

        val b = DocBuilder(docW, docH)
        val wb = b.wb
        val hitVar = b.namedInt("hit_target", -1)

        val cellOrigins = ArrayList<Pair<Float, Float>>(cases.size)
        b.rootBox {
            // Background miss catcher (lowest in root -> checked last on click)
            BoxLayout.apply(wb, b.allocCompId(), -1, BoxLayout.START, BoxLayout.TOP)
            WidthModifierOperation.apply(
                wb,
                DimensionModifierOperation.Type.EXACT.ordinal,
                docW.toFloat(),
            )
            HeightModifierOperation.apply(
                wb,
                DimensionModifierOperation.Type.EXACT.ordinal,
                docH.toFloat(),
            )
            ClickModifierOperation.apply(wb)
            ValueIntegerChangeActionOperation.apply(wb, hitVar, 0)
            ContainerEnd.apply(wb)
            LayoutComponentContent.apply(wb, b.allocCompId())
            ContainerEnd.apply(wb)
            ContainerEnd.apply(wb)

            for ((i, tc) in cases.withIndex()) {
                val parts = tc.spec.split("|")
                val maxDims = parts[1].split(",").map { it.toFloat() }
                val modToks = parts[2].split(";")
                val col = i % cols
                val row = i / cols
                val cellX = (col * cellW).toFloat()
                val cellY = (row * cellH).toFloat()
                val originX = cellX + marginX
                val originY = cellY + marginY
                cellOrigins.add(originX to originY)

                // Cell wrapper spans the full cellW x cellH region so positive/negative offset
                // hit frames stay inside wrapper.contains(), while inner padding places box at
                // (originX, originY).
                BoxLayout.apply(wb, b.allocCompId(), -1, BoxLayout.START, BoxLayout.TOP)
                PaddingModifierOperation.apply(wb, cellX, cellY, 0f, 0f)
                WidthModifierOperation.apply(
                    wb,
                    DimensionModifierOperation.Type.EXACT.ordinal,
                    cellW.toFloat(),
                )
                HeightModifierOperation.apply(
                    wb,
                    DimensionModifierOperation.Type.EXACT.ordinal,
                    cellH.toFloat(),
                )
                PaddingModifierOperation.apply(wb, marginX, marginY, 0f, 0f)
                LayoutComponentContent.apply(wb, b.allocCompId())

                BoxLayout.apply(wb, b.allocCompId(), -1, BoxLayout.START, BoxLayout.TOP)
                WidthInModifierOperation.apply(wb, 0f, maxDims[0])
                HeightInModifierOperation.apply(wb, 0f, maxDims[1])
                for (tok in modToks) {
                    writeWireMod(
                        wb,
                        tok,
                        clickAction = {
                            ValueIntegerChangeActionOperation.apply(wb, hitVar, i + 1)
                        },
                    )
                }
                LayoutComponentContent.apply(wb, b.allocCompId())
                ContainerEnd.apply(wb)
                ContainerEnd.apply(wb)

                ContainerEnd.apply(wb) // wrapper content
                ContainerEnd.apply(wb) // wrapper
            }
        }

        val bytes = b.toBytes()
        val loaded = decodeDocument(bytes, docW, docH)
        val timeline = JSONArray()
        val checks = JSONArray()

        val initStep = paintStep("initial", frames = 2)
        timeline.put(initStep)
        executeTimelineStep(loaded, initStep)

        var stepIdx = 0
        for ((i, tc) in cases.withIndex()) {
            val parts = tc.spec.split("|")
            val probes =
                parts[3].split(";").map { p ->
                    p.split(",").let { it[0].toFloat() to it[1].toFloat() }
                }
            val expHits = tc.expected.split(";").map { it == "1" }
            val (ox, oy) = cellOrigins[i]
            for (pi in probes.indices) {
                val (px, py) = probes[pi]
                val sid = "step_${stepIdx++}"
                val step = clickStep(sid, ox + px, oy + py, "${tc.name}_p$pi")
                timeline.put(step)
                executeTimelineStep(loaded, step)
                val expVal = if (expHits[pi]) i + 1 else 0
                val actual = loaded.ctx.getInteger(hitVar)
                assertWithMessage("${tc.name} probe#$pi ($px,$py)").that(actual).isEqualTo(expVal)
                checks.put(intCheck(sid, "hit_target", expVal))
            }
        }

        val gold =
            buildGoldJson(
                name = name,
                description =
                    "Lean 4 compositional modifier-chain hit-testing oracles (${cases.size} " +
                        "vectors x 4 probes = $stepIdx clicks).",
                width = docW,
                height = docH,
                bytes = bytes,
                timeline = timeline,
                checks = checks,
            )
        return GoldBundle(name, gold.getString("description"), cases.size, gold)
    }

    private fun buildHitTestZOrderBatch(name: String, cases: List<OracleCase>): GoldBundle {
        val cols = 10
        val cellW = 200
        val cellH = 200
        val docW = cols * cellW
        val docH = ((cases.size + cols - 1) / cols) * cellH

        val b = DocBuilder(docW, docH)
        val wb = b.wb
        val hitVar = b.namedInt("hit_target", -1)
        val visConst =
            mapOf(
                Component.Visibility.INVISIBLE to b.intVar(Component.Visibility.INVISIBLE),
                Component.Visibility.GONE to b.intVar(Component.Visibility.GONE),
            )
        val cellOrigins = ArrayList<Pair<Float, Float>>(cases.size)

        b.rootBox {
            // Miss catcher
            BoxLayout.apply(wb, b.allocCompId(), -1, BoxLayout.START, BoxLayout.TOP)
            WidthModifierOperation.apply(
                wb,
                DimensionModifierOperation.Type.EXACT.ordinal,
                docW.toFloat(),
            )
            HeightModifierOperation.apply(
                wb,
                DimensionModifierOperation.Type.EXACT.ordinal,
                docH.toFloat(),
            )
            ClickModifierOperation.apply(wb)
            ValueIntegerChangeActionOperation.apply(wb, hitVar, 0)
            ContainerEnd.apply(wb)
            LayoutComponentContent.apply(wb, b.allocCompId())
            ContainerEnd.apply(wb)
            ContainerEnd.apply(wb)

            for ((i, tc) in cases.withIndex()) {
                val parts = tc.spec.split("|")
                val col = i % cols
                val row = i / cols
                val ox = (col * cellW).toFloat()
                val oy = (row * cellH).toFloat()
                cellOrigins.add(ox to oy)

                BoxLayout.apply(wb, b.allocCompId(), -1, BoxLayout.START, BoxLayout.TOP)
                PaddingModifierOperation.apply(wb, ox, oy, 0f, 0f)
                WidthModifierOperation.apply(
                    wb,
                    DimensionModifierOperation.Type.EXACT.ordinal,
                    cellW.toFloat(),
                )
                HeightModifierOperation.apply(
                    wb,
                    DimensionModifierOperation.Type.EXACT.ordinal,
                    cellH.toFloat(),
                )
                LayoutComponentContent.apply(wb, b.allocCompId())

                for (it in parts[2].split(";")) {
                    val f = it.split(",")
                    val leanId = f[0].toInt()
                    val cx = f[1].toFloat()
                    val cy = f[2].toFloat()
                    val cw = f[3].toFloat()
                    val ch = f[4].toFloat()
                    val z = f[5].toFloat()
                    val vis = parseVis(f[6])
                    val interactive = f[7] == "1"

                    BoxLayout.apply(wb, b.allocCompId(), -1, BoxLayout.START, BoxLayout.TOP)
                    if (cx > 0f || cy > 0f) {
                        PaddingModifierOperation.apply(wb, cx, cy, 0f, 0f)
                    }
                    WidthModifierOperation.apply(
                        wb,
                        DimensionModifierOperation.Type.EXACT.ordinal,
                        cw,
                    )
                    HeightModifierOperation.apply(
                        wb,
                        DimensionModifierOperation.Type.EXACT.ordinal,
                        ch,
                    )
                    ZIndexModifierOperation.apply(wb, z)
                    visConst[vis]?.let { ComponentVisibilityOperation.apply(wb, it) }
                    if (interactive) {
                        ClickModifierOperation.apply(wb)
                        ValueIntegerChangeActionOperation.apply(wb, hitVar, leanId)
                        ContainerEnd.apply(wb)
                    }
                    LayoutComponentContent.apply(wb, b.allocCompId())
                    ContainerEnd.apply(wb)
                    ContainerEnd.apply(wb)
                }

                ContainerEnd.apply(wb) // cell content
                ContainerEnd.apply(wb) // cell
            }
        }

        val bytes = b.toBytes()
        val loaded = decodeDocument(bytes, docW, docH)
        val timeline = JSONArray()
        val checks = JSONArray()

        val initStep = paintStep("initial", frames = 2)
        timeline.put(initStep)
        executeTimelineStep(loaded, initStep)

        for ((i, tc) in cases.withIndex()) {
            val probe = tc.spec.split("|")[1].split(",").map { it.toFloat() }
            val (ox, oy) = cellOrigins[i]
            val sid = "step_$i"
            val step = clickStep(sid, ox + probe[0], oy + probe[1], tc.name)
            timeline.put(step)
            executeTimelineStep(loaded, step)
            val expVal = if (tc.expected == "-") 0 else tc.expected.toInt()
            val actual = loaded.ctx.getInteger(hitVar)
            assertWithMessage("${tc.name} z-order hit").that(actual).isEqualTo(expVal)
            checks.put(intCheck(sid, "hit_target", expVal))
        }

        val gold =
            buildGoldJson(
                name = name,
                description =
                    "Lean 4 reverse z-index sibling hit-testing oracles (${cases.size} vectors).",
                width = docW,
                height = docH,
                bytes = bytes,
                timeline = timeline,
                checks = checks,
            )
        return GoldBundle(name, gold.getString("description"), cases.size, gold)
    }

    // -----------------------------------------------------------------------------------------
    // Category 6: DENSITY (80 vectors -> 4 files, grouped by density)
    // -----------------------------------------------------------------------------------------

    private fun generateDensityBundles(cases: List<OracleCase>): List<GoldBundle> {
        val byDensity =
            cases.groupBy { it.spec.split("|")[1] }.toSortedMap(compareBy { it.toFloat() })
        return byDensity.map { (dStr, list) ->
            val slug = dStr.replace(".", "_").let { if ("_" in it) it else "${it}_0" }
            buildDensityBatch("lean_density_$slug", dStr.toFloat(), list)
        }
    }

    private fun buildDensityBatch(
        name: String,
        density: Float,
        cases: List<OracleCase>,
    ): GoldBundle {
        val b =
            DocBuilder(
                1200,
                1200,
                density = density,
                densityBehavior = CoreDocument.DENSITY_BEHAVIOR_DP,
            )
        val wb = b.wb
        val visConst =
            mapOf(
                Component.Visibility.INVISIBLE to b.intVar(Component.Visibility.INVISIBLE),
                Component.Visibility.GONE to b.intVar(Component.Visibility.GONE),
            )

        data class DmRef(
            val tc: OracleCase,
            val boxId: Int,
            val markerId: Int,
            val rxName: String,
            val ryName: String,
            val rxVar: Int,
            val ryVar: Int,
        )
        data class DlRef(val tc: OracleCase, val containerId: Int, val childIds: Map<Int, Int>)

        val dmRefs = ArrayList<DmRef>()
        val dlRefs = ArrayList<DlRef>()

        val dmVarIds = HashMap<Int, Pair<Int, Int>>()
        for ((i, tc) in cases.withIndex()) {
            if (tc.spec.startsWith("DM|")) {
                dmVarIds[i] = b.namedFloat("dm${i}_rx") to b.namedFloat("dm${i}_ry")
            }
        }

        b.rootBox {
            for ((i, tc) in cases.withIndex()) {
                val parts = tc.spec.split("|")
                if (parts[0] == "DM") {
                    val maxDims = parts[2].split(",").map { it.toFloat() }
                    val modToks = parts[3].split(";")
                    val boxId = b.allocCompId()
                    BoxLayout.apply(wb, boxId, -1, BoxLayout.END, BoxLayout.BOTTOM)
                    WidthInModifierOperation.apply(wb, 0f, maxDims[0] / density)
                    HeightInModifierOperation.apply(wb, 0f, maxDims[1] / density)
                    for (m in modToks) writeWireMod(wb, m)
                    LayoutComponentContent.apply(wb, b.allocCompId())

                    val markerId = b.allocCompId()
                    BoxLayout.apply(wb, markerId, -1, BoxLayout.START, BoxLayout.TOP)
                    LayoutComponentContent.apply(wb, b.allocCompId())
                    ContainerEnd.apply(wb)
                    ContainerEnd.apply(wb)
                    ContainerEnd.apply(wb) // content
                    ContainerEnd.apply(wb) // box

                    val (rxVar, ryVar) = dmVarIds[i]!!
                    b.addComponentValue(ComponentValue.POS_ROOT_X, markerId, rxVar)
                    b.addComponentValue(ComponentValue.POS_ROOT_Y, markerId, ryVar)
                    dmRefs.add(DmRef(tc, boxId, markerId, "dm${i}_rx", "dm${i}_ry", rxVar, ryVar))
                } else {
                    val horiz = parts[2] == "H"
                    val maxDims = parts[3].split(",").map { it.toFloat() }
                    val (mainPos, spacedBy) = parseArrange(parts[4], horiz)
                    val crossPos = parseAlign(parts[5], !horiz)
                    val containerId = b.allocCompId()
                    if (horiz) {
                        RowLayout.apply(wb, containerId, -1, mainPos, crossPos, spacedBy)
                    } else {
                        ColumnLayout.apply(wb, containerId, -1, crossPos, mainPos, spacedBy)
                    }
                    WidthInModifierOperation.apply(wb, 0f, maxDims[0] / density)
                    HeightInModifierOperation.apply(wb, 0f, maxDims[1] / density)
                    LayoutComponentContent.apply(wb, b.allocCompId())
                    val childIds = LinkedHashMap<Int, Int>()
                    for (it in parts[6].split(";")) {
                        val f = it.split(",")
                        val leanId = f[0].toInt()
                        val iw = f[1].toFloat()
                        val ih = f[2].toFloat()
                        val wt = if (f[3] == "-") null else f[3].toFloat()
                        val vis = parseVis(f[4])
                        val cid = b.allocCompId()
                        childIds[leanId] = cid
                        BoxLayout.apply(wb, cid, -1, BoxLayout.START, BoxLayout.TOP)
                        if (horiz) {
                            if (wt != null) {
                                WidthModifierOperation.apply(
                                    wb,
                                    DimensionModifierOperation.Type.WEIGHT.ordinal,
                                    wt,
                                )
                            } else {
                                WidthModifierOperation.apply(
                                    wb,
                                    DimensionModifierOperation.Type.EXACT.ordinal,
                                    iw,
                                )
                            }
                            HeightModifierOperation.apply(
                                wb,
                                DimensionModifierOperation.Type.EXACT.ordinal,
                                ih,
                            )
                        } else {
                            WidthModifierOperation.apply(
                                wb,
                                DimensionModifierOperation.Type.EXACT.ordinal,
                                iw,
                            )
                            if (wt != null) {
                                HeightModifierOperation.apply(
                                    wb,
                                    DimensionModifierOperation.Type.WEIGHT.ordinal,
                                    wt,
                                )
                            } else {
                                HeightModifierOperation.apply(
                                    wb,
                                    DimensionModifierOperation.Type.EXACT.ordinal,
                                    ih,
                                )
                            }
                        }
                        visConst[vis]?.let { ComponentVisibilityOperation.apply(wb, it) }
                        LayoutComponentContent.apply(wb, b.allocCompId())
                        ContainerEnd.apply(wb)
                        ContainerEnd.apply(wb)
                    }
                    ContainerEnd.apply(wb)
                    ContainerEnd.apply(wb)
                    dlRefs.add(DlRef(tc, containerId, childIds))
                }
            }
        }

        val bytes = b.toBytes()
        val loaded = decodeDocument(bytes, 1200, 1200, density = density)
        val initStep = paintStep("initial", frames = 2)
        executeTimelineStep(loaded, initStep)

        val checks = JSONArray()
        checks.put(
            treeCheck("initial", extractTree(loaded.doc, hostRootSize(loaded.doc, loaded.ctx)))
        )

        for (ref in dmRefs) {
            val exp = ref.tc.expected.split(",").map { it.toFloat() }
            val box = loaded.doc.getComponent(ref.boxId)!!
            val marker = loaded.doc.getComponent(ref.markerId)!!
            val ctx = "${ref.tc.name} [${ref.tc.spec}]"
            assertWithMessage("$ctx w").that(box.width).isWithin(TOL).of(exp[0])
            assertWithMessage("$ctx h").that(box.height).isWithin(TOL).of(exp[1])
            assertWithMessage("$ctx contentW").that(marker.x).isWithin(TOL).of(exp[2])
            assertWithMessage("$ctx contentH").that(marker.y).isWithin(TOL).of(exp[3])
            val expRx = exp[4] + exp[2]
            val expRy = exp[5] + exp[3]
            assertWithMessage("$ctx originX+contentW")
                .that(loaded.ctx.getFloat(ref.rxVar))
                .isWithin(TOL)
                .of(expRx)
            assertWithMessage("$ctx originY+contentH")
                .that(loaded.ctx.getFloat(ref.ryVar))
                .isWithin(TOL)
                .of(expRy)
            checks.put(floatCheck("initial", ref.rxName, expRx.toDouble()))
            checks.put(floatCheck("initial", ref.ryName, expRy.toDouble()))
        }
        for (ref in dlRefs) {
            val container = loaded.doc.getComponent(ref.containerId)!!
            val expParts = ref.tc.expected.split("|")
            val expSize = expParts[0].split(",").map { it.toFloat() }
            val ctx = "${ref.tc.name} [${ref.tc.spec}]"
            assertWithMessage("$ctx w").that(container.width).isWithin(TOL).of(expSize[0])
            assertWithMessage("$ctx h").that(container.height).isWithin(TOL).of(expSize[1])
            val expById = HashMap<Int, List<String>>()
            if (expParts[1].isNotEmpty()) {
                for (entry in expParts[1].split(";")) {
                    val ec = entry.split(":")
                    expById[ec[0].toInt()] = ec[1].split(",")
                }
            }
            for ((leanId, cid) in ref.childIds) {
                val ch = loaded.doc.getComponent(cid)!!
                val ef = expById[leanId]
                if (ef == null) {
                    assertWithMessage("$ctx child#$leanId gone").that(ch.isGone).isTrue()
                } else {
                    assertVis("$ctx child#$leanId", ch, parseVis(ef[4]))
                    assertWithMessage("$ctx child#$leanId x")
                        .that(ch.x)
                        .isWithin(TOL)
                        .of(ef[0].toFloat())
                    assertWithMessage("$ctx child#$leanId y")
                        .that(ch.y)
                        .isWithin(TOL)
                        .of(ef[1].toFloat())
                    assertWithMessage("$ctx child#$leanId w")
                        .that(ch.width)
                        .isWithin(TOL)
                        .of(ef[2].toFloat())
                    assertWithMessage("$ctx child#$leanId h")
                        .that(ch.height)
                        .isWithin(TOL)
                        .of(ef[3].toFloat())
                }
            }
        }

        val gold =
            buildGoldJson(
                name = name,
                description =
                    "Lean 4 DP density-scaling oracles at density=${density}x (${cases.size} " +
                        "vectors: DP modifier chains + DP Row/Column layouts).",
                width = 1200,
                height = 1200,
                density = density,
                bytes = bytes,
                timeline = JSONArray().put(initStep),
                checks = checks,
            )
        return GoldBundle(name, gold.getString("description"), cases.size, gold)
    }

    // -----------------------------------------------------------------------------------------
    // Category 7: NESTED (70 vectors -> 2 files)
    // -----------------------------------------------------------------------------------------

    private fun generateNestedBundles(cases: List<OracleCase>): List<GoldBundle> {
        val colOfRows = cases.filter { it.spec.startsWith("V|") }
        val rowOfCols = cases.filter { it.spec.startsWith("H|") }
        return listOf(
            buildNestedBatch("lean_nested_column_of_rows", colOfRows, outerHoriz = false),
            buildNestedBatch("lean_nested_row_of_columns", rowOfCols, outerHoriz = true),
        )
    }

    private fun buildNestedBatch(
        name: String,
        cases: List<OracleCase>,
        outerHoriz: Boolean,
    ): GoldBundle {
        val innerHoriz = !outerHoriz
        val b = DocBuilder(1000, 1000)
        val wb = b.wb
        val visConst =
            mapOf(
                Component.Visibility.INVISIBLE to b.intVar(Component.Visibility.INVISIBLE),
                Component.Visibility.GONE to b.intVar(Component.Visibility.GONE),
            )
        data class Ref(
            val tc: OracleCase,
            val outerId: Int,
            val midIds: Map<Int, Int>,
            val leafIdsByMid: Map<Int, Map<Int, Int>>,
        )
        val refs = ArrayList<Ref>(cases.size)

        b.rootBox {
            for (tc in cases) {
                val parts = tc.spec.split("|")
                val outerMax = parts[1].split(",").map { it.toFloat() }
                val outerPad = parts[2].toFloat()
                val (outerMain, outerSp) = parseArrange(parts[3], outerHoriz)
                val outerCross = parseAlign(parts[4], !outerHoriz)

                val outerId = b.allocCompId()
                if (outerHoriz) {
                    RowLayout.apply(wb, outerId, -1, outerMain, outerCross, outerSp)
                } else {
                    ColumnLayout.apply(wb, outerId, -1, outerCross, outerMain, outerSp)
                }
                WidthInModifierOperation.apply(wb, 0f, outerMax[0])
                HeightInModifierOperation.apply(wb, 0f, outerMax[1])
                if (outerPad > 0f) {
                    PaddingModifierOperation.apply(wb, outerPad, outerPad, outerPad, outerPad)
                }
                LayoutComponentContent.apply(wb, b.allocCompId())

                val midIds = LinkedHashMap<Int, Int>()
                val leafIdsByMid = LinkedHashMap<Int, Map<Int, Int>>()
                for (midSpec in parts[5].split(";")) {
                    val mpParts = midSpec.split("@")
                    val mf = mpParts[0].split(",")
                    val midLeanId = mf[0].toInt()
                    val midPad = mf[1].toFloat()
                    val (midMain, midSp) = parseArrange(mf[2], innerHoriz)
                    val midCross = parseAlign(mf[3], !innerHoriz)
                    val midVis = parseVis(mf[4])

                    val midCompId = b.allocCompId()
                    midIds[midLeanId] = midCompId
                    if (innerHoriz) {
                        RowLayout.apply(wb, midCompId, -1, midMain, midCross, midSp)
                    } else {
                        ColumnLayout.apply(wb, midCompId, -1, midCross, midMain, midSp)
                    }
                    if (midPad > 0f) {
                        PaddingModifierOperation.apply(wb, midPad, midPad, midPad, midPad)
                    }
                    visConst[midVis]?.let { ComponentVisibilityOperation.apply(wb, it) }
                    LayoutComponentContent.apply(wb, b.allocCompId())

                    val leaves = LinkedHashMap<Int, Int>()
                    for (leafSpec in mpParts[1].split("/")) {
                        val lf = leafSpec.split(",")
                        val lLeanId = lf[0].toInt()
                        val lCompId = b.allocCompId()
                        leaves[lLeanId] = lCompId
                        BoxLayout.apply(wb, lCompId, -1, BoxLayout.START, BoxLayout.TOP)
                        WidthModifierOperation.apply(
                            wb,
                            DimensionModifierOperation.Type.EXACT.ordinal,
                            lf[1].toFloat(),
                        )
                        HeightModifierOperation.apply(
                            wb,
                            DimensionModifierOperation.Type.EXACT.ordinal,
                            lf[2].toFloat(),
                        )
                        visConst[parseVis(lf[3])]?.let {
                            ComponentVisibilityOperation.apply(wb, it)
                        }
                        LayoutComponentContent.apply(wb, b.allocCompId())
                        ContainerEnd.apply(wb)
                        ContainerEnd.apply(wb)
                    }
                    leafIdsByMid[midLeanId] = leaves
                    ContainerEnd.apply(wb) // mid content
                    ContainerEnd.apply(wb) // mid
                }
                ContainerEnd.apply(wb) // outer content
                ContainerEnd.apply(wb) // outer
                refs.add(Ref(tc, outerId, midIds, leafIdsByMid))
            }
        }

        val bytes = b.toBytes()
        val loaded = decodeDocument(bytes, 1000, 1000)
        val initStep = paintStep("initial", frames = 2)
        executeTimelineStep(loaded, initStep)

        for (ref in refs) {
            val expParts = ref.tc.expected.split("|")
            val expOuter = expParts[0].split(",").map { it.toFloat() }
            val outer = loaded.doc.getComponent(ref.outerId)!!
            val ctx = "${ref.tc.name} [${ref.tc.spec}]"
            assertWithMessage("$ctx outer.w").that(outer.width).isWithin(TOL).of(expOuter[0])
            assertWithMessage("$ctx outer.h").that(outer.height).isWithin(TOL).of(expOuter[1])

            val expMids = HashMap<Int, List<String>>()
            if (expParts[1].isNotEmpty()) {
                for (entry in expParts[1].split(";")) {
                    val ec = entry.split(":")
                    expMids[ec[0].toInt()] = ec[1].split(",")
                }
            }
            val expLeaves = HashMap<Int, List<String>>()
            if (expParts[2].isNotEmpty()) {
                for (entry in expParts[2].split(";")) {
                    val ec = entry.split(":")
                    expLeaves[ec[0].toInt()] = ec[1].split(",")
                }
            }
            for ((midLeanId, midCompId) in ref.midIds) {
                val mid = loaded.doc.getComponent(midCompId)!!
                val ef = expMids[midLeanId]
                if (ef == null) {
                    assertWithMessage("$ctx mid#$midLeanId gone").that(mid.isGone).isTrue()
                } else {
                    assertVis("$ctx mid#$midLeanId", mid, parseVis(ef[4]))
                    assertWithMessage("$ctx mid#$midLeanId x")
                        .that(mid.x)
                        .isWithin(TOL)
                        .of(ef[0].toFloat())
                    assertWithMessage("$ctx mid#$midLeanId y")
                        .that(mid.y)
                        .isWithin(TOL)
                        .of(ef[1].toFloat())
                    assertWithMessage("$ctx mid#$midLeanId w")
                        .that(mid.width)
                        .isWithin(TOL)
                        .of(ef[2].toFloat())
                    assertWithMessage("$ctx mid#$midLeanId h")
                        .that(mid.height)
                        .isWithin(TOL)
                        .of(ef[3].toFloat())
                    for ((lLeanId, lCompId) in ref.leafIdsByMid[midLeanId].orEmpty()) {
                        val lf = loaded.doc.getComponent(lCompId)!!
                        val lef = expLeaves[lLeanId]
                        if (lef == null) {
                            assertWithMessage("$ctx leaf#$lLeanId gone").that(lf.isGone).isTrue()
                        } else {
                            assertVis("$ctx leaf#$lLeanId", lf, parseVis(lef[4]))
                            assertWithMessage("$ctx leaf#$lLeanId x")
                                .that(lf.x)
                                .isWithin(TOL)
                                .of(lef[0].toFloat())
                            assertWithMessage("$ctx leaf#$lLeanId y")
                                .that(lf.y)
                                .isWithin(TOL)
                                .of(lef[1].toFloat())
                            assertWithMessage("$ctx leaf#$lLeanId w")
                                .that(lf.width)
                                .isWithin(TOL)
                                .of(lef[2].toFloat())
                            assertWithMessage("$ctx leaf#$lLeanId h")
                                .that(lf.height)
                                .isWithin(TOL)
                                .of(lef[3].toFloat())
                        }
                    }
                }
            }
        }

        val kindLabel = if (outerHoriz) "Row-of-Columns" else "Column-of-Rows"
        val gold =
            buildGoldJson(
                name = name,
                description = "Lean 4 two-level nested $kindLabel oracles (${cases.size} vectors).",
                width = 1000,
                height = 1000,
                bytes = bytes,
                timeline = JSONArray().put(initStep),
                checks =
                    JSONArray()
                        .put(
                            treeCheck(
                                "initial",
                                extractTree(loaded.doc, hostRootSize(loaded.doc, loaded.ctx)),
                            )
                        ),
            )
        return GoldBundle(name, gold.getString("description"), cases.size, gold)
    }

    // -----------------------------------------------------------------------------------------
    // Category 8: BOX (100 vectors -> 1 file)
    // -----------------------------------------------------------------------------------------

    private fun generateBoxBundle(cases: List<OracleCase>): GoldBundle {
        val b = DocBuilder(1000, 1000)
        val wb = b.wb
        val visConst =
            mapOf(
                Component.Visibility.INVISIBLE to b.intVar(Component.Visibility.INVISIBLE),
                Component.Visibility.GONE to b.intVar(Component.Visibility.GONE),
            )
        data class Ref(val tc: OracleCase, val boxId: Int, val childIds: Map<Int, Int>)
        val refs = ArrayList<Ref>(cases.size)

        b.rootBox {
            for (tc in cases) {
                val parts = tc.spec.split("|")
                val bounds = parts[0].split(",").map { it.toFloat() }
                val alignParts = parts[1].split(",")
                val hAlign = parseAlign(alignParts[0], horiz = true)
                val vAlign = parseAlign(alignParts[1], horiz = false)
                val boxId = b.allocCompId()
                BoxLayout.apply(wb, boxId, -1, hAlign, vAlign)
                WidthInModifierOperation.apply(wb, bounds[0], bounds[1])
                HeightInModifierOperation.apply(wb, bounds[2], bounds[3])
                LayoutComponentContent.apply(wb, b.allocCompId())

                val childIds = LinkedHashMap<Int, Int>()
                for (it in parts[2].split(";")) {
                    val f = it.split(",")
                    val leanId = f[0].toInt()
                    val iw = f[1].toFloat()
                    val ih = f[2].toFloat()
                    val fw = if (f[3] == "-") null else f[3].toFloat()
                    val fh = if (f[4] == "-") null else f[4].toFloat()
                    val vis = parseVis(f[5])
                    val cid = b.allocCompId()
                    childIds[leanId] = cid
                    BoxLayout.apply(wb, cid, -1, BoxLayout.START, BoxLayout.TOP)
                    if (fw != null) {
                        WidthModifierOperation.apply(
                            wb,
                            DimensionModifierOperation.Type.FILL.ordinal,
                            fw,
                        )
                    } else {
                        WidthModifierOperation.apply(
                            wb,
                            DimensionModifierOperation.Type.EXACT.ordinal,
                            iw,
                        )
                    }
                    if (fh != null) {
                        HeightModifierOperation.apply(
                            wb,
                            DimensionModifierOperation.Type.FILL.ordinal,
                            fh,
                        )
                    } else {
                        HeightModifierOperation.apply(
                            wb,
                            DimensionModifierOperation.Type.EXACT.ordinal,
                            ih,
                        )
                    }
                    visConst[vis]?.let { ComponentVisibilityOperation.apply(wb, it) }
                    LayoutComponentContent.apply(wb, b.allocCompId())
                    ContainerEnd.apply(wb)
                    ContainerEnd.apply(wb)
                }
                ContainerEnd.apply(wb)
                ContainerEnd.apply(wb)
                refs.add(Ref(tc, boxId, childIds))
            }
        }

        val bytes = b.toBytes()
        val loaded = decodeDocument(bytes, 1000, 1000)
        val initStep = paintStep("initial", frames = 2)
        executeTimelineStep(loaded, initStep)

        for (ref in refs) {
            val box = loaded.doc.getComponent(ref.boxId)!!
            val expParts = ref.tc.expected.split("|")
            val expSize = expParts[0].split(",").map { it.toFloat() }
            val ctx = "${ref.tc.name} [${ref.tc.spec}]"
            assertWithMessage("$ctx w").that(box.width).isWithin(TOL).of(expSize[0])
            assertWithMessage("$ctx h").that(box.height).isWithin(TOL).of(expSize[1])
            val expById = HashMap<Int, List<String>>()
            if (expParts[1].isNotEmpty()) {
                for (entry in expParts[1].split(";")) {
                    val ec = entry.split(":")
                    expById[ec[0].toInt()] = ec[1].split(",")
                }
            }
            for ((leanId, cid) in ref.childIds) {
                val ch = loaded.doc.getComponent(cid)!!
                val ef = expById[leanId]
                if (ef == null) {
                    assertWithMessage("$ctx child#$leanId gone").that(ch.isGone).isTrue()
                } else {
                    assertVis("$ctx child#$leanId", ch, parseVis(ef[4]))
                    assertWithMessage("$ctx child#$leanId x")
                        .that(ch.x)
                        .isWithin(TOL)
                        .of(ef[0].toFloat())
                    assertWithMessage("$ctx child#$leanId y")
                        .that(ch.y)
                        .isWithin(TOL)
                        .of(ef[1].toFloat())
                    assertWithMessage("$ctx child#$leanId w")
                        .that(ch.width)
                        .isWithin(TOL)
                        .of(ef[2].toFloat())
                    assertWithMessage("$ctx child#$leanId h")
                        .that(ch.height)
                        .isWithin(TOL)
                        .of(ef[3].toFloat())
                }
            }
        }

        val gold =
            buildGoldJson(
                name = "lean_box",
                description =
                    "Lean 4 BoxLayout 9-way alignment, fractional fillMax*, and visibility " +
                        "oracles (${cases.size} vectors).",
                width = 1000,
                height = 1000,
                bytes = bytes,
                timeline = JSONArray().put(initStep),
                checks =
                    JSONArray()
                        .put(
                            treeCheck(
                                "initial",
                                extractTree(loaded.doc, hostRootSize(loaded.doc, loaded.ctx)),
                            )
                        ),
            )
        return GoldBundle("lean_box", gold.getString("description"), cases.size, gold)
    }

    // -----------------------------------------------------------------------------------------
    // Category 9: FLOW (150 vectors -> 2 files)
    // -----------------------------------------------------------------------------------------

    private fun generateFlowBundles(cases: List<OracleCase>): List<GoldBundle> {
        val half = cases.size / 2
        return listOf(
            buildFlowBatch("lean_flow_0", cases.subList(0, half)),
            buildFlowBatch("lean_flow_1", cases.subList(half, cases.size)),
        )
    }

    private fun buildFlowBatch(name: String, cases: List<OracleCase>): GoldBundle {
        val b = DocBuilder(1000, 1000)
        val wb = b.wb
        val visConst =
            mapOf(
                Component.Visibility.INVISIBLE to b.intVar(Component.Visibility.INVISIBLE),
                Component.Visibility.GONE to b.intVar(Component.Visibility.GONE),
            )
        data class Ref(val tc: OracleCase, val flowId: Int, val childIds: Map<Int, Int>)
        val refs = ArrayList<Ref>(cases.size)

        b.rootBox {
            for (tc in cases) {
                val parts = tc.spec.split("|")
                val bounds = parts[0].split(",").map { it.toFloat() }
                val (hPos, spacedBy) = parseArrange(parts[1], horiz = true)
                val vPos = parseAlign(parts[2], horiz = false)
                val limits = parts[3].split(",").map { it.toInt() }
                val flowId = b.allocCompId()
                FlowLayout.apply(wb, flowId, -1, hPos, vPos, spacedBy, limits[0], limits[1])
                WidthInModifierOperation.apply(wb, bounds[0], bounds[1])
                HeightInModifierOperation.apply(wb, bounds[2], bounds[3])
                LayoutComponentContent.apply(wb, b.allocCompId())

                val childIds = LinkedHashMap<Int, Int>()
                for (it in parts[4].split(";")) {
                    val f = it.split(",")
                    val leanId = f[0].toInt()
                    val iw = f[1].toFloat()
                    val ih = f[2].toFloat()
                    val wt = if (f[3] == "-") null else f[3].toFloat()
                    val minW = if (f[4] == "-") null else f[4].toFloat()
                    val vis = parseVis(f[5])
                    val cid = b.allocCompId()
                    childIds[leanId] = cid
                    BoxLayout.apply(wb, cid, -1, BoxLayout.START, BoxLayout.TOP)
                    if (wt != null) {
                        WidthModifierOperation.apply(
                            wb,
                            DimensionModifierOperation.Type.WEIGHT.ordinal,
                            wt,
                        )
                        if (minW != null) WidthInModifierOperation.apply(wb, minW, -1f)
                    } else {
                        WidthModifierOperation.apply(
                            wb,
                            DimensionModifierOperation.Type.EXACT.ordinal,
                            iw,
                        )
                    }
                    HeightModifierOperation.apply(
                        wb,
                        DimensionModifierOperation.Type.EXACT.ordinal,
                        ih,
                    )
                    visConst[vis]?.let { ComponentVisibilityOperation.apply(wb, it) }
                    LayoutComponentContent.apply(wb, b.allocCompId())
                    ContainerEnd.apply(wb)
                    ContainerEnd.apply(wb)
                }
                ContainerEnd.apply(wb)
                ContainerEnd.apply(wb)
                refs.add(Ref(tc, flowId, childIds))
            }
        }

        val bytes = b.toBytes()
        val loaded = decodeDocument(bytes, 1000, 1000)
        val initStep = paintStep("initial", frames = 2)
        executeTimelineStep(loaded, initStep)

        for (ref in refs) {
            val flow = loaded.doc.getComponent(ref.flowId)!!
            val expParts = ref.tc.expected.split("|")
            val expSize = expParts[0].split(",").map { it.toFloat() }
            val ctx = "${ref.tc.name} [${ref.tc.spec}]"
            assertWithMessage("$ctx w").that(flow.width).isWithin(TOL).of(expSize[0])
            assertWithMessage("$ctx h").that(flow.height).isWithin(TOL).of(expSize[1])
            val expById = HashMap<Int, List<String>>()
            if (expParts[1].isNotEmpty()) {
                for (entry in expParts[1].split(";")) {
                    val ec = entry.split(":")
                    expById[ec[0].toInt()] = ec[1].split(",")
                }
            }
            for ((leanId, cid) in ref.childIds) {
                val ch = loaded.doc.getComponent(cid)!!
                val ef = expById[leanId]
                if (ef == null) {
                    assertWithMessage("$ctx child#$leanId gone").that(ch.isGone).isTrue()
                } else {
                    assertVis("$ctx child#$leanId", ch, parseVis(ef[4]))
                    assertWithMessage("$ctx child#$leanId x")
                        .that(ch.x)
                        .isWithin(TOL)
                        .of(ef[0].toFloat())
                    assertWithMessage("$ctx child#$leanId y")
                        .that(ch.y)
                        .isWithin(TOL)
                        .of(ef[1].toFloat())
                    assertWithMessage("$ctx child#$leanId w")
                        .that(ch.width)
                        .isWithin(TOL)
                        .of(ef[2].toFloat())
                    assertWithMessage("$ctx child#$leanId h")
                        .that(ch.height)
                        .isWithin(TOL)
                        .of(ef[3].toFloat())
                }
            }
        }

        val gold =
            buildGoldJson(
                name = name,
                description =
                    "Lean 4 FlowLayout multi-row wrapping, maxItemsInEachRow, maxLines, weights, " +
                        "and spacing oracles (${cases.size} vectors: ${cases.first().name}..${cases.last().name}).",
                width = 1000,
                height = 1000,
                bytes = bytes,
                timeline = JSONArray().put(initStep),
                checks =
                    JSONArray()
                        .put(
                            treeCheck(
                                "initial",
                                extractTree(loaded.doc, hostRootSize(loaded.doc, loaded.ctx)),
                            )
                        ),
            )
        return GoldBundle(name, gold.getString("description"), cases.size, gold)
    }

    // -----------------------------------------------------------------------------------------
    // Category 10: DRAW_FRAMES (100 vectors -> 1 file)
    // -----------------------------------------------------------------------------------------

    private fun generateDrawFramesBundle(cases: List<OracleCase>): GoldBundle {
        val b = DocBuilder(1000, 1000)
        val wb = b.wb
        data class Ref(val tc: OracleCase, val boxId: Int)
        val refs = ArrayList<Ref>(cases.size)

        b.rootBox {
            for (tc in cases) {
                val parts = tc.spec.split("|")
                val maxDims = parts[0].split(",").map { it.toFloat() }
                val childDims = parts[1].split(",").map { it.toFloat() }
                val modToks = parts[2].split(";")
                val boxId = b.allocCompId()
                BoxLayout.apply(wb, boxId, -1, BoxLayout.START, BoxLayout.TOP)
                WidthInModifierOperation.apply(wb, 0f, maxDims[0])
                HeightInModifierOperation.apply(wb, 0f, maxDims[1])
                for (m in modToks) writeWireMod(wb, m)
                LayoutComponentContent.apply(wb, b.allocCompId())
                if (childDims[0] > 0f || childDims[1] > 0f) {
                    BoxLayout.apply(wb, b.allocCompId(), -1, BoxLayout.START, BoxLayout.TOP)
                    WidthModifierOperation.apply(
                        wb,
                        DimensionModifierOperation.Type.EXACT.ordinal,
                        childDims[0],
                    )
                    HeightModifierOperation.apply(
                        wb,
                        DimensionModifierOperation.Type.EXACT.ordinal,
                        childDims[1],
                    )
                    LayoutComponentContent.apply(wb, b.allocCompId())
                    ContainerEnd.apply(wb)
                    ContainerEnd.apply(wb)
                }
                ContainerEnd.apply(wb)
                ContainerEnd.apply(wb)
                refs.add(Ref(tc, boxId))
            }
        }

        val bytes = b.toBytes()
        val loaded = decodeDocument(bytes, 1000, 1000)
        val initStep = paintStep("initial", frames = 2)
        executeTimelineStep(loaded, initStep)

        val pc = loaded.ctx.recPaintContext
        for (ref in refs) {
            val box = loaded.doc.getComponent(ref.boxId) as LayoutComponent
            val expParts = ref.tc.expected.split("|")
            val expOuter = expParts[0].split(",").map { it.toFloat() }
            val ctx = "${ref.tc.name} [${ref.tc.spec}]"
            assertWithMessage("$ctx outer.w").that(box.width).isWithin(TOL).of(expOuter[0])
            assertWithMessage("$ctx outer.h").that(box.height).isWithin(TOL).of(expOuter[1])

            // Directly verify every recorded decorator drawRect frame against Lean
            pc.resetRecording()
            pc.recordDraws = true
            box.componentModifiers.paint(pc)
            pc.recordDraws = false
            val expRects =
                if (expParts[1].isEmpty()) {
                    emptyList()
                } else {
                    expParts[1].split(";").map {
                        val kv = it.split(":")
                        kv[0].toInt() to kv[1].split(",").map { n -> n.toFloat() }
                    }
                }
            assertWithMessage("$ctx drawRect count")
                .that(pc.recordedRects.size)
                .isEqualTo(expRects.size)
            for (i in expRects.indices) {
                val act = pc.recordedRects[i]
                val actTag = pc.recordedRectTags[i]
                val (expTag, exp) = expRects[i]
                assertWithMessage("$ctx rect#$i tag").that(actTag).isEqualTo(expTag)
                assertWithMessage("$ctx rect#$i x").that(act[0]).isWithin(TOL).of(exp[0])
                assertWithMessage("$ctx rect#$i y").that(act[1]).isWithin(TOL).of(exp[1])
                assertWithMessage("$ctx rect#$i w").that(act[2]).isWithin(TOL).of(exp[2])
                assertWithMessage("$ctx rect#$i h").that(act[3]).isWithin(TOL).of(exp[3])
            }
            assertWithMessage("$ctx translate X balanced").that(pc.tx).isWithin(TOL).of(0f)
            assertWithMessage("$ctx translate Y balanced").that(pc.ty).isWithin(TOL).of(0f)
            assertWithMessage("$ctx save/restore balanced").that(pc.saveDepth).isEqualTo(0)
            assertWithMessage("$ctx savePaint/restorePaint balanced")
                .that(pc.savePaintDepth)
                .isEqualTo(0)
        }

        val gold =
            buildGoldJson(
                name = "lean_draw_frames",
                description =
                    "Lean 4 paint-phase compositional decorator frame oracles (${cases.size} vectors).",
                width = 1000,
                height = 1000,
                bytes = bytes,
                timeline = JSONArray().put(initStep),
                checks =
                    JSONArray()
                        .put(
                            treeCheck(
                                "initial",
                                extractTree(loaded.doc, hostRootSize(loaded.doc, loaded.ctx)),
                            )
                        ),
                unasserted =
                    listOf(
                        UnassertedEntry(
                            "decorator_draw_rects",
                            "per-modifier intermediate drawRect coordinates (x,y,w,h) have no v2 scalar probe; outer bounds are asserted in tree and all drawRect frames are verified directly against Lean by JVM wire test",
                        )
                    ),
            )
        return GoldBundle("lean_draw_frames", gold.getString("description"), cases.size, gold)
    }

    // -----------------------------------------------------------------------------------------
    // Category 11: SCROLL (50 vectors -> 1 file)
    // -----------------------------------------------------------------------------------------

    private fun generateScrollBundle(cases: List<OracleCase>): GoldBundle {
        val b = DocBuilder(1000, 1000)
        val wb = b.wb
        data class Ref(
            val tc: OracleCase,
            val boxId: Int,
            val maxName: String,
            val contentName: String,
            val maxVar: Int,
            val contentVar: Int,
        )
        val vars =
            cases.indices.map { i ->
                b.namedFloat("s${i}_max") to b.namedFloat("s${i}_content")
            }
        val refs = ArrayList<Ref>(cases.size)

        b.rootBox {
            for ((i, tc) in cases.withIndex()) {
                val parts = tc.spec.split("|")
                val maxDims = parts[1].split(",").map { it.toFloat() }
                val childDims = parts[2].split(",").map { it.toFloat() }
                val modToks = parts[3].split(";")
                val (maxVar, contentVar) = vars[i]
                val boxId = b.allocCompId()
                BoxLayout.apply(wb, boxId, -1, BoxLayout.START, BoxLayout.TOP)
                WidthInModifierOperation.apply(wb, 0f, maxDims[0])
                HeightInModifierOperation.apply(wb, 0f, maxDims[1])
                for (m in modToks) writeWireMod(
                    wb,
                    m,
                    scrollMaxVarId = maxVar,
                    scrollContentVarId = contentVar,
                )
                LayoutComponentContent.apply(wb, b.allocCompId())

                BoxLayout.apply(wb, b.allocCompId(), -1, BoxLayout.START, BoxLayout.TOP)
                WidthModifierOperation.apply(
                    wb,
                    DimensionModifierOperation.Type.EXACT.ordinal,
                    childDims[0],
                )
                HeightModifierOperation.apply(
                    wb,
                    DimensionModifierOperation.Type.EXACT.ordinal,
                    childDims[1],
                )
                LayoutComponentContent.apply(wb, b.allocCompId())
                ContainerEnd.apply(wb)
                ContainerEnd.apply(wb)

                ContainerEnd.apply(wb)
                ContainerEnd.apply(wb)
                refs.add(Ref(tc, boxId, "s${i}_max", "s${i}_content", maxVar, contentVar))
            }
        }

        val bytes = b.toBytes()
        val loaded = decodeDocument(bytes, 1000, 1000)
        val initStep = paintStep("initial", frames = 2)
        executeTimelineStep(loaded, initStep)

        val checks = JSONArray()
        checks.put(
            treeCheck("initial", extractTree(loaded.doc, hostRootSize(loaded.doc, loaded.ctx)))
        )
        for (ref in refs) {
            val exp = ref.tc.expected.split(",").map { it.toFloat() }
            val box = loaded.doc.getComponent(ref.boxId)!!
            val ctx = "${ref.tc.name} [${ref.tc.spec}]"
            assertWithMessage("$ctx host.w").that(box.width).isWithin(TOL).of(exp[0])
            assertWithMessage("$ctx host.h").that(box.height).isWithin(TOL).of(exp[1])
            assertWithMessage("$ctx scrollMax")
                .that(loaded.ctx.getFloat(ref.maxVar))
                .isWithin(TOL)
                .of(exp[2])
            assertWithMessage("$ctx contentDim")
                .that(loaded.ctx.getFloat(ref.contentVar))
                .isWithin(TOL)
                .of(exp[3])
            checks.put(floatCheck("initial", ref.maxName, exp[2].toDouble()))
            checks.put(floatCheck("initial", ref.contentName, exp[3].toDouble()))
        }

        val gold =
            buildGoldJson(
                name = "lean_scroll",
                description =
                    "Lean 4 single-pass scroll overflow & content dimension oracles (${cases.size} " +
                        "vectors). Verifies host (w, h) in tree and scrollMax/contentDim via float probes.",
                width = 1000,
                height = 1000,
                bytes = bytes,
                timeline = JSONArray().put(initStep),
                checks = checks,
            )
        return GoldBundle("lean_scroll", gold.getString("description"), cases.size, gold)
    }

    // -----------------------------------------------------------------------------------------
    // Category 12: STATE_TRANSITION (100 vectors -> 2 files: F + M)
    // -----------------------------------------------------------------------------------------

    private fun generateStateTransitionBundles(cases: List<OracleCase>): List<GoldBundle> {
        val first = cases.filter { it.spec.startsWith("F|") }
        val multi = cases.filter { it.spec.startsWith("M|") }
        return listOf(
            buildStateFirstBatch("lean_state_transition_first", first),
            buildStateMultiBatch("lean_state_transition_multi", multi),
        )
    }

    private fun emitStatePane(
        b: DocBuilder,
        cw: Float,
        ch: Float,
        paneSpec: String,
        sharedAnimId: Int,
        dur: Float,
    ): Int {
        val wb = b.wb
        val ps = paneSpec.split(",")
        val hAlign = parseAlign(ps[0], horiz = true)
        val vAlign = parseAlign(ps[1], horiz = false)
        BoxLayout.apply(wb, b.allocCompId(), -1, hAlign, vAlign)
        WidthModifierOperation.apply(wb, DimensionModifierOperation.Type.EXACT.ordinal, cw)
        HeightModifierOperation.apply(wb, DimensionModifierOperation.Type.EXACT.ordinal, ch)
        LayoutComponentContent.apply(wb, b.allocCompId())

        val childId = b.allocCompId()
        BoxLayout.apply(wb, childId, sharedAnimId, BoxLayout.START, BoxLayout.TOP)
        b.writeAnimSpec(animId = sharedAnimId, motDur = dur, visDur = dur)
        WidthModifierOperation.apply(
            wb,
            DimensionModifierOperation.Type.EXACT.ordinal,
            ps[2].toFloat(),
        )
        HeightModifierOperation.apply(
            wb,
            DimensionModifierOperation.Type.EXACT.ordinal,
            ps[3].toFloat(),
        )
        LayoutComponentContent.apply(wb, b.allocCompId())
        ContainerEnd.apply(wb)
        ContainerEnd.apply(wb)

        ContainerEnd.apply(wb) // pane content
        ContainerEnd.apply(wb) // pane
        return childId
    }

    private fun buildStateFirstBatch(name: String, cases: List<OracleCase>): GoldBundle {
        val b = DocBuilder(1000, 1000)
        val wb = b.wb
        data class Ref(
            val idx: Int,
            val tc: OracleCase,
            val stateVar: Int,
            val box1Id: Int,
            val tSwitch: Long,
            val tMid: Long,
            val tDone: Long,
            val xName: String,
            val yName: String,
            val wName: String,
            val hName: String,
            val xVar: Int,
            val yVar: Int,
            val wVar: Int,
            val hVar: Int,
        )

        val stateVars = IntArray(cases.size) { b.intVar(0) }
        val compVars =
            cases.indices.map { i ->
                intArrayOf(
                    b.namedFloat("sf${i}_x"),
                    b.namedFloat("sf${i}_y"),
                    b.namedFloat("sf${i}_w"),
                    b.namedFloat("sf${i}_h"),
                )
            }
        val switchTimes = TreeSet<Long>()
        val allTimes = TreeSet<Long>()
        for (tc in cases) {
            val times = tc.spec.split("|")[4].split(",").map { it.toFloat().toLong() }
            switchTimes.add(times[1])
            allTimes.add(times[1])
            allTimes.add(times[2])
            allTimes.add(times[3])
        }

        val refs = ArrayList<Ref>(cases.size)
        val btnCoords = HashMap<Long, Pair<Float, Float>>()

        b.rootBox {
            for ((i, tc) in cases.withIndex()) {
                val parts = tc.spec.split("|")
                val dims = parts[1].split(",").map { it.toFloat() }
                val times = parts[4].split(",").map { it.toFloat() }
                val dur = times[0]
                val sharedAnimId = 1000 + i

                StateLayout.apply(
                    wb,
                    b.allocCompId(),
                    -1,
                    BoxLayout.START,
                    BoxLayout.TOP,
                    stateVars[i],
                )
                WidthModifierOperation.apply(
                    wb,
                    DimensionModifierOperation.Type.EXACT.ordinal,
                    dims[0],
                )
                HeightModifierOperation.apply(
                    wb,
                    DimensionModifierOperation.Type.EXACT.ordinal,
                    dims[1],
                )
                LayoutComponentContent.apply(wb, b.allocCompId())

                emitStatePane(b, dims[0], dims[1], parts[2], sharedAnimId, dur)
                val box1Id = emitStatePane(b, dims[0], dims[1], parts[3], sharedAnimId, dur)

                ContainerEnd.apply(wb)
                ContainerEnd.apply(wb)

                val cv = compVars[i]
                b.addComponentValue(ComponentValue.POS_X, box1Id, cv[0])
                b.addComponentValue(ComponentValue.POS_Y, box1Id, cv[1])
                b.addComponentValue(ComponentValue.WIDTH, box1Id, cv[2])
                b.addComponentValue(ComponentValue.HEIGHT, box1Id, cv[3])

                refs.add(
                    Ref(
                        idx = i,
                        tc = tc,
                        stateVar = stateVars[i],
                        box1Id = box1Id,
                        tSwitch = times[1].toLong(),
                        tMid = times[2].toLong(),
                        tDone = times[3].toLong(),
                        xName = "sf${i}_x",
                        yName = "sf${i}_y",
                        wName = "sf${i}_w",
                        hName = "sf${i}_h",
                        xVar = cv[0],
                        yVar = cv[1],
                        wVar = cv[2],
                        hVar = cv[3],
                    )
                )
            }

            for ((bi, t) in switchTimes.withIndex()) {
                val bx = (bi * 12).toFloat()
                b.writeClickTriggerBox(bx, 950f) {
                    for (r in refs) {
                        if (r.tSwitch == t) {
                            ValueIntegerChangeActionOperation.apply(wb, r.stateVar, 1)
                        }
                    }
                }
                btnCoords[t] = (bx + 4f) to 954f
            }
        }

        val bytes = b.toBytes()
        val loaded = decodeDocument(bytes, 1000, 1000)
        val timeline = JSONArray()
        val checks = JSONArray()

        val initStep = paintStep("initial", frames = 2, animationTimeSeconds = 10.0)
        timeline.put(initStep)
        executeTimelineStep(loaded, initStep)
        checks.put(
            treeCheck("initial", extractTree(loaded.doc, hostRootSize(loaded.doc, loaded.ctx)))
        )

        var prevT = 0L
        for (t in allTimes) {
            val advId = "t_$t"
            val advStep = advanceTimeStep(advId, t - prevT, "t=$t")
            timeline.put(advStep)
            executeTimelineStep(loaded, advStep)
            prevT = t

            var stepId = advId
            if (switchTimes.contains(t)) {
                val (cx, cy) = btnCoords[t]!!
                val swId = "switch_$t"
                val swStep = clickStep(swId, cx, cy, "switch_0_to_1_at_$t")
                timeline.put(swStep)
                executeTimelineStep(loaded, swStep)
                stepId = swId
            }

            for (r in refs) {
                val expRects =
                    r.tc.expected.split(";").map { s -> s.split(",").map { it.toFloat() } }
                val idx =
                    when (t) {
                        r.tSwitch -> 0
                        r.tMid -> 1
                        r.tDone -> 3
                        else -> -1
                    }
                if (idx >= 0) {
                    val exp = expRects[idx]
                    val comp = loaded.doc.getComponent(r.box1Id)!!
                    assertRect("${r.tc.name} t=$t", comp, exp)
                    // Also check afterRelayout equality for tMid (advance_time already ran
                    // measure!)
                    if (t == r.tMid) {
                        assertRect("${r.tc.name} afterRelayout", comp, expRects[2])
                    }
                    checks.put(floatCheck(stepId, r.xName, exp[0].toDouble()))
                    checks.put(floatCheck(stepId, r.yName, exp[1].toDouble()))
                    checks.put(floatCheck(stepId, r.wName, exp[2].toDouble()))
                    checks.put(floatCheck(stepId, r.hName, exp[3].toDouble()))
                }
            }
        }
        val lastStepId = timeline.getJSONObject(timeline.length() - 1).getString("id")
        checks.put(treeCheck(lastStepId, extractTree(loaded.doc, null)))

        val gold =
            buildGoldJson(
                name = name,
                description =
                    "Lean 4 StateLayout 2-state shared-element transition & mid-flight relayout " +
                        "stability oracles (${cases.size} vectors).",
                width = 1000,
                height = 1000,
                bytes = bytes,
                timeline = timeline,
                checks = checks,
            )
        return GoldBundle(name, gold.getString("description"), cases.size, gold)
    }

    private fun buildStateMultiBatch(name: String, cases: List<OracleCase>): GoldBundle {
        val b = DocBuilder(1000, 1000)
        val wb = b.wb
        data class Ref(
            val idx: Int,
            val tc: OracleCase,
            val stateVar: Int,
            val box1Id: Int,
            val box2Id: Int,
            val t1: Long,
            val tCut: Long,
            val tMid2: Long,
            val tDone2: Long,
            val b1Vars: IntArray,
            val b2Vars: IntArray,
        )

        val stateVars = IntArray(cases.size) { b.intVar(0) }
        val b1VarsAll =
            cases.indices.map { i ->
                intArrayOf(
                    b.namedFloat("sm${i}_b1_x"),
                    b.namedFloat("sm${i}_b1_y"),
                    b.namedFloat("sm${i}_b1_w"),
                    b.namedFloat("sm${i}_b1_h"),
                )
            }
        val b2VarsAll =
            cases.indices.map { i ->
                intArrayOf(
                    b.namedFloat("sm${i}_b2_x"),
                    b.namedFloat("sm${i}_b2_y"),
                    b.namedFloat("sm${i}_b2_w"),
                    b.namedFloat("sm${i}_b2_h"),
                )
            }

        val t1Times = TreeSet<Long>()
        val tCutTimes = TreeSet<Long>()
        val allTimes = TreeSet<Long>()
        for (tc in cases) {
            val times = tc.spec.split("|")[5].split(",").map { it.toFloat().toLong() }
            t1Times.add(times[1])
            tCutTimes.add(times[2])
            allTimes.add(times[1])
            allTimes.add(times[2])
            allTimes.add(times[3])
            allTimes.add(times[4])
        }

        val refs = ArrayList<Ref>(cases.size)
        val btn1Coords = HashMap<Long, Pair<Float, Float>>()
        val btn2Coords = HashMap<Long, Pair<Float, Float>>()

        b.rootBox {
            for ((i, tc) in cases.withIndex()) {
                val parts = tc.spec.split("|")
                val dims = parts[1].split(",").map { it.toFloat() }
                val times = parts[5].split(",").map { it.toFloat() }
                val dur = times[0]
                val sharedAnimId = 2000 + i

                StateLayout.apply(
                    wb,
                    b.allocCompId(),
                    -1,
                    BoxLayout.START,
                    BoxLayout.TOP,
                    stateVars[i],
                )
                WidthModifierOperation.apply(
                    wb,
                    DimensionModifierOperation.Type.EXACT.ordinal,
                    dims[0],
                )
                HeightModifierOperation.apply(
                    wb,
                    DimensionModifierOperation.Type.EXACT.ordinal,
                    dims[1],
                )
                LayoutComponentContent.apply(wb, b.allocCompId())

                emitStatePane(b, dims[0], dims[1], parts[2], sharedAnimId, dur)
                val box1Id = emitStatePane(b, dims[0], dims[1], parts[3], sharedAnimId, dur)
                val box2Id = emitStatePane(b, dims[0], dims[1], parts[4], sharedAnimId, dur)

                ContainerEnd.apply(wb)
                ContainerEnd.apply(wb)

                val v1 = b1VarsAll[i]
                b.addComponentValue(ComponentValue.POS_X, box1Id, v1[0])
                b.addComponentValue(ComponentValue.POS_Y, box1Id, v1[1])
                b.addComponentValue(ComponentValue.WIDTH, box1Id, v1[2])
                b.addComponentValue(ComponentValue.HEIGHT, box1Id, v1[3])

                val v2 = b2VarsAll[i]
                b.addComponentValue(ComponentValue.POS_X, box2Id, v2[0])
                b.addComponentValue(ComponentValue.POS_Y, box2Id, v2[1])
                b.addComponentValue(ComponentValue.WIDTH, box2Id, v2[2])
                b.addComponentValue(ComponentValue.HEIGHT, box2Id, v2[3])

                refs.add(
                    Ref(
                        idx = i,
                        tc = tc,
                        stateVar = stateVars[i],
                        box1Id = box1Id,
                        box2Id = box2Id,
                        t1 = times[1].toLong(),
                        tCut = times[2].toLong(),
                        tMid2 = times[3].toLong(),
                        tDone2 = times[4].toLong(),
                        b1Vars = v1,
                        b2Vars = v2,
                    )
                )
            }

            var btnIdx = 0
            for (t in t1Times) {
                val bx = ((btnIdx % 60) * 12).toFloat()
                val by = 940f + ((btnIdx / 60) * 12).toFloat()
                btnIdx++
                b.writeClickTriggerBox(bx, by) {
                    for (r in refs) {
                        if (r.t1 == t) ValueIntegerChangeActionOperation.apply(wb, r.stateVar, 1)
                    }
                }
                btn1Coords[t] = (bx + 4f) to (by + 4f)
            }
            for (t in tCutTimes) {
                val bx = ((btnIdx % 60) * 12).toFloat()
                val by = 940f + ((btnIdx / 60) * 12).toFloat()
                btnIdx++
                b.writeClickTriggerBox(bx, by) {
                    for (r in refs) {
                        if (r.tCut == t) ValueIntegerChangeActionOperation.apply(wb, r.stateVar, 2)
                    }
                }
                btn2Coords[t] = (bx + 4f) to (by + 4f)
            }
        }

        val bytes = b.toBytes()
        val loaded = decodeDocument(bytes, 1000, 1000)
        val timeline = JSONArray()
        val checks = JSONArray()

        val initStep = paintStep("initial", frames = 2, animationTimeSeconds = 10.0)
        timeline.put(initStep)
        executeTimelineStep(loaded, initStep)
        checks.put(
            treeCheck("initial", extractTree(loaded.doc, hostRootSize(loaded.doc, loaded.ctx)))
        )

        var prevT = 0L
        for (t in allTimes) {
            val advId = "t_$t"
            val advStep = advanceTimeStep(advId, t - prevT, "t=$t")
            timeline.put(advStep)
            executeTimelineStep(loaded, advStep)
            prevT = t

            // Sample beforeCut (box1) before clicking 1->2
            for (r in refs) {
                if (t == r.tCut) {
                    val exp = r.tc.expected.split(";")[0].split(",").map { it.toFloat() }
                    assertRect("${r.tc.name} beforeCut", loaded.doc.getComponent(r.box1Id)!!, exp)
                    checks.put(floatCheck(advId, "sm${r.idx}_b1_x", exp[0].toDouble()))
                    checks.put(floatCheck(advId, "sm${r.idx}_b1_y", exp[1].toDouble()))
                    checks.put(floatCheck(advId, "sm${r.idx}_b1_w", exp[2].toDouble()))
                    checks.put(floatCheck(advId, "sm${r.idx}_b1_h", exp[3].toDouble()))
                }
            }

            if (t1Times.contains(t)) {
                val (cx, cy) = btn1Coords[t]!!
                val s1 = clickStep("sw1_$t", cx, cy, "switch_0_to_1_at_$t")
                timeline.put(s1)
                executeTimelineStep(loaded, s1)
            }

            var postStepId = advId
            if (tCutTimes.contains(t)) {
                val (cx, cy) = btn2Coords[t]!!
                val s2Id = "sw2_$t"
                val s2 = clickStep(s2Id, cx, cy, "switch_1_to_2_at_$t")
                timeline.put(s2)
                executeTimelineStep(loaded, s2)
                postStepId = s2Id
            }

            for (r in refs) {
                val expRects =
                    r.tc.expected.split(";").map { s -> s.split(",").map { it.toFloat() } }
                val idx =
                    when (t) {
                        r.tCut -> 1
                        r.tMid2 -> 2
                        r.tDone2 -> 3
                        else -> -1
                    }
                if (idx >= 0) {
                    val exp = expRects[idx]
                    val targetStep = if (t == r.tCut) postStepId else advId
                    assertRect(
                        "${r.tc.name} idx=$idx t=$t",
                        loaded.doc.getComponent(r.box2Id)!!,
                        exp,
                    )
                    checks.put(floatCheck(targetStep, "sm${r.idx}_b2_x", exp[0].toDouble()))
                    checks.put(floatCheck(targetStep, "sm${r.idx}_b2_y", exp[1].toDouble()))
                    checks.put(floatCheck(targetStep, "sm${r.idx}_b2_w", exp[2].toDouble()))
                    checks.put(floatCheck(targetStep, "sm${r.idx}_b2_h", exp[3].toDouble()))
                }
            }
        }
        val lastStepId = timeline.getJSONObject(timeline.length() - 1).getString("id")
        checks.put(treeCheck(lastStepId, extractTree(loaded.doc, null)))

        val gold =
            buildGoldJson(
                name = name,
                description =
                    "Lean 4 StateLayout 3-state mid-flight handoff oracles (${cases.size} vectors).",
                width = 1000,
                height = 1000,
                bytes = bytes,
                timeline = timeline,
                checks = checks,
            )
        return GoldBundle(name, gold.getString("description"), cases.size, gold)
    }

    // -----------------------------------------------------------------------------------------
    // Category 13: NESTED_COLLAPSIBLE (100 vectors -> 3 files: NC H, NC V, FR)
    // -----------------------------------------------------------------------------------------

    private fun generateNestedCollapsibleBundles(cases: List<OracleCase>): List<GoldBundle> {
        val ncH = cases.filter { it.spec.startsWith("NC|H|") }
        val ncV = cases.filter { it.spec.startsWith("NC|V|") }
        val fr = cases.filter { it.spec.startsWith("FR|") }
        return listOf(
            buildNestedCollapsibleBatch("lean_nested_collapsible_row", ncH, horiz = true),
            buildNestedCollapsibleBatch("lean_nested_collapsible_column", ncV, horiz = false),
            buildFitBoxRecoveryBatch("lean_fitbox_recovery", fr),
        )
    }

    private fun buildNestedCollapsibleBatch(
        name: String,
        cases: List<OracleCase>,
        horiz: Boolean,
    ): GoldBundle {
        val b = DocBuilder(1000, 1000)
        val wb = b.wb
        val prioOri = if (horiz) CollapsiblePriority.HORIZONTAL else CollapsiblePriority.VERTICAL
        data class Ref(
            val tc: OracleCase,
            val limVar: Int,
            val limits: List<Float>,
            val outerId: Int,
            val nestedId: Int,
            val innerIds: Map<Int, Int>,
        )

        val limVars = cases.map { tc ->
            val lim0 = tc.spec.split("|")[4].split(",")[0].toFloat()
            b.floatVar(lim0)
        }
        val refs = ArrayList<Ref>(cases.size)

        b.rootBox {
            for ((i, tc) in cases.withIndex()) {
                val parts = tc.spec.split("|")
                val outerSp = parts[2].toFloat()
                val nestedParams = parts[3].split(",").map { it.toFloat() }
                val padSide = nestedParams[0]
                val innerSp = nestedParams[1]
                val limits = parts[4].split(",").map { it.toFloat() }
                val childSpecs = parts[5].split(";")

                // Host BoxLayout supplies the parent constraint (0..limVar) and never goes GONE,
                // matching Lean's parent-resize shrink-to-zero recovery semantics.
                BoxLayout.apply(wb, b.allocCompId(), -1, BoxLayout.START, BoxLayout.TOP)
                b.writeAnimDisabled()
                if (horiz) {
                    WidthModifierOperation.apply(
                        wb,
                        DimensionModifierOperation.Type.EXACT.ordinal,
                        Utils.asNan(limVars[i]),
                    )
                    HeightModifierOperation.apply(
                        wb,
                        DimensionModifierOperation.Type.EXACT.ordinal,
                        1000f,
                    )
                } else {
                    WidthModifierOperation.apply(
                        wb,
                        DimensionModifierOperation.Type.EXACT.ordinal,
                        1000f,
                    )
                    HeightModifierOperation.apply(
                        wb,
                        DimensionModifierOperation.Type.EXACT.ordinal,
                        Utils.asNan(limVars[i]),
                    )
                }
                LayoutComponentContent.apply(wb, b.allocCompId())

                val outerId = b.allocCompId()
                if (horiz) {
                    CollapsibleRowLayout.apply(
                        wb,
                        outerId,
                        -1,
                        RowLayout.START,
                        RowLayout.TOP,
                        outerSp,
                    )
                } else {
                    CollapsibleColumnLayout.apply(
                        wb,
                        outerId,
                        -1,
                        ColumnLayout.START,
                        ColumnLayout.TOP,
                        outerSp,
                    )
                }
                LayoutComponentContent.apply(wb, b.allocCompId())

                var nestedId = 0
                val innerIds = LinkedHashMap<Int, Int>()
                for (cs in childSpecs) {
                    if (cs.startsWith("L:")) {
                        val f = cs.substringAfter("L:").split(",")
                        val pr = if (f[3] == "-") null else f[3].toFloat()
                        BoxLayout.apply(wb, b.allocCompId(), -1, BoxLayout.START, BoxLayout.TOP)
                        WidthModifierOperation.apply(
                            wb,
                            DimensionModifierOperation.Type.EXACT.ordinal,
                            f[1].toFloat(),
                        )
                        HeightModifierOperation.apply(
                            wb,
                            DimensionModifierOperation.Type.EXACT.ordinal,
                            f[2].toFloat(),
                        )
                        if (pr != null) CollapsiblePriorityModifierOperation.apply(wb, prioOri, pr)
                        LayoutComponentContent.apply(wb, b.allocCompId())
                        ContainerEnd.apply(wb)
                        ContainerEnd.apply(wb)
                    } else {
                        val body = cs.substringAfter("N:")
                        val hdrAndIns = body.split("@")
                        val hdr = hdrAndIns[0].split(",")
                        val pr = if (hdr[1] == "-") null else hdr[1].toFloat()
                        nestedId = b.allocCompId()
                        if (horiz) {
                            CollapsibleRowLayout.apply(
                                wb,
                                nestedId,
                                -1,
                                RowLayout.START,
                                RowLayout.TOP,
                                innerSp,
                            )
                        } else {
                            CollapsibleColumnLayout.apply(
                                wb,
                                nestedId,
                                -1,
                                ColumnLayout.START,
                                ColumnLayout.TOP,
                                innerSp,
                            )
                        }
                        if (padSide > 0f) {
                            PaddingModifierOperation.apply(wb, padSide, padSide, padSide, padSide)
                        }
                        if (pr != null) CollapsiblePriorityModifierOperation.apply(wb, prioOri, pr)
                        LayoutComponentContent.apply(wb, b.allocCompId())

                        for (inSpec in hdrAndIns[1].split("/")) {
                            val inf = inSpec.split(",")
                            val leanId = inf[0].toInt()
                            val cid = b.allocCompId()
                            innerIds[leanId] = cid
                            BoxLayout.apply(wb, cid, -1, BoxLayout.START, BoxLayout.TOP)
                            WidthModifierOperation.apply(
                                wb,
                                DimensionModifierOperation.Type.EXACT.ordinal,
                                inf[1].toFloat(),
                            )
                            HeightModifierOperation.apply(
                                wb,
                                DimensionModifierOperation.Type.EXACT.ordinal,
                                inf[2].toFloat(),
                            )
                            LayoutComponentContent.apply(wb, b.allocCompId())
                            ContainerEnd.apply(wb)
                            ContainerEnd.apply(wb)
                        }
                        ContainerEnd.apply(wb)
                        ContainerEnd.apply(wb)
                    }
                }
                ContainerEnd.apply(wb) // outer content
                ContainerEnd.apply(wb) // outer
                ContainerEnd.apply(wb) // host content
                ContainerEnd.apply(wb) // host
                refs.add(Ref(tc, limVars[i], limits, outerId, nestedId, innerIds))
            }

            // 3 trigger buttons for frames 1, 2, 3
            for (fi in 1..3) {
                b.writeClickTriggerBox((fi * 16).toFloat(), 960f) {
                    for (r in refs) {
                        ValueFloatChangeActionOperation.apply(wb, r.limVar, r.limits[fi])
                    }
                }
            }
        }

        val bytes = b.toBytes()
        val loaded = decodeDocument(bytes, 1000, 1000)
        val timeline = JSONArray()
        val checks = JSONArray()

        fun verifyFrame(fi: Int, stepId: String) {
            for (r in refs) {
                val ef = r.tc.expected.split(";")[fi].split(",")
                val expUsed = ef[0].toFloat()
                val expSelfHidden = ef[1] == "1"
                val expNestedKept = ef[2] == "1"
                val expKeptCount = ef[3].toInt()
                val expKeptIds =
                    if (ef[4] == "-") emptyList() else ef.subList(4, ef.size).map { it.toInt() }

                val outer = loaded.doc.getComponent(r.outerId)!!
                val nested = loaded.doc.getComponent(r.nestedId)!!
                val ctx = "${r.tc.name} frame#$fi"
                assertWithMessage("$ctx outer.isGone").that(outer.isGone).isEqualTo(expSelfHidden)
                if (!expSelfHidden) {
                    val actualUsed = if (horiz) outer.width else outer.height
                    assertWithMessage("$ctx usedMain").that(actualUsed).isWithin(TOL).of(expUsed)
                }
                val actualNestedKept = !outer.isGone && !nested.isGone
                assertWithMessage("$ctx nestedKept").that(actualNestedKept).isEqualTo(expNestedKept)
                if (expNestedKept) {
                    val actualKeptIds =
                        r.innerIds.entries
                            .filter { !loaded.doc.getComponent(it.value)!!.isGone }
                            .map { it.key }
                    assertWithMessage("$ctx keptCount")
                        .that(actualKeptIds.size)
                        .isEqualTo(expKeptCount)
                    assertWithMessage("$ctx keptIds").that(actualKeptIds).isEqualTo(expKeptIds)
                }
            }
            checks.put(
                treeCheck(
                    stepId,
                    extractTree(
                        loaded.doc,
                        if (fi == 0) hostRootSize(loaded.doc, loaded.ctx) else null,
                    ),
                )
            )
        }

        val initStep = paintStep("initial", frames = 2, animationTimeSeconds = 10.0)
        timeline.put(initStep)
        executeTimelineStep(loaded, initStep)
        verifyFrame(0, "initial")

        for (fi in 1..3) {
            val clk = clickStep("frame_${fi}_set", fi * 16f + 4f, 964f, "set_frame_$fi")
            timeline.put(clk)
            executeTimelineStep(loaded, clk)
            val settle = advanceTimeStep("frame_${fi}_settled", 500L, "settle_frame_$fi")
            timeline.put(settle)
            executeTimelineStep(loaded, settle)
            verifyFrame(fi, "frame_${fi}_settled")
        }

        val axis = if (horiz) "CollapsibleRowLayout" else "CollapsibleColumnLayout"
        val gold =
            buildGoldJson(
                name = name,
                description =
                    "Lean 4 4-frame nested same-axis $axis partial collapse & shrink-to-zero " +
                        "recovery oracles (${cases.size} vectors).",
                width = 1000,
                height = 1000,
                bytes = bytes,
                timeline = timeline,
                checks = checks,
            )
        return GoldBundle(name, gold.getString("description"), cases.size, gold)
    }

    private fun buildFitBoxRecoveryBatch(name: String, cases: List<OracleCase>): GoldBundle {
        val b = DocBuilder(1000, 1000)
        val wb = b.wb
        data class Ref(
            val tc: OracleCase,
            val wVar: Int,
            val hVar: Int,
            val frameBounds: List<Pair<Float, Float>>,
            val fitBoxId: Int,
            val childIds: Map<Int, Int>,
        )

        val whVars = cases.map { tc ->
            val f0 = tc.spec.split("|")[1].split(";")[0].split(",")
            b.floatVar(f0[0].toFloat()) to b.floatVar(f0[1].toFloat())
        }
        val refs = ArrayList<Ref>(cases.size)

        b.rootBox {
            for ((i, tc) in cases.withIndex()) {
                val parts = tc.spec.split("|")
                val frameBounds =
                    parts[1].split(";").map { s ->
                        s.split(",").let { it[0].toFloat() to it[1].toFloat() }
                    }
                val (wVar, hVar) = whVars[i]
                // Host BoxLayout supplies the parent (0..wVar, 0..hVar) bounds and never goes GONE
                BoxLayout.apply(wb, b.allocCompId(), -1, BoxLayout.START, BoxLayout.TOP)
                b.writeAnimDisabled()
                WidthModifierOperation.apply(
                    wb,
                    DimensionModifierOperation.Type.EXACT.ordinal,
                    Utils.asNan(wVar),
                )
                HeightModifierOperation.apply(
                    wb,
                    DimensionModifierOperation.Type.EXACT.ordinal,
                    Utils.asNan(hVar),
                )
                LayoutComponentContent.apply(wb, b.allocCompId())

                val fitBoxId = b.allocCompId()
                FitBoxLayout.apply(wb, fitBoxId, -1, BoxLayout.START, BoxLayout.TOP)
                LayoutComponentContent.apply(wb, b.allocCompId())

                val childIds = LinkedHashMap<Int, Int>()
                for (cs in parts[2].split(";")) {
                    val f = cs.split(",")
                    val leanId = f[0].toInt()
                    val cid = b.allocCompId()
                    childIds[leanId] = cid
                    BoxLayout.apply(wb, cid, -1, BoxLayout.START, BoxLayout.TOP)
                    WidthModifierOperation.apply(
                        wb,
                        DimensionModifierOperation.Type.EXACT.ordinal,
                        f[1].toFloat(),
                    )
                    HeightModifierOperation.apply(
                        wb,
                        DimensionModifierOperation.Type.EXACT.ordinal,
                        f[2].toFloat(),
                    )
                    LayoutComponentContent.apply(wb, b.allocCompId())
                    ContainerEnd.apply(wb)
                    ContainerEnd.apply(wb)
                }
                ContainerEnd.apply(wb) // fitBox content
                ContainerEnd.apply(wb) // fitBox
                ContainerEnd.apply(wb) // host content
                ContainerEnd.apply(wb) // host
                refs.add(Ref(tc, wVar, hVar, frameBounds, fitBoxId, childIds))
            }

            for (fi in 1..3) {
                b.writeClickTriggerBox((fi * 16).toFloat(), 960f) {
                    for (r in refs) {
                        val (fw, fh) = r.frameBounds[fi]
                        ValueFloatChangeActionOperation.apply(wb, r.wVar, fw)
                        ValueFloatChangeActionOperation.apply(wb, r.hVar, fh)
                    }
                }
            }
        }

        val bytes = b.toBytes()
        val loaded = decodeDocument(bytes, 1000, 1000)
        val timeline = JSONArray()
        val checks = JSONArray()

        fun verifyFrame(fi: Int, stepId: String) {
            for (r in refs) {
                val ef = r.tc.expected.split(";")[fi].split(",")
                val expSelId = if (ef[0] == "-") null else ef[0].toInt()
                val expSelfHidden = ef[1] == "1"
                val fb = loaded.doc.getComponent(r.fitBoxId)!!
                val ctx = "${r.tc.name} frame#$fi"
                assertWithMessage("$ctx fitBox.isGone").that(fb.isGone).isEqualTo(expSelfHidden)
                for ((leanId, cid) in r.childIds) {
                    val ch = loaded.doc.getComponent(cid)!!
                    val expVis = !expSelfHidden && leanId == expSelId
                    assertWithMessage("$ctx child#$leanId visible")
                        .that(!ch.isGone)
                        .isEqualTo(expVis)
                }
            }
            checks.put(
                treeCheck(
                    stepId,
                    extractTree(
                        loaded.doc,
                        if (fi == 0) hostRootSize(loaded.doc, loaded.ctx) else null,
                    ),
                )
            )
        }

        val initStep = paintStep("initial", frames = 2, animationTimeSeconds = 10.0)
        timeline.put(initStep)
        executeTimelineStep(loaded, initStep)
        verifyFrame(0, "initial")

        for (fi in 1..3) {
            val clk = clickStep("frame_${fi}_set", fi * 16f + 4f, 964f, "set_frame_$fi")
            timeline.put(clk)
            executeTimelineStep(loaded, clk)
            val settle = advanceTimeStep("frame_${fi}_settled", 500L, "settle_frame_$fi")
            timeline.put(settle)
            executeTimelineStep(loaded, settle)
            verifyFrame(fi, "frame_${fi}_settled")
        }

        val gold =
            buildGoldJson(
                name = name,
                description =
                    "Lean 4 4-frame FitBoxLayout shrink-to-zero & recovery oracles (${cases.size} vectors).",
                width = 1000,
                height = 1000,
                bytes = bytes,
                timeline = timeline,
                checks = checks,
            )
        return GoldBundle(name, gold.getString("description"), cases.size, gold)
    }

    // -----------------------------------------------------------------------------------------
    // Category 14: MULTI_FRAME_TREE (100 vectors -> 2 files: FS + AD)
    // -----------------------------------------------------------------------------------------

    private fun generateMultiFrameTreeBundles(cases: List<OracleCase>): List<GoldBundle> {
        val fs = cases.filter { it.spec.startsWith("FS|") }
        val ad = cases.filter { it.spec.startsWith("AD|") }
        return listOf(
            buildFitBoxSwapBatch("lean_fitbox_swap", fs),
            buildAnimatedDecoratorsBatch("lean_animated_decorators", ad),
        )
    }

    private fun buildFitBoxSwapBatch(name: String, cases: List<OracleCase>): GoldBundle {
        val b = DocBuilder(1000, 1000)
        val wb = b.wb
        data class Ref(
            val tc: OracleCase,
            val wVar: Int,
            val w1: Float,
            val w2: Float,
            val t1: Long,
            val tMid: Long,
            val tDone: Long,
            val t2: Long,
            val fitBoxId: Int,
            val wideId: Int,
            val wideChildId: Int,
            val narrowId: Int,
            val narrowChildId: Int,
        )

        val wVars = cases.map { b.floatVar(it.spec.split("|")[1].split(",")[1].toFloat()) }
        val t1Times = TreeSet<Long>()
        val t2Times = TreeSet<Long>()
        val allTimes = TreeSet<Long>()
        for (tc in cases) {
            val times = tc.spec.split("|")[4].split(",").map { it.toFloat().toLong() }
            t1Times.add(times[2])
            t2Times.add(times[5])
            allTimes.add(times[2])
            allTimes.add(times[3])
            allTimes.add(times[4])
            allTimes.add(times[5])
        }

        val refs = ArrayList<Ref>(cases.size)
        val btn1Coords = HashMap<Long, Pair<Float, Float>>()
        val btn2Coords = HashMap<Long, Pair<Float, Float>>()

        b.rootBox {
            for ((i, tc) in cases.withIndex()) {
                val parts = tc.spec.split("|")
                val widths = parts[1].split(",").map { it.toFloat() }
                val wideDims = parts[2].split(",").map { it.toFloat() }
                val narrowDims = parts[3].split(",").map { it.toFloat() }
                val times = parts[4].split(",").map { it.toFloat() }
                val dur = times[0]
                val visDur = times[1]

                // Dynamic width host wrapper
                BoxLayout.apply(wb, b.allocCompId(), -1, BoxLayout.START, BoxLayout.TOP)
                b.writeAnimDisabled()
                WidthModifierOperation.apply(
                    wb,
                    DimensionModifierOperation.Type.EXACT.ordinal,
                    Utils.asNan(wVars[i]),
                )
                HeightModifierOperation.apply(
                    wb,
                    DimensionModifierOperation.Type.EXACT.ordinal,
                    300f,
                )
                LayoutComponentContent.apply(wb, b.allocCompId())

                val fitBoxId = b.allocCompId()
                FitBoxLayout.apply(wb, fitBoxId, -1, BoxLayout.START, BoxLayout.TOP)
                b.writeAnimDisabled()
                WidthModifierOperation.apply(wb, DimensionModifierOperation.Type.FILL.ordinal, 1f)
                LayoutComponentContent.apply(wb, b.allocCompId())

                // wide branch
                val wideId = b.allocCompId()
                BoxLayout.apply(wb, wideId, -1, BoxLayout.END, BoxLayout.CENTER)
                b.writeAnimSpec(animId = 300 + i * 4, motDur = dur, visDur = visDur)
                WidthInModifierOperation.apply(wb, widths[0], -1f)
                WidthModifierOperation.apply(wb, DimensionModifierOperation.Type.FILL.ordinal, 1f)
                HeightModifierOperation.apply(
                    wb,
                    DimensionModifierOperation.Type.EXACT.ordinal,
                    wideDims[0],
                )
                LayoutComponentContent.apply(wb, b.allocCompId())

                val wideChildId = b.allocCompId()
                BoxLayout.apply(wb, wideChildId, -1, BoxLayout.START, BoxLayout.TOP)
                b.writeAnimSpec(animId = 300 + i * 4 + 1, motDur = dur, visDur = visDur)
                WidthModifierOperation.apply(
                    wb,
                    DimensionModifierOperation.Type.EXACT.ordinal,
                    wideDims[1],
                )
                HeightModifierOperation.apply(
                    wb,
                    DimensionModifierOperation.Type.EXACT.ordinal,
                    wideDims[2],
                )
                LayoutComponentContent.apply(wb, b.allocCompId())
                ContainerEnd.apply(wb)
                ContainerEnd.apply(wb)
                ContainerEnd.apply(wb) // wide content
                ContainerEnd.apply(wb) // wide

                // narrow branch
                val narrowId = b.allocCompId()
                BoxLayout.apply(wb, narrowId, -1, BoxLayout.CENTER, BoxLayout.CENTER)
                b.writeAnimSpec(animId = 300 + i * 4 + 2, motDur = dur, visDur = visDur)
                WidthModifierOperation.apply(wb, DimensionModifierOperation.Type.FILL.ordinal, 1f)
                HeightModifierOperation.apply(
                    wb,
                    DimensionModifierOperation.Type.EXACT.ordinal,
                    narrowDims[0],
                )
                LayoutComponentContent.apply(wb, b.allocCompId())

                val narrowChildId = b.allocCompId()
                BoxLayout.apply(wb, narrowChildId, -1, BoxLayout.START, BoxLayout.TOP)
                b.writeAnimSpec(animId = 300 + i * 4 + 3, motDur = dur, visDur = visDur)
                WidthModifierOperation.apply(
                    wb,
                    DimensionModifierOperation.Type.EXACT.ordinal,
                    narrowDims[1],
                )
                HeightModifierOperation.apply(
                    wb,
                    DimensionModifierOperation.Type.EXACT.ordinal,
                    narrowDims[2],
                )
                LayoutComponentContent.apply(wb, b.allocCompId())
                ContainerEnd.apply(wb)
                ContainerEnd.apply(wb)
                ContainerEnd.apply(wb) // narrow content
                ContainerEnd.apply(wb) // narrow

                ContainerEnd.apply(wb) // fitBox content
                ContainerEnd.apply(wb) // fitBox
                ContainerEnd.apply(wb) // host content
                ContainerEnd.apply(wb) // host

                refs.add(
                    Ref(
                        tc = tc,
                        wVar = wVars[i],
                        w1 = widths[2],
                        w2 = widths[3],
                        t1 = times[2].toLong(),
                        tMid = times[3].toLong(),
                        tDone = times[4].toLong(),
                        t2 = times[5].toLong(),
                        fitBoxId = fitBoxId,
                        wideId = wideId,
                        wideChildId = wideChildId,
                        narrowId = narrowId,
                        narrowChildId = narrowChildId,
                    )
                )
            }

            var bi = 0
            for (t in t1Times) {
                val bx = (bi++ * 14).toFloat()
                b.writeClickTriggerBox(bx, 960f) {
                    for (r in refs) if (r.t1 == t)
                        ValueFloatChangeActionOperation.apply(wb, r.wVar, r.w1)
                }
                btn1Coords[t] = (bx + 4f) to 964f
            }
            for (t in t2Times) {
                val bx = (bi++ * 14).toFloat()
                b.writeClickTriggerBox(bx, 960f) {
                    for (r in refs) if (r.t2 == t)
                        ValueFloatChangeActionOperation.apply(wb, r.wVar, r.w2)
                }
                btn2Coords[t] = (bx + 4f) to 964f
            }
        }

        val bytes = b.toBytes()
        val loaded = decodeDocument(bytes, 1000, 1000)
        val timeline = JSONArray()
        val checks = JSONArray()

        val initStep = paintStep("initial", frames = 2, animationTimeSeconds = 10.0)
        timeline.put(initStep)
        executeTimelineStep(loaded, initStep)
        checks.put(
            treeCheck("initial", extractTree(loaded.doc, hostRootSize(loaded.doc, loaded.ctx)))
        )

        var prevT = 0L
        for (t in allTimes) {
            val advId = "t_$t"
            val advStep = advanceTimeStep(advId, t - prevT, "t=$t")
            timeline.put(advStep)
            executeTimelineStep(loaded, advStep)
            prevT = t

            var stepId = advId
            if (t1Times.contains(t)) {
                val (cx, cy) = btn1Coords[t]!!
                stepId = "swap_narrow_$t"
                val st = clickStep(stepId, cx, cy, "swap_to_narrow_at_$t")
                timeline.put(st)
                executeTimelineStep(loaded, st)
            }
            if (t2Times.contains(t)) {
                val (cx, cy) = btn2Coords[t]!!
                stepId = "reenter_wide_$t"
                val st = clickStep(stepId, cx, cy, "reenter_wide_at_$t")
                timeline.put(st)
                executeTimelineStep(loaded, st)
            }

            checks.put(treeCheck(stepId, extractTree(loaded.doc, null)))

            for (r in refs) {
                val expParts = r.tc.expected.split(";")
                val wide = loaded.doc.getComponent(r.wideId)!!
                val wideChild = loaded.doc.getComponent(r.wideChildId)!!
                val narrow = loaded.doc.getComponent(r.narrowId)!!
                val narrowChild = loaded.doc.getComponent(r.narrowChildId)!!
                val ctx = "${r.tc.name} t=$t"

                if (t == r.t1) {
                    assertRect(
                        "$ctx narrowChild",
                        narrowChild,
                        expParts[0].split(",").map { it.toFloat() },
                    )
                    assertRect(
                        "$ctx wideChild preserved",
                        wideChild,
                        expParts[1].split(",").map { it.toFloat() },
                    )
                }
                if (t == r.tMid) {
                    assertWithMessage("$ctx tMid wide visible").that(wide.isVisible).isTrue()
                    assertWithMessage("$ctx tMid narrow visible").that(narrow.isVisible).isTrue()
                    val expAlphas = expParts[4].split(",").map { it.toFloat() }
                    assertWithMessage("$ctx tMid wide alpha")
                        .that(wide.mComponentAnimation!!.presentedAlpha)
                        .isWithin(TOL)
                        .of(expAlphas[0])
                    assertWithMessage("$ctx tMid narrow alpha")
                        .that(narrow.mComponentAnimation!!.presentedAlpha)
                        .isWithin(TOL)
                        .of(expAlphas[1])
                }
                if (t == r.tDone) {
                    assertWithMessage("$ctx tDone wide gone").that(wide.isGone).isTrue()
                    assertWithMessage("$ctx tDone narrow visible").that(narrow.isVisible).isTrue()
                }
                if (t == r.t2) {
                    val expW2 = expParts[5].split(",")
                    assertRect(
                        "$ctx frame2 wideChild snapped",
                        wideChild,
                        expW2.subList(0, 4).map { it.toFloat() },
                    )
                    assertWithMessage("$ctx frame2 wideChild anim")
                        .that(wideChild.mComponentAnimation != null)
                        .isEqualTo(expW2[4] == "1")
                }
            }
        }

        val gold =
            buildGoldJson(
                name = name,
                description =
                    "Lean 4 multi-frame FitBoxLayout swap, exit-fade visibility, and ancestor " +
                        "GONE -> VISIBLE descendant snap oracles (${cases.size} vectors).",
                width = 1000,
                height = 1000,
                bytes = bytes,
                timeline = timeline,
                checks = checks,
                unasserted =
                    listOf(
                        UnassertedEntry(
                            "fade_alphas",
                            "mid-fade wide/narrow presentedAlpha values have no v2 scalar probe; painted branch visibility and re-entry snap bounds are asserted in tree and alphas are verified directly against Lean by JVM wire test",
                        )
                    ),
            )
        return GoldBundle(name, gold.getString("description"), cases.size, gold)
    }

    private fun buildAnimatedDecoratorsBatch(name: String, cases: List<OracleCase>): GoldBundle {
        val b = DocBuilder(1000, 1000)
        val wb = b.wb
        data class Ref(
            val tc: OracleCase,
            val wVar: Int,
            val hVar: Int,
            val s1w: Float,
            val s1h: Float,
            val t1: Long,
            val tMid: Long,
            val tDone: Long,
            val cardId: Int,
        )

        val whVars = cases.map { tc ->
            val s0 = tc.spec.split("|")[2].split(",").map { it.toFloat() }
            b.floatVar(s0[0]) to b.floatVar(s0[1])
        }
        val t1Times = TreeSet<Long>()
        val allTimes = TreeSet<Long>()
        for (tc in cases) {
            val times = tc.spec.split("|")[4].split(",").map { it.toFloat().toLong() }
            t1Times.add(times[1])
            allTimes.add(times[1])
            allTimes.add(times[2])
            allTimes.add(times[3])
        }

        val refs = ArrayList<Ref>(cases.size)
        val btnCoords = HashMap<Long, Pair<Float, Float>>()

        b.rootBox {
            for ((i, tc) in cases.withIndex()) {
                val parts = tc.spec.split("|")
                val pads = parts[1].split(",").map { it.toFloat() }
                val s1 = parts[3].split(",").map { it.toFloat() }
                val times = parts[4].split(",").map { it.toFloat() }
                val (wVar, hVar) = whVars[i]

                BoxLayout.apply(wb, b.allocCompId(), -1, BoxLayout.START, BoxLayout.TOP)
                b.writeAnimDisabled()
                WidthModifierOperation.apply(
                    wb,
                    DimensionModifierOperation.Type.EXACT.ordinal,
                    Utils.asNan(wVar),
                )
                HeightModifierOperation.apply(
                    wb,
                    DimensionModifierOperation.Type.EXACT.ordinal,
                    Utils.asNan(hVar),
                )
                LayoutComponentContent.apply(wb, b.allocCompId())

                val cardId = b.allocCompId()
                BoxLayout.apply(wb, cardId, -1, BoxLayout.START, BoxLayout.TOP)
                b.writeAnimSpec(animId = 600 + i, motDur = times[0], visDur = times[0])
                WidthModifierOperation.apply(wb, DimensionModifierOperation.Type.FILL.ordinal, 1f)
                HeightModifierOperation.apply(wb, DimensionModifierOperation.Type.FILL.ordinal, 1f)
                PaddingModifierOperation.apply(wb, pads[0], pads[1], pads[2], pads[3])
                BackgroundModifierOperation.apply(wb, 0, 0, 0, 0, 0f, 0f, 0f, 1f, 0)
                LayoutComponentContent.apply(wb, b.allocCompId())
                ContainerEnd.apply(wb)
                ContainerEnd.apply(wb)

                ContainerEnd.apply(wb) // host content
                ContainerEnd.apply(wb) // host

                refs.add(
                    Ref(
                        tc,
                        wVar,
                        hVar,
                        s1[0],
                        s1[1],
                        times[1].toLong(),
                        times[2].toLong(),
                        times[3].toLong(),
                        cardId,
                    )
                )
            }

            for ((bi, t) in t1Times.withIndex()) {
                val bx = (bi * 14).toFloat()
                b.writeClickTriggerBox(bx, 960f) {
                    for (r in refs) {
                        if (r.t1 == t) {
                            ValueFloatChangeActionOperation.apply(wb, r.wVar, r.s1w)
                            ValueFloatChangeActionOperation.apply(wb, r.hVar, r.s1h)
                        }
                    }
                }
                btnCoords[t] = (bx + 4f) to 964f
            }
        }

        val bytes = b.toBytes()
        val loaded = decodeDocument(bytes, 1000, 1000)
        val timeline = JSONArray()
        val checks = JSONArray()

        val initStep = paintStep("initial", frames = 2, animationTimeSeconds = 10.0)
        timeline.put(initStep)
        executeTimelineStep(loaded, initStep)
        checks.put(
            treeCheck("initial", extractTree(loaded.doc, hostRootSize(loaded.doc, loaded.ctx)))
        )

        val pc = loaded.ctx.recPaintContext
        var prevT = 0L
        for (t in allTimes) {
            val advId = "t_$t"
            val advStep = advanceTimeStep(advId, t - prevT, "t=$t")
            timeline.put(advStep)
            executeTimelineStep(loaded, advStep)
            prevT = t

            var stepId = advId
            if (t1Times.contains(t)) {
                val (cx, cy) = btnCoords[t]!!
                stepId = "resize_$t"
                val st = clickStep(stepId, cx, cy, "resize_at_$t")
                timeline.put(st)
                executeTimelineStep(loaded, st)
            }
            checks.put(treeCheck(stepId, extractTree(loaded.doc, null)))

            for (r in refs) {
                val expRects =
                    r.tc.expected.split(";").map { s -> s.split(",").map { it.toFloat() } }
                val idx =
                    when (t) {
                        r.tMid -> 0
                        r.tDone -> 2
                        else -> -1
                    }
                if (idx >= 0) {
                    val card = loaded.doc.getComponent(r.cardId) as LayoutComponent
                    pc.resetRecording()
                    pc.recordDraws = true
                    card.componentModifiers.paint(pc)
                    pc.recordDraws = false
                    assertWithMessage("${r.tc.name} t=$t single rect")
                        .that(pc.recordedRects.size)
                        .isEqualTo(1)
                    val act = pc.recordedRects[0]
                    val exp = expRects[idx]
                    assertWithMessage("${r.tc.name} t=$t dec.x")
                        .that(act[0])
                        .isWithin(TOL)
                        .of(exp[0])
                    assertWithMessage("${r.tc.name} t=$t dec.y")
                        .that(act[1])
                        .isWithin(TOL)
                        .of(exp[1])
                    assertWithMessage("${r.tc.name} t=$t dec.w")
                        .that(act[2])
                        .isWithin(TOL)
                        .of(exp[2])
                    assertWithMessage("${r.tc.name} t=$t dec.h")
                        .that(act[3])
                        .isWithin(TOL)
                        .of(exp[3])
                    if (t == r.tMid) {
                        // Also verify afterMidRelayout (advance_time already ran measure!)
                        val expRel = expRects[1]
                        assertWithMessage("${r.tc.name} afterRelayout dec.w")
                            .that(act[2])
                            .isWithin(TOL)
                            .of(expRel[2])
                        assertWithMessage("${r.tc.name} afterRelayout dec.h")
                            .that(act[3])
                            .isWithin(TOL)
                            .of(expRel[3])
                    }
                }
            }
        }

        val gold =
            buildGoldJson(
                name = name,
                description =
                    "Lean 4 live animated decorator bounds & mid-flight redundant relayout " +
                        "stability oracles (${cases.size} vectors).",
                width = 1000,
                height = 1000,
                bytes = bytes,
                timeline = timeline,
                checks = checks,
                unasserted =
                    listOf(
                        UnassertedEntry(
                            "live_decorator_draw_rects",
                            "live animated BackgroundModifier drawRect coordinates have no v2 scalar probe; live card outer bounds are asserted in tree and exact drawRect coordinates are verified directly against Lean by JVM wire test",
                        )
                    ),
            )
        return GoldBundle(name, gold.getString("description"), cases.size, gold)
    }

    // -----------------------------------------------------------------------------------------
    // Category 15: CUSTOM_VISIBILITY (100 vectors -> 2 files: CE + CR)
    // -----------------------------------------------------------------------------------------

    private fun generateCustomVisibilityBundles(cases: List<OracleCase>): List<GoldBundle> {
        val ce = cases.filter { it.spec.startsWith("CE|") }
        val cr = cases.filter { it.spec.startsWith("CR|") }
        return listOf(
            buildCustomVisSeqBatch("lean_custom_visibility_seq", ce),
            buildCustomVisReversalBatch("lean_custom_visibility_reversal", cr),
        )
    }

    private fun buildCustomVisSeqBatch(name: String, cases: List<OracleCase>): GoldBundle {
        val b = DocBuilder(1000, 1000)
        val wb = b.wb
        data class Ref(
            val idx: Int,
            val tc: OracleCase,
            val visVar: Int,
            val enterFnId: Int,
            val exitFnId: Int,
            val enterProgName: String,
            val exitProgName: String,
            val sibYName: String,
            val enterProgVar: Int,
            val exitProgVar: Int,
            val sibYVar: Int,
            val cardId: Int,
            val sibId: Int,
            val times: List<Long>,
        )

        val pre = cases.mapIndexed { i, tc ->
            val visVar = b.intVar(Component.Visibility.VISIBLE)
            val (enterFn, enterProg) = b.customVisFn("ce${i}_ep")
            val (exitFn, exitProg) = b.customVisFn("ce${i}_xp")
            val sibYVar = b.namedFloat("ce${i}_sy")
            val times = tc.spec.split("|")[4].split(",").map { it.toFloat().toLong() }
            Ref(
                i,
                tc,
                visVar,
                enterFn,
                exitFn,
                "ce${i}_ep",
                "ce${i}_xp",
                "ce${i}_sy",
                enterProg,
                exitProg,
                sibYVar,
                0,
                0,
                times,
            )
        }

        val exitTriggerTimes = TreeSet<Long>().apply { pre.forEach { add(it.times[0]) } }
        val enterTriggerTimes = TreeSet<Long>().apply { pre.forEach { add(it.times[3]) } }
        val allTimes = TreeSet<Long>().apply { pre.forEach { addAll(it.times) } }

        val refs = ArrayList<Ref>(cases.size)
        val exitBtns = HashMap<Long, Pair<Float, Float>>()
        val enterBtns = HashMap<Long, Pair<Float, Float>>()

        b.rootBox {
            for (r in pre) {
                val parts = r.tc.spec.split("|")
                val seqs = parts[1].split(",")
                val exitSeq = parseSeq(seqs[0])
                val enterSeq = parseSeq(seqs[1])
                val dims = parts[2].split(",").map { it.toFloat() }
                val durs = parts[3].split(",").map { it.toFloat() }

                ColumnLayout.apply(
                    wb,
                    b.allocCompId(),
                    -1,
                    ColumnLayout.START,
                    ColumnLayout.TOP,
                    0f,
                )
                b.writeAnimDisabled()
                WidthModifierOperation.apply(
                    wb,
                    DimensionModifierOperation.Type.EXACT.ordinal,
                    dims[0],
                )
                HeightModifierOperation.apply(
                    wb,
                    DimensionModifierOperation.Type.EXACT.ordinal,
                    400f,
                )
                LayoutComponentContent.apply(wb, b.allocCompId())

                val cardId = b.allocCompId()
                BoxLayout.apply(wb, cardId, -1, BoxLayout.START, BoxLayout.TOP)
                b.writeAnimSpec(
                    animId = 100 + r.idx,
                    motDur = durs[0],
                    visDur = durs[1],
                    enterAnim = AnimationSpec.ANIMATION.CUSTOM,
                    exitAnim = AnimationSpec.ANIMATION.CUSTOM,
                    enterSeq = enterSeq,
                    exitSeq = exitSeq,
                    enterFnId = r.enterFnId,
                    exitFnId = r.exitFnId,
                )
                WidthModifierOperation.apply(
                    wb,
                    DimensionModifierOperation.Type.EXACT.ordinal,
                    dims[0],
                )
                HeightModifierOperation.apply(
                    wb,
                    DimensionModifierOperation.Type.EXACT.ordinal,
                    dims[1],
                )
                BackgroundModifierOperation.apply(wb, 0, 0, 0, 0, 1f, 0.3f, 0.1f, 1f, 0)
                ComponentVisibilityOperation.apply(wb, r.visVar)
                LayoutComponentContent.apply(wb, b.allocCompId())
                ContainerEnd.apply(wb)
                ContainerEnd.apply(wb)

                val sibId = b.allocCompId()
                BoxLayout.apply(wb, sibId, -1, BoxLayout.START, BoxLayout.TOP)
                b.writeAnimDisabled()
                WidthModifierOperation.apply(
                    wb,
                    DimensionModifierOperation.Type.EXACT.ordinal,
                    dims[0],
                )
                HeightModifierOperation.apply(
                    wb,
                    DimensionModifierOperation.Type.EXACT.ordinal,
                    40f,
                )
                LayoutComponentContent.apply(wb, b.allocCompId())
                ContainerEnd.apply(wb)
                ContainerEnd.apply(wb)

                ContainerEnd.apply(wb) // col content
                ContainerEnd.apply(wb) // col

                b.addComponentValue(ComponentValue.POS_Y, sibId, r.sibYVar)
                refs.add(r.copy(cardId = cardId, sibId = sibId))
            }

            var bi = 0
            for (t in exitTriggerTimes) {
                val bx = ((bi % 60) * 12).toFloat()
                val by = 940f + ((bi / 60) * 12).toFloat()
                bi++
                b.writeClickTriggerBox(bx, by) {
                    for (r in refs) {
                        if (r.times[0] == t) {
                            ValueIntegerChangeActionOperation.apply(
                                wb,
                                r.visVar,
                                Component.Visibility.GONE,
                            )
                        }
                    }
                }
                exitBtns[t] = (bx + 4f) to (by + 4f)
            }
            for (t in enterTriggerTimes) {
                val bx = ((bi % 60) * 12).toFloat()
                val by = 940f + ((bi / 60) * 12).toFloat()
                bi++
                b.writeClickTriggerBox(bx, by) {
                    for (r in refs) {
                        if (r.times[3] == t) {
                            ValueIntegerChangeActionOperation.apply(
                                wb,
                                r.visVar,
                                Component.Visibility.VISIBLE,
                            )
                        }
                    }
                }
                enterBtns[t] = (bx + 4f) to (by + 4f)
            }
        }

        val bytes = b.toBytes()
        val loaded = decodeDocument(bytes, 1000, 1000)
        val timeline = JSONArray()
        val checks = JSONArray()

        val initStep = paintStep("initial", frames = 2, animationTimeSeconds = 10.0)
        timeline.put(initStep)
        executeTimelineStep(loaded, initStep)
        checks.put(
            treeCheck("initial", extractTree(loaded.doc, hostRootSize(loaded.doc, loaded.ctx)))
        )

        fun verifyCustomPaintTok(
            r: Ref,
            stepId: String,
            label: String,
            expTok: String,
            isEnter: Boolean,
        ) {
            val card = loaded.doc.getComponent(r.cardId)!!
            val pc = loaded.ctx.recPaintContext
            paintCardWithRecording(loaded, card)
            val ctx = "${r.tc.name} $label"
            when {
                expTok == "N" -> {
                    assertWithMessage("$ctx none saveLayer").that(pc.saveLayerCalls).isEqualTo(0)
                    assertWithMessage("$ctx none drawRect").that(pc.recordedRects.size).isEqualTo(0)
                }
                expTok == "D" -> {
                    assertWithMessage("$ctx direct saveLayer").that(pc.saveLayerCalls).isEqualTo(0)
                    assertWithMessage("$ctx direct drawRect")
                        .that(pc.recordedRects.size)
                        .isEqualTo(1)
                }
                expTok.startsWith("C:") -> {
                    val cf = expTok.split(":")
                    val expProg = cf[1].toFloat()
                    val expPainted = cf[2] == "1"
                    val progVar = if (isEnter) r.enterProgVar else r.exitProgVar
                    val progName = if (isEnter) r.enterProgName else r.exitProgName
                    assertWithMessage("$ctx progress")
                        .that(loaded.ctx.getFloat(progVar))
                        .isWithin(TOL)
                        .of(expProg)
                    assertWithMessage("$ctx saveLayer")
                        .that(pc.saveLayerCalls)
                        .isEqualTo(if (expPainted) 1 else 0)
                    assertWithMessage("$ctx drawRect")
                        .that(pc.recordedRects.size)
                        .isEqualTo(if (expPainted) 1 else 0)
                    checks.put(floatCheck(stepId, progName, expProg.toDouble()))
                }
                else -> error("Unknown paint token: $expTok")
            }
        }

        var prevT = 0L
        for (t in allTimes) {
            val advId = "t_$t"
            val advStep = advanceTimeStep(advId, t - prevT, "t=$t")
            timeline.put(advStep)
            executeTimelineStep(loaded, advStep)
            prevT = t

            // Sample steps that fall at t BEFORE any new trigger at t (e.g. exitDone == enter0)
            for (r in refs) {
                val expParts = r.tc.expected.split(";")
                val sib = loaded.doc.getComponent(r.sibId)!!
                if (t == r.times[1]) {
                    val e0 = expParts[0].split(",")
                    assertWithMessage("${r.tc.name} exitMid sib.y")
                        .that(sib.layoutY)
                        .isWithin(TOL)
                        .of(e0[0].toFloat())
                    checks.put(floatCheck(advId, r.sibYName, e0[0].toDouble()))
                    verifyCustomPaintTok(r, advId, "exitMid", e0[1], isEnter = false)
                }
                if (t == r.times[2]) {
                    val e1 = expParts[1].split(",")
                    assertWithMessage("${r.tc.name} exitDone sib.y")
                        .that(sib.layoutY)
                        .isWithin(TOL)
                        .of(e1[0].toFloat())
                    checks.put(floatCheck(advId, r.sibYName, e1[0].toDouble()))
                    verifyCustomPaintTok(r, advId, "exitDone", e1[1], isEnter = false)
                }
                if (t == r.times[4]) {
                    verifyCustomPaintTok(r, advId, "enterEarly", expParts[2], isEnter = true)
                }
                if (t == r.times[5] && r.times[5] != r.times[4]) {
                    verifyCustomPaintTok(r, advId, "enterMid", expParts[3], isEnter = true)
                } else if (t == r.times[5] && r.times[5] == r.times[4]) {
                    // enterEarly == enterMid; verify without duplicating identical floatCheck
                    val card = loaded.doc.getComponent(r.cardId)!!
                    assertWithMessage("${r.tc.name} enterMid==enterEarly")
                        .that(expParts[3])
                        .isEqualTo(expParts[2])
                    assertWithMessage("${r.tc.name} card not null").that(card).isNotNull()
                }
                if (t == r.times[6]) {
                    verifyCustomPaintTok(r, advId, "enterDone", expParts[4], isEnter = true)
                }
            }

            if (exitTriggerTimes.contains(t)) {
                val (cx, cy) = exitBtns[t]!!
                val st = clickStep("exit_$t", cx, cy, "trigger_exit_at_$t")
                timeline.put(st)
                executeTimelineStep(loaded, st)
            }
            if (enterTriggerTimes.contains(t)) {
                val (cx, cy) = enterBtns[t]!!
                val st = clickStep("enter_$t", cx, cy, "trigger_enter_at_$t")
                timeline.put(st)
                executeTimelineStep(loaded, st)
            }
        }
        val lastStepId = timeline.getJSONObject(timeline.length() - 1).getString("id")
        checks.put(treeCheck(lastStepId, extractTree(loaded.doc, null)))

        val gold =
            buildGoldJson(
                name = name,
                description =
                    "Lean 4 CUSTOM visibility paint dispatch & CONCURRENT/BEFORE/AFTER sequencing " +
                        "oracles (${cases.size} vectors: VISIBLE -> GONE -> VISIBLE).",
                width = 1000,
                height = 1000,
                bytes = bytes,
                timeline = timeline,
                checks = checks,
            )
        return GoldBundle(name, gold.getString("description"), cases.size, gold)
    }

    private fun buildCustomVisReversalBatch(name: String, cases: List<OracleCase>): GoldBundle {
        val b = DocBuilder(1000, 1000)
        val wb = b.wb
        data class Ref(
            val idx: Int,
            val tc: OracleCase,
            val visVar: Int,
            val enterFnId: Int,
            val exitFnId: Int,
            val enterProgName: String,
            val exitProgName: String,
            val enterProgVar: Int,
            val exitProgVar: Int,
            val cardId: Int,
            val times: List<Long>,
        )

        val pre = cases.mapIndexed { i, tc ->
            val visVar = b.intVar(Component.Visibility.VISIBLE)
            val (enterFn, enterProg) = b.customVisFn("cr${i}_ep")
            val (exitFn, exitProg) = b.customVisFn("cr${i}_xp")
            val times = tc.spec.split("|")[4].split(",").map { it.toFloat().toLong() }
            Ref(
                i,
                tc,
                visVar,
                enterFn,
                exitFn,
                "cr${i}_ep",
                "cr${i}_xp",
                enterProg,
                exitProg,
                0,
                times,
            )
        }

        val exitTriggerTimes = TreeSet<Long>().apply { pre.forEach { add(it.times[0]) } }
        val revTriggerTimes = TreeSet<Long>().apply { pre.forEach { add(it.times[1]) } }
        val allTimes = TreeSet<Long>().apply { pre.forEach { addAll(it.times) } }

        val refs = ArrayList<Ref>(cases.size)
        val exitBtns = HashMap<Long, Pair<Float, Float>>()
        val revBtns = HashMap<Long, Pair<Float, Float>>()

        b.rootBox {
            for (r in pre) {
                val parts = r.tc.spec.split("|")
                val enterSeq = parseSeq(parts[1])
                val dims = parts[2].split(",").map { it.toFloat() }
                val durs = parts[3].split(",").map { it.toFloat() }

                ColumnLayout.apply(
                    wb,
                    b.allocCompId(),
                    -1,
                    ColumnLayout.START,
                    ColumnLayout.TOP,
                    0f,
                )
                b.writeAnimDisabled()
                WidthModifierOperation.apply(
                    wb,
                    DimensionModifierOperation.Type.EXACT.ordinal,
                    dims[0],
                )
                HeightModifierOperation.apply(
                    wb,
                    DimensionModifierOperation.Type.EXACT.ordinal,
                    400f,
                )
                LayoutComponentContent.apply(wb, b.allocCompId())

                val cardId = b.allocCompId()
                BoxLayout.apply(wb, cardId, -1, BoxLayout.START, BoxLayout.TOP)
                b.writeAnimSpec(
                    animId = 100 + r.idx,
                    motDur = durs[0],
                    visDur = durs[1],
                    enterAnim = AnimationSpec.ANIMATION.CUSTOM,
                    exitAnim = AnimationSpec.ANIMATION.CUSTOM,
                    enterSeq = enterSeq,
                    exitSeq = AnimationSpec.SEQUENCE.CONCURRENT,
                    enterFnId = r.enterFnId,
                    exitFnId = r.exitFnId,
                )
                WidthModifierOperation.apply(
                    wb,
                    DimensionModifierOperation.Type.EXACT.ordinal,
                    dims[0],
                )
                HeightModifierOperation.apply(
                    wb,
                    DimensionModifierOperation.Type.EXACT.ordinal,
                    dims[1],
                )
                BackgroundModifierOperation.apply(wb, 0, 0, 0, 0, 1f, 0.3f, 0.1f, 1f, 0)
                ComponentVisibilityOperation.apply(wb, r.visVar)
                LayoutComponentContent.apply(wb, b.allocCompId())
                ContainerEnd.apply(wb)
                ContainerEnd.apply(wb)

                BoxLayout.apply(wb, b.allocCompId(), -1, BoxLayout.START, BoxLayout.TOP)
                b.writeAnimDisabled()
                WidthModifierOperation.apply(
                    wb,
                    DimensionModifierOperation.Type.EXACT.ordinal,
                    dims[0],
                )
                HeightModifierOperation.apply(
                    wb,
                    DimensionModifierOperation.Type.EXACT.ordinal,
                    40f,
                )
                LayoutComponentContent.apply(wb, b.allocCompId())
                ContainerEnd.apply(wb)
                ContainerEnd.apply(wb)

                ContainerEnd.apply(wb)
                ContainerEnd.apply(wb)
                refs.add(r.copy(cardId = cardId))
            }

            var bi = 0
            for (t in exitTriggerTimes) {
                val bx = (bi++ * 14).toFloat()
                b.writeClickTriggerBox(bx, 960f) {
                    for (r in refs) {
                        if (r.times[0] == t) {
                            ValueIntegerChangeActionOperation.apply(
                                wb,
                                r.visVar,
                                Component.Visibility.GONE,
                            )
                        }
                    }
                }
                exitBtns[t] = (bx + 4f) to 964f
            }
            for (t in revTriggerTimes) {
                val bx = (bi++ * 14).toFloat()
                b.writeClickTriggerBox(bx, 960f) {
                    for (r in refs) {
                        if (r.times[1] == t) {
                            ValueIntegerChangeActionOperation.apply(
                                wb,
                                r.visVar,
                                Component.Visibility.VISIBLE,
                            )
                        }
                    }
                }
                revBtns[t] = (bx + 4f) to 964f
            }
        }

        val bytes = b.toBytes()
        val loaded = decodeDocument(bytes, 1000, 1000)
        val timeline = JSONArray()
        val checks = JSONArray()

        val initStep = paintStep("initial", frames = 2, animationTimeSeconds = 10.0)
        timeline.put(initStep)
        executeTimelineStep(loaded, initStep)
        checks.put(
            treeCheck("initial", extractTree(loaded.doc, hostRootSize(loaded.doc, loaded.ctx)))
        )

        fun verifyTok(r: Ref, stepId: String, label: String, expTok: String, isEnter: Boolean) {
            val card = loaded.doc.getComponent(r.cardId)!!
            val pc = loaded.ctx.recPaintContext
            paintCardWithRecording(loaded, card)
            val ctx = "${r.tc.name} $label"
            when {
                expTok == "D" -> {
                    assertWithMessage("$ctx direct saveLayer").that(pc.saveLayerCalls).isEqualTo(0)
                    assertWithMessage("$ctx direct drawRect")
                        .that(pc.recordedRects.size)
                        .isEqualTo(1)
                }
                expTok.startsWith("C:") -> {
                    val cf = expTok.split(":")
                    val expProg = cf[1].toFloat()
                    val expPainted = cf[2] == "1"
                    val progVar = if (isEnter) r.enterProgVar else r.exitProgVar
                    val progName = if (isEnter) r.enterProgName else r.exitProgName
                    assertWithMessage("$ctx progress")
                        .that(loaded.ctx.getFloat(progVar))
                        .isWithin(TOL)
                        .of(expProg)
                    assertWithMessage("$ctx saveLayer")
                        .that(pc.saveLayerCalls)
                        .isEqualTo(if (expPainted) 1 else 0)
                    assertWithMessage("$ctx drawRect")
                        .that(pc.recordedRects.size)
                        .isEqualTo(if (expPainted) 1 else 0)
                    checks.put(floatCheck(stepId, progName, expProg.toDouble()))
                }
                else -> error("Unknown CR paint token: $expTok")
            }
        }

        var prevT = 0L
        for (t in allTimes) {
            val advId = "t_$t"
            val advStep = advanceTimeStep(advId, t - prevT, "t=$t")
            timeline.put(advStep)
            executeTimelineStep(loaded, advStep)
            prevT = t

            for (r in refs) {
                val expParts = r.tc.expected.split(";")
                if (t == r.times[1]) verifyTok(r, advId, "beforeRev", expParts[0], isEnter = false)
                if (t == r.times[2]) verifyTok(r, advId, "revMid", expParts[1], isEnter = true)
                if (t == r.times[3]) verifyTok(r, advId, "revDone", expParts[2], isEnter = true)
            }

            if (exitTriggerTimes.contains(t)) {
                val (cx, cy) = exitBtns[t]!!
                val st = clickStep("exit_$t", cx, cy, "start_exit_at_$t")
                timeline.put(st)
                executeTimelineStep(loaded, st)
            }
            if (revTriggerTimes.contains(t)) {
                val (cx, cy) = revBtns[t]!!
                val st = clickStep("rev_$t", cx, cy, "reverse_at_$t")
                timeline.put(st)
                executeTimelineStep(loaded, st)
            }
        }
        val lastStepId = timeline.getJSONObject(timeline.length() - 1).getString("id")
        checks.put(treeCheck(lastStepId, extractTree(loaded.doc, null)))

        val gold =
            buildGoldJson(
                name = name,
                description =
                    "Lean 4 CUSTOM visibility mid-flight reversal oracles (${cases.size} vectors).",
                width = 1000,
                height = 1000,
                bytes = bytes,
                timeline = timeline,
                checks = checks,
            )
        return GoldBundle(name, gold.getString("description"), cases.size, gold)
    }

    // -----------------------------------------------------------------------------------------
    // Category 16: VISIBILITY_AND_HIERARCHY (100 vectors -> 4 files: HG, VI, CV, DT)
    // -----------------------------------------------------------------------------------------

    private fun generateVisibilityHierarchyBundles(cases: List<OracleCase>): List<GoldBundle> {
        val hg = cases.filter { it.spec.startsWith("HG|") }
        val vi = cases.filter { it.spec.startsWith("VI|") }
        val cv = cases.filter { it.spec.startsWith("CV|") }
        val dt = cases.filter { it.spec.startsWith("DT|") }
        return listOf(
            buildHiddenSilentBatch("lean_vis_hidden_silent", hg),
            buildInvisibleRoundTripBatch("lean_vis_invisible_roundtrip", vi),
            buildVisChainHitTestBatch("lean_vis_chain_hittest", cv),
            buildDepth3TreeAnimBatch("lean_depth3_tree_anim", dt),
        )
    }

    private fun buildHiddenSilentBatch(name: String, cases: List<OracleCase>): GoldBundle {
        val b = DocBuilder(1000, 1000)
        val wb = b.wb
        data class Ref(
            val idx: Int,
            val tc: OracleCase,
            val initVis: Int,
            val midVis: Int,
            val visVar: Int,
            val cardId: Int,
            val innerId: Int,
            val sibId: Int,
            val times: List<Long>,
        )

        val pre = cases.mapIndexed { i, tc ->
            val parts = tc.spec.split("|")
            val vp = parts[1].split(",").map { parseVis(it) }
            val isCustom = parts[2] == "C"
            val visVar = b.intVar(vp[0])
            val (enterFn, exitFn) =
                if (isCustom) {
                    val (ef, _) = b.customVisFn("hg${i}_ep")
                    val (xf, _) = b.customVisFn("hg${i}_xp")
                    ef to xf
                } else {
                    -1 to -1
                }
            val times = parts[6].split(",").map { it.toFloat().toLong() }
            Triple(Ref(i, tc, vp[0], vp[1], visVar, 0, 0, 0, times), enterFn, exitFn)
        }

        val t1Times = TreeSet<Long>().apply { pre.forEach { add(it.first.times[0]) } }
        val t2Times = TreeSet<Long>().apply { pre.forEach { add(it.first.times[2]) } }
        val allTimes = TreeSet<Long>().apply { pre.forEach { addAll(it.first.times) } }

        val refs = ArrayList<Ref>(cases.size)
        val btn1 = HashMap<Long, Pair<Float, Float>>()
        val btn2 = HashMap<Long, Pair<Float, Float>>()

        b.rootBox {
            for ((r, enterFn, exitFn) in pre) {
                val parts = r.tc.spec.split("|")
                val isCustom = parts[2] == "C"
                val seqs = parts[3].split(",")
                val dims = parts[4].split(",").map { it.toFloat() }
                val durs = parts[5].split(",").map { it.toFloat() }

                ColumnLayout.apply(
                    wb,
                    b.allocCompId(),
                    -1,
                    ColumnLayout.START,
                    ColumnLayout.TOP,
                    0f,
                )
                b.writeAnimDisabled()
                WidthModifierOperation.apply(
                    wb,
                    DimensionModifierOperation.Type.EXACT.ordinal,
                    dims[0],
                )
                HeightModifierOperation.apply(
                    wb,
                    DimensionModifierOperation.Type.EXACT.ordinal,
                    400f,
                )
                LayoutComponentContent.apply(wb, b.allocCompId())

                val cardId = b.allocCompId()
                BoxLayout.apply(wb, cardId, -1, BoxLayout.START, BoxLayout.TOP)
                b.writeAnimSpec(
                    animId = 100 + r.idx,
                    motDur = durs[0],
                    visDur = durs[1],
                    enterAnim =
                        if (isCustom) AnimationSpec.ANIMATION.CUSTOM
                        else AnimationSpec.ANIMATION.FADE_IN,
                    exitAnim =
                        if (isCustom) AnimationSpec.ANIMATION.CUSTOM
                        else AnimationSpec.ANIMATION.FADE_OUT,
                    enterSeq = parseSeq(seqs[1]),
                    exitSeq = parseSeq(seqs[0]),
                    enterFnId = enterFn,
                    exitFnId = exitFn,
                )
                WidthModifierOperation.apply(
                    wb,
                    DimensionModifierOperation.Type.EXACT.ordinal,
                    dims[0],
                )
                HeightModifierOperation.apply(
                    wb,
                    DimensionModifierOperation.Type.EXACT.ordinal,
                    dims[1],
                )
                BackgroundModifierOperation.apply(wb, 0, 0, 0, 0, 1f, 0.3f, 0.1f, 1f, 0)
                ComponentVisibilityOperation.apply(wb, r.visVar)
                LayoutComponentContent.apply(wb, b.allocCompId())

                val innerId = b.allocCompId()
                BoxLayout.apply(wb, innerId, -1, BoxLayout.START, BoxLayout.TOP)
                b.writeAnimDisabled()
                WidthModifierOperation.apply(
                    wb,
                    DimensionModifierOperation.Type.EXACT.ordinal,
                    dims[0] / 2f,
                )
                HeightModifierOperation.apply(
                    wb,
                    DimensionModifierOperation.Type.EXACT.ordinal,
                    dims[1] / 2f,
                )
                BackgroundModifierOperation.apply(wb, 0, 0, 0, 0, 0.2f, 0.4f, 0.8f, 1f, 0)
                LayoutComponentContent.apply(wb, b.allocCompId())
                ContainerEnd.apply(wb)
                ContainerEnd.apply(wb)

                ContainerEnd.apply(wb) // card content
                ContainerEnd.apply(wb) // card

                val sibId = b.allocCompId()
                BoxLayout.apply(wb, sibId, -1, BoxLayout.START, BoxLayout.TOP)
                b.writeAnimDisabled()
                WidthModifierOperation.apply(
                    wb,
                    DimensionModifierOperation.Type.EXACT.ordinal,
                    dims[0],
                )
                HeightModifierOperation.apply(
                    wb,
                    DimensionModifierOperation.Type.EXACT.ordinal,
                    40f,
                )
                LayoutComponentContent.apply(wb, b.allocCompId())
                ContainerEnd.apply(wb)
                ContainerEnd.apply(wb)

                ContainerEnd.apply(wb)
                ContainerEnd.apply(wb)
                refs.add(r.copy(cardId = cardId, innerId = innerId, sibId = sibId))
            }

            var bi = 0
            for (t in t1Times) {
                val bx = (bi++ * 14).toFloat()
                b.writeClickTriggerBox(bx, 960f) {
                    for (r in refs) if (r.times[0] == t)
                        ValueIntegerChangeActionOperation.apply(wb, r.visVar, r.midVis)
                }
                btn1[t] = (bx + 4f) to 964f
            }
            for (t in t2Times) {
                val bx = (bi++ * 14).toFloat()
                b.writeClickTriggerBox(bx, 960f) {
                    for (r in refs) if (r.times[2] == t)
                        ValueIntegerChangeActionOperation.apply(wb, r.visVar, r.initVis)
                }
                btn2[t] = (bx + 4f) to 964f
            }
        }

        val bytes = b.toBytes()
        val loaded = decodeDocument(bytes, 1000, 1000)
        val timeline = JSONArray()
        val checks = JSONArray()

        val initStep = paintStep("initial", frames = 2, animationTimeSeconds = 10.0)
        timeline.put(initStep)
        executeTimelineStep(loaded, initStep)
        checks.put(
            treeCheck("initial", extractTree(loaded.doc, hostRootSize(loaded.doc, loaded.ctx)))
        )

        var prevT = 0L
        for (t in allTimes) {
            val advId = "t_$t"
            val advStep = advanceTimeStep(advId, t - prevT, "t=$t")
            timeline.put(advStep)
            executeTimelineStep(loaded, advStep)
            prevT = t

            var stepId = advId
            if (t1Times.contains(t)) {
                val (cx, cy) = btn1[t]!!
                stepId = "to_mid_$t"
                val st = clickStep(stepId, cx, cy, "hidden_transition_1_at_$t")
                timeline.put(st)
                executeTimelineStep(loaded, st)
            }
            if (t2Times.contains(t)) {
                val (cx, cy) = btn2[t]!!
                stepId = "to_init_$t"
                val st = clickStep(stepId, cx, cy, "hidden_transition_2_at_$t")
                timeline.put(st)
                executeTimelineStep(loaded, st)
            }
            checks.put(treeCheck(stepId, extractTree(loaded.doc, null)))

            val pc = loaded.ctx.recPaintContext
            for (r in refs) {
                val expSteps = r.tc.expected.split(";").map { it.split(",") }
                val card = loaded.doc.getComponent(r.cardId)!!
                val inner = loaded.doc.getComponent(r.innerId)!!
                val sib = loaded.doc.getComponent(r.sibId)!!
                if (t == r.times[1] || t == r.times[3]) {
                    val si = if (t == r.times[1]) 0 else 1
                    val expVis = if (si == 0) r.midVis else r.initVis
                    paintCardWithRecording(loaded, card)
                    assertWithMessage("${r.tc.name} step$si silent")
                        .that(card.mComponentAnimation == null)
                        .isEqualTo(expSteps[si][0] == "1")
                    val alpha = card.mComponentAnimation?.presentedAlpha ?: 0f
                    assertWithMessage("${r.tc.name} step$si alpha")
                        .that(alpha)
                        .isWithin(TOL)
                        .of(expSteps[si][1].toFloat())
                    assertWithMessage("${r.tc.name} step$si drawRect==0")
                        .that(pc.recordedRects.size)
                        .isEqualTo(0)
                    assertWithMessage("${r.tc.name} step$si sib.y")
                        .that(sib.layoutY)
                        .isWithin(TOL)
                        .of(expSteps[si][2].toFloat())
                    assertVis("${r.tc.name} step$si card", card, expVis)
                    assertVis("${r.tc.name} step$si inner", inner, expVis)
                }
            }
        }

        val gold =
            buildGoldJson(
                name = name,
                description =
                    "Lean 4 GONE <-> INVISIBLE hidden-to-hidden silence oracles (${cases.size} vectors).",
                width = 1000,
                height = 1000,
                bytes = bytes,
                timeline = timeline,
                checks = checks,
            )
        return GoldBundle(name, gold.getString("description"), cases.size, gold)
    }

    private fun buildInvisibleRoundTripBatch(name: String, cases: List<OracleCase>): GoldBundle {
        val b = DocBuilder(1000, 1000)
        val wb = b.wb
        data class Ref(
            val idx: Int,
            val tc: OracleCase,
            val isCustom: Boolean,
            val visVar: Int,
            val enterFnId: Int,
            val exitFnId: Int,
            val enterProgName: String,
            val exitProgName: String,
            val enterProgVar: Int,
            val exitProgVar: Int,
            val cardId: Int,
            val innerId: Int,
            val sibId: Int,
            val times: List<Long>,
        )

        val pre = cases.mapIndexed { i, tc ->
            val parts = tc.spec.split("|")
            val isCustom = parts[1] == "C"
            val visVar = b.intVar(Component.Visibility.VISIBLE)
            val (ef, ep) = if (isCustom) b.customVisFn("vi${i}_ep") else (-1 to -1)
            val (xf, xp) = if (isCustom) b.customVisFn("vi${i}_xp") else (-1 to -1)
            val times = parts[5].split(",").map { it.toFloat().toLong() }
            Ref(i, tc, isCustom, visVar, ef, xf, "vi${i}_ep", "vi${i}_xp", ep, xp, 0, 0, 0, times)
        }

        val exitTimes = TreeSet<Long>().apply { pre.forEach { add(it.times[0]) } }
        val enterTimes = TreeSet<Long>().apply { pre.forEach { add(it.times[3]) } }
        val allTimes = TreeSet<Long>().apply { pre.forEach { addAll(it.times) } }

        val refs = ArrayList<Ref>(cases.size)
        val exitBtns = HashMap<Long, Pair<Float, Float>>()
        val enterBtns = HashMap<Long, Pair<Float, Float>>()

        b.rootBox {
            for (r in pre) {
                val parts = r.tc.spec.split("|")
                val seqs = parts[2].split(",")
                val dims = parts[3].split(",").map { it.toFloat() }
                val visDur = parts[4].toFloat()

                ColumnLayout.apply(
                    wb,
                    b.allocCompId(),
                    -1,
                    ColumnLayout.START,
                    ColumnLayout.TOP,
                    0f,
                )
                b.writeAnimDisabled()
                WidthModifierOperation.apply(
                    wb,
                    DimensionModifierOperation.Type.EXACT.ordinal,
                    dims[0],
                )
                HeightModifierOperation.apply(
                    wb,
                    DimensionModifierOperation.Type.EXACT.ordinal,
                    400f,
                )
                LayoutComponentContent.apply(wb, b.allocCompId())

                val cardId = b.allocCompId()
                BoxLayout.apply(wb, cardId, -1, BoxLayout.START, BoxLayout.TOP)
                b.writeAnimSpec(
                    animId = 100 + r.idx,
                    motDur = 200f,
                    visDur = visDur,
                    enterAnim =
                        if (r.isCustom) AnimationSpec.ANIMATION.CUSTOM
                        else AnimationSpec.ANIMATION.FADE_IN,
                    exitAnim =
                        if (r.isCustom) AnimationSpec.ANIMATION.CUSTOM
                        else AnimationSpec.ANIMATION.FADE_OUT,
                    enterSeq = parseSeq(seqs[1]),
                    exitSeq = parseSeq(seqs[0]),
                    enterFnId = r.enterFnId,
                    exitFnId = r.exitFnId,
                )
                WidthModifierOperation.apply(
                    wb,
                    DimensionModifierOperation.Type.EXACT.ordinal,
                    dims[0],
                )
                HeightModifierOperation.apply(
                    wb,
                    DimensionModifierOperation.Type.EXACT.ordinal,
                    dims[1],
                )
                BackgroundModifierOperation.apply(wb, 0, 0, 0, 0, 1f, 0.3f, 0.1f, 1f, 0)
                ComponentVisibilityOperation.apply(wb, r.visVar)
                LayoutComponentContent.apply(wb, b.allocCompId())

                val innerId = b.allocCompId()
                BoxLayout.apply(wb, innerId, -1, BoxLayout.START, BoxLayout.TOP)
                b.writeAnimDisabled()
                WidthModifierOperation.apply(
                    wb,
                    DimensionModifierOperation.Type.EXACT.ordinal,
                    dims[0] / 2f,
                )
                HeightModifierOperation.apply(
                    wb,
                    DimensionModifierOperation.Type.EXACT.ordinal,
                    dims[1] / 2f,
                )
                BackgroundModifierOperation.apply(wb, 0, 0, 0, 0, 0.2f, 0.4f, 0.8f, 1f, 0)
                LayoutComponentContent.apply(wb, b.allocCompId())
                ContainerEnd.apply(wb)
                ContainerEnd.apply(wb)

                ContainerEnd.apply(wb)
                ContainerEnd.apply(wb)

                val sibId = b.allocCompId()
                BoxLayout.apply(wb, sibId, -1, BoxLayout.START, BoxLayout.TOP)
                b.writeAnimDisabled()
                WidthModifierOperation.apply(
                    wb,
                    DimensionModifierOperation.Type.EXACT.ordinal,
                    dims[0],
                )
                HeightModifierOperation.apply(
                    wb,
                    DimensionModifierOperation.Type.EXACT.ordinal,
                    40f,
                )
                LayoutComponentContent.apply(wb, b.allocCompId())
                ContainerEnd.apply(wb)
                ContainerEnd.apply(wb)

                ContainerEnd.apply(wb)
                ContainerEnd.apply(wb)
                refs.add(r.copy(cardId = cardId, innerId = innerId, sibId = sibId))
            }

            var bi = 0
            for (t in exitTimes) {
                val bx = (bi++ * 14).toFloat()
                b.writeClickTriggerBox(bx, 960f) {
                    for (r in refs) {
                        if (r.times[0] == t) {
                            ValueIntegerChangeActionOperation.apply(
                                wb,
                                r.visVar,
                                Component.Visibility.INVISIBLE,
                            )
                        }
                    }
                }
                exitBtns[t] = (bx + 4f) to 964f
            }
            for (t in enterTimes) {
                val bx = (bi++ * 14).toFloat()
                b.writeClickTriggerBox(bx, 960f) {
                    for (r in refs) {
                        if (r.times[3] == t) {
                            ValueIntegerChangeActionOperation.apply(
                                wb,
                                r.visVar,
                                Component.Visibility.VISIBLE,
                            )
                        }
                    }
                }
                enterBtns[t] = (bx + 4f) to 964f
            }
        }

        val bytes = b.toBytes()
        val loaded = decodeDocument(bytes, 1000, 1000)
        val timeline = JSONArray()
        val checks = JSONArray()

        val initStep = paintStep("initial", frames = 2, animationTimeSeconds = 10.0)
        timeline.put(initStep)
        executeTimelineStep(loaded, initStep)
        checks.put(
            treeCheck("initial", extractTree(loaded.doc, hostRootSize(loaded.doc, loaded.ctx)))
        )

        val pc = loaded.ctx.recPaintContext
        var prevT = 0L
        for (t in allTimes) {
            val advId = "t_$t"
            val advStep = advanceTimeStep(advId, t - prevT, "t=$t")
            timeline.put(advStep)
            executeTimelineStep(loaded, advStep)
            prevT = t

            var capturedTree = false
            for (r in refs) {
                val expParts = r.tc.expected.split(";").map { it.split(",") }
                val card = loaded.doc.getComponent(r.cardId)!!
                val inner = loaded.doc.getComponent(r.innerId)!!
                val sib = loaded.doc.getComponent(r.sibId)!!

                if (t == r.times[1] || t == r.times[4]) {
                    val isEnter = t == r.times[4]
                    val ep = if (isEnter) expParts[2] else expParts[0]
                    paintCardWithRecording(loaded, card)
                    assertWithMessage("${r.tc.name} t=$t sib.y")
                        .that(sib.layoutY)
                        .isWithin(TOL)
                        .of(ep[0].toFloat())
                    if (r.isCustom) {
                        val pv = if (isEnter) r.enterProgVar else r.exitProgVar
                        val pn = if (isEnter) r.enterProgName else r.exitProgName
                        assertWithMessage("${r.tc.name} t=$t custom prog")
                            .that(loaded.ctx.getFloat(pv))
                            .isWithin(TOL)
                            .of(ep[1].toFloat())
                        checks.put(floatCheck(advId, pn, ep[1].toDouble()))
                    } else {
                        assertWithMessage("${r.tc.name} t=$t anim non-null")
                            .that(card.mComponentAnimation)
                            .isNotNull()
                        assertWithMessage("${r.tc.name} t=$t fade alpha")
                            .that(card.mComponentAnimation!!.presentedAlpha)
                            .isWithin(TOL)
                            .of(ep[1].toFloat())
                    }
                    assertWithMessage("${r.tc.name} t=$t saveLayer")
                        .that(pc.saveLayerCalls)
                        .isEqualTo(1)
                    assertWithMessage("${r.tc.name} t=$t card+inner drawRect")
                        .that(pc.recordedRects.size)
                        .isEqualTo(2)
                    if (!capturedTree) {
                        checks.put(treeCheck(advId, extractTree(loaded.doc, null)))
                        capturedTree = true
                    }
                } else if (t == r.times[2] || t == r.times[5]) {
                    val isEnter = t == r.times[5]
                    val ep = if (isEnter) expParts[3] else expParts[1]
                    assertWithMessage("${r.tc.name} t=$t done sib.y")
                        .that(sib.layoutY)
                        .isWithin(TOL)
                        .of(ep[0].toFloat())
                    assertVis("${r.tc.name} t=$t done inner", inner, parseVis(ep[1]))
                    if (!capturedTree) {
                        checks.put(treeCheck(advId, extractTree(loaded.doc, null)))
                        capturedTree = true
                    }
                }
            }

            if (exitTimes.contains(t)) {
                val (cx, cy) = exitBtns[t]!!
                val st = clickStep("hide_$t", cx, cy, "to_invisible_at_$t")
                timeline.put(st)
                executeTimelineStep(loaded, st)
            }
            if (enterTimes.contains(t)) {
                val (cx, cy) = enterBtns[t]!!
                val st = clickStep("show_$t", cx, cy, "to_visible_at_$t")
                timeline.put(st)
                executeTimelineStep(loaded, st)
            }
        }

        val gold =
            buildGoldJson(
                name = name,
                description =
                    "Lean 4 VISIBLE <-> INVISIBLE round-trip animation & layout preservation " +
                        "oracles (${cases.size} vectors).",
                width = 1000,
                height = 1000,
                bytes = bytes,
                timeline = timeline,
                checks = checks,
                unasserted =
                    listOf(
                        UnassertedEntry(
                            "fade_alphas",
                            "FADE_IN/FADE_OUT intermediate alpha values on non-custom VI vectors have no v2 scalar probe; CUSTOM progress is asserted via float checks and all FADE alphas are verified directly against Lean by JVM wire test",
                        )
                    ),
            )
        return GoldBundle(name, gold.getString("description"), cases.size, gold)
    }

    private fun buildVisChainHitTestBatch(name: String, cases: List<OracleCase>): GoldBundle {
        val cols = 8
        val cellW = 200
        val cellH = 200
        val docW = cols * cellW
        val docH = ((cases.size + cols - 1) / cols) * cellH + 40

        val b = DocBuilder(docW, docH)
        val wb = b.wb
        val hitVar = b.namedInt("hit_target", -1)

        data class Ref(
            val tc: OracleCase,
            val vGp: Int,
            val vP: Int,
            val vCh: Int,
            val gpVar: Int,
            val pVar: Int,
            val chVar: Int,
            val childId: Int,
            val clickX: Float,
            val clickY: Float,
        )

        val tripleVars =
            cases.indices.map {
                Triple(
                    b.intVar(Component.Visibility.VISIBLE),
                    b.intVar(Component.Visibility.VISIBLE),
                    b.intVar(Component.Visibility.VISIBLE),
                )
            }
        val refs = ArrayList<Ref>(cases.size)

        b.rootBox {
            // Miss catcher
            BoxLayout.apply(wb, b.allocCompId(), -1, BoxLayout.START, BoxLayout.TOP)
            b.writeAnimDisabled()
            WidthModifierOperation.apply(
                wb,
                DimensionModifierOperation.Type.EXACT.ordinal,
                docW.toFloat(),
            )
            HeightModifierOperation.apply(
                wb,
                DimensionModifierOperation.Type.EXACT.ordinal,
                docH.toFloat(),
            )
            ClickModifierOperation.apply(wb)
            ValueIntegerChangeActionOperation.apply(wb, hitVar, 0)
            ContainerEnd.apply(wb)
            LayoutComponentContent.apply(wb, b.allocCompId())
            ContainerEnd.apply(wb)
            ContainerEnd.apply(wb)

            for ((i, tc) in cases.withIndex()) {
                val parts = tc.spec.split("|")
                val vt = parts[1].split(",").map { parseVis(it) }
                val hasBg = parts[2] == "1"
                val (gpVar, pVar, chVar) = tripleVars[i]
                val ox = ((i % cols) * cellW).toFloat()
                val oy = ((i / cols) * cellH).toFloat()

                // Cell rootBox at (ox, oy)
                BoxLayout.apply(wb, b.allocCompId(), -1, BoxLayout.START, BoxLayout.TOP)
                b.writeAnimDisabled()
                PaddingModifierOperation.apply(wb, ox, oy, 0f, 0f)
                WidthModifierOperation.apply(
                    wb,
                    DimensionModifierOperation.Type.EXACT.ordinal,
                    200f,
                )
                HeightModifierOperation.apply(
                    wb,
                    DimensionModifierOperation.Type.EXACT.ordinal,
                    200f,
                )
                LayoutComponentContent.apply(wb, b.allocCompId())

                if (hasBg) {
                    BoxLayout.apply(wb, b.allocCompId(), -1, BoxLayout.START, BoxLayout.TOP)
                    b.writeAnimDisabled()
                    WidthModifierOperation.apply(
                        wb,
                        DimensionModifierOperation.Type.EXACT.ordinal,
                        200f,
                    )
                    HeightModifierOperation.apply(
                        wb,
                        DimensionModifierOperation.Type.EXACT.ordinal,
                        200f,
                    )
                    ClickModifierOperation.apply(wb)
                    ValueIntegerChangeActionOperation.apply(wb, hitVar, 99)
                    ContainerEnd.apply(wb)
                    LayoutComponentContent.apply(wb, b.allocCompId())
                    ContainerEnd.apply(wb)
                    ContainerEnd.apply(wb)
                }

                // gp -> p -> child
                BoxLayout.apply(wb, b.allocCompId(), -1, BoxLayout.START, BoxLayout.TOP)
                b.writeAnimDisabled()
                WidthModifierOperation.apply(
                    wb,
                    DimensionModifierOperation.Type.EXACT.ordinal,
                    200f,
                )
                HeightModifierOperation.apply(
                    wb,
                    DimensionModifierOperation.Type.EXACT.ordinal,
                    200f,
                )
                ComponentVisibilityOperation.apply(wb, gpVar)
                LayoutComponentContent.apply(wb, b.allocCompId())

                BoxLayout.apply(wb, b.allocCompId(), -1, BoxLayout.START, BoxLayout.TOP)
                b.writeAnimDisabled()
                WidthModifierOperation.apply(
                    wb,
                    DimensionModifierOperation.Type.EXACT.ordinal,
                    200f,
                )
                HeightModifierOperation.apply(
                    wb,
                    DimensionModifierOperation.Type.EXACT.ordinal,
                    200f,
                )
                ComponentVisibilityOperation.apply(wb, pVar)
                LayoutComponentContent.apply(wb, b.allocCompId())

                val childId = b.allocCompId()
                BoxLayout.apply(wb, childId, -1, BoxLayout.START, BoxLayout.TOP)
                b.writeAnimDisabled()
                WidthModifierOperation.apply(
                    wb,
                    DimensionModifierOperation.Type.EXACT.ordinal,
                    200f,
                )
                HeightModifierOperation.apply(
                    wb,
                    DimensionModifierOperation.Type.EXACT.ordinal,
                    200f,
                )
                ComponentVisibilityOperation.apply(wb, chVar)
                ClickModifierOperation.apply(wb)
                ValueIntegerChangeActionOperation.apply(wb, hitVar, 30)
                ContainerEnd.apply(wb)
                LayoutComponentContent.apply(wb, b.allocCompId())
                ContainerEnd.apply(wb)
                ContainerEnd.apply(wb)

                ContainerEnd.apply(wb) // p content
                ContainerEnd.apply(wb) // p
                ContainerEnd.apply(wb) // gp content
                ContainerEnd.apply(wb) // gp
                ContainerEnd.apply(wb) // cell content
                ContainerEnd.apply(wb) // cell

                refs.add(
                    Ref(tc, vt[0], vt[1], vt[2], gpVar, pVar, chVar, childId, ox + 100f, oy + 100f)
                )
            }

            // Button 1: apply (vGp, vP, vCh) to all 40 chains
            val btnY = (docH - 30).toFloat()
            b.writeClickTriggerBox(10f, btnY) {
                for (r in refs) {
                    ValueIntegerChangeActionOperation.apply(wb, r.gpVar, r.vGp)
                    ValueIntegerChangeActionOperation.apply(wb, r.pVar, r.vP)
                    ValueIntegerChangeActionOperation.apply(wb, r.chVar, r.vCh)
                }
            }
            // Button 2: recover all 40 chains to (V, V, V)
            b.writeClickTriggerBox(30f, btnY) {
                for (r in refs) {
                    ValueIntegerChangeActionOperation.apply(
                        wb,
                        r.gpVar,
                        Component.Visibility.VISIBLE,
                    )
                    ValueIntegerChangeActionOperation.apply(
                        wb,
                        r.pVar,
                        Component.Visibility.VISIBLE,
                    )
                    ValueIntegerChangeActionOperation.apply(
                        wb,
                        r.chVar,
                        Component.Visibility.VISIBLE,
                    )
                }
            }
        }

        val bytes = b.toBytes()
        val loaded = decodeDocument(bytes, docW, docH)
        val timeline = JSONArray()
        val checks = JSONArray()
        val btnY = (docH - 30).toFloat() + 4f

        val initStep = paintStep("initial", frames = 2, animationTimeSeconds = 10.0)
        timeline.put(initStep)
        executeTimelineStep(loaded, initStep)

        // Apply (vGp, vP, vCh)
        val applyStep = clickStep("apply_vis", 14f, btnY, "apply_3_level_vis")
        timeline.put(applyStep)
        executeTimelineStep(loaded, applyStep)
        checks.put(treeCheck("apply_vis", extractTree(loaded.doc, null)))

        // Click-probe every chain in phase 1
        for ((i, r) in refs.withIndex()) {
            val expStates = r.tc.expected.split("|").map { it.split(",") }
            val expEff = parseVis(expStates[0][0])
            val expHit = if (expStates[0][2] == "-") 0 else expStates[0][2].toInt()
            assertVis("${r.tc.name} phase1 child", loaded.doc.getComponent(r.childId)!!, expEff)

            val sid = "probe1_$i"
            val st = clickStep(sid, r.clickX, r.clickY, "${r.tc.name}_phase1")
            timeline.put(st)
            executeTimelineStep(loaded, st)
            assertWithMessage("${r.tc.name} phase1 hit")
                .that(loaded.ctx.getInteger(hitVar))
                .isEqualTo(expHit)
            checks.put(intCheck(sid, "hit_target", expHit))
        }

        // Recover all chains to (V, V, V)
        val recStep = clickStep("recover_vis", 34f, btnY, "recover_to_visible")
        timeline.put(recStep)
        executeTimelineStep(loaded, recStep)
        checks.put(treeCheck("recover_vis", extractTree(loaded.doc, null)))

        // Click-probe every chain in recovery phase
        for ((i, r) in refs.withIndex()) {
            val expStates = r.tc.expected.split("|").map { it.split(",") }
            val recEff = parseVis(expStates[1][0])
            val recHit = if (expStates[1][2] == "-") 0 else expStates[1][2].toInt()
            assertVis("${r.tc.name} recovery child", loaded.doc.getComponent(r.childId)!!, recEff)

            val sid = "probe2_$i"
            val st = clickStep(sid, r.clickX, r.clickY, "${r.tc.name}_recovery")
            timeline.put(st)
            executeTimelineStep(loaded, st)
            assertWithMessage("${r.tc.name} recovery hit")
                .that(loaded.ctx.getInteger(hitVar))
                .isEqualTo(recHit)
            checks.put(intCheck(sid, "hit_target", recHit))
        }

        val gold =
            buildGoldJson(
                name = name,
                description =
                    "Lean 4 3-level parent-child visibility composition, hit-test fallthrough, " +
                        "and dynamic recovery oracles (${cases.size} vectors).",
                width = docW,
                height = docH,
                bytes = bytes,
                timeline = timeline,
                checks = checks,
            )
        return GoldBundle(name, gold.getString("description"), cases.size, gold)
    }

    private fun buildDepth3TreeAnimBatch(name: String, cases: List<OracleCase>): GoldBundle {
        val b = DocBuilder(1000, 1000)
        val wb = b.wb

        data class RectVars(val wrapW: Int, val wrapH: Int, val w: Int, val h: Int)
        data class Ref(
            val idx: Int,
            val tc: OracleCase,
            val gpV: RectVars,
            val pV: RectVars,
            val cV: RectVars,
            val gpVisVar: Int,
            val gp1: FloatArray,
            val p1: FloatArray,
            val c1: FloatArray,
            val gp3: FloatArray,
            val p3: FloatArray,
            val c3: FloatArray,
            val times: List<Long>, // t1, tMid, tDone, t2, t2Done, t3
            val gpId: Int,
            val pId: Int,
            val cId: Int,
            val pRootVars: IntArray, // POS_ROOT_X, POS_ROOT_Y
            val cValVars: IntArray, // POS_X, POS_Y, POS_ROOT_X, POS_ROOT_Y, WIDTH, HEIGHT
        )

        fun parseR(s: String) = s.split(",").map { it.toFloat() }.toFloatArray()
        fun allocRect(r: FloatArray) =
            RectVars(
                b.floatVar(r[0] + r[2]),
                b.floatVar(r[1] + r[3]),
                b.floatVar(r[2]),
                b.floatVar(r[3]),
            )

        val pre = cases.mapIndexed { i, tc ->
            val p = tc.spec.split("|")
            val gp0 = parseR(p[1])
            val p0 = parseR(p[2])
            val c0 = parseR(p[3])
            val gp1 = parseR(p[4])
            val p1 = parseR(p[5])
            val c1 = parseR(p[6])
            val gp3 = parseR(p[7])
            val p3 = parseR(p[8])
            val c3 = parseR(p[9])
            val times = p[10].split(",").drop(2).map { it.toFloat().toLong() }
            val gpV = allocRect(gp0)
            val pV = allocRect(p0)
            val cV = allocRect(c0)
            val gpVisVar = b.intVar(Component.Visibility.VISIBLE)
            val pRootVars = intArrayOf(b.namedFloat("dt${i}_prx"), b.namedFloat("dt${i}_pry"))
            val cValVars =
                intArrayOf(
                    b.namedFloat("dt${i}_cx"),
                    b.namedFloat("dt${i}_cy"),
                    b.namedFloat("dt${i}_crx"),
                    b.namedFloat("dt${i}_cry"),
                    b.namedFloat("dt${i}_cw"),
                    b.namedFloat("dt${i}_ch"),
                )
            Ref(
                i,
                tc,
                gpV,
                pV,
                cV,
                gpVisVar,
                gp1,
                p1,
                c1,
                gp3,
                p3,
                c3,
                times,
                0,
                0,
                0,
                pRootVars,
                cValVars,
            )
        }

        val t1Times = TreeSet<Long>().apply { pre.forEach { add(it.times[0]) } }
        val t2Times = TreeSet<Long>().apply { pre.forEach { add(it.times[3]) } }
        val t3Times = TreeSet<Long>().apply { pre.forEach { add(it.times[5]) } }
        val allTimes = TreeSet<Long>().apply { pre.forEach { addAll(it.times) } }

        val refs = ArrayList<Ref>(cases.size)
        val btn1 = HashMap<Long, Pair<Float, Float>>()
        val btn2 = HashMap<Long, Pair<Float, Float>>()
        val btn3 = HashMap<Long, Pair<Float, Float>>()

        fun emitSetRect(rv: RectVars, r: FloatArray) {
            ValueFloatChangeActionOperation.apply(wb, rv.wrapW, r[0] + r[2])
            ValueFloatChangeActionOperation.apply(wb, rv.wrapH, r[1] + r[3])
            ValueFloatChangeActionOperation.apply(wb, rv.w, r[2])
            ValueFloatChangeActionOperation.apply(wb, rv.h, r[3])
        }

        b.rootBox {
            for (r in pre) {
                val td = r.tc.spec.split("|")[10].split(",").map { it.toFloat() }
                val dur = td[0]
                val visDur = td[1]

                // gpWrap (END/BOTTOM, disabled) positions gp at (gp.x, gp.y)
                BoxLayout.apply(wb, b.allocCompId(), -1, BoxLayout.END, BoxLayout.BOTTOM)
                b.writeAnimDisabled()
                WidthModifierOperation.apply(
                    wb,
                    DimensionModifierOperation.Type.EXACT.ordinal,
                    Utils.asNan(r.gpV.wrapW),
                )
                HeightModifierOperation.apply(
                    wb,
                    DimensionModifierOperation.Type.EXACT.ordinal,
                    Utils.asNan(r.gpV.wrapH),
                )
                LayoutComponentContent.apply(wb, b.allocCompId())

                // gp (with Scroll H/V after EXACT size so pWrap is never clamped even if p.x+p.w >
                // gp.w)
                val gpId = b.allocCompId()
                BoxLayout.apply(wb, gpId, -1, BoxLayout.START, BoxLayout.TOP)
                b.writeAnimSpec(animId = 100 + r.idx * 3, motDur = dur, visDur = visDur)
                WidthModifierOperation.apply(
                    wb,
                    DimensionModifierOperation.Type.EXACT.ordinal,
                    Utils.asNan(r.gpV.w),
                )
                HeightModifierOperation.apply(
                    wb,
                    DimensionModifierOperation.Type.EXACT.ordinal,
                    Utils.asNan(r.gpV.h),
                )
                ScrollModifierOperation.apply(wb, 1, 0f, 0f, 0f)
                ContainerEnd.apply(wb)
                ScrollModifierOperation.apply(wb, 0, 0f, 0f, 0f)
                ContainerEnd.apply(wb)
                ComponentVisibilityOperation.apply(wb, r.gpVisVar)
                LayoutComponentContent.apply(wb, b.allocCompId())

                // pWrap
                BoxLayout.apply(wb, b.allocCompId(), -1, BoxLayout.END, BoxLayout.BOTTOM)
                b.writeAnimDisabled()
                WidthModifierOperation.apply(
                    wb,
                    DimensionModifierOperation.Type.EXACT.ordinal,
                    Utils.asNan(r.pV.wrapW),
                )
                HeightModifierOperation.apply(
                    wb,
                    DimensionModifierOperation.Type.EXACT.ordinal,
                    Utils.asNan(r.pV.wrapH),
                )
                LayoutComponentContent.apply(wb, b.allocCompId())

                // parent
                val pId = b.allocCompId()
                BoxLayout.apply(wb, pId, -1, BoxLayout.START, BoxLayout.TOP)
                b.writeAnimSpec(animId = 100 + r.idx * 3 + 1, motDur = dur, visDur = visDur)
                WidthModifierOperation.apply(
                    wb,
                    DimensionModifierOperation.Type.EXACT.ordinal,
                    Utils.asNan(r.pV.w),
                )
                HeightModifierOperation.apply(
                    wb,
                    DimensionModifierOperation.Type.EXACT.ordinal,
                    Utils.asNan(r.pV.h),
                )
                ScrollModifierOperation.apply(wb, 1, 0f, 0f, 0f)
                ContainerEnd.apply(wb)
                ScrollModifierOperation.apply(wb, 0, 0f, 0f, 0f)
                ContainerEnd.apply(wb)
                LayoutComponentContent.apply(wb, b.allocCompId())

                // cWrap
                BoxLayout.apply(wb, b.allocCompId(), -1, BoxLayout.END, BoxLayout.BOTTOM)
                b.writeAnimDisabled()
                WidthModifierOperation.apply(
                    wb,
                    DimensionModifierOperation.Type.EXACT.ordinal,
                    Utils.asNan(r.cV.wrapW),
                )
                HeightModifierOperation.apply(
                    wb,
                    DimensionModifierOperation.Type.EXACT.ordinal,
                    Utils.asNan(r.cV.wrapH),
                )
                LayoutComponentContent.apply(wb, b.allocCompId())

                // child
                val cId = b.allocCompId()
                BoxLayout.apply(wb, cId, -1, BoxLayout.START, BoxLayout.TOP)
                b.writeAnimSpec(animId = 100 + r.idx * 3 + 2, motDur = dur, visDur = visDur)
                WidthModifierOperation.apply(
                    wb,
                    DimensionModifierOperation.Type.EXACT.ordinal,
                    Utils.asNan(r.cV.w),
                )
                HeightModifierOperation.apply(
                    wb,
                    DimensionModifierOperation.Type.EXACT.ordinal,
                    Utils.asNan(r.cV.h),
                )
                LayoutComponentContent.apply(wb, b.allocCompId())
                ContainerEnd.apply(wb)
                ContainerEnd.apply(wb)

                ContainerEnd.apply(wb) // cWrap content
                ContainerEnd.apply(wb) // cWrap
                ContainerEnd.apply(wb) // parent content
                ContainerEnd.apply(wb) // parent
                ContainerEnd.apply(wb) // pWrap content
                ContainerEnd.apply(wb) // pWrap
                ContainerEnd.apply(wb) // gp content
                ContainerEnd.apply(wb) // gp
                ContainerEnd.apply(wb) // gpWrap content
                ContainerEnd.apply(wb) // gpWrap

                b.addComponentValue(ComponentValue.POS_ROOT_X, pId, r.pRootVars[0])
                b.addComponentValue(ComponentValue.POS_ROOT_Y, pId, r.pRootVars[1])
                b.addComponentValue(ComponentValue.POS_X, cId, r.cValVars[0])
                b.addComponentValue(ComponentValue.POS_Y, cId, r.cValVars[1])
                b.addComponentValue(ComponentValue.POS_ROOT_X, cId, r.cValVars[2])
                b.addComponentValue(ComponentValue.POS_ROOT_Y, cId, r.cValVars[3])
                b.addComponentValue(ComponentValue.WIDTH, cId, r.cValVars[4])
                b.addComponentValue(ComponentValue.HEIGHT, cId, r.cValVars[5])

                refs.add(r.copy(gpId = gpId, pId = pId, cId = cId))
            }

            var bi = 0
            for (t in t1Times) {
                val bx = (bi++ * 14).toFloat()
                b.writeClickTriggerBox(bx, 960f) {
                    for (r in refs) {
                        if (r.times[0] == t) {
                            emitSetRect(r.gpV, r.gp1)
                            emitSetRect(r.pV, r.p1)
                            emitSetRect(r.cV, r.c1)
                        }
                    }
                }
                btn1[t] = (bx + 4f) to 964f
            }
            for (t in t2Times) {
                val bx = (bi++ * 14).toFloat()
                b.writeClickTriggerBox(bx, 960f) {
                    for (r in refs) {
                        if (r.times[3] == t) {
                            ValueIntegerChangeActionOperation.apply(
                                wb,
                                r.gpVisVar,
                                Component.Visibility.GONE,
                            )
                        }
                    }
                }
                btn2[t] = (bx + 4f) to 964f
            }
            for (t in t3Times) {
                val bx = (bi++ * 14).toFloat()
                b.writeClickTriggerBox(bx, 960f) {
                    for (r in refs) {
                        if (r.times[5] == t) {
                            ValueIntegerChangeActionOperation.apply(
                                wb,
                                r.gpVisVar,
                                Component.Visibility.VISIBLE,
                            )
                            emitSetRect(r.gpV, r.gp3)
                            emitSetRect(r.pV, r.p3)
                            emitSetRect(r.cV, r.c3)
                        }
                    }
                }
                btn3[t] = (bx + 4f) to 964f
            }
        }

        val bytes = b.toBytes()
        val loaded = decodeDocument(bytes, 1000, 1000)
        val timeline = JSONArray()
        val checks = JSONArray()

        val initStep = paintStep("initial", frames = 2, animationTimeSeconds = 10.0)
        timeline.put(initStep)
        executeTimelineStep(loaded, initStep)
        checks.put(
            treeCheck("initial", extractTree(loaded.doc, hostRootSize(loaded.doc, loaded.ctx)))
        )

        val cNames = arrayOf("cx", "cy", "crx", "cry", "cw", "ch")
        var prevT = 0L
        for (t in allTimes) {
            val advId = "t_$t"
            val advStep = advanceTimeStep(advId, t - prevT, "t=$t")
            timeline.put(advStep)
            executeTimelineStep(loaded, advStep)
            prevT = t

            var stepId = advId
            if (t1Times.contains(t)) {
                val (cx, cy) = btn1[t]!!
                stepId = "move1_$t"
                val st = clickStep(stepId, cx, cy, "frame1_motion_at_$t")
                timeline.put(st)
                executeTimelineStep(loaded, st)
            }
            if (t2Times.contains(t)) {
                val (cx, cy) = btn2[t]!!
                stepId = "hide_gp_$t"
                val st = clickStep(stepId, cx, cy, "gp_gone_at_$t")
                timeline.put(st)
                executeTimelineStep(loaded, st)
            }
            if (t3Times.contains(t)) {
                val (cx, cy) = btn3[t]!!
                stepId = "reenter_gp_$t"
                val st = clickStep(stepId, cx, cy, "gp_reenter_at_$t")
                timeline.put(st)
                executeTimelineStep(loaded, st)
            }

            var needTree = false
            for (r in refs) {
                val expParts = r.tc.expected.split("|")
                val gp = loaded.doc.getComponent(r.gpId)!!
                val p = loaded.doc.getComponent(r.pId)!!
                val c = loaded.doc.getComponent(r.cId)!!
                if (t == r.times[1]) {
                    val expPMid = expParts[0].split(",").map { it.toFloat() }
                    val expCMid = expParts[1].split(",").map { it.toFloat() }
                    assertWithMessage("${r.tc.name} tMid p.rx")
                        .that(loaded.ctx.getFloat(r.pRootVars[0]))
                        .isWithin(TOL)
                        .of(expPMid[0])
                    assertWithMessage("${r.tc.name} tMid p.ry")
                        .that(loaded.ctx.getFloat(r.pRootVars[1]))
                        .isWithin(TOL)
                        .of(expPMid[1])
                    checks.put(floatCheck(stepId, "dt${r.idx}_prx", expPMid[0].toDouble()))
                    checks.put(floatCheck(stepId, "dt${r.idx}_pry", expPMid[1].toDouble()))
                    for (k in 0..5) {
                        assertWithMessage("${r.tc.name} tMid c.${cNames[k]}")
                            .that(loaded.ctx.getFloat(r.cValVars[k]))
                            .isWithin(TOL)
                            .of(expCMid[k])
                        checks.put(
                            floatCheck(stepId, "dt${r.idx}_${cNames[k]}", expCMid[k].toDouble())
                        )
                    }
                }
                if (t == r.times[2]) {
                    val expCDone = expParts[2].split(",").map { it.toFloat() }
                    for (k in 0..5) {
                        assertWithMessage("${r.tc.name} tDone c.${cNames[k]}")
                            .that(loaded.ctx.getFloat(r.cValVars[k]))
                            .isWithin(TOL)
                            .of(expCDone[k])
                        checks.put(
                            floatCheck(stepId, "dt${r.idx}_${cNames[k]}", expCDone[k].toDouble())
                        )
                    }
                }
                if (t == r.times[4]) {
                    assertWithMessage("${r.tc.name} t2Done gp gone").that(gp.isGone).isTrue()
                    needTree = true
                }
                if (t == r.times[5]) {
                    val expP3 = expParts[3].split(",")
                    val expC3 = expParts[4].split(",")
                    val expC3Root = expParts[5].split(",").map { it.toFloat() }
                    assertRect("${r.tc.name} frame3 p", p, expP3.subList(0, 4).map { it.toFloat() })
                    assertWithMessage("${r.tc.name} frame3 p snapped")
                        .that(p.mComponentAnimation != null)
                        .isEqualTo(expP3[4] == "1")
                    assertRect("${r.tc.name} frame3 c", c, expC3.subList(0, 4).map { it.toFloat() })
                    assertWithMessage("${r.tc.name} frame3 c snapped")
                        .that(c.mComponentAnimation != null)
                        .isEqualTo(expC3[4] == "1")
                    assertWithMessage("${r.tc.name} frame3 c.POS_ROOT_X")
                        .that(loaded.ctx.getFloat(r.cValVars[2]))
                        .isWithin(TOL)
                        .of(expC3Root[0])
                    assertWithMessage("${r.tc.name} frame3 c.POS_ROOT_Y")
                        .that(loaded.ctx.getFloat(r.cValVars[3]))
                        .isWithin(TOL)
                        .of(expC3Root[1])
                    checks.put(floatCheck(stepId, "dt${r.idx}_crx", expC3Root[0].toDouble()))
                    checks.put(floatCheck(stepId, "dt${r.idx}_cry", expC3Root[1].toDouble()))
                    needTree = true
                }
            }
            if (needTree) {
                checks.put(treeCheck(stepId, extractTree(loaded.doc, null)))
            }
        }

        val gold =
            buildGoldJson(
                name = name,
                description =
                    "Lean 4 depth-3 2D multi-ancestor tickTree POS_ROOT_X/Y propagation & " +
                        "ancestor GONE -> VISIBLE re-entry snap oracles (${cases.size} vectors).",
                width = 1000,
                height = 1000,
                bytes = bytes,
                timeline = timeline,
                checks = checks,
            )
        return GoldBundle(name, gold.getString("description"), cases.size, gold)
    }

    // -----------------------------------------------------------------------------------------
    // Category 17: DEEP_COLLAPSIBLE_AND_EASING (100 vectors -> 4 files: D3 H, D3 V, OE OV, OE BN)
    // -----------------------------------------------------------------------------------------

    private fun generateDeepCollapsibleAndEasingBundles(cases: List<OracleCase>): List<GoldBundle> {
        val d3H = cases.filter { it.spec.startsWith("D3|H|") }
        val d3V = cases.filter { it.spec.startsWith("D3|V|") }
        val oeOv = cases.filter { it.spec.startsWith("OE|OV|") }
        val oeBn = cases.filter { it.spec.startsWith("OE|BN|") }
        return listOf(
            buildDepth3CollapsibleBatch("lean_depth3_collapsible_row", d3H, horiz = true),
            buildDepth3CollapsibleBatch("lean_depth3_collapsible_column", d3V, horiz = false),
            buildNonlinearEasingBatch("lean_easing_overshoot", oeOv, "CUBIC_OVERSHOOT"),
            buildNonlinearEasingBatch("lean_easing_bounce", oeBn, "EASE_OUT_BOUNCE"),
        )
    }

    private fun buildDepth3CollapsibleBatch(
        name: String,
        cases: List<OracleCase>,
        horiz: Boolean,
    ): GoldBundle {
        val b = DocBuilder(1000, 1000)
        val wb = b.wb
        val prioOri = if (horiz) CollapsiblePriority.HORIZONTAL else CollapsiblePriority.VERTICAL
        val crossDim = 120f

        fun writeMainExact(v: Float) {
            if (horiz)
                WidthModifierOperation.apply(wb, DimensionModifierOperation.Type.EXACT.ordinal, v)
            else HeightModifierOperation.apply(wb, DimensionModifierOperation.Type.EXACT.ordinal, v)
        }
        fun writeCrossExact(v: Float) {
            if (horiz)
                HeightModifierOperation.apply(wb, DimensionModifierOperation.Type.EXACT.ordinal, v)
            else WidthModifierOperation.apply(wb, DimensionModifierOperation.Type.EXACT.ordinal, v)
        }

        data class Ref(
            val tc: OracleCase,
            val limVar: Int,
            val limits: List<Float>,
            val outerId: Int,
            val midId: Int,
            val midLeafId: Int,
            val innerId: Int,
            val innerIds: Map<Int, Int>,
        )

        val limVars = cases.map { b.floatVar(it.spec.split("|")[6].split(",")[0].toFloat()) }
        val refs = ArrayList<Ref>(cases.size)

        b.rootBox {
            for ((i, tc) in cases.withIndex()) {
                val parts = tc.spec.split("|")
                val outerSp = parts[2].toFloat()
                val leaf1Spec = parts[3].split(",")
                val leaf1Weighted = leaf1Spec[0] == "W"
                val leaf1Dim = leaf1Spec[1].toFloat()
                val midSpec = parts[4].split(",").map { it.toFloat() }
                val midPadSide = midSpec[0]
                val midSp = midSpec[1]
                val midLeafMain = midSpec[2]
                val innerSpec = parts[5].split(",").map { it.toFloat() }
                val innerPadSide = innerSpec[0]
                val innerSp = innerSpec[1]
                val limits = parts[6].split(",").map { it.toFloat() }
                val innerItemSpecs = parts[7].split(";")

                // Host BoxLayout supplies parent constraints (0..limVar) and never goes GONE
                BoxLayout.apply(wb, b.allocCompId(), -1, BoxLayout.START, BoxLayout.TOP)
                b.writeAnimDisabled()
                if (horiz) {
                    WidthModifierOperation.apply(
                        wb,
                        DimensionModifierOperation.Type.EXACT.ordinal,
                        Utils.asNan(limVars[i]),
                    )
                    HeightModifierOperation.apply(
                        wb,
                        DimensionModifierOperation.Type.EXACT.ordinal,
                        1000f,
                    )
                } else {
                    WidthModifierOperation.apply(
                        wb,
                        DimensionModifierOperation.Type.EXACT.ordinal,
                        1000f,
                    )
                    HeightModifierOperation.apply(
                        wb,
                        DimensionModifierOperation.Type.EXACT.ordinal,
                        Utils.asNan(limVars[i]),
                    )
                }
                LayoutComponentContent.apply(wb, b.allocCompId())

                val outerId = b.allocCompId()
                if (horiz) {
                    CollapsibleRowLayout.apply(
                        wb,
                        outerId,
                        -1,
                        RowLayout.START,
                        RowLayout.TOP,
                        outerSp,
                    )
                } else {
                    CollapsibleColumnLayout.apply(
                        wb,
                        outerId,
                        -1,
                        ColumnLayout.START,
                        ColumnLayout.TOP,
                        outerSp,
                    )
                }
                LayoutComponentContent.apply(wb, b.allocCompId())

                // leaf1
                BoxLayout.apply(wb, b.allocCompId(), -1, BoxLayout.START, BoxLayout.TOP)
                if (leaf1Weighted) {
                    if (horiz) {
                        WidthModifierOperation.apply(
                            wb,
                            DimensionModifierOperation.Type.WEIGHT.ordinal,
                            1f,
                        )
                        WidthInModifierOperation.apply(wb, leaf1Dim, -1f)
                    } else {
                        HeightModifierOperation.apply(
                            wb,
                            DimensionModifierOperation.Type.WEIGHT.ordinal,
                            1f,
                        )
                        HeightInModifierOperation.apply(wb, leaf1Dim, -1f)
                    }
                } else {
                    writeMainExact(leaf1Dim)
                }
                writeCrossExact(crossDim)
                CollapsiblePriorityModifierOperation.apply(wb, prioOri, 10f)
                LayoutComponentContent.apply(wb, b.allocCompId())
                ContainerEnd.apply(wb)
                ContainerEnd.apply(wb)

                // mid
                val midId = b.allocCompId()
                if (horiz) {
                    CollapsibleRowLayout.apply(wb, midId, -1, RowLayout.START, RowLayout.TOP, midSp)
                } else {
                    CollapsibleColumnLayout.apply(
                        wb,
                        midId,
                        -1,
                        ColumnLayout.START,
                        ColumnLayout.TOP,
                        midSp,
                    )
                }
                if (midPadSide > 0f) {
                    val pl = if (horiz) midPadSide else 0f
                    val pt = if (horiz) 0f else midPadSide
                    PaddingModifierOperation.apply(wb, pl, pt, pl, pt)
                }
                CollapsiblePriorityModifierOperation.apply(wb, prioOri, 5f)
                LayoutComponentContent.apply(wb, b.allocCompId())

                // midLeaf
                val midLeafId = b.allocCompId()
                BoxLayout.apply(wb, midLeafId, -1, BoxLayout.START, BoxLayout.TOP)
                writeMainExact(midLeafMain)
                writeCrossExact(crossDim)
                CollapsiblePriorityModifierOperation.apply(wb, prioOri, 10f)
                LayoutComponentContent.apply(wb, b.allocCompId())
                ContainerEnd.apply(wb)
                ContainerEnd.apply(wb)

                // inner
                val innerId = b.allocCompId()
                if (horiz) {
                    CollapsibleRowLayout.apply(
                        wb,
                        innerId,
                        -1,
                        RowLayout.START,
                        RowLayout.TOP,
                        innerSp,
                    )
                } else {
                    CollapsibleColumnLayout.apply(
                        wb,
                        innerId,
                        -1,
                        ColumnLayout.START,
                        ColumnLayout.TOP,
                        innerSp,
                    )
                }
                if (innerPadSide > 0f) {
                    val pl = if (horiz) innerPadSide else 0f
                    val pt = if (horiz) 0f else innerPadSide
                    PaddingModifierOperation.apply(wb, pl, pt, pl, pt)
                }
                CollapsiblePriorityModifierOperation.apply(wb, prioOri, 2f)
                LayoutComponentContent.apply(wb, b.allocCompId())

                val innerIds = LinkedHashMap<Int, Int>()
                for (inSpec in innerItemSpecs) {
                    val inf = inSpec.split(",")
                    val leanId = inf[0].toInt()
                    val iMain = inf[1].toFloat()
                    val iPrio = if (inf[2] == "-") null else inf[2].toFloat()
                    val cid = b.allocCompId()
                    innerIds[leanId] = cid
                    BoxLayout.apply(wb, cid, -1, BoxLayout.START, BoxLayout.TOP)
                    writeMainExact(iMain)
                    writeCrossExact(crossDim)
                    if (iPrio != null)
                        CollapsiblePriorityModifierOperation.apply(wb, prioOri, iPrio)
                    LayoutComponentContent.apply(wb, b.allocCompId())
                    ContainerEnd.apply(wb)
                    ContainerEnd.apply(wb)
                }

                ContainerEnd.apply(wb) // inner content
                ContainerEnd.apply(wb) // inner
                ContainerEnd.apply(wb) // mid content
                ContainerEnd.apply(wb) // mid
                ContainerEnd.apply(wb) // outer content
                ContainerEnd.apply(wb) // outer
                ContainerEnd.apply(wb) // host content
                ContainerEnd.apply(wb) // host

                refs.add(Ref(tc, limVars[i], limits, outerId, midId, midLeafId, innerId, innerIds))
            }

            for (fi in 1..3) {
                b.writeClickTriggerBox((fi * 16).toFloat(), 960f) {
                    for (r in refs) {
                        ValueFloatChangeActionOperation.apply(wb, r.limVar, r.limits[fi])
                    }
                }
            }
        }

        val bytes = b.toBytes()
        val loaded = decodeDocument(bytes, 1000, 1000)
        val timeline = JSONArray()
        val checks = JSONArray()

        fun verifyFrame(fi: Int, stepId: String) {
            for (r in refs) {
                val ef = r.tc.expected.split(";")[fi].split(",")
                val expOuterHidden = ef[0] == "1"
                val expOuterMain = ef[1].toFloat()
                val expMidKept = ef[2] == "1"
                val expMidMain = ef[3].toFloat()
                val expMidLeafKept = ef[4] == "1"
                val expInnerKept = ef[5] == "1"
                val expInnerIds =
                    if (ef[6] == "-") emptyList() else ef.subList(6, ef.size).map { it.toInt() }

                val outer = loaded.doc.getComponent(r.outerId)!!
                val mid = loaded.doc.getComponent(r.midId)!!
                val midLeaf = loaded.doc.getComponent(r.midLeafId)!!
                val inner = loaded.doc.getComponent(r.innerId)!!
                val ctx = "${r.tc.name} frame#$fi"

                assertWithMessage("$ctx outer.isGone").that(outer.isGone).isEqualTo(expOuterHidden)
                if (!expOuterHidden) {
                    val actualOuter = if (horiz) outer.width else outer.height
                    assertWithMessage("$ctx outerMain")
                        .that(actualOuter)
                        .isWithin(TOL)
                        .of(expOuterMain)
                }
                val actualMidKept = !outer.isGone && !mid.isGone
                assertWithMessage("$ctx midKept").that(actualMidKept).isEqualTo(expMidKept)
                if (expMidKept) {
                    val actualMid = if (horiz) mid.width else mid.height
                    assertWithMessage("$ctx midMain").that(actualMid).isWithin(TOL).of(expMidMain)
                    assertWithMessage("$ctx midLeafKept")
                        .that(!midLeaf.isGone)
                        .isEqualTo(expMidLeafKept)
                    assertWithMessage("$ctx innerKept").that(!inner.isGone).isEqualTo(expInnerKept)
                    if (expInnerKept) {
                        val actualInnerIds =
                            r.innerIds.entries
                                .filter { !loaded.doc.getComponent(it.value)!!.isGone }
                                .map { it.key }
                        assertWithMessage("$ctx keptInnerIds")
                            .that(actualInnerIds)
                            .isEqualTo(expInnerIds)
                    }
                }
            }
            checks.put(
                treeCheck(
                    stepId,
                    extractTree(
                        loaded.doc,
                        if (fi == 0) hostRootSize(loaded.doc, loaded.ctx) else null,
                    ),
                )
            )
        }

        val initStep = paintStep("initial", frames = 2, animationTimeSeconds = 10.0)
        timeline.put(initStep)
        executeTimelineStep(loaded, initStep)
        verifyFrame(0, "initial")

        for (fi in 1..3) {
            val clk = clickStep("frame_${fi}_set", fi * 16f + 4f, 964f, "set_frame_$fi")
            timeline.put(clk)
            executeTimelineStep(loaded, clk)
            val settle = advanceTimeStep("frame_${fi}_settled", 500L, "settle_frame_$fi")
            timeline.put(settle)
            executeTimelineStep(loaded, settle)
            verifyFrame(fi, "frame_${fi}_settled")
        }

        val axis = if (horiz) "CollapsibleRowLayout" else "CollapsibleColumnLayout"
        val gold =
            buildGoldJson(
                name = name,
                description =
                    "Lean 4 depth-3 nested same-axis $axis priority/weight collapse & recovery " +
                        "oracles (${cases.size} vectors).",
                width = 1000,
                height = 1000,
                bytes = bytes,
                timeline = timeline,
                checks = checks,
            )
        return GoldBundle(name, gold.getString("description"), cases.size, gold)
    }

    private fun buildNonlinearEasingBatch(
        name: String,
        cases: List<OracleCase>,
        easingLabel: String,
    ): GoldBundle {
        val b = DocBuilder(1000, 1000)
        val wb = b.wb
        data class Ref(
            val tc: OracleCase,
            val wrapWVar: Int,
            val wrapHVar: Int,
            val wVar: Int,
            val hVar: Int,
            val b1: List<Float>,
            val sampleTimes: List<Long>,
            val boxId: Int,
        )

        val pre = cases.map { tc ->
            val parts = tc.spec.split("|")
            val b0 = parts[2].split(",").map { it.toFloat() }
            val b1 = parts[3].split(",").map { it.toFloat() }
            val sampleTimes = parts[5].split(",").map { it.toFloat().toLong() }
            Ref(
                tc = tc,
                wrapWVar = b.floatVar(b0[0] + b0[2]),
                wrapHVar = b.floatVar(b0[1] + b0[3]),
                wVar = b.floatVar(b0[2]),
                hVar = b.floatVar(b0[3]),
                b1 = b1,
                sampleTimes = sampleTimes,
                boxId = 0,
            )
        }

        val allTimes =
            TreeSet<Long>().apply {
                add(100L)
                pre.forEach { addAll(it.sampleTimes) }
            }
        val refs = ArrayList<Ref>(cases.size)

        b.rootBox {
            for ((i, r) in pre.withIndex()) {
                val parts = r.tc.spec.split("|")
                val curveType =
                    when (parts[1]) {
                        "OV" -> GeneralEasing.CUBIC_OVERSHOOT
                        "BN" -> GeneralEasing.EASE_OUT_BOUNCE
                        else -> error("Unknown easing tag: ${parts[1]}")
                    }
                val dur = parts[4].toFloat()

                BoxLayout.apply(wb, b.allocCompId(), -1, BoxLayout.END, BoxLayout.BOTTOM)
                b.writeAnimDisabled()
                WidthModifierOperation.apply(
                    wb,
                    DimensionModifierOperation.Type.EXACT.ordinal,
                    Utils.asNan(r.wrapWVar),
                )
                HeightModifierOperation.apply(
                    wb,
                    DimensionModifierOperation.Type.EXACT.ordinal,
                    Utils.asNan(r.wrapHVar),
                )
                LayoutComponentContent.apply(wb, b.allocCompId())

                val boxId = b.allocCompId()
                BoxLayout.apply(wb, boxId, -1, BoxLayout.START, BoxLayout.TOP)
                b.writeAnimSpec(animId = 100 + i, motDur = dur, motEasing = curveType, visDur = dur)
                WidthModifierOperation.apply(
                    wb,
                    DimensionModifierOperation.Type.EXACT.ordinal,
                    Utils.asNan(r.wVar),
                )
                HeightModifierOperation.apply(
                    wb,
                    DimensionModifierOperation.Type.EXACT.ordinal,
                    Utils.asNan(r.hVar),
                )
                LayoutComponentContent.apply(wb, b.allocCompId())
                ContainerEnd.apply(wb)
                ContainerEnd.apply(wb)

                ContainerEnd.apply(wb)
                ContainerEnd.apply(wb)
                refs.add(r.copy(boxId = boxId))
            }

            // Trigger at t=100: animate all boxes b0 -> b1
            b.writeClickTriggerBox(10f, 960f) {
                for (r in refs) {
                    ValueFloatChangeActionOperation.apply(wb, r.wrapWVar, r.b1[0] + r.b1[2])
                    ValueFloatChangeActionOperation.apply(wb, r.wrapHVar, r.b1[1] + r.b1[3])
                    ValueFloatChangeActionOperation.apply(wb, r.wVar, r.b1[2])
                    ValueFloatChangeActionOperation.apply(wb, r.hVar, r.b1[3])
                }
            }
        }

        val bytes = b.toBytes()
        val loaded = decodeDocument(bytes, 1000, 1000)
        val timeline = JSONArray()
        val checks = JSONArray()

        val initStep = paintStep("initial", frames = 2, animationTimeSeconds = 10.0)
        timeline.put(initStep)
        executeTimelineStep(loaded, initStep)
        checks.put(
            treeCheck("initial", extractTree(loaded.doc, hostRootSize(loaded.doc, loaded.ctx)))
        )

        var prevT = 0L
        for (t in allTimes) {
            val advId = "t_$t"
            val advStep = advanceTimeStep(advId, t - prevT, "t=$t")
            timeline.put(advStep)
            executeTimelineStep(loaded, advStep)
            prevT = t

            var stepId = advId
            if (t == 100L) {
                stepId = "start_100"
                val st = clickStep(stepId, 14f, 964f, "start_easing_b0_to_b1")
                timeline.put(st)
                executeTimelineStep(loaded, st)
                continue
            }

            checks.put(treeCheck(stepId, extractTree(loaded.doc, null)))

            for (r in refs) {
                val si = r.sampleTimes.indexOf(t)
                if (si >= 0) {
                    val es = r.tc.expected.split(";")[si].split(",")
                    val expDone = es[0] == "1"
                    val box = loaded.doc.getComponent(r.boxId)!!
                    val ctx = "${r.tc.name} sample#$si (t=$t)"
                    assertWithMessage("$ctx completed")
                        .that(box.mComponentAnimation == null)
                        .isEqualTo(expDone)
                    assertWithMessage("$ctx x").that(box.x).isWithin(TOL).of(es[1].toFloat())
                    assertWithMessage("$ctx y").that(box.y).isWithin(TOL).of(es[2].toFloat())
                    assertWithMessage("$ctx w").that(box.width).isWithin(TOL).of(es[3].toFloat())
                    assertWithMessage("$ctx h").that(box.height).isWithin(TOL).of(es[4].toFloat())
                    assertWithMessage("$ctx layoutX immutable")
                        .that(box.layoutX)
                        .isWithin(TOL)
                        .of(r.b1[0])
                    assertWithMessage("$ctx layoutY immutable")
                        .that(box.layoutY)
                        .isWithin(TOL)
                        .of(r.b1[1])
                }
            }
        }

        val gold =
            buildGoldJson(
                name = name,
                description =
                    "Lean 4 $easingLabel non-linear easing & elapsed-time completion oracles " +
                        "(${cases.size} vectors).",
                width = 1000,
                height = 1000,
                bytes = bytes,
                timeline = timeline,
                checks = checks,
            )
        return GoldBundle(name, gold.getString("description"), cases.size, gold)
    }

    // -----------------------------------------------------------------------------------------
    // Assertion & Formatting Helpers
    // -----------------------------------------------------------------------------------------

    private fun paintCardWithRecording(loaded: LoadedDoc, card: Component) {
        val pc = loaded.ctx.recPaintContext
        val prevMode = loaded.ctx.mode
        pc.resetRecording()
        pc.recordDraws = true
        loaded.ctx.mode = RemoteContext.ContextMode.PAINT
        try {
            card.paint(pc)
        } finally {
            loaded.ctx.mode = prevMode
            pc.recordDraws = false
        }
    }

    private fun assertVis(ctx: String, comp: Component, expVis: Int) {
        when (expVis) {
            Component.Visibility.VISIBLE -> {
                assertWithMessage("$ctx isVisible").that(comp.isVisible).isTrue()
                assertWithMessage("$ctx !isInvisible").that(comp.isInvisible).isFalse()
                assertWithMessage("$ctx !isGone").that(comp.isGone).isFalse()
            }
            Component.Visibility.INVISIBLE -> {
                assertWithMessage("$ctx !isVisible").that(comp.isVisible).isFalse()
                assertWithMessage("$ctx isInvisible").that(comp.isInvisible).isTrue()
                assertWithMessage("$ctx !isGone").that(comp.isGone).isFalse()
            }
            Component.Visibility.GONE -> {
                assertWithMessage("$ctx isGone").that(comp.isGone).isTrue()
            }
            else -> error("Unknown visibility: $expVis")
        }
    }

    private fun assertRect(ctx: String, comp: Component, exp: List<Float>) {
        assertWithMessage("$ctx x").that(comp.x).isWithin(TOL).of(exp[0])
        assertWithMessage("$ctx y").that(comp.y).isWithin(TOL).of(exp[1])
        assertWithMessage("$ctx w").that(comp.width).isWithin(TOL).of(exp[2])
        assertWithMessage("$ctx h").that(comp.height).isWithin(TOL).of(exp[3])
    }

    private fun orderedJson(obj: JSONObject): String = renderJson(obj, 0) + "\n"

    private fun renderJson(value: Any, depth: Int): String =
        when (value) {
            is JSONObject -> {
                if (value.length() == 0) {
                    "{}"
                } else {
                    val keys = orderKeys(value)
                    val sb = StringBuilder("{\n")
                    for (i in keys.indices) {
                        val k = keys[i]
                        sb.append(indent(depth + 1)).append(JSONObject.quote(k)).append(": ")
                        sb.append(renderJson(value.get(k), depth + 1))
                        sb.append(if (i < keys.size - 1) ",\n" else "\n")
                    }
                    sb.append(indent(depth)).append('}').toString()
                }
            }
            is JSONArray -> {
                if (value.length() == 0) {
                    "[]"
                } else {
                    val sb = StringBuilder("[\n")
                    for (i in 0 until value.length()) {
                        sb.append(indent(depth + 1)).append(renderJson(value.get(i), depth + 1))
                        sb.append(if (i < value.length() - 1) ",\n" else "\n")
                    }
                    sb.append(indent(depth)).append(']').toString()
                }
            }
            else -> JSONObject.valueToString(value)
        }

    private fun orderKeys(obj: JSONObject): List<String> {
        val ordered = ArrayList<String>()
        for (k in GOLD_KEY_ORDER) {
            if (obj.has(k)) ordered.add(k)
        }
        val rest = ArrayList<String>(obj.keySet())
        rest.removeAll(ordered.toSet())
        rest.sort()
        ordered.addAll(rest)
        return ordered
    }

    private fun indent(depth: Int): String = "  ".repeat(depth)

    private fun findConformanceDir(): File? {
        var search: File? = File(".").canonicalFile
        for (i in 0 until 6) {
            if (search == null) break
            for (rel in
                listOf(
                    "specification/conformance",
                    "compose/remote/specification/conformance",
                )) {
                val cand = File(search, rel)
                if (File(cand, "gold").isDirectory) return cand
            }
            search = search.parentFile
        }
        return null
    }

    // -----------------------------------------------------------------------------------------
    // Category 18: INTRINSIC (50 vectors -> 2 files: IL queries + IM modifier chains)
    // -----------------------------------------------------------------------------------------

    private fun generateIntrinsicBundles(cases: List<OracleCase>): List<GoldBundle> {
        val il = cases.filter { it.spec.startsWith("IL|") }
        val im = cases.filter { it.spec.startsWith("IM|") }
        return listOf(
            buildIntrinsicLinearQueryBatch("lean_intrinsic_queries", il),
            buildIntrinsicModChainBatch("lean_intrinsic_chains", im),
        )
    }

    private fun emitIntrinsicLinearChild(
        b: DocBuilder,
        itemSpec: String,
        contHoriz: Boolean,
        visConst: Map<Int, Int>,
    ) {
        val wb = b.wb
        val f = itemSpec.split(",")
        val iw = f[1].toFloat()
        val ih = f[2].toFloat()
        val wt = if (f[3] == "-") null else f[3].toFloat()
        val vis = parseVis(f[4])
        if (wt != null) {
            BoxLayout.apply(wb, b.allocCompId(), -1, BoxLayout.START, BoxLayout.TOP)
            if (contHoriz) {
                WidthModifierOperation.apply(
                    wb,
                    DimensionModifierOperation.Type.WEIGHT.ordinal,
                    wt,
                )
                HeightModifierOperation.apply(
                    wb,
                    DimensionModifierOperation.Type.EXACT.ordinal,
                    ih,
                )
            } else {
                WidthModifierOperation.apply(
                    wb,
                    DimensionModifierOperation.Type.EXACT.ordinal,
                    iw,
                )
                HeightModifierOperation.apply(
                    wb,
                    DimensionModifierOperation.Type.WEIGHT.ordinal,
                    wt,
                )
            }
            visConst[vis]?.let { ComponentVisibilityOperation.apply(wb, it) }
            LayoutComponentContent.apply(wb, b.allocCompId())

            BoxLayout.apply(wb, b.allocCompId(), -1, BoxLayout.START, BoxLayout.TOP)
            WidthModifierOperation.apply(wb, DimensionModifierOperation.Type.EXACT.ordinal, iw)
            HeightModifierOperation.apply(wb, DimensionModifierOperation.Type.EXACT.ordinal, ih)
            LayoutComponentContent.apply(wb, b.allocCompId())
            ContainerEnd.apply(wb)
            ContainerEnd.apply(wb)

            ContainerEnd.apply(wb)
            ContainerEnd.apply(wb)
        } else {
            BoxLayout.apply(wb, b.allocCompId(), -1, BoxLayout.START, BoxLayout.TOP)
            WidthModifierOperation.apply(wb, DimensionModifierOperation.Type.EXACT.ordinal, iw)
            HeightModifierOperation.apply(wb, DimensionModifierOperation.Type.EXACT.ordinal, ih)
            visConst[vis]?.let { ComponentVisibilityOperation.apply(wb, it) }
            LayoutComponentContent.apply(wb, b.allocCompId())
            ContainerEnd.apply(wb)
            ContainerEnd.apply(wb)
        }
    }

    private fun buildIntrinsicLinearQueryBatch(name: String, cases: List<OracleCase>): GoldBundle {
        val b = DocBuilder(1000, 1000)
        val wb = b.wb
        val visConst =
            mapOf(
                Component.Visibility.INVISIBLE to b.intVar(Component.Visibility.INVISIBLE),
                Component.Visibility.GONE to b.intVar(Component.Visibility.GONE),
            )
        data class Ref(
            val tc: OracleCase,
            val queryHoriz: Boolean,
            val isMax: Boolean,
            val probeId: Int,
            val containerId: Int,
        )
        val refs = ArrayList<Ref>(cases.size)

        b.rootBox {
            for (tc in cases) {
                val parts = tc.spec.split("|")
                val cfg = parts[1].split(",")
                val contHoriz = cfg[0] == "H"
                val queryHoriz = cfg[1] == "H"
                val isMax = cfg[2] == "1"
                val spPad = parts[2].split(",").map { it.toFloat() }
                val sp = spPad[0]
                val pad = spPad[1]

                // Unbounded scroll host provides crossAvailable = Infinity so probeBox's
                // INTRINSIC_MIN/MAX modifier evaluates computeIntrinsic(container, Infinity).
                BoxLayout.apply(wb, b.allocCompId(), -1, BoxLayout.START, BoxLayout.TOP)
                ScrollModifierOperation.apply(wb, 1, 0f, 0f, 0f)
                ContainerEnd.apply(wb)
                ScrollModifierOperation.apply(wb, 0, 0f, 0f, 0f)
                ContainerEnd.apply(wb)
                LayoutComponentContent.apply(wb, b.allocCompId())

                val probeId = b.allocCompId()
                BoxLayout.apply(wb, probeId, -1, BoxLayout.START, BoxLayout.TOP)
                val intrType =
                    if (isMax) {
                        DimensionModifierOperation.Type.INTRINSIC_MAX.ordinal
                    } else {
                        DimensionModifierOperation.Type.INTRINSIC_MIN.ordinal
                    }
                if (queryHoriz) {
                    WidthModifierOperation.apply(wb, intrType, 0f)
                } else {
                    HeightModifierOperation.apply(wb, intrType, 0f)
                }
                LayoutComponentContent.apply(wb, b.allocCompId())

                val containerId = b.allocCompId()
                if (contHoriz) {
                    RowLayout.apply(wb, containerId, -1, RowLayout.START, RowLayout.TOP, sp)
                } else {
                    ColumnLayout.apply(
                        wb,
                        containerId,
                        -1,
                        ColumnLayout.START,
                        ColumnLayout.TOP,
                        sp,
                    )
                }
                if (pad > 0f) {
                    PaddingModifierOperation.apply(wb, pad, pad, pad, pad)
                }
                LayoutComponentContent.apply(wb, b.allocCompId())
                for (item in parts[3].split(";")) {
                    emitIntrinsicLinearChild(b, item, contHoriz, visConst)
                }
                ContainerEnd.apply(wb) // container content
                ContainerEnd.apply(wb) // container

                ContainerEnd.apply(wb) // probeBox content
                ContainerEnd.apply(wb) // probeBox

                ContainerEnd.apply(wb) // scrollHost content
                ContainerEnd.apply(wb) // scrollHost

                refs.add(Ref(tc, queryHoriz, isMax, probeId, containerId))
            }
        }

        val bytes = b.toBytes()
        val loaded = decodeDocument(bytes, 1000, 1000)
        val initStep = paintStep("initial", frames = 2)
        executeTimelineStep(loaded, initStep)

        for (ref in refs) {
            val probe = loaded.doc.getComponent(ref.probeId)!!
            val container = loaded.doc.getComponent(ref.containerId)!!
            val exp = ref.tc.expected.toFloat()
            val ctx = "${ref.tc.name} [${ref.tc.spec}]"
            val wireActual = if (ref.queryHoriz) probe.width else probe.height
            assertWithMessage("$ctx wire probe intrinsic").that(wireActual).isWithin(TOL).of(exp)
            val directActual =
                CompositionalMeasurePolicy.computeIntrinsic(
                    container,
                    loaded.ctx.paintContext!!,
                    ref.queryHoriz,
                    ref.isMax,
                    Float.MAX_VALUE,
                )
            assertWithMessage("$ctx direct computeIntrinsic")
                .that(directActual)
                .isWithin(TOL)
                .of(exp)
        }

        val gold =
            buildGoldJson(
                name = name,
                description =
                    "Lean 4 intrinsic linear size query (computeLinearIntrinsic) oracles " +
                        "(${cases.size} vectors) exercised via INTRINSIC_MIN/MAX probes.",
                width = 1000,
                height = 1000,
                bytes = bytes,
                timeline = JSONArray().put(initStep),
                checks =
                    JSONArray()
                        .put(
                            treeCheck(
                                "initial",
                                extractTree(loaded.doc, hostRootSize(loaded.doc, loaded.ctx)),
                            )
                        ),
            )
        return GoldBundle(name, gold.getString("description"), cases.size, gold)
    }

    private fun buildIntrinsicModChainBatch(name: String, cases: List<OracleCase>): GoldBundle {
        val b = DocBuilder(1000, 1000)
        val wb = b.wb
        val visConst =
            mapOf(
                Component.Visibility.INVISIBLE to b.intVar(Component.Visibility.INVISIBLE),
                Component.Visibility.GONE to b.intVar(Component.Visibility.GONE),
            )
        data class Ref(val tc: OracleCase, val containerId: Int)
        val refs = ArrayList<Ref>(cases.size)

        b.rootBox {
            for (tc in cases) {
                val parts = tc.spec.split("|")
                val contHoriz = parts[1] == "H"
                val maxDims = parts[2].split(",").map { it.toFloat() }
                val sp = parts[3].toFloat()
                val modToks = parts[4].split(";")

                // Host gives container incoming (0..maxW, 0..maxH).
                BoxLayout.apply(wb, b.allocCompId(), -1, BoxLayout.START, BoxLayout.TOP)
                WidthModifierOperation.apply(
                    wb,
                    DimensionModifierOperation.Type.EXACT.ordinal,
                    maxDims[0],
                )
                HeightModifierOperation.apply(
                    wb,
                    DimensionModifierOperation.Type.EXACT.ordinal,
                    maxDims[1],
                )
                LayoutComponentContent.apply(wb, b.allocCompId())

                val containerId = b.allocCompId()
                if (contHoriz) {
                    RowLayout.apply(wb, containerId, -1, RowLayout.START, RowLayout.TOP, sp)
                } else {
                    ColumnLayout.apply(
                        wb,
                        containerId,
                        -1,
                        ColumnLayout.START,
                        ColumnLayout.TOP,
                        sp,
                    )
                }
                for (m in modToks) writeWireMod(wb, m)
                LayoutComponentContent.apply(wb, b.allocCompId())
                for (item in parts[5].split(";")) {
                    emitIntrinsicLinearChild(b, item, contHoriz, visConst)
                }
                ContainerEnd.apply(wb) // container content
                ContainerEnd.apply(wb) // container

                ContainerEnd.apply(wb) // host content
                ContainerEnd.apply(wb) // host

                refs.add(Ref(tc, containerId))
            }
        }

        val bytes = b.toBytes()
        val loaded = decodeDocument(bytes, 1000, 1000)
        val initStep = paintStep("initial", frames = 2)
        executeTimelineStep(loaded, initStep)

        for (ref in refs) {
            val container = loaded.doc.getComponent(ref.containerId) as LayoutComponent
            val exp = ref.tc.expected.split(",").map { it.toFloat() }
            val ctx = "${ref.tc.name} [${ref.tc.spec}]"
            assertWithMessage("$ctx w").that(container.width).isWithin(TOL).of(exp[0])
            assertWithMessage("$ctx h").that(container.height).isWithin(TOL).of(exp[1])
            assertWithMessage("$ctx contentW")
                .that(container.componentModifiers.layoutContentWidth)
                .isWithin(TOL)
                .of(exp[2])
            assertWithMessage("$ctx contentH")
                .that(container.componentModifiers.layoutContentHeight)
                .isWithin(TOL)
                .of(exp[3])
        }

        val gold =
            buildGoldJson(
                name = name,
                description =
                    "Lean 4 evalModChainWithIntrinsic (INTRINSIC_MIN/MAX + padding chains on " +
                        "RowLayout/ColumnLayout) oracles (${cases.size} vectors).",
                width = 1000,
                height = 1000,
                bytes = bytes,
                timeline = JSONArray().put(initStep),
                checks =
                    JSONArray()
                        .put(
                            treeCheck(
                                "initial",
                                extractTree(loaded.doc, hostRootSize(loaded.doc, loaded.ctx)),
                            )
                        ),
                unasserted =
                    listOf(
                        UnassertedEntry(
                            "intrinsic_content_frame",
                            "inner contentW/contentH on multi-child linear containers have no v2 scalar probe; outer bounds and all child rects are asserted in tree and contentW/contentH are verified directly against Lean by JVM wire test",
                        )
                    ),
            )
        return GoldBundle(name, gold.getString("description"), cases.size, gold)
    }

    // -----------------------------------------------------------------------------------------
    // Category 19: FILL_PARENT_MAX (50 vectors -> 2 files: FP_SELF + FP_CHILD)
    // -----------------------------------------------------------------------------------------

    private fun generateFillParentMaxBundles(cases: List<OracleCase>): List<GoldBundle> {
        val selfCases = cases.filter { it.spec.startsWith("FP_SELF|") }
        val childCases = cases.filter { it.spec.startsWith("FP_CHILD|") }
        return listOf(
            buildFillParentMaxSelfBatch("lean_fill_parent_max_self", selfCases),
            buildFillParentMaxChildBatch("lean_fill_parent_max_child", childCases),
        )
    }

    private fun buildFillParentMaxSelfBatch(name: String, cases: List<OracleCase>): GoldBundle {
        val b = DocBuilder(1000, 1000)
        val wb = b.wb
        data class Ref(val tc: OracleCase, val boxId: Int, val markerId: Int)
        val refs = ArrayList<Ref>(cases.size)

        b.rootBox {
            for (tc in cases) {
                val parts = tc.spec.split("|")
                val maxDims = parts[2].split(",").map { it.toFloat() }
                val modToks = parts[3].split(";")

                BoxLayout.apply(wb, b.allocCompId(), -1, BoxLayout.START, BoxLayout.TOP)
                WidthModifierOperation.apply(
                    wb,
                    DimensionModifierOperation.Type.EXACT.ordinal,
                    maxDims[0],
                )
                HeightModifierOperation.apply(
                    wb,
                    DimensionModifierOperation.Type.EXACT.ordinal,
                    maxDims[1],
                )
                LayoutComponentContent.apply(wb, b.allocCompId())

                // END/BOTTOM + 0x0 marker exposes exact (contentW, contentH) directly in tree.
                val boxId = b.allocCompId()
                BoxLayout.apply(wb, boxId, -1, BoxLayout.END, BoxLayout.BOTTOM)
                for (m in modToks) writeWireMod(wb, m)
                LayoutComponentContent.apply(wb, b.allocCompId())

                val markerId = b.allocCompId()
                BoxLayout.apply(wb, markerId, -1, BoxLayout.START, BoxLayout.TOP)
                WidthModifierOperation.apply(wb, DimensionModifierOperation.Type.EXACT.ordinal, 0f)
                HeightModifierOperation.apply(wb, DimensionModifierOperation.Type.EXACT.ordinal, 0f)
                LayoutComponentContent.apply(wb, b.allocCompId())
                ContainerEnd.apply(wb)
                ContainerEnd.apply(wb)

                ContainerEnd.apply(wb) // box content
                ContainerEnd.apply(wb) // box

                ContainerEnd.apply(wb) // host content
                ContainerEnd.apply(wb) // host

                refs.add(Ref(tc, boxId, markerId))
            }
        }

        val bytes = b.toBytes()
        val loaded = decodeDocument(bytes, 1000, 1000)
        val initStep = paintStep("initial", frames = 2)
        executeTimelineStep(loaded, initStep)

        for (ref in refs) {
            val box = loaded.doc.getComponent(ref.boxId) as LayoutComponent
            val marker = loaded.doc.getComponent(ref.markerId)!!
            val exp = ref.tc.expected.split(",").map { it.toFloat() }
            val ctx = "${ref.tc.name} [${ref.tc.spec}]"
            assertWithMessage("$ctx w").that(box.width).isWithin(TOL).of(exp[0])
            assertWithMessage("$ctx h").that(box.height).isWithin(TOL).of(exp[1])
            assertWithMessage("$ctx contentW")
                .that(box.componentModifiers.layoutContentWidth)
                .isWithin(TOL)
                .of(exp[2])
            assertWithMessage("$ctx contentH")
                .that(box.componentModifiers.layoutContentHeight)
                .isWithin(TOL)
                .of(exp[3])
            assertWithMessage("$ctx marker.x (contentW)").that(marker.x).isWithin(TOL).of(exp[2])
            assertWithMessage("$ctx marker.y (contentH)").that(marker.y).isWithin(TOL).of(exp[3])
        }

        val gold =
            buildGoldJson(
                name = name,
                description =
                    "Lean 4 scroll viewport FILL_PARENT_MAX_* same-node propagation oracles " +
                        "(${cases.size} vectors).",
                width = 1000,
                height = 1000,
                bytes = bytes,
                timeline = JSONArray().put(initStep),
                checks =
                    JSONArray()
                        .put(
                            treeCheck(
                                "initial",
                                extractTree(loaded.doc, hostRootSize(loaded.doc, loaded.ctx)),
                            )
                        ),
            )
        return GoldBundle(name, gold.getString("description"), cases.size, gold)
    }

    private fun buildFillParentMaxChildBatch(name: String, cases: List<OracleCase>): GoldBundle {
        val b = DocBuilder(1000, 1000)
        val wb = b.wb
        data class Ref(val tc: OracleCase, val hostId: Int, val childId: Int)
        val refs = ArrayList<Ref>(cases.size)

        b.rootBox {
            for (tc in cases) {
                val parts = tc.spec.split("|")
                val maxDims = parts[2].split(",").map { it.toFloat() }
                val hostMods = parts[3].split(";")
                val childMods = parts[4].split(";")

                BoxLayout.apply(wb, b.allocCompId(), -1, BoxLayout.START, BoxLayout.TOP)
                WidthModifierOperation.apply(
                    wb,
                    DimensionModifierOperation.Type.EXACT.ordinal,
                    maxDims[0],
                )
                HeightModifierOperation.apply(
                    wb,
                    DimensionModifierOperation.Type.EXACT.ordinal,
                    maxDims[1],
                )
                LayoutComponentContent.apply(wb, b.allocCompId())

                val hostId = b.allocCompId()
                BoxLayout.apply(wb, hostId, -1, BoxLayout.START, BoxLayout.TOP)
                for (m in hostMods) writeWireMod(wb, m)
                LayoutComponentContent.apply(wb, b.allocCompId())

                val childId = b.allocCompId()
                BoxLayout.apply(wb, childId, -1, BoxLayout.START, BoxLayout.TOP)
                for (m in childMods) writeWireMod(wb, m)
                LayoutComponentContent.apply(wb, b.allocCompId())
                ContainerEnd.apply(wb)
                ContainerEnd.apply(wb)

                ContainerEnd.apply(wb) // host content
                ContainerEnd.apply(wb) // host

                ContainerEnd.apply(wb) // outer content
                ContainerEnd.apply(wb) // outer

                refs.add(Ref(tc, hostId, childId))
            }
        }

        val bytes = b.toBytes()
        val loaded = decodeDocument(bytes, 1000, 1000)
        val initStep = paintStep("initial", frames = 2)
        executeTimelineStep(loaded, initStep)

        for (ref in refs) {
            val host = loaded.doc.getComponent(ref.hostId)!!
            val child = loaded.doc.getComponent(ref.childId)!!
            val expParts = ref.tc.expected.split("|")
            val expHost = expParts[0].split(",").map { it.toFloat() }
            val expChild = expParts[1].split(",").map { it.toFloat() }
            val ctx = "${ref.tc.name} [${ref.tc.spec}]"
            assertWithMessage("$ctx host.w").that(host.width).isWithin(TOL).of(expHost[0])
            assertWithMessage("$ctx host.h").that(host.height).isWithin(TOL).of(expHost[1])
            assertWithMessage("$ctx child.w").that(child.width).isWithin(TOL).of(expChild[0])
            assertWithMessage("$ctx child.h").that(child.height).isWithin(TOL).of(expChild[1])
        }

        val gold =
            buildGoldJson(
                name = name,
                description =
                    "Lean 4 scroll viewport FILL_PARENT_MAX_* parent-to-child propagation " +
                        "oracles (${cases.size} vectors).",
                width = 1000,
                height = 1000,
                bytes = bytes,
                timeline = JSONArray().put(initStep),
                checks =
                    JSONArray()
                        .put(
                            treeCheck(
                                "initial",
                                extractTree(loaded.doc, hostRootSize(loaded.doc, loaded.ctx)),
                            )
                        ),
            )
        return GoldBundle(name, gold.getString("description"), cases.size, gold)
    }

    // -----------------------------------------------------------------------------------------
    // Main Entrypoint Test: Generate, Verify All 2,100 Vectors, Replay v2 Golds, Sync Disk
    // -----------------------------------------------------------------------------------------

    @Test
    fun leanOracles2100_generateAndVerifyV2ConformanceGolds() {
        val sections = loadOracles()
        val bundles = ArrayList<GoldBundle>()

        bundles.addAll(generateModChainBundles(sections.getValue("MOD_CHAIN")))
        bundles.addAll(generateLinearBundles(sections.getValue("LINEAR")))
        bundles.addAll(generateCollapsibleFitBoxBundles(sections.getValue("COLLAPSIBLE_FITBOX")))
        bundles.addAll(generateAnimationBundles(sections.getValue("ANIMATION")))
        bundles.addAll(generateHitTestBundles(sections.getValue("HIT_TEST")))
        bundles.addAll(generateDensityBundles(sections.getValue("DENSITY")))
        bundles.addAll(generateNestedBundles(sections.getValue("NESTED")))
        bundles.add(generateBoxBundle(sections.getValue("BOX")))
        bundles.addAll(generateFlowBundles(sections.getValue("FLOW")))
        bundles.add(generateDrawFramesBundle(sections.getValue("DRAW_FRAMES")))
        bundles.add(generateScrollBundle(sections.getValue("SCROLL")))
        bundles.addAll(generateStateTransitionBundles(sections.getValue("STATE_TRANSITION")))
        bundles.addAll(generateNestedCollapsibleBundles(sections.getValue("NESTED_COLLAPSIBLE")))
        bundles.addAll(generateMultiFrameTreeBundles(sections.getValue("MULTI_FRAME_TREE")))
        bundles.addAll(generateCustomVisibilityBundles(sections.getValue("CUSTOM_VISIBILITY")))
        bundles.addAll(
            generateVisibilityHierarchyBundles(sections.getValue("VISIBILITY_AND_HIERARCHY"))
        )
        bundles.addAll(
            generateDeepCollapsibleAndEasingBundles(
                sections.getValue("DEEP_COLLAPSIBLE_AND_EASING")
            )
        )
        bundles.addAll(generateIntrinsicBundles(sections.getValue("INTRINSIC")))
        bundles.addAll(generateFillParentMaxBundles(sections.getValue("FILL_PARENT_MAX")))

        val totalVectors = bundles.sumOf { it.vectorCount }
        assertWithMessage("All 2,100 Lean oracle vectors must be covered")
            .that(totalVectors)
            .isEqualTo(2100)

        val uniqueNames = bundles.map { it.name }.toSet()
        assertWithMessage("Gold bundle names must be unique")
            .that(uniqueNames.size)
            .isEqualTo(bundles.size)

        // Replay EVERY generated gold strictly from document_base64 via the player-agnostic v2
        // runner
        for (bundle in bundles) {
            replayAndVerifyV2Gold(bundle.goldJson)
        }

        val conformanceDir = findConformanceDir()
        if (conformanceDir != null) {
            val goldDir = File(conformanceDir, "gold/$CATEGORY")
            val shouldUpdate =
                "true".equals(System.getenv("UPDATE_LEAN_ORACLE_GOLDS"), ignoreCase = true) ||
                    "true".equals(System.getProperty("updateLeanOracleGolds"), ignoreCase = true)

            if (shouldUpdate) {
                if (!goldDir.exists()) goldDir.mkdirs()
                val expectedFiles = bundles.map { "${it.name}.gold.json" }.toSet()
                goldDir
                    .listFiles { _, n -> n.endsWith(".gold.json") }
                    ?.forEach { stale ->
                        if (stale.name !in expectedFiles) {
                            stale.delete()
                        }
                    }
                for (bundle in bundles) {
                    val out = File(goldDir, "${bundle.name}.gold.json")
                    out.writeText(orderedJson(bundle.goldJson), StandardCharsets.UTF_8)
                }
            }

            if (goldDir.isDirectory) {
                val diskFiles =
                    goldDir.listFiles { _, n -> n.endsWith(".gold.json") }?.sortedBy { it.name }
                        ?: emptyList()
                assertWithMessage(
                        "On-disk gold/$CATEGORY file count mismatch (run with UPDATE_LEAN_ORACLE_GOLDS=true)"
                    )
                    .that(diskFiles.map { it.name })
                    .containsExactlyElementsIn(bundles.map { "${it.name}.gold.json" })

                for (bundle in bundles) {
                    val diskFile = File(goldDir, "${bundle.name}.gold.json")
                    val diskJson = JSONObject(diskFile.readText(StandardCharsets.UTF_8))
                    replayAndVerifyV2Gold(diskJson)
                    assertWithMessage(
                            "On-disk ${diskFile.name} document_base64 drifted from Lean oracle generator " +
                                "(run with UPDATE_LEAN_ORACLE_GOLDS=true)"
                        )
                        .that(diskJson.getString("document_base64"))
                        .isEqualTo(bundle.goldJson.getString("document_base64"))
                }
            }
        }
    }

    companion object {
        private const val CATEGORY = "lean_oracles"
        private const val ORACLE_RESOURCE = "lean_compositional_oracles.txt"
        private const val TOL = 1e-2f
        private const val BASE_TIME_MILLIS = 10000L
        private const val WARM_UP_START_MILLIS = BASE_TIME_MILLIS - 1000L

        private val GOLD_KEY_ORDER =
            listOf(
                "name",
                "category",
                "description",
                "tags",
                "suspicious_reason",
                "known_divergence",
                "known_unimplemented",
                "format_version",
                "profile",
                "parameters",
                "harness",
                "timeline",
                "checks",
                "unasserted",
                "document_base64",
                "id",
                "kind",
                "label",
                "step",
                "at",
                "probe",
                "target",
                "index",
                "x",
                "y",
                "width",
                "height",
                "frames",
                "animation_enabled",
                "animation_time_seconds",
                "advance_millis",
                "capture",
                "expect",
                "tolerance",
                "advisory",
            )

        private fun loadOracles(): Map<String, List<OracleCase>> {
            val stream =
                LeanOracleConformanceGoldGeneratorTest::class
                    .java
                    .classLoader
                    ?.getResourceAsStream(ORACLE_RESOURCE)
                    ?: error("Missing test resource: $ORACLE_RESOURCE")
            val result = LinkedHashMap<String, MutableList<OracleCase>>()
            var currentTag: String? = null
            var declaredCount = -1
            stream.bufferedReader().useLines { lines ->
                for (raw in lines) {
                    val line = raw.trim()
                    if (line.isEmpty() || line.startsWith("//")) continue
                    if (line.startsWith("BEGIN ")) {
                        val header = line.split(" ")
                        currentTag = header[1]
                        declaredCount = header[2].toInt()
                        result[currentTag!!] = ArrayList(declaredCount)
                    } else if (line.startsWith("END ")) {
                        val endTag = line.substringAfter("END ").trim()
                        check(endTag == currentTag) {
                            "Mismatched END $endTag for section $currentTag"
                        }
                        val list = result[currentTag!!]!!
                        check(list.size == declaredCount) {
                            "Section $currentTag declared $declaredCount vectors but had ${list.size}"
                        }
                        currentTag = null
                        declaredCount = -1
                    } else {
                        val tag = currentTag ?: error("Oracle line outside BEGIN/END: $line")
                        val cols = line.split(" || ")
                        check(cols.size == 3) { "Malformed oracle vector: $line" }
                        result[tag]!!.add(OracleCase(cols[0], cols[1], cols[2]))
                    }
                }
            }
            val total = result.values.sumOf { it.size }
            check(total == 2100) { "Expected 2100 Lean oracle vectors, loaded $total" }
            return result
        }
    }
}
