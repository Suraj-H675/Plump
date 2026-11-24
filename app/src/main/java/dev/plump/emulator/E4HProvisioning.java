package dev.plump.emulator;

import java.io.IOException;
import java.io.InputStream;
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
 * E4H bootstrap transaction and bounded exact FAT16 proof, NOT a FAT injector.
 * Native melonDS owns injection. This class never modifies an injected image:
 * it proves the exact allowed changes to the pinned empty FAT16 seed.
 */
final class E4HProvisioning {
    static final String INPUT_SHA = "109b7c302ade948e73b8b52081c37a380d8f1ea6a4c1be2cee062e1cd304482d";
    static final String SEED_SHA = "14788027f3601eafd227b15fd1ce50563f134d82ba47d3746b5f72d84539bd8e";
    static final long BYTES = VirtualSdFat16Validator.IMAGE_BYTES;
    // Observed on zero-frame pinned host core; Alpha/Beta independently
    // matched these DLDI-patched, padded ROM hashes in E4G's ARM64 archive.
    private static final String INPUT_INJECTED = "7e8d81723782c754d5b7efed51e37d56fc256a6e6940440b5838336882b639b6";
    private static final String ALPHA_INJECTED = "679c969d208316a7b05d5ae864ef262c5406451647044b3ebd48a1caf2d59e06";
    private static final String BETA_INJECTED = "cc4892fe4cd5c23a2df22b075f86302f3a660a6466d630723e187ce7463ec561";
    private static final int FAT_START = 2048, FAT_LENGTH = 131072;
    private static final int ROOT = 264192, ROOT_LENGTH = 16384, DATA = 280576, CLUSTER = 2048;
    // Exact FatFs LFN entries for plump-local.nds, including alias checksum.
    private static final byte[] LFN = hexBytes(
            "42640073000000ffffffff0f00c9ffffffffffffffffffffffff0000ffffffff" +
            "0170006c0075006d0070000f00c92d006c006f00630061006c0000002e006e00");

    /** Expected bytes from a trusted, core-pinned ROM proof, never from the candidate FAT. */
    static final class RomProof {
        final String romSha, injectedSha;
        final int length;
        RomProof(String romSha, String injectedSha, int length) {
            if (romSha==null || !romSha.matches("[0-9a-f]{64}") ||
                    injectedSha==null || !injectedSha.matches("[0-9a-f]{64}") ||
                    length<4096 || length>64*1024*1024 || (length&(length-1))!=0)
                throw new IllegalArgumentException("Invalid expected injected ROM identity");
            this.romSha=romSha; this.injectedSha=injectedSha; this.length=length;
        }
        void requireRom(byte[] rom) throws IOException {
            if (rom==null || rom.length<4096 || rom.length>length ||
                    (length>4096 && rom.length<=length/2) ||
                    !romSha.equals(hex(digest().digest(rom))))
                throw new IOException("Expected injected ROM proof is for different input bytes");
        }
    }

    interface NativeProvision { long[] run(Path saveDirectory, byte[] rom) throws IOException; }
    interface Admission { void require(long bytes) throws IOException; }
    interface Evidence { void record(String event); }

    static VirtualSdGenerationStore.Generation initialize(VirtualSdGenerationStore store,
            Path root, Path seed, String romSha, byte[] rom, NativeProvision nativeProvision,
            Admission admission, VirtualSdGenerationStore.ImageAllocation allocation,
            VirtualSdGenerationStore.DirectorySync sync,
            VirtualSdGenerationStore.TransactionControl control,
            Evidence evidence) throws IOException {
        String expected=expectedRom(romSha);
        if (expected==null) throw new IOException("E4H provisioning refuses an unpinned ROM");
        return initializeVerified(store,root,seed,
                new RomProof(romSha,expected,INPUT_SHA.equals(romSha)?131072:262144),rom,
                nativeProvision,admission,allocation,sync,control,evidence);
    }

