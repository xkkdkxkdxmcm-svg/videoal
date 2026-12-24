package com.videoal.app;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Matrix;
import android.media.ExifInterface;
import android.media.Image;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.MediaMetadataRetriever;
import android.media.MediaMuxer;
import android.net.Uri;
import android.provider.MediaStore;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;

/** Video okuma, fotograf okuma, MP4 yazma ve galeriye kaydetme. */
public final class Video {
    static final int FPS = 20, FRAMES = 100; // 5 saniye

    /** Videonun ilk 5 saniyesinden 40 kare alir. */
    static MotionNet.Frame[] loadClip(Context context, Uri uri) throws Exception {
        MediaMetadataRetriever r = new MediaMetadataRetriever();
        try {
            r.setDataSource(context, uri);
            String d = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
            long ms = d == null ? 5000 : Math.min(5000, Long.parseLong(d));
            if (ms < 300) throw new IOException("Video cok kisa");
            MotionNet.Frame[] frames = new MotionNet.Frame[40];
            int w = 0, h = 0;
            for (int i = 0; i < frames.length; i++) {
                long us = (ms - 50) * 1000L * i / (frames.length - 1);
                Bitmap bmp = r.getFrameAtTime(us, MediaMetadataRetriever.OPTION_CLOSEST);
                if (bmp == null) {
                    if (i == 0) throw new IOException("Video karesi okunamadi");
                    frames[i] = frames[i - 1];
                    continue;
                }
                if (i == 0) {
                    float s = 128f / Math.max(bmp.getWidth(), bmp.getHeight());
                    w = Math.max(32, Math.round(bmp.getWidth() * s));
                    h = Math.max(32, Math.round(bmp.getHeight() * s));
                }
                Bitmap soft = bmp.copy(Bitmap.Config.ARGB_8888, false);
                Bitmap small = Bitmap.createScaledBitmap(soft, w, h, true);
                int[] px = new int[w * h];
                small.getPixels(px, 0, w, 0, 0, w, h);
                frames[i] = MotionNet.Frame.fromArgb(px, w, h);
            }
            return frames;
        } finally {
            r.release();
        }
    }

    /** Fotografi donme bilgisine gore duzeltip en fazla 640 piksele kucultur. */
    static Bitmap loadPhoto(Context context, Uri uri) throws IOException {
        File copy = new File(context.getCacheDir(), "foto.tmp");
        InputStream in = context.getContentResolver().openInputStream(uri);
        if (in == null) throw new IOException("Fotograf acilamadi");
        OutputStream out = new FileOutputStream(copy);
        try {
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        } finally {
            out.close();
            in.close();
        }
        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(copy.getPath(), o);
        int sample = 1;
        while (Math.max(o.outWidth, o.outHeight) / (sample * 2) >= 640) sample *= 2;
        o = new BitmapFactory.Options();
        o.inSampleSize = sample;
        o.inPreferredConfig = Bitmap.Config.ARGB_8888;
        Bitmap bmp = BitmapFactory.decodeFile(copy.getPath(), o);
        if (bmp == null) throw new IOException("Fotograf okunamadi");
        int rot = new ExifInterface(copy.getPath()).getAttributeInt(
                ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL);
        Matrix m = new Matrix();
        if (rot == ExifInterface.ORIENTATION_ROTATE_90) m.postRotate(90);
        if (rot == ExifInterface.ORIENTATION_ROTATE_180) m.postRotate(180);
        if (rot == ExifInterface.ORIENTATION_ROTATE_270) m.postRotate(270);
        bmp = Bitmap.createBitmap(bmp, 0, 0, bmp.getWidth(), bmp.getHeight(), m, true);
        float s = Math.min(1f, 640f / Math.max(bmp.getWidth(), bmp.getHeight()));
        int w = Math.max(160, Math.round(bmp.getWidth() * s / 16f) * 16);
        int h = Math.max(160, Math.round(bmp.getHeight() * s / 16f) * 16);
        return Bitmap.createScaledBitmap(bmp, w, h, true);
    }

    public interface Progress {
        void frame(int done);
    }

