package org.yanoproject.runtime.server.local;

import com.bloxbean.cardano.yaci.core.util.HexUtil;
import org.yanoproject.api.utxo.model.AssetAmount;
import org.yanoproject.api.utxo.model.Outpoint;
import org.yanoproject.api.utxo.model.Utxo;
import org.yanoproject.ledger.rules.conway.tx.AddressBytes;
import org.yanoproject.ledger.rules.conway.tx.RawScript;

import java.io.ByteArrayOutputStream;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Function;

/**
 * Encodes an output the way cardano-node does when it answers a local state query: from its ledger types, not from
 * the bytes on chain. The rules are those of the ledger cardano-node 11.0.1 builds with (CHaP index-state 2026-05-02:
 * cardano-ledger-babbage 1.13.0.0, -mary 1.10.0.0, -alonzo 1.15.0.1, -allegra 1.9.0.0, -core 1.20.0.0, -binary
 * 1.8.1.0):
 * <ul>
 *   <li>{@code EncCBOR (BabbageTxOut era)}, eras/babbage/impl/src/Cardano/Ledger/Babbage/TxOut.hs:506-511: without an
 *       inline datum or a reference script the array {@code [addr, value]} or {@code [addr, value, datumHash]};
 *       otherwise {@code encodeTxOut}, :594-600, the map {@code {0: addr, 1: value, 2: datum, 3: tag24(script)}}
 *       with absent fields left out. The compact constructors for ada-only base addresses
 *       ({@code TxOut_AddrHash28_AdaOnly*}) are matched through the {@code TxOutCompact}/{@code TxOutCompactDH}
 *       patterns (:474-494), so they encode the same way.</li>
 *   <li>The address is its bytes as a byte string ({@code EncCBOR CompactAddr},
 *       libs/cardano-ledger-core/src/Cardano/Ledger/Address.hs:950-951).</li>
 *   <li>A value is its coin when it has no assets, else {@code [coin, multiAsset]}
 *       (eras/mary/impl/src/Cardano/Ledger/Mary/Value.hs:334-341). {@code MultiAsset} is a
 *       {@code Map PolicyID (Map AssetName Integer)} (:154-155), so its keys come in their {@code Ord} order: a policy
 *       id by its bytes, an asset name by {@code ShortByteString}'s order (:107-114), lexicographic and then by
 *       length, not CBOR's length-first canonical order. A map is written by {@code encodeMap}
 *       (libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Encoding/Encoder.hs:395-400, 428-436): a definite length
 *       up to 23 entries, indefinite above.</li>
 *   <li>A datum is {@code [0, hash]} or {@code [1, tag24(bytes)]} with the datum's own bytes
 *       (libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/Data.hs:151-152, 231-235).</li>
 *   <li>A reference script is {@code encodeNestedCbor} of the script
 *       (libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Encoding.hs:82-85): tag 24 over {@code [language,
 *       script]} (eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Scripts.hs:605-613), a native script with its own bytes
 *       (memoized, eras/allegra/impl/src/Cardano/Ledger/Allegra/Scripts.hs:229-240) and a Plutus script as a
 *       definite byte string of its {@code PlutusBinary}.</li>
 * </ul>
 */
public final class TxOutEncoder {
    private static final int UNSIGNED = 0;
    private static final int BYTES = 2;
    private static final int ARRAY = 4;
    private static final int MAP = 5;
    private static final int TAG = 6;
    private static final int ENCODED_CBOR = 24;
    private static final int INDEFINITE_MAP = 0xbf;
    private static final int BREAK = 0xff;
    private static final int DEFINITE_LENGTH_THRESHOLD = 23;
    private static final BigInteger WORD64_LIMIT = BigInteger.ONE.shiftLeft(64);

    private TxOutEncoder() {
    }

