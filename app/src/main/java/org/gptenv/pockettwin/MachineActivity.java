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
    private Spinner ram;
    private CheckBox network;
    private Machine engine;

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        if (work) { finish(); return; }
        engine = new Machine(this);
        page("PERSONAL  /  QEMU","Virtual machine");
        LinearLayout vm = card("Android  •  x86-64");
        note(vm,"2 virtual CPUs   /   16 GiB sparse disk\nSoftware emulation can be slow and hot. No SIM, Play certification or hardware passthrough.");
        note(vm,"Guest memory");
        ram = new Spinner(this);
        ram.setAdapter(new ArrayAdapter<>(this,android.R.layout.simple_spinner_dropdown_item,
                new String[]{"1 GiB","2 GiB","3 GiB"}));
        ram.setSelection(1);
        vm.addView(ram,new LinearLayout.LayoutParams(MATCH,dp(48)));
        network = new CheckBox(this);
        network.setText("Share internet on next boot");
        network.setTextColor(INK);
        vm.addView(network);
        note(vm,"Networking lets guest apps use the Galaxy’s connection, including metered data and reachable local devices.");
        action(vm,"Boot installed system",true,() -> boot(false));
        action(vm,"Start from installer ISO",false,() -> confirm("Boot installation media?",
                "This exposes the existing virtual disk to the installer. Formatting the guest disk erases guest files. Use a trusted ISO and back up your guest first.",
                "Boot ISO",() -> boot(true)));
        action(vm,"Reconnect to display",false,() -> go(ConsoleActivity.class));
        LinearLayout setup = card("First boot");
        note(setup,"Install and open Termux from F-Droid or its official GitHub releases. In Termux, install the runtime and create a private folder.");
        commands(setup,"pkg install python qemu-system-x86-64-headless\nmkdir -p ~/.pocket-twin ~/.termux");
        note(setup,"Place a trusted BIOS-compatible Android-x86 ISO at ~/.pocket-twin/android.iso. Set the following in ~/.termux/termux.properties and run termux-reload-settings.");
        commands(setup,"allow-external-apps = true");
        note(setup,"Grant command access only if you trust this build. The permission allows running code with access to your Termux files. The installer runs on the virtual disk.");
        action(setup,"Grant Termux access",false,this::permit);
        action(setup,"Open Termux",false,() -> {
            Intent target = getPackageManager().getLaunchIntentForPackage("com.termux");
            if (target == null) toast("Install Termux in the personal space first.");
            else open(target);
        });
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
    private void boot(boolean cd) {
        if (checkSelfPermission(Machine.PERMISSION) != PackageManager.PERMISSION_GRANTED) {
            permit(); return;
        }
        try {
            engine.start(this,cd,1024 * (ram.getSelectedItemPosition()+1),network.isChecked());
            open(new Intent(this,ConsoleActivity.class).putExtra("starting",true));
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
