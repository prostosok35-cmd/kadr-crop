package com.prostosok.kadr;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * Pure heuristic detector for overlay candidates (watermarks, logos, pop-up links, stickers).
 *
 * <p>It works on a handful of small grayscale frames, so it runs on any phone without network or
 * heavy models. It searches the whole frame, centre included. Two ideas do the work:
 *
 * <ul>
 *   <li><b>Static marks.</b> A logo sits on the same pixels while the scene moves. Edges that
 *       stay in place through most frames are clustered into rectangles anywhere in the frame.
 *       For every candidate its visibility is then checked frame by frame, so a mark that is
 *       hidden for a while is split into exact time ranges. If the clip itself is almost still,
 *       this pass is skipped: it cannot tell a logo from the scene.
 *   <li><b>Appearing marks.</b> Links, badges and captions have sharp edges. Each frame is
 *       searched for compact edge-dense boxes; boxes that repeat at the same spot in several
 *       frames, but not in all, are reported with their time range.
 * </ul>
 *
 * <p>The detector is deliberately conservative on confidence and never claims to be certain.
 * Every mark is only a candidate for the user to confirm or dismiss.
 */
public final class WatermarkDetector {

    private static final int EDGE_THRESHOLD = 70;
    private static final int STRONG_EDGE_THRESHOLD = 95;
    private static final int BRIGHT_STROKE = 190;
    private static final int DARK_STROKE = 58;
    private static final double STATIC_PERSIST_RATIO = 0.65;
    private static final double MIN_MOTION = 3.0;
    private static final int MAX_MARKS = 8;
    private static final int MAX_STATIC = 4;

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
        float brightFraction;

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
     * dark edges anywhere in the frame and gives a small bonus to the edges of the frame, where a
     * watermark usually sits. Every result is only a candidate.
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
            int brightPixels = 0;
            for (int y = y1; y < y2; y++) {
                for (int x = x1; x < x2; x++) {
                    int p = y * w + x;
                    if (luma[p] >= BRIGHT_STROKE || luma[p] <= DARK_STROKE) {
                        brightPixels++;
                    }
                    if (strongEdge[p]) {
                        strokePixels++;
                    }
                }
            }
            int area = (x2 - x1) * (y2 - y1);
            float density = strokePixels / (float) area;
            float brightFraction = brightPixels / (float) area;
            if (density < 0.06f || brightFraction < 0.08f) {
                continue;
            }
            float cx = (x1 + x2) / 2f / w;
            float cy = (y1 + y2) / 2f / h;
            boolean nearEdge = cx < 0.30f || cx > 0.70f || cy < 0.25f || cy > 0.75f;
            float confidence = 0.40f
                    + 0.22f * Math.min(1f, density / 0.18f)
                    + 0.22f * Math.min(1f, brightFraction / 0.30f)
                    + (nearEdge ? 0.12f : 0f);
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
            return marks;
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
            float confidence = 0.46f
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
                    boolean full = i == 0 && j == n - 1;
                    long startMs = full ? 0L : boundaryStart(timesMs, i);
                    long endMs = full ? durationMs : boundaryEnd(timesMs, j, n, durationMs);
                    int kind = full ? WatermarkMark.KIND_STATIC : WatermarkMark.KIND_APPEARING;
                    WatermarkMark mark = new WatermarkMark(
                            x1 / (float) w, y1 / (float) h, x2 / (float) w, y2 / (float) h,
                            startMs, endMs, kind, confidence);
                    if (!isDuplicate(marks, mark)) {
                        marks.add(mark);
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
                int brightPixels = 0;
                for (int y = y1; y < y2; y++) {
                    for (int x = x1; x < x2; x++) {
                        int p = y * w + x;
                        if (luma[p] >= BRIGHT_STROKE || luma[p] <= DARK_STROKE) {
                            brightPixels++;
                        }
                        if (strongEdge[p]) {
                            strokePixels++;
                        }
                    }
                }
                int area = (x2 - x1) * (y2 - y1);
                float density = strokePixels / (float) area;
                float brightFraction = brightPixels / (float) area;
                if (density < 0.05f) {
                    continue;
                }
                Box box = new Box(i, x1 / (float) w, y1 / (float) h,
                        x2 / (float) w, y2 / (float) h);
                box.strokeDensity = density;
                box.brightFraction = brightFraction;
                // Bright or dark strokes are typical for links and captions; they add confidence
                // but are not required, so dark-on-mid and mid-on-mid marks are found too.
                box.confidence = 0.45f
                        + 0.25f * Math.min(1f, brightFraction / 0.25f)
                        + 0.20f * Math.min(1f, density / 0.15f);
                if (!overlapsStatic(box, statics, timesMs)) {
                    boxes.add(box);
                }
            }
            perFrame.add(boxes);
        }

        // Link boxes across neighbouring frames into tracks. A box may stay in place (a pop-up)
        // or move (a sliding logo, a moving caption), so a box also matches a track when its
        // centre is close to the last box and the size is similar.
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
    // Helpers
    // ---------------------------------------------------------------------------------------------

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
