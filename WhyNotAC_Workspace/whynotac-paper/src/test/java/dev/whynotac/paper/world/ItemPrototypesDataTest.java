package dev.whynotac.paper.world;

import static org.junit.jupiter.api.Assertions.assertEquals;

import dev.whynotac.world.ItemPrototypes;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.SharedConstants;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.component.AttackRange;
import net.minecraft.world.item.component.UseRemainder;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** The item prototypes whynotac-world ships are the game's own: every registered item's default attack range and use remainder. */
class ItemPrototypesDataTest {

    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    /** The methods through which a use changes the held stack on the client side (MultiPlayerGameMode.useItem, useItemOn, interact, releaseUsingItem, completeUsingItem). */
    private static final List<String> USE_METHODS = List.of("use", "useOn", "interactLivingEntity", "finishUsingItem", "releaseUsing", "onUseTick");

    /**
     * Item classes whose overrides of those methods change nothing in the player's inventory on the client
     * (decompiled 1.21.11, every path read: the changes are inside isClientSide / ServerLevel guards, or are
     * durability, which is ServerLevel-only, or only start using the item).
     */
    private static final java.util.Set<String> CLIENT_STABLE_CLASSES = java.util.Set.of("AxeItem", "HoeItem", "ShovelItem", "ShearsItem", "TridentItem",
            "BowItem", "CrossbowItem", "FishingRodItem", "SpyglassItem", "InstrumentItem", "BrushItem", "FlintAndSteelItem", "MapItem",
            "FoodOnAStickItem", "DebugStickItem", "WrittenBookItem", "WritableBookItem", "LeadItem", "NameTagItem", "DyeItem", "SpawnEggItem",
            "BoatItem", "FireworkRocketItem", "EmptyMapItem", "EnderEyeItem");

    /**
     * What a use does on the client beyond use_effects (decompiled 1.21.11): BrushItem.onUseTick releases the use when the
     * brush is not aimed at a block and BundleItem.onUseTick drops the contents, both without a packet; TridentItem.releaseUsing
     * pushes the player for riptide. No other item class overrides onUseTick or releaseUsing with a client-side effect on
     * the player (BowItem, CrossbowItem and SpyglassItem act in ServerLevel guards or play sounds). Of the classes that
     * override use, BucketItem (MobBucketItem too) and PlaceOnWaterBlockItem change blocks on the client where its ray
     * hits; the others act on the server, on the inventory, or start using the item.
     */
    private static String useKind(Item item) {
        for (Class<?> k = item.getClass(); k != Item.class; k = k.getSuperclass()) {
            switch (k.getSimpleName()) {
                case "BrushItem", "BundleItem" -> {
                    return "self-ending";
                }
                case "TridentItem" -> {
                    return "release-moves";
                }
                case "BucketItem", "PlaceOnWaterBlockItem" -> {
                    return "changes-blocks";
                }
                default -> { }
            }
        }
        return "-";
    }

    /** True if no class between the item's and Item declares one of the use methods, other than the client-stable ones. */
    private static boolean stable(Item item) {
        for (Class<?> k = item.getClass(); k != Item.class; k = k.getSuperclass()) {
            if (CLIENT_STABLE_CLASSES.contains(k.getSimpleName())) {
                continue;
            }
            for (java.lang.reflect.Method m : k.getDeclaredMethods()) {
                if (USE_METHODS.contains(m.getName())) {
                    return false;
                }
            }
        }
        return true;
    }

    /**
     * The tool cell: the default mining speed, then each rule in order as {@code blocks=speed=correctForDrops}, its blocks a
     * tag ({@code #key}) or the block keys in the set's order.
     */
    private static String tool(net.minecraft.world.item.component.Tool tool) {
        if (tool == null) {
            return "-";
        }
        StringBuilder sb = new StringBuilder(Float.toString(tool.defaultMiningSpeed()));
        for (net.minecraft.world.item.component.Tool.Rule rule : tool.rules()) {
            String blocks = rule.blocks().unwrapKey().map(tag -> "#" + tag.location())
                    .orElseGet(() -> String.join(",", rule.blocks().stream().map(b -> b.unwrapKey().orElseThrow().identifier().toString()).toList()));
            sb.append('|').append(blocks).append('=').append(rule.speed().map(String::valueOf).orElse("-")).append('=')
                    .append(rule.correctForDrops().map(String::valueOf).orElse("-"));
        }
        return sb.toString();
    }

