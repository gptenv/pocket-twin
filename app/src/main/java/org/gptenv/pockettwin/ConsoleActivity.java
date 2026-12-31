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
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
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
    private boolean starting, recovery;
    private boolean hideProgress, blankAfterBoot;
    private long lastFrameTime;
    private String bootLabel = "";
    private TouchChannel touch;
    private boolean mouseMode, immersive, compatibilityKeyboard;
    private String machineLabel="Connecting…", performanceLabel="";
    private boolean routedGesture;
    private long hostPresses;
    private int frameRate;
    private LiveKeyboard composer;
    private LinearLayout keyboardRow, navigationBar;
    private final Map<Integer,Button> modifiers=new LinkedHashMap<>();
    private Button keyboardButton;
    private final Map<Integer,Integer> heldKeys=new HashMap<>();

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        if (work) { finish(); return; }
        starting = getIntent().getBooleanExtra("starting",false);
        recovery = getIntent().getBooleanExtra("recovery",false);
        mouseMode = getSharedPreferences("viewer",MODE_PRIVATE).getBoolean("mouse",false);
        immersive = getSharedPreferences("viewer",MODE_PRIVATE).getBoolean("immersive",false);
        compatibilityKeyboard=getSharedPreferences("viewer",MODE_PRIVATE).getBoolean("usbKeyboard",false);
        frameRate=getSharedPreferences("viewer",MODE_PRIVATE).getInt("fps",30);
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
        // Status text must never consume a guest touch or obscure the guest
        // navigation region after the user starts interacting.
        progress.setClickable(false);
        frame.addView(progress,new FrameLayout.LayoutParams(MATCH,WRAP,Gravity.BOTTOM));
        reconnect = button(root,"Reconnect display",this::connect,MATCH);
        reconnect.setVisibility(View.GONE);
        LinearLayout keys = box(true);
        navigationBar=keys;
        keys.setPadding(dp(3),dp(3),dp(3),dp(3));
        root.addView(keys,new LinearLayout.LayoutParams(MATCH,dp(64)));
        nav(keys,"‹","Back",()->navigate(11));
        nav(keys,"⌂","Home",()->navigate(12));
        nav(keys,"▣","Switch",()->navigate(13));
        keyboardButton=nav(keys,"⌨","Keyboard",this::keyboard);
        nav(keys,"⋯","Menu",this::toolsMenu);
        keyboardRow=box(false);
        keyboardRow.setBackgroundColor(PANEL);
        keyboardRow.setPadding(dp(3),dp(1),dp(3),dp(2));
        LinearLayout composerRow=box(true);
        composer=new LiveKeyboard(this,new LiveKeyboard.Target() {
            public void text(String text) { sendText(text); }
            public void delete(int before,int after) {
                for(int i=0;i<before;i++) tap(0xff08);
                for(int i=0;i<after;i++) tap(0xffff);
            }
            public void enter() { tap(0xff0d); }
            public void key(int symbol) { tap(symbol); }
        });
        composer.setTextColor(INK); composer.setTextSize(12); composer.setPadding(dp(8),0,dp(4),0);
        composer.setGravity(Gravity.CENTER_VERTICAL);
        composerRow.addView(composer,new LinearLayout.LayoutParams(0,MATCH,1));
        stripButton(composerRow,"Paste","Paste plain text",this::paste);
        stripButton(composerRow,"⌄","Hide keyboard",this::hideKeyboard);
        keyboardRow.addView(composerRow,new LinearLayout.LayoutParams(MATCH,dp(42)));
        buildKeyStrip();
        root.addView(keyboardRow,new LinearLayout.LayoutParams(MATCH,WRAP));
        keyboardRow.setVisibility(View.GONE);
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

    private Button stripButton(LinearLayout row,String label,String description,Runnable run) {
        Button b=button(row,label,run,WRAP);
        b.setFocusable(false); b.setFocusableInTouchMode(false);
        b.setContentDescription(description); b.setTextSize(14);
        b.setMinimumHeight(0); b.setMinHeight(0);
        b.setMinimumWidth(dp(44)); b.setMinWidth(dp(44));
        b.setPadding(dp(10),0,dp(10),0);
        b.setLayoutParams(new LinearLayout.LayoutParams(WRAP,MATCH));
        android.widget.LinearLayout.LayoutParams lp=(android.widget.LinearLayout.LayoutParams)b.getLayoutParams();
        lp.setMargins(dp(2),dp(2),dp(2),dp(2));
        return b;
    }

    private LinearLayout keyScroller() {
        HorizontalScrollView scroll=new HorizontalScrollView(this);
        scroll.setHorizontalScrollBarEnabled(true);
        scroll.setFillViewport(false);
        scroll.setOverScrollMode(View.OVER_SCROLL_IF_CONTENT_SCROLLS);
        LinearLayout row=box(true);
        scroll.addView(row,new FrameLayout.LayoutParams(WRAP,MATCH));
        keyboardRow.addView(scroll,new LinearLayout.LayoutParams(MATCH,dp(46)));
        return row;
    }
    private void stripKey(LinearLayout row,String label,String description,int sym) {
        stripButton(row,label,description,()->tap(sym));
    }
    private void modifier(LinearLayout row,String label,int sym) {
        Button b=stripButton(row,label,label+" modifier, applies to next key",()->{
            Button button=modifiers.get(sym);
            button.setSelected(!button.isSelected());
            styleModifier(button);
        });
        modifiers.put(sym,b);
        styleModifier(b);
    }
    private void styleModifier(Button b) {
        b.setTextColor(b.isSelected()?BG:INK);
        b.setBackground(rounded(b.isSelected()?TEAL:BUTTON,9));
    }
    private int[] takeModifiers() {
        int[] active=modifiers.entrySet().stream().filter(e->e.getValue().isSelected())
                .mapToInt(Map.Entry::getKey).toArray();
        clearModifiers();
        return active;
    }
    private void clearModifiers() {
        for(Button b:modifiers.values()) { b.setSelected(false); styleModifier(b); }
    }
    private void buildKeyStrip() {
        // Independent horizontal rows; frequently used keys stay close to
        // the left edge, with function/navigation/keypad keys a swipe away.
        LinearLayout a=keyScroller(), b=keyScroller();
        stripKey(a,"Esc","Escape",0xff1b);
        stripKey(a,"Tab","Tab",0xff09);
        modifier(a,"Ctrl",0xffe3); modifier(a,"Alt",0xffe9);
        modifier(a,"Shift",0xffe1); modifier(a,"Meta",0xffeb);
        stripKey(a,"⌫","Backspace",0xff08);
        stripKey(a,"↵","Enter",0xff0d);
        stripKey(a,"Space","Space",32);
        stripKey(a,"Del","Delete",0xffff);
        stripKey(a,"Ins","Insert",0xff63);
        stripKey(a,"Caps","Caps Lock",0xffe5);
        stripKey(a,"PrtSc","Print Screen",0xff61);
        stripKey(a,"Pause","Pause",0xff13);
        stripKey(a,"ScrLk","Scroll Lock",0xff14);
        stripKey(a,"NumLk","Num Lock",0xff7f);
        stripKey(a,"Menu","Context menu",0xff67);
        stripButton(a,"‹","Guest Back",()->navigate(11));
        stripButton(a,"⌂","Guest Home",()->navigate(12));
        stripButton(a,"▣","Switch apps",()->navigate(13));
        stripButton(a,"Vol+","Guest volume up",()->navigate(14));
        stripButton(a,"Vol−","Guest volume down",()->navigate(15));
        stripButton(a,"Power","Guest power",()->navigate(16));
        stripKey(b,"←","Left arrow",0xff51);
        stripKey(b,"↑","Up arrow",0xff52);
        stripKey(b,"↓","Down arrow",0xff54);
        stripKey(b,"→","Right arrow",0xff53);
        stripKey(b,"Home","Text Home",0xff50);
        stripKey(b,"End","Text End",0xff57);
        stripKey(b,"Pg↑","Page Up",0xff55);
        stripKey(b,"Pg↓","Page Down",0xff56);
        for(int n=1;n<=12;n++) stripKey(b,"F"+n,"Function key "+n,0xffbd+n);
        for(int n=0;n<=9;n++) stripKey(b,"KP"+n,"Keypad "+n,0xffb0+n);
        stripKey(b,"KP+","Keypad plus",0xffab);
        stripKey(b,"KP−","Keypad minus",0xffad);
        stripKey(b,"KP×","Keypad multiply",0xffaa);
        stripKey(b,"KP÷","Keypad divide",0xffaf);
        stripKey(b,"KP.","Keypad decimal",0xffae);
        stripKey(b,"KP↵","Keypad Enter",0xff8d);
    }

    @Override protected void onStart() {
        super.onStart();
        if (!work) {
            connect();
            if (!recovery && getSharedPreferences("viewer",MODE_PRIVATE).getBoolean("vulkan",true)) startGpu();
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
        hideProgress = false;
        blankAfterBoot = false;
        bootLabel = "";
        lastFrameTime = 0;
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
        performanceLabel="";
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
                    lastFrameTime=android.os.SystemClock.elapsedRealtime();
                    display.setBitmap(latest);
                    if (blankAfterBoot && !screenLooksBlank()) {
                        blankAfterBoot=false;
                        progress.setVisibility(View.GONE);
                    }
                    if (gpu != null) gpu.frame(latest);
                    banner.setVisibility(View.GONE);
                    display.postInvalidateOnAnimation();
                });
            }
        };
        current = target;
        Rfb connection = new Rfb(new Machine(this),target);
        session = connection;
        connection.setFrameRate(frameRate);
        new Thread(() -> connection.run(wait,importing),"Local QEMU display").start();
    }
    private Rfb.Screen current;
    private volatile Rfb.Screen watching;
    private boolean imeWasVisible;

    private void updateInputLabel() {
        String mode=touch!=null && touch.androidBridge()?"Android/USB":!mouseMode && touch!=null && touch.available()?"Touch":"Mouse";
        String architecture=machineLabel.split(" · ",2)[0];
        status.setText(architecture+" · "+mode);
        status.setContentDescription(machineLabel+" · "+mode+" · "+performanceLabel+". Network and performance");

    }

    private void connectTouch() {
        if (touch!=null) touch.close();
        final Rfb.Screen target=current;
        touch=new TouchChannel(new Machine(this),(available,reason)->runOnUiThread(()->{
            if (current!=target || session==null) return;
            if (!available && !reason.isEmpty()) toast(reason);
            if(touch!=null && display.bitmap!=null) touch.dimensions(display.bitmap.getWidth(),display.bitmap.getHeight());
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
        recovery=false;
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
                String info;
                try {info=machine.performanceInfo();} catch(java.io.IOException ignored) {info="";}
                final String perf=info;
                runOnUiThread(() -> {
                    if (current == target && session != null) {
                        machineLabel=label;
                        performanceLabel=perf;
                        updateInputLabel();
                    }
                });
                if (!label.startsWith("ARM64")) return;
                final long since=android.os.SystemClock.elapsedRealtime();
                String previous=null;
                int failures=0;
                while (watching == target) {
                    String stage;
                    try {
                        stage=machine.bootProgress();
                        failures=0;
                    } catch(java.io.IOException error) {
                        if (++failures < 3) {Thread.sleep(2000);continue;}
                        runOnUiThread(()->{
                            if(watching!=target)return;
                            progress.setText("Lost contact with Termux. Check the running guest.");
                            progress.setVisibility(View.VISIBLE);
                            reconnect.setVisibility(View.VISIBLE);
                        });
                        return;
                    }
                    final String message=stage;
                    final boolean changed=!message.equals(previous);
                    previous=message;
                    runOnUiThread(() -> {
                        if (watching != target || session==null) return;
                        long elapsed=android.os.SystemClock.elapsedRealtime()-since;
                        bootLabel=message.isEmpty()?"Android boot complete":message;
                        if (message.isEmpty()) {
                            // A stale incremental update can otherwise leave the
                            // firmware's blank screen in place after handoff.
                            session.refresh();
                            progress.setVisibility(View.GONE);
                            checkBootFrame(target, session, android.os.SystemClock.elapsedRealtime());
                            return;
                        }
                        if(changed)hideProgress=false;
                        if(changed || android.os.SystemClock.elapsedRealtime()-lastFrameTime>15000)
                            session.refresh();
                        boolean dark=screenLooksBlank();
                        String clock=String.format(java.util.Locale.US,"%d:%02d",elapsed/60000,(elapsed/1000)%60);
                        progress.setText(clock+"  ·  "+message+(dark?"":"  ·  Tap to hide"));
                        progress.setVisibility(!dark && hideProgress ? View.GONE : View.VISIBLE);
                    });
                    if (message.isEmpty()) return;
                    Thread.sleep(5000);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (java.io.IOException ignored) { /* Compatible with older runtimes. */ }
        },"Guest network status").start();
    }

    // The pinned image can report boot complete more than a minute
    // before the lock screen is painted. Do not suggest Power immediately.
    private void checkBootFrame(Rfb.Screen target, Rfb connection, long since) {
        if (watching!=target || session!=connection || !screenLooksBlank()) return;
        blankAfterBoot=true;
        long seconds=(android.os.SystemClock.elapsedRealtime()-since)/1000;
        if (seconds>=120) {
            progress.setText("Android booted. If the display is asleep, try the guest Power key once.");
        } else {
            progress.setText("Android started · waiting for the first visible frame ("+seconds+" s)");
            progress.postDelayed(() -> {
                if (blankAfterBoot && watching==target && session==connection) {
                    connection.refresh();
                    checkBootFrame(target,connection,since);
                }
            },15000);
        }
        progress.setVisibility(View.VISIBLE);
    }

    private boolean screenLooksBlank() {
        Bitmap image=display.bitmap;
        if(image==null)return true;
        synchronized(image) {
            for(int y=0;y<image.getHeight();y+=Math.max(1,image.getHeight()/24))
                for(int x=0;x<image.getWidth();x+=Math.max(1,image.getWidth()/16))
                    if((image.getPixel(x,y)&0xf8f8f8)!=0)return false;
        }
        return true;
    }

    private void networkInfo() {
        new AlertDialog.Builder(this).setTitle(machineLabel)
                .setMessage((performanceLabel.isEmpty()?"":performanceLabel+" · "+frameRate+" FPS viewer limit\n\n")+"NAT shares outbound access through Termux. The guest sees Ethernet. Check a web page inside Android to confirm connectivity. Choose your data SIM in Galaxy SIM manager. Shut down the guest before changing its network setting.")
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
                    sendText(url);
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

    private void sendKeys(byte[] packet) {
        if(session==null || packet.length==0) return;
        if(touch!=null && touch.keys(packet,compatibilityKeyboard)) return;
        session.keys(packet);
    }
    private void tap(int key) { sendKeys(Rfb.tapPacket(key,takeModifiers())); }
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
        String[] items={input,full,"Paste text","Guest keyboard and keys","Phone / SMS","Network and SIM",
                "Display renderer","Reconnect display","Leave viewer",
                compatibilityKeyboard?"Use VirtIO keyboard":"Use compatibility keyboard (USB/PS2)",
                "Viewer frame limit: "+frameRate+" FPS (tap to switch)","Boot and input diagnostics"};
        new AlertDialog.Builder(this).setTitle("Guest controls").setItems(items,(d,i)->{
            switch(i) {
                case 0:
                    display.releaseInput();
                    mouseMode=!mouseMode;
                    getSharedPreferences("viewer",MODE_PRIVATE).edit().putBoolean("mouse",mouseMode).apply();
                    if (!mouseMode && (touch==null || !touch.connected())) connectTouch();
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
                case 9:
                    releaseKeys();
                    compatibilityKeyboard=!compatibilityKeyboard;
                    getSharedPreferences("viewer",MODE_PRIVATE).edit().putBoolean("usbKeyboard",compatibilityKeyboard).apply();
                    if(touch==null || !touch.connected()) connectTouch();
                    toast(compatibilityKeyboard?"Compatibility keyboard selected":"VirtIO keyboard selected"); break;
                case 11: inputDiagnostics(); break;
                case 10:
                    frameRate=frameRate==30?60:30;
                    getSharedPreferences("viewer",MODE_PRIVATE).edit().putInt("fps",frameRate).apply();
                    if(session!=null) session.setFrameRate(frameRate);
                    toast("Viewer limit: "+frameRate+" FPS"); break;
            }
        }).show();
    }
    private void guestKeys() {
        if(keyboardRow.getVisibility()!=View.VISIBLE) keyboard();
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
        sendKeys(Rfb.textPacket(value,takeModifiers()));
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
        navigationBar.setVisibility(View.GONE);
        clearModifiers();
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
        navigationBar.setVisibility(View.VISIBLE);
        clearModifiers();
        keyboardButton.setSelected(false);
        keyboardButton.setText("⌨\nKeyboard");
        display.requestFocus();
    }
    @Override public void onBackPressed() {
        if (keyboardRow.getVisibility()==View.VISIBLE) hideKeyboard();
        else navigate(11);
    }

    static int physicalSymbol(KeyEvent event) {
        int code=event.getKeyCode();
        if (code>=KeyEvent.KEYCODE_A && code<=KeyEvent.KEYCODE_Z) return 'a'+code-KeyEvent.KEYCODE_A;
        if (code>=KeyEvent.KEYCODE_0 && code<=KeyEvent.KEYCODE_9) return '0'+code-KeyEvent.KEYCODE_0;
        if (code>=KeyEvent.KEYCODE_NUMPAD_0 && code<=KeyEvent.KEYCODE_NUMPAD_9) return 0xffb0+code-KeyEvent.KEYCODE_NUMPAD_0;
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
            case KeyEvent.KEYCODE_INSERT: return 0xff63;
            case KeyEvent.KEYCODE_SYSRQ: return 0xff61;
            case KeyEvent.KEYCODE_BREAK: return 0xff13;
            case KeyEvent.KEYCODE_SCROLL_LOCK: return 0xff14;
            case KeyEvent.KEYCODE_NUM_LOCK: return 0xff7f;
            case KeyEvent.KEYCODE_NUMPAD_ENTER: return 0xff8d;
            case KeyEvent.KEYCODE_NUMPAD_ADD: return 0xffab;
            case KeyEvent.KEYCODE_NUMPAD_SUBTRACT: return 0xffad;
            case KeyEvent.KEYCODE_NUMPAD_MULTIPLY: return 0xffaa;
            case KeyEvent.KEYCODE_NUMPAD_DIVIDE: return 0xffaf;
            case KeyEvent.KEYCODE_NUMPAD_DOT: return 0xffae;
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
    private void inputDiagnostics() {
        final long presses=hostPresses;
        new Thread(()->{
            String info;
            try {info=new Machine(this).inputInfo();}
            catch(java.io.IOException ex){info="Runtime unavailable or older build. Restart the guest.";}
            final String details=info;
            runOnUiThread(()->new AlertDialog.Builder(this).setTitle("Boot and input diagnostics")
                    .setMessage(bootLabel+"\n"+performanceLabel+"\n"+
                            (display.bitmap==null?"No decoded frame":display.bitmap.getWidth()+"×"+display.bitmap.getHeight()+
                            (screenLooksBlank()?" · blank sample":" · visible pixels"))+
                            "\nHost presses: "+presses+"\n"+details+
                    "\n\nTap inside the guest, then reopen this dialog. Mouse counts button transitions; adb_ok counts completed Android input commands.")
                    .setPositiveButton("OK",null).show());
        },"Guest input diagnostics").start();
    }

    // Capture guest-bound gestures at the window, above either display
    // renderer. Controls, system bars and the host keyboard keep normal input.
    @Override public boolean dispatchTouchEvent(MotionEvent event) {
        if(display==null || banner==null || display.bitmap==null || session==null || banner.getVisibility()==View.VISIBLE) {
            routedGesture=false;
            return super.dispatchTouchEvent(event);
        }
        int action=event.getActionMasked();
        int[] location=new int[2];
        display.getLocationOnScreen(location);
        float dx=event.getRawX()-event.getX()-location[0],dy=event.getRawY()-event.getY()-location[1];
        if(action==MotionEvent.ACTION_DOWN) {
            routedGesture=display.viewport().contains(event.getX()+dx,event.getY()+dy);
            if(routedGesture)hostPresses++;
        }
        if(!routedGesture)return super.dispatchTouchEvent(event);
        MotionEvent copy=MotionEvent.obtain(event);
        copy.offsetLocation(dx,dy);
        try {display.onTouchEvent(copy);}
        finally {copy.recycle();}
        if(action==MotionEvent.ACTION_UP || action==MotionEvent.ACTION_CANCEL)routedGesture=false;
        return true;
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
                sendKeys(Rfb.keyPacket(sym,true));
            }
            return true;
        }
        if (event.getAction()==KeyEvent.ACTION_UP) {
            Integer previous=heldKeys.remove(event.getKeyCode());
            if (previous!=null) sendKeys(Rfb.keyPacket(previous,false));
            return true;
        }
        return super.dispatchKeyEvent(event);
    }
    private void releaseKeys() {
        if (session!=null) for(int sym:heldKeys.values()) sendKeys(Rfb.keyPacket(sym,false));
        clearModifiers();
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
            if(next!=null && touch!=null)touch.dimensions(next.getWidth(),next.getHeight());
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
                hideProgress=true;
                if(!screenLooksBlank())progress.setVisibility(View.GONE);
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
                if(type==MotionEvent.ACTION_DOWN && b==0)b=1;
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
