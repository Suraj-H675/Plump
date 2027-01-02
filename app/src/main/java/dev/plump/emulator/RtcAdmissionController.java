package dev.plump.emulator;

import java.io.IOException;
import java.nio.file.Path;

/** Unregistered RTC admission/custody boundary. The app owner must supply real reservations. */
final class RtcAdmissionController {
    static final class Binding {
        final Object host;
        final long generation;
        final String core,rom;
        Binding(Object host,long generation,String core,String rom) throws IOException {
            if(host==null || generation<=0)throw new IOException("Invalid RTC owner generation");
            RtcSavePair.identity(core);RtcSavePair.identity(rom);
            this.host=host;this.generation=generation;this.core=core;this.rom=rom;
        }
        boolean same(Binding other) {
            return other!=null && host==other.host && generation==other.generation &&
                    core.equals(other.core) && rom.equals(other.rom);
        }
    }
    static final class Snapshot {
        final long generation;
        final String digest;
        Snapshot(long generation,String digest) {this.generation=generation;this.digest=digest;}
        boolean same(Snapshot other) {return other!=null && generation==other.generation && digest.equals(other.digest);}
    }
    interface Inspector { Snapshot inspect(Path root,Binding candidate,boolean fresh) throws IOException; }
    interface Lease {
        void require(Binding expected,RtcSaveJournal.OwnerGuard owner) throws IOException;
        void rebind(Binding expected,Binding incoming,RtcSaveJournal.OwnerGuard oldOwner,
                    RtcSaveJournal.OwnerGuard newOwner) throws IOException;
        void release(Binding expected,RtcSaveJournal.OwnerGuard owner) throws IOException;
        void freeze();
    }
    interface LeaseFactory { Lease acquire(Path root,Binding candidate,RtcSaveJournal.OwnerGuard owner) throws IOException; }
    /** If retiring the same RTC identity, return its exact owned final publication binding. */
    interface Retire { Snapshot safelyRetire() throws IOException; }
    private final Path root;
    private final Inspector inspector;
    private final LeaseFactory factory;
    private Lease lease;
    private Binding active;
    private boolean frozen;

    RtcAdmissionController(Path root) {this(root,RtcAdmissionHistory::inspect,RtcOwnerLease::acquire);}
    RtcAdmissionController(Path root,Inspector inspector,LeaseFactory factory) {
        this.root=root;this.inspector=inspector;this.factory=factory;
    }
    synchronized Snapshot admit(Binding incoming,boolean freshConsent,
                                RtcSaveJournal.OwnerGuard incomingOwner,Binding incumbent,
                                RtcSaveJournal.OwnerGuard incumbentOwner,Retire retirement) throws IOException {
        if(incoming==null || incomingOwner==null || frozen ||
                (lease==null?incumbent!=null:!active.same(incumbent) || incumbentOwner==null || retirement==null))
            throw new IOException("RTC ownership is unavailable or stale");
        if(active!=null && active.host==incoming.host && incoming.generation<=active.generation)
            throw new IOException("RTC successor generation must advance");
        Snapshot before=inspector.inspect(root,incoming,freshConsent); // always read-only, even no incumbent
        incomingOwner.require();
        boolean newlyAcquired=lease==null;
        if(newlyAcquired) {
            lease=factory.acquire(root,incoming,incomingOwner);
            active=incoming;
        }
        Binding held=active;
        RtcSaveJournal.OwnerGuard heldOwner=newlyAcquired? incomingOwner:incumbentOwner;
        try {
            lease.require(held,heldOwner);
            incomingOwner.require();
        } catch(IOException | RuntimeException failure) {
            freeze();
            throw failure;
        }
        Snapshot after;
        try {
            after=inspector.inspect(root,incoming,freshConsent);
            if(!before.same(after))throw new IOException("RTC admission binding changed before retirement");
        } catch(IOException | RuntimeException failure) {
            if(newlyAcquired) {
                try { lease.release(held,heldOwner);lease=null;active=null; }
                catch(IOException | RuntimeException uncertain) {freeze();failure.addSuppressed(uncertain);}
            } else if(failure instanceof RuntimeException) {
                freeze();
            }
            throw failure; // old session was not stopped
        }
        try {
            incomingOwner.require();
            Snapshot ownedFinal=retirement==null?null:retirement.safelyRetire();
            lease.require(held,heldOwner);
            incomingOwner.require();
            Snapshot finalIncoming=inspector.inspect(root,incoming,freshConsent);
            boolean sameIdentity=!newlyAcquired && held.core.equals(incoming.core) && held.rom.equals(incoming.rom);
            if(sameIdentity) {
                // One final owned publication may advance the incoming journal;
                // never return a binding captured before that retirement.
                boolean allowed=after.same(finalIncoming) ||
                        (after.generation<Long.MAX_VALUE && finalIncoming.generation==after.generation+1);
                if(ownedFinal==null || !ownedFinal.same(finalIncoming) || !allowed)
                    throw new IOException("RTC final owned publication cannot be verified");
            } else if(ownedFinal!=null || !after.same(finalIncoming)) {
                throw new IOException("RTC incoming history changed during unrelated retirement");
            }
            if(!newlyAcquired) {
                lease.rebind(held,incoming,heldOwner,incomingOwner);
                active=incoming;
            }
            lease.require(incoming,incomingOwner);
            return finalIncoming;
        } catch(IOException | RuntimeException uncertain) {
            freeze(); // retain custody across ambiguous retirement/publication
            throw uncertain;
        }
    }

    synchronized void requireHeld(Binding expected,RtcSaveJournal.OwnerGuard owner) throws IOException {
        if(frozen || lease==null || !active.same(expected))throw new IOException("RTC owner is not current");
        try {lease.require(expected,owner);}
        catch(IOException | RuntimeException failure) {freeze();throw failure;}
    }
    synchronized void releaseAfterRetirement(Binding expected,RtcSaveJournal.OwnerGuard owner) throws IOException {
        requireHeld(expected,owner);
        try {lease.release(expected,owner);lease=null;active=null;}
        catch(IOException | RuntimeException failure) {freeze();throw failure;}
    }
    synchronized void freeze() {frozen=true;if(lease!=null)lease.freeze();}
    synchronized boolean frozen() {return frozen;}
}
