package com.aaa.daemon.core;

/** A screen picture. rgb is 0xRRGGBB. */
public interface Frame {
    int width();

    int height();

    int rgb(int x, int y);
}
