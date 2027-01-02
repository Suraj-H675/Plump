package dev.plump.emulator;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;

/**
 * RTC lifecycle metadata, not cartridge data. This is an unregistered storage
 * primitive: callers must already hold the exclusive RTC lease, and prove
 * absence of any matching legacy branch/checkpoint/timeline history.
 */
final class RtcLifecycleReceipt {
    enum State { PAUSED, RUNNING, CLOSED }
    interface LegacyGuard { void requireNoLegacy() throws IOException; }
    record Receipt(State state,long generation,long pairGeneration,String pairDigest,String previousPairDigest) {}
    private static final int MAGIC=0x50524c43; // PRLC
    private static final int VERSION=2, LENGTH=156, PLSV_HEADER=84;
    private final Path root, directory;
    private final String core,rom,id;
    private final RtcSaveJournal.OwnerGuard owner;
    private final LegacyGuard legacy;
    private final GameSaveStore.DirectorySync sync;
    private final GameSaveStore.FailureInjector faults;
    private Receipt current;
    private Map<String,String> image=Map.of();
    private boolean fresh,frozen;

    private RtcLifecycleReceipt(Path root,String core,String rom,RtcSaveJournal.OwnerGuard owner,
            LegacyGuard legacy,GameSaveStore.DirectorySync sync,GameSaveStore.FailureInjector faults) throws IOException {
        this.root=root;this.core=core;this.rom=rom;this.owner=owner;this.legacy=legacy;this.sync=sync;this.faults=faults;
        byte[] c=RtcSavePair.identity(core),r=RtcSavePair.identity(rom);
        MessageDigest key=hash();key.update("Plump RTC lifecycle receipt v2".getBytes(StandardCharsets.US_ASCII));
        key.update(c);key.update(r);id=hex(key.digest());
        directory=root.resolve("rtc-session-receipts").resolve(rom);
    }

    static RtcLifecycleReceipt open(Path root,String core,String rom,boolean freshConsent,
            RtcSaveJournal.OwnerGuard owner,LegacyGuard legacy,GameSaveStore.DirectorySync sync,
            GameSaveStore.FailureInjector faults) throws IOException {
        if(root==null || owner==null || legacy==null || sync==null || faults==null)
            throw new IOException("RTC lifecycle authority unavailable");
        RtcLifecycleReceipt result=new RtcLifecycleReceipt(root,core,rom,owner,legacy,sync,faults);
        result.requireAuthority();
        Pair pair=result.pair(freshConsent);
        Disk disk=result.read(false);
        if(disk.latest==null) {
            if(!freshConsent || pair!=null)throw new IOException("RTC bootstrap history is unresolved");
            result.fresh=true;
        } else {
            if(disk.latest.state==State.RUNNING || pair==null || !matches(disk.latest,pair))
                throw new IOException("RTC lifecycle requires explicit recovery");
            result.adopt(disk);
        }
        return result;
    }

    synchronized Receipt current(){return current;}
    synchronized boolean frozen(){return frozen;}

    synchronized void bootstrap() throws IOException { transition(State.PAUSED,true); }
    synchronized void running() throws IOException { transition(State.RUNNING,false); }
    /** Caller has joined the run and published exactly one new coherent pair. */
    synchronized void paused() throws IOException { transition(State.PAUSED,false); }
    /** Caller has verified native unload/shutdown and retains release-only lease authority. */
    synchronized void closed() throws IOException { transition(State.CLOSED,false); }

