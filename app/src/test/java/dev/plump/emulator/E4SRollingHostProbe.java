package dev.plump.emulator;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import static dev.plump.emulator.E4PCheckpointHostProbe.*;

/** Actual guest and existing owner. Host-only retirement runs after publication,
 * using a fresh closed fixture namespace and the same permanent lease inode. */
public final class E4SRollingHostProbe {
    static final String BETA=E4QAutoCheckpointHostProbe.BETA;
    static final int LIMIT=6;
    static final String C="6fcbae83a708a9d0fe81e287de8001cb490422579e033df7df78024c9e27ae66";
    static class Rolling extends Host {
        long run;
        int limit=LIMIT+1;
        CheckpointStore.Record last;
        Rolling(Path root,boolean beta)throws IOException{
            super(root);variant=beta?"e4s-beta":"e4s-alpha";
            if(beta)identity=E4QAutoCheckpointHostProbe.ID2;
        }
        @Override public boolean startLoops(long token){run=token;return super.startLoops(token);}
        @Override public boolean coherentAutoEnabled(){return true;}
        @Override public boolean frameBoundaryAutomatic(){return true;}
        @Override public int coherentAutoLimit(){return limit;}
        @Override public EmulatorSessionOwner.FrameCapture captureAtFrameBoundary(long token)throws IOException{
            check(token==run,"wrong run");
            long frame=frames;
            var c=super.captureCheckpoint();
            advance(60,"none"); // actual execution before durable publication
            return new EmulatorSessionOwner.FrameCapture(token,frame,c);
        }
        @Override public void automaticCheckpointResult(String reason,CheckpointStore.Record r,String error,long ms) {
            last=r;
            if(r!=null)System.out.println("E4S_AUTO "+reason+" "+r.id+" gen="+r.nativeGeneration+" captured="+r.captureFrame+" now="+frames+" ms="+ms);
            else System.out.println("E4S_DEFER "+reason+" "+error);
        }
        @Override public void checkpointProfile(String stage,long us){System.out.println("STAGE "+stage+" us="+us);}
        List<CheckpointStore.Record> autos()throws IOException{
            return checkpoints.listMetadata(identity).stream().filter(r->r.coherent()&&r.kind==CheckpointStore.Kind.AUTO).toList();
        }
        String planner(String... args)throws IOException {
            ArrayList<String> cmd=new ArrayList<>(List.of("python3","scripts/p4-e4s-retention.py",files.toString()));
            cmd.addAll(List.of(args));
            Path log=evidence.resolve("planner-"+UUID.randomUUID()+".log");
            long begin=System.nanoTime();
            Process p=new ProcessBuilder(cmd).redirectErrorStream(true).redirectOutput(log.toFile()).start();
            try {
                check(p.waitFor(120,java.util.concurrent.TimeUnit.SECONDS),"Planner timeout");
                if(p.exitValue()!=0)throw new IOException(new String(Files.readAllBytes(log),java.nio.charset.StandardCharsets.UTF_8));
                String out=new String(Files.readAllBytes(log),java.nio.charset.StandardCharsets.UTF_8);
                System.out.println("PLANNER "+String.join(" ",args)+" ms="+((System.nanoTime()-begin)/1000000)+" output="+log);
                return out;
            }catch(InterruptedException e){Thread.currentThread().interrupt();throw new IOException(e);}
            finally{if(p.isAlive())p.destroyForcibly();}
        }
        CheckpointStore.Record capture(EmulatorSessionOwner o,EmulatorSessionOwner.HostToken t,boolean roll)throws IOException{
            if(roll && autos().size()>=LIMIT)planner("--admit-rom",identity.romSha256);
            last=null;
            check(o.periodicCoherentCheckpoint(t,run,"periodic"),"periodic refused");
            check(last!=null,"checkpoint not published");
            var replacement=last;
            if(roll && autos().size()>LIMIT){
                Path p=root.resolve("plan-"+UUID.randomUUID()+".json");
                planner("--count",Integer.toString(LIMIT),"--replacement",replacement.id,"--plan",p.toString());
                String out=planner("--execute","--plan",p.toString());
                check(out.contains("actual_reclaimed"),"retirement not confirmed");
                System.out.println("ROLL "+identity.romSha256+" "+out.trim());
                check(autos().size()==LIMIT,"count not bounded");
            }
            return replacement;
        }
    }
    static void verifyNative(Rolling h,String expected,long gen)throws IOException{
        var r=h.canonical.load(h.identity.romSha256);
        check(r.generation==gen&&sha(r.bytes).equals(expected),"native authority differs");
    }
    static void exact(EmulatorSessionOwner owner,EmulatorSessionOwner.HostToken t,CheckpointStore.Record r)throws IOException{
        var restore=owner.restoreCoherentCheckpoint(t,r.id,EmulatorSessionOwner.CoherentAction.EXACT_CANONICAL,CONTROL);
        check(restore.disposition==EmulatorSessionOwner.RestoreDisposition.RESTORED_PAUSED,"exact restore "+restore.error);
    }
    static void journey(Path root,boolean beta)throws IOException{
        var owner=new EmulatorSessionOwner();var h=new Rolling(root,beta);var t=h.attach(owner);
        resume(owner,t);h.advance(180,"write");
        var a=h.capture(owner,t,false);verifyNative(h,A,1);
        // Protect a real branch source, replay receipt and manual state.
        pause(owner,t);var manual=owner.createManualCheckpoint(t);
        check(manual.kind==CheckpointStore.Kind.MANUAL,"manual kind");
        resume(owner,t);h.advance(180,"write");
        var b=h.capture(owner,t,false);verifyNative(h,B,2);
        pause(owner,t);exact(owner,t,b);
        var stale=owner.restoreCoherentCheckpoint(t,a.id,EmulatorSessionOwner.CoherentAction.EXACT_CANONICAL,CONTROL);
        check(stale.disposition==EmulatorSessionOwner.RestoreDisposition.FAILED,"stale A accepted");
        var hist=owner.restoreCoherentCheckpoint(t,a.id,EmulatorSessionOwner.CoherentAction.HISTORICAL,CONTROL);
        check(hist.disposition==EmulatorSessionOwner.RestoreDisposition.RESTORED_PAUSED,"branch restore");
        resume(owner,t);h.advance(180,"write");h.advance(180,"write");pause(owner,t);
        check(sha(h.active.saves.load(h.identity.romSha256).bytes).equals(C),"branch C not durable");
        verifyNative(h,B,2);
        var back=owner.restoreCoherentCheckpoint(t,null,EmulatorSessionOwner.CoherentAction.RETURN_CANONICAL,CONTROL);
        check(back.disposition==EmulatorSessionOwner.RestoreDisposition.RESTORED_PAUSED,"canonical return");
        resume(owner,t);
        CheckpointStore.Record newest=null;
        for(int n=0;n<9;n++){
            h.advance(90,"none");newest=h.capture(owner,t,true);
        }
        check(h.autos().size()==LIMIT,"rolling cap");
        h.limit=LIMIT; // safe-event checkpoints retain accepted deferral policy
        pause(owner,t);
        exact(owner,t,newest);check(sha(h.child.snapshot()).equals(B),"latest native restore");
        exact(owner,t,b);check(sha(h.child.snapshot()).equals(B),"earlier replay restore");
        check(h.checkpoints.verify(manual.id,h.identity).kind==CheckpointStore.Kind.MANUAL,"manual removed");
        check(h.branches.openCoherent(hist.branchId,h.identity,h.checkpoints)!=null,"branch dependency lost");
        verifyNative(h,B,2);
        // No eligible at lower cap; existing owner must defer before capturing.
        h.limit=1;resume(owner,t);h.advance(90,"none");long count=h.autos().size();
        h.last=null;check(owner.periodicCoherentCheckpoint(t,h.run,"capacity"),"deferral unsafe");
        check(h.last==null&&h.autos().size()==count,"capacity modified history");
        pause(owner,t);check(owner.closeHost(t),"close failed");
        System.out.println("PASS_ROM "+h.identity.romSha256+" autos="+count+" manual="+manual.id+" branch="+hist.branchId+" replay="+b.id+" latest="+newest.id);
    }
    public static void main(String[] args)throws Exception{
        Path base=Path.of("app/build/p4-e4s").toAbsolutePath().normalize();
        Path root=base.resolve("journey-"+UUID.randomUUID());
        Files.createDirectory(root);Files.write(root.resolve("E4S_OWNED"),(root.getFileName()+"\n").getBytes(java.nio.charset.StandardCharsets.UTF_8),StandardOpenOption.CREATE_NEW);
        System.out.println("ROOT "+root);
        journey(root,false);journey(root,true);
        System.out.println("PASS_E4S_ROLLING_TWO_ROM");
    }
}
