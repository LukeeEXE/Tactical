package dev.tactical.engine.pack;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** A 5x5 pixel font (capitals, digits) for generated placeholder art such as mode logos. */
final class PixelText {

    private static final Map<Character, String[]> GLYPHS = Map.ofEntries(
            Map.entry('A', new String[]{".###.", "#...#", "#####", "#...#", "#...#"}),
            Map.entry('B', new String[]{"####.", "#...#", "####.", "#...#", "####."}),
            Map.entry('C', new String[]{".###.", "#...#", "#....", "#...#", ".###."}),
            Map.entry('D', new String[]{"####.", "#...#", "#...#", "#...#", "####."}),
            Map.entry('E', new String[]{"####", "#...", "###.", "#...", "####"}),
            Map.entry('F', new String[]{"####", "#...", "###.", "#...", "#..."}),
            Map.entry('G', new String[]{".###.", "#....", "#..##", "#...#", ".###."}),
            Map.entry('H', new String[]{"#...#", "#...#", "#####", "#...#", "#...#"}),
            Map.entry('I', new String[]{"###", ".#.", ".#.", ".#.", "###"}),
            Map.entry('J', new String[]{"....#", "....#", "....#", "#...#", ".###."}),
            Map.entry('K', new String[]{"#...#", "#..#.", "###..", "#..#.", "#...#"}),
            Map.entry('L', new String[]{"#...", "#...", "#...", "#...", "####"}),
            Map.entry('M', new String[]{"#...#", "##.##", "#.#.#", "#...#", "#...#"}),
            Map.entry('N', new String[]{"#...#", "##..#", "#.#.#", "#..##", "#...#"}),
            Map.entry('O', new String[]{".###.", "#...#", "#...#", "#...#", ".###."}),
            Map.entry('P', new String[]{"####.", "#...#", "####.", "#....", "#...."}),
            Map.entry('Q', new String[]{".###.", "#...#", "#.#.#", "#..#.", ".##.#"}),
            Map.entry('R', new String[]{"####.", "#...#", "####.", "#..#.", "#...#"}),
            Map.entry('S', new String[]{".####", "#....", ".###.", "....#", "####."}),
            Map.entry('T', new String[]{"#####", "..#..", "..#..", "..#..", "..#.."}),
            Map.entry('U', new String[]{"#...#", "#...#", "#...#", "#...#", ".###."}),
            Map.entry('V', new String[]{"#...#", "#...#", "#...#", ".#.#.", "..#.."}),
            Map.entry('W', new String[]{"#...#", "#...#", "#.#.#", "##.##", "#...#"}),
            Map.entry('X', new String[]{"#...#", ".#.#.", "..#..", ".#.#.", "#...#"}),
            Map.entry('Y', new String[]{"#...#", ".#.#.", "..#..", "..#..", "..#.."}),
            Map.entry('Z', new String[]{"#####", "...#.", "..#..", ".#...", "#####"}),
            Map.entry('0', new String[]{".###.", "#..##", "#.#.#", "##..#", ".###."}),
            Map.entry('1', new String[]{".#.", "##.", ".#.", ".#.", "###"}),
            Map.entry('2', new String[]{"####.", "....#", ".###.", "#....", "#####"}),
            Map.entry('3', new String[]{"####.", "....#", ".###.", "....#", "####."}),
            Map.entry('4', new String[]{"#...#", "#...#", "#####", "....#", "....#"}),
            Map.entry('5', new String[]{"#####", "#....", "####.", "....#", "####."}),
            Map.entry('6', new String[]{".###.", "#....", "####.", "#...#", ".###."}),
            Map.entry('7', new String[]{"#####", "....#", "...#.", "..#..", "..#.."}),
            Map.entry('8', new String[]{".###.", "#...#", ".###.", "#...#", ".###."}),
            Map.entry('9', new String[]{".###.", "#...#", ".####", "....#", ".###."}),
            Map.entry(' ', new String[]{"..", "..", "..", "..", ".."}));

    private PixelText() {
    }

    private static int width(String line) {
        int w = 0;
        for (char c : line.toCharArray()) w += GLYPHS.getOrDefault(c, GLYPHS.get(' '))[0].length() + 1;
        return Math.max(0, w - 1);
    }

