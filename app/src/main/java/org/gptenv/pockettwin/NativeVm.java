package org.gptenv.pockettwin;

import android.app.ActivityManager;
import android.content.Context;
import android.content.Intent;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.net.Uri;
import android.os.Process;
import android.os.StatFs;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import org.json.*;

/** App-owned guest lifecycle. All CPU translation and device emulation run in native QEMU. */
final class NativeVm {
    static final String ZIP_HASH="0368b4352f31998647d48e1ddb6a907ac455fa4167751993f562070e669791a4";
    private static final String SYSTEM_HASH="39a5f985757bf53b02198e97f13b69f85e4f9b99b0e11b8e3156251abd647e6b";
    private static final String DATA_HASH="de001102cbc8ff7aa8eb6c69d750cf22b94104935a0de6277ec5f24509927745";
    private static final String BOOT_HASH="06d146c74343a79e8dc6e8127babb1602afd336eed4b692fa0626de13d94b5e1";
    private static final String BOOT_PATCH="ed4dabe7057fced6de929194f43fe131c3dde842345f47d1ab13dbff50619fe7";
    private static final String DISPLAY_HASH="79f8e2a8b99d45842233235c05c2a9fe664e9fe10edff62fb26a8dc3d03f1485";
    private static final String DISPLAY_PATCH="96b6acd9769904bc745cb04c9f835fdde68a5cc2fe14bff1e359c1bea8f911f7";
    static final String TAG="PocketTwinNative";
    static volatile NativeVm current;
    static volatile String lastError;
    private final Context context;
    final File home, disks, firmware, log, monitorSocket, displaySocket;
    private final String lib;
    private final int ram, width, height, cores;
    final boolean online, nativeInput, autoAccel;
    volatile boolean ready, stopping;
    volatile int touchCount, mouseCount, keyCount;
    volatile byte phase='F';
    private volatile String launchDiagnostic;
    volatile String stage="Preparing native VM", accelerator="TCG";
    volatile java.lang.Process qemu;
    private Qmp monitor;
    final Object inputLock=new Object();
    NativeInput inputOwner;
    private int cache=384;
    private final String profile;
    private final Uri image;

