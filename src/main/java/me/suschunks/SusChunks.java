package me.suschunks;

import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.mojang.math.Transformation;
import me.suschunks.mixin.BlockDisplayInvoker;
import me.suschunks.mixin.DisplayInvoker;
import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import me.suschunks.mixin.TextDisplayInvoker;
import net.minecraft.ChatFormatting;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.protocol.game.ClientboundSoundPacket;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.util.Brightness;
import net.minecraft.world.Container;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.game.ClientboundAddEntityPacket;
import net.minecraft.network.protocol.game.ClientboundRemoveEntitiesPacket;
import net.minecraft.network.protocol.game.ClientboundSetEntityDataPacket;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.entity.Display;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.Property;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.phys.Vec3;
import org.joml.Quaternionf;
import org.joml.Vector3f;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Properties;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

public class SusChunks implements ModInitializer {

    private enum Kind {
        REDSTONE("Redstone movement", 20),
        AMETHYST("Amethyst cluster growth", 5),
        SEAGRASS("Seagrass or kelp growth", 10),
        VINES("Vine growth", 10),
        PLACED("Blocks placed by a player", 5),
        STORAGE("Storage blocks (chests, barrels, furnaces)", 3);

        final String label;
        final int base; // events needed at sensitivity 5

        Kind(String label, int base) {
            this.label = label;
            this.base = base;
        }
    }

    private static final Map<String, Block> COLOURS = Map.of(
            "red", Blocks.RED_STAINED_GLASS,
            "orange", Blocks.ORANGE_STAINED_GLASS,
            "yellow", Blocks.YELLOW_STAINED_GLASS,
            "green", Blocks.LIME_STAINED_GLASS,
            "blue", Blocks.BLUE_STAINED_GLASS,
            "purple", Blocks.PURPLE_STAINED_GLASS,
            "pink", Blocks.PINK_STAINED_GLASS,
            "white", Blocks.WHITE_STAINED_GLASS);

    private static String colour = "red";
    private static int size = 16; // marker width in blocks
    private static int sensitivity = 5; // 1 = strict, 10 = very sensitive

    private record Marker(int shape, List<Integer> ids) {}

    private static final int RANGE = 10; // chunks around you
    /** Flat overlay colours, without transparency. */
    private static final Map<String, Integer> RGB = Map.of(
            "red", 0xFF1010, "orange", 0xFF8800, "yellow", 0xFFE000, "green", 0x30E030,
            "blue", 0x2060FF, "purple", 0xA030E0, "pink", 0xFF60B0, "white", 0xFFFFFF);
    private static final Set<String> PLACED_BLOCKS = new HashSet<>();
    private static final Map<UUID, List<Integer>> LABELS = new HashMap<>();
    private static int lastSound = -1000;

    private static final String[] RATINGS = {"Low", "Medium", "High"};
    private static final String[] AUTO_COLOURS = {"yellow", "orange", "red"};

    private record Key(ResourceKey<Level> dimension, int x, int z) {}

    private static final class Activity {
        final int[] counts = new int[Kind.values().length];
        boolean announced;

        /** 0 low, 1 medium, 2 high: how far past the limit the busiest signal is. */
        int rating() {
            double most = 0;
            for (Kind kind : Kind.values()) {
                most = Math.max(most, (double) counts[kind.ordinal()] / threshold(kind));
            }
            return most >= 5 ? 2 : most >= 2 ? 1 : 0;
        }

        boolean suspicious() {
            for (Kind kind : Kind.values()) {
                if (counts[kind.ordinal()] >= threshold(kind)) return true;
            }
            return false;
        }
    }

    private static int threshold(Kind kind) {
        return Math.max(1, kind.base * (11 - sensitivity) / 6);
    }

    private static final Map<Key, Activity> ACTIVITY = new HashMap<>();
    private static final Set<UUID> VIEWERS = new HashSet<>();
    /** Holograms each viewer currently has: chunk to fake entity id. */
    private static final Map<UUID, Map<Key, Marker>> SHOWN = new HashMap<>();

