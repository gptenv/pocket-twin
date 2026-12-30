package org.gptenv.pockettwin;

import android.app.AlertDialog;
import android.content.Intent;
import android.net.Uri;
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
    private FrameLayout frame;
    private VulkanDisplay gpu;
    private Button graphics;
    private boolean useGpu;
    private TextView banner;
    private TextView progress;
    private Rfb session;
    private PhoneLink link;
    private Button status;
    private Button reconnect;
    private boolean starting;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        if (work) { finish(); return; }
        starting = getIntent().getBooleanExtra("starting",false);
        LinearLayout root = box(false);
        mount(root);
        frame = new FrameLayout(this);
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
        progress = new TextView(this);
        progress.setBackgroundColor(0xd617232c);
        progress.setTextColor(INK);
        progress.setGravity(Gravity.CENTER);
        progress.setPadding(dp(12),dp(8),dp(12),dp(8));
        progress.setOnClickListener(view -> {
            progress.setVisibility(View.GONE);
            watching = null;
        });
        frame.addView(progress,new FrameLayout.LayoutParams(MATCH,WRAP,Gravity.BOTTOM));
        HorizontalScrollView strip = new HorizontalScrollView(this);
        LinearLayout keys = box(true);
        strip.addView(keys);
        root.addView(strip,new LinearLayout.LayoutParams(MATCH,dp(58)));
        button(keys,"Leave",this::finish);
        reconnect = button(keys,"Reconnect",this::connect);
        graphics = button(keys,"Display",this::graphicsOptions);
        button(keys,"Type",this::keyboard);
        button(keys,"Phone",this::phone);
        status = button(keys,"Network",this::networkInfo);
        String[] labels = {"Enter","↑","↓","←","→","Esc","Tab","⌫","Space","Home","End","Del","F2","F12"};
        int[] codes = {0xff0d,0xff52,0xff54,0xff51,0xff53,0xff1b,0xff09,0xff08,32,
                0xff50,0xff57,0xffff,0xffbf,0xffc9};
        for (int i=0;i<labels.length;i++) {
            int key = codes[i];
            button(keys,labels[i],() -> { if (session != null) session.tap(key); });
        }
    }

    private Button button(LinearLayout parent,String name,Runnable click) {
        Button button = action(parent,name,"Type".equals(name),click);
        button.setMinWidth(dp(52)); button.setMinimumWidth(dp(52));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(WRAP,dp(48));
        lp.setMargins(dp(3),0,dp(3),0);
        button.setLayoutParams(lp);
        return button;
    }

    @Override protected void onStart() {
        super.onStart();
        if (!work) {
            connect();
            if (getSharedPreferences("viewer",MODE_PRIVATE).getBoolean("vulkan",true)) startGpu();
            else graphics.setText("Canvas");
        }
    }
    @Override protected void onPause() {
        closeLink();
        super.onPause();
    }
    @Override protected void onStop() {
        watching = null;
        current = null;
        if (!work) stopGpu();
        if (session != null) session.close();
        session = null;
        super.onStop();
    }

    private void connect() {
        watching = null;
        progress.setVisibility(View.GONE);
        closeLink();
        if (session != null) session.close();
        boolean importing = starting && getIntent().getBooleanExtra("import",false);
        reconnect.setVisibility(View.GONE);
        banner.setText(importing ? "Waiting for Termux to start ARM64 Android…"
                : starting ? "Starting QEMU in Termux…" : "Connecting to local display…");
        banner.setVisibility(View.VISIBLE);
        display.bitmap = null;
        if (gpu != null) gpu.frame(null);
        display.invalidate();
        boolean wait = starting;
        status.setText("Network");
        Rfb.Screen target = new Rfb.Screen() {
            boolean checked;
            @Override public void waiting(String message) {
                runOnUiThread(() -> {
                    if (current != this) return;
                    banner.setText(message);
                    banner.setVisibility(View.VISIBLE);
                    if (checked) {
                        checked = false;
                        closeLink();
                        watching = null;
                        progress.setVisibility(View.GONE);
                    }
                });
            }
            @Override public String launchError() {
                return LaunchResult.error(ConsoleActivity.this);
            }
            @Override public void report(String message) {
                runOnUiThread(() -> {
                    if (current != this) return;
                    watching = null;
                    reconnect.setVisibility(View.VISIBLE);
                    progress.setVisibility(View.GONE);
                    banner.setText(message);
                    banner.setVisibility(View.VISIBLE);
                });
            }
            @Override public void frame(Bitmap bitmap) {
                runOnUiThread(() -> {
                    if (current != this || session == null) return;
                    if (!checked) {
                        checked = true;
                        starting = false;
                        LaunchResult.connected(ConsoleActivity.this);
                        showStatus(this);
                    }
                    display.bitmap = bitmap;
                    if (gpu != null) gpu.frame(bitmap);
                    banner.setVisibility(View.GONE);
                    display.postInvalidateOnAnimation();
                });
            }
        };
        current = target;
        Rfb connection = new Rfb(new Machine(this),target);
        session = connection;
        new Thread(() -> connection.run(wait,importing),"Local QEMU display").start();
    }
    private Rfb.Screen current;
    private volatile Rfb.Screen watching;

    private void graphicsOptions() {
        new AlertDialog.Builder(this).setTitle("Display renderer")
                .setMessage("Vulkan uses this phone’s GPU to scale and present frames. Canvas uses Android’s standard viewer. Guest apps still use virtual graphics. Refresh requests a new frame without rebooting.")
                .setPositiveButton("Vulkan",(dialog,which) -> chooseGpu(true))
                .setNegativeButton("Canvas",(dialog,which) -> chooseGpu(false))
                .setNeutralButton("Refresh",(dialog,which) -> connect()).show();
    }

    private void chooseGpu(boolean enabled) {
        getSharedPreferences("viewer",MODE_PRIVATE).edit().putBoolean("vulkan",enabled).apply();
        stopGpu();
        if (enabled) startGpu();
    }

    private void stopGpu() {
        VulkanDisplay old = gpu;
        gpu = null;
        useGpu = false;
        if (old != null) {
            frame.removeView(old);
            old.stop();
        }
        display.invalidate();
        graphics.setText("Canvas");
    }

    private void startGpu() {
        try {
            VulkanDisplay layer = new VulkanDisplay(this,new VulkanDisplay.Listener() {
                @Override public void ready(boolean active) {
                    useGpu = active;
                    graphics.setText(active ? "Vulkan" : "Display");
                    display.invalidate();
                }
                @Override public void fallback() {
                    stopGpu();
                    toast("Vulkan unavailable. Switched to Canvas.");
                }
            });
            gpu = layer;
            frame.addView(layer,0,new FrameLayout.LayoutParams(MATCH,MATCH));
            if (display.bitmap != null) layer.frame(display.bitmap);
        } catch (LinkageError | RuntimeException unavailable) {
            stopGpu();
            toast("Vulkan unavailable. Using Canvas.");
        }
    }

    private void showStatus(Rfb.Screen target) {
        Machine machine = new Machine(this);
        watching = target;
        new Thread(() -> {
            try {
                String label = machine.status();
                runOnUiThread(() -> {
                    if (current == target && session != null) status.setText(label);
                });
                if (!label.startsWith("ARM64")) return;
                while (watching == target) {
                    String message = machine.bootProgress();
                    runOnUiThread(() -> {
                        if (watching != target) return;
                        progress.setText(message + "  ·  Tap to hide");
                        progress.setVisibility(message.isEmpty() ? View.GONE : View.VISIBLE);
                    });
                    if (message.isEmpty()) return;
                    Thread.sleep(5000);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (java.io.IOException ignored) { /* Compatible with older runtimes. */ }
        },"Guest network status").start();
    }

    private void networkInfo() {
        new AlertDialog.Builder(this).setTitle(status.getText())
                .setMessage("NAT shares outbound access through Termux. The guest sees Ethernet. Check a web page inside Android to confirm connectivity. Choose your data SIM in Galaxy SIM manager. Shut down the guest before changing its network setting.")
                .setNeutralButton("Galaxy SIM options",(dialog,which) -> go(LineActivity.class))
                .setPositiveButton("OK",null).show();
    }

    private void closeLink() {
        if (link != null) link.close();
        link = null;
    }

    private void phone() {
        if (status.getText().toString().endsWith("Offline")) {
            toast("Shut down the guest and start it with internet sharing enabled first."); return;
        }
        if (link != null) {
            confirm("Disconnect the phone form?", "This cancels the pending link to your guest.",
                    "Disconnect",this::closeLink);
            return;
        }
        if (session == null || display.bitmap == null || banner.getVisibility() == View.VISIBLE) {
            toast("Connect to a running guest first."); return;
        }
        confirm("Prepare a call or text",
                "In a trusted guest with networking enabled, focus the browser’s empty address bar. Pocket Twin will type a one-use local URL there. Press Enter to open it.\n\nThe link lasts three minutes. Review the number, message and SIM on your Galaxy. Nothing is sent automatically.",
                "Type link",this::openLink);
    }

    private void openLink() {
        if (session == null) return;
        closeLink();
        PhoneLink local = new PhoneLink();
        link = local;
        PhoneLink.Listener events = new PhoneLink.Listener() {
            @Override public void available(String url) {
                runOnUiThread(() -> {
                    if (link != local || session == null) return;
                    for (char c : url.toCharArray()) session.tap(c);
                    toast("Press Enter in the guest browser. Tap Phone again to cancel.");
                });
            }
            @Override public void draft(boolean sms, String number, String message) {
                runOnUiThread(() -> {
                    if (link != local) return;
                    closeLink();
                    String label = sms ? "Open Messages" : "Open Phone";
                    String prompt = "Guest request for " + number
                            + "\n\nVerify the recipient and SIM in your phone app. Carrier charges may apply."
                            + (sms ? "\n\nMessage draft\n" + message : "");
                    confirm(sms ? "Review text" : "Review call",prompt,label,() -> {
                        Intent request = new Intent(sms ? Intent.ACTION_SENDTO : Intent.ACTION_DIAL,
                                Uri.fromParts(sms ? "smsto" : "tel",number,null));
                        if (sms) request.putExtra("sms_body",message);
                        open(request);
                    });
                });
            }
            @Override public void ended() {
                runOnUiThread(() -> {
                    if (link != local) return;
                    closeLink();
                    toast("Phone link expired or unavailable.");
                });
            }
        };
        new Thread(() -> local.run(events),"One-use phone form").start();
    }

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
            if (!useGpu) synchronized (b) { c.drawBitmap(b,null,dst,paint); }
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
