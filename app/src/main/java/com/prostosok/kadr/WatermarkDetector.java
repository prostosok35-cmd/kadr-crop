package com.prostosok.kadr;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * Pure heuristic detector for overlay candidates (watermarks, logos, pop-up links, stickers).
 *
 * <p>It works on a handful of small grayscale frames, so it runs on any phone without network or
 * heavy models. It searches the whole frame, centre included. Three ideas do the work:
 *
 * <ul>
 *   <li><b>Static marks.</b> A logo sits on the same pixels while the scene moves. Edges that
 *       stay in place through most frames are clustered into rectangles anywhere in the frame.
 *       Every candidate is then checked with a patch comparison: the mark must keep the same
 *       picture from frame to frame, while the scene around it must change. A mark that is
 *       hidden for a while is split into exact time ranges. If the clip itself is almost still,
 *       this pass is skipped: it cannot tell a logo from the scene.
 *   <li><b>Appearing marks.</b> Links, badges and captions have sharp edges. Each frame is
 *       searched for compact edge-dense boxes. Boxes are linked into tracks only when the
 *       picture inside stays the same, and a track must start or end with a sudden local change
 *       of the picture, so a busy part of the scene is not taken for an overlay.
 *   <li><b>Photos.</b> A still picture has no motion. The photo pass looks only for compact
 *       clusters of sharp strokes that are isolated from their surroundings (calm background
 *       around them), which is how a logo or caption looks on a photo.
 *   <li><b>Readable structure.</b> Every candidate must carry the shape of a real overlay: a row
 *       of letter-sized ink blobs on one baseline (text), or the crisp frame of a panel. The
 *       detector compares each stroke with its local background, so dim, dark and
 *       semi-transparent marks count, and a patch is never accepted just for being bright.
 *   <li><b>Still clips.</b> When the clip barely moves there is no motion to compare, so the
 *       detector reads crisp text that keeps the same picture through the clip and stands on a
 *       calm background. Locked camera footage and screen recordings get marks this way.
 * </ul>
 *
 * <p>The detector is deliberately conservative on confidence and never claims to be certain.
 * Every mark is only a candidate for the user to confirm or dismiss.
 */
public final class WatermarkDetector {

    private static final int EDGE_THRESHOLD = 70;
    private static final int STRONG_EDGE_THRESHOLD = 95;
    /** Local contrast of a stroke: works the same for bright, dark and dim marks. */
    private static final int INK_EDGE = 50;
    /** A box must hold readable glyph structure or a framed panel to be a candidate. */
    private static final float MIN_STRUCTURE = 0.30f;
    /** A photo mark must be clearly denser in ink than the calm ring around it. */
    private static final float TEXT_ISOLATION = 1.5f;
    private static final double STATIC_PERSIST_RATIO = 0.65;
    private static final double MIN_MOTION = 3.0;
    private static final int MAX_MARKS = 8;
    private static final int MAX_STATIC = 4;

    /** A patch must keep its look from frame to frame to count as an overlay. */
    private static final float MIN_PATCH_NCC = 0.60f;
    /** Two neighbouring boxes belong to the same mark only when their look matches. */
    private static final float MIN_TRACK_NCC = 0.55f;
    /** The mark must be clearly more stable than the scene around it. */
    private static final float MIN_STABILITY_CONTRAST = 0.08f;
    /** Below this motion the scene cannot tell a logo from the background. */
    private static final float MIN_LOCAL_MOTION = 1.2f;
    /** The ring around a mark on a photo must be calmer than the mark itself. */
    private static final float PHOTO_ISOLATION = 1.45f;

    private WatermarkDetector() {
    }

    private static final class Box {
        final int frame;
        float left;
        float top;
        float right;
        float bottom;
        float confidence;
        float strokeDensity;

        Box(int frame, float left, float top, float right, float bottom) {
            this.frame = frame;
            this.left = left;
            this.top = top;
            this.right = right;
            this.bottom = bottom;
        }
    }

    /**
     * @param frames  non-empty list of luma frames (values 0..255), all {@code w*h} long, in time
     *                order
     * @param timesMs timestamp of each frame
     * @param durationMs source duration in milliseconds
     */
    public static List<WatermarkMark> detect(List<int[]> frames, int w, int h,
                                             long[] timesMs, long durationMs) {
        List<WatermarkMark> result = new ArrayList<>();
        int n = frames == null ? 0 : frames.size();
        if (n < 3 || w < 24 || h < 24 || timesMs == null || timesMs.length < n) {
            return result;
        }

        boolean[][] edges = new boolean[n][w * h];
        for (int i = 0; i < n; i++) {
            edges[i] = edgeMap(frames.get(i), w, h, EDGE_THRESHOLD);
        }

        List<WatermarkMark> statics = detectStatic(frames, edges, w, h, n, timesMs, durationMs);
        List<WatermarkMark> appearing = detectAppearing(frames, w, h, n, timesMs,
                durationMs, statics);

        statics.sort(new Comparator<WatermarkMark>() {
            @Override
            public int compare(WatermarkMark a, WatermarkMark b) {
                int conf = Float.compare(b.confidence, a.confidence);
                return conf != 0 ? conf : Long.compare(a.startMs, b.startMs);
            }
        });
        appearing.sort(new Comparator<WatermarkMark>() {
            @Override
            public int compare(WatermarkMark a, WatermarkMark b) {
                int conf = Float.compare(b.confidence, a.confidence);
                return conf != 0 ? conf : Long.compare(a.startMs, b.startMs);
            }
        });

        int staticLimit = Math.min(MAX_STATIC, statics.size());
        result.addAll(statics.subList(0, staticLimit));
        for (WatermarkMark mark : appearing) {
            if (result.size() >= MAX_MARKS) {
                break;
            }
            result.add(mark);
        }
        return result;
    }

