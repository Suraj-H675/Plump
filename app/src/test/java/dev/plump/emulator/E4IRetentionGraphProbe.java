package dev.plump.emulator;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.UUID;

/** Host-only graph construction using the existing real store and backup APIs. */
public final class E4IRetentionGraphProbe {
    private static final String CORE = "55035f7f0e471e6816264eac2481c493682da2812fa724623a3b0c8a77b3373d";
    private static final CheckpointStore.Identity ID = new CheckpointStore.Identity(
            "ds", E3DiagnosticFatRecord.ROM_SHA256, "melondsds-libretro",
            "16f127dbb587a73371827ce79689c5d237c4b59b",
            "f394adbacb5722ee97c1b37c8064da9a25818310", CORE, "x86_64", 1);
    private static final long BYTES = VirtualSdFat16Validator.IMAGE_BYTES;

    public static void main(String[] args) throws Exception {
        if (args.length == 2 && "--hold-lock".equals(args[0])) {
            Path lock=owned(args[1]);
            if (!"ACTIVE.lock".equals(lock.getFileName().toString()) || !Files.isRegularFile(lock))
                throw new IOException("Expected existing owned writer lock");
            try (FileChannel c=FileChannel.open(lock,StandardOpenOption.WRITE);
                 var lease=c.tryLock()) {
                if(lease==null) throw new IOException("Lock busy");
                System.out.println("JAVA_WRITER_LOCK_HELD"); System.out.flush();
                System.in.read();
            }
            return;
        }
        if (args.length == 3 && "--verify-counter".equals(args[0])) {
            var record=E3DiagnosticFatRecord.read(owned(args[1]),true);
            if(record.counter!=Long.parseLong(args[2]) || record.previous!=record.counter-1)
                throw new IOException("Guest counter mismatch");
            System.out.println("PASS_E4I_GUEST_COUNTER "+record.counter);
            return;
        }
        if (args.length == 3 && ("--advance-sparse".equals(args[0]) || "--measure-dense".equals(args[0]))) {
            Path root=owned(args[1]), output=owned(args[2]);
            if(Files.exists(output) || output.startsWith(root) || root.startsWith(output))
                throw new IOException("Fresh disjoint result root required");
            Files.createDirectory(output);
            Path core=Path.of("app/build/p4-e4f-candidate/host-build-isolated/src/libretro/melondsds_libretro.so").toAbsolutePath();
            Path rom=Path.of("app/build/p4-e1-b/rom-alpha/plump_e1b_alpha.nds").toAbsolutePath();
            if(!CORE.equals(hash(core))) throw new IOException("Core pin changed");
            var canonical=store(root.resolve("canonical"),"canonical");
            var base=canonical.currentForWrite();
            if(base.sequence!=13 || E3DiagnosticFatRecord.read(base.imageFile,true).counter!=12)
                throw new IOException("Unexpected sparse HEAD");
            var ioBefore=linuxIo();
            long start=System.nanoTime();
            var next=VirtualSdRealCoreProbe.runAndCommit(canonical,base,core,rom,
                    Path.of(System.getenv("PLUMP_E2_PYTHON")),output,13);
            long elapsed=(System.nanoTime()-start)/1000000;
            var ioAfter=linuxIo();
            System.out.println("E4I_STORE_TRANSACTION_MS="+elapsed);
            for(String k:ioBefore.keySet())
                System.out.println("E4I_PROC_IO "+k+"="+(ioAfter.get(k)-ioBefore.get(k)));
            if(next.sequence!=14 || E3DiagnosticFatRecord.read(next.imageFile,true).counter!=13 ||
                    !base.id.equals(next.parentGenerationId) || !base.imageSha256.equals(hash(base.imageFile)) ||
                    !next.id.equals(canonical.currentForWrite().id))
                throw new IOException("Sparse source did not preserve authority");
            System.out.println(("--advance-sparse".equals(args[0])?
                    "PASS_E4I_SPARSE_REAL_STORE":"PASS_E4I_DENSE_IO_MEASUREMENT")+
                    " seq=14 counter=13 sha256="+next.imageSha256);
            return;
        }
        if (args.length != 2) throw new IllegalArgumentException("FRESH_GAME_COPY HISTORICAL_GENERATION_ID");
        Path root = owned(args[0]);
        if (Files.exists(root.resolve("branches")) ||
                Files.exists(root.resolve("exports")))
            throw new IOException("E4I requires fresh disposable canonical copy");
        String parentId = UUID.fromString(args[1]).toString();
        var canonical = store(root.resolve("canonical"), "canonical");
        var current = canonical.currentForWrite();
        if (current.sequence != 13) throw new IOException("Expected twelve real saves");
        Path historical = root.resolve("canonical/generations/gen-"+parentId)
                .resolve(VirtualSdGenerationStore.IMAGE_RELATIVE);
        if (E3DiagnosticFatRecord.read(historical,true).counter != 4)
            throw new IOException("Expected historical counter 4");
        String branchId = UUID.randomUUID().toString();
        var branch = store(root.resolve("branches/branch-"+branchId),branchId);
        var fork = branch.initialize(historical,"canonical",parentId);
        var backupStore = new VirtualSdBackupStore(root.resolve("exports"),E4IRetentionGraphProbe::sync,
                new VirtualSdFat16Validator(),BYTES,VirtualSdBackupStore.NO_FAULT);
        var snapshot = backupStore.export(branch,ID,branchId);
        String restoredId = UUID.randomUUID().toString();
        var restored = backupStore.restoreIntoNewBranch(snapshot.directory,ID,restoredId,
                store(root.resolve("branches/branch-"+restoredId),restoredId));
        if (!fork.imageSha256.equals(restored.imageSha256) ||
                !current.id.equals(canonical.currentForWrite().id) ||
                !fork.id.equals(restored.parentGenerationId))
            throw new IOException("Branch/backup changed authority");
        System.out.println("PASS_E4I_GRAPH parent="+parentId+" fork="+branchId+":"+fork.id+
                " backup="+snapshot.id+" restored="+restoredId+":"+restored.id+
                " canonical="+current.id);
    }

