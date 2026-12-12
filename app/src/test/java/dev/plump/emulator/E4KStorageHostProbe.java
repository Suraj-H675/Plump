package dev.plump.emulator;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/** Host-only real-coordinator probes. Every mutation is confined to a fresh E4K tree. */
public final class E4KStorageHostProbe {
    private static final long MIB=1024L*1024, SIZE=128*MIB, BUDGET=640*MIB;
    private static final String CORE="55035f7f0e471e6816264eac2481c493682da2812fa724623a3b0c8a77b3373d";
    private static final String ALPHA=E3DiagnosticFatRecord.ROM_SHA256, BETA=E3DiagnosticFatRecord.BETA_ROM_SHA256;
    private static final VirtualSdGenerationStore.TransactionControl NORMAL=VirtualSdGenerationStore.NO_CANCELLATION;
    private static final Path SCOPE=Path.of("app/build/p4-e4k").toAbsolutePath().normalize();
    private static final Path NATIVE=Path.of("app/build/p4-e4f-candidate/host-build-isolated/src/libretro/melondsds_libretro.so").toAbsolutePath();
    private static final Path ROM=Path.of("app/build/p4-e1-b/rom-alpha/plump_e1b_alpha.nds").toAbsolutePath();
    private static final Path SEED=Path.of("app/build/p4-e3a/baseline/dldi_sd_card.bin").toAbsolutePath();

