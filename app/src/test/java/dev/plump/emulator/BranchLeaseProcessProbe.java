package dev.plump.emulator;

import java.io.IOException;
import java.nio.file.Path;

/** Child JVM entry point; exercises the real store, never a mock lock. */
public final class BranchLeaseProcessProbe {
    public static void main(String[] args) throws Exception {
        var store=store(Path.of(args[0]));
        try (var working=store.openSession()) {
            System.out.println("CHILD_STORE_ACQUIRED");
            System.out.flush();
            if (args.length>1 && "hold".equals(args[1])) System.in.read();
        } catch (IOException denied) {
            if (!denied.getMessage().contains("active writer")) throw denied;
            System.out.println("CHILD_STORE_DENIED");
        }
    }
    static VirtualSdGenerationStore store(Path root) {
        var id=new CheckpointStore.Identity("ds","a".repeat(64),"melondsds-libretro",
                "c".repeat(40),"d".repeat(40),"b".repeat(64),"x86_64",1);
        return new VirtualSdGenerationStore(root,id,"canonical",1024*1024,
                p->{},p->{},p->{});
    }
}
