package com.aaa.daemon.core;

import java.awt.image.BufferedImage;
import java.io.File;
import java.io.IOException;
import javax.imageio.ImageIO;

final class TestSupport {
    private TestSupport() {}

    /** The repo root (android-app-automation), passed in by build.sh. */
    static File root() {
        return new File(System.getProperty("aaa.root", ".."));
    }

    /** The demo app folder, apps/demo. */
    static File demo() {
        return new File(root(), "apps/demo");
    }

    /**
     * A local app folder other than the demo, which is not in the repository. Tests that need its screenshots skip when it is absent.
     */
    static File localApp() {
        File[] dirs = new File(root(), "apps").listFiles();
        if (dirs != null) {
            java.util.Arrays.sort(dirs);
            for (File d : dirs) {
                if (d.isDirectory() && !d.getName().equals("demo") && new File(d, "config.json").isFile()) return d;
            }
        }
        return demo();
    }

    static RgbImage png(String path) throws IOException {
        File f = new File(path);
        if (!f.isAbsolute()) f = new File(path.startsWith("output/") ? localApp() : demo(), path);
        BufferedImage img = ImageIO.read(f);
        if (img == null) throw new IOException("Missing image " + f);
        int w = img.getWidth(), h = img.getHeight();
        return RgbImage.fromArgb(w, h, img.getRGB(0, 0, w, h, null, 0, w));
    }

    static final ZoneEngine.ImageLoader LOADER = TestSupport::png;
}
