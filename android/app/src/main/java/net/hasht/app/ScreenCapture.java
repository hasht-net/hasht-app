package net.hasht.app;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.media.projection.MediaProjection;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.util.DisplayMetrics;
import android.view.Display;

import androidx.annotation.Nullable;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;

/**
 * Turns a MediaProjection into a stream of JPEG frames for the page.
 *
 * The WebView has no getDisplayMedia, so the page can't capture the screen
 * itself; it rebuilds a video track from these frames instead. JPEG keeps
 * each message small enough to cross into the page at call frame rates. The
 * virtual display is sized to the share's resolution, so the system does the
 * scaling and frames arrive ready to compress.
 */
final class ScreenCapture {

    interface Sink {
        /** On the capture thread. Return false to drop the frame (the page is behind). */
        boolean frame(byte[] jpeg);

        /** The system ended the projection: the user stopped it, or another app took over. */
        void stopped();
    }

    private static final int JPEG_QUALITY = 70;
    /** A static screen produces no frames; repeat the last one so late joiners get a picture. */
    private static final long REPEAT_MS = 1000;

    private final Context context;
    private final MediaProjection projection;
    private final int maxLong;
    private final int maxShort;
    private final long frameIntervalMs;
    private final Sink sink;

    private final HandlerThread thread = new HandlerThread("ScreenCapture");
    private Handler handler;
    @Nullable private VirtualDisplay display;
    @Nullable private ImageReader reader;
    @Nullable private DisplayManager.DisplayListener displayListener;
    private int width;
    private int height;
    private int densityDpi;

    private Bitmap padded;
    private ByteBuffer scratch;
    private final ByteArrayOutputStream jpeg = new ByteArrayOutputStream();
    @Nullable private byte[] last;
    private long lastSentAt;
    private boolean released;

    private final Runnable repeat = new Runnable() {
        @Override
        public void run() {
            if (released) return;
            if (last != null && SystemClock.uptimeMillis() - lastSentAt >= REPEAT_MS) send(last);
            handler.postDelayed(this, REPEAT_MS);
        }
    };

    ScreenCapture(Context context, MediaProjection projection, int maxWidth, int maxHeight, int frameRate, Sink sink) {
        this.context = context.getApplicationContext();
        this.projection = projection;
        this.maxLong = Math.max(maxWidth, maxHeight);
        this.maxShort = Math.min(maxWidth, maxHeight);
        this.frameIntervalMs = 1000L / Math.max(1, Math.min(frameRate, 30));
        this.sink = sink;
    }

    int width() { return width; }

    int height() { return height; }

