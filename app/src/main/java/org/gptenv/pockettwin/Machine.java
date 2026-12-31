package org.gptenv.pockettwin;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.util.Base64;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.function.Consumer;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

final class Machine {
    private final boolean nativeMode;
    private static final SecureRandom RNG = new SecureRandom();
    private final int port;
    private final byte[] key;

    Machine(int port,byte[] key) {
        this.port = port;
        this.key = key.clone();
        nativeMode=false;
    }

    Machine(Context context) {
        nativeMode=true;
        port=0;key=new byte[0];
    }
    boolean isNative() { return nativeMode; }
    static final class Peer implements java.io.Closeable {
        final Socket tcp;
        final android.net.LocalSocket local;
        Peer(boolean nativeMode) {
            tcp=nativeMode?null:new Socket();
            local=nativeMode?new android.net.LocalSocket():null;
        }
        InputStream getInputStream() throws IOException { return local!=null?local.getInputStream():tcp.getInputStream(); }
        OutputStream getOutputStream() throws IOException { return local!=null?local.getOutputStream():tcp.getOutputStream(); }
        void setSoTimeout(int ms) throws IOException { if(local!=null)local.setSoTimeout(ms);else tcp.setSoTimeout(ms); }
        boolean isConnected(){return local!=null?local.isConnected():tcp.isConnected();}
        @Override public void close() throws IOException {if(local!=null)local.close();else tcp.close();}
    }
    Peer displayPeer(){return new Peer(nativeMode);}
    void attachDisplay(Peer peer,Consumer<String> waiting) throws IOException {
        if(!nativeMode){attach(peer.tcp,'V',waiting);return;}
        NativeVm vm=NativeVm.running();
        if(!vm.ready){if(waiting!=null)waiting.accept(vm.stage);throw new java.net.ConnectException("Guest starting");}
        peer.local.connect(new android.net.LocalSocketAddress(vm.displaySocket.getAbsolutePath(),
                android.net.LocalSocketAddress.Namespace.FILESYSTEM));
        peer.setSoTimeout(30000);
    }
    void power(char command) throws IOException {
        if(nativeMode){NativeVm.running().power(command=='Q');return;}
        try(Socket s=new Socket()){attach(s,command);}
    }
    void start(Context c,android.net.Uri image,int ram,boolean online,String profile,boolean autoAccel,boolean nativeInput) throws IOException {
        if(NativeVm.current!=null)throw new IOException("A guest is already starting or running");
        NativeVm.lastError=null;
        Intent intent=new Intent(c,NativeVmService.class).setData(image)
            .putExtra("ram",ram).putExtra("online",online).putExtra("profile",profile)
            .putExtra("hardware",autoAccel).putExtra("nativeInput",nativeInput);
        if(c.startForegroundService(intent)==null)throw new IOException("Could not start the native VM service");
    }

    static final class Rejected extends IOException {
        Rejected(String reason) { super(reason); }
    }

    String status() throws IOException {
        if(nativeMode){NativeVm vm=NativeVm.running();return "ARM64"+(vm.online?" · NAT on":" · Offline");}
        try (Socket socket = new Socket()) {
            attach(socket,'S');
            DataInputStream input = new DataInputStream(socket.getInputStream());
            char arch = (char)input.readUnsignedByte();
            char net = (char)input.readUnsignedByte();
            if ((arch != 'A' && arch != 'X') || (net != '0' && net != '1')) throw new IOException();
            return (arch == 'A' ? "ARM64" : "x86-64") + (net == '1' ? " · NAT on" : " · Offline");
        }
    }

    String inputInfo() throws IOException { return nativeMode?NativeInput.info(NativeVm.running()):info('D'); }
    String performanceInfo() throws IOException { return nativeMode?NativeVm.running().performance():info('E'); }
    private String info(char command) throws IOException {
        try(Socket socket=new Socket()) {
            attach(socket,command);
            ByteArrayOutputStream bytes=new ByteArrayOutputStream();
            InputStream in=socket.getInputStream();
            for(int ch;(ch=in.read())!=-1 && ch!=10;) {
                if(bytes.size()>=256) throw new IOException("Invalid performance response");
                bytes.write(ch);
            }
            return bytes.toString("UTF-8");
        }
    }

    String bootProgress() throws IOException {
        int stage;
        if(nativeMode)stage=NativeVm.running().phase;
        else try(Socket socket=new Socket()){attach(socket,'B');stage=socket.getInputStream().read();}
        switch(stage){
                case 'P': return "Guest kernel panic. Shut down the guest and use display recovery.";
                case 'F': return "Starting firmware";
                case 'K': return "Starting the ARM64 kernel";
                case 'I': return "Loading Android services";
                case 'A': return "Unpacking Android system components. First boot takes several minutes.";
                case 'Z': return "Starting the Android runtime";
                case 'G': return "Starting the guest display service";
                case 'C': return "Preparing Android apps. The screen can stay dark for several minutes.";
                case 'U': return "Loading Android interface resources";
                case 'R': return "Android is restarting its app process";
                case 'D': case '-': return "";
                default: throw new IOException("Unknown guest boot stage");
        }
    }

    void attach(Socket socket,char command) throws IOException {
        attach(socket,command,null);
    }

    void attach(Socket socket,char command,Consumer<String> waiting) throws IOException {
        socket.connect(new InetSocketAddress("127.0.0.1",port),1200);
        socket.setSoTimeout(6000);
        socket.setTcpNoDelay(true);
        DataInputStream in = new DataInputStream(socket.getInputStream());
        OutputStream out = socket.getOutputStream();
        byte[] server = new byte[32], request = new byte[33], proof = new byte[32];
        in.readFully(server);
        RNG.nextBytes(request);
        request[0] = (byte)command;
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key,"HmacSHA256"));
            mac.update("client".getBytes(StandardCharsets.US_ASCII));
            mac.update(server);
            out.write(request);
            out.write(mac.doFinal(request));
            in.readFully(proof);
            mac.update("server".getBytes(StandardCharsets.US_ASCII));
            mac.update(server);
            if (!MessageDigest.isEqual(proof,mac.doFinal(request)))
                throw new Rejected("The local console didn’t authenticate.");
        } catch (GeneralSecurityException e) { throw new IOException(e); }
        // Termux can now acknowledge the launch before the disk import finishes.
        // A silent connection still times out even when the import is slow.
        String previous = "";
        while (true) {
            ByteArrayOutputStream line = new ByteArrayOutputStream();
            int next;
            while ((next = in.readUnsignedByte()) != 10) {
                if (line.size() >= 1024) throw new Rejected("Invalid runtime response.");
                line.write(next);
            }
            String result = line.toString("UTF-8");
            if (result.equals("OK")) return;
            if (command != 'V' || !result.startsWith("WAIT ")) throw new Rejected(result);
            if (waiting != null && !result.equals(previous)) waiting.accept(result.substring(5));
            previous = result;
        }
    }
}
