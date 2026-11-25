package dev.plump.emulator;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

import static org.junit.Assert.*;

/** Unit coverage of the owned-pair envelope, not a substitute for actual native proof. */
public final class DsCheckpointPairTest {
    @Rule public final TemporaryFolder temp=new TemporaryFolder();
    private static final CheckpointStore.Identity ID=new CheckpointStore.Identity("ds","a".repeat(64),
            "melonds-libretro-ds",DsCheckpointPair.REVISION,DsCheckpointPair.FRONTEND,DsCheckpointPair.HOST_CORE,"x86_64",1);
    private static byte[] machine(byte[] save){
        int ramLength=20+4194304,cartLength=61+save.length;
        byte[] bytes=new byte[16+ramLength+cartLength];
        ByteBuffer b=ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        b.putInt(0,0x4e4c454d);b.putShort(4,(short)14);b.putInt(8,bytes.length);
        b.putInt(16,0x4753444e);b.putInt(20,ramLength);
        int cart=16+ramLength;
        b.putInt(cart,0x5343444e);b.putInt(cart+4,cartLength);b.putInt(cart+39,save.length);
        System.arraycopy(save,0,bytes,cart+43,save.length);
        return bytes;
    }
    @Test public void rejectsDifferentNativePayloadAndMalformedSection()throws Exception{
        byte[] save={1,2,3};byte[] state=machine(save);
        DsCheckpointPair.verify(ID,state,save);
        assertThrows(IOException.class,()->DsCheckpointPair.verify(ID,state,new byte[]{1,2,4}));
        ByteBuffer.wrap(state).order(ByteOrder.LITTLE_ENDIAN).putInt(20,Integer.MAX_VALUE);
        assertThrows(IOException.class,()->DsCheckpointPair.verify(ID,state,save));
    }
    @Test public void recordsNativeGenerationAndCaptureBoundaryWithoutLegacyEligibility()throws Exception{
        Path root=temp.newFolder().toPath();
        CheckpointStore store=new CheckpointStore(root);
        byte[] save={1,2,3};byte[] state=machine(save);
        String session=UUID.randomUUID().toString();
        CheckpointStore.Record record=store.createCoherent(ID,CheckpointStore.Capture.supported(1,state,save),
                9,session,120,new GameSaveStore.Recovery(save,null,4,GameSaveStore.Status.AVAILABLE),
                VirtualSdGenerationStore.NO_CANCELLATION);
        CheckpointStore.Pair actual=store.readPair(record.id,ID);
        assertTrue(actual.record.coherent());assertEquals(4,actual.record.nativeGeneration);
        assertEquals(120,actual.record.captureFrame);assertEquals(session,actual.record.sessionId);
        assertArrayEquals(save,actual.nativeSave);
        assertFalse(store.create(ID,CheckpointStore.Capture.supported(1,state,save),CheckpointStore.Kind.MANUAL).coherent());
    }
    @Test public void coherentAutomaticHistoryNeverUsesLegacyPruningAndReplayIsEvidenceOnly()throws Exception{
        Path root=temp.newFolder().toPath();
        CheckpointStore store=new CheckpointStore(root);
        byte[] save={1,2,3};
        var capture=CheckpointStore.Capture.supported(1,machine(save),save);
        var durable=new GameSaveStore.Recovery(save,null,1,GameSaveStore.Status.AVAILABLE);
        String epoch=UUID.randomUUID().toString();
        var control=VirtualSdGenerationStore.NO_CANCELLATION;
        CheckpointStore.Record first=null;
        for(int i=1;i<=5;i++){
            var r=store.createCoherent(ID,capture,i,epoch,i*120,durable,CheckpointStore.Kind.AUTO,control);
            assertEquals(CheckpointStore.Kind.AUTO,r.kind);
            if(first==null)first=r;
        }
        assertEquals(5,store.listValid(ID).size());
        var pair=store.readPair(first.id,ID);
        assertFalse(store.replayVerified(pair.record));
        store.recordReplay(pair.record);
        assertTrue(store.replayVerified(pair.record));
        Files.write(root.resolve("slot-"+first.id).resolve("replay.ok"),new byte[]{1});
        assertFalse(store.replayVerified(pair.record));
        assertTrue(store.readPair(first.id,ID).record.coherent());
        assertThrows(IOException.class,()->store.recordReplay(pair.record));
        assertEquals(5,store.listValid(ID).size());
    }

    @Test public void cancellationPreservesUnpublishedEvidenceAndPriorRecord()throws Exception{
        Path root=temp.newFolder().toPath();
        CheckpointStore store=new CheckpointStore(root);
        byte[] save={1,2,3};byte[] state=machine(save);
        var capture=CheckpointStore.Capture.supported(1,state,save);
        var durable=new GameSaveStore.Recovery(save,null,1,GameSaveStore.Status.AVAILABLE);
        var old=store.createCoherent(ID,capture,1,UUID.randomUUID().toString(),1,durable,VirtualSdGenerationStore.NO_CANCELLATION);
        var control=new VirtualSdGenerationStore.TransactionControl(){
            public void checkCancellation(){}
            public boolean authorizePublication(String id){return false;}
            public void publicationResolved(String id,VirtualSdGenerationStore.Outcome outcome){}
        };
        assertThrows(IOException.class,()->store.createCoherent(ID,capture,2,UUID.randomUUID().toString(),2,durable,control));
        assertEquals(1,store.listValid(ID).size());
        assertEquals(old.id,store.verify(old.id,ID).id);
        try(var children=Files.list(root)){assertEquals(1,children.filter(p->p.getFileName().toString().startsWith(".pending-")).count());}
    }
}
