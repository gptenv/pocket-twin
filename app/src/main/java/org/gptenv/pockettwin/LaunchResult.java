package org.gptenv.pockettwin;

import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Bundle;
import java.util.UUID;

/** One private completion callback per Termux invocation. Older runs cannot overwrite a new launch. */
public final class LaunchResult extends BroadcastReceiver {
    private static SharedPreferences state(Context c) {
        return c.getSharedPreferences("launch",Context.MODE_PRIVATE);
    }

    static PendingIntent begin(Context c) {
        String id = c.getPackageName()+".TERMUX_RESULT."+UUID.randomUUID();
        state(c).edit().putString("id",id).remove("error").apply();
        // Termux must fill in the result bundle. Restrict the mutable callback
        // to one delivery to this explicit, non-exported receiver.
        return PendingIntent.getBroadcast(c,0,new Intent(c,LaunchResult.class).setAction(id),
                PendingIntent.FLAG_MUTABLE | PendingIntent.FLAG_ONE_SHOT);
    }

    static String error(Context c) {
        return state(c).getString("error",null);
    }

    static void connected(Context c) {
        state(c).edit().remove("error").apply();
    }

    @Override public void onReceive(Context c,Intent intent) {
        SharedPreferences prefs = state(c);
        if (!prefs.getString("id","").equals(intent.getAction())) return;
        Bundle result = intent.getBundleExtra("result");
        if (result == null) return;
        String message = LaunchMessage.describe(result.getString("stdout",""),
                result.getString("errmsg",""),result.getInt("err",0),result.getInt("exitCode",0));
        if (message != null) prefs.edit().putString("error",message).apply();
    }
}
