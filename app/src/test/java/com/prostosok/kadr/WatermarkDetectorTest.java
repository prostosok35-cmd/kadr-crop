package com.prostosok.kadr;

import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.List;
import org.junit.Test;

public class WatermarkDetectorTest {

    private static final int W = 96;
    private static final int H = 54;
    private static final int N = 12;

    private static void paintBox(int[] frame, int x1, int y1, int x2, int y2) {
        for (int y = y1; y < y2; y++) {
            for (int x = x1; x < x2; x++) {
                boolean border = x == x1 || x == x2 - 1 || y == y1 || y == y2 - 1;
                boolean stripe = ((x - x1) % 4) < 2;
                frame[y * W + x] = border || stripe ? 10 : 250;
            }
        }
    }

    /** Smooth moving background: enough motion and no bright/dark sharp edges of its own. */
    private static int[] background(int frameIndex) {
        int[] frame = new int[W * H];
        for (int y = 0; y < H; y++) {
            for (int x = 0; x < W; x++) {
                double v = 128 + 55 * Math.sin((x + frameIndex * 9) * 0.22 + y * 0.13)
                        + 20 * Math.cos((y - frameIndex * 5) * 0.3);
                frame[y * W + x] = (int) Math.max(20, Math.min(235, v));
            }
        }
        return frame;
    }

    private static long[] times() {
        long[] times = new long[N];
        for (int i = 0; i < N; i++) {
            times[i] = i * 1000L;
        }
        return times;
    }

    private static WatermarkMark findCentered(List<WatermarkMark> marks, float cx, float cy) {
        for (WatermarkMark mark : marks) {
            float mcx = (mark.left + mark.right) / 2f;
            float mcy = (mark.top + mark.bottom) / 2f;
            if (Math.abs(mcx - cx) < 0.08f && Math.abs(mcy - cy) < 0.10f) {
                return mark;
            }
        }
        return null;
    }

    private static List<int[]> frames() {
        List<int[]> list = new ArrayList<>();
        for (int i = 0; i < N; i++) {
            int[] frame = background(i);
            // Static logo in the top-right corner on every frame.
            paintBox(frame, 72, 4, 92, 13);
            // Pop-up link only on frames 4..7.
            if (i >= 4 && i <= 7) {
                paintBox(frame, 8, 24, 36, 31);
            }
            list.add(frame);
        }
        return list;
    }

    @Test
    public void findsStaticCornerLogoAndAppearingPopUp() {
        List<WatermarkMark> marks = WatermarkDetector.detect(frames(), W, H, times(), N * 1000L);
        WatermarkMark logo = findCentered(marks, 82f / W, 8.5f / H);
        WatermarkMark popUp = findCentered(marks, 22f / W, 27.5f / H);
        assertNotNull("static logo should be found", logo);
        assertTrue(logo.kind == WatermarkMark.KIND_STATIC);
        assertTrue(logo.right > 0.6f && logo.top < 0.4f);
        assertNotNull("appearing link should be found", popUp);
        assertTrue(popUp.kind == WatermarkMark.KIND_APPEARING);
        assertTrue(popUp.startMs <= 4500L && popUp.endMs >= 6500L);
        assertTrue(popUp.endMs - popUp.startMs < 8000L);
    }

    @Test
    public void findsLogoInTheMiddleOfTheFrame() {
        List<int[]> list = new ArrayList<>();
        for (int i = 0; i < N; i++) {
            int[] frame = background(i);
            // Logo in the exact centre of the frame, in every frame.
            paintBox(frame, 38, 20, 58, 30);
            list.add(frame);
        }
        List<WatermarkMark> marks = WatermarkDetector.detect(list, W, H, times(), N * 1000L);
        WatermarkMark logo = findCentered(marks, 48f / W, 25f / H);
        assertNotNull("centre logo should be found", logo);
        assertTrue(logo.kind == WatermarkMark.KIND_STATIC);
        assertTrue(logo.startMs == 0L && logo.endMs == N * 1000L);
    }

    @Test
    public void findsCentreMarkOnlyDuringItsFrames() {
        List<int[]> list = new ArrayList<>();
        for (int i = 0; i < N; i++) {
            int[] frame = background(i);
            // Centre pop-up visible only on frames 5..9.
            if (i >= 5 && i <= 9) {
                paintBox(frame, 34, 22, 62, 32);
            }
            list.add(frame);
        }
        List<WatermarkMark> marks = WatermarkDetector.detect(list, W, H, times(), N * 1000L);
        WatermarkMark mark = findCentered(marks, 48f / W, 27f / H);
        assertNotNull("centre pop-up should be found", mark);
        assertTrue(mark.kind == WatermarkMark.KIND_APPEARING);
        assertTrue("range should start near frame 5", mark.startMs <= 5200L);
        assertTrue("range should end near frame 9", mark.endMs >= 8800L);
        assertTrue("range should not cover the whole clip", mark.endMs - mark.startMs < 7000L);
    }

