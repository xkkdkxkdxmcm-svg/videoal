package com.videoal.app;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * Sifirdan yazilmis sinir agi: (x, y, zaman) -> (dx, dy) hareket alani.
 * Ilk kareyi bu harekete gore bukup videonun diger karelerini taklit etmeyi ogrenir.
 */
public final class MotionNet {
    private static final int IN = 25, H = 128, BATCH = 256, PARTS = 4;
    private static final int[] SIZE = {IN, H, H, H, H, 2};
    private static final float SCALE = 0.2f;

    /** Bir video karesi: RGB, 0..1 arasi. */
    public static final class Frame {
        final int w, h;
        final float[] p;

        Frame(int w, int h) {
            this.w = w;
            this.h = h;
            p = new float[w * h * 3];
        }

        static Frame fromArgb(int[] argb, int w, int h) {
            Frame f = new Frame(w, h);
            for (int i = 0; i < w * h; i++) {
                f.p[i * 3] = ((argb[i] >> 16) & 255) / 255f;
                f.p[i * 3 + 1] = ((argb[i] >> 8) & 255) / 255f;
                f.p[i * 3 + 2] = (argb[i] & 255) / 255f;
            }
            return f;
        }

        Frame blur(int r) {
            Frame a = new Frame(w, h), b = new Frame(w, h);
            for (int y = 0; y < h; y++) {
                for (int x = 0; x < w; x++) {
                    for (int c = 0; c < 3; c++) {
                        float s = 0;
                        for (int k = -r; k <= r; k++) {
                            int xx = Math.max(0, Math.min(w - 1, x + k));
                            s += p[(y * w + xx) * 3 + c];
                        }
                        a.p[(y * w + x) * 3 + c] = s / (2 * r + 1);
                    }
                }
            }
            for (int y = 0; y < h; y++) {
                for (int x = 0; x < w; x++) {
                    for (int c = 0; c < 3; c++) {
                        float s = 0;
                        for (int k = -r; k <= r; k++) {
                            int yy = Math.max(0, Math.min(h - 1, y + k));
                            s += a.p[(yy * w + x) * 3 + c];
                        }
                        b.p[(y * w + x) * 3 + c] = s / (2 * r + 1);
                    }
                }
            }
            return b;
        }

        /** Iki dogrusal ornekleme. out: r,g,b, dr/dx,dg/dx,db/dx, dr/dy,dg/dy,db/dy */
        void sample(float x, float y, float[] out) {
            float px = x * (w - 1), py = y * (h - 1);
            boolean inX = px > 0 && px < w - 1, inY = py > 0 && py < h - 1;
            px = Math.max(0, Math.min(w - 1.001f, px));
            py = Math.max(0, Math.min(h - 1.001f, py));
            int x0 = (int) px, y0 = (int) py;
            float fx = px - x0, fy = py - y0;
            int i = (y0 * w + x0) * 3, j = i + w * 3;
            for (int c = 0; c < 3; c++) {
                float a = p[i + c], b = p[i + 3 + c], d = p[j + c], e = p[j + 3 + c];
                float top = a + (b - a) * fx, bot = d + (e - d) * fx;
                out[c] = top + (bot - top) * fy;
                out[3 + c] = inX ? ((b - a) * (1 - fy) + (e - d) * fy) * (w - 1) : 0;
                out[6 + c] = inY ? (bot - top) * (h - 1) : 0;
            }
        }
    }

    public interface Listener {
        boolean progress(int step, int total, float error);
    }

    private final float[][] w = new float[5][], b = new float[5][];
    private final float[][] mw = new float[5][], vw = new float[5][];
    private final float[][] mb = new float[5][], vb = new float[5][];
    private int adamStep;

    public MotionNet(long seed) {
        Random r = new Random(seed);
        for (int l = 0; l < 5; l++) {
            int in = SIZE[l], out = SIZE[l + 1];
            w[l] = new float[in * out];
            b[l] = new float[out];
            float std = l == 4 ? 0.01f : (float) Math.sqrt(2.0 / in);
            for (int i = 0; i < w[l].length; i++) w[l][i] = (float) r.nextGaussian() * std;
            mw[l] = new float[in * out];
            vw[l] = new float[in * out];
            mb[l] = new float[out];
            vb[l] = new float[out];
        }
    }

