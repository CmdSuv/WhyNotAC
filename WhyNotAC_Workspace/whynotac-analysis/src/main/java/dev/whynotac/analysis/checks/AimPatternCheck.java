package dev.whynotac.analysis.checks;

import dev.whynotac.analysis.evidence.Admissibility;
import dev.whynotac.analysis.evidence.AdmissibilityTracker;
import dev.whynotac.analysis.evidence.Evidence;
import dev.whynotac.analysis.evidence.EvidenceClass;
import dev.whynotac.analysis.evidence.EvidenceSink;
import dev.whynotac.math.stats.RunningMoments;
import dev.whynotac.math.vanilla.MouseTurnModel;
import dev.whynotac.math.vanilla.VanillaMath;
import dev.whynotac.protocol.packet.ClientboundPacket;
import dev.whynotac.protocol.packet.ServerboundPacket;
import dev.whynotac.protocol.packet.Stack;
import dev.whynotac.protocol.session.PingLedger;
import dev.whynotac.protocol.session.PlayerSession;
import dev.whynotac.protocol.session.TimelineEvent;
import dev.whynotac.protocol.session.TimelineListener;
import dev.whynotac.world.ClientEntities;
import dev.whynotac.world.ClientInventory;
import dev.whynotac.world.ClientSelf;
import dev.whynotac.world.EntitySizes;
import dev.whynotac.world.Replicas;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/**
 * Aim pattern ({@code aim-pattern}, S, SHADOW): statistical signals of automated or assisted combat aiming.
 *
 * <p>Uses {@link TickLook} to read only client-driven rotation ticks (excluding server teleport/rotation replies,
 * vehicle riding, and pre-load ticks) and applies {@code docs/reviews/2026-10-06-weakness-analysis.md} (#5)
 * legitimate exemptions <em>before</em> evaluating any rotation:
 * <ul>
 *   <li>spyglass in main or off hand ({@link ClientInventory#views()});</li>
 *   <li>large |yaw| where {@code Math.ulp(yaw)} degrades lattice resolution ({@code > 0.001});</li>
 *   <li>pitch near the ±90° clamp;</li>
 *   <li>cinematic camera / fractional cursors / gamepads: {@code combat-lattice-break} judges only a player whose own
 *       turns show a discrete {@link MouseTurnModel} lattice, and not where they leave it whether a target is near or
 *       not.</li>
 * </ul>
 *
 * <p>Signals:
 * <ul>
 *   <li>{@code hit-and-snapback}: repeated &ge; 25° single-tick attack turns followed within 1–2 ticks by a return to
 *       within 5° of the pre-attack orientation;</li>
 *   <li>{@code robotic-tracking}: sustained moving combat turns with near-zero angular speed variance
 *       ({@link RunningMoments#sampleStdDev()});</li>
 *   <li>{@code combat-lattice-break}: combat turns that are not whole mouse counts. A vanilla turn is a sum of frame
 *       increments {@code (float) (counts * multiplier) * 0.15F}, so every client-driven change of yaw and pitch is a
 *       whole number of the player's mouse step (to the floats' resolution); a turn an aim assist adds is not, and sits
 *       on the step on both axes by chance about once in 300. The step is learned from the session's own turns (the
 *       candidate most of them sit on) and taken where it explains {@link #LATTICE_ESTABLISH_FIT} of them, or of the
 *       turns made with no entity within {@link #ALONE_RADIUS} blocks, then kept while it explains
 *       {@link #LATTICE_KEEP_FIT} (an assist that turns toward any target near lowers the share; a fractional cursor,
 *       cinematic camera or gamepad never shows a lattice). Reported at {@link #MIN_OFF_LATTICE_STEPS} turns off it,
 *       and {@link #MIN_OFF_LATTICE_SHARE} of the turns, within {@link #OFF_LATTICE_WINDOW_TICKS} ticks of attacking,
 *       unless those turns share a lattice of their own (a sensitivity change, which is adopted). Every turn of the
 *       recorded vanilla sessions sat on the lattice; with an aim assist about one combat turn in eight did not;</li>
 *   <li>{@code target-lock}: the rotation follows the attacked target's direction (as the client sees the target,
 *       {@link ClientEntities}) with zero lag. Over {@link #LOCK_WINDOW} ticks the direction to the target's centre
 *       sweeps at least {@link #LOCK_MIN_MOTION} degrees and the rotation's tick-to-tick change misses the direction's
 *       by at most {@link #LOCK_MAX_RESIDUAL_RATIO} of it where the target's own movement turned it around at least
 *       {@link #LOCK_MIN_REVERSALS} times, else at most {@link #LOCK_MAX_STEADY_RATIO}. A person's aim lags and
 *       corrects: a target reversing its strafe is answered a few ticks late (visual reaction is no faster than about
 *       150 ms), which alone leaves a residual of several times the per-tick motion, and even the player's own moves are
 *       followed with corrective steps; over every such window of real play recorded (both accounts of a PvP session)
 *       the residual never fell below 0.58 of the motion. A lock turns in the same tick, aimed at any fixed point of
 *       the box. The client's own tick order is not known (whether it read the target before or after the target's
 *       interpolation step, from its eye before or after its own move), so the best of those four readings counts.</li>
 * </ul>
 *
 * <p>Class S (nominal statistic): never triggers automated bans or neutralization ({@code docs/POLICY.md}).
 */
public final class AimPatternCheck implements TimelineListener {

    public static final String ID = "aim-pattern";
    public static final int VERSION = 5;
    static final long REPORT_INTERVAL_NANOS = 1_000_000_000L;

    // Signal 1: hit-and-snapback
    static final double MIN_SNAP_DEGREES = 25.0;
    static final double MAX_RETURN_ERROR_DEGREES = 5.0;
    static final int SNAPBACK_WINDOW_TICKS = 120;
    static final int MIN_SNAPBACKS = 3;

