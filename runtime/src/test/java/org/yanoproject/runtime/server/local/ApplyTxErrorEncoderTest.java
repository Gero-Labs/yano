package org.yanoproject.runtime.server.local;

import com.bloxbean.cardano.yaci.core.protocol.localtx.serializers.LocalTxSubmissionSerializers.MsgRejectTxSerializer;
import com.bloxbean.cardano.yaci.core.util.HexUtil;
import org.junit.jupiter.api.Test;
import org.yanoproject.ledger.rules.LedgerFailure;
import org.yanoproject.ledger.rules.conway.failure.ConwayPredicate;
import org.yanoproject.ledger.rules.conway.failure.PredicatePayload;
import org.yanoproject.ledger.rules.conway.mempool.MempoolRule;
import org.yanoproject.ledger.rules.conway.tx.LedgerValue;
import org.yanoproject.ledger.rules.conway.tx.TxInRef;

import java.math.BigInteger;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Every expected array is taken from the {@code EncCBOR} instances of the ledger cardano-node 11.0.1 builds with
 * (cardano-ledger-conway 1.22.1.0, -allegra 1.9.0.0, -mary 1.10.0.0, -core 1.20.0.0, -binary 1.8.1.0; paths are in
 * IntersectMBO/cardano-ledger at those release tags). A rejection's era body is the {@code ApplyTxError}: a list of
 * {@code ConwayLedgerPredFailure}. The UTXO predicates are wrapped twice, {@code ConwayUtxowFailure} (Conway
 * Rules/Ledger.hs:260, tag 1) around {@code UtxoFailure} (Conway Rules/Utxow.hs:250, tag 0).
 */
class ApplyTxErrorEncoderTest {
    private static final String UTXO = "8201" + "8200";
    private static final String SET_TAG = "d90102";

    /*
     * Golden transcript node-11.0.1-preview, conn 14, mini-protocol 6: cardano-node 11.0.1's MsgRejectTx for a
     * transaction whose inputs were already spent, [2, [[6, [[7, text]]]]]. ConwayMempoolFailure is tag 7 with its
     * text (Conway Rules/Ledger.hs:267).
     */
    @Test
    void mempoolFallbackMatchesGolden() {
        String golden = "82028182068182077844416c6c20696e7075747320617265207370656e742e205472616e73616374696f6e"
                + "206861732070726f6261626c7920616c7265616479206265656e20696e636c75646564";

        byte[] fallback = ApplyTxErrorEncoder.mempoolFailure(MempoolRule.ALL_INPUTS_SPENT);
        byte[] typed = ApplyTxErrorEncoder.encode(List.of(failure(ConwayPredicate.CONWAY_MEMPOOL_FAILURE,
                new PredicatePayload.MempoolFailure(MempoolRule.ALL_INPUTS_SPENT))));

        assertThat(HexUtil.encodeHexString(MsgRejectTxSerializer.INSTANCE.rejection(6, fallback).serialize()))
                .isEqualTo(golden);
        assertThat(typed).isEqualTo(fallback);
    }

    /*
     * BadInputsUTxO (NonEmptySet TxIn) is tag 1 (Conway Rules/Utxo.hs:319). A set is tag 258 over its elements in
     * Ord order, definite up to 23 (libs/cardano-ledger-binary/.../Encoding/Encoder.hs:472-484, version 9); TxIn is
     * [txId, index] (libs/cardano-ledger-core/.../TxIn.hs:97-101) and Ord TxIn is by id, then index.
     */
    @Test
    void badInputs() {
        TreeSet<TxInRef> inputs = new TreeSet<>(List.of(new TxInRef("bb".repeat(32), 0),
                new TxInRef("aa".repeat(32), 2)));

        byte[] cbor = ApplyTxErrorEncoder.encode(List.of(failure(ConwayPredicate.BAD_INPUTS,
                new PredicatePayload.BadInputs(inputs))));

        assertThat(HexUtil.encodeHexString(cbor)).isEqualTo("81" + UTXO + "8201" + SET_TAG + "82"
                + "82" + "5820" + "aa".repeat(32) + "02"
                + "82" + "5820" + "bb".repeat(32) + "00");
    }

    /** Above 23 elements a set is an indefinite array (Encoder.hs:445-461, lengthThreshold 23). */
    @Test
    void aLargeSetIsIndefinite() {
        TreeSet<TxInRef> inputs = new TreeSet<>();
        StringBuilder elements = new StringBuilder();
        for (int i = 0; i < 24; i++) {
            inputs.add(new TxInRef("cc".repeat(32), i));
            elements.append("82").append("5820").append("cc".repeat(32)).append(String.format("%02x", i));
        }

        byte[] cbor = ApplyTxErrorEncoder.encode(List.of(failure(ConwayPredicate.BAD_INPUTS,
                new PredicatePayload.BadInputs(inputs))));

        assertThat(HexUtil.encodeHexString(cbor)).isEqualTo("81" + UTXO + "8201" + SET_TAG + "9f" + elements + "ff");
    }

