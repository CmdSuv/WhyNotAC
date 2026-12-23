package dev.whynotac.analysis.checks;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.whynotac.analysis.evidence.Admissibility;
import dev.whynotac.analysis.evidence.Evidence;
import dev.whynotac.analysis.evidence.EvidenceClass;
import dev.whynotac.analysis.evidence.EvidenceSink;
import dev.whynotac.math.vector.Vec3d;
import dev.whynotac.protocol.packet.BlockFace;
import dev.whynotac.protocol.packet.BlockPosition;
import dev.whynotac.protocol.packet.ClientboundPacket;
import dev.whynotac.protocol.packet.Hand;
import dev.whynotac.protocol.packet.ServerboundPacket;
import dev.whynotac.protocol.session.PlayerSession;
import dev.whynotac.protocol.session.SessionRegistry;
import dev.whynotac.protocol.session.TimelineEvent;
import dev.whynotac.protocol.session.TimelineEvent.ClientFact;
import dev.whynotac.protocol.session.TimelineEvent.ClientFact.Fact;
import dev.whynotac.protocol.session.TimelineEvent.ClientFact.Trust;
import dev.whynotac.protocol.session.TimelineEvent.Observation.Source;
import dev.whynotac.world.Replicas;
import java.util.ArrayList;
import java.util.List;
import java.util.SplittableRandom;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class ClickPatternCheckTest {

    private static final long SECOND = 1_000_000_000L;
    private static final int SELF = 1;
    private static final int ZOMBIE = 20;

    private final List<Evidence> evidence = new ArrayList<>();
    private final List<Admissibility> rejected = new ArrayList<>();
    private PlayerSession session;
    private long seq;
    private long now;

    @BeforeEach
    void setUp() {
        initSession(Source.WIRE);
    }

    private void initSession(Source inbound) {
        initSession(inbound, 0);
    }

    private void initSession(Source inbound, int gameMode) {
        evidence.clear();
        rejected.clear();
        seq = 0;
        now = 0;
        SessionRegistry registry = new SessionRegistry(Runnable::run, 1, (s, e, t) -> { throw new AssertionError(t); });
        Replicas replicas = Replicas.vanilla();
        replicas.listeners().forEach(registry::addListener);
        registry.addListener(new ClickPatternCheck(new EvidenceSink() {
            @Override
            public void accept(PlayerSession s, Evidence e) {
                evidence.add(e);
            }

            @Override
            public void rejected(PlayerSession s, String check, Admissibility a) {
                rejected.add(a);
            }
        }, replicas));
        session = registry.openReplay("test");
        session.deliver(new TimelineEvent.Observation(seq++, now, inbound, Source.WIRE, 774, "test"));
        session.deliver(new ClientFact(seq++, now, Fact.IDENTITY, "UNAUTHENTICATED", Trust.CLAIMED, "test"));
        session.deliver(new ClientFact(seq++, now, Fact.NATIVE_PROTOCOL, "774", Trust.FORMAT_BOUND, "test"));
        session.deliver(new ClientFact(seq++, now, Fact.TRANSLATOR, "none", Trust.FORMAT_BOUND, "test"));
        session.deliver(new ClientFact(seq++, now, Fact.TRANSACTION_ORIGIN, "CLIENT", Trust.FORMAT_BOUND, "test"));
        session.deliver(new TimelineEvent.Bound(seq++, now, new UUID(1, 1), "me", SELF));
        session.deliver(new TimelineEvent.Outbound(seq++, now,
                new ClientboundPacket.Login(SELF, 8, new ClientboundPacket.Dimension("minecraft:overworld", -64, 384), gameMode)));
        // the client acknowledges the login: its game mode is certain from here
        session.deliver(new TimelineEvent.Outbound(seq++, now, new ClientboundPacket.Ping(1)));
        session.deliver(new TimelineEvent.Inbound(seq++, now, 0, new ServerboundPacket.Pong(1)));
        session.deliver(new TimelineEvent.Acknowledged(seq++, now, 1, now, 0));
        tick();
    }

    private void in(ServerboundPacket packet) {
        session.deliver(new TimelineEvent.Inbound(seq++, now, 0, packet));
    }

    private void tick() {
        in(new ServerboundPacket.ClientTickEnd());
        now += SECOND / 20;
    }

    private void swing(boolean attack) {
        if (attack) {
            in(new ServerboundPacket.InteractEntity(ZOMBIE, ServerboundPacket.InteractEntity.Kind.ATTACK, null, null, false));
        }
        in(new ServerboundPacket.Swing(Hand.MAIN_HAND));
    }

    @Test
    void humanJitterClickingProducesNothing() {
        SplittableRandom rng = new SplittableRandom(77);
        for (int i = 0; i < 80; i++) {
            swing(i % 4 == 0);
            int gap = rng.nextInt(1, 4); // realistic 1..3 tick jitter
            for (int t = 0; t < gap; t++) {
                tick();
            }
        }
        assertTrue(evidence.isEmpty(), "expected no evidence for jitter clicking, got " + evidence);
        assertTrue(rejected.isEmpty());
    }

    @Test
    void miningSwingsAreExcluded() {
        in(new ServerboundPacket.PlayerAction(ServerboundPacket.PlayerAction.Action.START_DESTROY_BLOCK,
                new BlockPosition(0, 64, 0), BlockFace.UP, 1));
        in(new ServerboundPacket.Swing(Hand.MAIN_HAND));
        tick();
        for (int i = 0; i < 120; i++) {
            in(new ServerboundPacket.Swing(Hand.MAIN_HAND));
            tick();
        }
        in(new ServerboundPacket.PlayerAction(ServerboundPacket.PlayerAction.Action.STOP_DESTROY_BLOCK,
                new BlockPosition(0, 64, 0), BlockFace.UP, 2));
        tick();
        assertTrue(evidence.isEmpty(), "mining swings must be excluded: " + evidence);
    }

    @Test
    void clickingAtABlockBeingDugSwingsTwiceATick() {
        // a click at the block being dug swings, and the held button's continueAttack swings again, without a packet;
        // switching to a tool the same as the digging one goes on digging without one too
        in(new ServerboundPacket.PlayerAction(ServerboundPacket.PlayerAction.Action.START_DESTROY_BLOCK,
                new BlockPosition(0, 64, 0), BlockFace.UP, 1));
        in(new ServerboundPacket.Swing(Hand.MAIN_HAND));
        tick();
        for (int i = 0; i < 60; i++) {
            if (i == 20) {
                in(new ServerboundPacket.SetCarriedItem(1));
            }
            in(new ServerboundPacket.Swing(Hand.MAIN_HAND));
            in(new ServerboundPacket.Swing(Hand.MAIN_HAND));
            tick();
        }
        assertTrue(evidence.isEmpty(), "swings at a block being dug must be excluded: " + evidence);
    }

    @Test
    void slowPeriodicClickingLikeLoadBotsIsIgnored() {
        for (int i = 0; i < 80; i++) {
            swing(true);
            for (int t = 0; t < 10; t++) {
                tick();
            }
        }
        assertTrue(evidence.isEmpty(), "slow 2 CPS periodic clicking must not trigger: " + evidence);
    }

    @Test
    void constantIntervalAutoclickerIsCaught() {
        // 10.0 CPS exact constant interval: 1 swing every 2 ticks for 65 clicks
        for (int i = 0; i < 65; i++) {
            swing(i % 5 == 0);
            tick();
            tick();
        }
        assertFalse(evidence.isEmpty(), "expected constant-interval autoclicker finding");
        Evidence first = evidence.get(0);
        assertEquals(ClickPatternCheck.ID, first.check());
        assertEquals(EvidenceClass.NOMINAL_STATISTIC, first.evidenceClass());
        assertEquals("constant-interval", first.details().get("reason"));
    }

    @Test
    void periodTwoHardwareMacroIsCaught() {
        // 8.0 CPS exact 125 ms hardware macro -> alternating 2, 3, 2, 3... ticks
        for (int i = 0; i < 65; i++) {
            swing(i % 5 == 0);
            int gap = (i % 2 == 0) ? 2 : 3;
            for (int t = 0; t < gap; t++) {
                tick();
            }
        }
        assertFalse(evidence.isEmpty(), "expected period-2 macro finding");
        assertEquals("macro-periodicity", evidence.get(0).details().get("reason"));
    }

    @Test
    void periodThreeHardwareMacroIsCaught() {
        // 12.0 CPS exact ~83 ms hardware macro -> repeating 1, 2, 2, 1, 2, 2... ticks
        for (int i = 0; i < 65; i++) {
            swing(i % 5 == 0);
            int gap = (i % 3 == 0) ? 1 : 2;
            for (int t = 0; t < gap; t++) {
                tick();
            }
        }
        assertFalse(evidence.isEmpty(), "expected period-3 macro finding");
        assertEquals("macro-periodicity", evidence.get(0).details().get("reason"));
    }

    /** Clicks at the given times (ms), each one tick's worth delivered before that tick ends. */
    private void clicksAt(List<Double> times, boolean attack, int ticks) {
        int next = 0;
        for (int t = 0; t < ticks; t++) {
            while (next < times.size() && times.get(next) < (t + 1) * 50.0) {
                swing(attack);
                next++;
            }
            tick();
        }
    }

    @Test
    void aSteadyAutoclickerOnTheTargetIsCaught() {
        // 25..30 CPS: every delay drawn from 33..40 ms, all on the target
        SplittableRandom rng = new SplittableRandom(11);
        List<Double> times = new ArrayList<>();
        for (double t = 10; t < 3_500; t += rng.nextDouble(33.3, 40.0)) {
            times.add(t);
        }
        clicksAt(times, true, 70);
        assertFalse(evidence.isEmpty(), "expected steady CPS finding");
        assertEquals("sustained-cps", evidence.get(0).details().get("reason"));
        assertEquals("1", evidence.get(0).details().get("minPerTick"));
        assertEquals("2", evidence.get(0).details().get("maxPerTick"));
    }

    @Test
    void aPersonDragClickingFortyCpsOnTheTargetIsNotFlagged() {
        // strokes of 0.6..1.0 s with bounce clicks 5..40 ms apart, 150..300 ms to put the finger back
        SplittableRandom rng = new SplittableRandom(23);
        List<Double> times = new ArrayList<>();
        double t = 10;
        while (t < 6_000) {
            double strokeEnd = t + rng.nextDouble(600, 1_000);
            for (; t < strokeEnd; t += rng.nextDouble(5, 40)) {
                times.add(t);
            }
            t += rng.nextDouble(150, 300);
        }
        assertTrue(times.size() / 6.0 >= 35, "about 40 CPS: " + times.size() / 6.0);
        clicksAt(times, true, 120);
        assertTrue(evidence.isEmpty(), "drag clicking must not be flagged: " + evidence);
    }

    @Test
    void aPersonButterflyClickingTwentyFiveCpsOnTheTargetIsNotFlagged() {
        // two fingers at about 12.5 Hz each with their own timing, a switch bounce now and then
        SplittableRandom rng = new SplittableRandom(5);
        List<Double> times = new ArrayList<>();
        for (int finger = 0; finger < 2; finger++) {
            for (double t = 10 + finger * 37; t < 6_000; t += rng.nextDouble(60, 100)) {
                times.add(t);
                if (rng.nextInt(5) == 0) {
                    times.add(t + rng.nextDouble(2, 8));
                }
            }
        }
        times.sort(null);
        assertTrue(times.size() / 6.0 >= 24, "about 25 CPS: " + times.size() / 6.0);
        clicksAt(times, true, 120);
        assertTrue(evidence.isEmpty(), "butterfly clicking must not be flagged: " + evidence);
    }

    @Test
    void swingingAtTheAirMoreThanOnceInATickIsCaught() {
        // a missed click drops the rest of its tick: two or three air swings per tick are not a vanilla click
        SplittableRandom rng = new SplittableRandom(7);
        for (int t = 0; t < 10; t++) {
            int count = rng.nextInt(2, 4);
            for (int i = 0; i < count; i++) {
                swing(false);
            }
            tick();
        }
        assertFalse(evidence.isEmpty(), "expected miss cooldown bypass finding");
        assertEquals("miss-cooldown-bypass", evidence.get(0).details().get("reason"));
        assertEquals(EvidenceClass.NOMINAL_STATISTIC, evidence.get(0).evidenceClass());
    }

    @Test
    void aSwingMoreThanTheAttacksInATickIsAMissedClickToo() {
        for (int t = 0; t < 10; t++) {
            swing(true);
            swing(true);
            swing(false);
            tick();
        }
        assertFalse(evidence.isEmpty(), "expected miss cooldown bypass finding");
        assertEquals("miss-cooldown-bypass", evidence.get(0).details().get("reason"));
    }

    @Test
    void creativeHasNoMissCooldown() {
        initSession(Source.WIRE, 1);
        for (int t = 0; t < 30; t++) {
            swing(false);
            swing(false);
            tick();
            tick();
        }
        assertTrue(evidence.isEmpty(), "creative air clicks are not limited: " + evidence);
    }

    @Test
    void anEntityInteractionSwingIsNotAClick() {
        // a right click on an entity swings the arm when it succeeds; a left click at the air in the same tick
        for (int t = 0; t < 40; t++) {
            in(new ServerboundPacket.InteractEntity(ZOMBIE, ServerboundPacket.InteractEntity.Kind.INTERACT_AT,
                    Hand.MAIN_HAND, new Vec3d(0.0, 1.0, 0.0), false));
            in(new ServerboundPacket.InteractEntity(ZOMBIE, ServerboundPacket.InteractEntity.Kind.INTERACT,
                    Hand.MAIN_HAND, null, false));
            in(new ServerboundPacket.Swing(Hand.MAIN_HAND));
            swing(false);
            tick();
            tick();
            tick();
            tick();
        }
        assertTrue(evidence.isEmpty(), "an interaction swing must not be counted as a click: " + evidence);
    }

    @Test
    void holdingTheDropKeyIsNotClicking() {
        // the drop key swings the arm and repeats while held (at the OS key repeat rate)
        for (int t = 0; t < 80; t++) {
            for (int i = 0; i < 2; i++) {
                in(new ServerboundPacket.PlayerAction(ServerboundPacket.PlayerAction.Action.DROP_ITEM,
                        new BlockPosition(0, 0, 0), BlockFace.DOWN, 0));
                in(new ServerboundPacket.Swing(Hand.MAIN_HAND));
            }
            tick();
        }
        assertTrue(evidence.isEmpty(), "dropping items must not be counted as clicks: " + evidence);
    }

    @Test
    void inadmissibleSessionIsRejectedNotAccepted() {
        initSession(Source.GAME);
        for (int t = 0; t < 40; t++) {
            swing(t % 5 == 0);
            swing(false);
            tick();
        }
        assertTrue(evidence.isEmpty());
        assertFalse(rejected.isEmpty());
    }

    @Test
    void registeredInChecks() {
        assertEquals(ClickPatternCheck.VERSION, Checks.version(ClickPatternCheck.ID));
        assertTrue(Checks.all((s, e) -> { }, Replicas.vanilla()).stream().anyMatch(ClickPatternCheck.class::isInstance));
        assertNotNull(Checks.create(ClickPatternCheck.ID, (s, e) -> { }));
    }
}