    // Signal 2: robotic-tracking
    static final int ROBOTIC_WINDOW = 25;
    static final double MIN_ROBOTIC_MEAN_DYAW = 1.5;
    static final double MAX_ROBOTIC_STD_DEV = 0.015;
    static final int COMBAT_ACTIVE_TICKS = 5;

    // Signal 2c: linear-combat-tracking (v3: 2nd-order angular acceleration |ddYaw| <= 0.02 deg over >= 25 steps)
    static final int LINEAR_WINDOW = 25;
    static final double MIN_LINEAR_STEP_DYAW = 0.4;
    static final double MAX_LINEAR_ACCEL_DDYAW = 0.02;
    static final int MIN_LINEAR_ATTACKS = 3;

    // Signal 2b: low-entropy-aim (multi-tick discrete speed locking, e.g. alternating aimbot steps)
    static final int ENTROPY_WINDOW = 32;
    static final double MIN_ENTROPY_STEP = 0.5;
    static final double ENTROPY_BIN_WIDTH = 0.25;
    static final double MAX_ENTROPY_BITS = 1.05;
    static final int MIN_ENTROPY_ATTACKS = 3;

    // Signal 3: combat-lattice-break (combat turns off the player's own MouseTurnModel lattice)
    static final float MAX_LATTICE_ULP = 0.001F;
    /** The step of sensitivity 0 and of sensitivity 1 ({@code (s * 0.6 + 0.2)^3 * 8 * 0.15}), with a little room. */
    static final double MIN_LATTICE_STEP = 0.2 * 0.2 * 0.2 * 8.0 * 0.15 * 0.99;
    static final double MAX_LATTICE_STEP = 0.8 * 0.8 * 0.8 * 8.0 * 0.15 * 1.01;
    static final int LATTICE_HISTORY = 200;
    static final int LATTICE_MIN_STEPS = 24;
    static final int LATTICE_REFIT_STEPS = 40;
    static final double LATTICE_ESTABLISH_FIT = 0.9;
    static final double LATTICE_KEEP_FIT = 0.5;
    static final int LATTICE_MIN_ALONE_STEPS = 16;
    static final double ALONE_RADIUS = 10.0;
    static final int LATTICE_CANDIDATE_DELTAS = 24;
    static final int LATTICE_MAX_COUNT = 12;
    static final double LATTICE_TOLERANCE = 0.03;
    static final double LATTICE_MIN_TOLERANCE = 2.0E-4;
    static final double LATTICE_ULP_FACTOR = 16.0;
    static final double LATTICE_UNRESOLVED = 0.25;
    static final double LATTICE_SWITCH_FIT = 0.9;
    static final int LATTICE_SWITCH_DISTINCT = 6;
    static final int OFF_LATTICE_WINDOW_TICKS = 40;
    static final int OFF_LATTICE_COMBAT_TICKS = 10;
    static final int MIN_OFF_LATTICE_STEPS = 6;
    static final double MIN_OFF_LATTICE_SHARE = 0.2;

    // Signal 4: target-lock (zero-lag tracking of the attacked target)
    static final int LOCK_WINDOW = 20;
    static final int LOCK_ENGAGED_TICKS = 40;
    static final double LOCK_MIN_DISTANCE = 1.0;
    static final double LOCK_MAX_DISTANCE = 6.0;
    static final double LOCK_MAX_RADIUS = 0.01;
    static final double LOCK_MAX_PITCH = 80.0;
    static final double LOCK_MIN_MOTION = 20.0;
    static final double LOCK_MIN_TARGET_MOTION = 10.0;
    static final double LOCK_REVERSAL_SPEED = 0.3;
    static final int LOCK_MIN_REVERSALS = 2;
    static final double LOCK_MAX_RESIDUAL_RATIO = 0.10;
    static final double LOCK_MAX_STEADY_RATIO = 0.05;
    static final double LOCK_MAX_MEAN_OFFSET = 45.0;
    private static final int LOCK_READINGS = 4;

    private static final PlayerSession.AttachmentKey STATE = new PlayerSession.AttachmentKey();

    private final EvidenceSink sink;
    private final Replicas replicas;

    public AimPatternCheck(EvidenceSink sink, Replicas replicas) {
        this.sink = sink;
        this.replicas = replicas;
    }

    private record SnapCandidate(long tick, float preYaw, float prePitch, long seq, long nano) {}

    /** A client-driven turn: the change on each axis and the floats it went between (for their resolution). */
    record LatticeStep(double dYaw, double dPitch, float prevYaw, float currYaw, float prevPitch, float currPitch) {}

    /** A turn in combat and whether it left the lattice. */
    record CombatTurn(long tick, boolean off, LatticeStep step, long seq, long nano) {}

    /**
     * One tick of {@code target-lock}: the rotation sent, the direction to the target's centre for each reading
     * (eye now or before its move, target now or before its step), and the target's own angular speed.
     */
    private record LockSample(float yaw, float pitch, double[] wantYaw, double[] wantPitch, double targetSpeed, boolean attacked,
            long seq, long nano) {}

    private static final class State {
        final AdmissibilityTracker admissibility = new AdmissibilityTracker();
        final TickLook look;

        State(PingLedger ledger) {
            this.look = new TickLook(ledger);
        }

        static State fromSession(PlayerSession session) {
            return new State(session.pingLedger());
        }

        long tickNumber;
        long lastReportNanos = Long.MIN_VALUE;

        boolean tickAttacked;
        long lastAttackTick = Long.MIN_VALUE;
        int lastAttackTarget = Integer.MIN_VALUE;
        int currentTarget = Integer.MIN_VALUE;

        // Previous client-driven rotation (null across teleports, rides, camera switches, reloads)
        boolean hasPrev;
        float prevYaw;
        float prevPitch;
        long prevSeq;
        long prevNano;

        // Hit-and-snapback
        SnapCandidate pendingSnap;
        final ArrayDeque<long[]> snapbacks = new ArrayDeque<>(); // [tick, seq, nano]