    private void transition(State next,boolean bootstrap) throws IOException {
        if(frozen)throw new IOException("RTC lifecycle owner is frozen");
        try {
            requireAuthority();
            Disk before=read(false);
            if(!Objects.equals(current,before.latest) || !image.equals(before.image))
                throw new IOException("RTC lifecycle receipt binding changed");
            Pair pair=pair(false);
            if(pair==null)throw new IOException("RTC pair unavailable");
            if(bootstrap) {
                if(!fresh || current!=null || next!=State.PAUSED || pair.generation!=1 || !neutral(pair.bytes))
                    throw new IOException("RTC bootstrap is not a verified neutral first pair");
                createDirectory(directory.getParent());
                createDirectory(directory);
            } else {
                if(current==null || current.generation==Long.MAX_VALUE)
                    throw new IOException("RTC lifecycle generation unavailable");
                boolean permitted=switch(next) {
                    case RUNNING -> (current.state==State.PAUSED || current.state==State.CLOSED) && matches(current,pair);
                    case PAUSED -> current.state==State.RUNNING && current.pairGeneration<Long.MAX_VALUE &&
                            pair.generation==current.pairGeneration+1 && current.pairDigest.equals(pair.previousDigest);
                    case CLOSED -> current.state==State.PAUSED && matches(current,pair);
                };
                if(!permitted)throw new IOException("RTC lifecycle transition or pair binding refused");
            }
            requireAuthority();
            Disk rechecked=read(bootstrap);
            Pair pairRechecked=pair(false);
            if(!before.equals(rechecked) || !pair.same(pairRechecked))
                throw new IOException("RTC lifecycle inputs changed before publication");
            Receipt candidate=new Receipt(next,current==null?1:current.generation+1,pair.generation,pair.digest,
                    pair.previousDigest);
            byte[] payload=encode(candidate);
            GameSaveStore store=new GameSaveStore(directory.toFile(),sync,faults,false,
                    file->Files.newInputStream(file.toPath(),LinkOption.NOFOLLOW_LINKS));
            owner.require();
            store.writeBound(id,payload,current==null?0:current.generation,current==null?"-":hex(hash().digest(encode(current))));
            requireAuthority();
            Disk after=read(false);
            String retained=id+"."+(current==null?0:current.generation%2)+".sav";
            if(!candidate.equals(after.latest) || !pair.same(pair(false)) ||
                    current!=null && (!Objects.equals(before.image.get(retained),after.image.get(retained)) ||
                    !Objects.equals(before.image.get(id+".history"),after.image.get(id+".history"))))
                throw new IOException("RTC lifecycle publication readback failed");
            adopt(after);fresh=false;
        } catch(IOException | RuntimeException failure) {
            // Any failed attempt can leave durable evidence. Never retry from this instance.
            frozen=true;throw failure;
        }
    }

