package dev.plump.emulator;
import org.junit.Test;
import static org.junit.Assert.*;
import java.util.ArrayList;
import java.util.List;

public class RuntimeHostHandoffTest {
    static final class Client implements RuntimeHostHandoff.Client<String> {
        final List<String> events=new ArrayList<>();
        public void granted(String s){events.add("grant:"+s);}
        public void waiting(){events.add("wait");}
        public void blocked(){events.add("blocked");}
        public void retryRetirement(){events.add("retry");}
    }
    @Test public void replacementOnlyAttachesAfterCleanRetirement() {
        RuntimeHostHandoff<String> h=new RuntimeHostHandoff<>();
        Client a=new Client(),b=new Client();
        h.request(a);h.request(b);
        assertTrue(h.owns(a));assertFalse(h.owns(b));
        assertEquals(List.of("wait"),b.events);
        h.retired(a,false,null);
        assertEquals(List.of("wait","blocked"),b.events);
        h.retry(b);assertEquals(List.of("grant:null","retry"),a.events);
        h.retired(a,true,"verified");
        assertTrue(h.owns(b));assertFalse(h.owns(a));
        assertEquals(List.of("wait","blocked","grant:verified"),b.events);
        h.retired(a,true,"stale");
        assertTrue(h.owns(b));
    }
    @Test public void destroyedWaitingActivityCannotAttachLater() {
        RuntimeHostHandoff<String> h=new RuntimeHostHandoff<>();
        Client a=new Client(),b=new Client(),c=new Client();
        h.request(a);h.request(b);h.withdrawn(b);h.retired(a,true,"verified");
        h.request(c);
        assertTrue(h.owns(c));assertEquals(List.of("grant:verified"),c.events);
        assertEquals(List.of("wait"),b.events);
    }
    @Test public void supersededReplacementCannotAttach() {
        RuntimeHostHandoff<String> h=new RuntimeHostHandoff<>();
        Client a=new Client(),b=new Client(),c=new Client();
        h.request(a);h.request(b);h.request(c);
        h.retired(a,true,"verified");
        assertFalse(h.owns(b));assertTrue(h.owns(c));
        assertEquals(List.of("wait","blocked"),b.events);
        assertEquals(List.of("wait","grant:verified"),c.events);
    }
}