    /**
     * Finds overlay candidates on a single still image (a photo). A photo has no motion to tell
     * an overlay from the scene, so the detector looks for compact clusters of sharp, bright or
     * dark strokes that stand on a calm background (an isolated logo or caption), and gives a
     * small bonus to the edges of the frame, where a watermark usually sits. Every result is
     * only a candidate.
     *
     * @param luma luma plane of the image, values 0..255, {@code w*h} long
     * @return candidate marks with zero time range, never {@code null}
     */
    public static List<WatermarkMark> detectImage(int[] luma, int w, int h) {
        List<WatermarkMark> result = new ArrayList<>();
        if (luma == null || luma.length < w * h || w < 24 || h < 24) {
            return result;
        }
        boolean[] strongEdge = edgeMap(luma, w, h, STRONG_EDGE_THRESHOLD);
        boolean[] ink = edgeMap(luma, w, h, INK_EDGE);
        int cell = Math.max(3, Math.min(w, h) / 20);
        int gw = (w + cell - 1) / cell;
        int gh = (h + cell - 1) / cell;
        int minCellEdges = Math.max(2, cell / 2);
        boolean[] active = new boolean[gw * gh];
        for (int cy = 0; cy < gh; cy++) {
            for (int cx = 0; cx < gw; cx++) {
                int count = 0;
                int total = 0;
                for (int y = cy * cell; y < Math.min(h, (cy + 1) * cell); y++) {
                    for (int x = cx * cell; x < Math.min(w, (cx + 1) * cell); x++) {
                        total++;
                        if (strongEdge[y * w + x]) {
                            count++;
                        }
                    }
                }
                if (count >= minCellEdges && count >= 0.11 * total) {
                    active[cy * gw + cx] = true;
                }
            }
        }

        List<WatermarkMark> found = new ArrayList<>();
        boolean[] visited = new boolean[gw * gh];
        int[] queue = new int[gw * gh];
        for (int start = 0; start < active.length; start++) {
            if (!active[start] || visited[start]) {
                continue;
            }
            int head = 0;
            int tail = 0;
            queue[tail++] = start;
            visited[start] = true;
            int minCx = gw, maxCx = -1, minCy = gh, maxCy = -1, cells = 0;
            while (head < tail) {
                int cur = queue[head++];
                cells++;
                int cx = cur % gw;
                int cy = cur / gw;
                minCx = Math.min(minCx, cx);
                maxCx = Math.max(maxCx, cx);
                minCy = Math.min(minCy, cy);
                maxCy = Math.max(maxCy, cy);
                int[][] next = {{cx + 1, cy}, {cx - 1, cy}, {cx, cy + 1}, {cx, cy - 1}};
                for (int[] nb : next) {
                    if (nb[0] < 0 || nb[0] >= gw || nb[1] < 0 || nb[1] >= gh) {
                        continue;
                    }
                    int idx = nb[1] * gw + nb[0];
                    if (active[idx] && !visited[idx]) {
                        visited[idx] = true;
                        queue[tail++] = idx;
                    }
                }
            }
            if (cells < 2) {
                continue;
            }
            int pad = Math.max(1, cell / 2);
            int x1 = Math.max(0, minCx * cell - pad);
            int y1 = Math.max(0, minCy * cell - pad);
            int x2 = Math.min(w, (maxCx + 1) * cell + pad);
            int y2 = Math.min(h, (maxCy + 1) * cell + pad);
            // Trim empty cell margins: keep only the tight bounds of the strong edges.
            int tx1 = w, ty1 = h, tx2 = -1, ty2 = -1;
            for (int y = y1; y < y2; y++) {
                for (int x = x1; x < x2; x++) {
                    if (strongEdge[y * w + x]) {
                        tx1 = Math.min(tx1, x);
                        tx2 = Math.max(tx2, x);
                        ty1 = Math.min(ty1, y);
                        ty2 = Math.max(ty2, y);
                    }
                }
            }
            if (tx2 < tx1 || ty2 < ty1) {
                continue;
            }
            x1 = Math.max(0, tx1 - 1);
            y1 = Math.max(0, ty1 - 1);
            x2 = Math.min(w, tx2 + 2);
            y2 = Math.min(h, ty2 + 2);
            float wFrac = (x2 - x1) / (float) w;
            float hFrac = (y2 - y1) / (float) h;
            float areaFrac = wFrac * hFrac;
            float aspect = (x2 - x1) / (float) Math.max(1, y2 - y1);
            if (wFrac < 0.03f || wFrac > 0.65f || hFrac < 0.02f || hFrac > 0.30f
                    || areaFrac < 0.0006f || areaFrac > 0.15f
                    || aspect < 0.3f || aspect > 12f) {
                continue;
            }
            int strokePixels = 0;
            for (int y = y1; y < y2; y++) {
                for (int x = x1; x < x2; x++) {
                    if (strongEdge[y * w + x]) {
                        strokePixels++;
                    }
                }
            }
            int area = (x2 - x1) * (y2 - y1);
            float density = strokePixels / (float) area;
            // Instead of guessing from brightness, the box must look like text (glyphs in a
            // row) or like a framed panel. A random bright patch no longer passes this gate.
            float structure = structureScore(ink, w, h, x1, y1, x2, y2);
            if (density < 0.10f || structure < MIN_STRUCTURE) {
                continue;
            }
            // On a photo a real overlay is an isolated cluster: the ring around it is calmer
            // than the mark itself. A textured part of the scene has busy surroundings too.
            int marginX = Math.max(2, (x2 - x1) / 2);
            int marginY = Math.max(2, (y2 - y1) / 2);
            int rx1 = Math.max(0, x1 - marginX);
            int ry1 = Math.max(0, y1 - marginY);
            int rx2 = Math.min(w, x2 + marginX);
            int ry2 = Math.min(h, y2 + marginY);
            int ringEdges = 0;
            int ringTotal = 0;
            for (int y = ry1; y < ry2; y++) {
                for (int x = rx1; x < rx2; x++) {
                    if (x >= x1 && x < x2 && y >= y1 && y < y2) {
                        continue;
                    }
                    ringTotal++;
                    if (strongEdge[y * w + x]) {
                        ringEdges++;
                    }
                }
            }
            float ringDensity = ringTotal >= 12 ? ringEdges / (float) ringTotal : 0f;
            if (density < ringDensity * PHOTO_ISOLATION + 0.02f) {
                continue;
            }
            float cx = (x1 + x2) / 2f / w;
            float cy = (y1 + y2) / 2f / h;
            boolean nearEdge = cx < 0.30f || cx > 0.70f || cy < 0.25f || cy > 0.75f;
            float confidence = 0.34f
                    + 0.20f * Math.min(1f, density / 0.18f)
                    + 0.28f * structure
                    + 0.08f * Math.min(1f, (density - ringDensity) / 0.25f)
                    + (nearEdge ? 0.10f : 0f);
            WatermarkMark mark = new WatermarkMark(
                    x1 / (float) w, y1 / (float) h, x2 / (float) w, y2 / (float) h,
                    0L, 0L, WatermarkMark.KIND_STATIC, confidence);
            boolean duplicate = false;
            for (WatermarkMark other : found) {
                float iou = WatermarkMark.iou(mark.left, mark.top, mark.right, mark.bottom,
                        other.left, other.top, other.right, other.bottom);
                if (iou > 0.2f || containsCentre(other, mark) || containsCentre(mark, other)) {
                    duplicate = true;
                    break;
                }
            }
            if (!duplicate) {
                found.add(mark);
            }
        }
        found.sort(new Comparator<WatermarkMark>() {
            @Override
            public int compare(WatermarkMark a, WatermarkMark b) {
                return Float.compare(b.confidence, a.confidence);
            }
        });
        for (WatermarkMark mark : found) {
            if (result.size() >= MAX_STATIC) {
                break;
            }
            result.add(mark);
        }
        return result;
    }

    private static boolean containsCentre(WatermarkMark outer, WatermarkMark inner) {
        float cx = (inner.left + inner.right) / 2f;
        float cy = (inner.top + inner.bottom) / 2f;
        return cx >= outer.left && cx <= outer.right && cy >= outer.top && cy <= outer.bottom;
    }

    // ---------------------------------------------------------------------------------------------
    // Static overlays (any place in the frame, exact per-frame visibility)
    // ---------------------------------------------------------------------------------------------