    /**
     * @param utxo              the output
     * @param scriptBytesByHash the stored reference script by its hash: {@code [language, script]}, as on chain
     * @return the output's {@code TxOut} CBOR
     * @throws IllegalStateException when the output's reference script is not in the store
     */
    public static byte[] encode(Utxo utxo, Function<String, byte[]> scriptBytesByHash) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] address = AddressBytes.fromCcl(utxo.address());
        byte[] script = utxo.referenceScriptHash() == null ? null
                : referenceScript(utxo.outpoint(), utxo.referenceScriptHash(), scriptBytesByHash);
        if (utxo.inlineDatum() == null && script == null) {
            head(out, ARRAY, utxo.datumHash() == null ? 2 : 3);
            bytes(out, address);
            value(out, utxo);
            if (utxo.datumHash() != null) {
                bytes(out, HexUtil.decodeHexString(utxo.datumHash()));
            }
            return out.toByteArray();
        }
        boolean datum = utxo.inlineDatum() != null || utxo.datumHash() != null;
        head(out, MAP, 2 + (datum ? 1 : 0) + (script == null ? 0 : 1));
        head(out, UNSIGNED, 0);
        bytes(out, address);
        head(out, UNSIGNED, 1);
        value(out, utxo);
        if (datum) {
            head(out, UNSIGNED, 2);
            head(out, ARRAY, 2);
            if (utxo.inlineDatum() != null) {
                head(out, UNSIGNED, 1);
                head(out, TAG, ENCODED_CBOR);
                bytes(out, utxo.inlineDatum());
            } else {
                head(out, UNSIGNED, 0);
                bytes(out, HexUtil.decodeHexString(utxo.datumHash()));
            }
        }
        if (script != null) {
            head(out, UNSIGNED, 3);
            head(out, TAG, ENCODED_CBOR);
            bytes(out, script);
        }
        return out.toByteArray();
    }

    /** @return {@code [language, script]} as the ledger encodes it */
    private static byte[] referenceScript(Outpoint outpoint, String hash, Function<String, byte[]> scriptBytesByHash) {
        byte[] stored = scriptBytesByHash.apply(hash);
        if (stored == null) {
            throw new IllegalStateException("reference script " + hash + " of output " + outpoint.txHash() + "#"
                    + outpoint.index() + " is not in the script store");
        }
        RawScript script = RawScript.fromScriptRef(stored);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        head(out, ARRAY, 2);
        head(out, UNSIGNED, script.language());
        if (script.isNative()) {
            out.writeBytes(script.bytes());
        } else {
            bytes(out, script.bytes());
        }
        return out.toByteArray();
    }

    private static void value(ByteArrayOutputStream out, Utxo utxo) {
        if (utxo.assets() == null || utxo.assets().isEmpty()) {
            unsigned(out, utxo.lovelace());
            return;
        }
        Map<byte[], Map<byte[], BigInteger>> multiAsset = new TreeMap<>(Arrays::compareUnsigned);
        for (AssetAmount asset : utxo.assets()) {
            byte[] name = asset.assetName() == null ? new byte[0] : HexUtil.decodeHexString(asset.assetName());
            multiAsset.computeIfAbsent(HexUtil.decodeHexString(asset.policyId()),
                            policy -> new TreeMap<>(Arrays::compareUnsigned))
                    .merge(name, asset.quantity(), BigInteger::add);
        }
        head(out, ARRAY, 2);
        unsigned(out, utxo.lovelace());
        mapHead(out, multiAsset.size());
        multiAsset.forEach((policy, assets) -> {
            bytes(out, policy);
            mapHead(out, assets.size());
            assets.forEach((name, quantity) -> {
                bytes(out, name);
                unsigned(out, quantity);
            });
            mapEnd(out, assets.size());
        });
        mapEnd(out, multiAsset.size());
    }

    /** Opens a map of {@code size} entries: a definite length up to {@link #DEFINITE_LENGTH_THRESHOLD}, else indefinite. */
    private static void mapHead(ByteArrayOutputStream out, int size) {
        if (size > DEFINITE_LENGTH_THRESHOLD) {
            out.write(INDEFINITE_MAP);
        } else {
            head(out, MAP, size);
        }
    }

    /** Closes a map opened by {@link #mapHead}. */
    private static void mapEnd(ByteArrayOutputStream out, int size) {
        if (size > DEFINITE_LENGTH_THRESHOLD) {
            out.write(BREAK);
        }
    }

    private static void bytes(ByteArrayOutputStream out, byte[] bytes) {
        head(out, BYTES, bytes.length);
        out.writeBytes(bytes);
    }

    private static void unsigned(ByteArrayOutputStream out, BigInteger value) {
        if (value.signum() < 0 || value.compareTo(WORD64_LIMIT) >= 0) {
            throw new IllegalArgumentException("an output amount is a Word64: " + value);
        }
        head(out, UNSIGNED, value.longValue());
    }

    /** Writes a CBOR head with the shortest argument; {@code argument} is unsigned. */
    private static void head(ByteArrayOutputStream out, int major, long argument) {
        int type = major << 5;
        if (Long.compareUnsigned(argument, 24) < 0) {
            out.write(type | (int) argument);
        } else if (Long.compareUnsigned(argument, 0x100) < 0) {
            out.write(type | 24);
            out.write((int) argument);
        } else if (Long.compareUnsigned(argument, 0x1_0000) < 0) {
            out.write(type | 25);
            writeBigEndian(out, argument, 2);
        } else if (Long.compareUnsigned(argument, 0x1_0000_0000L) < 0) {
            out.write(type | 26);
            writeBigEndian(out, argument, 4);
        } else {
            out.write(type | 27);
            writeBigEndian(out, argument, 8);
        }
    }

    private static void writeBigEndian(ByteArrayOutputStream out, long value, int length) {
        for (int shift = (length - 1) * 8; shift >= 0; shift -= 8) {
            out.write((int) (value >>> shift));
        }
    }
}
