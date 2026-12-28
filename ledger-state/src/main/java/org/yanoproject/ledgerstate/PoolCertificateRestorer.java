package org.yanoproject.ledgerstate;

import com.bloxbean.cardano.client.common.cbor.CborSpan;
import com.bloxbean.cardano.client.transaction.raw.RawBlock;
import com.bloxbean.cardano.client.transaction.spec.cert.PoolRegistration;
import com.bloxbean.cardano.yaci.core.util.HexUtil;
import org.rocksdb.ColumnFamilyHandle;
import org.rocksdb.RocksDB;
import org.rocksdb.RocksDBException;
import org.rocksdb.WriteBatch;
import org.rocksdb.WriteOptions;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.yanoproject.api.genesis.GenesisPool;
import org.yanoproject.api.util.EpochSlotCalc;
import org.yanoproject.ledgerstate.AccountStateCborCodec.PoolRegistrationData;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.Consumer;

import static org.yanoproject.ledgerstate.DefaultAccountStateStore.PREFIX_POOL_DEPOSIT;
import static org.yanoproject.ledgerstate.DefaultAccountStateStore.PREFIX_POOL_PARAMS_HIST;
import static org.yanoproject.ledgerstate.DefaultAccountStateStore.poolDepositKey;
import static org.yanoproject.ledgerstate.DefaultAccountStateStore.poolParamsHistKey;
import static org.yanoproject.ledgerstate.DefaultAccountStateStore.poolRegSlotKey;

/**
 * Reads missing pool registration certificates back from the stored blocks.
 *
 * <p>Only the active and the pending registration of each registered pool matter. Their history rows are keyed by
 * activation epoch, which gives the epoch to read: a fresh registration is active two epochs later and its slot is
 * recorded, an update is active three epochs later and the last one in an epoch wins. Work is found from the rows
 * themselves, so an interrupted run continues and a complete database costs one scan of the pools.</p>
 */
public final class PoolCertificateRestorer {
    private static final Logger log = LoggerFactory.getLogger(PoolCertificateRestorer.class);
    private static final int MAX_READERS = 4;
    private static final int POOL_ID_LENGTH = 28;

    /** Passes the canonical blocks of an inclusive slot range to a visitor, in slot order. Called concurrently. */
    @FunctionalInterface
    public interface BlockSource {
        void visit(long fromSlot, long toSlot, Consumer<byte[]> visitor);
    }

    public record Result(int restored, int unresolved) {
    }

    private record Range(long from, long to) implements Comparable<Range> {
        @Override
        public int compareTo(Range other) {
            int order = Long.compare(from, other.from);
            return order != 0 ? order : Long.compare(to, other.to);
        }
    }

    /** One registration to complete. The newest one is also the pool's live record. */
    private record Row(String pool, byte[] historyKey, PoolRegistrationData data, boolean live, boolean fresh) {
    }

    private final RocksDB db;
    private final ColumnFamilyHandle state;
    private final EpochSlotCalc epochs;
    private final long appliedSlot;

    PoolCertificateRestorer(RocksDB db, ColumnFamilyHandle state, EpochSlotCalc epochs, long appliedSlot) {
        this.db = db;
        this.state = state;
        this.epochs = epochs;
        this.appliedSlot = appliedSlot;
    }

    Result restore(BlockSource blocks, List<GenesisPool> genesisPools) throws RocksDBException {
        if (appliedSlot < 0) return new Result(0, 0);
        var genesis = new HashMap<String, GenesisPool>();
        genesisPools.forEach(pool -> genesis.put(pool.poolHash(), pool));
        var work = new TreeMap<Range, List<Row>>();
        int restored = 0;
        int rows = 0;
        for (String pool : registeredPools()) {
            for (Row row : incompleteRows(pool)) {
                rows++;
                int active = ByteBuffer.wrap(row.historyKey()).getInt(1 + POOL_ID_LENGTH);
                if (active == 0) {
                    var declared = genesis.get(pool);
                    if (declared != null && write(row, GenesisRegistration.certificate(declared))) restored++;
                    continue;
                }
                long slot = row.fresh() ? registrationSlot(pool) : -1;
                var range = row.fresh() ? new Range(slot, slot) : epoch(active - 3);
                if (range != null) work.computeIfAbsent(range, r -> new ArrayList<>()).add(row);
            }
        }
        if (!work.isEmpty()) {
            log.info("Restoring {} pool registration certificates from {} block ranges", rows, work.size());
            restored += read(blocks, work);
        }
        int unresolved = rows - restored;
        if (unresolved > 0) {
            log.warn("{} pool registration certificates could not be restored. A Dijkstra update of such a pool cannot "
                    + "be validated; sync from origin if the stored blocks were pruned", unresolved);
        }
        return new Result(restored, unresolved);
    }

    private int read(BlockSource blocks, Map<Range, List<Row>> work) throws RocksDBException {
        int restored = 0;
        int done = 0;
        int readers = Math.clamp(Runtime.getRuntime().availableProcessors(), 1, MAX_READERS);
        try (var pool = Executors.newFixedThreadPool(readers)) {
            var futures = new ArrayList<Future<Integer>>();
            work.forEach((range, rows) -> futures.add(pool.submit(() -> read(blocks, range, rows))));
            for (var future : futures) {
                try {
                    restored += future.get();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    pool.shutdownNow();
                    throw new IllegalStateException("Interrupted while restoring pool certificates", e);
                } catch (ExecutionException e) {
                    pool.shutdownNow();
                    throw new IllegalStateException("Failed to restore pool certificates", e.getCause());
                }
                if (++done % 100 == 0) log.info("Pool certificates: {} of {} block ranges read", done, work.size());
            }
        }
        return restored;
    }

