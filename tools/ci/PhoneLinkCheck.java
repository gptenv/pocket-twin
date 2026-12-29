package org.gptenv.pockettwin;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.*;

public final class PhoneLinkCheck {
    private static String submit(URI url,String path,String body) throws IOException {
        try (Socket socket = new Socket("127.0.0.1",url.getPort())) {
            socket.setSoTimeout(4000);
            String header = (body == null ? "GET " : "POST ") + path
                    + " HTTP/1.1\r\nHost: " + url.getAuthority()
                    + "\r\nOrigin: http://" + url.getAuthority()
                    + "\r\nContent-Type: application/x-www-form-urlencoded"
                    + "\r\nContent-Length: " + (body == null ? 0 : body.length()) + "\r\n\r\n";
            socket.getOutputStream().write((header+(body==null?"":body)).getBytes(StandardCharsets.US_ASCII));
            return new String(socket.getInputStream().readAllBytes(),StandardCharsets.UTF_8);
        }
    }

    private static void verify(boolean sms) throws Exception {
        CompletableFuture<URI> address = new CompletableFuture<>();
        CompletableFuture<String> received = new CompletableFuture<>();
        try (PhoneLink handler = new PhoneLink()) {
            Thread worker = new Thread(() -> handler.run(new PhoneLink.Listener() {
                public void available(String url) { address.complete(URI.create(url)); }
                public void ended() { received.complete("expired"); }
                public void draft(boolean text,String number,String message) {
                    received.complete(text+"|"+number+"|"+message);
                }
            }));
            worker.setDaemon(true);
            worker.start();
            URI url = address.get(5,TimeUnit.SECONDS);
            if (!submit(url,url.getPath(),null).contains("<form")) throw new AssertionError("No form");
            String body = "number=%2B1+613+555-0105&message=Hello+%26+%C3%A9&type="+(sms?"text":"call");
            try {
                if (submit(url,"/not-the-link",body).contains("200 OK")) throw new AssertionError("Wrong link");
            } catch (SocketException expected) {}
            if (!submit(url,url.getPath(),"type=call&number=*123%23").contains("400 Bad Request"))
                throw new AssertionError("Service code accepted");
            if (received.isDone()) throw new AssertionError("Unsolicited request reached host");
            if (!submit(url,url.getPath(),body).contains("200 OK")) throw new AssertionError("Rejected draft");
            String want = sms ? "true|+16135550105|Hello & é" : "false|+16135550105|";
            if (!want.equals(received.get(3,TimeUnit.SECONDS))) throw new AssertionError("Wrong draft");
            worker.join(2000);
            if (worker.isAlive()) throw new AssertionError("Listener reused after request");
        }
    }

    public static void main(String[] args) throws Exception {
        verify(true);
        verify(false);
        System.out.println("Phone and text draft checks passed. No device or carrier used.");
    }
}
