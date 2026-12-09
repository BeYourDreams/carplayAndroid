package com.car.cast.sender;

/**
 * Virtual display geometry for the car stream: 16:9 landscape (the shape of a head unit),
 * long side taken from the sender's "resolution" preset.
 */
public class VdGeometry {
    public final int w, h, dpi;

    public VdGeometry(int maxSide) {
        int longSide = clamp(maxSide, 480, 1280); // >1280 costs JPEG+bandwidth, the car gains nothing
        // Width multiple of 32 => RGBA rowStride == w*4, so an Image can be memcpy'd into a
        // reused Bitmap with no crop copy.
        w = longSide & ~31;
        h = even(Math.round(w * 9f / 16f));
        // Density follows resolution, so the app always lays out ~720dp wide: the presets change
        // pixel count, not UI scale (高德 stays readable at 480).
        dpi = Math.max(120, Math.round(160f * w / 720f));
    }

    private static int clamp(int v, int lo, int hi) { return v < lo ? lo : (v > hi ? hi : v); }
    private static int even(int v) { return (v & 1) == 0 ? v : v + 1; }

    // ponytail: check = javac sender/app/src/main/java/com/car/cast/sender/VdGeometry.java -d %TEMP% && java -ea -cp %TEMP% com.car.cast.sender.VdGeometry
    public static void main(String[] args) {
        int[][] cases = {
            {480, 480, 270, 120}, {720, 704, 396, 156}, {1080, 1056, 594, 235},
            {1920, 1280, 720, 284}, {0, 480, 270, 120},
        };
        for (int[] c : cases) {
            VdGeometry g = new VdGeometry(c[0]);
            assert g.w == c[1] : c[0] + " -> w=" + g.w;
            assert g.h == c[2] : c[0] + " -> h=" + g.h;
            assert g.dpi == c[3] : c[0] + " -> dpi=" + g.dpi;
            assert (g.w & 31) == 0 && g.h % 2 == 0 && g.w > g.h : c[0];
            int layoutDp = Math.round(g.w * 160f / g.dpi);
            assert layoutDp >= 600 && layoutDp <= 760 : c[0] + " -> " + layoutDp + "dp";
        }
        System.out.println("VdGeometry ok");
    }
}