    private static List<WatermarkMark> detectStatic(List<int[]> frames, boolean[][] edges,
                                                    int w, int h, int n, long[] timesMs,
                                                    long durationMs) {
        List<WatermarkMark> marks = new ArrayList<>();
        double motion = averageMotion(frames, w * h);
        if (motion < MIN_MOTION) {
            // A still clip (a screen recording, a locked camera) has no motion to compare.
            // Crisp text that stays the same through the clip is the one reliable overlay clue.
            return detectStillText(frames, w, h, n, timesMs, durationMs);
        }
        int[] edgeCount = new int[w * h];
        for (int i = 0; i < n; i++) {
            boolean[] map = edges[i];
            for (int p = 0; p < map.length; p++) {
                if (map[p]) {
                    edgeCount[p]++;
                }
            }
        }
        int minCount = Math.max(2, (int) Math.ceil(n * STATIC_PERSIST_RATIO));
        boolean[] persistent = new boolean[w * h];
        for (int p = 0; p < persistent.length; p++) {
            persistent[p] = edgeCount[p] >= minCount;
        }
        // A logo can stay in place only during a part of the clip (a corner badge in one scene,
        // an intro logo). Look for edges that stay in place through a short window of frames, so
        // such marks are found too, not only marks present through the whole clip.
        int window = Math.min(n, Math.max(4, (int) Math.ceil(n / 4.0)));
        // The edge must stay on the same pixels in every frame of the window. A moving mark
        // sweeps past a pixel and does not stay in all frames, so it is not taken for a logo.
        int windowNeed = window;
        int[] win = new int[w * h];
        for (int i = 0; i < window; i++) {
            boolean[] map = edges[i];
            for (int p = 0; p < map.length; p++) {
                if (map[p]) {
                    win[p]++;
                }
            }
        }
        for (int start = 0; ; start++) {
            for (int p = 0; p < win.length; p++) {
                if (win[p] >= windowNeed) {
                    persistent[p] = true;
                }
            }
            if (start >= n - window) {
                break;
            }
            boolean[] out = edges[start];
            boolean[] in = edges[start + window];
            for (int p = 0; p < out.length; p++) {
                if (out[p]) {
                    win[p]--;
                }
                if (in[p]) {
                    win[p]++;
                }
            }
        }

        int cell = Math.max(4, Math.min(w, h) / 16);
        int gw = (w + cell - 1) / cell;
        int gh = (h + cell - 1) / cell;
        boolean[] active = new boolean[gw * gh];
        int activeCount = 0;
        for (int cy = 0; cy < gh; cy++) {
            for (int cx = 0; cx < gw; cx++) {
                int count = 0;
                int total = 0;
                for (int y = cy * cell; y < Math.min(h, (cy + 1) * cell); y++) {
                    for (int x = cx * cell; x < Math.min(w, (cx + 1) * cell); x++) {
                        total++;
                        if (persistent[y * w + x]) {
                            count++;
                        }
                    }
                }
                if (count >= 3 && count >= 0.10 * total) {
                    active[cy * gw + cx] = true;
                    activeCount++;
                }
            }
        }
        // A still scene floods the whole frame with persistent edges; nothing reliable to say.
        if (activeCount == 0 || activeCount > 0.45 * gw * gh) {
            return marks;
        }

        boolean[] visited = new boolean[gw * gh];
        int[] queue = new int[gw * gh];
        for (int start = 0; start < active.length; start++) {
            if (!active[start] || visited[start]) {
                continue;
            }
            int head = 0;
            int tail = 0;
            queue[tail++] = start;
            visited[start] = true;
            int minCx = gw, maxCx = -1, minCy = gh, maxCy = -1;
            int cells = 0;
            while (head < tail) {
                int cur = queue[head++];
                cells++;
                int cx = cur % gw;
                int cy = cur / gw;
                minCx = Math.min(minCx, cx);
                maxCx = Math.max(maxCx, cx);
                minCy = Math.min(minCy, cy);
                maxCy = Math.max(maxCy, cy);
                int[][] next = {{cx + 1, cy}, {cx - 1, cy}, {cx, cy + 1}, {cx, cy - 1}};
                for (int[] nb : next) {
                    if (nb[0] < 0 || nb[0] >= gw || nb[1] < 0 || nb[1] >= gh) {
                        continue;
                    }
                    int idx = nb[1] * gw + nb[0];
                    if (active[idx] && !visited[idx]) {
                        visited[idx] = true;
                        queue[tail++] = idx;
                    }
                }
            }
            if (cells < 2) {
                continue;
            }
            int pad = Math.max(2, cell / 2);
            int x1 = Math.max(0, minCx * cell - pad);
            int y1 = Math.max(0, minCy * cell - pad);
            int x2 = Math.min(w, (maxCx + 1) * cell + pad);
            int y2 = Math.min(h, (maxCy + 1) * cell + pad);
            // Trim empty cell margins: keep only the tight bounds of the persistent edges.
            int tx1 = w, ty1 = h, tx2 = -1, ty2 = -1;
            for (int y = y1; y < y2; y++) {
                for (int x = x1; x < x2; x++) {
                    if (persistent[y * w + x]) {
                        tx1 = Math.min(tx1, x);
                        tx2 = Math.max(tx2, x);
                        ty1 = Math.min(ty1, y);
                        ty2 = Math.max(ty2, y);
                    }
                }
            }
            if (tx2 < tx1 || ty2 < ty1) {
                continue;
            }
            x1 = Math.max(0, tx1 - 1);
            y1 = Math.max(0, ty1 - 1);
            x2 = Math.min(w, tx2 + 2);
            y2 = Math.min(h, ty2 + 2);
            float wFrac = (x2 - x1) / (float) w;
            float hFrac = (y2 - y1) / (float) h;
            float areaFrac = wFrac * hFrac;
            if (wFrac > 0.80f || hFrac > 0.55f || wFrac < 0.03f || hFrac < 0.02f) {
                continue;
            }
            if (areaFrac < 0.0012f || areaFrac > 0.28f) {
                continue;
            }
            float aspect = (x2 - x1) / (float) Math.max(1, y2 - y1);
            if (aspect < 0.2f || aspect > 12f) {
                continue;
            }
            int persistPixels = 0;
            for (int y = y1; y < y2; y++) {
                for (int x = x1; x < x2; x++) {
                    if (persistent[y * w + x]) {
                        persistPixels++;
                    }
                }
            }
            int area = (x2 - x1) * (y2 - y1);
            float density = persistPixels / (float) area;
            if (density < 0.05f) {
                continue;
            }
            // The mark is only a candidate; its confidence does not depend on the position.
            float baseConfidence = 0.46f
                    + 0.40f * Math.min(1f, density / 0.16f)
                    + 0.08f * (float) Math.min(1.0, motion / 15.0);

            int[] template = new int[persistPixels];
            int t = 0;
            for (int y = y1; y < y2; y++) {
                for (int x = x1; x < x2; x++) {
                    int p = y * w + x;
                    if (persistent[p]) {
                        template[t++] = p;
                    }
                }
            }
            boolean[] visible = new boolean[n];
            int minMatch = Math.max(2, (int) Math.ceil(template.length * 0.35));
            for (int i = 0; i < n; i++) {
                boolean[] map = edges[i];
                int match = 0;
                for (int p : template) {
                    if (map[p]) {
                        match++;
                    }
                }
                visible[i] = match >= minMatch;
            }
            // One missing frame in the middle of a run is a sampling miss, not a real gap.
            for (int i = 1; i < n - 1; i++) {
                if (!visible[i] && visible[i - 1] && visible[i + 1]) {
                    visible[i] = true;
                }
            }
            int minRun = Math.max(2, (int) Math.ceil(n * 0.08));
            int i = 0;
            while (i < n) {
                if (!visible[i]) {
                    i++;
                    continue;
                }
                int j = i;
                while (j + 1 < n && visible[j + 1]) {
                    j++;
                }
                int runFrames = j - i + 1;
                if (runFrames >= minRun) {
                    // The box must hold the same picture during the run while the scene around
                    // it changes. A busy scene detail fails this check even if its edges repeat.
                    float stability = verifyRun(frames, w, h, x1, y1, x2, y2, i, j);
                    if (stability >= 0f) {
                        boolean full = i == 0 && j == n - 1;
                        long startMs = full ? 0L : boundaryStart(timesMs, i);
                        long endMs = full ? durationMs : boundaryEnd(timesMs, j, n, durationMs);
                        int kind = full ? WatermarkMark.KIND_STATIC : WatermarkMark.KIND_APPEARING;
                        float confidence = baseConfidence + 0.08f * stability;
                        WatermarkMark mark = new WatermarkMark(
                                x1 / (float) w, y1 / (float) h, x2 / (float) w, y2 / (float) h,
                                startMs, endMs, kind, confidence);
                        if (!isDuplicate(marks, mark)) {
                            marks.add(mark);
                        }
                    }
                }
                i = j + 1;
            }
        }
        return marks;
    }

