package org.gptenv.pockettwin;

import android.graphics.Bitmap;
import java.net.Socket;
import java.util.HexFormat;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

public final class ConsoleCheck {
    // The firmware splash cannot pass this slow optional check of the pinned guest.
    private static void bootAndroid(Machine machine) throws Exception {
        java.util.concurrent.atomic.AtomicReference<Bitmap> last = new java.util.concurrent.atomic.AtomicReference<>();
        CompletableFuture<String> failure = new CompletableFuture<>();
        try (Rfb viewer = new Rfb(machine,new Rfb.Screen() {
            @Override public void report(String reason) { failure.complete(reason); }
            @Override public void frame(Bitmap bitmap) { last.set(bitmap); }
        })) {
            Thread io = new Thread(() -> viewer.run(true,true));
            io.setDaemon(true);
            io.start();
            String previous = null;
            int visibleSince = -1;
            for (int i=0; i<600; i++) {
                Thread.sleep(2000);
                if (failure.isDone()) throw new AssertionError(failure.get());
                Bitmap b = last.get();
                if (b == null) continue;
                String phase = machine.bootProgress();
                if (!phase.equals(previous)) System.out.println("Boot stage " + (phase.isEmpty() ? "complete" : phase));
                previous = phase;
                if (!phase.isEmpty()) continue;
                synchronized (b) {
                    long visible = java.util.Arrays.stream(b.pixels).filter(p -> (p&0xffffff)!=0).count();
                    // The untouched wallpaper is teal. Look for high-contrast UI over it.
                    long bright = java.util.Arrays.stream(b.pixels).filter(p -> (p&0xe0e0e0)==0xe0e0e0).count();
                    String path = System.getenv("POCKET_TWIN_SCREENSHOT");
                    if (path != null && i%3==0) {
                        java.awt.image.BufferedImage image = new java.awt.image.BufferedImage(
                            b.getWidth(),b.getHeight(),java.awt.image.BufferedImage.TYPE_INT_RGB);
                        image.setRGB(0,0,b.getWidth(),b.getHeight(),b.pixels,0,b.getWidth());
                        javax.imageio.ImageIO.write(image,"png",new java.io.File(path));
                    }
                    if (visible < b.pixels.length/5 || bright < 150 ||
                            java.util.Arrays.stream(b.pixels).distinct().limit(16).count()<16) {
                        visibleSince = -1;
                        continue;
                    }
                    if (visibleSince < 0) visibleSince=i;
                    if (i-visibleSince >= 10 && i%3==0) {
                        System.out.println("Android booted with " + visible + " non-black pixels and " + bright + " bright pixels.");
                        return;
                    }
                }
            }
            throw new AssertionError("Android did not finish booting with a visible interface");
        }
    }

    private static void connect(Machine machine, boolean starting, boolean importing) throws Exception {
        CompletableFuture<String> ready = new CompletableFuture<>();
        try (Rfb viewer = new Rfb(machine,new Rfb.Screen() {
            @Override public void report(String reason) {
                ready.completeExceptionally(new IllegalStateException(reason));
            }
            @Override public void frame(Bitmap bitmap) {
                if (bitmap.painted) ready.complete(bitmap.getWidth()+"x"+bitmap.getHeight());
            }
        })) {
            Thread io = new Thread(() -> viewer.run(starting,importing));
            io.setDaemon(true);
            io.start();
            System.out.println("Received non-black QEMU framebuffer " + ready.get(importing ? 200 : 24,TimeUnit.SECONDS));
            viewer.tap(0xff52);
            viewer.pointer(12,14,true);
            viewer.pointer(12,14,false);
            Thread.sleep(100);
        }
    }
    public static void main(String[] args) throws Exception {
        Machine machine = new Machine(Integer.parseInt(args[0]),
                HexFormat.of().parseHex(System.getenv("CHECK_KEY")));
        boolean fullBoot = args.length > 4 && Boolean.parseBoolean(args[4]);
        if (fullBoot) bootAndroid(machine);
        else connect(machine,true,Boolean.parseBoolean(args[3]));
        String expected = args[1].equals("arm64") ? "ARM64" : "x86-64";
        expected += args[2].equals("on") ? " · NAT on" : " · Offline";
        if (!expected.equals(machine.status())) throw new AssertionError("Wrong guest or network");
        if (!fullBoot && args[1].equals("arm64") != machine.bootProgress().equals("Starting firmware"))
            throw new AssertionError("Unexpected boot progress for blank disk");
        Thread.sleep(350);
        connect(machine,false,false);
        try (Socket socket = new Socket()) { machine.attach(socket,'Q'); }
    }
}
