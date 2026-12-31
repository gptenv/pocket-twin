package org.gptenv.pockettwin;

import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Bundle;
import android.provider.Settings;
import android.widget.ArrayAdapter;
import android.widget.CheckBox;
import android.widget.LinearLayout;
import android.widget.Spinner;
import android.widget.TextView;
import java.io.IOException;
import java.net.Socket;

public final class MachineActivity extends Page {
    private static final String IMAGE = "https://github.com/jqssun/android-lineage-qemu/releases/download/"
            + "v2026.12.17/UTM-VM-lineage-24.0-20261217-jqssun-virtio_arm64only.zip";
    private Spinner ram, performance, inputMode;
    private CheckBox hardware;
    private CheckBox network;
    private Machine engine;

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        if (work) { finish(); return; }
        engine = new Machine(this);
        page("PERSONAL  /  QEMU","Virtual machine");
        LinearLayout vm = card("Boot options");
        note(vm,"Choose one guest at a time. Each has its own storage. Shut down before switching. Software emulation can be slow and hot.");
        action(vm,"Start ARM64 with display recovery",false,this::recover);
        note(vm,"For a black screen, first shut down the running guest. Recovery uses the same disks, Canvas, 720×1280, 3 GiB, software CPU, native input and no networking for one launch.");
        note(vm,"Guest memory");
        ram = new Spinner(this);
        ram.setAdapter(new ArrayAdapter<>(this,android.R.layout.simple_spinner_dropdown_item,
                new String[]{"1 GiB","2 GiB","3 GiB","4 GiB"}));
        ram.setSelection(2);
        vm.addView(ram,new LinearLayout.LayoutParams(MATCH,dp(48)));
        note(vm,"ARM64 speed profile (next boot)");
        performance = new Spinner(this);
        performance.setAdapter(new ArrayAdapter<>(this,android.R.layout.simple_spinner_dropdown_item,
                new String[]{"Fast • 640×1136, 4 vCPU","Balanced • 720×1280, 4 vCPU",
                        "Parallel • 720×1280, up to 6 vCPU","Battery • 640×1136, 2 vCPU",
                        "Ultra • 480×854 after boot, 4 vCPU"}));
        // Do not silently repeat a saved 0.3.10 Ultra boot after upgrading.
        performance.setSelection(getSharedPreferences("machine",MODE_PRIVATE).getInt("bootProfileV2",1));
        vm.addView(performance,new LinearLayout.LayoutParams(MATCH,dp(48)));
        hardware=new CheckBox(this);
        hardware.setText("Use hardware CPU virtualization if available");
        hardware.setTextColor(INK);
        hardware.setChecked(getSharedPreferences("machine",MODE_PRIVATE).getBoolean("hardware",true));
        vm.addView(hardware);
        note(vm,"KVM is probed before boot; if inaccessible, uses multithreaded TCG. Guest may choose a different display resolution. Parallel may increase heat.");
        note(vm,"Ultra boots at 720×1280. With Android controls connected, it then requests 480×854 and disables animations. Choose Balanced with Android controls to restore saved overrides.");
        note(vm,"ARM64 input backend (next boot)");
        inputMode=new Spinner(this);
        inputMode.setAdapter(new ArrayAdapter<>(this,android.R.layout.simple_spinner_dropdown_item,
                new String[]{"Android controls / USB fallback","USB tablet + mouse","Native VirtIO multitouch (experimental)"}));
        inputMode.setSelection(getSharedPreferences("machine",MODE_PRIVATE).getInt("inputMode",0));
        vm.addView(inputMode,new LinearLayout.LayoutParams(MATCH,dp(48)));
        note(vm,"Android controls uses a private ADB socket and needs android-tools in Termux. Tap and swipe on release; USB handles early boot. Approve guest ADB if prompted. No host accessibility permission.");
        network = new CheckBox(this);
        network.setText("Share internet on next boot");
        network.setTextColor(INK);
        vm.addView(network);
        note(vm,"Guest apps can use your phone’s Wi-Fi or metered mobile data and reach local services. The phone controls which SIM provides data.");
        action(vm,"Start ARM64 Android",true,() -> boot("arm64"));
        action(vm,"Galaxy SIM options",false,() -> go(LineActivity.class));
        action(vm,"Boot x86 disk",false,() -> boot("disk"));
        action(vm,"Reconnect to display",false,() -> go(ConsoleActivity.class));
        LinearLayout setup = card("1   Termux access");
        note(setup,"Install and open Termux from F-Droid or its official GitHub releases. In Termux, create the folders.");
        commands(setup,"mkdir -p ~/.pocket-twin ~/.termux");
        note(setup,"Set the following in ~/.termux/termux.properties and run termux-reload-settings.");
        commands(setup,"allow-external-apps = true");
        note(setup,"Grant command access only if you trust this build. It allows running code with access to your Termux files.");
        action(setup,"Grant Termux access",false,this::permit);
        action(setup,"Open Termux",false,() -> {
            Intent target = getPackageManager().getLaunchIntentForPackage("com.termux");
            if (target == null) toast("Install Termux in the personal space first.");
            else open(target);
        });
        LinearLayout arm = card("2   ARM64 Android");
        note(arm,"Experimental LineageOS VM from jqssun. It has no carrier radio. Google Play support is unverified. Install the runtime and allow Termux to read Downloads.");
        commands(arm,"pkg install python qemu-system-aarch64-headless qemu-common qemu-utils android-tools\ntermux-setup-storage");
        note(arm,"Upgrading an existing VM? Shut it down and install qemu-utils in Termux. The next start prepares the graphics change on a separate disk layer. Keep the entire arm64 folder together.");
        note(arm,"Tap Vulkan or Canvas in the viewer to change how the phone displays the VM. Both modes use the same guest graphics.");
        action(arm,"Get ARM64 ZIP  ·  1.12 GB",false,() -> open(new Intent(Intent.ACTION_VIEW,Uri.parse(IMAGE))));
        note(arm,"Keep the original ZIP in Downloads or copy it to ~/.pocket-twin/arm64.zip. Start ARM64 Android to verify and import. Keep at least 3 GiB free after downloading. First boot can take many minutes.");
        LinearLayout x86 = card("Alternative   /   x86-64");
        commands(x86,"pkg install python qemu-system-x86-64-headless");
        note(x86,"Copy a BIOS-compatible Android-x86 ISO to ~/.pocket-twin/android.iso. The installer sees the x86 disk only.");
        action(x86,"Start x86 installer ISO",false,() -> confirm("Boot installation media?",
                "Formatting the x86 disk erases its guest files. Use a trusted ISO and back up your guest first.",
                "Boot ISO",() -> boot("cd")));
        LinearLayout stop = card("Power");
        note(stop,"Closing the display leaves the guest running in Termux. Power down inside Android where possible. Android can stop Termux under memory or battery pressure.");
        action(stop,"Send power button",false,() -> power('P'));
        action(stop,"Force stop guest",false,() -> confirm("Cut virtual power?",
                "Stops QEMU immediately. Unsaved work may be lost and the virtual disk may be damaged.",
                "Force stop",() -> power('Q')));
    }

    private void commands(LinearLayout c,String s) {
        TextView v = text(c,s,14,TEAL,false);
        v.setTypeface(android.graphics.Typeface.MONOSPACE);
        v.setTextIsSelectable(true);
    }
    private void permit() {
        if (checkSelfPermission(Machine.PERMISSION) == PackageManager.PERMISSION_GRANTED) {
            toast("Command permission already granted."); return;
        }
        requestPermissions(new String[]{Machine.PERMISSION},71);
    }
    @Override public void onRequestPermissionsResult(int id,String[] names,int[] results) {
        super.onRequestPermissionsResult(id,names,results);
        if (id == 71 && checkSelfPermission(Machine.PERMISSION) != PackageManager.PERMISSION_GRANTED)
            confirm("Permission needed for QEMU","Install Termux first, then check Pocket Twin’s permissions in App info.",
                    "App info",() -> open(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            Uri.parse("package:"+getPackageName()))));
    }
    private boolean checkingRecovery;
    private void recover() {
        if (checkingRecovery) return;
        checkingRecovery=true;
        new Thread(() -> {
            boolean free=false;
            try { engine.status(); }
            catch (java.net.ConnectException refused) { free=true; }
            catch (IOException ignored) { /* A busy or starting runtime can reject status. */ }
            final boolean start=free;
            runOnUiThread(() -> {
                checkingRecovery=false;
                if (isFinishing() || isDestroyed() || !hasWindowFocus()) return;
                if (start) boot("arm64",true);
                else confirm("Check the running guest",
                        "Recovery needs a cold start. Reconnect with Canvas to check the current guest and shut it down. Leave only closes the viewer.",
                        "Reconnect with Canvas",() -> open(new Intent(this,ConsoleActivity.class)
                                .putExtra("recovery",true)));
            });
        },"Check guest before recovery").start();
    }
    private void boot(String mode) { boot(mode,false); }
    private void boot(String mode,boolean recovery) {
        if (!recovery && mode.equals("arm64") && ram.getSelectedItemPosition() < 1) {
            toast("Choose at least 2 GiB for ARM64."); return;
        }
        if (checkSelfPermission(Machine.PERMISSION) != PackageManager.PERMISSION_GRANTED) {
            permit(); return;
        }
        try {
            int choice=performance.getSelectedItemPosition();
            String[] profiles={"fast","balanced","parallel","quiet","ultra"};
            String[] inputModes={"android","usb","native"};
            if (!recovery) getSharedPreferences("machine",MODE_PRIVATE).edit().putInt("bootProfileV2",choice)
                    .putBoolean("hardware",hardware.isChecked()).putInt("inputMode",inputMode.getSelectedItemPosition()).apply();
            if (recovery) engine.start(this,mode,3072,false,"balanced",false,"native");
            else engine.start(this,mode,1024 * (ram.getSelectedItemPosition()+1),network.isChecked(),
                    profiles[choice],hardware.isChecked(),inputModes[inputMode.getSelectedItemPosition()]);
            open(new Intent(this,ConsoleActivity.class).putExtra("starting",true).putExtra("recovery",recovery)
                    .putExtra("import",mode.equals("arm64")));
        } catch (IOException | RuntimeException e) {
            toast("Couldn’t run Termux. Check installation, permission and external apps setting.");
        }
    }
    private void power(char command) {
        new Thread(() -> {
            try (Socket socket = new Socket()) {
                engine.attach(socket,command);
                runOnUiThread(() -> toast("Power command sent."));
            } catch (IOException e) {
                runOnUiThread(() -> toast("No running guest accepted this command."));
            }
        },"VM power").start();
    }
}
