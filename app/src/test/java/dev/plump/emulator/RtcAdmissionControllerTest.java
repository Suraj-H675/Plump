package dev.plump.emulator;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import java.io.IOException;
import java.nio.file.*;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;
import static org.junit.Assert.*;

/** Pure admission ordering tests; FakeLease does not claim an OS file lock. */
public class RtcAdmissionControllerTest {
    @Rule public TemporaryFolder temp=new TemporaryFolder();
    static final String CORE="9356f6c2c54b9788f0c5da625897f4ec9ab1963bbbd7391a24e903ee1c1f881a";
    static final String ROM="f30cc1c93cde8bee2bb22dd7fdf3352dd6439db8882fe99ce322d55440622cb8";
    static final String OTHER="e99c94b1fa5dc9f5f7f65f52c48dce02c7cd4060018e69afe36e40947fa80939";
    private static final RtcSaveJournal.OwnerGuard OWNER=()->{};
    private Path root() throws IOException {return temp.newFolder().toPath().toAbsolutePath().normalize();}
    private RtcAdmissionController.Binding binding(long generation) throws IOException {
        return new RtcAdmissionController.Binding(this,generation,CORE,ROM);
    }
    private static RtcAdmissionController.Snapshot fresh() {
        return new RtcAdmissionController.Snapshot(0,"-");
    }
    private static class FakeLease implements RtcAdmissionController.Lease {
        RtcAdmissionController.Binding bound;
        boolean frozen,released;
        int rebinds;
        FakeLease(RtcAdmissionController.Binding b){bound=b;}
        public void require(RtcAdmissionController.Binding b,RtcSaveJournal.OwnerGuard owner)throws IOException {
            if(frozen || released || !bound.same(b))throw new IOException("fake stale");
            owner.require();
        }
        public void rebind(RtcAdmissionController.Binding old,RtcAdmissionController.Binding next,
                           RtcSaveJournal.OwnerGuard a,RtcSaveJournal.OwnerGuard b)throws IOException {
            require(old,a);b.require();bound=next;rebinds++;
        }
        public void release(RtcAdmissionController.Binding b,RtcSaveJournal.OwnerGuard owner)throws IOException {
            require(b,owner);released=true;
        }
        public void freeze(){frozen=true;}
    }
    @Test public void badInitialPreflightNeverReservesOrStopsEvenWithoutIncumbent() throws Exception {
        List<String> calls=new ArrayList<>();
        RtcAdmissionController controller=new RtcAdmissionController(root(),
                (r,b,f)->{calls.add("inspect");throw new IOException("bad history");},
                (r,b,o)->{calls.add("acquire");return new FakeLease(b);});
        assertThrows(IOException.class,()->controller.admit(binding(1),true,
                ()->calls.add("reserve"),null,null,()->{calls.add("retire");return null;}));
        assertEquals(List.of("inspect"),calls);
    }
    @Test public void recheckChangedBindingReleasesNewLeaseBeforeRetirement() throws Exception {
        int[] reads={0};FakeLease[] made={null};boolean[] retired={false};
        RtcAdmissionController controller=new RtcAdmissionController(root(),
                (r,b,f)->reads[0]++==0?fresh():new RtcAdmissionController.Snapshot(1,"changed"),
                (r,b,o)->made[0]=new FakeLease(b));
        assertThrows(IOException.class,()->controller.admit(binding(1),true,OWNER,null,null,()->{retired[0]=true;return null;}));
        assertEquals(2,reads[0]);assertFalse(retired[0]);assertTrue(made[0].released);
        assertFalse(controller.frozen());
    }
    @Test public void successorReusesLeaseAndRetiresBeforeRebind() throws Exception {
        int[] acquired={0},reads={0};FakeLease[] made={null};
        RtcAdmissionController controller=new RtcAdmissionController(root(),
                (r,b,f)->{reads[0]++;return fresh();},
                (r,b,o)->{acquired[0]++;return made[0]=new FakeLease(b);});
        RtcAdmissionController.Binding old=binding(1),next=binding(2);
        controller.admit(old,true,OWNER,null,null,null);
        controller.admit(next,true,OWNER,old,OWNER,()->{
            assertEquals(5,reads[0]);assertTrue(made[0].bound.same(old));
            assertEquals(0,made[0].rebinds);
            return fresh();
        });
        assertEquals(1,acquired[0]);assertEquals(1,made[0].rebinds);
        assertThrows(IOException.class,()->controller.requireHeld(old,OWNER));
        controller.requireHeld(next,OWNER);
        controller.releaseAfterRetirement(next,OWNER);assertTrue(made[0].released);
    }
    @Test public void uncertainRetirementFreezesCustodyAndStaleNeverStops() throws Exception {
        FakeLease[] made={null};
        RtcAdmissionController controller=new RtcAdmissionController(root(),(r,b,f)->fresh(),
                (r,b,o)->made[0]=new FakeLease(b));
        RtcAdmissionController.Binding old=binding(1),next=binding(2);
        controller.admit(old,true,OWNER,null,null,null);
        assertThrows(IOException.class,()->controller.admit(next,true,OWNER,binding(3),OWNER,
                ()->{throw new AssertionError("stale callback");}));
        assertFalse(controller.frozen());
        assertThrows(IOException.class,()->controller.admit(next,true,OWNER,old,OWNER,
                ()->{throw new IOException("uncertain");}));
        assertTrue(controller.frozen());assertTrue(made[0].frozen);
        assertFalse(made[0].released);assertTrue(made[0].bound.same(old));
        assertThrows(IOException.class,()->controller.releaseAfterRetirement(old,OWNER));
    }
    private static byte[] pair() {
        byte[] bytes=new byte[RtcSavePair.PAIR];
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).putLong(32768+40,1700000000L);
        return bytes;
    }
    @Test public void actualHistoryPreflightNeverCreatesAndRefusesOtherCore() throws Exception {
        Path root=root();
        assertThrows(IOException.class,()->RtcAdmissionHistory.inspect(root,binding(1),false));
        assertEquals(0,RtcAdmissionHistory.inspect(root,binding(1),true).generation);
        assertFalse(Files.exists(root.resolve("rtc-native-saves")));
        RtcSaveJournal.open(root,OTHER,ROM,true,OWNER,ignored->{},ignored->{}).publish(pair());
        assertThrows(IOException.class,()->RtcAdmissionHistory.inspect(root,binding(1),true));
        assertFalse(Files.exists(root.resolve("rtc-native-saves").resolve(CORE)));
    }
    @Test public void actualReadOnlyExistingHistoryAndMissingReceiptRefuse() throws Exception {
        Path root=root();
        RtcSaveJournal.open(root,CORE,ROM,true,OWNER,ignored->{},ignored->{}).publish(pair());
        RtcAdmissionController.Snapshot found=RtcAdmissionHistory.inspect(root,binding(1),false);
        assertEquals(1,found.generation);
        assertTrue(found.digest.matches("[0-9a-f]{64}"));
        Path history=root.resolve("rtc-native-saves").resolve(CORE).resolve(ROM+".history");
        Files.delete(history);
        assertThrows(IOException.class,()->RtcAdmissionHistory.inspect(root,binding(1),true));
        assertTrue(Files.isRegularFile(history.resolveSibling(ROM+".1.sav")));
    }
    @Test public void sameRomRetirementReturnsExactOwnedNextGeneration()throws Exception{
        Path root=root();
        RtcSaveJournal journal=RtcSaveJournal.open(root,CORE,ROM,true,OWNER,ignored->{},ignored->{});
        journal.publish(pair());
        RtcAdmissionController controller=new RtcAdmissionController(root,RtcAdmissionHistory::inspect,
                (r,b,o)->new FakeLease(b));
        RtcAdmissionController.Binding old=binding(1),next=binding(2);
        assertEquals(1,controller.admit(old,false,OWNER,null,null,null).generation);
        RtcAdmissionController.Snapshot result=controller.admit(next,false,OWNER,old,OWNER,()->{
            byte[] nextPair=pair();nextPair[0]=19;
            journal.publish(nextPair);
            return RtcAdmissionHistory.inspect(root,old,false);
        });
        assertEquals(2,result.generation);
        assertTrue(result.same(RtcAdmissionHistory.inspect(root,next,false)));
        assertEquals(19,RtcSaveJournal.open(root,CORE,ROM,false,OWNER,ignored->{},ignored->{}).currentPair()[0]);
    }
    @Test public void changedDifferentCandidateOrUnverifiedOwnedPublicationFreezes()throws Exception{
        RtcAdmissionController.Snapshot[] snap={fresh()};FakeLease[] made={null};
        RtcAdmissionController controller=new RtcAdmissionController(root(),(r,b,f)->snap[0],
                (r,b,o)->made[0]=new FakeLease(b));
        RtcAdmissionController.Binding old=binding(1);
        controller.admit(old,true,OWNER,null,null,null);
        RtcAdmissionController.Binding different=new RtcAdmissionController.Binding(this,2,CORE,OTHER);
        assertThrows(IOException.class,()->controller.admit(different,true,OWNER,old,OWNER,()->{
            snap[0]=new RtcAdmissionController.Snapshot(1,"unexpected");return null;
        }));
        assertTrue(controller.frozen());assertTrue(made[0].bound.same(old));assertFalse(made[0].released);

        snap[0]=fresh();
        RtcAdmissionController same=new RtcAdmissionController(root(),(r,b,f)->snap[0],
                (r,b,o)->made[0]=new FakeLease(b));
        same.admit(old,true,OWNER,null,null,null);
        assertThrows(IOException.class,()->same.admit(binding(2),true,OWNER,old,OWNER,()->{
            snap[0]=new RtcAdmissionController.Snapshot(1,"new");return fresh(); // wrong owned receipt
        }));
        assertTrue(same.frozen());assertFalse(made[0].released);
    }
    @Test public void uncheckedRecheckFailureReleasesFreshOrFreezesIncumbent()throws Exception{
        int[] reads={0};FakeLease[] made={null};
        RtcAdmissionController freshAttempt=new RtcAdmissionController(root(),(r,b,f)->{
            if(++reads[0]==2)throw new IllegalStateException("synthetic");return fresh();
        },(r,b,o)->made[0]=new FakeLease(b));
        assertThrows(IllegalStateException.class,()->freshAttempt.admit(binding(1),true,OWNER,null,null,null));
        assertTrue(made[0].released);assertFalse(freshAttempt.frozen());
        reads[0]=0;
        RtcAdmissionController incumbent=new RtcAdmissionController(root(),(r,b,f)->{
            if(++reads[0]==5)throw new IllegalStateException("synthetic");return fresh();
        },(r,b,o)->made[0]=new FakeLease(b));
        RtcAdmissionController.Binding old=binding(1);
        incumbent.admit(old,true,OWNER,null,null,null);
        assertThrows(IllegalStateException.class,()->incumbent.admit(binding(2),true,OWNER,old,OWNER,
                ()->{throw new AssertionError("retirement must not run");}));
        assertTrue(incumbent.frozen());assertFalse(made[0].released);
    }
}
