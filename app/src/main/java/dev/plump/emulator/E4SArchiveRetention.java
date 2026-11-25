package dev.plump.emulator;

import android.content.Context;
import android.content.UriPermission;
import android.os.SystemClock;
import android.provider.DocumentsContract;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;
import org.json.JSONObject;
import org.json.JSONException;
import org.json.JSONArray;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;

/**
 * E4S disposable archive-gated experiment, not a production retention authority.
 * The independent host controller inspects the complete archived namespace,
 * including both selector slots and external ROM reference, and approves exactly
 * one candidate bound to the immutable inventory. We recheck that inventory,
 * local dependencies, and the real store authorities under the existing lease.
 * No approval, no removal. No automatic cleanup of interrupted transactions.
 */
final class E4SArchiveRetention {
    private static final Set<String> ROMS=Set.of(
            "fb4a27fc4f26179ae6e6dcef28d028798f66c8d46ea6fe7684aca7e0759449f6",
            "208b0e263da0c6820175b871c39bdcb2e331390cf5725a821218b8f0d03d1a02",
            "e20554ef3117ea774d0f572148837637716d1c4af49b0f4b3c8ca17007c20a67");
    private static final String EXCHANGE="cache/e4s-exchange";
    private static final String LOG="files/e4m-runtime-evidence.log";
    private static final String INTENT="files/.retirement-intent";
    private final Context context;
    private final Path data,exchange,files;
    private final StorageOwnership ownership;
    private final CheckpointStore checkpoints;
    private final ActiveTimelineStore timelines;
    private final GameSaveStore canonical;
    private final CheckpointStore.DirectorySync sync;

