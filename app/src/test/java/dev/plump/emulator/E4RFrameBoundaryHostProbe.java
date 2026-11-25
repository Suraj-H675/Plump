package dev.plump.emulator;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import static dev.plump.emulator.E4PCheckpointHostProbe.*;

/** Exercises the optimized owner using the actual frozen host core. Guest
 * execution explicitly advances after capture and before durable publication. */
public final class E4RFrameBoundaryHostProbe {
    static final String AUDIO="e20554ef3117ea774d0f572148837637716d1c4af49b0f4b3c8ca17007c20a67";
    static final String C="6fcbae83a708a9d0fe81e287de8001cb490422579e033df7df78024c9e27ae66";
    static final CheckpointStore.Identity AUDIO_ID=new CheckpointStore.Identity("ds",AUDIO,"melonds-libretro-ds",
            DsCheckpointPair.REVISION,DsCheckpointPair.FRONTEND,DsCheckpointPair.HOST_CORE,"x86_64",1);
    static final class BoundaryHost extends Host {
        long run,captures;
        int limit=4,starts,stops;
        boolean advanceWrite,failCapture;
        final List<CheckpointStore.Record> records=new ArrayList<>();
        final List<String> failures=new ArrayList<>();
        BoundaryHost(Path root,boolean audio)throws IOException{
            super(root);variant=audio?"e4r-audio":"e4r-alpha";identity=audio?AUDIO_ID:ID;
        }
        @Override public boolean startLoops(long token){run=token;starts++;return super.startLoops(token);}
        @Override public boolean stopAndSave(){stops++;return super.stopAndSave();}
        @Override public boolean coherentAutoEnabled(){return true;}
        @Override public boolean frameBoundaryAutomatic(){return true;}
        @Override public int coherentAutoLimit(){return limit;}
        @Override public EmulatorSessionOwner.FrameCapture captureAtFrameBoundary(long token)throws IOException{
            check(token==run,"Stale frame request");
            captures++;
            long frame=frames;
            var data=failCapture?CheckpointStore.Capture.unsupported(1,"Injected capture failure"):super.captureCheckpoint();
            failCapture=false;
            advance(180,advanceWrite?"write":"none");
            advanceWrite=false;
            return new EmulatorSessionOwner.FrameCapture(run,frame,data);
        }
        @Override public void automaticCheckpointResult(String reason,CheckpointStore.Record r,String error,long ms){
            if(r==null){failures.add(error);System.out.println("AUTO_DEFERRED "+reason+" "+error);return;}
            records.add(r);
            System.out.println("AUTO_COMMITTED "+reason+" id="+r.id+" captured="+r.captureFrame+
                    " current="+frames+" gen="+r.nativeGeneration+" native="+r.nativeSha256+" ms="+ms);
        }
        @Override public void checkpointProfile(String stage,long us){System.out.println("STAGE "+stage+" us="+us);}
    }
    static void nativeIs(BoundaryHost h,CheckpointStore.Identity id,String expected,long gen)throws IOException{
        var r=h.canonical.load(id.romSha256);
        check(r.generation==gen&&sha(r.bytes).equals(expected),"Wrong native authority "+id.romSha256);
    }
    public static void main(String[] args)throws Exception{
        Path root=Path.of(args[0]).toAbsolutePath().normalize();
        check(root.startsWith(Path.of("app/build/p4-e4r").toAbsolutePath())&&!Files.exists(root),"Fresh owned root required");
        Files.createDirectory(root);
        var owner=new EmulatorSessionOwner();
        var h=new BoundaryHost(root,true);
        var t=h.attach(owner);
        resume(owner,t);h.advance(180,"write");
        h.advanceWrite=true;
        long run=h.run;
        check(owner.periodicCoherentCheckpoint(t,run,"periodic"),"First frame boundary refused");
        var a=h.records.get(0);
        check(a.captureFrame==180&&h.frames==360&&h.starts==1&&h.stops==0&&h.run==run,"Guest loops restarted");
        nativeIs(h,AUDIO_ID,A,1);
        check(sha(h.child.snapshot()).equals(B),"Later guest bytes not independent");
        check(owner.periodicCoherentCheckpoint(t,run,"periodic"),"Second capture refused");
        var b=h.records.get(1);
        check(b.captureFrame==360&&b.nativeGeneration==2&&b.nativeSha256.equals(B),"Later native capture incorrect");
        nativeIs(h,AUDIO_ID,B,2);
        h.failCapture=true;
        check(owner.periodicCoherentCheckpoint(t,run,"fault")&&h.records.size()==2,"Failed capture changed history");
        check(h.starts==1&&h.stops==0&&owner.isCurrentRun(t,run),"Capture fault stopped live run");
        h.limit=2;long captures=h.captures;
        check(owner.periodicCoherentCheckpoint(t,run,"capacity")&&h.captures==captures,"Full history caused capture");
        check(owner.pause(t,"pause"),"Pause failed");
        check(!owner.periodicCoherentCheckpoint(t,run,"stale"),"Paused run admitted");
        var exact=owner.restoreCoherentCheckpoint(t,b.id,EmulatorSessionOwner.CoherentAction.EXACT_CANONICAL,CONTROL);
        check(exact.disposition==EmulatorSessionOwner.RestoreDisposition.RESTORED_PAUSED,"Exact B restore failed");
        var stale=owner.restoreCoherentCheckpoint(t,a.id,EmulatorSessionOwner.CoherentAction.EXACT_CANONICAL,CONTROL);
        check(stale.disposition==EmulatorSessionOwner.RestoreDisposition.FAILED,"Stale A restored to canonical");
        var hist=owner.restoreCoherentCheckpoint(t,a.id,EmulatorSessionOwner.CoherentAction.HISTORICAL,CONTROL);
        check(hist.disposition==EmulatorSessionOwner.RestoreDisposition.RESTORED_PAUSED,"History replay failed");
        resume(owner,t);h.advance(180,"write");h.advance(180,"write");
        check(!owner.periodicCoherentCheckpoint(t,h.run,"historical"),"Historical auto admitted");
        check(owner.pause(t,"exit"),"Historical pause failed");
        check(sha(h.active.saves.load(AUDIO).bytes).equals(C),"Branch C missing");
        nativeIs(h,AUDIO_ID,B,2);
        var back=owner.restoreCoherentCheckpoint(t,null,EmulatorSessionOwner.CoherentAction.RETURN_CANONICAL,CONTROL);
        check(back.disposition==EmulatorSessionOwner.RestoreDisposition.RESTORED_PAUSED,"Return canonical failed");
        check(owner.closeHost(t),"Close audio failed");
        var alpha=new BoundaryHost(root,false);
        var t2=alpha.attach(owner);
        resume(owner,t2);alpha.advance(180,"write");
        check(owner.periodicCoherentCheckpoint(t2,alpha.run,"periodic"),"Independent alpha capture failed");
        nativeIs(alpha,ID,A,1);nativeIs(alpha,AUDIO_ID,B,2);
        check(owner.closeHost(t2),"Close alpha failed");
        System.out.println("PASS_E4R_FROZEN_FRAME_BOUNDARY_TWO_ROM");
    }
}
