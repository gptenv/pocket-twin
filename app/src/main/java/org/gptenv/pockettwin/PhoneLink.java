package org.gptenv.pockettwin;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/** One short-lived request from QEMU's guest browser. No telephony permissions or auto-send. */
final class PhoneLink implements Closeable {
    interface Listener {
        void available(String url);
        void draft(boolean sms, String number, String message);
        void ended();
    }
    private static final String PAGE = "<!doctype html><meta charset=utf-8>"
            + "<meta name=viewport content='width=device-width,initial-scale=1'>"
            + "<title>Pocket Twin</title><style>body{background:#0c1318;color:#effafa;"
            + "max-width:30rem;margin:auto;padding:1.3rem;font:17px/1.45 sans-serif}"
            + "input,textarea,button{box-sizing:border-box;width:100%;font:inherit;padding:.8em;"
            + "margin:.4em 0 1em;border:0;border-radius:.6em}button{background:#63e5c0}</style>"
            + "<h2>Galaxy phone</h2><p>Prepare one call or text. Review it on the phone and choose "
            + "your SIM before calling or sending. The guest cannot access replies.</p>"
            + "<form method=post autocomplete=off><label>Phone number<input type=tel required "
            + "maxlength=32 name=number></label><button name=type value=call>Review call</button>"
            + "<label>Text message<textarea maxlength=1000 name=message rows=4></textarea></label>"
            + "<button name=type value=text>Review text</button></form>";
    private volatile ServerSocket server;
    private volatile boolean closed;

    @Override public void close() {
        closed = true;
        ServerSocket local = server;
        if (local != null) try { local.close(); } catch (IOException ignored) {}
    }

    void run(Listener listener) {
        try (ServerSocket local = new ServerSocket(0,4,InetAddress.getByName("127.0.0.1"))) {
            server = local;
            if (closed) return;
            local.setSoTimeout(750);
            String host = "10.0.2.2:" + local.getLocalPort();
            byte[] nonce = new byte[16];
            new SecureRandom().nextBytes(nonce);
            StringBuilder path = new StringBuilder("/");
            for (byte b : nonce) path.append(String.format(Locale.ROOT,"%02x",b & 255));
            long deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(3);
            listener.available("http://" + host + path);
            while (!closed && System.nanoTime() < deadline) {
                try (Socket peer = local.accept()) {
                    peer.setSoTimeout(2500);
                    Map<String,String> values = request(peer,host,path.toString(),deadline);
                    if (values == null || closed || System.nanoTime() >= deadline) continue;
                    String number = values.getOrDefault("number","").replaceAll("[ ()-]","");
                    boolean sms = "text".equals(values.get("type"));
                    String body = values.getOrDefault("message","");
                    if ((!sms && !"call".equals(values.get("type"))) || !number.matches("\\+?[0-9]{3,15}")
                            || body.length() > 1000 || body.indexOf('\0') >= 0) {
                        reply(peer,400,"Check the phone number and message. Return to the form to try again.");
                        continue;
                    }
                    reply(peer,200,"Review the request on the Galaxy. No call or text has been sent.");
                    listener.draft(sms,number,sms ? body : "");
                    return;
                } catch (SocketTimeoutException idle) {
                    // Check for cancellation and expiration.
                } catch (IOException | IllegalArgumentException invalid) {
                    if (local.isClosed()) return;
                }
            }
        } catch (IOException ignored) {}
        if (!closed) listener.ended();
    }

    private static int next(InputStream in,long deadline) throws IOException {
        if (System.nanoTime() >= deadline) throw new IOException();
        int b = in.read();
        if (b < 0) throw new IOException();
        return b;
    }

    private static Map<String,String> request(Socket peer,String host,String path,long deadline) throws IOException {
        InputStream in = new java.io.BufferedInputStream(peer.getInputStream());
        ByteArrayOutputStream headers = new ByteArrayOutputStream();
        int last = 0;
        do {
            if (headers.size() >= 8192) throw new IOException();
            int b = next(in,deadline);
            headers.write(b);
            last = (last << 8) | b;
        } while (last != 0x0d0a0d0a);
        String[] lines = headers.toString("US-ASCII").split("\r\n");
        Map<String,String> fields = new HashMap<>();
        for (int i=1; i<lines.length; i++) {
            int split = lines[i].indexOf(':');
            if (split < 1) throw new IOException();
            String name = lines[i].substring(0,split).toLowerCase(Locale.ROOT);
            if (fields.put(name,lines[i].substring(split+1).trim()) != null) throw new IOException();
        }
        if (!host.equals(fields.get("host")) || fields.containsKey("transfer-encoding")) throw new IOException();
        if (lines[0].equals("GET " + path + " HTTP/1.1")) {
            reply(peer,200,PAGE);
            return null;
        }
        if (!lines[0].equals("POST " + path + " HTTP/1.1")
                || !("http://" + host).equals(fields.get("origin"))
                || !"application/x-www-form-urlencoded".equalsIgnoreCase(fields.get("content-type")))
            throw new IOException();
        int length = Integer.parseInt(fields.getOrDefault("content-length","0"));
        if (length < 1 || length > 14000) throw new IOException();
        byte[] payload = new byte[length];
        for (int i=0; i<length; i++) payload[i] = (byte)next(in,deadline);
        Map<String,String> form = new HashMap<>();
        for (String field : new String(payload, StandardCharsets.US_ASCII).split("&")) {
            String[] pair = field.split("=",2);
            if (pair.length != 2 || form.put(pair[0],URLDecoder.decode(pair[1],"UTF-8")) != null)
                throw new IOException();
        }
        return form;
    }

    private static void reply(Socket socket,int code,String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        String head = "HTTP/1.1 " + (code==200 ? "200 OK" : "400 Bad Request")
                + "\r\nConnection: close\r\nContent-Type: text/html; charset=utf-8\r\n"
                + "X-Content-Type-Options: nosniff\r\nReferrer-Policy: same-origin\r\nCache-Control: no-store\r\n"
                + "Content-Security-Policy: default-src 'none'; style-src 'unsafe-inline'; "
                + "form-action 'self'; frame-ancestors 'none'; base-uri 'none'\r\n"
                + "Content-Length: " + bytes.length + "\r\n\r\n";
        socket.getOutputStream().write(head.getBytes(StandardCharsets.US_ASCII));
        socket.getOutputStream().write(bytes);
    }
}