    @Test
    public void findsCornerLogoOnlyInPartOfClip() {
        List<int[]> list = new ArrayList<>();
        for (int i = 0; i < N; i++) {
            int[] frame = background(i);
            // Corner logo shows up only on the last four frames.
            if (i >= 8) {
                paintBox(frame, 72, 4, 92, 13);
            }
            list.add(frame);
        }
        List<WatermarkMark> marks = WatermarkDetector.detect(list, W, H, times(), N * 1000L);
        WatermarkMark logo = findCentered(marks, 82f / W, 8.5f / H);
        assertNotNull("logo shown only in part of the clip should be found", logo);
        assertTrue(logo.kind == WatermarkMark.KIND_APPEARING);
        assertTrue("range should start near frame 8", logo.startMs <= 8500L);
        assertTrue("range should reach the end", logo.endMs >= 10500L);
    }

    @Test
    public void findsMovingMark() {
        List<int[]> list = new ArrayList<>();
        for (int i = 0; i < N; i++) {
            int[] frame = background(i);
            // A small mark slides along the top of the frame on frames 2..9.
            if (i >= 2 && i <= 9) {
                int x1 = 4 + (i - 2) * 7;
                paintBox(frame, x1, 4, x1 + 16, 13);
            }
            list.add(frame);
        }
        List<WatermarkMark> marks = WatermarkDetector.detect(list, W, H, times(), N * 1000L);
        WatermarkMark moving = null;
        for (WatermarkMark mark : marks) {
            if (mark.top < 0.35f && mark.bottom > 0.03f
                    && mark.left < 0.15f && mark.right > 0.55f) {
                moving = mark;
                break;
            }
        }
        assertNotNull("moving mark should be found", moving);
        assertTrue("range should cover the moving mark",
                moving.startMs <= 3000L && moving.endMs >= 8500L);
    }

    /** Sharp patch at the same place whose pattern changes every frame (a busy scene detail). */
    private static void paintChangingBox(int[] frame, int x1, int y1, int x2, int y2,
                                         int frameIndex) {
        for (int y = y1; y < y2; y++) {
            for (int x = x1; x < x2; x++) {
                boolean border = x == x1 || x == x2 - 1 || y == y1 || y == y2 - 1;
                int hash = x * 374761393 + y * 668265263 + frameIndex * 1274126177;
                hash = (hash ^ (hash >>> 13)) * 1274126177;
                boolean stripe = ((hash >>> 16) & 1) == 0;
                frame[y * W + x] = border || stripe ? 10 : 250;
            }
        }
    }

    /** A busy still picture: same sharp pattern on every frame. */
    private static int[] busyStillScene() {
        int[] frame = new int[W * H];
        for (int y = 0; y < H; y++) {
            for (int x = 0; x < W; x++) {
                int bx = (x * 7 + y * 3) % 11;
                int by = (x * 5 + y * 13) % 9;
                boolean dark = bx < 4 || by < 2;
                frame[y * W + x] = dark ? 30 : 225;
            }
        }
        return frame;
    }

    @Test
    public void ignoresChangingSceneDetails() {
        List<int[]> list = new ArrayList<>();
        for (int i = 0; i < N; i++) {
            int[] frame = background(i);
            // Sharp patch at the same spot on frames 2..9, but its picture changes every frame.
            if (i >= 2 && i <= 9) {
                paintChangingBox(frame, 34, 22, 62, 32, i);
            }
            list.add(frame);
        }
        List<WatermarkMark> marks = WatermarkDetector.detect(list, W, H, times(), N * 1000L);
        assertTrue("changing scene texture must not be reported", marks.isEmpty());
    }

    @Test
    public void ignoresBusyStillScene() {
        int[] still = busyStillScene();
        List<int[]> list = new ArrayList<>();
        for (int i = 0; i < N; i++) {
            list.add(still.clone());
        }
        List<WatermarkMark> marks = WatermarkDetector.detect(list, W, H, times(), N * 1000L);
        assertTrue("still busy scene must not be reported", marks.isEmpty());
    }