        // Robotic constant-speed & low-entropy combat tracking
        final ArrayDeque<double[]> roboticSamples = new ArrayDeque<>(); // [absDYaw, seq, nano]
        final ArrayDeque<double[]> entropySamples = new ArrayDeque<>(); // [absDYaw, attacked(0/1), seq, nano]
        // Linear 2nd-order angular acceleration (|ddYaw| <= 0.02) tracking
        boolean hasPrevCombatDYaw;
        double prevCombatDYaw;
        int linearTarget = Integer.MIN_VALUE;
        int linearStreak;
        int linearAttacks;
        long linearStartSeq;
        long linearStartNano;
        double linearMaxAbsDdYaw;

        // The player's own mouse lattice, and the combat turns that left it
        final ArrayDeque<LatticeStep> latticeHistory = new ArrayDeque<>();
        final ArrayDeque<LatticeStep> aloneHistory = new ArrayDeque<>(); // turns with no entity within ALONE_RADIUS
        int latticeSinceFit;
        double latticeStep = Double.NaN;
        final ArrayDeque<CombatTurn> offLattice = new ArrayDeque<>();

        // Target lock
        final ArrayDeque<LockSample> lockSamples = new ArrayDeque<>();
        int lockTarget = Integer.MIN_VALUE;
        double[] lockEye;
        double[] lockCentre;
    }

    @Override
    public boolean readsEntityMotion() {
        return false;
    }

    @Override
    public void onEvent(PlayerSession session, TimelineEvent event) {
        State state = session.attachment(STATE, State::fromSession);
        state.admissibility.onEvent(event);
        switch (event) {
            case TimelineEvent.Bound bound -> state.look.onBound(bound.entityId());
            case TimelineEvent.Outbound out -> {
                state.look.onOutbound(out);
                if (out.packet() instanceof ClientboundPacket.Login || out.packet() instanceof ClientboundPacket.Respawn
                        || out.packet() instanceof ClientboundPacket.PlayerPosition) {
                    resetTracking(state);
                }
            }
            case TimelineEvent.Acknowledged ack -> state.look.onAcknowledged(ack);
            case TimelineEvent.Inbound in -> onInbound(session, state, in);
            default -> { }
        }
    }

    private void onInbound(PlayerSession session, State state, TimelineEvent.Inbound in) {
        switch (in.packet()) {
            case ServerboundPacket.PlayerLoaded ignored -> {
                state.look.onLoaded();
                resetTracking(state);
            }
            case ServerboundPacket.AcceptTeleportation accept -> {
                state.look.onAccept(accept);
                resetTracking(state);
            }
            case ServerboundPacket.InteractEntity interact when interact.kind() == ServerboundPacket.InteractEntity.Kind.ATTACK -> {
                state.look.onAction();
                state.tickAttacked = true;
                state.lastAttackTick = state.tickNumber;
                state.lastAttackTarget = interact.entityId();
            }
            case ServerboundPacket.MovePlayer move -> state.look.onMove(in, move);
            case ServerboundPacket.ClientTickEnd ignored -> onTickEnd(session, state, in);
            default -> {
                if (ActionGrammarCheck.action(in.packet()) != null || in.packet() instanceof ServerboundPacket.Swing) {
                    state.look.onAction();
                }
            }
        }
    }

    private void onTickEnd(PlayerSession session, State state, TimelineEvent.Inbound tickEnd) {
        long tick = state.tickNumber++;
        ClientSelf self = replicas.self().self(session);
        boolean mayRide = self.mayRide();
        state.look.onTickEnd(mayRide);

        boolean attackedThisTick = state.tickAttacked;
        state.tickAttacked = false;

        List<TickLook.Rotation> candidates = state.look.candidates();
        if (!state.look.loaded() || mayRide || self.eye() == null || candidates == null || candidates.size() != 1) {
            resetTracking(state);
            return;
        }
        TickLook.Rotation curr = candidates.get(0);
        if (!Float.isFinite(curr.yRot()) || !Float.isFinite(curr.xRot())) {
            resetTracking(state);
            return;
        }
        if (!state.hasPrev) {
            state.hasPrev = true;
            state.prevYaw = curr.yRot();
            state.prevPitch = curr.xRot();
            state.prevSeq = curr.sequence();
            state.prevNano = curr.nanoTime();
            return;
        }

        float prevYaw = state.prevYaw;
        float prevPitch = state.prevPitch;
        float currYaw = curr.yRot();
        float currPitch = curr.xRot();
        long prevSeq = state.prevSeq;
        long prevNano = state.prevNano;

        state.prevYaw = currYaw;
        state.prevPitch = currPitch;
        state.prevSeq = curr.sequence();
        state.prevNano = curr.nanoTime();

        checkTargetLock(session, state, tick, tickEnd, self, currYaw, currPitch, attackedThisTick, curr);

        if (Float.compare(prevYaw, currYaw) == 0 && Float.compare(prevPitch, currPitch) == 0) {
            if (state.pendingSnap != null && tick - state.pendingSnap.tick() > 2) {
                state.pendingSnap = null;
            }
            return;
        }

        double dYaw = VanillaMath.wrapDegrees((double) currYaw - prevYaw);
        double dPitch = currPitch - prevPitch;
        double stepDeg = Math.hypot(dYaw, dPitch);

        checkSnapback(session, state, tick, tickEnd, prevYaw, prevPitch, currYaw, currPitch, stepDeg, attackedThisTick, prevSeq, prevNano);
        boolean inCombat = attackedThisTick || (state.lastAttackTick != Long.MIN_VALUE && tick - state.lastAttackTick <= COMBAT_ACTIVE_TICKS);
        if (inCombat) {
            checkRoboticTracking(session, state, tickEnd, Math.abs(dYaw));
            checkLowEntropyTracking(session, state, tickEnd, Math.abs(dYaw), attackedThisTick);
            checkLinearCombatTracking(session, state, tickEnd, dYaw, attackedThisTick);
        } else {
            state.roboticSamples.clear();
            state.entropySamples.clear();
            state.currentTarget = Integer.MIN_VALUE;
            resetLinearTracking(state);
        }

        if (!mayHoldSpyglass(replicas.inventory().inventory(session)) && Math.ulp(Math.abs(prevYaw)) <= MAX_LATTICE_ULP) {
            if (Math.abs(prevPitch) < 89.5F && Math.abs(currPitch) < 89.5F) {
                checkLattice(session, state, tick, tickEnd, new LatticeStep(dYaw, dPitch, prevYaw, currYaw, prevPitch, currPitch),
                        attackedThisTick);
            }
        }
    }

