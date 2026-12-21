package org.yanoproject.runtime.server.local;

import com.bloxbean.cardano.yaci.core.util.HexUtil;
import org.yanoproject.ledger.rules.LedgerFailure;
import org.yanoproject.ledger.rules.conway.failure.PredicatePayload;
import org.yanoproject.ledger.rules.conway.tx.TxInRef;

import java.math.BigInteger;
import java.util.List;

/**
 * Encodes a Conway rejection the way cardano-node 11.0.1 answers a local tx submission: the era's
 * {@code ApplyTxError}, the {@code MEMPOOL} rule's {@code NonEmpty ConwayLedgerPredFailure} with its derived encoding
 * (eras/conway/impl/src/Cardano/Ledger/Conway.hs:50-55, Conway/Rules/Mempool.hs:86), a list
 * (libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Encoding/Encoder.hs:492-501). The rules are those of
 * cardano-ledger-conway 1.22.1.0 (paths in IntersectMBO/cardano-ledger at that release tag, with -allegra 1.9.0.0,
 * -mary 1.10.0.0, -core 1.20.0.0 and -binary 1.8.1.0); every constructor is {@code Sum tag !> fields}, the array
 * {@code [tag, fields...]}:
 * <ul>
 *   <li>{@code ConwayUtxowFailure} is tag 1 and {@code ConwayMempoolFailure} tag 7 of {@code ConwayLedgerPredFailure}
 *       (eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Ledger.hs:260, 267).</li>
 *   <li>{@code UtxoFailure} is tag 0 and {@code MissingVKeyWitnessesUTXOW} tag 2 of {@code ConwayUtxowPredFailure}
 *       (Conway/Rules/Utxow.hs:250, 252).</li>
 *   <li>{@code ConwayUtxoPredFailure} (Conway/Rules/Utxo.hs:319-324): {@code BadInputsUTxO} 1,
 *       {@code OutsideValidityIntervalUTxO} 2, {@code MaxTxSizeUTxO} 3, {@code FeeTooSmallUTxO} 5 (its mismatch
 *       swapped: the minimum fee first), {@code ValueNotConservedUTxO} 6. A {@code Mismatch} is a group, supplied
 *       then expected (libs/cardano-ledger-core/src/Cardano/Ledger/BaseTypes.hs:804-806, 826-828).</li>
 * </ul>
 * A failure without a typed payload has no encoding here and goes out as {@code ConwayMempoolFailure} with its
 * message ({@link LedgerFailure#toValidationError()}).
 */
public final class ApplyTxErrorEncoder {
    private static final int UTXOW_FAILURE = 1;
    private static final int MEMPOOL_FAILURE = 7;
    private static final int UTXO_FAILURE = 0;
    private static final int MISSING_VKEY_WITNESSES = 2;
    private static final int BAD_INPUTS = 1;
    private static final int OUTSIDE_VALIDITY_INTERVAL = 2;
    private static final int MAX_TX_SIZE = 3;
    private static final int FEE_TOO_SMALL = 5;
    private static final int VALUE_NOT_CONSERVED = 6;

    private ApplyTxErrorEncoder() {
    }

    /**
     * @param failures at least one failure, in the order to report them
     * @return the Conway {@code ApplyTxError}
     */
    public static byte[] encode(List<LedgerFailure> failures) {
        if (failures.isEmpty()) {
            throw new IllegalArgumentException("an ApplyTxError needs at least one failure");
        }
        LedgerCborWriter out = new LedgerCborWriter().list(failures.size());
        failures.forEach(failure -> failure(out, failure));
        return out.listEnd(failures.size()).toByteArray();
    }

    /** @return the Conway {@code ApplyTxError} of one {@code ConwayMempoolFailure} with {@code text} */
    public static byte[] mempoolFailure(String text) {
        LedgerCborWriter out = new LedgerCborWriter().list(1);
        mempoolFailure(out, text);
        return out.listEnd(1).toByteArray();
    }

    private static void failure(LedgerCborWriter out, LedgerFailure failure) {
        switch (failure.payload()) {
            case null -> mempoolFailure(out, failure.toValidationError().message());
            case PredicatePayload.MempoolFailure(String text) -> mempoolFailure(out, text);
            case PredicatePayload.MissingVKeyWitnesses(var keyHashes) -> {
                out.array(2).unsigned(UTXOW_FAILURE).array(2).unsigned(MISSING_VKEY_WITNESSES).set(keyHashes.size());
                keyHashes.forEach(hash -> out.bytes(HexUtil.decodeHexString(hash)));
                out.listEnd(keyHashes.size());
            }
            case PredicatePayload.BadInputs(var inputs) -> {
                utxo(out, BAD_INPUTS, 1).set(inputs.size());
                for (TxInRef input : inputs) {
                    out.array(2).bytes(HexUtil.decodeHexString(input.txIdHex())).unsigned(input.index());
                }
                out.listEnd(inputs.size());
            }
            case PredicatePayload.OutsideValidityInterval(BigInteger before, BigInteger hereafter, long slot) -> {
                utxo(out, OUTSIDE_VALIDITY_INTERVAL, 2).array(2);
                strictMaybe(out, before);
                strictMaybe(out, hereafter);
                out.unsigned(slot);
            }
            case PredicatePayload.MaxTxSize(BigInteger supplied, BigInteger expected) ->
                    utxo(out, MAX_TX_SIZE, 2).integer(supplied).integer(expected);
            case PredicatePayload.FeeTooSmall(BigInteger supplied, BigInteger expected) ->
                    utxo(out, FEE_TOO_SMALL, 2).integer(expected).integer(supplied);
            case PredicatePayload.ValueNotConserved(var consumed, var produced) ->
                    utxo(out, VALUE_NOT_CONSERVED, 2).value(consumed).value(produced);
        }
    }

    /** Opens {@code ConwayUtxowFailure (UtxoFailure [tag, fields...])}, ready for its {@code fields} values. */
    private static LedgerCborWriter utxo(LedgerCborWriter out, int tag, int fields) {
        return out.array(2).unsigned(UTXOW_FAILURE).array(2).unsigned(UTXO_FAILURE).array(1 + fields).unsigned(tag);
    }

    private static void mempoolFailure(LedgerCborWriter out, String text) {
        out.array(2).unsigned(MEMPOOL_FAILURE).text(text);
    }

    /**
     * {@code StrictMaybe SlotNo}: {@code []} or {@code [slot]}
     * (libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Encoding/Encoder.hs:324-327).
     */
    private static void strictMaybe(LedgerCborWriter out, BigInteger slot) {
        if (slot == null) {
            out.array(0);
        } else {
            out.array(1).integer(slot);
        }
    }
}
