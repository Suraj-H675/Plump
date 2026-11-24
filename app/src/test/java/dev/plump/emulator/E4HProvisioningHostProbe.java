package dev.plump.emulator;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

/** Explicit host integration probe: genuine zero-frame core images, simulated receipt/fault boundaries. */
public final class E4HProvisioningHostProbe {
    private static final String CORE = "55035f7f0e471e6816264eac2481c493682da2812fa724623a3b0c8a77b3373d";
    private static final VirtualSdGenerationStore.TransactionControl NORMAL = VirtualSdGenerationStore.NO_CANCELLATION;
    private static final E4HProvisioning.Admission ADMIT = bytes -> { };
    private static Path root, seed, injected;
    private static byte[] rom;
    private static String sha = E4HProvisioning.INPUT_SHA;

    public static void main(String[] args) throws Exception {
        if (args.length != 4) throw new IllegalArgumentException("OUTPUT_ROOT SEED ROM GENUINE_INJECTED_IMAGE");
        root = Path.of(args[0]).toAbsolutePath().normalize();
        if (!root.startsWith(Path.of("app/build").toAbsolutePath().normalize()) || Files.exists(root))
            throw new IOException("Fresh ignored output required");
        Files.createDirectory(root);
        seed = Path.of(args[1]); rom = Files.readAllBytes(Path.of(args[2])); injected = Path.of(args[3]);
        String verified = E4HProvisioning.verify(seed, injected, sha);
        System.out.println("REAL_CORE_PROVISIONED_IMAGE_VERIFIED " + verified);
        reject("wrong-rom", (s,stage) -> initialize(s,stage, E3DiagnosticFatRecord.ROM_SHA256,
                E4HProvisioningHostProbe::copyReal, ADMIT,NORMAL));
        reject("capacity", (s,stage) -> initialize(s,stage,sha,E4HProvisioningHostProbe::copyReal,
                bytes -> { throw new IOException("simulated capacity denial"); }, NORMAL));
        reject("bad-close", (s,stage) -> initialize(s,stage,sha,(dir,bytes) -> {
            long[] r=copyReal(dir,bytes); r[20]=0; return r;
        },ADMIT,NORMAL));
        reject("guest-write", (s,stage) -> initialize(s,stage,sha,(dir,bytes) -> {
            long[] r=copyReal(dir,bytes); r[11]=1; return r;
        },ADMIT,NORMAL));
        reject("wrong-content", (s,stage) -> initialize(s,stage,sha,(dir,bytes) -> {
            long[] r=copyReal(dir,bytes); flip(dir.resolve(VirtualSdGenerationStore.IMAGE_RELATIVE), 280576); return r;
        },ADMIT,NORMAL));
        reject("unrelated-sector", (s,stage) -> initialize(s,stage,sha,(dir,bytes) -> {
            long[] r=copyReal(dir,bytes); flip(dir.resolve(VirtualSdGenerationStore.IMAGE_RELATIVE), 100000000); return r;
        },ADMIT,NORMAL));
        reject("sidecar", (s,stage) -> initialize(s,stage,sha,(dir,bytes) -> {
            long[] r=copyReal(dir,bytes); Files.createFile(dir.resolve("unexpected.idx")); return r;
        },ADMIT,NORMAL));
        AtomicBoolean cancelled = new AtomicBoolean();
        VirtualSdGenerationStore.TransactionControl cut = new VirtualSdGenerationStore.TransactionControl() {
            public void checkCancellation() throws IOException { if(cancelled.get()) throw new IOException("test interruption"); }
            public boolean authorizePublication(String id) { return !cancelled.get(); }
            public void publicationResolved(String id, VirtualSdGenerationStore.Outcome result) { }
        };
        reject("interrupted", (s,stage) -> initialize(s,stage,sha,(dir,bytes) -> {
            long[] r=copyReal(dir,bytes); cancelled.set(true); return r;
        },ADMIT,cut));
        reject("publication-capacity", (s,stage) -> {
            AtomicBoolean first=new AtomicBoolean(true);
            initialize(s,stage,sha,E4HProvisioningHostProbe::copyReal,bytes -> {
                if(!first.getAndSet(false)) throw new IOException("second allocation denied");
            },NORMAL);
        });
        Path success=Files.createDirectory(root.resolve("success"));
        VirtualSdGenerationStore store=store(success);
        var head=initialize(store,success,sha,E4HProvisioningHostProbe::copyReal,ADMIT,NORMAL);
        check(head.sequence==1 && verified.equals(head.imageSha256),"initial image identity");
        expectFailure(() -> initialize(store,success,sha,E4HProvisioningHostProbe::copyReal,ADMIT,NORMAL));
        check(store(success).currentForWrite().id.equals(head.id),"duplicate/ cold readback");
        var working=store.openSession();
        check(E4HProvisioning.sha(working.imageFile).equals(verified),"working readback");
        store.abort(working);
        check(store.currentForWrite().id.equals(head.id),"abort preserved authority");
        // Retry after a failed detached stage with a new owner/store; abandoned image is not authority.
        Path interrupted=root.resolve("interrupted");
        var retry=initialize(store(interrupted),interrupted,sha,E4HProvisioningHostProbe::copyReal,ADMIT,NORMAL);
        check(retry.sequence==1 && retry.imageSha256.equals(verified),"cold retry");
        // Test the store's expected-SHA contract independently of the provisioning validator.
        Path mismatch=Files.createDirectory(root.resolve("bootstrap-sha"));
        var mismatchStore=store(mismatch);
        var result=mismatchStore.initializeTransaction(injected,"none","none",UUID.randomUUID().toString(),
                NORMAL,E4HProvisioning.SEED_SHA);
        check(result.outcome!=VirtualSdGenerationStore.Outcome.COMMITTED &&
                mismatchStore.currentForWrite()==null,"wrong expected SHA not published");
        check(E4HProvisioning.sha(seed).equals(E4HProvisioning.SEED_SHA),"seed preserved");
        System.out.println("PASS_E4H_HOST_TRANSACTION_PROBE");
    }

