package dev.plump.emulator;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.HashSet;
import java.util.Set;

/** Bounded structural and embedded EEPROM check for the frozen MELN 14.0 DS cartridge format.
 * Not a general untrusted savestate parser. Only Plump-owned immutable captures are restorable.
 * Source: pinned melonDS Savestate.cpp, NDS::DoSavestate and CartRetail::DoSavestate.
 */
final class DsCheckpointPair {
    static final String STATE_FORMAT="MELN-14.0-DS-cartridge";
    static final String CORE="49b428ed25528a1c67f8ade80097ba4cae217233a3da8beef98c6b77e08e4bbd";
    static final String HOST_CORE="80bd1ae5891c39915bfc79b5fea23ff8ff737215819e6a8e82745a47ffa1512c";
    static final String REVISION="16f127dbb587a73371827ce79689c5d237c4b59b";
    static final String FRONTEND="f394adbacb5722ee97c1b37c8064da9a25818310";
    private DsCheckpointPair() {}
    static void verify(CheckpointStore.Identity id,byte[] machine,byte[] nativeSave) throws IOException {
        if (id==null || !"ds".equals(id.console) || !"melonds-libretro-ds".equals(id.coreId) ||
                !REVISION.equals(id.coreRevision) || !FRONTEND.equals(id.coreFrontendRevision) || id.libretroApi!=1 ||
                !(("arm64-v8a".equals(id.abi) && CORE.equals(id.coreBinarySha256)) ||
                  ("x86_64".equals(id.abi) && HOST_CORE.equals(id.coreBinarySha256))))
            throw new IOException("Unsupported coherent DS checkpoint identity");
        if(machine==null || machine.length<16 || machine.length>CheckpointStore.MAX_MACHINE_BYTES ||
                nativeSave==null || nativeSave.length==0 || nativeSave.length>CheckpointStore.MAX_NATIVE_BYTES)
            throw new IOException("Invalid coherent DS pair length");
        ByteBuffer b=ByteBuffer.wrap(machine).order(ByteOrder.LITTLE_ENDIAN);
        if(b.getInt(0)!=0x4e4c454d || b.getShort(4)!=14 || b.getShort(6)!=0 || b.getInt(8)!=machine.length)
            throw new IOException("Incompatible DS state header");
        boolean cart=false,ram=false;
        Set<Integer> tags=new HashSet<>();
        for(int p=16;p<machine.length;) {
            if(machine.length-p<16)throw new IOException("Truncated DS state section");
            int tag=b.getInt(p),length=b.getInt(p+4);
            if(length<16 || length>machine.length-p || !tags.add(tag))
                throw new IOException("Invalid DS state section");
            if(tag==0x5343444e) { // NDCS: 23-byte CartCommon prefix, u32 length, payload, 18-byte SPI tail.
                if(length!=61+nativeSave.length || b.getInt(p+39)!=nativeSave.length)
                    throw new IOException("DS state embedded cartridge geometry differs");
                for(int i=0;i<nativeSave.length;i++)
                    if(machine[p+43+i]!=nativeSave[i])throw new IOException("Machine and native cartridge bytes are not a coherent pair");
                cart=true;
            }
            if(tag==0x4753444e) { // NDSG: config word and main RAM.
                if(length<20+4*1024*1024)throw new IOException("DS state main RAM section is truncated");
                ram=true;
            }
            p+=length;
        }
        if(!cart || !ram)throw new IOException("Required DS checkpoint sections missing");
    }
}
