package org.gptenv.pockettwin;

import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.os.Bundle;
import java.io.*;
import java.util.*;
import java.util.concurrent.*;
import org.json.JSONObject;

/** Run on the Android emulator with the target APK actually installed. */
public final class NativeSmoke extends Instrumentation {
    @Override public void onCreate(Bundle arguments) {super.onCreate(arguments);start();}
    @Override public void onStart(){
        Bundle result=new Bundle();
        java.lang.Process process=null;
        try{
            Context c=getTargetContext();
            Intent launch=new Intent().putExtra("profile","balanced").putExtra("ram",2048).putExtra("nativeInput",true);
            NativeVm vm=new NativeVm(c,launch);
            java.nio.file.Files.createDirectories(vm.home.toPath());
            java.lang.reflect.Method run=NativeVm.class.getDeclaredMethod("run",String.class,File.class,String[].class);
            run.setAccessible(true);
            String version=(String)run.invoke(vm,"qemu_system_aarch64",vm.home,new String[]{"--version"});
            if(!version.contains("QEMU emulator version"))throw new AssertionError(version);
            android.util.Log.i(NativeVm.TAG,"ANDROID EXEC "+version.trim());
            run.invoke(vm,"qemu_img",vm.home,new String[]{"create","-f","qcow2","smoke.qcow2","16M"});
            run.invoke(vm,"qemu_io",vm.home,new String[]{"-f","qcow2","-c","write -P 0x42 0 512","smoke.qcow2"});
            run.invoke(vm,"qemu_io",vm.home,new String[]{"-f","qcow2","-c","read -P 0x42 0 512","smoke.qcow2"});
            java.lang.reflect.Method assets=NativeVm.class.getDeclaredMethod("assets");
            assets.setAccessible(true);assets.invoke(vm);
            java.lang.reflect.Method command=NativeVm.class.getDeclaredMethod("command",String.class,List.class,File.class);
            command.setAccessible(true);
            List<String> args=Arrays.asList("-L",vm.firmware.getAbsolutePath(),"-machine","virt,gic-version=3","-cpu","cortex-a76",
                "-accel","tcg,thread=multi,tb-size=128","-smp","2","-m","512",
                "-bios",new File(vm.firmware,"edk2-aarch64-code.fd").getAbsolutePath(),"-nodefaults",
                "-device","virtio-gpu-pci,id=pt-screen,xres=720,yres=1280","-device","qemu-xhci",
                "-device","usb-tablet","-device","usb-kbd","-device","virtio-multitouch-pci,display=pt-screen",
                "-device","virtio-keyboard-pci,display=pt-screen","-nic","none","-display","none",
                "-vnc","unix:"+vm.displaySocket.getAbsolutePath(),"-qmp","unix:"+vm.monitorSocket.getAbsolutePath()+",server=on,wait=off",
                "-serial","none","-monitor","none","-audio","none");
            process=((ProcessBuilder)command.invoke(vm,"qemu_system_aarch64",args,vm.home)).start();
            process.getOutputStream().close();
            final java.lang.Process child=process;
            new Thread(()->{try(BufferedReader reader=new BufferedReader(new InputStreamReader(child.getInputStream()))){
                for(String line;(line=reader.readLine())!=null;)android.util.Log.i(NativeVm.TAG,line);
            }catch(IOException ignored){}}).start();
            NativeVm.Qmp qmp=null;
            for(int i=0;i<120&&process.isAlive();i++){
                try{qmp=new NativeVm.Qmp(vm.monitorSocket);break;}catch(IOException ex){Thread.sleep(250);}
            }
            if(qmp==null)throw new AssertionError("QEMU did not start inside the app sandbox");
            java.lang.reflect.Field monitor=NativeVm.class.getDeclaredField("monitor");
            monitor.setAccessible(true);monitor.set(vm,qmp);vm.qemu=process;vm.ready=true;NativeVm.current=vm;
            CompletableFuture<Bitmap> frame=new CompletableFuture<>();
            try(Rfb viewer=new Rfb(new Machine(c),new Rfb.Screen(){
                @Override public void frame(Bitmap bitmap){frame.complete(bitmap);}
                @Override public void report(String message){frame.completeExceptionally(new AssertionError(message));}
            })){
                Thread display=new Thread(()->viewer.run(true,true));display.start();
                Bitmap bitmap=frame.get(90,TimeUnit.SECONDS);
                if(bitmap.getWidth()<1||bitmap.getHeight()<1)throw new AssertionError("Invalid native frame");
                android.util.Log.i(NativeVm.TAG,"DIRECT UNIX FRAME "+bitmap.getWidth()+"x"+bitmap.getHeight());
                NativeInput input=new NativeInput(vm);
                input.mouse(16384,16384,1,0);input.mouse(16384,16384,0,0);
                int[] x=new int[10],y=new int[10];x[0]=12000;y[0]=14000;
                input.contacts(1,x,y);input.contacts(0,x,y);
                input.keys(new byte[]{4,1,0,0,0,0,(byte)0xff,(byte)0x0d,4,0,0,0,0,0,(byte)0xff,(byte)0x0d},false);
                input.close();
                android.util.Log.i(NativeVm.TAG,"DIRECT QMP INPUT "+NativeInput.info(vm));
            }
            qmp.execute("quit",new JSONObject());if(!process.waitFor(10,TimeUnit.SECONDS)||process.exitValue()!=0)throw new AssertionError("Guest quit failed");
            qmp.close();vm.cleanup();NativeVm.current=null;
            result.putString("stream","\nNATIVE_SMOKE_OK\n");finish(-1,result);
        }catch(Throwable e){android.util.Log.e(NativeVm.TAG,"Native smoke failed",e);result.putString("stream","\n"+e+"\n");finish(0,result);}
        finally{if(process!=null&&process.isAlive())process.destroyForcibly();}
    }
}
