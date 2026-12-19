package com.prostosok.kadr;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class CropMathTest {

    private static final float EPS = 1e-4f;

    @Test
    public void outputSizesHaveRequestedShortSideAndEvenDimensions() {
        int[] square = CropMath.outputSize(1f, 1080);
        assertEquals(1080, square[0]);
        assertEquals(1080, square[1]);

        int[] vertical = CropMath.outputSize(9f / 16f, 1080);
        assertEquals(1080, vertical[0]);
        assertEquals(1920, vertical[1]);

        int[] landscape = CropMath.outputSize(16f / 9f, 1080);
        assertEquals(1920, landscape[0]);
        assertEquals(1080, landscape[1]);

        int[] fourFive = CropMath.outputSize(4f / 5f, 1080);
        assertEquals(1080, fourFive[0]);
        assertEquals(1350, fourFive[1]);

        for (CropMath.Ratio ratio : CropMath.RATIOS) {
            for (int quality : CropMath.QUALITIES) {
                int[] size = CropMath.outputSize(ratio.value, quality);
                assertEquals(0, size[0] % 2);
                assertEquals(0, size[1] % 2);
                assertEquals(quality, Math.min(size[0], size[1]));
            }
        }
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
