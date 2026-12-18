package com.ozak.lasercam;

import com.google.zxing.common.BitMatrix;
import com.google.zxing.datamatrix.decoder.Decoder;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Reads one small ECC200 DataMatrix whose place is already known (the laser marked it).
 * The caller gives the symbol centre, side length, angle and module count in photo pixels.
 * Only observed cells are sampled: no bit is invented or repaired, ZXing's Reed-Solomon check
 * decides. Because one module is only about 2 px here, the place is refined by a small grid
 * search, and a text counts only when at least two neighbouring fits decode to it and no other
 * text comes close. Pure Java so the same class runs in tests on a PC.
 */
final class CodeReader {
    static final class Spec {
        final double cx, cy, size, angleDeg; final int modules;
        Spec(double cx, double cy, double size, double angleDeg, int modules) { this.cx = cx; this.cy = cy; this.size = size; this.angleDeg = angleDeg; this.modules = modules; }
    }

    static final class Result {
        boolean ok; String text; int votes; String runnerUp; int runnerUpVotes; int candidates;
        double cx, cy, size, angleDeg; boolean mirrored; int rotation; boolean lightModules; long millis;
        String json(int index) {
            StringBuilder b = new StringBuilder(256);
            b.append("{\"index\":").append(index).append(",\"ok\":").append(ok);
            b.append(",\"text\":").append(text == null ? "null" : quote(text));
            b.append(",\"votes\":").append(votes);
            b.append(",\"runner_up\":").append(runnerUp == null ? "null" : quote(runnerUp)).append(",\"runner_up_votes\":").append(runnerUpVotes);
            b.append(",\"finder_candidates\":").append(candidates);
            if (text != null) b.append(String.format(Locale.US, ",\"fit\":{\"cx\":%.2f,\"cy\":%.2f,\"size\":%.2f,\"angle_deg\":%.1f,\"mirrored\":%b,\"rotation_k90\":%d,\"light_modules\":%b}", cx, cy, size, angleDeg, mirrored, rotation, lightModules));
            b.append(",\"ms\":").append(millis).append('}');
            return b.toString();
        }
    }

    /** Grey levels of a crop; (originX, originY) is the crop's top-left corner in photo pixels. */
    private final float[] g; private final int w, h; private final double ox, oy;

    CodeReader(float[] grey, int width, int height, double originX, double originY) { g = grey; w = width; h = height; ox = originX; oy = originY; }

    private float at(double x, double y) {
        x -= ox; y -= oy;
        int x0 = (int) Math.floor(x), y0 = (int) Math.floor(y);
        if (x0 < 0 || y0 < 0 || x0 + 1 >= w || y0 + 1 >= h) return Float.NaN;
        double fx = x - x0, fy = y - y0; int i = y0 * w + x0;
        return (float) ((g[i] * (1 - fx) + g[i + 1] * fx) * (1 - fy) + (g[i + w] * (1 - fx) + g[i + w + 1] * fx) * fy);
    }

    Result read(Spec s) {
        long t0 = System.currentTimeMillis();
        int n = s.modules; Decoder decoder = new Decoder();
        Map<String, Integer> votes = new HashMap<>(); Result best = new Result();
        // Stage 1: coarse search; keep the fits whose finder pattern matched.
        List<double[]> seeds = new ArrayList<>();
        for (double scale = 0.88; scale <= 1.1201; scale += 0.03)
            for (double dAng = -8; dAng <= 8.001; dAng += 2)
                for (double dx = -4; dx <= 4.001; dx += 1)
                    for (double dy = -4; dy <= 4.001; dy += 1) {
                        double[] fit = {s.cx + dx, s.cy + dy, s.size * scale, s.angleDeg + dAng, 0};
                        fit[4] = probe(fit, n, decoder, votes, best);
                        if (fit[4] > 0) seeds.add(fit);
                    }
        // Stage 2: sub-pixel search around the best distinct seeds (one module is only ~2 px).
        // Stops early once one text is clearly established.
        seeds.sort((p, q) -> Double.compare(q[4], p[4]));
        List<double[]> used = new ArrayList<>();
        for (double[] seed : seeds) {
            if (used.size() >= 12 || settled(votes)) break;
            boolean near = false;
            for (double[] u : used) if (Math.abs(u[0] - seed[0]) < 0.6 && Math.abs(u[1] - seed[1]) < 0.6 && Math.abs(u[3] - seed[3]) < 1.1 && Math.abs(u[2] - seed[2]) < 0.02 * s.size) { near = true; break; }
            if (near) continue;
            used.add(seed);
            for (double ds = -0.03; ds <= 0.0301; ds += 0.015)
                for (double da = -1.5; da <= 1.501; da += 0.5)
                    for (double dx = -0.75; dx <= 0.751; dx += 0.25)
                        for (double dy = -0.75; dy <= 0.751; dy += 0.25)
                            probe(new double[]{seed[0] + dx, seed[1] + dy, seed[2] * (1 + ds), seed[3] + da, 0}, n, decoder, votes, best);
        }
        String top = null, second = null; int topV = 0, secondV = 0;
        for (Map.Entry<String, Integer> e : votes.entrySet()) {
            if (e.getValue() > topV) { second = top; secondV = topV; top = e.getKey(); topV = e.getValue(); }
            else if (e.getValue() > secondV) { second = e.getKey(); secondV = e.getValue(); }
        }
        Result out = new Result();
        out.candidates = best.candidates; out.text = top; out.votes = topV; out.runnerUp = second; out.runnerUpVotes = secondV;
        out.ok = top != null && topV >= 3 && topV >= 3 * secondV;
        if (top != null) { Result fit = fits.get(top); if (fit != null) { out.cx = fit.cx; out.cy = fit.cy; out.size = fit.size; out.angleDeg = fit.angleDeg; out.mirrored = fit.mirrored; out.rotation = fit.rotation; out.lightModules = fit.lightModules; } }
        out.millis = System.currentTimeMillis() - t0;
        return out;
    }

