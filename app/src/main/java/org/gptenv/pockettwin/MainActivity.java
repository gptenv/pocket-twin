package org.gptenv.pockettwin;

import android.app.admin.DevicePolicyManager;
import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.CrossProfileApps;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.UserHandle;
import android.os.UserManager;
import android.provider.Settings;
import android.widget.LinearLayout;
import java.util.Collections;
import java.util.List;

public final class MainActivity extends Page {
    private static final int SETUP = 51;

    @Override protected void onResume() {
        super.onResume();
        boolean owner = TwinAdmin.owns(this);
        page(work ? "WORK SPACE" : "PERSONAL SPACE", "Pocket Twin");
        note(body, Build.MANUFACTURER + "  ·  " + Build.MODEL + "  /  Android " + Build.VERSION.RELEASE);
        if ((getApplicationInfo().flags & android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0) {
            text(body,"Debug build. Use a consistently signed release for long-term profiles or real lines.",14,WARN,false);
        }
        CrossProfileApps bridge = getSystemService(CrossProfileApps.class);
        List<UserHandle> targets;
        try { targets = bridge.getTargetUserProfiles(); }
        catch (RuntimeException ex) { targets = Collections.emptyList(); }
        DevicePolicyManager policy = getSystemService(DevicePolicyManager.class);
        if (!targets.isEmpty()) {
            LinearLayout c = card("Switch space");
            note(c,"Apps keep their own accounts, files and permissions. Both spaces use the same hardware.");
            for (UserHandle target : targets) {
                action(c,work ? "Open personal space" : "Open work space",true,() -> {
                    try { bridge.startMainActivity(new ComponentName(this,MainActivity.class),target); }
                    catch (RuntimeException e) { toast("Unlock the other space and use its launcher icon."); }
                });
            }
        } else if (!work) {
            LinearLayout setup = card("Add a second space");
            boolean allowed = false;
            try {
                allowed = getPackageManager().hasSystemFeature(PackageManager.FEATURE_MANAGED_USERS)
                        && policy != null && policy.isProvisioningAllowed(
                        DevicePolicyManager.ACTION_PROVISION_MANAGED_PROFILE);
            } catch (RuntimeException ignored) {}
            if (allowed) {
                note(setup,"Create a work profile for another copy of your apps. Both sides share Android and can run at the same time.");
                action(setup,"Set up work profile",true,() -> confirm("Create a work profile?",
                        "Android will make Pocket Twin the administrator of the new profile. It can manage apps and policies inside that profile. Removing it deletes its local data. Back up important files first.",
                        "Open Android setup",this::provision));
            } else {
                note(setup,"Android isn’t offering a new work profile. If one exists, turn it on in Quick Settings and use the briefcase icon. Keep any existing employer profile intact.");
                action(setup,"Account settings",false,() -> open(new Intent(Settings.ACTION_SYNC_SETTINGS)));
            }
        }
        LinearLayout apps = card(work ? "Work apps" : "Personal apps");
        action(apps,"Browse installed apps",work,() -> go(AppsActivity.class));
        Intent store = getPackageManager().getLaunchIntentForPackage("com.android.vending");
        if (store != null) {
            action(apps,"Open Play Store",false,() -> open(store));
        } else if (owner) {
            note(apps,"Play Store is unavailable. You can ask Android to enable the preinstalled Google apps.");
            action(apps,"Enable Google apps",false,() -> {
                TwinAdmin.enablePlay(this);
                recreate();
            });
        }
        if (owner) {
            action(apps,"Add a Google account",false,() -> open(new Intent(Settings.ACTION_ADD_ACCOUNT)
                    .putExtra(Settings.EXTRA_ACCOUNT_TYPES,new String[]{"com.google"})));
            LinearLayout privacy = card("Work boundaries");
            String restriction = UserManager.DISALLOW_CROSS_PROFILE_COPY_PASTE;
            boolean blocked = policy.getUserRestrictions(TwinAdmin.component(this)).getBoolean(restriction);
            note(privacy,"Copying from work into personal apps is " + (blocked ? "blocked." : "allowed by Pocket Twin.")
                    + " Use Android security settings to set a separate work lock where supported.");
            action(privacy,blocked ? "Allow copying out" : "Block copying out",false,() -> {
                try {
                    if (blocked) policy.clearUserRestriction(TwinAdmin.component(this), restriction);
                    else policy.addUserRestriction(TwinAdmin.component(this), restriction);
                    recreate();
                } catch (RuntimeException e) { toast("Android declined this policy change."); }
            });
            action(privacy,"Security settings",false,() -> open(new Intent(Settings.ACTION_SECURITY_SETTINGS)));
        }
        if (!work) {
            LinearLayout vm = card("Separate operating system");
            note(vm,"Boot Android-x86 on a virtual disk with QEMU in Termux. It runs separately from both spaces.");
            action(vm,"Virtual machine",false,() -> go(MachineActivity.class));
        }
        LinearLayout line = card("Cellular service");
        note(line,"The Galaxy owns the modem and SIM slots. All spaces use the phone’s network connection.");
        action(line,owner ? "Work eSIM options" : "SIM settings",false,() -> go(LineActivity.class));
        LinearLayout identity = card("Space identity");
        String id = Settings.Secure.getString(getContentResolver(),Settings.Secure.ANDROID_ID);
        if (id != null && id.length() > 6)
            text(identity,"Android ID ending in  " + id.substring(id.length()-6),16,accent,true);
        note(identity,"Android assigns this ID to this signing key, user and device. Each profile has its own app data. Both use the same physical handset.");
    }

    private void provision() {
        Intent i = new Intent(DevicePolicyManager.ACTION_PROVISION_MANAGED_PROFILE)
                .putExtra(DevicePolicyManager.EXTRA_PROVISIONING_DEVICE_ADMIN_COMPONENT_NAME,
                        TwinAdmin.component(this));
        try { startActivityForResult(i,SETUP); }
        catch (RuntimeException e) { toast("Android couldn’t start work profile setup."); }
    }

    @Override protected void onActivityResult(int request,int result,Intent data) {
        super.onActivityResult(request,result,data);
        if (request == SETUP) toast(result == RESULT_OK
                ? "After setup, look for Pocket Twin with a briefcase."
                : "Profile setup was cancelled or unavailable.");
    }
}
