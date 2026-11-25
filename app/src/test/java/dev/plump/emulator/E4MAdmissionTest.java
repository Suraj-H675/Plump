package dev.plump.emulator;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import static org.junit.Assert.*;

public final class E4MAdmissionTest {
    @Rule public final TemporaryFolder temp=new TemporaryFolder();

    @Test public void exactImportIdentityAndNativeMetadataMustAgree()throws Exception{
        byte[] rom=new byte[4097];
        E4MAdmission admitted=E4MAdmission.fromNative(rom,new int[]{E4MAdmission.DLDI,0,8192});
        assertFalse(admitted.sd()); // capability != authorization
        admitted.requireRom(rom);
        rom[64]=1;
        assertThrows(IOException.class,()->admitted.requireRom(rom));
        assertThrows(IOException.class,()->E4MAdmission.fromNative(rom,new int[]{3,8192,8192}));
        assertThrows(IOException.class,()->E4MAdmission.fromNative(rom,new int[]{1,8192,16384}));
        assertThrows(IOException.class,()->E4MAdmission.fromNative(rom,new int[]{0,0,8192}));
        assertThrows(IOException.class,()->E4MAdmission.fromNative(new byte[12],new int[]{2,0,4096}));
        E4MAdmission cart=E4MAdmission.fromNative(rom,new int[]{1,8192,8192});
        assertThrows(IOException.class,()->cart.withSd(rom));
    }
    @Test public void conflictingStorageEvidenceNeverSwitchesRoutes()throws Exception{
        Path files=temp.newFolder().toPath(),sd=Files.createDirectory(files.resolve("e4-only"));
        String a="a".repeat(64),b="b".repeat(64);
        E4MAdmission.requireRoute(files,a,false);E4MAdmission.requireRoute(files,a,true);
        Files.createDirectories(sd.resolve("rom-"+a).resolve("canonical"));
        E4MAdmission.requireRoute(files,a,true);
        assertThrows(IOException.class,()->E4MAdmission.requireRoute(files,a,false));
        Path selectors=Files.createDirectory(files.resolve("active-timelines"));
        Path conflict=Files.createFile(selectors.resolve("ds-"+b+".0.timeline"));
        E4MAdmission.requireRoute(files,b,false);
        assertThrows(IOException.class,()->E4MAdmission.requireRoute(files,b,true));
        assertTrue(Files.exists(conflict));
        Path promotions=Files.createDirectories(selectors.resolve("native-save-promotions/ds-"+a));
        assertThrows(IOException.class,()->E4MAdmission.requireRoute(files,a,true));
        assertTrue(Files.exists(promotions));
    }
    @Test public void recognizedCheckpointHistoryDoesNotBlockCartridgeColdReopen()throws Exception{
        Path files=temp.newFolder().toPath();
        String rom="a".repeat(64);
        CheckpointStore.Identity identity=new CheckpointStore.Identity("ds",rom,"melonds-libretro-ds",
                DsCheckpointPair.REVISION,DsCheckpointPair.FRONTEND,DsCheckpointPair.HOST_CORE,"x86_64",1);
        CheckpointStore store=new CheckpointStore(files.resolve("checkpoints"));
        // Legacy record is used only as route evidence, never as an E4P restorable pair.
        store.create(identity,CheckpointStore.Capture.supported(1,new byte[]{1},new byte[]{2}),CheckpointStore.Kind.MANUAL);
        E4MAdmission.requireRoute(files,rom,false);
        assertThrows(IOException.class,()->E4MAdmission.requireRoute(files,rom,true));
        E4MAdmission.requireRoute(files,"b".repeat(64),true);
        Files.createDirectory(files.resolve("checkpoints/.pending-"+java.util.UUID.randomUUID()));
        E4MAdmission.requireRoute(files,rom,false);
        assertThrows(IOException.class,()->E4MAdmission.requireRoute(files,"b".repeat(64),true));
    }

    @Test public void newSdAdmissionCountsSeedAndBothConcurrentImages()throws Exception{
        Path root=temp.newFolder().toPath();
        String sha="a".repeat(64);
        assertEquals(3,E4MAdmission.prospectiveSdImages(root,sha));
        Files.createFile(root.resolve("seed.img"));
        assertEquals(2,E4MAdmission.prospectiveSdImages(root,sha));
        Path branch=Files.createDirectories(root.resolve("rom-"+sha).resolve("canonical"));
        Files.createFile(branch.resolve("HEAD.0"));
        assertEquals(1,E4MAdmission.prospectiveSdImages(root,sha));
    }
    @Test public void freshRouteCannotAllocateWhenThreeImagePeakExceedsBudget()throws Exception{
        Path files=temp.newFolder().toPath();
        Path root=Files.createDirectory(files.resolve("e4-only"));
        long image=128L*1024*1024;
        String sha="a".repeat(64);
        StorageOwnership owner=new StorageOwnership(files,2*image,0,p->Long.MAX_VALUE,p->Long.MAX_VALUE,p->0L);
        assertThrows(IOException.class,()->owner.run(VirtualSdGenerationStore.NO_CANCELLATION,()->{
            owner.require(E4MAdmission.prospectiveSdImages(root,sha)*image);
            Files.createFile(root.resolve("seed.img"));
            return null;
        }));
        assertFalse(Files.exists(root.resolve("seed.img")));
        assertFalse(Files.exists(root.resolve("rom-"+sha)));
    }
    @Test public void symlinkAndUnresolvedHistoricalDependenciesFailClosed()throws Exception{
        Path files=temp.newFolder().toPath();
        String sha="a".repeat(64);
        Path history=Files.createDirectory(files.resolve("historical-branches"));
        Files.createFile(history.resolve("unknown"));
        assertThrows(IOException.class,()->E4MAdmission.requireRoute(files,sha,true));
        assertThrows(IOException.class,()->E4MAdmission.requireRoute(files,sha,false));
        Path other=temp.newFolder().toPath(),sd=Files.createDirectory(other.resolve("e4-only"));
        Files.createSymbolicLink(sd.resolve("rom-"+sha),history);
        assertThrows(IOException.class,()->E4MAdmission.requireRoute(other,sha,false));
    }
}
