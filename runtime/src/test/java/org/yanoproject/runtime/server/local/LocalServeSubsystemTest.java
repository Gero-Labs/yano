package org.yanoproject.runtime.server.local;

import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.FindIntersect;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.Point;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.serializers.IntersectFoundSerializer;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.serializers.IntersectNotFoundSerializer;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.serializers.RollbackwardSerializer;
import com.bloxbean.cardano.yaci.core.protocol.handshake.messages.ProposedVersions;
import com.bloxbean.cardano.yaci.core.protocol.handshake.util.N2CVersionTableConstant;
import com.bloxbean.cardano.yaci.core.util.HexUtil;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.yanoproject.runtime.chain.InMemoryChainState;

import java.io.IOException;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.SocketChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

@Timeout(30)
class LocalServeSubsystemTest {
    private static final long MAGIC = 2;
    private static final int CHAIN_SYNC = 5;
    private static final byte[] REQUEST_NEXT = HexUtil.decodeHexString("8100");

    @TempDir
    Path dir;

    private final List<SocketChannel> connections = new ArrayList<>();
    private LocalServeSubsystem subsystem;

    @AfterEach
    void cleanUp() throws IOException {
        for (SocketChannel connection : connections) {
            connection.close();
        }
        if (subsystem != null) {
            subsystem.stop();
        }
    }

    @Test
    void servesChainSyncFromChainState() throws Exception {
        InMemoryChainState chain = new InMemoryChainState();
        byte[][] blocks = new byte[3][];
        for (int n = 1; n <= 3; n++) {
            blocks[n - 1] = storedBlock(n);
            chain.storeBlock(hash(n), (long) n, 10L * n, blocks[n - 1]);
        }
        Path socket = dir.resolve("n.sock");
        subsystem = new LocalServeSubsystem(socket, MAGIC, chain, null, null, null);
        subsystem.start();

        SocketChannel connection = connect(socket);
        send(connection, new FindIntersect(new Point[]{Point.ORIGIN}).serialize());
        assertThat(IntersectFoundSerializer.INSTANCE.deserialize(read(connection)).getPoint())
                .isEqualTo(Point.ORIGIN);
        send(connection, REQUEST_NEXT);
        assertThat(RollbackwardSerializer.INSTANCE.deserialize(read(connection)).getPoint())
                .isEqualTo(Point.ORIGIN);

        for (byte[] block : blocks) {
            send(connection, REQUEST_NEXT);
            assertThat(rollForwardBlock(read(connection), block.length)).isEqualTo(block);
        }
    }

    @Test
    void prunedBodyGivesIntersectNotFound() throws Exception {
        InMemoryChainState chain = new InMemoryChainState();
        chain.storeBlockHeader(hash(1), 1L, 10L, storedBlock(1));
        chain.storeBlock(hash(2), 2L, 20L, storedBlock(2));
        Path socket = dir.resolve("n.sock");
        subsystem = new LocalServeSubsystem(socket, MAGIC, chain, null, null, null);
        subsystem.start();

        SocketChannel connection = connect(socket);
        send(connection, new FindIntersect(new Point[]{new Point(10, HexUtil.encodeHexString(hash(1)))}).serialize());
        assertThat(IntersectNotFoundSerializer.INSTANCE.deserialize(read(connection))).isNotNull();

        send(connection, new FindIntersect(new Point[]{new Point(20, HexUtil.encodeHexString(hash(2)))}).serialize());
        assertThat(IntersectFoundSerializer.INSTANCE.deserialize(read(connection)).getPoint().getSlot())
                .isEqualTo(20);
    }

    @Test
    void offWhenSocketPathEmpty() throws Exception {
        subsystem = new LocalServeSubsystem(null, MAGIC, new InMemoryChainState(), null, null, null);
        subsystem.start();

        assertThat(subsystem.isRunning()).isFalse();
        try (var files = Files.list(dir)) {
            assertThat(files).isEmpty();
        }
    }

    private SocketChannel connect(Path socket) throws IOException {
        SocketChannel channel = SocketChannel.open(UnixDomainSocketAddress.of(socket));
        connections.add(channel);
        send(channel, 0, new ProposedVersions(N2CVersionTableConstant.v17ToV23(MAGIC)).serialize());
        assertThat(read(channel)[1]).as("MsgAcceptVersion").isEqualTo((byte) 1);
        return channel;
    }

    /** An indefinite-length array {@code [6, h'n n n']}: never the canonical form, so a re-encode would show. */
    private static byte[] storedBlock(int n) {
        return new byte[]{(byte) 0x9f, 0x06, 0x43, (byte) n, (byte) n, (byte) n, (byte) 0xff};
    }

    private static byte[] hash(int n) {
        byte[] hash = new byte[32];
        Arrays.fill(hash, (byte) n);
        return hash;
    }

    /** The stored block inside {@code [2, tag24(bstr(block)), tip]}: 83 02 d8 18 47 then the block. */
    private static byte[] rollForwardBlock(byte[] message, int blockLength) {
        assertThat(HexUtil.encodeHexString(message)).startsWith("8302d81847");
        return Arrays.copyOfRange(message, 5, 5 + blockLength);
    }

    private static void send(SocketChannel channel, byte[] payload) throws IOException {
        send(channel, CHAIN_SYNC, payload);
    }

    private static void send(SocketChannel channel, int protocol, byte[] payload) throws IOException {
        ByteBuffer buf = ByteBuffer.allocate(8 + payload.length);
        buf.putInt(0).putShort((short) protocol).putShort((short) payload.length).put(payload).flip();
        while (buf.hasRemaining()) {
            channel.write(buf);
        }
    }

    private static byte[] read(SocketChannel channel) throws IOException {
        ByteBuffer header = readFully(channel, 8);
        header.getInt();
        header.getShort();
        byte[] payload = new byte[header.getShort() & 0xFFFF];
        readFully(channel, payload.length).get(payload);
        return payload;
    }

    private static ByteBuffer readFully(SocketChannel channel, int n) throws IOException {
        ByteBuffer buf = ByteBuffer.allocate(n);
        while (buf.hasRemaining()) {
            if (channel.read(buf) < 0) {
                throw new IOException("closed before " + n + " bytes were read");
            }
        }
        return buf.flip();
    }
}