    private void checkSnapback(PlayerSession session, State state, long tick, TimelineEvent.Inbound tickEnd,
                               float prevYaw, float prevPitch, float currYaw, float currPitch, double stepDeg,
                               boolean attackedThisTick, long prevSeq, long prevNano) {
        if (state.pendingSnap != null) {
            SnapCandidate snap = state.pendingSnap;
            if (tick - snap.tick() <= 2) {
                double returnErr = Math.hypot(VanillaMath.wrapDegrees((double) currYaw - snap.preYaw()), currPitch - snap.prePitch());
                if (stepDeg >= MIN_SNAP_DEGREES && returnErr <= MAX_RETURN_ERROR_DEGREES) {
                    state.snapbacks.addLast(new long[] {tick, snap.seq(), snap.nano()});
                    state.pendingSnap = null;
                    while (!state.snapbacks.isEmpty() && tick - state.snapbacks.peekFirst()[0] > SNAPBACK_WINDOW_TICKS) {
                        state.snapbacks.pollFirst();
                    }
                    if (state.snapbacks.size() >= MIN_SNAPBACKS) {
                        long[] oldest = state.snapbacks.peekFirst();
                        Map<String, String> details = new TreeMap<>();
                        details.put("reason", "hit-and-snapback");
                        details.put("snapbacks", Integer.toString(state.snapbacks.size()));
                        details.put("windowTicks", Integer.toString(SNAPBACK_WINDOW_TICKS));
                        details.put("lastReturnError", format(returnErr));
                        if (report(session, state, oldest[1], oldest[2], tickEnd,
                                state.snapbacks.size() + " hit-and-snapback rotations within " + SNAPBACK_WINDOW_TICKS + " ticks", details)) {
                            state.snapbacks.clear();
                        }
                    }
                    return;
                }
            } else {
                state.pendingSnap = null;
            }
        }
        if (attackedThisTick && stepDeg >= MIN_SNAP_DEGREES) {
            state.pendingSnap = new SnapCandidate(tick, prevYaw, prevPitch, prevSeq, prevNano);
        }
    }

    private void checkRoboticTracking(PlayerSession session, State state, TimelineEvent.Inbound tickEnd, double absDYaw) {
        if (state.lastAttackTarget != state.currentTarget) {
            state.currentTarget = state.lastAttackTarget;
            state.roboticSamples.clear();
        }
        if (absDYaw < 0.1) {
            return;
        }
        state.roboticSamples.addLast(new double[] {absDYaw, tickEnd.sequence(), tickEnd.nanoTime()});
        while (state.roboticSamples.size() > ROBOTIC_WINDOW) {
            state.roboticSamples.pollFirst();
        }
        if (state.roboticSamples.size() < ROBOTIC_WINDOW) {
            return;
        }
        RunningMoments moments = new RunningMoments();
        for (double[] s : state.roboticSamples) {
            moments.add(s[0]);
        }
        double mean = moments.mean();
        double sd = moments.sampleStdDev();
        if (mean >= MIN_ROBOTIC_MEAN_DYAW && sd < MAX_ROBOTIC_STD_DEV) {
            double[] first = state.roboticSamples.peekFirst();
            Map<String, String> details = new TreeMap<>();
            details.put("reason", "robotic-tracking");
            details.put("samples", Integer.toString(ROBOTIC_WINDOW));
            details.put("meanAbsDYaw", format(mean));
            details.put("stdDevDYaw", format(sd));
            if (report(session, state, (long) first[1], (long) first[2], tickEnd,
                    String.format(Locale.ROOT, "constant combat angular speed (mean %.2f deg/tick, sd %.4f over %d ticks)",
                            mean, sd, ROBOTIC_WINDOW), details)) {
                state.roboticSamples.clear();
            }
        }
    }

    private void checkLowEntropyTracking(PlayerSession session, State state, TimelineEvent.Inbound tickEnd,
                                         double absDYaw, boolean attackedThisTick) {
        if (absDYaw < MIN_ENTROPY_STEP) {
            return;
        }
        state.entropySamples.addLast(new double[] {absDYaw, attackedThisTick ? 1.0 : 0.0, tickEnd.sequence(), tickEnd.nanoTime()});
        while (state.entropySamples.size() > ENTROPY_WINDOW) {
            state.entropySamples.pollFirst();
        }
        if (state.entropySamples.size() < ENTROPY_WINDOW) {
            return;
        }
        RunningMoments moments = new RunningMoments();
        Map<Long, Integer> bins = new java.util.HashMap<>();
        int attackTicks = 0;
        for (double[] s : state.entropySamples) {
            moments.add(s[0]);
            if (s[1] > 0.5) {
                attackTicks++;
            }
            long bin = Math.round(s[0] / ENTROPY_BIN_WIDTH);
            bins.merge(bin, 1, Integer::sum);
        }
        double mean = moments.mean();
        double sd = moments.sampleStdDev();
        if (attackTicks < MIN_ENTROPY_ATTACKS || mean < MIN_ROBOTIC_MEAN_DYAW || sd < MAX_ROBOTIC_STD_DEV) {
            return;
        }
        double entropy = 0.0;
        for (int count : bins.values()) {
            double p = (double) count / ENTROPY_WINDOW;
            entropy -= p * (Math.log(p) / Math.log(2.0));
        }
        if (bins.size() <= 2 && entropy <= MAX_ENTROPY_BITS) {
            double[] first = state.entropySamples.peekFirst();
            Map<String, String> details = new TreeMap<>();
            details.put("reason", "low-entropy-aim");
            details.put("samples", Integer.toString(ENTROPY_WINDOW));
            details.put("uniqueBins", Integer.toString(bins.size()));
            details.put("entropyBits", format(entropy));
            details.put("meanAbsDYaw", format(mean));
            if (report(session, state, (long) first[2], (long) first[3], tickEnd,
                    String.format(Locale.ROOT, "low-entropy combat aiming (H=%.2f bits, %d bins over %d ticks)",
                            entropy, bins.size(), ENTROPY_WINDOW), details)) {
                state.entropySamples.clear();
            }
        }
    }

