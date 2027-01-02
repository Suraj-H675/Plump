package dev.plump.emulator;

import org.junit.Test;
import org.junit.Rule;
import org.junit.rules.TemporaryFolder;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.*;
import java.util.Arrays;
import static org.junit.Assert.*;

public class RtcSaveJournalTest {
    @Rule public TemporaryFolder temp = new TemporaryFolder();
    private static final String CORE = "9356f6c2c54b9788f0c5da625897f4ec9ab1963bbbd7391a24e903ee1c1f881a";
    private static final String ROM = "f30cc1c93cde8bee2bb22dd7fdf3352dd6439db8882fe99ce322d55440622cb8";
    private static final String OTHER = "e99c94b1fa5dc9f5f7f65f52c48dce02c7cd4060018e69afe36e40947fa80939";
    private static final GameSaveStore.DirectorySync SYNC = ignored -> {};
    private static final RtcSaveJournal.OwnerGuard OWNER = () -> {};

    private static byte[] pair(int sentinel) {
        byte[] raw = new byte[32768 + 48];
        Arrays.fill(raw, 0, 32768, (byte) sentinel);
        ByteBuffer rtc = ByteBuffer.wrap(raw,32768,48).slice().order(ByteOrder.LITTLE_ENDIAN);
        for(int v : new int[]{58,59,23,255,0xc1,10,20,3,4,0}) rtc.putInt(v);
        rtc.putLong(1700000000L);
        return raw;
    }

    private Path root() throws IOException { return temp.newFolder().toPath().toAbsolutePath().normalize(); }
    private Path namespace(Path root) { return root.resolve("rtc-native-saves").resolve(CORE); }
    private RtcSaveJournal open(Path root, boolean fresh) throws IOException {
        return RtcSaveJournal.open(root, CORE, ROM, fresh, OWNER, SYNC, ignored -> {});
    }

    @Test public void exactCodecRoundTripAndCopies() throws Exception {
        byte[] raw=pair(0x42);
        byte[] encoded=RtcSavePair.encode(CORE,ROM,raw);
        assertEquals(32896,encoded.length);
        assertEquals(0x50525443,ByteBuffer.wrap(encoded).getInt());
        assertArrayEquals(raw,RtcSavePair.decode(CORE,ROM,encoded));
        byte[] copy=RtcSavePair.decode(CORE,ROM,encoded);
        copy[0]=0;
        assertArrayEquals(raw,RtcSavePair.decode(CORE,ROM,encoded));
        encoded[80]=1;
        assertEquals(0x42,raw[0]);
    }

    @Test public void codecRejectsIdentitySchemaLengthAndClockFields() throws Exception {
        byte[] good=RtcSavePair.encode(CORE,ROM,pair(7));
        assertThrows(IOException.class,()->RtcSavePair.decode(OTHER,ROM,good));
        assertThrows(IOException.class,()->RtcSavePair.decode(CORE,OTHER,good));
        assertThrows(IOException.class,()->RtcSavePair.decode(CORE,ROM,Arrays.copyOf(good,good.length+1)));
        for(int index:new int[]{0,5,7,11,15,16,48}) {
            byte[] bad=good.clone();bad[index]^=1;
            assertThrows(IOException.class,()->RtcSavePair.decode(CORE,ROM,bad));
        }
        for(int off:new int[]{0,4,8,12,16,20,24,28,32,36}) {
            byte[] bad=pair(1);
            ByteBuffer.wrap(bad).order(ByteOrder.LITTLE_ENDIAN).putInt(32768+off,-1);
            assertThrows(IOException.class,()->RtcSavePair.encode(CORE,ROM,bad));
        }
        byte[] zero=pair(1);ByteBuffer.wrap(zero).order(ByteOrder.LITTLE_ENDIAN).putLong(32768+40,0);
        assertThrows(IOException.class,()->RtcSavePair.encode(CORE,ROM,zero));
        byte[] negative=pair(1);ByteBuffer.wrap(negative).order(ByteOrder.LITTLE_ENDIAN).putLong(32768+40,-1);
        assertThrows(IOException.class,()->RtcSavePair.encode(CORE,ROM,negative));
        assertThrows(IOException.class,()->RtcSavePair.encode("0".repeat(64),ROM,pair(1)));
    }

    @Test public void freshConsentAndAtomicPairReopen() throws Exception {
        Path root=root();
        assertThrows(IOException.class,()->open(root,false));
        assertFalse(Files.exists(root.resolve("rtc-native-saves")));
        RtcSaveJournal journal=open(root,true);
        assertNull(journal.currentPair());
        journal.publish(pair(1)); assertEquals(1,journal.generation());
        journal.publish(pair(2)); assertEquals(2,journal.generation());
        assertArrayEquals(pair(2),open(root,false).currentPair());
        assertTrue(Files.isRegularFile(namespace(root).resolve(ROM+".0.sav")));
        assertTrue(Files.isRegularFile(namespace(root).resolve(ROM+".1.sav")));
        assertFalse(Files.exists(root.resolve("native-saves")));
    }

    @Test public void wrongInnerAndMissingHistoryRefuseWithoutOverwrite() throws Exception {
        Path root=root();
        RtcSaveJournal journal=open(root,true);
        journal.publish(pair(1));
        GameSaveStore store=GameSaveStore.openExisting(namespace(root).toFile(),SYNC);
        store.write(ROM,RtcSavePair.encode(OTHER,ROM,pair(2)));
        byte[] wrong=store.load(ROM).bytes;
        assertThrows(IOException.class,()->open(root,true));
        assertArrayEquals(wrong,store.load(ROM).bytes);
        Path second=root();open(second,true).publish(pair(3));
        Files.delete(namespace(second).resolve(ROM+".history"));
        assertThrows(IOException.class,()->open(second,true));
        assertTrue(Files.isRegularFile(namespace(second).resolve(ROM+".1.sav")));
    }

