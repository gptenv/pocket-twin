package org.gptenv.pockettwin;

import android.app.AlertDialog;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.os.Bundle;
import android.text.InputFilter;
import android.text.InputType;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.TextView;

public final class ConsoleActivity extends Page {
    private DisplayView display;
    private TextView banner;
    private Rfb session;
    private boolean starting;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        if (work) { finish(); return; }
        starting = getIntent().getBooleanExtra("starting",false);
        LinearLayout root = box(false);
        mount(root);
        FrameLayout frame = new FrameLayout(this);
        frame.setBackgroundColor(0xff000000);
        root.addView(frame,new LinearLayout.LayoutParams(MATCH,0,1));
        display = new DisplayView();
        display.setKeepScreenOn(true);
        display.setContentDescription("Guest display. Touch to click, drag to scroll.");
        frame.addView(display,new FrameLayout.LayoutParams(MATCH,MATCH));
        banner = new TextView(this);
        banner.setBackgroundColor(0xe617232c);
        banner.setTextColor(INK); banner.setGravity(Gravity.CENTER);
        banner.setPadding(dp(22),dp(16),dp(22),dp(16));
        frame.addView(banner,new FrameLayout.LayoutParams(MATCH,WRAP,Gravity.CENTER));
        HorizontalScrollView strip = new HorizontalScrollView(this);
        LinearLayout keys = box(true);
        strip.addView(keys);
        root.addView(strip,new LinearLayout.LayoutParams(MATCH,dp(58)));
        button(keys,"Leave",this::finish);
        button(keys,"Type",this::keyboard);
        String[] labels = {"Enter","↑","↓","←","→","Esc","Tab","⌫","Space","Home","End","Del","F2","F12"};
        int[] codes = {0xff0d,0xff52,0xff54,0xff51,0xff53,0xff1b,0xff09,0xff08,32,
                0xff50,0xff57,0xffff,0xffbf,0xffc9};
        for (int i=0;i<labels.length;i++) {
            int key = codes[i];
            button(keys,labels[i],() -> { if (session != null) session.tap(key); });
        }
        button(keys,"Reconnect",this::connect);
    }

    private void button(LinearLayout parent,String name,Runnable click) {
        Button button = action(parent,name,"Type".equals(name),click);
        button.setMinWidth(dp(52)); button.setMinimumWidth(dp(52));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(WRAP,dp(48));
        lp.setMargins(dp(3),0,dp(3),0);
        button.setLayoutParams(lp);
    }

    @Override protected void onStart() { super.onStart(); if (!work) connect(); }
    @Override protected void onStop() {
        if (session != null) session.close();
        session = null;
        super.onStop();
    }

    private void connect() {
        if (session != null) session.close();
        banner.setText(starting ? "Starting QEMU in Termux…" : "Connecting to local display…");
        banner.setVisibility(View.VISIBLE);
        display.bitmap = null;
        display.invalidate();
        boolean wait = starting;
        starting = false;
        Rfb.Screen target = new Rfb.Screen() {
            @Override public void report(String message) {
                runOnUiThread(() -> {
                    if (current != this) return;
                    banner.setText(message);
                    banner.setVisibility(View.VISIBLE);
                });
            }
            @Override public void frame(Bitmap bitmap) {
                runOnUiThread(() -> {
                    if (current != this || session == null) return;
                    display.bitmap = bitmap;
                    banner.setVisibility(View.GONE);
                    display.postInvalidateOnAnimation();
                });
            }
        };
        current = target;
        Rfb connection = new Rfb(new Machine(this),target);
        session = connection;
        new Thread(() -> connection.run(wait),"Local QEMU display").start();
    }
    private Rfb.Screen current;

    private void keyboard() {
        EditText field = new EditText(this);
        field.setHint("US keyboard · up to 256 characters");
        field.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD);
        field.setSaveEnabled(false);
        field.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        field.setFilters(new InputFilter[]{new InputFilter.LengthFilter(256)});
        new AlertDialog.Builder(this).setTitle("Type into guest").setView(field)
                .setNegativeButton("Cancel",null).setPositiveButton("Send",(dialog,which) -> {
                    String value = field.getText().toString();
                    if (!value.matches("[ -~]*")) { toast("Only printable ASCII keys are supported."); return; }
                    if (session != null) for (char key : value.toCharArray()) session.tap(key);
                }).show();
    }

    @Override public boolean onKeyDown(int code,KeyEvent event) {
        if (session != null) {
            int sym;
            switch (code) {
                case KeyEvent.KEYCODE_DPAD_LEFT: sym=0xff51; break;
                case KeyEvent.KEYCODE_DPAD_UP: sym=0xff52; break;
                case KeyEvent.KEYCODE_DPAD_RIGHT: sym=0xff53; break;
                case KeyEvent.KEYCODE_DPAD_DOWN: sym=0xff54; break;
                case KeyEvent.KEYCODE_ENTER: sym=0xff0d; break;
                case KeyEvent.KEYCODE_ESCAPE: sym=0xff1b; break;
                case KeyEvent.KEYCODE_DEL: sym=0xff08; break;
                case KeyEvent.KEYCODE_TAB: sym=0xff09; break;
                default: sym=event.getUnicodeChar();
                    if (sym < 32 || sym > 126) return super.onKeyDown(code,event);
            }
            session.tap(sym);
            return true;
        }
        return super.onKeyDown(code,event);
    }

    final class DisplayView extends View {
        private final RectF dst = new RectF();
        private final Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
        Bitmap bitmap;
        DisplayView() { super(ConsoleActivity.this); }

        @Override protected void onDraw(Canvas c) {
            Bitmap b = bitmap;
            if (b == null) return;
            float scale = Math.min(getWidth()/(float)b.getWidth(),getHeight()/(float)b.getHeight());
            float w = b.getWidth()*scale, h=b.getHeight()*scale;
            float x=(getWidth()-w)/2, y=(getHeight()-h)/2;
            dst.set(x,y,x+w,y+h);
            synchronized (b) { c.drawBitmap(b,null,dst,paint); }
        }

        @Override public boolean onTouchEvent(MotionEvent e) {
            Bitmap b = bitmap;
            if (b == null || session == null || dst.isEmpty()) return false;
            int type = e.getActionMasked();
            if (type == MotionEvent.ACTION_DOWN && !dst.contains(e.getX(),e.getY())) return false;
            int x = (int)((e.getX()-dst.left)*b.getWidth()/dst.width());
            int y = (int)((e.getY()-dst.top)*b.getHeight()/dst.height());
            boolean down = type != MotionEvent.ACTION_UP && type != MotionEvent.ACTION_CANCEL;
            session.pointer(Math.max(0,Math.min(b.getWidth()-1,x)),
                    Math.max(0,Math.min(b.getHeight()-1,y)),down);
            if (type == MotionEvent.ACTION_UP) performClick();
            return true;
        }
        @Override public boolean performClick() { super.performClick(); return true; }
    }
}