    @Test
    public void findsSemiTransparentLogoOnMovingBackground() {
        List<int[]> list = new ArrayList<>();
        for (int i = 0; i < N; i++) {
            int[] frame = background(i);
            // Logo at 45% opacity: the scene shows faintly through it.
            for (int y = 4; y < 13; y++) {
                for (int x = 72; x < 92; x++) {
                    boolean border = x == 72 || x == 91 || y == 4 || y == 12;
                    boolean stripe = ((x - 72) % 4) < 2;
                    int src = border || stripe ? 10 : 250;
                    int p = y * W + x;
                    frame[p] = (int) Math.round(0.45 * src + 0.55 * frame[p]);
                }
            }
            list.add(frame);
        }
        List<WatermarkMark> marks = WatermarkDetector.detect(list, W, H, times(), N * 1000L);
        WatermarkMark logo = findCentered(marks, 82f / W, 8.5f / H);
        assertNotNull("semi-transparent logo should be found", logo);
        assertTrue(logo.kind == WatermarkMark.KIND_STATIC);
    }

    @Test
    public void findsMarksOnSinglePhoto() {
        int[] photo = background(0);
        // Corner logo and a centre caption line on one still picture.
        paintBox(photo, 72, 4, 92, 13);
        paintBox(photo, 30, 24, 66, 30);
        List<WatermarkMark> marks = WatermarkDetector.detectImage(photo, W, H);
        assertNotNull("corner logo on photo should be found",
                findCentered(marks, 82f / W, 8.5f / H));
        assertNotNull("centre caption on photo should be found",
                findCentered(marks, 48f / W, 27f / H));
    }

    @Test
    public void findsNothingOnPlainPhoto() {
        List<WatermarkMark> marks = WatermarkDetector.detectImage(background(0), W, H);
        assertTrue("plain smooth photo should have no marks", marks.isEmpty());
    }

    /** Draws one blocky letter stroke (an L-shape) so it reads as a glyph, not as a solid bar. */
    private static void paintGlyph(int[] frame, int x, int y, int height) {
        for (int i = 0; i < height; i++) {
            frame[(y + i) * W + x] = 18;
        }
        for (int i = 0; i < 2; i++) {
            frame[(y + height - 1) * W + x + i] = 18;
        }
    }

    /** A still clip with a small caption line near the bottom of the frame. */
    private static int[] stillSceneWithCaption() {
        int[] frame = background(0);
        for (int g = 0; g < 7; g++) {
            paintGlyph(frame, 10 + g * 5, 40, 6);
        }
        return frame;
    }

    @Test
    public void readsTextOverlayOnStillClip() {
        int[] still = stillSceneWithCaption();
        List<int[]> list = new ArrayList<>();
        for (int i = 0; i < N; i++) {
            list.add(still.clone());
        }
        List<WatermarkMark> marks = WatermarkDetector.detect(list, W, H, times(), N * 1000L);
        WatermarkMark caption = findCentered(marks, 0.27f, 43f / H);
        assertNotNull("text line on a still clip should be read as a mark", caption);
        assertTrue(caption.kind == WatermarkMark.KIND_STATIC);
        assertTrue("caption box should stay small", caption.width() < 0.6f);
    }

    @Test
    public void ignoresBrightAreaOnStillClip() {
        int[] still = background(0);
        // A plain bright rectangle: no glyphs, no panel content, just a bright patch.
        for (int y = 20; y < 32; y++) {
            for (int x = 30; x < 66; x++) {
                still[y * W + x] = 245;
            }
        }
        List<int[]> list = new ArrayList<>();
        for (int i = 0; i < N; i++) {
            list.add(still.clone());
        }
        List<WatermarkMark> marks = WatermarkDetector.detect(list, W, H, times(), N * 1000L);
        assertTrue("a bright patch without any structure must not be reported", marks.isEmpty());
    }

    @Test
    public void findsCropThatExcludesCornerMark() {
        WatermarkMark mark = new WatermarkMark(0.75f, 0.02f, 0.95f, 0.14f,
                0L, 10_000L, WatermarkMark.KIND_STATIC, 0.9f);
        List<WatermarkMark> marks = new ArrayList<>();
        marks.add(mark);
        float[] found = CropMath.findCropExcluding(1600, 900, 1f, marks, 0.02f);
        assertNotNull(found);
        CropMath.CropRect rect = CropMath.cropRect(1600, 900, 1f, found[0], found[1], found[2]);
        float ml = mark.left * 2f - 1f;
        float mt = 1f - 2f * mark.top;
        boolean separated = ml >= rect.right || mt <= rect.bottom;
        assertTrue("crop must stay clear of the mark", separated);
    }
}