    /** Shared detached transaction; the new proof provider is host/experiment only. */
    static VirtualSdGenerationStore.Generation initializeVerified(VirtualSdGenerationStore store,
            Path root, Path seed, RomProof proof, byte[] rom, NativeProvision nativeProvision,
            Admission admission, VirtualSdGenerationStore.ImageAllocation allocation,
            VirtualSdGenerationStore.DirectorySync sync,
            VirtualSdGenerationStore.TransactionControl control,
            Evidence evidence) throws IOException {
        proof.requireRom(rom);
        store.requireRomIdentity(proof.romSha);
        String romSha=proof.romSha;
        if (store.currentForWrite() != null)
            throw new IOException("E4H refuses provisioning over existing HEAD");
        control.checkCancellation();
        admission.require(BYTES);
        if (!SEED_SHA.equals(sha(seed))) throw new IOException("E4H seed identity changed");
        Path stage = Files.createDirectory(root.resolve("provision-" + UUID.randomUUID()));
        Path image = stage.resolve(VirtualSdGenerationStore.IMAGE_RELATIVE);
        Files.createDirectory(image.getParent());
        // CREATE_NEW semantics; no native handle ever points at the seed or HEAD.
        VirtualSdGenerationStore.copyAndForce(seed, image, control, allocation);
        if (!SEED_SHA.equals(sha(image)))
            throw new IOException("E4H staging copy failed identity or writable admission");
        sync.sync(image.getParent());
        sync.sync(stage);
        sync.sync(root);
        control.checkCancellation();
        evidence.record("PROVISION_STAGE_CREATED rom=" + romSha);
        long[] fields = nativeProvision.run(stage, rom);
        if (fields != null) evidence.record("PROVISION_NATIVE_RECEIPT rom=" + romSha +
                " fields=" + Arrays.toString(fields) + " guestFrames=0");
        requireReceipt(fields);
        control.checkCancellation();
        String verified = verifyExact(seed, image, proof);
        requireOnlyImage(stage, image);
        evidence.record("PROVISION_VERIFIED rom=" + romSha + " imageSha256=" + verified +
                " seedSha256=" + SEED_SHA + " guestProgress=0");
        // The detached image and the store's publication copy coexist.
        admission.require(BYTES);
        control.checkCancellation();
        VirtualSdGenerationStore.TransactionResult result = store.initializeTransaction(image,
                "none", "none", UUID.randomUUID().toString(), control, verified);
        if (result.outcome != VirtualSdGenerationStore.Outcome.COMMITTED ||
                !result.cleanupResolved || result.generation == null ||
                !verified.equals(result.generation.imageSha256))
            throw new IOException("E4H provisioning HEAD not verified: " + result.outcome, result.failure);
        evidence.record("PROVISIONED_NO_GAME_SAVE rom=" + romSha + " seq=1 counter=0 sha256=" + verified);
        // Only this exclusively created stage can be retired after durable HEAD.
        // Failed/interrupted stages remain non-authoritative, budgeted evidence.
        Files.delete(image);
        Files.delete(image.getParent());
        Files.delete(stage);
        sync.sync(root);
        return result.generation;
    }

    static void requireReceipt(long[] fields) throws IOException {
        try {
            if (fields == null || fields.length != 22)
                throw new IOException("Missing E4H native provisioning receipt");
            for (int i = 14; i < 22; i++)
                if (fields[i] != 0 && fields[i] != 1)
                    throw new IOException("Invalid E4H native receipt boolean");
            if (!E4SdBridge.verifiedNoWriteReceipt(NativeDs.e3Receipt(fields), fields, BYTES) ||
                    fields[10] != 0 || fields[11] != 0 || fields[7] <= 0 ||
                    fields[16] != 1 || fields[17] != 1 || fields[18] != 1)
                throw new IOException("E4H provisioning requires zero guest I/O and successful internal write/close");
        } catch (IllegalArgumentException invalid) {
            throw new IOException("E4H invalid native provisioning receipt", invalid);
        }
    }

