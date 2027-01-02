package dev.plump.emulator;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.security.MessageDigest;
import java.util.Arrays;

/** RTC-only nested PLSV payload. Legacy SRAM records are not this format. */
final class RtcSavePair {
    private static final int MAGIC = 0x50525443; // PRTC
    private static final int VERSION = 1;
    private static final int HEADER = 80;
    static final int SRAM = 32768, RTC = 48, PAIR = SRAM + RTC;
    static final int ENVELOPE = HEADER + PAIR;

    private RtcSavePair() {}

    static byte[] identity(String hex) throws IOException {
        if (hex == null || !hex.matches("[0-9a-f]{64}") || hex.matches("0{64}"))
            throw new IOException("RTC save identity is not an exact SHA-256 digest");
        byte[] bytes = new byte[32];
        for (int i=0;i<bytes.length;i++) bytes[i]=(byte)Integer.parseInt(hex.substring(i*2,i*2+2),16);
        return bytes;
    }

    private static void validateClock(byte[] pair) throws IOException {
        if (pair == null || pair.length != PAIR) throw new IOException("RTC save pair has wrong extent");
        ByteBuffer fields=ByteBuffer.wrap(pair,SRAM,RTC).slice().order(ByteOrder.LITTLE_ENDIAN);
        for (int bank=0;bank<2;bank++) {
            int sec=fields.getInt(), min=fields.getInt(), hour=fields.getInt();
            int low=fields.getInt(), high=fields.getInt();
            if (sec<0 || sec>=60 || min<0 || min>=60 || hour<0 || hour>=24 ||
                    low<0 || low>255 || (high & ~0xc1)!=0)
                throw new IOException("RTC save contains invalid current or latched registers");
        }
        if (fields.getLong()<=0) throw new IOException("RTC save anchor is invalid");
    }

    static byte[] encode(String core, String rom, byte[] pair) throws IOException {
        byte[] coreBytes=identity(core), romBytes=identity(rom);
        if (pair==null || pair.length!=PAIR) throw new IOException("RTC save pair has wrong extent");
        byte[] stable=pair.clone();
        validateClock(stable);
        return ByteBuffer.allocate(ENVELOPE).putInt(MAGIC).putShort((short)VERSION)
                .putShort((short)HEADER).putInt(SRAM).putInt(RTC)
                .put(coreBytes).put(romBytes).put(stable).array();
    }

    static byte[] decode(String core, String rom, byte[] encoded) throws IOException {
        byte[] coreBytes=identity(core), romBytes=identity(rom);
        if (encoded==null || encoded.length!=ENVELOPE) throw new IOException("RTC save envelope has wrong extent");
        ByteBuffer input=ByteBuffer.wrap(encoded.clone());
        if (input.getInt()!=MAGIC || input.getShort()!=VERSION || input.getShort()!=HEADER ||
                input.getInt()!=SRAM || input.getInt()!=RTC)
            throw new IOException("Unrecognized RTC save schema");
        byte[] actualCore=new byte[32],actualRom=new byte[32];
        input.get(actualCore).get(actualRom);
        if (!MessageDigest.isEqual(coreBytes,actualCore) || !MessageDigest.isEqual(romBytes,actualRom))
            throw new IOException("RTC save belongs to another core or cartridge");
        byte[] pair=Arrays.copyOfRange(input.array(),HEADER,ENVELOPE);
        validateClock(pair);
        return pair;
    }
}
