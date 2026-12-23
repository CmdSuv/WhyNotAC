package dev.whynotac.velocity;

import dev.whynotac.protocol.network.NetworkEnvelope;
import dev.whynotac.protocol.network.NetworkSecret;
import dev.whynotac.protocol.session.TimelineEvent.ClientFact.Identity;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class WhyNotAcVelocityPluginTest {

    @Test
    void loadsPersistentSecretAndBuildsVerifiedProxyEdgeFrames(@TempDir Path dir) throws IOException {
        Path keyFile = dir.resolve("network-secret.key");
        byte[] key1 = NetworkSecret.loadOrCreate(keyFile);
        byte[] key2 = NetworkSecret.loadOrCreate(keyFile);
        assertArrayEquals(key1, key2);
        assertEquals(32, key1.length);

        UUID id = UUID.randomUUID();
        long now = 1_700_000_000_000L;
        byte[] frame = WhyNotAcVelocityPlugin.buildSignedEdgeEnvelope(id, 774, true, false, false, now, key1);
        NetworkEnvelope.Payload decoded = NetworkEnvelope.decodeAndVerify(frame, key1, now, 60_000L);
        NetworkEnvelope.ProxyClientEdge edge = assertInstanceOf(NetworkEnvelope.ProxyClientEdge.class, decoded);
        assertEquals(774, edge.clientProtocol());
        assertEquals("none", edge.translator());
        assertEquals("CLIENT", edge.transactionOrigin());
        assertEquals(Identity.AUTHENTICATED_BY_PROXY, edge.identity());

        // Older translated client -> reports translator present
        byte[] oldFrame = WhyNotAcVelocityPlugin.buildSignedEdgeEnvelope(id, 754, true, false, true, now, key1);
        NetworkEnvelope.ProxyClientEdge oldEdge = assertInstanceOf(NetworkEnvelope.ProxyClientEdge.class,
                NetworkEnvelope.decodeAndVerify(oldFrame, key1, now, 60_000L));
        assertEquals("viaversion-proxy", oldEdge.translator());
        assertEquals("TRANSLATOR", oldEdge.transactionOrigin());

        // Relay validation rejects forged / client-originating ProxyClientEdge frames
        assertTrue(WhyNotAcVelocityPlugin.validateRelayFrame(frame, key1, now).isEmpty());

        byte[] syncFrame = NetworkEnvelope.encode(new NetworkEnvelope.ProfileSummarySync(
                now, id, Identity.AUTHENTICATED_BY_PROXY, "click_interval_ticks", 50, 5.2, 0.3, 0), key1);
        Optional<byte[]> validRelay = WhyNotAcVelocityPlugin.validateRelayFrame(syncFrame, key1, now);
        assertTrue(validRelay.isPresent());

        // Origin-server exclusion prevents self-echo double merges while forwarding to populated peer backends
        assertFalse(WhyNotAcVelocityPlugin.shouldForwardTo("lobby", "lobby", 3));
        assertFalse(WhyNotAcVelocityPlugin.shouldForwardTo("lobby", "arena", 0));
        assertTrue(WhyNotAcVelocityPlugin.shouldForwardTo("lobby", "arena", 1));

        // Offline target queueing: when target server has 0 players, verified relay frames queue until a carrier connects
        assertTrue(WhyNotAcVelocityPlugin.shouldQueueForOfflineTarget("lobby", "arena", 0));
        assertFalse(WhyNotAcVelocityPlugin.shouldQueueForOfflineTarget("lobby", "lobby", 0));
        assertFalse(WhyNotAcVelocityPlugin.shouldQueueForOfflineTarget("lobby", "arena", 1));

        // 4x4 CovarianceSummarySync frame round-trips and passes proxy relay validation
        byte[] covFrame = NetworkEnvelope.encode(new NetworkEnvelope.CovarianceSummarySync(
                now, id, Identity.AUTHENTICATED_BY_PROXY, 4, 25L,
                new double[]{1.0, 2.0, 3.0, 4.0},
                new double[16]), key1);
        assertTrue(WhyNotAcVelocityPlugin.validateRelayFrame(covFrame, key1, now).isPresent());

        // Offline-queued frames flushed after >60s must be re-stamped so backend skew verification accepts them
        byte[] gdprFrame = NetworkEnvelope.encode(new NetworkEnvelope.EnforcementNotice(
                now, id, "GDPR_FORGET", "", "", 0L, "gdpr erasure"), key1);
        long tenMinutesLater = now + 600_000L;
        Optional<byte[]> refreshed = WhyNotAcVelocityPlugin.refreshQueuedFrame(gdprFrame, key1, tenMinutesLater);
        assertTrue(refreshed.isPresent(), "Queued frame within 24h must refresh on flush");
        NetworkEnvelope.EnforcementNotice verifiedAfterDelay = assertInstanceOf(NetworkEnvelope.EnforcementNotice.class,
                NetworkEnvelope.decodeAndVerify(refreshed.get(), key1, tenMinutesLater, 60_000L));
        assertEquals("GDPR_FORGET", verifiedAfterDelay.kind());
        assertEquals(id, verifiedAfterDelay.playerId());

        // Frames older than 24h expire cleanly on flush
        long twoDaysLater = now + 2L * WhyNotAcVelocityPlugin.MAX_OFFLINE_QUEUE_AGE_MILLIS;
        assertTrue(WhyNotAcVelocityPlugin.refreshQueuedFrame(gdprFrame, key1, twoDaysLater).isEmpty());
    }
}