    private static void resetLinearTracking(State state) {
        state.hasPrevCombatDYaw = false;
        state.prevCombatDYaw = 0.0;
        state.linearTarget = Integer.MIN_VALUE;
        state.linearStreak = 0;
        state.linearAttacks = 0;
        state.linearMaxAbsDdYaw = 0.0;
    }

    private void checkLinearCombatTracking(PlayerSession session, State state, TimelineEvent.Inbound tickEnd,
                                           double dYaw, boolean attackedThisTick) {
        if (state.lastAttackTarget != state.linearTarget) {
            resetLinearTracking(state);
            state.linearTarget = state.lastAttackTarget;
        }
        double absDYaw = Math.abs(dYaw);
        if (absDYaw < MIN_LINEAR_STEP_DYAW) {
            resetLinearTracking(state);
            state.linearTarget = state.lastAttackTarget;
            return;
        }
        if (!state.hasPrevCombatDYaw) {
            state.hasPrevCombatDYaw = true;
            state.prevCombatDYaw = dYaw;
            state.linearStreak = 1;
            state.linearAttacks = attackedThisTick ? 1 : 0;
            state.linearStartSeq = tickEnd.sequence();
            state.linearStartNano = tickEnd.nanoTime();
            state.linearMaxAbsDdYaw = 0.0;
            return;
        }
        double ddYaw = Math.abs(dYaw - state.prevCombatDYaw);
        boolean sameDirection = (dYaw * state.prevCombatDYaw) > 0.0;
        state.prevCombatDYaw = dYaw;
        if (!sameDirection || ddYaw > MAX_LINEAR_ACCEL_DDYAW) {
            state.linearStreak = 1;
            state.linearAttacks = attackedThisTick ? 1 : 0;
            state.linearStartSeq = tickEnd.sequence();
            state.linearStartNano = tickEnd.nanoTime();
            state.linearMaxAbsDdYaw = 0.0;
            return;
        }
        state.linearStreak++;
        if (attackedThisTick) {
            state.linearAttacks++;
        }
        if (ddYaw > state.linearMaxAbsDdYaw) {
            state.linearMaxAbsDdYaw = ddYaw;
        }
        if (state.linearStreak >= LINEAR_WINDOW && state.linearAttacks >= MIN_LINEAR_ATTACKS) {
            Map<String, String> details = new TreeMap<>();
            details.put("reason", "linear-combat-tracking");
            details.put("steps", Integer.toString(state.linearStreak));
            details.put("attacks", Integer.toString(state.linearAttacks));
            details.put("maxAbsDdYaw", format(state.linearMaxAbsDdYaw));
            details.put("lastAbsDYaw", format(absDYaw));
            if (report(session, state, state.linearStartSeq, state.linearStartNano, tickEnd,
                    String.format(Locale.ROOT, "linear-interpolation combat tracking (|ddYaw| <= %.4f deg over %d steps)",
                            state.linearMaxAbsDdYaw, state.linearStreak), details)) {
                resetLinearTracking(state);
            }
        }
    }

