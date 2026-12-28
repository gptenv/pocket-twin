package org.gptenv.pockettwin;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.UserManager;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

abstract class Page extends Activity {
    static final int BG = 0xff0c1318, INK = 0xfff2f8f7, SUB = 0xffafc2ca, PANEL = 0xff17232c,
            TEAL = 0xff63e5c0, LILAC = 0xffc5afff, BUTTON = 0xff263944, WARN = 0xffffb2a5;
    static final int MATCH = ViewGroup.LayoutParams.MATCH_PARENT, WRAP = ViewGroup.LayoutParams.WRAP_CONTENT;
    LinearLayout body;
    boolean work;
    int accent;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        work = getSystemService(UserManager.class).isManagedProfile();
        accent = work ? LILAC : TEAL;
    }

    int dp(float v) { return Math.round(getResources().getDisplayMetrics().density * v); }

    void mount(View root) {
        root.setOnApplyWindowInsetsListener((v, w) -> {
            Insets i = w.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout()
                    | WindowInsets.Type.ime());
            v.setPadding(i.left, i.top, i.right, i.bottom);
            return WindowInsets.CONSUMED;
        });
        setContentView(root);
    }

    LinearLayout box(boolean horizontal) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(horizontal ? LinearLayout.HORIZONTAL : LinearLayout.VERTICAL);
        row.setGravity(horizontal ? Gravity.CENTER_VERTICAL : Gravity.START);
        return row;
    }

    void page(String label, String title) {
        ScrollView root = new ScrollView(this);
        root.setFillViewport(true);
        body = box(false);
        body.setPadding(dp(20),dp(20),dp(20),dp(28));
        root.addView(body,new ScrollView.LayoutParams(MATCH,WRAP));
        mount(root);
        if (!(this instanceof MainActivity)) {
            TextView up = text(body,"‹   Pocket Twin",16,accent,true);
            up.setMinHeight(dp(48)); up.setGravity(Gravity.CENTER_VERTICAL);
            up.setOnClickListener(v -> finish());
        }
        TextView cap = text(body,label,12,accent,true);
        cap.setLetterSpacing(.13f);
        text(body,title,32,INK,true);
    }

    GradientDrawable rounded(int colour, int radius) {
        GradientDrawable s = new GradientDrawable();
        s.setCornerRadius(dp(radius)); s.setColor(colour);
        return s;
    }

    LinearLayout card(String title) {
        LinearLayout c = box(false);
        c.setBackground(rounded(PANEL,20));
        c.setPadding(dp(18),dp(13),dp(18),dp(16));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(MATCH,WRAP);
        lp.topMargin = dp(14);
        body.addView(c,lp);
        if (title != null) text(c,title,20,INK,true);
        return c;
    }

    TextView text(LinearLayout c, String content, int size, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setText(content); t.setTextSize(size); t.setTextColor(color);
        if (bold) t.setTypeface(Typeface.create("sans-serif-medium",Typeface.NORMAL));
        t.setLineSpacing(0,1.08f);
        t.setPadding(0,dp(5),0,dp(4));
        c.addView(t,new LinearLayout.LayoutParams(MATCH,WRAP));
        return t;
    }

    TextView note(LinearLayout c,String msg) { return text(c,msg,15,SUB,false); }

    Button action(LinearLayout c, String title, boolean primary, Runnable run) {
        Button b = new Button(this);
        b.setAllCaps(false); b.setText(title); b.setTextSize(15);
        b.setMinHeight(dp(50)); b.setPadding(dp(10),dp(8),dp(10),dp(8));
        b.setTextColor(primary ? BG : INK);
        int color = primary ? accent : BUTTON;
        b.setBackground(new android.graphics.drawable.RippleDrawable(
                android.content.res.ColorStateList.valueOf(Color.argb(70,140,165,170)),
                rounded(color,14),null));
        b.setOnClickListener(v -> run.run());
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(MATCH,WRAP);
        lp.topMargin = dp(9); c.addView(b,lp);
        return b;
    }

    void toast(String s) { Toast.makeText(this,s,Toast.LENGTH_LONG).show(); }
    void open(Intent i) {
        try { startActivity(i); }
        catch (RuntimeException e) { toast("This action isn’t available in this space."); }
    }
    void go(Class<?> cls) { open(new Intent(this,cls)); }
    void confirm(String title,String message,String positive,Runnable run) {
        new AlertDialog.Builder(this).setTitle(title).setMessage(message)
                .setNegativeButton("Cancel",null).setPositiveButton(positive,(d,i) -> run.run()).show();
    }
}
