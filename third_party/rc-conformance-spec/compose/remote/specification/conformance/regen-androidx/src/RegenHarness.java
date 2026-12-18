package androidx.compose.remote.creation.json;

import androidx.compose.remote.core.CompanionOperation;
import androidx.compose.remote.core.CoreDocument;
import androidx.compose.remote.core.Operation;
import androidx.compose.remote.core.Operations;
import androidx.compose.remote.core.RemoteComposeBuffer;
import androidx.compose.remote.core.RcProfiles;
import androidx.compose.remote.core.operations.Theme;
import androidx.compose.remote.core.operations.layout.Component;
import androidx.compose.remote.core.operations.layout.Container;
import androidx.compose.remote.core.operations.layout.LayoutComponent;
import androidx.compose.remote.core.operations.layout.managers.LayoutManager;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Plays a document through AndroidX remote-core exactly the way ConformanceGoldGeneratorTest
 * does (same HeadlessRemoteContext / HeadlessPaintContext / HarnessClock, same op map, same
 * warm-up clock), and reports what remote-core holds afterwards.
 */
public final class RegenHarness {
    public static final int PROFILES =
            RcProfiles.PROFILE_ANDROIDX
                    | RcProfiles.PROFILE_EXPERIMENTAL
                    | RcProfiles.PROFILE_DEPRECATED;

    public static final class Played {
        public CoreDocument doc;
        public ConformanceGoldGeneratorTest.HeadlessRemoteContext remote;
        public Throwable error;
        public String stage;
    }

    public static Played play(byte[] rcBytes, int width, int height, int frames, boolean measure) {
        Played p = new Played();
        try {
            p.stage = "decode";
            RemoteComposeBuffer buffer =
                    RemoteComposeBuffer.fromInputStream(new ByteArrayInputStream(rcBytes));
            Operations.UniqueIntMap<CompanionOperation> fullMap =
                    Operations.getOperations(CoreDocument.DOCUMENT_API_LEVEL, PROFILES);
            if (fullMap != null) {
                buffer.setVersion(CoreDocument.DOCUMENT_API_LEVEL, PROFILES, fullMap);
            }
            ConformanceGoldGeneratorTest.HarnessClock clock =
                    new ConformanceGoldGeneratorTest.HarnessClock();
            CoreDocument doc = new CoreDocument(clock);
            p.doc = doc;
            doc.initFromBuffer(buffer);
            doc.setMeasureVersion(LayoutManager.COMPOSITIONAL_MEASURE);
            ConformanceGoldGeneratorTest.HeadlessRemoteContext remote =
                    new ConformanceGoldGeneratorTest.HeadlessRemoteContext();
            p.remote = remote;
            clock.mContext = remote;
            remote.currentTime = 10000L - 1000L;
            remote.mWidth = width;
            remote.mHeight = height;
            p.stage = "initializeContext";
            doc.initializeContext(remote);
            remote.setClock(clock);
            remote.loadFloat(5, width);
            remote.loadFloat(6, height);
            p.stage = "applyDataOperations";
            doc.applyDataOperations(remote);
            p.stage = "paint";
            for (int f = 0; f < frames; f++) {
                remote.setAnimationTime(f / 60.0f);
                if (measure) doc.measure(remote, 0, width, 0, height);
                doc.paint(remote, Theme.UNSPECIFIED);
            }
            p.stage = "done";
        } catch (Throwable t) {
            p.error = t;
        }
        return p;
    }

    /** Every operation remote-core holds, by concrete class simple name, recursively. */
    public static Map<String, Integer> census(CoreDocument doc) {
        Map<String, Integer> out = new TreeMap<>();
        IdentityHashMap<Object, Boolean> seen = new IdentityHashMap<>();
        for (Operation op : doc.getOperations()) walk(op, out, seen, 0);
        return out;
    }

    private static void walk(Operation op, Map<String, Integer> out, IdentityHashMap<Object, Boolean> seen, int depth) {
        if (op == null || seen.containsKey(op) || depth > 64) return;
        seen.put(op, true);
        out.merge(op.getClass().getSimpleName(), 1, Integer::sum);
        if (op instanceof Container) {
            for (Operation child : ((Container) op).getList()) walk(child, out, seen, depth + 1);
        }
        if (op instanceof Component) {
            for (Operation child : ((Component) op).mList) walk(child, out, seen, depth + 1);
        }
        if (op instanceof LayoutComponent) {
            LayoutComponent lc = (LayoutComponent) op;
            for (Component child : lc.getChildrenComponents()) walk(child, out, seen, depth + 1);
            // LayoutComponent lifts a drawWithContent CanvasOperations out of its modifier list.
            walk(lc.getCanvasOperations(), out, seen, depth + 1);
            walk(lc.getDrawContentOperations(), out, seen, depth + 1);
            try {
                for (Operation m : lc.getComponentModifiers().getList()) walk(m, out, seen, depth + 1);
            } catch (Throwable ignored) {
            }
        }
    }

    /** Top-level operation list, by class simple name. */
    public static List<String> topLevel(CoreDocument doc) {
        List<String> out = new ArrayList<>();
        for (Operation op : doc.getOperations()) out.add(op.getClass().getSimpleName());
        return out;
    }

    public static String describe(Throwable t) {
        if (t == null) return null;
        String m = t.getMessage();
        return t.getClass().getSimpleName() + (m == null ? "" : ": " + m.replace('\n', ' '));
    }

    /** census <gold.json>... : prints one JSON line per gold. */
    public static void main(String[] args) throws Exception {
        for (String path : args) {
            JSONObject g = new JSONObject(new String(java.nio.file.Files.readAllBytes(java.nio.file.Paths.get(path)), "UTF-8"));
            byte[] bytes = java.util.Base64.getDecoder().decode(g.getString("document_base64"));
            JSONObject h = g.optJSONObject("harness");
            int w = h != null ? h.optInt("width", 300) : 300;
            int hh = h != null ? h.optInt("height", 300) : 300;
            Played p = play(bytes, w, hh, 2, false);
            JSONObject r = new JSONObject();
            r.put("name", g.getString("name"));
            r.put("stage", p.stage);
            if (p.error != null) r.put("error", describe(p.error));
            if (p.doc != null) {
                try {
                    r.put("census", new JSONObject(census(p.doc)));
                    r.put("top", new JSONArray(topLevel(p.doc)));
                } catch (Throwable t) {
                    r.put("census_error", describe(t));
                }
            }
            System.out.println("@@J " + r.toString());
        }
    }
}
