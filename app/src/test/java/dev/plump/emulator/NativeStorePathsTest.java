package dev.plump.emulator;
import java.io.IOException;
import java.nio.file.*;
import org.junit.Test;
import org.junit.Rule;
import org.junit.rules.TemporaryFolder;
import static org.junit.Assert.*;
public final class NativeStorePathsTest {
    @Rule public final TemporaryFolder temp=new TemporaryFolder();
    @Test public void realCoreDirectoryCanBePreparedAndReverified() throws Exception {
        Path r=temp.newFolder("data").toPath(),dir=r.resolve("nds-system");NativeStorePaths.prepare(r,dir);
        Files.write(dir.resolve("settings"),new byte[]{1});NativeStorePaths.require(r,dir);
    }
    @Test public void linkedAndReplacedRuntimeDirectoriesAreNotPassedToCore() throws Exception {
        Path r=temp.newFolder("data").toPath(),foreign=temp.newFolder("elsewhere").toPath(),dir=r.resolve("nds-system");
        Files.createSymbolicLink(dir,foreign);refusal(()->NativeStorePaths.prepare(r,dir));
        Files.delete(dir);Files.createDirectory(dir);NativeStorePaths.require(r,dir);
        Files.createSymbolicLink(dir.resolve("redirect"),foreign);refusal(()->NativeStorePaths.require(r,dir));
        assertEquals(0,foreign.toFile().list().length);
    }
    @Test public void foreignDirectoryAndUnknownIntermediateRefused() throws Exception {
        Path r=temp.newFolder("data").toPath(),foreign=temp.newFolder("other").toPath();
        refusal(()->NativeStorePaths.require(r,foreign));refusal(()->NativeStorePaths.prepare(r,r.resolve("absent/dir")));
        assertFalse(Files.exists(r.resolve("absent")));
    }
    @Test public void ordinarySessionsDoNotReadOrPublishThroughALinkedReceiptDirectory() throws Exception {
        Path r=temp.newFolder("storage").toPath(),foreign=temp.newFolder("foreign").toPath(),receipts=r.resolve("session-receipts");
        SessionReceiptStore store=new SessionReceiptStore(receipts,SessionReceiptStore.NO_FAULTS,null,r);
        String game="aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
        Files.createSymbolicLink(receipts,foreign);
        assertTrue(store.read(SessionReceiptStore.Console.GBA,game).corrupt);
        refusal(()->store.publish(SessionReceiptStore.Console.GBA,game,SessionReceiptStore.State.PAUSED));
        assertEquals(0,foreign.toFile().list().length);
    }
    interface Operation {void run() throws IOException;}
    static void refusal(Operation f)throws Exception{try{f.run();fail("native route admitted");}catch(IOException expected){}}
}
