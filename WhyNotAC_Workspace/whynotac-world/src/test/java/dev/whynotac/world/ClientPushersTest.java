package dev.whynotac.world;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.whynotac.math.vanilla.PositionCodec;
import dev.whynotac.math.vanilla.VanillaMath;
import dev.whynotac.math.vector.Vec3d;
import dev.whynotac.protocol.packet.ClientboundPacket;
import dev.whynotac.protocol.packet.ServerboundPacket;
import dev.whynotac.protocol.session.TimelineEvent;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * {@link ClientEntities#pushers}: which living entities' ticks meet the player's box, ticking before it or after it,
 * and where that is not known.
 */
class ClientPushersTest {

    private static final ClientboundPacket.Dimension OVERWORLD = new ClientboundPacket.Dimension("minecraft:overworld", -64, 384);
    private static final int SELF = 1;
    private static final UUID ALICE = new UUID(1, 2);
    /** The player's box standing at (0.5, 64, 0.5). */
    private static final double[] BOX = {0.2, 64.0, 0.2, 0.8, 65.8, 0.8};

    private ClientEntities entities;
    private long sequence;
    private int pingId;

    @BeforeEach
    void setUp() {
        entities = new ClientEntities(EntityTypes.vanilla());
        out(new ClientboundPacket.Login(SELF, 8, OVERWORLD));
        out(new ClientboundPacket.ChunkCacheCenter(0, 0));
        for (int x = -2; x <= 2; x++) {
            for (int z = -2; z <= 2; z++) {
                out(new ClientboundPacket.LevelChunk(x, z, null));
            }
        }
        sync();
    }

    private void out(ClientboundPacket packet) {
        entities.onEvent(new TimelineEvent.Outbound(sequence++, sequence, packet));
    }

    private void tick() {
        entities.onEvent(new TimelineEvent.Inbound(sequence++, sequence, 0, new ServerboundPacket.ClientTickEnd()));
    }

    private int ping() {
        int id = ++pingId;
        out(new ClientboundPacket.Ping(id));
        return id;
    }

    private void sync() {
        int id = ping();
        entities.onEvent(new TimelineEvent.Acknowledged(sequence++, sequence, id, 0, 0));
    }

    private static ClientboundPacket.AddEntity add(int id, String type, double x, double y, double z) {
        return ClientboundPacket.AddEntity.received(id, new UUID(0, id), type, x, y, z, Vec3d.ZERO, (byte) 0, (byte) 0, (byte) 0, 0);
    }

    private List<ClientEntities.Pusher> pushers(boolean beforeSelf) {
        return entities.pushers(SELF, BOX[0], BOX[1], BOX[2], BOX[3], BOX[4], BOX[5], beforeSelf, 64.0);
    }

    private void alice() {
        out(new ClientboundPacket.PlayerInfoUpdate(true, true, List.of(new ClientboundPacket.PlayerInfoUpdate.Entry(ALICE, 0))));
        out(ClientboundPacket.AddEntity.received(7, ALICE, EntityTypes.PLAYER, 0.9, 64.0, 0.5, Vec3d.ZERO, (byte) 0, (byte) 0, (byte) 0, 0));
        sync();
    }

    @Test
    void aMobAddedAfterThePlayerPushesAfterItsTickOnceItTicked() {
        out(add(5, "minecraft:zombie", 0.9, 64.0, 0.6));
        sync();
        assertEquals(List.of(), pushers(false), "not ticked yet");
        tick();
        assertEquals(List.of(new ClientEntities.Pusher(5, 0.9, 0.6, new UUID(0, 5).toString())), pushers(false));
        assertEquals(List.of(), pushers(true), "it ticks after the player");
    }

    @Test
    void entitiesApartOrThatPushNoPlayerDoNot() {
        out(add(5, "minecraft:zombie", 1.11, 64.0, 0.5)); // its box (0.81..1.41) does not meet the player's (..0.8)
        out(add(6, "minecraft:bat", 0.6, 64.5, 0.5));
        out(add(7, "minecraft:armor_stand", 0.5, 64.0, 0.6));
        out(add(8, "minecraft:parrot", 0.4, 64.0, 0.5));
        out(add(9, "minecraft:item", 0.5, 64.0, 0.5));
        sync();
        tick();
        assertEquals(List.of(), pushers(false));
        assertEquals(List.of(), pushers(true));
    }

    @Test
    void aTamableAnimalsTeamIsNotKnownByItsName() {
        out(add(5, "minecraft:wolf", 0.9, 64.0, 0.6));
        sync();
        tick();
        assertEquals(List.of(new ClientEntities.Pusher(5, 0.9, 0.6, null)), pushers(false));
    }

    @Test
    void aPlayerAddedBeforeARespawnTicksBeforeThePlayerAndAMobIsNotKnown() {
        alice();
        tick();
        assertEquals(List.of(new ClientEntities.Pusher(7, 0.9, 0.5, null)), pushers(false), "added after the login: after the player");
        out(new ClientboundPacket.Respawn(OVERWORLD, 0, 0)); // a new LocalPlayer, last in the tick list
        sync();
        tick();
        assertEquals(List.of(new ClientEntities.Pusher(7, 0.9, 0.5, null)), pushers(true), "players are always ticking: before the new player");
        assertEquals(List.of(), pushers(false));
        out(add(5, "minecraft:zombie", 0.5, 64.0, 0.1));
        sync();
        tick();
        assertEquals(List.of(new ClientEntities.Pusher(5, 0.5, 0.1, new UUID(0, 5).toString())), pushers(false), "added after the respawn");
    }

    @Test
    void aMobFromBeforeARespawnHasNoKnownPlaceInTheTickList() {
        out(add(5, "minecraft:zombie", 0.9, 64.0, 0.6));
        out(new ClientboundPacket.Respawn(OVERWORLD, 0, 0));
        sync();
        tick();
        assertNull(pushers(true));
        assertNull(pushers(false));
    }

    @Test
    void aMoveTheClientMayNotHaveHandledLeavesThePushUnknown() {
        out(add(5, "minecraft:zombie", 1.2, 64.0, 0.5)); // its box from 0.9: apart
        sync();
        tick();
        assertEquals(List.of(), pushers(false));
        out(new ClientboundPacket.MoveEntity(5, (short) PositionCodec.delta(1.2, 0.7), (short) 0, (short) 0, (byte) 0, (byte) 0, true, true, false));
        ping(); // not answered: the client may have moved it before the tick (a third of the way: its box from 0.73) or not
        tick();
        assertNull(pushers(false));
        // each way it may have gone: not moved, apart; moved, against the player
        double moved = VanillaMath.lerp(1.0 / 3.0, 1.2, PositionCodec.decode(PositionCodec.encode(1.2) + PositionCodec.delta(1.2, 0.7)));
        List<List<ClientEntities.Pusher>> alternatives = alternatives(false);
        assertEquals(Set.of(List.of(), List.of(new ClientEntities.Pusher(5, moved, 0.5, new UUID(0, 5).toString()))), Set.copyOf(alternatives));
        assertEquals(2, alternatives.size());
        assertEquals(List.of(List.of()), alternatives(true), "it ticks after the player");
    }

    private List<List<ClientEntities.Pusher>> alternatives(boolean beforeSelf) {
        return entities.pusherAlternatives(SELF, BOX[0], BOX[1], BOX[2], BOX[3], BOX[4], BOX[5], beforeSelf, 64.0);
    }

    @Test
    void aPlayerCarryingAPassengerIsNotKnownToBePushedOnlyWhereSomethingMeetsIt() {
        out(add(5, "minecraft:zombie", 0.9, 64.0, 0.6));
        out(add(8, "minecraft:armor_stand", 3.5, 64.0, 3.5));
        sync();
        tick();
        assertEquals(1, pushers(false).size());
        out(new ClientboundPacket.SetPassengers(SELF, new int[] {8}));
        sync();
        tick();
        assertNull(pushers(false), "Entity.push: not while it carries one");
        assertNull(alternatives(false));
        assertEquals("the player carries passengers", entities.whyNotKnown());
        out(new ClientboundPacket.RemoveEntities(new int[] {5}));
        sync();
        tick();
        assertEquals(List.of(), pushers(false), "nothing meets it");
        assertEquals(List.of(List.of()), alternatives(false));
    }

    @Test
    void entitiesThatEachMayPushOrNotAreTakenInEveryCombinationUpToAFew() {
        out(add(5, "minecraft:zombie", 1.2, 64.0, 0.5)); // east of the player, apart
        out(add(6, "minecraft:zombie", -0.2, 64.0, 0.5)); // west, apart
        out(add(7, "minecraft:zombie", 0.5, 64.0, 1.2)); // south, apart
        sync();
        tick();
        assertEquals(List.of(List.of()), alternatives(false));
        out(new ClientboundPacket.MoveEntity(5, (short) PositionCodec.delta(1.2, 0.7), (short) 0, (short) 0, (byte) 0, (byte) 0, true, true, false));
        out(new ClientboundPacket.MoveEntity(6, (short) PositionCodec.delta(-0.2, 0.3), (short) 0, (short) 0, (byte) 0, (byte) 0, true, true, false));
        int unanswered = ping();
        tick();
        List<List<ClientEntities.Pusher>> two = alternatives(false);
        assertEquals(4, two.size(), "each of the two pushes or not: " + two);
        assertEquals(4, Set.copyOf(two).size());
        assertTrue(two.contains(List.of()));
        assertTrue(two.stream().anyMatch(a -> a.size() == 2));
        entities.onEvent(new TimelineEvent.Acknowledged(sequence++, sequence, unanswered, 0, 0));
        tick(); // both against the player now, one tick ahead or not
        assertEquals(4, alternatives(false).size(), String.valueOf(alternatives(false)));
        tick();
        tick(); // at their targets in either way
        assertEquals(1, alternatives(false).size(), String.valueOf(alternatives(false)));
        assertEquals(2, alternatives(false).getFirst().size());
        out(new ClientboundPacket.MoveEntity(7, (short) 0, (short) 0, (short) PositionCodec.delta(1.2, 0.7), (byte) 0, (byte) 0, true, true, false));
        out(new ClientboundPacket.MoveEntity(5, (short) PositionCodec.delta(0.7, 1.2), (short) 0, (short) 0, (byte) 0, (byte) 0, true, true, false));
        out(new ClientboundPacket.MoveEntity(6, (short) PositionCodec.delta(0.3, -0.2), (short) 0, (short) 0, (byte) 0, (byte) 0, true, true, false));
        ping();
        tick();
        assertNull(alternatives(false), "eight ways: more than " + ClientEntities.MAX_PUSH_ALTERNATIVES);
        assertNull(pushers(false));
    }

    /** {@link ClientEntities#solids} around the player's box. */
    private List<ClientEntities.Solid> solids() {
        return entities.solids(SELF, BOX[0] - 1.5, BOX[1] - 1.5, BOX[2] - 1.5, BOX[3] + 1.5, BOX[4] + 1.5, BOX[5] + 1.5, 64.0);
    }

    /**
     * A boat ({@code AbstractBoat.tick}) pushes the player where its box grown by 0.2F across and shrunk by 0.01F up and
     * down meets the player's, from no higher than its bottom ({@code AbstractBoat.push}); it ticks after the player (added
     * after it). Still a collider, but solid where its box is known through the tick.
     */
    @Test
    void aBoatWhosePushBoxMeetsThePlayersBoxPushesItAndIsSolid() {
        out(add(5, "minecraft:oak_boat", 1.6, 64.0, 0.5)); // its box from 0.9125 across, its push box from 0.7125
        sync();
        tick();
        assertEquals(List.of(new ClientEntities.Pusher(5, 1.6, 0.5, new UUID(0, 5).toString())), pushers(false));
        assertEquals(List.of(), pushers(true));
        assertTrue(entities.mayHaveColliderNear(SELF, BOX[0] - 1.5, BOX[1] - 1.5, BOX[2] - 1.5, BOX[3] + 1.5, BOX[4] + 1.5, BOX[5] + 1.5, 64.0));
        float half = 1.375F / 2.0F;
        assertEquals(List.of(new ClientEntities.Solid(5, new Vec3d(1.6, 64.0, 0.5), new EntitySizes.Box(1.6 - half, 64.0, 0.5 - half, 1.6 + half,
                64.0 + 0.5625F, 0.5 + half))), solids());
    }

    @Test
    void aBoatPushesNoPlayerAboveItsBottomNorOneOutsideItsPushBox() {
        out(add(5, "minecraft:oak_boat", 1.6, 63.6, 0.5)); // its push box up to 64.1525: it meets the player's, whose feet are above 63.6
        out(add(6, "minecraft:oak_boat", 0.5, 64.0, -0.7)); // its push box to 0.1875: short of the player's by 0.0125
        sync();
        tick();
        assertEquals(List.of(), pushers(false));
        assertEquals(2, solids().size());
    }

    @Test
    void aMinecartThatMayMeetThePlayerIsACollider() {
        out(add(5, "minecraft:minecart", 0.9, 64.0, 0.5));
        sync();
        tick();
        assertNull(pushers(false));
        assertNull(solids());
        assertTrue(entities.mayHaveColliderNear(SELF, BOX[0] - 1.5, BOX[1] - 1.5, BOX[2] - 1.5, BOX[3] + 1.5, BOX[4] + 1.5, BOX[5] + 1.5, 64.0));
    }

    @Test
    void aBoatTheClientMayOrMayNotHoldIsNotSolid() {
        out(add(5, "minecraft:oak_boat", 1.6, 64.0, 0.5));
        ping(); // not answered: the client may not have processed the boat yet
        tick();
        assertNull(solids());
    }

    @Test
    void livingEntitiesAreNoColliders() {
        out(add(5, "minecraft:villager", 0.9, 64.0, 0.6));
        sync();
        tick();
        assertFalse(entities.mayHaveColliderNear(SELF, BOX[0] - 1.5, BOX[1] - 1.5, BOX[2] - 1.5, BOX[3] + 1.5, BOX[4] + 1.5, BOX[5] + 1.5, 64.0));
        assertTrue(entities.mayHavePusherNear(SELF, BOX[0] - 1.5, BOX[1] - 1.5, BOX[2] - 1.5, BOX[3] + 1.5, BOX[4] + 1.5, BOX[5] + 1.5, 64.0));
    }

    /** A spin attack's sweep counts every entity: a dropped item neither pushes nor collides, but stops a collision ending it. */
    @Test
    void everyEntityCountsForASpinAttack() {
        sync();
        tick();
        assertFalse(entities.mayHaveEntityNear(SELF, BOX[0] - 1.5, BOX[1] - 1.5, BOX[2] - 1.5, BOX[3] + 1.5, BOX[4] + 1.5, BOX[5] + 1.5, 64.0),
                "the player alone");
        out(add(5, "minecraft:item", 0.9, 64.0, 0.5));
        sync();
        tick();
        assertFalse(entities.mayHavePusherNear(SELF, BOX[0] - 1.5, BOX[1] - 1.5, BOX[2] - 1.5, BOX[3] + 1.5, BOX[4] + 1.5, BOX[5] + 1.5, 64.0));
        assertTrue(entities.mayHaveEntityNear(SELF, BOX[0] - 1.5, BOX[1] - 1.5, BOX[2] - 1.5, BOX[3] + 1.5, BOX[4] + 1.5, BOX[5] + 1.5, 64.0));
        // the client simulates a dropped item itself: where the server last put it, widened by the radius
        assertFalse(entities.mayHaveEntityNear(SELF, BOX[0] + 100.0, BOX[1], BOX[2], BOX[3] + 100.0, BOX[4], BOX[5], 64.0), "far from it");
    }

    /** The client controls the boat ({@code MoveVehicle} at the end of its tick, where the boat is after it). */
    private void controlledTick(double x, double y, double z) {
        entities.onEvent(new TimelineEvent.Inbound(sequence++, sequence, 0, new ServerboundPacket.MoveVehicle(new Vec3d(x, y, z), 90.0F, 0.0F, false)));
        tick();
    }

    private boolean colliderAtBox() {
        return entities.mayHaveColliderNear(SELF, BOX[0], BOX[1], BOX[2], BOX[3], BOX[4], BOX[5], 64.0);
    }

    /** Entity.canCollideWith and Entity.push skip the player's own vehicle (isPassengerOfSameVehicle): where it is does not matter. */
    @Test
    void theBoatThePlayerRidesNeitherPushesNorStopsIt() {
        out(add(5, "minecraft:oak_boat", 3.5, 64.0, 0.5));
        sync();
        tick();
        out(new ClientboundPacket.SetPassengers(5, new int[] {SELF}));
        sync();
        tick();
        controlledTick(0.5, 64.0, 0.5); // right where the player's box is
        assertEquals(List.of(), pushers(false));
        assertFalse(colliderAtBox());
        assertTrue(entities.mayHaveEntityNear(SELF, BOX[0], BOX[1], BOX[2], BOX[3], BOX[4], BOX[5], 64.0), "still an entity for a spin attack");
    }

    /** Off the ride, the boat stays where the client's last controlled tick left it, which its MoveVehicle said. */
    @Test
    void aReleasedBoatStaysWhereThePlayerLastSentIt() {
        out(add(5, "minecraft:oak_boat", 3.5, 64.0, 0.5));
        sync();
        tick();
        out(new ClientboundPacket.SetPassengers(5, new int[] {SELF}));
        sync();
        tick();
        controlledTick(2.2, 64.0, 0.5);
        controlledTick(2.0, 64.0, 0.5); // its box from 1.3125: apart from the player's
        out(new ClientboundPacket.SetPassengers(5, new int[0]));
        sync();
        tick();
        assertEquals(List.of(), pushers(false));
        assertFalse(colliderAtBox());
        assertTrue(entities.mayHaveColliderNear(SELF, BOX[0] - 0.6, BOX[1], BOX[2], BOX[3] + 0.6, BOX[4], BOX[5], 64.0), "where it was sent");
    }

    /**
     * A boat added after the player ticks after it ({@code EntityTickList}): one interpolating moves only once the
     * player's tick is over, so the player's met its box where its own tick started.
     */
    @Test
    void aBoatInterpolatingAfterThePlayerStandsWhereItsTickStarted() {
        out(add(5, "minecraft:oak_boat", 1.8, 64.0, 0.5));
        sync();
        tick();
        out(new ClientboundPacket.EntityPositionSync(5, new Vec3d(1.5, 64.0, 0.5), Vec3d.ZERO, 0.0F, 0.0F, true));
        sync();
        tick();
        List<ClientEntities.Solid> solids = solids();
        assertEquals(1, solids.size(), entities.whyNotKnown());
        assertEquals(new Vec3d(1.8, 64.0, 0.5), solids.get(0).position());
        tick();
        assertEquals(List.of(new ClientEntities.Solid(5, new Vec3d(1.7, 64.0, 0.5), new EntitySizes.Box(1.7 - 0.6875, 64.0, 0.5 - 0.6875,
                1.7 + 0.6875, 64.5625, 0.5 + 0.6875))), solids());
    }

    /** A boat from before the player was made may have joined the tick list on either side of it. */
    @Test
    void aBoatInterpolatingFromBeforeTheRespawnIsNotKnown() {
        out(add(5, "minecraft:oak_boat", 1.8, 64.0, 0.5));
        sync();
        tick();
        out(new ClientboundPacket.Respawn(OVERWORLD, 0, 0));
        sync();
        tick();
        assertEquals(1, solids().size(), "still");
        out(new ClientboundPacket.EntityPositionSync(5, new Vec3d(1.5, 64.0, 0.5), Vec3d.ZERO, 0.0F, 0.0F, true));
        sync();
        tick();
        assertNull(solids());
        assertEquals("minecraft:oak_boat that may have moved in its tick", entities.whyNotKnown());
    }
    /**
     * A boat the player sent each tick it rode was not discarded in those ticks (a vehicle discarded in its tick takes
     * its passengers off before LocalPlayer.tick would send): released, it is there, where it was last sent.
     */
    @Test
    void aBoatSentEveryTickOfTheRideIsNeverGone() {
        mountBoat();
        for (double x = 3.3; x > 2.0; x -= 0.2) {
            controlledTick(x, 64.0, 0.5);
            assertFalse(mayBeGone(5));
        }
        controlledTick(2.0, 64.0, 0.5);
        out(new ClientboundPacket.SetPassengers(5, new int[0]));
        sync();
        tick();
        assertFalse(mayBeGone(5));
        List<ClientEntities.Solid> solids = solids();
        assertEquals(1, solids.size());
        assertEquals(new Vec3d(2.0, 64.0, 0.5), solids.get(0).position());
    }

    @Test
    void aBoatRiddenThroughATickWithNoMoveVehicleMayBeGone() {
        mountBoat();
        controlledTick(2.2, 64.0, 0.5);
        tick(); // nothing sent: the client may no longer have ridden it
        assertTrue(mayBeGone(5));
        controlledTick(2.0, 64.0, 0.5);
        out(new ClientboundPacket.SetPassengers(5, new int[0]));
        sync();
        tick();
        assertNull(solids());
    }

    @Test
    void aBoatSentBelowTheWorldMayBeGone() {
        mountBoat();
        controlledTick(3.5, -128.0, 0.5); // at minY - 64: not discarded
        assertFalse(mayBeGone(5));
        controlledTick(3.5, -128.5, 0.5); // the reply to the server's MoveVehicle, say: discarded in its tick there
        assertTrue(mayBeGone(5));
    }

    private void mountBoat() {
        out(add(5, "minecraft:oak_boat", 3.5, 64.0, 0.5));
        sync();
        tick();
        out(new ClientboundPacket.SetPassengers(5, new int[] {SELF}));
        sync();
    }

    private boolean mayBeGone(int id) {
        boolean[] gone = {false};
        entities.forEachPossibleState(id, st -> gone[0] |= !st.present());
        return gone[0];
    }
    /**
     * The client takes no sync for a boat its player controls (handleEntityPositionSync sets the codec's base only:
     * isLocalInstanceAuthoritative), so one that reaches it before the release leaves the boat where the player sent it.
     */
    @Test
    void aSyncWhileThePlayerControlsTheBoatDoesNotMoveIt() {
        mountBoat();
        controlledTick(2.2, 64.0, 0.5);
        controlledTick(2.0, 64.0, 0.5);
        out(new ClientboundPacket.EntityPositionSync(5, new Vec3d(2.0, 64.0, 0.6), Vec3d.ZERO, 0.0F, 0.0F, true));
        out(new ClientboundPacket.SetPassengers(5, new int[0]));
        sync();
        tick();
        assertEquals(List.of(new ClientEntities.Solid(5, new Vec3d(2.0, 64.0, 0.5), new EntitySizes.Box(2.0 - 0.6875, 64.0, 0.5 - 0.6875,
                2.0 + 0.6875, 64.5625, 0.5 + 0.6875))), solids());
    }

    @Test
    void aBoatTheServerMayHaveMovedBeforeTheReleaseIsNotWhereThePlayerSentIt() {
        out(add(5, "minecraft:oak_boat", 3.5, 64.0, 0.5));
        sync();
        tick();
        out(new ClientboundPacket.SetPassengers(5, new int[] {SELF}));
        sync();
        tick();
        controlledTick(2.0, 64.0, 0.5);
        out(new ClientboundPacket.TeleportEntity(5, new Vec3d(30.0, 64.0, 0.5), Vec3d.ZERO, 0.0F, 0.0F, Set.of(), false));
        out(new ClientboundPacket.SetPassengers(5, new int[0]));
        sync();
        tick();
        assertNull(pushers(false));
        assertTrue(colliderAtBox());
    }

    @Test
    void aBoatMountedAndLeftWithNoTickBetweenIsNotKnown() {
        out(add(5, "minecraft:oak_boat", 3.5, 64.0, 0.5));
        sync();
        tick();
        controlledTick(2.0, 64.0, 0.5); // another vehicle's, say: not this boat's
        out(new ClientboundPacket.SetPassengers(5, new int[] {SELF}));
        out(new ClientboundPacket.SetPassengers(5, new int[0]));
        sync();
        tick();
        assertNull(pushers(false));
    }

    /** A respawn discards the old LocalPlayer, which stops riding (Entity.setRemoved): the boat is a collider again. */
    @Test
    void aRespawnInTheSameLevelLeavesTheBoat() {
        out(add(5, "minecraft:oak_boat", 3.5, 64.0, 0.5));
        sync();
        tick();
        out(new ClientboundPacket.SetPassengers(5, new int[] {SELF}));
        sync();
        tick();
        controlledTick(0.9, 64.0, 0.5); // its box meets the player's
        out(new ClientboundPacket.Respawn(OVERWORLD, 0, 0));
        sync();
        tick();
        assertNull(pushers(false));
        assertTrue(colliderAtBox());
    }

    /** Off the ride where it is not known, the next position sync places it again: interpolated there from within 64 blocks, or snapped. */
    @Test
    void aBoatLeftWhereItIsNotKnownIsPlacedAgainByAPositionSync() {
        for (int x = -6; x <= 6; x++) {
            for (int z = -6; z <= 6; z++) {
                out(new ClientboundPacket.LevelChunk(x, z, null)); // every chunk within 64 blocks of it ticks: interpolated, it moves
            }
        }
        out(add(5, "minecraft:oak_boat", 3.5, 64.0, 0.5));
        sync();
        tick();
        out(new ClientboundPacket.SetPassengers(5, new int[] {SELF}));
        out(new ClientboundPacket.SetPassengers(5, new int[0]));
        sync();
        tick();
        out(new ClientboundPacket.EntityPositionSync(5, new Vec3d(4.5, 64.0, 0.5), Vec3d.ZERO, 0.0F, 0.0F, false));
        sync();
        tick();
        assertTrue(colliderAtBox(), "on its way from where it was left");
        for (int i = 0; i < 3; i++) {
            tick();
        }
        assertFalse(colliderAtBox());
        assertEquals(List.of(), pushers(false));
    }
}
