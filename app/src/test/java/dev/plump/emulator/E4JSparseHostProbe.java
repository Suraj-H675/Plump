package dev.plump.emulator;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.Map;
import java.util.TreeMap;

/** Real native workload; only fresh ignored E4J trees, never prior histories. */
public final class E4JSparseHostProbe {
    private static final String CORE="55035f7f0e471e6816264eac2481c493682da2812fa724623a3b0c8a77b3373d";
    private static final long SIZE=VirtualSdFat16Validator.IMAGE_BYTES;
    private static final CheckpointStore.Identity ID=new CheckpointStore.Identity("ds",
            E3DiagnosticFatRecord.ROM_SHA256,"melondsds-libretro",
            "16f127dbb587a73371827ce79689c5d237c4b59b",
            "f394adbacb5722ee97c1b37c8064da9a25818310",CORE,"x86_64",1);
    private static final VirtualSdGenerationStore.TransactionControl NORMAL=VirtualSdGenerationStore.NO_CANCELLATION;

    public static void main(String[] args)throws Exception {
        if(args.length==3 && "--interrupt-child".equals(args[0])) {
            interruptedChild(owned(args[1]),owned(args[2]));return;
        }
        if(args.length==3 && "--verify-interruption".equals(args[0])) {
            verifyInterrupted(owned(args[1]),owned(args[2]));return;
        }
        if(args.length!=3)throw new IllegalArgumentException("OUTPUT_ROOT SEED PROVISIONED_ALPHA");
        Path root=owned(args[0]), seed=Path.of(args[1]), provisioned=owned(args[2]);
        if(Files.exists(root)||provisioned.startsWith(root))throw new IOException("Fresh output required");
        Path core=Path.of("app/build/p4-e4f-candidate/host-build-isolated/src/libretro/melondsds_libretro.so").toAbsolutePath();
        Path rom=Path.of("app/build/p4-e1-b/rom-alpha/plump_e1b_alpha.nds").toAbsolutePath();
        Path python=Path.of(System.getenv("PLUMP_E2_PYTHON"));
        if(!CORE.equals(hash(core))||!ID.romSha256.equals(hash(rom)))throw new IOException("Pinned input mismatch");
        String initial=E4HProvisioning.verify(seed,provisioned,ID.romSha256);
        Files.createDirectory(root);
        for(boolean sparse:new boolean[]{false,true}){
            Path mode=Files.createDirectory(root.resolve(sparse?"sparse":"dense"));
            var store=store(mode,sparse);
            var head=store.initialize(provisioned);
            if(!initial.equals(head.imageSha256))throw new IOException("Bootstrap differs");
            var history=new ArrayList<VirtualSdGenerationStore.Generation>();history.add(head);
            System.out.println("E4J_BASE mode="+mode.getFileName()+" allocated="+blocks(head.imageFile)+
                    " sha="+head.imageSha256);
            for(int i=1;i<=12;i++){
                long start=System.nanoTime();var before=io();
                var next=VirtualSdRealCoreProbe.runAndCommit(store,head,core,rom,python,mode,i);
                var after=io();long elapsed=(System.nanoTime()-start)/1000000;
                var guest=E3DiagnosticFatRecord.read(next.imageFile,true);
                if(guest.counter!=i||guest.previous!=i-1||next.sequence!=i+1||
                        !next.parentGenerationId.equals(head.id)||!hash(head.imageFile).equals(head.imageSha256))
                    throw new IOException("Native progression/parent mismatch");
                history.add(next);head=next;
                long retained=0;for(var g:history)retained+=blocks(g.imageFile);
                if(sparse&&retained>64L*1024*1024)throw new IOException("Sparse fixture budget exceeded");
                System.out.println("E4J_SAVE mode="+mode.getFileName()+" counter="+i+
                        " seq="+next.sequence+" allocated="+blocks(next.imageFile)+" retained="+retained+
                        " elapsedMs="+elapsed+" rchar="+(after.get("rchar")-before.get("rchar"))+
                        " wchar="+(after.get("wchar")-before.get("wchar"))+
                        " readBytes="+(after.get("read_bytes")-before.get("read_bytes"))+
                        " writeBytes="+(after.get("write_bytes")-before.get("write_bytes"))+
                        " sha="+next.imageSha256);
            }
            for(var g:history){if(!hash(g.imageFile).equals(g.imageSha256))throw new IOException("History changed");}
            if(!head.id.equals(store.currentForWrite().id))throw new IOException("Final HEAD mismatch");
            System.out.println("PASS_E4J_HISTORY mode="+mode.getFileName()+" saves=12 generations=13");
        }
        // Separate, matched copy benchmark. Dense fallback is deliberately
        // compared with the same instrumented scanner and full verification.
        Path bench=Files.createDirectory(root.resolve("copy-benchmark"));
        for(boolean sparse:new boolean[]{false,true})
            SparseImageCopy.copy(provisioned,bench.resolve(sparse?"sparse.img":"dense.img"),NORMAL,
                    (p,n)->false,!sparse,initial,E4JSparseHostProbe::evidence);
        if(!initial.equals(hash(provisioned))||!E4HProvisioning.SEED_SHA.equals(hash(seed)))
            throw new IOException("Source seed/provisioning changed");
        System.out.println("PASS_E4J_REAL_NATIVE_SPARSE_AND_DENSE");
    }

