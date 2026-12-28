package org.gptenv.pockettwin;

import android.graphics.Bitmap;
import java.net.Socket;
import java.util.HexFormat;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

public final class ConsoleCheck {
    private static void connect(Machine machine, boolean starting) throws Exception {
        CompletableFuture<String> ready = new CompletableFuture<>();
        try (Rfb viewer = new Rfb(machine,new Rfb.Screen() {
            @Override public void report(String reason) {
                ready.completeExceptionally(new IllegalStateException(reason));
            }
            @Override public void frame(Bitmap bitmap) {
                if (bitmap.painted) ready.complete(bitmap.getWidth()+"x"+bitmap.getHeight());
            }
        })) {
            Thread io = new Thread(() -> viewer.run(starting));
            io.setDaemon(true);
            io.start();
            System.out.println("Received non-black QEMU framebuffer " + ready.get(24,TimeUnit.SECONDS));
            viewer.tap(0xff52);
            viewer.pointer(12,14,true);
            viewer.pointer(12,14,false);
            Thread.sleep(100);
        }
    }
    public static void main(String[] args) throws Exception {
        Machine machine = new Machine(Integer.parseInt(args[0]),
                HexFormat.of().parseHex(System.getenv("CHECK_KEY")));
        connect(machine,true);
        Thread.sleep(350);
        connect(machine,false);
        try (Socket socket = new Socket()) { machine.attach(socket,'Q'); }
    }
}
