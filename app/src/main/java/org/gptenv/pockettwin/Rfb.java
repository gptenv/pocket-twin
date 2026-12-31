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
    private final InputQueue input = new InputQueue("Guest mouse and keyboard");
    private int pointerMask;
    private volatile int frameRate=30;
    private volatile long lastRequestNanos;
    private volatile Machine.Peer socket;
    private volatile boolean closed;
    private volatile DataOutputStream output;
    private volatile Bitmap surface;
    private final ByteBuffer strip = ByteBuffer.allocate(256 * 1024).order(ByteOrder.LITTLE_ENDIAN);
    private final int[] colors = new int[strip.capacity() / 4];
    private static final boolean NATIVE_BLIT;
    static {
        boolean loaded=false;
        try { System.loadLibrary("pocketdisplay");loaded=true; }catch(LinkageError|SecurityException ignored){}
        NATIVE_BLIT=loaded;
    }
    private static native boolean blitNative(Bitmap image,byte[] data,int x,int y,int w,int h);

    Rfb(Machine machine,Screen screen) {
        this.machine = machine;
        this.screen = screen;
    }

    void setFrameRate(int fps) { frameRate=fps>=60?60:30; }

    void run(boolean starting) {
        run(starting,false);
    }

    void run(boolean starting, boolean importing) {
        int tries = starting ? (importing ? (machine.isNative()?1800:90) : 60) : 25;
        boolean retriedDisplay = false;
        String reason = "Waiting for Pocket Twin’s native runtime.";
        for (int i = 0; i < tries && !closed; i++) {
            boolean opened = false;
            boolean attached = false;
            try (Machine.Peer client = machine.displayPeer()) {
                socket = client;
                if (closed) return;
                machine.attachDisplay(client,screen::waiting);
                attached = true;
                screen.waiting("Opening the private QEMU display…");
                DataInputStream in = new DataInputStream(new BufferedInputStream(client.getInputStream(),65536));
                DataOutputStream out = new DataOutputStream(client.getOutputStream());
                negotiate(in,out);
                opened = true;
                input.clear();
                output = out;
                lastRequestNanos=0;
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
                } else if (attached) reason = "QEMU opened the display but the handshake failed.";
                else if (socket != null && socket.isConnected()) reason = "The local runtime did not complete authentication.";
                String error = screen.launchError();
                if (error != null) { screen.report(error); return; }
                if (i == 5 && !opened && !machine.isNative()) screen.waiting(reason + " Retrying…");
                try { Thread.sleep(400); }
                catch (InterruptedException ex) { Thread.currentThread().interrupt(); return; }
            } finally { output = null; }
        }
        if (!closed) screen.report(reason + "\nCheck the VM status, then tap Reconnect. "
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
        boolean resized = false, changed=false;
        for (int i = in.readUnsignedShort(); i > 0; i--) {
            int x = in.readUnsignedShort(), y = in.readUnsignedShort();
            int w = in.readUnsignedShort(), h = in.readUnsignedShort();
            int encoding = in.readInt();
            if (encoding == -223) { resize(w,h); resized = true; continue; }
            if (encoding != 0 || x+w > surface.getWidth() || y+h > surface.getHeight()) throw new IOException();
            if (w == 0 || h == 0) continue;
            changed=true;
            for (int row = 0; row < h;) {
                int rows = Math.min(h-row,colors.length / w);
                int n = rows*w;
                in.readFully(strip.array(),0,n*4);
                synchronized (surface) {
                    if(!NATIVE_BLIT || !blitNative(surface,strip.array(),x,y+row,w,rows)) {
                        strip.asIntBuffer().get(colors,0,n);
                        for(int p=0;p<n;p++)colors[p]|=0xff000000;
                        surface.setPixels(colors,0,w,x,y+row,w,rows);
                    }
                }
                row += rows;
            }
        }
        if(changed || resized) screen.frame(surface);
        // A continuously changing VM can otherwise flood the loopback socket,
        // decoder and GPU presenter. Do not throttle input, only frame requests.
        long remaining=1_000_000_000L/frameRate-(System.nanoTime()-lastRequestNanos);
        if(remaining>0) {
            try { Thread.sleep(remaining/1_000_000L,(int)(remaining%1_000_000L)); }
            catch(InterruptedException ex) { Thread.currentThread().interrupt(); throw new IOException(ex); }
        }
        request(!resized);
    }

    private synchronized void request(boolean incremental) throws IOException {
        DataOutputStream out = output;
        if (out == null || closed) return;
        int w = surface.getWidth(), h = surface.getHeight();
        lastRequestNanos=System.nanoTime();
        out.write(new byte[]{3,(byte)(incremental ? 1 : 0),0,0,0,0,
                (byte)(w>>>8),(byte)w,(byte)(h>>>8),(byte)h});
    }

    // Called from the UI. Serialize the request with pointer and key writes
    // and never block the Android main thread on a stalled guest.
    void refresh() {
        DataOutputStream stream=output;
        if(stream==null || closed)return;
        input.offer(4096,()->{
            try {
                synchronized(Rfb.this) {
                    if(output==stream && !closed) request(false);
                }
            } catch(IOException e) { if(output==stream)disconnect(); }
        });
    }

    private void send(byte[] packet) { send(packet,0); }

    private void send(byte[] packet,int group) {
        DataOutputStream stream = output;
        if (closed || stream == null) return;
        if (!input.offer(group,() -> {
            try {
                synchronized (Rfb.this) {
                    if (output == stream && !closed) stream.write(packet);
                }
            } catch (IOException e) { if (output == stream) disconnect(); }
        })) disconnect();
    }

    void pointer(int x,int y,boolean down) {
        pointer(x,y,down?1:0);
    }
    void pointer(int x,int y,int mask) {
        int group = pointerMask == mask ? 1+mask : 0;
        pointerMask = mask;
        send(new byte[]{5,(byte)mask,(byte)(x>>>8),(byte)x,(byte)(y>>>8),(byte)y},group);
    }
    void wheel(int x,int y,int steps) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        int wheel=steps>0?8:16;
        for (int i=0;i<Math.min(12,Math.abs(steps));i++) {
            byte[] packet={5,(byte)(pointerMask|wheel),(byte)(x>>>8),(byte)x,(byte)(y>>>8),(byte)y,
                    5,(byte)pointerMask,(byte)(x>>>8),(byte)x,(byte)(y>>>8),(byte)y};
            bytes.write(packet,0,packet.length);
        }
        send(bytes.toByteArray());
    }

    private static void key(ByteArrayOutputStream stream,int symbol,boolean press) {
        byte[] packet = {4,(byte)(press ? 1 : 0),0,0,(byte)(symbol>>>24),(byte)(symbol>>>16),
                (byte)(symbol>>>8),(byte)symbol};
        stream.write(packet,0,packet.length);
    }

    private static void typed(ByteArrayOutputStream stream,int sym) {
        String upper = "~!@#$%^&*()_+{}|:\"<>?";
        String lower =  "`1234567890-=[]\\;',./";
        int index = upper.indexOf(sym);
        boolean shift = index >= 0 || (sym >= 'A' && sym <= 'Z');
        if (index >= 0) sym = lower.charAt(index);
        if (shift) key(stream,0xffe1,true);
        sym = sym >= 'A' && sym <= 'Z' ? sym + 32 : sym;
        key(stream,sym,true); key(stream,sym,false);
        if (shift) key(stream,0xffe1,false);
    }
    static byte[] tapPacket(int sym,int... modifiers) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        for(int modifier:modifiers) key(bytes,modifier,true);
        typed(bytes,sym);
        for(int i=modifiers.length-1;i>=0;i--) key(bytes,modifiers[i],false);
        return bytes.toByteArray();
    }
    static byte[] textPacket(String value,int... modifiers) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        for (int i=0;i<value.length();i++) {
            char c=value.charAt(i);
            if (c=='\n') c=0xff0d;
            else if (c=='\t') c=0xff09;
            if(i==0) for(int modifier:modifiers) key(bytes,modifier,true);
            typed(bytes,c);
            if(i==0) for(int j=modifiers.length-1;j>=0;j--) key(bytes,modifiers[j],false);
        }
        return bytes.toByteArray();
    }
    static byte[] keyPacket(int symbol,boolean pressed) {
        ByteArrayOutputStream bytes=new ByteArrayOutputStream();
        key(bytes,symbol,pressed);
        return bytes.toByteArray();
    }
    void tap(int sym) { send(tapPacket(sym)); }
    void text(String value) { send(textPacket(value)); }
    void keyEvent(int symbol,boolean pressed) { send(keyPacket(symbol,pressed)); }
    void shortcut(int modifier,int symbol) { send(tapPacket(symbol,modifier)); }
    void keys(byte[] packet) { send(packet); }

    private void disconnect() {
        Machine.Peer client = socket;
        try { if (client != null) client.close(); }
        catch (IOException ignored) {}
    }
    @Override public void close() {
        closed = true;
        disconnect();
        input.close();
    }
}
