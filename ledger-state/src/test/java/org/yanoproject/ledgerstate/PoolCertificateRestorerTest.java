package org.yanoproject.ledgerstate;

import com.bloxbean.cardano.client.transaction.spec.cert.PoolRegistration;
import com.bloxbean.cardano.yaci.core.model.Block;
import com.bloxbean.cardano.yaci.core.model.Era;
import com.bloxbean.cardano.yaci.core.model.PoolParams;
import com.bloxbean.cardano.yaci.core.model.ProtocolParamUpdate;
import com.bloxbean.cardano.yaci.core.model.TransactionBody;
import com.bloxbean.cardano.yaci.core.model.certs.PoolRetirement;
import com.bloxbean.cardano.yaci.core.types.UnitInterval;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;
import org.yanoproject.api.EpochParamProvider;
import org.yanoproject.api.events.BlockAppliedEvent;
import org.yanoproject.api.genesis.GenesisPool;
import org.yanoproject.ledgerstate.test.TestRocksDBHelper;

import java.math.BigInteger;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** State written before certificates were kept has only the extracted parameters. The stored blocks have the rest. */
class PoolCertificateRestorerTest {
    private static final String POOL = "aa".repeat(28);
    private static final String OTHER = "bb".repeat(28);
    private static final String OWNER = "11".repeat(28);
    private static final long EPOCH = 432000L;

    @TempDir
    Path tempDir;
    private TestRocksDBHelper rocks;
    private DefaultAccountStateStore store;
    private final TreeMap<Long, byte[]> chain = new TreeMap<>();
    private final AtomicInteger visited = new AtomicInteger();
    private List<GenesisPool> genesis = List.of();
    private long number;

    @BeforeEach
    void open() throws Exception {
        rocks = TestRocksDBHelper.create(tempDir);
        store = new DefaultAccountStateStore(rocks.db(), rocks.cfSupplier(), LoggerFactory.getLogger(getClass()), true);
    }

    @AfterEach
    void close() throws Exception {
        rocks.close();
    }

    @Test
    void restoresTheActiveAndThePendingCertificate() throws Exception {
        apply(Era.Babbage, at(10, 5), cert(POOL, "b1", "first"));
        apply(Era.Conway, at(20, 5), cert(POOL, "b1", "old"));
        apply(Era.Conway, at(20, 9), cert(POOL, "b2", "active"), cert(OTHER, "c1", "other"));
        apply(Era.Conway, at(22, 1), cert(POOL, "b3", "pending"));
        assertThat(live(POOL).certificateCbor()).isNull();

        var result = restore();

        assertThat(result.unresolved()).isZero();
        assertThat(url(live(POOL))).isEqualTo("pending");
        assertThat(url(store.getPoolRegistrationDataAtEpoch(POOL, 25).orElseThrow())).isEqualTo("pending");
        assertThat(url(store.getPoolRegistrationDataAtEpoch(POOL, 24).orElseThrow())).isEqualTo("active");
        assertThat(url(live(OTHER))).isEqualTo("other");
        assertThat(live(POOL).deposit()).isEqualTo(live(OTHER).deposit());
    }

    @Test
    void readsNoBlocksOnceEveryPoolIsComplete() throws Exception {
        apply(Era.Conway, at(10, 5), cert(POOL, "b1", "first"));
        assertThat(restore().restored()).isPositive();
        visited.set(0);

        assertThat(restore()).isEqualTo(new PoolCertificateRestorer.Result(0, 0));
        assertThat(visited).hasValue(0);
    }

    @Test
    void separatesTheFreshRegistrationFromAnUpdateInTheSameEpoch() throws Exception {
        apply(Era.Conway, at(10, 5), cert(POOL, "b1", "fresh"));
        apply(Era.Conway, at(10, 9), cert(POOL, "b1", "update"));

        restore();

        assertThat(url(store.getPoolRegistrationDataAtEpoch(POOL, 12).orElseThrow())).isEqualTo("fresh");
        assertThat(url(live(POOL))).isEqualTo("update");
    }

    @Test
    void usesTheRegistrationThatFollowedARetirement() throws Exception {
        apply(Era.Conway, at(10, 5), cert(POOL, "b1", "before"));
        store.applyBlock(new BlockAppliedEvent(Era.Conway, at(11, 1), ++number, "hash" + number, Block.builder()
                .transactionBodies(List.of(TransactionBody.builder().certificates(new ArrayList<>(List.of(
                        PoolRetirement.builder().poolKeyHash(POOL).epoch(12).build()))).build())).build()));
        apply(Era.Conway, at(12, 5), cert(POOL, "b1", "after"));

        restore();

        assertThat(url(live(POOL))).isEqualTo("after");
    }

    @Test
    void ignoresFailedTransactionsAndBlocksPastTheAppliedState() throws Exception {
        apply(Era.Conway, at(10, 5), cert(POOL, "b1", "first"));
        apply(Era.Conway, at(20, 5), cert(POOL, "b1", "applied"));
        chain.put(at(20, 6), block(Era.Conway, true, cert(POOL, "b1", "failed")));
        apply(Era.Conway, at(20, 7));
        chain.put(at(20, 8), block(Era.Conway, false, cert(POOL, "b1", "not applied")));

        restore();

        assertThat(url(live(POOL))).isEqualTo("applied");
    }

