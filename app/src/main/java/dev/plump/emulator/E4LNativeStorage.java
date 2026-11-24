package dev.plump.emulator;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.UUID;

/**
 * Narrow generalized DS-mode proof. Header inspection is a candidate routing
 * signal, not proof that a game needs storage. Never enable SD automatically
 * for unknown content: argv, NitroFS, raw flashcart commands and DSi are separate.
 * No cartridge SRAM or DSi authority, no game-specific save-format assumption.
 */
final class E4LNativeStorage {
    enum Mode { CARTRIDGE_CANDIDATE, HOMEBREW_NO_DLDI_CANDIDATE,
        HOMEBREW_DLDI_CANDIDATE, UNSUPPORTED }
    enum Disposition { UNCHANGED_NO_WRITES, UNCHANGED_AFTER_WRITES, CHANGED_BY_NATIVE_WRITES }
    private static final byte[] MAGIC={(byte)0xed,(byte)0xa5,(byte)0x8d,(byte)0xbf,0x20,0x43,0x68,0x69,0x73,0x68,0x6d,0};
    private static final long BYTES=VirtualSdFat16Validator.IMAGE_BYTES;

    static Mode inspect(byte[] rom) {
        if (rom==null || rom.length<4096 || rom.length>64*1024*1024) return Mode.UNSUPPORTED;
        int unit=rom[18]&255;
        if(unit!=0 && unit!=2) return Mode.UNSUPPORTED; // DSi-exclusive/unknown: separate authority.
        long arm9=u32(rom,0x20), size=u32(rom,0x2c), arm7=u32(rom,0x30), size7=u32(rom,0x3c);
        long entry=u32(rom,0x24);
        if(arm9<512 || size<12 || arm9+size>rom.length ||
                arm7<512 || size7==0 || arm7+size7>rom.length ||
                entry<0x02000000 || entry>0x023bfe00) return Mode.UNSUPPORTED;
        // R4 flashcart bootstrap is a distinct CartSD route in upstream ParseROM.
        if(rom[0]==0 && matches(rom,1,"SD/TF-NDS".getBytes(java.nio.charset.StandardCharsets.US_ASCII)) &&
                matches(rom,12,"ASMA".getBytes(java.nio.charset.StandardCharsets.US_ASCII)))
            return Mode.UNSUPPORTED;
        // DSiWare requiring NAND install is not ordinary DS cartridge storage.
        if(unit==2 && (rom[0x1c]&2)!=0 && u32(rom,0x234)==0x00030004L)
            return Mode.UNSUPPORTED;
        boolean homebrew=arm9<0x4000 || matches(rom,12,new byte[]{35,35,35,35});
        if(!homebrew) return (rom[0x15c]&255)==0x56 && (rom[0x15d]&255)==0xcf ?
                Mode.CARTRIDGE_CANDIDATE : Mode.UNSUPPORTED;
        boolean found=false;
        for(int i=(int)arm9;i+MAGIC.length<=arm9+size;i++) {
            if(!matches(rom,i,MAGIC)) continue;
            if(i+128>arm9+size) return Mode.UNSUPPORTED;
            int reserved=rom[i+15]&255;
            if(reserved<10 || reserved>24 || i+(1L<<reserved)>arm9+size)
                return Mode.UNSUPPORTED;
            found=true;
            i+=(1<<10)-1;
        }
        return found?Mode.HOMEBREW_DLDI_CANDIDATE:Mode.HOMEBREW_NO_DLDI_CANDIDATE;
    }

    static final class Closed {
        final Disposition disposition;
        final String imageSha;
        final long changedSectors;
        final VirtualSdGenerationStore.CoreCloseReceipt receipt;
        Closed(Disposition disposition,String imageSha,long changedSectors,
                VirtualSdGenerationStore.CoreCloseReceipt receipt) {
            this.disposition=disposition;this.imageSha=imageSha;
            this.changedSectors=changedSectors;this.receipt=receipt;
        }
    }