    E4SArchiveRetention(Context context,StorageOwnership ownership,CheckpointStore checkpoints,
                       ActiveTimelineStore timelines,GameSaveStore canonical,
                       CheckpointStore.DirectorySync sync)throws IOException{
        this.context=context;
        this.files=context.getFilesDir().getCanonicalFile().toPath();
        this.data=files.getParent();this.exchange=data.resolve(EXCHANGE);
        this.ownership=ownership;this.checkpoints=checkpoints;this.timelines=timelines;
        this.canonical=canonical;this.sync=sync;
        if(!BuildConfig.DEBUG || !BuildConfig.E4M_RUNTIME ||
                !"dev.plump.emulator.e4retention".equals(context.getPackageName()))
            throw new IOException("Disposable retention disabled");
        verifyGate();
    }
    private static void require(boolean yes,String reason)throws IOException{
        if(!yes)throw new IOException(reason);
    }
    private static boolean id(String s){
        try{return UUID.fromString(s).toString().equals(s);}catch(RuntimeException e){return false;}
    }
    private static boolean sha(String s){return s!=null&&s.matches("[0-9a-f]{64}");}
    private static String hex(byte[] raw){
        StringBuilder b=new StringBuilder(raw.length*2);
        for(byte v:raw)b.append(Character.forDigit((v>>4)&15,16)).append(Character.forDigit(v&15,16));
        return b.toString();
    }
    private static String digest(Path p)throws IOException{
        try(InputStream in=Files.newInputStream(p,LinkOption.NOFOLLOW_LINKS)){
            MessageDigest md=MessageDigest.getInstance("SHA-256");
            byte[] buf=new byte[65536];
            for(int n;(n=in.read(buf))!=-1;)if(n>0)md.update(buf,0,n);
            return hex(md.digest());
        }catch(NoSuchAlgorithmException e){throw new AssertionError(e);}
    }
    private static StructStat stat(Path p)throws IOException{
        try{return Os.lstat(p.toString());}
        catch(android.system.ErrnoException e){throw new IOException("Cannot stat retention object",e);}
    }
    private static byte[] bounded(Path p,long max)throws IOException{
        StructStat st=stat(p);
        require(OsConstants.S_ISREG(st.st_mode)&&st.st_nlink==1&&st.st_size>0&&st.st_size<=max,"Invalid retention record");
        return Files.readAllBytes(p);
    }
    private void verifyGate()throws IOException{
        ownership.requireHeld();
        require(Files.isDirectory(exchange,LinkOption.NOFOLLOW_LINKS)&&
                !Files.isSymbolicLink(data.resolve("cache")),"No disposable archive gate");
        require(id(new String(bounded(exchange.resolve("owned"),64),StandardCharsets.US_ASCII).trim()),"No fresh disposable ownership token");
        require(!Files.exists(data.resolve(INTENT),LinkOption.NOFOLLOW_LINKS),"Unresolved retirement intent");
        // Only grants for the explicitly staged, licensed ROMs are known.
        // Any unknown SAF grant, write permission or provider blocks retirement.
        for(UriPermission p:context.getContentResolver().getPersistedUriPermissions()){
            String doc;
            try{doc=DocumentsContract.getDocumentId(p.getUri());}
            catch(RuntimeException e){throw new IOException("Unknown external SAF dependency",e);}
            require(p.isReadPermission()&&!p.isWritePermission()&&
                    "com.android.externalstorage.documents".equals(p.getUri().getAuthority())&&
                    doc.matches("primary:Download/Plump-E4S-20261125/(alpha|beta|audio)[.]nds"),
                    "Unknown external SAF dependency");
        }
    }
    private static final class Stamp {
        final boolean directory;
        final long size,blocks,device,inode;
        final String hash;
        Stamp(StructStat s,String hash){
            directory=OsConstants.S_ISDIR(s.st_mode);size=s.st_size;blocks=s.st_blocks*512L;
            device=s.st_dev;inode=s.st_ino;this.hash=hash;
        }
        JSONObject json()throws JSONException{
            return new JSONObject().put("type",directory?"dir":"file").put("size",size)
                    .put("blocks",blocks).put("dev",device).put("ino",inode).put("sha",hash==null?JSONObject.NULL:hash);
        }
        @Override public boolean equals(Object o){
            if(!(o instanceof Stamp))return false;
            Stamp s=(Stamp)o;
            return directory==s.directory&&device==s.device&&inode==s.inode&&
                    (directory || size==s.size&&blocks==s.blocks&&Objects.equals(hash,s.hash));
        }
        @Override public int hashCode(){return Objects.hash(directory,device,inode,directory?0:size,hash);}
    }
    private Map<String,Stamp> inventory(boolean resolving)throws IOException{
        TreeMap<String,Stamp> result=new TreeMap<>();
        // walkFileTree skips the explicitly non-authoritative test exchange.
        Files.walkFileTree(data,new SimpleFileVisitor<Path>(){
            private String relative(Path p){return data.relativize(p).toString();}
            private void add(Path p,boolean dir)throws IOException{
                String name=relative(p);StructStat s=stat(p);
                require(result.size()<StorageOwnership.MAX_OBJECTS&&data.relativize(p).getNameCount()<=32,"Retention inventory bounded");
                require(dir?OsConstants.S_ISDIR(s.st_mode):OsConstants.S_ISREG(s.st_mode)&&s.st_nlink==1,"Untrusted or linked retention object");
                require(dir || s.st_size<=CheckpointStore.MAX_MACHINE_BYTES+4096L,"Retention object exceeds bounds");
                String h=dir?null:digest(p);
                StructStat after=stat(p);
                require(s.st_dev==after.st_dev&&s.st_ino==after.st_ino&&s.st_size==after.st_size&&s.st_nlink==after.st_nlink,"Retention object changed");
                result.put(name.isEmpty()?".":name,new Stamp(after,h));
            }
            @Override public FileVisitResult preVisitDirectory(Path p,java.nio.file.attribute.BasicFileAttributes a)throws IOException{
                String n=relative(p);
                if(n.equals(EXCHANGE))return FileVisitResult.SKIP_SUBTREE;
                if(n.startsWith("cache/")||n.startsWith("code_cache/"))throw new IOException("Unknown cache dependency");
                if(!n.isEmpty())require(n.equals("files")||n.startsWith("files/")||n.equals("cache")||
                        n.equals("code_cache")||n.equals("shared_prefs"),"Unclassified private namespace");
                add(p,true);return FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult visitFile(Path p,java.nio.file.attribute.BasicFileAttributes a)throws IOException{
                String n=relative(p);
                if(n.equals(LOG)){
                    StructStat st=stat(p);
                    require(OsConstants.S_ISREG(st.st_mode)&&st.st_nlink==1,"Linked evidence log");
                    return FileVisitResult.CONTINUE;
                }
                require(n.startsWith("files/")||n.equals("shared_prefs/e4q-resume-reference.xml"),"Unclassified private file");
                require(resolving||!n.equals(INTENT),"Unresolved retirement");
                add(p,false);return FileVisitResult.CONTINUE;
            }
        });
        return result;
    }
    private void write(Path p,byte[] bytes)throws IOException{
        try(FileChannel c=FileChannel.open(p,StandardOpenOption.CREATE_NEW,StandardOpenOption.WRITE,LinkOption.NOFOLLOW_LINKS)){
            ByteBuffer b=ByteBuffer.wrap(bytes);while(b.hasRemaining())c.write(b);c.force(true);
        }
        sync.sync(p.getParent());
    }
    private void log(String text){E4JourneyEvidence.record(context,text);}
    private static final class Approval {
        final String nonce,requestHash,archiveHash,planHash,candidate,earlier;
        final Map<String,Stamp> inventory;
        Approval(String nonce,String requestHash,JSONObject ack,Map<String,Stamp> inventory)throws JSONException{
            this.nonce=nonce;this.requestHash=requestHash;this.inventory=inventory;
            archiveHash=ack.getString("archive_sha256");planHash=ack.getString("plan_sha256");
            candidate=ack.optString("candidate","");earlier=ack.optString("earlier","");
        }
    }
    private Approval request(CheckpointStore.Identity identity,int cap,String replacement,String pin)throws IOException{
        long begin=SystemClock.elapsedRealtime();verifyGate();
        require(ROMS.contains(identity.romSha256)&&DsCheckpointPair.CORE.equals(identity.coreBinarySha256),"Non-fixture identity");
        Map<String,Stamp> before=inventory(false);
        String nonce=UUID.randomUUID().toString();
        try{
            JSONObject objects=new JSONObject();
            for(var e:before.entrySet())objects.put(e.getKey(),e.getValue().json());
            JSONObject req=new JSONObject().put("nonce",nonce).put("rom",identity.romSha256)
                    .put("replacement",replacement==null?JSONObject.NULL:replacement)
                    .put("cap",cap).put("pin",pin==null?JSONObject.NULL:pin).put("inventory",objects);
            byte[] raw=req.toString().getBytes(StandardCharsets.UTF_8);
            require(raw.length<=4*1024*1024,"Retention request too large");
            String hash=ActiveTimelineStore.sha256(raw);
            write(exchange.resolve("req-"+nonce+".json"),raw);
            log("E4S_REQUEST phase="+(replacement==null?"admission":"retire")+" id="+nonce+" scanMs="+(SystemClock.elapsedRealtime()-begin));
            Path response=exchange.resolve("ack-"+nonce+".json");
            long deadline=SystemClock.elapsedRealtime()+90_000;
            while(!Files.exists(response,LinkOption.NOFOLLOW_LINKS)){
                require(SystemClock.elapsedRealtime()<deadline&&!Thread.currentThread().isInterrupted(),"Archive verification not supplied; history preserved");
                SystemClock.sleep(100);
            }
            JSONObject ack=new JSONObject(new String(bounded(response,8192),StandardCharsets.UTF_8));
            require(nonce.equals(ack.getString("nonce"))&&hash.equals(ack.getString("request_sha256")),"Stale archive approval");
            require(ack.getBoolean("approved"),"Independent retention plan refused");
            Approval a=new Approval(nonce,hash,ack,before);
            require(sha(a.archiveHash)&&sha(a.planHash),"Archive proof unavailable");
            verifyGate();
            require(before.equals(inventory(false)),"Private history changed after archived plan");
            log("E4S_APPROVED phase="+(replacement==null?"admission":"retire")+" id="+nonce+" ms="+(SystemClock.elapsedRealtime()-begin));
            return a;
        }catch(JSONException e){throw new IOException("Invalid archive approval",e);}
    }
    boolean admit(CheckpointStore.Identity identity,int cap,String pin)throws IOException{
        request(identity,cap,null,pin);
        return true;
    }
    private CheckpointStore.Record exact(CheckpointStore.Identity identity,String id,boolean replay)throws IOException{
        CheckpointStore.Pair p=checkpoints.readPair(id,identity);
        require(p.record.coherent()&&timelines.exactCanonicalEligible(identity,canonical,p),"Recovery candidate not exact");
        require(!replay||checkpoints.replayVerified(p.record),"Earlier candidate not independently replayed");
        return p.record;
    }
    private void noReference(Approval a,String candidate)throws IOException{
        for(String p:a.inventory.keySet()){
            if(p.endsWith(".timeline")||p.endsWith("/manifest.hbr")||p.startsWith("shared_prefs/")){
                String raw=new String(bounded(data.resolve(p),16384),StandardCharsets.UTF_8);
                require(!raw.contains(candidate),"Candidate has live dependency");
            }
        }
    }
    void retire(CheckpointStore.Record replacement,int cap,String pin)throws IOException{
        ownership.requireHeld();
        long count=checkpoints.listMetadata(replacement.identity).stream().filter(r->r.coherent()&&r.kind==CheckpointStore.Kind.AUTO).count();
        if(count<=cap)return;
        require(count==cap+1,"History already exceeds replacement headroom");
        Approval a=request(replacement.identity,cap,replacement.id,pin);
        String id=a.candidate;
        require(id(id)&&id(a.earlier)&&!id.equals(replacement.id)&&!id.equals(a.earlier)&&!id.equals(pin),"Protected retirement candidate");
        var earlier=exact(replacement.identity,a.earlier,true);
        exact(replacement.identity,replacement.id,false);
        var old=checkpoints.readPair(id,replacement.identity).record;
        require(old.coherent()&&old.kind==CheckpointStore.Kind.AUTO&&old.generation<replacement.generation&&
                earlier.generation<replacement.generation,"Candidate is not an older automatic record");
        Path slots=files.resolve("checkpoints"),src=slots.resolve("slot-"+id),tomb=slots.resolve(".retired-"+id);
        require(children(src).equals(Set.of("machine.bin","native.bin","manifest.pcm")),"Candidate contains protected/unresolved evidence");
        noReference(a,id);
        List<CheckpointStore.Record> records=checkpoints.listMetadata(replacement.identity);
        records.sort(Comparator.comparingLong((CheckpointStore.Record r)->r.generation).reversed().thenComparing(r->r.id));
        require(records.size()>=3&&!records.get(0).id.equals(id)&&!records.get(1).id.equals(id),"Candidate among protected newest records");
        GameSaveStore.Recovery durable=timelines.verifiedCanonical(replacement.identity,canonical);
        var recentExact=records.stream().filter(r->r.coherent()&&r.nativeGeneration==durable.generation&&
                r.nativeSha256.equals(ActiveTimelineStore.sha256(durable.bytes))).limit(2)
                .collect(java.util.stream.Collectors.toList());
        require(recentExact.size()==2&&recentExact.stream().noneMatch(r->r.id.equals(id)),"Candidate among protected exact recoveries");
        // Current and previous native generations remain separately durable;
        // retain at least the newest checkpoint associated with each of them.
        for(var r:records)if(r.coherent()&&r.nativeGeneration==old.nativeGeneration&&r.nativeSha256.equals(old.nativeSha256)){
            require(!r.id.equals(id),"Candidate is latest representative of native generation");
            break;
        }
        // Before intent, recheck every reference and exact byte/inode inventory.
        require(a.inventory.equals(inventory(false)),"Stale retirement plan");
        long before=ownership.allocatedBytes();Path intent=data.resolve(INTENT);
        try{
            JSONObject receipt=new JSONObject().put("candidate",id).put("replacement",replacement.id)
                    .put("earlier",a.earlier).put("nonce",a.nonce).put("archive_sha256",a.archiveHash)
                    .put("plan_sha256",a.planHash).put("request_sha256",a.requestHash);
            byte[] raw=receipt.toString().getBytes(StandardCharsets.UTF_8);
            write(intent,raw);
            Map<String,Stamp> observed=inventory(true);observed.remove(INTENT);
            require(a.inventory.equals(observed),"Dependency changed after intent");
            require(!Files.exists(tomb,LinkOption.NOFOLLOW_LINKS),"Tombstone already exists");
            Files.move(src,tomb,StandardCopyOption.ATOMIC_MOVE);sync.sync(slots);
            log("E4S_QUARANTINED candidate="+id+" replacement="+replacement.id);
            // All original files still exist, either at their original path
            // or under the single renamed candidate; verify before unlinking.
            observed=inventory(true);observed.remove(INTENT);
            String prefix="files/checkpoints/slot-"+id,quarantine="files/checkpoints/.retired-"+id;
            Map<String,Stamp> renamed=new TreeMap<>();
            for(var e:a.inventory.entrySet()){
                String k=e.getKey();
                renamed.put(k.equals(prefix)||k.startsWith(prefix+"/")?quarantine+k.substring(prefix.length()):k,e.getValue());
            }
            require(renamed.equals(observed),"Surviving authority or tombstone changed");
            require(children(tomb).equals(Set.of("machine.bin","native.bin","manifest.pcm")),"Unknown tombstone contents");
            for(String n:List.of("machine.bin","native.bin","manifest.pcm")){
                Path target=tomb.resolve(n);StructStat st=stat(target);
                require(OsConstants.S_ISREG(st.st_mode)&&st.st_nlink==1&&new Stamp(st,digest(target)).equals(renamed.get(quarantine+"/"+n)),"Retirement blob changed");
                Files.delete(target);sync.sync(tomb);
            }
            Files.delete(tomb);sync.sync(slots);
            observed=inventory(true);observed.remove(INTENT);
            Map<String,Stamp> survivors=new TreeMap<>(a.inventory);
            survivors.keySet().removeIf(k->k.equals(prefix)||k.startsWith(prefix+"/"));
            require(survivors.equals(observed),"Surviving history changed");
            exact(replacement.identity,replacement.id,false);exact(replacement.identity,a.earlier,true);
            long after=ownership.allocatedBytes();
            receipt.put("allocated_before",before).put("allocated_after_with_intent",after).put("actual_reclaimed",before-after);
            write(exchange.resolve("result-"+a.nonce+".json"),receipt.toString().getBytes(StandardCharsets.UTF_8));
            Files.delete(intent);sync.sync(files);
            log("E4S_RETIRED candidate="+id+" replacement="+replacement.id+" reclaimed="+(before-after)+" after="+after);
        }catch(JSONException e){throw new IOException("Retirement evidence failure",e);}
    }
    private static Set<String> children(Path p)throws IOException{
        require(Files.isDirectory(p,LinkOption.NOFOLLOW_LINKS),"Retention directory unavailable");
        Set<String> names=new HashSet<>();
        try(var ds=Files.newDirectoryStream(p)){for(Path f:ds)names.add(f.getFileName().toString());}
        return names;
    }
    // This only permits native fallback / intact checkpoint recovery after
    // interruption. It never resumes or clears a retirement transaction.
    static boolean knownTombstone(Path files,Path entry){
        if(!BuildConfig.DEBUG||!BuildConfig.E4M_RUNTIME)return false;
        try{
            String name=entry.getFileName().toString();
            if(!name.startsWith(".retired-")||!id(name.substring(9)))return false;
            JSONObject i=new JSONObject(new String(bounded(files.resolve(".retirement-intent"),8192),StandardCharsets.UTF_8));
            return name.substring(9).equals(i.getString("candidate"))&&id(i.getString("replacement"))&&
                    sha(i.getString("archive_sha256"))&&sha(i.getString("plan_sha256"));
        }catch(IOException|JSONException|RuntimeException e){return false;}
    }
}
