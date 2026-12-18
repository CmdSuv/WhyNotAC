package dev.whynotac.physics;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.whynotac.math.vector.Vec3d;
import dev.whynotac.world.BlockStates;
import dev.whynotac.world.ClientWorld;
import org.junit.jupiter.api.Test;

/**
 * A chunk the client does not hold (1.21.11 bytecode): {@code ClientLevel.hasChunk} answers true for every chunk, so
 * neither {@code LivingEntity.travelInAir}'s {@code level.hasChunkAt} (the server's -0.1, or 0 below the minimum height)
 * nor {@code Entity.touchingUnloadedChunk} (the server's skipped fluids) ever sees one on the client. It reads such a chunk
 * as its empty chunk (void air, no fluid) and falls through it with gravity.
 */
class UnheldChunkTest {

    private static final BlockStates STATES = BlockStates.vanilla();
    private static final int STONE = STATES.firstStateOf("minecraft:stone");
    private static final int AIR = STATES.firstStateOf("minecraft:air");
    private static final int VOID_AIR = STATES.firstStateOf("minecraft:void_air");
    private static final int ICE = STATES.firstStateOf("minecraft:ice");
    private static final int WATER = STATES.firstStateOf("minecraft:water"); // level=0: a source
    private static final PlayerState.Keys NONE = new PlayerState.Keys(false, false, false, false, false, false, false);
    private static final OnFoot.Conditions VANILLA = new OnFoot.Conditions(true, OnFoot.DEFAULT_SPRINT_WINDOW, false, OnFoot.Speed.VANILLA,
            new OnFoot.Effects(0, 0, false, false, false, false), null, false);

    /** Chunk (0, 0) held: stone below y 64, a water source at (15, 64, 0); chunk (1, 0) as {@code beyond} has it. */
    private static Colliders.World world(int beyond, boolean beyondHeld) {
        return new Colliders.World() {
            @Override
            public BlockStates states() {
                return STATES;
            }

            @Override
            public int blockState(int x, int y, int z) {
                if (x >> 4 != 0 || z >> 4 != 0) {
                    return beyond;
                }
                return x == 15 && y == 64 && z == 0 ? WATER : y < 64 ? STONE : AIR;
            }

            @Override
            public boolean isLoaded(int chunkX, int chunkZ) {
                return chunkX == 0 && chunkZ == 0 || beyondHeld;
            }
        };
    }

    private static PlayerState atRest(double x, double y, double z) {
        return new PlayerState(x, y, z, Vec3d.ZERO, 0.0F, 0.0F, false, false, false, false, false, 0.0, false, false, false,
                PlayerState.Pose.STANDING, NONE, 0, 0, 0, null, false, Vec3d.ZERO, false, false, false, false);
    }

    @Test
    void theClientFallsWithGravityInAChunkItDoesNotHold() throws Colliders.Unknown {
        Colliders.World unheld = world(VOID_AIR, false);
        for (double y : new double[] {100.0, -100.0}) { // above and below the minimum height: neither -0.1 nor 0
            PlayerState after = OnFoot.tick(atRest(40.5, y, 0.5), NONE, unheld, VANILLA);
            assertEquals(y, after.y(), "a move from rest goes nowhere");
            assertEquals((0.0 - 0.08) * 0.98F, after.deltaMovement().y(), "gravity, then the drag");
        }
    }

    @Test
    void waterBesideAChunkTheClientDoesNotHoldIsReadAsItIs() throws Colliders.Unknown {
        // The box (15.2 to 15.8) lies in the held chunk; inflated by 1 it reaches chunk (1, 0), which the client does not hold.
        Box box = PlayerState.Pose.STANDING.box(15.5, 64.0, 0.5);
        Vec3d delta = new Vec3d(0.0, -0.0784, 0.0);
        Terrain.FluidPush beside = Terrain.fluidPushing(world(VOID_AIR, false), box, BlockStates.FLUID_WATER, 0.014, delta, true);
        Terrain.FluidPush held = Terrain.fluidPushing(world(AIR, true), box, BlockStates.FLUID_WATER, 0.014, delta, true);
        assertTrue(beside.touching(), "in the source");
        assertEquals((double) (64 + 8.0F / 9.0F) - (64.0 + 0.001), beside.height(), "a source's height above the deflated box's bottom");
        assertEquals(held, beside, "its empty chunk's void air flows the water as the air of a held chunk would");
    }

    /**
     * Stone below y 64 and air above; chunk (1, 0) as the client holds it ({@code beyond}: 0 loaded, 1 none, 2 one it may
     * not have processed yet, which WhyNotAC knows as either: its own blocks or the empty chunk's void air).
     */
    private static Colliders.World ground(int beyond) {
        return ground(beyond, STONE);
    }

    /** As {@link #ground(int)}, chunk (1, 0) {@code floor} below y 64. */
    private static Colliders.World ground(int beyond, int floor) {
        return new Colliders.World() {
            @Override
            public BlockStates states() {
                return STATES;
            }

            private boolean inBeyond(int x, int z) {
                return x >> 4 == 1 && z >> 4 == 0;
            }

            /** As the tracker's view: unknown but where each state it may hold moves the player alike. */
            @Override
            public int blockState(int x, int y, int z) {
                if (inBeyond(x, z) && beyond == 1) {
                    return VOID_AIR;
                }
                int[] possible = possibleStates(x, y, z);
                if (possible != null) {
                    return OnFoot.sameForMovement(STATES, possible) ? possible[possible.length - 1] : ClientWorld.UNKNOWN;
                }
                return y < 64 ? inBeyond(x, z) ? floor : STONE : AIR;
            }

            @Override
            public int[] possibleStates(int x, int y, int z) {
                return inBeyond(x, z) && beyond == 2 ? new int[] {VOID_AIR, y < 64 ? floor : AIR} : null;
            }

            @Override
            public boolean isLoaded(int chunkX, int chunkZ) {
                return !(chunkX == 1 && chunkZ == 0) || beyond == 0;
            }
        };
    }

