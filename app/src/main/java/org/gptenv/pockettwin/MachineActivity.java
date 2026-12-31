package org.gptenv.pockettwin;

import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.widget.ArrayAdapter;
import android.widget.CheckBox;
import android.widget.LinearLayout;
import android.widget.Spinner;
import android.widget.TextView;
import java.io.IOException;

public final class MachineActivity extends Page {
    private static final String IMAGE="https://github.com/jqssun/android-lineage-qemu/releases/download/"
            +"v2026.12.17/UTM-VM-lineage-24.0-20261217-jqssun-virtio_arm64only.zip";
    private static final int CHOOSE=73;
    private Spinner ram,performance,inputMode;
    private CheckBox hardware,network;
    private Machine engine;
    private Uri image;
    private TextView selected;
    @Override protected void onCreate(Bundle saved){
        super.onCreate(saved);if(work){finish();return;}
        engine=new Machine(this);
        String source=getSharedPreferences("machine",MODE_PRIVATE).getString("nativeImage",null);
        if(source!=null)image=Uri.parse(source);
        page("PERSONAL / NATIVE ENGINE","Virtual machine");
        LinearLayout guest=card("ARM64 Android");
        selected=note(guest,"");updateImage();
        action(guest,"Choose guest ZIP",false,()->{
            Intent pick=new Intent(Intent.ACTION_OPEN_DOCUMENT).setType("*/*").addCategory(Intent.CATEGORY_OPENABLE)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION|Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
            startActivityForResult(pick,CHOOSE);
        });
        action(guest,"Get LineageOS VM ZIP · 1.12 GB",false,()->open(new Intent(Intent.ACTION_VIEW,Uri.parse(IMAGE))));
        note(guest,"Choose the original pinned ZIP from Downloads. Pocket Twin verifies it before importing. Keep 5 GiB free. Existing Termux disks remain untouched in Termux’s private storage.");
        LinearLayout vm=card("Boot options");
        note(vm,"Native QEMU runs directly from this APK in Pocket Twin’s own foreground service. No external terminal app is required. Leave closes only the viewer.");
        note(vm,"Guest memory");
        ram=new Spinner(this);
        ram.setAdapter(new ArrayAdapter<>(this,android.R.layout.simple_spinner_dropdown_item,new String[]{"2 GiB","3 GiB","4 GiB"}));
        ram.setSelection(1);vm.addView(ram,new LinearLayout.LayoutParams(MATCH,dp(48)));
        note(vm,"Performance");
        performance=new Spinner(this);
        performance.setAdapter(new ArrayAdapter<>(this,android.R.layout.simple_spinner_dropdown_item,
            new String[]{"Fast • 640×1136, 4 vCPU","Balanced • 720×1280, 4 vCPU","Parallel • 720×1280, up to 6 vCPU","Battery • 640×1136, 2 vCPU"}));
        performance.setSelection(Math.min(3,getSharedPreferences("machine",MODE_PRIVATE).getInt("nativeProfile",1)));
        vm.addView(performance,new LinearLayout.LayoutParams(MATCH,dp(48)));
        hardware=new CheckBox(this);hardware.setText("Use hardware CPU virtualization if available");hardware.setTextColor(INK);hardware.setChecked(true);vm.addView(hardware);
        note(vm,"Hardware access is checked before starting. Otherwise the ARM64 engine uses multithreaded native CPU translation. Guest graphics remain software rendered.");
        note(vm,"Input devices");
        inputMode=new Spinner(this);
        inputMode.setAdapter(new ArrayAdapter<>(this,android.R.layout.simple_spinner_dropdown_item,
            new String[]{"Native VirtIO touch + USB tablet","USB tablet and keyboard"}));
        vm.addView(inputMode,new LinearLayout.LayoutParams(MATCH,dp(48)));
        network=new CheckBox(this);network.setText("Share internet on next boot");network.setTextColor(INK);vm.addView(network);
        action(vm,"Start ARM64 Android",true,()->boot(false));
        action(vm,"Start with display recovery",false,()->boot(true));
        action(vm,"Reconnect to display",false,()->go(ConsoleActivity.class));
        action(vm,"Galaxy SIM options",false,()->go(LineActivity.class));
        LinearLayout stop=card("Power");
        note(stop,"The foreground service keeps the guest alive when you use other apps. It uses a wake lock during the VM session. Android may still stop it under memory pressure or thermal limits.");
        action(stop,"Send power button",false,()->power(false));
        action(stop,"Force stop guest",false,()->confirm("Cut virtual power?","Unsaved work may be lost and the guest disk may be damaged.","Force stop",()->power(true)));
        action(stop,"Native VM diagnostics",false,()->{
            NativeVm vmNow=NativeVm.current;
            String message=vmNow!=null?vmNow.stage+"\n"+vmNow.performance()+"\n"+NativeInput.info(vmNow):NativeVm.lastError;
            new android.app.AlertDialog.Builder(this).setTitle("Native VM diagnostics")
                .setMessage(message==null?"No guest is running.":message).setPositiveButton("OK",null).show();
        });
    }
    private void updateImage(){
        if(selected==null)return;
        selected.setText(NativeVm.installed(this)?"Guest installed in Pocket Twin":image!=null?"Guest ZIP selected":"Choose the ARM64 VM ZIP");
    }
    @Override protected void onActivityResult(int request,int result,Intent data){
        super.onActivityResult(request,result,data);
        if(request!=CHOOSE||result!=RESULT_OK||data==null||data.getData()==null)return;
        Uri uri=data.getData();
        try{
            getContentResolver().takePersistableUriPermission(uri,Intent.FLAG_GRANT_READ_URI_PERMISSION);
            image=uri;
            getSharedPreferences("machine",MODE_PRIVATE).edit().putString("nativeImage",uri.toString()).apply();
            updateImage();
        }catch(SecurityException e){toast("The storage provider could not grant persistent read access.");}
    }
    private void boot(boolean recovery){
        if(NativeVm.current!=null){
            confirm("Guest already running","Reconnect to the current machine. Shut it down before applying new launch settings.","Reconnect",()->open(new Intent(this,ConsoleActivity.class).putExtra("recovery",recovery)));
            return;
        }
        if(!NativeVm.installed(this)&&image==null){toast("Choose the guest ZIP first.");return;}
        try{
            int i=performance.getSelectedItemPosition();
            String[] profiles={"fast","balanced","parallel","quiet"};
            if(!recovery)getSharedPreferences("machine",MODE_PRIVATE).edit().putInt("nativeProfile",i).apply();
            engine.start(this,image,recovery?3072:2048+1024*ram.getSelectedItemPosition(),
                !recovery&&network.isChecked(),recovery?"balanced":profiles[i],!recovery&&hardware.isChecked(),recovery||inputMode.getSelectedItemPosition()==0);
            open(new Intent(this,ConsoleActivity.class).putExtra("starting",true).putExtra("recovery",recovery).putExtra("import",true));
        }catch(IOException|RuntimeException e){toast("Could not start the native VM: "+e.getMessage());}
    }
    private void power(boolean force){
        new Thread(()->{
            try{engine.power(force?'Q':'P');runOnUiThread(()->toast("Guest power command sent."));}
            catch(IOException e){runOnUiThread(()->toast("No running guest accepted the command."));}
        },"Native power").start();
    }
}