    private final Map<String, Result> fits = new HashMap<>();

    /** One text with at least 30 votes and no rival above a tenth of that. */
    private static boolean settled(Map<String, Integer> votes) {
        int top = 0, second = 0;
        for (int v : votes.values()) { if (v > top) { second = top; top = v; } else if (v > second) second = v; }
        return top >= 30 && second * 10 <= top;
    }
    private float[] v = new float[0], sorted = new float[0]; private double[] prefix = new double[0]; private boolean[][] a = new boolean[0][0];
    private double lastMatch;

    /** Samples one fit {cx, cy, size, angleDeg}; returns its best finder match (0 if none passed) and counts any decode. */
    private double probe(double[] fit, int n, Decoder decoder, Map<String, Integer> votes, Result counter) {
        if (v.length != n * n) { v = new float[n * n]; sorted = new float[n * n]; prefix = new double[n * n + 1]; a = new boolean[n][n]; }
        double ang = Math.toRadians(fit[3]), c = Math.cos(ang), sn = Math.sin(ang), size = fit[2];
        for (int r = 0; r < n; r++) for (int k = 0; k < n; k++) {
            double u = ((k + 0.5) / n - 0.5) * size, q = ((r + 0.5) / n - 0.5) * size;
            float val = at(fit[0] + u * c - q * sn, fit[1] + u * sn + q * c);
            if (Float.isNaN(val)) return 0;
            v[r * n + k] = val;
        }
        float th = otsu(v, sorted, prefix); double bestMatch = 0;
        for (int light = 0; light < 2; light++) {
            for (int r = 0; r < n; r++) for (int k = 0; k < n; k++) a[r][k] = (v[r * n + k] < th) == (light == 0);
            lastMatch = 0;
            String text = tryAll(a, n, decoder, counter, fit[0], fit[1], size, fit[3], light == 1);
            bestMatch = Math.max(bestMatch, lastMatch);
            if (text != null) votes.merge(text, 1, Integer::sum);
        }
        return bestMatch;
    }

    /** Tries 4 rotations x 2 mirrors; only orientations whose finder pattern matches at least 90 % reach the decoder. */
    private String tryAll(boolean[][] observed, int n, Decoder decoder, Result counter, double cx, double cy, double size, double angle, boolean light) {
        boolean[][] a = observed;
        for (int mirror = 0; mirror < 2; mirror++) {
            if (mirror == 1) { boolean[][] f = new boolean[n][n]; for (int r = 0; r < n; r++) for (int k = 0; k < n; k++) f[r][k] = observed[r][n - 1 - k]; a = f; }
            for (int rot = 0; rot < 4; rot++) {
                int match = 0;
                for (int i = 0; i < n; i++) {
                    if (a[i][0]) match++;
                    if (a[n - 1][i]) match++;
                    if (a[i][n - 1] == ((n - 1 - i) % 2 == 0)) match++;
                    if (a[0][i] == (i % 2 == 0)) match++;
                }
                double fraction = match / (4.0 * n);
                if (fraction >= 0.90) {
                    lastMatch = Math.max(lastMatch, fraction);
                    counter.candidates++;
                    BitMatrix bits = new BitMatrix(n, n);
                    for (int r = 0; r < n; r++) for (int k = 0; k < n; k++) if (a[r][k]) bits.set(k, r);
                    try {
                        String text = decoder.decode(bits).getText();
                        if (!fits.containsKey(text)) { Result f = new Result(); f.cx = cx; f.cy = cy; f.size = size; f.angleDeg = angle; f.mirrored = mirror == 1; f.rotation = rot; f.lightModules = light; fits.put(text, f); }
                        return text;
                    } catch (Exception ignored) { }
                }
                boolean[][] next = new boolean[n][n];
                for (int r = 0; r < n; r++) for (int k = 0; k < n; k++) next[n - 1 - k][r] = a[r][k];
                a = next;
            }
            a = observed;
        }
        return null;
    }

    /** Otsu threshold over the sampled cells, O(N log N). */
    private static float otsu(float[] v, float[] sorted, double[] prefix) {
        int n = v.length; System.arraycopy(v, 0, sorted, 0, n); Arrays.sort(sorted);
        for (int i = 0; i < n; i++) prefix[i + 1] = prefix[i] + sorted[i];
        double best = -1; float th = sorted[n / 2];
        for (int i = 1; i < n; i++) {
            double m0 = prefix[i] / i, m1 = (prefix[n] - prefix[i]) / (n - i), b = (double) i * (n - i) * (m1 - m0) * (m1 - m0);
            if (b > best) { best = b; th = (sorted[i - 1] + sorted[i]) / 2; }
        }
        return th;
    }

    static String quote(String s) {
        StringBuilder b = new StringBuilder(s.length() + 2).append('"');
        for (char ch : s.toCharArray()) {
            if (ch == '"' || ch == '\\') b.append('\\').append(ch);
            else if (ch < 0x20) b.append(String.format(Locale.US, "\\u%04x", (int) ch));
            else b.append(ch);
        }
        return b.append('"').toString();
    }
}
