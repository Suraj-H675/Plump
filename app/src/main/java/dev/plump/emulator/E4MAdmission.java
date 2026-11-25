package dev.plump.emulator;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/** No ROM catalog, no persistent admission authority. Exact import bytes are
 * kept by the caller and independently rebound to the result before load. */
final class E4MAdmission {
    static final String PACKAGE="dev.plump.emulator.e4retention";
    static final int CARTRIDGE=1, PLAIN=2, DLDI=3;
    static final int MAX=64*1024*1024;
    private static native int[] nativeInspect(byte[] bytes) throws IOException;
    private static native String nativePatchedSha(byte[] bytes) throws IOException;

    final String sha;
    final int mode,sram,padded;
    final E4HProvisioning.RomProof proof;
    private E4MAdmission(String sha,int mode,int sram,int padded,E4HProvisioning.RomProof proof) {
        this.sha=sha;this.mode=mode;this.sram=sram;this.padded=padded;this.proof=proof;
    }
    static E4MAdmission inspect(byte[] bytes) throws IOException {
        if(bytes==null || bytes.length<4096 || bytes.length>MAX)
            throw new IOException("ROM size outside bounded DS scope");
        if(!BuildConfig.E4M_RUNTIME)throw new IOException("Runtime admission disabled");
        try { System.loadLibrary("plump_ds_proof"); }
        catch(LinkageError failure){throw new IOException("Pinned runtime proof adapter unavailable",failure);}
        return fromNative(bytes,nativeInspect(bytes));
    }
    static E4MAdmission fromNative(byte[] bytes,int[] info) throws IOException {
        if(bytes==null || bytes.length<4096 || bytes.length>MAX || info==null || info.length!=3 ||
                info[0]<CARTRIDGE || info[0]>DLDI || info[1]<0 || info[1]>1024*1024 ||
                (info[0]!=CARTRIDGE && info[1]!=0) ||
                info[2]<bytes.length || info[2]>MAX || (info[2]&(info[2]-1))!=0 ||
                (info[2]>4096 && bytes.length<=info[2]/2))
            throw new IOException("Invalid native ROM admission");
        return new E4MAdmission(sha(bytes),info[0],info[1],info[2],null);
    }
    E4MAdmission withSd(byte[] bytes) throws IOException {
        requireRom(bytes);
        if(mode!=DLDI || sram!=0)throw new IOException("Explicit SD requires bounded DLDI homebrew");
        String patched=nativePatchedSha(bytes);
        if(patched==null || !patched.matches("[0-9a-f]{64}"))throw new IOException("Invalid native proof digest");
        return new E4MAdmission(sha,mode,sram,padded,new E4HProvisioning.RomProof(sha,patched,padded));
    }
    boolean sd(){return proof!=null;}
    void requireRom(byte[] bytes)throws IOException {
        if(bytes==null || !sha.equals(sha(bytes)))throw new IOException("Imported ROM identity changed");
        if(proof!=null)proof.requireRom(bytes);
    }
    /** Under coordinated ownership, opposite-route evidence blocks selection.
     * No new selector: the existing timeline or SD branch remains authoritative.
     * A failed/abandoned SD attempt also blocks changing its route. */
    static void requireRoute(Path files,String sha,boolean sd)throws IOException {
        if(sha==null || !sha.matches("[0-9a-f]{64}"))throw new IOException("Invalid ROM identity");
        // Recognize owned checkpoint/branch directories without treating their
        // existence as permission to load a state. Cold cartridge authority is
        // still resolved by the timeline and verified PLSV. Incomplete evidence
        // remains preserved and cannot be reinterpreted as writable SD.
        String uuid="[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}";
        for(String folder:new String[]{"checkpoints","historical-branches"}) {
            Path path=files.resolve(folder);
            if(present(path)) {
                if(!Files.isDirectory(path,LinkOption.NOFOLLOW_LINKS))
                    throw new IOException("Unexpected historical storage object");
                boolean checkpoint=folder.equals("checkpoints");
                String prefix=checkpoint?"(slot-|[.]pending-)":"(branch-|[.]pending-|quarantine-)";
                try(var children=Files.newDirectoryStream(path)) {
                    for(Path entry:children) {
                        if((!entry.getFileName().toString().matches(prefix+uuid) &&
                                !(checkpoint&&!sd&&E4SArchiveRetention.knownTombstone(files,entry))) ||
                                !Files.isDirectory(entry,LinkOption.NOFOLLOW_LINKS))
                            throw new IOException("Unrecognized historical storage evidence");
                        if(sd) {
                            String evidence=checkpoint?CheckpointStore.evidenceRom(entry):
                                    HistoricalBranchStore.evidenceRom(entry);
                            if(sha.equals(evidence))throw new IOException("Existing cartridge checkpoint or branch; SD route refused");
                        }
                    }
                }
            }
        }
        if(present(files.resolve("active-timelines/native-save-promotions/ds-"+sha)))
            throw new IOException("Existing native promotion evidence; runtime route unsupported");
        if(!sd) {
            if(present(files.resolve("e4-only").resolve("rom-"+sha)))
                throw new IOException("Existing SD evidence; select virtual SD for this ROM");
        } else {
            for(String suffix:new String[]{".0.timeline",".1.timeline"})
                if(present(files.resolve("active-timelines").resolve("ds-"+sha+suffix)))
                    throw new IOException("Existing native timeline; route change not supported");
            for(String suffix:new String[]{".0.sav",".1.sav",".history"})
                if(present(files.resolve("nds-native-saves").resolve(sha+suffix)))
                    throw new IOException("Existing cartridge save; combined storage not supported");
        }
    }
    static int prospectiveSdImages(Path root,String sha)throws IOException {
        if(sha==null || !sha.matches("[0-9a-f]{64}"))throw new IOException("Invalid ROM identity");
        Path branch=root.resolve("rom-"+sha).resolve("canonical");
        int seed=present(root.resolve("seed.img"))?0:1;
        // A HEAD may be corrupt: this is only admission, never authority.
        boolean head=present(branch.resolve("HEAD.0")) || present(branch.resolve("HEAD.1"));
        return seed+(head?1:2);
    }
    private static boolean present(Path path)throws IOException {
        for(Path p=path;p!=null;p=p.getParent())
            if(Files.isSymbolicLink(p))throw new IOException("Linked storage evidence");
        if(Files.exists(path,LinkOption.NOFOLLOW_LINKS))return true;
        if(!Files.notExists(path,LinkOption.NOFOLLOW_LINKS))throw new IOException("Storage evidence unreadable");
        return false;
    }
    // JNI-owned direct view is consumed synchronously, never stored.
    private static String digestPatched(java.nio.ByteBuffer bytes) {
        try {
            MessageDigest md=MessageDigest.getInstance("SHA-256");
            md.update(bytes);
            return hex(md.digest());
        }catch(NoSuchAlgorithmException e){throw new AssertionError(e);}
    }
    private static String hex(byte[] bytes) {
        StringBuilder out=new StringBuilder(64);
        for(byte b:bytes)out.append(Character.forDigit((b>>4)&15,16)).append(Character.forDigit(b&15,16));
        return out.toString();
    }
    private static String sha(byte[] bytes) {
        try {
            StringBuilder out=new StringBuilder(64);
            for(byte b:MessageDigest.getInstance("SHA-256").digest(bytes))
                out.append(Character.forDigit((b>>4)&15,16)).append(Character.forDigit(b&15,16));
            return out.toString();
        }catch(NoSuchAlgorithmException e){throw new AssertionError(e);}
    }
}
