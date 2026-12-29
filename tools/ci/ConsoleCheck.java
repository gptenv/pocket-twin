package org.gptenv.pockettwin;

import android.graphics.Bitmap;
import java.net.Socket;
import java.util.HexFormat;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

public final class ConsoleCheck {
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
        connect(machine,true,Boolean.parseBoolean(args[3]));
        String expected = args[1].equals("arm64") ? "ARM64" : "x86-64";
        expected += args[2].equals("on") ? " · NAT on" : " · Offline";
        if (!expected.equals(machine.status())) throw new AssertionError("Wrong guest or network");
        if (args[1].equals("arm64") != machine.bootProgress().equals("Starting firmware"))
            throw new AssertionError("Unexpected boot progress for blank disk");
        Thread.sleep(350);
        connect(machine,false,false);
        try (Socket socket = new Socket()) { machine.attach(socket,'Q'); }
    }
}
