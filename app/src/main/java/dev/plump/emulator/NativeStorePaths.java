package dev.plump.emulator;
import java.io.IOException;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;

/** Native code receives paths rather than file descriptors: validate the ordinary app-owned subtree first. */
final class NativeStorePaths {
    private NativeStorePaths() { }
    static void requireAnchor(Path root) throws IOException {
        if(!root.isAbsolute() || !root.equals(root.normalize())) throw new IOException("Unverified save root.");
        for(Path p=root;p!=null;p=p.getParent())
            if(!Files.isDirectory(p,LinkOption.NOFOLLOW_LINKS)) throw new IOException("Unverified save root.");
    }
    static void require(Path root,Path dir) throws IOException {
        requireAnchor(root);
        if(!root.isAbsolute() || !root.equals(root.normalize()) || !dir.startsWith(root) ||
                dir.equals(root) || !dir.equals(dir.normalize()) || !Files.isDirectory(root,LinkOption.NOFOLLOW_LINKS))
            throw new IOException("Unverified native storage location.");
        Path current=root;
        for(Path part:root.relativize(dir)) {
            current=current.resolve(part);
            if(!Files.isDirectory(current,LinkOption.NOFOLLOW_LINKS)) throw new IOException("Unverified native storage directory.");
        }
        Files.walkFileTree(dir, java.util.EnumSet.noneOf(FileVisitOption.class),32,new SimpleFileVisitor<Path>() {
            int entries;
            void count() throws IOException { if(++entries>4096) throw new IOException("Native storage is too large to verify."); }
            @Override public FileVisitResult preVisitDirectory(Path p,BasicFileAttributes a) throws IOException {
                count(); return FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult visitFile(Path p,BasicFileAttributes a) throws IOException {
                count();
                if(!a.isRegularFile()) throw new IOException("Unsupported entry in native storage.");
                return FileVisitResult.CONTINUE;
            }
        });
    }
    static void prepare(Path root,Path dir) throws IOException {
        requireAnchor(root);
        if(!dir.normalize().equals(dir) || !root.equals(dir.getParent())) throw new IOException("Unexpected native storage layout.");
        if(Files.notExists(dir,LinkOption.NOFOLLOW_LINKS)) Files.createDirectory(dir);
        require(root,dir);
    }
}
