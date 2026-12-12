package com.oddtile.finder;

import java.util.*;

public class Detector {
    public interface Pixels { int rgb(int x, int y); }
    public static class Result {
        public int row, col, left, top, size, gridTop, gap, oddRgb, baseRgb;
        public String odd, base;
    }

    public static Result find(Pixels p, int w, int h) {
        int s = 3, mw = w / s, mh = h / s;
        boolean[] m = new boolean[mw * mh];
        for (int i = 0; i < m.length; i++) {
            int c = p.rgb(i % mw * s, i / mw * s), r = c >> 16 & 255, g = c >> 8 & 255, b = c & 255;
            int max = Math.max(r, Math.max(g, b)), min = Math.min(r, Math.min(g, b));
            m[i] = max > 60 && max - min > 30;
        }
        // Flood fill and keep solid squares
        List<int[]> boxes = new ArrayList<>();
        int[] stack = new int[mw * mh];
        int[] steps = {-1, 1, -mw, mw};
        for (int i = 0; i < m.length; i++) {
            if (!m[i]) continue;
            int n = 0, count = 0, x0 = mw, y0 = mh, x1 = 0, y1 = 0;
            stack[n++] = i;
            m[i] = false;
            while (n > 0) {
                int j = stack[--n], x = j % mw, y = j / mw;
                count++;
                x0 = Math.min(x0, x); x1 = Math.max(x1, x);
                y0 = Math.min(y0, y); y1 = Math.max(y1, y);
                for (int d : steps) {
                    int k = j + d;
                    if (k < 0 || k >= m.length || !m[k] || (Math.abs(d) == 1 && k / mw != y)) continue;
                    m[k] = false;
                    stack[n++] = k;
                }
            }
            int bw = x1 - x0 + 1, bh = y1 - y0 + 1;
            if (bw > mw / 20 && Math.abs(bw - bh) <= bw / 8 && count > bw * bh * 0.85)
                boxes.add(new int[]{x0 * s, y0 * s, bw * s});
        }
        List<int[]> tiles = new ArrayList<>();
        for (int[] a : boxes) {
            List<int[]> group = new ArrayList<>();
            for (int[] b : boxes) if (Math.abs(a[2] - b[2]) <= a[2] / 10) group.add(b);
            if (group.size() > tiles.size()) tiles = group;
        }
        int total = tiles.size(), side = (int) Math.round(Math.sqrt(total));
        if (side < 2 || side * side != total) return null;

        // Average the centre of every tile, compare with the median colour
        double[][] mean = new double[total][3];
        for (int i = 0; i < total; i++) {
            int[] t = tiles.get(i);
            int count = 0;
            for (int y = t[1] + t[2] * 3 / 10; y < t[1] + t[2] * 7 / 10; y += 2)
                for (int x = t[0] + t[2] * 3 / 10; x < t[0] + t[2] * 7 / 10; x += 2) {
                    int c = p.rgb(x, y);
                    mean[i][0] += c >> 16 & 255;
                    mean[i][1] += c >> 8 & 255;
                    mean[i][2] += c & 255;
                    count++;
                }
            for (int k = 0; k < 3; k++) mean[i][k] /= count;
        }
        double[] med = new double[3];
        for (int k = 0; k < 3; k++) {
            double[] v = new double[total];
            for (int i = 0; i < total; i++) v[i] = mean[i][k];
            Arrays.sort(v);
            med[k] = v[total / 2];
        }
        int odd = 0;
        double first = -1, second = -1;
        for (int i = 0; i < total; i++) {
            double d = 0;
            for (int k = 0; k < 3; k++) d += (mean[i][k] - med[k]) * (mean[i][k] - med[k]);
            if (d > first) { second = first; first = d; odd = i; }
            else if (d > second) second = d;
        }
        if (first < 0.3 || first < second * 3) return null; // not certain: show nothing

        int[] t = tiles.get(odd);
        Result res = new Result();
        res.left = t[0]; res.top = t[1]; res.size = t[2]; res.gridTop = h;
        int above = 0, before = 0;
        for (int[] o : tiles) {
            res.gridTop = Math.min(res.gridTop, o[1]);
            if (o[1] < t[1] - t[2] / 2) above++;
            if (o[0] < t[0] - t[2] / 2) before++;
        }
        res.row = above / side + 1;
        res.col = before / side + 1;
        res.odd = hex(mean[odd]);
        res.base = hex(med);
        res.oddRgb = rgb(mean[odd]);
        res.baseRgb = rgb(med);
        int pitch = Integer.MAX_VALUE; // distance between neighbouring columns gives the gap between tiles
        for (int[] o : tiles) {
            int d = Math.abs(o[0] - t[0]);
            if (d > t[2] / 2) pitch = Math.min(pitch, d);
        }
        res.gap = pitch == Integer.MAX_VALUE ? t[2] / 10 : Math.max(3, pitch - t[2]);
        return res;
    }

    private static int rgb(double[] c) {
        return (int) Math.round(c[0]) << 16 | (int) Math.round(c[1]) << 8 | (int) Math.round(c[2]);
    }

    private static String hex(double[] c) {
        return String.format("#%02X%02X%02X", Math.round(c[0]), Math.round(c[1]), Math.round(c[2]));
    }
}
