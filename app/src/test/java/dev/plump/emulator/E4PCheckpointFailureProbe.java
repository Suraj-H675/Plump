package dev.plump.emulator;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.nio.charset.StandardCharsets;
import static dev.plump.emulator.E4PCheckpointHostProbe.*;

/** Fault and SIGKILL verification against fresh copies of real machine/native pairs. */
public final class E4PCheckpointFailureProbe {
    static Path source;
    static String a,b;
    static void copy(Path from,Path to)throws IOException{
        try(var paths=Files.walk(from)){
            for(Path p:(Iterable<Path>)paths::iterator){
                Path q=to.resolve(from.relativize(p));
                if(Files.isDirectory(p))Files.createDirectories(q);else Files.copy(p,q);
            }
        }
    }
    static void seed(Path root)throws IOException{
        Files.createDirectory(root);
        Path files=Files.createDirectory(root.resolve("files"));
        copy(source.resolve("files/nds-native-saves"),files.resolve("nds-native-saves"));
        copy(source.resolve("files/active-timelines"),files.resolve("active-timelines"));
        copy(source.resolve("files/checkpoints/slot-"+a),files.resolve("checkpoints/slot-"+a));
        copy(source.resolve("files/checkpoints/slot-"+b),files.resolve("checkpoints/slot-"+b));
    }
    static Map<String,String> digestTree(Path root)throws IOException{
        Map<String,String> map=new TreeMap<>();
        try(var paths=Files.walk(root)){
            for(Path p:(Iterable<Path>)paths::iterator)if(Files.isRegularFile(p))map.put(root.relativize(p).toString(),sha(Files.readAllBytes(p)));
        }return map;
    }
    static VirtualSdGenerationStore.TransactionControl cancel=new VirtualSdGenerationStore.TransactionControl(){
        public void checkCancellation(){}
        public boolean authorizePublication(String id){return false;}
        public void publicationResolved(String id,VirtualSdGenerationStore.Outcome result){}
    };
    static CheckpointStore.Record create(CheckpointStore store,CheckpointStore.Pair pair,GameSaveStore.Recovery nativeSave,
            VirtualSdGenerationStore.TransactionControl control)throws IOException {
        return store.createCoherent(ID,CheckpointStore.Capture.supported(1,pair.machineState,pair.nativeSave),
                7,UUID.randomUUID().toString(),180,nativeSave,control);
    }
    static void rewriteManifest(Path slot,String key,String value)throws IOException{
        Path path=slot.resolve("manifest.pcm");
        StringBuilder text=new StringBuilder();
        for(String line:Files.readAllLines(path)){
            if(line.startsWith("manifest_sha256="))continue;
            text.append(line.startsWith(key+"=")?key+"="+value:line).append('\n');
        }
        String body=text.toString();
        Files.write(path,(body+"manifest_sha256="+sha(body.getBytes(StandardCharsets.UTF_8))+"\n").getBytes(StandardCharsets.UTF_8));
    }
    static void cut(String label)throws IOException{
        System.out.println("CUT_READY "+label);System.out.flush();
        try{Thread.sleep(120000);}catch(InterruptedException e){throw new IOException(e);}
        throw new IOException("Controller did not kill worker");
    }
    static void worker(Path root,String mode)throws Exception{
        Host h=new Host(root);
        h.storage.run(CONTROL,()->{
            var pair=h.checkpoints.readPair(b,ID);
            var durable=h.timelines.verifiedCanonical(ID,h.canonical);
            if(mode.startsWith("checkpoint")){
                CheckpointStore s=new CheckpointStore(h.files.resolve("checkpoints"),E4PCheckpointHostProbe::sync,
                        p->p.toFile().getUsableSpace(),p->{if(p.name().equals(mode.substring(11)))cut(mode);});
                create(s,pair,durable,CONTROL);
            }else if(mode.startsWith("branch")){
                HistoricalBranchStore s=new HistoricalBranchStore(h.files.resolve("historical-branches"),
                        E4PCheckpointHostProbe::sync,p->p.toFile().getUsableSpace(),d->sync(d.toPath()),
                        p->{if(p.name().equals(mode.substring(7)))cut(mode);});
                s.create(h.checkpoints,a,ID);
            }else{
                var branch=h.branches.create(h.checkpoints,a,ID);
                ActiveTimelineStore t=new ActiveTimelineStore(h.files.resolve("active-timelines"),
                        E4PCheckpointHostProbe::sync,p->{if(p.name().equals(mode.substring(9)))cut(mode);});
                t.commit(t.prepareBranch(ID,h.branches,branch));
            }
            return null;
        });
        throw new IOException("Requested cut not reached");
    }
    static long count(Path dir,String prefix)throws IOException{
        if(!Files.exists(dir))return 0;
        try(var s=Files.list(dir)){return s.filter(p->p.getFileName().toString().startsWith(prefix)).count();}
    }
    public static void main(String[] args)throws Exception{
        source=owned(args[0]);a=args[1];b=args[2];
        Path root=owned(args[3]);
        if(args.length==5){worker(root,args[4]);return;}
        Files.createDirectory(root);
        Path normal=root.resolve("validation");seed(normal);
        Host h=new Host(normal);
        Path slot=h.files.resolve("checkpoints/slot-"+a);
        var pa=h.checkpoints.readPair(a,ID);var pb=h.checkpoints.readPair(b,ID);
        var durable=h.timelines.verifiedCanonical(ID,h.canonical);
        var before=digestTree(h.files.resolve("nds-native-saves"));
        h.storage.run(CONTROL,()->{
            check(!h.timelines.exactCanonicalEligible(ID,h.canonical,pa),"Old native generation accepted");
            check(h.timelines.exactCanonicalEligible(ID,h.canonical,pb),"Matching pair denied");
            var wrongGeneration=create(h.checkpoints,pb,new GameSaveStore.Recovery(pb.nativeSave,null,1,GameSaveStore.Status.AVAILABLE),CONTROL);
            check(!h.timelines.exactCanonicalEligible(ID,h.canonical,h.checkpoints.readPair(wrongGeneration.id,ID)),"Same digest wrong generation accepted");
            System.out.println("DENIED same digest wrong generation");
            for(var wrong:List.of(
                    new CheckpointStore.Identity("ds","0".repeat(64),"melonds-libretro-ds",DsCheckpointPair.REVISION,DsCheckpointPair.FRONTEND,DsCheckpointPair.HOST_CORE,"x86_64",1),
                    new CheckpointStore.Identity("ds",ROM,"melonds-libretro-ds",DsCheckpointPair.REVISION,DsCheckpointPair.FRONTEND,"0".repeat(64),"x86_64",1),
                    new CheckpointStore.Identity("ds",ROM,"melonds-libretro-ds",DsCheckpointPair.REVISION,DsCheckpointPair.FRONTEND,DsCheckpointPair.HOST_CORE,"arm64-v8a",1)))
                expectDenied(()->h.checkpoints.readPair(a,wrong),"wrong ROM/core/ABI");
            CheckpointStore low=new CheckpointStore(h.files.resolve("checkpoints"),E4PCheckpointHostProbe::sync,p->0,p->{});
            expectDenied(()->create(low,pb,durable,CONTROL),"checkpoint capacity");
            expectDenied(()->h.storage.require(Long.MAX_VALUE/2),"coordinated capacity");
            expectDenied(()->create(h.checkpoints,pb,durable,cancel),"checkpoint cancellation");
            expectDenied(()->h.branches.createPair(pa,ID,cancel),"branch cancellation");
            expectDenied(()->h.checkpoints.createCoherent(ID,CheckpointStore.Capture.supported(1,pa.machineState,pb.nativeSave),
                    7,UUID.randomUUID().toString(),180,durable,CONTROL),"valid files invalid pair");
            byte[] machine=Files.readAllBytes(slot.resolve("machine.bin"));
            Files.write(slot.resolve("machine.bin"),Arrays.copyOf(machine,machine.length-1));
            expectDenied(()->h.checkpoints.readPair(a,ID),"truncated machine");
            machine[500]^=1;Files.write(slot.resolve("machine.bin"),machine);
            expectDenied(()->h.checkpoints.readPair(a,ID),"corrupt machine");
            machine[500]^=1;Files.write(slot.resolve("machine.bin"),machine);
            Files.write(slot.resolve("native.bin"),pb.nativeSave);
            rewriteManifest(slot,"native_sha256",sha(pb.nativeSave));
            expectDenied(()->h.checkpoints.readPair(a,ID),"rehashed mismatched pair");
            check(before.equals(digestTree(h.files.resolve("nds-native-saves"))),"Canonical bytes altered by failure");
            check(h.checkpoints.readPair(b,ID).record.machineSha256.equals(pb.record.machineSha256),"Prior B checkpoint altered");
            return null;
        });
        for(String mode:List.of("checkpoint-BEFORE_RENAME","checkpoint-AFTER_RENAME","branch-BEFORE_PUBLISH","branch-AFTER_PUBLISH","timeline-AFTER_PREPARE","timeline-AFTER_COMMIT")){
            Path scenario=root.resolve(mode);seed(scenario);
            Path log=scenario.resolve("child.log");
            Process child=new ProcessBuilder("java","-Xmx512m","-cp",System.getProperty("java.class.path"),
                    E4PCheckpointFailureProbe.class.getName(),source.toString(),a,b,scenario.toString(),mode)
                    .redirectErrorStream(true).redirectOutput(log.toFile()).start();
            boolean ready=false;
            try{
                long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(30);
                while(child.isAlive()&&System.nanoTime()<end){
                    if(Files.exists(log)&&new String(Files.readAllBytes(log),StandardCharsets.UTF_8).contains("CUT_READY "+mode)){ready=true;break;}
                    Thread.sleep(30);
                }
                check(ready,"Child cut not reached: "+mode);
            }finally{child.destroyForcibly();child.waitFor(10,TimeUnit.SECONDS);}
            check(child.exitValue()==137,"Expected SIGKILL exit 137");
            Host cold=new Host(scenario);
            cold.storage.run(CONTROL,()->{
                check(before.equals(digestTree(cold.files.resolve("nds-native-saves"))),"Canonical PLSV changed after death");
                check(cold.checkpoints.readPair(a,ID).record.nativeSha256.equals(A),"Prior A lost");
                check(cold.checkpoints.readPair(b,ID).record.nativeSha256.equals(B),"Prior B lost");
                var r=cold.timelines.resolveCold(true,ID,cold.canonical,cold.branches,cold.checkpoints,cold.receipts);
                if(mode.equals("timeline-AFTER_PREPARE")){
                    check(!r.mayLoad(),"Prepared pointer auto-loaded");
                    cold.timelines.recoverCanonical(ID,cold.canonical);
                    check(cold.timelines.verifiedCanonical(ID,cold.canonical).generation==2,"Explicit recovery failed");
                }else if(mode.equals("timeline-AFTER_COMMIT")){
                    check(r.mayLoad()&&r.branch!=null&&sha(r.nativeSave).equals(A),"Committed branch missing");
                }else{
                    check(r.mayLoad()&&r.branch==null&&sha(r.nativeSave).equals(B),"Canonical selection changed during creation");
                }
                if(mode.equals("checkpoint-BEFORE_RENAME"))check(count(cold.files.resolve("checkpoints"),".pending-")==1,"Pending checkpoint not retained");
                if(mode.equals("checkpoint-AFTER_RENAME"))check(count(cold.files.resolve("checkpoints"),"slot-")==3,"Published checkpoint missing");
                if(mode.equals("branch-BEFORE_PUBLISH"))check(count(cold.files.resolve("historical-branches"),".pending-")==1,"Pending branch missing");
                if(mode.equals("branch-AFTER_PUBLISH"))check(count(cold.files.resolve("historical-branches"),"branch-")==1,"Published branch missing");
                System.out.println("SIGKILL_PASS "+mode+" exit=137 classification="+r.classification);
                return null;
            });
        }
        System.out.println("PASS_E4P_FAILURE_MATRIX");
    }
}
