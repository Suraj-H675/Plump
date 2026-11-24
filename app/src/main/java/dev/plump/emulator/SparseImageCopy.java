package dev.plump.emulator;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;

/** E4J opt-in copy strategy. No FAT free-cluster inference, hole punching or source mutation. */
final class SparseImageCopy {
    interface Evidence {
        void copied(Path source, Path target, boolean writable, boolean preallocated,
                    long bytes, long written, long copyMs, long verifyMs) throws IOException;
    }
    private static final int BLOCK = 4096, BUFFER = 65536;
    private SparseImageCopy() {}

    static String copy(Path source, Path target, VirtualSdGenerationStore.TransactionControl control,
                       VirtualSdGenerationStore.ImageAllocation allocation, boolean writable,
                       String expectedSha, Evidence evidence) throws IOException {
        if (Files.isSymbolicLink(source) || !Files.isRegularFile(source, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("Sparse source is not a regular image");
        long start = System.nanoTime(), length = Files.size(source), written = 0;
        long profileStart=ImageVerificationProfile.start();
        if (length <= 0) throw new IOException("Empty sparse source");
        boolean reserved = false;
        MessageDigest sourceDigest = digest();
        try (FileChannel in = FileChannel.open(source, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS);
             FileChannel out = FileChannel.open(target, StandardOpenOption.CREATE_NEW,
                     StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
            control.checkCancellation();
            if (writable) reserved = allocation.allocateNewFile(target, length);
            if (out.size() != (reserved ? length : 0))
                throw new IOException("Sparse allocation resized new file unexpectedly");
            // No skipping in the writable fallback: reserve the entire image by writing it.
            boolean skip = !writable || reserved;
            byte[] bytes = new byte[BUFFER];
            for (long offset = 0; offset < length;) {
                control.checkCancellation();
                int count = (int)Math.min(bytes.length, length-offset);
                ByteBuffer read = ByteBuffer.wrap(bytes,0,count);
                while (read.hasRemaining())
                    if (in.read(read) <= 0) throw new IOException("Truncated sparse source");
                sourceDigest.update(bytes,0,count);
                for (int i=0;i<count;) {
                    int end=Math.min(i+BLOCK,count);
                    boolean zero=skip && zero(bytes,i,end);
                    int j=end;
                    while(j<count) {
                        int next=Math.min(j+BLOCK,count);
                        if ((skip && zero(bytes,j,next)) != zero) break;
                        j=next;
                    }
                    if (!zero) {
                        out.position(offset+i);
                        ByteBuffer data=ByteBuffer.wrap(bytes,i,j-i);
                        while(data.hasRemaining()) {
                            control.checkCancellation();
                            out.write(data);
                        }
                        written+=j-i;
                    }
                    i=j;
                }
                offset+=count;
            }
            if (in.size()!=length) throw new IOException("Sparse source length changed");
            // FileChannel.truncate does not extend. The final byte was proved
            // zero if the last nonzero range did not reach logical EOF.
            if (out.size()<length) {
                control.checkCancellation();
                out.position(length-1);
                ByteBuffer tail=ByteBuffer.wrap(new byte[1]);
                while(tail.hasRemaining()) out.write(tail);
                written++;
            }
            control.checkCancellation();
            out.force(true);
        }
        long copied=System.nanoTime();
        ImageVerificationProfile.finish(profileStart,"copy-scan-force",source,length);
        byte[] observed=sourceDigest.digest();
        if (expectedSha!=null && !expectedSha.equals(hex(observed)) ||
                Files.size(source)!=length || Files.size(target)!=length ||
                !Arrays.equals(observed, hash(source,control)) ||
                !Arrays.equals(observed, hash(target,control)))
            throw new IOException("Sparse copy failed exact source/destination readback");
        control.checkCancellation();
        evidence.copied(source,target,writable,reserved,length,written,
                (copied-start)/1000000,(System.nanoTime()-copied)/1000000);
        control.checkCancellation();
        return hex(observed);
    }
    private static boolean zero(byte[] b,int begin,int end) {
        for(int i=begin;i<end;i++) if(b[i]!=0) return false;
        return true;
    }
    private static byte[] hash(Path path, VirtualSdGenerationStore.TransactionControl control) throws IOException {
        MessageDigest md=digest();
        long start=ImageVerificationProfile.start(),bytes=0;
        try (var in=Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
            byte[] b=new byte[BUFFER];
            for(int n;(n=in.read(b))!=-1;) { control.checkCancellation();md.update(b,0,n);bytes+=n; }
        }
        ImageVerificationProfile.finish(start,"copy-readback-sha",path,bytes);
        return md.digest();
    }
    private static MessageDigest digest() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch(NoSuchAlgorithmException e) { throw new AssertionError(e); }
    }
    private static String hex(byte[] bytes) {
        StringBuilder b=new StringBuilder(64);
        for(byte v:bytes) { b.append(Character.forDigit((v>>4)&15,16)); b.append(Character.forDigit(v&15,16)); }
        return b.toString();
    }
}
