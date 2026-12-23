package dev.whynotac.paper.world;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import dev.whynotac.world.BlockStates;
import dev.whynotac.world.Shape;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.Bootstrap;
import net.minecraft.util.Mth;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.BambooSaplingBlock;
import net.minecraft.world.level.block.BambooStalkBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.FlowerBlock;
import net.minecraft.world.level.block.LiquidBlock;
import net.minecraft.world.level.block.MangrovePropaguleBlock;
import net.minecraft.world.level.block.PointedDripstoneBlock;
import net.minecraft.world.level.block.PowderSnowBlock;
import net.minecraft.world.level.block.ScaffoldingBlock;
import net.minecraft.world.level.block.ShulkerBoxBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Property;
import net.minecraft.world.level.material.FlowingFluid;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.shapes.CollisionContext;
import net.minecraft.world.phys.shapes.CubeVoxelShape;
import net.minecraft.world.phys.shapes.DiscreteVoxelShape;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * The block-state data whynotac-world ships ({@link BlockStates#RESOURCE}) comes from the official client
 * ({@code tools/realclient/agent/.../BlockDataDump}; the real-client CI job regenerates it and fails on
 * any difference). This test checks it against the server WhyNotAC runs on: every id, block, property,
 * flag, friction and fluid must be equal, and every collision shape must have the same geometry. The
 * one allowed difference is the shape's kind: Paper's collision patches build as {@code ArrayVoxelShape}
 * what vanilla builds as {@code CubeVoxelShape} (equivalent on the power-of-two grids cube shapes use).
 */
class BlockStatesDataTest {

    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    /** Builds the data from the live registry, in global-id order. */
    @SuppressWarnings("deprecation") // blocksMotion(): deprecated for new code, still what movement reads
    static BlockStates generate() throws ReflectiveOperationException {
        Field discreteField = VoxelShape.class.getDeclaredField("shape");
        discreteField.setAccessible(true);
        BlockStates.Builder builder = new BlockStates.Builder(SharedConstants.getCurrentVersion().name());
        for (int id = 0; id < Block.BLOCK_STATE_REGISTRY.size(); id++) {
            BlockState state = Block.BLOCK_STATE_REGISTRY.byId(id);
            if (state == null) {
                fail("no block state with id " + id);
            }
            Block block = state.getBlock();
            VoxelShape collision = state.getCollisionShape(EmptyBlockGetter.INSTANCE, BlockPos.ZERO, CollisionContext.empty());
            VoxelShape outline = state.getShape(EmptyBlockGetter.INSTANCE, BlockPos.ZERO, CollisionContext.empty());
            int flags = 0;
            if (state.isAir()) {
                flags |= BlockStates.AIR;
            }
            if (block.hasDynamicShape()) {
                flags |= BlockStates.DYNAMIC_SHAPE;
            }
            if (block instanceof LiquidBlock || block instanceof PowderSnowBlock || block instanceof ScaffoldingBlock) {
                flags |= BlockStates.CONTEXTUAL_COLLISION;
            }
            if (state.hasOffsetFunction()) {
                flags |= BlockStates.OFFSET;
            }
            if (state.canBeReplaced()) {
                flags |= BlockStates.REPLACEABLE;
            }
            if (state.blocksMotion()) {
                flags |= BlockStates.BLOCKS_MOTION;
            }
            if (state.requiresCorrectToolForDrops()) {
                flags |= BlockStates.TOOL_REQUIRED;
            }
            if (collision == Shapes.block()) {
                flags |= BlockStates.FULL_BLOCK;
            }
            if (state.isSuffocating(EmptyBlockGetter.INSTANCE, BlockPos.ZERO)) {
                flags |= BlockStates.SUFFOCATING;
            }
            flags |= state.isFaceSturdy(EmptyBlockGetter.INSTANCE, BlockPos.ZERO, Direction.NORTH) ? BlockStates.STURDY_NORTH : 0;
            flags |= state.isFaceSturdy(EmptyBlockGetter.INSTANCE, BlockPos.ZERO, Direction.SOUTH) ? BlockStates.STURDY_SOUTH : 0;
            flags |= state.isFaceSturdy(EmptyBlockGetter.INSTANCE, BlockPos.ZERO, Direction.WEST) ? BlockStates.STURDY_WEST : 0;
            flags |= state.isFaceSturdy(EmptyBlockGetter.INSTANCE, BlockPos.ZERO, Direction.EAST) ? BlockStates.STURDY_EAST : 0;
            if (moves(state, outline)) {
                flags |= BlockStates.MOVING_OUTLINE;
            }
            flags |= declares(block.getClass(), INTERACTIVE) ? BlockStates.INTERACTIVE : 0;
            flags |= declares(block.getClass(), REPLACING) ? BlockStates.CUSTOM_REPLACING : 0;
            flags |= declares(block.getClass(), PLACEMENT) ? BlockStates.CUSTOM_PLACEMENT : 0;
            flags |= declares(block.getClass(), REACTIVE) ? BlockStates.NEIGHBOUR_REACTIVE : 0;
            flags |= keepsBlock(block.getClass()) ? BlockStates.UPDATE_KEEPS_BLOCK : 0;
            flags |= declares(block.getClass(), DIG_HOOKS) ? BlockStates.DIG_HOOKED : 0;
            builder.add(BuiltInRegistries.BLOCK.getKey(block).toString(), properties(state),
                    shape(collision, (DiscreteVoxelShape) discreteField.get(collision)), shape(outline, (DiscreteVoxelShape) discreteField.get(outline)),
                    flags, block.getFriction(), block.getSpeedFactor(),
                    block.getJumpFactor(), state.getDestroySpeed(EmptyBlockGetter.INSTANCE, BlockPos.ZERO), fluid(state.getFluidState()));
        }
        return builder.build();
    }

    private static final java.lang.reflect.Method[] INTERACTIVE = methods(net.minecraft.world.level.block.state.BlockBehaviour.class,
            "useItemOn", "useWithoutItem");
    private static final java.lang.reflect.Method[] REPLACING = methods(net.minecraft.world.level.block.state.BlockBehaviour.class, "canBeReplaced");
    private static final java.lang.reflect.Method[] PLACEMENT = concat(methods(Block.class, "getStateForPlacement", "setPlacedBy"),
            methods(net.minecraft.world.level.block.state.BlockBehaviour.class, "canSurvive"));
    private static final java.lang.reflect.Method[] REACTIVE = methods(net.minecraft.world.level.block.state.BlockBehaviour.class, "updateShape",
            "neighborChanged", "updateIndirectNeighbourShapes");
    private static final java.lang.reflect.Method[] DIG_HOOKS = concat(methods(net.minecraft.world.level.block.state.BlockBehaviour.class, "attack"),
            methods(Block.class, "playerWillDestroy", "destroy"));

    /** The instance methods {@code owner} declares by these names (canBeReplaced: the BlockPlaceContext one). */
    private static java.lang.reflect.Method[] methods(Class<?> owner, String... names) {
        List<java.lang.reflect.Method> out = new java.util.ArrayList<>();
        for (java.lang.reflect.Method m : owner.getDeclaredMethods()) {
            if (List.of(names).contains(m.getName()) && !java.lang.reflect.Modifier.isStatic(m.getModifiers())
                    && (!m.getName().equals("canBeReplaced") || m.getParameterTypes()[1] == net.minecraft.world.item.context.BlockPlaceContext.class)) {
                out.add(m);
            }
        }
        assertEquals(names.length, out.size(), owner + " " + List.of(names) + ": " + out);
        return out.toArray(java.lang.reflect.Method[]::new);
    }

    private static java.lang.reflect.Method[] concat(java.lang.reflect.Method[] a, java.lang.reflect.Method[] b) {
        java.lang.reflect.Method[] out = java.util.Arrays.copyOf(a, a.length + b.length);
        System.arraycopy(b, 0, out, a.length, b.length);
        return out;
    }

    /** The classes whose updateShape is read to keep the block ({@code BlockDataDump}'s keepingUpdateShape). */
    private static final java.util.Set<Class<?>> KEEPING_UPDATE_SHAPE = java.util.Set.of(net.minecraft.world.level.block.SnowyDirtBlock.class,
            net.minecraft.world.level.block.FallingBlock.class, net.minecraft.world.level.block.SugarCaneBlock.class,
            net.minecraft.world.level.block.CactusBlock.class);

    /** As {@code BlockDataDump.keepsBlock}: the reactive methods declared are updateShape in {@link #KEEPING_UPDATE_SHAPE} only. */
    private static boolean keepsBlock(Class<?> k) {
        boolean any = false;
        for (Class<?> c = k; c != Block.class && c != null; c = c.getSuperclass()) {
            for (java.lang.reflect.Method m : REACTIVE) {
                try {
                    if (java.lang.reflect.Modifier.isStatic(c.getDeclaredMethod(m.getName(), m.getParameterTypes()).getModifiers())) {
                        continue;
                    }
                } catch (NoSuchMethodException e) {
                    continue;
                }
                if (!m.getName().equals("updateShape") || !KEEPING_UPDATE_SHAPE.contains(c)) {
                    return false;
                }
                any = true;
            }
        }
        return any;
    }

    /** As {@code BlockDataDump.declares}: a class from {@code k} up to Block's subclass declares one of the methods. */
    private static boolean declares(Class<?> k, java.lang.reflect.Method[] methods) {
        for (Class<?> c = k; c != Block.class && c != null; c = c.getSuperclass()) {
            for (java.lang.reflect.Method m : methods) {
                try {
                    if (!java.lang.reflect.Modifier.isStatic(c.getDeclaredMethod(m.getName(), m.getParameterTypes()).getModifiers())) {
                        return true;
                    }
                } catch (NoSuchMethodException e) {
                    // not declared here
                }
            }
        }
        return false;
    }

    /** Whether the outline somewhere differs from the origin's ({@code BlockDataDump}'s positions: an offset hashes x and z). */
    private static boolean moves(BlockState state, VoxelShape outline) {
        List<AABB> boxes = outline.toAabbs();
        for (int i = 0; i < 64; i++) {
            BlockPos at = new BlockPos(i * 37 - 1000, i % 7 * 9 - 30, 1000 - i * 53);
            if (!boxes.equals(state.getShape(EmptyBlockGetter.INSTANCE, at, CollisionContext.empty()).toAabbs())) {
                return true;
            }
        }
        return false;
    }

    private static String properties(BlockState state) {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<Property<?>, Comparable<?>> entry : state.getValues().entrySet()) {
            if (!sb.isEmpty()) {
                sb.append(',');
            }
            sb.append(entry.getKey().getName()).append('=').append(valueName(entry.getKey(), entry.getValue()));
        }
        return sb.toString();
    }

    @SuppressWarnings("unchecked")
    private static <T extends Comparable<T>> String valueName(Property<T> property, Comparable<?> value) {
        return property.getName((T) value);
    }

    private static Shape shape(VoxelShape shape, DiscreteVoxelShape discrete) {
        int sx = discrete.getXSize();
        int sy = discrete.getYSize();
        int sz = discrete.getZSize();
        long[] full = new long[(sx * sy * sz + 63) >>> 6];
        for (int x = 0; x < sx; x++) {
            for (int y = 0; y < sy; y++) {
                for (int z = 0; z < sz; z++) {
                    if (discrete.isFull(x, y, z)) {
                        int bit = (x * sy + y) * sz + z;
                        full[bit >>> 6] |= 1L << bit;
                    }
                }
            }
        }
        List<AABB> aabbs = shape.toAabbs();
        double[] boxes = new double[aabbs.size() * 6];
        for (int i = 0; i < aabbs.size(); i++) {
            AABB b = aabbs.get(i);
            System.arraycopy(new double[] {b.minX, b.minY, b.minZ, b.maxX, b.maxY, b.maxZ}, 0, boxes, i * 6, 6);
        }
        return new Shape(shape instanceof CubeVoxelShape ? Shape.Kind.CUBE : Shape.Kind.ARRAY, shape.getCoords(Direction.Axis.X).toDoubleArray(),
                shape.getCoords(Direction.Axis.Y).toDoubleArray(), shape.getCoords(Direction.Axis.Z).toDoubleArray(), full, boxes);
    }

    private static String fluid(FluidState fluid) {
        if (fluid.isEmpty()) {
            return "";
        }
        boolean falling = fluid.hasProperty(FlowingFluid.FALLING) && fluid.getValue(FlowingFluid.FALLING);
        return BuiltInRegistries.FLUID.getKey(fluid.getType()) + "/" + fluid.getAmount() + "/" + (falling ? 1 : 0);
    }

    /**
     * {@code ClientWorld.MENU_BLOCKS}: each name is a block whose {@code useWithoutItem} is one of the methods read in the
     * client's bytecode (they only return SUCCESS off the server), and none declares {@code useItemOn}, so an empty hand
     * reaches {@code useWithoutItem} and the client changes no block.
     */
    @Test
    void theMenuBlocksAreTheReadClassesAndDeclareNoItemUse() throws Exception {
        List<Class<?>> read = List.of(net.minecraft.world.level.block.ChestBlock.class, net.minecraft.world.level.block.EnderChestBlock.class,
                net.minecraft.world.level.block.BarrelBlock.class, net.minecraft.world.level.block.CraftingTableBlock.class,
                net.minecraft.world.level.block.SmithingTableBlock.class, net.minecraft.world.level.block.AbstractFurnaceBlock.class,
                net.minecraft.world.level.block.HopperBlock.class, net.minecraft.world.level.block.DispenserBlock.class,
                net.minecraft.world.level.block.BrewingStandBlock.class, net.minecraft.world.level.block.StonecutterBlock.class,
                net.minecraft.world.level.block.LoomBlock.class, net.minecraft.world.level.block.GrindstoneBlock.class,
                net.minecraft.world.level.block.CartographyTableBlock.class, net.minecraft.world.level.block.EnchantingTableBlock.class,
                net.minecraft.world.level.block.AnvilBlock.class, net.minecraft.world.level.block.CrafterBlock.class);
        java.lang.reflect.Method useWithoutItem = methods(net.minecraft.world.level.block.state.BlockBehaviour.class, "useWithoutItem")[0];
        java.lang.reflect.Method[] useItemOn = methods(net.minecraft.world.level.block.state.BlockBehaviour.class, "useItemOn");
        java.util.Set<String> seen = new java.util.TreeSet<>();
        for (Block block : BuiltInRegistries.BLOCK) {
            String name = BuiltInRegistries.BLOCK.getKey(block).toString();
            if (!dev.whynotac.world.ClientWorld.MENU_BLOCKS.contains(name)) {
                continue;
            }
            seen.add(name);
            assertTrue(!declares(block.getClass(), useItemOn), name + " declares useItemOn");
            Class<?> owner = block.getClass();
            while (owner != Block.class) {
                try {
                    owner.getDeclaredMethod(useWithoutItem.getName(), useWithoutItem.getParameterTypes());
                    break;
                } catch (NoSuchMethodException e) {
                    owner = owner.getSuperclass();
                }
            }
            assertTrue(read.contains(owner), name + ": useWithoutItem of " + owner);
        }
        assertEquals(new java.util.TreeSet<>(dev.whynotac.world.ClientWorld.MENU_BLOCKS), seen);
    }

    /** {@code Digging.brokenTo}: a block the client's destroyBlock refuses to break (GameMasterBlock) is never finished. */
    @Test
    void everyGameMasterBlockIsUnbreakable() {
        BlockStates shipped = BlockStates.vanilla();
        int seen = 0;
        for (Block block : BuiltInRegistries.BLOCK) {
            if (block instanceof net.minecraft.world.level.block.GameMasterBlock) {
                for (int s : shipped.statesOfBlock(shipped.firstStateOf(BuiltInRegistries.BLOCK.getKey(block).toString()))) {
                    assertEquals(-1.0F, shipped.destroySpeed(s), shipped.block(s));
                }
                seen++;
            }
        }
        assertTrue(seen >= 5, "game-master blocks: " + seen);
    }

    /**
     * {@code ClientWorld.supportsCentre}: a full block of a fixed shape ({@link BlockStates#FULL_BLOCK}, neither
     * {@link BlockStates#DYNAMIC_SHAPE} nor {@link BlockStates#CONTEXTUAL_COLLISION}) sturdy on its four sides supports a
     * centre on its top and its bottom ({@code Block.canSupportCenter}: {@code isFaceSturdy(direction, CENTER)}, and down
     * not in {@code #unstable_bottom_center}, vanilla's fence gates, none of them such a block). Its shape is not dynamic,
     * so {@code isFaceSturdy} answers from the state's cache, made in an empty world, in every world. A full collision
     * alone would not do: leaves have no support shape.
     */
    @Test
    void aFullFixedBlockSturdyOnItsSidesSupportsACentreOnItsTopAndBottom() {
        BlockStates shipped = BlockStates.vanilla();
        int sides = BlockStates.STURDY_NORTH | BlockStates.STURDY_SOUTH | BlockStates.STURDY_WEST | BlockStates.STURDY_EAST;
        int seen = 0;
        for (BlockState state : Block.BLOCK_STATE_REGISTRY) {
            int id = Block.getId(state);
            int flags = shipped.flags(id);
            if ((flags & BlockStates.FULL_BLOCK) == 0 || (flags & (BlockStates.DYNAMIC_SHAPE | BlockStates.CONTEXTUAL_COLLISION)) != 0
                    || (flags & sides) != sides) {
                continue;
            }
            assertTrue(!state.getBlock().hasDynamicShape(), shipped.block(id));
            for (Direction d : new Direction[] {Direction.UP, Direction.DOWN}) {
                assertTrue(state.isFaceSturdy(EmptyBlockGetter.INSTANCE, BlockPos.ZERO, d, net.minecraft.world.level.block.SupportType.CENTER),
                        shipped.block(id) + "[" + shipped.properties(id) + "] " + d);
            }
            assertTrue(!(state.getBlock() instanceof net.minecraft.world.level.block.FenceGateBlock), shipped.block(id));
            seen++;
        }
        assertTrue(seen > 500, "full sturdy states: " + seen);
        int leaves = Block.getId(Blocks.OAK_LEAVES.defaultBlockState());
        assertTrue(shipped.has(leaves, BlockStates.FULL_BLOCK) && !shipped.has(leaves, BlockStates.STURDY_NORTH));
        assertTrue(!Blocks.OAK_LEAVES.defaultBlockState().isFaceSturdy(EmptyBlockGetter.INSTANCE, BlockPos.ZERO, Direction.UP,
                net.minecraft.world.level.block.SupportType.CENTER));
    }

    @Test
    void shippedDataMatchesTheServerRegistry() throws Exception {
        BlockStates server = generate();
        BlockStates shipped = BlockStates.vanilla();
        assertEquals(server.minecraftVersion(), shipped.minecraftVersion());
        assertEquals(server.size(), shipped.size(), "block state count");
        assertEquals(BuiltInRegistries.BLOCK.size(), shipped.blockCount(), "block count");
        int kindOnly = 0;
        for (int id = 0; id < server.size(); id++) {
            String where = "state " + id + " (" + server.block(id) + "[" + server.properties(id) + "])";
            assertEquals(server.block(id), shipped.block(id), where);
            assertEquals(server.properties(id), shipped.properties(id), where);
            assertEquals(server.flags(id), shipped.flags(id), where);
            assertEquals(server.friction(id), shipped.friction(id), where);
            assertEquals(server.speedFactor(id), shipped.speedFactor(id), where);
            assertEquals(server.jumpFactor(id), shipped.jumpFactor(id), where);
            assertEquals(server.destroySpeed(id), shipped.destroySpeed(id), where);
            assertEquals(server.fluid(id), shipped.fluid(id), where);
            assertEquals(BuiltInRegistries.BLOCK.getId(Block.stateById(id).getBlock()), shipped.blockId(id), where + ": block registry id");
            assertTrue(shipped.outlineShape(id).sameGeometry(server.outlineShape(id)), where + ": outline geometry differs");
            Shape ours = shipped.collisionShape(id);
            Shape theirs = server.collisionShape(id);
            assertTrue(ours.sameGeometry(theirs), where + ": collision geometry differs");
            if (ours.kind() != theirs.kind()) {
                assertEquals(Shape.Kind.CUBE, ours.kind(), where);
                assertEquals(Shape.Kind.ARRAY, theirs.kind(), where);
                for (int size : new int[] {ours.sizeX(), ours.sizeY(), ours.sizeZ()}) {
                    assertEquals(0, size & size - 1, where + ": a cube shape on a grid of " + size);
                }
                kindOnly++;
            }
        }
        assertTrue(kindOnly > 0, "Paper builds cube shapes as array shapes; if that changed, update this test and its note");
    }

    @Test
    void theOutlinesLeavingTheirCellAreKnown() {
        // a shulker box's outline is its block entity's box, which grows out of the cell as it opens
        BlockStates shipped = BlockStates.vanilla();
        int shulkers = 0;
        for (int id = 0; id < shipped.size(); id++) {
            BlockState state = Block.stateById(id);
            if (state.getBlock() instanceof ShulkerBoxBlock) {
                shulkers++;
                assertTrue(!shipped.outlineInCell(id), shipped.block(id));
            } else {
                assertTrue(!shipped.block(id).endsWith("shulker_box"), shipped.block(id));
            }
        }
        assertEquals(17 * 6, shulkers);
        assertTrue(!shipped.outlineInCell(Block.getId(Blocks.LECTERN.defaultBlockState())));
        assertTrue(!shipped.outlineInCell(Block.getId(Blocks.POPPY.defaultBlockState())));
        assertTrue(shipped.outlineInCell(Block.getId(Blocks.STONE.defaultBlockState())));
        // the outlines that read the player's held item (LightBlock, ScaffoldingBlock) are not taken as exact
        assertTrue(!shipped.outlineExact(Block.getId(Blocks.LIGHT.defaultBlockState())));
        assertTrue(!shipped.outlineExact(Block.getId(Blocks.SCAFFOLDING.defaultBlockState())));
        assertTrue(!shipped.outlineExact(Block.getId(Blocks.WHITE_SHULKER_BOX.defaultBlockState())));
        assertTrue(!shipped.outlineExact(Block.getId(Blocks.POPPY.defaultBlockState())));
        assertTrue(shipped.outlineExact(Block.getId(Blocks.LECTERN.defaultBlockState())));
        assertTrue(shipped.outlineExact(Block.getId(Blocks.MOVING_PISTON.defaultBlockState())));
        // short grass has an offset its outline ignores (TallGrassBlock.getShape)
        int grass = Block.getId(Blocks.SHORT_GRASS.defaultBlockState());
        assertTrue(shipped.has(grass, BlockStates.OFFSET) && shipped.outlineExact(grass) && shipped.outlineInCell(grass));
    }

    @Test
    void theOutlinesThatMoveAreTheOnesTheirBlocksMove() {
        // decompiled 1.21.11: only these getShape methods move the shape by state.getOffset(pos)
        BlockStates shipped = BlockStates.vanilla();
        int moving = 0;
        for (int id = 0; id < shipped.size(); id++) {
            Block block = Block.stateById(id).getBlock();
            boolean moves = block instanceof FlowerBlock || block instanceof BambooStalkBlock || block instanceof BambooSaplingBlock
                    || block instanceof PointedDripstoneBlock || block instanceof MangrovePropaguleBlock;
            assertEquals(moves, shipped.has(id, BlockStates.MOVING_OUTLINE), shipped.block(id) + "[" + shipped.properties(id) + "]");
            assertTrue(!moves || shipped.has(id, BlockStates.OFFSET), shipped.block(id));
            moving += moves ? 1 : 0;
        }
        assertTrue(moving > 0);
    }

    @Test
    void theTextFormatReadsBackToEqualData() throws Exception {
        BlockStates generated = generate();
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (Writer out = new OutputStreamWriter(bytes, StandardCharsets.UTF_8)) {
            generated.write(out);
        }
        assertEquals(generated, BlockStates.read(new ByteArrayInputStream(bytes.toByteArray())));
    }

    @Test
    void knownStatesHaveTheGameValues() throws Exception {
        BlockStates data = generate();
        int stone = Block.getId(Blocks.STONE.defaultBlockState());
        assertEquals("minecraft:stone", data.block(stone));
        assertEquals(1, data.collisionShape(stone).boxCount());
        assertEquals(Shape.Kind.CUBE, BlockStates.vanilla().collisionShape(stone).kind()); // vanilla; Paper: ARRAY
        int ice = Block.getId(Blocks.ICE.defaultBlockState());
        assertEquals(0.98f, data.friction(ice));
        int soulSand = Block.getId(Blocks.SOUL_SAND.defaultBlockState());
        assertEquals(0.4f, data.speedFactor(soulSand));
        int honey = Block.getId(Blocks.HONEY_BLOCK.defaultBlockState());
        assertEquals(0.5f, data.jumpFactor(honey));
        int air = Block.getId(Blocks.AIR.defaultBlockState());
        assertTrue(data.isAir(air) && data.collisionShape(air).isEmpty());
        int water = Block.getId(Blocks.WATER.defaultBlockState());
        assertEquals("minecraft:water/8/0", data.fluid(water));
        assertTrue(data.has(water, BlockStates.CONTEXTUAL_COLLISION));
        int bamboo = Block.getId(Blocks.BAMBOO.defaultBlockState());
        assertTrue(data.has(bamboo, BlockStates.OFFSET) && data.has(bamboo, BlockStates.DYNAMIC_SHAPE));
        assertEquals(Mth.ceillog2(Block.BLOCK_STATE_REGISTRY.size()), data.globalPaletteBits());
    }
}