    private interface Attempt { void run(VirtualSdGenerationStore s, Path stage) throws IOException; }
    private interface Action { void run() throws IOException; }
    private static void reject(String label, Attempt attempt) throws Exception {
        Path dir=Files.createDirectory(root.resolve(label));
        var s=store(dir);
        expectFailure(() -> attempt.run(s,dir));
        check(store(dir).currentForWrite()==null,label+" did not publish HEAD");
        System.out.println("REJECTED_NO_HEAD "+label);
    }
    private static void expectFailure(Action a) throws IOException {
        try { a.run(); } catch(IOException expected) { return; }
        throw new IOException("Expected failure");
    }
    private static void check(boolean condition,String message) throws IOException {
        if(!condition) throw new IOException(message);
    }
    private static VirtualSdGenerationStore store(Path dir) {
        var identity=new CheckpointStore.Identity("ds",sha,"melondsds-libretro",
                "16f127dbb587a73371827ce79689c5d237c4b59b","f394adbacb5722ee97c1b37c8064da9a25818310",
                CORE,"x86_64",1);
        return new VirtualSdGenerationStore(dir.resolve("canonical"),identity,"canonical",
                E4HProvisioning.BYTES,E4HProvisioningHostProbe::sync,new VirtualSdFat16Validator(),p -> { });
    }
    private static void sync(Path path) throws IOException {
        try(FileChannel ch=FileChannel.open(path,StandardOpenOption.READ)) { ch.force(true); }
    }
    private static VirtualSdGenerationStore.Generation initialize(VirtualSdGenerationStore s,Path dir,
            String sha,E4HProvisioning.NativeProvision nativeRun,E4HProvisioning.Admission admit,
            VirtualSdGenerationStore.TransactionControl control) throws IOException {
        return E4HProvisioning.initialize(s,dir,seed,sha,rom,nativeRun,admit,(p,n)->false,
                E4HProvisioningHostProbe::sync,control,System.out::println);
    }
    private static long[] copyReal(Path dir,byte[] bytes) throws IOException {
        // Replay the already produced genuine host-core image into the owned stage;
        // receipt is synthetic for the transaction-failure tests, not runtime proof.
        Path target=dir.resolve(VirtualSdGenerationStore.IMAGE_RELATIVE);
        Files.copy(injected,target,java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        long[] r=new long[22]; r[0]=1;r[1]=4;r[5]=E4HProvisioning.BYTES;r[6]=5;r[7]=260;
        for(int i=16;i<=21;i++) r[i]=1;
        return r;
    }
    private static void flip(Path p,long offset) throws IOException {
        try(FileChannel c=FileChannel.open(p,StandardOpenOption.READ,StandardOpenOption.WRITE)) {
            ByteBuffer b=ByteBuffer.allocate(1); check(c.read(b,offset)==1,"byte read");
            b.put(0,(byte)(b.get(0)^1)); b.flip(); c.write(b,offset);c.force(true);
        }
    }
}
