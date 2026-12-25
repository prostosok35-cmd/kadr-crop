package com.prostosok.kadr;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class UpdateCheckerTest {

    @Test
    public void comparesVersionTags() {
        assertTrue(UpdateChecker.compareVersions("1.6.0", "1.5.3") > 0);
        assertTrue(UpdateChecker.compareVersions("1.5.3", "1.6.0") < 0);
        assertEquals(0, UpdateChecker.compareVersions("1.6.0", "1.6.0"));
        assertTrue(UpdateChecker.compareVersions("1.10.0", "1.9.9") > 0);
        assertTrue(UpdateChecker.compareVersions("2.0", "1.9.9") > 0);
    }

    @Test
    public void readsDigitsFromReleaseTags() {
        int[] parts = UpdateChecker.versionParts("v1.6.2");
        assertEquals(1, parts[0]);
        assertEquals(6, parts[1]);
        assertEquals(2, parts[2]);
    }
}