    @Test
    void leavesAPoolAloneWhenTheStoredBlocksDoNotMatchIt() throws Exception {
        apply(Era.Conway, at(10, 5), cert(POOL, "b1", "first"));
        chain.put(at(10, 5), block(Era.Conway, false, cert(POOL, "b9", "different")));

        assertThat(restore()).isEqualTo(new PoolCertificateRestorer.Result(0, 1));
        assertThat(live(POOL).certificateCbor()).isNull();
    }

    @Test
    void takesAGenesisPoolFromTheGenesisFile() throws Exception {
        apply(Era.Conway, at(10, 5));
        var pool = new GenesisPool(POOL, "b1".repeat(32), BigInteger.ZERO, BigInteger.valueOf(20), BigInteger.ZERO,
                BigInteger.ONE, "e0" + OWNER, Set.of(OWNER), List.of(), "genesis", "ee".repeat(32));
        byte[] row = AccountStateCborCodec.encodePoolRegistration(new AccountStateCborCodec.PoolRegistrationData(
                BigInteger.TEN, BigInteger.ZERO, BigInteger.ONE, BigInteger.valueOf(20), BigInteger.ZERO, "e0" + OWNER,
                Set.of(OWNER), "b1".repeat(32)));
        rocks.db().put(rocks.cfState(), DefaultAccountStateStore.poolDepositKey(POOL), row);
        rocks.db().put(rocks.cfState(), DefaultAccountStateStore.poolParamsHistKey(POOL, 0), row);
        genesis = List.of(pool);

        assertThat(restore()).isEqualTo(new PoolCertificateRestorer.Result(1, 0));
        assertThat(url(live(POOL))).isEqualTo("genesis");
        assertThat(live(POOL).deposit()).isEqualTo(BigInteger.TEN);
    }

    @Test
    void keepsCertificatesFromEveryEraOnceDijkstraIsConfigured() throws Exception {
        var tracker = new EpochParamTracker(new EpochParamProvider() {
            @Override public BigInteger getKeyDeposit(long epoch) { return BigInteger.valueOf(2_000_000); }
            @Override public BigInteger getPoolDeposit(long epoch) { return BigInteger.valueOf(500_000_000); }
        }, true);
        tracker.setDijkstraUpgrade(ProtocolParamUpdate.builder().leiosCommitteeSize(900).build());
        store.setParamTracker(tracker);
        String cert = cert(POOL, "b1", "babbage");

        store.applyBlock(new BlockAppliedEvent(Era.Babbage, at(10, 5), 1, "hash", Block.builder()
                .transactionBodies(List.of(tx("a10481" + cert, cert))).build()));

        assertThat(url(live(POOL))).isEqualTo("babbage");
    }

    private PoolCertificateRestorer.Result restore() throws Exception {
        return store.restorePoolCertificates((from, to, visitor) -> chain.subMap(from, true, to, true).forEach((slot, raw) -> {
            visited.incrementAndGet();
            visitor.accept(raw);
        }), genesis);
    }

    private AccountStateCborCodec.PoolRegistrationData live(String pool) {
        return store.getPoolRegistrationData(pool).orElseThrow();
    }

    private static String url(AccountStateCborCodec.PoolRegistrationData data) throws Exception {
        assertThat(data.certificateCbor()).isNotNull();
        return PoolRegistration.deserialize(data.certificateCbor()).getPoolMetadataUrl();
    }

    private void apply(Era era, long slot, String... certs) {
        chain.put(slot, block(era, false, certs));
        // An older build ran without the transaction bytes, so nothing but the parameters was stored.
        store.applyBlock(new BlockAppliedEvent(era, slot, ++number, "hash" + number, Block.builder()
                .transactionBodies(List.of(tx(null, certs))).build()));
    }

    private static TransactionBody tx(String cbor, String... certs) {
        var parsed = new ArrayList<com.bloxbean.cardano.yaci.core.model.certs.Certificate>();
        for (String cert : certs) {
            parsed.add(com.bloxbean.cardano.yaci.core.model.certs.PoolRegistration.builder().poolParams(PoolParams.builder()
                    .operator(cert.substring(8, 64)).vrfKeyHash(cert.substring(68, 132))
                    .pledge(BigInteger.ZERO).cost(BigInteger.valueOf(20))
                    .margin(new UnitInterval(BigInteger.ZERO, BigInteger.ONE))
                    .rewardAccount("e0" + OWNER).poolOwners(Set.of(OWNER)).build()).build());
        }
        return TransactionBody.builder().cbor(cbor).certificates(parsed).build();
    }

    /** {@code [3, operator, vrf, pledge 0, cost 20, margin 0/1, account, [owner], [], [url, hash]]}. */
    private static String cert(String pool, String vrf, String url) {
        return "8a03581c" + pool + "5820" + vrf.repeat(32) + "0014d81e820001581de0" + OWNER + "81581c" + OWNER + "8082"
                + String.format("%02x", 0x60 + url.length()) + HexFormat.of().formatHex(url.getBytes()) + "5820" + "ee".repeat(32);
    }

    private static byte[] block(Era era, boolean failed, String... certs) {
        String body = certs.length == 0 ? "a0" : "a1048" + certs.length + String.join("", certs);
        return HexFormat.of().parseHex("820" + era.getValue() + "85" + "8280" + "40" + "81" + body + "81a0" + "a0"
                + (failed ? "8100" : "80"));
    }

    private static long at(int epoch, int slot) {
        return epoch * EPOCH + slot;
    }
}