    @Test public void damagedOrKnownMissingAndUnsafeOrPendingRefuse() throws Exception {
        Path root=root();
        RtcSaveJournal j=open(root,true);
        j.publish(pair(1));j.publish(pair(2));
        Files.write(namespace(root).resolve(ROM+".0.sav"),new byte[]{1});
        assertThrows(IOException.class,()->open(root,true)); // no older fallback
        Files.delete(namespace(root).resolve(ROM+".0.sav"));
        Files.delete(namespace(root).resolve(ROM+".1.sav"));
        assertThrows(IOException.class,()->open(root,true)); // history says missing
        Path other=root();open(other,true);
        Files.createDirectory(namespace(other).resolve(ROM+".0.sav"));
        assertThrows(IOException.class,()->open(other,true));
        Path pending=root();open(pending,true);
        Files.write(namespace(pending).resolve(ROM+".test.pending"),new byte[]{9});
        assertThrows(IOException.class,()->open(pending,true));
    }

    @Test public void staleBindingAndOwnerFailureFreezeWriter() throws Exception {
        Path root=root();
        RtcSaveJournal j=open(root,true);j.publish(pair(1));
        GameSaveStore store=GameSaveStore.openExisting(namespace(root).toFile(),SYNC);
        store.write(ROM,RtcSavePair.encode(CORE,ROM,pair(2)));
        assertThrows(IOException.class,()->j.publish(pair(3)));
        assertTrue(j.frozen());
        assertThrows(IOException.class,()->j.publish(pair(4)));
        assertArrayEquals(pair(2),open(root,false).currentPair());
        Path other=root();boolean[] allowed={true};
        RtcSaveJournal held=RtcSaveJournal.open(other,CORE,ROM,true,
                ()->{if(!allowed[0])throw new IOException("owner lost");},SYNC,ignored->{});
        allowed[0]=false;
        assertThrows(IOException.class,()->held.publish(pair(1)));
        assertTrue(held.frozen());
        assertFalse(Files.exists(namespace(other).resolve(ROM+".history")));
    }

    @Test public void sameGenerationChangedPayloadDigestFreezesWriter() throws Exception {
        Path first=root(), independent=root();
        RtcSaveJournal original=open(first,true);
        original.publish(pair(1));
        open(independent,true).publish(pair(2));
        Path slot=namespace(first).resolve(ROM+".1.sav");
        byte[] replacement=Files.readAllBytes(namespace(independent).resolve(ROM+".1.sav"));
        // Two valid independently produced PLSV records at the same generation.
        Files.copy(namespace(independent).resolve(ROM+".1.sav"),slot,StandardCopyOption.REPLACE_EXISTING);
        RtcSaveJournal inspected=open(first,false);
        assertEquals(1,inspected.generation());
        assertArrayEquals(pair(2),inspected.currentPair());
        assertThrows(IOException.class,()->original.publish(pair(3)));
        assertTrue(original.frozen());
        assertArrayEquals(replacement,Files.readAllBytes(slot));
        assertFalse(Files.exists(namespace(first).resolve(ROM+".0.sav")));
    }

    @Test public void invalidHistoryWithoutSlotsRefusesUnknownFreshAdmission() throws Exception {
        Path root=root();
        open(root,true);
        Path history=namespace(root).resolve(ROM+".history");
        byte[] corrupt={1,2,3};
        Files.write(history,corrupt);
        GameSaveStore.Recovery observed=GameSaveStore.openExisting(namespace(root).toFile(),SYNC).load(ROM);
        assertEquals(GameSaveStore.Status.UNKNOWN,observed.status);
        assertNotNull(observed.warning);
        assertThrows(IOException.class,()->open(root,true));
        assertArrayEquals(corrupt,Files.readAllBytes(history));
        assertFalse(Files.exists(namespace(root).resolve(ROM+".0.sav")));
        assertFalse(Files.exists(namespace(root).resolve(ROM+".1.sav")));
    }

    @Test public void faultBeforeAndAfterPublicationPriorSlotRetained() throws Exception {
        for(GameSaveStore.WritePoint point:new GameSaveStore.WritePoint[]{
                GameSaveStore.WritePoint.RECORD_PARTIAL_WRITE,GameSaveStore.WritePoint.BEFORE_RECORD_MOVE,
                GameSaveStore.WritePoint.AFTER_RECORD_MOVE}) {
            Path root=root();open(root,true).publish(pair(1));
            Path previous=namespace(root).resolve(ROM+".1.sav");
            byte[] before=Files.readAllBytes(previous);
            RtcSaveJournal failing=RtcSaveJournal.open(root,CORE,ROM,false,OWNER,SYNC,
                    p->{if(p==point)throw new IOException("synthetic fault");});
            assertThrows(IOException.class,()->failing.publish(pair(2)));
            assertTrue(failing.frozen());
            assertArrayEquals(before,Files.readAllBytes(previous));
            assertThrows(IOException.class,()->failing.publish(pair(3)));
            // Read visible records after the injected interruption. This is not
            // a crash-durability claim: the synthetic DirectorySync is a no-op.
            RtcSaveJournal recovered=open(root,false);
            boolean moved=point==GameSaveStore.WritePoint.AFTER_RECORD_MOVE;
            assertEquals(moved?2:1,recovered.generation());
            assertArrayEquals(pair(moved?2:1),recovered.currentPair());
        }
    }
}