    private void checkTargetLock(PlayerSession session, State state, long tick, TimelineEvent.Inbound tickEnd, ClientSelf self,
                                 float yaw, float pitch, boolean attackedThisTick, TickLook.Rotation rotation) {
        int target = state.lastAttackTarget;
        boolean engaged = state.lastAttackTick != Long.MIN_VALUE && tick - state.lastAttackTick <= LOCK_ENGAGED_TICKS;
        List<ClientSelf.Eye> poses = self.eyes();
        double[] eye = poses == null || poses.isEmpty() ? null : lockEye(poses.get(0)); // standing: crouching only shifts it
        double[] centre = engaged ? lockCentre(replicas.entities().entities(session), target) : null;
        if (target != state.lockTarget || eye == null || centre == null || Math.abs(pitch) > LOCK_MAX_PITCH) {
            resetLock(state);
            if (eye != null && centre != null && Math.abs(pitch) <= LOCK_MAX_PITCH) {
                state.lockTarget = target;
                state.lockEye = eye;
                state.lockCentre = centre;
            }
            return;
        }
        double distance = Math.hypot(centre[0] - eye[0], centre[2] - eye[2]);
        if (distance < LOCK_MIN_DISTANCE || distance > LOCK_MAX_DISTANCE) {
            resetLock(state);
            state.lockTarget = target;
            state.lockEye = eye;
            state.lockCentre = centre;
            return;
        }
        double[][] eyes = {eye, eye, state.lockEye, state.lockEye};
        double[][] centres = {centre, state.lockCentre, centre, state.lockCentre};
        double[] wantYaw = new double[LOCK_READINGS];
        double[] wantPitch = new double[LOCK_READINGS];
        for (int k = 0; k < LOCK_READINGS; k++) {
            wantYaw[k] = yawTo(eyes[k], centres[k]);
            wantPitch[k] = pitchTo(eyes[k], centres[k]);
        }
        double targetSpeed = VanillaMath.wrapDegrees(wantYaw[2] - wantYaw[3]); // the eye held still, the target stepped
        state.lockEye = eye;
        state.lockCentre = centre;
        state.lockSamples.addLast(new LockSample(yaw, pitch, wantYaw, wantPitch, targetSpeed, attackedThisTick,
                rotation.sequence(), rotation.nanoTime()));
        while (state.lockSamples.size() > LOCK_WINDOW) {
            state.lockSamples.pollFirst();
        }
        if (state.lockSamples.size() < LOCK_WINDOW) {
            return;
        }
        LockSample[] w = state.lockSamples.toArray(new LockSample[0]);
        int attacks = 0;
        int reversals = 0;
        int lastSign = 0;
        double targetMotion = 0.0;
        for (int i = 0; i < w.length; i++) {
            if (w[i].attacked()) {
                attacks++;
            }
            if (i == 0) {
                continue; // its target speed reaches back before the window
            }
            double u = w[i].targetSpeed();
            targetMotion += Math.abs(u);
            if (Math.abs(u) >= LOCK_REVERSAL_SPEED) {
                int sign = u > 0.0 ? 1 : -1;
                if (lastSign != 0 && sign != lastSign) {
                    reversals++;
                }
                lastSign = sign;
            }
        }
        if (attacks < 1) {
            return;
        }
        boolean reversing = reversals >= LOCK_MIN_REVERSALS && targetMotion >= LOCK_MIN_TARGET_MOTION;
        int best = -1;
        double bestRatio = Double.POSITIVE_INFINITY;
        double bestMotion = 0.0;
        double bestOffset = 0.0;
        for (int k = 0; k < LOCK_READINGS; k++) {
            double motion = 0.0;
            double residual = 0.0;
            double offset = 0.0;
            for (int i = 1; i < w.length; i++) {
                double cos = Math.cos(Math.toRadians(w[i].pitch()));
                double wantDYaw = VanillaMath.wrapDegrees(w[i].wantYaw()[k] - w[i - 1].wantYaw()[k]);
                double wantDPitch = w[i].wantPitch()[k] - w[i - 1].wantPitch()[k];
                double dYaw = VanillaMath.wrapDegrees((double) w[i].yaw() - w[i - 1].yaw());
                double dPitch = (double) w[i].pitch() - w[i - 1].pitch();
                motion += Math.hypot(wantDYaw * cos, wantDPitch);
                residual += Math.hypot(VanillaMath.wrapDegrees(dYaw - wantDYaw) * cos, dPitch - wantDPitch);
                offset += Math.hypot(VanillaMath.wrapDegrees((double) w[i].yaw() - w[i].wantYaw()[k]) * cos,
                        (double) w[i].pitch() - w[i].wantPitch()[k]);
            }
            double ratio = residual / motion;
            if (motion >= LOCK_MIN_MOTION && ratio < bestRatio) {
                best = k;
                bestRatio = ratio;
                bestMotion = motion;
                bestOffset = offset / (w.length - 1);
            }
        }
        if (best < 0 || bestRatio > (reversing ? LOCK_MAX_RESIDUAL_RATIO : LOCK_MAX_STEADY_RATIO) || bestOffset > LOCK_MAX_MEAN_OFFSET) {
            return;
        }
        Map<String, String> details = new TreeMap<>();
        details.put("reason", "target-lock");
        details.put("target", Integer.toString(target));
        details.put("ticks", Integer.toString(LOCK_WINDOW));
        details.put("residualRatio", format(bestRatio));
        details.put("sweptDegrees", format(bestMotion));
        details.put("targetDegrees", format(targetMotion));
        details.put("reversals", Integer.toString(reversals));
        details.put("meanOffset", format(bestOffset));
        details.put("reading", (best < 2 ? "eye-after-move" : "eye-before-move") + "," + (best % 2 == 0 ? "target-after-step" : "target-before-step"));
        if (report(session, state, w[0].seq(), w[0].nano(), tickEnd,
                String.format(Locale.ROOT, "target-lock: rotation followed target %d with %.1f%% residual over %.1f deg (%d reversals in %d ticks)",
                        target, bestRatio * 100.0, bestMotion, reversals, LOCK_WINDOW), details)) {
            state.lockSamples.clear();
        }
    }

    /** The standing eye's position where it is known to within {@link #LOCK_MAX_RADIUS}, else null. */
    private static double[] lockEye(ClientSelf.Eye eye) {
        if (eye == null || eye.radius() > LOCK_MAX_RADIUS || eye.y1() - eye.y0() > LOCK_MAX_RADIUS
                || !Double.isFinite(eye.x()) || !Double.isFinite(eye.y0()) || !Double.isFinite(eye.y1()) || !Double.isFinite(eye.z())) {
            return null;
        }
        return new double[] {eye.x(), (eye.y0() + eye.y1()) * 0.5, eye.z()};
    }

    /** The centre of {@code target}'s box as the client sees it, where that is a single state known to within {@link #LOCK_MAX_RADIUS}. */
    private static double[] lockCentre(ClientEntities entities, int target) {
        if (target == Integer.MIN_VALUE) {
            return null;
        }
        List<ClientEntities.PossibleState> states = new java.util.ArrayList<>(2);
        entities.forEachPossibleState(target, states::add);
        if (states.size() != 1) {
            return null;
        }
        ClientEntities.PossibleState s = states.get(0);
        EntitySizes.Box b = s.bounds();
        if (!s.present() || !s.known() || !s.positionKnown() || b == null || s.positionRadius() > LOCK_MAX_RADIUS) {
            return null;
        }
        double[] c = {(b.minX() + b.maxX()) * 0.5, (b.minY() + b.maxY()) * 0.5, (b.minZ() + b.maxZ()) * 0.5};
        return Double.isFinite(c[0]) && Double.isFinite(c[1]) && Double.isFinite(c[2]) ? c : null;
    }

    private static double yawTo(double[] eye, double[] at) {
        return Math.toDegrees(Math.atan2(at[2] - eye[2], at[0] - eye[0])) - 90.0;
    }

    private static double pitchTo(double[] eye, double[] at) {
        return -Math.toDegrees(Math.atan2(at[1] - eye[1], Math.hypot(at[0] - eye[0], at[2] - eye[2])));
    }

