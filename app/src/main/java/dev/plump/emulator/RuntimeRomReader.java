package dev.plump.emulator;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.function.BooleanSupplier;

/** Exact length when provider knows it; bounded chunks otherwise. No trust in
 * metadata for identity. Cancellation is cooperative between provider reads. */
final class RuntimeRomReader {
    static byte[] read(InputStream in,long declared,BooleanSupplier cancelled)throws IOException {
        check(cancelled);
        if(declared>  E4MAdmission.MAX || (declared>=0 && declared<4096))
            throw new IOException("ROM size outside bounded DS scope");
        if(declared>=0) {
            byte[] result=new byte[(int)declared];
            if(fill(in,result,cancelled)!=result.length || extra(in,cancelled)!=-1)
                throw new IOException("Document length changed during import");
            return result;
        }
        ArrayList<byte[]> chunks=new ArrayList<>();
        int total=0;
        while(total<E4MAdmission.MAX) {
            byte[] chunk=new byte[Math.min(1024*1024,E4MAdmission.MAX-total)];
            int n=fill(in,chunk,cancelled);
            if(n>0)chunks.add(chunk);
            total+=n;
            if(n<chunk.length)break;
        }
        if(total==E4MAdmission.MAX && extra(in,cancelled)!=-1)
            throw new IOException("ROM exceeds 64 MiB");
        check(cancelled);
        if(total<4096)throw new IOException("Incomplete DS ROM");
        byte[] result=new byte[total];
        int position=0;
        for(byte[] chunk:chunks) {
            check(cancelled);
            int n=Math.min(chunk.length,total-position);
            System.arraycopy(chunk,0,result,position,n);
            position+=n;
        }
        return result;
    }
    private static int fill(InputStream in,byte[] b,BooleanSupplier cancelled)throws IOException {
        int pos=0;
        while(pos<b.length) {
            check(cancelled);
            int requested=Math.min(65536,b.length-pos);
            int n=in.read(b,pos,requested);
            if(n==-1)break;
            if(n<=0 || n>requested)throw new IOException("Document stream made no valid progress");
            pos+=n;
        }
        check(cancelled);
        return pos;
    }
    private static int extra(InputStream in,BooleanSupplier c)throws IOException {
        check(c);int value=in.read();check(c);return value;
    }
    private static void check(BooleanSupplier c)throws IOException {
        if(c.getAsBoolean())throw new IOException("ROM import canceled");
    }
}
