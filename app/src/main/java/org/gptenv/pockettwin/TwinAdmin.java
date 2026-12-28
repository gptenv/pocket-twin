package org.gptenv.pockettwin;

import android.app.admin.DeviceAdminReceiver;
import android.app.admin.DevicePolicyManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.os.UserManager;

/** Only manages the new Android user. No device-owner or wipe capability. */
public final class TwinAdmin extends DeviceAdminReceiver {
    static ComponentName component(Context c) { return new ComponentName(c, TwinAdmin.class); }

    static boolean owns(Context c) {
        DevicePolicyManager d = c.getSystemService(DevicePolicyManager.class);
        return c.getSystemService(UserManager.class).isManagedProfile()
                && d != null && d.isProfileOwnerApp(c.getPackageName());
    }

    static void enablePlay(Context c) {
        if (!owns(c)) return;
        DevicePolicyManager d = c.getSystemService(DevicePolicyManager.class);
        for (String name : new String[]{"com.google.android.gsf", "com.google.android.gms",
                "com.android.vending"}) {
            // The ROM determines which system apps exist and can be enabled.
            try { d.enableSystemApp(component(c), name); }
            catch (RuntimeException unavailable) { /* The UI checks the Store separately. */ }
        }
    }

    static boolean finishSetup(Context c) {
        if (!owns(c)) return false;
        DevicePolicyManager d = c.getSystemService(DevicePolicyManager.class);
        ComponentName self = component(c);
        try { d.setProfileName(self, "Pocket Twin"); } catch (RuntimeException ignored) {}
        enablePlay(c);
        try {
            d.setProfileEnabled(self);
            return true;
        } catch (RuntimeException blocked) { return false; }
    }

    @Override public void onProfileProvisioningComplete(Context context, Intent intent) {
        finishSetup(context);
    }
}
