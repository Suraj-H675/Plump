package dev.plump.emulator;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/** Real frozen core through the actual session owner, checkpoint and timeline stores.
 * The subprocess only executes guest instructions and returns machine/native bytes.
 */
public final class E4PCheckpointHostProbe {
    static final String ROM="fb4a27fc4f26179ae6e6dcef28d028798f66c8d46ea6fe7684aca7e0759449f6";
    static final CheckpointStore.Identity ID=new CheckpointStore.Identity("ds",ROM,"melonds-libretro-ds",
            DsCheckpointPair.REVISION,DsCheckpointPair.FRONTEND,DsCheckpointPair.HOST_CORE,"x86_64",1);
    static final VirtualSdGenerationStore.TransactionControl CONTROL=VirtualSdGenerationStore.NO_CANCELLATION;
    static final long MIB=1024L*1024;
    static final String A="b4d4674129a630ac45507b62713dfdcbe70e70d42de945e32e18dfecb1f127bf",
            B="6fd2bc968e9507b0d854ca0980f83c9b603a6a1455d69607ad9e289ee645e07b";
    static void check(boolean yes,String detail) throws IOException {if(!yes)throw new IOException(detail);}
    static void sync(Path p)throws IOException{try(FileChannel c=FileChannel.open(p,StandardOpenOption.READ)){c.force(true);}}
    static String sha(byte[] b){return ActiveTimelineStore.sha256(b);}
    static Path owned(String p)throws IOException {
        Path root=Path.of("app/build/p4-e4p").toAbsolutePath().normalize();
        Path q=Path.of(p).toAbsolutePath().normalize();
        check(q.startsWith(root)&&!q.equals(root),"Outside owned E4P scope");
        for(Path n=q;n!=null;n=n.getParent())check(!Files.isSymbolicLink(n),"Linked evidence path");
        return q;
    }
    static long allocated(Path p)throws IOException {
        Process proc=new ProcessBuilder("stat","-c","%b",p.toString()).start();
        try {
            check(proc.waitFor(5,TimeUnit.SECONDS)&&proc.exitValue()==0,"Allocation probe refused");
            return Long.parseLong(new String(proc.getInputStream().readAllBytes()).trim())*512;
        }catch(InterruptedException e){Thread.currentThread().interrupt();throw new IOException(e);}
    }
    static final class Child implements AutoCloseable {
        final Process process;
        final BufferedReader reader;
        final BufferedWriter writer,log;
        final Path result;
        int next;
        Child(Path evidence,Path coreData,Path system)throws IOException {
            this(evidence,coreData,system,null);
        }
        Child(Path evidence,Path coreData,Path system,String variant)throws IOException {
            Files.createDirectories(coreData);Files.createDirectories(system);
            result=Files.createDirectory(evidence.resolve("core-"+UUID.randomUUID()));
            var command=new java.util.ArrayList<>(java.util.List.of("python3","-u","tests/roms/verify-p4-e4p-native.py",
                    coreData.toString(),system.toString(),result.toString()));
            if(variant!=null)command.add(variant);
            process=new ProcessBuilder(command).redirectErrorStream(true).start();
            reader=new BufferedReader(new InputStreamReader(process.getInputStream()));
            writer=new BufferedWriter(new OutputStreamWriter(process.getOutputStream()));
            log=Files.newBufferedWriter(result.resolve("native.log"));
            try{check(response().equals("READY"),"Frozen native worker failed to initialize");}
            catch(IOException e){process.destroyForcibly();log.close();throw e;}
        }
        String response()throws IOException {
            long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(60);
            while(System.nanoTime()<deadline) {
                if(reader.ready()||!process.isAlive()) {
                    String line=reader.readLine();if(line==null)break;
                    log.write(line);log.newLine();log.flush();
                    if(line.startsWith("E4P_RESPONSE "))return line.substring(13);
                } else try{Thread.sleep(10);}catch(InterruptedException e){Thread.currentThread().interrupt();throw new IOException(e);}
            }
            throw new IOException("Native worker response missing");
        }
        String command(String cmd)throws IOException {
            writer.write(cmd);writer.newLine();writer.flush();
            String out=response();
            System.out.println(out);
            return out;
        }
        byte[] snapshot()throws IOException {
            Path path=result.resolve("snapshot-"+(++next)+".bin");
            check(command("SNAPSHOT "+path).startsWith("OK SNAPSHOT "),"Native snapshot failed");
            return Files.readAllBytes(path);
        }
        CheckpointStore.Capture capture()throws IOException {
            Path m=result.resolve("machine-"+(++next)+".bin"),n=result.resolve("native-"+next+".bin");
            check(command("CAPTURE "+m+" "+n).startsWith("OK CAPTURE "),"Native serialize failed");
            return CheckpointStore.Capture.supported(1,Files.readAllBytes(m),Files.readAllBytes(n));
        }
        boolean restore(byte[] n,byte[] m)throws IOException {
            Path nativePath=result.resolve("restore-native-"+(++next)+".bin");Files.write(nativePath,n,StandardOpenOption.CREATE_NEW);
            if(m==null)return command("NATIVE "+nativePath).startsWith("OK NATIVE ");
            Path machinePath=result.resolve("restore-machine-"+next+".bin");Files.write(machinePath,m,StandardOpenOption.CREATE_NEW);
            return command("PAIR "+machinePath+" "+nativePath).startsWith("OK PAIR ");
        }
        void run(int count,String action)throws IOException {
            check(command("RUN "+count+" "+action).startsWith("OK RUN "),"Real guest frames failed");
        }
        @Override public void close()throws IOException {
            try {
                if(process.isAlive()) {
                    check(command("QUIT").equals("OK QUIT"),"Native worker quit failed");
                    try{check(process.waitFor(15,TimeUnit.SECONDS)&&process.exitValue()==0,"Native worker failed at retirement");}
                    catch(InterruptedException e){Thread.currentThread().interrupt();throw new IOException(e);}
                } else check(process.exitValue()==0,"Native worker terminated uncontrollably");
                for(String line;(line=reader.readLine())!=null;){log.write(line);log.newLine();}
            }finally{if(process.isAlive())process.destroyForcibly();writer.close();reader.close();log.close();}
        }
    }