    private static PlayerState state(double x, double y, double z, Vec3d delta, boolean onGround) {
        return new PlayerState(x, y, z, delta, 0.0F, 0.0F, onGround, false, false, false, false, 0.0, false, false, false,
                PlayerState.Pose.STANDING, NONE, 0, 0, 0, null, false, Vec3d.ZERO, false, false, false, false);
    }

    @Test
    void standingStillInAChunkTheClientMayNotHaveProcessedMovesAsInEither() throws Colliders.Unknown {
        // its ground carried over a teleport: the friction below is read, the same 0.6 for stone and void air
        PlayerState start = state(24.5, 64.0, 0.5, Vec3d.ZERO, true);
        PlayerState either = OnFoot.tick(start, NONE, ground(2), VANILLA);
        assertEquals(OnFoot.tick(start, NONE, ground(0), VANILLA), either);
        assertEquals(OnFoot.tick(start, NONE, ground(1), VANILLA), either);
    }

    @Test
    void aCellTheClientMayHoldStoneOrVoidAirInCountsOnlyWhereTheStoneWouldMeetTheBox() throws Colliders.Unknown {
        Colliders.World either = ground(2);
        // the stone below and beside a player standing on it never meets its box: no collision whichever the client holds
        assertTrue(Colliders.noCollision(either, null, PlayerState.Pose.STANDING.box(24.5, 64.0, 0.5).inflate(-1.0E-7, -1.0E-7, -1.0E-7)));
        // sunk into it, the stone would
        assertThrows(Colliders.Unknown.class, () -> Colliders.noCollision(either, null, PlayerState.Pose.STANDING.box(24.5, 63.9, 0.5)));
    }

    @Test
    void standingOnIceTheClientMayNotHaveProcessedIsNotKnown() throws Colliders.Unknown {
        // its friction (0.98) is not void air's (0.6): the tick would slide differently
        PlayerState start = state(24.5, 64.0, 0.5, new Vec3d(0.1, 0.0, 0.0), true);
        OnFoot.tick(start, NONE, ground(0, ICE), VANILLA);
        assertThrows(Colliders.Unknown.class, () -> OnFoot.tick(start, NONE, ground(2, ICE), VANILLA));
    }

    @Test
    void fallingOntoAChunkTheClientMayNotHaveProcessedIsNotKnown() throws Colliders.Unknown {
        PlayerState start = state(24.5, 64.3, 0.5, new Vec3d(0.0, -0.5, 0.0), false); // lands on its stone, or falls on through it
        assertEquals(64.0, OnFoot.tick(start, NONE, ground(0), VANILLA).y());
        assertTrue(OnFoot.tick(start, NONE, ground(1), VANILLA).y() < 64.0);
        assertThrows(Colliders.Unknown.class, () -> OnFoot.tick(start, NONE, ground(2), VANILLA));
    }

    @Test
    void waterBesideAChunkTheClientMayOrMayNotHoldIsNotKnown() {
        // the source's flow reads its neighbour at x 16, which WhyNotAC does not know
        Box box = PlayerState.Pose.STANDING.box(15.5, 64.0, 0.5);
        assertThrows(Colliders.Unknown.class, () -> Terrain.fluidPushing(world(ClientWorld.UNKNOWN, false), box, BlockStates.FLUID_WATER, 0.014,
                Vec3d.ZERO, true));
    }

    /** The cell at (0, 63, 0) unknown, the client holding one of {@code possible} there. */
    private static Colliders.World supportMayBe(int... possible) {
        return new Colliders.World() {
            @Override
            public BlockStates states() {
                return STATES;
            }

            @Override
            public int blockState(int x, int y, int z) {
                return x == 0 && y == 63 && z == 0 ? ClientWorld.UNKNOWN : VOID_AIR;
            }

            @Override
            public int[] possibleStates(int x, int y, int z) {
                return x == 0 && y == 63 && z == 0 ? possible : new int[] {VOID_AIR};
            }

            @Override
            public boolean isLoaded(int chunkX, int chunkZ) {
                return false;
            }
        };
    }

    @Test
    void theColumnBelowASupportingBlockTheClientMayHoldOrNotIsKnownWhereEachGivesIt() throws Colliders.Unknown {
        // Entity.getOnPos: a forgotten chunk's stone or the empty chunk's void air, neither a wall nor a fence gate
        BlockPos support = new BlockPos(0, 63, 0);
        assertEquals(new BlockPos(0, 62, 0), Terrain.onPos(supportMayBe(VOID_AIR, STONE), support, 0.5, 63.4, 0.5, 0.500001F));
        int wall = STATES.firstStateOf("minecraft:cobblestone_wall");
        assertThrows(Colliders.Unknown.class, () -> Terrain.onPos(supportMayBe(VOID_AIR, wall), support, 0.5, 63.4, 0.5, 0.500001F),
                "a wall keeps the supporting block, void air the column below: not known which");
        assertThrows(Colliders.Unknown.class, () -> Terrain.onPos(supportMayBe(), support, 0.5, 63.4, 0.5, 0.500001F));
    }
}
