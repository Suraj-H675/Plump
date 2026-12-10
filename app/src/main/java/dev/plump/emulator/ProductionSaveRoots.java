package dev.plump.emulator;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import java.io.File;
import java.io.FileDescriptor;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;

/** Ordinary builds isolate newly produced saves. Experimental packages keep their own existing routes. */
final class ProductionSaveRoots {
    private ProductionSaveRoots() { }

    static File open(Context app) throws IOException {
        if(!"production".equals(BuildConfig.FLAVOR)) return PrivateFilesRoot.of(app);
        return library(app).open().toFile();
    }

    static boolean ready(Activity activity) {
        if(!"production".equals(BuildConfig.FLAVOR)) return true;
        try { open(activity); return true; }
        catch(FreshSaveLibrary.NewLibrary fresh) {
            new AlertDialog.Builder(activity).setTitle("Start a local save library")
                .setMessage("Plump will keep new game saves on this device. No older saves or backups will be imported.")
                .setPositiveButton("Create library",(dialog,which)->{
                    try { library(activity).create(); activity.recreate(); }
                    catch(IOException error) { refuse(activity,error); }
                }).setNegativeButton("Not now",(dialog,which)->activity.finish())
                .setOnCancelListener(dialog->activity.finish()).show();
        } catch(IOException error) { refuse(activity,error); }
        return false;
    }

    private static void refuse(Activity activity,IOException error) {
        new AlertDialog.Builder(activity).setTitle("Save library unavailable").setMessage(error.getMessage())
            .setPositiveButton("Close",(dialog,which)->activity.finish())
            .setOnCancelListener(dialog->activity.finish()).show();
    }

    private static FreshSaveLibrary library(Context app) throws IOException {
        Path legacy=PrivateFilesRoot.of(app).toPath();
        File osDir=app.getNoBackupFilesDir(); Path anchor=legacy.resolveSibling("no_backup");
        if(osDir==null || !osDir.toPath().equals(app.getDataDir().toPath().resolve("no_backup")) ||
                !Files.isDirectory(anchor,LinkOption.NOFOLLOW_LINKS) || !Files.isSameFile(anchor,osDir.toPath()))
            throw new IOException("The private non-backup directory could not be verified.");
        try {
            String id=app.getPackageName(); PackageInfo info=app.getPackageManager().getPackageInfo(id,0);
            boolean debug=(app.getApplicationInfo().flags & android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE)!=0;
            return new FreshSaveLibrary(legacy,anchor,id,info.firstInstallTime,info.lastUpdateTime,
                    PinnedCheckpointIdentity.packagedDigestForVariant("mgba-libretro",debug),
                    PinnedCheckpointIdentity.packagedDigestForVariant("melonds-libretro-ds",debug),
                    path -> {
                        FileDescriptor fd=null;
                        try { fd=Os.open(path.toString(),OsConstants.O_RDONLY|OsConstants.O_NOFOLLOW,0);
                            if (!OsConstants.S_ISDIR(Os.fstat(fd).st_mode)) throw new IOException("Save directory unavailable.");
                            Os.fsync(fd); }
                        catch(ErrnoException e) { throw new IOException("Could not make the new library durable.",e); }
                        finally { if(fd!=null) try { Os.close(fd); } catch(ErrnoException ignored) { } }
                    });
        } catch(PackageManager.NameNotFoundException e) { throw new IOException("Cannot verify the current installation.",e); }
    }
}