    private static void resetLock(State state) {
        state.lockSamples.clear();
        state.lockTarget = Integer.MIN_VALUE;
        state.lockEye = null;
        state.lockCentre = null;
    }

    private void checkLattice(PlayerSession session, State state, long tick, TimelineEvent.Inbound tickEnd, LatticeStep step,
                              boolean attackedThisTick) {
        state.latticeHistory.addLast(step);
        if (state.latticeHistory.size() > LATTICE_HISTORY) {
            state.latticeHistory.pollFirst();
        }
        if (alone(session)) {
            state.aloneHistory.addLast(step);
            if (state.aloneHistory.size() > LATTICE_HISTORY / 2) {
                state.aloneHistory.pollFirst();
            }
        }
        state.latticeSinceFit++;
        if (Double.isNaN(state.latticeStep) ? state.latticeHistory.size() >= LATTICE_MIN_STEPS && state.latticeSinceFit >= 8
                : state.latticeSinceFit >= LATTICE_REFIT_STEPS) {
            refitLattice(state);
        }
        double latticeStep = state.latticeStep;
        if (Double.isNaN(latticeStep)) {
            return;
        }
        Boolean on = onLattice(step, latticeStep);
        boolean combat = attackedThisTick
                || (state.lastAttackTick != Long.MIN_VALUE && tick - state.lastAttackTick <= OFF_LATTICE_COMBAT_TICKS);
        while (!state.offLattice.isEmpty() && state.offLattice.peekFirst().tick() <= tick - OFF_LATTICE_WINDOW_TICKS) {
            state.offLattice.pollFirst();
        }
        if (on == null || !combat) {
            return;
        }
        state.offLattice.addLast(new CombatTurn(tick, !on, step, tickEnd.sequence(), tickEnd.nanoTime()));
        int off = 0;
        for (CombatTurn turn : state.offLattice) {
            off += turn.off() ? 1 : 0;
        }
        int turns = state.offLattice.size();
        if (off < MIN_OFF_LATTICE_STEPS || off < MIN_OFF_LATTICE_SHARE * turns) {
            return;
        }
        if (switchedLattice(state)) {
            return; // the player changed the sensitivity (or zooms with a scaled one): those turns share a lattice
        }
        CombatTurn oldest = state.offLattice.peekFirst();
        Map<String, String> details = new TreeMap<>();
        details.put("reason", "combat-lattice-break");
        details.put("offLattice", Integer.toString(off));
        details.put("turns", Integer.toString(turns));
        details.put("ticks", Integer.toString(OFF_LATTICE_WINDOW_TICKS));
        details.put("mouseStep", format(latticeStep));
        details.put("latticeFit", format(latticeFit(state.latticeHistory, latticeStep)));
        if (report(session, state, oldest.seq(), oldest.nano(), tickEnd,
                String.format(Locale.ROOT, "%d of %d combat turns off the player's mouse lattice (step %.5f deg)", off, turns, latticeStep),
                details)) {
            state.offLattice.clear();
        }
    }

    /**
     * Learns the player's own mouse step from the turns: the candidate (a small change divided by a small count) that
     * the most turns sit on, the largest of the near-best ones (a fraction of the step fits as well). A turn not made
     * by the mouse sits on a given step on both axes by chance about once in 300, so a step most turns sit on is the
     * mouse's. It is taken where it explains {@link #LATTICE_ESTABLISH_FIT} of the turns, or of the turns made with no
     * entity within {@link #ALONE_RADIUS} blocks (an aim assist turns toward a target; a cursor that is not a whole
     * number of counts, as with pointer acceleration on some platforms, a cinematic camera or a gamepad, leaves the
     * lattice wherever the player is), and kept while it explains {@link #LATTICE_KEEP_FIT} of them.
     */
    private static void refitLattice(State state) {
        state.latticeSinceFit = 0;
        double[] best = bestLattice(state.latticeHistory);
        if (best == null) {
            state.latticeStep = Double.NaN;
            return;
        }
        boolean same = !Double.isNaN(state.latticeStep) && Math.abs(best[1] - state.latticeStep) <= state.latticeStep * 0.01;
        boolean alone = state.aloneHistory.size() >= LATTICE_MIN_ALONE_STEPS
                && latticeFit(state.aloneHistory, best[1]) >= LATTICE_ESTABLISH_FIT;
        boolean established = best[0] >= LATTICE_ESTABLISH_FIT || (alone && best[0] >= LATTICE_KEEP_FIT);
        state.latticeStep = established || (same && best[0] >= LATTICE_KEEP_FIT) ? best[1] : Double.NaN;
    }

    /** Whether no entity (any type; one whose position is not known counts) is within {@link #ALONE_RADIUS} of the eye. */
    private boolean alone(PlayerSession session) {
        ClientSelf self = replicas.self().self(session);
        ClientSelf.Eye eye = self.eye();
        if (eye == null) {
            return false;
        }
        double r = ALONE_RADIUS + eye.radius();
        return !replicas.entities().entities(session).mayHaveEntityNear(self.selfId(), eye.x() - r, eye.y0() - r, eye.z() - r,
                eye.x() + r, eye.y1() + r, eye.z() + r, ALONE_RADIUS);
    }