    // ---------------------------------------------------------------------------------------------
    // Appearing overlays (links, stickers, pop-up badges, captions)
    // ---------------------------------------------------------------------------------------------

    private static List<WatermarkMark> detectAppearing(List<int[]> frames, int w, int h, int n,
                                                       long[] timesMs, long durationMs,
                                                       List<WatermarkMark> statics) {
        List<WatermarkMark> marks = new ArrayList<>();
        int cell = Math.max(3, Math.min(w, h) / 20);
        int gw = (w + cell - 1) / cell;
        int gh = (h + cell - 1) / cell;
        int minCellEdges = Math.max(2, cell / 2);
        List<List<Box>> perFrame = new ArrayList<>();

        for (int i = 0; i < n; i++) {
            int[] luma = frames.get(i);
            boolean[] strongEdge = edgeMap(luma, w, h, STRONG_EDGE_THRESHOLD);
            boolean[] ink = edgeMap(luma, w, h, INK_EDGE);
            boolean[] active = new boolean[gw * gh];
            for (int cy = 0; cy < gh; cy++) {
                for (int cx = 0; cx < gw; cx++) {
                    int count = 0;
                    int total = 0;
                    for (int y = cy * cell; y < Math.min(h, (cy + 1) * cell); y++) {
                        for (int x = cx * cell; x < Math.min(w, (cx + 1) * cell); x++) {
                            total++;
                            if (strongEdge[y * w + x]) {
                                count++;
                            }
                        }
                    }
                    if (count >= minCellEdges && count >= 0.11 * total) {
                        active[cy * gw + cx] = true;
                    }
                }
            }
            boolean[] visited = new boolean[gw * gh];
            int[] queue = new int[gw * gh];
            List<Box> boxes = new ArrayList<>();
            for (int start = 0; start < active.length; start++) {
                if (!active[start] || visited[start]) {
                    continue;
                }
                int head = 0;
                int tail = 0;
                queue[tail++] = start;
                visited[start] = true;
                int minCx = gw, maxCx = -1, minCy = gh, maxCy = -1, cells = 0;
                while (head < tail) {
                    int cur = queue[head++];
                    cells++;
                    int cx = cur % gw;
                    int cy = cur / gw;
                    minCx = Math.min(minCx, cx);
                    maxCx = Math.max(maxCx, cx);
                    minCy = Math.min(minCy, cy);
                    maxCy = Math.max(maxCy, cy);
                    int[][] next = {{cx + 1, cy}, {cx - 1, cy}, {cx, cy + 1}, {cx, cy - 1}};
                    for (int[] nb : next) {
                        if (nb[0] < 0 || nb[0] >= gw || nb[1] < 0 || nb[1] >= gh) {
                            continue;
                        }
                        int idx = nb[1] * gw + nb[0];
                        if (active[idx] && !visited[idx]) {
                            visited[idx] = true;
                            queue[tail++] = idx;
                        }
                    }
                }
                if (cells < 2) {
                    continue;
                }
                int pad = Math.max(1, cell / 2);
                int x1 = Math.max(0, minCx * cell - pad);
                int y1 = Math.max(0, minCy * cell - pad);
                int x2 = Math.min(w, (maxCx + 1) * cell + pad);
                int y2 = Math.min(h, (maxCy + 1) * cell + pad);
                // Trim empty cell margins: keep only the tight bounds of the strong edges.
                int tx1 = w, ty1 = h, tx2 = -1, ty2 = -1;
                for (int y = y1; y < y2; y++) {
                    for (int x = x1; x < x2; x++) {
                        if (strongEdge[y * w + x]) {
                            tx1 = Math.min(tx1, x);
                            tx2 = Math.max(tx2, x);
                            ty1 = Math.min(ty1, y);
                            ty2 = Math.max(ty2, y);
                        }
                    }
                }
                if (tx2 < tx1 || ty2 < ty1) {
                    continue;
                }
                x1 = Math.max(0, tx1 - 1);
                y1 = Math.max(0, ty1 - 1);
                x2 = Math.min(w, tx2 + 2);
                y2 = Math.min(h, ty2 + 2);
                float wFrac = (x2 - x1) / (float) w;
                float hFrac = (y2 - y1) / (float) h;
                float areaFrac = wFrac * hFrac;
                float aspect = (x2 - x1) / (float) Math.max(1, y2 - y1);
                // Cell rounding adds a halo around the real mark, so size limits are generous.
                if (wFrac < 0.04f || wFrac > 0.85f || hFrac < 0.025f || hFrac > 0.50f
                        || areaFrac < 0.0008f || areaFrac > 0.22f
                        || aspect < 0.25f || aspect > 9f) {
                    continue;
                }
                int strokePixels = 0;
                for (int y = y1; y < y2; y++) {
                    for (int x = x1; x < x2; x++) {
                        if (strongEdge[y * w + x]) {
                            strokePixels++;
                        }
                    }
                }
                int area = (x2 - x1) * (y2 - y1);
                float density = strokePixels / (float) area;
                // A real overlay reads as text or as a framed panel; random bright texture
                // of the scene does not. This gate cuts most false boxes.
                float structure = structureScore(ink, w, h, x1, y1, x2, y2);
                if (density < 0.05f || structure < MIN_STRUCTURE) {
                    continue;
                }
                Box box = new Box(i, x1 / (float) w, y1 / (float) h,
                        x2 / (float) w, y2 / (float) h);
                box.strokeDensity = density;
                box.confidence = 0.40f
                        + 0.32f * structure
                        + 0.20f * Math.min(1f, density / 0.15f);
                if (!overlapsStatic(box, statics, timesMs)) {
                    boxes.add(box);
                }
            }
            perFrame.add(boxes);
        }

        // Link boxes across neighbouring frames into tracks. A box may stay in place (a pop-up)
        // or move (a sliding logo, a moving caption), so a box also matches a track when its
        // centre is close to the last box and the size is similar. In both cases the picture
        // inside must stay the same: a scene detail that changes from frame to frame is not
        // linked, so it cannot become a mark.
        List<List<Box>> tracks = new ArrayList<>();
        List<Integer> trackLastFrame = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            for (Box box : perFrame.get(i)) {
                int best = -1;
                float bestScore = -1f;
                for (int t = 0; t < tracks.size(); t++) {
                    if (trackLastFrame.get(t) != i - 1) {
                        continue;
                    }
                    Box last = tracks.get(t).get(tracks.get(t).size() - 1);
                    float iou = WatermarkMark.iou(last.left, last.top, last.right, last.bottom,
                            box.left, box.top, box.right, box.bottom);
                    float score = -1f;
                    if (iou >= 0.45f) {
                        score = iou;
                    } else {
                        float dx = Math.abs((last.left + last.right) - (box.left + box.right)) / 2f;
                        float dy = Math.abs((last.top + last.bottom) - (box.top + box.bottom)) / 2f;
                        float lastSize = Math.max(last.right - last.left, last.bottom - last.top);
                        float boxSize = Math.max(box.right - box.left, box.bottom - box.top);
                        float maxSize = Math.max(lastSize, boxSize);
                        float minSize = Math.min(lastSize, boxSize);
                        if (maxSize > 0f && minSize / maxSize >= 0.5f) {
                            float normDist = Math.max(dx, dy) / maxSize;
                            if (normDist <= 0.9f) {
                                score = 0.45f + 0.10f * (1f - Math.min(1f, normDist));
                            }
                        }
                    }
                    if (score < 0f) {
                        continue;
                    }
                    float look = appearanceSimilarity(frames, last, box, w, h);
                    if (look < MIN_TRACK_NCC) {
                        continue;
                    }
                    score += 0.25f * look;
                    if (score > bestScore) {
                        bestScore = score;
                        best = t;
                    }
                }
                if (best >= 0) {
                    tracks.get(best).add(box);
                    trackLastFrame.set(best, i);
                } else {
                    List<Box> track = new ArrayList<>();
                    track.add(box);
                    tracks.add(track);
                    trackLastFrame.add(i);
                }
            }
        }