    /** Verify every byte outside the new file, its exact FAT chain and root entries. */
    static String verify(Path seed, Path image, String romSha) throws IOException {
        String expected=expectedRom(romSha);
        if (expected==null) throw new IOException("E4H wrong seed or ROM identity");
        return verifyExact(seed,image,new RomProof(romSha,expected,
                INPUT_SHA.equals(romSha)?131072:262144));
    }

    static String verifyExact(Path seed, Path image, RomProof proof) throws IOException {
        if (!SEED_SHA.equals(sha(seed))) throw new IOException("E4H wrong seed identity");
        new VirtualSdFat16Validator().validate(image);
        int length=proof.length;
        try (FileChannel original = FileChannel.open(seed, StandardOpenOption.READ);
             FileChannel candidate = FileChannel.open(image, StandardOpenOption.READ)) {
            byte[] fat = read(original, FAT_START, FAT_LENGTH);
            int count = length / CLUSTER;
            for (int c = 2; c < 2 + count; c++) {
                int next = c == count + 1 ? 0xffff : c + 1;
                fat[2*c] = (byte) next; fat[2*c+1] = (byte)(next >> 8);
            }
            requireEqual(fat, read(candidate, FAT_START, FAT_LENGTH));
            requireEqual(fat, read(candidate, FAT_START + FAT_LENGTH, FAT_LENGTH));
            byte[] root = read(original, ROOT, ROOT_LENGTH);
            byte[] actual = read(candidate, ROOT, ROOT_LENGTH);
            System.arraycopy(LFN, 0, root, 32, LFN.length);
            byte[] alias = new byte[32];
            byte[] name = "PLUMP-~1NDS".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
            System.arraycopy(name, 0, alias, 0, name.length);
            alias[11] = 0x20;
            // New file timestamps may vary. They are observed, never changed;
            // no timestamp bytes of the seed or existing files are exempt.
            System.arraycopy(actual, 96 + 13, alias, 13, 7);
            System.arraycopy(actual, 96 + 22, alias, 22, 4);
            alias[26] = 2;
            alias[28] = (byte)length; alias[29] = (byte)(length >> 8);
            alias[30] = (byte)(length >> 16); alias[31] = (byte)(length >> 24);
            System.arraycopy(alias, 0, root, 96, alias.length);
            requireEqual(root, actual);
            if (!proof.injectedSha.equals(hashRange(candidate, DATA, length)))
                throw new IOException("E4H injected ROM payload differs from the pinned DLDI-patched bytes");
            compareRange(original, candidate, 0, FAT_START);
            compareRange(original, candidate, FAT_START + 2L * FAT_LENGTH, ROOT);
            compareRange(original, candidate, DATA + length, BYTES);
        }
        if (!SEED_SHA.equals(sha(seed))) throw new IOException("E4H source seed changed");
        return sha(image);
    }

