package dev.plump.emulator;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.concurrent.TimeUnit;

/** Real-core host integration for the generalized close/provision path. */
public final class E4LStorageHostProbe {
    private static final long MIB=1024*1024,SIZE=128*MIB,FLOOR=2816*MIB,BUDGET=640*MIB;
    private static String CORE="55035f7f0e471e6816264eac2481c493682da2812fa724623a3b0c8a77b3373d";
    private static boolean E4O,E4OR;
    private static Path SCOPE=Path.of("app/build/p4-e4l").toAbsolutePath().normalize();
    private static final Path SEED=Path.of("app/build/p4-e3a/baseline/dldi_sd_card.bin").toAbsolutePath();
    private static final VirtualSdGenerationStore.TransactionControl NORMAL=VirtualSdGenerationStore.NO_CANCELLATION;

    public static void main(String[] args)throws Exception {
        E4O=args.length==4 && args[0].equals("e4o-nested");
        E4OR=args.length==4 && args[0].equals("e4or-nested");
        if(E4OR) {
            args[0]="nested";
            CORE="80bd1ae5891c39915bfc79b5fea23ff8ff737215819e6a8e82745a47ffa1512c";
        }
        if(E4O) {
            args[0]="nested";
            CORE="497e0a0f898f96b6458699c20f4f77eda9a42235e6e450a6fef037f59997ee40";
        }
        boolean e4n=args.length==4 && (args[0].equals("directory")||args[0].equals("nested"));
        boolean runtime=args.length==4 && (args[0].equals("paint")||e4n);
        if(runtime) SCOPE=Path.of(E4OR?"app/build/p4-e4or":E4O?"app/build/p4-e4o":e4n?"app/build/p4-e4n":"app/build/p4-e4m").toAbsolutePath().normalize();
        if(args.length!=4 || !(args[0].equals("example")||args[0].equals("multi")||runtime))
            throw new IllegalArgumentException("example|multi FRESH_ROOT LICENSED_ROM ORACLE_PATCHED_ROM");
        String fixture=args[0];Path root=owned(args[1]);
        Path raw=runtime?owned(args[2]):Path.of(args[2]);
        byte[] rom=Files.readAllBytes(raw);Path patched=owned(args[3]);
        if(runtime) {
            if(!raw.equals(SCOPE.resolve(e4n?"roms/"+(fixture.equals("directory")?"directory.nds":"nested-64m.nds"):"roms/paint/plump_e4m_paint.nds")))
                throw new IOException("Host workload must be locally built CC0 painter");
            long start=System.nanoTime();
            String result=command(SCOPE.resolve(E4OR||E4O?"runtime-probe":e4n?"runtime-probe-final":"runtime-probe").toString(),raw.toString(),patched.toString());
            if(!result.contains("ADMITTED mode=3 sram=0"))throw new IOException("Runtime admission rejected");
            System.out.println("RUNTIME_ORACLE "+ms(start)+"ms "+result);
        }
        var proof=new E4HProvisioning.RomProof(hash(rom),hash(patched),Math.toIntExact(Files.size(patched)));
        if(E4LNativeStorage.inspect(rom)!=E4LNativeStorage.Mode.HOMEBREW_DLDI_CANDIDATE)
            throw new IOException("Not a bounded DS DLDI candidate");
        Files.createDirectory(root);
        Path files=Files.createDirectory(root.resolve("files")), stageRoot=Files.createDirectory(files.resolve("e4-only"));
        var owner=new StorageOwnership(files,BUDGET,FLOOR,p->p.toFile().getUsableSpace(),
                p->p.toFile().getUsableSpace(),E4LStorageHostProbe::blocks);
        var identity=new CheckpointStore.Identity("ds",proof.romSha,"melondsds-libretro",
                "16f127dbb587a73371827ce79689c5d237c4b59b","f394adbacb5722ee97c1b37c8064da9a25818310",
                CORE,"x86_64",1);
        Path branch=stageRoot.resolve("rom-"+proof.romSha).resolve("canonical");
        var store=store(branch,identity,owner);
        // Identity denial before any staging. Real independent core interruption
        // after detached load; no guest frames or native close were allowed.
        try {
            owner.run(NORMAL,()->E4HProvisioning.initializeVerified(store,stageRoot,SEED,
                    new E4HProvisioning.RomProof("a".repeat(64),proof.injectedSha,proof.length),
                    rom,(dir,bytes)->{throw new AssertionError("Wrong ROM reached native core");},
                    n->owner.require(n+4*MIB),E4LStorageHostProbe::allocate,
                    E4LStorageHostProbe::sync,NORMAL,System.out::println));
            throw new AssertionError("Incorrect identity accepted");
        } catch(IOException expected){System.out.println("WRONG_IDENTITY_DENIED "+expected.getMessage());}
        if(owner.run(NORMAL,store::currentForWrite)!=null)throw new IOException("Unexpected HEAD");
        try {
            owner.run(NORMAL,()->{
                owner.require(2*SIZE+4*MIB);
                return E4HProvisioning.initializeVerified(store,stageRoot,SEED,proof,rom,
                        (dir,bytes)->run(root,fixture,dir,E4OR?"fault-provision":"cut-provision",0,"none","interrupted-provision"),
                        n->owner.require(n+4*MIB),E4LStorageHostProbe::allocate,
                        E4LStorageHostProbe::sync,NORMAL,System.out::println);
            });
            throw new AssertionError("Interrupted provision published");
        }catch(IOException expected){
            if(!expected.getMessage().contains(E4OR?"CONTROLLED_ALLOCATION":"SIGKILL"))throw expected;
            System.out.println(E4OR?"ALLOCATION_PROVISION_NO_HEAD":"INTERRUPTED_PROVISION_NO_CLOSE");
        }
        if(owner.run(NORMAL,store::currentForWrite)!=null)throw new IOException("Interrupted bootstrap became HEAD");
        Path abandoned;
        try(var list=Files.list(stageRoot)) {
            abandoned=list.filter(p->p.getFileName().toString().startsWith("provision-")).findFirst().orElseThrow();
        }
        String abandonedSha=hash(abandoned.resolve(VirtualSdGenerationStore.IMAGE_RELATIVE));
        long t=System.nanoTime();
        var first=owner.run(NORMAL,()->{
            owner.require(2*SIZE+4*MIB);
            return E4HProvisioning.initializeVerified(store,stageRoot,SEED,proof,rom,
                    (dir,bytes)->run(root,fixture,dir,"provision",0,"none","provision"),
                    n->owner.require(n+4*MIB),E4LStorageHostProbe::allocate,
                    E4LStorageHostProbe::sync,NORMAL,System.out::println);
        });
        if(!hash(abandoned.resolve(VirtualSdGenerationStore.IMAGE_RELATIVE)).equals(abandonedSha))
            throw new IOException("Interrupted provisioning evidence changed");
        System.out.println("PROVISION_SUCCESS fixture="+fixture+" ms="+ms(t)+" sha="+first.imageSha256);
        var history=new ArrayList<VirtualSdGenerationStore.Generation>();history.add(first);
        var head=first;
        String[] actions=fixture.equals("directory")?new String[]{"none","none"}:new String[]{"none","write","write","none","rewrite"};
        for(int i=0;i<actions.length;i++) {
            String action=actions[i];t=System.nanoTime();
            // Distinct Java store instance on each cold open; prior history retained.
            var cold=store(branch,identity,owner);
            var previous=head;
            var w=owner.run(NORMAL,()->{
                if(!cold.currentForWrite().id.equals(previous.id))throw new IOException("Cold HEAD differs");
                E4HProvisioning.verifyResidentRom(previous.imageFile,proof);
                return cold.openSession();
            });
            if(E4OR && i==0) {
                try {
                    run(root,fixture,w.saveDirectory,"fault-session",240,"none","allocation-existing");
                    throw new IOException("Fault session unexpectedly returned receipt");
                } catch(IOException rejected) {
                    if(!rejected.getMessage().contains("CONTROLLED_ALLOCATION"))throw rejected;
                }
                var failed=w;
                owner.run(NORMAL,()->{cold.abort(failed);return null;});
                if(!w.isTerminal()||!previous.imageSha256.equals(hash(previous.imageFile))||
                        !owner.run(NORMAL,cold::currentForWrite).id.equals(previous.id))
                    throw new IOException("Allocation failure changed existing authority");
                System.out.println("ALLOCATION_EXISTING_HEAD_UNCHANGED");
                w=owner.run(NORMAL,cold::openSession);
            }
            var opened=w;
            long open=ms(t);t=System.nanoTime();
            long[] receipt=run(root,fixture,w.saveDirectory,"sd",240,action,"session-"+i);
            long nativeMs=ms(t);t=System.nanoTime();
            var closed=E4LNativeStorage.verifyClosed(previous.imageFile,w.imageFile,proof,receipt);
            // Each proof failure is against a synthetic modification of receipt
            // or a separately copied image, never the active or immutable image.
            if(i==0) {
                long[] bad=receipt.clone();bad[7]++;
                expectDenied(()->E4LNativeStorage.verifyClosed(previous.imageFile,opened.imageFile,proof,bad),"internal-write");
                Path corrupt=Files.copy(w.imageFile,root.resolve("unexplained-change.img"));
                flip(corrupt,100000000);
                expectDenied(()->E4LNativeStorage.verifyClosed(previous.imageFile,corrupt,proof,receipt),"unexplained-sector");
                Path wrongRom=Files.copy(w.imageFile,root.resolve("wrong-resident-rom.img"));
                flip(wrongRom,280576);
                expectDenied(()->E4LNativeStorage.verifyClosed(previous.imageFile,wrongRom,proof,receipt),"resident-ROM");
                Path wrongBoot=Files.copy(w.imageFile,root.resolve("wrong-boot.img"));
                flip(wrongBoot,64);
                expectDenied(()->E4LNativeStorage.verifyClosed(previous.imageFile,wrongBoot,proof,receipt),"boot-sector");
                // Actual post-write identical classification is unit-proved
                // here with a synthetic receipt; never claimed as native evidence.
                long[] identical=receipt.clone();identical[7]=identical[11]=1;
                identical[16]=identical[17]=identical[18]=1;
                if(E4LNativeStorage.verifyClosed(previous.imageFile,w.imageFile,proof,identical).disposition
                        !=E4LNativeStorage.Disposition.UNCHANGED_AFTER_WRITES)
                    throw new IOException("Identical write classification failed");
            }
            var ready=w;
            var result=owner.run(NORMAL,()->E4LNativeStorage.publish(cold,ready,previous,proof,closed));
            if(result!=null) {
                if(result.outcome!=VirtualSdGenerationStore.Outcome.COMMITTED||!result.cleanupResolved||
                        result.generation==null||!result.generation.imageSha256.equals(closed.imageSha)||
                        !result.generation.parentGenerationId.equals(previous.id))
                    throw new IOException("Generation publication failed",result.failure);
                head=result.generation;history.add(head);
            }
            if((action.equals("none") && closed.disposition!=E4LNativeStorage.Disposition.UNCHANGED_NO_WRITES)||
                    (action.equals("write") && closed.disposition!=E4LNativeStorage.Disposition.CHANGED_BY_NATIVE_WRITES))
                throw new IOException("Unexpected real workload disposition "+action+" "+closed.disposition);
            if(!w.isTerminal()||!previous.imageSha256.equals(hash(previous.imageFile)))
                throw new IOException("Prior authority or working retirement failed");
            System.out.println("SESSION fixture="+fixture+" i="+i+" action="+action+" disposition="+closed.disposition+
                    " sectors="+receipt[7]+" guest="+receipt[11]+" changed="+closed.changedSectors+
                    " seq="+head.sequence+" openMs="+open+" nativeMs="+nativeMs+" finalMs="+ms(t)+
                    " sha="+head.imageSha256);
        }
        for(var g:history)if(!g.imageSha256.equals(hash(g.imageFile)))throw new IOException("History changed");
        long used=owner.run(NORMAL,owner::allocatedBytes);
        try {
            owner.run(NORMAL,()->owner.require(BUDGET));
            throw new AssertionError("Capacity guard accepted over-budget allocation");
        }catch(IOException denied){System.out.println("CAPACITY_DENIED "+denied.getMessage());}
        System.out.println("PASS_E4L_GENERALIZED_NATIVE_STORAGE "+fixture+" generations="+history.size()+" allocated="+used);
    }

