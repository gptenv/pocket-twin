package org.gptenv.pockettwin;

import android.graphics.Bitmap;
import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;

/** A small RFB 3.8 client for the private QEMU display. Only raw pixels and resize. */
final class Rfb implements Closeable {
    interface Screen {
        void frame(Bitmap bitmap);
        void report(String message);
        default void waiting(String message) {}
        default String launchError() { return null; }
    }
    private final Screen screen;
    private final Machine machine;
    private final ExecutorService input = Executors.newSingleThreadExecutor();
    private volatile Socket socket;
    private volatile boolean closed;
    private volatile DataOutputStream output;
    private Bitmap surface;
    private final ByteBuffer strip = ByteBuffer.allocate(256 * 1024).order(ByteOrder.LITTLE_ENDIAN);
    private final int[] colors = new int[strip.capacity() / 4];

    Rfb(Machine machine,Screen screen) {
        this.machine = machine;
        this.screen = screen;
    }

    void run(boolean starting) {
        run(starting,false);
    }

    void run(boolean starting, boolean importing) {
        int tries = starting ? (importing ? 90 : 60) : 25;
        boolean retriedDisplay = false;
        String reason = "Cannot reach the Pocket Twin runtime in Termux.";
        for (int i = 0; i < tries && !closed; i++) {
            boolean opened = false;
            boolean attached = false;
            try (Socket client = new Socket()) {
                socket = client;
                if (closed) return;
                machine.attach(client,'V',screen::waiting);
                attached = true;
                screen.waiting("Connected to Termux. Opening the QEMU display…");
                DataInputStream in = new DataInputStream(new BufferedInputStream(client.getInputStream(),65536));
                DataOutputStream out = new DataOutputStream(client.getOutputStream());
                negotiate(in,out);
                opened = true;
                output = out;
                request(false);
                client.setSoTimeout(30000);
                update(in);
                client.setSoTimeout(0);
                while (!closed) update(in);
                return;
            } catch (Machine.Rejected e) {
                screen.report(e.getMessage()); return;
            } catch (IOException | IllegalArgumentException e) {
                output = null;
                if (closed) return;
                if (opened) {
                    if (retriedDisplay) {
                        screen.report("The display disconnected again. Tap Reconnect to check the guest.");
                        return;
                    }
                    // Also lets the runtime report an exit signal after a live guest disappears.
                    retriedDisplay = true;
                    screen.waiting("Display interrupted. Reconnecting…");
                    tries = i + 6;
                    reason = "The display disconnected and the runtime stopped answering.";
                } else if (attached) reason = "Termux answered but the QEMU display handshake failed.";
                else if (socket != null && socket.isConnected()) reason = "The local runtime did not complete authentication.";
                String error = screen.launchError();
                if (error != null) { screen.report(error); return; }
                if (i == 5 && !opened) screen.waiting(reason + " Retrying…");
                try { Thread.sleep(400); }
                catch (InterruptedException ex) { Thread.currentThread().interrupt(); return; }
            } finally { output = null; }
        }
        if (!closed) screen.report(reason + "\nCheck ~/.pocket-twin/latest.log, then tap Reconnect. "
                + "If the guest is off, choose Leave and start it from Virtual machine.");
    }

    private void negotiate(DataInputStream in,DataOutputStream out) throws IOException {
        byte[] version = "RFB 003.008\n".getBytes(StandardCharsets.US_ASCII);
        byte[] actual = new byte[12];
        in.readFully(actual);
        if (!Arrays.equals(version,actual)) throw new Machine.Rejected("Expected QEMU RFB 3.8.");
        out.write(version);
        boolean local = false;
        for (int i = in.readUnsignedByte(); i > 0; --i) if (in.readUnsignedByte() == 1) local = true;
        if (!local) throw new Machine.Rejected("Unsupported display authentication.");
        out.writeByte(1);
        if (in.readInt() != 0) throw new IOException();
        out.writeByte(1);
        resize(in.readUnsignedShort(),in.readUnsignedShort());
        in.readFully(new byte[16]);
        discardText(in);
        out.write(new byte[]{0,0,0,0,32,24,0,1,0,-1,0,-1,0,-1,16,8,0,0,0,0});
        out.writeInt(0x02000002); // SetEncodings, two entries
        out.writeInt(0);
        out.writeInt(-223);
    }

