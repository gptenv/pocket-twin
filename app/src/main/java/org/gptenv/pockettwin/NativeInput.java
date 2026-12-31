package org.gptenv.pockettwin;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.*;
import org.json.*;

/** Direct QMP input. Coordinates and key symbols are validated before dispatch. */
final class NativeInput {
    private static final Map<Integer,String> KEYS = new HashMap<>();
    static {
        KEYS.put(32,"spc");
        KEYS.put(39,"apostrophe");
        KEYS.put(44,"comma");
        KEYS.put(45,"minus");
        KEYS.put(46,"dot");
        KEYS.put(47,"slash");
        KEYS.put(48,"0");
        KEYS.put(49,"1");
        KEYS.put(50,"2");
        KEYS.put(51,"3");
        KEYS.put(52,"4");
        KEYS.put(53,"5");
        KEYS.put(54,"6");
        KEYS.put(55,"7");
        KEYS.put(56,"8");
        KEYS.put(57,"9");
        KEYS.put(59,"semicolon");
        KEYS.put(61,"equal");
        KEYS.put(91,"bracket_left");
        KEYS.put(92,"backslash");
        KEYS.put(93,"bracket_right");
        KEYS.put(96,"grave_accent");
        KEYS.put(97,"a");
        KEYS.put(98,"b");
        KEYS.put(99,"c");
        KEYS.put(100,"d");
        KEYS.put(101,"e");
        KEYS.put(102,"f");
        KEYS.put(103,"g");
        KEYS.put(104,"h");
        KEYS.put(105,"i");
        KEYS.put(106,"j");
        KEYS.put(107,"k");
        KEYS.put(108,"l");
        KEYS.put(109,"m");
        KEYS.put(110,"n");
        KEYS.put(111,"o");
        KEYS.put(112,"p");
        KEYS.put(113,"q");
        KEYS.put(114,"r");
        KEYS.put(115,"s");
        KEYS.put(116,"t");
        KEYS.put(117,"u");
        KEYS.put(118,"v");
        KEYS.put(119,"w");
        KEYS.put(120,"x");
        KEYS.put(121,"y");
        KEYS.put(122,"z");
        KEYS.put(65288,"backspace");
        KEYS.put(65289,"tab");
        KEYS.put(65293,"ret");
        KEYS.put(65299,"pause");
        KEYS.put(65300,"scroll_lock");
        KEYS.put(65307,"esc");
        KEYS.put(65360,"home");
        KEYS.put(65361,"left");
        KEYS.put(65362,"up");
        KEYS.put(65363,"right");
        KEYS.put(65364,"down");
        KEYS.put(65365,"pgup");
        KEYS.put(65366,"pgdn");
        KEYS.put(65367,"end");
        KEYS.put(65377,"print");
        KEYS.put(65379,"insert");
        KEYS.put(65383,"menu");
        KEYS.put(65407,"num_lock");
        KEYS.put(65421,"kp_enter");
        KEYS.put(65450,"kp_multiply");
        KEYS.put(65451,"kp_add");
        KEYS.put(65453,"kp_subtract");
        KEYS.put(65454,"kp_decimal");
        KEYS.put(65455,"kp_divide");
        KEYS.put(65456,"kp_0");
        KEYS.put(65457,"kp_1");
        KEYS.put(65458,"kp_2");
        KEYS.put(65459,"kp_3");
        KEYS.put(65460,"kp_4");
        KEYS.put(65461,"kp_5");
        KEYS.put(65462,"kp_6");
        KEYS.put(65463,"kp_7");
        KEYS.put(65464,"kp_8");
        KEYS.put(65465,"kp_9");
        KEYS.put(65470,"f1");
        KEYS.put(65471,"f2");
        KEYS.put(65472,"f3");
        KEYS.put(65473,"f4");
        KEYS.put(65474,"f5");
        KEYS.put(65475,"f6");
        KEYS.put(65476,"f7");
        KEYS.put(65477,"f8");
        KEYS.put(65478,"f9");
        KEYS.put(65479,"f10");
        KEYS.put(65480,"f11");
        KEYS.put(65481,"f12");
        KEYS.put(65505,"shift");
        KEYS.put(65506,"shift_r");
        KEYS.put(65507,"ctrl");
        KEYS.put(65508,"ctrl_r");
        KEYS.put(65509,"caps_lock");
        KEYS.put(65513,"alt");
        KEYS.put(65514,"alt_r");
        KEYS.put(65515,"meta_l");
        KEYS.put(65516,"meta_r");
        KEYS.put(65535,"delete");
    }
    private final NativeVm vm;
    private final Map<Integer,int[]> fingers=new TreeMap<>();
    private final Set<String> held=new HashSet<>();
    private int buttons,px,py;
    private boolean selected,closed;
    NativeInput(NativeVm vm){
        this.vm=vm;
        synchronized(vm.inputLock){
            if(vm.inputOwner!=null)vm.inputOwner.close();
            vm.inputOwner=this;
        }
    }
    static String info(NativeVm vm){return (vm.nativeInput?"Native VirtIO multitouch and keyboard":"USB tablet and keyboard")+" · direct QMP · touch="+vm.touchCount+" mouse="+vm.mouseCount+" keys="+vm.keyCount;}
    private static JSONObject obj(Object... values){
        try{JSONObject o=new JSONObject();for(int i=0;i<values.length;i+=2)o.put((String)values[i],values[i+1]);return o;}
        catch(JSONException e){throw new IllegalArgumentException(e);}
    }
    private static JSONObject event(String type,JSONObject data){return obj("type",type,"data",data);}
    private static JSONObject button(String name,boolean down){return event("btn",obj("button",name,"down",down));}
    private static JSONObject axis(String name,int value){return event("abs",obj("axis",name,"value",value));}
    private static JSONObject touch(String type,int slot,int id,String axis,int value){
        return event("mtt",obj("type",type,"slot",slot,"tracking-id",id,"axis",axis,"value",value));
    }
    private static JSONObject key(String code,boolean down){return event("key",obj("key",obj("type","qcode","data",code),"down",down));}
    private void send(JSONArray events,boolean bound) throws IOException{
        if(events.length()==0)return;
        vm.execute("input-send-event",bound?obj("device","pt-screen","events",events):obj("events",events));
    }
    synchronized void contacts(int mask,int[] x,int[] y) throws IOException{
        if(closed||!vm.nativeInput)return;
        JSONArray events=new JSONArray();
        if(fingers.isEmpty()&&mask!=0)events.put(button("touch",true));
        for(int slot=0;slot<10;slot++)if(fingers.containsKey(slot)&&(mask&(1<<slot))==0){
            events.put(touch("end",slot,-1,"x",0));
        }
        Map<Integer,int[]> next=new TreeMap<>();
        for(int slot=0;slot<10;slot++)if((mask&(1<<slot))!=0){
            if(x[slot]<0||x[slot]>32767||y[slot]<0||y[slot]>32767)throw new IOException("Invalid touch position");
            int[] point={x[slot],y[slot]};next.put(slot,point);
            if(Arrays.equals(fingers.get(slot),point))continue;
            events.put(touch(fingers.containsKey(slot)?"update":"begin",slot,slot,"x",0));
            events.put(touch("data",slot,slot,"x",point[0]));events.put(touch("data",slot,slot,"y",point[1]));
        }
        if(!fingers.isEmpty()&&mask==0)events.put(button("touch",false));
        send(events,true);fingers.clear();fingers.putAll(next);vm.touchCount++;
    }
    synchronized void mouse(int x,int y,int mask,int wheel) throws IOException{
        if(closed)return;
        if(x<0||x>32767||y<0||y>32767||mask<0||mask>7||Math.abs(wheel)>12)throw new IOException("Invalid mouse position");
        if(!selected||(mask!=0&&buttons==0)){
            Object result=vm.execute("query-mice",new JSONObject());
            if(!(result instanceof JSONArray))throw new IOException("No virtual mouse");
            JSONArray mice=(JSONArray)result;boolean found=false;
            for(int i=0;i<mice.length();i++){
                JSONObject m=mice.optJSONObject(i);
                if(m!=null&&m.optBoolean("absolute")&&m.optString("name").toLowerCase(Locale.US).contains("tablet")){
                    vm.execute("human-monitor-command",obj("command-line","mouse_set "+m.optInt("index")));found=true;break;
                }
            }
            if(!found)throw new IOException("No USB tablet detected");selected=true;
        }
        JSONArray events=new JSONArray().put(axis("x",x)).put(axis("y",y));
        String[] names={"left","middle","right"};
        for(int i=0;i<3;i++){int bit=1<<i;if(((mask^buttons)&bit)!=0)events.put(button(names[i],(mask&bit)!=0));}
        for(int i=0;i<Math.abs(wheel);i++){String name=wheel>0?"wheel-up":"wheel-down";events.put(button(name,true));events.put(button(name,false));}
        send(events,false);buttons=mask;px=x;py=y;vm.mouseCount++;
    }
    synchronized void keys(byte[] strokes,boolean compatibility) throws IOException {
        if(closed)return;
        ByteBuffer b=ByteBuffer.wrap(strokes).order(ByteOrder.BIG_ENDIAN);
        boolean bound=vm.nativeInput&&!compatibility;
        while(b.remaining()>=8){
            int type=b.get()&255,down=b.get()&255;b.getShort();int symbol=b.getInt();
            String code=KEYS.get(symbol);
            if(type!=4||down>1||code==null)throw new IOException("Unsupported guest key");
            send(new JSONArray().put(key(code,down==1)),bound);
            String name=(bound?"v:":"u:")+code;
            if(down==1)held.add(name);else held.remove(name);vm.keyCount++;
            try{Thread.sleep(15);}catch(InterruptedException e){Thread.currentThread().interrupt();throw new IOException(e);}
        }
    }
    synchronized void navigation(int command) throws IOException {
        if(closed)return;
        String[][] codes={{"ac_back"},{"ac_home"},{"alt","tab"},{"volumeup"},{"volumedown"},{"power"}};
        if(command<11||command>16)throw new IOException("Unknown navigation key");
        String[] group=codes[command-11];
        JSONArray down=new JSONArray(),up=new JSONArray();
        for(String code:group)down.put(key(code,true));
        for(int i=group.length-1;i>=0;i--)up.put(key(group[i],false));
        send(down,vm.nativeInput);
        try{Thread.sleep(55);}catch(InterruptedException e){Thread.currentThread().interrupt();}
        finally{send(up,vm.nativeInput);}
    }
    synchronized void close(){
        if(closed)return;
        try{contacts(0,new int[10],new int[10]);}catch(IOException ignored){}
        if(buttons!=0)try{mouse(px,py,0,0);}catch(IOException ignored){}
        for(String name:new ArrayList<>(held))try{send(new JSONArray().put(key(name.substring(2),false)),name.startsWith("v:"));}catch(IOException ignored){}
        closed=true;held.clear();fingers.clear();
    }
}
