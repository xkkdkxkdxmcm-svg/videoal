package com.videoal.app;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.MediaController;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.VideoView;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;

public class MainActivity extends Activity {
    private static final int PICK_VIDEO = 1, PICK_PHOTO = 2;

    // Ekran donse de kaybolmayan durum
    private static MotionNet net;
    private static MotionNet.Frame[] clip;
    private static Bitmap photo;
    private static File result;
    private static volatile boolean busy, training, stop, newResult;
    private static volatile String status = "1) 5 saniyelik bir video secin.";

    private final Handler ui = new Handler(Looper.getMainLooper());
    private TextView text;
    private Button train;
    private SeekBar strength;
    private ImageView preview;
    private VideoView player;

    private interface Job {
        void run() throws Exception;
    }

    private final Runnable refresh = new Runnable() {
        public void run() {
            text.setText(status);
            train.setText(training ? "Durdur" : "2) Egit");
            preview.setImageBitmap(photo);
            if (busy) getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            else getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            if (newResult && result != null) {
                newResult = false;
                player.setVideoPath(result.getPath());
                player.start();
            }
            ui.postDelayed(this, 400);
        }
    };

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(14);
        root.setPadding(pad, pad, pad, pad);
        root.setBackgroundColor(Color.rgb(18, 18, 22));

        text = new TextView(this);
        text.setTextColor(Color.WHITE);
        text.setTextSize(15);
        root.addView(text);

        add(root, "1) Video sec", new View.OnClickListener() {
            public void onClick(View v) {
                if (!busy) pick("video/*", PICK_VIDEO);
            }
        });
        train = add(root, "2) Egit", new View.OnClickListener() {
            public void onClick(View v) {
                if (training) stop = true;
                else startTraining();
            }
        });
        add(root, "Ogrendigini goster (videonun ilk karesi)", new View.OnClickListener() {
            public void onClick(View v) {
                showLearned();
            }
        });
        add(root, "3) Fotograf sec", new View.OnClickListener() {
            public void onClick(View v) {
                if (!busy) pick("image/*", PICK_PHOTO);
            }
        });

        TextView label = new TextView(this);
        label.setTextColor(Color.LTGRAY);
        label.setText("Hareket gucu (orta = videodaki kadar)");
        root.addView(label);
        strength = new SeekBar(this);
        strength.setMax(200);
        strength.setProgress(100);
        root.addView(strength);

        add(root, "4) OLUSTUR", new View.OnClickListener() {
            public void onClick(View v) {
                generate();
            }
        });