    int weightCount() {
        int n = 0;
        for (int l = 0; l < 5; l++) n += w[l].length + b[l].length;
        return n;
    }

    private static void features(float x, float y, float t, float[] o, int at) {
        float cx = 2 * x - 1, cy = 2 * y - 1;
        o[at++] = cx;
        o[at++] = cy;
        for (int f = 1; f <= 4; f *= 2) {
            double ax = Math.PI * f * cx * 0.5, ay = Math.PI * f * cy * 0.5;
            o[at++] = (float) Math.sin(ax);
            o[at++] = (float) Math.cos(ax);
            o[at++] = (float) Math.sin(ay);
            o[at++] = (float) Math.cos(ay);
        }
        o[at++] = t;
        for (int f = 1; f <= 16; f *= 2) {
            o[at++] = (float) Math.sin(Math.PI * f * t);
            o[at++] = (float) Math.cos(Math.PI * f * t);
        }
    }

    /** Ileri yayilim. act[0] girdidir, act[5] cikti. */
    private void forward(float[][] act, int n) {
        for (int l = 0; l < 5; l++) {
            int in = SIZE[l], out = SIZE[l + 1];
            float[] a = act[l], o = act[l + 1], wl = w[l];
            for (int s = 0; s < n; s++) {
                int oi = s * out;
                System.arraycopy(b[l], 0, o, oi, out);
                for (int i = 0; i < in; i++) {
                    float v = a[s * in + i];
                    if (v == 0f) continue;
                    int wi = i * out;
                    for (int j = 0; j < out; j++) o[oi + j] += v * wl[wi + j];
                }
                if (l < 4) {
                    for (int j = 0; j < out; j++) if (o[oi + j] < 0) o[oi + j] *= 0.05f;
                }
            }
        }
    }

    private static float[][] buffers(int n) {
        float[][] a = new float[6][];
        for (int l = 0; l < 6; l++) a[l] = new float[n * SIZE[l]];
        return a;
    }

    private static final class Work {
        final float[][] act = buffers(BATCH), gw = new float[5][], gb = new float[5][];
        final float[] dOut = new float[BATCH * 2], dIn = new float[BATCH * H];
        final Random r;
        float error;

        Work(long seed) {
            r = new Random(seed);
            for (int l = 0; l < 5; l++) {
                gw[l] = new float[SIZE[l] * SIZE[l + 1]];
                gb[l] = new float[SIZE[l + 1]];
            }
        }
    }

