package org.yanoproject.runtime.server.local;

import com.bloxbean.cardano.yaci.core.model.Era;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class EraStartsTest {
    private static final long MAINNET = 764824073;
    private static final long DEVNET = 42;

    @Test
    void snapshotBootstrappedMainnetTakesTheUnrecordedStartsFromTheNetwork() {
        Map<Era, Long> starts = EraStarts.resolve(MAINNET, Map.of(Era.Conway, 133660800L), 150_000_000L);

        assertThat(starts).containsExactlyInAnyOrderEntriesOf(Map.of(
                Era.Byron, 0L, Era.Shelley, 4492800L, Era.Allegra, 16588800L, Era.Mary, 23068800L,
                Era.Alonzo, 39916800L, Era.Babbage, 72316800L, Era.Conway, 133660800L));
    }

    @Test
    void aRecordedStartContradictingTheNetworkIsAnError() {
        assertThatThrownBy(() -> EraStarts.resolve(MAINNET, Map.of(Era.Conway, 140000000L), 150_000_000L))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Conway start 140000000");
    }

    @Test
    void devnetStartingInConwayHasZeroLengthEarlierEras() {
        Map<Era, Long> starts = EraStarts.resolve(DEVNET, Map.of(Era.Conway, 0L), 500);

        assertThat(starts).hasSize(7).allSatisfy((era, start) -> assertThat(start).isZero());
    }

    @Test
    void anUnknownNetworksUnrecordedStartBetweenDifferentSlotsIsAnError() {
        assertThatThrownBy(() -> EraStarts.resolve(DEVNET, Map.of(Era.Shelley, 0L, Era.Conway, 4320L), 5000))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("start of Babbage is not recorded");
    }

    @Test
    void aChainWithBlocksButNoRecordedEraIsAnError() {
        assertThat(EraStarts.resolve(DEVNET, Map.of(), -1)).isEqualTo(Map.of(Era.Byron, 0L));
        assertThatThrownBy(() -> EraStarts.resolve(DEVNET, Map.of(), 10))
                .isInstanceOf(IllegalStateException.class);
    }
}