    public static void main(String[] args)throws Exception {
        if(args.length<2)throw new IllegalArgumentException("MODE OWNED_ROOT [INPUTS]");
        Path root=owned(args[1]);
        switch(args[0]){
            case "history":
                if(args.length!=4)throw new IllegalArgumentException("history root alpha-image beta-image");
                history(root,owned(args[2]),owned(args[3]));break;
            case "contention-close": contentionClose(root,owned(args[2]));break;
            case "hold-global": holdGlobal(root);break;
            case "hold-budget": holdBudget(root);break;
            case "admit": admit(root,Long.parseLong(args[2]));break;
            case "branch-hold": branchHold(root,owned(args[2]),owned(args[3]));break;
            case "branch-conflict": branchConflict(root);break;
            case "branch-recover": branchRecover(root);break;
            case "interrupt": interruptedCommit(root,owned(args[2]));break;
            case "recover-commit": recoverCommit(root);break;
            default:throw new IllegalArgumentException("Unknown mode");
        }
    }
    private static StorageOwnership owner(Path root,long budget)throws IOException{
        return new StorageOwnership(root,budget, (2*1024+768)*MIB,
                p->p.toFile().getUsableSpace(),p->p.toFile().getUsableSpace(),E4KStorageHostProbe::blocks);
    }
    private static CheckpointStore.Identity identity(String rom){
        return new CheckpointStore.Identity("ds",rom,"melondsds-libretro",
                "16f127dbb587a73371827ce79689c5d237c4b59b",
                "f394adbacb5722ee97c1b37c8064da9a25818310",CORE,"x86_64",1);
    }
    private static Path game(Path files,String rom){return files.resolve("e4-only/rom-"+rom);}
    private static VirtualSdGenerationStore store(Path files,String rom,String branch,StorageOwnership owner){
        Path game=game(files,rom);
        Path path="canonical".equals(branch)?game.resolve("canonical"):game.resolve("branches/branch-"+branch);
        return new VirtualSdGenerationStore(path,identity(rom),branch,SIZE,E4KStorageHostProbe::sync,
                new VirtualSdFat16Validator(),point->{},StorageCapacity.host(),
                (p,n)->{exec("fallocate","-l",Long.toString(n),p.toString());
                    if(blocks(p)<n)throw new IOException("Physical reservation incomplete");return true;},
                (s,t,w,a,n,x,c,v)->{
                    long b=blocks(t);
                    if(w&&(!a||b<n))throw new IOException("Working image not reserved");
                    owner.require(4*MIB);
                    System.out.println("COPY writable="+w+" bytes="+n+" written="+x+" allocated="+b+
                            " copyMs="+c+" verifyMs="+v);
                },n->owner.require(n+4*MIB),owner);
    }
    private static VirtualSdBackupStore backups(Path root,StorageOwnership owner){
        return new VirtualSdBackupStore(root,E4KStorageHostProbe::sync,new VirtualSdFat16Validator(),
                SIZE,VirtualSdBackupStore.NO_FAULT,owner);
    }
    private static VirtualSdGenerationStore.Generation initialize(Path files,String rom,Path image,StorageOwnership owner)
            throws IOException{
        String expected=E4HProvisioning.verify(SEED,image,rom);
        return owner.run(NORMAL,()->{
            var result=store(files,rom,"canonical",owner).initializeTransaction(image,"none","none",
                    UUID.randomUUID().toString(),NORMAL,expected);
            if(result.outcome!=VirtualSdGenerationStore.Outcome.COMMITTED||!result.cleanupResolved||
                    result.generation==null||!expected.equals(result.generation.imageSha256))
                throw new IOException("Initialization failed",result.failure);
            return result.generation;
        });
    }
    private static Path newFiles(Path root)throws IOException{
        Files.createDirectory(root);return Files.createDirectory(root.resolve("files"));
    }
    private static Path pinnedRom(Path root)throws Exception{
        if(!CORE.equals(hash(NATIVE))||!ALPHA.equals(hash(ROM)))throw new IOException("Native pins changed");
        // Same logical basename as the zero-frame E4H provisioning harness.
        Path rom=Files.copy(ROM,root.resolve("plump-local.nds"));
        if(!ALPHA.equals(hash(rom)))throw new IOException("ROM copy changed");
        return rom;
    }
    private static void history(Path root,Path alpha,Path beta)throws Exception{
        Path files=newFiles(root), rom=pinnedRom(root);
        var o=owner(files,BUDGET);
        o.run(NORMAL,()->{
            o.require(SIZE+4*MIB);
            Path dir=Files.createDirectory(files.resolve("e4-only"));
            exec("cp","--reflink=never","--sparse=always",SEED.toString(),dir.resolve("seed.img").toString());
            return null;
        });
        var first=initialize(files,ALPHA,alpha,o);
        var betaHead=initialize(files,BETA,beta,o);
        var s=store(files,ALPHA,"canonical",o);
        var heads=new ArrayList<VirtualSdGenerationStore.Generation>();heads.add(first);
        var head=first;
        Path python=Path.of(System.getenv("PLUMP_E2_PYTHON"));
        for(int i=1;i<=12;i++){
            long start=System.nanoTime();
            VirtualSdGenerationStore.WorkingSession w;
            try(var profile=ImageVerificationProfile.begin()){
                w=o.run(NORMAL,s::openSession);
                printProfile("OPEN",i,profile);
            }
            long opened=System.nanoTime();
            // No app-wide lease while guest code runs, branch lease remains.
            var receipt=VirtualSdRealCoreProbe.runNative(w,NATIVE,rom,python,root,i);
            long closed=System.nanoTime();
            VirtualSdGenerationStore.Generation next;
            try(var profile=ImageVerificationProfile.begin()){
                next=o.run(NORMAL,()->s.commit(w,receipt));
                printProfile("COMMIT",i,profile);
            }
            long finished=System.nanoTime();
            var record=E3DiagnosticFatRecord.read(next.imageFile,true);
            if(record.counter!=i||record.previous!=i-1||next.sequence!=i+1||
                    !head.id.equals(next.parentGenerationId)||!head.imageSha256.equals(hash(head.imageFile)))
                throw new IOException("Guest progression/previous authority mismatch");
            heads.add(next);head=next;
            long used=o.run(NORMAL,o::allocatedBytes);
            if(used>64*MIB)throw new IOException("Retained sparse fixture budget exceeded before backups");
            System.out.println("SAVE counter="+i+" seq="+next.sequence+" allocated="+used+
                    " openMs="+(opened-start)/1000000+" nativeMs="+(closed-opened)/1000000+
                    " commitMs="+(finished-closed)/1000000+" sha="+next.imageSha256);
        }
        for(var g:heads)if(!g.imageSha256.equals(hash(g.imageFile)))throw new IOException("History changed");
        var canonical=head;
        // Real backup, portable export/readback, import, fork and restore under one owner.
        var archive=backups(game(files,ALPHA).resolve("exports"),o);
        var backup=o.run(NORMAL,()->archive.export(s,identity(ALPHA),"canonical"));
        String fork=UUID.randomUUID().toString(), restored=UUID.randomUUID().toString();
        o.run(NORMAL,()->{
            var forked=store(files,ALPHA,fork,o).initialize(canonical.imageFile,"canonical",canonical.id);
            if(!forked.imageSha256.equals(canonical.imageSha256))throw new IOException("Fork changed");
            var recovered=archive.restoreIntoNewBranch(backup.directory,identity(ALPHA),restored,
                    store(files,ALPHA,restored,o));
            if(!recovered.imageSha256.equals(canonical.imageSha256))throw new IOException("Restore changed");
            return null;
        });
        Path document=root.resolve("selected-provider.zip");
        o.run(NORMAL,()->{
            o.require(2*VirtualSdPortableBackup.MAX_ZIP+SIZE+4*MIB);
            var result=VirtualSdPortableBackup.export(() -> Files.newOutputStream(document,StandardOpenOption.CREATE_NEW),
                    ()->Files.newInputStream(document),archive,backup,identity(ALPHA),
                    files.resolve("e4-only/portable-verification"),VirtualSdPortableBackup.NO_FAULT);
            if(!result.verified.snapshot.imageSha256.equals(canonical.imageSha256))throw new IOException("Portable readback");
            // An existing backup UUID must never be overwritten.
            try(var in=Files.newInputStream(document)){
                try{VirtualSdPortableBackup.receive(in,archive,identity(ALPHA),
                        files.resolve("e4-only/portable-import"),true,VirtualSdPortableBackup.NO_FAULT);
                    throw new AssertionError("Duplicate import succeeded");}
                catch(IOException expected){System.out.println("DUPLICATE_IMPORT_REJECTED "+expected.getMessage());}
            }
            return null;
        });
        // Fresh independent external provider snapshot with a different UUID,
        // still referencing the verified canonical generation in this graph.
        var external=backups(root.resolve("provider-source"),null);
        var other=o.run(NORMAL,()->external.export(s,identity(ALPHA),"canonical"));
        Path freshDoc=root.resolve("fresh-provider.zip");
        VirtualSdPortableBackup.export(() -> Files.newOutputStream(freshDoc,StandardOpenOption.CREATE_NEW),
                ()->Files.newInputStream(freshDoc),external,other,identity(ALPHA),
                root.resolve("provider-check"),VirtualSdPortableBackup.NO_FAULT);
        o.run(NORMAL,()->{
            o.require(VirtualSdPortableBackup.MAX_ZIP+2*SIZE+4*MIB);
            VirtualSdPortableBackup.Verified imported;
            try(var in=Files.newInputStream(freshDoc)){
                imported=VirtualSdPortableBackup.receive(in,archive,identity(ALPHA),
                        files.resolve("e4-only/portable-import"),true,VirtualSdPortableBackup.NO_FAULT);
            }
            if(!imported.snapshot.imageSha256.equals(canonical.imageSha256))throw new IOException("Import mismatch");
            String branch=UUID.randomUUID().toString();
            var result=archive.restoreIntoNewBranch(imported.snapshot.directory,identity(ALPHA),branch,
                    store(files,ALPHA,branch,o));
            if(!result.imageSha256.equals(canonical.imageSha256))throw new IOException("Import restore mismatch");
            System.out.println("PORTABLE_IMPORT_RESTORED "+branch);
            return null;
        });
        o.run(NORMAL,()->{
            if(!canonical.id.equals(s.currentForWrite().id)||
                    !betaHead.id.equals(store(files,BETA,"canonical",o).currentForWrite().id))
                throw new IOException("Independent authority changed");
            System.out.println("FINAL_ALLOCATED "+o.allocatedBytes()+" budget="+BUDGET);
            return null;
        });
        if(!E4HProvisioning.SEED_SHA.equals(hash(SEED))||
                !E4HProvisioning.SEED_SHA.equals(hash(files.resolve("e4-only/seed.img"))))
            throw new IOException("Seed changed");
        System.out.println("PASS_E4K_COORDINATED_12_REAL_SAVES_BRANCH_BACKUP_PORTABLE");
    }
    private static void printProfile(String phase,int i,ImageVerificationProfile p){
        for(var e:p.results().entrySet()){
            long[] v=e.getValue();System.out.println("PROFILE "+phase+" save="+i+" kind="+e.getKey()+
                    " passes="+v[0]+" bytes="+v[1]+" millis="+v[2]/1000000);
        }
    }
    private static void holdGlobal(Path files)throws Exception {
        var owner=owner(files,BUDGET);
        owner.run(NORMAL,()->{
            System.out.println("GLOBAL_HELD");System.out.flush();
            System.in.read();return null;
        });
    }
    private static void contentionClose(Path root,Path alpha)throws Exception {
        Path files=newFiles(root),rom=pinnedRom(root);
        var o=owner(files,BUDGET);
        var head=initialize(files,ALPHA,alpha,o);
        var s=store(files,ALPHA,"canonical",o);
        var w=o.run(NORMAL,s::openSession);
        Path branch=game(files,ALPHA).resolve("canonical");
        Path headFile=branch.resolve("HEAD.1");
        String oldHead=hash(headFile);
        Process child=new ProcessBuilder(Path.of(System.getProperty("java.home"),"bin","java").toString(),
                "-cp",System.getProperty("java.class.path"),E4KStorageHostProbe.class.getName(),
                "hold-global",files.toString()).redirectErrorStream(true).start();
        var closed=new NativeClosePublication<VirtualSdGenerationStore.CoreCloseReceipt>();
        var count=new java.util.concurrent.atomic.AtomicInteger();
        String newest;
        try {
            var reader=new java.io.BufferedReader(new java.io.InputStreamReader(child.getInputStream()));
            long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(15);
            while(!reader.ready() && child.isAlive() && System.nanoTime()<deadline)Thread.sleep(20);
            if(!reader.ready()||!"GLOBAL_HELD".equals(reader.readLine()))
                throw new IOException("Independent global lease not confirmed");
            var receipt=closed.capture(()->{
                count.incrementAndGet();
                try {return VirtualSdRealCoreProbe.runNative(w,NATIVE,rom,
                        Path.of(System.getenv("PLUMP_E2_PYTHON")),root,1);}
                catch(Exception failure){throw new IOException("Native run failed",failure);}
            });
            if(!receipt.permitsCommit(SIZE)||E3DiagnosticFatRecord.read(w.imageFile,true).counter!=1)
                throw new IOException("Genuine native close/progress missing");
            newest=hash(w.imageFile);
            System.out.println("NATIVE_CLOSE_SUCCESS counter=1 closedSha="+newest);
            try{closed.publish(o,r->s.commit(w,r));throw new AssertionError("Publication bypassed owner");}
            catch(StorageOwnership.Busy expected){System.out.println("PUBLICATION_DEFERRED");}
            if(!closed.canRetry()||w.isTerminal()||!oldHead.equals(hash(headFile))||
                    !head.imageSha256.equals(hash(head.imageFile))||!newest.equals(hash(w.imageFile))||
                    Files.exists(branch.resolve("HEAD.0"))||Files.exists(branch.resolve("PENDING_TRANSACTION.vsd")))
                throw new IOException("Deferred publication altered evidence or authority");
            System.out.println("PRIOR_HEAD_AND_NEWEST_WORKING_PRESERVED");
            if(closed.capture(()->{throw new IOException("Duplicate native close");})!=receipt)
                throw new IOException("Native receipt not retained");
        } finally {
            child.getOutputStream().close();
            if(!child.waitFor(15,TimeUnit.SECONDS)){child.destroyForcibly();throw new IOException("Holder failed to exit");}
            if(child.exitValue()!=0)throw new IOException("Holder failed");
        }
        var next=closed.publish(o,r->s.commit(w,r));
        if(count.get()!=1||!w.isTerminal()||next.sequence!=2||
                !next.parentGenerationId.equals(head.id)||!newest.equals(next.imageSha256)||
                E3DiagnosticFatRecord.read(next.imageFile,true).counter!=1||
                !head.imageSha256.equals(hash(head.imageFile)))
            throw new IOException("Deferred publication failed");
        try{closed.publish(o,r->s.commit(w,r));throw new AssertionError("Duplicate publication");}
        catch(IOException expected){System.out.println("DUPLICATE_PUBLICATION_DENIED");}
        o.run(NORMAL,()->{
            if(!next.id.equals(s.currentForWrite().id))throw new IOException("Cold HEAD mismatch");
            try(var entries=Files.list(branch.resolve("generations"))){
                if(entries.count()!=2)throw new IOException("Unexpected duplicate generation");
            }
            return null;
        });
        System.out.println("PASS_E4K_NATIVE_CLOSE_CONTENTION_RETRY");
    }
    private static void holdBudget(Path root)throws Exception{
        Files.createDirectory(root);var o=owner(root,16*MIB);
        o.run(NORMAL,()->{
            o.require(10*MIB);
            Path data=Files.createFile(root.resolve("abandoned-allocation.bin"));
            exec("fallocate","-l",Long.toString(10*MIB),data.toString());
            try(var c=FileChannel.open(data,StandardOpenOption.WRITE)){c.force(true);}
            sync(root);
            System.out.println("BUDGET_HOLDER_SYNCED allocated="+o.allocatedBytes());System.out.flush();
            System.in.read();return null;
        });
    }
    private static void admit(Path root,long bytes)throws Exception{
        var o=owner(root,16*MIB);
        try{o.run(NORMAL,()->{o.require(bytes);System.out.println("ADMITTED "+bytes);return null;});}
        catch(IOException denied){System.out.println("DENIED "+denied.getMessage());System.exit(3);}
    }
    private static void branchHold(Path root,Path alpha,Path beta)throws Exception{
        Path files=newFiles(root);var o=owner(files,BUDGET);
        var head=initialize(files,ALPHA,alpha,o);initialize(files,BETA,beta,o);
        var w=o.run(NORMAL,store(files,ALPHA,"canonical",o)::openSession);
        Files.write(root.resolve("branch-before.txt"),(head.id+"\n"+head.imageSha256+"\n"+w.id+"\n").getBytes(),
                StandardOpenOption.CREATE_NEW);
        System.out.println("BRANCH_HELD_GLOBAL_RELEASED");System.out.flush();System.in.read();
    }
    private static void branchConflict(Path root)throws Exception{
        Path files=root.resolve("files");var o=owner(files,BUDGET);
        o.run(NORMAL,()->{
            try{store(files,ALPHA,"canonical",o).openSession();throw new AssertionError("Conflicting writer opened");}
            catch(IOException busy){if(!busy.getMessage().contains("active writer"))throw busy;
                System.out.println("SAME_BRANCH_REJECTED");}
            var beta=store(files,BETA,"canonical",o);var w=beta.openSession();
            if(blocks(w.imageFile)<SIZE)throw new IOException("Other branch unreserved");
            w.close();System.out.println("OTHER_GAME_ALLOCATED_WHILE_ALPHA_HELD");return null;
        });
    }
    private static void branchRecover(Path root)throws Exception{
        Path files=root.resolve("files");var o=owner(files,BUDGET);
        var before=Files.readAllLines(root.resolve("branch-before.txt"));
        o.run(NORMAL,()->{
            var s=store(files,ALPHA,"canonical",o);var head=s.currentForWrite();
            if(!head.id.equals(before.get(0))||!head.imageSha256.equals(before.get(1)))throw new IOException("Authority changed");
            var w=s.openSession();
            Path q=game(files,ALPHA).resolve("canonical/quarantine");
            try(var paths=Files.list(q)){if(paths.noneMatch(p->p.getFileName().toString().startsWith("abandoned-session-"+before.get(2))))
                throw new IOException("Abandoned working missing");}
            w.close();System.out.println("PASS_BRANCH_COLD_RECOVERY");return null;
        });
    }
    private static void interruptedCommit(Path root,Path alpha)throws Exception{
        Path files=newFiles(root),rom=pinnedRom(root);var o=owner(files,BUDGET);
        var head=initialize(files,ALPHA,alpha,o);
        var s=store(files,ALPHA,"canonical",o);
        var w=o.run(NORMAL,s::openSession);
        var receipt=VirtualSdRealCoreProbe.runNative(w,NATIVE,rom,Path.of(System.getenv("PLUMP_E2_PYTHON")),root,1);
        if(E3DiagnosticFatRecord.read(w.imageFile,true).counter!=1)throw new IOException("Missing real progress");
        Files.write(root.resolve("commit-before.txt"),(head.id+"\n"+head.imageSha256+"\n"+hash(w.imageFile)+"\n").getBytes(),
                StandardOpenOption.CREATE_NEW);
        o.run(NORMAL,()->{
            s.commitTransaction(w,receipt,"none",UUID.randomUUID().toString(),new VirtualSdGenerationStore.TransactionControl(){
                public void checkCancellation()throws IOException{
                    try(var paths=Files.newDirectoryStream(w.imageFile.getParent(),"sparse-candidate-*")){
                        for(Path p:paths){long n=Files.size(p);if(n>0&&n<SIZE){
                            try(var c=FileChannel.open(p,StandardOpenOption.WRITE)){c.force(true);}
                            sync(p.getParent());
                            Files.write(root.resolve("cut.txt"),(p.getFileName()+" "+n+"\n").getBytes(),StandardOpenOption.CREATE_NEW);
                            System.out.println("COMMIT_CUT_SYNCED "+n);System.out.flush();System.in.read();
                            throw new IOException("Controller did not kill child");
                        }}
                    }
                }
                public boolean authorizePublication(String id){return false;}
                public void publicationResolved(String id,VirtualSdGenerationStore.Outcome out){}
            });return null;
        });
        throw new IOException("Controller failed to interrupt");
    }
    private static void recoverCommit(Path root)throws Exception{
        Path files=root.resolve("files");var o=owner(files,BUDGET);
        var before=Files.readAllLines(root.resolve("commit-before.txt"));
        String[] cut=Files.readAllLines(root.resolve("cut.txt")).get(0).split(" ");
        var s=store(files,ALPHA,"canonical",o);
        o.run(NORMAL,()->{
            var head=s.currentForWrite();
            Path branch=game(files,ALPHA).resolve("canonical");
            if(head.sequence!=1||!head.id.equals(before.get(0))||!head.imageSha256.equals(before.get(1))||
                    Files.exists(branch.resolve("HEAD.0"))||Files.exists(branch.resolve("PENDING_TRANSACTION.vsd")))
                throw new IOException("Interrupted commit published authority");
            var fresh=s.openSession();
            try(var paths=Files.walk(branch.resolve("quarantine"))){
                Path partial=paths.filter(p->p.getFileName().toString().equals(cut[0])).findFirst().orElseThrow();
                if(Files.size(partial)!=Long.parseLong(cut[1])||
                        !before.get(2).equals(hashIo(partial.resolveSibling("dldi_sd_card.bin"))))
                    throw new IOException("Closed working or partial evidence lost");
            }
            fresh.close();System.out.println("PASS_COMMIT_COLD_RECOVERY");return null;
        });
    }
    private static Path owned(String name)throws IOException{
        Path p=Path.of(name).toAbsolutePath().normalize();
        if(!p.startsWith(SCOPE)||p.equals(SCOPE))throw new IOException("Outside E4K test area");
        for(Path q=p;q!=null;q=q.getParent())if(Files.isSymbolicLink(q))throw new IOException("Linked test path");
        return p;
    }
    private static String exec(String...cmd)throws IOException{
        Process p=new ProcessBuilder(cmd).redirectErrorStream(true).start();
        try{
            if(!p.waitFor(20,TimeUnit.SECONDS)){p.destroyForcibly();throw new IOException("Command timeout");}
            String out=new String(p.getInputStream().readAllBytes());
            if(p.exitValue()!=0)throw new IOException(out);return out;
        }catch(InterruptedException e){p.destroyForcibly();Thread.currentThread().interrupt();throw new IOException(e);}
    }
    private static long blocks(Path p)throws IOException{return Long.parseLong(exec("stat","-c","%b",p.toString()).trim())*512;}
    private static void sync(Path p)throws IOException{try(var c=FileChannel.open(p,StandardOpenOption.READ)){c.force(true);}}
    private static String hash(Path p)throws Exception{
        var md=MessageDigest.getInstance("SHA-256");
        try(var in=Files.newInputStream(p)){byte[] b=new byte[65536];for(int n;(n=in.read(b))!=-1;)md.update(b,0,n);}
        return HexFormat.of().formatHex(md.digest());
    }
    private static String hashIo(Path p)throws IOException{try{return hash(p);}catch(Exception e){throw new IOException(e);}}
}
