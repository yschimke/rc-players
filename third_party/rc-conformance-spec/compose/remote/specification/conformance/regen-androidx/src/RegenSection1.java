package androidx.compose.remote.creation.json;

import androidx.compose.remote.core.CoreDocument;
import androidx.compose.remote.core.Paint3DContext;
import androidx.compose.remote.core.RcProfiles;
import androidx.compose.remote.core.operations.ParticlesCreate;
import androidx.compose.remote.core.operations.PathData;
import androidx.compose.remote.core.operations.Utils;
import androidx.compose.remote.core.operations.layout.Component;
import androidx.compose.remote.core.operations.utilities.AnimatedFloatExpression;
import androidx.compose.remote.creation.RemoteComposeWriter;
import androidx.compose.remote.creation.RemoteComposeWriter3D;
import androidx.compose.remote.creation.actions.ValueFloatChange;
import androidx.compose.remote.creation.actions.ValueIntegerExpressionChange;
import androidx.compose.remote.creation.actions.ValueStringChange;
import androidx.compose.remote.creation.modifiers.RecordingModifier;
import androidx.compose.remote.creation.modifiers.RippleModifier;

import org.json.JSONArray;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Rebuilds the twenty golds of RC_CONFORMANCE_PUSHBACK.md §1 with AndroidX's own creation code
 * (remote-creation-core 1.0.0-alpha26's RemoteComposeWriter), then records their expectations by
 * playing each document through remote-core 1.0.0-alpha26's CoreDocument with the
 * ConformanceGoldGeneratorTest headless harness (see RegenHarness).
 *
 * <p>Writes one JSON object per gold to the file named by args[0]: the document, the AndroidX
 * census, the intended operation names and every recorded value. regen_golds.py turns that into
 * gold files.
 */
public final class RegenSection1 {

    static final int W = 300;
    static final int H = 300;

    /** One rebuilt gold. */
    static final class Spec {
        final String name;
        RemoteComposeWriter writer;
        /** AndroidX class names of the operations the gold is about. */
        final List<String> ops = new ArrayList<>();
        /** probe -> target -> tolerance (null = exact). */
        final List<Object[]> values = new ArrayList<>();
        final List<String> notes = new ArrayList<>();
        final Map<String, Object> ids = new LinkedHashMap<>();
        boolean measure = false;

        Spec(String name) {
            this.name = name;
            writer =
                    new RemoteComposeWriter(
                            W,
                            H,
                            name,
                            CoreDocument.DOCUMENT_API_LEVEL,
                            RcProfiles.PROFILE_ANDROIDX | RcProfiles.PROFILE_EXPERIMENTAL,
                            new ConformanceGoldGeneratorTest.MockPlatform());
        }

        Spec ops(String... names) {
            for (String n : names) ops.add(n);
            return this;
        }

        Spec value(String probe, Object target, Double tolerance) {
            values.add(new Object[] {probe, target, tolerance});
            return this;
        }

        Spec note(String n) {
            notes.add(n);
            return this;
        }
    }

    static int id(float nanId) {
        return Utils.idFromNan(nanId);
    }

    static float[] path(float... v) {
        return v;
    }

    static final float MOVE = PathData.MOVE_NAN;
    static final float LINE = PathData.LINE_NAN;
    static final float CLOSE = PathData.CLOSE_NAN;

    static List<Spec> build() {
        List<Spec> out = new ArrayList<>();

        // ---------------------------------------------------------------- canvas
        {
            Spec s = new Spec("canvas_clip_path_and_skew");
            RemoteComposeWriter w = s.writer;
            int pathId =
                    w.addPathData(
                            path(MOVE, 10, 10, LINE, 10, 10, 200, 10, LINE, 200, 10, 200, 200,
                                    CLOSE));
            w.save();
            w.addClipPath(pathId);
            w.skew(0.25f, 0.1f);
            w.getRcPaint().setColor(0xFF10B981).commit();
            w.drawRect(20, 20, 140, 140);
            w.restore();
            int sentinel = id(w.addFloatConstant(128f));
            s.ids.put("path", pathId);
            s.ids.put("sentinel_float", sentinel);
            s.ops("ClipPath", "MatrixSkew", "DrawRect").value("float", sentinel, null);
            s.note("path written in AndroidX PathData encoding (NaN-tagged MOVE/LINE/CLOSE, LINE"
                    + " carries the previous point) instead of int-tagged TypeScript commands");
            s.note("ClipPath via RemoteComposeWriter.addClipPath (AndroidX writes the path id"
                    + " only; the TS document packed regionOp<<24 into the id word)");
            out.add(s);
        }
        {
            Spec s = new Spec("canvas_draw_bitmap_and_offscreen");
            RemoteComposeWriter w = s.writer;
            int bitmap = w.createBitmap(64, 64);
            w.drawOnBitmap(bitmap, 0, 0xFF3B82F6);
            w.getRcPaint().setColor(0xFFEF4444).commit();
            w.drawRect(8, 8, 56, 56);
            w.drawOnBitmap(0, 0, 0);
            w.drawBitmap(bitmap, 10, 10, 74, 74, null);
            w.getBuffer().drawBitmap(bitmap, 64, 64, 0, 0, 32, 32, 80, 10, 144, 74, 0);
            int sentinel = id(w.addFloatConstant(64f));
            s.ids.put("bitmap", bitmap);
            s.ids.put("sentinel_float", sentinel);
            s.ops("DrawToBitmap", "DrawBitmap", "DrawBitmapInt").value("float", sentinel, null);
            s.note("bitmap 1 never existed in the TS document; AndroidX creates a 64x64 bitmap"
                    + " (createBitmap) and draws into it with DrawToBitmap before reading it back");
            out.add(s);
        }
        {
            Spec s = new Spec("canvas_draw_text_run_and_content");
            RemoteComposeWriter w = s.writer;
            final int[] text = new int[1];
            w.root(
                    () -> {
                        RecordingModifier m =
                                new RecordingModifier()
                                        .size(300, 300)
                                        .drawWithContent(
                                                writer -> {
                                                    writer.getRcPaint()
                                                            .setColor(0xFFF59E0B)
                                                            .commit();
                                                    writer.drawRect(10, 60, 100, 120);
                                                    writer.drawComponentContent();
                                                });
                        w.startBox(m);
                        w.startCanvas(new RecordingModifier().size(200, 100));
                        w.getRcPaint().setColor(0xFFF59E0B).commit();
                        text[0] = w.addText("CanvasRun");
                        w.getBuffer().addDrawTextRun(text[0], 0, 9, 0, 9, 20, 50, false);
                        w.endCanvas();
                        w.endBox();
                    });
            int sentinel = id(w.addFloatConstant(43f));
            s.ids.put("text", text[0]);
            s.ids.put("sentinel_float", sentinel);
            s.ops("DrawText", "DrawContent", "CanvasOperations").value("float", sentinel, null);
            s.note("DrawContent and CanvasOperations only mean something inside a component's"
                    + " modifier list: rebuilt as a Box whose drawWithContent modifier"
                    + " (CanvasOperations) draws a rect then DrawContent, around a Canvas that draws"
                    + " the text run. The TS document had both at top level, outside any"
                    + " component");
            s.measure = true;
            out.add(s);
        }

        // ---------------------------------------------------------------- data / wire lookup
        for (String name : new String[] {"data_id_lookup_indirection", "wire_id_lookup_table"}) {
            Spec s = new Spec(name);
            RemoteComposeWriter w = s.writer;
            String str = name.startsWith("data") ? "TargetString" : "TableEntryZero";
            int text = w.addText(str);
            float list = w.addStringList(text);
            int out1 = w.idLookup(list, 0f);
            s.ids.put("text", text);
            s.ids.put("list", id(list));
            s.ids.put("lookup_out", out1);
            s.ops("IdLookup").value("text", text, null);
            if (name.startsWith("wire")) {
                int sentinel = id(w.addFloatConstant(192f));
                s.ids.put("sentinel_float", sentinel);
                s.value("float", sentinel, null);
            }
            s.note("IdLookup now reads a list of ids (addStringList) rather than a TextData; the"
                    + " TS document pointed the lookup at the text itself, which AndroidX's"
                    + " CollectionsAccess cannot index");
            s.note("no check on the lookup's output: the generator's HeadlessRemoteContext"
                    + " ignores addCollection, so remote-core reads -1 there and the value is a"
                    + " harness artefact, not a reference");
            out.add(s);
        }

        // ---------------------------------------------------------------- expressions
        {
            Spec s = new Spec("expr_rpn_comprehensive_float_operators");
            RemoteComposeWriter w = s.writer;
            float[] first = {
                16f, AnimatedFloatExpression.SQRT,
                AnimatedFloatExpression.STORE_RO,
                AnimatedFloatExpression.LOAD_R0,
                2f, AnimatedFloatExpression.POW,
                0.5f, AnimatedFloatExpression.SIN,
                AnimatedFloatExpression.COS,
                AnimatedFloatExpression.TAN,
                AnimatedFloatExpression.ABS,
                AnimatedFloatExpression.FLOOR,
                AnimatedFloatExpression.ADD,
                5f, 3f, AnimatedFloatExpression.MOD,
                AnimatedFloatExpression.ADD,
                10f, 20f, AnimatedFloatExpression.MIN,
                5f, AnimatedFloatExpression.MAX,
                AnimatedFloatExpression.ADD,
                -3.5f, AnimatedFloatExpression.SIGN,
                AnimatedFloatExpression.CHANGE_SIGN,
                AnimatedFloatExpression.ADD,
                2.7f, AnimatedFloatExpression.CEIL,
                AnimatedFloatExpression.ADD,
            };
            float partial = w.floatExpression(first);
            float[] second = {
                partial,
                0.25f, 0.1f, 0.25f, 1f, 0.5f, AnimatedFloatExpression.CUBIC,
                AnimatedFloatExpression.FLOOR,
                AnimatedFloatExpression.ADD,
                10f, 0f, 5f, AnimatedFloatExpression.CLAMP,
                AnimatedFloatExpression.ADD,
            };
            float result = w.floatExpression(second);
            s.ids.put("partial", id(partial));
            s.ids.put("result", id(result));
            s.ids.put("words", new int[] {first.length, second.length});
            s.ops("FloatExpression")
                    .value("float", id(partial), 0.001)
                    .value("float", id(result), 0.1);
            s.note("the single 43-word FloatExpression exceeds AndroidX's"
                    + " Limits.MAX_EXPRESSION_SIZE (32) and is rejected on read; split at the first"
                    + " point where the stack holds one value into two chained expressions ("
                    + first.length + " + " + second.length + " words), the second reading the"
                    + " first by id. Same operators, same order");
            out.add(s);
        }

        // ---------------------------------------------------------------- interactivity
        {
            Spec s = new Spec("interactivity_touch_down_up_cancel");
            RemoteComposeWriter w = s.writer;
            float value = w.addNamedFloat("touch_value", 10f);
            int valueId = id(value);
            w.root(
                    () -> {
                        RecordingModifier m =
                                new RecordingModifier()
                                        .size(200, 200)
                                        .onTouchDown(new ValueFloatChange(valueId, 25f))
                                        .onTouchUp(new ValueFloatChange(valueId, 50f))
                                        .onTouchCancel(new ValueFloatChange(valueId, 75f));
                        w.startBox(m);
                        w.endBox();
                    });
            s.ids.put("value", valueId);
            s.ops(
                            "TouchDownModifierOperation",
                            "TouchUpModifierOperation",
                            "TouchCancelModifierOperation",
                            "ValueFloatChangeActionOperation")
                    .value("float", valueId, null);
            s.note("touch modifiers are component modifiers in AndroidX: rebuilt as a 200x200 Box"
                    + " carrying onTouchDown/onTouchUp/onTouchCancel, each with a"
                    + " ValueFloatChange (25/50/75) on a float initialised to 10. The TS document"
                    + " wrote them at top level with no component, the up/cancel ones empty");
            s.measure = true;
            out.add(s);
        }
        {
            Spec s = new Spec("interactivity_value_string_and_int_actions");
            RemoteComposeWriter w = s.writer;
            int initial = w.addText("InitialText");
            int updated = w.addText("UpdatedText");
            long intDest = w.addNamedInt("int_dest", 1);
            long intExpr = w.integerExpression(intDest, 41L, androidx.compose.remote.creation.Rc.IntegerExpression.L_ADD);
            w.root(
                    () -> {
                        w.startBox(
                                new RecordingModifier()
                                        .size(200, 200)
                                        .onClick(
                                                new ValueStringChange(initial, updated),
                                                new ValueIntegerExpressionChange(
                                                        intDest, intExpr)));
                        w.endBox();
                    });
            w.startRunActions();
            w.addValueStringChangeActionOperation(initial, updated);
            w.addValueIntegerExpressionChangeActionOperation(intDest, intExpr);
            w.endRunActions();
            s.ids.put("initial_text", initial);
            s.ids.put("updated_text", updated);
            s.ids.put("int_dest", (int) (intDest - 0x100000000L));
            s.ids.put("int_expr", (int) (intExpr - 0x100000000L));
            s.ops(
                            "RunActionOperation",
                            "ValueStringChangeActionOperation",
                            "ValueIntegerExpressionChangeActionOperation")
                    .value("text", initial, null)
                    .value("int", (int) (intDest - 0x100000000L), null);
            s.note("the source text of ValueStringChangeAction now exists (TS pointed at text 63,"
                    + " never defined), and ValueIntegerExpressionChangeAction now names a real"
                    + " integer and IntegerExpression (TS pointed at ids 64/65, never defined)");
            s.note("RunActionOperation is a paint operation in AndroidX: it runs its actions when"
                    + " painted, so the recorded text/int values are the post-action ones");
            s.measure = true;
            out.add(s);
        }

        // ---------------------------------------------------------------- loom
        {
            Spec s = new Spec("loom_macro_parameter_remapping");
            RemoteComposeWriter w = s.writer;
            float arg = w.addFloatConstant(88f);
            int param = w.definePatternParameter("size");
            int pattern = w.definePattern("rect", new int[] {param});
            w.drawRect(0, 0, Utils.asNan(param), Utils.asNan(param));
            w.endPatternDefine();
            w.patternInflation(pattern, new int[] {id(arg)});
            w.endPatternInflation();
            s.ids.put("arg", id(arg));
            s.ids.put("param", param);
            s.ids.put("pattern", pattern);
            s.value("float", id(arg), null);
            s.note("the pattern body now uses its parameter (DrawRect 0,0,size,size) and is"
                    + " inflated with the float constant as argument, so the remapping is"
                    + " observable; TS defined a parameter the body never read");
            out.add(s);
        }
        {
            Spec s = new Spec("loom_macro_block_slot_injection");
            RemoteComposeWriter w = s.writer;
            float sentinel = w.addFloatConstant(144f);
            int pattern = w.definePattern("frame", new int[0]);
            w.drawRect(0, 0, 100, 10);
            w.addPatternArgument(0);
            w.endPatternDefine();
            w.patternInflation(pattern, new int[0]);
            w.addPatternBlock(0);
            w.drawRect(10, 10, 90, 90);
            w.endPatternBlock();
            w.endPatternInflation();
            s.ids.put("sentinel_float", id(sentinel));
            s.ids.put("pattern", pattern);
            s.value("float", id(sentinel), null);
            s.note("the slot is now real: a PatternDefine whose body holds a PatternArgument(0)"
                    + " placeholder, inflated with a PatternBlock(0) carrying the DrawRect (the"
                    + " order AndroidX's JSON parser writes them). TS wrote a bare PatternBlock at"
                    + " top level, outside any pattern, which AndroidX keeps as an inert container");
            out.add(s);
        }

        // ---------------------------------------------------------------- matrix
        {
            Spec s = new Spec("matrix_3d_pipeline_operations");
            RemoteComposeWriter w = s.writer;
            RemoteComposeWriter3D w3 = w.getRc3DWriter();
            int mesh = w.nextId();
            w3.defineMesh3D(
                    mesh,
                    new int[] {0, 1, 2},
                    new float[] {-1, -1, 0, 1, -1, 0, 0, 1, 0},
                    new float[] {0, 0, 1, 0, 0, 1, 0, 0, 1},
                    new float[] {0, 0, 1, 0, 0.5f, 1});
            w3.setCamera3D(
                    Paint3DContext.PROJECTION_PERSPECTIVE,
                    new float[] {60f, 1f, 0.1f, 100f},
                    new float[] {0, 0, 5, 0, 0, 0, 0, 1, 0});
            w3.matrix3DOp(Paint3DContext.M3_IDENTITY, new float[0]);
            w3.setLights3D(
                    new int[] {Paint3DContext.LIGHT_AMBIENT},
                    new int[] {0xFFFFFFFF},
                    new float[] {1f, 0f, 0f, 0f});
            w3.setMaterial3D(0.5f, 32f);
            w.getRcPaint().setColor(0xFF38BDF8).commit();
            w3.drawMesh3D(mesh, 0);
            float vec = w.vectorExpression(3, 0, new float[] {1f, 2f, 3f});
            int sentinel = id(w.addFloatConstant(113f));
            s.ids.put("mesh", mesh);
            s.ids.put("vector", id(vec));
            s.ids.put("sentinel_float", sentinel);
            s.ops(
                            "DefineMesh3D",
                            "SetCamera3D",
                            "Matrix3DOp",
                            "DrawMesh3D",
                            "Paint3DState",
                            "SetLights3D",
                            "VectorExpression")
                    .value("float", sentinel, null);
            s.note("written with RemoteComposeWriter3D, which validates arguments: camera uses"
                    + " AndroidX's perspective params, light is one ambient light (4 params),"
                    + " Matrix3DOp is IDENTITY, Paint3DState is the MATERIAL sub-op"
                    + " (setMaterial3D 0.5/32) instead of TS's sub-op 0 with eight 1.0 params");
            out.add(s);
        }
        {
            Spec s = new Spec("matrix_from_path_tangent_frame");
            RemoteComposeWriter w = s.writer;
            int pathId = w.addPathData(path(MOVE, 0, 0, LINE, 0, 0, 100, 0));
            w.save();
            w.matrixFromPath(pathId, 0.5f, 0f, 1);
            w.getRcPaint().setColor(0xFF38BDF8).commit();
            w.drawRect(-5, -5, 5, 5);
            w.restore();
            int sentinel = id(w.addFloatConstant(0.5f));
            s.ids.put("path", pathId);
            s.ids.put("sentinel_float", sentinel);
            s.ops("MatrixFromPath").value("float", sentinel, null);
            s.note("path in AndroidX PathData encoding; MatrixFromPath's wire form is (pathId,"
                    + " fraction, vOffset, flags) and applies to the canvas matrix, so it is now"
                    + " wrapped in save/restore around a small rect. TS wrote an output-matrix id"
                    + " (80) AndroidX does not have");
            out.add(s);
        }

        // ---------------------------------------------------------------- particles
        {
            Spec s = new Spec("particle_compare_conditional_respawn");
            RemoteComposeWriter w = s.writer;
            float[] vars = new float[1];
            float ps = w.createParticles(vars, new float[][] {{1f}}, 100);
            w.particlesComparison(
                    ps, (short) 0, 0f, 100f, new float[] {1f}, new float[][] {{2f}},
                    new float[][] {{3f}}, null);
            int sentinel = id(w.addFloatConstant(194f));
            s.ids.put("particles", id(ps));
            s.ids.put("var", id(vars[0]));
            s.ids.put("sentinel_float", sentinel);
            s.ops("ParticlesCreate", "ParticlesCompare").value("float", sentinel, null);
            s.note("ParticlesCompare needs a particle system: AndroidX throws a"
                    + " NullPointerException on paint without one. Added ParticlesCreate (1"
                    + " variable, 100 particles, so the TS index range 0..100 is in bounds) and pointed the comparison at it; condition and"
                    + " both branches are the TS ones");
            out.add(s);
        }
        {
            Spec s = new Spec("particle_attractor_radial_field");
            RemoteComposeWriter w = s.writer;
            float g = w.addFloatConstant(9.81f);
            float[] vars = new float[1];
            float ps = w.createParticles(vars, new float[][] {{0f}}, 50);
            w.particlesComparison(
                    ps, (short) 1, -50f, 50f, new float[] {0f}, new float[][] {{g}}, null);
            s.ids.put("gravity", id(g));
            s.ids.put("particles", id(ps));
            s.ids.put("var", id(vars[0]));
            s.ops("ParticlesCreate", "ParticlesCompare").value("float", id(g), 0.01);
            s.note("same fix as particle_compare_conditional_respawn: a ParticlesCreate (1"
                    + " variable, 50 particles, so the TS index range -50..50 is in bounds) for the comparison to read. TS wrote a comparison"
                    + " with two empty result lists; AndroidX's single-branch form is used, its"
                    + " one equation reading the 9.81 constant");
            out.add(s);
        }

        // ---------------------------------------------------------------- paths
        {
            Spec s = new Spec("path_tween_morph_interpolation");
            RemoteComposeWriter w = s.writer;
            int p1 = w.addPathData(path(MOVE, 0, 0, LINE, 0, 0, 100, 0, LINE, 100, 0, 100, 100));
            int p2 = w.addPathData(path(MOVE, 10, 10, LINE, 10, 10, 110, 50, LINE, 110, 50, 60, 150));
            int tween = w.pathTween(p1, p2, 0.5f);
            w.getRcPaint().setColor(0xFF38BDF8).setStyle(1).setStrokeWidth(4).commit();
            w.drawPath(tween);
            int sentinel = id(w.addFloatConstant(0.5f));
            s.ids.put("path1", p1);
            s.ids.put("path2", p2);
            s.ids.put("tween", tween);
            s.ids.put("sentinel_float", sentinel);
            s.ops("PathTween").value("float", sentinel, 0.01);
            s.note("paths in AndroidX PathData encoding with the same command count, so the"
                    + " tween has something to interpolate (TS paths were a single int-tagged"
                    + " MOVE_TO each); the tweened path is drawn");
            out.add(s);
        }
        {
            Spec s = new Spec("path_draw_tween_path_render");
            RemoteComposeWriter w = s.writer;
            int p1 = w.addPathData(path(MOVE, 0, 0, LINE, 0, 0, 100, 0, LINE, 100, 0, 100, 100));
            int p2 = w.addPathData(path(MOVE, 20, 20, LINE, 20, 20, 120, 60, LINE, 120, 60, 80, 160));
            w.getRcPaint().setColor(0xFF38BDF8).setStyle(1).setStrokeWidth(4).commit();
            w.drawTweenPath(p1, p2, 0.5f, 0f, 1f);
            int sentinel = id(w.addFloatConstant(125f));
            s.ids.put("path1", p1);
            s.ids.put("path2", p2);
            s.ids.put("sentinel_float", sentinel);
            s.ops("DrawTweenPath").value("float", sentinel, 0.01);
            s.note("paths in AndroidX PathData encoding with matching commands (TS paths were a"
                    + " single int-tagged MOVE_TO each)");
            out.add(s);
        }
        {
            Spec s = new Spec("path_expression_polar_parametric");
            RemoteComposeWriter w = s.writer;
            int pe =
                    w.addPathExpression(new float[] {10f}, new float[] {20f}, 0f, 6.28f, 8f, 0);
            w.getRcPaint().setColor(0xFF38BDF8).setStyle(1).setStrokeWidth(2).commit();
            w.drawPath(pe);
            int sentinel = id(w.addFloatConstant(193f));
            s.ids.put("path_expression", pe);
            s.ids.put("sentinel_float", sentinel);
            s.ops("PathExpression").value("float", sentinel, 0.01);
            s.note("count is written as AndroidX writes it, a float word (8.0); TS wrote the raw"
                    + " int 8, which AndroidX decodes as 1.1e-44 -> 0 points and throws 'path"
                    + " length must be > 1'. Expressions, range and flags unchanged; the path is"
                    + " now drawn");
            out.add(s);
        }
        {
            Spec s = new Spec("path_expression_wave_oscillator");
            RemoteComposeWriter w = s.writer;
            int pe = w.addPathExpression(new float[] {50f}, new float[] {50f}, 0f, 1f, 16f, 1);
            w.getRcPaint().setColor(0xFF38BDF8).setStyle(1).setStrokeWidth(2).commit();
            w.drawPath(pe);
            int sentinel = id(w.addFloatConstant(16f));
            s.ids.put("path_expression", pe);
            s.ids.put("sentinel_float", sentinel);
            s.ops("PathExpression").value("float", sentinel, 0.01);
            s.note("count written as a float word (16.0) instead of the raw int 16; otherwise as"
                    + " TS (flags=1, x=y=50 over 0..1); the path is now drawn");
            out.add(s);
        }

        // ---------------------------------------------------------------- text
        {
            Spec s = new Spec("text_style_and_layout_text");
            RemoteComposeWriter w = s.writer;
            int text = w.addText("StyledHeading");
            int style =
                    w.addTextStyle(
                            0xFFFFFFFF, null, 18f, null, null, 0, 700f, null, 1, 0, 2, 0.5f, 2f,
                            1.2f, 0, 0, null, true, false, null, null, null, -1);
            w.root(
                    () -> {
                        w.startTextComponent(
                                new RecordingModifier(), text, 0xFFFFFFFF, 18f, 0, 700f, null, 1,
                                0, 2);
                        w.endTextComponent();
                    });
            int sentinel = id(w.addFloatConstant(18f));
            s.ids.put("text", text);
            s.ids.put("style", style);
            s.ids.put("sentinel_float", sentinel);
            s.ops("TextStyle", "TextLayout").value("float", sentinel, null);
            s.note("TextStyle via RemoteComposeWriter.addTextStyle with the TS property values"
                    + " (AndroidX's writer has no separate P_ID/P_ANIMATION_ID/P_COLOR_ID/P_FONT_FAMILY"
                    + " tags to set, so those four are left to the writer); TextLayout via"
                    + " startTextComponent inside a root, as AndroidX requires a layout parent");
            s.measure = true;
            out.add(s);
        }

        // ---------------------------------------------------------------- wire
        {
            Spec s = new Spec("wire_component_value_and_custom_layout");
            RemoteComposeWriter w = s.writer;
            final float[] width = new float[1];
            w.root(
                    () -> {
                        RecordingModifier m = new RecordingModifier().size(200, 120);
                        m.then(new RippleModifier());
                        m.then(
                                (RecordingModifier.Element)
                                        wr ->
                                                wr.addDimensionConstraintsModifierOperation(
                                                        1, 10f, 200f));
                        m.drawContent();
                        m.then(
                                new androidx.compose.remote.creation.modifiers
                                        .ComponentLayoutComputeModifier(
                                        0, changes -> changes.setWidth(150f)));
                        w.startBox(m);
                        width[0] = w.addComponentWidthValue();
                        w.endBox();
                    });
            int sentinel = id(w.addFloatConstant(150f));
            s.ids.put("component_width", id(width[0]));
            s.ids.put("sentinel_float", sentinel);
            s.ops(
                            "ComponentValue",
                            "LayoutComputeOperation",
                            "DrawContentOperation",
                            "RippleModifierOperation",
                            "DimensionConstraintsModifierOperation")
                    .value("float", sentinel, null);
            s.note("LAYOUT_CUSTOM (Custom) dropped: AndroidX plays a Custom layout only through a"
                    + " PaintContext that implements CustomContext, and the generator's headless"
                    + " harness does not ('PaintContext must implement CustomContext to support"
                    + " native Custom components!'), so no reference value can be recorded");
            s.note("the modifiers now hang off a Box (ripple, dimension constraints, drawContent,"
                    + " layout compute setting width 150) and ComponentValue reads that Box's"
                    + " width; TS wrote ComponentValue for component 1, which never existed");
            s.note("the Box's width is not asserted: LayoutComputeOperation reads its bounds"
                    + " list through CollectionsAccess, which the generator's HeadlessRemoteContext"
                    + " never populates (addCollection is a no-op), so remote-core skips the"
                    + " compute block there and reports 200, a harness artefact");
            s.measure = true;
            out.add(s);
        }
        return out;
    }

    public static void main(String[] args) throws Exception {
        JSONArray all = new JSONArray();
        for (Spec s : build()) {
            JSONObject r = new JSONObject();
            r.put("name", s.name);
            byte[] bytes = s.writer.encodeToByteArray();
            r.put("document_base64", Base64.getEncoder().encodeToString(bytes));
            r.put("measure", s.measure);
            r.put("ops", new JSONArray(s.ops));
            r.put("notes", new JSONArray(s.notes));
            JSONObject ids = new JSONObject();
            for (Map.Entry<String, Object> e : s.ids.entrySet()) ids.put(e.getKey(), e.getValue());
            r.put("ids", ids);
            RegenHarness.Played p = RegenHarness.play(bytes, W, H, 2, s.measure);
            r.put("stage", p.stage);
            if (p.error != null) {
                r.put("error", RegenHarness.describe(p.error));
                p.error.printStackTrace();
            }
            if (p.doc != null) {
                r.put("census", new JSONObject(RegenHarness.census(p.doc)));
                r.put("top", new JSONArray(RegenHarness.topLevel(p.doc)));
            }
            JSONArray vals = new JSONArray();
            for (Object[] v : s.values) {
                JSONObject c = new JSONObject();
                String probe = (String) v[0];
                int target = (Integer) v[1];
                c.put("probe", probe);
                c.put("target", target);
                if (v[2] != null) c.put("tolerance", v[2]);
                if (p.remote != null) {
                    switch (probe) {
                        case "float":
                            c.put("expect", round4(p.remote.getFloat(target)));
                            c.put("written", p.remote.floatMap.containsKey(target));
                            break;
                        case "int":
                            c.put("expect", p.remote.getInteger(target));
                            c.put("written", p.remote.intMap.containsKey(target));
                            break;
                        case "text":
                            String t = p.remote.getText(target);
                            c.put("expect", t == null ? JSONObject.NULL : t);
                            c.put("written", t != null);
                            break;
                    }
                }
                vals.put(c);
            }
            r.put("values", vals);
            all.put(r);
        }
        Files.write(Paths.get(args[0]), all.toString(2).getBytes(StandardCharsets.UTF_8));
    }

    static double round4(float v) {
        return Math.round(v * 10000.0) / 10000.0;
    }
}