    private void backward(Work k, Frame first, Frame[] frames, float timeLimit) {
        for (int l = 0; l < 5; l++) {
            java.util.Arrays.fill(k.gw[l], 0);
            java.util.Arrays.fill(k.gb[l], 0);
        }
        int count = frames.length;
        int maxFrame = Math.max(2, Math.min(count, Math.round(count * timeLimit)));
        float[] xs = new float[BATCH], ys = new float[BATCH];
        int[] ks = new int[BATCH];
        for (int s = 0; s < BATCH; s++) {
            xs[s] = k.r.nextFloat();
            ys[s] = k.r.nextFloat();
            ks[s] = k.r.nextInt(maxFrame);
            features(xs[s], ys[s], ks[s] / (float) (count - 1), k.act[0], s * IN);
        }
        forward(k.act, BATCH);
        float[] src = new float[9], dst = new float[9];
        float total = 0;
        for (int s = 0; s < BATCH; s++) {
            float u = k.act[5][s * 2] * SCALE, v = k.act[5][s * 2 + 1] * SCALE;
            first.sample(xs[s] + u, ys[s] + v, src);
            frames[ks[s]].sample(xs[s], ys[s], dst);
            float du = 0, dv = 0;
            for (int c = 0; c < 3; c++) {
                float d = src[c] - dst[c];
                float q = (float) Math.sqrt(d * d + 0.0004f);
                total += Math.abs(d);
                du += d / q * src[3 + c];
                dv += d / q * src[6 + c];
            }
            k.dOut[s * 2] = du * SCALE / BATCH;
            k.dOut[s * 2 + 1] = dv * SCALE / BATCH;
        }
        k.error = total / (BATCH * 3);

        float[] delta = k.dOut;
        for (int l = 4; l >= 0; l--) {
            int in = SIZE[l], out = SIZE[l + 1];
            float[] a = k.act[l], wl = w[l], gw = k.gw[l], gb = k.gb[l];
            float[] next = l > 0 ? new float[BATCH * in] : null;
            for (int s = 0; s < BATCH; s++) {
                int oi = s * out;
                if (l < 4) {
                    float[] o = k.act[l + 1];
                    for (int j = 0; j < out; j++) if (o[oi + j] < 0) delta[oi + j] *= 0.05f;
                }
                for (int j = 0; j < out; j++) gb[j] += delta[oi + j];
                for (int i = 0; i < in; i++) {
                    float v = a[s * in + i];
                    int wi = i * out;
                    float sum = 0;
                    for (int j = 0; j < out; j++) {
                        float d = delta[oi + j];
                        gw[wi + j] += v * d;
                        sum += wl[wi + j] * d;
                    }
                    if (next != null) next[s * in + i] = sum;
                }
            }
            delta = next;
        }
    }

    private void adam(List<Work> work, float lr) {
        adamStep++;
        float c1 = (float) (1 - Math.pow(0.9, adamStep));
        float c2 = (float) (1 - Math.pow(0.99, adamStep));
        for (int l = 0; l < 5; l++) {
            update(w[l], mw[l], vw[l], work, l, true, lr, c1, c2);
            update(b[l], mb[l], vb[l], work, l, false, lr, c1, c2);
        }
    }

    private static void update(float[] p, float[] m, float[] v, List<Work> work, int l,
                               boolean weight, float lr, float c1, float c2) {
        for (int i = 0; i < p.length; i++) {
            float g = 0;
            for (Work k : work) g += weight ? k.gw[l][i] : k.gb[l][i];
            g /= work.size();
            m[i] = 0.9f * m[i] + 0.1f * g;
            v[i] = 0.99f * v[i] + 0.01f * g * g;
            p[i] -= lr * (m[i] / c1) / ((float) Math.sqrt(v[i] / c2) + 1e-8f);
        }
    }

