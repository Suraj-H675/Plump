package dev.plump.emulator;

import java.io.IOException;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/** Read-only preflight, repeated under the RTC lease before any incumbent retirement. */
final class RtcAdmissionHistory {
    private RtcAdmissionHistory() {}
    private static BasicFileAttributes attrs(Path path) throws IOException {
        try {return Files.readAttributes(path,BasicFileAttributes.class,LinkOption.NOFOLLOW_LINKS);}
        catch(NoSuchFileException absent){return null;}
    }
    private static boolean verifiedDirectory(Path path) throws IOException {
        BasicFileAttributes a=attrs(path);
        if(a==null)return false;
        if(!a.isDirectory() || a.isSymbolicLink())throw new IOException("RTC history namespace unsafe");
        return true;
    }
    private static boolean hasEvidence(Path directory,String rom) throws IOException {
        boolean any=false;
        for(String suffix:new String[]{".0.sav",".1.sav",".history"}) {
            BasicFileAttributes a=attrs(directory.resolve(rom+suffix));
            if(a==null)continue;
            if(!a.isRegularFile() || a.isSymbolicLink())throw new IOException("RTC history path unsafe");
            any=true;
        }
        try(DirectoryStream<Path> pending=Files.newDirectoryStream(directory,rom+".*.pending")) {
            if(pending.iterator().hasNext())throw new IOException("RTC history publication unresolved");
        }
        return any;
    }
    static RtcAdmissionController.Snapshot inspect(Path root,RtcAdmissionController.Binding candidate,
                                                   boolean freshConsent) throws IOException {
        NativeStorePaths.requireAnchor(root);
        Path parent=root.resolve("rtc-native-saves");
        Path current=parent.resolve(candidate.core);
        if(verifiedDirectory(parent)) {
            int count=0;
            try(DirectoryStream<Path> variants=Files.newDirectoryStream(parent)) {
                for(Path variant:variants) {
                    if(++count>64)throw new IOException("RTC variant inventory exceeds bound");
                    RtcSavePair.identity(variant.getFileName().toString());
                    if(!verifiedDirectory(variant))throw new IOException("RTC variant history disappeared");
                    if(!variant.equals(current) && hasEvidence(variant,candidate.rom))
                        throw new IOException("RTC history belongs to another core; no implicit migration");
                }
            }
            if(verifiedDirectory(current) && hasEvidence(current,candidate.rom)) {
                GameSaveStore store=GameSaveStore.openExisting(current.toFile(),ignored->{});
                GameSaveStore.Recovery r=store.load(candidate.rom);
                if(r.status!=GameSaveStore.Status.AVAILABLE || r.warning!=null ||
                        !store.hasValidHistoryReceipt(candidate.rom) || r.generation<=0)
                    throw new IOException("RTC history requires explicit recovery");
                RtcSavePair.decode(candidate.core,candidate.rom,r.bytes);
                return new RtcAdmissionController.Snapshot(r.generation,sha(r.bytes));
            }
        }
        if(!freshConsent)throw new IOException("Explicit fresh RTC consent required");
        return new RtcAdmissionController.Snapshot(0,"-");
    }
    private static String sha(byte[] bytes) {
        try {
            byte[] digest=MessageDigest.getInstance("SHA-256").digest(bytes);
            StringBuilder hex=new StringBuilder(64);
            for(byte b:digest)hex.append(Character.forDigit((b>>>4)&15,16)).append(Character.forDigit(b&15,16));
            return hex.toString();
        } catch(NoSuchAlgorithmException unavailable){throw new AssertionError(unavailable);}
    }
}