    NativeVm(Context context, Intent launch) throws IOException {
        this.context=context.getApplicationContext();
        home=new File(context.getFilesDir(),"vm");
        disks=new File(home,"arm64");
        firmware=new File(home,"firmware");
        log=new File(home,"latest.log");
        monitorSocket=new File(home,"qmp");
        displaySocket=new File(home,"vnc");
        lib=context.getApplicationInfo().nativeLibraryDir;
        profile=launch.getStringExtra("profile");
        ram=launch.getIntExtra("ram",3072);
        online=launch.getBooleanExtra("online",false);
        nativeInput=launch.getBooleanExtra("nativeInput",true);
        autoAccel=launch.getBooleanExtra("hardware",true);
        image=launch.getData();
        if (!Arrays.asList("fast","balanced","parallel","quiet").contains(profile) ||
                ram<2048 || ram>4096 || ram%1024!=0) throw new IOException("Invalid VM options");
        width=("fast".equals(profile)||"quiet".equals(profile))?640:720;
        height=width==640?1136:1280;
        int n="parallel".equals(profile)?6:"quiet".equals(profile)?2:4;
        cores=Math.max(1,Math.min(n,Runtime.getRuntime().availableProcessors()));
    }
    static NativeVm running() throws IOException {
        NativeVm vm=current;
        if(vm==null || vm.stopping)throw new java.net.ConnectException(lastError==null?"No running native guest":lastError);
        return vm;
    }
    private static void mkdir(File path) throws IOException {
        if (!path.isDirectory() && !path.mkdirs())throw new IOException("Could not prepare guest storage");
    }
    static boolean installed(Context c) {
        File disk=new File(c.getFilesDir(),"vm/arm64");
        return new File(disk,"vda-display.qcow2").isFile() && new File(disk,"vda.qcow2").isFile()
            && new File(disk,"vdb.qcow2").isFile() && new File(disk,"machine.uuid").isFile();
    }
    private void note(String message) {
        stage=message;
        android.util.Log.i(TAG,message);
        try (FileWriter w=new FileWriter(log,true)){w.write(message+"\n");}catch(IOException ignored){}
    }
    private String exe(String name) { return new File(lib,"libpt_"+name+".so").getAbsolutePath(); }
    private ProcessBuilder command(String binary, List<String> args, File cwd) {
        List<String> cmd=new ArrayList<>();
        cmd.add(new File(lib,"libptlaunch.so").getAbsolutePath());
        cmd.add(Integer.toString(Process.myPid()));
        cmd.add(exe(binary));
        cmd.addAll(args);
        ProcessBuilder p=new ProcessBuilder(cmd);
        p.directory(cwd);
        Map<String,String> env=p.environment();
        env.remove("LD_PRELOAD");
        env.put("LD_LIBRARY_PATH",lib);
        env.put("HOME",home.getAbsolutePath());
        env.put("TMPDIR",home.getAbsolutePath());
        env.put("XDG_CONFIG_HOME",home.getAbsolutePath());
        env.put("XDG_CACHE_HOME",home.getAbsolutePath());
        env.put("QEMU_MODULE_DIR",new File(home,"no-modules").getAbsolutePath());
        p.redirectErrorStream(true);
        return p;
    }
    private String run(String binary, File cwd, String... args) throws IOException {
        java.lang.Process p=command(binary,Arrays.asList(args),cwd).start();
        try {
            p.getOutputStream().close();
            ByteArrayOutputStream out=new ByteArrayOutputStream();
            Thread read=new Thread(()->{
                try(InputStream in=p.getInputStream()){
                    byte[] buf=new byte[4096];
                    for(int n;(n=in.read(buf))!=-1;)if(out.size()<32768)out.write(buf,0,n);
                }catch(IOException ignored){}
            },"Native tool output"); read.start();
            if(!p.waitFor(90,TimeUnit.SECONDS))throw new IOException("Native disk tool timed out");
            read.join(3000);
            if(p.exitValue()!=0)throw new IOException("Native "+binary+" failed ("+p.exitValue()+"): "+out.toString("UTF-8").trim());
            return out.toString("UTF-8");
        }catch(InterruptedException e){Thread.currentThread().interrupt();throw new IOException(e);}
        finally{if(p.isAlive())p.destroyForcibly();}
    }
    private static String hash(byte[] bytes) throws IOException {
        try{return hex(MessageDigest.getInstance("SHA-256").digest(bytes));}catch(Exception e){throw new IOException(e);}
    }
    private static String hex(byte[] bytes) {
        StringBuilder s=new StringBuilder();for(byte b:bytes)s.append(String.format(Locale.US,"%02x",b&255));return s.toString();
    }
    private String copy(InputStream input, File output, long maximum, long exact) throws IOException {
        try(InputStream in=input; FileOutputStream out=new FileOutputStream(output)){
            MessageDigest digest=MessageDigest.getInstance("SHA-256");
            byte[] buf=new byte[1024*1024];long total=0;
            for(int n;(n=in.read(buf))!=-1;){
                if(stopping || Thread.currentThread().isInterrupted())throw new IOException("Import cancelled");
                total+=n;if(total>maximum)throw new IOException("Guest image exceeds expected size");
                digest.update(buf,0,n);out.write(buf,0,n);
            }
            if(exact>=0 && total!=exact)throw new IOException("Incomplete guest image");
            out.getFD().sync();
            return hex(digest.digest());
        }catch(java.security.GeneralSecurityException e){throw new IOException(e);}
    }
    private void assets() throws IOException {
        mkdir(firmware);
        // These are data ROM images, not host executable code.
        for(String name:context.getAssets().list("native-firmware")){
            if(!name.matches("[a-zA-Z0-9._+-]+") || !name.endsWith(".fd") && !name.endsWith(".bin") && !name.endsWith(".rom"))continue;
            File tmp=new File(firmware,name+".tmp");
            copy(context.getAssets().open("native-firmware/"+name),tmp,64L<<20,-1);
            Files.move(tmp.toPath(),new File(firmware,name).toPath(),StandardCopyOption.REPLACE_EXISTING);
        }
        if(!new File(firmware,"edk2-aarch64-code.fd").isFile() || !new File(firmware,"edk2-arm-vars.fd").isFile())
            throw new IOException("Bundled ARM64 firmware is missing");
    }
    private static void eraseStage(File f) throws IOException {
        if(f.isDirectory()) { File[] items=f.listFiles();if(items!=null)for(File x:items)eraseStage(x); }
        if(f.exists()&&!f.delete())throw new IOException("Could not clear incomplete import");
    }
    private void importImage() throws IOException {
        if(disks.exists()){
            if(!installed(context))throw new IOException("Incomplete installed VM. Existing disks were preserved.");
            return;
        }
        if(image==null)throw new IOException("Select the original LineageOS ARM64 ZIP first");
        if(new StatFs(home.getPath()).getAvailableBytes() < (5L<<30))throw new IOException("Free at least 5 GiB in app storage before import");
        File stageDir=new File(home,"import-stage");
        eraseStage(stageDir);mkdir(stageDir);
        File zip=new File(stageDir,"source.zip");
        try{
            note("Verifying ARM64 ZIP");
            InputStream source=context.getContentResolver().openInputStream(image);
            if(source==null)throw new IOException("Cannot open the selected ZIP");
            if(!ZIP_HASH.equals(copy(source,zip,2L<<30,-1)))throw new IOException("Wrong ZIP or checksum mismatch");
            try(ZipFile z=new ZipFile(zip)){
                String[] names={"vda.qcow2","vdb.qcow2"};
                String[] hashes={SYSTEM_HASH,DATA_HASH};
                long[] sizes={2230976512L,196864L};
                for(int i=0;i<names.length;i++){
                    note("Importing "+names[i]);
                    ZipEntry entry=z.getEntry("LineageOS_on_arm64.utm/Data/"+names[i]);
                    if(entry==null || entry.getSize()!=sizes[i] ||
                        !hashes[i].equals(copy(z.getInputStream(entry),new File(stageDir,names[i]),sizes[i],sizes[i])))
                        throw new IOException("Guest disk verification failed");
                }
            }
            Files.delete(zip.toPath());
            patchBoot(new File(stageDir,"vda.qcow2"));
            patchDisplay(stageDir);
            Files.write(new File(stageDir,"machine.uuid").toPath(),UUID.randomUUID().toString().getBytes(StandardCharsets.US_ASCII));
            if(!stageDir.renameTo(disks))throw new IOException("Could not activate verified guest");
        } finally { if(stageDir.exists())eraseStage(stageDir); }
    }
    private void patchBoot(File disk) throws IOException {
        try(RandomAccessFile f=new RandomAccessFile(disk,"rw")){
            f.seek(2226270720L);byte[] original=new byte[1024];f.readFully(original);
            if(!BOOT_HASH.equals(hash(original)))throw new IOException("Unexpected image boot options");
            String s=new String(original,StandardCharsets.US_ASCII).replace("android_low_perf=0\n","android_low_perf=1\n")
                .replace("android_nobootanim=0\n","android_nobootanim=1\n")
                .replace("grub_android_default=0\n","grub_android_default=advancedoptions-virtio_common>android-virtio_common-mesaswrast\n");
            int end=s.length();while(end>0&&s.charAt(end-1)=='#')end--;
            StringBuilder b=new StringBuilder(s.substring(0,end));while(b.length()<1024)b.append('#');
            byte[] patch=b.toString().getBytes(StandardCharsets.US_ASCII);
            if(patch.length!=1024 || !BOOT_PATCH.equals(hash(patch)))throw new IOException("Boot patch verification failed");
            f.seek(2226270720L);f.write(patch);f.getFD().sync();
        }
    }
    private byte[] sector(File path,String disk) throws IOException {
        File raw=new File(path,"sector.raw");
        Files.deleteIfExists(raw.toPath());
        run("qemu_img",path,"convert","-O","raw","--image-opts","driver=raw,offset=2215313408,size=512,file.driver=qcow2,file.file.driver=file,file.file.filename="+disk,"sector.raw");
        byte[] bytes=Files.readAllBytes(raw.toPath());
        if(bytes.length!=512)throw new IOException("Invalid display patch sector");
        return bytes;
    }
    private void patchDisplay(File path) throws IOException {
        note("Preparing verified display overlay");
        byte[] old=sector(path,"vda.qcow2");
        if(!DISPLAY_HASH.equals(hash(old)))throw new IOException("Unrecognized ARM64 system image");
        int header=new String(old,StandardCharsets.US_ASCII).indexOf("ro.product.system.brand=");
        if(header<1)throw new IOException("Missing display property header");
        byte[] settings=("service.sf.prime_shader_cache=false\nro.sf.lcd_density=320\nro.config.low_ram=false\n").getBytes(StandardCharsets.US_ASCII);
        if(settings.length>=header)throw new IOException("Unexpected display patch length");
        byte[] patch=old.clone();Arrays.fill(patch,0,header-1,(byte)'#');
        System.arraycopy(settings,0,patch,0,settings.length);patch[header-1]='\n';
        if(!DISPLAY_PATCH.equals(hash(patch)))throw new IOException("Display patch verification failed");
        Files.write(new File(path,"patch.raw").toPath(),patch);
        run("qemu_img",path,"create","-f","qcow2","-F","qcow2","-b","vda.qcow2","vda-display.qcow2");
        run("qemu_io",path,"-f","qcow2","-c","write -s patch.raw 2215313408 512","vda-display.qcow2");
        if(!Arrays.equals(patch,sector(path,"vda-display.qcow2")))throw new IOException("Display layer did not verify");
        Files.delete(new File(path,"patch.raw").toPath());Files.delete(new File(path,"sector.raw").toPath());
    }
    private List<String> engine() throws IOException {
        // Test actual KVM startup only when the OS grants the app access.
        if(autoAccel && new File("/dev/kvm").canRead() && new File("/dev/kvm").canWrite()){
            note("Testing hardware virtualization");
            java.lang.Process p=command("qemu_system_aarch64",Arrays.asList("-machine","virt,gic-version=host","-accel","kvm",
                    "-cpu","host","-m","128","-nodefaults","-display","none","-serial","none","-monitor","stdio","-S"),home).start();
            try{
                p.getOutputStream().write("quit\n".getBytes(StandardCharsets.US_ASCII));p.getOutputStream().close();
                if(p.waitFor(8,TimeUnit.SECONDS)&&p.exitValue()==0){accelerator="KVM";return Arrays.asList("-machine","virt,gic-version=host","-accel","kvm","-cpu","host");}
            }catch(InterruptedException e){Thread.currentThread().interrupt();throw new IOException(e);}
            finally{if(p.isAlive())p.destroyForcibly();}
        }
        ActivityManager.MemoryInfo mem=new ActivityManager.MemoryInfo();context.getSystemService(ActivityManager.class).getMemoryInfo(mem);
        if(("fast".equals(profile)||"parallel".equals(profile)) && mem.availMem > ((long)ram+1536)*1024*1024)cache=512;
        return Arrays.asList("-machine","virt,gic-version=3","-accel","tcg,thread=multi,tb-size="+cache,"-cpu","cortex-a76");
    }
    String performance(){return accelerator+" · "+cores+" vCPU · "+width+"×"+height+" requested"+("TCG".equals(accelerator)?" · "+cache+" MiB cache":"")+" · native";}
    void runVm() throws IOException,InterruptedException {
        mkdir(home);Files.write(log.toPath(),new byte[0]);
        note("Checking embedded Android engine");
        String version=run("qemu_system_aarch64",home,"--version").split("\n")[0];
        note(version);
        assets();importImage();
        Files.deleteIfExists(monitorSocket.toPath());Files.deleteIfExists(displaySocket.toPath());
        File vars=new File(disks,"vars.fd");
        if(!vars.exists())Files.copy(new File(firmware,"edk2-arm-vars.fd").toPath(),vars.toPath());
        String uuid=new String(Files.readAllBytes(new File(disks,"machine.uuid").toPath()),StandardCharsets.US_ASCII).trim();
        UUID id=UUID.fromString(uuid);
        String mac=String.format(Locale.US,"52:54:00:%02x:%02x:%02x",(id.getLeastSignificantBits()>>16)&255,(id.getLeastSignificantBits()>>8)&255,id.getLeastSignificantBits()&255);
        List<String> args=new ArrayList<>(Arrays.asList("-name","PocketTwinArm"));
        args.addAll(engine());
        args.addAll(Arrays.asList("-L",firmware.getAbsolutePath(),"-smp",Integer.toString(cores),"-m",Integer.toString(ram),
            "-uuid",uuid,"-object","iothread,id=pt-disk",
            "-drive","if=pflash,format=raw,readonly=on,file="+new File(firmware,"edk2-aarch64-code.fd").getAbsolutePath(),
            "-drive","if=pflash,format=raw,file=vars.fd",
            "-drive","if=none,id=a,file=vda-display.qcow2,format=qcow2,cache=writeback,aio=threads",
            "-device","virtio-blk-pci,drive=a,bootindex=1,iothread=pt-disk",
            "-drive","if=none,id=b,file=vdb.qcow2,format=qcow2,cache=writeback,aio=threads",
            "-device","virtio-blk-pci,drive=b,iothread=pt-disk",
            "-device","virtio-gpu-pci,id=pt-screen,xres="+width+",yres="+height,
            "-device","virtio-rng-pci","-device","qemu-xhci","-device","usb-kbd","-device","usb-tablet",
            "-display","none","-vnc","unix:"+displaySocket.getAbsolutePath(),
            "-qmp","unix:"+monitorSocket.getAbsolutePath()+",server=on,wait=off",
            "-serial","stdio","-monitor","none","-audio","none"));
        if(nativeInput)args.addAll(Arrays.asList("-device","virtio-multitouch-pci,display=pt-screen","-device","virtio-keyboard-pci,display=pt-screen"));
        if(online)args.addAll(Arrays.asList("-netdev","user,id=ptnet","-device","virtio-net-pci,netdev=ptnet,romfile=,mac="+mac));
        else args.addAll(Arrays.asList("-nic","none"));
        if(stopping)throw new IOException("Launch cancelled");
        note("Starting native QEMU · "+performance());
        qemu=command("qemu_system_aarch64",args,disks).start();qemu.getOutputStream().close();
        Thread serial=new Thread(()->readSerial(qemu.getInputStream()),"Native guest boot status");serial.setDaemon(true);serial.start();
        long deadline=android.os.SystemClock.elapsedRealtime()+30000;
        while(qemu.isAlive()&&!stopping&&android.os.SystemClock.elapsedRealtime()<deadline){
            try{monitor=new Qmp(monitorSocket);ready=true;break;}catch(IOException e){Thread.sleep(250);}
        }
        if(!ready&&!stopping)throw new IOException("Native QEMU did not open its monitor"+(launchDiagnostic==null?".":": "+launchDiagnostic));
        int code=qemu.waitFor();
        ready=false;note("Native QEMU exited with status "+code);
        if(code!=0&&!stopping)throw new IOException("Native QEMU exited with status "+code);
    }
    private void readSerial(InputStream stream) {
        try(BufferedReader r=new BufferedReader(new InputStreamReader(stream,StandardCharsets.UTF_8))){
            for(String line;(line=r.readLine())!=null;){
                byte next=phase;
                if(line.contains("Kernel panic - not syncing"))next='P';
                else if(line.contains("Linux version ")||line.contains("Kernel command line:"))next='K';
                else if(line.contains("init: init first stage started")||line.contains("init: Parsing file /system/"))next='I';
                else if(line.contains("apexd: Decompressing/system/apex/")&&phase=='I')next='A';
                else if(line.contains("init: starting service 'zygote'"))next='Z';
                else if(line.contains("init: starting service 'surfaceflinger'")&&phase=='Z')next='G';
                else if(line.contains("init: starting service 'artd'")&&(phase=='G'||phase=='Z'))next='C';
                else if(line.contains("init: starting service 'idmap2d'")&&(phase=='G'||phase=='C'))next='U';
                else if(line.contains("init: Service 'zygote' (pid"))next='R';
                else if(line.contains("sys.boot_completed=1")&&line.contains("processing action"))next='D';
                if(next!=phase){phase=next;note("Guest boot stage "+(char)next);}
                // Record only host launch errors, not untrusted guest serial text.
                if(!ready&&(line.startsWith("qemu-system-aarch64:")||line.startsWith("CANNOT LINK EXECUTABLE")||line.startsWith("Pocket Twin native engine"))){
                    launchDiagnostic=line.substring(0,Math.min(line.length(),300));android.util.Log.w(TAG,launchDiagnostic);
                }
            }
        }catch(IOException ignored){}
    }
    synchronized Object execute(String command,JSONObject args) throws IOException {
        if(!ready||monitor==null)throw new IOException("Native monitor not ready");
        return monitor.execute(command,args);
    }
    void power(boolean force) throws IOException {
        if(force&& !ready){stopping=true;return;}
        execute(force?"quit":"system_powerdown",new JSONObject());
    }
    void cleanup() {
        stopping=true;ready=false;
        if(monitor!=null)monitor.close();
        java.lang.Process p=qemu;
        if(p!=null&&p.isAlive()){p.destroy();try{if(!p.waitFor(5,TimeUnit.SECONDS))p.destroyForcibly();}catch(InterruptedException e){p.destroyForcibly();Thread.currentThread().interrupt();}}
        monitorSocket.delete();displaySocket.delete();
    }
    static final class Qmp implements Closeable {
        private final LocalSocket sock;
        private final BufferedReader in;
        private final OutputStream out;
        Qmp(File path) throws IOException {
            sock=new LocalSocket();
            try{
                sock.connect(new LocalSocketAddress(path.getAbsolutePath(),LocalSocketAddress.Namespace.FILESYSTEM));
                sock.setSoTimeout(10000);in=new BufferedReader(new InputStreamReader(sock.getInputStream(),StandardCharsets.UTF_8));out=sock.getOutputStream();
                if(!read().has("QMP"))throw new IOException("Invalid QMP greeting");
                execute("qmp_capabilities",new JSONObject());
            }catch(IOException|RuntimeException e){sock.close();throw e;}
        }
        private JSONObject read() throws IOException {
            String line=in.readLine();
            if(line==null||line.length()>1024*1024)throw new IOException("Invalid QMP reply");
            try{return new JSONObject(line);}catch(JSONException e){throw new IOException(e);}
        }
        Object execute(String cmd,JSONObject args) throws IOException {
            try{
                JSONObject req=new JSONObject().put("execute",cmd).put("arguments",args);
                out.write((req.toString()+"\r\n").getBytes(StandardCharsets.UTF_8));out.flush();
                for(;;){ JSONObject response=read();if(response.has("event"))continue;
                    if(response.has("error"))throw new IOException(response.getJSONObject("error").optString("desc","QMP failed"));
                    return response.get("return");
                }
            }catch(JSONException e){throw new IOException(e);}
        }
        @Override public void close(){try{sock.close();}catch(IOException ignored){}}
    }
}