        int minHits = Math.max(2, (int) Math.ceil(n * 0.12));
        for (List<Box> track : tracks) {
            int hits = track.size();
            if (hits < minHits) {
                continue;
            }
            Box first = track.get(0);
            Box last = track.get(hits - 1);
            // A mark fixed in place through the whole clip is handled by the static pass.
            // A mark that moves is kept even when it is visible through the whole clip.
            float startIou = WatermarkMark.iou(first.left, first.top, first.right, first.bottom,
                    last.left, last.top, last.right, last.bottom);
            float firstSize = Math.max(first.right - first.left, first.bottom - first.top);
            float lastSize = Math.max(last.right - last.left, last.bottom - last.top);
            boolean moved = startIou < 0.6f || Math.abs(firstSize - lastSize) > 0.25f * firstSize;
            if (hits >= n && !moved) {
                continue;
            }
            float confidence = 0f;
            float l = 1f, t = 1f, r = 0f, b = 0f;
            for (Box box : track) {
                confidence += box.confidence;
                l = Math.min(l, box.left);
                t = Math.min(t, box.top);
                r = Math.max(r, box.right);
                b = Math.max(b, box.bottom);
            }
            confidence /= hits;
            if (confidence < 0.58f && hits < Math.max(3, n / 5)) {
                continue;
            }
            // The overlay must start or end against a sudden local change of the picture.
            // A detail that was always there in the scene does not pass this check.
            boolean abrupt = false;
            if (first.frame > 0) {
                abrupt = abruptChange(frames, w, h, first, first.frame - 1);
            }
            if (!abrupt && last.frame < n - 1) {
                abrupt = abruptChange(frames, w, h, last, last.frame + 1);
            }
            if (!abrupt && !(first.frame == 0 && last.frame == n - 1 && moved)) {
                continue;
            }
            long startMs = boundaryStart(timesMs, first.frame);
            long endMs = boundaryEnd(timesMs, last.frame, n, durationMs);
            // Widen the box slightly so the user sees the whole overlay, not just its core.
            float padX = Math.max(0.006f, (r - l) * 0.08f);
            float padY = Math.max(0.006f, (b - t) * 0.12f);
            WatermarkMark mark = new WatermarkMark(
                    l - padX, t - padY, r + padX, b + padY,
                    startMs, endMs, WatermarkMark.KIND_APPEARING, confidence);
            if (!isDuplicate(marks, mark)) {
                marks.add(mark);
            }
        }
        return marks;
    }

    // ---------------------------------------------------------------------------------------------
    // Verification helpers
    // ---------------------------------------------------------------------------------------------

    /**
     * Checks that the patch keeps its look during the run while the scene around it moves.
     *
     * @return a 0..1 stability bonus, or a negative value when the run is rejected
     */
    private static float verifyRun(List<int[]> frames, int w, int h,
                                   int x1, int y1, int x2, int y2,
                                   int firstFrame, int lastFrame) {
        int mx = Math.max(2, (x2 - x1) / 3);
        int my = Math.max(2, (y2 - y1) / 3);
        int ex1 = Math.max(0, x1 - mx);
        int ey1 = Math.max(0, y1 - my);
        int ex2 = Math.min(w, x2 + mx);
        int ey2 = Math.min(h, y2 + my);
        // Cell rounding adds a few pixels of background around the real mark. Skip that padding
        // when comparing the mark itself, so a soft or translucent mark still matches well.
        int inset = Math.max(0, Math.min(2, (Math.min(x2 - x1, y2 - y1) - 3) / 2));
        int ix1 = x1 + inset;
        int iy1 = y1 + inset;
        int ix2 = x2 - inset;
        int iy2 = y2 - inset;
        double innerSum = 0;
        double outerSum = 0;
        double motionSum = 0;
        int pairs = 0;
        for (int f = firstFrame; f < lastFrame; f++) {
            int[] a = frames.get(f);
            int[] b = frames.get(f + 1);
            innerSum += patchNcc(a, b, w, ix1, iy1, ix2, iy2);
            outerSum += ringNcc(a, b, w, x1, y1, x2, y2, ex1, ey1, ex2, ey2);
            motionSum += ringMeanAbsDiff(a, b, w, x1, y1, x2, y2, ex1, ey1, ex2, ey2);
            pairs++;
        }
        if (pairs == 0) {
            return -1f;
        }
        float inner = (float) (innerSum / pairs);
        float outer = (float) (outerSum / pairs);
        float localMotion = (float) (motionSum / pairs);
        if (localMotion < MIN_LOCAL_MOTION) {
            return -1f;
        }
        if (inner < MIN_PATCH_NCC) {
            return -1f;
        }
        float contrast = inner - outer;
        if (contrast < MIN_STABILITY_CONTRAST) {
            return -1f;
        }
        return Math.min(1f, contrast / 0.35f);
    }

    /**
     * True when the box content changed sharply against its surroundings between the box frame
     * and {@code otherFrame}: the picture at that place jumped, while the ring around it did not.
     */
    private static boolean abruptChange(List<int[]> frames, int w, int h,
                                        Box box, int otherFrame) {
        int[] cur = frames.get(box.frame);
        int[] prev = frames.get(otherFrame);
        int x1 = Math.round(box.left * w);
        int y1 = Math.round(box.top * h);
        int x2 = Math.round(box.right * w);
        int y2 = Math.round(box.bottom * h);
        if (x2 - x1 < 3 || y2 - y1 < 3) {
            return false;
        }
        int mx = Math.max(2, (x2 - x1) / 2);
        int my = Math.max(2, (y2 - y1) / 2);
        int ex1 = Math.max(0, x1 - mx);
        int ey1 = Math.max(0, y1 - my);
        int ex2 = Math.min(w, x2 + mx);
        int ey2 = Math.min(h, y2 + my);
        float inside = meanAbsDiff(cur, prev, w, x1, y1, x2, y2);
        float outer = meanAbsDiff(cur, prev, w, ex1, ey1, ex2, ey2);
        int insideArea = (x2 - x1) * (y2 - y1);
        int outerArea = (ex2 - ex1) * (ey2 - ey1);
        int ringArea = Math.max(1, outerArea - insideArea);
        float ring = Math.max(0f, (outer * outerArea - inside * insideArea) / ringArea);
        return inside >= 5f && inside >= ring * 1.30f;
    }

    /** Normalized cross-correlation of the two patches (same rectangle) in two frames. */
    private static float patchNcc(int[] a, int[] b, int w, int x1, int y1, int x2, int y2) {
        return patchNcc(a, b, w, x1, y1, x2, y2, x1, y1);
    }

    private static float patchNcc(int[] a, int[] b, int w,
                                  int ax1, int ay1, int ax2, int ay2, int bx1, int by1) {
        int cw = ax2 - ax1;
        int ch = ay2 - ay1;
        if (cw < 3 || ch < 3) {
            return 0f;
        }
        double sa = 0;
        double sb = 0;
        double saa = 0;
        double sbb = 0;
        double sab = 0;
        int count = cw * ch;
        for (int dy = 0; dy < ch; dy++) {
            int ra = (ay1 + dy) * w + ax1;
            int rb = (by1 + dy) * w + bx1;
            for (int dx = 0; dx < cw; dx++) {
                double va = a[ra + dx];
                double vb = b[rb + dx];
                sa += va;
                sb += vb;
                saa += va * va;
                sbb += vb * vb;
                sab += va * vb;
            }
        }
        double ma = sa / count;
        double mb = sb / count;
        double varA = saa / count - ma * ma;
        double varB = sbb / count - mb * mb;
        if (varA < 9.0 || varB < 9.0) {
            return Math.abs(ma - mb) < 6.0 ? 0.9f : 0f;
        }
        double cov = sab / count - ma * mb;
        return (float) (cov / Math.sqrt(varA * varB));
    }

    /**
     * How close the picture of two tracked boxes is (the same mark should look the same). The box
     * bounds are rounded to a coarser grid, so a small shift of a couple of pixels is allowed when
     * the two pictures are aligned.
     */
    private static float appearanceSimilarity(List<int[]> frames, Box a, Box b, int w, int h) {
        int ax1 = Math.round(a.left * w);
        int ay1 = Math.round(a.top * h);
        int ax2 = Math.round(a.right * w);
        int ay2 = Math.round(a.bottom * h);
        int bx1 = Math.round(b.left * w);
        int by1 = Math.round(b.top * h);
        int bx2 = Math.round(b.right * w);
        int by2 = Math.round(b.bottom * h);
        int aw = ax2 - ax1;
        int ah = ay2 - ay1;
        int bw = bx2 - bx1;
        int bh = by2 - by1;
        int shift = 2;
        int coreW = Math.min(aw, bw) - 2 * shift;
        int coreH = Math.min(ah, bh) - 2 * shift;
        if (coreW < 4 || coreH < 4) {
            return 0f;
        }
        int[] fa = frames.get(a.frame);
        int[] fb = frames.get(b.frame);
        int acx1 = (ax1 + ax2) / 2 - coreW / 2;
        int acy1 = (ay1 + ay2) / 2 - coreH / 2;
        int bcx = (bx1 + bx2) / 2;
        int bcy = (by1 + by2) / 2;
        if (acx1 < 0 || acy1 < 0 || acx1 + coreW > w || acy1 + coreH > h) {
            return 0f;
        }
        float best = -1f;
        for (int dy = -shift; dy <= shift; dy++) {
            for (int dx = -shift; dx <= shift; dx++) {
                int bx = bcx - coreW / 2 + dx;
                int by = bcy - coreH / 2 + dy;
                if (bx < 0 || by < 0 || bx + coreW > w || by + coreH > h) {
                    continue;
                }
                float v = patchNcc(fa, fb, w, acx1, acy1, acx1 + coreW, acy1 + coreH, bx, by);
                if (v > best) {
                    best = v;
                }
            }
        }
        return Math.max(0f, best);
    }

    /** Normalized cross-correlation of the ring around a rectangle (the rectangle is skipped). */
    private static float ringNcc(int[] a, int[] b, int w,
                                 int x1, int y1, int x2, int y2,
                                 int ex1, int ey1, int ex2, int ey2) {
        double sa = 0;
        double sb = 0;
        double saa = 0;
        double sbb = 0;
        double sab = 0;
        int count = 0;
        for (int y = ey1; y < ey2; y++) {
            boolean innerRow = y >= y1 && y < y2;
            int row = y * w;
            for (int x = ex1; x < ex2; x++) {
                if (innerRow && x >= x1 && x < x2) {
                    continue;
                }
                double va = a[row + x];
                double vb = b[row + x];
                sa += va;
                sb += vb;
                saa += va * va;
                sbb += vb * vb;
                sab += va * vb;
                count++;
            }
        }
        if (count < 12) {
            return 0f;
        }
        double ma = sa / count;
        double mb = sb / count;
        double varA = saa / count - ma * ma;
        double varB = sbb / count - mb * mb;
        if (varA < 9.0 || varB < 9.0) {
            return Math.abs(ma - mb) < 4.0 ? 0.4f : 0f;
        }
        double cov = sab / count - ma * mb;
        return (float) (cov / Math.sqrt(varA * varB));
    }

    /** Mean absolute difference on the ring around a rectangle (the rectangle is skipped). */
    private static float ringMeanAbsDiff(int[] a, int[] b, int w,
                                         int x1, int y1, int x2, int y2,
                                         int ex1, int ey1, int ex2, int ey2) {
        long sum = 0;
        int count = 0;
        for (int y = ey1; y < ey2; y++) {
            boolean innerRow = y >= y1 && y < y2;
            int row = y * w;
            for (int x = ex1; x < ex2; x++) {
                if (innerRow && x >= x1 && x < x2) {
                    continue;
                }
                sum += Math.abs(a[row + x] - b[row + x]);
                count++;
            }
        }
        return count < 12 ? 0f : sum / (float) count;
    }

    private static float meanAbsDiff(int[] a, int[] b, int w,
                                     int x1, int y1, int x2, int y2) {
        if (x2 <= x1 || y2 <= y1) {
            return 0f;
        }
        long sum = 0;
        int count = 0;
        for (int y = y1; y < y2; y++) {
            int row = y * w;
            for (int x = x1; x < x2; x++) {
                sum += Math.abs(a[row + x] - b[row + x]);
                count++;
            }
        }
        return count == 0 ? 0f : sum / (float) count;
    }

    // ---------------------------------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------------------------------

    private static float inkDensity(boolean[] ink, int w,
                                    int x1, int y1, int x2, int y2) {
        int count = 0;
        int total = 0;
        for (int y = y1; y < y2; y++) {
            int row = y * w;
            for (int x = x1; x < x2; x++) {
                total++;
                if (ink[row + x]) {
                    count++;
                }
            }
        }
        return total == 0 ? 0f : count / (float) total;
    }

    /** Ink density of the ring around a rectangle (the rectangle itself is skipped). */
    private static float ringInkDensity(boolean[] ink, int w,
                                        int x1, int y1, int x2, int y2,
                                        int ex1, int ey1, int ex2, int ey2) {
        int count = 0;
        int total = 0;
        for (int y = ey1; y < ey2; y++) {
            boolean innerRow = y >= y1 && y < y2;
            int row = y * w;
            for (int x = ex1; x < ex2; x++) {
                if (innerRow && x >= x1 && x < x2) {
                    continue;
                }
                total++;
                if (ink[row + x]) {
                    count++;
                }
            }
        }
        return total < 12 ? 0f : count / (float) total;
    }

    /** One blob of ink: a glyph candidate or a piece of a drawing. */
    private static final class Glyph {
        final int left;
        final int top;
        final int right;
        final int bottom;
        final int area;

        Glyph(int left, int top, int right, int bottom, int area) {
            this.left = left;
            this.top = top;
            this.right = right;
            this.bottom = bottom;
            this.area = area;
        }

        int height() {
            return bottom - top + 1;
        }

        int width() {
            return right - left + 1;
        }
    }

    /** Connected blobs of ink inside a rectangle. */
    private static List<Glyph> inkComponents(boolean[] ink, int w,
                                             int x1, int y1, int x2, int y2) {
        List<Glyph> out = new ArrayList<>();
        int rw = x2 - x1;
        int rh = y2 - y1;
        if (rw < 3 || rh < 3) {
            return out;
        }
        boolean[] seen = new boolean[rw * rh];
        int[] stack = new int[rw * rh];
        for (int sy = 0; sy < rh; sy++) {
            for (int sx = 0; sx < rw; sx++) {
                int start = sy * rw + sx;
                if (seen[start]) {
                    continue;
                }
                seen[start] = true;
                if (!ink[(y1 + sy) * w + x1 + sx]) {
                    continue;
                }
                int head = 0;
                int tail = 0;
                stack[tail++] = start;
                int minX = x1 + sx;
                int maxX = minX;
                int minY = y1 + sy;
                int maxY = minY;
                int area = 0;
                while (head < tail) {
                    int cur = stack[head++];
                    int cy = cur / rw;
                    int cx = cur % rw;
                    area++;
                    int ax = x1 + cx;
                    int ay = y1 + cy;
                    minX = Math.min(minX, ax);
                    maxX = Math.max(maxX, ax);
                    minY = Math.min(minY, ay);
                    maxY = Math.max(maxY, ay);
                    if (cx + 1 < rw) {
                        int next = cur + 1;
                        if (!seen[next]) {
                            seen[next] = true;
                            if (ink[ay * w + ax + 1]) {
                                stack[tail++] = next;
                            }
                        }
                    }
                    if (cx > 0) {
                        int next = cur - 1;
                        if (!seen[next]) {
                            seen[next] = true;
                            if (ink[ay * w + ax - 1]) {
                                stack[tail++] = next;
                            }
                        }
                    }
                    if (cy + 1 < rh) {
                        int next = cur + rw;
                        if (!seen[next]) {
                            seen[next] = true;
                            if (ink[(ay + 1) * w + ax]) {
                                stack[tail++] = next;
                            }
                        }
                    }
                    if (cy > 0) {
                        int next = cur - rw;
                        if (!seen[next]) {
                            seen[next] = true;
                            if (ink[(ay - 1) * w + ax]) {
                                stack[tail++] = next;
                            }
                        }
                    }
                }
                if (area >= 3) {
                    out.add(new Glyph(minX, minY, maxX, maxY, area));
                }
            }
        }
        return out;
    }

    /**
     * How much the box looks like a line of text: several letter-sized blobs, of similar height,
     * on one baseline, thin strokes, spread across the box. 0 when it does not look like text.
     */
    private static float textLikeScore(boolean[] ink, int w, int h,
                                       int x1, int y1, int x2, int y2) {
        int bw = x2 - x1;
        int bh = y2 - y1;
        if (bw < 6 || bh < 5) {
            return 0f;
        }
        List<Glyph> components = inkComponents(ink, w, x1, y1, x2, y2);
        List<Glyph> glyphs = new ArrayList<>();
        for (Glyph g : components) {
            int gw = g.width();
            int gh = g.height();
            if (gh < 3 || gh > bh || gw > bw) {
                continue;
            }
            // The outline of the whole box is not a letter; neither is a large drawing.
            if (gw >= 0.9f * bw && gh >= 0.55f * bh) {
                continue;
            }
            if (gw > gh * 2.6f) {
                continue;
            }
            float fill = g.area / (float) (gw * gh);
            // A one-pixel stroke fills its box completely; a solid block of a few pixels is a
            // stroke too, but a wider solid block is a drawing, not a letter.
            if (fill < 0.06f || (fill > 0.86f && gw > 2)) {
                continue;
            }
            glyphs.add(g);
        }
        int count = glyphs.size();
        if (count < 3) {
            return 0f;
        }
        int[] heights = new int[count];
        int[] bottoms = new int[count];
        float fillSum = 0f;
        int minLeft = w;
        int maxRight = 0;
        for (int i = 0; i < count; i++) {
            Glyph g = glyphs.get(i);
            heights[i] = g.height();
            bottoms[i] = g.bottom;
            fillSum += g.area / (float) (g.width() * g.height());
            minLeft = Math.min(minLeft, g.left);
            maxRight = Math.max(maxRight, g.right);
        }
        java.util.Arrays.sort(heights);
        java.util.Arrays.sort(bottoms);
        int medianHeight = heights[count / 2];
        int medianBottom = bottoms[count / 2];
        int sameHeight = 0;
        int sameBaseline = 0;
        int band = Math.max(1, Math.round(medianHeight * 0.35f));
        for (int i = 0; i < count; i++) {
            if (Math.abs(heights[i] - medianHeight) <= band) {
                sameHeight++;
            }
            if (Math.abs(bottoms[i] - medianBottom) <= band) {
                sameBaseline++;
            }
        }
        float heightConsistency = sameHeight / (float) count;
        float baselineConsistency = sameBaseline / (float) count;
        float meanFill = fillSum / count;
        float fillScore = 1f - Math.min(1f, Math.abs(meanFill - 0.32f) / 0.35f);
        float span = (maxRight - minLeft + 1) / (float) bw;
        float spanScore = Math.max(0f, Math.min(1f, (span - 0.30f) / 0.40f));
        return 0.30f * Math.min(1f, count / 6f)
                + 0.28f * heightConsistency
                + 0.22f * baselineConsistency
                + 0.12f * fillScore
                + 0.08f * spanScore;
    }

    /** How much the border of the box looks like the edge of a panel or a sticker. */
    private static float frameScore(boolean[] ink, int w,
                                    int x1, int y1, int x2, int y2) {
        int bw = x2 - x1;
        int bh = y2 - y1;
        if (bw < 6 || bh < 5) {
            return 0f;
        }
        // At least 2 px: the box is trimmed and padded, so the real border sits just inside it.
        int band = Math.max(2, Math.min(3, Math.min(bw, bh) / 6));
        int edgy = 0;
        int total = 0;
        for (int y = y1; y < y2; y++) {
            boolean borderRow = y < y1 + band || y >= y2 - band;
            int row = y * w;
            for (int x = x1; x < x2; x++) {
                if (!borderRow && x >= x1 + band && x < x2 - band) {
                    continue;
                }
                total++;
                if (ink[row + x]) {
                    edgy++;
                }
            }
        }
        if (total < 8) {
            return 0f;
        }
        return Math.min(1f, (edgy / (float) total) / 0.45f);
    }

    /** Text structure or a framed panel: the shape of a real overlay, not just a bright patch. */
    private static float structureScore(boolean[] ink, int w, int h,
                                        int x1, int y1, int x2, int y2) {
        float text = textLikeScore(ink, w, h, x1, y1, x2, y2);
        float frame = frameScore(ink, w, x1, y1, x2, y2);
        return Math.max(text, frame * 0.85f);
    }

    /** One row of glyphs: a line of text, a caption or a watermark. */
    private static final class TextLine {
        int left;
        int top;
        int right;
        int bottom;
        int count;

        TextLine(Glyph glyph) {
            left = glyph.left;
            top = glyph.top;
            right = glyph.right;
            bottom = glyph.bottom;
            count = 1;
        }

        int height() {
            return bottom - top + 1;
        }

        void add(Glyph glyph) {
            left = Math.min(left, glyph.left);
            top = Math.min(top, glyph.top);
            right = Math.max(right, glyph.right);
            bottom = Math.max(bottom, glyph.bottom);
            count++;
        }
    }

    /**
     * Text pass for a clip that barely moves. Crisp glyphs that keep the same picture through the
     * whole clip and stand on a calm background are reported as static marks. Everything else is
     * ignored, so a still scene with texture does not produce boxes.
     */
    private static List<WatermarkMark> detectStillText(List<int[]> frames, int w, int h, int n,
                                                       long[] timesMs, long durationMs) {
        List<WatermarkMark> found = new ArrayList<>();
        int mid = n / 2;
        boolean[] ink = edgeMap(frames.get(mid), w, h, INK_EDGE);
        List<Glyph> components = inkComponents(ink, w, 0, 0, w, h);
        int maxHeight = Math.max(6, h / 3);
        List<Glyph> glyphs = new ArrayList<>();
        for (Glyph g : components) {
            int gh = g.height();
            int gw = g.width();
            if (gh < 3 || gh > maxHeight || gw > gh * 2.4f || gw < 1) {
                continue;
            }
            float fill = g.area / (float) (gw * gh);
            if (fill < 0.10f || (fill > 0.86f && gw > 2)) {
                continue;
            }
            glyphs.add(g);
        }
        if (glyphs.size() < 4) {
            return found;
        }
        glyphs.sort(new Comparator<Glyph>() {
            @Override
            public int compare(Glyph a, Glyph b) {
                return Integer.compare(a.left, b.left);
            }
        });
        List<TextLine> lines = new ArrayList<>();
        for (Glyph g : glyphs) {
            TextLine best = null;
            for (TextLine line : lines) {
                int overlap = Math.min(line.bottom, g.bottom) - Math.max(line.top, g.top);
                int limit = Math.round(0.5f * Math.min(line.height(), g.height()));
                if (overlap <= limit) {
                    continue;
                }
                int gap = g.left - line.right;
                if (gap > 3 * Math.max(line.height(), g.height())) {
                    continue;
                }
                if (best == null || line.right > best.right) {
                    best = line;
                }
            }
            if (best == null) {
                lines.add(new TextLine(g));
            } else {
                best.add(g);
            }
        }
        for (TextLine line : lines) {
            if (line.count < 4) {
                continue;
            }
            int x1 = Math.max(0, line.left - 2);
            int y1 = Math.max(0, line.top - 2);
            int x2 = Math.min(w, line.right + 3);
            int y2 = Math.min(h, line.bottom + 3);
            int bw = x2 - x1;
            int bh = y2 - y1;
            if (bw < 16 || bh < 5) {
                continue;
            }
            float widthFrac = bw / (float) w;
            float heightFrac = bh / (float) h;
            float aspect = bw / (float) bh;
            if (widthFrac > 0.75f || heightFrac > 0.35f || widthFrac < 0.05f) {
                continue;
            }
            if (aspect < 1.3f || aspect > 18f) {
                continue;
            }
            float inside = inkDensity(ink, w, x1, y1, x2, y2);
            int mx = Math.max(3, bw / 2);
            int my = Math.max(3, bh);
            int rx1 = Math.max(0, x1 - mx);
            int ry1 = Math.max(0, y1 - my);
            int rx2 = Math.min(w, x2 + mx);
            int ry2 = Math.min(h, y2 + my);
            float ring = ringInkDensity(ink, w, x1, y1, x2, y2, rx1, ry1, rx2, ry2);
            if (inside < 0.10f || inside < ring * TEXT_ISOLATION + 0.02f) {
                continue;
            }
            // The same glyphs must stay through the clip: a one-off sharp detail is not a mark.
            double sum = 0;
            int pairs = 0;
            int[] others = {0, n / 3, (2 * n) / 3, n - 1};
            for (int index : others) {
                if (index == mid) {
                    continue;
                }
                sum += patchNcc(frames.get(mid), frames.get(index), w, x1, y1, x2, y2);
                pairs++;
            }
            if (pairs == 0) {
                continue;
            }
            float stability = (float) (sum / pairs);
            if (stability < 0.70f) {
                continue;
            }
            float textScore = textLikeScore(ink, w, h, x1, y1, x2, y2);
            float confidence = 0.44f
                    + 0.24f * textScore
                    + 0.14f * Math.min(1f, inside / 0.25f);
            WatermarkMark mark = new WatermarkMark(
                    x1 / (float) w, y1 / (float) h, x2 / (float) w, y2 / (float) h,
                    0L, durationMs, WatermarkMark.KIND_STATIC, confidence);
            if (!isDuplicate(found, mark)) {
                found.add(mark);
            }
        }
        found.sort(new Comparator<WatermarkMark>() {
            @Override
            public int compare(WatermarkMark a, WatermarkMark b) {
                return Float.compare(b.confidence, a.confidence);
            }
        });
        if (found.size() <= MAX_STATIC) {
            return found;
        }
        return new ArrayList<>(found.subList(0, MAX_STATIC));
    }

    private static boolean[] edgeMap(int[] luma, int w, int h, int threshold) {
        boolean[] map = new boolean[w * h];
        for (int y = 1; y < h - 1; y++) {
            int row = y * w;
            for (int x = 1; x < w - 1; x++) {
                int idx = row + x;
                int gx = Math.abs(luma[idx + 1] - luma[idx - 1]);
                int gy = Math.abs(luma[idx + w] - luma[idx - w]);
                if (gx + gy >= threshold) {
                    map[idx] = true;
                }
            }
        }
        return map;
    }

    private static long boundaryStart(long[] timesMs, int firstFrame) {
        if (firstFrame <= 0) {
            return 0L;
        }
        return Math.max(0L, (timesMs[firstFrame - 1] + timesMs[firstFrame]) / 2L);
    }

    private static long boundaryEnd(long[] timesMs, int lastFrame, int n, long durationMs) {
        if (lastFrame >= n - 1) {
            return durationMs;
        }
        return Math.min(durationMs, (timesMs[lastFrame] + timesMs[lastFrame + 1]) / 2L);
    }

    private static double averageMotion(List<int[]> frames, int pixels) {
        double sum = 0;
        int pairs = 0;
        for (int i = 1; i < frames.size(); i++) {
            int[] a = frames.get(i - 1);
            int[] b = frames.get(i);
            long diff = 0;
            for (int p = 0; p < pixels; p++) {
                diff += Math.abs(a[p] - b[p]);
            }
            sum += diff / (double) pixels;
            pairs++;
        }
        return pairs == 0 ? 0 : sum / pairs;
    }

    private static boolean overlapsStatic(Box box, List<WatermarkMark> statics, long[] timesMs) {
        long boxTime = timesMs[box.frame];
        for (WatermarkMark mark : statics) {
            if (boxTime < mark.startMs || boxTime > mark.endMs) {
                continue;
            }
            float iou = WatermarkMark.iou(mark.left, mark.top, mark.right, mark.bottom,
                    box.left, box.top, box.right, box.bottom);
            if (iou > 0.25f) {
                return true;
            }
        }
        return false;
    }

    private static boolean isDuplicate(List<WatermarkMark> marks, WatermarkMark candidate) {
        for (WatermarkMark mark : marks) {
            float iou = WatermarkMark.iou(mark.left, mark.top, mark.right, mark.bottom,
                    candidate.left, candidate.top, candidate.right, candidate.bottom);
            if (iou > 0.35f) {
                boolean timeOverlap = candidate.startMs <= mark.endMs && candidate.endMs >= mark.startMs;
                if (timeOverlap) {
                    return true;
                }
            }
        }
        return false;
    }
}
