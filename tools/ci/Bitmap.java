// Host-only stand-in for a pixel buffer. Never included in the Android app.
package android.graphics;

public final class Bitmap {
    public enum Config { ARGB_8888 }
    private final int w,h;
    public volatile boolean painted;

    private Bitmap(int w,int h) { this.w = w; this.h = h; }
    public int getWidth() { return w; }
    public int getHeight() { return h; }
    public static Bitmap createBitmap(int w,int h,Config c) { return new Bitmap(w,h); }
    public void setPixels(int[] data,int offset,int stride,int x,int y,int width,int height) {
        if (x<0 || y<0 || x+width>w || y+height>h || width>stride
                || offset+stride*(height-1)+width>data.length) throw new AssertionError("Invalid blit");
        for (int i = offset; i < offset+width*height; i++)
            if ((data[i]&0xffffff) != 0) { painted = true; break; }
    }
}