    public static void record(ServerLevel level, BlockPos pos, BlockState old, BlockState now) {
        boolean redstone = now.is(Blocks.MOVING_PISTON)
                || changed(old, now, BlockStateProperties.POWERED)
                || changed(old, now, BlockStateProperties.POWER)
                || changed(old, now, BlockStateProperties.EXTENDED)
                || ((now.is(Blocks.REDSTONE_TORCH) || now.is(Blocks.REDSTONE_WALL_TORCH)
                        || now.is(Blocks.REDSTONE_LAMP)) && changed(old, now, BlockStateProperties.LIT));
        if (!nearPlayer(level, pos.getX() >> 4, pos.getZ() >> 4)) return;
        Kind kind = null;
        if (redstone) {
            kind = Kind.REDSTONE;
        } else if (!old.is(now.getBlock())) {
            if (now.is(Blocks.SMALL_AMETHYST_BUD) || now.is(Blocks.MEDIUM_AMETHYST_BUD)
                    || now.is(Blocks.LARGE_AMETHYST_BUD) || now.is(Blocks.AMETHYST_CLUSTER)) {
                kind = Kind.AMETHYST;
            } else if (now.is(Blocks.SEAGRASS) || now.is(Blocks.TALL_SEAGRASS) || now.is(Blocks.KELP)) {
                kind = Kind.SEAGRASS;
            } else if (now.is(Blocks.VINE) || now.is(Blocks.CAVE_VINES)) {
                kind = Kind.VINES;
            }
        }
        if (kind != null) add(level, pos, kind);
    }

    public static void placed(ServerLevel level, BlockPos pos) {
        PLACED_BLOCKS.add(level.dimension() + "/" + pos.asLong());
        if (nearPlayer(level, pos.getX() >> 4, pos.getZ() >> 4)) add(level, pos, Kind.PLACED);
    }

    private static boolean near(ServerPlayer player, int x, int z) {
        return Math.abs((player.getBlockX() >> 4) - x) <= RANGE
                && Math.abs((player.getBlockZ() >> 4) - z) <= RANGE;
    }

    private static boolean nearPlayer(ServerLevel level, int x, int z) {
        return level.players().stream().anyMatch(player -> near(player, x, z));
    }

    private static void add(ServerLevel level, BlockPos pos, Kind kind) {
        Key key = new Key(level.dimension(), pos.getX() >> 4, pos.getZ() >> 4);
        Activity a = ACTIVITY.computeIfAbsent(key, k -> new Activity());
        a.counts[kind.ordinal()]++;
        alert(level, key, a);
    }

