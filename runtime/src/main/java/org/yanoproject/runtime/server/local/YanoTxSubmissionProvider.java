package org.yanoproject.runtime.server.local;

import com.bloxbean.cardano.yaci.core.protocol.localtx.server.LocalTxSubmissionProvider;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.yanoproject.runtime.blockproducer.TransactionValidationException;
import org.yanoproject.runtime.tx.TransactionAdmission;

import java.util.Objects;
import java.util.function.BiConsumer;

/**
 * Local tx submission (mini-protocol 6) into the node's mempool. An accepted transaction is handed to the forwarder,
 * as a REST submission is, so it reaches the network. A rejection is a Conway {@code ApplyTxError}
 * ({@link ApplyTxErrorEncoder}): the admission engine's typed failures where it has them, otherwise one
 * {@code ConwayMempoolFailure} with the rejection's message.
 */
public final class YanoTxSubmissionProvider implements LocalTxSubmissionProvider {
    private static final Logger log = LoggerFactory.getLogger(YanoTxSubmissionProvider.class);

    /** The hard-fork-combinator index of Conway, the only era the node admits transactions in. */
    static final int CONWAY_ERA_INDEX = 6;
    /** The admission origin of a local submission (validated as a local, not a peer, transaction). */
    static final String ORIGIN = "local-tx-submission";

    private final TransactionAdmission admission;
    private final BiConsumer<String, byte[]> acceptedForwarder;

    /**
     * @param admission         the mempool admission
     * @param acceptedForwarder takes an accepted transaction's hash and CBOR to the network
     */
    public YanoTxSubmissionProvider(TransactionAdmission admission, BiConsumer<String, byte[]> acceptedForwarder) {
        this.admission = Objects.requireNonNull(admission, "admission");
        this.acceptedForwarder = Objects.requireNonNull(acceptedForwarder, "acceptedForwarder");
    }

    @Override
    public SubmitResult submit(int eraIndex, byte[] txCbor) {
        if (eraIndex != CONWAY_ERA_INDEX) {
            return rejected("the node accepts Conway transactions only (era index " + CONWAY_ERA_INDEX
                    + "), not era index " + eraIndex);
        }
        String txHash;
        try {
            txHash = admission.admitTransaction(txCbor, ORIGIN);
        } catch (TransactionValidationException e) {
            return e.getLedgerFailures().isEmpty() ? rejected(e.getMessage())
                    : new SubmitResult.Rejected(CONWAY_ERA_INDEX, ApplyTxErrorEncoder.encode(e.getLedgerFailures()));
        } catch (RuntimeException e) {
            log.debug("Local tx submission rejected", e);
            return rejected(e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName());
        }
        try {
            acceptedForwarder.accept(txHash, txCbor);
        } catch (RuntimeException e) {
            log.warn("Transaction {} was accepted from the local socket but not forwarded: {}", txHash, e.toString());
        }
        return new SubmitResult.Accepted();
    }

    private static SubmitResult rejected(String message) {
        return new SubmitResult.Rejected(CONWAY_ERA_INDEX, ApplyTxErrorEncoder.mempoolFailure(message));
    }
}
