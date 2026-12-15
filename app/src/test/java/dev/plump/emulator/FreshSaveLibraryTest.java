package dev.plump.emulator;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import static org.junit.Assert.*;

public final class FreshSaveLibraryTest {
    @Rule public final TemporaryFolder temp = new TemporaryFolder();
    static final String G = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
            D = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";
    Path files, noBackup;
    void setup() throws IOException {
        Path app=temp.newFolder("app").toPath();
        files=Files.createDirectory(app.resolve("files")); noBackup=Files.createDirectory(app.resolve("no_backup"));
    }
    FreshSaveLibrary gate(long installed,long updated,String ds,FreshSaveLibrary.Sync sync) throws IOException {
        return new FreshSaveLibrary(files,noBackup,"dev.plump.example",installed,updated,G,ds,sync);
    }
    FreshSaveLibrary fresh() throws IOException { return gate(10,10,D,p->{}); }
    interface Operation { void run() throws Exception; }
    void denies(Operation op) throws Exception {
        try { op.run(); fail("Expected a preservation refusal"); }
        catch (FreshSaveLibrary.NewLibrary wrong) { fail("Must not offer enrollment here"); }
        catch (IOException expected) { assertNotNull(expected.getMessage()); }
    }
    @Test public void firstUseRequiresChoiceAndDoesNotCreateAnyEntry() throws Exception {
        setup(); try { fresh().open();fail("Expected explicit creation"); }catch(FreshSaveLibrary.NewLibrary ok){}
        assertEquals(0,noBackup.toFile().list().length);assertEquals(0,files.toFile().list().length);
    }
    @Test public void sameInstallKeepsSameScopeAcrossProcessesAndRoutineAppUpdate() throws Exception {
        setup(); Path root=fresh().create(); Path save=root.resolve("fixture");Files.write(save,new byte[]{9});
        assertEquals(root,gate(10,55,D,p->{}).open());assertEquals(root,fresh().create());
        assertArrayEquals(new byte[]{9},Files.readAllBytes(save));assertEquals(0,files.toFile().list().length);
    }
    @Test public void backwardsUpdateClockReopensOnlyMatchingDurableLibrary() throws Exception {
        setup();
        Path root=fresh().create(), cohort=root.getParent(), marker=cohort.resolve("created");
        byte[] enrolled=Files.readAllBytes(marker);
        Path save=Files.write(root.resolve("fixture"),new byte[]{9,3,7});
        List<Path> synced=new ArrayList<>();
        assertEquals(root,gate(10,9,D,p->synced.add(p)).open());
        assertEquals(List.of(cohort,noBackup),synced);
        assertArrayEquals(enrolled,Files.readAllBytes(marker));
        assertArrayEquals(new byte[]{9,3,7},Files.readAllBytes(save));

        denies(()->gate(11,9,D,p->fail("foreign install reached directory sync")).open());
        denies(()->gate(10,9,G,p->fail("foreign core reached directory sync")).open());
        denies(()->gate(10,0,D,p->fail("invalid time reached directory sync")).open());
        denies(()->gate(10,9,D,p->{if(p.equals(noBackup))throw new IOException("sync failed");}).open());
        assertArrayEquals(enrolled,Files.readAllBytes(marker));
        assertArrayEquals(new byte[]{9,3,7},Files.readAllBytes(save));
        assertEquals(0,files.toFile().list().length);

        byte[] damaged=enrolled.clone();
        damaged[0]^=1;
        Files.write(marker,damaged);
        denies(()->gate(10,9,D,p->fail("corrupt marker reached directory sync")).create());
        assertArrayEquals(damaged,Files.readAllBytes(marker));
        assertArrayEquals(new byte[]{9,3,7},Files.readAllBytes(save));
    }
    @Test public void backwardsUpdateClockCannotEnrollAnEmptyLibrary() throws Exception {
        setup();
        denies(()->gate(10,9,D,p->fail("updated app reached enrollment sync")).open());
        denies(()->gate(10,9,D,p->fail("updated app reached enrollment sync")).create());
        assertEquals(0,noBackup.toFile().list().length);
        assertEquals(0,files.toFile().list().length);
    }
    @Test public void anUnenrolledOrdinaryUpdateCannotStartEvenWithEmptyOldFolders() throws Exception {
        setup();denies(()->gate(10,55,D,p->{}).create());assertEquals(0,noBackup.toFile().list().length);
    }
    @Test public void aDifferentGamesOldSavePreventsEnrollmentWithoutModifyingBytes() throws Exception {
        setup();Path dir=Files.createDirectories(files.resolve("nds-native-saves/other-game"));
        Path other=Files.write(dir.resolve(".pending"),new byte[]{1,2,3});
        denies(()->fresh().open());denies(()->fresh().create());
        assertArrayEquals(new byte[]{1,2,3},Files.readAllBytes(other));assertEquals(0,noBackup.toFile().list().length);
    }
    @Test public void restoredOldFolderAfterEnrollmentNeverBecomesTheActiveLibrary() throws Exception {
        setup();Path root=fresh().create(),current=Files.write(root.resolve("live"),new byte[]{7});
        Path restored=Files.write(files.resolve("orphan"),new byte[]{8});
        denies(()->fresh().open());assertArrayEquals(new byte[]{7},Files.readAllBytes(current));
        assertArrayEquals(new byte[]{8},Files.readAllBytes(restored));
    }
    @Test public void foreignIncarnationCoreOrExtraContentCannotClaimExistingCohort() throws Exception {
        setup();fresh().create();denies(()->gate(22,22,D,p->{}).open());denies(()->gate(10,10,G,p->{}).create());
        Files.createFile(noBackup.resolve("unknown"));denies(()->fresh().open());
    }
    @Test public void interruptedCreationWithoutMarkerNeverRepairsItself() throws Exception {
        setup();AtomicBoolean failed=new AtomicBoolean();
        denies(()->gate(10,10,D,p->{if(failed.compareAndSet(false,true))throw new IOException("power cut");}).create());
        denies(()->fresh().create());assertFalse(Files.exists(noBackup.resolve("plump-library-v1/created")));
    }
    @Test public void fullyWrittenButUnforcedMarkerCannotAdmitOnRestart() throws Exception {
        setup();
        FreshSaveLibrary.Sync fault=new FreshSaveLibrary.Sync() {
            @Override public void directory(Path path) { }
            @Override public void file(java.nio.channels.FileChannel file) throws IOException {
                assertTrue(file.size()>0);
                throw new IOException("marker content sync failed");
            }
        };
        denies(()->gate(10,10,D,fault).create());
        Path cohort=noBackup.resolve("plump-library-v1");
        assertTrue(Files.size(cohort.resolve("created.pending"))>0);
        assertFalse(Files.exists(cohort.resolve("created")));
        denies(()->fresh().open());denies(()->fresh().create());
        assertFalse(Files.exists(cohort.resolve("created")));
    }
    @Test public void visibleMarkerAfterFailedFinalSyncIsNotYetAdmission() throws Exception {
        setup();AtomicBoolean failFinal=new AtomicBoolean(true);
        FreshSaveLibrary g=gate(10,10,D,path->{if(path.getFileName().toString().equals("plump-library-v1") && failFinal.get())
            throw new IOException("scope entry sync failed");});
        denies(()->g.create());assertTrue(Files.isRegularFile(noBackup.resolve("plump-library-v1/created")));
        denies(()->g.open());failFinal.set(false);assertTrue(Files.isDirectory(g.open()));
    }
    @Test public void corruptMissingOrLinkedMarkerNeverOverwritten() throws Exception {
        setup();Path root=fresh().create();Path marker=root.getParent().resolve("created");
        Files.write(marker,new byte[]{8,9});denies(()->fresh().create());assertArrayEquals(new byte[]{8,9},Files.readAllBytes(marker));
        Files.delete(marker);denies(()->fresh().create());Path elsewhere=Files.write(temp.newFile("external").toPath(),new byte[]{5});
        Files.createSymbolicLink(marker,elsewhere);denies(()->fresh().create());assertArrayEquals(new byte[]{5},Files.readAllBytes(elsewhere));
    }
    @Test public void linkedStoreOrEnvelopeDoesNotRedirectWrites() throws Exception {
        setup();Path root=fresh().create(),out=temp.newFolder("other").toPath();Files.delete(root);Files.createSymbolicLink(root,out);
        denies(()->fresh().create());assertEquals(0,out.toFile().list().length);
    }
}