    /**
     * Videodan ogrenir. Once bulanik (kaba hareket), sonra net kareler;
     * once ilk saniyeler, sonra tum video.
     */
    public void train(final Frame[] video, int steps, int threads, Listener listener)
            throws Exception {
        int side = Math.max(video[0].w, video[0].h);
        int[] radius = {Math.max(1, side / 16), Math.max(1, side / 32), 1, 0};
        final Frame[][] levels = new Frame[4][video.length];
        for (int lv = 0; lv < 4; lv++) {
            for (int i = 0; i < video.length; i++) {
                levels[lv][i] = radius[lv] == 0 ? video[i] : video[i].blur(radius[lv]);
            }
        }
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            final List<Work> work = new ArrayList<Work>();
            for (int i = 0; i < PARTS; i++) work.add(new Work(100 + i));
            float error = -1;
            for (int step = 0; step < steps; step++) {
                float p = step / (float) steps;
                final Frame[] frames = levels[Math.min(3, (int) (p * 4.5f))];
                final float limit = Math.min(1f, 0.15f + p * 2.2f);
                List<Callable<Void>> jobs = new ArrayList<Callable<Void>>();
                for (final Work k : work) {
                    jobs.add(new Callable<Void>() {
                        public Void call() {
                            backward(k, frames[0], frames, limit);
                            return null;
                        }
                    });
                }
                for (Future<Void> f : pool.invokeAll(jobs)) f.get();
                adam(work, 0.0003f + 0.0027f * 0.5f * (1 + (float) Math.cos(Math.PI * p)));
                float e = 0;
                for (Work k : work) e += k.error;
                e /= PARTS;
                if (Float.isNaN(e)) throw new ArithmeticException("Egitim bozuldu (NaN)");
                error = error < 0 ? e : error * 0.98f + e * 0.02f;
                if (!listener.progress(step + 1, steps, error)) break;
            }
        } finally {
            pool.shutdown();
        }
    }

    private float[] field(float t, int gw, int gh) {
        int n = gw * gh;
        float[][] act = buffers(n);
        for (int y = 0; y < gh; y++) {
            for (int x = 0; x < gw; x++) {
                features(x / (gw - 1f), y / (gh - 1f), t, act[0], (y * gw + x) * IN);
            }
        }
        forward(act, n);
        return act[5];
    }

    /** Ogrenilen hareketi resme uygular. t: 0..1, strength: hareket gucu. */
    public void warp(Frame image, float t, float strength, int[] argb) {
        int gw = 33, gh = 33;
        float[] now = field(t, gw, gh), zero = field(0, gw, gh);
        for (int i = 0; i < now.length; i++) now[i] = (now[i] - zero[i]) * SCALE * strength;
        float[] s = new float[9];
        for (int y = 0; y < image.h; y++) {
            float ny = y / (image.h - 1f), gy = ny * (gh - 1);
            int y0 = Math.min(gh - 2, (int) gy);
            float fy = gy - y0;
            for (int x = 0; x < image.w; x++) {
                float nx = x / (image.w - 1f), gx = nx * (gw - 1);
                int x0 = Math.min(gw - 2, (int) gx);
                float fx = gx - x0;
                int a = (y0 * gw + x0) * 2, c = a + gw * 2;
                float u = (now[a] * (1 - fx) + now[a + 2] * fx) * (1 - fy)
                        + (now[c] * (1 - fx) + now[c + 2] * fx) * fy;
                float v = (now[a + 1] * (1 - fx) + now[a + 3] * fx) * (1 - fy)
                        + (now[c + 1] * (1 - fx) + now[c + 3] * fx) * fy;
                image.sample(nx + u, ny + v, s);
                argb[y * image.w + x] = 0xff000000
                        | (Math.round(s[0] * 255) << 16)
                        | (Math.round(s[1] * 255) << 8)
                        | Math.round(s[2] * 255);
            }
        }
    }

    /** Videodaki degisimin yuzde kaci ogrenildi (0..100). -1: videoda hareket yok. */
    public int score(Frame[] video) {
        Frame first = video[0];
        int[] out = new int[first.w * first.h];
        double still = 0, model = 0;
        for (int k = 1; k < video.length; k++) {
            warp(first, k / (video.length - 1f), 1f, out);
            Frame made = Frame.fromArgb(out, first.w, first.h);
            for (int i = 0; i < made.p.length; i++) {
                still += Math.abs(first.p[i] - video[k].p[i]);
                model += Math.abs(made.p[i] - video[k].p[i]);
            }
        }
        double mean = still / ((video.length - 1) * first.p.length);
        if (mean < 0.008) return -1;
        return (int) Math.max(0, Math.round(100 * (1 - model / still)));
    }

    public void save(DataOutputStream o) throws IOException {
        o.writeInt(0x564F4131);
        for (int l = 0; l < 5; l++) {
            for (float f : w[l]) o.writeFloat(f);
            for (float f : b[l]) o.writeFloat(f);
        }
    }

    public static MotionNet load(DataInputStream in) throws IOException {
        if (in.readInt() != 0x564F4131) throw new IOException("Gecersiz model");
        MotionNet n = new MotionNet(1);
        for (int l = 0; l < 5; l++) {
            for (int i = 0; i < n.w[l].length; i++) n.w[l][i] = in.readFloat();
            for (int i = 0; i < n.b[l].length; i++) n.b[l][i] = in.readFloat();
        }
        return n;
    }
}