    /** {@code [fit, step]} of the best lattice for these turns, or null. */
    private static double[] bestLattice(java.util.Collection<LatticeStep> steps) {
        double[] small = steps.stream()
                .flatMapToDouble(s -> java.util.stream.DoubleStream.of(Math.abs(s.dYaw()), Math.abs(s.dPitch())))
                .filter(v -> v >= MIN_LATTICE_STEP && v <= 1.0)
                .sorted().limit(LATTICE_CANDIDATE_DELTAS).toArray();
        java.util.TreeSet<Double> candidates = new java.util.TreeSet<>();
        for (double v : small) {
            for (int q = 1; q <= LATTICE_MAX_COUNT; q++) {
                double c = v / q;
                if (c >= MIN_LATTICE_STEP && c <= MAX_LATTICE_STEP) {
                    candidates.add(Math.round(c * 1.0E6) / 1.0E6);
                }
            }
        }
        double bestFit = -1.0;
        double[] fits = new double[candidates.size()];
        Double[] values = candidates.toArray(new Double[0]);
        for (int i = 0; i < values.length; i++) {
            fits[i] = latticeFit(steps, values[i]);
            bestFit = Math.max(bestFit, fits[i]);
        }
        double chosen = Double.NaN;
        for (int i = 0; i < values.length; i++) {
            if (fits[i] >= bestFit - 0.02) {
                chosen = values[i]; // ascending: the largest near-best step wins
            }
        }
        if (Double.isNaN(chosen)) {
            return null;
        }
        return new double[] {latticeFit(steps, chosen), chosen};
    }

    /** The share of the resolvable turns that sit on the lattice. */
    private static double latticeFit(java.util.Collection<LatticeStep> steps, double latticeStep) {
        int resolvable = 0;
        int on = 0;
        for (LatticeStep s : steps) {
            Boolean fits = onLattice(s, latticeStep);
            if (fits != null) {
                resolvable++;
                on += fits ? 1 : 0;
            }
        }
        return resolvable == 0 ? 0.0 : (double) on / resolvable;
    }

    /**
     * A sensitivity change instead of a break: the turns that left the lattice sit on another one (at least
     * {@link #LATTICE_SWITCH_FIT} of them, with {@link #LATTICE_SWITCH_DISTINCT} different changes, so one repeated
     * change does not make a lattice of its own). Turns an aim assist makes share none: each sits on a candidate by
     * chance about once in 300. Adopts it, with those turns as its history.
     */
    private static boolean switchedLattice(State state) {
        List<LatticeStep> off = new java.util.ArrayList<>();
        for (CombatTurn turn : state.offLattice) {
            if (turn.off()) {
                off.add(turn.step());
            }
        }
        double[] best = bestLattice(off);
        if (best == null || best[0] < LATTICE_SWITCH_FIT) {
            return false;
        }
        java.util.Set<Long> distinct = new java.util.HashSet<>();
        for (LatticeStep s : off) {
            if (Boolean.TRUE.equals(onLattice(s, best[1]))) {
                distinct.add(Math.round(Math.abs(s.dYaw()) * 1.0E4) * 100_000L + Math.round(Math.abs(s.dPitch()) * 1.0E4));
            }
        }
        if (distinct.size() < LATTICE_SWITCH_DISTINCT) {
            return false;
        }
        state.latticeHistory.clear();
        state.latticeHistory.addAll(off);
        state.aloneHistory.clear();
        state.latticeStep = best[1];
        state.latticeSinceFit = 0;
        state.offLattice.clear();
        return true;
    }

    /**
     * Whether a turn sits on the lattice: each axis a whole number of steps, to within {@link #LATTICE_TOLERANCE} of a
     * step (each frame's increment is {@code (float) (counts * multiplier) * 0.15F}, added to a float), or more where the
     * floats are coarse; null where they are too coarse to tell.
     */
    private static Boolean onLattice(LatticeStep s, double latticeStep) {
        Boolean yaw = axisOnLattice(s.dYaw(), s.prevYaw(), s.currYaw(), latticeStep);
        Boolean pitch = axisOnLattice(s.dPitch(), s.prevPitch(), s.currPitch(), latticeStep);
        if (yaw == null || pitch == null) {
            return null;
        }
        return yaw && pitch;
    }

    private static Boolean axisOnLattice(double delta, float from, float to, double latticeStep) {
        if (Math.abs(delta) < 1.0E-6) {
            return true;
        }
        double tolerance = Math.max(Math.max(LATTICE_TOLERANCE * latticeStep, LATTICE_MIN_TOLERANCE),
                LATTICE_ULP_FACTOR * Math.ulp(Math.max(Math.abs(from), Math.abs(to))));
        if (tolerance > LATTICE_UNRESOLVED * latticeStep) {
            return null;
        }
        return Math.abs(delta - Math.rint(delta / latticeStep) * latticeStep) <= tolerance;
    }

    private static boolean mayHoldSpyglass(ClientInventory inventory) {
        List<ClientInventory.View> views = inventory.views();
        if (views.isEmpty()) {
            return true;
        }
        for (ClientInventory.View view : views) {
            if (view.selected() < 0 || view.selected() >= view.hotbar().size()) {
                return true;
            }
            Stack main = view.hotbar().get(view.selected());
            Stack off = view.offhand();
            if (main == null || off == null
                    || "minecraft:spyglass".equals(main.item())
                    || "minecraft:spyglass".equals(off.item())) {
                return true;
            }
        }
        return false;
    }

    private boolean report(PlayerSession session, State state, long fromSeq, long fromNano, TimelineEvent.Inbound at,
                           String summary, Map<String, String> details) {
        if (state.lastReportNanos != Long.MIN_VALUE && at.nanoTime() - state.lastReportNanos < REPORT_INTERVAL_NANOS) {
            return false;
        }
        Admissibility admissibility = state.admissibility.evaluate(fromSeq);
        if (!admissibility.admissible()) {
            sink.rejected(session, ID, admissibility);
            return true;
        }
        sink.accept(session, new Evidence(ID, VERSION, EvidenceClass.NOMINAL_STATISTIC, fromSeq, at.sequence(),
                fromNano, at.nanoTime(), summary, details, admissibility));
        state.lastReportNanos = at.nanoTime();
        return true;
    }

    private static void resetTracking(State state) {
        state.hasPrev = false;
        state.pendingSnap = null;
        state.roboticSamples.clear();
        state.entropySamples.clear();
        state.currentTarget = Integer.MIN_VALUE;
        resetLinearTracking(state);
        state.offLattice.clear();
        resetLock(state);
    }

    private static String format(double v) {
        return String.format(Locale.ROOT, "%.4f", v);
    }
}