    static class Host implements EmulatorSessionOwner.Host {
        final Path root,files,evidence;
        CheckpointStore.Identity identity=ID;
        String variant;
        final StorageOwnership storage;
        final GameSaveStore canonical;
        final SessionReceiptStore receipts;
        final CheckpointStore checkpoints;
        final HistoricalBranchStore branches;
        final ActiveTimelineStore timelines;
        Child child;
        HistoricalBranchStore.Branch active;
        long frames;
        boolean refuseCapture;
        Host(Path root)throws IOException {
            this.root=root;files=Files.createDirectories(root.resolve("files"));evidence=Files.createDirectories(root.resolve("evidence"));
            storage=new StorageOwnership(files,640*MIB,2816*MIB,p->p.toFile().getUsableSpace(),
                    p->p.toFile().getUsableSpace(),E4PCheckpointHostProbe::allocated);
            receipts=new SessionReceiptStore(files.resolve("session-receipts"),SessionReceiptStore.NO_FAULTS,storage);
            canonical=new GameSaveStore(files.resolve("nds-native-saves").toFile(),d->sync(d.toPath()));
            checkpoints=new CheckpointStore(files.resolve("checkpoints"),E4PCheckpointHostProbe::sync,
                    p->p.toFile().getUsableSpace(),x->{});
            branches=new HistoricalBranchStore(files.resolve("historical-branches"),E4PCheckpointHostProbe::sync,
                    p->p.toFile().getUsableSpace(),d->sync(d.toPath()),x->{});
            timelines=new ActiveTimelineStore(files.resolve("active-timelines"),E4PCheckpointHostProbe::sync);
        }
        @Override public boolean initializeCore(){return true;}
        @Override public boolean startLoops(long token){return child!=null;}
        void advance(int n,String action)throws IOException{child.run(n,action);frames+=n;}
        @Override public boolean stopAndSave() {
            if(child==null)return false;
            if(frames==0)return true;
            try{return storage.run(CONTROL,()->{
                GameSaveStore target=active==null?canonical:active.saves;
                String branch=active==null?null:active.id;
                timelines.assertWritable(identity,branch,target);
                byte[] bytes=child.snapshot();
                if(timelines.matchesVerifiedNative(identity,branch,target,bytes))return true;
                storage.require(8*MIB);
                target.write(identity.romSha256,bytes);
                ActiveTimelineStore.SelectionResult r=timelines.recordDurableSave(identity,branch,target,bytes);
                check(r.committed&&r.nativeSha256.equals(sha(bytes)),"Save pointer not committed");
                System.out.println("NATIVE_COMMITTED branch="+(branch==null?"canonical":branch)+" gen="+r.nativeGeneration+" sha="+r.nativeSha256);
                return true;
            });}catch(IOException e){System.out.println("STOP_FAILED "+e);return false;}
        }
        @Override public void unloadGame(){discardCoherentCore();}
        @Override public void shutdownCore(){discardCoherentCore();}
        @Override public boolean coherentCheckpointHost(){return true;}
        @Override public boolean coherentCheckpointAvailable(){return child!=null;}
        @Override public StorageOwnership checkpointOwnership(){return storage;}
        @Override public CheckpointStore checkpointStore(){return checkpoints;}
        @Override public CheckpointStore.Identity checkpointIdentity(){return identity;}
        @Override public HistoricalBranchStore historicalBranchStore(){return branches;}
        @Override public ActiveTimelineStore activeTimelineStore(){return timelines;}
        @Override public GameSaveStore canonicalGameSaveStore(){return canonical;}
        @Override public long checkpointFrame(){return frames;}
        @Override public CheckpointStore.Capture captureCheckpoint(){
            if(refuseCapture)return CheckpointStore.Capture.unsupported(1,"Injected serialization failure");
            try{return child.capture();}catch(IOException e){return CheckpointStore.Capture.unsupported(1,e.getMessage());}
        }
        @Override public void discardCoherentCore(){
            if(child!=null)try{child.close();}catch(IOException e){throw new IllegalStateException(e);}
            finally{child=null;frames=0;}
        }
        @Override public boolean reopenCoherentTimeline(HistoricalBranchStore.Branch branch,byte[] nativeSave,byte[] machine) {
            discardCoherentCore();
            active=branch;
            try {
                child=new Child(evidence,branch==null?files.resolve("nds-core-data"):branch.coreDataDirectory,
                        branch==null?files.resolve("nds-system"):branch.systemDirectory,variant);
                if(nativeSave!=null&&!child.restore(nativeSave,machine))return false;
                frames=0;return true;
            }catch(IOException e){System.out.println("NATIVE_REOPEN_FAILED "+e);return false;}
        }
        EmulatorSessionOwner.GameLoader loader(){
            return new EmulatorSessionOwner.GameLoader(){
                @Override public String replacementBlocker() {
                    return timelines.dsReplacementBlocker(identity, canonical, branches, checkpoints, receipts);
                }
                @Override public String loadAndRestore() {
                    try{return storage.run(CONTROL,()->{
                        E4MAdmission.requireRoute(files,identity.romSha256,false);
                        ActiveTimelineStore.Resolution r=timelines.resolveCold(true,identity,canonical,branches,checkpoints,receipts);
                        if(!r.mayLoad())return r.detail;
                        if(!reopenCoherentTimeline(r.branch,r.nativeSave,null))return "Cold native reopen refused";
                        System.out.println("COLD_NATIVE "+r.classification+" branch="+(active==null?"canonical":active.id)+
                                " generation="+r.nativeGeneration+" sha="+r.nativeSha256);
                        return null;
                    });}catch(IOException e){return e.getMessage();}
                }
                @Override public String selectedBranchId(){return active==null?null:active.id;}
                @Override public void discardFailedLoad(){discardCoherentCore();}
            };
        }
        EmulatorSessionOwner.HostToken attach(EmulatorSessionOwner owner)throws IOException{
            var token=owner.attach(EmulatorSessionOwner.Console.DS,this,receipts);
            check(owner.initialize(token),"Owner initialization refused");
            EmulatorSessionOwner.OpenResult r=owner.open(token,identity.romSha256,loader());
            check(r.opened,"Cold open failed: "+r.error);
            return token;
        }
    }