    /** One purple message and sound the first time a chunk is flagged. */
    private static void alert(ServerLevel level, Key key, Activity a) {
        if (a.announced || !a.suspicious()) return;
        a.announced = true;
        Component message = Component.literal("[SusChunks] Sus chunk at x=" + (key.x() * 16 + 8)
                + " z=" + (key.z() * 16 + 8) + ": " + describe(a)).withStyle(ChatFormatting.LIGHT_PURPLE);
        MinecraftServer server = level.getServer();
        boolean sound = server.getTickCount() - lastSound > 100; // at most one sound per 5 seconds
        if (sound) lastSound = server.getTickCount();
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            if (!allowed(player.createCommandSourceStack())) continue;
            player.sendSystemMessage(message);
            if (sound) {
                player.connection.send(new ClientboundSoundPacket(
                        BuiltInRegistries.SOUND_EVENT.wrapAsHolder(SoundEvents.UI_TOAST_CHALLENGE_COMPLETE),
                        SoundSource.MASTER, player.getX(), player.getY(), player.getZ(), 1f, 1f, 0L));
            }
        }
    }

    /** Counts chests and similar near each player, including ones placed before the mod. */
    private static void countStorage(ServerPlayer player) {
        ServerLevel level = player.level();
        int px = player.getBlockX() >> 4, pz = player.getBlockZ() >> 4;
        for (int x = px - RANGE; x <= px + RANGE; x++) {
            for (int z = pz - RANGE; z <= pz + RANGE; z++) {
                if (!level.hasChunk(x, z)) continue;
                int count = 0;
                for (BlockEntity entity : level.getChunk(x, z).getBlockEntities().values()) {
                    if (entity instanceof Container) count++;
                }
                Key key = new Key(level.dimension(), x, z);
                Activity a = ACTIVITY.get(key);
                if (a == null && count == 0) continue;
                if (a == null) ACTIVITY.put(key, a = new Activity());
                a.counts[Kind.STORAGE.ordinal()] = count;
                alert(level, key, a);
            }
        }
    }

    /** The person hosting the world, or an operator. Cheats are not needed for the host. */
    private static boolean allowed(CommandSourceStack source) {
        ServerPlayer player = source.getPlayer();
        return player != null && (source.getServer().isSingleplayerOwner(player.nameAndId())
                || Commands.hasPermission(Commands.LEVEL_GAMEMASTERS).test(source));
    }

    private static <T extends Comparable<T>> boolean changed(BlockState old, BlockState now, Property<T> p) {
        return old.is(now.getBlock()) && now.hasProperty(p) && !old.getValue(p).equals(now.getValue(p));
    }

    @Override
    public void onInitialize() {
        CommandRegistrationCallback.EVENT.register((dispatcher, registries, environment) ->
                dispatcher.register(Commands.literal("suschunks")
                        .requires(SusChunks::allowed)
                        .executes(context -> toggle(context.getSource()))
                        .then(Commands.literal("reset").executes(context -> reset(context.getSource())))
                        .then(Commands.literal("size")
                                .then(Commands.argument("blocks", IntegerArgumentType.integer(2, 16))
                                        .executes(context -> setSize(context.getSource(),
                                                IntegerArgumentType.getInteger(context, "blocks")))))
                        .then(Commands.literal("scan")
                                .executes(context -> scan(context.getSource(), 3))
                                .then(Commands.argument("chunks", IntegerArgumentType.integer(1, 6))
                                        .executes(context -> scan(context.getSource(),
                                                IntegerArgumentType.getInteger(context, "chunks")))))
                        .then(Commands.literal("colour")
                                .then(Commands.argument("name", StringArgumentType.word())
                                        .executes(context -> setColour(context.getSource(),
                                                StringArgumentType.getString(context, "name")))))
                        .then(Commands.literal("sensitivity")
                                .then(Commands.argument("level", IntegerArgumentType.integer(1, 10))
                                        .executes(context -> setSensitivity(context.getSource(),
                                                IntegerArgumentType.getInteger(context, "level")))))));
        load();

        // Every 2 seconds, show holograms for newly flagged chunks.
        ServerTickEvents.END_SERVER_TICK.register(server -> {
            if (server.getTickCount() % 40 != 0) return;
            for (ServerPlayer player : server.getPlayerList().getPlayers()) {
                if (!allowed(player.createCommandSourceStack())) continue;
                countStorage(player);
                if (VIEWERS.contains(player.getUUID())) show(player);
            }
        });

        // Stops data carrying over when you switch worlds.
        ServerLifecycleEvents.SERVER_STOPPED.register(server -> {
            ACTIVITY.clear();
            VIEWERS.clear();
            SHOWN.clear();
            LABELS.clear();
            PLACED_BLOCKS.clear();
            lastSound = -1000;
        });
    }

    private static int toggle(CommandSourceStack source) throws CommandSyntaxException {
        ServerPlayer player = source.getPlayerOrException();
        if (VIEWERS.remove(player.getUUID())) {
            clearLabels(player);
            hide(player);
            player.sendSystemMessage(Component.literal("Overlay off."));
            return 1;
        }
        VIEWERS.add(player.getUUID());
        show(player);

        int found = 0;
        for (Map.Entry<Key, Activity> entry : ACTIVITY.entrySet()) {
            Key key = entry.getKey();
            Activity a = entry.getValue();
            if (!key.dimension().equals(player.level().dimension()) || !a.suspicious()) continue;
            found++;
            player.sendSystemMessage(Component.literal("Chunk at x=" + (key.x() * 16 + 8) + " z="
                    + (key.z() * 16 + 8) + " | " + RATINGS[a.rating()] + " | " + describe(a)));
        }
        player.sendSystemMessage(Component.literal(
                found + " suspicious chunk(s). Run /suschunks again to turn off."));
        return 1;
    }

    private static int reset(CommandSourceStack source) throws CommandSyntaxException {
        ServerPlayer player = source.getPlayerOrException();
        VIEWERS.remove(player.getUUID());
        hide(player);
        ACTIVITY.clear();
        player.sendSystemMessage(Component.literal("Activity data cleared."));
        return 1;
    }

    private static String describe(Activity a) {
        List<String> parts = new ArrayList<>();
        for (Kind kind : Kind.values()) {
            int count = a.counts[kind.ordinal()];
            if (count >= threshold(kind)) parts.add(kind.label + " (" + count + ")");
        }
        return String.join(", ", parts);
    }

    /** Flat colour over natural ground, a beam into the sky, only for this player. */
    private static void show(ServerPlayer player) {
        ServerLevel level = player.level();
        Map<Key, Marker> shown = SHOWN.computeIfAbsent(player.getUUID(), id -> new HashMap<>());
        shown.keySet().removeIf(key -> !key.dimension().equals(level.dimension()));
        shown.entrySet().removeIf(entry -> {
            if (near(player, entry.getKey().x(), entry.getKey().z())) return false;
            remove(player, entry.getValue());
            return true;
        });

        for (Map.Entry<Key, Activity> entry : ACTIVITY.entrySet()) {
            Key key = entry.getKey();
            if (!entry.getValue().suspicious() || !key.dimension().equals(level.dimension())
                    || !near(player, key.x(), key.z()) || !level.hasChunk(key.x(), key.z())) continue;

            List<int[]> areas = areas(player, key);
            int shape = 1;
            for (int[] area : areas) shape = 31 * shape + java.util.Arrays.hashCode(area);
            Marker old = shown.get(key);
            if (old != null && old.shape() == shape) continue;
            if (old != null) remove(player, old);

            List<Integer> ids = new ArrayList<>();
            int argb = 0x90000000 | RGB.get(colour);
            for (int[] r : areas) ids.add(flat(player, argb, r[0], r[1], r[2], r[3], r[4]));

            int bx = key.x() * 16 + 8, bz = key.z() * 16 + 8;
            ids.add(beam(player, bx, ground(player, bx, bz) + 1, bz));
            shown.put(key, new Marker(shape, ids));
        }
    }

    private static boolean natural(BlockState state) {
        return state.is(BlockTags.DIRT) || state.is(BlockTags.SAND) || state.is(BlockTags.SNOW)
                || state.is(BlockTags.ICE) || state.is(BlockTags.TERRACOTTA)
                || state.is(BlockTags.BASE_STONE_OVERWORLD) || state.is(BlockTags.BASE_STONE_NETHER)
                || state.is(Blocks.GRAVEL) || state.is(Blocks.CLAY) || state.is(Blocks.SANDSTONE)
                || state.is(Blocks.RED_SANDSTONE) || state.is(Blocks.WATER) || state.is(Blocks.END_STONE);
    }

    /** Top of the column, looking past air, trees, grass and flowers. */
    private static int ground(ServerPlayer player, int x, int z) {
        ServerLevel level = player.level();
        int y = level.dimensionType().hasCeiling()
                ? player.getBlockY() + 2
                : level.getHeight(Heightmap.Types.WORLD_SURFACE, x, z) - 1;
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos(x, y, z);
        while (pos.getY() > level.getMinY()) {
            BlockState state = level.getBlockState(pos);
            boolean skip = state.isAir() || state.is(BlockTags.LOGS) || state.is(BlockTags.LEAVES)
                    || state.is(BlockTags.FLOWERS)
                    || (state.canBeReplaced() && state.getFluidState().isEmpty());
            if (!skip) break;
            pos.move(0, -1, 0);
        }
        return pos.getY();
    }

    /** Rectangles {x, y, z, width, depth} of natural ground, leaving gaps at builds. */
    private static List<int[]> areas(ServerPlayer player, Key key) {
        ServerLevel level = player.level();
        int startX = key.x() * 16 + (16 - size) / 2;
        int startZ = key.z() * 16 + (16 - size) / 2;
        Integer[][] height = new Integer[size][size];
        for (int x = 0; x < size; x++) {
            for (int z = 0; z < size; z++) {
                BlockPos pos = new BlockPos(startX + x, ground(player, startX + x, startZ + z), startZ + z);
                if (natural(level.getBlockState(pos))
                        && !PLACED_BLOCKS.contains(level.dimension() + "/" + pos.asLong())) {
                    height[x][z] = pos.getY() + 1;
                }
            }
        }
        List<int[]> areas = new ArrayList<>();
        for (int x = 0; x < size; x++) {
            for (int z = 0; z < size; z++) {
                Integer y = height[x][z];
                if (y == null) continue;
                int d = 1;
                while (z + d < size && y.equals(height[x][z + d])) d++;
                int w = 1;
                grow:
                while (x + w < size) {
                    for (int j = z; j < z + d; j++) {
                        if (!y.equals(height[x + w][j])) break grow;
                    }
                    w++;
                }
                for (int i = x; i < x + w; i++) {
                    for (int j = z; j < z + d; j++) height[i][j] = null;
                }
                areas.add(new int[] {startX + x, y, startZ + z, w, d});
            }
        }
        return areas;
    }

    /** A plain colour rectangle: the background of a blank text display, laid flat. */
    private static int flat(ServerPlayer player, int argb, int x, int y, int z, int w, int d) {
        Display.TextDisplay sheet = new Display.TextDisplay(EntityType.TEXT_DISPLAY, player.level());
        sheet.setPos(x, y + 0.02, z);
        ((TextDisplayInvoker) sheet).suschunks$setText(Component.literal(" "));
        ((TextDisplayInvoker) sheet).suschunks$setBackgroundColor(argb);
        ((DisplayInvoker) sheet).suschunks$setTransformation(new Transformation(
                new Vector3f(0.4f * w, 0f, d), new Quaternionf().rotationX((float) (-Math.PI / 2)),
                new Vector3f(8f * w, 4f * d, 1f), new Quaternionf()));
        return send(player, sheet);
    }

    private static int beam(ServerPlayer player, int x, int y, int z) {
        Display.BlockDisplay beam = new Display.BlockDisplay(EntityType.BLOCK_DISPLAY, player.level());
        beam.setPos(x, y, z);
        ((BlockDisplayInvoker) beam).suschunks$setBlockState(COLOURS.get(colour).defaultBlockState());
        ((DisplayInvoker) beam).suschunks$setTransformation(new Transformation(
                new Vector3f(-0.3f, 0f, -0.3f), new Quaternionf(),
                new Vector3f(0.6f, 320f, 0.6f), new Quaternionf()));
        return send(player, beam);
    }

    /** Sends a fake entity. It is never added to the world, so nothing is saved. */
    private static int send(ServerPlayer player, Display display) {
        ((DisplayInvoker) display).suschunks$setViewRange(20f);
        ((DisplayInvoker) display).suschunks$setBrightness(Brightness.FULL_BRIGHT);
        player.connection.send(new ClientboundAddEntityPacket(display.getId(), display.getUUID(),
                display.getX(), display.getY(), display.getZ(), 0f, 0f,
                display.getType(), 0, Vec3.ZERO, 0));
        player.connection.send(new ClientboundSetEntityDataPacket(
                display.getId(), display.getEntityData().getNonDefaultValues()));
        return display.getId();
    }

    /** Text that faces you and shows through blocks. */
    static void label(ServerPlayer player, Vec3 at, String text) {
        Display.TextDisplay label = new Display.TextDisplay(EntityType.TEXT_DISPLAY, player.level());
        label.setPos(at.x, at.y, at.z);
        ((TextDisplayInvoker) label).suschunks$setText(Component.literal(text));
        ((TextDisplayInvoker) label).suschunks$setBackgroundColor(0xC0601090);
        ((TextDisplayInvoker) label).suschunks$setFlags((byte) 2); // see through walls
        ((DisplayInvoker) label).suschunks$setBillboard(Display.BillboardConstraints.CENTER);
        ((DisplayInvoker) label).suschunks$setTransformation(new Transformation(
                new Vector3f(), new Quaternionf(), new Vector3f(3f, 3f, 3f), new Quaternionf()));
        LABELS.computeIfAbsent(player.getUUID(), id -> new ArrayList<>()).add(send(player, label));
    }

    static void clearLabels(ServerPlayer player) {
        List<Integer> ids = LABELS.remove(player.getUUID());
        if (ids != null) remove(player, new Marker(0, ids));
    }

    private static void remove(ServerPlayer player, Marker marker) {
        for (int id : marker.ids()) player.connection.send(new ClientboundRemoveEntitiesPacket(id));
    }

    private static void hide(ServerPlayer player) {
        Map<Key, Marker> shown = SHOWN.remove(player.getUUID());
        if (shown != null) shown.values().forEach(marker -> remove(player, marker));
    }

    private static int setSize(CommandSourceStack source, int blocks) throws CommandSyntaxException {
        size = blocks;
        return apply(source.getPlayerOrException(), "Marker size set to " + blocks);
    }

    private static int scan(CommandSourceStack source, int radius) throws CommandSyntaxException {
        Scanner.run(source.getPlayerOrException(), radius);
        return 1;
    }

    private static int setColour(CommandSourceStack source, String name) throws CommandSyntaxException {
        ServerPlayer player = source.getPlayerOrException();
        if (!COLOURS.containsKey(name)) {
            player.sendSystemMessage(Component.literal(
                    "Colours: red, orange, yellow, green, blue, purple, pink, white"));
            return 0;
        }
        colour = name;
        return apply(player, "Colour set to " + name);
    }

    private static int setSensitivity(CommandSourceStack source, int value) throws CommandSyntaxException {
        sensitivity = value;
        return apply(source.getPlayerOrException(), "Sensitivity set to " + value);
    }

    private static int apply(ServerPlayer player, String message) {
        save();
        hide(player);
        if (VIEWERS.contains(player.getUUID())) show(player);
        player.sendSystemMessage(Component.literal(message));
        return 1;
    }

    private static Path configFile() {
        return FabricLoader.getInstance().getConfigDir().resolve("suschunks.properties");
    }

    private static void load() {
        if (!Files.exists(configFile())) {
            save();
            return;
        }
        Properties p = new Properties();
        try (Reader reader = Files.newBufferedReader(configFile())) {
            p.load(reader);
            String c = p.getProperty("colour", "red").trim();
            if (COLOURS.containsKey(c)) colour = c;
            size = Math.clamp(Integer.parseInt(p.getProperty("size", "16").trim()), 2, 16);
            sensitivity = Math.clamp(Integer.parseInt(p.getProperty("sensitivity", "5").trim()), 1, 10);
        } catch (IOException | NumberFormatException e) {
            System.err.println("[SusChunks] Bad config, using defaults: " + e.getMessage());
        }
    }

    private static void save() {
        Properties p = new Properties();
        p.setProperty("colour", colour);
        p.setProperty("size", Integer.toString(size));
        p.setProperty("sensitivity", Integer.toString(sensitivity));
        try (Writer writer = Files.newBufferedWriter(configFile())) {
            p.store(writer, "SusChunks: sensitivity is 1 to 10");
        } catch (IOException e) {
            System.err.println("[SusChunks] Could not save config: " + e.getMessage());
        }
    }
}