    private static Path owned(String input) throws IOException {
        Path root=Path.of(input).toAbsolutePath().normalize();
        Path scope=Path.of("app/build/p4-e4i").toAbsolutePath().normalize();
        if(!root.startsWith(scope) || root.equals(scope))
            throw new IOException("Not an E4I-owned path");
        for(Path p=root;p!=null;p=p.getParent())
            if(Files.isSymbolicLink(p)) throw new IOException("Linked E4I path");
        return root;
    }
    private static String hash(Path path) throws Exception {
        var digest=java.security.MessageDigest.getInstance("SHA-256");
        try(var stream=Files.newInputStream(path)) {
            byte[] b=new byte[65536];
            for(int n;(n=stream.read(b))!=-1;) digest.update(b,0,n);
        }
        return java.util.HexFormat.of().formatHex(digest.digest());
    }
    private static java.util.Map<String,Long> linuxIo() throws IOException {
        var fields=new java.util.TreeMap<String,Long>();
        for(String line:Files.readAllLines(Path.of("/proc/self/io"))) {
            String[] part=line.split(": ",2);
            if(part.length!=2) throw new IOException("Unexpected Linux I/O accounting");
            fields.put(part[0],Long.parseLong(part[1]));
        }
        if(!fields.keySet().containsAll(java.util.Set.of("rchar","wchar","read_bytes","write_bytes")))
            throw new IOException("Missing Linux I/O counters");
        return fields;
    }

    private static VirtualSdGenerationStore store(Path root,String branch) {
        return new VirtualSdGenerationStore(root,ID,branch,BYTES,E4IRetentionGraphProbe::sync,
                new VirtualSdFat16Validator(),p->{});
    }
    private static void sync(Path directory) throws IOException {
        try (FileChannel c=FileChannel.open(directory,StandardOpenOption.READ)) { c.force(true); }
    }
}
