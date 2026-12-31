package org.gptenv.pockettwin;

import android.app.*;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.IBinder;
import android.os.PowerManager;

/** Foreground lifecycle owned by Pocket Twin; no Termux service or Python. */
public final class NativeVmService extends Service {
    private PowerManager.WakeLock wake;
    @Override public IBinder onBind(Intent intent){return null;}
    @Override public int onStartCommand(Intent intent,int flags,int startId){
        if(intent==null){stopSelf();return START_NOT_STICKY;}
        NotificationManager nm=getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel("vm","Virtual machine",NotificationManager.IMPORTANCE_LOW));
        PendingIntent open=PendingIntent.getActivity(this,0,new Intent().setClassName(this,"org.gptenv.pockettwin.ConsoleActivity"),
            PendingIntent.FLAG_IMMUTABLE|PendingIntent.FLAG_UPDATE_CURRENT);
        Notification notification=new Notification.Builder(this,"vm").setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentTitle("Pocket Twin virtual machine").setContentText("Native Android guest is running or starting")
                .setOngoing(true).setContentIntent(open).build();
        if(android.os.Build.VERSION.SDK_INT>=34)startForeground(41,notification,ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        else startForeground(41,notification);
        if(NativeVm.current!=null)return START_NOT_STICKY;
        try{
            NativeVm vm=new NativeVm(this,intent);NativeVm.lastError=null;NativeVm.current=vm;
            wake=getSystemService(PowerManager.class).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK,"PocketTwin:VM");
            wake.acquire();
            new Thread(()->{
                try{vm.runVm();}
                catch(Exception e){
                    NativeVm.lastError=e.getMessage()==null?"Native guest stopped unexpectedly":e.getMessage();
                    android.util.Log.e(NativeVm.TAG,NativeVm.lastError);
                }finally{
                    vm.cleanup();
                    if(NativeVm.current==vm)NativeVm.current=null;
                    new android.os.Handler(getMainLooper()).post(()->{if(NativeVm.current==null)stopSelf();});
                }
            },"Native ARM64 VM").start();
        }catch(Exception e){NativeVm.lastError=e.getMessage();stopSelf();}
        return START_NOT_STICKY;
    }
    @Override public void onDestroy(){
        NativeVm vm=NativeVm.current;if(vm!=null){vm.stopping=true;java.lang.Process p=vm.qemu;if(p!=null&&p.isAlive())p.destroy();}
        if(wake!=null&&wake.isHeld())wake.release();
        super.onDestroy();
    }
}
