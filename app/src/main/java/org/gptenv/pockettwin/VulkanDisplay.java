package org.gptenv.pockettwin;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.SurfaceTexture;
import android.os.Handler;
import android.os.HandlerThread;
import android.view.Surface;
import android.view.TextureView;

/** Host GPU presentation. The same decoded bitmap is always available for Canvas. */
final class VulkanDisplay extends TextureView implements TextureView.SurfaceTextureListener {
    interface Listener {
        void ready(boolean active);
        void fallback();
    }
    private static native long create(Surface surface,int width,int height);
    private static native boolean stage(long handle,Bitmap pixels);
    private static native boolean render(long handle);
    private static native void destroy(long handle);

    private final HandlerThread thread = new HandlerThread("VM Vulkan presenter");
    private final Handler worker;
    private final Listener listener;
    private volatile Bitmap latest;
    private volatile int generation;
    private boolean attached, stopped, active;
    // Only accessed on the render thread.
    private long handle;
    private int epoch;
    private final Runnable draw = this::drawNext;
    private final Runnable deadline = this::timeout;

    VulkanDisplay(Context context,Listener listener) {
        super(context);
        System.loadLibrary("pocketdisplay");
        this.listener = listener;
        setOpaque(true);
        thread.start();
        worker = new Handler(thread.getLooper());
        setSurfaceTextureListener(this);
    }

    void frame(Bitmap bitmap) {
        boolean first = latest == null;
        latest = bitmap;
        if (bitmap == null) { removeCallbacks(deadline); return; }
        if (attached && !stopped) {
            worker.removeCallbacks(draw);
            worker.post(draw);
            if (first && !active) postDelayed(deadline,8000);
        }
    }

    private void reset() {
        if (handle != 0) destroy(handle);
        handle = 0;
    }

    private void fail(int id) {
        post(() -> {
            if (!stopped && generation == id) listener.fallback();
        });
    }

    private void drawNext() {
        int id = epoch;
        Bitmap bitmap = latest;
        if (bitmap == null || generation != id || handle == 0) return;
        boolean ok;
        synchronized (bitmap) { ok = stage(handle,bitmap); }
        if (!ok || !render(handle)) {
            reset();
            fail(id);
        }
    }

    private void configure(SurfaceTexture texture,int width,int height) {
        if (stopped) return;
        int id = ++generation;
        attached = true;
        active = false;
        listener.ready(false);
        removeCallbacks(deadline);
        Surface surface = new Surface(texture);
        worker.removeCallbacks(draw);
        worker.post(() -> {
            try {
                reset();
                if (generation != id) return;
                epoch = id;
                handle = create(surface,width,height);
                if (handle == 0) fail(id);
                else drawNext();
            } finally { surface.release(); }
        });
        if (latest != null) postDelayed(deadline,8000);
    }

    private void timeout() {
        if (!stopped && attached && !active && latest != null) listener.fallback();
    }

    @Override public void onSurfaceTextureAvailable(SurfaceTexture surface,int w,int h) {
        configure(surface,w,h);
    }

    @Override public void onSurfaceTextureSizeChanged(SurfaceTexture surface,int w,int h) {
        configure(surface,w,h);
    }

    @Override public void onSurfaceTextureUpdated(SurfaceTexture surface) {
        if (!active && attached && !stopped) {
            active = true;
            removeCallbacks(deadline);
            listener.ready(true);
        }
    }

    @Override public boolean onSurfaceTextureDestroyed(SurfaceTexture surface) {
        attached = false;
        active = false;
        ++generation;
        removeCallbacks(deadline);
        if (!stopped) listener.ready(false);
        worker.removeCallbacks(draw);
        if (!worker.post(() -> { reset(); surface.release(); })) return true;
        return false;
    }

    void stop() {
        stopped = true;
        ++generation;
        latest = null;
        removeCallbacks(deadline);
        worker.removeCallbacks(draw);
        worker.post(this::reset);
        thread.quitSafely();
    }
}
