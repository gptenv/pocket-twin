package org.gptenv.pockettwin;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.Socket;

/** Authenticated, independent QMP touch stream; QEMU releases all contacts on EOF. */
final class TouchChannel implements AutoCloseable {
    interface Listener { void state(boolean available,String reason); }
    private final Socket socket;
    private volatile NativeInput nativeInput;
    private final InputQueue queue = new InputQueue("Guest touch input");
    private final Listener listener;
    private volatile boolean closed, available, connected, androidBridge;
    private int screenWidth, screenHeight;
    private DataInputStream in;
    private DataOutputStream out;
    private int previousMask;
    private int previousButtons;

    TouchChannel(Machine machine,Listener listener) {
        this.listener = listener;
        socket=machine.isNative()?null:new Socket();
        queue.offer(0,() -> {
            try {
                if (closed) return;
                if(machine.isNative()){
                    NativeVm vm=NativeVm.running();
                    if(!vm.ready)throw new IOException("Guest starting");
                    NativeInput input=new NativeInput(vm);nativeInput=input;
                    if(closed){input.close();return;}
                    available=vm.nativeInput;connected=true;
                    listener.state(available,"");return;
                }
                machine.attach(socket,'I');
                socket.setSoTimeout(12000);
                in = new DataInputStream(socket.getInputStream());
                out = new DataOutputStream(socket.getOutputStream());
                int capability=in.readUnsignedByte();
                available=capability=='1'; androidBridge=capability=='2';
                connected = true;
                if (!closed) listener.state(available,available || androidBridge?"":"Guest has no virtual touchscreen. Using mouse.");
            } catch (IOException ex) {
                fail("Updated input runtime unavailable. Shut down the guest and restart it to activate the new input devices.");
            }
        });
    }
    boolean available() { return available && !closed; }
    boolean androidBridge() { return androidBridge && connected(); }
    void dimensions(int w,int h) {
        if (!androidBridge() || w<=0 || h<=0 || w>8192 || h>8192 || (w==screenWidth && h==screenHeight)) return;
        screenWidth=w; screenHeight=h;
        queue.offer(0,()->{
            try {
                if(closed)return;
                out.writeByte(20); out.writeShort(w); out.writeShort(h);
                if(in.readUnsignedByte()!='1')fail("Guest dimensions rejected.");
            } catch(IOException ex){fail("Guest controls disconnected.");}
        });
    }
    boolean connected() { return connected && !closed; }

    boolean keys(byte[] events,boolean compatibility) {
        if (!connected()) return false;
        if (events.length==0 || events.length%8!=0) return false;
        if (!queue.offer(0,()->{
            try {
                NativeInput nativeChannel=nativeInput;
                if(nativeChannel!=null){if(!closed)nativeChannel.keys(events,compatibility);return;}
                for(int offset=0;offset<events.length && !closed;) {
                    int size=Math.min(32*8,events.length-offset);
                    out.writeByte(compatibility?19:18);
                    out.writeShort(size/8);
                    out.write(events,offset,size);
                    if(in.readUnsignedByte()!='1') {
                        fail("Guest keyboard input rejected. Try the compatibility keyboard and reconnect.");
                        return;
                    }
                    offset+=size;
                }
            } catch(IOException ex) {fail("Guest keyboard disconnected. Reconnect.");}
        })) fail("Keyboard input stalled. Reconnect.");
        return true;
    }
    boolean navigation(int command) {
        if (!connected || closed) return false;
        return queue.offer(0,() -> {
            try {
                if (closed) return;
                if(nativeInput!=null){nativeInput.navigation(command);return;}
                out.writeByte(command);
                if (in.readUnsignedByte()!= '1')
                    fail("Guest input device is not ready. Reconnect after boot.");
            } catch (IOException ex) { fail("Guest input disconnected. Reconnect."); }
        });
    }
    boolean mouse(int x,int y,int buttons,int wheel) {
        if (!connected || closed) return false;
        byte[] packet={(byte)17,(byte)buttons,(byte)(x>>>8),(byte)x,(byte)(y>>>8),(byte)y,(byte)wheel};
        int group=wheel==0 && previousButtons==buttons ? 2048+buttons : 0;
        previousButtons=buttons;
        if (!queue.offer(group,()->{
            try {
                if(closed)return;
                if(nativeInput!=null){nativeInput.mouse(x,y,buttons,wheel);return;}
                out.write(packet);
                if(in.readUnsignedByte()!='1')fail("Guest mouse unavailable. Reconnect after boot.");
            } catch(IOException ex){fail("Guest mouse disconnected. Reconnect.");}
        })) fail("Mouse input stalled. Reconnect.");
        return true;
    }

    /** Each bit is a stable guest slot. x/y contain normalized 0..32767 coordinates. */
    void contacts(int mask,int[] x,int[] y) {
        if (!available()) return;
        mask &= 1023;
        byte[] frame = new byte[1+Integer.bitCount(mask)*5];
        frame[0] = (byte)Integer.bitCount(mask);
        int p=1;
        for (int slot=0;slot<10;slot++) if ((mask & (1<<slot)) != 0) {
            frame[p++]=(byte)slot;
            frame[p++]=(byte)(x[slot]>>>8); frame[p++]=(byte)x[slot];
            frame[p++]=(byte)(y[slot]>>>8); frame[p++]=(byte)y[slot];
        }
        int group = mask != 0 && previousMask == mask ? 1+mask : 0;
        previousMask = mask;
        if (!queue.offer(group,() -> {
            try {
                if (closed) return;
                if(nativeInput!=null){
                    int[] cx=new int[10],cy=new int[10];int cm=0;
                    for(int at=1;at<frame.length;at+=5){int slot=frame[at]&255;cm|=1<<slot;
                        cx[slot]=((frame[at+1]&255)<<8)|(frame[at+2]&255);cy[slot]=((frame[at+3]&255)<<8)|(frame[at+4]&255);}
                    nativeInput.contacts(cm,cx,cy);return;
                }
                out.write(frame);
                if (in.readUnsignedByte()!='1')
                    fail("Guest touchscreen driver is not ready. Use Mouse in the menu, or reconnect after Android boots.");
            } catch (IOException ex) { fail("Touch connection interrupted. Reconnect to restore multitouch."); }
        })) fail("Touch input stalled. Reconnect to restore multitouch.");
    }
    private void fail(String reason) {
        if (closed) return;
        close();
        listener.state(false,reason);
    }
    @Override public void close() {
        closed=true; available=false; connected=false;
        if(socket!=null)try { socket.close(); } catch (IOException ignored) {}
        NativeInput n=nativeInput;if(n!=null)new Thread(n::close,"Release guest input").start();
        queue.close();
    }
}
