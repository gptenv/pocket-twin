package org.gptenv.pockettwin;

import android.app.Activity;
import android.app.admin.DevicePolicyManager;
import android.content.Intent;
import android.os.Bundle;
import java.util.ArrayList;

public final class ProvisionActivity extends Activity {
    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        String action = getIntent().getAction();
        setResult(RESULT_CANCELED);
        if (DevicePolicyManager.ACTION_GET_PROVISIONING_MODE.equals(action)) {
            ArrayList<Integer> offered = getIntent().getIntegerArrayListExtra(
                    DevicePolicyManager.EXTRA_PROVISIONING_ALLOWED_PROVISIONING_MODES);
            int personal = DevicePolicyManager.PROVISIONING_MODE_MANAGED_PROFILE_ON_PERSONAL_DEVICE;
            if (offered != null && offered.contains(personal)) {
                setResult(RESULT_OK, new Intent().putExtra(
                        DevicePolicyManager.EXTRA_PROVISIONING_MODE, personal));
            }
        } else if ((DevicePolicyManager.ACTION_ADMIN_POLICY_COMPLIANCE.equals(action)
                || DevicePolicyManager.ACTION_PROVISIONING_SUCCESSFUL.equals(action))
                && TwinAdmin.finishSetup(this)) {
            setResult(RESULT_OK);
        }
        finish();
    }
}
