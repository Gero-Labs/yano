package org.yanoproject.ledger.rules.conway.failure;

import org.yanoproject.ledger.rules.conway.tx.LedgerValue;
import org.yanoproject.ledger.rules.conway.tx.TxInRef;

import java.math.BigInteger;
import java.util.Collections;
import java.util.Objects;
import java.util.SortedSet;
import java.util.TreeSet;

/**
 * The fields of a Conway predicate failure, typed, for the constructors a local client decodes from an
 * {@code ApplyTxError}: what the check compared, in the Haskell constructor's terms. {@link #detail()} is the
 * failure's detail rendering.
 */
public sealed interface PredicatePayload {

    /** @return the failure's detail, a rendering of these fields */
    String detail();

    /** {@code BadInputsUTxO (NonEmptySet TxIn)}: the inputs not in the UTxO, in {@code Ord TxIn} order. */
    record BadInputs(SortedSet<TxInRef> inputs) implements PredicatePayload {
        public BadInputs {
            inputs = Collections.unmodifiableSortedSet(new TreeSet<>(inputs));
        }

        @Override
        public String detail() {
            return inputs.toString();
        }
    }

    /**
     * {@code OutsideValidityIntervalUTxO ValidityInterval SlotNo}.
     *
     * @param invalidBefore    the interval's lower bound, or null when it has none
     * @param invalidHereafter the interval's upper bound, or null when it has none
     * @param slot             the current slot
     */
    record OutsideValidityInterval(BigInteger invalidBefore, BigInteger invalidHereafter, long slot)
            implements PredicatePayload {
        @Override
        public String detail() {
            return "ValidityInterval {invalidBefore = " + bound(invalidBefore) + ", invalidHereafter = "
                    + bound(invalidHereafter) + "} (SlotNo " + slot + ")";
        }

        private static String bound(BigInteger slot) {
            return slot == null ? "SNothing" : "SJust (SlotNo " + slot + ")";
        }
    }

    /** {@code MaxTxSizeUTxO (Mismatch RelLTEQ Word32)}: the transaction's size and the maximum. */
    record MaxTxSize(BigInteger supplied, BigInteger expected) implements PredicatePayload {
        public MaxTxSize {
            Objects.requireNonNull(supplied, "supplied");
            Objects.requireNonNull(expected, "expected");
        }

        @Override
        public String detail() {
            return "Mismatch {mismatchSupplied = " + supplied + ", mismatchExpected = " + expected + "}";
        }
    }

    /** {@code FeeTooSmallUTxO (Mismatch RelGTEQ Coin)}: the transaction's fee and the minimum fee. */
    record FeeTooSmall(BigInteger supplied, BigInteger expected) implements PredicatePayload {
        public FeeTooSmall {
            Objects.requireNonNull(supplied, "supplied");
            Objects.requireNonNull(expected, "expected");
        }

        @Override
        public String detail() {
            return "Mismatch {mismatchSupplied = Coin " + supplied + ", mismatchExpected = Coin " + expected + "}";
        }
    }

    /** {@code ValueNotConservedUTxO (Mismatch RelEQ (Value era))}: consumed is supplied, produced is expected. */
    record ValueNotConserved(LedgerValue consumed, LedgerValue produced) implements PredicatePayload {
        public ValueNotConserved {
            Objects.requireNonNull(consumed, "consumed");
            Objects.requireNonNull(produced, "produced");
        }

        @Override
        public String detail() {
            return "Mismatch {mismatchSupplied = " + consumed + ", mismatchExpected = " + produced + "}";
        }
    }

    /** {@code MissingVKeyWitnessesUTXOW (NonEmptySet (KeyHash Witness))}: the missing key hashes, lowercase hex. */
    record MissingVKeyWitnesses(SortedSet<String> keyHashes) implements PredicatePayload {
        public MissingVKeyWitnesses {
            keyHashes = Collections.unmodifiableSortedSet(new TreeSet<>(keyHashes));
        }

        @Override
        public String detail() {
            return "fromList " + keyHashes;
        }
    }

    /** {@code ConwayMempoolFailure Text}: the text, verbatim. */
    record MempoolFailure(String text) implements PredicatePayload {
        public MempoolFailure {
            Objects.requireNonNull(text, "text");
        }

        @Override
        public String detail() {
            return text;
        }
    }
}
