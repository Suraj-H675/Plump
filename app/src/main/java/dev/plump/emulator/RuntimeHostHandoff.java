package dev.plump.emulator;

/** Main-thread-only Activity ownership queue. This is a UI handoff, never
 * storage authority: EmulatorSessionOwner still owns all core transitions.
 * A failed retirement does not grant the next Activity access to the core. */
final class RuntimeHostHandoff<S> {
    interface Client<S> {
        void granted(S snapshot);
        void waiting();
        void blocked();
        void retryRetirement();
    }
    private Client<S> owner, pending;
    private S offered;
    private boolean blocked;

    void request(Client<S> client) {
        if(owner==client || pending==client)return;
        if(owner==null) {
            owner=client;
            S snapshot=offered;
            offered=null;
            client.granted(snapshot);
        } else {
            // Superseded replacement cannot attach later from a stale callback.
            Client<S> previous=pending;
            pending=client;
            if(previous!=null)previous.blocked();
            if(blocked)client.blocked();else client.waiting();
        }
    }
    boolean owns(Client<S> client){return owner==client;}
    boolean hasReplacement(Client<S> client){return owner==client && pending!=null;}
    void withdrawn(Client<S> client){if(pending==client)pending=null;}
    void retry(Client<S> client) {
        if(client==pending && owner!=null)owner.retryRetirement();
    }
    void retired(Client<S> client,boolean clean,S snapshot) {
        if(owner!=client)return;
        if(!clean) {
            blocked=true;
            if(pending!=null)pending.blocked();
            return;
        }
        owner=null;blocked=false;offered=snapshot;
        Client<S> next=pending;pending=null;
        if(next!=null)request(next);
    }
}