    /**
     * Item classes whose {@code useOn} changes neither a block nor the stack on the client (1.21.11 client bytecode, every
     * path read): HoeItem.useOn looks the clicked block up and tests it (reads only), plays a sound, and tills and wears
     * the hoe only where the level is not the client's ({@code isClientSide}); ShovelItem.useOn plays a sound for a path,
     * or for a lit campfire calls {@code CampfireBlock.dowse} (on the client: particles and a game event, which the
     * client's level drops), and sets the block and wears the shovel only where the level is not the client's.
     */
    private static final java.util.Set<String> CLIENT_INERT_USE_ON = java.util.Set.of("HoeItem", "ShovelItem");

    /**
     * {@code plain-use-on} where no class between the item's and Item declares {@code useOn} (Item.useOn returns PASS), or
     * only a {@link #CLIENT_INERT_USE_ON} class does: a use on a block does nothing with the item on the client
     * (ItemStack.useOn calls it alone; MultiPlayerGameMode.performUseItemOn).
     */
    private static String useOn(Item item) {
        for (Class<?> k = item.getClass(); k != Item.class; k = k.getSuperclass()) {
            if (CLIENT_INERT_USE_ON.contains(k.getSimpleName())) {
                continue;
            }
            for (java.lang.reflect.Method m : k.getDeclaredMethods()) {
                if (m.getName().equals("useOn") && !java.lang.reflect.Modifier.isStatic(m.getModifiers())) {
                    return "-";
                }
            }
        }
        return "plain-use-on";
    }

    /**
     * {@code standing>wall} for a torch: a StandingAndWallBlockItem attached downwards whose blocks are a TorchBlock and
     * a WallTorchBlock exactly (StandingAndWallBlockItem.getPlacementState tries the looking directions, the clicked
     * face's opposite first: a TorchBlock's default state where it is down, the WallTorchBlock's state for placement on a
     * side, each where it survives; BaseTorchBlock.canSurvive: Block.canSupportCenter below, up; WallTorchBlock.canSurvive:
     * the face of the block behind sturdy), not consumable and without use_cooldown (as {@link #places}); "-" otherwise.
     */
    private static String torch(Item item) throws ReflectiveOperationException {
        if (item.getClass() != net.minecraft.world.item.StandingAndWallBlockItem.class || item.components().has(DataComponents.CONSUMABLE)
                || item.components().has(DataComponents.USE_COOLDOWN) || item.components().has(DataComponents.BLOCK_STATE)) {
            return "-";
        }
        java.lang.reflect.Field wallField = net.minecraft.world.item.StandingAndWallBlockItem.class.getDeclaredField("wallBlock");
        java.lang.reflect.Field attachmentField = net.minecraft.world.item.StandingAndWallBlockItem.class.getDeclaredField("attachmentDirection");
        wallField.setAccessible(true);
        attachmentField.setAccessible(true);
        net.minecraft.world.level.block.Block standing = ((net.minecraft.world.item.BlockItem) item).getBlock();
        net.minecraft.world.level.block.Block wall = (net.minecraft.world.level.block.Block) wallField.get(item);
        if (standing.getClass() != net.minecraft.world.level.block.TorchBlock.class || wall.getClass() != net.minecraft.world.level.block.WallTorchBlock.class
                || attachmentField.get(item) != net.minecraft.core.Direction.DOWN) {
            return "-";
        }
        return BuiltInRegistries.BLOCK.getKey(standing) + ">" + BuiltInRegistries.BLOCK.getKey(wall);
    }

    /**
     * The block a use on a block places, where that is all BlockItem.useOn may do: the class is BlockItem itself (its
     * subclasses move the placement, place more blocks or another state), the item is not consumable (BlockItem.useOn
     * then eats it when nothing was placed) and has no use cooldown of its own.
     */
    private static String places(Item item) {
        if (item.getClass() != net.minecraft.world.item.BlockItem.class || item.components().has(DataComponents.CONSUMABLE)
                || item.components().has(DataComponents.USE_COOLDOWN)) {
            return "-";
        }
        return BuiltInRegistries.BLOCK.getKey(((net.minecraft.world.item.BlockItem) item).getBlock()).toString();
    }

