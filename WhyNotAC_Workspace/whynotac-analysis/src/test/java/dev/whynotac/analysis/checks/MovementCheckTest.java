package dev.whynotac.analysis.checks;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.whynotac.analysis.evidence.Admissibility;
import dev.whynotac.analysis.evidence.Evidence;
import dev.whynotac.analysis.evidence.EvidenceClass;
import dev.whynotac.analysis.evidence.EvidenceSink;
import dev.whynotac.analysis.movement.EngineTags;
import dev.whynotac.analysis.movement.MovementTracker;
import dev.whynotac.math.vanilla.PlatformCos;
import dev.whynotac.math.vanilla.PositionCodec;
import dev.whynotac.math.vanilla.VanillaMath;
import dev.whynotac.math.vector.Vec3d;
import dev.whynotac.physics.Boat;
import dev.whynotac.physics.BoatState;
import dev.whynotac.physics.Border;
import dev.whynotac.physics.Box;
import dev.whynotac.physics.Colliders;
import dev.whynotac.physics.Horse;
import dev.whynotac.physics.HorseState;
import dev.whynotac.physics.ItemSteering;
import dev.whynotac.physics.OnFoot;
import dev.whynotac.physics.PlayerState;
import dev.whynotac.protocol.packet.BlockFace;
import dev.whynotac.protocol.packet.BlockPosition;
import dev.whynotac.protocol.packet.ClientboundPacket;
import dev.whynotac.protocol.packet.Hand;
import dev.whynotac.protocol.packet.RelativeFlag;
import dev.whynotac.protocol.packet.ServerboundPacket;
import dev.whynotac.protocol.packet.Stack;
import dev.whynotac.protocol.session.PlayerSession;
import dev.whynotac.protocol.session.SessionRegistry;
import dev.whynotac.protocol.session.TimelineEvent;
import dev.whynotac.protocol.session.TimelineEvent.ClientFact;
import dev.whynotac.protocol.session.TimelineEvent.ClientFact.Fact;
import dev.whynotac.protocol.session.TimelineEvent.ClientFact.Trust;
import dev.whynotac.protocol.session.TimelineEvent.Observation.Source;
import dev.whynotac.world.BlockStates;
import dev.whynotac.world.Replicas;
import it.unimi.dsi.fastutil.objects.Object2ObjectOpenHashMap;
import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * The check over a client that runs the same on-foot step and sends what {@code LocalPlayer} sends: its own
 * ticks are explained, and a client that moves, lands or sends otherwise is not. (The step itself is held to
 * the real client by the physics module's truth tests; this holds the tracking around it.)
 */
class MovementCheckTest {

    private static final BlockStates STATES = BlockStates.vanilla();
    private static final ClientboundPacket.Dimension OVERWORLD = new ClientboundPacket.Dimension("minecraft:overworld", -64, 384, false);
    private static final UUID ME = new UUID(7, 7);
    private static final int SELF = 1;
    private static final long SECOND = 1_000_000_000L;
    private static final int STONE = STATES.firstStateOf("minecraft:stone");
    private static final int AIR = STATES.firstStateOf("minecraft:air");
    private static final PlayerState.Keys NONE = PlayerState.Keys.NONE;
    private static final PlayerState.Keys FORWARD = new PlayerState.Keys(true, false, false, false, false, false, false);
    private static final PlayerState.Keys SPRINT = new PlayerState.Keys(true, false, false, false, false, false, true);
    private static final PlayerState.Keys SPRINT_JUMP = new PlayerState.Keys(true, false, false, false, true, false, true);
    private static final PlayerState.Keys STRAFE_SNEAK = new PlayerState.Keys(false, false, true, false, false, true, false);
    private static final PlayerState.Keys JUMP = new PlayerState.Keys(false, false, false, false, true, false, false);

    /** Blocks placed on the ground ({@link #place}), as the synthetic client holds them. */
    private final Map<List<Integer>, Integer> placed = new java.util.HashMap<>();

    /** Stone below y 64, air above, and what was placed: the replica's world, as the synthetic client sees it. */
    private final Colliders.World GROUND = new Colliders.World() {
        @Override
        public BlockStates states() {
            return STATES;
        }

        @Override
        public int blockState(int x, int y, int z) {
            Integer p = placed.get(List.of(x, y, z));
            return p != null ? p : y < 64 ? STONE : AIR;
        }

        @Override
        public boolean isLoaded(int chunkX, int chunkZ) {
            return chunkX >= -2 && chunkX <= 2 && chunkZ >= -2 && chunkZ <= 2;
        }

        @Override
        public Boolean fastLava() {
            return OVERWORLD.fastLava();
        }
    };

    private final List<Evidence> evidence = new ArrayList<>();
    private final List<Admissibility> rejected = new ArrayList<>();
    private final Map<MovementTracker.Outcome, Integer> outcomes = new EnumMap<>(MovementTracker.Outcome.class);
    private final List<MovementTracker.Tick> ticks = new ArrayList<>();
    private MovementTracker tracker;
    private PlayerSession session;
    private long seq;
    private long now;
    private int pingId;
    private int teleportId;

    // the synthetic client
    private PlayerState player;
    private boolean firstTick = true;
    private double sentX;
    private double sentY;
    private double sentZ;
    private float sentYRot;
    private float sentXRot;
    private boolean sentOnGround;
    private boolean sentCollision;
    private int reminder;
    private boolean sentSprinting;
    private PlayerState.Keys sentInput = NONE;
    private final ClientSpeed speed = new ClientSpeed();
    private OnFoot.Effects effects = OnFoot.Effects.NONE;
    /** The synthetic client wears an elytra that can glide, and whether it tells the server when it starts. */
    private boolean elytra;
    private boolean sendsGlideStart = true;
    /** The synthetic client's CPU: its {@code Math.cos}. */
    private PlatformCos platform = PlatformCos.X86_64;
    /** The item the synthetic client uses (null: none), and what it sends from its keybinds at the start of the next tick. */
    private OnFoot.ItemUse use;
    /**
     * Villagers without AI (they stay where they were added; added after the player, they tick after it): {x, y, z}, or
     * {x, y, z, width, height} for another living entity that stands still so (a horse before its mount).
     */
    private final List<double[]> villagers = new ArrayList<>();
    /**
     * Boats the player walks among ({x, y, z}; added after it, they tick after it): solid to the player
     * ({@code OnFoot.Conditions.solids}) unless {@code clientIgnoresBoats}, and each pushes it in its tick where the player's
     * box meets its own grown by 0.2F across and shrunk by 0.01F up and down, from no higher than its bottom.
     */
    private final List<double[]> boats = new ArrayList<>();
    private boolean clientIgnoresBoats;
    private int boatPushes;
    /** Firework rockets attached to the player, as the client holds them (added after it: they tick after it). */
    private int rockets;
    /**
     * The synthetic client's world border at its move (null: far), and a lerp it follows ({centre x, centre z, from, to,
     * ticks}) with the steps its level took since.
     */
    private Border border;
    private double[] borderLerp;
    private int borderSteps;
    /** The client collides with the size after its level's last step, not before it. */
    private boolean borderAhead;
    /** The synthetic client wears leather boots (its feet slot, as the server set it unless the client lies). */
    private boolean leatherBoots;
    /** Whether their pushes reach the player (teams); {@code ignorePushes}: the client drops them. */
    private boolean pushedByVillagers = true;
    private boolean ignorePushes;
    private final List<ServerboundPacket> keybinds = new ArrayList<>();
    /** A riptide the synthetic client's next tick releases ({@code TridentItem.releaseUsing}), its strength; null: none. */
    private Float riptide;
    /** The server's spin attack flag as the synthetic client holds it (its pose). */
    private boolean spinAttack;
    // the server: its movement speed modifiers in its own order (an Object2ObjectArrayMap, insertion order), and
    // whether it sends them again when sprinting starts or stops (as it does: the modifier set changed)
    private final List<ClientboundPacket.UpdateAttributes.Modifier> serverModifiers = new ArrayList<>();
    private boolean serverSendsSpeed;

    /** {@code Identifier}'s equality and hash: what the client's modifier table sees of an id. */
    private record Key(String namespace, String path) {
        static Key of(String id) {
            int colon = id.indexOf(':');
            return new Key(id.substring(0, colon), id.substring(colon + 1));
        }

        @Override
        public int hashCode() {
            return 31 * namespace.hashCode() + path.hashCode();
        }
    }

    /**
     * The client's movement speed attribute: base {@code 0.1F}, the modifiers adding to it and those multiplying the
     * total each in fastutil's own table ({@code AttributeInstance}), summed in its iteration order.
     */
    private static final class ClientSpeed implements OnFoot.Speed {
        private static final String SPRINTING = "minecraft:sprinting";
        private final Object2ObjectOpenHashMap<Key, Double> added = new Object2ObjectOpenHashMap<>();
        private final Object2ObjectOpenHashMap<Key, Double> total = new Object2ObjectOpenHashMap<>();

        boolean holdsSprinting() {
            return total.containsKey(Key.of(SPRINTING));
        }

        @Override
        public double value(boolean sprintModifier) {
            assertEquals(holdsSprinting(), sprintModifier, "the synthetic client's state follows its own attribute");
            double value = 0.1F;
            for (double amount : added.values()) {
                value += amount;
            }
            for (double amount : total.values()) {
                value *= 1.0 + amount;
            }
            return value;
        }

        @Override
        public OnFoot.Speed setSprinting(boolean sprinting) {
            total.remove(Key.of(SPRINTING));
            if (sprinting) {
                total.put(Key.of(SPRINTING), (double) 0.3F);
            }
            return this;
        }

        /** {@code handleUpdateAttributes}: every modifier removed, then the update's added in its order. */
        void replace(List<ClientboundPacket.UpdateAttributes.Modifier> modifiers) {
            added.clear();
            total.clear();
            for (ClientboundPacket.UpdateAttributes.Modifier m : modifiers) {
                switch (m.operation()) {
                    case ADD_VALUE -> added.put(Key.of(m.id()), m.amount());
                    case ADD_MULTIPLIED_TOTAL -> total.put(Key.of(m.id()), m.amount());
                    default -> throw new AssertionError(m);
                }
            }
        }
    }

    @BeforeEach
    void setUp() {
        SessionRegistry registry = new SessionRegistry(Runnable::run, 1, (s, e, t) -> { throw new AssertionError(t); });
        Replicas replicas = Replicas.vanilla();
        replicas.listeners().forEach(registry::addListener);
        registry.addListener(new MovementCheck(new EvidenceSink() {
            @Override
            public void accept(PlayerSession s, Evidence e) {
                evidence.add(e);
            }

            @Override
            public void rejected(PlayerSession s, String check, Admissibility a) {
                rejected.add(a);
            }
        }, replicas));
        tracker = new MovementTracker();
        registry.addListener((s, event) -> {
            MovementTracker.Tick tick = tracker.onEvent(event, replicas.world().world(s), replicas.entities().entities(s), replicas.inventory().inventory(s));
            if (tick != null) {
                ticks.add(tick);
                outcomes.merge(tick.outcome(), 1, Integer::sum);
            }
        });
        session = registry.openReplay("test");
        deliver(new TimelineEvent.Observation(seq++, now, Source.WIRE, Source.WIRE, 774, "edge decoding"));
        deliver(new ClientFact(seq++, now, Fact.IDENTITY, "UNAUTHENTICATED", Trust.CLAIMED, "test"));
        deliver(new ClientFact(seq++, now, Fact.NATIVE_PROTOCOL, "774", Trust.FORMAT_BOUND, "test"));
        deliver(new ClientFact(seq++, now, Fact.TRANSLATOR, "none", Trust.FORMAT_BOUND, "test"));
        deliver(new ClientFact(seq++, now, Fact.TRANSACTION_ORIGIN, "CLIENT", Trust.FORMAT_BOUND, "test"));
        deliver(new TimelineEvent.Bound(seq++, now, ME, "me", SELF));
        out(VanillaTagsPacket.packet()); // the configuration phase
        out(new ClientboundPacket.Login(SELF, 8, OVERWORLD, 0));
        out(new ClientboundPacket.ChunkCacheCenter(0, 0));
        for (int x = -2; x <= 2; x++) {
            for (int z = -2; z <= 2; z++) {
                out(new ClientboundPacket.LevelChunk(x, z, chunk(OVERWORLD.sections())));
            }
        }
        // a new LocalPlayer: the client's defaults
        player = new PlayerState(0.0, 0.0, 0.0, Vec3d.ZERO, -180.0F, 0.0F, false, false, false, false, false, 0.0, false, false, false,
                PlayerState.Pose.STANDING, NONE, 0, 0, 0, null, false, Vec3d.ZERO, false, false);
        teleport(0.5, 64.0, 0.5, 30.0F, 0.0F);
        in(new ServerboundPacket.PlayerLoaded());
    }

    // --- the synthetic client ---

    /**
     * The server teleports the player, {@code after} following it; the client handles them before its next tick and
     * replies.
     */
    private void teleport(double x, double y, double z, float yaw, float pitch, ClientboundPacket... after) {
        int id = ++teleportId;
        out(new ClientboundPacket.PlayerPosition(id, new Vec3d(x, y, z), Vec3d.ZERO, yaw, pitch, Set.of()));
        for (ClientboundPacket p : after) {
            out(p);
        }
        sync();
        player = new PlayerState(x, y, z, Vec3d.ZERO, yaw, pitch, player.onGround(), player.horizontalCollision(), player.minorHorizontalCollision(),
                player.verticalCollision(), player.verticalCollisionBelow(), player.fallDistance(), player.sprinting(), player.sprintModifier(),
                player.crouching(), player.pose(), player.keys(), player.noJumpDelay(), player.sprintTriggerTime(), player.autoJumpTime(), player.support(),
                player.onGroundNoBlocks(), player.stuckSpeedMultiplier(), player.swimming(), player.eyeInWater(), player.fallFlying(),
                player.inPowderSnow(), player.inWater(), player.spinAttackTicks());
        in(new ServerboundPacket.AcceptTeleportation(id));
        in(new ServerboundPacket.MovePlayer(x, y, z, yaw, pitch, true, true, false, false));
    }

    /** One client tick with these keys and this rotation; {@code cheat} moves the result before it is sent. */
    private void tick(PlayerState.Keys keys, float yRot, float xRot, Vec3d cheat) throws Colliders.Unknown {
        keybinds.forEach(this::in); // Minecraft.handleKeybinds, before the player's tick
        keybinds.clear();
        PlayerState pre = rotate(player, yRot, xRot);
        OnFoot.Step step = OnFoot.step(pre, keys, GROUND, new OnFoot.Conditions(true, OnFoot.DEFAULT_SPRINT_WINDOW, firstTick, speed, effects, use,
                elytra, platform, border, leatherBoots).withRiptide(riptide).withSpinAttack(spinAttack).withSolids(clientIgnoresBoats ? List.of()
                : boats.stream().map(MovementCheckTest::boatBox).toList()));
        riptide = null;
        PlayerState post = step.state();
        firstTick = false;
        if (step.startedGliding() && sendsGlideStart) {
            in(new ServerboundPacket.PlayerCommand(SELF, ServerboundPacket.PlayerCommand.Action.START_FALL_FLYING, 0)); // LocalPlayer.aiStep
        }
        if (!cheat.equals(Vec3d.ZERO)) {
            post = move(post, cheat);
        }
        player = post;
        if (!keys.equals(sentInput)) {
            in(new ServerboundPacket.PlayerInput(keys.forward(), keys.backward(), keys.left(), keys.right(), keys.jump(), keys.shift(), keys.sprint()));
            sentInput = keys;
        }
        boolean sprintSent = post.sprinting() != sentSprinting;
        if (sprintSent) {
            in(new ServerboundPacket.PlayerCommand(SELF, post.sprinting() ? ServerboundPacket.PlayerCommand.Action.START_SPRINTING
                    : ServerboundPacket.PlayerCommand.Action.STOP_SPRINTING, 0));
            sentSprinting = post.sprinting();
        }
        reminder++;
        boolean position = VanillaMath.lengthSquared(post.x() - sentX, post.y() - sentY, post.z() - sentZ) > VanillaMath.square(2.0E-4) || reminder >= 20;
        boolean rotation = yRot != sentYRot || xRot != sentXRot;
        boolean flags = post.onGround() != sentOnGround || post.horizontalCollision() != sentCollision;
        if (position || rotation || flags) {
            in(new ServerboundPacket.MovePlayer(position ? post.x() : Double.NaN, position ? post.y() : Double.NaN, position ? post.z() : Double.NaN,
                    rotation ? yRot : Float.NaN, rotation ? xRot : Float.NaN, position, rotation, post.onGround(), post.horizontalCollision()));
        }
        if (position) {
            sentX = post.x();
            sentY = post.y();
            sentZ = post.z();
            reminder = 0;
        }
        if (rotation) {
            sentYRot = yRot;
            sentXRot = xRot;
        }
        sentOnGround = post.onGround();
        sentCollision = post.horizontalCollision();
        villagersPush();
        boatsPush();
        rocketsBoost();
        borderStep();
        in(new ServerboundPacket.ClientTickEnd());
        now += SECOND / 20;
        if (sprintSent && serverSendsSpeed) {
            // the server's setSprinting: its modifier removed, then added at the end of its set when sprinting
            serverModifiers.removeIf(m -> m.id().equals(ClientSpeed.SPRINTING));
            if (post.sprinting()) {
                serverModifiers.add(new ClientboundPacket.UpdateAttributes.Modifier(ClientSpeed.SPRINTING, 0.3F,
                        ClientboundPacket.UpdateAttributes.Operation.ADD_MULTIPLIED_TOTAL));
            }
            sendSpeed(true);
        }
    }

    /** The server's movement speed update, handled before the client's next tick ({@code handled} false: ignored). */
    private void sendSpeed(boolean handled) {
        out(new ClientboundPacket.UpdateAttributes(SELF, List.of(new ClientboundPacket.UpdateAttributes.Attribute("minecraft:movement_speed", 0.1F,
                serverModifiers))));
        sync();
        if (handled) {
            speed.replace(serverModifiers);
            player = withSprintModifier(player, speed.holdsSprinting());
        }
    }

    /**
     * The server adds ({@code amplifier} 0 or more) or removes ({@code -1}) an effect the step reads; the client
     * handles it before its next tick ({@code handled} false: ignores it).
     */
    private void potion(String effect, int amplifier, boolean handled) {
        out(amplifier < 0 ? new ClientboundPacket.RemoveMobEffect(SELF, effect) : new ClientboundPacket.MobEffect(SELF, effect, amplifier, 600, 0));
        sync();
        if (handled) {
            int level = amplifier + 1;
            OnFoot.Effects e = effects;
            effects = switch (effect) {
                case "minecraft:jump_boost" -> new OnFoot.Effects(level, e.levitation(), e.slowFalling(), e.blindness(), e.dolphinsGrace(), e.weaving());
                case "minecraft:levitation" -> new OnFoot.Effects(e.jumpBoost(), level, e.slowFalling(), e.blindness(), e.dolphinsGrace(), e.weaving());
                case "minecraft:slow_falling" -> new OnFoot.Effects(e.jumpBoost(), e.levitation(), level > 0, e.blindness(), e.dolphinsGrace(), e.weaving());
                case "minecraft:blindness" -> new OnFoot.Effects(e.jumpBoost(), e.levitation(), e.slowFalling(), level > 0, e.dolphinsGrace(), e.weaving());
                case "minecraft:weaving" -> new OnFoot.Effects(e.jumpBoost(), e.levitation(), e.slowFalling(), e.blindness(), e.dolphinsGrace(), level > 0);
                default -> throw new AssertionError(effect);
            };
        }
    }

    /** The server fills the first hotbar slot (selected) and the off hand: the player's InventoryMenu, hotbar 36..44, off hand 45. */
    private void hold(String mainHand, String offHand) {
        List<Stack> items = new ArrayList<>();
        for (int i = 0; i < 46; i++) {
            items.add(Stack.EMPTY);
        }
        if (mainHand != null) {
            items.set(36, new Stack(mainHand, 1, List.of(), List.of(), null, false));
        }
        if (offHand != null) {
            items.set(45, new Stack(offHand, 1, List.of(), List.of(), null, false));
        }
        out(new ClientboundPacket.ContainerSetContent(0, 1, items, Stack.EMPTY));
        sync();
    }

    /** The server sets the feet armor slot (the InventoryMenu's slot 8), which the client handles before its next tick. */
    private void wear(String feet) {
        out(new ClientboundPacket.ContainerSetSlot(0, 1, 8, feet == null ? Stack.EMPTY : new Stack(feet, 1, List.of(), List.of(), null, false)));
        sync();
        leatherBoots = "minecraft:leather_boots".equals(feet);
    }

    /** The server's living-entity flags (1: using, 2: the off hand), handled before the client's next tick. */
    private void livingFlags(int flags) {
        out(new ClientboundPacket.SetEntityData(SELF, List.of(new ClientboundPacket.SetEntityData.DataEntry(8, ClientboundPacket.SetEntityData.Kind.BYTE,
                flags)), 0));
        sync();
    }

    /** The server's shared flags (sprinting, gliding) as the client holds them, handled before its next tick. */
    private void sharedFlags(boolean gliding) {
        out(new ClientboundPacket.SetEntityData(SELF, List.of(new ClientboundPacket.SetEntityData.DataEntry(0, ClientboundPacket.SetEntityData.Kind.BYTE,
                (player.sprinting() ? 1 << 3 : 0) | (gliding ? 1 << 7 : 0))), 0));
        sync();
        player = player.withFallFlying(gliding);
    }

    /**
     * From high up, a jump press starts a glide that turns {@code turn} degrees a tick, looking {@code pitch(i)} down in
     * its tick {@code i} (up when negative), until the player lands; the server echoes the start, then ends the glide the
     * tick after the landing.
     */
    private void glide(float turn, java.util.function.IntToDoubleFunction pitch) throws Colliders.Unknown {
        startGlide();
        float yaw = -90.0F;
        for (int i = 0; i < 400 && !player.onGround(); i++) {
            tick(NONE, yaw -= turn, (float) pitch.applyAsDouble(i), Vec3d.ZERO);
        }
        assertTrue(player.onGround() && player.fallFlying(), String.valueOf(player));
        land(yaw);
    }

    /** A jump press in the air over the ground, facing east, starts the glide; the server echoes it a tick later. */
    private void startGlide() throws Colliders.Unknown {
        elytra = true;
        teleport(0.5, 100.0, 16.5, -90.0F, 0.0F);
        ticks(5, NONE, -90.0F);
        tick(JUMP, -90.0F, 10.0F, Vec3d.ZERO);
        assertTrue(player.fallFlying(), String.valueOf(player));
        tick(NONE, -90.0F, 10.0F, Vec3d.ZERO);
        sharedFlags(true); // the server's echo of tryToStartFallFlying
    }

    /** On the ground, gliding still: a tick sliding on, then the server ends the glide and the player stands. */
    private void land(float yaw) throws Colliders.Unknown {
        tick(NONE, yaw, 0.0F, Vec3d.ZERO);
        sharedFlags(false); // LivingEntity.updateFallFlying on the server: it cannot glide on the ground
        ticks(20, NONE, yaw);
        assertFalse(player.fallFlying());
        assertEquals(PlayerState.Pose.STANDING, player.pose());
    }

    private static ServerboundPacket.UseItem useItem(Hand hand) {
        return new ServerboundPacket.UseItem(hand, 1, 30.0F, 0.0F);
    }

    private static final ServerboundPacket.PlayerAction RELEASE = new ServerboundPacket.PlayerAction(
            ServerboundPacket.PlayerAction.Action.RELEASE_USE_ITEM, new BlockPosition(0, 0, 0), BlockFace.DOWN, 0);

    /** A potion effect whose attribute modifier multiplies the speed's total, as the server adds it. */
    private void effect(String effect, String modifier, double amount, boolean handled) {
        out(new ClientboundPacket.MobEffect(SELF, effect, 0, 600, 0));
        serverModifiers.add(new ClientboundPacket.UpdateAttributes.Modifier(modifier, amount, ClientboundPacket.UpdateAttributes.Operation.ADD_MULTIPLIED_TOTAL));
        sendSpeed(handled);
    }

    private void villager(int id, double x, double y, double z) {
        out(new ClientboundPacket.AddEntity(id, new UUID(1, id), "minecraft:villager", x, y, z, Vec3d.ZERO, null, (byte) 0, (byte) 0, (byte) 0, 0));
        sync();
        villagers.add(new double[] {x, y, z});
    }

    /**
     * The villagers' ticks after the player's: {@code LivingEntity.pushEntities} finds the player where its box meets
     * theirs ({@code EntityType.VILLAGER}: 0.6 by 1.95), then {@code Entity.push(Entity)} adds to its motion.
     */
    private void villagersPush() {
        if (!pushedByVillagers || ignorePushes) {
            return;
        }
        for (double[] v : villagers) {
            float half = (v.length > 3 ? (float) v[3] : 0.6F) / 2.0F;
            float height = v.length > 3 ? (float) v[4] : 1.95F;
            Box b = player.box();
            if (!(b.minX() < v[0] + half && b.maxX() > v[0] - half && b.minY() < v[1] + height && b.maxY() > v[1] && b.minZ() < v[2] + half
                    && b.maxZ() > v[2] - half)) {
                continue;
            }
            double d = v[0] - player.x();
            double e = v[2] - player.z();
            double f = Math.max(Math.abs(d), Math.abs(e));
            if (f >= 0.01F) {
                f = Math.sqrt(f);
                d /= f;
                e /= f;
                double g = 1.0 / f;
                if (g > 1.0) {
                    g = 1.0;
                }
                d *= g;
                e *= g;
                d *= 0.05F;
                e *= 0.05F;
                Vec3d m = player.deltaMovement();
                player = withDelta(player, new Vec3d(m.x() + -d, m.y() + 0.0, m.z() + -e));
            }
        }
    }

    /** An oak boat's box at (x, y, z): 1.375 by 0.5625 ({@code EntityType.OAK_BOAT}). */
    private static Box boatBox(double[] b) {
        float half = 1.375F / 2.0F;
        return new Box(b[0] - half, b[1], b[2] - half, b[0] + half, b[1] + 0.5625F, b[2] + half);
    }

    /** An oak boat the server adds at (x, y, z), where it stays: the player walks among it. */
    private void solidBoat(int id, double x, double y, double z) {
        out(ClientboundPacket.AddEntity.received(id, new UUID(5, id), "minecraft:oak_boat", x, y, z, Vec3d.ZERO, (byte) 0, (byte) 0, (byte) 0, 0));
        sync();
        boats.add(new double[] {x, y, z});
    }

    /**
     * The boats' ticks after the player's ({@code AbstractBoat.tick}): {@code getEntities(boat, box.inflate(0.2F, -0.01F, 0.2F))}
     * finds the player, and {@code AbstractBoat.push} pushes it from no higher than the boat's bottom
     * ({@code Entity.push(Entity)}, the boat the one pushing).
     */
    private void boatsPush() {
        if (ignorePushes) {
            return;
        }
        for (double[] v : boats) {
            Box z = boatBox(v).inflate(0.2F, -0.01F, 0.2F);
            Box b = player.box();
            if (!b.intersects(z.minX(), z.minY(), z.minZ(), z.maxX(), z.maxY(), z.maxZ()) || !(b.minY() <= v[1])) {
                continue;
            }
            double d = player.x() - v[0];
            double e = player.z() - v[2];
            double f = Math.max(Math.abs(d), Math.abs(e));
            if (f >= 0.01F) {
                f = Math.sqrt(f);
                d /= f;
                e /= f;
                double g = 1.0 / f;
                if (g > 1.0) {
                    g = 1.0;
                }
                d *= g;
                e *= g;
                d *= 0.05F;
                e *= 0.05F;
                Vec3d m = player.deltaMovement();
                player = withDelta(player, new Vec3d(m.x() + d, m.y() + 0.0, m.z() + e));
                boatPushes++;
            }
        }
    }

    /**
     * {@code FireworkRocketEntity.tick} for each rocket attached to the player, after its tick: a gliding player is
     * boosted toward its look ({@code getLookAngle}).
     */
    private void rocketsBoost() {
        for (int i = 0; i < rockets && player.fallFlying(); i++) {
            Vec3d look = Vec3d.viewVector(player.xRot(), player.yRot());
            Vec3d d = player.deltaMovement();
            player = withDelta(player, new Vec3d(d.x() + (look.x() * 0.1 + (look.x() * 1.5 - d.x()) * 0.5),
                    d.y() + (look.y() * 0.1 + (look.y() * 1.5 - d.y()) * 0.5), d.z() + (look.z() * 0.1 + (look.z() * 1.5 - d.z()) * 0.5)));
        }
    }

    /** The server sets a static world border, which the client processes before its next tick. */
    private void staticBorder(double centerX, double centerZ, double size) {
        out(new ClientboundPacket.InitializeBorder(centerX, centerZ, size, size, 0L, 29999984));
        sync();
        border = bounds(centerX, centerZ, size);
        borderLerp = null;
    }

    /** The server sets a border moving from {@code from} to {@code to} over {@code time} ticks. */
    private void lerpingBorder(double centerX, double centerZ, double from, double to, long time) {
        out(new ClientboundPacket.InitializeBorder(centerX, centerZ, from, to, time, 29999984));
        sync();
        border = bounds(centerX, centerZ, from);
        borderLerp = new double[] {centerX, centerZ, from, to, time};
        borderSteps = 0;
    }

    private static Border bounds(double centerX, double centerZ, double size) {
        return new Border(centerX - size / 2.0, centerZ - size / 2.0, centerX + size / 2.0, centerZ + size / 2.0);
    }

    /**
     * {@code ClientLevel.tick}, after the entities: a lerp's step. The collision reads the size before the last step (the
     * start's for the first), the target once all steps are taken; step {@code k}'s size is {@code from + k / ticks * (to - from)}.
     */
    private void borderStep() {
        if (borderLerp == null) {
            return;
        }
        borderSteps++;
        double from = borderLerp[2];
        double to = borderLerp[3];
        double time = borderLerp[4];
        int step = borderAhead ? borderSteps : borderSteps - 1;
        border = bounds(borderLerp[0], borderLerp[1], borderSteps >= time ? to : from + step / time * (to - from));
    }

    /** The server adds a firework rocket at the player, attached to {@code target} (the server's pairing: entity and data). */
    private void rocket(int id, int target) {
        out(new ClientboundPacket.AddEntity(id, new UUID(2, id), "minecraft:firework_rocket", player.x(), player.y(), player.z(), Vec3d.ZERO, null,
                (byte) 0, (byte) 0, (byte) 0, 0));
        out(new ClientboundPacket.SetEntityData(id, List.of(new ClientboundPacket.SetEntityData.DataEntry(9,
                ClientboundPacket.SetEntityData.Kind.OPTIONAL_UNSIGNED_INT, target)), 0));
    }

    private void ticks(int count, PlayerState.Keys keys, float yRot) throws Colliders.Unknown {
        for (int i = 0; i < count; i++) {
            tick(keys, yRot, 0.0F, Vec3d.ZERO);
        }
    }

    private void ticks(int count, PlayerState.Keys keys, float yRot, float xRot) throws Colliders.Unknown {
        for (int i = 0; i < count; i++) {
            tick(keys, yRot, xRot, Vec3d.ZERO);
        }
    }

    private static PlayerState rotate(PlayerState p, float yRot, float xRot) {
        return new PlayerState(p.x(), p.y(), p.z(), p.deltaMovement(), yRot, xRot, p.onGround(), p.horizontalCollision(), p.minorHorizontalCollision(),
                p.verticalCollision(), p.verticalCollisionBelow(), p.fallDistance(), p.sprinting(), p.sprintModifier(), p.crouching(), p.pose(), p.keys(),
                p.noJumpDelay(), p.sprintTriggerTime(), p.autoJumpTime(), p.support(), p.onGroundNoBlocks(), p.stuckSpeedMultiplier(),
                p.swimming(), p.eyeInWater(), p.fallFlying(), p.inPowderSnow(), p.inWater(), p.spinAttackTicks());
    }

    private static PlayerState move(PlayerState p, Vec3d by) {
        return new PlayerState(p.x() + by.x(), p.y() + by.y(), p.z() + by.z(), p.deltaMovement(), p.yRot(), p.xRot(), p.onGround(),
                p.horizontalCollision(), p.minorHorizontalCollision(), p.verticalCollision(), p.verticalCollisionBelow(), p.fallDistance(), p.sprinting(),
                p.sprintModifier(), p.crouching(), p.pose(), p.keys(), p.noJumpDelay(), p.sprintTriggerTime(), p.autoJumpTime(), p.support(),
                p.onGroundNoBlocks(), p.stuckSpeedMultiplier(), p.swimming(), p.eyeInWater(), p.fallFlying(), p.inPowderSnow(), p.inWater(), p.spinAttackTicks());
    }

    private static PlayerState withDelta(PlayerState p, Vec3d delta) {
        return new PlayerState(p.x(), p.y(), p.z(), delta, p.yRot(), p.xRot(), p.onGround(), p.horizontalCollision(), p.minorHorizontalCollision(),
                p.verticalCollision(), p.verticalCollisionBelow(), p.fallDistance(), p.sprinting(), p.sprintModifier(), p.crouching(), p.pose(), p.keys(),
                p.noJumpDelay(), p.sprintTriggerTime(), p.autoJumpTime(), p.support(), p.onGroundNoBlocks(), p.stuckSpeedMultiplier(),
                p.swimming(), p.eyeInWater(), p.fallFlying(), p.inPowderSnow(), p.inWater(), p.spinAttackTicks());
    }

    private static PlayerState withSprintModifier(PlayerState p, boolean sprintModifier) {
        return new PlayerState(p.x(), p.y(), p.z(), p.deltaMovement(), p.yRot(), p.xRot(), p.onGround(), p.horizontalCollision(), p.minorHorizontalCollision(),
                p.verticalCollision(), p.verticalCollisionBelow(), p.fallDistance(), p.sprinting(), sprintModifier, p.crouching(), p.pose(), p.keys(),
                p.noJumpDelay(), p.sprintTriggerTime(), p.autoJumpTime(), p.support(), p.onGroundNoBlocks(), p.stuckSpeedMultiplier(),
                p.swimming(), p.eyeInWater(), p.fallFlying(), p.inPowderSnow(), p.inWater(), p.spinAttackTicks());
    }

    /** The server sets a block; the client handles it before its next tick. */
    private void place(int x, int y, int z, int state) {
        out(new ClientboundPacket.BlockUpdate(new BlockPosition(x, y, z), state));
        sync();
        placed.put(List.of(x, y, z), state);
    }

    // --- timeline helpers ---

    private void deliver(TimelineEvent event) {
        session.deliver(event);
    }

    private void out(ClientboundPacket packet) {
        deliver(new TimelineEvent.Outbound(seq++, now, packet));
    }

    private void in(ServerboundPacket packet) {
        deliver(new TimelineEvent.Inbound(seq++, now, 0, packet));
    }

    /** A transaction the client answers at once: everything sent before it was handled before its next tick. */
    private void sync() {
        int id = ping();
        acknowledge(id);
    }

    private int ping() {
        int id = ++pingId;
        out(new ClientboundPacket.Ping(id));
        return id;
    }

    private void acknowledge(int id) {
        in(new ServerboundPacket.Pong(id));
        deliver(new TimelineEvent.Acknowledged(seq++, now, id, now, 0));
    }

    /** A chunk of {@code sections} sections: stone up to y 64, air above. */
    private static byte[] chunk(int sections) {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        varInt(body, 0); // no heightmaps
        ByteArrayOutputStream data = new ByteArrayOutputStream();
        for (int i = 0; i < sections; i++) {
            boolean solid = -64 + i * 16 < 64;
            data.write(solid ? 0x10 : 0);
            data.write(0); // non-empty count (short)
            data.write(0); // single-valued palette
            varInt(data, solid ? STONE : AIR);
            data.write(0); // biomes: one value
            varInt(data, 0);
        }
        varInt(body, data.size());
        body.writeBytes(data.toByteArray());
        varInt(body, 0); // block entities
        return body.toByteArray();
    }

    private static void varInt(ByteArrayOutputStream out, int value) {
        while ((value & ~0x7F) != 0) {
            out.write(value & 0x7F | 0x80);
            value >>>= 7;
        }
        out.write(value);
    }

    // --- a boat the player steers ---

    private static final int BOAT = 40;
    /** The synthetic client's boat, and the keys its next tick steers by (AbstractBoat.setInput). */
    private BoatState boat;
    private Boat.Input boatInput = Boat.Input.NONE;

    /**
     * An oak boat put on the stone at (x, 64, z), its ground flag set by a sync; the player ticks a few times on foot, among
     * it ({@link #boats}) until it mounts.
     */
    private void boatOnGround(double x, double z) throws Colliders.Unknown {
        boatOnGround(x, 64.0, z);
    }

    /** As {@link #boatOnGround(double, double)}, on the ground at height {@code y}. */
    private void boatOnGround(double x, double y, double z) throws Colliders.Unknown {
        out(ClientboundPacket.AddEntity.received(BOAT, new UUID(4, 4), "minecraft:oak_boat", x, y, z, Vec3d.ZERO, (byte) 0, (byte) 0, (byte) 0, 0));
        out(new ClientboundPacket.EntityPositionSync(BOAT, new Vec3d(x, y, z), Vec3d.ZERO, 0.0F, 0.0F, true));
        sync();
        boats.add(new double[] {x, y, z});
        ticks(4, NONE, 30.0F);
    }

    /** The server puts the player on the boat; the client handles it before its next tick, the boat then as it held it. */
    private void mount(double x, double z) throws Colliders.Unknown {
        mount(x, 64.0, z);
    }

    private void mount(double x, double y, double z) throws Colliders.Unknown {
        out(new ClientboundPacket.SetPassengers(BOAT, new int[] {SELF}));
        sync();
        boats.clear(); // ridden: not one the player walks among (isPassengerOfSameVehicle), and it moves
        boat = new BoatState(x, y, z, Vec3d.ZERO, 0.0F, 0.0F, 0.0F, Boat.status(x, y, z, GROUND), 0.0, 0.0, true, false, false, false,
                Boat.supportingBlock(x, y, z, GROUND), false, Vec3d.ZERO);
    }

    /** One ride tick: the boat's (PaddleBoat), then the passenger's (its input, its rotation, the vehicle's move moved by {@code cheat}). */
    private void rideTick(PlayerState.Keys keys, Vec3d cheat) throws Colliders.Unknown {
        boat = Boat.tick(boat, boatInput, GROUND, new Boat.Conditions(false, null, List.of()));
        boolean[] paddles = Boat.paddles(boatInput);
        in(new ServerboundPacket.PaddleBoat(paddles[0], paddles[1]));
        if (!keys.equals(sentInput)) {
            in(new ServerboundPacket.PlayerInput(keys.forward(), keys.backward(), keys.left(), keys.right(), keys.jump(), keys.shift(), keys.sprint()));
            sentInput = keys;
        }
        in(new ServerboundPacket.MovePlayer(Double.NaN, Double.NaN, Double.NaN, 30.0F, 0.0F, false, true, false, false));
        BoatState.Interpolation left = boat.interpolation(); // ServerboundMoveVehiclePacket.fromEntity: its target while it interpolates
        in(new ServerboundPacket.MoveVehicle((left != null ? left.target() : new Vec3d(boat.x(), boat.y(), boat.z())).add(cheat),
                left != null ? left.targetYRot() : boat.yRot(), left != null ? left.targetXRot() : boat.xRot(), boat.onGround()));
        in(new ServerboundPacket.ClientTickEnd());
        now += SECOND / 20;
        boatInput = new Boat.Input(keys.left(), keys.right(), keys.forward(), keys.backward()); // LocalPlayer.rideTick
    }

    // --- a horse the player rides ---

    private static final int HORSE = 41;
    private static final Horse.Conditions HORSE_CONDITIONS = new Horse.Conditions(0.3F, 0.8, 1.0F, 0.08, Horse.Effects.NONE, 0.8F, true, 1.3964844F,
            1.6F, null, List.of());
    /** The synthetic client's horse, the keys its rider's last tick had, and a riding jump released in that tick (its power, or -1). */
    private HorseState horse;
    private PlayerState.Keys riderKeys = NONE;
    private int released = -1;

    /** A tame, saddled horse (speed 0.3, jump strength 0.8) put on the stone at (x, 64, z); the player ticks a few times on foot. */
    private void horseOnGround(double x, double z) throws Colliders.Unknown {
        out(ClientboundPacket.AddEntity.received(HORSE, new UUID(5, 5), "minecraft:horse", x, 64.0, z, Vec3d.ZERO, (byte) 0, (byte) 0, (byte) 0, 0));
        out(new ClientboundPacket.SetEntityData(HORSE, List.of(new ClientboundPacket.SetEntityData.DataEntry(17,
                ClientboundPacket.SetEntityData.Kind.BYTE, 2)), 0)); // tame
        out(new ClientboundPacket.SetEquipment(HORSE, List.of(new ClientboundPacket.SetEquipment.Slot("saddle",
                new Stack("minecraft:saddle", 1, List.of(), List.of(), null, false)))));
        out(new ClientboundPacket.UpdateAttributes(HORSE, List.of(
                new ClientboundPacket.UpdateAttributes.Attribute("minecraft:movement_speed", 0.3F, List.of()),
                new ClientboundPacket.UpdateAttributes.Attribute("minecraft:jump_strength", 0.8, List.of()))));
        out(new ClientboundPacket.EntityPositionSync(HORSE, new Vec3d(x, 64.0, z), Vec3d.ZERO, 0.0F, 0.0F, true));
        sync();
        villagers.add(new double[] {x, 64.0, z, 1.3964844F, 1.6F}); // its pushEntities pushes the player where they meet
        ticks(4, NONE, 30.0F);
    }

    /** The server puts the player on the horse; the client handles it before its next tick, the horse then as it held it. */
    private void mountHorse(double x, double z) throws Colliders.Unknown {
        out(new ClientboundPacket.SetPassengers(HORSE, new int[] {SELF}));
        sync();
        villagers.removeIf(v -> v.length > 3); // a vehicle pushes nothing (isPushable), its rider least of all
        horse = new HorseState(x, 64.0, z, Vec3d.ZERO, 0.0F, 0.0F, true, false, false, false, 0.0, Horse.supportingBlock(x, 64.0, z, GROUND,
                HORSE_CONDITIONS), false, Vec3d.ZERO, false, 0, 0.0F, false, false, 0, null, 0.0, false);
        riderKeys = NONE;
        released = -1;
    }

    /**
     * One ride tick: the horse's (the input its rider's last tick left, the rotation this tick sends, the jump released
     * then), then the passenger's: its riding jump when the jump key was let go ({@code power}: the one sent, -1 for
     * the key's), its input, its rotation and the horse's move moved by {@code cheat}.
     */
    private void horseRideTick(PlayerState.Keys keys, Vec3d cheat, int power) throws Colliders.Unknown {
        if (released >= 0) {
            horse = Horse.onPlayerJump(horse, released, true);
        }
        float[] input = Horse.riderInput(riderKeys);
        horse = Horse.tick(horse, new Horse.Rider(input[0], input[1], 30.0F, 0.0F), GROUND, HORSE_CONDITIONS);
        released = -1;
        if (riderKeys.jump() && !keys.jump()) {
            released = power >= 0 ? power : heldJumpPower;
            in(new ServerboundPacket.PlayerCommand(SELF, ServerboundPacket.PlayerCommand.Action.START_RIDING_JUMP, released));
        }
        heldJumpPower = !keys.jump() ? 0 : !riderKeys.jump() ? 0 : Math.min(heldJumpPower + 10, 90); // held 1 to 9 ticks: 10 a tick
        if (!keys.equals(sentInput)) {
            in(new ServerboundPacket.PlayerInput(keys.forward(), keys.backward(), keys.left(), keys.right(), keys.jump(), keys.shift(), keys.sprint()));
            sentInput = keys;
        }
        in(new ServerboundPacket.MovePlayer(Double.NaN, Double.NaN, Double.NaN, 30.0F, 0.0F, false, true, false, false));
        BoatState.Interpolation left = horse.interpolation(); // ServerboundMoveVehiclePacket.fromEntity: its target while it interpolates
        in(new ServerboundPacket.MoveVehicle((left != null ? left.target() : new Vec3d(horse.x(), horse.y(), horse.z())).add(cheat),
                left != null ? left.targetYRot() : horse.yRot(), left != null ? left.targetXRot() : horse.xRot(), horse.onGround()));
        in(new ServerboundPacket.ClientTickEnd());
        now += SECOND / 20;
        riderKeys = keys;
    }

    // --- a pig the player steers ---

    private static final int PIG = 42;
    /** The synthetic client's pig's boost ({@code ItemBasedSteering}) and the boost time it was sent. */
    private ItemSteering pigSteering = ItemSteering.NONE;
    private int pigBoostTotal;

    /** A pig's ridden tick: the default speed (0.25) times 0.225 and the boost's factor, a step of 1 under a player, no float. */
    private static Horse.Conditions pigConditions(float speed) {
        return new Horse.Conditions(speed, 0.0, 1.0F, 0.08, Horse.Effects.NONE, 0.8F, false, 0.9F, 0.9F, null, List.of());
    }

    /** A saddled pig put on the stone at (x, 64, z), the player holding a carrot on a stick; the player ticks a few times on foot. */
    private void pigOnGround(double x, double z, String held) throws Colliders.Unknown {
        hold(held, null);
        out(ClientboundPacket.AddEntity.received(PIG, new UUID(6, 6), "minecraft:pig", x, 64.0, z, Vec3d.ZERO, (byte) 0, (byte) 0, (byte) 0, 0));
        out(new ClientboundPacket.SetEquipment(PIG, List.of(new ClientboundPacket.SetEquipment.Slot("saddle",
                new Stack("minecraft:saddle", 1, List.of(), List.of(), null, false)))));
        out(new ClientboundPacket.EntityPositionSync(PIG, new Vec3d(x, 64.0, z), Vec3d.ZERO, 0.0F, 0.0F, true));
        sync();
        ticks(4, NONE, 30.0F);
    }

    /** The server puts the player on the pig; the client handles it before its next tick, the pig then as it held it. */
    private void mountPig(double x, double z) throws Colliders.Unknown {
        out(new ClientboundPacket.SetPassengers(PIG, new int[] {SELF}));
        sync();
        horse = new HorseState(x, 64.0, z, Vec3d.ZERO, 0.0F, 0.0F, true, false, false, false, 0.0, Horse.supportingBlock(x, 64.0, z, GROUND,
                pigConditions(0.05625F)), false, Vec3d.ZERO, false, 0, 0.0F, false, false, 0, null, 0.0, false);
        pigSteering = ItemSteering.NONE;
    }

    /** The server's boost time reaches the client ({@code onSynced}): the boost starts from 0. */
    private void boostPig(int total) {
        out(new ClientboundPacket.SetEntityData(PIG, List.of(new ClientboundPacket.SetEntityData.DataEntry(17,
                ClientboundPacket.SetEntityData.Kind.INT, total)), 0));
        sync();
        pigSteering = ItemSteering.synced();
        pigBoostTotal = total;
    }

    /** One ride tick: the pig's (its boost counted, then ahead where the rider looks), then the rider's rotation and the pig's move moved by {@code cheat}. */
    private void pigRideTick(Vec3d cheat) throws Colliders.Unknown {
        pigSteering = pigSteering.tick(pigBoostTotal);
        float speed = (float) (0.25 * 0.225 * pigSteering.factor(pigBoostTotal));
        horse = Horse.tick(horse, new Horse.Rider(0.0F, 1.0F, 30.0F, 0.0F), GROUND, pigConditions(speed));
        in(new ServerboundPacket.MovePlayer(Double.NaN, Double.NaN, Double.NaN, 30.0F, 0.0F, false, true, false, false));
        in(new ServerboundPacket.MoveVehicle(new Vec3d(horse.x(), horse.y(), horse.z()).add(cheat), horse.yRot(), horse.xRot(), horse.onGround()));
        in(new ServerboundPacket.ClientTickEnd());
        now += SECOND / 20;
    }

    // --- a strider the player steers ---

    private static final int STRIDER = 43;
    private static final java.util.Set<String> WARM = java.util.Set.of("minecraft:lava");

    /** A lava pool (sources) in the stone's top layer, x -4 to 8 and z 8 to 20, beside where the strider is put. */
    private void lavaPool() {
        int lava = STATES.firstStateOf("minecraft:lava"); // level=0: a source
        for (int x = -4; x <= 8; x++) {
            for (int z = 8; z <= 20; z++) {
                place(x, 63, z, lava);
            }
        }
    }

    /** A saddled strider put on the stone at (x, 64, z), the player holding {@code held}; the player ticks a few times on foot. */
    private void striderOnGround(double x, double z, String held, boolean noAi) throws Colliders.Unknown {
        hold(held, null);
        out(ClientboundPacket.AddEntity.received(STRIDER, new UUID(7, 7), "minecraft:strider", x, 64.0, z, Vec3d.ZERO, (byte) 0, (byte) 0, (byte) 0, 0));
        out(new ClientboundPacket.SetEquipment(STRIDER, List.of(new ClientboundPacket.SetEquipment.Slot("saddle",
                new Stack("minecraft:saddle", 1, List.of(), List.of(), null, false)))));
        if (noAi) {
            out(new ClientboundPacket.SetEntityData(STRIDER, List.of(new ClientboundPacket.SetEntityData.DataEntry(15,
                    ClientboundPacket.SetEntityData.Kind.BYTE, 1)), 0));
        }
        out(new ClientboundPacket.EntityPositionSync(STRIDER, new Vec3d(x, 64.0, z), Vec3d.ZERO, 0.0F, 0.0F, true));
        sync();
        ticks(4, NONE, 30.0F);
    }

    /** A strider's ridden tick: the default speed (0.175) times 0.55, or with its suffocating modifier times 0.35, and the boost's factor. */
    private Horse.Conditions striderConditions(java.util.Set<String> warm) {
        float factor = pigSteering.factor(pigBoostTotal);
        double suffocating = 0.175F + 0.175F * (double) -0.34F;
        return new Horse.Conditions(0.0F, 0.0, 1.0F, 0.08, Horse.Effects.NONE, 0.8F, false, 0.9F, 1.7F, null, List.of(),
                new Horse.Strider((float) ((double) 0.175F * 0.55F * factor), (float) (suffocating * 0.35F * factor), warm));
    }

    /** The server puts the player on the strider; the client handles it before its next tick, the strider then as it held it. */
    private void mountStrider(double x, double z) throws Colliders.Unknown {
        out(new ClientboundPacket.SetPassengers(STRIDER, new int[] {SELF}));
        sync();
        pigSteering = ItemSteering.NONE;
        horse = new HorseState(x, 64.0, z, Vec3d.ZERO, 0.0F, 0.0F, true, false, false, false, 0.0, Horse.supportingBlock(x, 64.0, z, GROUND,
                striderConditions(WARM)), false, Vec3d.ZERO, false, 0, 0.0F, false, false, 0, null, 0.0, false);
    }

    /**
     * One ride tick: the strider's (its boost counted, its suffocation set from where it is, ahead where the rider looks),
     * then the rider's rotation and its move; {@code warm}: the blocks the client takes to keep it from suffocating.
     */
    private void striderRideTick(java.util.Set<String> warm) throws Colliders.Unknown {
        pigSteering = pigSteering.tick(pigBoostTotal);
        horse = Horse.tick(horse, new Horse.Rider(0.0F, 1.0F, 30.0F, 0.0F), GROUND, striderConditions(warm));
        in(new ServerboundPacket.MovePlayer(Double.NaN, Double.NaN, Double.NaN, 30.0F, 0.0F, false, true, false, false));
        in(new ServerboundPacket.MoveVehicle(new Vec3d(horse.x(), horse.y(), horse.z()), horse.yRot(), horse.xRot(), horse.onGround()));
        in(new ServerboundPacket.ClientTickEnd());
        now += SECOND / 20;
    }

    // --- a nautilus the player rides ---

    private static final int NAUTILUS = 45;
    private static final Horse.Conditions NAUTILUS_CONDITIONS = new Horse.Conditions(0.0F, 0.0, 1.0F, 0.08, Horse.Effects.NONE, 0.8F, false, 0.875F,
            0.95F, null, List.of(), null, null, new Horse.Nautilus(1.0));

    /** A tame, saddled nautilus put on the stone at (x, 64, z); the player ticks a few times on foot. */
    private void nautilusOnGround(double x, double z) throws Colliders.Unknown {
        out(ClientboundPacket.AddEntity.received(NAUTILUS, new UUID(9, 9), "minecraft:nautilus", x, 64.0, z, Vec3d.ZERO, (byte) 0, (byte) 0, (byte) 0,
                0));
        out(new ClientboundPacket.SetEntityData(NAUTILUS, List.of(new ClientboundPacket.SetEntityData.DataEntry(17,
                ClientboundPacket.SetEntityData.Kind.BYTE, 4)), 0)); // tame (TamableAnimal)
        out(new ClientboundPacket.SetEquipment(NAUTILUS, List.of(new ClientboundPacket.SetEquipment.Slot("saddle",
                new Stack("minecraft:saddle", 1, List.of(), List.of(), null, false)))));
        out(new ClientboundPacket.EntityPositionSync(NAUTILUS, new Vec3d(x, 64.0, z), Vec3d.ZERO, 0.0F, 0.0F, true));
        sync();
        villagers.add(new double[] {x, 64.0, z, 0.875F, 0.95F});
        ticks(4, NONE, 30.0F);
    }

    /** The server puts the player on the nautilus; the client handles it before its next tick (its dash cooled down). */
    private void mountNautilus(double x, double z) throws Colliders.Unknown {
        out(new ClientboundPacket.SetPassengers(NAUTILUS, new int[] {SELF}));
        sync();
        villagers.removeIf(v -> v.length > 3);
        horse = new HorseState(x, 64.0, z, Vec3d.ZERO, 0.0F, 0.0F, true, false, false, false, 0.0, Horse.supportingBlock(x, 64.0, z, GROUND,
                NAUTILUS_CONDITIONS), false, Vec3d.ZERO, false, 0, 0.0F, false, false, 0, null, 0.0, false, 0);
        riderKeys = NONE;
        nautilusJump = null;
        jumpRidingTicks = 0;
        jumpRidingScale = 0.0F;
    }

    /** The synthetic client's {@code LocalPlayer.jumpRidingTicks} and {@code jumpRidingScale}, and the power its last tick sent (or null). */
    private int jumpRidingTicks;
    private float jumpRidingScale;
    private Integer nautilusJump;

    /**
     * One ride tick: the nautilus's (the input its rider's last tick left, the rotation this tick sends, the jump released
     * then), then the passenger's ({@code LocalPlayer.aiStep}): once its dash cooled down its riding jump when the jump key
     * was let go (and {@code spam}: one even while it cools down), its input, its rotation and the nautilus's move moved by
     * {@code cheat}.
     */
    private void nautilusRideTick(PlayerState.Keys keys, float pitch, Vec3d cheat, boolean spam) throws Colliders.Unknown {
        nautilusRideTick(keys, pitch, cheat, spam, null);
    }

    /** {@link #nautilusRideTick}, a jump released sending {@code power} (null: the key's; {@code MIN_VALUE}: none). */
    private void nautilusRideTick(PlayerState.Keys keys, float pitch, Vec3d cheat, boolean spam, Integer power) throws Colliders.Unknown {
        if (nautilusJump != null) {
            horse = Horse.onNautilusJump(horse, nautilusJump);
        }
        float[] input = Horse.riderInput(riderKeys);
        horse = Horse.tick(horse, new Horse.Rider(input[0], input[1], 30.0F, pitch), GROUND, NAUTILUS_CONDITIONS);
        nautilusJump = riderJump(keys, horse.dashCooldown() == 0, spam, power);
        if (!keys.equals(sentInput)) {
            in(new ServerboundPacket.PlayerInput(keys.forward(), keys.backward(), keys.left(), keys.right(), keys.jump(), keys.shift(), keys.sprint()));
            sentInput = keys;
        }
        in(new ServerboundPacket.MovePlayer(Double.NaN, Double.NaN, Double.NaN, 30.0F, pitch, false, true, false, false));
        in(new ServerboundPacket.MoveVehicle(new Vec3d(horse.x(), horse.y(), horse.z()).add(cheat), horse.yRot(), horse.xRot(), horse.onGround()));
        in(new ServerboundPacket.ClientTickEnd());
        now += SECOND / 20;
        riderKeys = keys;
    }

    /**
     * The rider's {@code LocalPlayer.aiStep} on a vehicle whose dash cools down: once {@code cooledDown} (and {@code spam}:
     * even before) the jump key's count, and the riding jump a release sends ({@code power}: null the key's, {@code
     * MIN_VALUE} none); returns the power sent, or null.
     */
    private Integer riderJump(PlayerState.Keys keys, boolean cooledDown, boolean spam, Integer power) {
        Integer sent = null;
        if (cooledDown || spam) { // getJumpCooldown() == 0
            if (jumpRidingTicks < 0 && ++jumpRidingTicks == 0) {
                jumpRidingScale = 0.0F;
            }
            if (riderKeys.jump() && !keys.jump() || spam) {
                jumpRidingTicks = -10;
                if (power == null || power != Integer.MIN_VALUE) {
                    sent = power != null ? power : (int) Math.floor(jumpRidingScale * 100.0F);
                    in(new ServerboundPacket.PlayerCommand(SELF, ServerboundPacket.PlayerCommand.Action.START_RIDING_JUMP, sent));
                }
            } else if (!riderKeys.jump() && keys.jump()) {
                jumpRidingTicks = 0;
                jumpRidingScale = 0.0F;
            } else if (riderKeys.jump()) {
                jumpRidingTicks++;
                jumpRidingScale = jumpRidingTicks < 10 ? jumpRidingTicks * 0.1F : 0.8F + 2.0F / (jumpRidingTicks - 9) * 0.1F;
            }
        } else {
            jumpRidingScale = 0.0F;
        }
        return sent;
    }

    // --- a camel the player rides ---

    private static final int CAMEL = 46;
    /** The synthetic client's rider's {@code isSprinting} (what the camel's next tick reads) and {@code wasSprinting} (what it sent). */
    private boolean camelRiderSprinting;
    private boolean camelSentSprinting;

    private static Horse.Conditions camelConditions(boolean sprinting) {
        return new Horse.Conditions(0.0F, 0.42F, 1.5F, 0.08, Horse.Effects.NONE, 0.8F, true, 1.7F, 2.375F, null, List.of(), null, null, null,
                new Horse.Camel(0.09F, sprinting));
    }

    /** A saddled camel put on the stone at (x, 64, z), the client's game time set first ({@code gameTime}; null: never); a few ticks on foot. */
    private void camelOnGround(double x, double z, Long gameTime, long lastPoseChange) throws Colliders.Unknown {
        camelOnGround(x, 64.0, z, gameTime, lastPoseChange);
    }

    /** {@link #camelOnGround} at the height {@code y}. */
    private void camelOnGround(double x, double y, double z, Long gameTime, long lastPoseChange) throws Colliders.Unknown {
        if (gameTime != null) {
            out(new ClientboundPacket.SetTime(gameTime, gameTime, true));
        }
        out(ClientboundPacket.AddEntity.received(CAMEL, new UUID(10, 10), "minecraft:camel", x, y, z, Vec3d.ZERO, (byte) 0, (byte) 0, (byte) 0, 0));
        out(new ClientboundPacket.SetEquipment(CAMEL, List.of(new ClientboundPacket.SetEquipment.Slot("saddle",
                new Stack("minecraft:saddle", 1, List.of(), List.of(), null, false)))));
        if (lastPoseChange != 0L) {
            out(new ClientboundPacket.SetEntityData(CAMEL, List.of(new ClientboundPacket.SetEntityData.DataEntry(19,
                    ClientboundPacket.SetEntityData.Kind.LONG, lastPoseChange)), 0));
        }
        out(new ClientboundPacket.EntityPositionSync(CAMEL, new Vec3d(x, y, z), Vec3d.ZERO, 0.0F, 0.0F, true));
        sync();
        villagers.add(new double[] {x, y, z, 1.7F, 2.375F});
        ticks(4, NONE, 30.0F);
    }

    /** The server puts the player on the camel; the client handles it before its next tick (the rider not sprinting). */
    private void mountCamel(double x, double z) throws Colliders.Unknown {
        mountCamel(x, 64.0, z);
    }

    private void mountCamel(double x, double y, double z) throws Colliders.Unknown {
        out(new ClientboundPacket.SetPassengers(CAMEL, new int[] {SELF}));
        sync();
        villagers.removeIf(v -> v.length > 3);
        horse = new HorseState(x, y, z, Vec3d.ZERO, 0.0F, 0.0F, true, false, false, false, 0.0, Horse.supportingBlock(x, y, z, GROUND,
                camelConditions(false)), false, Vec3d.ZERO, false, 0, 0.0F, false, false, 0, null, 0.0, false, 0, false);
        riderKeys = NONE;
        nautilusJump = null;
        jumpRidingTicks = 0;
        jumpRidingScale = 0.0F;
        camelRiderSprinting = false;
        camelSentSprinting = false;
    }

    /**
     * One ride tick: the camel's (the input its rider's last tick left, its sprint, the jump released then), then the
     * passenger's: the riding jump once the dash cooled down, its sprint ({@code sprint}: null kept) sent when changed, its
     * input, its rotation and the camel's move moved by {@code cheat}.
     */
    private void camelRideTick(PlayerState.Keys keys, Boolean sprint, Vec3d cheat, Integer power) throws Colliders.Unknown {
        camelRideTick(keys, sprint, cheat, power, false);
    }

    /** {@link #camelRideTick}, a riding jump sent at once when {@code spam}, cooled down or not. */
    private void camelRideTick(PlayerState.Keys keys, Boolean sprint, Vec3d cheat, Integer power, boolean spam) throws Colliders.Unknown {
        if (nautilusJump != null) {
            horse = Horse.onCamelJump(horse, nautilusJump);
        }
        float[] input = Horse.riderInput(riderKeys);
        horse = Horse.tick(horse, new Horse.Rider(input[0], input[1], 30.0F, 0.0F), GROUND, camelConditions(camelRiderSprinting));
        nautilusJump = riderJump(keys, horse.dashCooldown() == 0, spam, power);
        if (sprint != null) {
            camelRiderSprinting = sprint;
        }
        if (!keys.equals(sentInput)) {
            in(new ServerboundPacket.PlayerInput(keys.forward(), keys.backward(), keys.left(), keys.right(), keys.jump(), keys.shift(), keys.sprint()));
            sentInput = keys;
        }
        in(new ServerboundPacket.MovePlayer(Double.NaN, Double.NaN, Double.NaN, 30.0F, 0.0F, false, true, false, false));
        in(new ServerboundPacket.MoveVehicle(new Vec3d(horse.x(), horse.y(), horse.z()).add(cheat), horse.yRot(), horse.xRot(), horse.onGround()));
        if (camelRiderSprinting != camelSentSprinting) { // sendIsSprintingIfNeeded, on a vehicle it controls
            in(new ServerboundPacket.PlayerCommand(SELF, camelRiderSprinting ? ServerboundPacket.PlayerCommand.Action.START_SPRINTING
                    : ServerboundPacket.PlayerCommand.Action.STOP_SPRINTING, 0));
            camelSentSprinting = camelRiderSprinting;
        }
        in(new ServerboundPacket.ClientTickEnd());
        now += SECOND / 20;
        riderKeys = keys;
    }

    // --- a happy ghast the player steers ---

    private static final int GHAST = 44;
    private static final Horse.Conditions GHAST_CONDITIONS = new Horse.Conditions(0.0F, 0.0, 1.0F, 0.08, Horse.Effects.NONE, 0.8F, false, 4.0F,
            4.0F, null, List.of(), null, Horse.Flying.of(0.05));

    /** A happy ghast (in a harness, or not) put in the air at (x, 70, z), staying still or not; the player ticks a few times on foot. */
    private void ghastInTheAir(double x, double z, boolean harness, boolean staysStill) throws Colliders.Unknown {
        out(ClientboundPacket.AddEntity.received(GHAST, new UUID(8, 8), "minecraft:happy_ghast", x, 70.0, z, Vec3d.ZERO, (byte) 0, (byte) 0, (byte) 0,
                0));
        if (harness) {
            out(new ClientboundPacket.SetEquipment(GHAST, List.of(new ClientboundPacket.SetEquipment.Slot("body",
                    new Stack("minecraft:white_harness", 1, List.of(), List.of(), null, false)))));
        }
        if (staysStill) {
            out(new ClientboundPacket.SetEntityData(GHAST, List.of(new ClientboundPacket.SetEntityData.DataEntry(18,
                    ClientboundPacket.SetEntityData.Kind.BOOLEAN, 1)), 0));
        }
        out(new ClientboundPacket.EntityPositionSync(GHAST, new Vec3d(x, 70.0, z), Vec3d.ZERO, 0.0F, 0.0F, false));
        sync();
        ticks(4, NONE, 30.0F);
    }

    /** The server puts the player on the ghast; the client handles it before its next tick, the ghast then as it held it. */
    private void mountGhast(double x, double z) throws Colliders.Unknown {
        out(new ClientboundPacket.SetPassengers(GHAST, new int[] {SELF}));
        sync();
        horse = new HorseState(x, 70.0, z, Vec3d.ZERO, 0.0F, 0.0F, false, false, false, false, 0.0, null, false, Vec3d.ZERO, false, 0, 0.0F, false,
                false, 0, null, 0.0, false);
        riderKeys = NONE;
    }

    /**
     * One ride tick: the ghast's (the input and jump key its rider's last tick left, the rotation this tick sends), then
     * the rider's input, its rotation and the ghast's move moved by {@code cheat}.
     */
    private void ghastRideTick(PlayerState.Keys keys, float pitch, Vec3d cheat) throws Colliders.Unknown {
        float[] input = Horse.riderInput(riderKeys);
        horse = Horse.tick(horse, new Horse.Rider(input[0], input[1], 30.0F, pitch, riderKeys.jump()), GROUND, GHAST_CONDITIONS);
        if (!keys.equals(sentInput)) {
            in(new ServerboundPacket.PlayerInput(keys.forward(), keys.backward(), keys.left(), keys.right(), keys.jump(), keys.shift(), keys.sprint()));
            sentInput = keys;
        }
        in(new ServerboundPacket.MovePlayer(Double.NaN, Double.NaN, Double.NaN, 30.0F, pitch, false, true, false, false));
        in(new ServerboundPacket.MoveVehicle(new Vec3d(horse.x(), horse.y(), horse.z()).add(cheat), horse.yRot(), horse.xRot(), horse.onGround()));
        in(new ServerboundPacket.ClientTickEnd());
        now += SECOND / 20;
        riderKeys = keys;
    }

    /** The power of the jump key held so far (jumpRidingScale * 100 for up to 9 ticks held). */
    private int heldJumpPower;

    private List<MovementTracker.Tick> horseTicks() {
        return ticks.stream().filter(MovementTracker.Tick::horse).toList();
    }

    private List<MovementTracker.Tick> rideTicks() {
        return ticks.stream().filter(t -> t.sentVehicle() != null || t.reason() != null && t.reason().startsWith("riding")).toList();
    }

    private int count(MovementTracker.Outcome outcome) {
        return outcomes.getOrDefault(outcome, 0);
    }

    private void walkAround() throws Colliders.Unknown {
        ticks(5, NONE, 30.0F);
        ticks(30, FORWARD, 30.0F);
        ticks(10, SPRINT, 31.5F);
        ticks(25, SPRINT_JUMP, 33.0F);
        ticks(15, NONE, 33.0F);
        ticks(20, STRAFE_SNEAK, 120.0F);
        ticks(20, NONE, 120.0F);
    }

    // --- tests ---

    // --- the run anchor: a lost claim taken up again while the player runs on (MovementTracker.runAnchor) ---

    /** A packet WhyNotAC cannot read, in the next tick: the claim ends there. */
    private void loseTheClaim(PlayerState.Keys keys, float yRot) throws Colliders.Unknown {
        keybinds.add(new ServerboundPacket.Untranslatable("minecraft:unknown_test_packet"));
        tick(keys, yRot, 0.0F, Vec3d.ZERO);
    }

    private long count(int from, MovementTracker.Outcome outcome) {
        return ticks.subList(from, ticks.size()).stream().filter(t -> t.outcome() == outcome).count();
    }

    @ParameterizedTest
    @EnumSource(names = {"FORWARD", "SPRINT", "DIAGONAL", "SPRINT_JUMP", "JUMP"})
    void aPlayerRunningOnIsTakenUpAgainWithoutStopping(Run run) throws Exception {
        ticks(10, run.keys, 30.0F);
        int from = ticks.size();
        loseTheClaim(run.keys, 30.0F);
        ticks(run.keys.jump() ? 140 : 60, run.keys, 30.0F); // on, never still
        List<MovementTracker.Tick> after = ticks.subList(from, ticks.size());
        assertTrue(after.stream().anyMatch(t -> "anchored: running steadily".equals(t.reason())), String.valueOf(after));
        long explained = count(from, MovementTracker.Outcome.EXPLAINED);
        assertTrue(explained >= 25, explained + " of " + after.size() + ": " + after);
        assertEquals(0, count(MovementTracker.Outcome.UNEXPLAINED), String.valueOf(ticks));
        assertEquals(List.of(), evidence);
    }

    enum Run {
        FORWARD(new PlayerState.Keys(true, false, false, false, false, false, false)),
        SPRINT(new PlayerState.Keys(true, false, false, false, false, false, true)),
        DIAGONAL(new PlayerState.Keys(true, false, true, false, false, false, false)),
        SPRINT_JUMP(new PlayerState.Keys(true, false, false, false, true, false, true)),
        JUMP(new PlayerState.Keys(true, false, false, false, true, false, false));

        final PlayerState.Keys keys;

        Run(PlayerState.Keys keys) {
            this.keys = keys;
        }
    }

    @Test
    void aRunAlongAnAxisIsNotTakenUp() throws Exception {
        // facing south exactly: moveRelative's input across the run is zero, and the motion across it only halves towards
        // zero (never one double), so no motion is known exactly
        ticks(10, FORWARD, 0.0F);
        loseTheClaim(FORWARD, 0.0F);
        ticks(60, FORWARD, 0.0F);
        assertTrue(ticks.stream().noneMatch(t -> "anchored: running steadily".equals(t.reason())), String.valueOf(ticks));
        assertEquals(0, count(MovementTracker.Outcome.UNEXPLAINED), String.valueOf(ticks));
    }

    @Test
    void aSpeedCheatOnlyRunningIsNotTakenUpOrIsCaught() throws Exception {
        ticks(10, FORWARD, 30.0F);
        loseTheClaim(FORWARD, 30.0F);
        for (int i = 0; i < 60; i++) {
            tick(FORWARD, 30.0F, 0.0F, new Vec3d(0.001, 0.0, 0.0)); // a thousandth of a block a tick more than vanilla
        }
        assertTrue(ticks.stream().noneMatch(t -> "anchored: running steadily".equals(t.reason())), "no run of a cheat's fits the vanilla one: " + ticks);
    }

    @Test
    void aSpeedCheatSprintJumpingIsNotTakenUp() throws Exception {
        ticks(10, SPRINT_JUMP, 30.0F);
        loseTheClaim(SPRINT_JUMP, 30.0F);
        for (int i = 0; i < 140; i++) {
            tick(SPRINT_JUMP, 30.0F, 0.0F, new Vec3d(0.0, 0.0, 0.001));
        }
        assertTrue(ticks.stream().noneMatch(t -> "anchored: running steadily".equals(t.reason())), "no run of a cheat's fits the vanilla one: " + ticks);
    }

    @Test
    void aJumpCheatAfterTheRunAnchorIsCaught() throws Exception {
        ticks(10, SPRINT_JUMP, 30.0F);
        loseTheClaim(SPRINT_JUMP, 30.0F);
        ticks(110, SPRINT_JUMP, 30.0F); // (the loaded chunks end about 150 ticks of sprint-jumping on)
        assertTrue(ticks.stream().anyMatch(t -> "anchored: running steadily".equals(t.reason())), String.valueOf(ticks));
        tick(SPRINT_JUMP, 30.0F, 0.0F, new Vec3d(0.0, 0.02, 0.0));
        assertEquals(1, count(MovementTracker.Outcome.UNEXPLAINED), String.valueOf(ticks));
    }

    @Test
    void aCheatAfterTheRunAnchorIsCaught() throws Exception {
        ticks(10, FORWARD, 30.0F);
        loseTheClaim(FORWARD, 30.0F);
        ticks(40, FORWARD, 30.0F);
        assertTrue(ticks.stream().anyMatch(t -> "anchored: running steadily".equals(t.reason())), String.valueOf(ticks));
        tick(FORWARD, 30.0F, 0.0F, new Vec3d(0.0, 0.0, 0.01));
        assertEquals(1, count(MovementTracker.Outcome.UNEXPLAINED), String.valueOf(ticks));
    }

    // --- a tower: blocks placed under the player while jumping (MovementTracker.resolveBlockUses) ---

    private int blockSequence;

    /** The client's use of its main hand on the top of the block below {@code level} (MultiPlayerGameMode.useItemOn). */
    private ServerboundPacket.UseItemOn useOnTop(int level) {
        return new ServerboundPacket.UseItemOn(Hand.MAIN_HAND, new BlockPosition(0, level - 1, 0), BlockFace.UP, new Vec3d(0.5, level, 0.5), false, false,
                ++blockSequence);
    }

    /**
     * Jumps with the use button held on the block below until {@code levels} blocks are placed: each tick the box is clear
     * of the cell, the client places stone there before its tick (and swings); while the box is in it, the use fails. The
     * server places it too and acknowledges {@code lag} ticks later. {@code cheat}: moved up this much in the last tick.
     */
    private void tower(int levels, int lag, double cheat) throws Colliders.Unknown {
        towerWithBlock(STONE, levels, lag, cheat);
    }

    private void towerWithBlock(int blockState, int levels, int lag, double cheat) throws Colliders.Unknown {
        List<int[]> replies = new ArrayList<>(); // {tick due, y, sequence, placed}
        int start = (int) Math.round(player.y()); // standing on the column so far
        int level = start;
        int tick = 0;
        while (level < start + levels || !replies.isEmpty()) {
            for (java.util.Iterator<int[]> it = replies.iterator(); it.hasNext(); ) {
                int[] r = it.next();
                if (r[0] <= tick) {
                    out(new ClientboundPacket.BlockUpdate(new BlockPosition(0, r[1], 0), r[3] == 1 ? blockState : AIR));
                    out(new ClientboundPacket.BlockChangedAck(r[2]));
                    sync();
                    it.remove();
                }
            }
            boolean towering = level < start + levels;
            if (towering && tick % 2 == 0) { // the use repeats while held (rightClickDelay)
                keybinds.add(useOnTop(level));
                boolean clear = player.y() >= level + 1 || player.y() + 1.8 <= level; // Level.isUnobstructed: touching is clear
                if (clear) {
                    placed.put(List.of(0, level, 0), blockState); // BlockItem.place, before the player's tick
                    keybinds.add(new ServerboundPacket.Swing(Hand.MAIN_HAND));
                }
                replies.add(new int[] {tick + lag, level, blockSequence, clear ? 1 : 0});
                if (clear) {
                    level++;
                }
            }
            boolean last = !towering && replies.isEmpty();
            tick(towering && player.onGround() ? JUMP : NONE, 0.0F, 90.0F, last ? new Vec3d(0, cheat, 0) : Vec3d.ZERO);
            tick++;
        }
    }

    private void holdItem(String itemKey, int count) {
        List<Stack> items = new ArrayList<>();
        for (int i = 0; i < 46; i++) {
            items.add(Stack.EMPTY);
        }
        items.set(36, new Stack(itemKey, count, List.of(), List.of(), null, false));
        out(new ClientboundPacket.ContainerSetContent(0, 1, items, Stack.EMPTY));
        sync();
    }

    private void holdStone(int count) {
        holdItem("minecraft:stone", count);
    }

    @Test
    void placingMultiStateLogsUnderneathPlayerRemainsExplained() throws Exception {
        int logY = STATES.stateOf("minecraft:oak_log", "axis=y");
        holdItem("minecraft:oak_log", 64);
        ticks(3, NONE, 0.0F, 90.0F);
        int before = ticks.size();
        towerWithBlock(logY, 3, 2, 0.0);
        ticks(5, NONE, 0.0F, 90.0F);
        List<MovementTracker.Tick> segment = ticks.subList(before, ticks.size());
        assertTrue(segment.stream().allMatch(t -> t.outcome() == MovementTracker.Outcome.EXPLAINED), String.valueOf(segment));
        assertEquals(67.0, player.y(), 1.0E-9);
        assertEquals(List.of(), evidence);
    }

    @Test
    void placingHalfSlabOnSideRemainsExplained() throws Exception {
        int bottomSlab = STATES.stateOf("minecraft:stone_slab", "type=bottom,waterlogged=false");
        holdItem("minecraft:stone_slab", 64);
        ticks(3, NONE, -90.0F, 0.0F);
        int before = ticks.size();
        // Place stone block at (2, 64, 0), then attach a bottom slab at (1, 64, 0) on WEST face of (2, 64, 0)
        place(2, 64, 0, STONE);
        keybinds.add(new ServerboundPacket.UseItemOn(Hand.MAIN_HAND, new BlockPosition(2, 64, 0),
                BlockFace.WEST, new Vec3d(2.0, 64.25, 0.5), false, false, ++blockSequence));
        keybinds.add(new ServerboundPacket.Swing(Hand.MAIN_HAND));
        placed.put(List.of(1, 64, 0), bottomSlab);
        int seqPlaced = blockSequence;
        tick(FORWARD, -90.0F, 0.0F, Vec3d.ZERO);
        out(new ClientboundPacket.BlockUpdate(new BlockPosition(1, 64, 0), bottomSlab));
        out(new ClientboundPacket.BlockChangedAck(seqPlaced));
        sync();
        ticks(6, NONE, -90.0F, 0.0F);
        List<MovementTracker.Tick> segment = ticks.subList(before, ticks.size());
        assertTrue(segment.stream().allMatch(t -> t.outcome() == MovementTracker.Outcome.EXPLAINED), String.valueOf(segment));
        assertEquals(List.of(), evidence);
    }

    @Test
    void torchesOnTheSideAndOnTopOfABlockRemainExplained() throws Exception {
        // StandingAndWallBlockItem: the clicked face's opposite is the first looking direction, so a sturdy side takes a
        // wall torch facing that side and a top supporting its centre a standing torch, whatever the look
        int wallWest = STATES.stateOf("minecraft:wall_torch", "facing=west");
        int standing = STATES.onlyStateOf("minecraft:torch");
        holdItem("minecraft:torch", 64);
        place(2, 64, 0, STONE);
        ticks(3, NONE, -90.0F, 0.0F);
        int before = ticks.size();
        keybinds.add(new ServerboundPacket.UseItemOn(Hand.MAIN_HAND, new BlockPosition(2, 64, 0),
                BlockFace.WEST, new Vec3d(2.0, 64.25, 0.5), false, false, ++blockSequence));
        keybinds.add(new ServerboundPacket.Swing(Hand.MAIN_HAND));
        placed.put(List.of(1, 64, 0), wallWest);
        int seqPlaced = blockSequence;
        tick(FORWARD, -90.0F, 0.0F, Vec3d.ZERO);
        out(new ClientboundPacket.BlockUpdate(new BlockPosition(1, 64, 0), wallWest));
        out(new ClientboundPacket.BlockChangedAck(seqPlaced));
        sync();
        ticks(4, FORWARD, -90.0F, 0.0F);
        keybinds.add(new ServerboundPacket.UseItemOn(Hand.MAIN_HAND, new BlockPosition(2, 64, 0),
                BlockFace.UP, new Vec3d(2.5, 65.0, 0.5), false, false, ++blockSequence));
        keybinds.add(new ServerboundPacket.Swing(Hand.MAIN_HAND));
        placed.put(List.of(2, 65, 0), standing);
        seqPlaced = blockSequence;
        tick(NONE, -90.0F, 0.0F, Vec3d.ZERO);
        out(new ClientboundPacket.BlockUpdate(new BlockPosition(2, 65, 0), standing));
        out(new ClientboundPacket.BlockChangedAck(seqPlaced));
        sync();
        ticks(4, NONE, -90.0F, 0.0F);
        List<MovementTracker.Tick> segment = ticks.subList(before, ticks.size());
        assertTrue(segment.stream().allMatch(t -> t.outcome() == MovementTracker.Outcome.EXPLAINED), String.valueOf(segment));
        assertEquals(List.of(), evidence);
    }

    @Test
    void aTorchUnderABlockEndsTheClaim() throws Exception {
        // on the bottom face the first looking direction is up, which a torch skips: the look decides, so nothing is resolved
        holdItem("minecraft:torch", 64);
        place(2, 66, 0, STONE);
        ticks(3, NONE, -90.0F, 0.0F);
        int before = ticks.size();
        keybinds.add(new ServerboundPacket.UseItemOn(Hand.MAIN_HAND, new BlockPosition(2, 66, 0),
                BlockFace.DOWN, new Vec3d(2.5, 66.0, 0.5), false, false, ++blockSequence));
        keybinds.add(new ServerboundPacket.Swing(Hand.MAIN_HAND));
        tick(NONE, -90.0F, 0.0F, Vec3d.ZERO);
        assertTrue(ticks.get(before).outcome() != MovementTracker.Outcome.EXPLAINED
                && "item use on a block: the blocks or item state do not decide placement".equals(ticks.get(before).reason()),
                String.valueOf(ticks.subList(before, ticks.size())));
        assertEquals(0, count(MovementTracker.Outcome.UNEXPLAINED), String.valueOf(ticks));
    }

    @Test
    void aBlockItemWithABlockStateOfItsOwnEndsTheClaimAtItsPlacement() throws Exception {
        // BlockItem.place sets the stack's block_state properties on what it placed: a slab item may place a double slab,
        // a full block, where the model would put a bottom slab
        List<Stack> items = new ArrayList<>();
        for (int i = 0; i < 46; i++) {
            items.add(Stack.EMPTY);
        }
        items.set(36, new Stack("minecraft:stone_slab", 64, List.of("minecraft:block_state"), List.of(), null, false));
        out(new ClientboundPacket.ContainerSetContent(0, 1, items, Stack.EMPTY));
        sync();
        place(2, 64, 0, STONE);
        ticks(3, NONE, -90.0F, 0.0F);
        int before = ticks.size();
        keybinds.add(new ServerboundPacket.UseItemOn(Hand.MAIN_HAND, new BlockPosition(2, 64, 0),
                BlockFace.WEST, new Vec3d(2.0, 64.25, 0.5), false, false, ++blockSequence));
        keybinds.add(new ServerboundPacket.Swing(Hand.MAIN_HAND));
        tick(NONE, -90.0F, 0.0F, Vec3d.ZERO);
        assertTrue(ticks.get(before).outcome() != MovementTracker.Outcome.EXPLAINED
                && "item use on a block: the stack in the hand is not known".equals(ticks.get(before).reason()), String.valueOf(ticks.subList(before, ticks.size())));
        assertEquals(0, count(MovementTracker.Outcome.UNEXPLAINED), String.valueOf(ticks));
    }

    @Test
    void placingStraightStairsRemainsExplained() throws Exception {
        int oakStair = STATES.stateOf("minecraft:oak_stairs", "facing=west,half=bottom,shape=straight,waterlogged=false");
        holdItem("minecraft:oak_stairs", 64);
        ticks(3, NONE, 90.0F, 0.0F); // facing west (yaw = 90)
        int before = ticks.size();
        place(2, 64, 0, STONE);
        keybinds.add(new ServerboundPacket.UseItemOn(Hand.MAIN_HAND, new BlockPosition(2, 64, 0),
                BlockFace.WEST, new Vec3d(2.0, 64.25, 0.5), false, false, ++blockSequence));
        keybinds.add(new ServerboundPacket.Swing(Hand.MAIN_HAND));
        placed.put(List.of(1, 64, 0), oakStair);
        int seqPlaced = blockSequence;
        tick(NONE, 90.0F, 0.0F, Vec3d.ZERO);
        out(new ClientboundPacket.BlockUpdate(new BlockPosition(1, 64, 0), oakStair));
        out(new ClientboundPacket.BlockChangedAck(seqPlaced));
        sync();
        ticks(6, NONE, 90.0F, 0.0F);
        List<MovementTracker.Tick> segment = ticks.subList(before, ticks.size());
        assertTrue(segment.stream().allMatch(t -> t.outcome() == MovementTracker.Outcome.EXPLAINED), String.valueOf(segment));
        assertEquals(List.of(), evidence);
    }

    @Test
    void mergingDoubleSlabAndPlacingGlazedTerracottaRemainExplained() throws Exception {
        int bottomSlab = STATES.stateOf("minecraft:stone_slab", "type=bottom,waterlogged=false");
        int doubleSlab = STATES.stateOf("minecraft:stone_slab", "type=double,waterlogged=false");
        int glazedEast = STATES.stateOf("minecraft:white_glazed_terracotta", "facing=east");
        holdItem("minecraft:stone_slab", 64);
        place(2, 64, 0, bottomSlab);
        ticks(3, NONE, 90.0F, 0.0F);
        int before = ticks.size();
        // Click UP on bottom stone_slab at (2, 64, 0) -> merges into double slab at (2, 64, 0)
        keybinds.add(new ServerboundPacket.UseItemOn(Hand.MAIN_HAND, new BlockPosition(2, 64, 0),
                BlockFace.UP, new Vec3d(2.5, 64.5, 0.5), false, false, ++blockSequence));
        keybinds.add(new ServerboundPacket.Swing(Hand.MAIN_HAND));
        placed.put(List.of(2, 64, 0), doubleSlab);
        int mergeSeq = blockSequence;
        tick(NONE, 90.0F, 0.0F, Vec3d.ZERO);
        out(new ClientboundPacket.BlockUpdate(new BlockPosition(2, 64, 0), doubleSlab));
        out(new ClientboundPacket.BlockChangedAck(mergeSeq));
        sync();
        // Hold white_glazed_terracotta, face west (90 deg) and place on top of (2, 64, 0) -> facing=east
        holdItem("minecraft:white_glazed_terracotta", 64);
        keybinds.add(new ServerboundPacket.UseItemOn(Hand.MAIN_HAND, new BlockPosition(2, 64, 0),
                BlockFace.UP, new Vec3d(2.5, 65.0, 0.5), false, false, ++blockSequence));
        keybinds.add(new ServerboundPacket.Swing(Hand.MAIN_HAND));
        placed.put(List.of(2, 65, 0), glazedEast);
        int glazedSeq = blockSequence;
        tick(NONE, 90.0F, 0.0F, Vec3d.ZERO);
        out(new ClientboundPacket.BlockUpdate(new BlockPosition(2, 65, 0), glazedEast));
        out(new ClientboundPacket.BlockChangedAck(glazedSeq));
        sync();
        ticks(4, NONE, 90.0F, 0.0F);
        List<MovementTracker.Tick> segment = ticks.subList(before, ticks.size());
        assertTrue(segment.stream().allMatch(t -> t.outcome() == MovementTracker.Outcome.EXPLAINED), String.valueOf(segment));
        assertEquals(List.of(), evidence);
    }

    @Test
    void instantBreakingSlimeAndPlacingChainAndEndRodRemainExplained() throws Exception {
        int slime = STATES.onlyStateOf("minecraft:slime_block");
        int air = STATES.onlyStateOf("minecraft:air");
        int chainY = STATES.stateOf("minecraft:iron_chain", "axis=y,waterlogged=false");
        int endRodUp = STATES.stateOf("minecraft:end_rod", "facing=up");
        // Place slime_block directly ahead at (0, 64, 1); player starts at (0.5, 64, 0.5) facing +Z (yaw 0)
        place(0, 64, 1, slime);
        ticks(3, NONE, 0.0F, 0.0F);
        int before = ticks.size();
        // Instant-break slime_block with START_DESTROY_BLOCK and walk straight into (0, 64, 1) BEFORE BlockChangedAck
        keybinds.add(new ServerboundPacket.PlayerAction(ServerboundPacket.PlayerAction.Action.START_DESTROY_BLOCK,
                new BlockPosition(0, 64, 1), BlockFace.NORTH, ++blockSequence));
        keybinds.add(new ServerboundPacket.Swing(Hand.MAIN_HAND));
        placed.put(List.of(0, 64, 1), air);
        int breakSeq = blockSequence;
        ticks(4, FORWARD, 0.0F, 0.0F);
        out(new ClientboundPacket.BlockUpdate(new BlockPosition(0, 64, 1), air));
        out(new ClientboundPacket.BlockChangedAck(breakSeq));
        sync();
        // Place dry iron_chain and end_rod nearby and stay EXPLAINED
        holdItem("minecraft:iron_chain", 64);
        keybinds.add(new ServerboundPacket.UseItemOn(Hand.MAIN_HAND, new BlockPosition(3, 63, 1),
                BlockFace.UP, new Vec3d(3.5, 64.0, 1.5), false, false, ++blockSequence));
        keybinds.add(new ServerboundPacket.Swing(Hand.MAIN_HAND));
        placed.put(List.of(3, 64, 1), chainY);
        int chainSeq = blockSequence;
        tick(NONE, 0.0F, 0.0F, Vec3d.ZERO);
        out(new ClientboundPacket.BlockUpdate(new BlockPosition(3, 64, 1), chainY));
        out(new ClientboundPacket.BlockChangedAck(chainSeq));
        sync();
        holdItem("minecraft:end_rod", 64);
        keybinds.add(new ServerboundPacket.UseItemOn(Hand.MAIN_HAND, new BlockPosition(3, 63, 3),
                BlockFace.UP, new Vec3d(3.5, 64.0, 3.5), false, false, ++blockSequence));
        keybinds.add(new ServerboundPacket.Swing(Hand.MAIN_HAND));
        placed.put(List.of(3, 64, 3), endRodUp);
        int rodSeq = blockSequence;
        tick(NONE, 0.0F, 0.0F, Vec3d.ZERO);
        out(new ClientboundPacket.BlockUpdate(new BlockPosition(3, 64, 3), endRodUp));
        out(new ClientboundPacket.BlockChangedAck(rodSeq));
        sync();
        ticks(3, NONE, 0.0F, 0.0F);
        List<MovementTracker.Tick> segment = ticks.subList(before, ticks.size());
        assertTrue(segment.stream().allMatch(t -> t.outcome() == MovementTracker.Outcome.EXPLAINED), String.valueOf(segment));
        assertEquals(List.of(), evidence);
    }

    @Test
    void waterBucketPlacementAndPickupRemainExplained() throws Exception {
        int water = STATES.stateOf("minecraft:water", "level=0");
        // Player stands at (0.5, 64.0, 0.5) on stone below y=64; hold water_bucket in main hand and place at (0, 64, 0)
        holdItem("minecraft:water_bucket", 1);
        ticks(3, NONE, 0.0F, 90.0F);
        int before = ticks.size();
        keybinds.add(new ServerboundPacket.UseItem(Hand.MAIN_HAND, ++blockSequence, 0.0F, 90.0F));
        keybinds.add(new ServerboundPacket.Swing(Hand.MAIN_HAND));
        placed.put(List.of(0, 64, 0), water);
        int placeSeq = blockSequence;
        tick(NONE, 0.0F, 90.0F, Vec3d.ZERO);
        // Server replaces water_bucket with bucket and updates the placed water block
        List<Stack> afterPlace = new ArrayList<>();
        for (int i = 0; i < 46; i++) {
            afterPlace.add(Stack.EMPTY);
        }
        afterPlace.set(36, new Stack("minecraft:bucket", 1, List.of(), List.of(), null, false));
        out(new ClientboundPacket.ContainerSetContent(0, 2, afterPlace, Stack.EMPTY));
        out(new ClientboundPacket.BlockUpdate(new BlockPosition(0, 64, 0), water));
        out(new ClientboundPacket.BlockChangedAck(placeSeq));
        sync();
        // Scoop isolated water back with empty bucket
        keybinds.add(new ServerboundPacket.UseItem(Hand.MAIN_HAND, ++blockSequence, 0.0F, 90.0F));
        keybinds.add(new ServerboundPacket.Swing(Hand.MAIN_HAND));
        placed.put(List.of(0, 64, 0), AIR);
        int scoopSeq = blockSequence;
        tick(NONE, 0.0F, 90.0F, Vec3d.ZERO);
        out(new ClientboundPacket.BlockUpdate(new BlockPosition(0, 64, 0), AIR));
        out(new ClientboundPacket.BlockChangedAck(scoopSeq));
        sync();
        ticks(4, NONE, 0.0F, 90.0F);
        List<MovementTracker.Tick> segment = ticks.subList(before, ticks.size());
        assertTrue(segment.stream().allMatch(t -> t.outcome() == MovementTracker.Outcome.EXPLAINED), String.valueOf(segment));
        assertEquals(List.of(), evidence);
    }

    @Test
    void waterBucketInFastLavaDimensionFallsBackCleanlyWithoutFalsePositives() throws Exception {
        ClientboundPacket.Dimension nether = new ClientboundPacket.Dimension("minecraft:the_nether", 0, 256, true);
        out(new ClientboundPacket.Respawn(nether, 0, 0));
        for (int x = -2; x <= 2; x++) {
            for (int z = -2; z <= 2; z++) {
                out(new ClientboundPacket.LevelChunk(x, z, chunk(nether.sections())));
            }
        }
        teleport(0.5, 64.0, 0.5, 0.0F, 90.0F);
        in(new ServerboundPacket.PlayerLoaded());
        holdItem("minecraft:water_bucket", 1);
        ticks(3, NONE, 0.0F, 90.0F);
        keybinds.add(new ServerboundPacket.UseItem(Hand.MAIN_HAND, ++blockSequence, 0.0F, 90.0F));
        tick(NONE, 0.0F, 90.0F, Vec3d.ZERO);
        assertEquals(List.of(), evidence);
    }

    @Test
    void aTickBeforeTheClientProcessedARespawnIsNotReadInTheNewLevel() throws Exception {
        ticks(3, NONE, 0.0F, 0.0F);
        int before = ticks.size();
        // Into another dimension, then the old level's chunk forgotten: the client still stands on the old level's ground
        // for the ticks before it processes them, though the new level holds nothing there (void air, where it would fall).
        // A transaction sent before them and answered only after those ticks shows they came first.
        int first = ping();
        out(new ClientboundPacket.Respawn(new ClientboundPacket.Dimension("minecraft:the_nether", 0, 256, true), 0, 3));
        out(new ClientboundPacket.ForgetLevelChunk((int) Math.floor(player.x()) >> 4, (int) Math.floor(player.z()) >> 4));
        ticks(2, NONE, 0.0F, 0.0F);
        acknowledge(first);
        List<MovementTracker.Tick> segment = ticks.subList(before, ticks.size());
        assertTrue(segment.stream().noneMatch(t -> t.outcome() == MovementTracker.Outcome.UNEXPLAINED), String.valueOf(segment));
        assertEquals(List.of(), evidence);
    }

    @Test
    void aTowerOfBlocksPlacedWhileJumpingIsJudged() throws Exception {
        holdStone(64);
        ticks(3, NONE, 0.0F, 90.0F);
        int before = ticks.size();
        tower(5, 3, 0.0);
        ticks(5, NONE, 0.0F, 90.0F);
        List<MovementTracker.Tick> tower = ticks.subList(before, ticks.size());
        assertTrue(tower.size() > 30, String.valueOf(tower.size()));
        assertTrue(tower.stream().allMatch(t -> t.outcome() == MovementTracker.Outcome.EXPLAINED), String.valueOf(tower));
        assertEquals(69.0, player.y(), 1.0E-9, "on top of the fifth block");
        assertEquals(List.of(), evidence);
    }

    @Test
    void onlyEntitiesThatKeepBlocksOutStopAPlacementFromBeingKnown() throws Exception {
        holdStone(64);
        // a dropped item the client moves by itself, its state not known: it never keeps a block out (blocksBuilding)
        out(ClientboundPacket.AddEntity.received(60, new UUID(0, 60), "minecraft:item", 8.5, 64.0, 8.5, Vec3d.ZERO, (byte) 0, (byte) 0, (byte) 0, 0));
        sync();
        ticks(3, NONE, 0.0F, 90.0F);
        int before = ticks.size();
        tower(2, 2, 0.0);
        assertTrue(ticks.subList(before, ticks.size()).stream().allMatch(t -> t.outcome() == MovementTracker.Outcome.EXPLAINED),
                String.valueOf(ticks.subList(before, ticks.size())));
        // a villager beside the column may stand where the next block goes
        villager(61, 1.2, 66.0, 0.5);
        tower(1, 2, 0.0);
        assertTrue(ticks.stream().anyMatch(t -> t.outcome() == MovementTracker.Outcome.NO_CLAIM
                && "item use on a block: an entity may be in the way".equals(t.reason())), String.valueOf(ticks));
        assertEquals(0, count(MovementTracker.Outcome.UNEXPLAINED), String.valueOf(ticks));
    }

    @Test
    void aCheatOnTopOfItsTowerIsCaught() throws Exception {
        holdStone(64);
        ticks(3, NONE, 0.0F, 90.0F);
        tower(3, 2, 0.05);
        assertEquals(1, count(MovementTracker.Outcome.UNEXPLAINED), String.valueOf(ticks));
    }

    @Test
    void aBlockUseNotKnownExactlyEndsTheClaimAsBefore() throws Exception {
        holdStone(1); // one block: the second use may find the hand empty
        ticks(3, NONE, 0.0F, 90.0F);
        int before = ticks.size();
        tower(2, 40, 0.0);
        List<MovementTracker.Tick> tower = ticks.subList(before, ticks.size());
        assertTrue(tower.stream().anyMatch(t -> t.outcome() == MovementTracker.Outcome.NO_CLAIM
                && "item use on a block: the stack in the hand is not known".equals(t.reason())), String.valueOf(tower));
        assertEquals(0, count(MovementTracker.Outcome.UNEXPLAINED), String.valueOf(ticks));
    }

    /**
     * An empty main hand on a block that does nothing with a use passes, and the client tries the empty off hand too
     * (Minecraft.startUseItem; MultiPlayerGameMode.performUseItemOn): two uses, one tick, no block changed.
     */
    private void useEmptyHandsOn(int x, int y, int z) throws Colliders.Unknown {
        useEmptyHandsOn(x, y, z, List.of(Hand.MAIN_HAND, Hand.OFF_HAND));
    }

    private void useEmptyHandsOn(int x, int y, int z, List<Hand> hands) throws Colliders.Unknown {
        List<Stack> items = new ArrayList<>();
        for (int i = 0; i < 46; i++) {
            items.add(Stack.EMPTY);
        }
        out(new ClientboundPacket.ContainerSetContent(0, 1, items, Stack.EMPTY));
        sync();
        ticks(3, NONE, -90.0F, 0.0F);
        for (Hand hand : hands) {
            keybinds.add(new ServerboundPacket.UseItemOn(hand, new BlockPosition(x, y, z), BlockFace.WEST,
                    new Vec3d(x, y + 0.5, z + 0.5), false, false, ++blockSequence));
        }
        tick(NONE, -90.0F, 0.0F, Vec3d.ZERO);
        out(new ClientboundPacket.BlockChangedAck(blockSequence));
        sync();
        ticks(4, NONE, -90.0F, 0.0F);
    }

    @Test
    void anEmptyHandUseOnABlockThatDoesNothingWithItKeepsTheClaim() throws Exception {
        place(2, 64, 0, STONE);
        int before = ticks.size() + 3;
        useEmptyHandsOn(2, 64, 0);
        List<MovementTracker.Tick> segment = ticks.subList(before, ticks.size());
        assertTrue(segment.stream().allMatch(t -> t.outcome() == MovementTracker.Outcome.EXPLAINED), String.valueOf(segment));
        assertEquals(List.of(), evidence);
    }

    @Test
    void anEmptyHandOpeningAChestKeepsTheClaim() throws Exception {
        // ChestBlock.useWithoutItem opens the menu on the server only; on the client the main hand's use succeeds, so
        // no off hand use follows (Minecraft.startUseItem)
        place(2, 64, 0, STATES.stateOf("minecraft:chest", "facing=east,type=single,waterlogged=false"));
        int before = ticks.size() + 3;
        useEmptyHandsOn(2, 64, 0, List.of(Hand.MAIN_HAND));
        List<MovementTracker.Tick> segment = ticks.subList(before, ticks.size());
        assertTrue(segment.stream().allMatch(t -> t.outcome() == MovementTracker.Outcome.EXPLAINED), String.valueOf(segment));
        assertEquals(List.of(), evidence);
    }

    /**
     * The sword, then the shield behind it, used with the crosshair on a block (Minecraft.startUseItem): for each hand the
     * use on the block passes (neither item declares useOn, the block takes no part), then the item's own use, which the
     * sword passes too and the shield takes: it is raised.
     */
    private List<MovementTracker.Tick> raiseTheShieldAt(int x, int y, int z, String mainHand) throws Colliders.Unknown {
        hold(mainHand, "minecraft:shield");
        ticks(3, NONE, -90.0F, 0.0F);
        int before = ticks.size();
        for (Hand hand : List.of(Hand.MAIN_HAND, Hand.OFF_HAND)) {
            keybinds.add(new ServerboundPacket.UseItemOn(hand, new BlockPosition(x, y, z), BlockFace.WEST,
                    new Vec3d(x, y + 0.5, z + 0.5), false, false, ++blockSequence));
            keybinds.add(new ServerboundPacket.UseItem(hand, ++blockSequence, -90.0F, 0.0F));
        }
        use = OnFoot.ItemUse.DEFAULT;
        tick(NONE, -90.0F, 0.0F, Vec3d.ZERO);
        out(new ClientboundPacket.BlockChangedAck(blockSequence));
        livingFlags(3);
        ticks(10, NONE, -90.0F, 0.0F);
        keybinds.add(RELEASE);
        use = null;
        tick(NONE, -90.0F, 0.0F, Vec3d.ZERO);
        livingFlags(0);
        ticks(5, NONE, -90.0F, 0.0F);
        return ticks.subList(before, ticks.size());
    }

    @Test
    void raisingTheShieldWithTheCrosshairOnABlockKeepsTheClaim() throws Exception {
        place(2, 64, 0, STONE);
        List<MovementTracker.Tick> segment = raiseTheShieldAt(2, 64, 0, "minecraft:diamond_sword");
        assertTrue(segment.stream().allMatch(t -> t.outcome() == MovementTracker.Outcome.EXPLAINED), String.valueOf(segment));
        assertEquals(List.of(), evidence);
    }

    @Test
    void aBucketsUseAfterItsPassOnABlockEndsTheClaim() throws Exception {
        // BucketItem declares no useOn: the use on the block passes, then BucketItem.use places water where its own ray
        // hits, which only physics could locate
        hold("minecraft:water_bucket", null);
        place(2, 64, 0, STONE);
        ticks(3, NONE, -90.0F, 0.0F);
        int before = ticks.size();
        keybinds.add(new ServerboundPacket.UseItemOn(Hand.MAIN_HAND, new BlockPosition(2, 64, 0), BlockFace.WEST, new Vec3d(2, 64.5, 0.5),
                false, false, ++blockSequence));
        keybinds.add(new ServerboundPacket.UseItem(Hand.MAIN_HAND, ++blockSequence, -90.0F, 0.0F));
        tick(NONE, -90.0F, 0.0F, Vec3d.ZERO);
        ticks(3, NONE, -90.0F, 0.0F);
        List<MovementTracker.Tick> segment = ticks.subList(before, ticks.size());
        assertTrue(segment.get(0).outcome() == MovementTracker.Outcome.NO_CLAIM, String.valueOf(segment));
        assertEquals(0, count(MovementTracker.Outcome.UNEXPLAINED), String.valueOf(ticks));
    }

    @Test
    void anItemThatActsOnTheBlockStillEndsTheClaimBeforeTheShield() throws Exception {
        place(2, 64, 0, STONE);
        // FlintAndSteelItem declares useOn, which sets fire beside the block on the client too: not resolved
        List<MovementTracker.Tick> segment = raiseTheShieldAt(2, 64, 0, "minecraft:flint_and_steel");
        assertTrue(segment.get(0).outcome() == MovementTracker.Outcome.NO_CLAIM && segment.get(0).reason().startsWith("item use on a block: "),
                String.valueOf(segment));
        assertEquals(0, count(MovementTracker.Outcome.UNEXPLAINED), String.valueOf(ticks));
    }

    /**
     * A hoe on dirt, then a shovel on grass, beside the player: each use on the block succeeds on the client (HoeItem.useOn,
     * ShovelItem.useOn) and changes nothing there, so the off hand is not tried; the server tills or flattens the block and
     * sends it with the use's acknowledgement.
     */
    @Test
    void aHoeOrAShovelUsedOnTheGroundBesideThePlayerKeepsTheClaim() throws Exception {
        String[][] uses = {{"minecraft:wooden_hoe", "minecraft:dirt", "minecraft:farmland"},
            {"minecraft:iron_shovel", "minecraft:grass_block", "minecraft:dirt_path"}};
        for (String[] use : uses) {
            hold(use[0], null);
            place(2, 64, 0, STATES.firstStateOf(use[1]));
            ticks(3, NONE, -90.0F, 0.0F);
            int before = ticks.size();
            keybinds.add(new ServerboundPacket.UseItemOn(Hand.MAIN_HAND, new BlockPosition(2, 64, 0), BlockFace.UP,
                    new Vec3d(2.5, 65.0, 0.5), false, false, ++blockSequence));
            tick(NONE, -90.0F, 0.0F, Vec3d.ZERO);
            out(new ClientboundPacket.BlockUpdate(new BlockPosition(2, 64, 0), STATES.firstStateOf(use[2])));
            out(new ClientboundPacket.BlockChangedAck(blockSequence));
            sync();
            ticks(5, NONE, -90.0F, 0.0F);
            List<MovementTracker.Tick> segment = ticks.subList(before, ticks.size());
            assertTrue(segment.stream().allMatch(t -> t.outcome() == MovementTracker.Outcome.EXPLAINED), use[0] + " " + segment);
        }
        assertEquals(List.of(), evidence);
    }

    @Test
    void anAxeUsedOnTheGroundStillEndsTheClaim() throws Exception {
        // AxeItem.useOn strips, scrapes or unwaxes on the client too (no claim on what it found): not resolved
        hold("minecraft:wooden_axe", null);
        place(2, 64, 0, STATES.firstStateOf("minecraft:grass_block"));
        ticks(3, NONE, -90.0F, 0.0F);
        int before = ticks.size();
        keybinds.add(new ServerboundPacket.UseItemOn(Hand.MAIN_HAND, new BlockPosition(2, 64, 0), BlockFace.UP,
                new Vec3d(2.5, 65.0, 0.5), false, false, ++blockSequence));
        tick(NONE, -90.0F, 0.0F, Vec3d.ZERO);
        ticks(3, NONE, -90.0F, 0.0F);
        assertTrue(ticks.get(before).outcome() != MovementTracker.Outcome.EXPLAINED
                && ticks.get(before).reason().startsWith("item use on a block: "), String.valueOf(ticks.subList(before, ticks.size())));
        assertEquals(0, count(MovementTracker.Outcome.UNEXPLAINED), String.valueOf(ticks));
    }

    @Test
    void anEmptyHandUseOnABlockThatMayActEndsTheClaimAsBefore() throws Exception {
        place(2, 64, 0, STATES.stateOf("minecraft:stone_button", "face=floor,facing=north,powered=false"));
        useEmptyHandsOn(2, 64, 0); // a button presses itself on the client: not resolved
        assertTrue(ticks.stream().anyMatch(t -> t.outcome() != MovementTracker.Outcome.EXPLAINED
                && "item use on a block: the stack in the hand is not known".equals(t.reason())), String.valueOf(ticks));
        assertEquals(0, count(MovementTracker.Outcome.UNEXPLAINED), String.valueOf(ticks));
    }

    @Test
    void aCooldownTheServerSentEndsTheClaimAtABlockUse() throws Exception {
        holdStone(64);
        out(new ClientboundPacket.Unmodeled("minecraft:cooldown")); // not decoded: any item may be on cooldown
        ticks(3, NONE, 0.0F, 90.0F);
        tower(1, 2, 0.0);
        assertTrue(ticks.stream().anyMatch(t -> t.outcome() == MovementTracker.Outcome.NO_CLAIM
                && "item use on a block: an item may be on cooldown".equals(t.reason())), String.valueOf(ticks));
        assertEquals(0, count(MovementTracker.Outcome.UNEXPLAINED), String.valueOf(ticks));
    }

    @Test
    void aVanillaClientsTicksAreExplained() throws Exception {
        walkAround();
        assertEquals(List.of(), evidence);
        assertEquals(0, count(MovementTracker.Outcome.UNEXPLAINED), String.valueOf(ticks));
        assertEquals(0, count(MovementTracker.Outcome.NO_CLAIM), String.valueOf(ticks));
        assertEquals(125, count(MovementTracker.Outcome.EXPLAINED));
    }

    @Test
    void aBoatSteeredByAVanillaClientIsExplainedFromItsMount() throws Exception {
        ticks(5, NONE, 30.0F);
        boatOnGround(6.5, 6.5);
        mount(6.5, 6.5);
        PlayerState.Keys left = new PlayerState.Keys(true, false, true, false, false, false, false);
        for (int i = 0; i < 40; i++) {
            rideTick(i < 3 ? NONE : i < 25 ? FORWARD : left, Vec3d.ZERO);
        }
        List<MovementTracker.Tick> rides = rideTicks();
        assertEquals(40, rides.size(), String.valueOf(rides));
        assertTrue(rides.stream().allMatch(t -> t.outcome() == MovementTracker.Outcome.EXPLAINED), String.valueOf(rides));
        assertTrue(boat.x() > 6.6 || boat.z() > 6.6 || boat.x() < 6.4 || boat.z() < 6.4, "it moved: " + boat);
        assertEquals(List.of(), evidence);
    }

    @Test
    void aHorseMountedAgainIsNotJudgedFromItsFirstMount() throws Exception {
        ticks(5, NONE, 30.0F);
        horseOnGround(6.5, 6.5);
        mountHorse(6.5, 6.5);
        for (int i = 0; i < 40; i++) {
            horseRideTick(i < 30 ? FORWARD : NONE, Vec3d.ZERO, -1); // the keys let go before the dismount: they move nothing at the next mount
        }
        assertTrue(Math.abs(horse.x() - 6.5) + Math.abs(horse.z() - 6.5) > 0.5, "it moved: " + horse);
        int first = horseTicks().size();
        // off it and on again where the player left it: the replica followed none of that ride, so no state at this mount
        out(new ClientboundPacket.SetPassengers(HORSE, new int[] {}));
        out(new ClientboundPacket.SetPassengers(HORSE, new int[] {SELF}));
        sync();
        for (int i = 0; i < 10; i++) {
            horseRideTick(FORWARD, Vec3d.ZERO, -1);
        }
        List<MovementTracker.Tick> again = horseTicks().subList(first, horseTicks().size());
        assertEquals(10, again.size(), String.valueOf(again));
        assertTrue(again.stream().allMatch(t -> t.outcome() == MovementTracker.Outcome.NO_CLAIM), String.valueOf(again));
        assertEquals(List.of(), evidence);
    }

    @Test
    void aBoatMountedAgainIsNotJudgedFromItsFirstMount() throws Exception {
        ticks(5, NONE, 30.0F);
        boatOnGround(6.5, 6.5);
        mount(6.5, 6.5);
        for (int i = 0; i < 30; i++) {
            rideTick(FORWARD, Vec3d.ZERO);
        }
        assertTrue(Math.abs(boat.x() - 6.5) + Math.abs(boat.z() - 6.5) > 0.5, "it moved: " + boat);
        int first = rideTicks().size();
        // off it and on again where the player left it: the replica followed none of that ride, so no state at this mount
        out(new ClientboundPacket.SetPassengers(BOAT, new int[] {}));
        out(new ClientboundPacket.SetPassengers(BOAT, new int[] {SELF}));
        sync();
        for (int i = 0; i < 10; i++) {
            rideTick(FORWARD, Vec3d.ZERO);
        }
        List<MovementTracker.Tick> again = rideTicks().subList(first, rideTicks().size());
        assertEquals(10, again.size(), String.valueOf(again));
        assertTrue(again.stream().allMatch(t -> t.outcome() == MovementTracker.Outcome.NO_CLAIM), String.valueOf(again));
        assertEquals(List.of(), evidence);
    }

    @Test
    void aBoatMountedWhileItInterpolatesIsExplained() throws Exception {
        ticks(5, NONE, 30.0F);
        boatOnGround(6.5, 6.5);
        // the server moves it a little: the client's boat eases toward there over 3 ticks (AbstractBoat's InterpolationHandler)
        out(new ClientboundPacket.EntityPositionSync(BOAT, new Vec3d(6.5, 64.0, 6.6), Vec3d.ZERO, 0.0F, 0.0F, true));
        sync();
        mount(6.5, 6.5);
        boat = new BoatState(boat.x(), boat.y(), boat.z(), boat.deltaMovement(), boat.yRot(), boat.xRot(), boat.deltaRotation(), boat.status(),
                boat.lastYd(), boat.fallDistance(), boat.onGround(), boat.horizontalCollision(), boat.verticalCollision(), boat.verticalCollisionBelow(),
                boat.support(), boat.onGroundNoBlocks(), boat.stuckSpeedMultiplier(),
                new BoatState.Interpolation(3, new Vec3d(6.5, 64.0, 6.6), 0.0F, 0.0F, new Vec3d(6.5, 64.0, 6.5), 0.0F, 0.0F));
        for (int i = 0; i < 10; i++) {
            rideTick(FORWARD, Vec3d.ZERO);
        }
        List<MovementTracker.Tick> rides = rideTicks();
        assertEquals(10, rides.size(), String.valueOf(rides));
        assertTrue(rides.stream().allMatch(t -> t.outcome() == MovementTracker.Outcome.EXPLAINED), String.valueOf(rides));
        assertEquals(List.of(), evidence);
    }

    @Test
    void aBoatMovedHalfABlockUpIsAFinding() throws Exception {
        ticks(5, NONE, 30.0F);
        boatOnGround(6.5, 6.5);
        mount(6.5, 6.5);
        for (int i = 0; i < 10; i++) {
            rideTick(FORWARD, Vec3d.ZERO);
        }
        rideTick(FORWARD, new Vec3d(0.0, 0.5, 0.0));
        assertEquals(1, evidence.size(), String.valueOf(rideTicks()));
        Evidence e = evidence.get(0);
        assertEquals(EvidenceClass.MODIFICATION_PROOF, e.evidenceClass());
        assertTrue(e.summary().startsWith("steered a boat as no vanilla client could"), e.summary());
        assertTrue(e.details().get("offset").startsWith("0.000000,0.500000,0.000000"), e.details().toString());
    }

    @Test
    void noBoatClaimWhereThePlayerMayHavePushedItBeforeTheMount() throws Exception {
        ticks(5, NONE, 30.0F);
        boatOnGround(1.4, 0.5); // its box (0.7125 to 2.0875 across) within 0.2 of the player's (0.2 to 0.8)
        mount(1.4, 0.5);
        for (int i = 0; i < 5; i++) {
            rideTick(FORWARD, new Vec3d(0.0, i == 4 ? 0.5 : 0.0, 0.0));
        }
        List<MovementTracker.Tick> rides = rideTicks();
        assertTrue(rides.stream().allMatch(t -> t.outcome() == MovementTracker.Outcome.NO_CLAIM && t.reason().contains("pushed")), String.valueOf(rides));
        assertEquals(List.of(), evidence);
    }

    /** The player in a minecart ({@code getControllingPassenger} null: the server moves it); a passenger's ticks, {@code move} adding a MoveVehicle. */
    private void minecartRide(boolean move) throws Colliders.Unknown {
        vehicleRide("minecraft:minecart", false, move);
    }

    /** The player put on a {@code type} (saddled or not) and ridden ten ticks, sending a vehicle move in the last seven when {@code move}. */
    private void vehicleRide(String type, boolean saddled, boolean move) throws Colliders.Unknown {
        ticks(5, NONE, 30.0F);
        out(ClientboundPacket.AddEntity.received(43, new UUID(7, 7), type, 6.5, 64.0, 6.5, Vec3d.ZERO, (byte) 0, (byte) 0, (byte) 0, 0));
        if (saddled) {
            out(new ClientboundPacket.SetEquipment(43, List.of(new ClientboundPacket.SetEquipment.Slot("saddle",
                    new Stack("minecraft:saddle", 1, List.of(), List.of(), null, false)))));
        }
        sync();
        ticks(2, NONE, 30.0F);
        out(new ClientboundPacket.SetPassengers(43, new int[] {SELF}));
        sync();
        for (int i = 0; i < 10; i++) {
            in(new ServerboundPacket.MovePlayer(Double.NaN, Double.NaN, Double.NaN, 30.0F, 0.0F, false, true, false, false));
            if (move && i >= 3) {
                in(new ServerboundPacket.MoveVehicle(new Vec3d(6.5 + 0.2 * i, 64.0, 6.5), 30.0F, 0.0F, true)); // minecart speed
            }
            in(new ServerboundPacket.ClientTickEnd());
            now += SECOND / 20;
        }
    }

    @Test
    void aVehicleMoveForAHorseWithNoSaddleIsAFindingAndForASaddledOneNot() throws Exception {
        vehicleRide("minecraft:horse", false, true);
        assertEquals(1, evidence.size(), String.valueOf(ticks));
        assertTrue(evidence.getFirst().summary().startsWith(MovementTracker.VEHICLE_UNCONTROLLED + " (MoveVehicle on a minecraft:horse with no saddle)"),
                evidence.getFirst().summary());
        evidence.clear();
        out(new ClientboundPacket.SetPassengers(43, new int[] {}));
        out(new ClientboundPacket.RemoveEntities(new int[] {43}));
        sync();
        now += 2 * SECOND;
        vehicleRide("minecraft:llama", true, true);
        assertEquals(List.of(), evidence, "a saddled llama may be its rider's to control");
    }

    @Test
    void aMinecartsPassengerSendsNoVehicleMove() throws Exception {
        minecartRide(false);
        assertEquals(List.of(), evidence);
        assertEquals(0, count(MovementTracker.Outcome.UNEXPLAINED));
    }

    @Test
    void aVehicleMoveForAMinecartIsAFinding() throws Exception {
        minecartRide(true);
        assertEquals(1, evidence.size(), String.valueOf(ticks));
        assertTrue(evidence.getFirst().summary().startsWith(MovementTracker.VEHICLE_UNCONTROLLED + " (MoveVehicle on a minecraft:minecart)"),
                evidence.getFirst().summary());
    }

    @Test
    void aPigSteeredByAVanillaClientIsExplainedFromItsMount() throws Exception {
        ticks(5, NONE, 30.0F);
        pigOnGround(6.5, 6.5, "minecraft:carrot_on_a_stick");
        mountPig(6.5, 6.5);
        for (int i = 0; i < 40; i++) {
            if (i == 10) {
                boostPig(200);
            }
            pigRideTick(Vec3d.ZERO);
        }
        List<MovementTracker.Tick> rides = horseTicks();
        assertEquals(40, rides.size(), String.valueOf(rides));
        assertTrue(rides.stream().allMatch(t -> t.outcome() == MovementTracker.Outcome.EXPLAINED), String.valueOf(rides));
        assertTrue(Math.abs(horse.x() - 6.5) + Math.abs(horse.z() - 6.5) > 1.0, "it moved: " + horse);
        assertTrue(pigSteering.boosting() && pigSteering.boostTime() == 30, String.valueOf(pigSteering));
        assertEquals(List.of(), evidence);
    }

    @Test
    void aPigFasterThanItsBoostIsAFinding() throws Exception {
        ticks(5, NONE, 30.0F);
        pigOnGround(6.5, 6.5, "minecraft:carrot_on_a_stick");
        mountPig(6.5, 6.5);
        for (int i = 0; i < 20; i++) {
            pigRideTick(i == 12 ? new Vec3d(-0.05, 0.0, 0.09) : Vec3d.ZERO); // pig speed: a little further ahead than it goes
        }
        assertEquals(1, evidence.size(), String.valueOf(horseTicks()));
        assertTrue(evidence.getFirst().summary().startsWith("rode a pig as no vanilla client could"), evidence.getFirst().summary());
    }

    /**
     * A pig killed under its rider, as recorded: through its death (20 ticks) the rider sends its rotation alone, no
     * {@code MoveVehicle} (not its to control any more), the first {@code withoutRotation} of them not even that; the
     * server's sync to where it stands may come on the way ({@code sync}). Then Paper's dismount, keeping the passenger's
     * motion, and the pig's removal. The first tick on foot comes back; null: none came on foot.
     */
    private List<MovementTracker.Tick> pigKilledUnderThePlayer(boolean sync, int withoutRotation) throws Colliders.Unknown {
        ticks(5, NONE, 30.0F);
        pigOnGround(6.5, 6.5, "minecraft:carrot_on_a_stick");
        mountPig(6.5, 6.5);
        for (int i = 0; i < 10; i++) {
            pigRideTick(Vec3d.ZERO);
        }
        for (int i = 0; i < 20; i++) {
            if (sync && i == 8) {
                out(new ClientboundPacket.EntityPositionSync(PIG, new Vec3d(horse.x(), horse.y(), horse.z()), Vec3d.ZERO, horse.yRot(), 0.0F, true));
                sync();
            }
            if (i >= withoutRotation) {
                in(new ServerboundPacket.MovePlayer(Double.NaN, Double.NaN, Double.NaN, 30.0F, 0.0F, false, true, false, false));
            }
            in(new ServerboundPacket.ClientTickEnd());
            now += SECOND / 20;
        }
        double x = horse.x();
        double y = horse.y() + 0.26875;
        double z = horse.z();
        out(new ClientboundPacket.SetPassengers(PIG, new int[] {}));
        int id = ++teleportId;
        out(new ClientboundPacket.PlayerPosition(id, new Vec3d(x, y, z), Vec3d.ZERO, 0.0F, 0.0F, Set.of(RelativeFlag.Y_ROT, RelativeFlag.X_ROT,
                RelativeFlag.DELTA_X, RelativeFlag.DELTA_Y, RelativeFlag.DELTA_Z, RelativeFlag.ROTATE_DELTA)));
        out(new ClientboundPacket.RemoveEntities(new int[] {PIG}));
        sync();
        // the passenger's own tick (Entity.rideTick, LivingEntity.travelInAir): no keys, gravity, then 0.98F
        player = new PlayerState(x, y, z, new Vec3d(0.0, (0.0 - 0.08) * 0.98F, 0.0), 30.0F, 0.0F, false, false, false, false, false, 0.0,
                false, false, false, PlayerState.Pose.STANDING, NONE, 0, 0, 0, null, false, Vec3d.ZERO,
                false, false, false, false, null, 0);
        in(new ServerboundPacket.AcceptTeleportation(id));
        in(new ServerboundPacket.MovePlayer(x, y, z, 30.0F, 0.0F, true, true, false, false));
        int dismountIdx = ticks.size();
        ticks(5, NONE, 30.0F);
        return ticks.subList(dismountIdx, ticks.size());
    }

    @Test
    void aDismountFromAPigKilledUnderThePlayerReanchorsAtOnce() throws Exception {
        List<MovementTracker.Tick> post = pigKilledUnderThePlayer(false, 0);
        assertEquals("anchored: dismounted", post.getFirst().reason(), String.valueOf(post));
        assertTrue(post.subList(1, post.size()).stream().allMatch(t -> t.outcome() == MovementTracker.Outcome.EXPLAINED), String.valueOf(post));
        assertEquals(List.of(), evidence);
        tick(NONE, 30.0F, 0.0F, new Vec3d(0.0, 0.25, 0.0));
        assertTrue(count(MovementTracker.Outcome.UNEXPLAINED) >= 1, String.valueOf(ticks));
    }

    @Test
    void aSyncOfAPigKilledUnderThePlayerToWhereItStandsKeepsItsDismountAnchored() throws Exception {
        List<MovementTracker.Tick> post = pigKilledUnderThePlayer(true, 0);
        assertEquals("anchored: dismounted", post.getFirst().reason(), String.valueOf(post));
        assertTrue(post.subList(1, post.size()).stream().allMatch(t -> t.outcome() == MovementTracker.Outcome.EXPLAINED), String.valueOf(post));
        assertEquals(List.of(), evidence);
    }

    /** A first tick without the rider's rotation (LocalPlayer.tick sent nothing) may have moved the pig: not anchored on its seat. */
    @Test
    void aDismountFromAPigWhoseRiderSentNothingInATickIsNotAnchoredOnItsSeat() throws Exception {
        List<MovementTracker.Tick> post = pigKilledUnderThePlayer(false, 1);
        assertTrue(post.stream().noneMatch(t -> "anchored: dismounted".equals(t.reason())), String.valueOf(post));
        assertEquals(List.of(), evidence);
    }

    @Test
    void aStriderSteeredFromStoneOntoLavaByAVanillaClientIsExplained() throws Exception {
        lavaPool();
        ticks(5, NONE, 30.0F);
        striderOnGround(6.5, 6.5, "minecraft:warped_fungus_on_a_stick", false);
        mountStrider(6.5, 6.5);
        boolean suffocated = false;
        boolean onLava = false;
        for (int i = 0; i < 70; i++) {
            striderRideTick(WARM);
            suffocated |= horse.suffocating();
            onLava |= horse.y() == 63.5 && horse.onGround() && !horse.suffocating();
        }
        List<MovementTracker.Tick> rides = horseTicks();
        assertEquals(70, rides.size(), String.valueOf(rides));
        assertTrue(rides.stream().allMatch(t -> t.outcome() == MovementTracker.Outcome.EXPLAINED), String.valueOf(rides));
        assertTrue(suffocated && onLava, "it went from the stone, suffocating, onto the lava: " + horse);
        assertEquals(List.of(), evidence);
    }

    @Test
    void aStriderAsFastOnStoneAsOnLavaIsAFinding() throws Exception {
        ticks(5, NONE, 30.0F);
        striderOnGround(6.5, 6.5, "minecraft:warped_fungus_on_a_stick", false);
        mountStrider(6.5, 6.5);
        for (int i = 0; i < 10; i++) {
            striderRideTick(i < 4 ? WARM : java.util.Set.of("minecraft:lava", "minecraft:stone")); // strider speed: never slowed out of the warm
        }
        assertEquals(1, evidence.size(), String.valueOf(horseTicks()));
        assertTrue(evidence.getFirst().summary().startsWith("rode a strider as no vanilla client could"), evidence.getFirst().summary());
    }

    @Test
    void noStriderClaimWithoutAWarpedFungusOnAStick() throws Exception {
        ticks(5, NONE, 30.0F);
        striderOnGround(6.5, 6.5, "minecraft:carrot_on_a_stick", false);
        mountStrider(6.5, 6.5);
        for (int i = 0; i < 5; i++) {
            striderRideTick(WARM);
        }
        assertTrue(horseTicks().stream().allMatch(t -> "riding: the rider holds no warped fungus on a stick".equals(t.reason())),
                String.valueOf(horseTicks()));
        assertEquals(List.of(), evidence);
    }

    @Test
    void noClaimForANoAiStrider() throws Exception {
        ticks(5, NONE, 30.0F);
        striderOnGround(6.5, 6.5, "minecraft:warped_fungus_on_a_stick", true);
        mountStrider(6.5, 6.5);
        for (int i = 0; i < 5; i++) {
            striderRideTick(java.util.Set.of("minecraft:stone"));
        }
        assertTrue(horseTicks().stream().allMatch(t -> "riding: a NoAI strider (its suffocation is the server's)".equals(t.reason())),
                String.valueOf(horseTicks()));
        assertEquals(List.of(), evidence);
    }

    @Test
    void aHappyGhastSteeredByAVanillaClientIsExplainedFromItsMount() throws Exception {
        ticks(5, NONE, 30.0F);
        ghastInTheAir(6.5, 6.5, true, false);
        mountGhast(6.5, 6.5);
        for (int i = 0; i < 45; i++) {
            ghastRideTick(i < 15 ? FORWARD : i < 30 ? JUMP : i < 40 ? FORWARD : NONE, i < 10 ? 0.0F : -20.0F, Vec3d.ZERO);
        }
        List<MovementTracker.Tick> rides = horseTicks();
        assertEquals(45, rides.size(), String.valueOf(rides));
        assertTrue(rides.stream().allMatch(t -> t.outcome() == MovementTracker.Outcome.EXPLAINED), String.valueOf(rides));
        assertTrue(horse.y() > 70.5 && horse.z() > 7.0, "it flew ahead and up: " + horse);
        assertEquals(List.of(), evidence);
    }

    @Test
    void aHappyGhastFasterThanItFliesIsAFinding() throws Exception {
        ticks(5, NONE, 30.0F);
        ghastInTheAir(6.5, 6.5, true, false);
        mountGhast(6.5, 6.5);
        for (int i = 0; i < 20; i++) {
            ghastRideTick(FORWARD, 0.0F, i == 12 ? new Vec3d(-0.03, 0.0, 0.05) : Vec3d.ZERO); // ghast speed
        }
        assertEquals(1, evidence.size(), String.valueOf(horseTicks()));
        assertTrue(evidence.getFirst().summary().startsWith("rode a happy ghast as no vanilla client could"), evidence.getFirst().summary());
    }

    @Test
    void aVehicleMoveOnAHappyGhastWithNoHarnessIsAFinding() throws Exception {
        ticks(5, NONE, 30.0F);
        ghastInTheAir(6.5, 6.5, false, false);
        mountGhast(6.5, 6.5);
        for (int i = 0; i < 5; i++) {
            ghastRideTick(FORWARD, 0.0F, Vec3d.ZERO);
        }
        assertEquals(1, evidence.size(), String.valueOf(horseTicks()));
        assertTrue(evidence.getFirst().summary().startsWith(MovementTracker.VEHICLE_UNCONTROLLED + " (MoveVehicle on a minecraft:happy_ghast with no harness)"),
                evidence.getFirst().summary());
    }

    @Test
    void aNautilusRiddenByAVanillaClientIsExplainedDashesAndAll() throws Exception {
        ticks(5, NONE, 30.0F);
        nautilusOnGround(6.5, 6.5);
        mountNautilus(6.5, 6.5);
        for (int i = 0; i < 100; i++) {
            // ahead; a dash; the jump key held and let go while it cools down (no jump); a dash once it has
            PlayerState.Keys keys = i < 8 ? FORWARD : i < 13 ? JUMP : i < 20 ? FORWARD : i < 24 ? JUMP : i < 60 ? NONE : i < 66 ? JUMP : NONE;
            nautilusRideTick(keys, i < 30 ? 0.0F : -20.0F, Vec3d.ZERO, false);
        }
        List<MovementTracker.Tick> rides = horseTicks();
        assertEquals(100, rides.size(), String.valueOf(rides));
        assertTrue(rides.stream().allMatch(t -> t.outcome() == MovementTracker.Outcome.EXPLAINED), String.valueOf(rides));
        assertTrue(horse.dashCooldown() > 0 && horse.dashCooldown() < 40, "it dashed again: " + horse);
        assertTrue(horse.x() < 6.0 && horse.z() > 8.0, "ahead and dashing where its rider looks: " + horse);
        assertEquals(List.of(), evidence);
    }

    @Test
    void theJumpKeyHeldAsItsDashCoolsDownGivesAWeakDash() throws Exception {
        ticks(5, NONE, 30.0F);
        nautilusOnGround(6.5, 6.5);
        mountNautilus(6.5, 6.5);
        for (int i = 0; i < 60; i++) {
            // a dash (released at tick 5); the key held from tick 30, let go a tick after the dash has cooled down (tick 45):
            // the count is still under 0, so is the power sent (-80), and a weak dash follows
            nautilusRideTick(i < 5 || i >= 30 && i < 46 ? JUMP : NONE, 0.0F, Vec3d.ZERO, false);
            if (i == 46) {
                assertEquals(-80, nautilusJump);
            }
        }
        List<MovementTracker.Tick> rides = horseTicks();
        assertTrue(rides.stream().allMatch(t -> t.outcome() == MovementTracker.Outcome.EXPLAINED), String.valueOf(rides));
        assertEquals(27, horse.dashCooldown(), "the weak dash at tick 47: " + horse);
        assertEquals(List.of(), evidence);
    }

    @Test
    void theDashingFlagsDataCoolsItsDashAgain() throws Exception {
        ticks(5, NONE, 30.0F);
        nautilusOnGround(6.5, 6.5);
        mountNautilus(6.5, 6.5);
        for (int i = 0; i < 60; i++) {
            if (i == 47) { // the server's DASH reaches a client whose dash has cooled down: 40 ticks again
                out(new ClientboundPacket.SetEntityData(NAUTILUS, List.of(new ClientboundPacket.SetEntityData.DataEntry(19,
                        ClientboundPacket.SetEntityData.Kind.BOOLEAN, 0)), 0));
                sync();
                horse = Horse.onDashSynced(horse);
            }
            nautilusRideTick(i < 5 || i >= 50 && i < 53 ? JUMP : NONE, 0.0F, Vec3d.ZERO, false); // no jump sent at tick 53
        }
        assertTrue(horseTicks().stream().allMatch(t -> t.outcome() == MovementTracker.Outcome.EXPLAINED), String.valueOf(horseTicks()));
        assertEquals(27, horse.dashCooldown());
        assertEquals(List.of(), evidence);
    }

    @Test
    void aDashOfAnotherPowerThanItsJumpKeyHeldIsAFinding() throws Exception {
        ticks(5, NONE, 30.0F);
        nautilusOnGround(6.5, 6.5);
        mountNautilus(6.5, 6.5);
        for (int i = 0; i < 50; i++) {
            // after its first dash the count is known: the key held through its cooldown gives -80, not a full dash
            nautilusRideTick(i < 5 || i >= 30 && i < 46 ? JUMP : NONE, 0.0F, Vec3d.ZERO, false, i == 46 ? 90 : null);
        }
        assertEquals(1, evidence.size(), String.valueOf(horseTicks()));
        assertTrue(evidence.getFirst().summary().startsWith("rode a nautilus as no vanilla client could"), evidence.getFirst().summary());
    }

    @Test
    void noDashAtAReleaseOnceItsDashHasCooledDownIsAFinding() throws Exception {
        ticks(5, NONE, 30.0F);
        nautilusOnGround(6.5, 6.5);
        mountNautilus(6.5, 6.5);
        for (int i = 0; i < 52; i++) {
            nautilusRideTick(i < 5 || i >= 47 && i < 50 ? JUMP : NONE, 0.0F, Vec3d.ZERO, false, i == 50 ? Integer.MIN_VALUE : null);
        }
        assertEquals(1, evidence.size(), String.valueOf(horseTicks()));
        assertTrue(evidence.getFirst().summary().startsWith("rode a nautilus as no vanilla client could"), evidence.getFirst().summary());
    }

    @Test
    void noClaimForANautilusNotTame() throws Exception {
        ticks(5, NONE, 30.0F);
        nautilusOnGround(6.5, 6.5);
        out(new ClientboundPacket.SetEntityData(NAUTILUS, List.of(new ClientboundPacket.SetEntityData.DataEntry(17,
                ClientboundPacket.SetEntityData.Kind.BYTE, 0)), 0)); // its saddle no use (isSaddled: canUseSlot)
        sync();
        mountNautilus(6.5, 6.5);
        for (int i = 0; i < 5; i++) {
            nautilusRideTick(FORWARD, 0.0F, Vec3d.ZERO, false);
        }
        assertTrue(horseTicks().stream().allMatch(t -> "riding: a nautilus not saddled and tame, a baby or scaled".equals(t.reason())),
                String.valueOf(horseTicks()));
    }

    @Test
    void aNautilusDashWhileItCoolsDownIsAFinding() throws Exception {
        ticks(5, NONE, 30.0F);
        nautilusOnGround(6.5, 6.5);
        mountNautilus(6.5, 6.5);
        for (int i = 0; i < 12; i++) {
            nautilusRideTick(i < 5 ? JUMP : NONE, 0.0F, Vec3d.ZERO, i == 9); // a dash, then a jump sent four ticks into its cooldown
        }
        assertEquals(1, evidence.size(), String.valueOf(horseTicks()));
        assertTrue(evidence.getFirst().summary().startsWith("rode a nautilus as no vanilla client could"), evidence.getFirst().summary());
    }

    @Test
    void aNautilusFasterThanItWalksIsAFinding() throws Exception {
        ticks(5, NONE, 30.0F);
        nautilusOnGround(6.5, 6.5);
        mountNautilus(6.5, 6.5);
        for (int i = 0; i < 20; i++) {
            nautilusRideTick(FORWARD, 0.0F, i == 12 ? new Vec3d(-0.02, 0.0, 0.03) : Vec3d.ZERO, false); // nautilus speed
        }
        assertEquals(1, evidence.size(), String.valueOf(horseTicks()));
        assertTrue(evidence.getFirst().summary().startsWith("rode a nautilus as no vanilla client could"), evidence.getFirst().summary());
    }

    @Test
    void aCamelRiddenByAVanillaClientIsExplainedSprintsAndDashes() throws Exception {
        ticks(5, NONE, 30.0F);
        camelOnGround(6.5, 6.5, 1000L, 0L);
        mountCamel(6.5, 6.5);
        for (int i = 0; i < 100; i++) {
            // ahead, then sprinting (from tick 10); a dash released at tick 25 (no sprint while it cools down), the sprint
            // let go and taken again, and a second dash once it has cooled down
            PlayerState.Keys keys = i >= 20 && i < 25 || i >= 85 && i < 89 ? JUMP : FORWARD;
            if (i == 30) { // its flags as the server sets them: a camel is tamed whatever they say (Camel.isTamed)
                out(new ClientboundPacket.SetEntityData(CAMEL, List.of(new ClientboundPacket.SetEntityData.DataEntry(17,
                        ClientboundPacket.SetEntityData.Kind.BYTE, 0)), 0));
                sync();
            }
            camelRideTick(keys, i == 10 || i == 60 ? Boolean.TRUE : i == 50 ? Boolean.FALSE : null, Vec3d.ZERO, null);
        }
        List<MovementTracker.Tick> rides = horseTicks();
        assertEquals(100, rides.size(), String.valueOf(rides));
        assertTrue(rides.stream().allMatch(t -> t.outcome() == MovementTracker.Outcome.EXPLAINED), String.valueOf(rides));
        assertTrue(horse.dashCooldown() > 40 && horse.dashCooldown() < 55, "it dashed again: " + horse);
        assertTrue(horse.x() < 0.0 && horse.z() > 15.0, "ahead and dashing: " + horse);
        assertEquals(List.of(), evidence);
    }

    @Test
    void aCamelFasterThanItsSprintIsAFinding() throws Exception {
        ticks(5, NONE, 30.0F);
        camelOnGround(6.5, 6.5, 1000L, 0L);
        mountCamel(6.5, 6.5);
        for (int i = 0; i < 20; i++) {
            camelRideTick(FORWARD, i == 2 ? Boolean.TRUE : null, i == 12 ? new Vec3d(-0.02, 0.0, 0.03) : Vec3d.ZERO, null); // camel speed
        }
        assertEquals(1, evidence.size(), String.valueOf(horseTicks()));
        assertTrue(evidence.getFirst().summary().startsWith("rode a camel as no vanilla client could"), evidence.getFirst().summary());
    }

    @Test
    void aJumpReleasedAsTheCamelFallsDoesNotDash() throws Exception {
        for (int x = 4; x <= 8; x++) {
            for (int z = 4; z <= 7; z++) {
                place(x, 64, z, STONE);
                place(x, 65, z, STONE);
            }
        }
        ticks(5, NONE, 30.0F);
        camelOnGround(6.5, 66.0, 6.5, 1000L, 0L);
        mountCamel(6.5, 66.0, 6.5);
        PlayerState.Keys forwardJump = new PlayerState.Keys(true, false, false, false, true, false, false);
        boolean fell = false;
        for (int i = 0; i < 60; i++) {
            // the jump key held while it walks off the platform, let go as it falls: Camel.onPlayerJump ignores a jump off
            // the ground, which its rider sends all the same (its dash has cooled down)
            fell |= horse.y() < 65.5; // off the platform, falling
            camelRideTick(fell ? FORWARD : forwardJump, null, Vec3d.ZERO, null);
        }
        assertTrue(fell && horse.y() == 64.0, "it fell off: " + horse);
        assertEquals(0, horse.dashCooldown(), "no dash");
        assertTrue(horseTicks().stream().allMatch(t -> t.outcome() == MovementTracker.Outcome.EXPLAINED), String.valueOf(horseTicks()));
        assertEquals(List.of(), evidence);
    }

    @Test
    void aCamelsDashingDataCoolsItsDashAgain() throws Exception {
        ticks(5, NONE, 30.0F);
        camelOnGround(6.5, 6.5, 1000L, 0L);
        mountCamel(6.5, 6.5);
        for (int i = 0; i < 70; i++) {
            if (i == 5) { // the server's DASH reaches a client whose dash has cooled down: 55 ticks again
                out(new ClientboundPacket.SetEntityData(CAMEL, List.of(new ClientboundPacket.SetEntityData.DataEntry(18,
                        ClientboundPacket.SetEntityData.Kind.BOOLEAN, 1)), 0));
                sync();
                horse = Horse.onCamelDashSynced(horse, true);
            }
            // a release at tick 12 sends nothing, one at tick 66 dashes
            camelRideTick(i >= 8 && i < 12 || i >= 62 && i < 66 ? JUMP : NONE, null, Vec3d.ZERO, null);
        }
        assertTrue(horseTicks().stream().allMatch(t -> t.outcome() == MovementTracker.Outcome.EXPLAINED), String.valueOf(horseTicks()));
        assertTrue(horse.dashCooldown() > 45, "it dashed at last: " + horse);
        assertEquals(List.of(), evidence);
    }

    @Test
    void aCamelDashWhileItCoolsDownIsAFinding() throws Exception {
        ticks(5, NONE, 30.0F);
        camelOnGround(6.5, 6.5, 1000L, 0L);
        mountCamel(6.5, 6.5);
        for (int i = 0; i < 30; i++) {
            // a dash released at tick 5, then a jump sent at tick 20, while it still cools down
            camelRideTick(i < 5 ? JUMP : NONE, null, Vec3d.ZERO, null, i == 20);
        }
        assertEquals(1, evidence.size(), String.valueOf(horseTicks()));
        assertTrue(evidence.getFirst().summary().startsWith("rode a camel as no vanilla client could"), evidence.getFirst().summary());
    }

    @Test
    void theServersSprintFlagReachesTheCamelsNextTick() throws Exception {
        ticks(5, NONE, 30.0F);
        camelOnGround(6.5, 6.5, 1000L, 0L);
        mountCamel(6.5, 6.5);
        for (int i = 0; i < 20; i++) {
            if (i == 9) {
                // the server's flags from before the rider stopped sprinting: the client sprints again before its next tick
                out(new ClientboundPacket.SetEntityData(SELF, List.of(new ClientboundPacket.SetEntityData.DataEntry(0,
                        ClientboundPacket.SetEntityData.Kind.BYTE, 1 << 3)), 0));
                sync();
                camelRiderSprinting = true;
            }
            camelRideTick(FORWARD, i == 3 ? Boolean.TRUE : i == 7 ? Boolean.FALSE : null, Vec3d.ZERO, null);
        }
        assertTrue(horseTicks().stream().allMatch(t -> t.outcome() == MovementTracker.Outcome.EXPLAINED), String.valueOf(horseTicks()));
        assertEquals(List.of(), evidence);
    }

    @Test
    void noClaimForACamelThatMayStillBeStandingUpOrSits() throws Exception {
        ticks(5, NONE, 30.0F);
        camelOnGround(6.5, 6.5, null, 0L); // the client's game time not known: 0, the pose's change may be under 52 ticks ago
        mountCamel(6.5, 6.5);
        for (int i = 0; i < 3; i++) {
            camelRideTick(FORWARD, null, Vec3d.ZERO, null);
        }
        assertTrue(horseTicks().stream().allMatch(t -> "riding: a camel that may still be standing up".equals(t.reason())), String.valueOf(horseTicks()));
        out(new ClientboundPacket.SetPassengers(CAMEL, new int[] {}));
        out(new ClientboundPacket.RemoveEntities(new int[] {CAMEL}));
        sync();
        ticks.clear();
        camelOnGround(6.5, 6.5, 1000L, -900L); // sat down at 900
        mountCamel(6.5, 6.5);
        for (int i = 0; i < 3; i++) {
            camelRideTick(FORWARD, null, Vec3d.ZERO, null);
        }
        assertTrue(horseTicks().stream().allMatch(t -> "riding: a camel sitting".equals(t.reason())), String.valueOf(horseTicks()));
        out(new ClientboundPacket.SetPassengers(CAMEL, new int[] {}));
        out(new ClientboundPacket.RemoveEntities(new int[] {CAMEL}));
        sync();
        ticks.clear();
        camelOnGround(6.5, 6.5, 1000L, 0L);
        out(new ClientboundPacket.SetEntityData(CAMEL, List.of(new ClientboundPacket.SetEntityData.DataEntry(18,
                ClientboundPacket.SetEntityData.Kind.BOOLEAN, 1)), 0)); // another rider's dash: its client cooldown not known
        sync();
        mountCamel(6.5, 6.5);
        for (int i = 0; i < 3; i++) {
            camelRideTick(FORWARD, null, Vec3d.ZERO, null);
        }
        assertTrue(horseTicks().stream().allMatch(t -> "riding: a camel whose dash the client may be cooling down (its dash data seen)".equals(t.reason())),
                String.valueOf(horseTicks()));
        assertEquals(List.of(), evidence);
    }

    @Test
    void aNautilusWhoseDashMayBeCoolingDownIsJudgedOnceItHasDashed() throws Exception {
        ticks(5, NONE, 30.0F);
        nautilusOnGround(6.5, 6.5);
        out(new ClientboundPacket.SetEntityData(NAUTILUS, List.of(new ClientboundPacket.SetEntityData.DataEntry(19,
                ClientboundPacket.SetEntityData.Kind.BOOLEAN, 1)), 0)); // another rider's dash: its client cooldown 40 then
        sync();
        mountNautilus(6.5, 6.5);
        horse = Horse.withDashCooldown(horse, 25); // the synthetic client's, what is left of it
        for (int i = 0; i < 80; i++) {
            // a release while it cools down sends nothing; once it has cooled down a release dashes; then a jump sent while
            // that dash cools down is a finding
            nautilusRideTick(i < 4 || i >= 35 && i < 40 ? JUMP : NONE, 0.0F, Vec3d.ZERO, i == 60);
        }
        assertEquals(1, evidence.size(), String.valueOf(horseTicks()));
        assertTrue(evidence.getFirst().summary().startsWith("rode a nautilus as no vanilla client could"), evidence.getFirst().summary());
        assertTrue(horseTicks().subList(0, 60).stream().allMatch(t -> t.outcome() == MovementTracker.Outcome.EXPLAINED), String.valueOf(horseTicks()));
    }

    @Test
    void noClaimForAHappyGhastStayingStill() throws Exception {
        ticks(5, NONE, 30.0F);
        ghastInTheAir(6.5, 6.5, true, true);
        mountGhast(6.5, 6.5);
        for (int i = 0; i < 5; i++) {
            ghastRideTick(FORWARD, 0.0F, Vec3d.ZERO);
        }
        assertTrue(horseTicks().stream().allMatch(t -> "riding: a happy ghast staying still (its rider does not steer it)".equals(t.reason())),
                String.valueOf(horseTicks()));
        assertEquals(List.of(), evidence);
    }

    @Test
    void noPigClaimWithoutACarrotOnAStick() throws Exception {
        ticks(5, NONE, 30.0F);
        pigOnGround(6.5, 6.5, null);
        mountPig(6.5, 6.5);
        for (int i = 0; i < 10; i++) {
            pigRideTick(Vec3d.ZERO);
        }
        List<MovementTracker.Tick> rides = horseTicks();
        assertEquals(10, rides.size(), String.valueOf(rides));
        assertTrue(rides.stream().allMatch(t -> "riding: the rider holds no carrot on a stick".equals(t.reason())), String.valueOf(rides));
        assertEquals(List.of(), evidence);
    }

    @Test
    void aHorseRiddenByAVanillaClientIsExplainedFromItsMount() throws Exception {
        ticks(5, NONE, 30.0F);
        horseOnGround(6.5, 6.5);
        mountHorse(6.5, 6.5);
        PlayerState.Keys left = new PlayerState.Keys(true, false, true, false, false, false, false);
        PlayerState.Keys forwardJump = new PlayerState.Keys(true, false, false, false, true, false, false);
        for (int i = 0; i < 50; i++) {
            horseRideTick(i < 3 ? NONE : i < 20 ? FORWARD : i < 25 ? forwardJump : i < 40 ? FORWARD : left, Vec3d.ZERO, -1);
        }
        List<MovementTracker.Tick> rides = horseTicks();
        assertEquals(50, rides.size(), String.valueOf(rides));
        assertTrue(rides.stream().allMatch(t -> t.outcome() == MovementTracker.Outcome.EXPLAINED), String.valueOf(rides));
        assertTrue(horse.x() > 7.5 || horse.z() > 7.5 || horse.x() < 5.5 || horse.z() < 5.5, "it moved: " + horse);
        assertEquals(List.of(), evidence);
    }

    @Test
    void aHorseMountedWhileItInterpolatesIsExplained() throws Exception {
        ticks(5, NONE, 30.0F);
        horseOnGround(6.5, 6.5);
        // the server moves it a little: the client's horse eases toward there over 3 ticks (LivingEntity's InterpolationHandler)
        out(new ClientboundPacket.EntityPositionSync(HORSE, new Vec3d(6.5, 64.0, 6.6), Vec3d.ZERO, 0.0F, 0.0F, true));
        sync();
        mountHorse(6.5, 6.5);
        horse = new HorseState(horse.x(), horse.y(), horse.z(), horse.deltaMovement(), horse.yRot(), horse.xRot(), horse.onGround(),
                horse.horizontalCollision(), horse.verticalCollision(), horse.verticalCollisionBelow(), horse.fallDistance(), horse.support(),
                horse.onGroundNoBlocks(), horse.stuckSpeedMultiplier(), horse.inPowderSnow(), horse.noJumpDelay(), horse.jumpPendingScale(),
                horse.allowStandSliding(), horse.standing(), horse.standCounter(),
                new BoatState.Interpolation(3, new Vec3d(6.5, 64.0, 6.6), 0.0F, 0.0F, new Vec3d(6.5, 64.0, 6.5), 0.0F, 0.0F), horse.lavaHeight(),
                horse.suffocating());
        for (int i = 0; i < 10; i++) {
            horseRideTick(FORWARD, Vec3d.ZERO, -1);
        }
        List<MovementTracker.Tick> rides = horseTicks();
        assertEquals(10, rides.size(), String.valueOf(rides));
        assertTrue(rides.stream().allMatch(t -> t.outcome() == MovementTracker.Outcome.EXPLAINED), String.valueOf(rides));
        assertEquals(List.of(), evidence);
    }

    @Test
    void aHorseMovedHalfABlockUpIsAFinding() throws Exception {
        ticks(5, NONE, 30.0F);
        horseOnGround(6.5, 6.5);
        mountHorse(6.5, 6.5);
        for (int i = 0; i < 10; i++) {
            horseRideTick(FORWARD, Vec3d.ZERO, -1);
        }
        horseRideTick(FORWARD, new Vec3d(0.0, 0.5, 0.0), -1);
        assertEquals(1, evidence.size(), String.valueOf(horseTicks()));
        Evidence e = evidence.get(0);
        assertEquals(EvidenceClass.MODIFICATION_PROOF, e.evidenceClass());
        assertTrue(e.summary().startsWith("rode a horse as no vanilla client could"), e.summary());
        assertTrue(e.details().get("offset").startsWith("0.000000,0.500000,0.000000"), e.details().toString());
    }

    @Test
    void aRidingJumpOfMorePowerThanItsKeyHeldIsAFinding() throws Exception {
        ticks(5, NONE, 30.0F);
        horseOnGround(6.5, 6.5);
        mountHorse(6.5, 6.5);
        PlayerState.Keys jump = new PlayerState.Keys(false, false, false, false, true, false, false);
        horseRideTick(NONE, Vec3d.ZERO, -1);
        for (int i = 0; i < 4; i++) {
            horseRideTick(jump, Vec3d.ZERO, -1); // pressed, then held three ticks: 30
        }
        horseRideTick(NONE, Vec3d.ZERO, 100); // a full jump instead
        assertEquals(1, evidence.size(), String.valueOf(horseTicks()));
        assertTrue(evidence.get(0).details().get("reason").contains("another power than its jump key held (100, not 30)"),
                evidence.get(0).details().toString());
    }

    @Test
    void noHorseClaimWhereThePlayerMayHavePushedItBeforeTheMount() throws Exception {
        ticks(5, NONE, 30.0F);
        horseOnGround(1.0, 0.5); // its box (0.30 to 1.70 across) meets the player's (0.2 to 0.8)
        mountHorse(1.0, 0.5);
        for (int i = 0; i < 5; i++) {
            horseRideTick(FORWARD, new Vec3d(0.0, i == 4 ? 0.5 : 0.0, 0.0), -1);
        }
        List<MovementTracker.Tick> rides = horseTicks();
        assertEquals(5, rides.size());
        assertTrue(rides.stream().allMatch(t -> t.outcome() == MovementTracker.Outcome.NO_CLAIM && t.reason().contains("pushed")), String.valueOf(rides));
        assertEquals(List.of(), evidence);
    }

    @Test
    void aHorseMountedInStillWaterIsFollowedAndAMoveUpIsAFinding() throws Exception {
        ticks(5, NONE, 30.0F);
        standInWater(); // sources two deep, x and z -6 to 6: their current is nothing, so they push nothing
        horseOnGround(3.0, 0.5);
        mountHorse(3.0, 0.5);
        for (int i = 0; i < 20; i++) {
            horseRideTick(i < 10 ? NONE : FORWARD, Vec3d.ZERO, -1);
        }
        List<MovementTracker.Tick> rides = horseTicks();
        assertEquals(20, rides.size(), String.valueOf(rides));
        assertTrue(rides.stream().allMatch(t -> t.outcome() == MovementTracker.Outcome.EXPLAINED), String.valueOf(rides));
        assertEquals(List.of(), evidence);
        horseRideTick(FORWARD, new Vec3d(0.0, 0.5, 0.0), -1);
        assertEquals(1, evidence.size(), String.valueOf(horseTicks()));
        assertTrue(evidence.get(0).summary().startsWith("rode a horse as no vanilla client could"), evidence.get(0).summary());
    }

    @Test
    void noHorseClaimWhereFlowingWaterMayHavePushedItBeforeTheMount() throws Exception {
        ticks(5, NONE, 30.0F);
        standInWater();
        place(4, 64, 0, STATES.stateOf("minecraft:water", "level=1")); // next to the horse: lower than its neighbours, it flows
        horseOnGround(3.0, 0.5);
        mountHorse(3.0, 0.5);
        for (int i = 0; i < 5; i++) {
            horseRideTick(NONE, new Vec3d(0.0, i == 4 ? 0.5 : 0.0, 0.0), -1);
        }
        List<MovementTracker.Tick> rides = horseTicks();
        assertEquals(5, rides.size());
        assertTrue(rides.stream().allMatch(t -> t.outcome() == MovementTracker.Outcome.NO_CLAIM && t.reason().contains("water or lava")),
                String.valueOf(rides));
        assertEquals(List.of(), evidence);
    }

    /**
     * The server's {@code MoveVehicle} to {@code to}: the client snaps the horse there when it is farther than 1.0E-5
     * ({@code handleMoveVehicle}) and answers with {@code fromEntity} before the pong of the ping after it (unless
     * {@code answer} is null: the answer it sends instead, or none).
     */
    private void serverMovesHorse(Vec3d to, float yRot, ServerboundPacket.MoveVehicle answer, boolean vanilla) throws Colliders.Unknown {
        out(new ClientboundPacket.MoveVehicle(to, yRot, 0.0F));
        if (Math.sqrt(Math.pow(horse.x() - to.x(), 2) + Math.pow(horse.y() - to.y(), 2) + Math.pow(horse.z() - to.z(), 2)) > 1.0E-5F) {
            horse = new HorseState(to.x(), to.y(), to.z(), horse.deltaMovement(), yRot % 360.0F, 0.0F, horse.onGround(), horse.horizontalCollision(),
                    horse.verticalCollision(), horse.verticalCollisionBelow(), horse.fallDistance(), horse.support(), horse.onGroundNoBlocks(),
                    horse.stuckSpeedMultiplier(), horse.inPowderSnow(), horse.noJumpDelay(), horse.jumpPendingScale(), horse.allowStandSliding(),
                    horse.standing(), horse.standCounter(), null, horse.lavaHeight(), horse.suffocating(), horse.dashCooldown(), horse.dashing());
        }
        int id = ping();
        if (vanilla) {
            in(new ServerboundPacket.MoveVehicle(new Vec3d(horse.x(), horse.y(), horse.z()), horse.yRot(), horse.xRot(), horse.onGround()));
        } else if (answer != null) {
            in(answer);
        }
        acknowledge(id);
    }

    @Test
    void aServerVehicleMoveWhereTheHorseIsIsAnsweredAndTheRideFollowed() throws Exception {
        ticks(5, NONE, 30.0F);
        horseOnGround(6.5, 6.5);
        mountHorse(6.5, 6.5);
        for (int i = 0; i < 10; i++) {
            horseRideTick(FORWARD, Vec3d.ZERO, -1);
        }
        serverMovesHorse(new Vec3d(horse.x(), horse.y(), horse.z()), horse.yRot(), null, true);
        for (int i = 0; i < 10; i++) {
            horseRideTick(FORWARD, Vec3d.ZERO, -1);
        }
        List<MovementTracker.Tick> rides = horseTicks();
        assertEquals(20, rides.size(), String.valueOf(rides));
        assertTrue(rides.stream().allMatch(t -> t.outcome() == MovementTracker.Outcome.EXPLAINED), String.valueOf(rides));
        assertEquals(List.of(), evidence);
        horseRideTick(FORWARD, new Vec3d(0.0, 0.5, 0.0), -1);
        assertEquals(1, evidence.size(), String.valueOf(horseTicks()));
        assertTrue(evidence.get(0).summary().startsWith("rode a horse as no vanilla client could"), evidence.get(0).summary());
    }

    @Test
    void aServerVehicleMoveThatSnapsTheHorseBackIsFollowed() throws Exception {
        ticks(5, NONE, 30.0F);
        horseOnGround(6.5, 6.5);
        mountHorse(6.5, 6.5);
        for (int i = 0; i < 10; i++) {
            horseRideTick(FORWARD, Vec3d.ZERO, -1);
        }
        Vec3d back = new Vec3d(6.5, 64.0, 6.5); // where it was mounted, its yaw turned a full turn and more (the client keeps it % 360)
        assertTrue(horse.x() != back.x() || horse.z() != back.z(), "it moved: " + horse);
        serverMovesHorse(back, 390.0F, null, true);
        assertEquals(30.0F, horse.yRot());
        for (int i = 0; i < 10; i++) {
            horseRideTick(FORWARD, Vec3d.ZERO, -1);
        }
        List<MovementTracker.Tick> rides = horseTicks();
        assertEquals(20, rides.size(), String.valueOf(rides));
        assertTrue(rides.stream().allMatch(t -> t.outcome() == MovementTracker.Outcome.EXPLAINED), String.valueOf(rides));
        assertEquals(List.of(), evidence);
        horseRideTick(FORWARD, new Vec3d(0.0, 0.5, 0.0), -1);
        assertEquals(1, evidence.size(), String.valueOf(horseTicks()));
    }

    @Test
    void aServerVehicleMoveAnsweredWithAnotherPlaceEndsTheClaim() throws Exception {
        ticks(5, NONE, 30.0F);
        horseOnGround(6.5, 6.5);
        mountHorse(6.5, 6.5);
        for (int i = 0; i < 10; i++) {
            horseRideTick(FORWARD, Vec3d.ZERO, -1);
        }
        Vec3d at = new Vec3d(horse.x(), horse.y(), horse.z());
        serverMovesHorse(at, horse.yRot(), new ServerboundPacket.MoveVehicle(at.add(new Vec3d(0.5, 0.0, 0.0)), horse.yRot(), horse.xRot(),
                horse.onGround()), false); // where the client did not put it
        horseRideTick(FORWARD, Vec3d.ZERO, -1);
        assertEquals("riding: an answer to the server's vehicle move not the horse as it is", horseTicks().getLast().reason());
        assertEquals(List.of(), evidence);
    }

    @Test
    void aServerVehicleMoveNotAnsweredBeforeTheTickEndsTheClaim() throws Exception {
        ticks(5, NONE, 30.0F);
        horseOnGround(6.5, 6.5);
        mountHorse(6.5, 6.5);
        for (int i = 0; i < 10; i++) {
            horseRideTick(FORWARD, Vec3d.ZERO, -1);
        }
        serverMovesHorse(new Vec3d(horse.x(), horse.y(), horse.z()), horse.yRot(), null, false); // no answer
        horseRideTick(FORWARD, Vec3d.ZERO, -1);
        assertEquals("riding: no answer to the server's vehicle move before the tick's own moves", horseTicks().getLast().reason());
        assertEquals(List.of(), evidence);
    }

    private static HorseState withMotion(HorseState h, Vec3d motion) {
        return new HorseState(h.x(), h.y(), h.z(), motion, h.yRot(), h.xRot(), h.onGround(), h.horizontalCollision(), h.verticalCollision(),
                h.verticalCollisionBelow(), h.fallDistance(), h.support(), h.onGroundNoBlocks(), h.stuckSpeedMultiplier(), h.inPowderSnow(),
                h.noJumpDelay(), h.jumpPendingScale(), h.allowStandSliding(), h.standing(), h.standCounter(), h.interpolation(), h.lavaHeight(),
                h.suffocating(), h.dashCooldown(), h.dashing());
    }

    /**
     * The server sets the horse's motion where the client may or may not process it before its next tick (the ping after
     * it answered only after that tick): {@code early}, the client did; else it did before the tick after.
     */
    private void horseMotionAcrossATick(Vec3d motion, boolean early) throws Colliders.Unknown {
        out(new ClientboundPacket.SetEntityMotion(HORSE, motion, motion));
        int id = ping();
        if (early) {
            horse = withMotion(horse, motion);
        }
        horseRideTick(FORWARD, Vec3d.ZERO, -1);
        if (!early) {
            horse = withMotion(horse, motion);
        }
        acknowledge(id);
    }

    @Test
    void aHorseMotionTheClientSetAfterTheTickItMayHaveSetItBeforeIsFollowed() throws Exception {
        motionAcrossATickIsFollowed(false);
    }

    @Test
    void aHorseMotionTheClientSetBeforeTheTickItMayHaveSetItAfterIsFollowed() throws Exception {
        motionAcrossATickIsFollowed(true);
    }

    private void motionAcrossATickIsFollowed(boolean early) throws Exception {
        ticks(5, NONE, 30.0F);
        horseOnGround(6.5, 6.5);
        mountHorse(6.5, 6.5);
        for (int i = 0; i < 5; i++) {
            horseRideTick(FORWARD, Vec3d.ZERO, -1);
        }
        horseMotionAcrossATick(new Vec3d(0.0, 0.0, 0.6), early);
        for (int i = 0; i < 10; i++) {
            horseRideTick(FORWARD, Vec3d.ZERO, -1);
        }
        List<MovementTracker.Tick> rides = horseTicks();
        assertEquals(16, rides.size(), String.valueOf(rides));
        assertTrue(rides.stream().allMatch(t -> t.outcome() == MovementTracker.Outcome.EXPLAINED), String.valueOf(rides));
        assertEquals(List.of(), evidence);
        horseRideTick(FORWARD, new Vec3d(0.0, 0.5, 0.0), -1);
        assertEquals(1, evidence.size(), String.valueOf(horseTicks()));
    }

    @Test
    void aHorseAttributeTheClientMayOrMayNotHaveSetBeforeATickEndsTheClaim() throws Exception {
        ticks(5, NONE, 30.0F);
        horseOnGround(6.5, 6.5);
        mountHorse(6.5, 6.5);
        for (int i = 0; i < 5; i++) {
            horseRideTick(FORWARD, Vec3d.ZERO, -1);
        }
        out(new ClientboundPacket.UpdateAttributes(HORSE, List.of(new ClientboundPacket.UpdateAttributes.Attribute("minecraft:movement_speed", 0.3F,
                List.of())))); // the same speed: it sets a field of the ride, not one of each state
        int id = ping();
        horseRideTick(FORWARD, Vec3d.ZERO, -1);
        acknowledge(id);
        horseRideTick(FORWARD, Vec3d.ZERO, -1);
        assertEquals("riding: packets the client may or may not have processed", horseTicks().getLast().reason());
        assertEquals(List.of(), evidence);
    }

    /** The server sets the player's own air (DATA_AIR_SUPPLY_ID) where the client may process it before its next tick or after. */
    private int ownAirAcrossATick() {
        out(new ClientboundPacket.SetEntityData(SELF, List.of(new ClientboundPacket.SetEntityData.DataEntry(1,
                ClientboundPacket.SetEntityData.Kind.INT, 299)), 0));
        return ping();
    }

    @Test
    void theRidersOwnDataTheClientMayOrMayNotHaveSetBeforeATickKeepsTheRidesClaimed() throws Exception {
        ticks(5, NONE, 30.0F);
        boatOnGround(6.5, 6.5);
        mount(6.5, 6.5);
        for (int i = 0; i < 5; i++) {
            rideTick(FORWARD, Vec3d.ZERO);
        }
        int id = ownAirAcrossATick();
        rideTick(FORWARD, Vec3d.ZERO);
        acknowledge(id);
        for (int i = 0; i < 5; i++) {
            rideTick(FORWARD, Vec3d.ZERO);
        }
        List<MovementTracker.Tick> rides = rideTicks();
        assertEquals(11, rides.size(), String.valueOf(rides));
        assertTrue(rides.stream().allMatch(t -> t.outcome() == MovementTracker.Outcome.EXPLAINED), String.valueOf(rides));
        rideTick(FORWARD, new Vec3d(0.0, 0.5, 0.0));
        assertEquals(1, evidence.size(), String.valueOf(rideTicks()));
    }

    @Test
    void theRidersOwnDataTheClientMayOrMayNotHaveSetBeforeATickKeepsTheHorseClaimed() throws Exception {
        ticks(5, NONE, 30.0F);
        horseOnGround(6.5, 6.5);
        mountHorse(6.5, 6.5);
        for (int i = 0; i < 5; i++) {
            horseRideTick(FORWARD, Vec3d.ZERO, -1);
        }
        int id = ownAirAcrossATick();
        horseRideTick(FORWARD, Vec3d.ZERO, -1);
        acknowledge(id);
        for (int i = 0; i < 5; i++) {
            horseRideTick(FORWARD, Vec3d.ZERO, -1);
        }
        List<MovementTracker.Tick> rides = horseTicks();
        assertEquals(11, rides.size(), String.valueOf(rides));
        assertTrue(rides.stream().allMatch(t -> t.outcome() == MovementTracker.Outcome.EXPLAINED), String.valueOf(rides));
        horseRideTick(FORWARD, new Vec3d(0.0, 0.5, 0.0), -1);
        assertEquals(1, evidence.size(), String.valueOf(horseTicks()));
    }

    @Test
    void theRidersSprintFlagTheClientMayOrMayNotHaveSetBeforeATickEndsACamelsClaim() throws Exception {
        ticks(5, NONE, 30.0F);
        camelOnGround(6.5, 6.5, 1000L, 0L);
        mountCamel(6.5, 6.5);
        for (int i = 0; i < 5; i++) {
            camelRideTick(FORWARD, false, Vec3d.ZERO, null);
        }
        out(new ClientboundPacket.SetEntityData(SELF, List.of(new ClientboundPacket.SetEntityData.DataEntry(0,
                ClientboundPacket.SetEntityData.Kind.BYTE, 0)), 0)); // its shared flags: a camel's speed reads the sprint
        int id = ping();
        camelRideTick(FORWARD, false, Vec3d.ZERO, null);
        acknowledge(id);
        camelRideTick(FORWARD, false, Vec3d.ZERO, null);
        assertEquals("riding: packets the client may or may not have processed", horseTicks().getLast().reason());
        assertEquals(List.of(), evidence);
    }

    @Test
    void aHorseDataEntryOfTheRideTheClientMayOrMayNotHaveSetBeforeATickEndsTheClaim() throws Exception {
        ticks(5, NONE, 30.0F);
        horseOnGround(6.5, 6.5);
        mountHorse(6.5, 6.5);
        for (int i = 0; i < 5; i++) {
            horseRideTick(FORWARD, Vec3d.ZERO, -1);
        }
        out(new ClientboundPacket.SetEntityData(HORSE, List.of(new ClientboundPacket.SetEntityData.DataEntry(5,
                ClientboundPacket.SetEntityData.Kind.BOOLEAN, 0)), 0)); // DATA_NO_GRAVITY (as it was): a field of the ride
        int id = ping();
        horseRideTick(FORWARD, Vec3d.ZERO, -1);
        acknowledge(id);
        horseRideTick(FORWARD, Vec3d.ZERO, -1);
        assertEquals("riding: packets the client may or may not have processed", horseTicks().getLast().reason());
        assertEquals(List.of(), evidence);
    }

    @Test
    void aVehicleMoveWhileRidingNothingIsAFinding() throws Exception {
        ticks(10, FORWARD, 30.0F);
        // on foot it would only end the claim: here it covers a step half a block too far
        keybinds.add(new ServerboundPacket.MoveVehicle(new Vec3d(0.5, 64.0, 0.5), 0.0F, 0.0F, true));
        tick(FORWARD, 30.0F, 0.0F, new Vec3d(0.0, 0.0, 0.5));
        assertEquals(1, evidence.size(), String.valueOf(ticks));
        Evidence e = evidence.get(0);
        assertEquals(EvidenceClass.MODIFICATION_PROOF, e.evidenceClass());
        assertTrue(e.summary().startsWith(MovementTracker.VEHICLE_ON_FOOT), e.summary());
        now += 2 * SECOND;
        keybinds.add(new ServerboundPacket.PaddleBoat(true, false));
        tick(FORWARD, 30.0F, 0.0F, Vec3d.ZERO);
        assertEquals(2, evidence.size(), String.valueOf(ticks));
        assertTrue(evidence.get(1).summary().contains("(PaddleBoat)"), evidence.get(1).summary());
        now += 2 * SECOND;
        keybinds.add(new ServerboundPacket.PlayerCommand(SELF, ServerboundPacket.PlayerCommand.Action.START_RIDING_JUMP, 90));
        tick(FORWARD, 30.0F, 0.0F, Vec3d.ZERO);
        assertEquals(3, evidence.size(), String.valueOf(ticks));
        assertTrue(evidence.get(2).summary().contains("(PlayerCommand START_RIDING_JUMP)"), evidence.get(2).summary());
        now += 2 * SECOND;
        keybinds.add(new ServerboundPacket.PlayerCommand(SELF, ServerboundPacket.PlayerCommand.Action.OPEN_INVENTORY, 0));
        tick(FORWARD, 30.0F, 0.0F, Vec3d.ZERO);
        assertEquals(4, evidence.size(), String.valueOf(ticks));
        assertTrue(evidence.get(3).summary().contains("(PlayerCommand OPEN_INVENTORY)"), evidence.get(3).summary());
    }

    @Test
    void aVehicleMoveRightAfterADismountIsNoFinding() throws Exception {
        ticks(5, NONE, 30.0F);
        boatOnGround(6.5, 6.5);
        mount(6.5, 6.5);
        for (int i = 0; i < 5; i++) {
            rideTick(FORWARD, Vec3d.ZERO);
        }
        out(new ClientboundPacket.SetPassengers(BOAT, new int[0]));
        sync();
        // sent before the client took the player off (an answer to the server's vehicle move, say): it still rode
        keybinds.add(new ServerboundPacket.MoveVehicle(new Vec3d(boat.x(), boat.y(), boat.z()), boat.yRot(), boat.xRot(), boat.onGround()));
        tick(NONE, 30.0F, 0.0F, Vec3d.ZERO);
        assertEquals(List.of(), evidence);
        now += 2 * SECOND;
        keybinds.add(new ServerboundPacket.MoveVehicle(new Vec3d(boat.x(), boat.y(), boat.z()), boat.yRot(), boat.xRot(), boat.onGround()));
        tick(NONE, 30.0F, 0.0F, Vec3d.ZERO); // a whole tick off it
        assertEquals(1, evidence.size(), String.valueOf(ticks));
        assertTrue(evidence.get(0).summary().startsWith(MovementTracker.VEHICLE_ON_FOOT), evidence.get(0).summary());
    }

    @Test
    void togglingFlightWhileNotAllowedToFlyIsAFinding() throws Exception {
        ticks(10, FORWARD, 30.0F);
        // a survival client never sends its abilities: here they would cover a step half a block up
        keybinds.add(new ServerboundPacket.PlayerAbilities(true));
        tick(FORWARD, 30.0F, 0.0F, new Vec3d(0.0, 0.5, 0.0));
        assertEquals(1, evidence.size(), String.valueOf(ticks));
        assertEquals(EvidenceClass.MODIFICATION_PROOF, evidence.get(0).evidenceClass());
        assertTrue(evidence.get(0).summary().startsWith(MovementTracker.ABILITIES_WITHOUT_FLIGHT), evidence.get(0).summary());
    }

    @Test
    void noFindingForFlightTheServerAllows() throws Exception {
        ticks(10, FORWARD, 30.0F);
        out(new ClientboundPacket.PlayerAbilities(false, false, true, false, 0.05F, 0.1F));
        sync();
        keybinds.add(new ServerboundPacket.PlayerAbilities(true));
        tick(FORWARD, 30.0F, 0.0F, new Vec3d(0.0, 0.5, 0.0));
        assertEquals(List.of(), evidence);
        assertEquals(MovementTracker.Outcome.NO_CLAIM, ticks.getLast().outcome(), String.valueOf(ticks.getLast()));
    }

    @Test
    void movingAHundredthOfABlockFurtherIsAFinding() throws Exception {
        ticks(5, NONE, 30.0F);
        ticks(20, FORWARD, 30.0F);
        tick(FORWARD, 30.0F, 0.0F, new Vec3d(0.0, 0.0, 0.01));
        assertEquals(1, evidence.size(), String.valueOf(ticks));
        Evidence e = evidence.get(0);
        assertEquals(MovementCheck.ID, e.check());
        assertEquals(EvidenceClass.MODIFICATION_PROOF, e.evidenceClass());
        assertTrue(e.details().get("offset").startsWith("0.000000,0.000000,0.01"), e.details().toString());
    }

    @Test
    void noFindingWhileTheClientMayHoldOtherTagsThanTheEngines() throws Exception {
        // a datapack makes stone climbable: the engine's step is not the client's
        ClientboundPacket.UpdateTags vanilla = VanillaTagsPacket.packet();
        List<ClientboundPacket.UpdateTags.RegistryTags> registries = new ArrayList<>(vanilla.registries());
        ClientboundPacket.UpdateTags.RegistryTags blocks = registries.getFirst();
        List<ClientboundPacket.UpdateTags.Tag> tags = new ArrayList<>(blocks.tags());
        int[] climbable = tags.getFirst().ids();
        int[] more = java.util.Arrays.copyOf(climbable, climbable.length + 1);
        more[climbable.length] = STATES.blockId(STATES.firstStateOf("minecraft:stone"));
        tags.set(0, new ClientboundPacket.UpdateTags.Tag("minecraft:climbable", more));
        registries.set(0, new ClientboundPacket.UpdateTags.RegistryTags("minecraft:block", tags));
        out(new ClientboundPacket.UpdateTags(registries)); // a reload in play
        out(vanilla); // and back, both processed: the claim's span (from the login) still reaches back to the other tags
        sync();
        ticks(5, NONE, 30.0F);
        ticks(20, FORWARD, 30.0F);
        tick(FORWARD, 30.0F, 0.0F, new Vec3d(0.0, 0.0, 0.01));
        assertEquals(List.of(), evidence, "the client may have climbed what the engine does not");
        assertEquals(1, count(MovementTracker.Outcome.UNEXPLAINED), "the tick is still unexplained, only not claimed");
    }

    @Test
    void noFindingWhileTheClientMayFloatOtherMountsThanTheEngine() throws Exception {
        // a datapack makes a skeleton horse float while ridden (can_float_while_ridden): the engine's ride is not the client's
        ClientboundPacket.UpdateTags vanilla = VanillaTagsPacket.packet();
        List<ClientboundPacket.UpdateTags.RegistryTags> registries = new ArrayList<>(vanilla.registries());
        ClientboundPacket.UpdateTags.RegistryTags types = registries.get(1);
        List<ClientboundPacket.UpdateTags.Tag> tags = new ArrayList<>(types.tags());
        tags.set(1, new ClientboundPacket.UpdateTags.Tag("minecraft:can_float_while_ridden", new int[] {EngineTags.HORSE, EngineTags.ZOMBIE_HORSE,
                EngineTags.MULE, EngineTags.DONKEY, EngineTags.CAMEL, EngineTags.CAMEL_HUSK, 125}));
        registries.set(1, new ClientboundPacket.UpdateTags.RegistryTags("minecraft:entity_type", tags));
        out(new ClientboundPacket.UpdateTags(registries));
        sync();
        ticks(5, NONE, 30.0F);
        ticks(20, FORWARD, 30.0F);
        tick(FORWARD, 30.0F, 0.0F, new Vec3d(0.0, 0.0, 0.01));
        assertEquals(List.of(), evidence, "the engine takes the tags as vanilla's");
        assertEquals(1, count(MovementTracker.Outcome.UNEXPLAINED), "the tick is still unexplained, only not claimed");
    }

    @Test
    void noFindingWhileTheClientMayHoldAnotherUnstableBottomCentre() throws Exception {
        // a datapack puts stone in unstable_bottom_center: a lantern under stone does not hang on the client, while the
        // replica's placement takes the tag as vanilla's (the fence gates)
        ClientboundPacket.UpdateTags vanilla = VanillaTagsPacket.packet();
        List<ClientboundPacket.UpdateTags.RegistryTags> registries = new ArrayList<>(vanilla.registries());
        List<ClientboundPacket.UpdateTags.Tag> tags = new ArrayList<>(registries.get(0).tags());
        int last = tags.size() - 1;
        assertEquals("minecraft:unstable_bottom_center", tags.get(last).name());
        int[] ids = java.util.Arrays.copyOf(tags.get(last).ids(), tags.get(last).ids().length + 1);
        ids[ids.length - 1] = STATES.blockId(STONE);
        tags.set(last, new ClientboundPacket.UpdateTags.Tag("minecraft:unstable_bottom_center", ids));
        registries.set(0, new ClientboundPacket.UpdateTags.RegistryTags("minecraft:block", tags));
        out(new ClientboundPacket.UpdateTags(registries));
        sync();
        ticks(5, NONE, 30.0F);
        ticks(20, FORWARD, 30.0F);
        tick(FORWARD, 30.0F, 0.0F, new Vec3d(0.0, 0.0, 0.01));
        assertEquals(List.of(), evidence, "the engine takes the tags as vanilla's");
        assertEquals(1, count(MovementTracker.Outcome.UNEXPLAINED), "the tick is still unexplained, only not claimed");
    }

    @Test
    void hoveringInTheAirIsAFinding() throws Exception {
        ticks(5, NONE, 30.0F);
        // jump, then stay at the top: the client cancels gravity
        tick(SPRINT_JUMP, 30.0F, 0.0F, Vec3d.ZERO);
        for (int i = 0; i < 6; i++) {
            tick(FORWARD, 30.0F, 0.0F, new Vec3d(0.0, -player.deltaMovement().y() / 0.98, 0.0));
        }
        assertTrue(!evidence.isEmpty(), String.valueOf(ticks));
    }

    @Test
    void knockbackTheClientHandledBeforeItsTickIsFollowed() throws Exception {
        ticks(10, FORWARD, 30.0F);
        Vec3d knockback = new Vec3d(0.4, 0.36, -0.2);
        out(ClientboundPacket.SetEntityMotion.received(SELF, knockback));
        sync();
        player = withDelta(player, knockback);
        ticks(30, FORWARD, 30.0F);
        assertEquals(List.of(), evidence);
        assertEquals(0, count(MovementTracker.Outcome.UNEXPLAINED) + count(MovementTracker.Outcome.NO_CLAIM), String.valueOf(ticks));
    }

    @Test
    void knockbackInATickTheTransactionsCannotPlaceIsTriedInEach() throws Exception {
        ticks(10, FORWARD, 30.0F);
        Vec3d knockback = new Vec3d(-0.3, 0.2, 0.5);
        int before = ping();
        out(ClientboundPacket.SetEntityMotion.received(SELF, knockback));
        int after = ping();
        acknowledge(before);
        // the client handles the knockback, then ticks before it handles the second transaction
        player = withDelta(player, knockback);
        tick(FORWARD, 30.0F, 0.0F, Vec3d.ZERO);
        acknowledge(after);
        ticks(30, FORWARD, 30.0F);
        assertEquals(List.of(), evidence);
        assertEquals(0, count(MovementTracker.Outcome.UNEXPLAINED) + count(MovementTracker.Outcome.NO_CLAIM), String.valueOf(ticks));
    }

    /**
     * A spear's stab (MultiPlayerGameMode.piercingAttack: STAB, then the swing): its lunge runs only on the server
     * (LivingEntity.lungeForwardMaybe), which pushes the player along its look (lunge III: 3 * 0.458 on the level) and
     * sends it its motion; the client sets it and moves on with it.
     */
    private void stabWithALunge(boolean applied) throws Colliders.Unknown {
        hold("minecraft:iron_spear", null);
        ticks(10, FORWARD, 30.0F);
        keybinds.add(new ServerboundPacket.PlayerAction(ServerboundPacket.PlayerAction.Action.STAB, new BlockPosition(0, 0, 0), BlockFace.DOWN, 0));
        keybinds.add(new ServerboundPacket.Swing(Hand.MAIN_HAND));
        tick(FORWARD, 30.0F, 0.0F, Vec3d.ZERO);
        float yaw = 30.0F * (float) (Math.PI / 180.0);
        double lunge = 3 * 0.458F;
        Vec3d motion = new Vec3d(-Math.sin(yaw) * lunge, -0.0784000015258789, Math.cos(yaw) * lunge);
        out(ClientboundPacket.SetEntityMotion.received(SELF, motion));
        sync();
        if (applied) {
            player = withDelta(player, ClientboundPacket.SetEntityMotion.received(SELF, motion).clientMotion());
        }
        ticks(20, FORWARD, 30.0F);
    }

    @Test
    void aSpearsLungeTheServerSendsIsFollowed() throws Exception {
        stabWithALunge(true);
        assertTrue(player.z() > 3.0, "lunged: " + player);
        assertEquals(List.of(), evidence);
        assertEquals(0, count(MovementTracker.Outcome.UNEXPLAINED) + count(MovementTracker.Outcome.NO_CLAIM), String.valueOf(ticks));
    }

    @Test
    void aLungeTheClientDidNotApplyIsAFinding() throws Exception {
        stabWithALunge(false);
        assertEquals(1, evidence.size(), String.valueOf(ticks));
    }

    /**
     * The server sets the player's rotation (ClientPacketListener.handleRotatePlayer): the client sets it and answers at
     * once with Rot(yRot, xRot, false, false), while it processes packets (between the transactions around the
     * rotation), not in its tick; sendPosition's last rotation stays what the tick sent, so the next tick sends the new one.
     */
    private void rotatedByTheServer(ClientboundPacket.PlayerRotation rotation, float replyYaw, float replyPitch, boolean answered) {
        int before = ping();
        out(rotation);
        int after = ping();
        acknowledge(before);
        if (answered) {
            in(new ServerboundPacket.MovePlayer(Double.NaN, Double.NaN, Double.NaN, replyYaw, replyPitch, false, true, false, false));
        }
        acknowledge(after);
    }

    @Test
    void aRotationTheServerSetsIsFollowed() throws Exception {
        ticks(10, FORWARD, 30.0F);
        rotatedByTheServer(new ClientboundPacket.PlayerRotation(90.0F, false, 400.0F, false), 90.0F, 90.0F, true); // clamped before % 360
        ticks(10, FORWARD, 90.0F, 90.0F);
        assertEquals(List.of(), evidence);
        assertEquals(20, count(MovementTracker.Outcome.EXPLAINED), String.valueOf(ticks));
    }

    @Test
    void aRelativeRotationTheServerSetsIsFollowed() throws Exception {
        ticks(10, FORWARD, 30.0F);
        rotatedByTheServer(new ClientboundPacket.PlayerRotation(15.0F, true, -20.0F, true), 45.0F, -20.0F, true);
        ticks(10, FORWARD, 45.0F, -20.0F);
        assertEquals(List.of(), evidence);
        assertEquals(20, count(MovementTracker.Outcome.EXPLAINED), String.valueOf(ticks));
    }

    @Test
    void twoRotationsInOneFlushAreFollowed() throws Exception {
        ticks(10, FORWARD, 30.0F);
        int before = ping();
        out(new ClientboundPacket.PlayerRotation(90.0F, false, 0.0F, false));
        out(new ClientboundPacket.PlayerRotation(-45.0F, false, 10.0F, false));
        int after = ping();
        acknowledge(before);
        in(new ServerboundPacket.MovePlayer(Double.NaN, Double.NaN, Double.NaN, 90.0F, 0.0F, false, true, false, false));
        in(new ServerboundPacket.MovePlayer(Double.NaN, Double.NaN, Double.NaN, -45.0F, 10.0F, false, true, false, false));
        acknowledge(after);
        ticks(10, FORWARD, -45.0F, 10.0F);
        assertEquals(List.of(), evidence);
        assertEquals(20, count(MovementTracker.Outcome.EXPLAINED), String.valueOf(ticks));
    }

    /** No reply, or none with the rotation the client set: not a vanilla client, but the claim only ends (no finding rests on it). */
    private void rotationNotAnswered(float replyYaw, float replyPitch, boolean answered) throws Exception {
        ticks(10, FORWARD, 30.0F);
        rotatedByTheServer(new ClientboundPacket.PlayerRotation(90.0F, false, 0.0F, false), replyYaw, replyPitch, answered);
        claimEndsAfterTheRotation();
    }

    private void claimEndsAfterTheRotation() throws Exception {
        ticks(10, FORWARD, 90.0F);
        assertEquals(List.of(), evidence);
        assertEquals(0, count(MovementTracker.Outcome.UNEXPLAINED), String.valueOf(ticks));
        assertEquals(10, count(MovementTracker.Outcome.UNTRACKED), String.valueOf(ticks));
    }

    @Test
    void aReplyWithAnotherRotationEndsTheClaim() throws Exception {
        rotationNotAnswered(91.0F, 0.0F, true);
    }

    @Test
    void aReplyWithAnotherPitchEndsTheClaim() throws Exception {
        rotationNotAnswered(90.0F, 1.0F, true);
    }

    @Test
    void aRotationTheClientDidNotAnswerEndsTheClaim() throws Exception {
        rotationNotAnswered(90.0F, 0.0F, false);
    }

    @Test
    void aReplyOnTheGroundEndsTheClaim() throws Exception {
        ticks(10, FORWARD, 30.0F);
        int before = ping();
        out(new ClientboundPacket.PlayerRotation(90.0F, false, 0.0F, false));
        int after = ping();
        acknowledge(before);
        in(new ServerboundPacket.MovePlayer(Double.NaN, Double.NaN, Double.NaN, 90.0F, 0.0F, false, true, true, false));
        acknowledge(after);
        claimEndsAfterTheRotation();
    }

    @Test
    void aReplyBeforeTheClientHandledTheRotationEndsTheClaim() throws Exception {
        ticks(10, FORWARD, 30.0F);
        int before = ping();
        out(new ClientboundPacket.PlayerRotation(90.0F, false, 0.0F, false));
        int after = ping();
        in(new ServerboundPacket.MovePlayer(Double.NaN, Double.NaN, Double.NaN, 90.0F, 0.0F, false, true, false, false));
        acknowledge(before);
        acknowledge(after);
        claimEndsAfterTheRotation();
    }

    /**
     * The rotation's flush split across two frames: the client handles it, replies and runs a tick that sends nothing
     * before it answers the transaction after it. The reply cannot be told from a tick's own packet: no claim, and no
     * anchor until the client sends a rotation again (the one it sent last is not known).
     */
    @Test
    void aReplyBeforeATickThatSentNothingEndsTheClaimUntilARotationIsSent() throws Exception {
        ticks(30, PlayerState.Keys.NONE, 30.0F); // standing still: anchored
        int before = ping();
        out(new ClientboundPacket.PlayerRotation(90.0F, false, 0.0F, false));
        int after = ping();
        acknowledge(before);
        in(new ServerboundPacket.MovePlayer(Double.NaN, Double.NaN, Double.NaN, 90.0F, 0.0F, false, true, false, false));
        sentYRot = 90.0F; // the harness's tick then sends nothing: as if the reply had been the tick's own
        ticks(1, PlayerState.Keys.NONE, 90.0F);
        acknowledge(after);
        assertEquals("a rotation set by the server whose reply may be the tick's own packet", ticks.getLast().reason(), "the tick that ended: " + ticks);
        int explainedBefore = count(MovementTracker.Outcome.EXPLAINED);
        ticks(60, PlayerState.Keys.NONE, 90.0F);
        assertEquals(explainedBefore, count(MovementTracker.Outcome.EXPLAINED), "no anchor while the last sent rotation is not known: " + ticks);
        ticks(30, PlayerState.Keys.NONE, 95.0F); // a turn: the rotation sent, then anchored again
        ticks(10, FORWARD, 95.0F);
        assertEquals(List.of(), evidence);
        assertEquals(0, count(MovementTracker.Outcome.UNEXPLAINED), String.valueOf(ticks));
        assertTrue(count(MovementTracker.Outcome.EXPLAINED) > explainedBefore, String.valueOf(ticks));
    }

    /** A velocity module that keeps nearly all of the knockback: the tick it moves with is still not the vanilla one. */
    /**
     * Loses the player with a finding (a move no vanilla client makes), then walks on for longer than the reports'
     * interval (too short a run for its anchor) and stops: nothing to go on.
     */
    private void loseWithAFinding() throws Colliders.Unknown {
        ticks(10, NONE, 30.0F);
        tick(NONE, 30.0F, 0.0F, new Vec3d(0.3, 0.0, 0.0));
        assertEquals(MovementTracker.Outcome.UNEXPLAINED, ticks.getLast().outcome(), String.valueOf(ticks.getLast()));
        assertEquals(1, evidence.size());
        evidence.clear();
        ticks(17, FORWARD, 30.0F);
        ticks(4, NONE, 30.0F);
        assertEquals(MovementTracker.Outcome.UNTRACKED, ticks.getLast().outcome(), String.valueOf(ticks.getLast()));
    }

    /** A knockback the client handles before its next tick, applying {@code horizontal} and {@code vertical} of it; that tick. */
    private MovementTracker.Tick knockback(Vec3d knockback, double horizontal, double vertical) throws Colliders.Unknown {
        out(ClientboundPacket.SetEntityMotion.received(SELF, knockback));
        sync();
        Vec3d motion = ClientboundPacket.SetEntityMotion.received(SELF, knockback).clientMotion();
        player = withDelta(player, new Vec3d(motion.x() * horizontal, motion.y() * vertical, motion.z() * horizontal));
        tick(NONE, 30.0F, 0.0F, Vec3d.ZERO);
        return ticks.getLast();
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"1.0,1.0,EXPLAINED", "0.985,1.0,UNEXPLAINED", "1.0,0.999,UNEXPLAINED", "0.6,0.6,UNEXPLAINED"})
    void aKnockbackTakesUpALostPlayerStandingStillAndChecksItsTick(double horizontal, double vertical, MovementTracker.Outcome expected)
            throws Exception {
        loseWithAFinding();
        ticks(3, NONE, 30.0F);
        MovementTracker.Tick hit = knockback(new Vec3d(0.4, 0.36, -0.2), horizontal, vertical);
        assertEquals(1L, tracker.knockbackAnchors(), String.valueOf(hit));
        assertEquals(expected, hit.outcome(), String.valueOf(hit));
        assertEquals(expected == MovementTracker.Outcome.UNEXPLAINED ? 1 : 0, evidence.size(), String.valueOf(evidence));
        if (expected == MovementTracker.Outcome.EXPLAINED) {
            int from = ticks.size();
            ticks(15, NONE, 30.0F); // the flight, the landing, the slide: tracked
            assertTrue(ticks.subList(from, ticks.size()).stream().allMatch(t -> t.outcome() == MovementTracker.Outcome.EXPLAINED),
                    String.valueOf(ticks.subList(from, ticks.size())));
            assertEquals(List.of(), evidence);
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"1.0,EXPLAINED", "0.985,UNEXPLAINED"})
    void aKnockbackTakesUpALostPlayerStandingAtTheEdgeOfGroundOverWater(double horizontal, MovementTracker.Outcome expected)
            throws Exception {
        loseWithAFinding();
        // The ground block its footprint reaches into on the side away from its centre becomes water, under the feet
        int bx = (int) Math.floor(player.x());
        double frac = player.x() - bx;
        int side = frac < 0.5 ? bx - 1 : bx + 1;
        assertTrue(Math.min(frac, 1.0 - frac) < 0.3, "the footprint reaches the neighbouring block: " + player.x());
        place(side, (int) Math.floor(player.y()) - 1, (int) Math.floor(player.z()), STATES.stateOf("minecraft:water", "level=0"));
        ticks(3, NONE, 30.0F);
        MovementTracker.Tick hit = knockback(new Vec3d(0.4, 0.36, -0.2), horizontal, 1.0);
        assertEquals(1L, tracker.knockbackAnchors(), String.valueOf(hit));
        assertEquals(expected, hit.outcome(), String.valueOf(hit));
        assertEquals(expected == MovementTracker.Outcome.UNEXPLAINED ? 1 : 0, evidence.size(), String.valueOf(evidence));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"1.0,EXPLAINED", "0.99,UNEXPLAINED"})
    void aKnockbackTakesUpALostPlayerWalkingFromThePositionItSentInItsLastTick(double horizontal, MovementTracker.Outcome expected)
            throws Exception {
        loseWithAFinding();
        ticks(3, NONE, 30.0F);
        assertEquals(MovementTracker.Outcome.EXPLAINED, knockback(new Vec3d(0.4, 0.36, -0.2), 1.0, 1.0).outcome());
        while (!player.onGround()) {
            tick(NONE, 30.0F, 0.0F, Vec3d.ZERO);
        }
        tick(NONE, 30.0F, 0.0F, new Vec3d(0.0, 0.0, 0.05)); // lost again, sliding on the ground
        assertEquals(MovementTracker.Outcome.UNEXPLAINED, ticks.getLast().outcome(), String.valueOf(ticks.getLast()));
        evidence.clear();
        ticks(20, FORWARD, 30.0F); // it walks, sending its position each tick; the hit comes as it lets go
        MovementTracker.Tick hit = knockback(new Vec3d(-0.3, 0.36, 0.25), horizontal, 1.0);
        assertEquals(2L, tracker.knockbackAnchors(), String.valueOf(hit));
        assertEquals(expected, hit.outcome(), String.valueOf(hit));
        assertEquals(expected == MovementTracker.Outcome.UNEXPLAINED ? 1 : 0, evidence.size(), String.valueOf(evidence));
    }

    @Test
    void aKnockbackTheClientMayHaveHandledBeforeItsLastTickAnchorsNothing() throws Exception {
        loseWithAFinding();
        ticks(3, NONE, 30.0F);
        sync();
        Vec3d knockback = new Vec3d(0.4, -0.1, -0.2); // down: it stays on the ground, its next tick sending its position
        out(ClientboundPacket.SetEntityMotion.received(SELF, knockback));
        int after = ping();
        player = withDelta(player, ClientboundPacket.SetEntityMotion.received(SELF, knockback).clientMotion());
        tick(NONE, 30.0F, 0.0F, Vec3d.ZERO); // the ping after it not answered yet: handled before this tick or after it, not known
        acknowledge(after);
        ticks(2, NONE, 30.0F);
        assertEquals(0L, tracker.knockbackAnchors(), String.valueOf(ticks.subList(ticks.size() - 3, ticks.size())));
        assertEquals(List.of(), evidence);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"0.999,1.0", "1.0,0.999", "0.95,0.95"})
    void knockbackTheClientAppliedOnlyInPartIsAFinding(double horizontal, double vertical) throws Exception {
        ticks(10, FORWARD, 30.0F);
        Vec3d knockback = new Vec3d(0.4, 0.36, -0.2);
        out(ClientboundPacket.SetEntityMotion.received(SELF, knockback));
        sync();
        Vec3d motion = ClientboundPacket.SetEntityMotion.received(SELF, knockback).clientMotion();
        player = withDelta(player, new Vec3d(motion.x() * horizontal, motion.y() * vertical, motion.z() * horizontal));
        ticks(10, FORWARD, 30.0F);
        assertEquals(1, evidence.size(), String.valueOf(ticks));
        assertEquals(1, count(MovementTracker.Outcome.UNEXPLAINED), String.valueOf(ticks));
    }

    @Test
    void knockbackTheClientDidNotApplyIsAFinding() throws Exception {
        ticks(10, FORWARD, 30.0F);
        out(ClientboundPacket.SetEntityMotion.received(SELF, new Vec3d(0.0, 0.42, 0.0)));
        sync();
        ticks(5, FORWARD, 30.0F); // the client ignores it
        assertEquals(1, evidence.size(), String.valueOf(ticks));
    }

    @Test
    void aPlayerStandingStillIsTrackedAgainAfterAnUnmodelledTick() throws Exception {
        holdItem("minecraft:wooden_axe", 1);
        ticks(10, FORWARD, 30.0F);
        // a block used far away with an axe (AxeItem.useOn, which strips, scrapes and unwaxes): not modelled, no claim
        in(new ServerboundPacket.UseItemOn(dev.whynotac.protocol.packet.Hand.MAIN_HAND, new dev.whynotac.protocol.packet.BlockPosition(-40, 63, -40),
                dev.whynotac.protocol.packet.BlockFace.UP, new Vec3d(-39.5, 64.0, -39.5), false, false, 1));
        tick(FORWARD, 30.0F, 0.0F, Vec3d.ZERO);
        assertEquals(1, count(MovementTracker.Outcome.NO_CLAIM), String.valueOf(ticks));
        ticks(50, NONE, 30.0F); // standing still: two identical position reminders, 20 ticks apart
        int anchoredAt = ticks.size();
        ticks(40, SPRINT_JUMP, 60.0F);
        assertEquals(List.of(), evidence, String.valueOf(ticks.subList(10, 45)));
        assertTrue(ticks.subList(anchoredAt, ticks.size()).stream().allMatch(t -> t.outcome() == MovementTracker.Outcome.EXPLAINED),
                String.valueOf(ticks.subList(anchoredAt - 30, ticks.size())));
        // and a cheat is caught again
        tick(SPRINT_JUMP, 60.0F, 0.0F, new Vec3d(0.05, 0.0, 0.0));
        assertEquals(1, evidence.size());
    }

    @Test
    void speedEffectsWithSprintingAreSummedInTheClientsOwnOrder() throws Exception {
        serverSendsSpeed = true;
        ticks(5, NONE, 30.0F);
        // speed II and slowness I: with sprinting, three modifiers multiplying the total, in the client's hash order
        effect("minecraft:speed", "minecraft:effect.speed", 0.4000000059604645, true);
        effect("minecraft:slowness", "minecraft:effect.slowness", -0.15000000596046448, true);
        walkAround();
        assertEquals(List.of(), evidence);
        assertEquals(0, count(MovementTracker.Outcome.UNEXPLAINED), String.valueOf(ticks));
        assertEquals(0, count(MovementTracker.Outcome.NO_CLAIM), String.valueOf(ticks));
        assertEquals(130, count(MovementTracker.Outcome.EXPLAINED));
    }

    @Test
    void movingAsIfASlownessModifierWereNotThereIsAFinding() throws Exception {
        ticks(5, NONE, 30.0F);
        effect("minecraft:slowness", "minecraft:effect.slowness", -0.15000000596046448, false); // the client keeps its old speed
        ticks(20, FORWARD, 30.0F);
        assertTrue(!evidence.isEmpty(), String.valueOf(ticks));
    }

    @Test
    void jumpBoostSlowFallingAndLevitationAreFollowed() throws Exception {
        ticks(5, NONE, 30.0F);
        potion("minecraft:jump_boost", 1, true);
        ticks(25, SPRINT_JUMP, 30.0F);
        ticks(15, NONE, 30.0F);
        potion("minecraft:slow_falling", 0, true);
        ticks(30, SPRINT_JUMP, 45.0F);
        ticks(20, NONE, 45.0F);
        potion("minecraft:jump_boost", -1, true);
        ticks(20, FORWARD, 45.0F);
        potion("minecraft:slow_falling", -1, true);
        potion("minecraft:levitation", 1, true);
        ticks(20, NONE, 45.0F);
        potion("minecraft:levitation", -1, true);
        ticks(40, FORWARD, 45.0F);
        assertEquals(List.of(), evidence);
        assertEquals(175, count(MovementTracker.Outcome.EXPLAINED), String.valueOf(ticks));
        assertTrue(player.onGround());
    }

    @Test
    void jumpingHigherThanTheEffectsAllowIsAFinding() throws Exception {
        ticks(5, NONE, 30.0F);
        effects = new OnFoot.Effects(3, 0, false, false); // jump boost the server never sent
        tick(SPRINT_JUMP, 30.0F, 0.0F, Vec3d.ZERO);
        ticks(3, FORWARD, 30.0F);
        assertTrue(!evidence.isEmpty(), String.valueOf(ticks));
    }

    @Test
    void sprintingWhileBlindIsAFinding() throws Exception {
        ticks(5, NONE, 30.0F);
        potion("minecraft:blindness", 0, true);
        ticks(20, SPRINT, 30.0F); // the client cannot sprint
        assertTrue(!player.sprinting());
        assertEquals(List.of(), evidence, String.valueOf(ticks));
        effects = OnFoot.Effects.NONE; // the client drops the effect on its own
        ticks(10, SPRINT, 30.0F);
        assertTrue(!evidence.isEmpty(), String.valueOf(ticks));
    }

    @Test
    void eatingSlowsThePlayerAndIsFollowedToItsEnd() throws Exception {
        hold("minecraft:golden_apple", "minecraft:shield");
        ticks(5, NONE, 30.0F);
        ticks(15, SPRINT, 30.0F);
        keybinds.add(useItem(Hand.MAIN_HAND));
        use = OnFoot.ItemUse.DEFAULT; // the client starts eating: slowed, and the sprint goes on (shouldStopRunSprinting does not ask)
        tick(SPRINT, 30.0F, 0.0F, Vec3d.ZERO);
        livingFlags(1); // the server's use, echoed
        ticks(31, SPRINT, 30.0F);
        assertTrue(player.sprinting());
        // the server finishes it: the entity event (completeUsingItem on the client), then the flags
        out(new ClientboundPacket.EntityEvent(SELF, ClientboundPacket.EntityEvent.FINISH_USING_ITEM));
        use = null;
        livingFlags(0);
        ticks(20, SPRINT, 30.0F);
        assertEquals(List.of(), evidence);
        assertEquals(0, count(MovementTracker.Outcome.UNEXPLAINED) + count(MovementTracker.Outcome.NO_CLAIM), String.valueOf(ticks));
        assertEquals(72, count(MovementTracker.Outcome.EXPLAINED));
    }

    @Test
    void eatingWhileHungryKeepsFullTrackingWithoutLosingClaim() throws Exception {
        hold("minecraft:golden_apple", null);
        out(new ClientboundPacket.SetHealth(20.0F, 4, 0.0F));
        sync();
        ticks(5, FORWARD, 30.0F);
        keybinds.add(useItem(Hand.MAIN_HAND));
        use = OnFoot.ItemUse.DEFAULT;
        tick(FORWARD, 30.0F, 0.0F, Vec3d.ZERO);
        livingFlags(1);
        ticks(31, FORWARD, 30.0F);
        out(new ClientboundPacket.EntityEvent(SELF, ClientboundPacket.EntityEvent.FINISH_USING_ITEM));
        use = null;
        livingFlags(0);
        // Client finishes eating before SetHealth arrives and starts sprinting
        ticks(2, SPRINT, 30.0F);
        out(new ClientboundPacket.SetHealth(20.0F, 12, 5.0F));
        sync();
        ticks(10, SPRINT, 30.0F);
        assertEquals(List.of(), evidence);
        assertEquals(0, count(MovementTracker.Outcome.UNEXPLAINED) + count(MovementTracker.Outcome.NO_CLAIM), String.valueOf(ticks));
    }

    @Test
    void walkingAtFullSpeedWhileEatingIsAFinding() throws Exception {
        hold("minecraft:golden_apple", null);
        ticks(5, NONE, 30.0F);
        ticks(10, FORWARD, 30.0F);
        keybinds.add(useItem(Hand.MAIN_HAND)); // the client uses the apple but moves as if it did not
        tick(FORWARD, 30.0F, 0.0F, Vec3d.ZERO);
        livingFlags(1);
        ticks(10, FORWARD, 30.0F);
        assertTrue(!evidence.isEmpty(), String.valueOf(ticks));
    }

    @Test
    void blockingWithTheShieldAfterTheSwordPassesIsFollowedAndReleased() throws Exception {
        hold("minecraft:diamond_sword", "minecraft:shield");
        ticks(5, NONE, 30.0F);
        ticks(10, FORWARD, 30.0F);
        // Minecraft.startUseItem: the sword has no use (PASS), so the off hand's shield is used
        keybinds.add(useItem(Hand.MAIN_HAND));
        keybinds.add(useItem(Hand.OFF_HAND));
        use = OnFoot.ItemUse.DEFAULT;
        tick(FORWARD, 30.0F, 0.0F, Vec3d.ZERO);
        livingFlags(3);
        ticks(25, STRAFE_SNEAK, 40.0F);
        ticks(10, FORWARD, 40.0F);
        keybinds.add(RELEASE);
        use = null;
        tick(FORWARD, 40.0F, 0.0F, Vec3d.ZERO);
        livingFlags(0);
        ticks(20, SPRINT, 40.0F);
        assertEquals(List.of(), evidence);
        assertEquals(0, count(MovementTracker.Outcome.UNEXPLAINED) + count(MovementTracker.Outcome.NO_CLAIM), String.valueOf(ticks));
        assertEquals(72, count(MovementTracker.Outcome.EXPLAINED));
    }

    private static final ServerboundPacket.InteractEntity ATTACK = new ServerboundPacket.InteractEntity(99, ServerboundPacket.InteractEntity.Kind.ATTACK,
            null, null, false);

    /** Blocking with the shield behind the sword, the server's flags echoed: the client is using an item. */
    private void block() throws Exception {
        hold("minecraft:diamond_sword", "minecraft:shield");
        ticks(5, NONE, 30.0F);
        ticks(10, FORWARD, 30.0F);
        keybinds.add(useItem(Hand.MAIN_HAND));
        keybinds.add(useItem(Hand.OFF_HAND));
        use = OnFoot.ItemUse.DEFAULT;
        tick(FORWARD, 30.0F, 0.0F, Vec3d.ZERO);
        livingFlags(3);
        ticks(10, FORWARD, 30.0F);
    }

    @Test
    void attackingWhileBlockingIsAFinding() throws Exception {
        block();
        assertEquals(List.of(), evidence);
        keybinds.add(ATTACK); // handleKeybinds consumes the click while the shield is up: no vanilla client sends this
        tick(FORWARD, 30.0F, 0.0F, Vec3d.ZERO);
        assertEquals(1, evidence.size(), String.valueOf(ticks));
        assertEquals(MovementTracker.ACTED_WHILE_USING + " (tick " + evidence.getFirst().details().get("clientTick") + ")", evidence.getFirst().summary());
        assertEquals(MovementTracker.ACTED_WHILE_USING, evidence.getFirst().details().get("reason"));
    }

    @Test
    void startingAnotherUseWhileBlockingIsAFinding() throws Exception {
        block();
        keybinds.add(useItem(Hand.MAIN_HAND)); // startUseItem only runs while no item is in use
        tick(FORWARD, 30.0F, 0.0F, Vec3d.ZERO);
        assertEquals(1, evidence.size(), String.valueOf(ticks));
        assertEquals(MovementTracker.ACTED_WHILE_USING, evidence.getFirst().details().get("reason"));
    }

    @Test
    void releasingAndAttackingInOneTickIsAFindingToo() throws Exception {
        block();
        keybinds.add(RELEASE); // the use key up: handleKeybinds releases, and still consumes the attack click
        keybinds.add(ATTACK);
        use = null;
        tick(FORWARD, 30.0F, 0.0F, Vec3d.ZERO);
        assertEquals(1, evidence.size(), String.valueOf(ticks));
    }

    @Test
    void attackingTheTickAfterTheReleaseIsVanilla() throws Exception {
        block();
        keybinds.add(RELEASE);
        use = null;
        tick(FORWARD, 30.0F, 0.0F, Vec3d.ZERO);
        livingFlags(0);
        keybinds.add(ATTACK);
        tick(FORWARD, 30.0F, 0.0F, Vec3d.ZERO);
        ticks(10, FORWARD, 30.0F);
        keybinds.add(ATTACK);
        keybinds.add(useItem(Hand.MAIN_HAND)); // an attack, then a use, in the same tick: startAttack, then startUseItem
        keybinds.add(useItem(Hand.OFF_HAND));
        use = OnFoot.ItemUse.DEFAULT;
        tick(FORWARD, 30.0F, 0.0F, Vec3d.ZERO);
        ticks(5, FORWARD, 30.0F);
        assertEquals(List.of(), evidence);
        assertEquals(0, count(MovementTracker.Outcome.UNEXPLAINED) + count(MovementTracker.Outcome.NO_CLAIM), String.valueOf(ticks));
    }

    /** A trident in the first hotbar slot whose enchantments give {@code spinAttack} (0: no riptide), as the server sends it. */
    private void holdTrident(float spinAttack) {
        List<Stack> items = new ArrayList<>();
        for (int i = 0; i < 46; i++) {
            items.add(Stack.EMPTY);
        }
        items.set(36, new Stack("minecraft:trident", 1, spinAttack > 0.0F ? List.of("minecraft:enchantments") : List.of(), List.of(), null, false,
                null, spinAttack));
        out(new ClientboundPacket.ContainerSetContent(0, 1, items, Stack.EMPTY));
        sync();
    }

    /** Charging a trident for 15 ticks and letting it go (TridentItem.releaseUsing after 10 or more), walking on after. */
    private void throwTrident() throws Colliders.Unknown {
        ticks(5, NONE, 30.0F);
        keybinds.add(useItem(Hand.MAIN_HAND));
        use = OnFoot.ItemUse.DEFAULT;
        tick(FORWARD, 30.0F, 0.0F, Vec3d.ZERO);
        livingFlags(1);
        ticks(15, FORWARD, 30.0F);
        keybinds.add(RELEASE);
        use = null;
        tick(FORWARD, 30.0F, 0.0F, Vec3d.ZERO);
        livingFlags(0);
        ticks(20, FORWARD, 30.0F);
    }

    @Test
    void aTridentWithoutRiptideLetGoMovesNothingAndIsFollowed() throws Exception {
        holdTrident(0.0F);
        throwTrident();
        assertEquals(List.of(), evidence);
        assertEquals(0, count(MovementTracker.Outcome.UNEXPLAINED) + count(MovementTracker.Outcome.NO_CLAIM), String.valueOf(ticks));
    }

    @Test
    void aRiptideTridentCannotBeUsedOutOfWaterAndRainSoItsPushIsAFinding() throws Exception {
        holdTrident(3.0F);
        ticks(5, NONE, 30.0F); // no rain since the login (a new level), stone and air all around
        keybinds.add(useItem(Hand.MAIN_HAND)); // TridentItem.use: FAIL, the client uses nothing
        tick(NONE, 30.0F, 0.0F, Vec3d.ZERO);
        ticks(15, NONE, 30.0F); // standing, a use or none moves it alike: only the trident's rule tells them apart
        assertEquals(List.of(), evidence);
        keybinds.add(RELEASE); // a modified client lets go of a use it could not start, and riptides away
        tick(NONE, 30.0F, 0.0F, new Vec3d(-1.5, 0.0, 2.6));
        assertEquals(1, evidence.size(), String.valueOf(ticks));
    }

    @Test
    void inTheRainARiptideTridentMayBeUsedAndItsReleaseEndsTheClaim() throws Exception {
        holdTrident(3.0F); // riptide III: 1.5 + 2 * 0.75
        out(new ClientboundPacket.GameEvent(1, 0.0F)); // START_RAINING
        out(new ClientboundPacket.GameEvent(7, 1.0F)); // RAIN_LEVEL_CHANGE
        sync();
        throwTrident();
        assertEquals(List.of(), evidence);
        assertTrue(ticks.stream().anyMatch(t -> t.reason() != null && t.reason().startsWith("a riptide released where WhyNotAC cannot tell")),
                String.valueOf(ticks));
    }

    /** Standing in a pool two blocks deep on the stone, the player touching its water. */
    @Test
    void aFastFallIntoWaterIsFollowedThroughTheRayThatMayResetIt() throws Exception {
        // Entity.move: falling a block or more a tick, a ray along the movement that meets water resets the fall (not
        // modelled): the fall distance is not known for that tick, which nothing on the way into the water reads
        standInWater();
        teleport(0.5, 100.0, 0.5, 30.0F, 0.0F);
        int start = ticks.size();
        ticks(60, NONE, 30.0F);
        List<MovementTracker.Tick> fall = ticks.subList(start, ticks.size());
        assertTrue(fall.stream().allMatch(t -> t.outcome() == MovementTracker.Outcome.EXPLAINED), String.valueOf(fall));
        assertTrue(player.inWater() == null || player.inWater(), String.valueOf(player));
        assertEquals(List.of(), evidence);
        tick(NONE, 30.0F, 0.0F, new Vec3d(0.0, 0.3, 0.0)); // and a cheat is caught
        assertEquals(1, evidence.size(), String.valueOf(ticks.getLast()));
    }

    private void standInWater() throws Colliders.Unknown {
        int water = STATES.firstStateOf("minecraft:water"); // level=0: a source
        for (int x = -6; x <= 6; x++) {
            for (int z = -6; z <= 6; z++) {
                for (int y = 64; y <= 65; y++) {
                    place(x, y, z, water);
                }
            }
        }
        ticks(5, NONE, 30.0F);
    }

    /**
     * Using the trident in hand for {@code used} ticks (the server's flags echo the use) and letting it go: {@code push}
     * is the riptide the vanilla client then releases (null: none), {@code cheat} what a modified one moves more.
     */
    private void chargeAndRelease(int used, Float push, Vec3d cheat) throws Colliders.Unknown {
        chargeAndRelease(used, push, cheat, 0.0F);
    }

    private void chargeAndRelease(int used, Float push, Vec3d cheat, float pitch) throws Colliders.Unknown {
        keybinds.add(useItem(Hand.MAIN_HAND));
        use = OnFoot.ItemUse.DEFAULT;
        tick(NONE, 30.0F, pitch, Vec3d.ZERO);
        livingFlags(1);
        for (int i = 1; i < used; i++) {
            tick(NONE, 30.0F, pitch, Vec3d.ZERO);
        }
        keybinds.add(RELEASE);
        use = null;
        riptide = push;
        tick(NONE, 30.0F, pitch, cheat);
    }

    /**
     * The server's spin attack from its own release, until it runs down: its living flag 4 and the pose it gives the
     * server's player (SPIN_ATTACK, then STANDING again), which the client takes at once ({@code refreshDimensions});
     * its own pose follows the flag at the end of each tick ({@code Player.updatePlayerPose}).
     */
    private void spinAttack(int ticks) throws Colliders.Unknown {
        serverPose(PlayerState.Pose.SPIN_ATTACK, ClientboundPacket.EntityPose.SPIN_ATTACK, 4);
        spinAttack = true;
        ticks(ticks, NONE, 30.0F);
        serverPose(PlayerState.Pose.STANDING, ClientboundPacket.EntityPose.STANDING, 0);
        spinAttack = false;
    }

    private void serverPose(PlayerState.Pose pose, ClientboundPacket.EntityPose sent, int livingFlags) {
        out(new ClientboundPacket.SetEntityData(SELF, List.of(
                new ClientboundPacket.SetEntityData.DataEntry(6, ClientboundPacket.SetEntityData.Kind.POSE, sent.ordinal()),
                new ClientboundPacket.SetEntityData.DataEntry(8, ClientboundPacket.SetEntityData.Kind.BYTE, livingFlags)), 0));
        sync();
        PlayerState p = player;
        player = new PlayerState(p.x(), p.y(), p.z(), p.deltaMovement(), p.yRot(), p.xRot(), p.onGround(), p.horizontalCollision(),
                p.minorHorizontalCollision(), p.verticalCollision(), p.verticalCollisionBelow(), p.fallDistance(), p.sprinting(), p.sprintModifier(),
                p.crouching(), pose, p.keys(), p.noJumpDelay(), p.sprintTriggerTime(), p.autoJumpTime(), p.support(), p.onGroundNoBlocks(),
                p.stuckSpeedMultiplier(), p.swimming(), p.eyeInWater(), p.fallFlying(), p.inPowderSnow(), p.inWater(), p.spinAttackTicks());
    }

    @Test
    void aRiptideInWaterPushesThePlayerAlongItsLookAndIsFollowed() throws Exception {
        holdTrident(3.0F);
        standInWater();
        int from = ticks.size();
        chargeAndRelease(10, 3.0F, Vec3d.ZERO); // TridentItem.releaseUsing: 10 ticks of use at least
        assertTrue(player.deltaMovement().horizontalDistance() > 2.0 && player.spinAttackTicks() == 19, String.valueOf(player));
        spinAttack(19);
        ticks(10, NONE, 30.0F);
        assertEquals(PlayerState.Pose.STANDING, player.pose());
        assertTrue(player.z() > 8.0, "far along the look: " + player);
        assertEquals(List.of(), evidence, String.valueOf(ticks.subList(from, ticks.size())));
        assertTrue(ticks.subList(from, ticks.size()).stream().allMatch(t -> t.outcome() == MovementTracker.Outcome.EXPLAINED),
                String.valueOf(ticks.subList(from, ticks.size())));
    }

    @Test
    void theSpinAttacksPoseIsTheServersFlagsAndFitsUnderACeilingTheStandingPlayerHits() throws Exception {
        for (int x = -12; x <= 12; x++) {
            for (int z = -12; z <= 12; z++) {
                place(x, 69, z, STONE);
            }
        }
        holdTrident(3.0F);
        standInWater();
        int from = ticks.size();
        chargeAndRelease(10, 3.0F, Vec3d.ZERO, -30.0F); // up along the look: the lift and the push take it toward the ceiling
        spinAttack(19);
        ticks(10, NONE, 30.0F);
        assertEquals(List.of(), evidence, String.valueOf(ticks.subList(from, ticks.size())));
        assertTrue(ticks.subList(from, ticks.size()).stream().allMatch(t -> t.outcome() == MovementTracker.Outcome.EXPLAINED),
                String.valueOf(ticks.subList(from, ticks.size())));
    }

    @Test
    void aRiptideLetGoOutOfTheWaterItsUseStartedInPushesNothing() throws Exception {
        holdTrident(3.0F);
        standInWater();
        int from = ticks.size();
        keybinds.add(useItem(Hand.MAIN_HAND));
        use = OnFoot.ItemUse.DEFAULT;
        tick(NONE, 30.0F, 0.0F, Vec3d.ZERO);
        livingFlags(1);
        for (int x = -6; x <= 6; x++) {
            for (int z = -6; z <= 6; z++) {
                for (int y = 64; y <= 65; y++) {
                    place(x, y, z, AIR); // drained: the next tick touches no water
                }
            }
        }
        ticks(12, NONE, 30.0F);
        keybinds.add(RELEASE);
        use = null;
        tick(NONE, 30.0F, 0.0F, Vec3d.ZERO); // TridentItem.releaseUsing: not in water or rain, no riptide
        ticks(5, NONE, 30.0F);
        assertEquals(List.of(), evidence, String.valueOf(ticks.subList(from, ticks.size())));
        assertTrue(ticks.subList(from, ticks.size()).stream().allMatch(t -> t.outcome() == MovementTracker.Outcome.EXPLAINED),
                String.valueOf(ticks.subList(from, ticks.size())));
    }

    @Test
    void aTridentLetGoAsItsHandChangesEndsTheClaim() throws Exception {
        holdTrident(3.0F);
        standInWater();
        keybinds.add(useItem(Hand.MAIN_HAND));
        use = OnFoot.ItemUse.DEFAULT;
        tick(NONE, 30.0F, 0.0F, Vec3d.ZERO);
        livingFlags(1);
        ticks(12, NONE, 30.0F);
        keybinds.add(new ServerboundPacket.SetCarriedItem(1)); // the hotbar key first, then the release: an empty hand let go
        keybinds.add(RELEASE);
        use = null;
        tick(NONE, 30.0F, 0.0F, Vec3d.ZERO);
        assertEquals(List.of(), evidence);
        assertTrue(ticks.stream().anyMatch(t -> "a trident released in a tick the client changed its hands in".equals(t.reason())),
                String.valueOf(ticks.subList(ticks.size() - 3, ticks.size())));
    }

    @Test
    void aTridentLetGoBeforeTenTicksPushesNothingSoARiptideThenIsAFinding() throws Exception {
        holdTrident(3.0F);
        standInWater();
        chargeAndRelease(9, null, Vec3d.ZERO);
        ticks(5, NONE, 30.0F);
        assertEquals(List.of(), evidence, String.valueOf(ticks));
        chargeAndRelease(9, 3.0F, Vec3d.ZERO); // a modified client's riptide, exactly as a vanilla one would be at 10
        assertEquals(1, evidence.size(), String.valueOf(ticks.subList(ticks.size() - 3, ticks.size())));
    }

    @Test
    void aRiptidePushHarderThanItsStrengthIsAFinding() throws Exception {
        holdTrident(1.5F); // riptide I
        standInWater();
        chargeAndRelease(12, 1.5F, new Vec3d(-0.75, 0.0, 1.3)); // riptide III's push from riptide I
        assertEquals(1, evidence.size(), String.valueOf(ticks.subList(ticks.size() - 3, ticks.size())));
    }

    @Test
    void aSpinAttackNearAnEntityEndsTheClaim() throws Exception {
        holdTrident(3.0F);
        standInWater();
        // on the riptide's way (along the look: -x, +z), far ahead of where its release tick takes it
        out(new ClientboundPacket.AddEntity(9, new UUID(1, 9), "minecraft:villager", -5.0, 64.0, 10.0, Vec3d.ZERO, null, (byte) 0, (byte) 0, (byte) 0, 0));
        sync();
        ticks(2, NONE, 30.0F);
        int start = ticks.size();
        chargeAndRelease(10, 3.0F, Vec3d.ZERO);
        spinAttack(19);
        assertEquals(List.of(), evidence);
        assertEquals(MovementTracker.Outcome.EXPLAINED, ticks.get(start + 10).outcome(), "the release: " + ticks.get(start + 10));
        assertTrue(ticks.subList(start + 11, ticks.size()).stream().anyMatch(t -> "an entity near a spin attack".equals(t.reason())),
                String.valueOf(ticks.subList(start, ticks.size())));
    }

    /**
     * In the rain, a riptide released that WhyNotAC cannot tell from none (the rain may not reach the player); then a
     * position forced at each of these ticks after it, as a reminder 19 ticks after the last would be: each one after
     * another a settle anchor's chance. The index of the release.
     */
    private int releaseThenPositionsAt(int... after) throws Colliders.Unknown {
        holdTrident(3.0F);
        out(new ClientboundPacket.GameEvent(1, 0.0F)); // START_RAINING
        out(new ClientboundPacket.GameEvent(7, 1.0F)); // RAIN_LEVEL_CHANGE
        sync();
        ticks(15, NONE, 30.0F);
        chargeAndRelease(10, null, Vec3d.ZERO); // under a roof: no riptide
        int release = ticks.size() - 1;
        assertEquals("a riptide released where WhyNotAC cannot tell water or rain", ticks.get(release).reason());
        for (int k : after) {
            while (ticks.size() - release < k) {
                tick(NONE, 30.0F, 0.0F, Vec3d.ZERO);
            }
            reminder = 19;
            tick(NONE, 30.0F, 0.0F, Vec3d.ZERO);
        }
        assertEquals(List.of(), evidence);
        return release;
    }

    @Test
    void noStateIsAnchoredWhileASpinAttackMayRun() throws Exception {
        // the spin attack runs in the release's tick and the 19 after it: a state after the 18th may still spin
        int release = releaseThenPositionsAt(15, 18);
        assertTrue(ticks.subList(release, ticks.size()).stream().noneMatch(t -> "anchored: standing still".equals(t.reason())),
                String.valueOf(ticks.subList(release, ticks.size())));
    }

    @Test
    void theStateAfterTheSpinAttacksLastTickIsAnchored() throws Exception {
        int release = releaseThenPositionsAt(16, 19);
        assertEquals("anchored: standing still", ticks.getLast().reason(), String.valueOf(ticks.subList(release, ticks.size())));
    }

    @Test
    void aRiptideFromAUseTheAnchorFoundGoingOnEndsTheClaim() throws Exception {
        holdTrident(3.0F);
        out(new ClientboundPacket.GameEvent(1, 0.0F)); // START_RAINING
        out(new ClientboundPacket.GameEvent(7, 1.0F)); // RAIN_LEVEL_CHANGE
        sync();
        place(2, 63, 0, STATES.firstStateOf("minecraft:note_block"));
        ticks(5, NONE, 30.0F);
        in(new ServerboundPacket.UseItemOn(Hand.MAIN_HAND, new dev.whynotac.protocol.packet.BlockPosition(2, 63, 0),
                dev.whynotac.protocol.packet.BlockFace.UP, new Vec3d(2.5, 64.0, 0.5), false, false, 1)); // a note block's use: not modelled, no claim
        tick(NONE, 30.0F, 0.0F, Vec3d.ZERO);
        out(new ClientboundPacket.BlockChangedAck(1));
        sync();
        keybinds.add(useItem(Hand.MAIN_HAND)); // the trident used where no claim follows the player
        use = OnFoot.ItemUse.DEFAULT;
        tick(NONE, 30.0F, 0.0F, Vec3d.ZERO);
        livingFlags(1);
        ticks(45, NONE, 30.0F); // standing still: anchored, the use going on for how long WhyNotAC cannot tell
        assertTrue(ticks.stream().anyMatch(t -> "anchored: standing still".equals(t.reason())), String.valueOf(ticks));
        keybinds.add(RELEASE);
        use = null;
        tick(NONE, 30.0F, 0.0F, Vec3d.ZERO); // under a roof: no riptide
        assertEquals("a riptide released from a use whose ticks are not known", ticks.getLast().reason());
        assertEquals(List.of(), evidence);
    }

    @Test
    void aRiptideLiftsThePlayerIntoItsSweep() throws Exception {
        holdTrident(3.0F);
        standInWater();
        // above the player, out of reach of where it stands and of where the riptide's push (down along the look) takes
        // it, but not of where its lift (1.2 up, on the ground) puts it first
        out(new ClientboundPacket.AddEntity(9, new UUID(1, 9), "minecraft:villager", 0.5, 67.6, 0.5, Vec3d.ZERO, null, (byte) 0, (byte) 0, (byte) 0, 0));
        sync();
        ticks(2, NONE, 30.0F);
        int start = ticks.size();
        chargeAndRelease(10, 3.0F, Vec3d.ZERO, 60.0F);
        assertEquals(List.of(), evidence);
        assertTrue(ticks.subList(start, start + 10).stream().allMatch(t -> t.outcome() == MovementTracker.Outcome.EXPLAINED),
                String.valueOf(ticks.subList(start, ticks.size())));
        assertEquals("an entity near a spin attack", ticks.get(start + 10).reason(), String.valueOf(ticks.subList(start, ticks.size())));
    }

    @Test
    void anEntityTheReleaseLeavesBehindEndsItsClaimToo() throws Exception {
        holdTrident(3.0F);
        standInWater();
        out(new ClientboundPacket.AddEntity(9, new UUID(1, 9), "minecraft:villager", 1.5, 64.0, -1.5, Vec3d.ZERO, null, (byte) 0, (byte) 0, (byte) 0, 0));
        sync();
        ticks(2, NONE, 30.0F);
        int start = ticks.size();
        chargeAndRelease(10, 3.0F, Vec3d.ZERO);
        assertEquals(List.of(), evidence);
        assertEquals("an entity near a spin attack", ticks.get(start + 10).reason(), String.valueOf(ticks.subList(start, ticks.size())));
    }

    @Test
    void theSpinAttacksPoseTakesThePlayerThroughAHoleOneBlockHigh() throws Exception {
        // a wall across the riptide's way (z 6), open only at y 65: the spin attack's box (0.6 high) passes, a standing one not
        for (int x = -12; x <= 12; x++) {
            place(x, 64, 6, STONE);
            for (int y = 66; y <= 68; y++) {
                place(x, y, 6, STONE);
            }
        }
        holdTrident(3.0F);
        standInWater();
        int from = ticks.size();
        chargeAndRelease(10, 3.0F, Vec3d.ZERO);
        spinAttack(19);
        ticks(5, NONE, 30.0F);
        assertTrue(player.z() > 7.0, "through the hole: " + player);
        assertEquals(List.of(), evidence, String.valueOf(ticks.subList(from, ticks.size())));
        assertTrue(ticks.subList(from, ticks.size()).stream().allMatch(t -> t.outcome() == MovementTracker.Outcome.EXPLAINED),
                String.valueOf(ticks.subList(from, ticks.size())));
    }

    @Test
    void aSpearInUseLetsThePlayerSprintAtFullSpeed() throws Exception {
        hold("minecraft:iron_spear", null);
        ticks(5, NONE, 30.0F);
        keybinds.add(useItem(Hand.MAIN_HAND));
        use = new OnFoot.ItemUse(true, 1.0F); // a spear's use_effects: sprinting allowed, no slowdown
        tick(FORWARD, 30.0F, 0.0F, Vec3d.ZERO);
        livingFlags(1);
        ticks(10, FORWARD, 30.0F);
        ticks(20, SPRINT_JUMP, 30.0F);
        assertTrue(player.sprinting());
        assertEquals(List.of(), evidence);
        assertEquals(0, count(MovementTracker.Outcome.UNEXPLAINED) + count(MovementTracker.Outcome.NO_CLAIM), String.valueOf(ticks));
    }

    @Test
    void aPlayerBlockingSinceBeforeTheAnchorIsSlowedWhenItWalks() throws Exception {
        hold("minecraft:diamond_sword", "minecraft:shield");
        ticks(10, FORWARD, 30.0F);
        // a block used far away: no claim, the set is dropped
        in(new ServerboundPacket.UseItemOn(Hand.MAIN_HAND, new BlockPosition(-40, 63, -40), BlockFace.UP, new Vec3d(-39.5, 64.0, -39.5), false, false, 1));
        tick(NONE, 30.0F, 0.0F, Vec3d.ZERO);
        // untracked, the client raises its shield and stands; the anchor cannot see the use
        keybinds.add(useItem(Hand.OFF_HAND));
        use = OnFoot.ItemUse.DEFAULT;
        tick(NONE, 30.0F, 0.0F, Vec3d.ZERO);
        livingFlags(3);
        ticks(50, NONE, 30.0F);
        int anchoredAt = ticks.size();
        ticks(30, FORWARD, 30.0F); // still blocking
        assertEquals(List.of(), evidence, String.valueOf(ticks.subList(anchoredAt - 5, ticks.size())));
        assertTrue(ticks.subList(anchoredAt, ticks.size()).stream().allMatch(t -> t.outcome() == MovementTracker.Outcome.EXPLAINED),
                String.valueOf(ticks.subList(anchoredAt - 30, ticks.size())));
    }

    @Test
    void aDoubleTappedSprintIsExplainedWhateverTheWindowOption() throws Exception {
        ticks(5, NONE, 30.0F);
        ticks(1, FORWARD, 30.0F);
        ticks(2, NONE, 30.0F);
        ticks(30, FORWARD, 30.0F); // the second press within the default window starts sprinting
        assertTrue(player.sprinting());
        assertEquals(List.of(), evidence);
        assertEquals(0, count(MovementTracker.Outcome.UNEXPLAINED) + count(MovementTracker.Outcome.NO_CLAIM), String.valueOf(ticks));
    }

    @Test
    void aVillagerPushingThePlayerIsFollowed() throws Exception {
        ticks(5, NONE, 30.0F);
        villager(100, 0.9, 64.0, 0.6); // its box meets the player's: it pushes the player away, tick by tick
        ticks(20, NONE, 30.0F);
        assertTrue(player.x() + 0.3 <= 0.6, "pushed clear of the villager: " + player);
        villager(101, player.x() - 0.5, 64.0, player.z() - 0.3); // a second one on the other side, in the way
        ticks(10, FORWARD, 200.0F);
        walkAround();
        assertEquals(List.of(), evidence);
        assertEquals(0, count(MovementTracker.Outcome.UNEXPLAINED) + count(MovementTracker.Outcome.NO_CLAIM), String.valueOf(ticks));
    }

    /**
     * A villager's move the client may have handled before its tick or only after it: in one it steps toward the player
     * and pushes it, in the other it stays apart. The client handled it before; each push it may have taken is followed.
     */
    private void aVillagerMovesIntoThePlayerByAMoveNotYetAnswered() throws Exception {
        ticks(5, NONE, 30.0F);
        villager(100, 1.2, 64.0, 0.5); // its box from 0.9: apart from the player's (to 0.8)
        ticks(2, NONE, 30.0F);
        double target = PositionCodec.decode(PositionCodec.encode(1.2) + PositionCodec.delta(1.2, 0.7));
        out(new ClientboundPacket.MoveEntity(100, (short) PositionCodec.delta(1.2, 0.7), (short) 0, (short) 0, (byte) 0, (byte) 0, true, true, false));
        int unanswered = ping();
        double x = 1.2;
        for (int steps = 3; steps >= 1; steps--) {
            x = VanillaMath.lerp(1.0 / steps, x, target); // its InterpolationHandler, in its tick after the player's
            villagers.set(0, new double[] {x, 64.0, 0.5});
            ticks(1, NONE, 30.0F);
            if (steps == 3) {
                acknowledge(unanswered);
            }
        }
        ticks(10, NONE, 30.0F);
    }

    @Test
    void aPushFromAMoveTheClientMayNotHaveHandledYetIsFollowedEitherWay() throws Exception {
        int from = ticks.size();
        aVillagerMovesIntoThePlayerByAMoveNotYetAnswered();
        assertTrue(player.x() + 0.3 < 0.7 - 0.3 + 0.05, "pushed away: " + player);
        assertEquals(List.of(), evidence);
        assertTrue(ticks.subList(from, ticks.size()).stream().allMatch(t -> t.outcome() == MovementTracker.Outcome.EXPLAINED),
                String.valueOf(ticks.subList(from, ticks.size())));
    }

    @Test
    void aVillagerWalkingIntoThePlayerAfterAMoveNotYetAnsweredIsFollowedExactly() throws Exception {
        ticks(5, NONE, 30.0F);
        villager(100, 1.6, 64.0, 0.5);
        ticks(2, NONE, 30.0F);
        int from = ticks.size();
        double x = 1.6;
        double codec = 1.6;
        for (int i = 0; i < 10; i++) {
            // a step toward the player in each tick; the client may have handled the first before its tick or after it,
            // and then lags a step behind, closer each tick and never at the same place
            double next = PositionCodec.decode(PositionCodec.encode(codec) + PositionCodec.delta(codec, codec - 0.12));
            out(new ClientboundPacket.MoveEntity(100, (short) PositionCodec.delta(codec, codec - 0.12), (short) 0, (short) 0, (byte) 0, (byte) 0,
                    true, true, false));
            codec = next;
            int answered = ping();
            if (i > 0) {
                acknowledge(answered);
            }
            x = VanillaMath.lerp(1.0 / 3.0, x, codec);
            villagers.set(0, new double[] {x, 64.0, 0.5});
            ticks(1, NONE, 30.0F);
            if (i == 0) {
                acknowledge(answered);
            }
        }
        assertTrue(player.x() < 0.45, "pushed away: " + player);
        assertEquals(List.of(), evidence);
        assertTrue(ticks.subList(from, ticks.size()).stream().allMatch(t -> t.outcome() == MovementTracker.Outcome.EXPLAINED),
                String.valueOf(ticks.subList(from, ticks.size())));
    }

    @Test
    void standingAgainstAPushFromAMoveTheClientMayNotHaveHandledYetIsAFinding() throws Exception {
        ignorePushes = true; // the client drops the villager's pushes
        aVillagerMovesIntoThePlayerByAMoveNotYetAnswered();
        assertTrue(!evidence.isEmpty(), String.valueOf(ticks));
        assertEquals(MovementCheck.ID, evidence.get(0).check());
    }

    @Test
    void standingAgainstAPushIsAFinding() throws Exception {
        ticks(5, NONE, 30.0F);
        ignorePushes = true; // the client drops the villager's push
        villager(100, 0.9, 64.0, 0.6);
        ticks(5, NONE, 30.0F);
        assertTrue(!evidence.isEmpty(), String.valueOf(ticks));
        assertEquals(MovementCheck.ID, evidence.get(0).check());
    }

    @Test
    void aLostPlayerStandingStillNearAVillagerThatDoesNotTouchItIsAnchored() throws Exception {
        loseWithAFinding();
        villager(100, player.x() + 1.6, player.y(), player.z()); // a block between their boxes: no push in any tick
        int from = ticks.size();
        ticks(45, NONE, 30.0F);
        List<MovementTracker.Tick> still = ticks.subList(from, ticks.size());
        assertTrue(still.stream().anyMatch(t -> "anchored: standing still".equals(t.reason())), String.valueOf(still));
        walkAround();
        assertEquals(List.of(), evidence);
        List<MovementTracker.Tick> after = ticks.subList(from, ticks.size());
        assertTrue(after.stream().noneMatch(t -> t.outcome() == MovementTracker.Outcome.UNEXPLAINED || t.outcome() == MovementTracker.Outcome.NO_CLAIM),
                String.valueOf(after));
    }

    @Test
    void aLostPlayerStandingStillWhereAVillagerPushesItIsNotAnchored() throws Exception {
        loseWithAFinding();
        ignorePushes = true; // the client drops the villager's push: it stands still where a vanilla one is pushed away
        villager(100, player.x() + 0.5, player.y(), player.z());
        int from = ticks.size();
        ticks(45, NONE, 30.0F);
        assertTrue(ticks.subList(from, ticks.size()).stream().allMatch(t -> t.outcome() == MovementTracker.Outcome.UNTRACKED),
                String.valueOf(ticks.subList(from, ticks.size())));
    }

    /** The player's own entity data, as natural regeneration sends it ({@code LivingEntity.DATA_HEALTH_ID}), with {@code more} after it; handled before the next tick. */
    private void healthData(float health, ClientboundPacket.SetEntityData.DataEntry... more) {
        List<ClientboundPacket.SetEntityData.DataEntry> entries = new ArrayList<>();
        entries.add(new ClientboundPacket.SetEntityData.DataEntry(9, ClientboundPacket.SetEntityData.Kind.FLOAT, Float.floatToRawIntBits(health)));
        entries.addAll(List.of(more));
        out(new ClientboundPacket.SetEntityData(SELF, entries, 0));
        sync();
    }

    @Test
    void aLostPlayerStandingStillWhileItsHealthRegeneratesIsAnchored() throws Exception {
        loseWithAFinding();
        int from = ticks.size();
        for (int i = 0; i < 6; i++) {
            healthData(10.0F + i);
            ticks(10, NONE, 30.0F);
        }
        List<MovementTracker.Tick> still = ticks.subList(from, ticks.size());
        assertTrue(still.stream().anyMatch(t -> "anchored: standing still".equals(t.reason())), String.valueOf(still));
        walkAround();
        assertEquals(List.of(), evidence);
        List<MovementTracker.Tick> after = ticks.subList(from, ticks.size());
        assertTrue(after.stream().noneMatch(t -> t.outcome() == MovementTracker.Outcome.UNEXPLAINED || t.outcome() == MovementTracker.Outcome.NO_CLAIM),
                String.valueOf(after));
    }

    @Test
    void aLostPlayerStandingStillThroughOtherEntityDataIsNotAnchored() throws Exception {
        loseWithAFinding();
        int from = ticks.size();
        for (int i = 0; i < 6; i++) {
            // the living flags with it (DATA_LIVING_ENTITY_FLAGS: an item in use)
            healthData(10.0F + i, new ClientboundPacket.SetEntityData.DataEntry(8, ClientboundPacket.SetEntityData.Kind.BYTE, 1));
            ticks(10, NONE, 30.0F);
        }
        for (int i = 0; i < 6; i++) {
            healthData(0.0F); // LivingEntity.isImmobile: a dying player is held still
            ticks(10, NONE, 30.0F);
        }
        assertTrue(ticks.subList(from, ticks.size()).stream().allMatch(t -> t.outcome() == MovementTracker.Outcome.UNTRACKED),
                String.valueOf(ticks.subList(from, ticks.size())));
    }

    @Test
    void aTeamThatNeverCollidesKeepsThePlayerFromBeingPushed() throws Exception {
        out(new ClientboundPacket.SetPlayerTeam("calm", ClientboundPacket.SetPlayerTeam.ADD, "NEVER", List.of("me")));
        sync();
        pushedByVillagers = false; // EntitySelector.pushableBy: the player's rule is NEVER
        ticks(5, NONE, 30.0F);
        villager(100, 0.9, 64.0, 0.6);
        ticks(20, NONE, 30.0F);
        walkAround();
        assertEquals(List.of(), evidence);
        assertEquals(0, count(MovementTracker.Outcome.UNEXPLAINED) + count(MovementTracker.Outcome.NO_CLAIM), String.valueOf(ticks));
    }

    @Test
    void aTeamChangeTheClientMayNotHaveHandledEndsTheClaimOnlyWhereItDecides() throws Exception {
        ticks(5, NONE, 30.0F);
        out(new ClientboundPacket.SetPlayerTeam("calm", ClientboundPacket.SetPlayerTeam.ADD, "NEVER", List.of("me")));
        int unanswered = ping(); // not answered yet: the client may have handled the team or not
        ticks(3, NONE, 30.0F);
        assertEquals(0, count(MovementTracker.Outcome.NO_CLAIM), "no entity near: the teams decide nothing");
        acknowledge(unanswered);
        out(new ClientboundPacket.SetPlayerTeam("calm", ClientboundPacket.SetPlayerTeam.LEAVE, null, List.of("me")));
        sync();
        villager(100, 0.9, 64.0, 0.6);
        ticks(2, NONE, 30.0F); // pushed
        out(new ClientboundPacket.SetPlayerTeam("calm", ClientboundPacket.SetPlayerTeam.JOIN, null, List.of("me")));
        unanswered = ping();
        pushedByVillagers = false; // the client did handle it
        ticks(2, NONE, 30.0F);
        // the push at the end of the player's tick may or may not land: the next tick starts untracked
        assertTrue(ticks.stream().anyMatch(t -> t.outcome() == MovementTracker.Outcome.UNTRACKED && t.reason().contains("teams")), String.valueOf(ticks));
        acknowledge(unanswered);
        assertEquals(List.of(), evidence);
    }

    @Test
    void aBlockBelowThatMayStillChangeIsFollowedWhereEachStateMovesThePlayerAlike() throws Exception {
        BlockPosition below = new BlockPosition(0, 63, 0);
        out(new ClientboundPacket.BlockUpdate(below, STATES.firstStateOf("minecraft:dirt")));
        sync();
        ticks(5, NONE, 30.0F);
        int from = ticks.size();
        // grass spreads to the dirt below the player: the client may hold either while the change is in flight
        out(new ClientboundPacket.BlockUpdate(below, STATES.firstStateOf("minecraft:grass_block")));
        int unanswered = ping();
        ticks(10, NONE, 30.0F);
        acknowledge(unanswered);
        ticks(5, NONE, 30.0F);
        assertTrue(ticks.subList(from, ticks.size()).stream().allMatch(t -> t.outcome() == MovementTracker.Outcome.EXPLAINED),
                String.valueOf(ticks.subList(from, ticks.size())));
        // a change that would let the player fall: no claim while the client may not hold it
        out(new ClientboundPacket.BlockUpdate(below, AIR));
        ping();
        ticks(2, NONE, 30.0F);
        assertTrue(ticks.subList(ticks.size() - 2, ticks.size()).stream()
                .allMatch(t -> t.outcome() != MovementTracker.Outcome.EXPLAINED
                        && (t.reason().contains("unknown block at 0 63 0") || t.reason().contains("unknown block at BlockPos[x=0, y=63, z=0]"))),
                String.valueOf(ticks));
        assertEquals(List.of(), evidence);
    }

    @Test
    void wadingSwimmingAndSinkingInAPoolAreFollowed() throws Exception {
        int water = STATES.firstStateOf("minecraft:water"); // level=0: a source
        for (int x = 1; x <= 8; x++) {
            for (int z = -2; z <= 2; z++) {
                for (int y = 61; y <= 63; y++) {
                    place(x, y, z, water);
                }
            }
        }
        ticks(5, NONE, -90.0F);
        int from = ticks.size();
        ticks(20, FORWARD, -90.0F); // walks east into the pool and sinks
        ticks(15, SPRINT, -90.0F); // under water: swims
        ticks(10, new PlayerState.Keys(false, false, false, false, true, false, false), -90.0F); // rises
        ticks(10, new PlayerState.Keys(false, false, false, false, false, true, false), -90.0F); // sinks with shift
        assertTrue(player.eyeInWater() || player.y() < 64.0, String.valueOf(player));
        assertEquals(List.of(), evidence, String.valueOf(ticks.subList(from, ticks.size())));
        assertTrue(ticks.subList(from, ticks.size()).stream().allMatch(t -> t.outcome() == MovementTracker.Outcome.EXPLAINED),
                String.valueOf(ticks.subList(from, ticks.size())));
        // floating in place without the water's pull
        tick(NONE, -90.0F, 0.0F, new Vec3d(0.0, 0.03, 0.0));
        assertEquals(1, evidence.size(), String.valueOf(ticks.subList(ticks.size() - 3, ticks.size())));
    }

    @Test
    void walkingAgainstALavaCurrentAndStandingInItAreFollowed() throws Exception {
        // a channel one block wide in the ground (z 0), its source at x 2 flooding three blocks east, as the slow lava of
        // the overworld does
        int[] lava = new int[4];
        for (int s = STATES.firstStateOf("minecraft:lava"); STATES.block(s).equals("minecraft:lava"); s++) {
            for (int i = 0; i < 4; i++) {
                lava[i] = STATES.properties(s).equals("level=" + 2 * i) ? s : lava[i];
            }
        }
        for (int i = 0; i < 4; i++) {
            place(2 + i, 63, 0, lava[i]);
        }
        place(6, 63, 0, AIR);
        teleport(7.5, 64.0, 0.5, 90.0F, 0.0F);
        ticks(5, NONE, 90.0F);
        int from = ticks.size();
        ticks(40, FORWARD, 90.0F); // west into the channel, against the current
        double reached = player.x();
        ticks(20, NONE, 90.0F); // carried back east
        assertTrue(player.y() < 64.0 && reached < 5.0 && player.x() > reached, String.valueOf(player));
        assertEquals(List.of(), evidence, String.valueOf(ticks.subList(from, ticks.size())));
        assertTrue(ticks.subList(from, ticks.size()).stream().allMatch(t -> t.outcome() == MovementTracker.Outcome.EXPLAINED),
                String.valueOf(ticks.subList(from, ticks.size())));
        // standing in the current as if it did not push
        teleport(3.5, 63.0, 0.5, 90.0F, 0.0F);
        ticks(5, NONE, 90.0F);
        tick(NONE, 90.0F, 0.0F, new Vec3d(-0.002, 0.0, 0.0));
        assertEquals(1, evidence.size(), String.valueOf(ticks.subList(ticks.size() - 3, ticks.size())));
    }

    @Test
    void cobwebsBerryBushesAndABubbleColumnAreFollowed() throws Exception {
        int web = STATES.firstStateOf("minecraft:cobweb");
        int bush = STATES.firstStateOf("minecraft:sweet_berry_bush"); // age=0
        int column = -1;
        for (int s = STATES.firstStateOf("minecraft:bubble_column"); STATES.block(s).equals("minecraft:bubble_column"); s++) {
            column = STATES.properties(s).equals("drag=false") ? s : column;
        }
        for (int z = -1; z <= 1; z++) {
            place(3, 64, z, web);
            place(3, 65, z, web);
            place(7, 64, z, bush);
        }
        // a shaft four deep in the ground (x 12, z 0), rising over soul sand
        place(12, 59, 0, STATES.firstStateOf("minecraft:soul_sand"));
        for (int y = 60; y <= 63; y++) {
            place(12, y, 0, column);
        }
        ticks(5, NONE, -90.0F);
        int from = ticks.size();
        boolean held = false;
        for (int i = 0; i < 120; i++) { // walks east through the cobwebs, then the bushes
            tick(FORWARD, -90.0F, 0.0F, Vec3d.ZERO);
            held |= player.stuckSpeedMultiplier().lengthSqr() > 0.0;
        }
        assertTrue(held && player.x() > 8.0, String.valueOf(player));
        teleport(12.5, 60.0, 0.5, -90.0F, 0.0F);
        double top = 0.0;
        for (int i = 0; i < 40; i++) { // the column lifts the player out of its open top; it falls back in
            tick(NONE, -90.0F, 0.0F, Vec3d.ZERO);
            top = Math.max(top, player.y());
        }
        assertTrue(top > 64.5, String.valueOf(top));
        assertEquals(List.of(), evidence, String.valueOf(ticks.subList(from, ticks.size())));
        assertTrue(ticks.subList(from, ticks.size()).stream().allMatch(t -> t.outcome() == MovementTracker.Outcome.EXPLAINED),
                String.valueOf(ticks.subList(from, ticks.size())));
        // walking through a cobweb as if it were not there
        teleport(2.5, 64.0, 0.5, -90.0F, 0.0F);
        ticks(5, FORWARD, -90.0F);
        tick(FORWARD, -90.0F, 0.0F, new Vec3d(0.1, 0.0, 0.0));
        assertEquals(1, evidence.size(), String.valueOf(ticks.subList(ticks.size() - 3, ticks.size())));
    }

    @Test
    void aGlideFromHighUpIsFollowedToItsLanding() throws Exception {
        int from = ticks.size();
        glide(4.0F, i -> 10.0F);
        glide(-6.5F, i -> i % 50 < 30 ? 40.0F : -25.0F); // diving and pulling up
        assertEquals(List.of(), evidence);
        assertTrue(ticks.subList(from, ticks.size()).stream().allMatch(t -> t.outcome() == MovementTracker.Outcome.EXPLAINED),
                String.valueOf(ticks.subList(from, ticks.size())));
    }

    @Test
    void glidingFurtherThanTheGlideCarriesIsAFinding() throws Exception {
        startGlide();
        ticks(20, NONE, -90.0F);
        tick(NONE, -90.0F, 10.0F, new Vec3d(0.03, 0.0, 0.0));
        assertEquals(1, evidence.size(), String.valueOf(ticks.subList(ticks.size() - 3, ticks.size())));
    }

    @Test
    void aGlideStartTheClientCouldNotMakeIsAFinding() throws Exception {
        ticks(5, NONE, 30.0F);
        keybinds.add(new ServerboundPacket.PlayerCommand(SELF, ServerboundPacket.PlayerCommand.Action.START_FALL_FLYING, 0)); // on the ground
        tick(NONE, 30.0F, 0.0F, Vec3d.ZERO);
        assertEquals(1, evidence.size(), String.valueOf(ticks.subList(ticks.size() - 2, ticks.size())));
    }

    @Test
    void aGlideWithoutItsStartIsAFinding() throws Exception {
        elytra = true;
        teleport(0.5, 100.0, 16.5, -90.0F, 0.0F);
        ticks(5, NONE, -90.0F);
        sendsGlideStart = false; // it glides, but the server is not told
        tick(JUMP, -90.0F, 10.0F, Vec3d.ZERO);
        ticks(3, NONE, -90.0F);
        assertTrue(!evidence.isEmpty(), String.valueOf(ticks.subList(ticks.size() - 4, ticks.size())));
    }

    /**
     * The server adds a firework rocket attached to the gliding player and the client ticks with it before the ping
     * after it is answered (whether it already holds it is not known), then without it; the glide turns down to the
     * ground. Returns the yaw.
     */
    private float boostedGlide() throws Colliders.Unknown {
        rocket(50, SELF); // not answered for yet
        float yaw = -90.0F;
        tick(NONE, yaw -= 9.0F, 10.0F, Vec3d.ZERO); // the client had not processed it: no boost
        sync();
        rockets = 1;
        for (int i = 0; i < 6; i++) {
            tick(NONE, yaw -= 9.0F, 10.0F, Vec3d.ZERO); // a tight turn keeps the fast glide over the loaded chunks
        }
        out(new ClientboundPacket.RemoveEntities(new int[] {50}));
        sync();
        rockets = 0;
        for (int i = 0; i < 400 && !player.onGround(); i++) {
            tick(NONE, yaw -= 9.0F, 10.0F, Vec3d.ZERO);
        }
        assertTrue(player.onGround() && player.fallFlying(), String.valueOf(player));
        return yaw;
    }

    @Test
    void aFireworkRocketTheClientMayNotHoldYetEndsTheClaimUntilThePlayerStandsAgain() throws Exception {
        startGlide();
        ticks(10, NONE, -90.0F);
        int boosted = ticks.size();
        float yaw = boostedGlide();
        land(yaw);
        assertEquals(List.of(), evidence, String.valueOf(ticks.subList(boosted, boosted + 12)));
        // the player's own tick is explained; what the rocket did after it is not known, and the next ticks are not followed
        assertEquals(MovementTracker.Outcome.EXPLAINED, ticks.get(boosted).outcome(), String.valueOf(ticks.get(boosted)));
        assertEquals(0, ticks.get(boosted).hypotheses());
        assertTrue(ticks.subList(boosted + 1, ticks.size()).stream().allMatch(t -> t.outcome() == MovementTracker.Outcome.UNTRACKED
                && t.reason().startsWith("a firework rocket may boost the gliding player")), String.valueOf(ticks.subList(boosted, ticks.size())));
        // standing still after the server ended the glide, it is tracked again
        int anchoredAt = ticks.size();
        ticks(40, NONE, yaw);
        ticks(10, SPRINT_JUMP, yaw);
        assertTrue(ticks.subList(ticks.size() - 10, ticks.size()).stream().allMatch(t -> t.outcome() == MovementTracker.Outcome.EXPLAINED),
                String.valueOf(ticks.subList(anchoredAt, ticks.size())));
        tick(SPRINT_JUMP, yaw, 0.0F, new Vec3d(0.05, 0.0, 0.0));
        assertEquals(1, evidence.size());
    }

    @Test
    void fireworkRocketBoostsAreFollowedOneByOne() throws Exception {
        startGlide();
        ticks(5, NONE, -90.0F);
        int from = ticks.size();
        rocket(50, SELF);
        sync();
        rockets = 1;
        float yaw = -90.0F;
        for (int i = 0; i < 6; i++) {
            tick(NONE, yaw -= 9.0F, -10.0F, Vec3d.ZERO); // boosted upward along the look, turning tight
        }
        rocket(51, SELF); // a second one: both boost each tick
        sync();
        rockets = 2;
        for (int i = 0; i < 4; i++) {
            tick(NONE, yaw -= 9.0F, 5.0F, Vec3d.ZERO);
        }
        out(new ClientboundPacket.RemoveEntities(new int[] {51}));
        sync();
        rockets = 1;
        for (int i = 0; i < 400 && !player.onGround(); i++) {
            tick(NONE, yaw -= 9.0F, 25.0F, Vec3d.ZERO); // the other one boosts it down to the ground
        }
        land(yaw); // once the server ended the glide, the rocket still attached boosts nothing
        out(new ClientboundPacket.RemoveEntities(new int[] {50}));
        sync();
        rockets = 0;
        ticks(5, FORWARD, yaw);
        assertEquals(List.of(), evidence);
        assertTrue(ticks.subList(from, ticks.size()).stream().allMatch(t -> t.outcome() == MovementTracker.Outcome.EXPLAINED),
                String.valueOf(ticks.subList(from, ticks.size())));
    }

    @Test
    void aBoostWithoutARocketIsAFinding() throws Exception {
        startGlide();
        ticks(5, NONE, -90.0F);
        rockets = 1; // the client boosts itself: no rocket was added
        ticks(2, NONE, -90.0F);
        rockets = 0;
        ticks(2, NONE, -90.0F);
        assertTrue(!evidence.isEmpty(), String.valueOf(ticks.subList(ticks.size() - 4, ticks.size())));
    }

    @Test
    void aRocketAttachedToAnotherEntityDoesNotBoostThePlayer() throws Exception {
        startGlide();
        ticks(5, NONE, -90.0F);
        int from = ticks.size();
        villager(60, 30.0, 64.0, 30.0);
        rocket(50, 60); // boosting another entity, flying alongside
        rocket(51, -1); // and one shot by a crossbow (not attached)
        sync();
        for (int i = 0; i < 400 && !player.onGround(); i++) {
            tick(NONE, -90.0F + i * 3.0F, 10.0F, Vec3d.ZERO);
        }
        assertEquals(List.of(), evidence);
        assertTrue(ticks.subList(from, ticks.size()).stream().allMatch(t -> t.outcome() == MovementTracker.Outcome.EXPLAINED),
                String.valueOf(ticks.subList(from, ticks.size())));
        rockets = 1; // the client boosts itself by another's rocket
        tick(NONE, 0.0F, 10.0F, Vec3d.ZERO);
        tick(NONE, 0.0F, 10.0F, Vec3d.ZERO);
        assertTrue(!evidence.isEmpty(), String.valueOf(ticks.subList(ticks.size() - 2, ticks.size())));
    }

    /** A strip of powder snow in the ground's top layer (y 63), x 2 to 5, z -1 to 1: stone below, stone east of it. */
    private void powderSnowStrip() {
        int snow = STATES.firstStateOf("minecraft:powder_snow");
        for (int x = 2; x <= 5; x++) {
            for (int z = -1; z <= 1; z++) {
                place(x, 63, z, snow);
            }
        }
    }

    @Test
    void withoutBootsThePlayerSinksIntoPowderSnowAndStaysIn() throws Exception {
        powderSnowStrip();
        ticks(5, NONE, -90.0F);
        int from = ticks.size();
        boolean in = false;
        double lowest = Double.MAX_VALUE;
        for (int i = 0; i < 70; i++) { // walks east into it, held back, against the stone at x 6
            tick(FORWARD, -90.0F, 0.0F, Vec3d.ZERO);
            in |= player.inPowderSnow();
            lowest = Math.min(lowest, player.y());
        }
        assertTrue(in && lowest < 63.5 && player.horizontalCollision(), String.valueOf(player));
        double highest = 0.0;
        for (int i = 0; i < 30; i++) { // jumping against the stone: held, no step up the whole block, no climbing without boots
            tick(SPRINT_JUMP, -90.0F, 0.0F, Vec3d.ZERO);
            highest = Math.max(highest, player.y());
        }
        assertTrue(player.x() < 6.0 && highest > 63.5 && highest < 64.0, player + " " + highest);
        assertEquals(List.of(), evidence);
        assertTrue(ticks.subList(from, ticks.size()).stream().allMatch(t -> t.outcome() == MovementTracker.Outcome.EXPLAINED),
                String.valueOf(ticks.subList(from, ticks.size())));
    }

    @Test
    void leatherBootsWalkOnPowderSnowSinkWhenDescendingAndClimbOut() throws Exception {
        powderSnowStrip();
        wear("minecraft:leather_boots");
        ticks(5, NONE, -90.0F);
        int from = ticks.size();
        for (int i = 0; i < 15; i++) { // on top of it: the full block holds the player up
            tick(FORWARD, -90.0F, 0.0F, Vec3d.ZERO);
            assertEquals(64.0, player.y(), String.valueOf(player));
        }
        assertTrue(player.x() > 3.0 && player.x() < 4.5 && !player.inPowderSnow(), String.valueOf(player));
        PlayerState.Keys sneak = new PlayerState.Keys(false, false, false, false, false, true, false);
        ticks(20, sneak, -90.0F); // descending: no shape, in it
        assertTrue(player.y() < 63.5 && player.inPowderSnow(), String.valueOf(player));
        boolean climbed = false;
        for (int i = 0; i < 60 && player.y() < 64.0; i++) { // against the stone at x 6: climbing out, 0.2 a tick
            tick(FORWARD, -90.0F, 0.0F, Vec3d.ZERO);
            climbed |= player.deltaMovement().y() > 0.0 && !player.onGround();
        }
        ticks(10, FORWARD, -90.0F);
        assertTrue(climbed && player.x() > 6.0 && player.y() == 64.0, String.valueOf(player));
        assertEquals(List.of(), evidence);
        assertTrue(ticks.subList(from, ticks.size()).stream().allMatch(t -> t.outcome() == MovementTracker.Outcome.EXPLAINED),
                String.valueOf(ticks.subList(from, ticks.size())));
    }

    @Test
    void aFallOfMoreThan2Point5LandsOnPowderSnowsSlabThenSinks() throws Exception {
        powderSnowStrip();
        teleport(3.5, 70.0, 0.5, -90.0F, 0.0F);
        int from = ticks.size();
        boolean slab = false;
        for (int i = 0; i < 40; i++) {
            tick(NONE, -90.0F, 0.0F, Vec3d.ZERO);
            slab |= player.onGround() && player.y() == 63.0 + (double) 0.9F;
        }
        assertTrue(slab, "it landed on the falling shape");
        assertTrue(player.y() < 63.5 && player.inPowderSnow(), String.valueOf(player));
        assertEquals(List.of(), evidence);
        assertTrue(ticks.subList(from, ticks.size()).stream().allMatch(t -> t.outcome() == MovementTracker.Outcome.EXPLAINED),
                String.valueOf(ticks.subList(from, ticks.size())));
    }

    @Test
    void freezingInPowderSnowIsFollowedThroughItsSpeed() throws Exception {
        powderSnowStrip();
        teleport(2.5, 63.0, 0.5, -90.0F, 0.0F);
        ticks(5, NONE, -90.0F);
        int from = ticks.size();
        for (int frozen = 1; frozen <= 60; frozen++) {
            // the server's tick: FREEZE counts the ticks frozen (synched data), then tryAddFrost's modifier, -0.05F of the part frozen
            out(new ClientboundPacket.SetEntityData(SELF, List.of(new ClientboundPacket.SetEntityData.DataEntry(7,
                    ClientboundPacket.SetEntityData.Kind.INT, frozen)), 0));
            serverModifiers.removeIf(m -> m.id().equals("minecraft:powder_snow"));
            serverModifiers.add(new ClientboundPacket.UpdateAttributes.Modifier("minecraft:powder_snow", -0.05F * ((float) frozen / 140.0F),
                    ClientboundPacket.UpdateAttributes.Operation.ADD_VALUE));
            sendSpeed(true);
            tick(frozen < 30 ? NONE : FORWARD, -90.0F, 0.0F, Vec3d.ZERO);
        }
        assertTrue(player.inPowderSnow() && player.x() > 2.6, String.valueOf(player));
        assertEquals(List.of(), evidence);
        assertTrue(ticks.subList(from, ticks.size()).stream().allMatch(t -> t.outcome() == MovementTracker.Outcome.EXPLAINED),
                String.valueOf(ticks.subList(from, ticks.size())));
    }

    @Test
    void walkingOnPowderSnowWithoutBootsIsAFinding() throws Exception {
        powderSnowStrip();
        leatherBoots = true; // the client walks on it as if it wore boots: it wears none
        ticks(5, NONE, -90.0F);
        ticks(12, FORWARD, -90.0F);
        assertEquals(64.0, player.y(), String.valueOf(player));
        assertTrue(!evidence.isEmpty(), String.valueOf(ticks));
    }

    @Test
    void movingThroughPowderSnowAtFullSpeedIsAFinding() throws Exception {
        powderSnowStrip();
        teleport(2.5, 63.0, 0.5, -90.0F, 0.0F); // in it
        ticks(5, NONE, -90.0F);
        assertTrue(player.inPowderSnow(), String.valueOf(player));
        ticks(3, FORWARD, -90.0F);
        assertEquals(List.of(), evidence);
        tick(FORWARD, -90.0F, 0.0F, new Vec3d(0.03, 0.0, 0.0)); // not held back
        assertEquals(1, evidence.size(), String.valueOf(ticks.subList(ticks.size() - 3, ticks.size())));
    }

    @Test
    void bootsNotKnownEndTheClaimOnlyOnPowderSnow() throws Exception {
        powderSnowStrip();
        hold("minecraft:leather_boots", null);
        ticks(5, NONE, -90.0F);
        keybinds.add(useItem(Hand.MAIN_HAND)); // Equippable.swapWithEquipmentSlot: on, but the replica does not follow the swap
        leatherBoots = true;
        tick(NONE, -90.0F, 0.0F, Vec3d.ZERO);
        out(new ClientboundPacket.ContainerSetSlot(0, 2, 36, Stack.EMPTY)); // the server resends the hand, not the feet
        sync();
        ticks(45, NONE, 90.0F); // anchored again where it stands (at a position reminder like the last)
        ticks(5, FORWARD, 90.0F); // west, away from the snow: claimed
        assertTrue(ticks.subList(ticks.size() - 4, ticks.size()).stream().allMatch(t -> t.outcome() == MovementTracker.Outcome.EXPLAINED),
                String.valueOf(ticks));
        teleport(3.5, 64.0, 0.5, -90.0F, 0.0F); // standing over it: the boots decide
        ticks(5, NONE, -90.0F);
        assertEquals(List.of(), evidence);
        assertTrue(ticks.stream().anyMatch(t -> t.reason() != null && t.reason().contains("boots")), String.valueOf(ticks));
    }

    @Test
    void walkingIntoTheWorldBorderStopsAtItAndIsFollowed() throws Exception {
        staticBorder(-7.0, 0.5, 20.0); // its east side at x 3
        ticks(5, NONE, -90.0F);
        ticks(30, FORWARD, -90.0F);
        assertTrue(player.horizontalCollision() && player.x() > 2.69 && player.x() < 2.7 + 1.0E-9, String.valueOf(player));
        assertEquals(List.of(), evidence);
        assertEquals(0, count(MovementTracker.Outcome.UNEXPLAINED), String.valueOf(ticks));
        assertEquals(0, count(MovementTracker.Outcome.NO_CLAIM), String.valueOf(ticks));
    }

    @Test
    void walkingThroughTheWorldBorderIsAFinding() throws Exception {
        staticBorder(-7.0, 0.5, 20.0);
        border = null; // the client ignores it
        ticks(5, NONE, -90.0F);
        ticks(30, FORWARD, -90.0F);
        assertTrue(player.x() > 3.0, String.valueOf(player));
        assertTrue(!evidence.isEmpty(), String.valueOf(ticks));
    }

    @Test
    void aShrinkingWorldBorderIsFollowedStepByStep() throws Exception {
        lerpingBorder(-7.0, 0.5, 30.0, 4.0, 40L); // its east side from x 8 to -5 over two seconds, through the player
        ticks(60, FORWARD, -90.0F); // walking into it as it comes, then out of it once it passed
        assertTrue(player.x() > 3.0, String.valueOf(player));
        assertEquals(List.of(), evidence);
        assertEquals(0, count(MovementTracker.Outcome.UNEXPLAINED), String.valueOf(ticks));
        assertEquals(0, count(MovementTracker.Outcome.NO_CLAIM), String.valueOf(ticks));
    }

    @Test
    void aGrowingWorldBorderTheClientStopsAtIsFollowed() throws Exception {
        lerpingBorder(-7.0, 0.5, 18.0, 22.0, 100L); // its east side from x 2 to 4 over five seconds, ahead of the player
        ticks(80, FORWARD, -90.0F); // pressed against it as it moves: its shape's side is the whole block beyond, 2, 3, then 4
        assertTrue(player.horizontalCollision() && Math.abs(player.x() - 3.7) < 1.0E-6, String.valueOf(player)); // half of 0.6F short of x 4
        assertEquals(List.of(), evidence);
        assertEquals(0, count(MovementTracker.Outcome.UNEXPLAINED), String.valueOf(ticks));
        assertEquals(0, count(MovementTracker.Outcome.NO_CLAIM), String.valueOf(ticks));
    }

    @Test
    void aBorderOneStepAheadOfTheClientsIsAFinding() throws Exception {
        borderAhead = true; // its side passes x 2 after the first step, a tick before the client's does
        lerpingBorder(-7.0, 0.5, 18.0, 22.0, 100L);
        ticks(80, FORWARD, -90.0F);
        assertTrue(!evidence.isEmpty(), String.valueOf(ticks));
    }

    @Test
    void aBorderPassingThroughThePlayerKeepsItCrouching() throws Exception {
        PlayerState.Keys sneak = new PlayerState.Keys(false, false, false, false, false, true, false);
        lerpingBorder(-7.0, 0.5, 30.0, 4.0, 400L); // its east side from x 8 to -5 over 20 seconds
        ticks(252, sneak, 90.0F); // crouching until the side's whole block (0) is inside the box, the player still close
        int from = ticks.size();
        boolean keptCrouching = false;
        for (int i = 0; i < 20; i++) {
            tick(FORWARD, 90.0F, 0.0F, Vec3d.ZERO); // walking west without shift: standing needs room the border takes
            keptCrouching |= player.pose() == PlayerState.Pose.CROUCHING;
        }
        assertTrue(keptCrouching, "the border kept the client crouching");
        assertEquals(PlayerState.Pose.STANDING, player.pose());
        assertEquals(List.of(), evidence);
        assertTrue(ticks.subList(from, ticks.size()).stream().allMatch(t -> t.outcome() == MovementTracker.Outcome.EXPLAINED),
                String.valueOf(ticks.subList(from, ticks.size())));
    }

    @Test
    void aLerpingBorderWhileTheLevelMayBeFrozenEndsTheClaimNearIt() throws Exception {
        out(new ClientboundPacket.TickingState(20.0F, true));
        out(new ClientboundPacket.TickingStep(100)); // stepping: the level may or may not run normally in a tick
        sync();
        lerpingBorder(-7.0, 0.5, 30.0, 4.0, 40L);
        ticks(10, NONE, -90.0F);
        assertEquals(List.of(), evidence);
        assertTrue(ticks.stream().anyMatch(t -> "near a world border not known exactly".equals(t.reason())), String.valueOf(ticks));
    }

    @Test
    void aPlayerThatMayStillGlideIsNotAnchoredWhereItStandsStill() throws Exception {
        startGlide();
        ticks(10, NONE, -90.0F);
        float yaw = boostedGlide();
        teleport(0.5, 64.0, 0.5, yaw, 90.0F); // the server stops the slide; the glide goes on
        assertTrue(player.fallFlying());
        int still = ticks.size();
        for (int i = 0; i < 40; i++) {
            tick(NONE, yaw, 90.0F, Vec3d.ZERO); // looking straight down, the glide does not move it
        }
        for (int i = 0; i < 10; i++) {
            tick(NONE, yaw, 0.0F, Vec3d.ZERO); // looking ahead, it slides on
        }
        assertTrue(player.fallFlying() && Math.abs(player.x() - 0.5) + Math.abs(player.z() - 0.5) > 0.01, String.valueOf(player));
        assertEquals(List.of(), evidence, String.valueOf(ticks.subList(still, ticks.size())));
        assertTrue(ticks.subList(still, ticks.size()).stream().allMatch(t -> t.outcome() == MovementTracker.Outcome.UNTRACKED),
                String.valueOf(ticks.subList(still, ticks.size())));
        land(yaw);
        ticks(40, NONE, yaw);
        ticks(10, SPRINT_JUMP, yaw);
        assertTrue(ticks.subList(ticks.size() - 10, ticks.size()).stream().allMatch(t -> t.outcome() == MovementTracker.Outcome.EXPLAINED),
                String.valueOf(ticks.subList(ticks.size() - 60, ticks.size())));
        assertEquals(List.of(), evidence);
    }

    @ParameterizedTest
    @EnumSource(PlatformCos.class)
    void aGlideOnEveryPlatformIsFollowed(PlatformCos cpu) throws Exception {
        platform = cpu; // Math.cos is the client's CPU's intrinsic, the same all session
        int from = ticks.size();
        glide(4.0F, i -> 34.2F); // x86_64's cosine is not the others' here
        glide(-6.5F, i -> i % 50 < 30 ? 62.7F : -25.05F); // aarch64's is not here
        assertEquals(List.of(), evidence);
        assertTrue(ticks.subList(from, ticks.size()).stream().allMatch(t -> t.outcome() == MovementTracker.Outcome.EXPLAINED),
                String.valueOf(ticks.subList(from, ticks.size())));
    }

    @Test
    void decodedCooldownExpiresAndResumesBlockPlacement() throws Exception {
        holdStone(64);
        ticks(3, NONE, 0.0F, 90.0F);
        out(new ClientboundPacket.Cooldown("minecraft:stone", 3));
        sync();
        // While active, cooldown causes a conservative NO_CLAIM on block use (zero FP).
        int duringStart = ticks.size();
        tick(NONE, 0.0F, 90.0F, Vec3d.ZERO); // remaining 3 -> 2
        // Wait remaining 2 ticks so cooldown expires cleanly.
        ticks(2, NONE, 0.0F, 90.0F); // 2 -> 1 -> 0
        assertEquals(0, evidence.size());
        // Once expired, block placement resumes with full EXPLAINED claim!
        int towerStart = ticks.size();
        tower(2, 3, 0.0);
        List<MovementTracker.Tick> after = ticks.subList(towerStart, ticks.size());
        assertTrue(after.stream().allMatch(t -> t.outcome() == MovementTracker.Outcome.EXPLAINED), String.valueOf(after));
        assertEquals(List.of(), evidence);
    }

    @Test
    void dismountWithPositionTeleportReanchorsImmediately() throws Exception {
        ticks(5, NONE, 30.0F);
        boatOnGround(6.5, 6.5);
        mount(6.5, 6.5);
        for (int i = 0; i < 10; i++) {
            rideTick(FORWARD, Vec3d.ZERO);
        }
        // Dismount onto solid flat grass without waiting 12 keyless ticks, immediately walking forward.
        out(new ClientboundPacket.SetPassengers(BOAT, new int[] {}));
        out(new ClientboundPacket.RemoveEntities(new int[] {BOAT}));
        player = new PlayerState(10.5, 64.0, 10.5, Vec3d.ZERO, 0.0F, 0.0F, true, false, false, true, true, 0.0,
                false, false, false, PlayerState.Pose.STANDING, NONE, 0, 0, 0, null, false, Vec3d.ZERO,
                false, false, false, false, null, 0);
        teleport(10.5, 64.0, 10.5, 0.0F, 0.0F);
        int dismountIdx = ticks.size();
        ticks(5, FORWARD, 0.0F);
        List<MovementTracker.Tick> post = ticks.subList(dismountIdx, ticks.size());
        assertTrue(post.stream().anyMatch(t -> "anchored: dismounted".equals(t.reason())), String.valueOf(post));
        assertEquals(MovementTracker.Outcome.EXPLAINED, post.getLast().outcome(), String.valueOf(post));
        assertEquals(List.of(), evidence);
        // And an immediate cheat right after dismount re-anchoring is caught.
        tick(FORWARD, 0.0F, 0.0F, new Vec3d(0.0, 0.25, 0.0));
        assertTrue(count(MovementTracker.Outcome.UNEXPLAINED) >= 1, String.valueOf(ticks.subList(dismountIdx, ticks.size())));
    }

    /**
     * Paper's dismount ({@code LivingEntity.dismountVehicle}): the passengers' list, then a teleport that keeps the rotation
     * and the motion ({@code Y_ROT}, {@code X_ROT}, {@code DELTA_*}, {@code ROTATE_DELTA}, all by nothing), so the first
     * tick on foot starts from the motion the passenger's last tick left; that tick sent its rotation without taking it as
     * the last one sent. {@code beforeTeleport} reaches the client between the last ride tick and the teleport.
     */
    private void dismountKeepingMotion(double x, double y, double z, ClientboundPacket beforeTeleport, Vec3d motion) {
        out(new ClientboundPacket.SetPassengers(BOAT, new int[] {}));
        if (beforeTeleport != null) {
            out(beforeTeleport);
        }
        int id = ++teleportId;
        out(new ClientboundPacket.PlayerPosition(id, new Vec3d(x, y, z), Vec3d.ZERO, 0.0F, 0.0F, Set.of(RelativeFlag.Y_ROT, RelativeFlag.X_ROT,
                RelativeFlag.DELTA_X, RelativeFlag.DELTA_Y, RelativeFlag.DELTA_Z, RelativeFlag.ROTATE_DELTA)));
        out(new ClientboundPacket.RemoveEntities(new int[] {BOAT}));
        sync();
        player = new PlayerState(x, y, z, motion, 30.0F, 0.0F, false, false, false, false, false, 0.0,
                false, false, false, PlayerState.Pose.STANDING, NONE, 0, 0, 0, null, false, Vec3d.ZERO,
                false, false, false, false, null, 0);
        in(new ServerboundPacket.AcceptTeleportation(id));
        in(new ServerboundPacket.MovePlayer(x, y, z, 30.0F, 0.0F, true, true, false, false)); // handleMovePlayer's reply
    }

    @Test
    void aDismountKeepingThePassengersMotionReanchorsAtOnce() throws Exception {
        ticks(5, NONE, 30.0F);
        boatOnGround(6.5, 6.5);
        mount(6.5, 6.5);
        for (int i = 0; i < 10; i++) {
            rideTick(FORWARD, Vec3d.ZERO);
        }
        // the passenger's own tick (Entity.rideTick, LivingEntity.travelInAir, not on the ground): from rest, the rider's
        // forward key at 0.98F (LocalPlayer.modifyInput) at the flying speed 0.02F, then gravity, friction 0.91F and 0.98F
        Vec3d input = Vec3d.inputVector(new Vec3d(0.0, 0.0, 0.98F), 0.02F, 30.0F);
        Vec3d seat = new Vec3d(input.x() * 0.91F, (0.0 - 0.08) * 0.98F, input.z() * 0.91F);
        dismountKeepingMotion(10.5, 64.0, 10.5, null, seat);
        int dismountIdx = ticks.size();
        ticks(5, FORWARD, 30.0F);
        List<MovementTracker.Tick> post = ticks.subList(dismountIdx, ticks.size());
        assertEquals("anchored: dismounted", post.getFirst().reason(), String.valueOf(post));
        assertTrue(post.subList(1, post.size()).stream().allMatch(t -> t.outcome() == MovementTracker.Outcome.EXPLAINED), String.valueOf(post));
        assertEquals(List.of(), evidence);
        tick(FORWARD, 30.0F, 0.0F, new Vec3d(0.0, 0.25, 0.0));
        assertTrue(count(MovementTracker.Outcome.UNEXPLAINED) >= 1, String.valueOf(ticks.subList(dismountIdx, ticks.size())));
    }

    /**
     * As a recorded dismount from a boat: the server's dismount, the boat's removal with it, reaches the client while it
     * runs its last ride tick, after it took its packets for that tick, so the server's latest view of the boat is gone
     * when that tick ends while the client still rode it all through.
     */
    @Test
    void aDismountThatRemovesTheBoatDuringTheLastRideTickReanchorsAtOnce() throws Exception {
        ticks(5, NONE, 30.0F);
        boatOnGround(6.5, 6.5);
        mount(6.5, 6.5);
        for (int i = 0; i < 9; i++) {
            rideTick(FORWARD, Vec3d.ZERO);
        }
        int before = ping(); // answered only after the ride tick: the client took nothing from here on before it
        out(new ClientboundPacket.SetPassengers(BOAT, new int[] {}));
        int id = ++teleportId;
        out(new ClientboundPacket.PlayerPosition(id, new Vec3d(10.5, 64.0, 10.5), Vec3d.ZERO, 0.0F, 0.0F, Set.of(RelativeFlag.Y_ROT,
                RelativeFlag.X_ROT, RelativeFlag.DELTA_X, RelativeFlag.DELTA_Y, RelativeFlag.DELTA_Z, RelativeFlag.ROTATE_DELTA)));
        out(new ClientboundPacket.RemoveEntities(new int[] {BOAT}));
        int after = ping();
        rideTick(FORWARD, Vec3d.ZERO);
        acknowledge(before);
        acknowledge(after);
        Vec3d input = Vec3d.inputVector(new Vec3d(0.0, 0.0, 0.98F), 0.02F, 30.0F);
        Vec3d seat = new Vec3d(input.x() * 0.91F, (0.0 - 0.08) * 0.98F, input.z() * 0.91F);
        player = new PlayerState(10.5, 64.0, 10.5, seat, 30.0F, 0.0F, false, false, false, false, false, 0.0,
                false, false, false, PlayerState.Pose.STANDING, NONE, 0, 0, 0, null, false, Vec3d.ZERO,
                false, false, false, false, null, 0);
        in(new ServerboundPacket.AcceptTeleportation(id));
        in(new ServerboundPacket.MovePlayer(10.5, 64.0, 10.5, 30.0F, 0.0F, true, true, false, false));
        int dismountIdx = ticks.size();
        ticks(5, FORWARD, 30.0F);
        List<MovementTracker.Tick> post = ticks.subList(dismountIdx, ticks.size());
        assertEquals("anchored: dismounted", post.getFirst().reason(), String.valueOf(post));
        assertTrue(post.subList(1, post.size()).stream().allMatch(t -> t.outcome() == MovementTracker.Outcome.EXPLAINED), String.valueOf(post));
        assertEquals(List.of(), evidence);
        tick(FORWARD, 30.0F, 0.0F, new Vec3d(0.0, 0.25, 0.0));
        assertTrue(count(MovementTracker.Outcome.UNEXPLAINED) >= 1, String.valueOf(ticks.subList(dismountIdx, ticks.size())));
    }

    /**
     * A dismount that leaves the boat: the client released it where its last ride tick sent it, having sent it every tick
     * of the ride (so the boat was never discarded under it), and the first tick on foot, beside the boat, is followed at
     * once, with the boat's push.
     */
    @Test
    void aDismountBesideTheBoatItLeavesReanchorsAtOnce() throws Exception {
        dismountBesideTheBoat(false);
    }

    /** The server's sync of the boat reaches the client while its player still controls it: taken for the base only. */
    @Test
    void aDismountRightAfterASyncOfTheBoatReanchorsAtOnce() throws Exception {
        dismountBesideTheBoat(true);
    }

    private void dismountBesideTheBoat(boolean syncFirst) throws Exception {
        ticks(5, NONE, 30.0F);
        boatOnGround(6.5, 6.5);
        mount(6.5, 6.5);
        for (int i = 0; i < 10; i++) {
            rideTick(FORWARD, Vec3d.ZERO);
        }
        BoatState.Interpolation left = boat.interpolation();
        Vec3d sent = left != null ? left.target() : new Vec3d(boat.x(), boat.y(), boat.z());
        double x = sent.x() - 0.4;
        double z = sent.z() + 1.0; // its box within the boat's push
        if (syncFirst) {
            out(new ClientboundPacket.EntityPositionSync(BOAT, sent.add(new Vec3d(0.0, 0.0, 0.05)), Vec3d.ZERO, 30.0F, 0.0F, true));
        }
        out(new ClientboundPacket.SetPassengers(BOAT, new int[] {}));
        int id = ++teleportId;
        out(new ClientboundPacket.PlayerPosition(id, new Vec3d(x, 64.0, z), Vec3d.ZERO, 0.0F, 0.0F, Set.of(RelativeFlag.Y_ROT, RelativeFlag.X_ROT,
                RelativeFlag.DELTA_X, RelativeFlag.DELTA_Y, RelativeFlag.DELTA_Z, RelativeFlag.ROTATE_DELTA)));
        sync();
        boats.add(new double[] {sent.x(), sent.y(), sent.z()});
        Vec3d input = Vec3d.inputVector(new Vec3d(0.0, 0.0, 0.98F), 0.02F, 30.0F);
        Vec3d seat = new Vec3d(input.x() * 0.91F, (0.0 - 0.08) * 0.98F, input.z() * 0.91F);
        player = new PlayerState(x, 64.0, z, seat, 30.0F, 0.0F, false, false, false, false, false, 0.0,
                false, false, false, PlayerState.Pose.STANDING, NONE, 0, 0, 0, null, false, Vec3d.ZERO,
                false, false, false, false, null, 0);
        in(new ServerboundPacket.AcceptTeleportation(id));
        in(new ServerboundPacket.MovePlayer(x, 64.0, z, 30.0F, 0.0F, true, true, false, false));
        int pushes = boatPushes;
        int dismountIdx = ticks.size();
        ticks(5, FORWARD, 30.0F);
        List<MovementTracker.Tick> post = ticks.subList(dismountIdx, ticks.size());
        assertTrue(boatPushes > pushes);
        assertEquals("anchored: dismounted", post.getFirst().reason(), String.valueOf(post));
        assertTrue(post.subList(1, post.size()).stream().allMatch(t -> t.outcome() == MovementTracker.Outcome.EXPLAINED), String.valueOf(post));
        assertEquals(List.of(), evidence);
        tick(FORWARD, 30.0F, 0.0F, new Vec3d(0.0, 0.25, 0.0));
        assertTrue(count(MovementTracker.Outcome.UNEXPLAINED) >= 1, String.valueOf(ticks.subList(dismountIdx, ticks.size())));
    }

    /**
     * A pool of still water three deep cut into the stone (x 1..8, z -3..3, y 61..63) and an oak boat sunk on its floor
     * at (4.5, 61, 0.5), its top under the water's (AbstractBoat.isUnderwater); the player rides it ten ticks with
     * {@code last} the last ride tick's keys, the boat staying under the water. {@code lower}: a cell of the pool that
     * holds water a level lower (null: none).
     */
    private void rideABoatUnderStillWater(PlayerState.Keys last, BlockPosition lower) throws Colliders.Unknown {
        int water = STATES.firstStateOf("minecraft:water"); // level=0: a source
        for (int x = 1; x <= 8; x++) {
            for (int z = -3; z <= 3; z++) {
                for (int y = 61; y <= 63; y++) {
                    place(x, y, z, water);
                }
            }
        }
        if (lower != null) {
            place(lower.x(), lower.y(), lower.z(), STATES.stateOf("minecraft:water", "level=1"));
        }
        ticks(5, NONE, 30.0F);
        boatOnGround(4.5, 61.0, 0.5);
        mount(4.5, 61.0, 0.5);
        for (int i = 0; i < 9; i++) {
            rideTick(FORWARD, Vec3d.ZERO);
        }
        rideTick(last, Vec3d.ZERO);
        assertEquals(BoatState.Status.UNDER_WATER, boat.status(), String.valueOf(boat));
    }

    /**
     * The motion the passenger's last tick under the sunk boat left (Entity.rideTick, then LivingEntity.travelInWater):
     * from rest, the rider's forward key at 0.98F at the water's 0.02F, the water's slowdown 0.8F, then gravity a
     * sixteenth ({@code getFluidFallingAdjustedMovement}); {@code up} more on the way, slowed by the water's 0.8F.
     */
    private static Vec3d waterSeat(double up) {
        Vec3d input = Vec3d.inputVector(new Vec3d(0.0, 0.0, 0.98F), 0.02F, 30.0F);
        return new Vec3d(input.x() * 0.8F, up * 0.8F - 0.08 / 16.0, input.z() * 0.8F);
    }

    /** The dismount into the pool at (6.5, y, 0.5) (61: onto its floor), keeping {@code motion}; the player wholly in the water. */
    private int dismountInThePool(double y, Vec3d motion) {
        dismountKeepingMotion(6.5, y, 0.5, null, motion);
        player = new PlayerState(6.5, y, 0.5, motion, 30.0F, 0.0F, false, false, false, false, false, 0.0,
                false, false, false, PlayerState.Pose.STANDING, NONE, 0, 0, 0, null, false, Vec3d.ZERO,
                false, true, false, false, Boolean.TRUE, 0);
        return ticks.size();
    }

    /**
     * A dismount from a boat under still water: the passenger's last tick traveled in the water (the boat under it lets
     * the water touch it, Entity.updateInWaterStateAndDoWaterCurrentPushing), which no current pushed, so the first tick
     * on foot, in the middle of the water where the motion's every part shows, is followed at once.
     */
    @Test
    void aDismountFromABoatUnderStillWaterReanchorsAtOnce() throws Exception {
        rideABoatUnderStillWater(FORWARD, null);
        int dismountIdx = dismountInThePool(61.5, waterSeat(0.0));
        ticks(5, FORWARD, 30.0F);
        List<MovementTracker.Tick> post = ticks.subList(dismountIdx, ticks.size());
        assertEquals("anchored: dismounted", post.getFirst().reason(), String.valueOf(post));
        assertTrue(post.subList(1, post.size()).stream().allMatch(t -> t.outcome() == MovementTracker.Outcome.EXPLAINED), String.valueOf(post));
        assertEquals(List.of(), evidence);
        tick(FORWARD, 30.0F, 0.0F, new Vec3d(0.0, 0.25, 0.0));
        assertTrue(count(MovementTracker.Outcome.UNEXPLAINED) >= 1, String.valueOf(ticks.subList(dismountIdx, ticks.size())));
    }

    /**
     * Water flowing within the seat's reach (a lower level among the sources: it and they flow, FlowingFluid.getFlow):
     * where in that reach the seat sat the vehicle's position does not tell, so the passenger's last tick may have taken
     * a current's push. Here it took none, yet the first tick on foot is not anchored on the seat's motion, and is no
     * finding.
     */
    @Test
    void aDismountFromABoatUnderWaterWithACurrentWithinTheSeatsReachIsNotAnchoredOnIt() throws Exception {
        rideABoatUnderStillWater(FORWARD, new BlockPosition(2, 63, -2)); // far from the seat, in its reach
        int dismountIdx = dismountInThePool(61.5, waterSeat(0.0));
        ticks(5, FORWARD, 30.0F);
        List<MovementTracker.Tick> post = ticks.subList(dismountIdx, ticks.size());
        assertNotEquals("anchored: dismounted", post.getFirst().reason(), String.valueOf(post));
        assertEquals(List.of(), evidence, String.valueOf(post));
    }

    /**
     * Jump or sneak held in the last ride tick under water moves the passenger up ({@code jumpInLiquid}) or down
     * ({@code goDownInWater}) by 0.04 before its move, into what the seat does not tell: not anchored on the seat (not
     * even where the floor the dismount lands on takes up that motion), and no finding.
     */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aDismountFromABoatUnderWaterWithJumpOrSneakHeldIsNoFinding(boolean jump) throws Exception {
        rideABoatUnderStillWater(new PlayerState.Keys(true, false, false, false, jump, !jump, false), null);
        int dismountIdx = dismountInThePool(61.0, waterSeat(jump ? 0.04F : -0.04F));
        ticks(5, FORWARD, 30.0F);
        List<MovementTracker.Tick> post = ticks.subList(dismountIdx, ticks.size());
        assertNotEquals("anchored: dismounted", post.getFirst().reason(), String.valueOf(post));
        assertEquals(List.of(), evidence, String.valueOf(post));
    }

    @Test
    void aDismountKeepingAMotionTheServerSetIsNotAnchoredOnTheSeat() throws Exception {
        ticks(5, NONE, 30.0F);
        boatOnGround(6.5, 6.5);
        mount(6.5, 6.5);
        for (int i = 0; i < 10; i++) {
            rideTick(NONE, Vec3d.ZERO);
        }
        // ClientPacketListener.handleSetEntityMotion on the passenger, kept by the teleport: not what its tick left
        Vec3d push = new Vec3d(0.3, 0.2, -0.1);
        dismountKeepingMotion(10.5, 64.0, 10.5, new ClientboundPacket.SetEntityMotion(SELF, push, push), push);
        int dismountIdx = ticks.size();
        ticks(5, NONE, 30.0F);
        List<MovementTracker.Tick> post = ticks.subList(dismountIdx, ticks.size());
        assertTrue(post.stream().noneMatch(t -> "anchored: dismounted".equals(t.reason())), String.valueOf(post));
        assertEquals(0, count(MovementTracker.Outcome.UNEXPLAINED), String.valueOf(post));
        assertEquals(List.of(), evidence);
    }

    @Test
    void immediateDismountTeleportOverAirPreservesFiniteFallDistance() throws Exception {
        ticks(5, NONE, 30.0F);
        boatOnGround(6.5, 6.5);
        mount(6.5, 6.5);
        for (int i = 0; i < 10; i++) {
            rideTick(FORWARD, Vec3d.ZERO);
        }
        // Immediate dismount teleport into free air (y = 68.0 over flat stone at y = 64.0).
        out(new ClientboundPacket.SetPassengers(BOAT, new int[] {}));
        out(new ClientboundPacket.RemoveEntities(new int[] {BOAT}));
        player = new PlayerState(10.5, 68.0, 10.5, Vec3d.ZERO, 0.0F, 0.0F, false, false, false, false, false, 0.0,
                false, false, false, PlayerState.Pose.STANDING, NONE, 0, 0, 0, null, false, Vec3d.ZERO,
                false, false, false, false, null, 0);
        teleport(10.5, 68.0, 10.5, 0.0F, 0.0F);
        int dismountIdx = ticks.size();
        ticks(4, NONE, 0.0F);
        List<MovementTracker.Tick> post = ticks.subList(dismountIdx, ticks.size());
        assertTrue(post.stream().anyMatch(t -> "anchored: dismounted".equals(t.reason())), String.valueOf(post));
        assertEquals(MovementTracker.Outcome.EXPLAINED, post.getLast().outcome(), String.valueOf(post));
        assertEquals(0, count(MovementTracker.Outcome.UNEXPLAINED), String.valueOf(post));
        assertEquals(List.of(), evidence);
    }

    @Test
    void delayedTeleportAfterDismountOverAirNeverCausesFalseUnexplained() throws Exception {
        ticks(5, NONE, 30.0F);
        boatOnGround(6.5, 6.5);
        mount(6.5, 6.5);
        for (int i = 0; i < 10; i++) {
            rideTick(FORWARD, Vec3d.ZERO);
        }
        // Dismount onto solid ground without teleport, walk slightly over 6 ticks, then /tp over air (y = 68.0).
        out(new ClientboundPacket.SetPassengers(BOAT, new int[] {}));
        out(new ClientboundPacket.RemoveEntities(new int[] {BOAT}));
        player = new PlayerState(6.5, 64.0, 6.5, Vec3d.ZERO, 0.0F, 0.0F, true, false, false, true, true, 0.0,
                false, false, false, PlayerState.Pose.STANDING, NONE, 0, 0, 0, null, false, Vec3d.ZERO,
                false, false, false, false, null, 0);
        for (int i = 0; i < 6; i++) {
            tick(i % 2 == 0 ? FORWARD : NONE, 0.0F, 0.0F, Vec3d.ZERO);
        }
        player = new PlayerState(10.5, 68.0, 10.5, Vec3d.ZERO, 0.0F, 0.0F, false, false, false, false, false, 0.0,
                false, false, false, PlayerState.Pose.STANDING, NONE, 0, 0, 0, null, false, Vec3d.ZERO,
                false, false, false, false, null, 0);
        teleport(10.5, 68.0, 10.5, 0.0F, 0.0F);
        ticks(8, NONE, 0.0F);
        assertEquals(0, count(MovementTracker.Outcome.UNEXPLAINED), String.valueOf(ticks));
        assertEquals(List.of(), evidence);
    }

    @Test
    void interactiveTrapdoorToggleAndConnectedFencePlacementStayExplained() throws Exception {
        int closedTrap = STATES.stateOf("minecraft:oak_trapdoor", "facing=north,half=bottom,open=false,powered=false,waterlogged=false");
        int openTrap = STATES.stateOf("minecraft:oak_trapdoor", "facing=north,half=bottom,open=true,powered=false,waterlogged=false");
        int isolatedFence = STATES.stateOf("minecraft:oak_fence", "east=false,north=false,south=false,waterlogged=false,west=false");
        int eastFence = STATES.stateOf("minecraft:oak_fence", "east=true,north=false,south=false,waterlogged=false,west=false");
        int westFence = STATES.stateOf("minecraft:oak_fence", "east=false,north=false,south=false,waterlogged=false,west=true");
        out(new ClientboundPacket.BlockUpdate(new BlockPosition(2, 64, 0), closedTrap));
        out(new ClientboundPacket.BlockUpdate(new BlockPosition(4, 64, 0), isolatedFence));
        placed.put(List.of(2, 64, 0), closedTrap);
        placed.put(List.of(4, 64, 0), isolatedFence);
        holdItem("minecraft:oak_fence", 16);
        sync();
        ticks(3, NONE, 0.0F, 0.0F);
        int start = ticks.size();
        // 1. Non-sneaking right-click toggles the wooden trapdoor open without losing tracking
        keybinds.add(new ServerboundPacket.UseItemOn(Hand.MAIN_HAND, new BlockPosition(2, 64, 0), BlockFace.UP,
                new Vec3d(2.5, 64.1875, 0.5), false, false, ++blockSequence));
        int toggleSeq = blockSequence;
        placed.put(List.of(2, 64, 0), openTrap);
        tick(NONE, 0.0F, 0.0F, Vec3d.ZERO);
        out(new ClientboundPacket.BlockUpdate(new BlockPosition(2, 64, 0), openTrap));
        out(new ClientboundPacket.BlockChangedAck(toggleSeq));
        sync();
        // 2. Place a connected oak_fence at (5, 64, 0) beside (4, 64, 0) -> updates both fences atomically
        keybinds.add(new ServerboundPacket.UseItemOn(Hand.MAIN_HAND, new BlockPosition(5, 63, 0), BlockFace.UP,
                new Vec3d(5.5, 64.0, 0.5), false, false, ++blockSequence));
        int fenceSeq = blockSequence;
        placed.put(List.of(5, 64, 0), westFence);
        placed.put(List.of(4, 64, 0), eastFence);
        tick(NONE, 0.0F, 0.0F, Vec3d.ZERO);
        out(new ClientboundPacket.BlockUpdate(new BlockPosition(5, 64, 0), westFence));
        out(new ClientboundPacket.BlockUpdate(new BlockPosition(4, 64, 0), eastFence));
        out(new ClientboundPacket.BlockChangedAck(fenceSeq));
        sync();
        ticks(3, NONE, 0.0F, 0.0F);
        List<MovementTracker.Tick> segment = ticks.subList(start, ticks.size());
        assertTrue(segment.stream().allMatch(t -> t.outcome() == MovementTracker.Outcome.EXPLAINED), String.valueOf(segment));
        assertEquals(List.of(), evidence);
    }

    @Test
    void chainedWindChargeExplosionsAndMaceBounceStayExplainedWhileAntiKbIsCaught() throws Exception {
        ticks(3, NONE, 0.0F, 0.0F);
        int start = ticks.size();
        // Chained additive WindCharge explosions in a single burst
        Vec3d kb1 = new Vec3d(0.25, 0.55, 0.0);
        Vec3d kb2 = new Vec3d(0.15, 0.45, 0.10);
        out(new ClientboundPacket.Explosion(new Vec3d(0.5, 64.0, 0.5), 1.2F, kb1));
        out(new ClientboundPacket.Explosion(new Vec3d(0.5, 64.0, 0.5), 1.2F, kb2));
        sync();
        player = new PlayerState(player.x(), player.y(), player.z(),
                player.deltaMovement().add(kb1).add(kb2),
                player.yRot(), player.xRot(), player.onGround(), player.horizontalCollision(), player.minorHorizontalCollision(),
                player.verticalCollision(), player.verticalCollisionBelow(), player.fallDistance(), player.sprinting(),
                player.sprintModifier(), player.crouching(), player.pose(), player.keys(), player.noJumpDelay(),
                player.sprintTriggerTime(), player.autoJumpTime(), player.support(), player.onGroundNoBlocks(),
                player.stuckSpeedMultiplier(), player.swimming(), player.eyeInWater(), player.fallFlying(),
                player.inPowderSnow(), player.inWater(), player.spinAttackTicks());
        ticks(6, NONE, 0.0F, 0.0F);
        // Followed by a Mace smash SetEntityMotion upward bounce
        Vec3d bounce = new Vec3d(0.0, 0.70, 0.0);
        out(new ClientboundPacket.SetEntityMotion(SELF, bounce, bounce));
        sync();
        player = new PlayerState(player.x(), player.y(), player.z(), bounce,
                player.yRot(), player.xRot(), player.onGround(), player.horizontalCollision(), player.minorHorizontalCollision(),
                player.verticalCollision(), player.verticalCollisionBelow(), player.fallDistance(), player.sprinting(),
                player.sprintModifier(), player.crouching(), player.pose(), player.keys(), player.noJumpDelay(),
                player.sprintTriggerTime(), player.autoJumpTime(), player.support(), player.onGroundNoBlocks(),
                player.stuckSpeedMultiplier(), player.swimming(), player.eyeInWater(), player.fallFlying(),
                player.inPowderSnow(), player.inWater(), player.spinAttackTicks());
        ticks(5, NONE, 0.0F, 0.0F);
        List<MovementTracker.Tick> legit = ticks.subList(start, ticks.size());
        assertTrue(legit.stream().allMatch(t -> t.outcome() == MovementTracker.Outcome.EXPLAINED), String.valueOf(legit));
        assertEquals(List.of(), evidence);
    }

    @Test
    void platformCosLocksToClientCpuAndFastPostActionAnchorRecoversWithinTwoTicks() throws Exception {
        // 1. Glide on X86_64 at distinguishing pitch 34.2F locks the session's PlatformCos mask to X86_64
        platform = PlatformCos.X86_64;
        glide(4.0F, i -> 34.2F);
        assertEquals(List.of(), evidence);
        assertEquals(1 << PlatformCos.X86_64.ordinal(), tracker.lockedCosineMask());
        assertEquals(0L, tracker.hypothesisOverflows());

        // 2. Lose tracking via an unresolved item-use (holding brush -> self-ending) then send 2 stationary ticks -> fastPostActionAnchor!
        holdItem("minecraft:brush", 1);
        sync();
        // Reset cleanly onto flat ground first
        player = new PlayerState(4.5, 64.0, 4.5, Vec3d.ZERO, 0.0F, 0.0F, true, false, false, true, true, 0.0,
                false, false, false, PlayerState.Pose.STANDING, NONE, 0, 0, 0, null, false, Vec3d.ZERO,
                false, false, false, false, null, 0);
        teleport(4.5, 64.0, 4.5, 0.0F, 0.0F);
        ticks(2, NONE, 0.0F, 0.0F);
        // Trigger unresolved item-use loss (UseItem on self-ending brush)
        keybinds.add(new ServerboundPacket.UseItem(Hand.MAIN_HAND, ++blockSequence, 0.0F, 0.0F));
        tick(NONE, 0.0F, 0.0F, Vec3d.ZERO);
        // Now switch to empty hand so usesAtAnchor succeeds and send 2 exact stationary POS ticks (instead of waiting 12 ticks!)
        holdItem("minecraft:stone", 1);
        sync();
        int recoverStart = ticks.size();
        in(new ServerboundPacket.MovePlayer(4.5, 64.0, 4.5, 0.0F, 0.0F, true, false, true, false));
        in(new ServerboundPacket.ClientTickEnd());
        in(new ServerboundPacket.MovePlayer(4.5, 64.0, 4.5, 0.0F, 0.0F, true, false, true, false));
        in(new ServerboundPacket.ClientTickEnd());
        List<MovementTracker.Tick> recovery = ticks.subList(recoverStart, ticks.size());
        assertTrue(recovery.stream().anyMatch(t -> "anchored: post-action recovery".equals(t.reason())),
                "Expected fast post-action anchor within 2 stationary ticks: " + recovery);
        assertEquals(List.of(), evidence);
    }

    @Test
    void fastPostActionAnchorPreservesDoubleTapSprintTriggerWindowAfterWallTap() throws Exception {
        // Place a stone wall directly ahead (+Z) at (4, 64..65, 5) so tapping W at z=4.7 keeps position unchanged.
        place(4, 64, 5, STONE);
        place(4, 65, 5, STONE);
        // Put brush in slot 0 (triggers short-action loss) and stone in slot 1 (quiet client-side slot switch).
        List<Stack> slots = new ArrayList<>();
        for (int i = 0; i < 46; i++) {
            slots.add(Stack.EMPTY);
        }
        slots.set(36, new Stack("minecraft:brush", 1, List.of(), List.of(), null, false));
        slots.set(37, new Stack("minecraft:stone", 1, List.of(), List.of(), null, false));
        out(new ClientboundPacket.ContainerSetContent(0, 1, slots, Stack.EMPTY));
        sync();

        teleport(4.5, 64.0, 4.4, 0.0F, 0.0F);
        // Establish ground state
        tick(NONE, 0.0F, 0.0F, Vec3d.ZERO);
        // Trigger short-action loss using brush on slot 0, then switch cleanly to stone (slot 1)
        keybinds.add(new ServerboundPacket.UseItem(Hand.MAIN_HAND, ++blockSequence, 0.0F, 0.0F));
        tick(NONE, 0.0F, 0.0F, Vec3d.ZERO);
        keybinds.add(new ServerboundPacket.SetCarriedItem(1));
        tick(NONE, 0.0F, 0.0F, Vec3d.ZERO);

        // Walk up flush against the wall at z=4.7 while untracked so post-loss quietSincePosition becomes true
        ticks(6, FORWARD, 0.0F, 0.0F);
        // Wait briefly so horizontal velocity settles at z=4.7 and sends final settled position packet
        ticks(3, NONE, 0.0F, 0.0F);
        // Wait until reminder is 4 ticks away from the automatic 20-tick position reminder
        while (reminder < 16) {
            tick(NONE, 0.0F, 0.0F, Vec3d.ZERO);
        }
        // Tap W into the wall: position stays exact at z=4.7, but vanilla sets sprintTriggerTime = 7!
        tick(FORWARD, 0.0F, 0.0F, Vec3d.ZERO);
        // Release W until the 20-tick reminder sends the exact repeated position -> fastPostActionAnchor fires!
        int anchorStart = ticks.size();
        while (reminder > 0) {
            tick(NONE, 0.0F, 0.0F, Vec3d.ZERO);
        }
        // Confirm fastPostActionAnchor fired while player still has sprintTriggerTime > 0
        assertTrue(player.sprintTriggerTime() > 0, "Expected vanilla sprintTriggerTime > 0, was " + player.sprintTriggerTime());
        assertTrue(ticks.subList(anchorStart, ticks.size()).stream()
                        .anyMatch(t -> "anchored: post-action recovery".equals(t.reason())),
                "Expected fastPostActionAnchor to fire on reminder packet: " + ticks.subList(anchorStart, ticks.size()));

        // Turn away from the wall and press W within the remaining sprintTriggerTime window -> vanilla double-tap sprints!
        int sprintStart = ticks.size();
        ticks(4, FORWARD, 180.0F, 0.0F);
        assertTrue(player.sprinting(), "Vanilla client should have double-tap sprinted");
        List<MovementTracker.Tick> afterAnchor = ticks.subList(sprintStart, ticks.size());
        assertTrue(afterAnchor.stream().noneMatch(t -> t.outcome() == MovementTracker.Outcome.UNEXPLAINED),
                "Honest double-tap sprint after fastPostActionAnchor must never be UNEXPLAINED: " + afterAnchor);
        assertEquals(List.of(), evidence, "Honest double-tap sprint after fastPostActionAnchor must produce 0 evidence");
    }

    @Test
    void absoluteTeleportReanchorsInTwoTicksAndCatchesImmediateCheat() throws Exception {
        ticks(4, NONE, 30.0F, 0.0F);
        // Lose tracking via camera switch away and back (non-dismount, non-short-action loss).
        out(new ClientboundPacket.SetCamera(999));
        sync();
        tick(NONE, 30.0F, 0.0F, Vec3d.ZERO);
        out(new ClientboundPacket.SetCamera(SELF));
        sync();
        tick(NONE, 30.0F, 0.0F, Vec3d.ZERO);
        assertEquals(MovementTracker.Outcome.UNTRACKED, ticks.getLast().outcome());

        // Absolute zero-delta teleport to clean flat ground re-anchors on Tick 2 ("anchored: teleported").
        teleport(12.5, 64.0, 12.5, 0.0F, 0.0F);
        int tpStart = ticks.size();
        tick(NONE, 0.0F, 0.0F, Vec3d.ZERO); // Tick 1: POS_ROT, onGround=false
        tick(NONE, 0.0F, 0.0F, Vec3d.ZERO); // Tick 2: STATUS_ONLY, onGround=true -> anchored!
        assertEquals("anchored: teleported", ticks.getLast().reason(), String.valueOf(ticks.subList(tpStart, ticks.size())));

        // Honest walking/jumping right after re-anchoring stays EXPLAINED with zero evidence.
        int walkStart = ticks.size();
        ticks(5, FORWARD, 0.0F, 0.0F);
        assertTrue(ticks.subList(walkStart, ticks.size()).stream().allMatch(t -> t.outcome() == MovementTracker.Outcome.EXPLAINED),
                String.valueOf(ticks.subList(walkStart, ticks.size())));
        assertEquals(List.of(), evidence);

        // An immediate cheat right after teleportAnchor is caught.
        tick(FORWARD, 0.0F, 0.0F, new Vec3d(0.0, 0.25, 0.0));
        assertTrue(count(MovementTracker.Outcome.UNEXPLAINED) >= 1, String.valueOf(ticks.subList(tpStart, ticks.size())));
    }

    /** Tracking lost (the camera away and back), standing on the stone. */
    private void loseTrackingStanding() throws Colliders.Unknown {
        ticks(4, NONE, 30.0F, 0.0F);
        out(new ClientboundPacket.SetCamera(999));
        sync();
        tick(NONE, 30.0F, 0.0F, Vec3d.ZERO);
        out(new ClientboundPacket.SetCamera(SELF));
        sync();
        tick(NONE, 30.0F, 0.0F, Vec3d.ZERO);
        assertEquals(MovementTracker.Outcome.UNTRACKED, ticks.getLast().outcome());
    }

    private static ClientboundPacket.SetEntityData.DataEntry entry(int index, ClientboundPacket.SetEntityData.Kind kind, int value) {
        return new ClientboundPacket.SetEntityData.DataEntry(index, kind, value);
    }

    /**
     * The player's own data as a respawn sends it with its teleport (no shared flag, air, gravity, the standing pose, no
     * item in use, health), and an effect the move does not read: the teleport's first tick, keyless and motionless in
     * clean dry space, ends as it would without them, so the landing re-anchors.
     */
    @Test
    void aTeleportWithTheRespawnsOwnDataReanchorsInTwoTicks() throws Exception {
        loseTrackingStanding();
        teleport(12.5, 64.0, 12.5, 0.0F, 0.0F,
                new ClientboundPacket.SetEntityData(SELF, List.of(entry(0, ClientboundPacket.SetEntityData.Kind.BYTE, 0),
                        entry(1, ClientboundPacket.SetEntityData.Kind.INT, 300), entry(5, ClientboundPacket.SetEntityData.Kind.BOOLEAN, 0),
                        entry(6, ClientboundPacket.SetEntityData.Kind.POSE, 0), entry(8, ClientboundPacket.SetEntityData.Kind.BYTE, 0),
                        entry(9, ClientboundPacket.SetEntityData.Kind.FLOAT, Float.floatToIntBits(20.0F))), 4),
                new ClientboundPacket.MobEffect(SELF, "minecraft:fire_resistance", 0, 1200, 0));
        int tpStart = ticks.size();
        tick(NONE, 0.0F, 0.0F, Vec3d.ZERO);
        tick(NONE, 0.0F, 0.0F, Vec3d.ZERO);
        assertEquals("anchored: teleported", ticks.getLast().reason(), String.valueOf(ticks.subList(tpStart, ticks.size())));
        ticks(5, FORWARD, 0.0F, 0.0F);
        assertTrue(ticks.subList(tpStart + 2, ticks.size()).stream().allMatch(t -> t.outcome() == MovementTracker.Outcome.EXPLAINED),
                String.valueOf(ticks.subList(tpStart, ticks.size())));
        assertEquals(List.of(), evidence);
        tick(FORWARD, 0.0F, 0.0F, new Vec3d(0.0, 0.25, 0.0));
        assertTrue(count(MovementTracker.Outcome.UNEXPLAINED) >= 1, String.valueOf(ticks.subList(tpStart, ticks.size())));
    }

    /**
     * Data the teleport's first tick reads, before it: a shared flag a move reads (sprinting), no gravity, an item in
     * use. The anchor does not take it on, and nothing is a finding.
     */
    @ParameterizedTest
    @ValueSource(ints = {0, 5, 8})
    void aTeleportWithOwnDataTheFirstTickReadsDoesNotAnchor(int index) throws Exception {
        loseTrackingStanding();
        ClientboundPacket.SetEntityData.Kind kind = index == 5 ? ClientboundPacket.SetEntityData.Kind.BOOLEAN : ClientboundPacket.SetEntityData.Kind.BYTE;
        teleport(12.5, 64.0, 12.5, 0.0F, 0.0F, new ClientboundPacket.SetEntityData(SELF, List.of(entry(index, kind, index == 0 ? 1 << 3 : 1)), 0));
        int tpStart = ticks.size();
        tick(NONE, 0.0F, 0.0F, Vec3d.ZERO);
        tick(NONE, 0.0F, 0.0F, Vec3d.ZERO);
        List<MovementTracker.Tick> after = ticks.subList(tpStart, ticks.size());
        assertTrue(after.stream().noneMatch(t -> "anchored: teleported".equals(t.reason())), String.valueOf(after));
        assertEquals(List.of(), evidence);
    }

    /**
     * A pose reaching the client after the teleport's first tick is the one its second, the landing, starts in (a
     * sleeper's box is narrower): the anchor does not take it on, and nothing is a finding.
     */
    @Test
    void aPoseBetweenTheTeleportsTwoTicksDoesNotAnchor() throws Exception {
        loseTrackingStanding();
        teleport(12.5, 64.0, 12.5, 0.0F, 0.0F);
        int tpStart = ticks.size();
        tick(NONE, 0.0F, 0.0F, Vec3d.ZERO);
        out(new ClientboundPacket.SetEntityData(SELF, List.of(entry(6, ClientboundPacket.SetEntityData.Kind.POSE, 2)), 0));
        sync();
        tick(NONE, 0.0F, 0.0F, Vec3d.ZERO);
        List<MovementTracker.Tick> after = ticks.subList(tpStart, ticks.size());
        assertTrue(after.stream().noneMatch(t -> "anchored: teleported".equals(t.reason())), String.valueOf(after));
        assertEquals(List.of(), evidence);
    }

    @Test
    void absoluteTeleportAfterCobwebIceAndSprintWindowNeverFalseFlags() throws Exception {
        // Put the player on ice + inside a cobweb, with an active sprintTriggerTime window and non-zero fallDistance.
        int ice = STATES.stateOf("minecraft:ice", "");
        int cobweb = STATES.stateOf("minecraft:cobweb", "");
        place(4, 63, 4, ice);
        place(4, 64, 4, cobweb);
        place(4, 64, 5, STONE);
        place(4, 65, 5, STONE);
        sync();

        teleport(4.5, 64.0, 4.5, 0.0F, 0.0F);
        ticks(3, NONE, 0.0F, 0.0F);
        // Tap forward inside cobweb against the wall: sets stuckSpeedMultiplier != ZERO, support=ice, sprintTriggerTime=7!
        tick(FORWARD, 0.0F, 0.0F, Vec3d.ZERO);
        assertTrue(player.sprintTriggerTime() > 0, "Expected sprintTriggerTime > 0 before teleport");
        assertTrue(player.stuckSpeedMultiplier().lengthSqr() > 0.0, "Expected cobweb stuckSpeedMultiplier before teleport");
        // Lose tracking via camera toggle while retaining all adversarial hidden client state.
        out(new ClientboundPacket.SetCamera(999));
        sync();
        tick(NONE, 0.0F, 0.0F, Vec3d.ZERO);
        out(new ClientboundPacket.SetCamera(SELF));
        sync();
        // Also simulate a non-zero fallDistance and swimming pose carried into the teleport.
        player = new PlayerState(player.x(), player.y(), player.z(), player.deltaMovement(), player.yRot(), player.xRot(),
                player.onGround(), player.horizontalCollision(), player.minorHorizontalCollision(), player.verticalCollision(),
                player.verticalCollisionBelow(), 3.25, player.sprinting(), player.sprintModifier(), player.crouching(),
                PlayerState.Pose.SWIMMING, player.keys(), 6, player.sprintTriggerTime(), 0, player.support(),
                player.onGroundNoBlocks(), player.stuckSpeedMultiplier(), true, true, false, true, true, 0);

        teleport(14.5, 64.0, 14.5, 90.0F, 0.0F);
        int tpStart = ticks.size();
        tick(NONE, 90.0F, 0.0F, Vec3d.ZERO);
        tick(NONE, 90.0F, 0.0F, Vec3d.ZERO);
        assertEquals("anchored: teleported", ticks.getLast().reason(), String.valueOf(ticks.subList(tpStart, ticks.size())));
        assertTrue(player.sprintTriggerTime() > 0, "Expected sprintTriggerTime > 0 still active after 2-tick TP anchor");

        // Immediately press forward within the remaining double-tap window -> vanilla double-tap sprints!
        int postStart = ticks.size();
        ticks(5, FORWARD, 90.0F, 0.0F);
        assertTrue(player.sprinting(), "Vanilla client should have double-tap sprinted after teleportAnchor");
        List<MovementTracker.Tick> post = ticks.subList(postStart, ticks.size());
        assertTrue(post.stream().allMatch(t -> t.outcome() == MovementTracker.Outcome.EXPLAINED), String.valueOf(post));
        assertEquals(0, count(MovementTracker.Outcome.UNEXPLAINED), String.valueOf(post));
        assertEquals(List.of(), evidence);
    }

    @Test
    void absoluteTeleportOntoSlimeOrMidAirDoesNotFalseAnchor() throws Exception {
        int slime = STATES.stateOf("minecraft:slime_block", "");
        place(16, 63, 16, slime);
        sync();
        ticks(3, NONE, 0.0F, 0.0F);

        // Lose tracking and teleport onto slime block: Stage 2 rejects because the block bounces the settled fall back up.
        out(new ClientboundPacket.SetCamera(999));
        sync();
        tick(NONE, 0.0F, 0.0F, Vec3d.ZERO);
        out(new ClientboundPacket.SetCamera(SELF));
        sync();
        teleport(16.5, 64.0, 16.5, 0.0F, 0.0F);
        int slimeStart = ticks.size();
        ticks(3, NONE, 0.0F, 0.0F);
        assertTrue(ticks.subList(slimeStart, ticks.size()).stream().noneMatch(t -> "anchored: teleported".equals(t.reason())),
                "Teleport onto slime must not anchor via teleportAnchor: " + ticks.subList(slimeStart, ticks.size()));

        // Teleport mid-air (y = 68.0 above stone at y = 64.0): Stage 2 rejects because player is falling, not grounded.
        teleport(12.5, 68.0, 12.5, 0.0F, 0.0F);
        int airStart = ticks.size();
        ticks(3, NONE, 0.0F, 0.0F);
        assertTrue(ticks.subList(airStart, ticks.size()).stream().noneMatch(t -> "anchored: teleported".equals(t.reason())),
                "Mid-air teleport must not anchor via teleportAnchor: " + ticks.subList(airStart, ticks.size()));
        assertEquals(0, count(MovementTracker.Outcome.UNEXPLAINED), String.valueOf(ticks));
        assertEquals(List.of(), evidence);
    }

    @Test
    void absoluteTeleportIntoUnloadedChunkThenChunkLoadReanchorsCleanly() throws Exception {
        ticks(3, NONE, 0.0F, 0.0F);
        // Lose tracking.
        out(new ClientboundPacket.SetCamera(999));
        sync();
        tick(NONE, 0.0F, 0.0F, Vec3d.ZERO);
        out(new ClientboundPacket.SetCamera(SELF));
        sync();

        // Unload chunk (2, 0) (x = 32..47, z = 0..15) so the client certainly does not hold it on Tick 1.
        out(new ClientboundPacket.ForgetLevelChunk(2, 0));
        sync();

        // Server teleports player to (36.5, 64.0, 4.5); on Tick 1 the client moves through its empty chunk's VOID_AIR and falls
        // with gravity: ClientLevel.hasChunk is true for every chunk, so travelInAir never takes the server's -0.1.
        teleport(36.5, 64.0, 4.5, 0.0F, 0.0F);
        int tpStart = ticks.size();
        player = new PlayerState(36.5, 64.0, 4.5, new Vec3d(0.0, (0.0 - 0.08) * 0.98F, 0.0), 0.0F, 0.0F, false, false, false, false, false,
                player.fallDistance(), false, player.sprintModifier(), false, PlayerState.Pose.STANDING, NONE, 0,
                Math.max(player.sprintTriggerTime() - 1, 0), 0, null, false, Vec3d.ZERO, false, false, false, false, false, 0);
        in(new ServerboundPacket.MovePlayer(36.5, 64.0, 4.5, 0.0F, 0.0F, true, true, false, false));
        sentX = 36.5; sentY = 64.0; sentZ = 4.5; sentYRot = 0.0F; sentXRot = 0.0F;
        sentOnGround = false; sentCollision = false; reminder = 0;
        in(new ServerboundPacket.ClientTickEnd());

        // Before Tick 2, the server sends LevelChunk(2, 0) so solid stone ground is now present at y = 63!
        out(new ClientboundPacket.LevelChunk(2, 0, chunk(OVERWORLD.sections())));
        sync();
        tick(NONE, 0.0F, 0.0F, Vec3d.ZERO); // Tick 2 lands on ground from vy = -0.08 * 0.98F
        assertEquals("anchored: teleported", ticks.getLast().reason(), String.valueOf(ticks.subList(tpStart, ticks.size())));

        // Walking immediately after re-anchoring is EXPLAINED with zero evidence.
        int walkStart = ticks.size();
        ticks(4, FORWARD, 0.0F, 0.0F);
        assertTrue(ticks.subList(walkStart, ticks.size()).stream().allMatch(t -> t.outcome() == MovementTracker.Outcome.EXPLAINED),
                String.valueOf(ticks.subList(walkStart, ticks.size())));
        assertEquals(0, count(MovementTracker.Outcome.UNEXPLAINED), String.valueOf(ticks));
        assertEquals(List.of(), evidence);
    }

    /**
     * Into chunk (13, 0), out of the view the client had, the server forgetting the chunk the player stood in and moving
     * the view's centre there before the client's first tick, none of it processed yet as far as anyone knows. The
     * destination reads void air under either view (the client holds none there), and the old ground's supporting block,
     * which the first tick still reads, is stone or void air, alike for friction and the speed factor. The first tick
     * is still; then the player falls through the empty chunk.
     */
    private int teleportAcrossTheView() throws Exception {
        ticks(3, NONE, 0.0F, 0.0F);
        int start = ticks.size();
        int id = ++teleportId;
        double x = 13 * 16 + 4.5;
        out(new ClientboundPacket.PlayerPosition(id, new Vec3d(x, 64.0, 4.5), Vec3d.ZERO, 0.0F, 0.0F, Set.of()));
        int teleported = ping();
        out(new ClientboundPacket.ForgetLevelChunk(0, 0));
        ping();
        out(new ClientboundPacket.ChunkCacheCenter(13, 0));
        ping();
        in(new ServerboundPacket.AcceptTeleportation(id));
        in(new ServerboundPacket.MovePlayer(x, 64.0, 4.5, 0.0F, 0.0F, true, true, false, false));
        acknowledge(teleported); // only the teleport is known processed before the tick
        in(new ServerboundPacket.MovePlayer(x, 64.0, 4.5, Float.NaN, Float.NaN, true, false, false, false));
        in(new ServerboundPacket.ClientTickEnd());
        return start;
    }

    @Test
    void aTeleportIntoAChunkOutOfTheViewTheClientHadIsFollowed() throws Exception {
        int start = teleportAcrossTheView();
        in(new ServerboundPacket.MovePlayer(13 * 16 + 4.5, 64.0 + (0.0 - 0.08) * 0.98F, 4.5, Float.NaN, Float.NaN, true, false, false, false));
        in(new ServerboundPacket.ClientTickEnd());
        List<MovementTracker.Tick> segment = ticks.subList(start, ticks.size());
        assertEquals(2, segment.size(), String.valueOf(segment));
        assertTrue(segment.stream().allMatch(t -> t.outcome() == MovementTracker.Outcome.EXPLAINED), String.valueOf(segment));
        assertEquals(List.of(), evidence);
    }

    @Test
    void hoveringAfterATeleportIntoAChunkOutOfTheViewTheClientHadIsNoVanillaMove() throws Exception {
        int start = teleportAcrossTheView();
        in(new ServerboundPacket.ClientTickEnd()); // no fall: the second tick sends nothing
        List<MovementTracker.Tick> segment = ticks.subList(start, ticks.size());
        assertEquals(MovementTracker.Outcome.EXPLAINED, segment.getFirst().outcome(), String.valueOf(segment));
        assertEquals(MovementTracker.Outcome.UNEXPLAINED, segment.getLast().outcome(), String.valueOf(segment));
    }

    /**
     * Into chunk (2, 0), which the client holds none of, standing (its ground carries over the teleport); the chunk comes
     * just before the client's first tick there, which may come before or after the client processed it.
     */
    private int teleportIntoAFreshChunk() throws Exception {
        ticks(3, NONE, 0.0F, 0.0F);
        out(new ClientboundPacket.ForgetLevelChunk(2, 0));
        sync();
        teleport(36.5, 64.0, 4.5, 0.0F, 0.0F);
        int start = ticks.size();
        out(new ClientboundPacket.LevelChunk(2, 0, chunk(OVERWORLD.sections())));
        return start;
    }

    @Test
    void theTickAfterATeleportIntoAChunkTheClientMayNotHoldYetIsFollowed() throws Exception {
        int start = teleportIntoAFreshChunk();
        // standing still, the empty chunk (void air everywhere) and the loaded one move the player alike: no move, its
        // friction and the speed factor below the same
        tick(NONE, 0.0F, 0.0F, Vec3d.ZERO);
        sync();
        ticks(3, NONE, 0.0F, 0.0F);
        ticks(4, FORWARD, 0.0F, 0.0F);
        List<MovementTracker.Tick> segment = ticks.subList(start, ticks.size());
        assertTrue(segment.stream().allMatch(t -> t.outcome() == MovementTracker.Outcome.EXPLAINED), String.valueOf(segment));
        assertEquals(List.of(), evidence);
    }

    @Test
    void aClientMovingWhereNeitherChunkLetsItInThatTickIsAFinding() throws Exception {
        int start = teleportIntoAFreshChunk();
        tick(NONE, 0.0F, 0.0F, new Vec3d(0.2, 0.0, 0.0));
        List<MovementTracker.Tick> segment = ticks.subList(start, ticks.size());
        assertEquals(MovementTracker.Outcome.UNEXPLAINED, segment.getLast().outcome(), String.valueOf(segment));
    }

    // --- boats as solid entities on foot ---

    private static final PlayerState.Keys SNEAK_FORWARD = new PlayerState.Keys(true, false, false, false, false, true, false);

    /** A pit one deep at x 2..3 (z 0) and a boat sunk in it at (3.0, 63, 0.5): its top 0.4375 under the stone's. */
    private void sunkBoat() {
        place(2, 63, 0, AIR);
        place(3, 63, 0, AIR);
        solidBoat(41, 3.0, 63.0, 0.5);
    }

    /** East over the sunk boat with these keys: the lowest the player got, every tick of the walk followed. */
    private double walkOverSunkBoat(PlayerState.Keys keys, int count) throws Colliders.Unknown {
        sunkBoat();
        ticks(5, NONE, -90.0F);
        int start = ticks.size();
        double lowest = Double.MAX_VALUE;
        for (int i = 0; i < count; i++) {
            tick(keys, -90.0F, 0.0F, Vec3d.ZERO);
            lowest = Math.min(lowest, player.y());
        }
        List<MovementTracker.Tick> walk = ticks.subList(start, ticks.size());
        assertTrue(walk.stream().allMatch(t -> t.outcome() == MovementTracker.Outcome.EXPLAINED), String.valueOf(walk));
        assertEquals(List.of(), evidence);
        assertEquals(64.0, player.y(), String.valueOf(player)); // up on the stone beyond the pit
        assertTrue(player.x() > 4.3, String.valueOf(player));
        return lowest;
    }

    @Test
    void aPlayerWalkingOverASunkBoatLandsOnItsTopAndIsFollowed() throws Exception {
        assertEquals(63.5625, walkOverSunkBoat(FORWARD, 30));
    }

    @Test
    void aPlayerSneakingOffAnEdgeOntoASunkBoatIsFollowed() throws Exception {
        // Player.maybeBackOffFromEdge: the boat's top within a step below holds the player (noCollision reads entities)
        assertEquals(63.5625, walkOverSunkBoat(SNEAK_FORWARD, 90));
    }

    @Test
    void aClientWalkingThroughASunkBoatIsAFinding() throws Exception {
        sunkBoat();
        clientIgnoresBoats = true;
        ticks(5, NONE, -90.0F);
        ticks(30, FORWARD, -90.0F);
        assertEquals(63.0, player.y(), String.valueOf(player)); // in the pit, through the boat
        assertFalse(evidence.isEmpty());
    }

    /** A boat put on the stone beside the player, its push box meeting the player's; ten ticks standing there. */
    private void besideABoat() throws Colliders.Unknown {
        ticks(5, NONE, 30.0F);
        solidBoat(41, 1.6, 64.0, 0.5); // its box from 0.9125 across, its push box from 0.7125: the player's to 0.8
        ticks(10, NONE, 30.0F);
    }

    @Test
    void aBoatBesideThePlayerPushesItAwayAndIsFollowed() throws Exception {
        int start = ticks.size() + 5;
        besideABoat();
        List<MovementTracker.Tick> stand = ticks.subList(start, ticks.size());
        assertTrue(stand.stream().allMatch(t -> t.outcome() == MovementTracker.Outcome.EXPLAINED), String.valueOf(stand));
        assertEquals(List.of(), evidence);
        assertTrue(boatPushes > 0);
        assertTrue(player.x() < 0.5, String.valueOf(player));
    }

    @Test
    void aClientNotPushedByABoatBesideItIsAFinding() throws Exception {
        ignorePushes = true;
        besideABoat();
        assertFalse(evidence.isEmpty());
    }

    @Test
    void aBoatPushesThePlayerOnlyFromNoHigherThanItsBottom() throws Exception {
        // east: up onto a slab beside a boat on the stone (its push box met, the feet above its bottom: no push), up onto the
        // boat, across, down onto the stone past it
        int bottomSlab = STATES.stateOf("minecraft:stone_slab", "type=bottom,waterlogged=false");
        place(2, 64, 0, bottomSlab);
        solidBoat(41, 3.5, 64.0, 0.5);
        ticks(5, NONE, -90.0F);
        int start = ticks.size();
        double highest = 0.0;
        boolean pushedOnSlab = false;
        for (int i = 0; i < 30; i++) {
            int pushes = boatPushes;
            tick(FORWARD, -90.0F, 0.0F, Vec3d.ZERO);
            highest = Math.max(highest, player.y());
            pushedOnSlab |= boatPushes > pushes && player.y() == 64.5;
        }
        ticks(10, NONE, -90.0F);
        List<MovementTracker.Tick> walk = ticks.subList(start, ticks.size());
        assertTrue(walk.stream().allMatch(t -> t.outcome() == MovementTracker.Outcome.EXPLAINED), String.valueOf(walk));
        assertEquals(List.of(), evidence);
        assertEquals(64.5625, highest);
        assertFalse(pushedOnSlab);
        assertTrue(player.x() > 4.5 && player.y() == 64.0, String.valueOf(player));
    }

    /**
     * Standing on a boat the server moves a little (as a boat floating after a dismount): the client interpolates it in the
     * boat's own tick, after the player's (it joined the tick list later), so each of the player's ticks meets its box where
     * the boat's last tick left it.
     */
    @Test
    void standingOnABoatThatInterpolatesIsFollowed() throws Exception {
        int bottomSlab = STATES.stateOf("minecraft:stone_slab", "type=bottom,waterlogged=false");
        place(2, 64, 0, bottomSlab);
        solidBoat(41, 3.5, 64.0, 0.5);
        ticks(5, NONE, -90.0F);
        while (!(player.y() == 64.5625 && player.x() > 3.2)) {
            tick(FORWARD, -90.0F, 0.0F, Vec3d.ZERO);
        }
        ticks(10, NONE, -90.0F);
        assertEquals(64.5625, player.y(), String.valueOf(player));
        Vec3d target = new Vec3d(3.51, 64.0 - 1.0E-8, 0.5);
        out(new ClientboundPacket.EntityPositionSync(41, target, Vec3d.ZERO, 0.0F, 0.0F, false));
        sync();
        int start = ticks.size();
        double[] at = boats.getFirst();
        for (int steps = 3; steps > 0; steps--) {
            tick(NONE, -90.0F, 0.0F, Vec3d.ZERO); // the player's tick, then the boat's: InterpolationHandler.interpolate
            double d = 1.0 / steps;
            boats.set(0, new double[] {VanillaMath.lerp(d, at[0], target.x()), VanillaMath.lerp(d, at[1], target.y()), VanillaMath.lerp(d, at[2], target.z())});
            at = boats.getFirst();
        }
        ticks(5, NONE, -90.0F);
        List<MovementTracker.Tick> still = ticks.subList(start, ticks.size());
        assertTrue(still.stream().allMatch(t -> t.outcome() == MovementTracker.Outcome.EXPLAINED), String.valueOf(still));
        assertEquals(List.of(), evidence);
        assertEquals(64.5625, player.y(), String.valueOf(player)); // 1.0E-8 above the boat's top: below Shapes.collide's 1.0E-7
        tick(NONE, -90.0F, 0.0F, new Vec3d(0.0, 0.25, 0.0));
        assertTrue(count(MovementTracker.Outcome.UNEXPLAINED) >= 1, String.valueOf(ticks.subList(start, ticks.size())));
    }

    @Test
    void dismountBackToLastOnFootPositionSendingRotationOnlyReanchorsAtOnce() throws Exception {
        // Stand on foot until positionReminder reaches 18 (so the first tick back on foot is 19 -> Rot only,
        // and the second tick back on foot reaches 20 -> Pos packet).
        ticks(19, NONE, 30.0F);
        assertEquals(18, reminder);
        double landX = sentX;
        double landY = sentY;
        double landZ = sentZ;
        boatOnGround(6.5, 6.5);
        mount(6.5, 6.5);
        for (int i = 0; i < 6; i++) {
            rideTick(NONE, Vec3d.ZERO);
        }
        out(new ClientboundPacket.SetPassengers(BOAT, new int[] {}));
        int id = ++teleportId;
        out(new ClientboundPacket.PlayerPosition(id, new Vec3d(landX, landY, landZ), Vec3d.ZERO, 0.0F, 0.0F, Set.of()));
        out(new ClientboundPacket.RemoveEntities(new int[] {BOAT}));
        sync();
        player = new PlayerState(landX, landY, landZ, Vec3d.ZERO, 0.0F, 0.0F, false, false, false, false, false, 0.0,
                false, false, false, PlayerState.Pose.STANDING, NONE, 0, 0, 0, null, false, Vec3d.ZERO,
                false, false, false, false, null, 0);
        in(new ServerboundPacket.AcceptTeleportation(id));
        in(new ServerboundPacket.MovePlayer(landX, landY, landZ, 0.0F, 0.0F, true, true, false, false));

        int dismountIdx = ticks.size();
        ticks(5, NONE, 0.0F);
        List<MovementTracker.Tick> post = ticks.subList(dismountIdx, ticks.size());
        assertEquals("anchored: dismounted", post.getFirst().reason(), String.valueOf(post));
        assertTrue(post.subList(1, post.size()).stream().allMatch(t -> t.outcome() == MovementTracker.Outcome.EXPLAINED), String.valueOf(post));
        assertEquals(0, count(MovementTracker.Outcome.UNEXPLAINED), String.valueOf(post));
        assertEquals(List.of(), evidence);
        tick(NONE, 0.0F, 0.0F, new Vec3d(0.0, 0.25, 0.0));
        assertTrue(count(MovementTracker.Outcome.UNEXPLAINED) >= 1, String.valueOf(ticks.subList(dismountIdx, ticks.size())));
    }

    @Test
    void dismountBackToLastOnFootPositionWithStatusOnlySecondTickReanchorsAtOnce() throws Exception {
        // Stand on foot with positionReminder = 5 so tick 1 back on foot sends Rot (reminder=6),
        // tick 2 sends StatusOnly(onGround=true) (reminder=7), tick 3 sends nothing (reminder=8).
        ticks(6, NONE, 30.0F);
        assertEquals(5, reminder);
        double landX = sentX;
        double landY = sentY;
        double landZ = sentZ;
        boatOnGround(6.5, 6.5);
        mount(6.5, 6.5);
        for (int i = 0; i < 6; i++) {
            rideTick(NONE, Vec3d.ZERO);
        }
        out(new ClientboundPacket.SetPassengers(BOAT, new int[] {}));
        int id = ++teleportId;
        out(new ClientboundPacket.PlayerPosition(id, new Vec3d(landX, landY, landZ), Vec3d.ZERO, 0.0F, 0.0F, Set.of()));
        out(new ClientboundPacket.RemoveEntities(new int[] {BOAT}));
        sync();
        player = new PlayerState(landX, landY, landZ, Vec3d.ZERO, 0.0F, 0.0F, false, false, false, false, false, 0.0,
                false, false, false, PlayerState.Pose.STANDING, NONE, 0, 0, 0, null, false, Vec3d.ZERO,
                false, false, false, false, null, 0);
        in(new ServerboundPacket.AcceptTeleportation(id));
        in(new ServerboundPacket.MovePlayer(landX, landY, landZ, 0.0F, 0.0F, true, true, false, false));

        int dismountIdx = ticks.size();
        ticks(5, NONE, 0.0F);
        List<MovementTracker.Tick> post = ticks.subList(dismountIdx, ticks.size());
        assertEquals("anchored: dismounted", post.getFirst().reason(), String.valueOf(post));
        assertTrue(post.subList(1, post.size()).stream().allMatch(t -> t.outcome() == MovementTracker.Outcome.EXPLAINED), String.valueOf(post));
        assertEquals(0, count(MovementTracker.Outcome.UNEXPLAINED), String.valueOf(post));
        assertEquals(List.of(), evidence);
        tick(NONE, 0.0F, 0.0F, new Vec3d(0.0, 0.25, 0.0));
        assertTrue(count(MovementTracker.Outcome.UNEXPLAINED) >= 1, String.valueOf(ticks.subList(dismountIdx, ticks.size())));
    }

    @Test
    void absoluteTeleportBackToLastOnFootPositionWithoutPositionPacketReanchorsAtStage2() throws Exception {
        // Stand on foot with reminder=5, lose tracking via SetCamera, then absolute zero-delta teleport back to
        // exact xLast/yLast/zLast so both Stage 1 (onGround=false) and Stage 2 (onGround=true) send StatusOnly.
        ticks(6, NONE, 0.0F);
        assertEquals(5, reminder);
        double landX = sentX;
        double landY = sentY;
        double landZ = sentZ;
        out(new ClientboundPacket.SetCamera(999));
        sync();
        in(new ServerboundPacket.ClientTickEnd()); // not controlled camera: sendPosition() does not run
        out(new ClientboundPacket.SetCamera(SELF));
        sync();

        teleport(landX, landY, landZ, 0.0F, 0.0F);
        int tpStart = ticks.size();
        ticks(2, NONE, 0.0F);
        assertEquals("anchored: teleported", ticks.getLast().reason(), String.valueOf(ticks.subList(tpStart, ticks.size())));
        int walkStart = ticks.size();
        ticks(4, FORWARD, 0.0F);
        assertTrue(ticks.subList(walkStart, ticks.size()).stream().allMatch(t -> t.outcome() == MovementTracker.Outcome.EXPLAINED),
                String.valueOf(ticks.subList(walkStart, ticks.size())));
        assertEquals(0, count(MovementTracker.Outcome.UNEXPLAINED), String.valueOf(ticks));
        assertEquals(List.of(), evidence);
        tick(FORWARD, 0.0F, 0.0F, new Vec3d(0.0, 0.25, 0.0));
        assertTrue(count(MovementTracker.Outcome.UNEXPLAINED) >= 1, String.valueOf(ticks.subList(walkStart, ticks.size())));
    }
}
