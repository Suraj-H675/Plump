package dev.plump.emulator;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import java.io.IOException;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.concurrent.TimeUnit;
import static org.junit.Assert.*;
import static org.junit.Assume.assumeTrue;

/** Actual cooperative OS lease tests (host-only; not hostile-path containment). */
public class RtcOwnerLeaseTest {
    @Rule public TemporaryFolder temp=new TemporaryFolder();
    private static final RtcSaveJournal.OwnerGuard OWNER=()->{};
    private static RtcAdmissionController.Binding binding()throws IOException {
        return new RtcAdmissionController.Binding(new Object(),1,
                RtcAdmissionControllerTest.CORE,RtcAdmissionControllerTest.ROM);
    }
    private Path root()throws IOException{return temp.newFolder().toPath().toAbsolutePath().normalize();}
    private static Object fileKey(Path p)throws IOException{
        return Files.readAttributes(p,BasicFileAttributes.class,LinkOption.NOFOLLOW_LINKS).fileKey();
    }
    private static void requireCapableHost(Path root)throws IOException {
        Object key=fileKey(root);
        if("true".equals(System.getenv("GITHUB_ACTIONS")) && "Linux".equals(System.getenv("RUNNER_OS")))
            assertNotNull("Hosted Linux must support stable file identity",key);
        assumeTrue("Local host lacks stable fileIdentity; actual refusal test covers it",key!=null);
    }
    @Test public void actualNullIdentityRefusalBeforeCreationOrStablePositive()throws Exception{
        Path root=root();RtcAdmissionController.Binding b=binding();
        if(fileKey(root)==null) {
            assertThrows(IOException.class,()->RtcOwnerLease.acquire(root,b,OWNER));
            assertFalse(Files.exists(root.resolve("rtc-session.lock"),LinkOption.NOFOLLOW_LINKS));
        } else {
            RtcOwnerLease lease=RtcOwnerLease.acquire(root,b,OWNER);
            lease.require(b,OWNER);lease.release(b,OWNER);
            assertTrue(Files.isRegularFile(root.resolve("rtc-session.lock"),LinkOption.NOFOLLOW_LINKS));
        }
    }
    @Test public void actualSameProcessAndChildContentionReleaseReacquire()throws Exception{
        Path root=root();requireCapableHost(root);
        RtcAdmissionController.Binding b=binding();
        RtcOwnerLease lease=RtcOwnerLease.acquire(root,b,OWNER);
        try{
            RtcOwnerLease.Busy overlap=assertThrows(RtcOwnerLease.Busy.class,
                    ()->RtcOwnerLease.acquire(root,binding(),OWNER));
            assertTrue(overlap.sameProcess);
            assertEquals("BUSY_OTHER",child(root,"try"));
        }finally{lease.release(b,OWNER);}
        assertEquals("ACQUIRED_RELEASED",child(root,"try"));
        RtcOwnerLease again=RtcOwnerLease.acquire(root,b,OWNER);
        again.release(b,OWNER);
        assertTrue(Files.isRegularFile(root.resolve("rtc-session.lock"),LinkOption.NOFOLLOW_LINKS));
        assertEquals(0,Files.size(root.resolve("rtc-session.lock")));
    }
    @Test public void actualReplacedPathRefusesInOwnedChild()throws Exception{
        Path root=root();requireCapableHost(root);
        assertEquals("REPLACED_REFUSED",child(root,"replace"));
    }
    private static String child(Path root,String mode)throws Exception{
        Path executable=Path.of(System.getProperty("java.home"),"bin",
                System.getProperty("os.name").startsWith("Windows")?"java.exe":"java");
        String tests=Path.of(RtcOwnerLeaseTest.class.getProtectionDomain().getCodeSource().getLocation().toURI()).toString();
        String main=Path.of(RtcOwnerLease.class.getProtectionDomain().getCodeSource().getLocation().toURI()).toString();
        String junit=Path.of(org.junit.Test.class.getProtectionDomain().getCodeSource().getLocation().toURI()).toString();
        String hamcrest=Path.of(org.hamcrest.Matcher.class.getProtectionDomain().getCodeSource().getLocation().toURI()).toString();
        String cp=String.join(java.io.File.pathSeparator,tests,main,junit,hamcrest);
        Process process=new ProcessBuilder(executable.toString(),"-cp",cp,
                Child.class.getName(),root.toString(),mode).redirectErrorStream(true).start();
        if(!process.waitFor(10,TimeUnit.SECONDS)){
            process.destroy();
            if(!process.waitFor(5,TimeUnit.SECONDS))
                fail("Owned synthetic lease child did not exit after bounded terminate; no force attempted");
            fail("Owned synthetic lease child timed out");
        }
        String output=new String(process.getInputStream().readAllBytes(),java.nio.charset.StandardCharsets.UTF_8).trim();
        assertEquals(output,0,process.exitValue());
        return output;
    }
    public static final class Child {
        public static void main(String[] args)throws Exception{
            Path root=Path.of(args[0]);
            RtcAdmissionController.Binding b=binding();
            RtcOwnerLease lease;
            try{lease=RtcOwnerLease.acquire(root,b,OWNER);}
            catch(RtcOwnerLease.Busy busy){
                if(busy.sameProcess)throw new IOException("unexpected in-process overlap");
                System.out.println("BUSY_OTHER");return;
            }
            if("replace".equals(args[1])){
                // Intentional replacement of a disposable test lock, never a production action.
                Files.move(root.resolve("rtc-session.lock"),root.resolve("displaced-fixture.lock"));
                try {
                    RtcOwnerLease.acquire(root,binding(),OWNER);
                    throw new IOException("duplicate root accepted");
                } catch(RtcOwnerLease.Busy expected) {
                    if(!expected.sameProcess)throw new IOException("duplicate root not locally refused");
                }
                if(Files.exists(root.resolve("rtc-session.lock"),LinkOption.NOFOLLOW_LINKS))
                    throw new IOException("duplicate root created replacement path");
                Files.createFile(root.resolve("rtc-session.lock"));
                try{lease.require(b,OWNER);throw new IOException("replacement accepted");}
                catch(IOException rejected){
                    if("replacement accepted".equals(rejected.getMessage()))throw rejected;
                }
                System.out.println("REPLACED_REFUSED");
                return; // frozen lease intentionally held until this child exits normally
            }
            lease.require(b,OWNER);lease.release(b,OWNER);
            System.out.println("ACQUIRED_RELEASED");
        }
    }
}