    private void resize(int width,int height) throws IOException {
        if (width < 1 || height < 1 || width > 4096 || height > 4096 || width * height > 8388608)
            throw new Machine.Rejected("Unsupported display dimensions.");
        surface = Bitmap.createBitmap(width,height,Bitmap.Config.ARGB_8888);
    }
    private void discardText(DataInputStream in) throws IOException {
        int len = in.readInt();
        if (len < 0 || len > 1024 * 1024) throw new IOException();
        while (len > 0) {
            int n = Math.min(len,strip.capacity());
            in.readFully(strip.array(),0,n);
            len -= n;
        }
    }

    private void update(DataInputStream in) throws IOException {
        int type = in.readUnsignedByte();
        if (type == 2) return; // bell
        if (type == 3) { in.readFully(new byte[3]); discardText(in); return; }
        if (type != 0) throw new IOException();
        in.readUnsignedByte();
        boolean resized = false;
        for (int i = in.readUnsignedShort(); i > 0; i--) {
            int x = in.readUnsignedShort(), y = in.readUnsignedShort();
            int w = in.readUnsignedShort(), h = in.readUnsignedShort();
            int encoding = in.readInt();
            if (encoding == -223) { resize(w,h); resized = true; continue; }
            if (encoding != 0 || x+w > surface.getWidth() || y+h > surface.getHeight()) throw new IOException();
            if (w == 0 || h == 0) continue;
            for (int row = 0; row < h;) {
                int rows = Math.min(h-row,colors.length / w);
                int n = rows*w;
                in.readFully(strip.array(),0,n*4);
                strip.asIntBuffer().get(colors,0,n);
                for (int p=0; p<n; p++) colors[p] |= 0xff000000;
                synchronized (surface) { surface.setPixels(colors,0,w,x,y+row,w,rows); }
                row += rows;
            }
        }
        screen.frame(surface);
        request(!resized);
    }

    private synchronized void request(boolean incremental) throws IOException {
        DataOutputStream out = output;
        if (out == null || closed) return;
        int w = surface.getWidth(), h = surface.getHeight();
        out.write(new byte[]{3,(byte)(incremental ? 1 : 0),0,0,0,0,
                (byte)(w>>>8),(byte)w,(byte)(h>>>8),(byte)h});
    }

    private void send(byte[] packet) {
        if (closed || output == null) return;
        try {
            input.execute(() -> {
                try {
                    synchronized (Rfb.this) { if (output != null && !closed) output.write(packet); }
                } catch (IOException e) { disconnect(); }
            });
        } catch (RejectedExecutionException ignored) { /* viewer closed */ }
    }

    void pointer(int x,int y,boolean down) {
        send(new byte[]{5,(byte)(down ? 1 : 0),(byte)(x>>>8),(byte)x,(byte)(y>>>8),(byte)y});
    }

    private static void key(ByteArrayOutputStream stream,int symbol,boolean press) {
        byte[] packet = {4,(byte)(press ? 1 : 0),0,0,(byte)(symbol>>>24),(byte)(symbol>>>16),
                (byte)(symbol>>>8),(byte)symbol};
        stream.write(packet,0,packet.length);
    }

    void tap(int sym) {
        ByteArrayOutputStream stream = new ByteArrayOutputStream();
        String upper = "~!@#$%^&*()_+{}|:\"<>?";
        String lower =  "`1234567890-=[]\\;',./";
        int index = upper.indexOf(sym);
        boolean shift = index >= 0 || (sym >= 'A' && sym <= 'Z');
        if (index >= 0) sym = lower.charAt(index);
        if (shift) key(stream,0xffe1,true);
        sym = sym >= 'A' && sym <= 'Z' ? sym + 32 : sym;
        key(stream,sym,true); key(stream,sym,false);
        if (shift) key(stream,0xffe1,false);
        send(stream.toByteArray());
    }

    private void disconnect() {
        Socket client = socket;
        try { if (client != null) client.close(); }
        catch (IOException ignored) {}
    }
    @Override public void close() {
        closed = true;
        disconnect();
        input.shutdownNow();
    }
}