    /*
     * OutsideValidityIntervalUTxO ValidityInterval SlotNo is tag 2 (Conway Rules/Utxo.hs:320); ValidityInterval is
     * the record [invalidBefore, invalidHereafter] (eras/allegra/impl/.../Allegra/Scripts.hs:131-135) of StrictMaybe
     * SlotNo, [] or [x] (libs/cardano-ledger-binary/.../Encoding/Encoder.hs:324-327).
     */
    @Test
    void outsideValidityInterval() {
        byte[] cbor = ApplyTxErrorEncoder.encode(List.of(failure(ConwayPredicate.OUTSIDE_VALIDITY_INTERVAL,
                new PredicatePayload.OutsideValidityInterval(null, BigInteger.valueOf(100), 200))));

        assertThat(HexUtil.encodeHexString(cbor)).isEqualTo("81" + UTXO + "8302" + "82" + "80" + "811864" + "18c8");
    }

    /*
     * MaxTxSizeUTxO (Mismatch RelLTEQ Word32) is tag 3 with the mismatch as a group (Conway Rules/Utxo.hs:321):
     * supplied, then expected (libs/cardano-ledger-core/.../BaseTypes.hs:826-828).
     */
    @Test
    void maxTxSize() {
        byte[] cbor = ApplyTxErrorEncoder.encode(List.of(failure(ConwayPredicate.MAX_TX_SIZE,
                new PredicatePayload.MaxTxSize(BigInteger.valueOf(16_385), BigInteger.valueOf(16_384)))));

        assertThat(HexUtil.encodeHexString(cbor)).isEqualTo("81" + UTXO + "8303" + "194001" + "194000");
    }

    /*
     * FeeTooSmallUTxO (Mismatch RelGTEQ Coin) is tag 5 with swapMismatch (Conway Rules/Utxo.hs:323): expected (the
     * minimum fee) first, then supplied (BaseTypes.hs:804-806; the (a, a) group, Binary/Group.hs:56-59).
     */
    @Test
    void feeTooSmall() {
        byte[] cbor = ApplyTxErrorEncoder.encode(List.of(failure(ConwayPredicate.FEE_TOO_SMALL,
                new PredicatePayload.FeeTooSmall(BigInteger.valueOf(170_000), BigInteger.valueOf(170_001)))));

        assertThat(HexUtil.encodeHexString(cbor)).isEqualTo("81" + UTXO + "8305" + "1a00029811" + "1a00029810");
    }

    /*
     * ValueNotConservedUTxO (Mismatch RelEQ (Value era)) is tag 6 (Conway Rules/Utxo.hs:324), consumed (supplied)
     * then produced (expected; Shelley Rules/Utxo.hs:519-520). A MaryValue is its coin without assets, else
     * [coin, multiAsset] (eras/mary/impl/.../Mary/Value.hs:334-341); the maps are in Ord order, an asset name by
     * ShortByteString's lexicographic order (:107-114, 154-155), so "aa" comes before "b" though it is longer.
     * Quantities are Integers, so a burnt (negative) one is a negative integer.
     */
    @Test
    void valueNotConserved() {
        LedgerValue consumed = new LedgerValue(BigInteger.valueOf(5_000_000), Map.of("11".repeat(28),
                Map.of("62", BigInteger.valueOf(-2), "6161", BigInteger.valueOf(3))));
        LedgerValue produced = LedgerValue.ofCoin(BigInteger.valueOf(5_000_001));

        byte[] cbor = ApplyTxErrorEncoder.encode(List.of(failure(ConwayPredicate.VALUE_NOT_CONSERVED,
                new PredicatePayload.ValueNotConserved(consumed, produced))));

        assertThat(HexUtil.encodeHexString(cbor)).isEqualTo("81" + UTXO + "8306"
                + "82" + "1a004c4b40" + "a1" + "581c" + "11".repeat(28) + "a2" + "426161" + "03" + "4162" + "21"
                + "1a004c4b41");
    }

    /*
     * MissingVKeyWitnessesUTXOW (NonEmptySet (KeyHash Witness)) is UTXOW tag 2 (Conway Rules/Utxow.hs:252), directly
     * under ConwayUtxowFailure; a key hash is its 28 bytes.
     */
    @Test
    void missingVKeyWitnesses() {
        TreeSet<String> missing = new TreeSet<>(List.of("cc".repeat(28), "bb".repeat(28)));

        byte[] cbor = ApplyTxErrorEncoder.encode(List.of(failure(ConwayPredicate.MISSING_VKEY_WITNESSES,
                new PredicatePayload.MissingVKeyWitnesses(missing))));

        assertThat(HexUtil.encodeHexString(cbor)).isEqualTo("81" + "8201" + "8202" + SET_TAG + "82"
                + "581c" + "bb".repeat(28) + "581c" + "cc".repeat(28));
    }

    /** A failure without an encoding is ConwayMempoolFailure with its message, in the list's order. */
    @Test
    void unmappedFailuresAreMempoolFailureText() {
        LedgerFailure unmapped = ConwayPredicate.EX_UNITS_TOO_BIG.failure("too big");
        byte[] cbor = ApplyTxErrorEncoder.encode(List.of(unmapped, failure(ConwayPredicate.MAX_TX_SIZE,
                new PredicatePayload.MaxTxSize(BigInteger.TWO, BigInteger.ONE))));

        String text = "UTXO.ExUnitsTooBigUTxO: too big";
        assertThat(HexUtil.encodeHexString(cbor)).isEqualTo("82" + "8207" + "78" + String.format("%02x",
                text.length()) + HexUtil.encodeHexString(text.getBytes()) + UTXO + "8303" + "02" + "01");
    }

    private static LedgerFailure failure(ConwayPredicate predicate, PredicatePayload payload) {
        LedgerFailure failure = predicate.failure(payload);
        assertThat(failure.detail()).isEqualTo(payload.detail());
        return failure;
    }
}
