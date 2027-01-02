package dev.plump.emulator;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import static org.junit.Assert.*;

public final class RtcSharedOwnerTest {
    @Rule public TemporaryFolder temp=new TemporaryFolder();
    private static final String CORE="9356f6c2c54b9788f0c5da625897f4ec9ab1963bbbd7391a24e903ee1c1f881a";
    private static final String ROM="f30cc1c93cde8bee2bb22dd7fdf3352dd6439db8882fe99ce322d55440622cb8";
    private static final String A="a".repeat(64), B="b".repeat(64);
    private static RtcLifecycleReceipt.Receipt receipt(RtcLifecycleReceipt.State state,long g,long p,String d,String prev){
        return new RtcLifecycleReceipt.Receipt(state,g,p,d,prev);
    }
    private final class FakeRtc implements EmulatorSessionOwner.RtcPort {
        final EmulatorSessionOwner owner;
        final EmulatorSessionOwner.RtcToken token;
        final List<String> events=new ArrayList<>();
        RtcLifecycleReceipt.Receipt current=receipt(RtcLifecycleReceipt.State.PAUSED,1,1,A,"-");
        String fail,wrong;
        long run;
        boolean held=true,releaseChecked,joinChecked;
        FakeRtc(EmulatorSessionOwner owner,EmulatorSessionOwner.RtcToken token){this.owner=owner;this.token=token;}
        private void event(EmulatorSessionOwner.RtcToken actual,String name)throws IOException {
            assertSame(token,actual);events.add(name);
            if(name.equals(fail))throw new IOException("injected "+name);
        }
        @Override public void requireHeld(EmulatorSessionOwner.RtcToken actual)throws IOException {
            assertSame(token,actual);if(!held || "held".equals(fail))throw new IOException("lease");
        }
        @Override public void requireBound(EmulatorSessionOwner.RtcToken actual,RtcLifecycleReceipt.Receipt expected)throws IOException {
            assertSame(token,actual);assertEquals(current,expected);
            if("bound".equals(fail))throw new IOException("receipt binding");
        }
        @Override public boolean currentInMemory(EmulatorSessionOwner.RtcToken actual){assertSame(token,actual);return held;}
        @Override public RtcLifecycleReceipt.Receipt admitAndLoad(EmulatorSessionOwner.RtcToken actual)throws IOException {
            event(actual,"admit");return current;
        }
        @Override public RtcLifecycleReceipt.Receipt running(EmulatorSessionOwner.RtcToken actual,RtcLifecycleReceipt.Receipt expected)throws IOException {
            event(actual,"running");assertEquals(current,expected);
            return current=receipt(RtcLifecycleReceipt.State.RUNNING,current.generation()+1,current.pairGeneration(),
                    "running".equals(wrong)?B:current.pairDigest(),current.previousPairDigest());
        }
        @Override public void startLoops(EmulatorSessionOwner.RtcToken actual,long runToken)throws IOException {
            event(actual,"start");run=runToken;assertTrue(owner.isCurrentRtcRun(token,run));
            assertFalse(owner.closeRtc(token)); // callback cannot reenter the owner transition
        }
        @Override public RtcLifecycleReceipt.Receipt joinAndPublishPaused(EmulatorSessionOwner.RtcToken actual,RtcLifecycleReceipt.Receipt expected)throws IOException {
            event(actual,"pause");assertEquals(current,expected);assertFalse(owner.isCurrentRtcRun(token,run));joinChecked=true;
            return current=receipt(RtcLifecycleReceipt.State.PAUSED,current.generation()+1,current.pairGeneration()+1,
                    B,"pause".equals(wrong)?B:current.pairDigest());
        }
        @Override public void unload(EmulatorSessionOwner.RtcToken actual)throws IOException {event(actual,"unload");}
        @Override public void shutdown(EmulatorSessionOwner.RtcToken actual)throws IOException {event(actual,"shutdown");}
        @Override public RtcLifecycleReceipt.Receipt closed(EmulatorSessionOwner.RtcToken actual,RtcLifecycleReceipt.Receipt expected)throws IOException {
            event(actual,"closed");assertEquals(current,expected);
            return current=receipt(RtcLifecycleReceipt.State.CLOSED,current.generation()+1,current.pairGeneration(),
                    "closed".equals(wrong)?A:current.pairDigest(),current.previousPairDigest());
        }
        @Override public void releaseAfterClosed(EmulatorSessionOwner.RtcToken actual,RtcLifecycleReceipt.Receipt expected)throws IOException {
            event(actual,"release");assertEquals(current,expected);
            assertEquals(RtcLifecycleReceipt.State.CLOSED,current.state());
            assertStockBlocked(owner);releaseChecked=true;held=false;
        }
    }
    private static final class Stock implements EmulatorSessionOwner.Host {
        int init,stop,start,unload,shutdown;
        @Override public boolean initializeCore(){init++;return true;}
        @Override public boolean stopAndSave(){stop++;return true;}
        @Override public boolean startLoops(long run){start++;return true;}
        @Override public void unloadGame(){unload++;}
        @Override public void shutdownCore(){shutdown++;}
    }
    private SessionReceiptStore receipts()throws IOException{return new SessionReceiptStore(temp.newFolder().toPath());}
    private void assertStockBlocked(EmulatorSessionOwner owner)throws IOException{
        for(EmulatorSessionOwner.Console c:EmulatorSessionOwner.Console.values()){
            Stock stock=new Stock();SessionReceiptStore store=receipts();
            assertThrows(IllegalStateException.class,()->owner.attach(c,stock,store));
            assertEquals(0,stock.init+stock.stop+stock.start+stock.unload+stock.shutdown);
        }
    }
    @Test public void stockIncumbentAdmissionRefusesWithoutRetiringOrInitializing()throws Exception{
        for(EmulatorSessionOwner.Console c:EmulatorSessionOwner.Console.values()){
            EmulatorSessionOwner owner=new EmulatorSessionOwner();Stock stock=new Stock();
            SessionReceiptStore store=receipts();
            var token=owner.attach(c,stock,store);
            assertNull(owner.reserveRtc(CORE,ROM));assertEquals(0,stock.init);
            assertTrue(owner.initialize(token));assertNull(owner.reserveRtc(CORE,ROM));
            var opened=owner.open(token,ROM,new EmulatorSessionOwner.GameLoader(){
                @Override public String loadAndRestore(){return null;}
                @Override public void discardFailedLoad(){fail();}
            });
            if(!opened.opened && System.getProperty("os.name","").startsWith("Windows")){
                // Native Windows JDK directory FileChannel is unsupported on this host.
                // Confirm the exact post-rename failure, not an arbitrary open failure.
                SessionReceiptStore probe=receipts();
                SessionReceiptStore.Console console=c==EmulatorSessionOwner.Console.GBA?
                        SessionReceiptStore.Console.GBA:SessionReceiptStore.Console.DS;
                var denied=assertThrows(java.nio.file.AccessDeniedException.class,()->
                        probe.publish(console,ROM,SessionReceiptStore.State.PAUSED));
                assertTrue(java.util.Arrays.stream(denied.getStackTrace()).anyMatch(frame->
                        frame.getClassName().equals(SessionReceiptStore.class.getName()) &&
                                frame.getMethodName().equals("fsyncDirectory")));
                assertEquals(SessionReceiptStore.State.PAUSED,probe.read(console,ROM).state);
                assertTrue(opened.awaitingPauseReceipt);
                var retained=store.read(console,ROM);
                assertEquals(SessionReceiptStore.State.PAUSED,retained.state);
                assertFalse(retained.corrupt);
                assertEquals(1,retained.receipt.generation);
                assertNull(owner.reserveRtc(CORE,ROM));
                assertFalse(owner.resume(token));
                assertEquals(0,stock.start+stock.stop+stock.unload+stock.shutdown);
                continue;
            }
            assertTrue("Supported host must execute the complete stock lifecycle",opened.opened);
            assertNull(owner.reserveRtc(CORE,ROM));assertEquals(0,stock.stop+stock.unload+stock.shutdown);
            assertTrue(owner.resume(token));assertNull(owner.reserveRtc(CORE,ROM));assertEquals(1,stock.start);
            assertTrue(owner.closeHost(token));assertNotNull(owner.reserveRtc(CORE,ROM));
        }
    }
    @Test public void pendingPausedRunningAndReleaseExcludeStockAndNoRedundantPauseCapture()throws Exception{
        EmulatorSessionOwner owner=new EmulatorSessionOwner();var token=owner.reserveRtc(CORE,ROM);
        assertNotNull(token);assertEquals(CORE,token.core);assertEquals(ROM,token.rom);
        assertNull(owner.reserveRtc(CORE,ROM));assertStockBlocked(owner);
        FakeRtc port=new FakeRtc(owner,token);assertTrue(owner.activateRtc(token,port));assertStockBlocked(owner);
        assertFalse(owner.cancelRtcReservation(token));assertTrue(owner.pauseRtc(token));
        assertEquals(List.of("admit"),port.events);
        assertTrue(owner.resumeRtc(token));assertTrue(owner.isCurrentRtcRun(token,port.run));assertStockBlocked(owner);
        assertTrue(owner.pauseRtc(token));assertTrue(port.joinChecked);assertFalse(owner.isCurrentRtcRun(token,port.run));
        assertTrue(owner.pauseRtc(token));assertTrue(owner.closeRtc(token));assertTrue(port.releaseChecked);
        assertEquals(List.of("admit","running","start","pause","unload","shutdown","closed","release"),port.events);
        var stock=owner.attach(EmulatorSessionOwner.Console.GBA,new Stock(),receipts());
        assertTrue(owner.initialize(stock));assertTrue(owner.closeHost(stock));
    }
    @Test public void coldAdoptionDoesNotRepublishAndRunningCloseQuiescesBeforeUnload()throws Exception{
        EmulatorSessionOwner owner=new EmulatorSessionOwner();var token=owner.reserveRtc(CORE,ROM);FakeRtc port=new FakeRtc(owner,token);
        port.current=receipt(RtcLifecycleReceipt.State.CLOSED,4,2,A,B);
        assertTrue(owner.activateRtc(token,port));assertEquals(4,port.current.generation());
        assertTrue(owner.resumeRtc(token));assertTrue(owner.closeRtc(token));assertEquals(7,port.current.generation());
        assertEquals(3,port.current.pairGeneration());
        assertEquals(List.of("admit","running","start","pause","unload","shutdown","closed","release"),port.events);
    }
    @Test public void coldClosedWithoutGuestRunRetiresWithoutAnotherPairOrReceipt()throws Exception{
        EmulatorSessionOwner owner=new EmulatorSessionOwner();var token=owner.reserveRtc(CORE,ROM);FakeRtc port=new FakeRtc(owner,token);
        port.current=receipt(RtcLifecycleReceipt.State.CLOSED,4,2,A,B);
        assertTrue(owner.activateRtc(token,port));assertTrue(owner.pauseRtc(token));assertTrue(owner.closeRtc(token));
        assertEquals(4,port.current.generation());assertEquals(2,port.current.pairGeneration());
        assertEquals(List.of("admit","unload","shutdown","release"),port.events);
    }
    @Test public void staleReservationCannotCancelOrRetireSuccessor()throws Exception{
        EmulatorSessionOwner owner=new EmulatorSessionOwner();var stale=owner.reserveRtc(CORE,ROM);
        assertTrue(owner.cancelRtcReservation(stale));var current=owner.reserveRtc(CORE,ROM);
        FakeRtc port=new FakeRtc(owner,current);assertFalse(owner.activateRtc(stale,port));
        assertFalse(owner.closeRtc(stale));assertFalse(owner.cancelRtcReservation(stale));
        assertStockBlocked(owner);assertTrue(owner.activateRtc(current,port));
        assertTrue(owner.resumeRtc(current));assertFalse(owner.noteRtcRunFailure(stale,port.run));
        assertTrue(owner.isCurrentRtcRun(current,port.run));assertTrue(owner.closeRtc(current));
    }
    @Test public void everyUncertainPhaseFreezesAndNeverReleasesStock()throws Exception{
        for(String stage:List.of("admit","held","bound","running","start","pause","unload","shutdown","closed","release")){
            EmulatorSessionOwner owner=new EmulatorSessionOwner();var token=owner.reserveRtc(CORE,ROM);
            FakeRtc port=new FakeRtc(owner,token);
            if(stage.equals("admit")||stage.equals("held")||stage.equals("bound")){port.fail=stage;assertFalse(owner.activateRtc(token,port));}
            else {
                assertTrue(owner.activateRtc(token,port));port.fail=stage;
                if(stage.equals("running")||stage.equals("start"))assertFalse(owner.resumeRtc(token));
                else {assertTrue(owner.resumeRtc(token));assertFalse(owner.closeRtc(token));}
            }
            int before=port.events.size();assertFalse(owner.resumeRtc(token));assertFalse(owner.pauseRtc(token));
            assertFalse(owner.closeRtc(token));assertFalse(owner.cancelRtcReservation(token));
            assertEquals(before,port.events.size());assertStockBlocked(owner);assertNull(owner.reserveRtc(CORE,ROM));
        }
    }
    @Test public void invalidReceiptTupleAndLostLeaseNeverDispatchMoreNativeCalls()throws Exception{
        for(String stage:List.of("running","pause","closed")){
            EmulatorSessionOwner owner=new EmulatorSessionOwner();var token=owner.reserveRtc(CORE,ROM);FakeRtc port=new FakeRtc(owner,token);
            assertTrue(owner.activateRtc(token,port));port.wrong=stage;
            if(stage.equals("running")){assertFalse(owner.resumeRtc(token));assertFalse(port.events.contains("start"));}
            else{assertTrue(owner.resumeRtc(token));assertFalse(owner.closeRtc(token));}
            assertFalse(port.events.contains("release"));assertStockBlocked(owner);
        }
        EmulatorSessionOwner owner=new EmulatorSessionOwner();var token=owner.reserveRtc(CORE,ROM);FakeRtc port=new FakeRtc(owner,token);
        assertTrue(owner.activateRtc(token,port));assertTrue(owner.resumeRtc(token));port.held=false;
        assertFalse(owner.isCurrentRtcRun(token,port.run));int count=port.events.size();
        assertFalse(owner.closeRtc(token));assertEquals(count,port.events.size());assertStockBlocked(owner);
    }
    @Test public void exactRunFailureFreezesButWrongRunDoesNot()throws Exception{
        EmulatorSessionOwner owner=new EmulatorSessionOwner();var token=owner.reserveRtc(CORE,ROM);FakeRtc port=new FakeRtc(owner,token);
        assertTrue(owner.activateRtc(token,port));assertTrue(owner.resumeRtc(token));
        assertFalse(owner.noteRtcRunFailure(token,port.run+1));assertTrue(owner.isCurrentRtcRun(token,port.run));
        assertTrue(owner.noteRtcRunFailure(token,port.run));assertFalse(owner.isCurrentRtcRun(token,port.run));
        assertFalse(owner.closeRtc(token));assertStockBlocked(owner);
    }
}
