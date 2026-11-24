package dev.plump.emulator;

import android.content.Context;
import android.os.Debug;
import java.io.BufferedReader;
import java.io.FileReader;
import java.io.IOException;

/** Disposable evidence only. Peak of sampled values, not allocator instrumentation. */
final class RuntimeImportMemory {
    private final Context context;
    private volatile boolean finished;
    private volatile String stage="read";
    private long javaPeak,nativePeak,rssPeak,hwm;
    private long since=android.os.SystemClock.elapsedRealtime();
    RuntimeImportMemory(Context context) {
        this.context=context.getApplicationContext();
        sample();
        Thread worker=new Thread(()->{
            while(!finished) {
                sample();
                try{Thread.sleep(25);}catch(InterruptedException e){return;}
            }
        },"Plump-import-memory");
        worker.setDaemon(true);worker.start();
    }
    synchronized void stage(String next) {
        sample();
        E4JourneyEvidence.record(context,"E4N_MEMORY stage="+stage+" java="+javaPeak+" native="+nativePeak+" rssKiB="+rssPeak+" processHwmKiB="+hwm+
                " javaLimit="+Runtime.getRuntime().maxMemory()+" ms="+(android.os.SystemClock.elapsedRealtime()-since));
        stage=next;since=android.os.SystemClock.elapsedRealtime();javaPeak=nativePeak=rssPeak=0;sample();
    }
    synchronized void finish() {
        if(finished)return;
        stage("finished");finished=true;
    }
    private synchronized void sample() {
        Runtime r=Runtime.getRuntime();
        javaPeak=Math.max(javaPeak,r.totalMemory()-r.freeMemory());
        nativePeak=Math.max(nativePeak,Debug.getNativeHeapAllocatedSize());
        try(BufferedReader in=new BufferedReader(new FileReader("/proc/self/status"))) {
            for(String line;(line=in.readLine())!=null;)
                if(line.startsWith("VmRSS:"))rssPeak=Math.max(rssPeak,Long.parseLong(line.trim().split("\\s+")[1]));
                else if(line.startsWith("VmHWM:"))hwm=Math.max(hwm,Long.parseLong(line.trim().split("\\s+")[1]));
        }catch(IOException | RuntimeException ignored){}
    }
}
