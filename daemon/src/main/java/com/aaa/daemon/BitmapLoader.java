package com.aaa.daemon;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import com.aaa.daemon.core.RgbImage;
import com.aaa.daemon.core.ZoneEngine;
import java.io.IOException;

/** PNG templates through BitmapFactory, unpremultiplied so RGB matches PIL's convert("RGB"). */
final class BitmapLoader implements ZoneEngine.ImageLoader {
    @Override public RgbImage load(String path) throws IOException {
        BitmapFactory.Options opts = new BitmapFactory.Options();
        opts.inPreferredConfig = Bitmap.Config.ARGB_8888;
        opts.inPremultiplied = false;
        Bitmap bmp = BitmapFactory.decodeFile(path, opts);
        if (bmp == null) throw new IOException("Missing image " + path);
        int w = bmp.getWidth(), h = bmp.getHeight();
        int[] argb = new int[w * h];
        bmp.getPixels(argb, 0, w, 0, 0, w, h);
        bmp.recycle();
        return RgbImage.fromArgb(w, h, argb);
    }
}
