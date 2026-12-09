package rooftop.util;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * QR code encoder, standard library only: versions 3 to 9, error correction L, the mask that scans best. Picks the smallest version
 * that fits, from 53 bytes (a Rooftop link) to 230 (a Wi-Fi join code with a long name and password).
 */
public final class QrCode {
    private QrCode() {
    }

    /** Per version 3..9 at level L: data codewords per block, ECC codewords per block, blocks, alignment centres. */
    private static final int[][] SPEC = {
            {55, 15, 1, 22}, {80, 20, 1, 26}, {108, 26, 1, 30}, {68, 18, 2, 34},
            {78, 20, 2, 22, 38}, {97, 24, 2, 24, 42}, {116, 30, 2, 26, 46}};

    /** The most bytes {@link #encode} takes. */
    public static final int MAX_BYTES = SPEC[SPEC.length - 1][0] * SPEC[SPEC.length - 1][2] - 2;

    public static boolean[][] encode(String text) {
        byte[] in = text.getBytes(StandardCharsets.UTF_8);
        int v = 0;
        while (v < SPEC.length && in.length > SPEC[v][0] * SPEC[v][2] - 2) v++;
        if (v == SPEC.length) throw new IllegalArgumentException("QR text too long");
        int version = v + 3, size = 17 + 4 * version;
        int blockData = SPEC[v][0], eccLen = SPEC[v][1], blocks = SPEC[v][2], dataLen = blockData * blocks;
        boolean[][] dark = new boolean[size][size], fixed = new boolean[size][size];
        // function patterns: timing lines, 3 finders, alignment patterns, format bits (and version bits from 7)
        for (int i = 0; i < size; i++) { put(dark, fixed, 6, i, i % 2 == 0); put(dark, fixed, i, 6, i % 2 == 0); }
        for (int[] c : new int[][]{{3, 3}, {size - 4, 3}, {3, size - 4}})
            for (int dy = -4; dy <= 4; dy++)
                for (int dx = -4; dx <= 4; dx++) {
                    int x = c[0] + dx, y = c[1] + dy, d = Math.max(Math.abs(dx), Math.abs(dy));
                    if (x >= 0 && x < size && y >= 0 && y < size) put(dark, fixed, x, y, d != 2 && d != 4);
                }
        int[] align = new int[SPEC[v].length - 2];
        align[0] = 6;
        System.arraycopy(SPEC[v], 3, align, 1, align.length - 1);
        for (int ax : align)
            for (int ay : align) {
                if ((ax == 6 && ay == 6) || (ax == 6 && ay == size - 7) || (ax == size - 7 && ay == 6)) continue; // finders
                for (int dy = -2; dy <= 2; dy++)
                    for (int dx = -2; dx <= 2; dx++) put(dark, fixed, ax + dx, ay + dy, Math.max(Math.abs(dx), Math.abs(dy)) != 1);
            }
        drawFormat(dark, fixed, 0); // reserves the format area; drawn again for the chosen mask
        if (version >= 7) {
            int vr = version;
            for (int i = 0; i < 12; i++) vr = (vr << 1) ^ ((vr >>> 11) * 0x1F25);
            int vbits = version << 12 | vr;
            for (int i = 0; i < 18; i++) {
                int a = size - 11 + i % 3, b = i / 3;
                put(dark, fixed, a, b, bit(vbits, i));
                put(dark, fixed, b, a, bit(vbits, i));
            }
        }
        // data: byte mode header, payload, terminator, padding; split into blocks, each with Reed-Solomon ECC, interleaved
        byte[] payload = new byte[dataLen];
        int pos = 0;
        long acc = 0b0100L << 8 | in.length;
        int accBits = 12;
        for (byte b : in) { acc = acc << 8 | (b & 0xFF); accBits += 8; while (accBits >= 8) payload[pos++] = (byte) (acc >>> (accBits -= 8)); }
        if (accBits > 0) payload[pos++] = (byte) (acc << (8 - accBits)); // terminator zeros fill the rest
        for (int pad = 0xEC; pos < dataLen; pad ^= 0xEC ^ 0x11) payload[pos++] = (byte) pad;
        byte[] data = new byte[(blockData + eccLen) * blocks];
        int out = 0;
        for (int i = 0; i < blockData; i++)
            for (int k = 0; k < blocks; k++) data[out++] = payload[k * blockData + i];
        byte[][] ecc = new byte[blocks][];
        for (int k = 0; k < blocks; k++) ecc[k] = rsRemainder(Arrays.copyOfRange(payload, k * blockData, (k + 1) * blockData), eccLen);
        for (int i = 0; i < eccLen; i++)
            for (int k = 0; k < blocks; k++) data[out++] = ecc[k][i];
        // zigzag placement in 2-column strips from the bottom-right
        int i = 0;
        for (int right = size - 1; right >= 1; right -= 2) {
            if (right == 6) right = 5;
            for (int vert = 0; vert < size; vert++)
                for (int j = 0; j < 2; j++) {
                    int x = right - j, y = ((right + 1) & 2) == 0 ? size - 1 - vert : vert;
                    if (fixed[y][x]) continue;
                    if (i < data.length * 8) dark[y][x] = bit(data[i >>> 3], 7 - (i & 7));
                    i++;
                }
        }
        // each of the 8 masks, scored as the standard says (long runs, blocks, finder look-alikes, dark balance)
        boolean[][] best = null;
        int bestScore = Integer.MAX_VALUE;
        for (int mask = 0; mask < 8; mask++) {
            boolean[][] m = new boolean[size][];
            for (int y = 0; y < size; y++) m[y] = dark[y].clone();
            for (int y = 0; y < size; y++)
                for (int x = 0; x < size; x++) if (!fixed[y][x] && masked(mask, x, y)) m[y][x] = !m[y][x];
            drawFormat(m, fixed, mask);
            int score = penalty(m);
            if (score < bestScore) { bestScore = score; best = m; }
        }
        return best;
    }