    private void adopt(Disk disk){current=disk.latest;image=disk.image;}
    private void requireAuthority() throws IOException {
        owner.require();NativeStorePaths.requireAnchor(root);
        legacy.requireNoLegacy();
        // Known exact raw-save and v1 receipt names. A future product caller must
        // additionally prove absence of conflicting branch/checkpoint/timeline evidence.
        rejectLegacy(root.resolve("native-saves"),rom);
        for(String console:new String[]{"gb","gbc","gba","ds"})
            rejectLegacy(root.resolve("session-receipts"),console+"-"+rom);
    }
    private static void rejectLegacy(Path dir,String prefix) throws IOException {
        if(!verifiedDirectory(dir))return;
        try(DirectoryStream<Path> files=Files.newDirectoryStream(dir,prefix+".*")) {
            if(files.iterator().hasNext())throw new IOException("RTC cartridge has existing legacy history");
        } catch(DirectoryIteratorException failure){throw failure.getCause();}
    }
    private static BasicFileAttributes attrs(Path p)throws IOException {
        try{return Files.readAttributes(p,BasicFileAttributes.class,LinkOption.NOFOLLOW_LINKS);}
        catch(NoSuchFileException absent){return null;}
    }
    private static boolean verifiedDirectory(Path p)throws IOException {
        BasicFileAttributes a=attrs(p);
        if(a==null)return false;
        if(!a.isDirectory() || a.isSymbolicLink())throw new IOException("RTC lifecycle directory is unsafe");
        NativeStorePaths.requireAnchor(p);return true;
    }
    private void createDirectory(Path p)throws IOException {
        owner.require();
        if(verifiedDirectory(p)) {
            if(p.equals(directory))throw new IOException("RTC lifecycle namespace already appeared");
            return;
        }
        NativeStorePaths.requireAnchor(p.getParent());
        Files.createDirectory(p);sync.sync(p.getParent().toFile());
        if(!verifiedDirectory(p))throw new IOException("RTC lifecycle namespace publication failed");
    }
    private record Disk(Receipt latest,Map<String,String> image) {}
    private Disk read(boolean creating)throws IOException {
        owner.require();
        if(!verifiedDirectory(directory.getParent()) || !verifiedDirectory(directory))return new Disk(null,Map.of());
        Set<String> permitted=Set.of(id+".0.sav",id+".1.sav",id+".history");
        int count=0;
        try(DirectoryStream<Path> files=Files.newDirectoryStream(directory)) {
            for(Path file:files){
                if(++count>3 || !permitted.contains(file.getFileName().toString()))
                    throw new IOException("RTC lifecycle contains unknown or pending evidence");
                BasicFileAttributes a=attrs(file);
                long size=file.getFileName().toString().endsWith(".history")?72:PLSV_HEADER+LENGTH;
                if(a==null || !a.isRegularFile() || a.isSymbolicLink() || a.size()!=size)
                    throw new IOException("RTC lifecycle record is unsafe or malformed");
            }
        } catch(DirectoryIteratorException failure){throw failure.getCause();}
        if(count==0 && creating)return new Disk(null,Map.of());
        if(count==0)throw new IOException("RTC lifecycle namespace is incomplete");
        GameSaveStore.PromotionImage raw=GameSaveStore.openExisting(directory.toFile(),sync).snapshotForPromotion(id);
        if(raw.generation<=0 || raw.files.size()!=3)throw new IOException("RTC lifecycle image unavailable");
        Receipt latest=decode(raw.nativeBytes,raw.generation);
        checkSlots(raw,id,LENGTH,(bytes,g)->{decode(bytes,g);});
        if(latest.generation==1) {
            if(latest.state!=State.PAUSED || latest.pairGeneration!=1)
                throw new IOException("RTC initial lifecycle record is invalid");
        } else {
            byte[] previous=raw.files.get(id+"."+((latest.generation-1)%2)+".sav");
            Receipt prior=decode(Arrays.copyOfRange(previous,PLSV_HEADER,previous.length),latest.generation-1);
            boolean valid=switch(latest.state){
                case RUNNING -> (prior.state==State.PAUSED || prior.state==State.CLOSED) &&
                        prior.pairGeneration==latest.pairGeneration && prior.pairDigest.equals(latest.pairDigest) &&
                        prior.previousPairDigest.equals(latest.previousPairDigest);
                case PAUSED -> prior.state==State.RUNNING && prior.pairGeneration<Long.MAX_VALUE &&
                        latest.pairGeneration==prior.pairGeneration+1 && prior.pairDigest.equals(latest.previousPairDigest);
                case CLOSED -> prior.state==State.PAUSED && prior.pairGeneration==latest.pairGeneration &&
                        prior.pairDigest.equals(latest.pairDigest) && prior.previousPairDigest.equals(latest.previousPairDigest);
            };
            if(!valid)throw new IOException("RTC adjacent lifecycle records conflict");
        }
        Map<String,String> hashes=new LinkedHashMap<>();
        raw.files.forEach((name,bytes)->hashes.put(name,bytes==null?"-":hex(hash().digest(bytes))));
        owner.require();
        return new Disk(latest,Map.copyOf(hashes));
    }

