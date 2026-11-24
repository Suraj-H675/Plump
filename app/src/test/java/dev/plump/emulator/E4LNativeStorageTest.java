package dev.plump.emulator;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.security.MessageDigest;
import org.junit.Test;
import static org.junit.Assert.*;

public final class E4LNativeStorageTest {
    private byte[] header(boolean homebrew) {
        byte[] rom=new byte[65536];
        ByteBuffer b=ByteBuffer.wrap(rom).order(ByteOrder.LITTLE_ENDIAN);
        byte[] code=(homebrew?"####":"P3SV").getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        System.arraycopy(code,0,rom,12,4);
        b.putInt(0x20,0x4000).putInt(0x24,0x02000000).putInt(0x2c,0x1000)
                .putInt(0x30,0x6000).putInt(0x3c,0x1000);
        b.putShort(0x15c,(short)0xcf56);
        return rom;
    }
    @Test public void routeClassificationDoesNotAuthorizeImageAllocation() {
        byte[] cart=header(false);
        assertEquals(E4LNativeStorage.Mode.CARTRIDGE_CANDIDATE,E4LNativeStorage.inspect(cart));
        byte[] home=header(true);
        assertEquals(E4LNativeStorage.Mode.HOMEBREW_NO_DLDI_CANDIDATE,E4LNativeStorage.inspect(home));
        byte[] magic={(byte)0xed,(byte)0xa5,(byte)0x8d,(byte)0xbf,0x20,0x43,0x68,0x69,0x73,0x68,0x6d,0};
        System.arraycopy(magic,0,home,0x4100,12);
        home[0x410f]=10;
        assertEquals(E4LNativeStorage.Mode.HOMEBREW_DLDI_CANDIDATE,E4LNativeStorage.inspect(home));
        assertFalse(E4LFixtureCatalog.byLabel("nitro").sd());
        assertTrue(E4LFixtureCatalog.byLabel("multi").sd());
        home[0x410f]=31;
        assertEquals(E4LNativeStorage.Mode.UNSUPPORTED,E4LNativeStorage.inspect(home));
        cart[18]=3;
        assertEquals(E4LNativeStorage.Mode.UNSUPPORTED,E4LNativeStorage.inspect(cart));
        cart[18]=2;cart[0x1c]=2;
        ByteBuffer.wrap(cart).order(ByteOrder.LITTLE_ENDIAN).putInt(0x234,0x00030004);
        assertEquals(E4LNativeStorage.Mode.UNSUPPORTED,E4LNativeStorage.inspect(cart));
        assertEquals(E4LNativeStorage.Mode.UNSUPPORTED,E4LNativeStorage.inspect(new byte[12]));
    }
    @Test public void onlyExactProofAndPackagePermitGeneralizedProvision() throws Exception {
        byte[] rom=new byte[4097];
        StringBuilder sha=new StringBuilder();
        for(byte v:MessageDigest.getInstance("SHA-256").digest(rom))sha.append(String.format("%02x",v&255));
        String pin=sha.toString();
        E4HProvisioning.RomProof proof=new E4HProvisioning.RomProof(pin,pin,8192);
        proof.requireRom(rom);
        rom[0]=1;
        assertThrows(IOException.class,()->proof.requireRom(rom));
        assertThrows(IllegalArgumentException.class,()->new E4HProvisioning.RomProof(pin,pin,6144));
        assertFalse(E4LFixtureCatalog.allowlisted("dev.plump.emulator",E4LFixtureCatalog.PACKAGE,true,true));
        assertFalse(E4LFixtureCatalog.allowlisted(E4LFixtureCatalog.PACKAGE,E4LFixtureCatalog.PACKAGE,false,true));
        assertFalse(E4LFixtureCatalog.allowlisted(E4LFixtureCatalog.PACKAGE,E4LFixtureCatalog.PACKAGE,true,false));
        assertTrue(E4LFixtureCatalog.allowlisted(E4LFixtureCatalog.PACKAGE,E4LFixtureCatalog.PACKAGE,true,true));
    }
    @Test public void generalStatusDoesNotInventGameProgress() {
        String status=new E4JourneyStatus(E4JourneyStatus.State.COMMITTED,"multi",3,-1,null).display();
        assertTrue(status.contains("filesystem generation 3"));
        assertFalse(status.contains("in-game count"));
    }
}
