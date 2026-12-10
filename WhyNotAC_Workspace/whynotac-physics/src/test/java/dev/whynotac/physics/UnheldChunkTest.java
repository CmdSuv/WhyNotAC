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

    @Test
    void waterBesideAChunkTheClientMayOrMayNotHoldIsNotKnown() {
        // the source's flow reads its neighbour at x 16, which WhyNotAC does not know
        Box box = PlayerState.Pose.STANDING.box(15.5, 64.0, 0.5);
        assertThrows(Colliders.Unknown.class, () -> Terrain.fluidPushing(world(ClientWorld.UNKNOWN, false), box, BlockStates.FLUID_WATER, 0.014,
                Vec3d.ZERO, true));
    }
}
