package org.gptenv.pockettwin;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.net.Socket;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

final class InputCheck {
    static void units() throws Exception {
        Viewport portrait=new Viewport(400,900,720,1280);
        if (portrait.left!=0 || portrait.top!=94 || portrait.width!=400 || portrait.height!=711
                || portrait.contains(200,93) || !portrait.contains(0,94)
                || portrait.x(399,720)!=719 || portrait.y(804,1280)!=1279)
            throw new AssertionError("Portrait fit/edge");
        Viewport landscape=new Viewport(1000,500,720,1280);
        if (landscape.left!=359 || landscape.width!=281 || landscape.height!=500
                || landscape.x(-12,32768)!=0 || landscape.y(999,32768)!=32767)
            throw new AssertionError("Landscape fit/clamp");
        if (new Viewport(0,0,720,1280).contains(0,0)) throw new AssertionError("Empty viewport");
        // Freeze one writer, then verify that only adjacent moves are
        // superseded. Both fingers' down/up barriers retain their ordering.
        CountDownLatch entered=new CountDownLatch(1), unblock=new CountDownLatch(1), finished=new CountDownLatch(1);
        List<Integer> order=new ArrayList<>();
        try(InputQueue q=new InputQueue("Input test")) {
            q.offer(0,()->{entered.countDown();try{unblock.await();}catch(InterruptedException e){throw new AssertionError(e);}});
            if(!entered.await(3,TimeUnit.SECONDS))throw new AssertionError("Writer did not start");
            q.offer(0,()->order.add(1));
            for(int i=2;i<100;i++){final int n=i;q.offer(1,()->order.add(n));}
            q.offer(0,()->order.add(100));
            q.offer(2,()->order.add(101));
            q.offer(2,()->order.add(102));
            q.offer(0,()->order.add(103));
            q.offer(0,finished::countDown);
            unblock.countDown();
            if(!finished.await(3,TimeUnit.SECONDS) || !order.equals(List.of(1,99,100,102,103)))
                throw new AssertionError("Pointer transitions lost "+order);
        }
        System.out.println("Aspect-fit coordinates and coalesced input ordering passed.");
    }
    private static void send(DataInputStream in,DataOutputStream out,int... values) throws Exception {
        for(int value:values)out.writeByte(value);
        out.flush();
        if(in.readUnsignedByte()!='1')throw new AssertionError("QEMU input command rejected");
    }
    static void device(Machine machine) throws Exception {
        try(Socket socket=new Socket()) {
            machine.attach(socket,'T');
            DataInputStream in=new DataInputStream(socket.getInputStream());
            DataOutputStream out=new DataOutputStream(socket.getOutputStream());
            int cap=in.readUnsignedByte();
            if(cap=='1') {
                send(in,out,1,0,0x10,0,0x20,0);
                send(in,out,2,0,0x10,0,0x20,0,1,0x50,0,0x60,0);
                send(in,out,2,0,0x08,0,0x10,0,1,0x60,0,0x70,0);
                send(in,out,1,1,0x60,0,0x70,0);
                send(in,out,0);
                // Close with a contact held. The runtime must release it on EOF.
                send(in,out,1,2,0x20,0,0x30,0);
                System.out.println("QEMU accepted independent two-finger contacts and releases");
            } else if(cap!='0') throw new AssertionError("Invalid capability");
            send(in,out,11);send(in,out,12);send(in,out,13);
            // Explicit mouse selection and coordinates, press/release and wheel.
            send(in,out,17,1,0x20,0,0x30,0,0);
            send(in,out,17,0,0x20,0,0x30,0,1);
        }
        Thread.sleep(250);
        try(Socket socket=new Socket()) {
            machine.attach(socket,'T');
            DataInputStream in=new DataInputStream(socket.getInputStream());
            int cap=in.readUnsignedByte();
            if(cap=='1') send(in,new DataOutputStream(socket.getOutputStream()),0);
        }
        System.out.println("QEMU input channel, navigation, mouse and reconnect passed.");
    }
}