    /**
     * A button in the style of the shop's CONFIRM / the PLAY button: the 52x17 confirm button (cut from its 64x64
     * canvas at 6,24) with its text replaced by {@code text} (white, dark red shadow one pixel down-right).
     */
    static byte[] confirmStyle(byte[] confirm64, String text) throws IOException {
        BufferedImage src = javax.imageio.ImageIO.read(new java.io.ByteArrayInputStream(confirm64));
        int w = 52, h = 17;
        BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB);
        for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) img.setRGB(x, y, src.getRGB(6 + x, 24 + y));
        // clear the old lettering and its shadow: every row of the text band takes its plain colour (inside the border)
        for (int y = 3; y < h - 3; y++) {
            int bg = img.getRGB(3, y);
            for (int x = 4; x < w - 4; x++) img.setRGB(x, y, bg);
        }
        String t = text.toUpperCase(Locale.ROOT);
        int x0 = Math.max(4, (w - width(t)) / 2), y0 = 5;
        for (int pass = 0; pass < 2; pass++) {
            int color = pass == 0 ? 0xFF5A0E12 : 0xFFFFFFFF, off = pass == 0 ? 1 : 0;
            int x = x0;
            for (char c : t.toCharArray()) {
                String[] g = GLYPHS.getOrDefault(c, GLYPHS.get(' '));
                for (int r = 0; r < 5; r++) {
                    for (int i = 0; i < g[r].length(); i++) {
                        int px = x + i + off, py = y0 + r + off;
                        if (g[r].charAt(i) == '#' && px < w - 3 && py < h - 3) img.setRGB(px, py, color);
                    }
                }
                x += g[0].length() + 1;
            }
        }
        return HudGlyphs.png(img);
    }

    private static final String[][] DIGITS = {
            {"###", "#.#", "#.#", "#.#", "###"}, {".#.", "##.", ".#.", ".#.", "###"}, {"###", "..#", "###", "#..", "###"},
            {"###", "..#", ".##", "..#", "###"}, {"#.#", "#.#", "###", "..#", "..#"}, {"###", "#..", "###", "..#", "###"},
            {"###", "#..", "###", "#.#", "###"}, {"###", "..#", ".#.", ".#.", ".#."}, {"###", "#.#", "###", "#.#", "###"},
            {"###", "#.#", "###", "..#", "###"}};

    /** A number in 3x5 digits drawn {@code scale} times larger (white, dark shadow), centred on a w x h image. */
    static byte[] number(int n, int scale, int w, int h) throws IOException {
        return number(n, scale, scale, w, h);
    }

    /** Same, {@code sx} times wider and {@code sy} times taller. */
    static byte[] number(int n, int sx, int sy, int w, int h) throws IOException {
        String t = String.valueOf(n);
        int scale = Math.max(sx, sy);
        int tw = (t.length() * 4 - 1) * sx, th = 5 * sy;
        BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB);
        int x0 = Math.max(0, (w - tw) / 2), y0 = Math.max(0, (h - th) / 2);
        for (int pass = 0; pass < 2; pass++) {
            int color = pass == 0 ? 0xFF101012 : 0xFFFFFFFF, off = pass == 0 ? scale / 2 + 1 : 0;
            for (int i = 0; i < t.length(); i++) {
                String[] g = DIGITS[t.charAt(i) - '0'];
                for (int r = 0; r < 5; r++) {
                    for (int c = 0; c < 3; c++) {
                        if (g[r].charAt(c) != '#') continue;
                        for (int dy = 0; dy < sy; dy++) for (int dx = 0; dx < sx; dx++) {
                            int px = x0 + (i * 4 + c) * sx + dx + (pass == 0 ? 1 : 0), py = y0 + r * sy + dy + off;
                            if (px < w && py < h) img.setRGB(px, py, color);
                        }
                    }
                }
            }
        }
        return HudGlyphs.png(img);
    }

    /** One line of pixel capitals (scale 1, dark shadow) centred on a transparent w x h image. */
    static byte[] label(String text, int w, int h, int argb) throws IOException {
        String t = text.toUpperCase(Locale.ROOT);
        BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB);
        int x0 = Math.max(0, (w - width(t)) / 2), y0 = Math.max(0, (h - 5) / 2);
        for (int pass = 0; pass < 2; pass++) {
            int color = pass == 0 ? 0xFF101012 : argb, off = pass == 0 ? 1 : 0;
            int x = x0;
            for (char c : t.toCharArray()) {
                String[] g = GLYPHS.getOrDefault(c, GLYPHS.get(' '));
                for (int r = 0; r < 5; r++) {
                    for (int i = 0; i < g[r].length(); i++) {
                        int px = x + i + off, py = y0 + r + off;
                        if (g[r].charAt(i) == '#' && px < w && py < h) img.setRGB(px, py, color);
                    }
                }
                x += g[0].length() + 1;
            }
        }
        return HudGlyphs.png(img);
    }

    /** Placeholder logo: the name in white pixel capitals with a dark shadow, two lines if needed, at most 88x50. */
    static byte[] logo(String name) throws IOException {
        String text = name.toUpperCase(Locale.ROOT).replaceAll("[^A-Z0-9 ]", "").trim();
        if (text.isEmpty()) text = "?";
        int scale = width(text) * 2 <= 86 ? 2 : 1;
        List<String> lines = new ArrayList<>();
        if (width(text) * scale > 86 && text.contains(" ")) {
            int mid = text.lastIndexOf(' ', text.length() / 2 + 1);
            if (mid < 0) mid = text.indexOf(' ');
            lines.add(text.substring(0, mid).trim());
            lines.add(text.substring(mid + 1).trim());
        } else {
            lines.add(text);
        }
        int lineH = 5 * scale + 1 + 4;
        BufferedImage img = new BufferedImage(88, 50, BufferedImage.TYPE_INT_ARGB);
        int top = (50 - (lines.size() * lineH - 4)) / 2;
        for (int l = 0; l < lines.size(); l++) {
            String line = lines.get(l);
            int x = Math.max(0, (88 - (width(line) * scale + 1)) / 2);
            int y0 = top + l * lineH;
            for (char c : line.toCharArray()) {
                String[] g = GLYPHS.getOrDefault(c, GLYPHS.get(' '));
                for (int pass = 0; pass < 2; pass++) {
                    int color = pass == 0 ? 0xFF16161A : 0xFFFFFFFF, off = pass == 0 ? 1 : 0;
                    for (int r = 0; r < 5; r++) {
                        for (int i = 0; i < g[r].length(); i++) {
                            if (g[r].charAt(i) != '#') continue;
                            for (int dy = 0; dy < scale; dy++) {
                                for (int dx = 0; dx < scale; dx++) {
                                    int px = x + i * scale + dx + off, py = y0 + r * scale + dy + off;
                                    if (px < 88 && py < 50) img.setRGB(px, py, color);
                                }
                            }
                        }
                    }
                }
                x += (g[0].length() + 1) * scale;
            }
        }
        return HudGlyphs.png(img);
    }
}
