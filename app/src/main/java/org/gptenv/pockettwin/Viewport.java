package org.gptenv.pockettwin;

/** Match Vulkan's integer aspect-fit rectangle independently of onDraw(). */
final class Viewport {
    final int left,top,width,height;
    Viewport(int w,int h,int gw,int gh) {
        if (w<=0 || h<=0 || gw<=0 || gh<=0) { left=top=width=height=0; return; }
        if ((long)w*gh>(long)h*gw) {
            width=Math.max(1,(int)((long)h*gw/gh)); height=h;
            left=(w-width)/2; top=0;
        } else {
            width=w; height=Math.max(1,(int)((long)w*gh/gw));
            left=0; top=(h-height)/2;
        }
    }
    boolean contains(float x,float y) {
        return width>0 && height>0 && x>=left && x<left+width && y>=top && y<top+height;
    }
    private static int map(float v,int start,int size,int limit) {
        if (size<=1 || limit<=1) return 0;
        return Math.max(0,Math.min(limit-1,Math.round((v-start)*(limit-1)/(size-1))));
    }
    int x(float value,int limit) { return map(value,left,width,limit); }
    int y(float value,int limit) { return map(value,top,height,limit); }
}
