package dev.plump.emulator;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.*;
import java.util.Arrays;
import static org.junit.Assert.*;

public final class RtcLifecycleReceiptTest {
    @Rule public TemporaryFolder temp=new TemporaryFolder();
    private static final String CORE="9356f6c2c54b9788f0c5da625897f4ec9ab1963bbbd7391a24e903ee1c1f881a";
    private static final String ROM="f30cc1c93cde8bee2bb22dd7fdf3352dd6439db8882fe99ce322d55440622cb8";
    private static final String OTHER="e99c94b1fa5dc9f5f7f65f52c48dce02c7cd4060018e69afe36e40947fa80939";
    private final class Fixture {
        final Path root=temp.newFolder().toPath().toAbsolutePath().normalize();
        boolean owner=true, legacy=false;
        GameSaveStore.WritePoint fault;
        final RtcSaveJournal.OwnerGuard guard=()->{if(!owner)throw new IOException("stale owner");};
        final RtcLifecycleReceipt.LegacyGuard history=()->{if(legacy)throw new IOException("legacy history");};
        Fixture() throws IOException {}
        RtcLifecycleReceipt open(boolean fresh) throws IOException {
            return RtcLifecycleReceipt.open(root,CORE,ROM,fresh,guard,history,ignored->{},
                    point->{if(point==fault)throw new IOException("injected");});
        }
        RtcSaveJournal journal(boolean fresh)throws IOException {
            return RtcSaveJournal.open(root,CORE,ROM,fresh,guard,ignored->{},ignored->{});
        }
        RtcLifecycleReceipt bootstrap()throws IOException {
            RtcLifecycleReceipt r=open(true);journal(true).publish(pair(255));r.bootstrap();return r;
        }
        Path dir(){return root.resolve("rtc-session-receipts").resolve(ROM);}
    }
    private static byte[] pair(int marker) {
        byte[] p=new byte[RtcSavePair.PAIR];
        Arrays.fill(p,0,RtcSavePair.SRAM,(byte)marker);
        ByteBuffer.wrap(p).order(ByteOrder.LITTLE_ENDIAN).putLong(RtcSavePair.SRAM+40,1700000000L);
        return p;
    }
    @Test public void bootstrapRunPauseCloseAndContinue()throws Exception {
        Fixture f=new Fixture();
        RtcLifecycleReceipt r=f.bootstrap();
        assertEquals(RtcLifecycleReceipt.State.PAUSED,r.current().state());
        assertEquals(1,r.current().pairGeneration());
        r.running(); assertEquals(RtcLifecycleReceipt.State.RUNNING,r.current().state());
        assertThrows(IOException.class,()->f.open(false));
        f.journal(false).publish(pair(90));
        r.paused();assertEquals(2,r.current().pairGeneration());
        r.closed();assertEquals(4,r.current().generation());
        RtcLifecycleReceipt again=f.open(false);
        assertEquals(r.current(),again.current());
        again.running();assertEquals(5,again.current().generation());
    }
    @Test public void interruptedBootstrapNeverBecomesFreshOrContinue()throws Exception {
        Fixture f=new Fixture();
        RtcLifecycleReceipt r=f.open(true);
        assertThrows(IOException.class,r::bootstrap);
        assertTrue(r.frozen()); assertFalse(Files.exists(f.dir()));
        f.journal(true).publish(pair(255));
        assertThrows(IOException.class,()->f.open(true));
        assertThrows(IOException.class,()->f.open(false));
    }
    @Test public void rejectsNonNeutralFreshPairAndStaleOwner()throws Exception {
        Fixture f=new Fixture();RtcLifecycleReceipt r=f.open(true);f.journal(true).publish(pair(5));
        assertThrows(IOException.class,r::bootstrap);assertTrue(r.frozen());assertFalse(Files.exists(f.dir()));
        Fixture g=new Fixture();RtcLifecycleReceipt s=g.bootstrap();g.owner=false;
        assertThrows(IOException.class,s::running);assertTrue(s.frozen());g.owner=true;
        assertEquals(1,g.open(false).current().generation());
    }
    @Test public void newerRunningNeverFallsBackToClosedOrEarlierPaused()throws Exception {
        Fixture f=new Fixture();RtcLifecycleReceipt r=f.bootstrap();r.running();f.journal(false).publish(pair(7));
        r.paused();r.closed();r=f.open(false);r.running();
        assertThrows(IOException.class,()->f.open(false));
        assertThrows(IOException.class,()->f.open(true));
    }
    @Test public void pairAdvanceBeforeReceiptAndStaleReceiptBindingFreeze()throws Exception {
        Fixture f=new Fixture();RtcLifecycleReceipt r=f.bootstrap();r.running();f.journal(false).publish(pair(9));
        assertThrows(IOException.class,()->f.open(false));
        f.journal(false).publish(pair(10));
        assertThrows(IOException.class,r::paused);assertTrue(r.frozen());
        Fixture g=new Fixture();RtcLifecycleReceipt a=g.bootstrap(),b=g.open(false);a.running();
        assertThrows(IOException.class,b::running);assertTrue(b.frozen());
    }
    @Test public void wrongCoreLegacyAndPendingOrCorruptReceiptsRefuse()throws Exception {
        Fixture f=new Fixture();f.bootstrap();
        assertThrows(IOException.class,()->RtcLifecycleReceipt.open(f.root,OTHER,ROM,true,f.guard,f.history,ignored->{},ignored->{}));
        f.legacy=true;assertThrows(IOException.class,()->f.open(false));f.legacy=false;
        Path pending=f.dir().resolve("unresolved.pending");Files.write(pending,new byte[]{1});
        assertThrows(IOException.class,()->f.open(false));assertArrayEquals(new byte[]{1},Files.readAllBytes(pending));
        Fixture g=new Fixture();RtcLifecycleReceipt r=g.bootstrap();r.running();g.journal(false).publish(pair(9));r.paused();
        Path old;
        try(var stream=Files.list(g.dir())){old=stream.filter(p->p.toString().endsWith(".0.sav")).findFirst().orElseThrow();}
        Files.write(old,new byte[]{1});assertThrows(IOException.class,()->g.open(false));assertArrayEquals(new byte[]{1},Files.readAllBytes(old));
    }
    @Test public void actualLegacyRawAndReceiptEvidenceRefuseFreshWithoutWriting()throws Exception {
        Fixture f=new Fixture();Path nativeDir=Files.createDirectory(f.root.resolve("native-saves"));
        Path old=nativeDir.resolve(ROM+".0.sav");Files.write(old,new byte[]{1,2,3});
        assertThrows(IOException.class,()->f.open(true));assertArrayEquals(new byte[]{1,2,3},Files.readAllBytes(old));
        assertFalse(Files.exists(f.dir()));
        Fixture g=new Fixture();Path receipts=Files.createDirectory(g.root.resolve("session-receipts"));
        Path legacy=receipts.resolve("gbc-"+ROM+".0");Files.write(legacy,new byte[]{4,5});
        assertThrows(IOException.class,()->g.open(true));assertArrayEquals(new byte[]{4,5},Files.readAllBytes(legacy));
        assertFalse(Files.exists(g.dir()));
    }
    @Test public void pairedSuccessorMustRetainExactPriorDigest()throws Exception {
        Fixture f=new Fixture();RtcLifecycleReceipt r=f.bootstrap();r.running();f.journal(false).publish(pair(7));
        Fixture alternate=new Fixture();alternate.journal(true).publish(pair(8));
        Path rel=Path.of("rtc-native-saves",CORE,ROM+".1.sav");
        byte[] different=Files.readAllBytes(alternate.root.resolve(rel));
        Files.write(f.root.resolve(rel),different);
        assertThrows(IOException.class,r::paused);assertTrue(r.frozen());
        assertArrayEquals(different,Files.readAllBytes(f.root.resolve(rel)));
    }
    @Test public void reopenRejectsReplacedValidPreviousPairAfterPauseOrClose()throws Exception {
        for(boolean closed:new boolean[]{false,true}){
            Fixture f=new Fixture();RtcLifecycleReceipt r=f.bootstrap();r.running();
            f.journal(false).publish(pair(7));r.paused();if(closed)r.closed();
            assertEquals(r.current(),f.open(false).current());
            Fixture alternate=new Fixture();alternate.journal(true).publish(pair(8));
            Path rel=Path.of("rtc-native-saves",CORE,ROM+".1.sav");
            byte[] different=Files.readAllBytes(alternate.root.resolve(rel));
            Files.write(f.root.resolve(rel),different);
            assertThrows(IOException.class,()->f.open(false));
            assertArrayEquals(different,Files.readAllBytes(f.root.resolve(rel)));
        }
    }
    @Test public void missingOlderReceiptAndPairSlotsRefuseDespiteValidLatest()throws Exception {
        Fixture f=new Fixture();RtcLifecycleReceipt r=f.bootstrap();r.running();f.journal(false).publish(pair(9));r.paused();
        Path previous;
        try(var stream=Files.list(f.dir())){previous=stream.filter(p->p.toString().endsWith(".0.sav")).findFirst().orElseThrow();}
        Files.delete(previous);assertThrows(IOException.class,()->f.open(false));
        Fixture g=new Fixture();RtcLifecycleReceipt s=g.bootstrap();s.running();g.journal(false).publish(pair(9));s.paused();
        Files.delete(g.root.resolve("rtc-native-saves").resolve(CORE).resolve(ROM+".1.sav"));
        assertThrows(IOException.class,()->g.open(false));
    }
    @Test public void faultBeforeAndAfterReceiptMoveFreezesAndPreservesPriorBytes()throws Exception {
        for(GameSaveStore.WritePoint point:new GameSaveStore.WritePoint[]{GameSaveStore.WritePoint.RECORD_PARTIAL_WRITE,
                GameSaveStore.WritePoint.RECORD_FILE_SYNC,GameSaveStore.WritePoint.BEFORE_RECORD_MOVE,
                GameSaveStore.WritePoint.AFTER_RECORD_MOVE,GameSaveStore.WritePoint.DIRECTORY_SYNC}){
            Fixture f=new Fixture();RtcLifecycleReceipt r=f.bootstrap();
            Path prior;
            try(var stream=Files.list(f.dir())){prior=stream.filter(p->p.toString().endsWith(".1.sav")).findFirst().orElseThrow();}
            byte[] bytes=Files.readAllBytes(prior);f.fault=point;
            assertThrows(IOException.class,r::running);assertTrue(r.frozen());
            assertThrows(IOException.class,r::running);assertArrayEquals(bytes,Files.readAllBytes(prior));
            f.fault=null;
            if(point==GameSaveStore.WritePoint.AFTER_RECORD_MOVE || point==GameSaveStore.WritePoint.DIRECTORY_SYNC)
                assertThrows(IOException.class,()->f.open(false));
            else assertEquals(1,f.open(false).current().generation());
        }
    }
}