    static void assertNative(Host host,String expected,long generation)throws IOException {
        GameSaveStore.Recovery r=host.canonical.load(ROM);
        check(r.warning==null&&r.generation==generation&&sha(r.bytes).equals(expected),"Canonical authority differs");
    }
    static void pause(EmulatorSessionOwner owner,EmulatorSessionOwner.HostToken token)throws IOException {
        check(owner.pause(token),"Owner pause refused");
    }
    static void resume(EmulatorSessionOwner owner,EmulatorSessionOwner.HostToken token)throws IOException {
        check(owner.resume(token),"Owner resume refused");
    }
    static void expectDenied(RunnableIo r,String label)throws IOException{
        try{r.run();}catch(IOException expected){System.out.println("DENIED "+label+" "+expected.getMessage());return;}
        throw new IOException("Unexpected success "+label);
    }
    interface RunnableIo{void run()throws IOException;}

    public static void main(String[] args)throws Exception {
        if(args.length!=1)throw new IllegalArgumentException("FRESH ROOT");
        Path root=owned(args[0]);Files.createDirectory(root);
        Host host=new Host(root);
        EmulatorSessionOwner owner=new EmulatorSessionOwner();
        EmulatorSessionOwner.HostToken token=host.attach(owner);
        resume(owner,token);host.advance(180,"write");pause(owner,token);
        assertNative(host,A,1);
        CheckpointStore.Record a=owner.createManualCheckpoint(token);
        check(a.coherent()&&a.nativeGeneration==1&&a.nativeSha256.equals(A)&&a.captureFrame==180,"Capture boundary mismatch");
        System.out.println("CHECKPOINT_A "+a.id+" frame="+a.captureFrame+" state="+a.machineSha256);
        // Exact state restore cold in a real new process, not a memcpy overlay.
        var exact=owner.restoreCoherentCheckpoint(token,a.id,EmulatorSessionOwner.CoherentAction.EXACT_CANONICAL,CONTROL);
        check(exact.disposition==EmulatorSessionOwner.RestoreDisposition.RESTORED_PAUSED&&exact.branchId==null,"Exact restore failed: "+exact.error);
        check(sha(host.child.snapshot()).equals(A),"Exact state restore SRAM differs");
        resume(owner,token);host.advance(180,"write");pause(owner,token);
        assertNative(host,B,2);
        CheckpointStore.Record b=owner.createManualCheckpoint(token);
        check(b.nativeGeneration==2&&b.nativeSha256.equals(B),"Checkpoint B mismatch");
        System.out.println("CHECKPOINT_B "+b.id+" state="+b.machineSha256);
        host.refuseCapture=true;
        expectDenied(()->owner.createManualCheckpoint(token),"serializer refusal");
        host.refuseCapture=false;
        StorageOwnership competitor=new StorageOwnership(host.files,640*MIB,0,p->p.toFile().getUsableSpace(),
                p->p.toFile().getUsableSpace(),E4PCheckpointHostProbe::allocated);
        competitor.run(CONTROL,()->{
            expectDenied(()->owner.createManualCheckpoint(token),"concurrent storage lease");
            check(owner.restoreCoherentCheckpoint(token,a.id,EmulatorSessionOwner.CoherentAction.HISTORICAL,CONTROL).disposition==
                    EmulatorSessionOwner.RestoreDisposition.FAILED,"Concurrent restore unexpectedly accepted");
            return null;
        });
        assertNative(host,B,2);
        var stale=owner.restoreCoherentCheckpoint(token,a.id,EmulatorSessionOwner.CoherentAction.EXACT_CANONICAL,CONTROL);
        check(stale.disposition==EmulatorSessionOwner.RestoreDisposition.FAILED&&stale.error.contains("Stale checkpoint"),"Stale exact restore accepted");
        assertNative(host,B,2);check(sha(host.child.snapshot()).equals(B),"Stale refusal changed loaded SRAM");
        System.out.println("STALE_EXACT_REFUSED "+stale.error);
        var branch=owner.restoreCoherentCheckpoint(token,a.id,EmulatorSessionOwner.CoherentAction.HISTORICAL,CONTROL);
        check(branch.disposition==EmulatorSessionOwner.RestoreDisposition.RESTORED_PAUSED&&branch.branchId!=null,"Historical restore failed: "+branch.error);
        String branchId=branch.branchId;
        check(sha(host.child.snapshot()).equals(A),"Historical restore SRAM differs");
        resume(owner,token);host.advance(180,"write");host.advance(180,"write");pause(owner,token);
        GameSaveStore.Recovery c=host.active.saves.load(ROM);
        String C=sha(c.bytes);
        check(c.generation==2&&!C.equals(A)&&!C.equals(B)&&c.bytes[0x246]==3,"Distinct branch C not generated");
        assertNative(host,B,2);
        System.out.println("BRANCH_C "+branchId+" generation="+c.generation+" sha="+C);
        E4MAdmission.requireRoute(host.files,ROM,false);
        expectDenied(()->E4MAdmission.requireRoute(host.files,ROM,true),"same ROM historical SD route");
        E4MAdmission.requireRoute(host.files,"a".repeat(64),true);
        check(owner.closeHost(token),"Branch close refused");
        Host cold=new Host(root);EmulatorSessionOwner owner2=owner; // same-process Activity reattachment
        var t2=cold.attach(owner2);
        check(cold.active!=null&&branchId.equals(cold.active.id)&&sha(cold.child.snapshot()).equals(C),"Cold branch C reopen differs");
        resume(owner2,t2);cold.advance(180,"none");pause(owner2,t2);
        var returned=owner2.restoreCoherentCheckpoint(t2,null,EmulatorSessionOwner.CoherentAction.RETURN_CANONICAL,CONTROL);
        check(returned.disposition==EmulatorSessionOwner.RestoreDisposition.RESTORED_PAUSED&&cold.active==null,"Return canonical failed: "+returned.error);
        check(sha(cold.child.snapshot()).equals(B),"Returned canonical SRAM differs");
        assertNative(cold,B,2);
        check(sha(cold.branches.open(branchId,ID).saves.load(ROM).bytes).equals(C),"Branch C lost");
        System.out.println("CANONICAL_RETURN_B_UNCHANGED "+B+" BRANCH_C_AVAILABLE "+C);
        var again=owner2.restoreCoherentCheckpoint(t2,branchId,EmulatorSessionOwner.CoherentAction.OPEN_EXISTING_BRANCH,CONTROL);
        check(again.disposition==EmulatorSessionOwner.RestoreDisposition.RESTORED_PAUSED&&sha(cold.child.snapshot()).equals(C),"Explicit branch reopen failed");
        var repeated=owner2.restoreCoherentCheckpoint(t2,a.id,EmulatorSessionOwner.CoherentAction.HISTORICAL,CONTROL);
        check(repeated.disposition==EmulatorSessionOwner.RestoreDisposition.FAILED,"Repeated historical restore from branch accepted");
        var back=owner2.restoreCoherentCheckpoint(t2,null,EmulatorSessionOwner.CoherentAction.RETURN_CANONICAL,CONTROL);
        check(back.disposition==EmulatorSessionOwner.RestoreDisposition.RESTORED_PAUSED&&sha(cold.child.snapshot()).equals(B),"Repeated canonical return failed");
        System.out.println("EXPLICIT_BRANCH_REOPEN_AND_RETURN_PASSED");
        resume(owner2,t2);cold.advance(180,"none");pause(owner2,t2);
        // A structurally valid but semantically invalid state: real core config
        // mismatch with recomputed file/manifest checksums. Actual API must refuse.
        CheckpointStore.Pair pa=cold.checkpoints.readPair(a.id,ID);
        byte[] bad=pa.machineState.clone();ByteBuffer.wrap(bad).order(ByteOrder.LITTLE_ENDIAN).putInt(32,1);
        CheckpointStore.Record badRecord=cold.checkpoints.createCoherent(ID,
                CheckpointStore.Capture.supported(1,bad,pa.nativeSave),999,UUID.randomUUID().toString(),180,
                new GameSaveStore.Recovery(pa.nativeSave,null,1,GameSaveStore.Status.AVAILABLE),CONTROL);
        var failed=owner2.restoreCoherentCheckpoint(t2,badRecord.id,EmulatorSessionOwner.CoherentAction.HISTORICAL,CONTROL);
        check(failed.disposition==EmulatorSessionOwner.RestoreDisposition.CANONICAL_FALLBACK_PAUSED,
                "Actual failed restore did not reopen canonical: "+failed.disposition+" "+failed.error);
        assertNative(cold,B,2);check(sha(cold.child.snapshot()).equals(B),"Fallback did not restore B");
        System.out.println("ACTUAL_UNSERIALIZE_FAILURE_CANONICAL_FALLBACK");
        check(owner2.closeHost(t2),"Final close refused");
        Files.write(root.resolve("identities.txt"),("A="+a.id+"\nB="+b.id+"\nC="+branchId+"\nC_SHA="+C+"\nBAD="+badRecord.id+"\n").getBytes(java.nio.charset.StandardCharsets.UTF_8));
        System.out.println("PASS_E4P_REAL_NATIVE_OWNER_JOURNEY");
    }
}