    /**
     * The items with a canDestroyBlock of their own are {@code Digging.REFUSING_ITEMS}: with any other in hand
     * {@code Item.canDestroyBlock} decides, which passes unless instabuild is true.
     */
    @Test
    void theItemsThatMayRefuseABreakAreKnown() {
        java.util.Set<String> refusing = new java.util.TreeSet<>();
        for (Item item : BuiltInRegistries.ITEM) {
            for (Class<?> k = item.getClass(); k != Item.class; k = k.getSuperclass()) {
                for (java.lang.reflect.Method m : k.getDeclaredMethods()) {
                    if (m.getName().equals("canDestroyBlock") && !java.lang.reflect.Modifier.isStatic(m.getModifiers())) {
                        refusing.add(BuiltInRegistries.ITEM.getKey(item).toString());
                    }
                }
            }
        }
        assertEquals(new java.util.TreeSet<>(dev.whynotac.world.Digging.REFUSING_ITEMS), refusing);
    }

    @Test
    void theShippedPrototypesAreTheGamesOwn() throws IOException, ReflectiveOperationException {
        List<String> lines = new ArrayList<>();
        for (Item item : BuiltInRegistries.ITEM) {
            AttackRange r = item.components().get(DataComponents.ATTACK_RANGE);
            UseRemainder remainder = item.components().get(DataComponents.USE_REMAINDER);
            String range = r == null ? "-"
                    : r.minRange() + ":" + r.maxRange() + ":" + r.minCreativeRange() + ":" + r.maxCreativeRange() + ":" + r.hitboxMargin() + ":" + r.mobFactor();
            if (remainder != null) {
                // The remainder's own components are its prototype's: the table names the item only.
                assertEquals(true, remainder.convertInto().getComponentsPatch().isEmpty(), BuiltInRegistries.ITEM.getKey(item) + "'s remainder has a patch");
            }
            String into = remainder == null ? "-" : BuiltInRegistries.ITEM.getKey(remainder.convertInto().getItem()).toString();
            net.minecraft.world.item.equipment.Equippable equippable = item.components().get(DataComponents.EQUIPPABLE);
            // Item.use swaps a swappable equippable a player may wear with the player's slot (Equippable.swapWithEquipmentSlot)
            String swap = equippable == null || !equippable.swappable() || !equippable.canBeEquippedBy(net.minecraft.world.entity.EntityType.PLAYER) ? "-"
                    : equippable.slot().getSerializedName();
            // Minecraft.startAttack: a piercing weapon in the main hand stabs (ServerboundPlayerAction STAB), it never attacks an entity
            String piercing = item.components().has(DataComponents.PIERCING_WEAPON) ? "piercing" : "-";
            String stable = stable(item) && !item.components().has(DataComponents.CONSUMABLE) && remainder == null && swap.equals("-") ? "stable" : "-";
            // LocalPlayer.isSlowDueToUsingItem / itemUseSpeedMultiplier: the stack's use_effects, UseEffects.DEFAULT without one
            net.minecraft.world.item.component.UseEffects use = item.components().getOrDefault(DataComponents.USE_EFFECTS,
                    net.minecraft.world.item.component.UseEffects.DEFAULT);
            String useEffects = (use.canSprint() ? "sprint" : "slow") + ":" + use.speedMultiplier();
            lines.add(BuiltInRegistries.ITEM.getKey(item) + "\t" + range + "\t" + into + "\t" + swap + "\t" + piercing + "\t" + stable + "\t" + useEffects
                    + "\t" + useKind(item) + "\t" + tool(item.components().get(DataComponents.TOOL)) + "\t" + places(item) + "\t" + useOn(item)
                    + "\t" + torch(item));
        }
        lines.sort(null);
        String table = String.join("\n", lines) + "\n";
        if (!table.equals(ItemPrototypes.vanillaTable())) {
            Path out = Path.of("build/item-prototypes.tsv");
            Files.writeString(out, table, StandardCharsets.UTF_8);
            assertEquals(table, ItemPrototypes.vanillaTable(), "the shipped item-prototypes.tsv differs; the game's is in " + out.toAbsolutePath());
        }
    }
}
