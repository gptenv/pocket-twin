package org.gptenv.pockettwin;

import android.app.AlertDialog;
import android.app.admin.DevicePolicyManager;
import android.content.Intent;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.telephony.euicc.DownloadableSubscription;
import android.telephony.euicc.EuiccManager;
import android.text.InputType;
import android.view.WindowManager;
import android.widget.EditText;
import android.widget.LinearLayout;
import java.util.Set;

public final class LineActivity extends Page {
    private EuiccManager esim;
    private final Runnable render = this::draw;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        esim = getSystemService(EuiccManager.class);
    }
    @Override protected void onStart() {
        super.onStart();
        LineReceiver.refresh = render;
        draw();
    }
    @Override protected void onStop() {
        if (LineReceiver.refresh == render) LineReceiver.refresh = null;
        super.onStop();
    }

    private void draw() {
        page(work ? "WORK SPACE" : "PERSONAL SPACE","Cellular service");
        LinearLayout c = card("Galaxy SIM manager");
        note(c,"Use Settings → Connections → SIM manager on the personal side to install a regular eSIM or choose your default line. Only the physical phone can register on the carrier network.");
        action(c,"Open SIM settings",true,this::simSettings);
        LinearLayout d = card("Managed eSIM");
        if (!TwinAdmin.owns(this) || Build.VERSION.SDK_INT < 35) {
            note(d,"Available only inside a Pocket Twin work profile on Android 15 or later with a compatible carrier and phone.");
            return;
        }
        note(d,"This optional download targets the Galaxy’s eUICC. It gives this administrator removal control. It won’t isolate calls, texts or data or give the guest a phone number.");
        String status = LineReceiver.state(this).getString(LineReceiver.STATUS,"");
        if (!status.isEmpty()) text(d,status,15,accent,true);
        try {
            if (esim == null || !esim.isEnabled()) {
                note(d,"Android isn’t offering eSIM operations here.");
                return;
            }
            Set<Integer> ids = getSystemService(DevicePolicyManager.class).getSubscriptionIds();
            if (LineReceiver.resolution != null) {
                action(d,"Continue in Android",true,this::resolve);
                action(d,"Dismiss request",false,() -> {
                    LineReceiver.resolution = null;
                    LineReceiver.message(this,"Confirmation dismissed. Check SIM manager.");
                });
                return;
            }
            action(d,"Enter carrier activation code",false,this::prompt);
            for (int id : ids) {
                LinearLayout row = card("Managed subscription " + id);
                note(row,"Android subscription ID. Verify the line before removal.");
                action(row,"Remove managed eSIM",false,() -> confirm("Remove subscription " + id + "?",
                        "This deletes the eSIM from your Galaxy. Service may stop immediately. You may need a new carrier code and may still be billed. Cancel if you are unsure which line this is.",
                        "Delete eSIM",() -> remove(id)));
            }
        } catch (RuntimeException denied) {
            note(d,"Android doesn’t allow this administrator to manage subscriptions. Use your carrier’s standard setup.");
        }
    }

    private void simSettings() {
        // Use platform settings first. No implicit carrier codes or private app data are sent.
        for (String name : new String[]{EuiccManager.ACTION_MANAGE_EMBEDDED_SUBSCRIPTIONS,
                Settings.ACTION_WIRELESS_SETTINGS,Settings.ACTION_SETTINGS}) {
            try { startActivity(new Intent(name)); return; }
            catch (RuntimeException ignored) {}
        }
        toast("Open Settings on the personal side.");
    }

    private void prompt() {
        EditText code = new EditText(this);
        code.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD
                | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        code.setHint("LPA:1$…"); code.setSingleLine(); code.setSaveEnabled(false);
        code.setImportantForAutofill(android.view.View.IMPORTANT_FOR_AUTOFILL_NO);
        AlertDialog box = new AlertDialog.Builder(this).setTitle("Carrier activation code")
                .setMessage("Use only a carrier-issued LPA code for a spare line. Keep the original to yourself.")
                .setView(code).setNegativeButton("Cancel",null)
                .setPositiveButton("Review",(dialog,which) -> {
                    String input = code.getText().toString().trim();
                    code.getText().clear();
                    if (!input.startsWith("LPA:1$") || input.length() < 8 || input.length() > 2048) {
                        toast("Expected an LPA:1$ activation code."); return;
                    }
                    confirm("Download a managed eSIM?",
                            "Your carrier may deactivate an existing SIM or charge a fee. Android may prevent removal in Settings. Use this app to remove the eSIM before deleting the work profile. Activation is separate.",
                            "Download",() -> download(input));
                }).create();
        box.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        box.show();
    }

    private void download(String code) {
        try {
            esim.downloadSubscription(DownloadableSubscription.forActivationCode(code),false,
                    LineReceiver.callback(this,LineReceiver.DOWNLOAD));
            LineReceiver.message(this,"Download requested. Wait for Android’s response before retrying.");
        } catch (RuntimeException e) { failed(); }
    }

    private void remove(int id) {
        if (Build.VERSION.SDK_INT < 35 || !TwinAdmin.owns(this)) return;
        try {
            if (!getSystemService(DevicePolicyManager.class).getSubscriptionIds().contains(id)) {
                failed(); return;
            }
            esim.deleteSubscription(id,LineReceiver.callback(this,LineReceiver.REMOVE));
            LineReceiver.message(this,"Removal requested. Check the result before retrying.");
        } catch (RuntimeException e) { failed(); }
    }

    private void resolve() {
        Intent intent = LineReceiver.resolution;
        if (intent == null) return;
        LineReceiver.resolution = null;
        try {
            esim.startResolutionActivity(this,47,intent,LineReceiver.callback(this,intent.getAction()));
            LineReceiver.message(this,"Confirmation opened. Check SIM manager if you cancel.");
        } catch (Exception e) { failed(); }
    }

    private void failed() {
        LineReceiver.message(this,"Android couldn’t process that request. Check the SIM manager.");
    }
}