    // Run genuine guest progress, then stop at the first incomplete sparse
    // publication copy; a separate controller sends SIGKILL. No HEAD intent
    // has been created at this point.
    private static void interruptedChild(Path root,Path provisioned)throws Exception {
        if(Files.exists(root))throw new IOException("Fresh interruption root required");
        Files.createDirectory(root);
        var store=store(root,true);
        var head=store.initialize(provisioned);
        var w=store.openSession();
        Path core=Path.of("app/build/p4-e4f-candidate/host-build-isolated/src/libretro/melondsds_libretro.so").toAbsolutePath();
        Path rom=Path.of("app/build/p4-e1-b/rom-alpha/plump_e1b_alpha.nds").toAbsolutePath();
        if(!CORE.equals(hash(core))||!ID.romSha256.equals(hash(rom)))throw new IOException("Input changed");
        var receipt=VirtualSdRealCoreProbe.runNative(w,core,rom,
                Path.of(System.getenv("PLUMP_E2_PYTHON")),root,1);
        if(E3DiagnosticFatRecord.read(w.imageFile,true).counter!=1)throw new IOException("Guest save absent");
        Files.write(root.resolve("before-cut.txt"),(head.id+"\n"+head.imageSha256+"\n"+
                hash(w.imageFile)+"\n").getBytes(java.nio.charset.StandardCharsets.UTF_8),StandardOpenOption.CREATE_NEW);
        store.commitTransaction(w,receipt,"none",java.util.UUID.randomUUID().toString(),
                new VirtualSdGenerationStore.TransactionControl(){
                    public void checkCancellation()throws IOException {
                        try(var paths=Files.newDirectoryStream(w.imageFile.getParent(),"sparse-candidate-*")){
                            for(Path p:paths){
                                long n=Files.size(p);
                                if(n>0&&n<SIZE){
                                    try(var c=FileChannel.open(p,StandardOpenOption.WRITE)){c.force(true);}
                                    sync(p.getParent());
                                    Files.write(root.resolve("partial-copy-barrier.txt"),
                                            (p.getFileName()+" "+n+"\n").getBytes(java.nio.charset.StandardCharsets.UTF_8),
                                            StandardOpenOption.CREATE_NEW);
                                    System.out.println("E4J_PARTIAL_COPY_SYNCED bytes="+n);System.out.flush();
                                    try { Thread.sleep(60000); }
                                    catch(InterruptedException e){Thread.currentThread().interrupt();throw new IOException(e);}
                                    throw new IOException("Interruption controller did not stop child");
                                }
                            }
                        }
                    }
                    public boolean authorizePublication(String id){return false;}
                    public void publicationResolved(String id,VirtualSdGenerationStore.Outcome o){}
                });
        throw new IOException("Interruption controller did not kill child");
    }
    private static void verifyInterrupted(Path root,Path provisioned)throws Exception {
        var before=Files.readAllLines(root.resolve("before-cut.txt"));
        var store=store(root,true);
        var head=store.currentForWrite();
        if(head.sequence!=1||!head.id.equals(before.get(0))||!head.imageSha256.equals(before.get(1))||
                !head.imageSha256.equals(hash(provisioned))||
                Files.exists(root.resolve("canonical/PENDING_TRANSACTION.vsd"))||
                Files.exists(root.resolve("canonical/HEAD.0")))
            throw new IOException("Unverified authority after interruption");
        Path working=root.resolve("canonical/working");
        Path abandoned;
        try(var dirs=Files.list(working)){abandoned=dirs.findFirst().orElseThrow();}
        Path closed=abandoned.resolve(VirtualSdGenerationStore.IMAGE_RELATIVE);
        if(!hash(closed).equals(before.get(2))||E3DiagnosticFatRecord.read(closed,true).counter!=1)
            throw new IOException("Closed working evidence changed");
        String name=new String(Files.readAllBytes(root.resolve("partial-copy-barrier.txt")),
                java.nio.charset.StandardCharsets.UTF_8).split(" ")[0];
        Path partial=closed.resolveSibling(name);
        if(Files.size(partial)<=0||Files.size(partial)>=SIZE)throw new IOException("Partial evidence absent");
        // Normal cold-open quarantines abandoned work, not committed HEAD.
        var fresh=store.openSession();
        if(!head.imageSha256.equals(hash(fresh.imageFile)))throw new IOException("Wrong cold recovery");
        try(var dirs=Files.list(root.resolve("canonical/quarantine"))){
            Path quarantine=dirs.findFirst().orElseThrow();
            Path retained=quarantine.resolve(VirtualSdGenerationStore.IMAGE_RELATIVE);
            if(!hash(retained).equals(before.get(2))||!Files.exists(retained.resolveSibling(name)))
                throw new IOException("Interrupted evidence lost");
        }
        fresh.close();
        if(!head.id.equals(store.currentForWrite().id))throw new IOException("Authority changed on recovery");
        System.out.println("PASS_E4J_REAL_COPY_INTERRUPTION_HEAD_UNCHANGED");
    }
    private static VirtualSdGenerationStore store(Path mode,boolean sparse) {
        return new VirtualSdGenerationStore(mode.resolve("canonical"),ID,"canonical",SIZE,
                E4JSparseHostProbe::sync,new VirtualSdFat16Validator(),p->{},StorageCapacity.host(),
                (p,n)->{
                    exec("fallocate","-l",Long.toString(n),p.toString());
                    if(blocks(p)<n)throw new IOException("Host preallocation not full");
                    return true;
                },sparse?E4JSparseHostProbe::evidence:null,sparse?n->{
                    try(var paths=Files.walk(mode)){
                        long images=paths.filter(p->Files.isRegularFile(p)&&
                                (p.getFileName().toString().equals("dldi_sd_card.bin")||
                                 p.getFileName().toString().startsWith("sparse-candidate-"))).count();
                        if(images>=16)throw new IOException("Host image bound");
                    }
                }:null);
    }
    private static void evidence(Path source,Path target,boolean writable,boolean preallocated,
                                 long length,long written,long copy,long verify)throws IOException {
        long allocated=blocks(target),sourceAllocated=blocks(source);
        if(writable&&allocated<length)throw new IOException("Host writable allocation below logical length");
        System.out.println("E4J_COPY writable="+writable+" preallocated="+preallocated+
                " logical="+length+" written="+written+" allocated="+allocated+
                " sourceAllocated="+sourceAllocated+" copyMs="+copy+" verifyMs="+verify);
    }
    private static Path owned(String name)throws IOException{
        Path p=Path.of(name).toAbsolutePath().normalize(),base=Path.of("app/build/p4-e4j").toAbsolutePath().normalize();
        if(!p.startsWith(base)||p.equals(base))throw new IOException("Outside E4J root");
        for(Path q=p;q!=null;q=q.getParent())if(Files.isSymbolicLink(q))throw new IOException("Linked path");
        return p;
    }
    private static void sync(Path p)throws IOException{try(var c=FileChannel.open(p,StandardOpenOption.READ)){c.force(true);}}
    private static String hash(Path p)throws Exception{
        var md=MessageDigest.getInstance("SHA-256");
        try(var in=Files.newInputStream(p)){byte[] b=new byte[65536];for(int n;(n=in.read(b))!=-1;)md.update(b,0,n);}
        return HexFormat.of().formatHex(md.digest());
    }
    private static long blocks(Path p)throws IOException{return Long.parseLong(exec("stat","-c","%b",p.toString()).trim())*512;}
    private static String exec(String...cmd)throws IOException{
        Process p=new ProcessBuilder(cmd).redirectErrorStream(true).start();
        try{
            if(!p.waitFor(15,java.util.concurrent.TimeUnit.SECONDS)){p.destroyForcibly();throw new IOException("Host probe timed out");}
            String out=new String(p.getInputStream().readAllBytes(),java.nio.charset.StandardCharsets.UTF_8);
            if(p.exitValue()!=0)throw new IOException(out);return out;
        }catch(InterruptedException e){p.destroyForcibly();Thread.currentThread().interrupt();throw new IOException(e);}
    }
    private static Map<String,Long> io()throws IOException{
        var m=new TreeMap<String,Long>();for(String line:Files.readAllLines(Path.of("/proc/self/io"))){
            String[] a=line.split(": ",2);m.put(a[0],Long.parseLong(a[1]));}
        return m;
    }
}