    /**
     * Bounded resident ROM proof for this fixed seed geometry and canonical
     * injected path. Guest files may occupy other clusters and directory slots;
     * moving, deleting or modifying the injected ROM is not supported.
     */
    static void verifyResidentRom(Path image, RomProof proof) throws IOException {
        new VirtualSdFat16Validator().validate(image);
        try (FileChannel candidate=FileChannel.open(image,StandardOpenOption.READ)) {
            byte[] boot=read(candidate,0,512);
            if ((boot[13]&255)!=4 || u16(boot,14)!=4 || (boot[16]&255)!=2 ||
                    u16(boot,17)!=512 || u16(boot,22)!=256)
                throw new IOException("E4L resident ROM requires the pinned seed geometry");
            byte[] root=read(candidate,ROOT,ROOT_LENGTH);
            requireEqual(LFN,Arrays.copyOfRange(root,32,96));
            byte[] alias=Arrays.copyOfRange(root,96,128);
            byte[] want=new byte[32];
            System.arraycopy("PLUMP-~1NDS".getBytes(java.nio.charset.StandardCharsets.US_ASCII),0,want,0,11);
            want[11]=0x20;
            System.arraycopy(alias,13,want,13,7);
            System.arraycopy(alias,22,want,22,4);
            want[26]=2;
            for(int i=0;i<4;i++) want[28+i]=(byte)(proof.length>>(i*8));
            requireEqual(want,alias);
            byte[] fat=read(candidate,FAT_START,FAT_LENGTH);
            int count=proof.length/CLUSTER;
            for(int c=2;c<2+count;c++) {
                int next=c==count+1?0xffff:c+1;
                if(u16(fat,2*c)!=next) throw new IOException("E4L resident ROM chain changed");
            }
            if(!proof.injectedSha.equals(hashRange(candidate,DATA,proof.length)))
                throw new IOException("E4L resident ROM payload changed");
        }
    }
    private static int u16(byte[] b,int p) { return (b[p]&255)|((b[p+1]&255)<<8); }
    private static String hashRange(FileChannel ch,long start,long length) throws IOException {
        MessageDigest h=digest();
        for(long off=0;off<length;) {
            int n=(int)Math.min(65536,length-off);
            h.update(read(ch,start+off,n));off+=n;
        }
        return hex(h.digest());
    }

    private static String expectedRom(String romSha) {
        if (INPUT_SHA.equals(romSha)) return INPUT_INJECTED;
        if (E3DiagnosticFatRecord.ROM_SHA256.equals(romSha)) return ALPHA_INJECTED;
        if (E3DiagnosticFatRecord.BETA_ROM_SHA256.equals(romSha)) return BETA_INJECTED;
        return null;
    }
    private static void requireOnlyImage(Path stage, Path image) throws IOException {
        try (java.util.stream.Stream<Path> paths = Files.walk(stage)) {
            if (paths.anyMatch(p -> !p.equals(stage) && !p.equals(image.getParent()) && !p.equals(image)))
                throw new IOException("Unexpected provisioning sidecar");
        }
    }
    private static void compareRange(FileChannel a, FileChannel b, long from, long to) throws IOException {
        for (long offset=from; offset<to;) {
            int n=(int)Math.min(65536, to-offset);
            requireEqual(read(a,offset,n), read(b,offset,n)); offset+=n;
        }
    }
    private static void requireEqual(byte[] a, byte[] b) throws IOException {
        if (!Arrays.equals(a,b)) throw new IOException("E4H unexpected filesystem mutation");
    }
    private static byte[] read(FileChannel c, long offset, int length) throws IOException {
        ByteBuffer buf=ByteBuffer.allocate(length);
        while (buf.hasRemaining())
            if (c.read(buf,offset+buf.position())<=0) throw new IOException("Truncated provisioning image");
        return buf.array();
    }
    static String sha(Path p) throws IOException {
        if (Files.isSymbolicLink(p) || !Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS) ||
                Files.size(p)!=BYTES) throw new IOException("Invalid provisioning image");
        MessageDigest h=digest();
        try (InputStream in=Files.newInputStream(p)) {
            byte[] b=new byte[65536]; for(int n;(n=in.read(b))!=-1;) h.update(b,0,n);
        }
        return hex(h.digest());
    }
    private static MessageDigest digest() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException e) { throw new AssertionError(e); }
    }
    private static byte[] hexBytes(String text) {
        byte[] result=new byte[text.length()/2];
        for(int i=0;i<result.length;i++) result[i]=(byte)Integer.parseInt(text.substring(2*i,2*i+2),16);
        return result;
    }
    private static String hex(byte[] bytes) {
        StringBuilder b=new StringBuilder(bytes.length*2);
        for(byte v:bytes) { b.append(Character.forDigit((v>>4)&15,16)); b.append(Character.forDigit(v&15,16)); }
        return b.toString();
    }
}