    private int read(BlockSource blocks, Range range, List<Row> rows) throws RocksDBException {
        var first = new HashMap<String, String>();
        var last = new HashMap<String, String>();
        var wanted = new HashSet<String>();
        rows.forEach(row -> wanted.add(row.pool()));
        blocks.visit(range.from(), range.to(), raw -> collect(raw, wanted, first, last));
        int restored = 0;
        for (Row row : rows) {
            String certificate = (row.fresh() ? first : last).get(row.pool());
            if (certificate != null && write(row, certificate)) restored++;
        }
        return restored;
    }

    private static void collect(byte[] bytes, Set<String> wanted, Map<String, String> first, Map<String, String> last) {
        var block = RawBlock.of(bytes);
        var bodies = block.transactionBodies().items();
        if (bodies.isEmpty()) return;
        int[] invalid = block.invalidTxIndexes();
        for (int i = 0; i < bodies.size(); i++) {
            int index = i;
            if (Arrays.stream(invalid).anyMatch(failed -> failed == index)) continue;
            var certificates = bodies.get(i).field(4);
            if (certificates.isEmpty()) continue;
            for (CborSpan certificate : certificates.get().untagIf(258).items()) {
                if (certificate.get(0).asLong() != 3) continue;
                String pool = HexUtil.encodeHexString(certificate.get(1).byteString());
                if (!wanted.contains(pool)) continue;
                String hex = HexUtil.encodeHexString(certificate.bytes());
                first.putIfAbsent(pool, hex);
                last.put(pool, hex);
            }
        }
    }

    private boolean write(Row row, String certificate) throws RocksDBException {
        var old = row.data();
        if (!describes(certificate, row.pool(), old)) return false;
        byte[] value = AccountStateCborCodec.encodePoolRegistration(new PoolRegistrationData(old.deposit(),
                old.marginNum(), old.marginDen(), old.cost(), old.pledge(), old.rewardAccount(), old.owners(),
                old.vrfKeyHash(), old.blsPublicKey(), old.blsProof(), old.blsRegisteredIn(), certificate));
        try (var batch = new WriteBatch(); var options = new WriteOptions()) {
            batch.put(state, row.historyKey(), value);
            if (row.live()) batch.put(state, poolDepositKey(row.pool()), value);
            db.write(options, batch);
        }
        return true;
    }

    private static boolean describes(String certificate, String pool, PoolRegistrationData data) {
        PoolRegistration cert;
        try {
            cert = PoolRegistration.deserialize(certificate);
        } catch (Exception e) {
            throw new IllegalStateException("Unreadable registration certificate of pool " + pool, e);
        }
        return HexUtil.encodeHexString(cert.getOperator()).equals(pool)
                && HexUtil.encodeHexString(cert.getVrfKeyHash()).equals(data.vrfKeyHash())
                && cert.getPledge().equals(data.pledge()) && cert.getCost().equals(data.cost())
                && cert.getMargin().getNumerator().multiply(data.marginDen())
                        .equals(data.marginNum().multiply(cert.getMargin().getDenominator()))
                && cert.getRewardAccount().equals(data.rewardAccount())
                && cert.getPoolOwners().equals(data.owners());
    }

    private List<String> registeredPools() throws RocksDBException {
        var pools = new ArrayList<String>();
        try (var it = db.newIterator(state)) {
            for (it.seek(new byte[]{PREFIX_POOL_DEPOSIT});
                 it.isValid() && it.key()[0] == PREFIX_POOL_DEPOSIT; it.next()) {
                String pool = HexUtil.encodeHexString(Arrays.copyOfRange(it.key(), 1, it.key().length));
                pools.add(pool);
            }
            it.status();
        }
        return pools;
    }

    private List<Row> incompleteRows(String pool) throws RocksDBException {
        var rows = new ArrayList<Row>();
        int currentEpoch = epochs.slotToEpoch(appliedSlot);
        byte[] prefix = Arrays.copyOf(poolParamsHistKey(pool, 0), 1 + POOL_ID_LENGTH);
        try (var it = db.newIterator(state)) {
            boolean live = true;
            for (it.seekForPrev(poolParamsHistKey(pool, Integer.MAX_VALUE));
                 it.isValid() && it.key()[0] == PREFIX_POOL_PARAMS_HIST
                         && Arrays.equals(prefix, Arrays.copyOf(it.key(), prefix.length)); it.prev()) {
                byte[] key = it.key();
                int active = ByteBuffer.wrap(key).getInt(prefix.length);
                var data = AccountStateCborCodec.decodePoolRegistration(it.value());
                if (data.certificateCbor() == null) {
                    long slot = registrationSlot(pool);
                    boolean fresh = slot >= 0 && epochs.slotToEpoch(slot) == active - 2;
                    rows.add(new Row(pool, key, data, live, fresh));
                }
                live = false;
                if (active <= currentEpoch + 2) break;
            }
            it.status();
        }
        return rows;
    }

    private long registrationSlot(String pool) throws RocksDBException {
        byte[] value = db.get(state, poolRegSlotKey(pool));
        return value == null ? -1 : ByteBuffer.wrap(value).getLong();
    }

    private Range epoch(int epoch) {
        if (epoch < 0) return null;
        long from = epochs.epochToStartSlot(epoch);
        long to = Math.min(epochs.epochToStartSlot(epoch + 1) - 1, appliedSlot);
        return from <= to ? new Range(from, to) : null;
    }
}
