package dev.tactical.engine.minimap;

import java.awt.image.BufferedImage;

/**
 * Draws a map's minimap from its walkable floor: a north-up top view in an outline style (filled floor, a light line
 * along every wall, bomb sites tinted with their letter) on a translucent dark backdrop. Pure: the plugin samples the
 * world into a {@link Grid} and gets an image plus the numbers that map world positions onto it.
 */
public final class MinimapRenderer {

    /**
     * The sampled map: {@code width} x {@code depth} blocks starting at world ({@code originX}, {@code originZ});
     * {@code floor[z * width + x]} is true where a player can stand; {@code site[...]} is a site letter or 0.
     */
    public record Grid(int originX, int originZ, int width, int depth, boolean[] floor, char[] site) {
        public Grid {
            if (floor.length != width * depth || site.length != width * depth) throw new IllegalArgumentException("grid size");
        }

        boolean floorAt(int x, int z) {
            return x >= 0 && z >= 0 && x < width && z < depth && floor[z * width + x];
        }

        char siteAt(int x, int z) {
            return x >= 0 && z >= 0 && x < width && z < depth ? site[z * width + x] : 0;
        }
    }

    /**
     * The drawn minimap: world (x, z) -> image pixel ({@code (x - originX) * scale + pad}, {@code (z - originZ) * scale + pad}).
     */
    public record Result(BufferedImage image, int originX, int originZ, double scale, int pad) {
        public int px(double worldX) {
            return (int) Math.floor((worldX - originX) * scale) + pad;
        }

        public int py(double worldZ) {
            return (int) Math.floor((worldZ - originZ) * scale) + pad;
        }
    }

    /** Backdrop margin around the drawn layout, in pixels (the outline sits inside it). */
    public static final int PAD = 3;

    static final int BACKDROP = 0x9A101114, FLOOR = 0xE6868886, OUTLINE = 0xFFE9EAEC, SITE = 0xE6A8A47C,
            LETTER = 0xFFFFFFFF, LETTER_SHADOW = 0xFF1A1A1C;

    private MinimapRenderer() {
    }

    /** Draws the grid, scaled so its longest side is at most {@code maxSize} pixels (never enlarged). */
    public static Result render(Grid g, int maxSize) {
        return render(g, maxSize, null);
    }