    private static boolean masked(int mask, int x, int y) {
        return switch (mask) {
            case 0 -> (x + y) % 2 == 0;
            case 1 -> y % 2 == 0;
            case 2 -> x % 3 == 0;
            case 3 -> (x + y) % 3 == 0;
            case 4 -> (x / 3 + y / 2) % 2 == 0;
            case 5 -> x * y % 2 + x * y % 3 == 0;
            case 6 -> (x * y % 2 + x * y % 3) % 2 == 0;
            default -> ((x + y) % 2 + x * y % 3) % 2 == 0;
        };
    }

    /** The 15 format bits: error correction L and the mask, twice. */
    private static void drawFormat(boolean[][] dark, boolean[][] fixed, int mask) {
        int size = dark.length;
        int fmt = 1 << 3 | mask; // ECC level L = 01
        int rem = fmt;
        for (int i = 0; i < 10; i++) rem = (rem << 1) ^ ((rem >>> 9) * 0x537);
        int bits = (fmt << 10 | rem) ^ 0x5412;
        for (int i = 0; i <= 5; i++) put(dark, fixed, 8, i, bit(bits, i));
        put(dark, fixed, 8, 7, bit(bits, 6));
        put(dark, fixed, 8, 8, bit(bits, 7));
        put(dark, fixed, 7, 8, bit(bits, 8));
        for (int i = 9; i < 15; i++) put(dark, fixed, 14 - i, 8, bit(bits, i));
        for (int i = 0; i < 8; i++) put(dark, fixed, size - 1 - i, 8, bit(bits, i));
        for (int i = 8; i < 15; i++) put(dark, fixed, 8, size - 15 + i, bit(bits, i));
        put(dark, fixed, 8, size - 8, true);
    }

    private static int penalty(boolean[][] m) {
        int n = m.length, score = 0, darkCount = 0;
        for (int pass = 0; pass < 2; pass++)
            for (int a = 0; a < n; a++) {
                int run = 1;
                int pattern = 0; // the last 11 modules as bits, for finder look-alikes
                for (int b = 0; b < n; b++) {
                    boolean v = pass == 0 ? m[a][b] : m[b][a];
                    if (b > 0) {
                        boolean prev = pass == 0 ? m[a][b - 1] : m[b - 1][a];
                        if (v == prev) { if (++run == 5) score += 3; else if (run > 5) score++; } else run = 1;
                    }
                    pattern = (pattern << 1 | (v ? 1 : 0)) & 0x7FF;
                    if (b >= 10 && (pattern == 0b10111010000 || pattern == 0b00001011101)) score += 40;
                }
            }
        for (int y = 0; y < n; y++)
            for (int x = 0; x < n; x++) {
                if (m[y][x]) darkCount++;
                if (y + 1 < n && x + 1 < n && m[y][x] == m[y][x + 1] && m[y][x] == m[y + 1][x] && m[y][x] == m[y + 1][x + 1]) score += 3;
            }
        score += Math.abs(darkCount * 20 - n * n * 10) / (n * n) * 10;
        return score;
    }

    private static void put(boolean[][] dark, boolean[][] fixed, int x, int y, boolean v) { dark[y][x] = v; fixed[y][x] = true; }

    private static boolean bit(int v, int i) { return ((v >>> i) & 1) != 0; }

    private static byte[] rsRemainder(byte[] data, int degree) {
        int[] gen = new int[degree];
        gen[degree - 1] = 1;
        for (int i = 0, root = 1; i < degree; i++, root = gfMul(root, 2))
            for (int j = 0; j < degree; j++) gen[j] = gfMul(gen[j], root) ^ (j + 1 < degree ? gen[j + 1] : 0);
        byte[] r = new byte[degree];
        for (byte b : data) {
            int factor = (b ^ r[0]) & 0xFF;
            System.arraycopy(r, 1, r, 0, degree - 1);
            r[degree - 1] = 0;
            for (int j = 0; j < degree; j++) r[j] ^= (byte) gfMul(gen[j], factor);
        }
        return r;
    }

    private static int gfMul(int x, int y) {
        int z = 0;
        for (int i = 7; i >= 0; i--) { z = (z << 1) ^ ((z >>> 7) * 0x11D); z ^= ((y >>> i) & 1) * x; }
        return z;
    }

    /** Two QR rows per text line using '▀' with explicit black/white colors, so it scans on dark or light terminals. */
    public static String toTerminal(boolean[][] m) {
        int n = m.length, q = 2;
        StringBuilder sb = new StringBuilder();
        for (int y = -q; y < n + q; y += 2) {
            for (int x = -q; x < n + q; x++) {
                boolean top = in(m, x, y), bottom = in(m, x, y + 1);
                sb.append(top ? "\033[30m" : "\033[97m").append(bottom ? "\033[40m" : "\033[107m").append('▀');
            }
            sb.append("\033[0m\n");
        }
        return sb.toString();
    }

    private static boolean in(boolean[][] m, int x, int y) { return y >= 0 && y < m.length && x >= 0 && x < m.length && m[y][x]; }
}
