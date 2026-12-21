package org.yanoproject.runtime.server.local;

import co.nstant.in.cbor.model.Array;
import co.nstant.in.cbor.model.DataItem;
import co.nstant.in.cbor.model.NegativeInteger;
import co.nstant.in.cbor.model.Special;
import co.nstant.in.cbor.model.UnsignedInteger;
import com.bloxbean.cardano.yaci.core.model.ProtocolParamUpdate;
import com.bloxbean.cardano.yaci.core.util.CborSerializationUtil;
import com.bloxbean.cardano.yaci.core.util.HexUtil;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.yanoproject.api.util.CostModelUtil;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Turns the protocol parameters the ledger tracks for an epoch into the Conway parameters GetCurrentPParams answers
 * with: the 31 fields {@code ConwayPParamsEncoder} encodes, each copied as tracked.
 * <p>
 * The source is the tracker's {@link ProtocolParamUpdate} rather than the domain {@code ProtocolParamsSnapshot},
 * because the snapshot holds rationals as decimals, which loses the numerator and denominator the node sends (2/3
 * has no exact decimal; 1/5 would come back as 2/10).
 * <p>
 * Cost models are normalised to the CBOR of a definite list of their costs. The tracker keeps an on-chain model as
 * the update's CBOR hex but a genesis-seeded one as a JSON array, so both forms of one list end up as the same bytes.
 */
final class PParamsMapper {
    private static final ObjectMapper JSON = new ObjectMapper();

    private PParamsMapper() {
    }

    static ProtocolParamUpdate toConway(ProtocolParamUpdate tracked) {
        return ProtocolParamUpdate.builder()
                .minFeeA(tracked.getMinFeeA())
                .minFeeB(tracked.getMinFeeB())
                .maxBlockSize(tracked.getMaxBlockSize())
                .maxTxSize(tracked.getMaxTxSize())
                .maxBlockHeaderSize(tracked.getMaxBlockHeaderSize())
                .keyDeposit(tracked.getKeyDeposit())
                .poolDeposit(tracked.getPoolDeposit())
                .maxEpoch(tracked.getMaxEpoch())
                .nOpt(tracked.getNOpt())
                .poolPledgeInfluence(tracked.getPoolPledgeInfluence())
                .expansionRate(tracked.getExpansionRate())
                .treasuryGrowthRate(tracked.getTreasuryGrowthRate())
                .protocolMajorVer(tracked.getProtocolMajorVer())
                .protocolMinorVer(tracked.getProtocolMinorVer())
                .minPoolCost(tracked.getMinPoolCost())
                .adaPerUtxoByte(tracked.getAdaPerUtxoByte())
                .costModels(costModels(tracked.getCostModels()))
                .priceMem(tracked.getPriceMem())
                .priceStep(tracked.getPriceStep())
                .maxTxExMem(tracked.getMaxTxExMem())
                .maxTxExSteps(tracked.getMaxTxExSteps())
                .maxBlockExMem(tracked.getMaxBlockExMem())
                .maxBlockExSteps(tracked.getMaxBlockExSteps())
                .maxValSize(tracked.getMaxValSize())
                .collateralPercent(tracked.getCollateralPercent())
                .maxCollateralInputs(tracked.getMaxCollateralInputs())
                .poolVotingThresholds(tracked.getPoolVotingThresholds())
                .drepVotingThresholds(tracked.getDrepVotingThresholds())
                .committeeMinSize(tracked.getCommitteeMinSize())
                .committeeMaxTermLength(tracked.getCommitteeMaxTermLength())
                .govActionLifetime(tracked.getGovActionLifetime())
                .govActionDeposit(tracked.getGovActionDeposit())
                .drepDeposit(tracked.getDrepDeposit())
                .drepActivity(tracked.getDrepActivity())
                .minFeeRefScriptCostPerByte(tracked.getMinFeeRefScriptCostPerByte())
                .build();
    }

    private static Map<Integer, String> costModels(Map<Integer, String> tracked) {
        if (tracked == null) {
            return null;
        }
        Map<Integer, String> normalised = new TreeMap<>();
        tracked.forEach((language, model) -> normalised.put(language, costModelHex(language, model)));
        return normalised;
    }

    /** @return the CBOR hex of a definite list of the model's costs */
    static String costModelHex(int language, String model) {
        Array costs = new Array();
        for (BigInteger cost : costs(language, model)) {
            costs.add(cost.signum() >= 0 ? new UnsignedInteger(cost) : new NegativeInteger(cost));
        }
        return HexUtil.encodeHexString(CborSerializationUtil.serialize(costs, false));
    }

    private static List<BigInteger> costs(int language, String model) {
        String trimmed = model.trim();
        if (trimmed.startsWith("[") || trimmed.startsWith("{")) {
            Object parsed;
            try {
                parsed = JSON.readValue(trimmed, Object.class);
            } catch (JsonProcessingException e) {
                throw new IllegalStateException("cost model " + language + " is not valid JSON", e);
            }
            return CostModelUtil.canonicalCostModelList("PlutusV" + (language + 1), parsed).stream()
                    .map(BigInteger::valueOf)
                    .toList();
        }
        Array stored = (Array) CborSerializationUtil.deserializeOne(HexUtil.decodeHexString(trimmed));
        List<BigInteger> costs = new ArrayList<>();
        for (DataItem cost : stored.getDataItems()) {
            if (!Special.BREAK.equals(cost)) {
                costs.add(((co.nstant.in.cbor.model.Number) cost).getValue());
            }
        }
        return costs;
    }
}