    private static VirtualSdGenerationStore store(Path branch,CheckpointStore.Identity identity,StorageOwnership owner) {
        return new VirtualSdGenerationStore(branch,identity,"canonical",SIZE,E4LStorageHostProbe::sync,
                new VirtualSdFat16Validator(),point->{},StorageCapacity.host(),E4LStorageHostProbe::allocate,
                (s,t,w,a,n,x,c,v)->{
                    if(w&&(!a||blocks(t)<n))throw new IOException("Working image not fully allocated");
                    owner.require(4*MIB);
                },n->owner.require(n+4*MIB),owner);
    }

    private static long[] run(Path root,String fixture,Path save,String mode,int frames,String action,String label)
            throws IOException {
        Path result=Files.createDirectory(root.resolve(label)),system=Files.createDirectory(result.resolve("system"));
        ProcessBuilder pb=new ProcessBuilder("python3",(E4OR?"tests/roms/verify-p4-e4or-native.py":E4O?"tests/roms/verify-p4-e4o-native.py":fixture.equals("directory")||fixture.equals("nested")?"tests/roms/verify-p4-e4n-native.py":fixture.equals("paint")?"tests/roms/verify-p4-e4m-native.py":"tests/roms/verify-p4-e4l-native.py"),fixture,
                save.toString(),system.toString(),result.toString(),mode,Integer.toString(frames),action)
                .redirectErrorStream(true).redirectOutput(result.resolve("native.log").toFile());
        if(mode.startsWith("fault-"))pb.environment().put("LD_PRELOAD",SCOPE.resolve("alloc-fault.so").toString());
        Process process=pb.start();
        try {
            if(mode.startsWith("fault-")) {
                if(!process.waitFor(90,TimeUnit.SECONDS)||process.exitValue()!=42||
                        !new String(Files.readAllBytes(result.resolve("native.log")), java.nio.charset.StandardCharsets.UTF_8).contains("CONTROLLED_TRANSACTION_ALLOCATION_REJECTION")||
                        Files.exists(result.resolve("receipt.txt")))
                    throw new IOException("Actual allocation failure probe failed: "+result.resolve("native.log"));
                throw new IOException("CONTROLLED_ALLOCATION native rejection without receipt");
            }
            if(mode.equals("cut-provision")){
                long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(30);
                while(process.isAlive() && System.nanoTime()<deadline &&
                        !new String(Files.readAllBytes(result.resolve("native.log")), java.nio.charset.StandardCharsets.UTF_8).contains("PROVISION_CUT_AFTER_NATIVE_LOAD"))
                    Thread.sleep(25);
                if(!process.isAlive() || !new String(Files.readAllBytes(result.resolve("native.log")), java.nio.charset.StandardCharsets.UTF_8).contains("PROVISION_CUT_AFTER_NATIVE_LOAD"))
                    throw new IOException("Native provisioning interruption readiness missing");
                process.destroyForcibly();
                if(!process.waitFor(10,TimeUnit.SECONDS)||process.exitValue()==0)
                    throw new IOException("Native child termination failed");
                throw new IOException("SIGKILL after native load before close/publication");
            }
            if(!process.waitFor(90,TimeUnit.SECONDS)||process.exitValue()!=0)
                throw new IOException("Actual native execution failed: "+result.resolve("native.log"));
            String[] f=new String(Files.readAllBytes(result.resolve("receipt.txt")), java.nio.charset.StandardCharsets.UTF_8).trim().split(",");
            long[] fields=new long[f.length];for(int i=0;i<f.length;i++)fields[i]=Long.parseLong(f[i]);
            return fields;
        }catch(InterruptedException e){Thread.currentThread().interrupt();throw new IOException(e);}
        finally{if(process.isAlive())process.destroyForcibly();}
    }

