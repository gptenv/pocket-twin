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
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

final class Machine {
    static final String PERMISSION = "com.termux.permission.RUN_COMMAND";
    private static final String CALL = "com.termux.RUN_COMMAND";
    private static final SecureRandom RNG = new SecureRandom();
    private final int port;
    private final byte[] key;

    Machine(int port,byte[] key) {
        this.port = port;
        this.key = key.clone();
    }

    Machine(Context context) {
        SharedPreferences prefs = context.getSharedPreferences("console",Context.MODE_PRIVATE);
        String secret = prefs.getString("secret",null);
        if (secret == null) {
            key = new byte[32];
            RNG.nextBytes(key);
            port = 32000 + RNG.nextInt(29000);
            prefs.edit().putInt("port",port).putString("secret",
                    Base64.encodeToString(key,Base64.NO_WRAP)).apply();
        } else {
            key = Base64.decode(secret,Base64.NO_WRAP);
            port = prefs.getInt("port",0);
        }
    }

    void start(Context c,String boot,int ram,boolean online) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (InputStream script = c.getAssets().open("vm.py")) {
            byte[] buf = new byte[4096];
            int read;
            while ((read = script.read(buf)) != -1) bytes.write(buf,0,read);
        }
        StringBuilder token = new StringBuilder();
        for (byte b : key) token.append(String.format(java.util.Locale.US,"%02x",b & 255));
        String[] arguments = {"-c",bytes.toString("UTF-8"),Integer.toString(port),
                boot,Integer.toString(ram),online ? "on" : "off"};
        Intent request = new Intent(CALL).setClassName("com.termux","com.termux.app.RunCommandService")
                .putExtra(CALL+"_PATH","/data/data/com.termux/files/usr/bin/python")
                .putExtra(CALL+"_ARGUMENTS",arguments)
                .putExtra(CALL+"_STDIN",token.toString() + "\n")
                .putExtra(CALL+"_WORKDIR","/data/data/com.termux/files/home")
                .putExtra(CALL+"_BACKGROUND",true);
        if (c.startService(request) == null) throw new IOException("Termux unavailable");
    }

    static final class Rejected extends IOException {
        Rejected(String reason) { super(reason); }
    }

    String status() throws IOException {
        try (Socket socket = new Socket()) {
            attach(socket,'S');
            DataInputStream input = new DataInputStream(socket.getInputStream());
            char arch = (char)input.readUnsignedByte();
            char net = (char)input.readUnsignedByte();
            if ((arch != 'A' && arch != 'X') || (net != '0' && net != '1')) throw new IOException();
            return (arch == 'A' ? "ARM64" : "x86-64") + (net == '1' ? " · NAT on" : " · Offline");
        }
    }

    String bootProgress() throws IOException {
        try (Socket socket = new Socket()) {
            attach(socket,'B');
            switch (socket.getInputStream().read()) {
                case 'F': return "Starting firmware";
                case 'K': return "Starting the ARM64 kernel";
                case 'I': return "Loading Android services";
                case 'A': return "Unpacking Android system components. First boot takes several minutes.";
                case 'Z': return "Starting the Android runtime";
                case 'G': return "Starting the guest display service";
                case 'C': return "Preparing Android apps. The screen can stay dark for several minutes.";
                case 'U': return "Loading Android interface resources";
                case 'R': return "Android is restarting its app process";
                default: return "";
            }
        }
    }

    // The runtime hands the authenticated display socket to QEMU directly.
    void attach(Socket socket,char command) throws IOException {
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
        StringBuilder result = new StringBuilder();
        while (result.length() < 512) {
            int next = in.readUnsignedByte();
            if (next == 10) break;
            result.append((char)next);
        }
        if (!"OK".equals(result.toString())) throw new Rejected(result.toString());
    }
}
