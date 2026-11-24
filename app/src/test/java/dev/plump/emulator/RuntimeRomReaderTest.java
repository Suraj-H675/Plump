package dev.plump.emulator;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.Test;
import static org.junit.Assert.*;

public final class RuntimeRomReaderTest {
    @Test public void exactAndUnknownProviderLengthsReturnSameBytes()throws Exception {
        byte[] bytes=new byte[1048579];bytes[bytes.length-1]=7;
        assertArrayEquals(bytes,RuntimeRomReader.read(new ByteArrayInputStream(bytes),bytes.length,()->false));
        assertArrayEquals(bytes,RuntimeRomReader.read(new ByteArrayInputStream(bytes),-1,()->false));
    }
    @Test public void liesAndOversizeFailWithoutAuthority() {
        byte[] bytes=new byte[4097];
        for(long length:new long[]{4096,4098,64L*1024*1024+1,512})
            assertThrows(IOException.class,()->RuntimeRomReader.read(new ByteArrayInputStream(bytes),length,()->false));
    }
    @Test public void canceledAndFailedProviderReadsAreNotAccepted() {
        AtomicBoolean canceled=new AtomicBoolean();
        InputStream cancel=new ByteArrayInputStream(new byte[4096]) {
            @Override public int read(byte[] b,int o,int n){canceled.set(true);return super.read(b,o,n);}
        };
        assertThrows(IOException.class,()->RuntimeRomReader.read(cancel,4096,canceled::get));
        InputStream failed=new InputStream(){
            @Override public int read()throws IOException{throw new IOException("provider failure");}
        };
        assertThrows(IOException.class,()->RuntimeRomReader.read(failed,-1,()->false));
        InputStream zero=new InputStream(){
            @Override public int read(){return 0;}
            @Override public int read(byte[] b,int o,int n){return 0;}
        };
        assertThrows(IOException.class,()->RuntimeRomReader.read(zero,-1,()->false));
    }
    @Test public void canceledReaderCannotEnterNativeInspection() {
        RuntimeImportGate gate=new RuntimeImportGate();
        assertTrue(gate.cancel());
        assertThrows(IOException.class,gate::beginInspection);
        assertTrue(gate.isCanceled());
    }
    @Test public void activeInspectionCancellationCannotDetachCore()throws Exception {
        RuntimeImportGate gate=new RuntimeImportGate();
        gate.beginInspection();
        assertFalse(gate.cancel());
        assertTrue(gate.isCanceled());
    }
    @Test public void cancellationBeforeReadDoesNotTouchProvider() {
        InputStream never=new InputStream(){@Override public int read(){throw new AssertionError("read after cancel");}};
        assertThrows(IOException.class,()->RuntimeRomReader.read(never,4096,()->true));
    }
}