    void start() {
        thread.start();
        handler = new Handler(thread.getLooper());
        // Android 14 refuses createVirtualDisplay without a registered callback.
        projection.registerCallback(new MediaProjection.Callback() {
            @Override
            public void onStop() {
                if (released) return;
                release();
                sink.stopped();
            }

            @Override
            public void onCapturedContentResize(int w, int h) {
                // 14+: the shared surface changed size — rotation, or a single
                // app chosen instead of the whole screen.
                resize(w, h);
            }
        }, handler);

        DisplayMetrics metrics = context.getResources().getDisplayMetrics();
        densityDpi = metrics.densityDpi;
        int[] source = displaySize();
        fit(source[0], source[1]);
        reader = newReader();
        display = projection.createVirtualDisplay("hasht-screen-share", width, height, densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, reader.getSurface(), null, handler);

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            // Before 14 there's no resize callback; rotation is the only change.
            DisplayManager manager = context.getSystemService(DisplayManager.class);
            displayListener = new DisplayManager.DisplayListener() {
                @Override public void onDisplayAdded(int id) {}
                @Override public void onDisplayRemoved(int id) {}
                @Override public void onDisplayChanged(int id) {
                    if (id != Display.DEFAULT_DISPLAY) return;
                    int[] size = displaySize();
                    resize(size[0], size[1]);
                }
            };
            manager.registerDisplayListener(displayListener, handler);
        }
        handler.postDelayed(repeat, REPEAT_MS);
    }

    /** Safe from any thread, and more than once. */
    void stop() {
        if (handler == null) return;
        handler.post(() -> {
            if (released) return;
            release();
            projection.stop();
        });
    }

    private void release() {
        released = true;
        handler.removeCallbacks(repeat);
        if (displayListener != null) {
            context.getSystemService(DisplayManager.class).unregisterDisplayListener(displayListener);
            displayListener = null;
        }
        if (display != null) display.release();
        display = null;
        if (reader != null) reader.close();
        reader = null;
        last = null;
        thread.quitSafely();
    }

    private int[] displaySize() {
        Display main = context.getSystemService(DisplayManager.class).getDisplay(Display.DEFAULT_DISPLAY);
        DisplayMetrics real = new DisplayMetrics();
        main.getRealMetrics(real);
        return new int[] { real.widthPixels, real.heightPixels };
    }

    /** Within the share's resolution in either orientation, never upscaled. */
    private void fit(int sourceWidth, int sourceHeight) {
        boolean landscape = sourceWidth >= sourceHeight;
        int longSide = landscape ? sourceWidth : sourceHeight;
        int shortSide = landscape ? sourceHeight : sourceWidth;
        double scale = Math.min(1.0, Math.min((double) maxLong / longSide, (double) maxShort / shortSide));
        // Multiples of 16 keep ImageReader rows unpadded on most devices, and
        // encoders want even sizes regardless.
        width = Math.max(16, (int) (sourceWidth * scale) / 16 * 16);
        height = Math.max(16, (int) (sourceHeight * scale) / 2 * 2);
    }

    private ImageReader newReader() {
        ImageReader next = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2);
        next.setOnImageAvailableListener(this::onImage, handler);
        return next;
    }

    private void resize(int sourceWidth, int sourceHeight) {
        if (released || display == null || sourceWidth <= 0 || sourceHeight <= 0) return;
        int oldWidth = width;
        int oldHeight = height;
        fit(sourceWidth, sourceHeight);
        if (width == oldWidth && height == oldHeight) return;
        ImageReader old = reader;
        reader = newReader();
        display.resize(width, height, densityDpi);
        display.setSurface(reader.getSurface());
        if (old != null) old.close();
        last = null;
    }

    private void onImage(ImageReader source) {
        if (released || source != reader) return;
        Image image;
        try {
            image = source.acquireLatestImage();
        } catch (IllegalStateException e) {
            return;
        }
        if (image == null) return;
        try {
            if (SystemClock.uptimeMillis() - lastSentAt < frameIntervalMs) return;
            byte[] frame = compress(image);
            last = frame;
            send(frame);
        } finally {
            image.close();
        }
    }

    private void send(byte[] frame) {
        if (sink.frame(frame)) lastSentAt = SystemClock.uptimeMillis();
    }

    private byte[] compress(Image image) {
        Image.Plane plane = image.getPlanes()[0];
        int w = image.getWidth();
        int h = image.getHeight();
        int rowPixels = plane.getRowStride() / plane.getPixelStride();
        if (padded == null || padded.getWidth() != rowPixels || padded.getHeight() != h) {
            padded = Bitmap.createBitmap(rowPixels, h, Bitmap.Config.ARGB_8888);
            scratch = ByteBuffer.allocateDirect(rowPixels * h * 4);
        }
        ByteBuffer pixels = plane.getBuffer();
        // The last row may be cut short of its stride, leaving the buffer
        // smaller than the bitmap expects.
        if (pixels.remaining() < scratch.capacity()) {
            scratch.clear();
            scratch.put(pixels);
            scratch.rewind();
            pixels = scratch;
        }
        padded.copyPixelsFromBuffer(pixels);
        Bitmap frame = rowPixels == w ? padded : Bitmap.createBitmap(padded, 0, 0, w, h);
        jpeg.reset();
        frame.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, jpeg);
        if (frame != padded) frame.recycle();
        return jpeg.toByteArray();
    }
}
