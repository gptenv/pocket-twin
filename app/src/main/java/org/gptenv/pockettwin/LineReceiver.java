package org.gptenv.pockettwin;

import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.telephony.euicc.EuiccManager;

/** The resolution may contain sensitive carrier data. Never persist or log it. */
public final class LineReceiver extends BroadcastReceiver {
    static final String STATUS = "last";
    static final String DOWNLOAD = "org.gptenv.pockettwin.DOWNLOAD";
    static final String REMOVE = "org.gptenv.pockettwin.REMOVE";
    static Intent resolution;
    static Runnable refresh;

    static SharedPreferences state(Context c) {
        return c.getSharedPreferences("line",Context.MODE_PRIVATE);
    }
    static void message(Context c,String status) {
        state(c).edit().putString(STATUS,status).apply();
        if (refresh != null) refresh.run();
    }
    static PendingIntent callback(Context c,String action) {
        // EuiccManager fills in the resolution extras. Only this private component is targeted.
        return PendingIntent.getBroadcast(c,0,new Intent(c,LineReceiver.class).setAction(action),
                PendingIntent.FLAG_MUTABLE | PendingIntent.FLAG_ONE_SHOT | PendingIntent.FLAG_CANCEL_CURRENT);
    }
    @Override public void onReceive(Context context,Intent data) {
        if (!TwinAdmin.owns(context)) return;
        String operation = data.getAction();
        if (!DOWNLOAD.equals(operation) && !REMOVE.equals(operation)) return;
        resolution = null;
        switch (getResultCode()) {
            case EuiccManager.EMBEDDED_SUBSCRIPTION_RESULT_OK:
                message(context, REMOVE.equals(operation) ? "Android removed the selected eSIM."
                        : "Download complete. Review activation in the Galaxy’s SIM manager.");
                break;
            case EuiccManager.EMBEDDED_SUBSCRIPTION_RESULT_RESOLVABLE_ERROR:
                resolution = data;
                message(context,"Android requests confirmation. If Continue is missing, check SIM manager before retrying.");
                break;
            default:
                message(context,"Android or the carrier declined this operation. Check your SIM manager and carrier before trying the code again.");
        }
    }
}
