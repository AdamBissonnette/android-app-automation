package com.aaa.daemon.core;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class ColorUtilTest {
    /** r, g, b, then h, s, v from cv2.cvtColor(..., COLOR_BGR2HSV) with OpenCV 4.10. */
    private static final int[][] CV2 = {
        {241, 160, 175, 174, 86, 241}, {229, 148, 198, 161, 90, 229}, {213, 57, 14, 6, 238, 213}, {76, 72, 223, 121, 173, 223},
        {233, 1, 127, 164, 254, 233}, {210, 33, 204, 151, 215, 210}, {30, 119, 209, 105, 218, 209}, {77, 87, 71, 49, 47, 87},
        {184, 65, 253, 139, 189, 253}, {113, 122, 129, 103, 32, 129}, {149, 141, 130, 17, 33, 149}, {254, 206, 202, 2, 52, 254},
        {253, 69, 68, 0, 186, 253}, {255, 0, 0, 0, 255, 255}, {0, 255, 0, 60, 255, 255}, {0, 0, 255, 120, 255, 255},
        {0, 0, 0, 0, 0, 0}, {255, 255, 255, 0, 0, 255}, {128, 128, 0, 30, 255, 128},
    };

    @Test public void hsvMatchesOpenCv() {
        for (int[] c : CV2) {
            assertArrayEquals("rgb " + c[0] + "," + c[1] + "," + c[2], new int[] {c[3], c[4], c[5]}, ColorUtil.hsvTriple((c[0] << 16) | (c[1] << 8) | c[2]));
        }
    }

    @Test public void hexParsing() {
        assertEquals(0xFD4544, ColorUtil.hex("#FD4544"));
        assertEquals(0xFD4544, ColorUtil.hex(" fd4544 "));
        assertEquals(-1, ColorUtil.hex("output/f/buttons/_3_f_bar.png"));
        assertEquals(-1, ColorUtil.hex("#FD454"));
    }

    @Test public void nearWrapsHue() {
        assertTrue(ColorUtil.near((175 << 16) | (200 << 8) | 200, new int[] {4, 210, 215}));
        assertFalse(ColorUtil.near((20 << 16) | (200 << 8) | 200, new int[] {4, 210, 215}));
        assertFalse(ColorUtil.near((4 << 16) | (100 << 8) | 200, new int[] {4, 210, 215}));
    }

    @Test public void rgbTolerance() {
        assertTrue(ColorUtil.within(0xF04040, 0xFD4544, 45 * 45));
        assertFalse(ColorUtil.within(0xFD4544 - 0x303000, 0xFD4544, 45 * 45));
    }
}
