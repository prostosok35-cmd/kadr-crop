package com.prostosok.kadr;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class CropMathTest {

    private static final float EPS = 1e-4f;

    @Test
    public void outputSizeExactHonorsBothSidesAndKeepsThemEven() {
        int[] square = CropMath.outputSizeExact(1080, 1080);
        assertEquals(1080, square[0]);
        assertEquals(1080, square[1]);

        int[] small = CropMath.outputSizeExact(480, 480);
        assertEquals(480, small[0]);
        assertEquals(480, small[1]);

        int[] tall = CropMath.outputSizeExact(480, 854);
        assertEquals(480, tall[0]);
        assertEquals(854, tall[1]);

        // Odd sizes are rounded down to even, encoder-friendly values.
        int[] odd = CropMath.outputSizeExact(481, 1081);
        assertEquals(480, odd[0]);
        assertEquals(1080, odd[1]);

        for (int w = 144; w <= 3840; w += 126) {
            for (int h = 144; h <= 3840; h += 254) {
                int[] size = CropMath.outputSizeExact(w, h);
                assertEquals(0, size[0] % 2);
                assertEquals(0, size[1] % 2);
                assertTrue(size[0] >= 2 && size[0] <= 3840);
                assertTrue(size[1] >= 2 && size[1] <= 3840);
            }
        }
    }

    @Test
    public void customSizeParsingAcceptsCommonForms() {
        int[] parsed = CropMath.parseCustomSize("480x480");
        assertEquals(480, parsed[0]);
        assertEquals(480, parsed[1]);

        int[] cross = CropMath.parseCustomSize("1080×1920");
        assertEquals(1080, cross[0]);
        assertEquals(1920, cross[1]);

        int[] spaced = CropMath.parseCustomSize("720 1280");
        assertEquals(720, spaced[0]);
        assertEquals(1280, spaced[1]);

        assertEquals(null, CropMath.parseCustomSize("480"));
        assertEquals(null, CropMath.parseCustomSize("axb"));
        assertEquals(null, CropMath.parseCustomSize("100x480"));
        assertEquals(null, CropMath.parseCustomSize("480x9999"));
        assertEquals(null, CropMath.parseCustomSize(""));
        assertEquals(null, CropMath.parseCustomSize(null));
    }

    @Test
    public void timeParsingSupportsSecondsMinutesAndHours() {
        assertEquals(0L, CropMath.parseTimeMs("0:00"));
        assertEquals(90_000L, CropMath.parseTimeMs("1:30"));
        assertEquals(1_500L, CropMath.parseTimeMs("1.5"));
        assertEquals(61_000L, CropMath.parseTimeMs("1:01"));
        assertEquals(3_725_000L, CropMath.parseTimeMs("1:02:05"));
        assertEquals(-1L, CropMath.parseTimeMs("abc"));
        assertEquals(-1L, CropMath.parseTimeMs(""));
        assertEquals(-1L, CropMath.parseTimeMs(null));
        assertEquals(-1L, CropMath.parseTimeMs("-5"));
    }

    @Test
    public void trimWindowClampsToDurationAndKeepsOrder() {
        long[] full = CropMath.trimWindow(-1L, -1L, 60_000L);
        assertEquals(0L, full[0]);
        assertEquals(60_000L, full[1]);

        long[] middle = CropMath.trimWindow(10_000L, 20_000L, 60_000L);
        assertEquals(10_000L, middle[0]);
        assertEquals(20_000L, middle[1]);

        // End past the video ends at the video end.
        long[] clamped = CropMath.trimWindow(50_000L, 120_000L, 60_000L);
        assertEquals(50_000L, clamped[0]);
        assertEquals(60_000L, clamped[1]);

        // Inverted range collapses to an empty window.
        long[] empty = CropMath.trimWindow(20_000L, 10_000L, 60_000L);
        assertEquals(20_000L, empty[0]);
        assertEquals(20_000L, empty[1]);

        // Start beyond the video sticks to the last millisecond.
        long[] late = CropMath.trimWindow(61_000L, -1L, 60_000L);
        assertEquals(59_999L, late[0]);
        assertEquals(60_000L, late[1]);
    }

    @Test
    public void squareCropFromLandscapeKeepsFullHeightAndCentersHorizontally() {
        // 1920x1080 source, 1:1 template, no zoom/pan: a centered 1080x1080 square.
        CropMath.CropRect crop = CropMath.cropRect(1920, 1080, 1f, 1f, 0f, 0f);
        assertEquals(-0.5625f, crop.left, EPS);
        assertEquals(0.5625f, crop.right, EPS);
        assertEquals(1f, crop.top, EPS);
        assertEquals(-1f, crop.bottom, EPS);
        assertEquals(1.125f, crop.widthNdc(), EPS);
    }

    @Test
    public void squareCropFromPortraitKeepsFullWidthAndCentersVertically() {
        // 1080x1920 source, 1:1 template, no zoom/pan: a centered 1080x1080 square.
        CropMath.CropRect crop = CropMath.cropRect(1080, 1920, 1f, 1f, 0f, 0f);
        assertEquals(-1f, crop.left, EPS);
        assertEquals(1f, crop.right, EPS);
        assertEquals(0.5625f, crop.top, EPS);
        assertEquals(-0.5625f, crop.bottom, EPS);
        assertEquals(1.125f, crop.heightNdc(), EPS);
    }

    @Test
    public void panMovesCropToEdgesWithoutLeavingSource() {
        CropMath.CropRect top = CropMath.cropRect(1080, 1920, 1f, 1f, 0f, -1f);
        CropMath.CropRect bottom = CropMath.cropRect(1080, 1920, 1f, 1f, 0f, 1f);
        assertEquals(1f, top.top, EPS);
        assertEquals(-0.125f, top.bottom, EPS);
        assertEquals(-1f, bottom.bottom, EPS);
        assertEquals(0.125f, bottom.top, EPS);
        assertTrue(top.bottom >= -1f && top.top <= 1f);
        assertTrue(bottom.bottom >= -1f && bottom.top <= 1f);
    }

    @Test
    public void zoomShrinksCropAroundSameNormalizedPosition() {
        CropMath.CropRect base = CropMath.cropRect(1080, 1920, 1f, 1f, 0f, 0f);
        CropMath.CropRect zoomed = CropMath.cropRect(1080, 1920, 1f, 2f, 0f, 0f);
        assertEquals(base.widthNdc() / 2f, zoomed.widthNdc(), EPS);
        assertEquals(base.heightNdc() / 2f, zoomed.heightNdc(), EPS);
        assertEquals((base.left + base.right) / 2f, (zoomed.left + zoomed.right) / 2f, EPS);
        assertEquals((base.top + base.bottom) / 2f, (zoomed.top + zoomed.bottom) / 2f, EPS);
    }

    @Test
    public void cropRectUsesTemplateRatioForArbitrarySizes() {
        // A 480x854 template against a 1080x1920 source: crop matches the template proportion.
        CropMath.CropRect crop = CropMath.cropRect(1080, 1920, 480f / 854f, 1f, 0f, 0f);
        float pixelWidth = crop.widthNdc() / 2f * 1080;
        float pixelHeight = crop.heightNdc() / 2f * 1920;
        assertEquals(480f / 854f, pixelWidth / pixelHeight, 0.002f);
    }

    @Test
    public void cropAspectRatioMatchesTemplateForAllPresetsAndSources() {
        int[][] sources = {{1920, 1080}, {1080, 1920}, {3840, 2160}, {2160, 3840}, {1000, 1000}};
        for (CropMath.Ratio ratio : CropMath.RATIOS) {
            for (int[] source : sources) {
                CropMath.CropRect crop = CropMath.cropRect(source[0], source[1], ratio.value, 1.7f, 0.4f, -0.6f);
                float pixelWidth = crop.widthNdc() / 2f * source[0];
                float pixelHeight = crop.heightNdc() / 2f * source[1];
                assertEquals(ratio.value, pixelWidth / pixelHeight, 0.002f);
                assertTrue(crop.left >= -1f - EPS && crop.right <= 1f + EPS);
                assertTrue(crop.bottom >= -1f - EPS && crop.top <= 1f + EPS);
                assertTrue(crop.widthNdc() > 0f && crop.heightNdc() > 0f);
            }
        }
    }

    @Test
    public void zoomAndPanAreClampedToSafeRange() {
        CropMath.CropRect clamped = CropMath.cropRect(1080, 1920, 9f / 16f, 99f, 5f, -5f);
        CropMath.CropRect direct = CropMath.cropRect(1080, 1920, 9f / 16f, 5f, 1f, -1f);
        assertEquals(direct.left, clamped.left, EPS);
        assertEquals(direct.right, clamped.right, EPS);
        assertEquals(direct.top, clamped.top, EPS);
        assertEquals(direct.bottom, clamped.bottom, EPS);
        assertTrue(clamped.bottom >= -1f - EPS && clamped.top <= 1f + EPS);
        assertTrue(clamped.left >= -1f - EPS && clamped.right <= 1f + EPS);
    }

    @Test
    public void sanitizedFileNamesAreSafeAndLimited() {
        assertEquals("video", BatchRenderer.sanitizeBase(""));
        assertEquals("Отпуск_2026", BatchRenderer.sanitizeBase("Отпуск 2026.mp4"));
        assertEquals("a_b_c", BatchRenderer.sanitizeBase("a/b:c.mp4"));
        String longName = BatchRenderer.sanitizeBase("abcdefghijklmnopqrstuvwxyz0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ.mp4");
        assertTrue(longName.length() <= 36);
        assertTrue(!longName.contains(" ") && !longName.contains("/"));
    }
}