        preview = new ImageView(this);
        preview.setAdjustViewBounds(true);
        root.addView(preview, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(200)));

        player = new VideoView(this);
        MediaController controls = new MediaController(this);
        controls.setAnchorView(player);
        player.setMediaController(controls);
        root.addView(player, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(320)));

        ScrollView scroll = new ScrollView(this);
        scroll.addView(root);
        setContentView(scroll);

        if (net == null && modelFile().exists()) {
            try {
                DataInputStream in = new DataInputStream(
                        new BufferedInputStream(new FileInputStream(modelFile())));
                try {
                    net = MotionNet.load(in);
                } finally {
                    in.close();
                }
                status = "Kayitli model yuklendi. Fotograf secip OLUSTUR'a basabilirsiniz.";
            } catch (Exception e) {
                status = "Model okunamadi: " + e.getMessage();
            }
        }
    }

    private File modelFile() {
        return new File(getFilesDir(), "model.bin");
    }

    @Override
    protected void onResume() {
        super.onResume();
        ui.post(refresh);
    }

    @Override
    protected void onPause() {
        super.onPause();
        ui.removeCallbacks(refresh);
    }

    private void background(final Job job) {
        busy = true;
        new Thread(new Runnable() {
            public void run() {
                try {
                    job.run();
                } catch (Throwable e) {
                    status = "Hata: " + e.getMessage() + " (" + e.getClass().getSimpleName() + ")";
                } finally {
                    busy = false;
                    training = false;
                }
            }
        }).start();
    }

    private void pick(String type, int code) {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType(type);
        startActivityForResult(i, code);
    }

    @Override
    protected void onActivityResult(final int request, int code, Intent data) {
        super.onActivityResult(request, code, data);
        if (code != RESULT_OK || data == null || data.getData() == null || busy) return;
        final Uri uri = data.getData();
        final Context app = getApplicationContext();
        status = "Okunuyor...";
        background(new Job() {
            public void run() throws Exception {
                if (request == PICK_VIDEO) {
                    clip = Video.loadClip(app, uri);
                    status = "Video hazir. 2) Egit'e basin.";
                } else {
                    photo = Video.loadPhoto(app, uri);
                    status = net == null ? "Fotograf hazir. Once video ile egitin."
                            : "Fotograf hazir. 4) OLUSTUR'a basin.";
                }
            }
        });
    }

    private void startTraining() {
        if (busy) return;
        if (clip == null) {
            status = "Once video secin.";
            return;
        }
        stop = false;
        training = true;
        status = "Egitim hazirlaniyor...";
        final File file = modelFile();
        final MotionNet.Frame[] video = clip;
        background(new Job() {
            public void run() throws Exception {
                final MotionNet fresh = new MotionNet(System.nanoTime());
                int threads = Math.max(1, Math.min(4,
                        Runtime.getRuntime().availableProcessors() - 1));
                final long start = System.currentTimeMillis();
                fresh.train(video, 2500, threads, new MotionNet.Listener() {
                    public boolean progress(int step, int total, float error) {
                        long sec = (System.currentTimeMillis() - start) / 1000;
                        status = "Egitiliyor: " + step + "/" + total + "\nHata: "
                                + String.format(java.util.Locale.US, "%.4f", error)
                                + "\nGecen: " + sec + " sn, kalan yaklasik: "
                                + (sec * (total - step) / step) + " sn";
                        return !stop;
                    }
                });
                net = fresh;
                DataOutputStream o = new DataOutputStream(
                        new BufferedOutputStream(new FileOutputStream(file)));
                try {
                    net.save(o);
                } finally {
                    o.close();
                }
                status = "Olculuyor...";
                int score = net.score(video);
                status = "Egitim bitti. Agirlik: " + net.weightCount() + "\n"
                        + (score < 0 ? "Videoda neredeyse hareket yok."
                        : "Videodaki degisimin %" + score + " kadari ogrenildi.")
                        + "\nSimdi 3) Fotograf secin.";
            }
        });
    }

    private void showLearned() {
        if (busy) return;
        if (net == null || clip == null) {
            status = "Once video secip egitin.";
            return;
        }
        MotionNet.Frame f = clip[0];
        // ilk kareyi video boyutunun 4 kati olarak (16'nin kati) ciz
        int w = Math.max(160, f.w * 4 / 16 * 16), h = Math.max(160, f.h * 4 / 16 * 16);
        int[] px = new int[f.w * f.h];
        for (int i = 0; i < px.length; i++) {
            px[i] = Color.rgb(Math.round(f.p[i * 3] * 255), Math.round(f.p[i * 3 + 1] * 255),
                    Math.round(f.p[i * 3 + 2] * 255));
        }
        Bitmap small = Bitmap.createBitmap(px, f.w, f.h, Bitmap.Config.ARGB_8888);
        make(Bitmap.createScaledBitmap(small, w, h, true), 1f, false);
    }

    private void generate() {
        if (busy) return;
        if (net == null) {
            status = "Once video secip egitin.";
        } else if (photo == null) {
            status = "Once fotograf secin.";
        } else {
            make(photo, strength.getProgress() / 100f, true);
        }
    }

    private void make(final Bitmap image, final float power, final boolean gallery) {
        final Context app = getApplicationContext();
        status = "Video olusturuluyor...";
        background(new Job() {
            public void run() throws Exception {
                File file = new File(app.getCacheDir(),
                        "sonuc_" + System.currentTimeMillis() + ".mp4");
                Video.encode(net, image, power, file, new Video.Progress() {
                    public void frame(int done) {
                        status = "Video olusturuluyor: " + done + "/" + Video.FRAMES;
                    }
                });
                if (gallery) Video.saveToGallery(app, file);
                if (result != null) result.delete();
                result = file;
                newResult = true;
                status = gallery ? "Hazir! Galeri > Movies/Videoal klasorune kaydedildi."
                        : "Agin ogrendigi hareket asagida oynuyor.";
            }
        });
    }

    private Button add(LinearLayout root, String title, View.OnClickListener listener) {
        Button b = new Button(this);
        b.setText(title);
        b.setAllCaps(false);
        b.setOnClickListener(listener);
        root.addView(b);
        return b;
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
