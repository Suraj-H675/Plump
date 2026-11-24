package dev.plump.emulator;

import java.nio.file.Path;
import java.util.Map;
import java.util.TreeMap;

/** Opt-in host measurement only; no verification result is cached or reused. */
final class ImageVerificationProfile implements AutoCloseable {
    private static final ThreadLocal<ImageVerificationProfile> ACTIVE=new ThreadLocal<>();
    private final Map<String,long[]> totals=new TreeMap<>();
    private ImageVerificationProfile() {}
    static ImageVerificationProfile begin() {
        if(ACTIVE.get()!=null)throw new IllegalStateException("Nested verification profile");
        var p=new ImageVerificationProfile();ACTIVE.set(p);return p;
    }
    static long start() { return ACTIVE.get()==null?0:System.nanoTime(); }
    static void finish(long start,String operation,Path path,long bytes) {
        if(start==0 || bytes<1024*1024)return; // Exclude small record checks.
        var p=ACTIVE.get();if(p==null)return;
        String kind="other";
        for(Path part:path) {
            if("generations".equals(part.toString()))kind="immutable";
            if("working".equals(part.toString()))kind="working";
        }
        if(path.getFileName().toString().startsWith("sparse-candidate-"))kind="candidate";
        long[] t=p.totals.computeIfAbsent(operation+"/"+kind,k->new long[3]);
        t[0]++;t[1]+=bytes;t[2]+=System.nanoTime()-start;
    }
    Map<String,long[]> results() { return new TreeMap<>(totals); }
    @Override public void close() { ACTIVE.remove(); }
}
