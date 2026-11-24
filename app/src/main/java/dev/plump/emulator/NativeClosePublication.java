package dev.plump.emulator;

import java.io.IOException;

/** In-memory ownership of one native close receipt. Only a pre-publication
 * global-lease denial is retryable. Never repeats native close or a transaction.
 * Process death deliberately leaves existing HEAD and working evidence intact;
 * this is not a durable receipt or a new storage authority.
 */
final class NativeClosePublication<R> {
    interface Publish<R,T> { T run(R receipt) throws IOException; }
    private boolean closeAttempted, publicationStarted;
    private R receipt;

    synchronized R capture(StorageOwnership.Operation<R> close) throws IOException {
        if (!closeAttempted) {
            closeAttempted=true;
            receipt=close.run();
        }
        if (receipt==null) throw new IOException("Native close receipt unavailable");
        return receipt;
    }

    synchronized <T> T publish(StorageOwnership ownership, Publish<R,T> operation) throws IOException {
        if (receipt==null || publicationStarted)
            throw new IOException("RECOVERY_REQUIRED: native close or publication cannot be repeated");
        StorageOwnership.Operation<T> action=()->{
            publicationStarted=true;
            return operation.run(receipt);
        };
        return ownership==null ? action.run() :
                ownership.run(VirtualSdGenerationStore.NO_CANCELLATION,action);
    }

    synchronized boolean canRetry() { return receipt!=null && !publicationStarted; }
}