    private interface Io {void run()throws IOException;}
    private static void expectDenied(Io action,String label)throws IOException{
        try{action.run();}catch(IOException expected){System.out.println("REJECTED "+label+" "+expected.getMessage());return;}
        throw new IOException("Unsafe proof accepted "+label);
    }
    private static Path owned(String name)throws IOException{
        Path p=Path.of(name).toAbsolutePath().normalize();
        if(!p.startsWith(SCOPE)||p.equals(SCOPE))throw new IOException("Outside E4L scope");
        for(Path q=p;q!=null;q=q.getParent())if(Files.isSymbolicLink(q))throw new IOException("Linked scope");
        return p;
    }
    private static long ms(long t){return (System.nanoTime()-t)/1000000;}
    private static String command(String...argv)throws IOException{
        Process p=new ProcessBuilder(argv).redirectErrorStream(true).start();
        try{
            if(!p.waitFor(20,TimeUnit.SECONDS)){p.destroyForcibly();throw new IOException("Command timed out");}
            String out=new String(p.getInputStream().readAllBytes());
            if(p.exitValue()!=0)throw new IOException(out);return out;
        }catch(InterruptedException e){p.destroyForcibly();Thread.currentThread().interrupt();throw new IOException(e);}
    }
    private static long blocks(Path p)throws IOException{return Long.parseLong(command("stat","-c","%b",p.toString()).trim())*512;}
    private static boolean allocate(Path p,long n)throws IOException {
        command("fallocate","-l",Long.toString(n),p.toString());
        if(blocks(p)<n)throw new IOException("Physical allocation failed");
        return true;
    }
    private static void sync(Path p)throws IOException{try(var c=FileChannel.open(p,StandardOpenOption.READ)){c.force(true);}}
    private static String hash(byte[] bytes)throws Exception{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));}
    private static String hash(Path p)throws Exception{
        var h=MessageDigest.getInstance("SHA-256");
        try(var in=Files.newInputStream(p)){byte[] b=new byte[65536];for(int n;(n=in.read(b))!=-1;)h.update(b,0,n);}
        return HexFormat.of().formatHex(h.digest());
    }
    private static void flip(Path p,long offset)throws IOException{
        try(var ch=FileChannel.open(p,StandardOpenOption.READ,StandardOpenOption.WRITE)){
            ByteBuffer b=ByteBuffer.allocate(1);if(ch.read(b,offset)!=1)throw new IOException("Short read");
            b.put(0,(byte)(b.get(0)^1));b.flip();ch.write(b,offset);ch.force(true);
        }
    }
}