    /**
     * Same, with the site letters in {@code letterFont} (a pixel TTF such as Pinch at its native size; drawn without
     * smoothing), or the built-in 3x5 letters when null.
     */
    public static Result render(Grid g, int maxSize, java.awt.Font letterFont) {
        double scale = Math.min(1.0, (double) maxSize / Math.max(1, Math.max(g.width(), g.depth())));
        int w = Math.max(1, (int) Math.ceil(g.width() * scale)), h = Math.max(1, (int) Math.ceil(g.depth() * scale));
        // downsample: a pixel is floor if ANY of its blocks is (thin corridors survive)
        boolean[] floor = new boolean[w * h];
        char[] site = new char[w * h];
        for (int z = 0; z < g.depth(); z++) {
            for (int x = 0; x < g.width(); x++) {
                if (!g.floorAt(x, z)) continue;
                int i = Math.min(h - 1, (int) (z * scale)) * w + Math.min(w - 1, (int) (x * scale));
                floor[i] = true;
                char s = g.siteAt(x, z);
                if (s != 0) site[i] = s;
            }
        }
        int iw = w + 2 * PAD, ih = h + 2 * PAD;
        BufferedImage img = new BufferedImage(iw, ih, BufferedImage.TYPE_INT_ARGB);
        for (int y = 0; y < ih; y++) for (int x = 0; x < iw; x++) img.setRGB(x, y, BACKDROP);
        // rounded backdrop corners
        for (int[] c : new int[][]{{0, 0}, {iw - 1, 0}, {0, ih - 1}, {iw - 1, ih - 1}}) img.setRGB(c[0], c[1], 0);
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                int i = y * w + x;
                if (floor[i]) {
                    img.setRGB(x + PAD, y + PAD, site[i] != 0 ? SITE : FLOOR);
                } else if (nearFloor(floor, w, h, x, y)) {
                    img.setRGB(x + PAD, y + PAD, OUTLINE);
                }
            }
        }
        // the outline also runs along the image edge where the floor touches it
        for (int y = -1; y <= h; y++) {
            for (int x = -1; x <= w; x++) {
                if (x >= 0 && y >= 0 && x < w && y < h) continue;
                if (nearFloor(floor, w, h, x, y)) img.setRGB(x + PAD, y + PAD, OUTLINE);
            }
        }
        // site letters at each site's centre
        for (char letter = 'A'; letter <= 'Z'; letter++) {
            long sx = 0, sy = 0, n = 0;
            for (int i = 0; i < site.length; i++) if (site[i] == letter) { sx += i % w; sy += i / w; n++; }
            if (n == 0) continue;
            int cx = (int) (sx / n) + PAD, cy = (int) (sy / n) + PAD;
            if (letterFont == null || !drawFontLetter(img, letterFont, letter, cx, cy)) drawLetter(img, letter, cx - 1, cy - 2);
        }
        return new Result(img, g.originX(), g.originZ(), scale, PAD);
    }

    private static boolean nearFloor(boolean[] floor, int w, int h, int x, int y) {
        for (int dy = -1; dy <= 1; dy++) {
            for (int dx = -1; dx <= 1; dx++) {
                int nx = x + dx, ny = y + dy;
                if (nx >= 0 && ny >= 0 && nx < w && ny < h && floor[ny * w + nx]) return true;
            }
        }
        return false;
    }

    /** A letter in a TTF, crisp (no smoothing), white with a dark shadow, centred on (cx, cy). False if it has no ink. */
    private static boolean drawFontLetter(BufferedImage img, java.awt.Font font, char letter, int cx, int cy) {
        BufferedImage tmp = new BufferedImage(32, 32, BufferedImage.TYPE_INT_ARGB);
        java.awt.Graphics2D g = tmp.createGraphics();
        g.setRenderingHint(java.awt.RenderingHints.KEY_TEXT_ANTIALIASING, java.awt.RenderingHints.VALUE_TEXT_ANTIALIAS_OFF);
        g.setRenderingHint(java.awt.RenderingHints.KEY_ANTIALIASING, java.awt.RenderingHints.VALUE_ANTIALIAS_OFF);
        g.setRenderingHint(java.awt.RenderingHints.KEY_FRACTIONALMETRICS, java.awt.RenderingHints.VALUE_FRACTIONALMETRICS_OFF);
        g.setFont(font);
        g.setColor(java.awt.Color.WHITE);
        g.drawString(String.valueOf(letter), 8, 20);
        g.dispose();
        int x0 = 32, y0 = 32, x1 = -1, y1 = -1;
        for (int y = 0; y < 32; y++) for (int x = 0; x < 32; x++) {
            if ((tmp.getRGB(x, y) >>> 24) < 128) continue;
            x0 = Math.min(x0, x); y0 = Math.min(y0, y); x1 = Math.max(x1, x); y1 = Math.max(y1, y);
        }
        if (x1 < 0) return false;
        int w = x1 - x0 + 1, h = y1 - y0 + 1, ox = cx - w / 2, oy = cy - h / 2;
        for (int pass = 0; pass < 2; pass++) {
            int color = pass == 0 ? LETTER_SHADOW : LETTER, off = pass == 0 ? 1 : 0;
            for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) {
                if ((tmp.getRGB(x0 + x, y0 + y) >>> 24) < 128) continue;
                int px = ox + x + off, py = oy + y + off;
                if (px >= 0 && py >= 0 && px < img.getWidth() && py < img.getHeight()) img.setRGB(px, py, color);
            }
        }
        return true;
    }

    private static final String[][] LETTERS = {
            {"###", "#.#", "###", "#.#", "#.#"}, {"##.", "#.#", "##.", "#.#", "##."}, {"###", "#..", "#..", "#..", "###"}};

    private static void drawLetter(BufferedImage img, char letter, int x0, int y0) {
        int i = letter - 'A';
        if (i < 0 || i >= LETTERS.length) return;
        for (int pass = 0; pass < 2; pass++) {
            int color = pass == 0 ? LETTER_SHADOW : LETTER, off = pass == 0 ? 1 : 0;
            for (int r = 0; r < 5; r++) {
                for (int c = 0; c < 3; c++) {
                    int px = x0 + c + off, py = y0 + r + off;
                    if (LETTERS[i][r].charAt(c) == '#' && px >= 0 && py >= 0 && px < img.getWidth() && py < img.getHeight()) img.setRGB(px, py, color);
                }
            }
        }
    }
}