    /** Agin urettigi kareleri H.264 MP4 olarak yazar. */
    static void encode(MotionNet net, Bitmap photo, float strength, File file, Progress progress)
            throws Exception {
        int w = photo.getWidth(), h = photo.getHeight();
        int[] px = new int[w * h];
        photo.getPixels(px, 0, w, 0, 0, w, h);
        MotionNet.Frame image = MotionNet.Frame.fromArgb(px, w, h);
        int[] out = new int[w * h];

        MediaFormat f = MediaFormat.createVideoFormat("video/avc", w, h);
        f.setInteger(MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible);
        f.setInteger(MediaFormat.KEY_BIT_RATE, 4000000);
        f.setInteger(MediaFormat.KEY_FRAME_RATE, FPS);
        f.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
        MediaCodec codec = MediaCodec.createEncoderByType("video/avc");
        MediaMuxer muxer = null;
        try {
            codec.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            codec.start();
            muxer = new MediaMuxer(file.getPath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            int track = -1, sent = 0;
            boolean ended = false, done = false;
            long deadline = System.currentTimeMillis() + 120000;
            while (!done) {
                if (System.currentTimeMillis() > deadline) {
                    throw new IOException("Video kodlayici yanit vermiyor");
                }
                if (!ended) {
                    int in = codec.dequeueInputBuffer(10000);
                    if (in >= 0) {
                        if (sent < FRAMES) {
                            net.warp(image, sent / (FRAMES - 1f), strength, out);
                            fill(codec.getInputImage(in), out, w, h);
                            codec.queueInputBuffer(in, 0, w * h * 3 / 2,
                                    sent * 1000000L / FPS, 0);
                            sent++;
                            progress.frame(sent);
                            deadline = System.currentTimeMillis() + 120000;
                        } else {
                            codec.queueInputBuffer(in, 0, 0, sent * 1000000L / FPS,
                                    MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            ended = true;
                        }
                    }
                }
                int o = codec.dequeueOutputBuffer(info, 10000);
                if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    track = muxer.addTrack(codec.getOutputFormat());
                    muxer.start();
                } else if (o >= 0) {
                    ByteBuffer data = codec.getOutputBuffer(o);
                    boolean config = (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0;
                    if (!config && info.size > 0 && track >= 0) {
                        data.position(info.offset);
                        data.limit(info.offset + info.size);
                        muxer.writeSampleData(track, data, info);
                    }
                    done = (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                    codec.releaseOutputBuffer(o, false);
                }
            }
            muxer.stop();
        } finally {
            codec.release();
            if (muxer != null) muxer.release();
        }
    }

    /** RGB kareyi kodlayicinin YUV duzlemlerine yazar. */
    private static void fill(Image img, int[] argb, int w, int h) {
        Image.Plane[] p = img.getPlanes();
        ByteBuffer yb = p[0].getBuffer(), ub = p[1].getBuffer(), vb = p[2].getBuffer();
        int yr = p[0].getRowStride(), ys = p[0].getPixelStride();
        int ur = p[1].getRowStride(), us = p[1].getPixelStride();
        int vr = p[2].getRowStride(), vs = p[2].getPixelStride();
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                int c = argb[y * w + x];
                int r = (c >> 16) & 255, g = (c >> 8) & 255, b = c & 255;
                yb.put(y * yr + x * ys, (byte) (((66 * r + 129 * g + 25 * b + 128) >> 8) + 16));
                if ((x & 1) == 0 && (y & 1) == 0) {
                    int u = ((-38 * r - 74 * g + 112 * b + 128) >> 8) + 128;
                    int v = ((112 * r - 94 * g - 18 * b + 128) >> 8) + 128;
                    ub.put((y / 2) * ur + (x / 2) * us, (byte) u);
                    vb.put((y / 2) * vr + (x / 2) * vs, (byte) v);
                }
            }
        }
    }

    /** MP4 dosyasini Galeri'de Movies/Videoal klasorune kopyalar. */
    static void saveToGallery(Context context, File file) throws IOException {
        ContentResolver cr = context.getContentResolver();
        ContentValues v = new ContentValues();
        v.put("_display_name", "videoal_" + System.currentTimeMillis() + ".mp4");
        v.put("mime_type", "video/mp4");
        v.put("relative_path", "Movies/Videoal");
        v.put("is_pending", 1);
        Uri uri = cr.insert(MediaStore.Video.Media.getContentUri("external_primary"), v);
        if (uri == null) throw new IOException("Galeriye eklenemedi");
        InputStream in = new FileInputStream(file);
        OutputStream out = cr.openOutputStream(uri);
        try {
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        } finally {
            in.close();
            if (out != null) out.close();
        }
        ContentValues ready = new ContentValues();
        ready.put("is_pending", 0);
        cr.update(uri, ready, null, null);
    }
}