    /** Core CartHomebrew calls WriteSectors(...,1,...) exactly once per guest sector.
     * Internal FAT injection increments physical sectors but not guest calls.
     * Require no unexplained writes after the verified zero-frame bootstrap.
     */
    static Closed verifyClosed(Path prior,Path working,E4HProvisioning.RomProof proof,
                               long[] fields) throws IOException {
        if(fields==null || fields.length!=22) throw new IOException("Missing native close receipt");
        for(int i=14;i<22;i++)
            if(fields[i]!=0 && fields[i]!=1) throw new IOException("Invalid native close boolean");
        VirtualSdGenerationStore.CoreCloseReceipt receipt;
        try { receipt=NativeDs.e3Receipt(fields); }
        catch(IllegalArgumentException invalid){throw new IOException("Invalid native close receipt",invalid);}
        if(!receipt.permitsCommit(BYTES) || fields[4]!=0 || fields[7]!=fields[11] ||
                fields[6]<fields[10] || (fields[7]==0)==receipt.dirty ||
                (fields[7]>0 && (!receipt.flushAttempted || !receipt.flushSucceeded)))
            throw new IOException("Unclassified internal write or unsuccessful native close");
        E4HProvisioning.verifyResidentRom(prior,proof);
        E4HProvisioning.verifyResidentRom(working,proof);
        long changed=0;
        MessageDigest hash=digest();
        try(FileChannel a=FileChannel.open(prior,StandardOpenOption.READ,LinkOption.NOFOLLOW_LINKS);
            FileChannel b=FileChannel.open(working,StandardOpenOption.READ,LinkOption.NOFOLLOW_LINKS)) {
            if(a.size()!=BYTES || b.size()!=BYTES)throw new IOException("Native image size changed");
            byte[] old=new byte[65536],next=new byte[65536];
            for(long pos=0;pos<BYTES;pos+=old.length) {
                read(a,pos,old);read(b,pos,next);hash.update(next);
                if(pos==0 && !sameRange(old,0,next,0,2048))
                    throw new IOException("Boot/reserved sectors changed");
                if(Arrays.equals(old,next))continue;
                for(int n=0;n<old.length;n+=512) {
                    if(!sameRange(old,n,next,n,512))changed++;
                }
                if(changed>fields[7])throw new IOException("More changed sectors than native write receipt");
            }
        }
        String sha=hex(hash.digest());
        Disposition disposition=changed>0?Disposition.CHANGED_BY_NATIVE_WRITES:
                fields[7]==0?Disposition.UNCHANGED_NO_WRITES:Disposition.UNCHANGED_AFTER_WRITES;
        return new Closed(disposition,sha,changed,receipt);
    }

    static VirtualSdGenerationStore.TransactionResult publish(VirtualSdGenerationStore store,
            VirtualSdGenerationStore.WorkingSession session,
            VirtualSdGenerationStore.Generation previous,E4HProvisioning.RomProof proof,
            Closed closed) throws IOException {
        store.requireRomIdentity(proof.romSha);
        if(closed.disposition==Disposition.CHANGED_BY_NATIVE_WRITES)
            return store.commitTransaction(session,closed.receipt,"none",UUID.randomUUID().toString(),
                    VirtualSdGenerationStore.NO_CANCELLATION,closed.imageSha);
        if(!previous.imageSha256.equals(closed.imageSha))
            throw new IOException("Unchanged classification differs from exact HEAD");
        VirtualSdGenerationStore.Generation unchanged=store.retireVerifiedUnchanged(session,closed.receipt);
        if(!unchanged.id.equals(previous.id) || !unchanged.imageSha256.equals(closed.imageSha))
            throw new IOException("Unchanged authority differs");
        return null; // Explicitly no transaction/new generation. Caller retains previous.
    }

    private static boolean matches(byte[] b,int offset,byte[] expected) {
        return offset>=0 && offset+expected.length<=b.length &&
                sameRange(b,offset,expected,0,expected.length);
    }
    private static boolean sameRange(byte[] a,int start,byte[] b,int other,int length) {
        for(int i=0;i<length;i++)if(a[start+i]!=b[other+i])return false;
        return true;
    }
    private static long u32(byte[] b,int p) {
        return (b[p]&255L)|((b[p+1]&255L)<<8)|((b[p+2]&255L)<<16)|((b[p+3]&255L)<<24);
    }
    private static void read(FileChannel ch,long pos,byte[] out)throws IOException {
        ByteBuffer buf=ByteBuffer.wrap(out);
        while(buf.hasRemaining())if(ch.read(buf,pos+buf.position())<=0)throw new IOException("Truncated image");
    }
    private static MessageDigest digest() {
        try{return MessageDigest.getInstance("SHA-256");}
        catch(NoSuchAlgorithmException impossible){throw new AssertionError(impossible);}
    }
    private static String hex(byte[] b) {
        StringBuilder out=new StringBuilder(64);
        for(byte x:b)out.append(Character.forDigit((x>>4)&15,16)).append(Character.forDigit(x&15,16));
        return out.toString();
    }
}
