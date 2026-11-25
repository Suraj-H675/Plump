package dev.plump.emulator;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.function.BooleanSupplier;
import static dev.plump.emulator.E4PCheckpointHostProbe.*;

/** Actual guest execution, automatic owner transactions, split publication,
 * independent two-ROM history and capacity. Never opens owner ROMs. */
public final class E4QAutoCheckpointHostProbe {
    static final String BETA="208b0e263da0c6820175b871c39bdcb2e331390cf5725a821218b8f0d03d1a02";
    static final CheckpointStore.Identity ID2=new CheckpointStore.Identity("ds",BETA,"melonds-libretro-ds",
            DsCheckpointPair.REVISION,DsCheckpointPair.FRONTEND,DsCheckpointPair.HOST_CORE,"x86_64",1);
    static final class AutoHost extends Host {
        long run,captures;
        int limit=4;
        boolean advancedWhilePublishing,dirty;
        final List<CheckpointStore.Record> records=new ArrayList<>();
        final List<String> refusals=new ArrayList<>();
        AutoHost(Path root)throws IOException {super(root);variant="alpha";}
        @Override public boolean startLoops(long token){run=token;return super.startLoops(token);}
        @Override public boolean coherentAutoEnabled(){return true;}
        @Override public int coherentAutoLimit(){return limit;}
        @Override public boolean checkpointNativeProgressChanged(){return dirty;}
        @Override public CheckpointStore.Capture captureCheckpoint(){captures++;return super.captureCheckpoint();}
        @Override public boolean resumeAutomatic(BooleanSupplier resume){
            boolean ok=resume.getAsBoolean();
            if(ok)try {
                long before=frames;
                advance(180,"none");
                advancedWhilePublishing=frames>before;
            }catch(IOException e){throw new IllegalStateException(e);}
            return ok;
        }
        @Override public void automaticCheckpointResult(String reason,CheckpointStore.Record record,String error,long ms){
            if(record==null){refusals.add(error);System.out.println("AUTO_DEFERRED "+reason+" "+error);return;}
            records.add(record);dirty=false;
            System.out.println("AUTO_COMMITTED "+reason+" id="+record.id+" frame="+record.captureFrame+
                    " currentFrame="+frames+" gen="+record.nativeGeneration+" native="+record.nativeSha256+
                    " state="+record.machineSha256+" ms="+ms);
        }
    }
    static void nativeIs(AutoHost h,CheckpointStore.Identity id,String sha,long gen)throws IOException{
        var r=h.canonical.load(id.romSha256);
        check(r.generation==gen&&sha(r.bytes).equals(sha),"Wrong canonical native authority "+id.romSha256);
    }
    public static void main(String[] args)throws Exception {
        Path root=Path.of(args[0]).toAbsolutePath().normalize();
        check(root.startsWith(Path.of("app/build/p4-e4q").toAbsolutePath())&&!Files.exists(root),"Fresh E4Q root required");
        Files.createDirectory(root);
        AutoHost h=new AutoHost(root);
        EmulatorSessionOwner owner=new EmulatorSessionOwner();
        var token=h.attach(owner);
        resume(owner,token);h.advance(180,"write");
        long stale=h.run;
        check(owner.periodicCoherentCheckpoint(token,h.run,"periodic"),"Periodic operation failed");
        check(h.records.size()==1&&h.advancedWhilePublishing&&h.frames==360,"Guest did not advance before publication");
        var a=h.records.get(0);
        check(a.captureFrame==180&&a.kind==CheckpointStore.Kind.AUTO&&a.nativeGeneration==1&&a.nativeSha256.equals(A),"Capture boundary not immutable");
        check(!owner.periodicCoherentCheckpoint(token,stale,"stale"),"Stale callback admitted");
        h.advance(180,"none");
        check(owner.periodicCoherentCheckpoint(token,h.run,"periodic"),"Second periodic failed");
        var later=h.records.get(1);
        check(later.captureFrame==540&&later.nativeGeneration==1&&!later.machineSha256.equals(a.machineSha256),"Later checkpoint did not advance");
        check(owner.pause(token,"background"),"Background pause failed");
        int n=h.records.size();long captures=h.captures;
        check(owner.pause(token,"pause")&&h.records.size()==n&&h.captures==captures,"Duplicate paused capture");
        // Exact resume is eligible while native generation matches. A replay
        // receipt describes actual success, but is not a load authority.
        var exact=owner.restoreCoherentCheckpoint(token,later.id,EmulatorSessionOwner.CoherentAction.EXACT_CANONICAL,CONTROL);
        check(exact.disposition==EmulatorSessionOwner.RestoreDisposition.RESTORED_PAUSED,"Exact auto replay failed: "+exact.error);
        check(h.checkpoints.replayVerified(later),"Actual replay receipt absent");
        resume(owner,token);h.advance(180,"write");check(owner.pause(token,"switch"),"Save B pause failed");
        nativeIs(h,ID,B,2);
        var staleResult=owner.restoreCoherentCheckpoint(token,a.id,EmulatorSessionOwner.CoherentAction.EXACT_CANONICAL,CONTROL);
        check(staleResult.disposition==EmulatorSessionOwner.RestoreDisposition.FAILED,"Stale checkpoint loaded");
        // History full: periodic preflight must not stop the guest or capture.
        resume(owner,token);h.advance(180,"none");captures=h.captures;long run=h.run;
        check(owner.periodicCoherentCheckpoint(token,run,"periodic"),"Capacity deferral not safe");
        check(h.captures==captures&&h.run==run&&owner.isCurrentRun(token,run),"Full history interrupted guest");
        check(h.refusals.stream().anyMatch(e->e.contains("history limit")),"Missing capacity evidence");
        check(owner.pause(token,"exit"),"Exit pause failed");
        nativeIs(h,ID,B,2);
        check(owner.closeHost(token),"Close alpha failed");
        // Reattach a new owned core with same storage and distinct licensed ROM.
        AutoHost beta=new AutoHost(root);beta.identity=ID2;beta.variant="beta";
        var t2=beta.attach(owner);
        resume(owner,t2);beta.advance(180,"write");beta.advance(180,"write");
        check(owner.periodicCoherentCheckpoint(t2,beta.run,"periodic"),"Beta auto capture failed");
        nativeIs(beta,ID2,B,1);nativeIs(beta,ID,B,2);
        var betaAuto=beta.records.get(0);
        check(betaAuto.identity.sameAs(ID2)&&betaAuto.nativeGeneration==1,"Beta checkpoint identity wrong");
        try {beta.checkpoints.readPair(a.id,ID2);throw new IOException("Cross-ROM checkpoint accepted");}
        catch(IOException e){check(!e.getMessage().equals("Cross-ROM checkpoint accepted"),e.getMessage());}
        check(owner.closeHost(t2),"Close beta failed");
        // Restore Alpha exact B under a fresh attach and verify its native progress.
        AutoHost cold=new AutoHost(root);
        var t3=cold.attach(owner);
        nativeIs(cold,ID,B,2);
        var alphaB=cold.checkpoints.listValid(ID).stream().filter(r->r.nativeGeneration==2).findFirst().orElseThrow();
        var returned=owner.restoreCoherentCheckpoint(t3,alphaB.id,EmulatorSessionOwner.CoherentAction.EXACT_CANONICAL,CONTROL);
        check(returned.disposition==EmulatorSessionOwner.RestoreDisposition.RESTORED_PAUSED,"Alpha recovery failed");
        // Historical automatic checkpointing disabled, branch writes remain independent.
        var hist=owner.restoreCoherentCheckpoint(t3,a.id,EmulatorSessionOwner.CoherentAction.HISTORICAL,CONTROL);
        check(hist.disposition==EmulatorSessionOwner.RestoreDisposition.RESTORED_PAUSED,"Historical restore failed");
        resume(owner,t3);cold.advance(180,"write");check(owner.pause(t3,"background"),"Historical pause failed");
        check(cold.records.isEmpty(),"Historical session published canonical automatic state");
        nativeIs(cold,ID,B,2);nativeIs(cold,ID2,B,1);
        check(owner.closeHost(t3),"Historical close failed");
        System.out.println("PASS_E4Q_REAL_AUTO_TWO_GAME_OWNER");
    }
}