    private record Pair(long generation,String digest,String previousDigest,byte[] bytes) {
        boolean same(Pair other){return other!=null && generation==other.generation &&
                digest.equals(other.digest) && previousDigest.equals(other.previousDigest) &&
                MessageDigest.isEqual(bytes,other.bytes);}
    }
    private Pair pair(boolean freshConsent)throws IOException {
        owner.require();
        RtcAdmissionController.Snapshot snapshot=RtcAdmissionHistory.inspect(root,
                new RtcAdmissionController.Binding(this,1,core,rom),freshConsent);
        if(snapshot.generation==0)return null;
        Path dir=root.resolve("rtc-native-saves").resolve(core);
        GameSaveStore.PromotionImage raw=GameSaveStore.openExisting(dir.toFile(),sync).snapshotForPromotion(rom);
        if(raw.generation!=snapshot.generation || !raw.nativeSha256.equals(snapshot.digest))
            throw new IOException("RTC pair history changed");
        checkSlots(raw,rom,RtcSavePair.ENVELOPE,(bytes,g)->RtcSavePair.decode(core,rom,bytes));
        byte[] previous=raw.files.get(rom+"."+((raw.generation-1)%2)+".sav");
        return new Pair(raw.generation,raw.nativeSha256,previous==null?"-":
                hex(hash().digest(Arrays.copyOfRange(previous,PLSV_HEADER,previous.length))),
                RtcSavePair.decode(core,rom,raw.nativeBytes));
    }
    private interface PayloadCheck {void accept(byte[] bytes,long generation)throws IOException;}
    /** Both extant payloads, not only the selected one, must satisfy the strict schema. */
    private static void checkSlots(GameSaveStore.PromotionImage raw,String key,int length,PayloadCheck check)throws IOException {
        for(int i=0;i<2;i++){
            byte[] slot=raw.files.get(key+"."+i+".sav");
            if(slot==null){
                if(raw.generation!=1 || i==1)throw new IOException("RTC history slot is missing");
                continue;
            }
            if(slot.length!=PLSV_HEADER+length)throw new IOException("RTC history extent is invalid");
            ByteBuffer b=ByteBuffer.wrap(slot);
            if(b.getInt()!=0x504c5356 || b.getInt()!=1)throw new IOException("RTC history header invalid");
            long gen=b.getLong();
            if(gen<=0 || gen%2!=i || (gen!=raw.generation && gen!=raw.generation-1) || b.getInt()!=length)
                throw new IOException("RTC history generations conflict");
            byte[] identity=new byte[32],digest=new byte[32],payload=new byte[length];
            b.get(identity).get(digest).get(payload);
            if(!MessageDigest.isEqual(identity,RtcSavePair.identity(key)) || !MessageDigest.isEqual(digest,hash().digest(payload)))
                throw new IOException("RTC history checksum invalid");
            if(gen==raw.generation && !MessageDigest.isEqual(payload,raw.nativeBytes))
                throw new IOException("RTC selected history changed");
            check.accept(payload,gen);
        }
    }
    private static boolean matches(Receipt receipt,Pair pair){
        return receipt.pairGeneration==pair.generation && receipt.pairDigest.equals(pair.digest) &&
                receipt.previousPairDigest.equals(pair.previousDigest);
    }
    private static boolean neutral(byte[] bytes){
        if(bytes.length!=RtcSavePair.PAIR)return false;
        for(int i=0;i<RtcSavePair.SRAM;i++)if(bytes[i]!=(byte)255)return false;
        for(int i=RtcSavePair.SRAM;i<RtcSavePair.SRAM+40;i++)if(bytes[i]!=0)return false;
        return ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).getLong(RtcSavePair.SRAM+40)>0;
    }
    private byte[] encode(Receipt r)throws IOException {
        return ByteBuffer.allocate(LENGTH).putInt(MAGIC).putInt(VERSION).putInt(stateCode(r.state))
                .putLong(r.generation).putLong(r.pairGeneration).put(RtcSavePair.identity(core))
                .put(RtcSavePair.identity(rom)).put(RtcSavePair.identity(r.pairDigest))
                .put(r.pairGeneration==1?new byte[32]:RtcSavePair.identity(r.previousPairDigest)).array();
    }
    private Receipt decode(byte[] raw,long expectedGeneration)throws IOException {
        if(raw.length!=LENGTH)throw new IOException("RTC lifecycle extent invalid");
        ByteBuffer b=ByteBuffer.wrap(raw);
        if(b.getInt()!=MAGIC || b.getInt()!=VERSION)throw new IOException("Unknown RTC lifecycle schema");
        State state=switch(b.getInt()){case 1->State.PAUSED;case 2->State.RUNNING;case 3->State.CLOSED;
            default->throw new IOException("Unknown RTC lifecycle state");};
        long gen=b.getLong(),pair=b.getLong();
        byte[] c=new byte[32],r=new byte[32],d=new byte[32],previous=new byte[32];b.get(c).get(r).get(d).get(previous);
        if(gen<=0 || gen!=expectedGeneration || pair<=0 || !core.equals(hex(c)) || !rom.equals(hex(r)))
            throw new IOException("RTC lifecycle identity or generation mismatch");
        String digest=hex(d);RtcSavePair.identity(digest);
        if(pair==1 && !Arrays.equals(previous,new byte[32]))
            throw new IOException("RTC first pair has unexpected previous history");
        String previousDigest=pair==1?"-":hex(previous);
        if(pair>1)RtcSavePair.identity(previousDigest);
        return new Receipt(state,gen,pair,digest,previousDigest);
    }
    private static int stateCode(State s){return switch(s){case PAUSED->1;case RUNNING->2;case CLOSED->3;};}
    private static MessageDigest hash(){
        try{return MessageDigest.getInstance("SHA-256");}catch(NoSuchAlgorithmException e){throw new AssertionError(e);}
    }
    private static String hex(byte[] bytes){
        StringBuilder result=new StringBuilder(bytes.length*2);
        for(byte b:bytes)result.append(Character.forDigit((b>>>4)&15,16)).append(Character.forDigit(b&15,16));
        return result.toString();
    }
}
