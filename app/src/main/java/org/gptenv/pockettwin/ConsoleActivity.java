package org.gptenv.pockettwin;

import android.app.AlertDialog;
import android.content.ClipboardManager;
import android.content.ClipData;
import android.content.Intent;
import android.net.Uri;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.os.Bundle;
import android.view.Gravity;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.KeyCharacterMap;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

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
    private TouchChannel touch;
    private boolean mouseMode, immersive;
    private String machineLabel="Connecting…";
    private LiveKeyboard composer;
    private LinearLayout keyboardRow;
    private Button keyboardButton;
    private final Map<Integer,Integer> heldKeys=new HashMap<>();

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        if (work) { finish(); return; }
        starting = getIntent().getBooleanExtra("starting",false);
        mouseMode = getSharedPreferences("viewer",MODE_PRIVATE).getBoolean("mouse",false);
        immersive = getSharedPreferences("viewer",MODE_PRIVATE).getBoolean("immersive",false);
        getWindow().setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        LinearLayout root = box(false);
        mount(root);
        root.setOnApplyWindowInsetsListener((view,insets)->{
            android.graphics.Insets padding=insets.getInsets(WindowInsets.Type.systemBars()
                    | WindowInsets.Type.displayCutout() | WindowInsets.Type.ime());
            view.setPadding(padding.left,padding.top,padding.right,padding.bottom);
            boolean ime=insets.isVisible(WindowInsets.Type.ime());
            if (imeWasVisible && !ime && keyboardRow!=null && keyboardRow.getVisibility()==View.VISIBLE)
                view.post(this::hideKeyboard);
            imeWasVisible=ime;
            return WindowInsets.CONSUMED;
        });
        LinearLayout header=box(true);
        header.setPadding(dp(4),0,dp(4),0);
        root.addView(header,new LinearLayout.LayoutParams(MATCH,dp(48)));
        button(header,"‹ Leave",this::finish,WRAP);
        status=new Button(this);
        status.setAllCaps(false); status.setText("Connecting…");
        status.setTextColor(SUB); status.setTextSize(11);
        status.setSingleLine(true);
        status.setEllipsize(android.text.TextUtils.TruncateAt.END);
        status.setBackgroundColor(BG);
        status.setOnClickListener(v->networkInfo());
        header.addView(status,new LinearLayout.LayoutParams(0,MATCH,1));
        graphics=button(header,"Vulkan",this::graphicsOptions,WRAP);
        frame = new FrameLayout(this);
        frame.setBackgroundColor(0xff000000);
        root.addView(frame,new LinearLayout.LayoutParams(MATCH,0,1));
        display = new DisplayView();
        display.setKeepScreenOn(true);
        display.setContentDescription("Guest Android display. Tap, drag and use two fingers to zoom.");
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
        reconnect = button(root,"Reconnect display",this::connect,MATCH);
        reconnect.setVisibility(View.GONE);
        keyboardRow=box(true);
        keyboardRow.setBackgroundColor(PANEL);
        composer=new LiveKeyboard(this,new LiveKeyboard.Target() {
            public void text(String text) { sendText(text); }
            public void delete(int before,int after) {
                if (session!=null) {
                    for(int i=0;i<before;i++) session.tap(0xff08);
                    for(int i=0;i<after;i++) session.tap(0xffff);
                }
            }
            public void enter() { tap(0xff0d); }
        });
        composer.setTextColor(INK); composer.setTextSize(13); composer.setPadding(dp(10),0,dp(4),0);
        composer.setGravity(Gravity.CENTER_VERTICAL);
        keyboardRow.addView(composer,new LinearLayout.LayoutParams(0,MATCH,1));
        button(keyboardRow,"Paste",this::paste,WRAP);
        button(keyboardRow,"Enter",()->tap(0xff0d),WRAP);
        button(keyboardRow,"Hide",this::hideKeyboard,WRAP);
        root.addView(keyboardRow,new LinearLayout.LayoutParams(MATCH,dp(48)));
        keyboardRow.setVisibility(View.GONE);
        LinearLayout keys = box(true);
        keys.setPadding(dp(3),dp(3),dp(3),dp(3));
        root.addView(keys,new LinearLayout.LayoutParams(MATCH,dp(64)));
        nav(keys,"‹","Back",()->navigate(11));
        nav(keys,"⌂","Home",()->navigate(12));
        nav(keys,"▣","Switch",()->navigate(13));
        keyboardButton=nav(keys,"⌨","Keyboard",this::keyboard);
        nav(keys,"⋯","Menu",this::toolsMenu);
        applyImmersive();
    }

    private Button button(LinearLayout parent,String name,Runnable click,int width) {
        Button button = action(parent,name,false,click);
        button.setMinWidth(0); button.setMinimumWidth(0); button.setTextSize(12);
        button.setPadding(dp(9),0,dp(9),0);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(width,dp(48));
        lp.setMargins(dp(2),0,dp(2),0);
        button.setLayoutParams(lp);
        return button;
    }
    private Button nav(LinearLayout row,String icon,String label,Runnable click) {
        Button b=button(row,icon+"\n"+label,click,0);
        LinearLayout.LayoutParams p=new LinearLayout.LayoutParams(0,MATCH,1);
        p.setMargins(dp(2),0,dp(2),0); b.setLayoutParams(p);
        b.setTextSize(12); b.setContentDescription("Guest "+label);
        b.setPadding(0,0,0,0);
        return b;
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
        if (display!=null) display.releaseInput();
        releaseKeys();
        closeLink();
        super.onPause();
    }
    @Override protected void onStop() {
        watching = null;
        current = null;
        if (touch!=null) { touch.close(); touch=null; }
        hideKeyboard();
        if (!work) stopGpu();
        if (session != null) session.close();
        session = null;
        super.onStop();
    }

    private void connect() {
        display.releaseInput();
        releaseKeys();
        if (touch!=null) { touch.close(); touch=null; }
        watching = null;
        progress.setVisibility(View.GONE);
        closeLink();
        if (session != null) session.close();
        boolean importing = starting && getIntent().getBooleanExtra("import",false);
        reconnect.setVisibility(View.GONE);
        banner.setText(importing ? "Waiting for Termux to start ARM64 Android…"
                : starting ? "Starting QEMU in Termux…" : "Connecting to local display…");
        banner.setVisibility(View.VISIBLE);
        display.setBitmap(null);
        if (gpu != null) gpu.frame(null);
        display.invalidate();
        boolean wait = starting;
        machineLabel="Connecting…";
        updateInputLabel();
        Rfb.Screen target = new Rfb.Screen() {
            boolean checked;
            private final AtomicReference<Bitmap> pending=new AtomicReference<>();
            private final AtomicBoolean scheduled=new AtomicBoolean();
            @Override public void waiting(String message) {
                runOnUiThread(() -> {
                    if (current != this) return;
                    banner.setText(message);
                    banner.setVisibility(View.VISIBLE);
                    if (checked) {
                        checked = false;
                        display.releaseInput();
                        releaseKeys();
                        if (touch!=null) { touch.close(); touch=null; }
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
                pending.set(bitmap);
                if (!scheduled.compareAndSet(false,true)) return;
                runOnUiThread(() -> {
                    scheduled.set(false);
                    Bitmap latest=pending.getAndSet(null);
                    if (latest==null) return;
                    if (current != this || session == null) return;
                    if (!checked) {
                        checked = true;
                        starting = false;
                        LaunchResult.connected(ConsoleActivity.this);
                        connectTouch();
                        showStatus(this);
                    }
                    display.setBitmap(latest);
                    if (gpu != null) gpu.frame(latest);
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
    private boolean imeWasVisible;

    private void updateInputLabel() {
        String mode=!mouseMode && touch!=null && touch.available()?"Touch":"Mouse";
        String architecture=machineLabel.split(" · ",2)[0];
        status.setText(architecture+" · "+mode);
        status.setContentDescription(machineLabel+" · "+mode+". Network and SIM settings");
    }

    private void connectTouch() {
        if (touch!=null) touch.close();
        final Rfb.Screen target=current;
        touch=new TouchChannel(new Machine(this),(available,reason)->runOnUiThread(()->{
            if (current!=target || session==null) return;
            if (!available && !reason.isEmpty()) toast(reason);
            updateInputLabel();
            display.releaseInput();
        }));
    }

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
                    if (current == target && session != null) {
                        machineLabel=label;
                        updateInputLabel();
                    }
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
        new AlertDialog.Builder(this).setTitle(machineLabel)
                .setMessage("NAT shares outbound access through Termux. The guest sees Ethernet. Check a web page inside Android to confirm connectivity. Choose your data SIM in Galaxy SIM manager. Shut down the guest before changing its network setting.")
                .setNeutralButton("Galaxy SIM options",(dialog,which) -> go(LineActivity.class))
                .setPositiveButton("OK",null).show();
    }

    private void closeLink() {
        if (link != null) link.close();
        link = null;
    }

    private void phone() {
        if (machineLabel.endsWith("Offline")) {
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
                    session.text(url);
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

    private void tap(int key) { if (session!=null) session.tap(key); }
    private void navigate(int command) {
        if (session==null) return;
        if (touch!=null && touch.navigation(command)) return;
        if (command==11) tap(0xff1b);
        else if (command==12) session.shortcut(0xffeb,0xff0d);
        else if (command==13) session.shortcut(0xffe9,0xff09);
        else toast("Reconnect to the guest to use these keys.");
    }
    private void applyImmersive() {
        WindowInsetsController controller=getWindow().getInsetsController();
        if (controller==null) return;
        controller.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
        if (immersive) controller.hide(WindowInsets.Type.systemBars());
        else controller.show(WindowInsets.Type.systemBars());
    }
    private void toolsMenu() {
        String input=mouseMode?"Use multitouch":"Use mouse";
        String full=immersive?"Show phone system bars":"Hide phone system bars";
        String[] items={input,full,"Paste text","Guest keys","Phone / SMS","Network and SIM",
                "Display renderer","Reconnect display","Leave viewer"};
        new AlertDialog.Builder(this).setTitle("Guest controls").setItems(items,(d,i)->{
            switch(i) {
                case 0:
                    display.releaseInput();
                    mouseMode=!mouseMode;
                    getSharedPreferences("viewer",MODE_PRIVATE).edit().putBoolean("mouse",mouseMode).apply();
                    if (!mouseMode && (touch==null || !touch.available())) connectTouch();
                    updateInputLabel();
                    toast(mouseMode?"Mouse mode":"Multitouch when supported"); break;
                case 1:
                    immersive=!immersive;
                    getSharedPreferences("viewer",MODE_PRIVATE).edit().putBoolean("immersive",immersive).apply();
                    applyImmersive(); break;
                case 2: paste(); break;
                case 3: guestKeys(); break;
                case 4: phone(); break;
                case 5: networkInfo(); break;
                case 6: graphicsOptions(); break;
                case 7: connect(); break;
                case 8: finish(); break;
            }
        }).show();
    }
    private void guestKeys() {
        String[] labels={"Escape","Tab","Enter","Backspace","Space","Up","Down","Left","Right",
                "Page up","Page down","Text home","Text end","Delete","F2","F12","Volume up","Volume down","Power"};
        int[] symbols={0xff1b,0xff09,0xff0d,0xff08,32,0xff52,0xff54,0xff51,0xff53,
                0xff55,0xff56,0xff50,0xff57,0xffff,0xffbf,0xffc9};
        new AlertDialog.Builder(this).setTitle("Guest keys").setItems(labels,(d,i)->{
            if (i<symbols.length) tap(symbols[i]); else navigate(14+i-symbols.length);
        }).show();
    }
    private void sendText(String value) {
        if (session==null || value.isEmpty()) return;
        if (value.length()>4096) {toast("Send up to 4096 characters at a time.");return;}
        for (int i=0;i<value.length();i++) {
            char c=value.charAt(i);
            if (c!='\n' && c!='\t' && (c<32 || c>126)) {
                toast("The virtual US keyboard supports ASCII. Use the guest keyboard for other characters.");return;
            }
        }
        session.text(value);
    }
    private void paste() {
        ClipboardManager clipboard=getSystemService(ClipboardManager.class);
        ClipData clip=clipboard.getPrimaryClip();
        if (clip==null || clip.getItemCount()==0 || clip.getItemAt(0).getText()==null) {
            toast("No plain text on the clipboard.");return;
        }
        sendText(clip.getItemAt(0).getText().toString().replace("\r\n","\n").replace('\r','\n'));
    }
    private void keyboard() {
        if (keyboardRow.getVisibility()==View.VISIBLE) {hideKeyboard();return;}
        if (session==null || display.bitmap==null) {toast("Connect to a running guest first.");return;}
        keyboardRow.setVisibility(View.VISIBLE);
        keyboardButton.setSelected(true);
        keyboardButton.setText("⌨\nHide");
        composer.reset(); composer.requestFocus();
        composer.post(()->getSystemService(InputMethodManager.class).showSoftInput(composer,InputMethodManager.SHOW_IMPLICIT));
    }
    private void hideKeyboard() {
        if (composer==null) return;
        getSystemService(InputMethodManager.class).hideSoftInputFromWindow(composer.getWindowToken(),0);
        composer.reset();
        composer.clearFocus();
        keyboardRow.setVisibility(View.GONE);
        keyboardButton.setSelected(false);
        keyboardButton.setText("⌨\nKeyboard");
        display.requestFocus();
    }
    @Override public void onBackPressed() {
        if (keyboardRow.getVisibility()==View.VISIBLE) hideKeyboard();
        else navigate(11);
    }

    private static int physicalSymbol(KeyEvent event) {
        int code=event.getKeyCode();
        if (code>=KeyEvent.KEYCODE_A && code<=KeyEvent.KEYCODE_Z) return 'a'+code-KeyEvent.KEYCODE_A;
        if (code>=KeyEvent.KEYCODE_0 && code<=KeyEvent.KEYCODE_9) return '0'+code-KeyEvent.KEYCODE_0;
        if (code>=KeyEvent.KEYCODE_F1 && code<=KeyEvent.KEYCODE_F12) return 0xffbe+code-KeyEvent.KEYCODE_F1;
        switch(code) {
            case KeyEvent.KEYCODE_DPAD_LEFT: return 0xff51;
            case KeyEvent.KEYCODE_DPAD_UP: return 0xff52;
            case KeyEvent.KEYCODE_DPAD_RIGHT: return 0xff53;
            case KeyEvent.KEYCODE_DPAD_DOWN: return 0xff54;
            case KeyEvent.KEYCODE_ENTER: return 0xff0d;
            case KeyEvent.KEYCODE_ESCAPE: return 0xff1b;
            case KeyEvent.KEYCODE_DEL: return 0xff08;
            case KeyEvent.KEYCODE_FORWARD_DEL: return 0xffff;
            case KeyEvent.KEYCODE_TAB: return 0xff09;
            case KeyEvent.KEYCODE_MOVE_HOME: return 0xff50;
            case KeyEvent.KEYCODE_MOVE_END: return 0xff57;
            case KeyEvent.KEYCODE_PAGE_UP: return 0xff55;
            case KeyEvent.KEYCODE_PAGE_DOWN: return 0xff56;
            case KeyEvent.KEYCODE_SHIFT_LEFT: return 0xffe1;
            case KeyEvent.KEYCODE_SHIFT_RIGHT: return 0xffe2;
            case KeyEvent.KEYCODE_CTRL_LEFT: return 0xffe3;
            case KeyEvent.KEYCODE_CTRL_RIGHT: return 0xffe4;
            case KeyEvent.KEYCODE_ALT_LEFT: return 0xffe9;
            case KeyEvent.KEYCODE_ALT_RIGHT: return 0xffea;
            case KeyEvent.KEYCODE_META_LEFT: return 0xffeb;
            case KeyEvent.KEYCODE_META_RIGHT: return 0xffec;
            case KeyEvent.KEYCODE_CAPS_LOCK: return 0xffe5;
            case KeyEvent.KEYCODE_SPACE: return 32;
            case KeyEvent.KEYCODE_COMMA: return ',';
            case KeyEvent.KEYCODE_PERIOD: return '.';
            case KeyEvent.KEYCODE_GRAVE: return '`';
            case KeyEvent.KEYCODE_MINUS: return '-';
            case KeyEvent.KEYCODE_EQUALS: return '=';
            case KeyEvent.KEYCODE_LEFT_BRACKET: return '[';
            case KeyEvent.KEYCODE_RIGHT_BRACKET: return ']';
            case KeyEvent.KEYCODE_BACKSLASH: return 92;
            case KeyEvent.KEYCODE_SEMICOLON: return ';';
            case KeyEvent.KEYCODE_APOSTROPHE: return 39;
            case KeyEvent.KEYCODE_SLASH: return '/';
            default: return 0;
        }
    }
    @Override public boolean dispatchKeyEvent(KeyEvent event) {
        if (session==null || display.bitmap==null) return super.dispatchKeyEvent(event);
        int sym=physicalSymbol(event);
        if (sym==0) return super.dispatchKeyEvent(event);
        if (event.getDeviceId()==KeyCharacterMap.VIRTUAL_KEYBOARD) {
            if (event.getAction()==KeyEvent.ACTION_DOWN) {
                int value=event.getUnicodeChar();
                tap(value>=32 && value<=126 ? value:sym);
            }
            return true;
        }
        if (event.getAction()==KeyEvent.ACTION_DOWN) {
            if (!heldKeys.containsKey(event.getKeyCode())) {
                heldKeys.put(event.getKeyCode(),sym);
                session.keyEvent(sym,true);
            }
            return true;
        }
        if (event.getAction()==KeyEvent.ACTION_UP) {
            Integer previous=heldKeys.remove(event.getKeyCode());
            if (previous!=null) session.keyEvent(previous,false);
            return true;
        }
        return super.dispatchKeyEvent(event);
    }
    private void releaseKeys() {
        if (session!=null) for(int sym:heldKeys.values()) session.keyEvent(sym,false);
        heldKeys.clear();
    }
    final class DisplayView extends View {
        private final Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
        private final int[] ids=new int[10], tx=new int[10], ty=new int[10];
        private int mask,mouseId=-1,px,py,buttons;
        private boolean touchGesture;
        private Rfb mouseSession;
        private TouchChannel mouseChannel;
        private TouchChannel gestureChannel;
        Bitmap bitmap;
        DisplayView() {
            super(ConsoleActivity.this);
            Arrays.fill(ids,-1);
            setFocusable(true); setFocusableInTouchMode(true);
            setClickable(true);
        }
        private Viewport viewport() {
            Bitmap b=bitmap;
            return new Viewport(getWidth(),getHeight(),b==null?0:b.getWidth(),b==null?0:b.getHeight());
        }
        void setBitmap(Bitmap next) {
            if (bitmap!=null && (next==null || next.getWidth()!=bitmap.getWidth() || next.getHeight()!=bitmap.getHeight()))
                releaseInput();
            bitmap=next;
        }
        @Override protected void onSizeChanged(int w,int h,int oldW,int oldH) {
            releaseInput();
            super.onSizeChanged(w,h,oldW,oldH);
        }
        @Override protected void onDraw(Canvas c) {
            Bitmap b=bitmap; if(b==null || useGpu) return;
            Viewport v=viewport();
            RectF dst=new RectF(v.left,v.top,v.left+v.width,v.top+v.height);
            synchronized (b) { c.drawBitmap(b,null,dst,paint); }
        }
        private int slot(int id) {
            for(int i=0;i<ids.length;i++) if(ids[i]==id) return i;
            return -1;
        }
        private void add(int id) {
            if(slot(id)>=0)return;
            for(int i=0;i<ids.length;i++) if(ids[i]<0){ids[i]=id; mask|=1<<i;return;}
        }
        private void remove(int id) {
            int i=slot(id);
            if(i>=0){ids[i]=-1; mask&=~(1<<i);}
        }
        void releaseInput() {
            if(gestureChannel!=null && mask!=0) gestureChannel.contacts(0,tx,ty);
            if(mouseChannel!=null && buttons!=0 && bitmap!=null)
                mouseChannel.mouse(Math.round(px*32767f/Math.max(1,bitmap.getWidth()-1)),
                        Math.round(py*32767f/Math.max(1,bitmap.getHeight()-1)),0,0);
            else if(mouseSession!=null && buttons!=0) mouseSession.pointer(px,py,0);
            Arrays.fill(ids,-1); mask=buttons=0; mouseId=-1;
            gestureChannel=null; mouseSession=null; mouseChannel=null; touchGesture=false;
        }
        private boolean realMouse(MotionEvent e) {
            return e.isFromSource(InputDevice.SOURCE_MOUSE) || e.getToolType(0)==MotionEvent.TOOL_TYPE_MOUSE;
        }
        private int mouseButtons(MotionEvent e) {
            int m=e.getButtonState();
            return ((m&MotionEvent.BUTTON_PRIMARY)!=0?1:0)|
                    ((m&MotionEvent.BUTTON_TERTIARY)!=0?2:0)|
                    ((m&MotionEvent.BUTTON_SECONDARY)!=0?4:0);
        }
        private void mouse(Viewport v,float x,float y,int button) {
            if(bitmap==null || mouseSession==null)return;
            px=v.x(x,bitmap.getWidth()); py=v.y(y,bitmap.getHeight()); buttons=button;
            if(mouseChannel!=null && mouseChannel.mouse(v.x(x,32768),v.y(y,32768),buttons,0))return;
            mouseChannel=null;
            mouseSession.pointer(px,py,buttons);
        }
        @Override public boolean onTouchEvent(MotionEvent e) {
            if(bitmap==null || session==null || banner.getVisibility()==View.VISIBLE){releaseInput();return false;}
            Viewport v=viewport(); int type=e.getActionMasked(), index=e.getActionIndex();
            if(type==MotionEvent.ACTION_DOWN) {
                releaseInput();
                if(!v.contains(e.getX(),e.getY()))return false;
                if(keyboardRow.getVisibility()!=View.VISIBLE) requestFocus();
                touchGesture=!realMouse(e) && !mouseMode && touch!=null && touch.available();
                if(touchGesture) gestureChannel=touch;
                else {mouseSession=session;mouseChannel=touch;mouseId=e.getPointerId(0);}
            }
            if(type==MotionEvent.ACTION_CANCEL){releaseInput();return true;}
            if(touchGesture && gestureChannel!=null) {
                if(type==MotionEvent.ACTION_DOWN || type==MotionEvent.ACTION_POINTER_DOWN)
                    if(v.contains(e.getX(index),e.getY(index)))add(e.getPointerId(index));
                for(int i=0;i<e.getPointerCount();i++){
                    int slot=slot(e.getPointerId(i));if(slot<0)continue;
                    tx[slot]=v.x(e.getX(i),32768);ty[slot]=v.y(e.getY(i),32768);
                }
                if(type==MotionEvent.ACTION_UP || type==MotionEvent.ACTION_POINTER_UP)remove(e.getPointerId(index));
                gestureChannel.contacts(mask,tx,ty);
                if(type==MotionEvent.ACTION_UP){releaseInput();performClick();}
                return true;
            }
            if(mouseId<0 || mouseSession==null)return false;
            if(type==MotionEvent.ACTION_POINTER_UP && e.getPointerId(index)==mouseId){
                mouse(v,e.getX(index),e.getY(index),0);releaseInput();return true;
            }
            int i=e.findPointerIndex(mouseId);if(i<0){releaseInput();return true;}
            if(type==MotionEvent.ACTION_DOWN || type==MotionEvent.ACTION_MOVE || type==MotionEvent.ACTION_UP){
                int b=type==MotionEvent.ACTION_UP?0:realMouse(e)?mouseButtons(e):1;
                mouse(v,e.getX(i),e.getY(i),b);
            }
            if(type==MotionEvent.ACTION_UP){releaseInput();performClick();}
            return true;
        }
        @Override public boolean onGenericMotionEvent(MotionEvent e) {
            if(bitmap!=null && session!=null && realMouse(e) && banner.getVisibility()!=View.VISIBLE){
                Viewport v=viewport();
                if(v.contains(e.getX(),e.getY())){
                    int x=v.x(e.getX(),bitmap.getWidth()),y=v.y(e.getY(),bitmap.getHeight());
                    if(e.getActionMasked()==MotionEvent.ACTION_SCROLL){
                        float delta=e.getAxisValue(MotionEvent.AXIS_VSCROLL);
                        if(delta!=0){
                            int steps=(delta>0?1:-1)*Math.min(12,Math.max(1,Math.round(Math.abs(delta))));
                            if(touch==null || !touch.mouse(v.x(e.getX(),32768),v.y(e.getY(),32768),mouseButtons(e),steps))
                                session.wheel(x,y,steps);
                        }
                        return true;
                    }
                    if(e.getActionMasked()==MotionEvent.ACTION_HOVER_MOVE ||
                            e.getActionMasked()==MotionEvent.ACTION_BUTTON_PRESS ||
                            e.getActionMasked()==MotionEvent.ACTION_BUTTON_RELEASE){
                        if(touch==null || !touch.mouse(v.x(e.getX(),32768),v.y(e.getY(),32768),mouseButtons(e),0))
                            session.pointer(x,y,mouseButtons(e));
                        return true;
                    }
                }
            }
            return super.onGenericMotionEvent(e);
        }
        @Override public boolean performClick(){super.performClick();return true;}
    }
}
