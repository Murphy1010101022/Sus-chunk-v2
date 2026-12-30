package me.suschunks;

import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.Comparator;
import java.util.List;

/** Finds 3x3 tunnels and caves underground in the loaded chunks around a player. */
final class Scanner {
    private static final int MIN_TUNNEL = 8;
    private static final int MIN_CAVE = 200;

    private final int minX, minY, minZ, sx, sy, sz;
    private final BitSet air, solid, used;

    private record Found(int size, String text, String label, Vec3 centre) {}

    private Scanner(ServerLevel level, int cx, int cz, int radius) {
        minX = (cx - radius) * 16;
        minZ = (cz - radius) * 16;
        minY = level.getMinY();
        sx = sz = (radius * 2 + 1) * 16;
        sy = Math.min(level.getHeight(), 384);
        air = new BitSet(sx * sy * sz);
        solid = new BitSet(sx * sy * sz);
        used = new BitSet(sx * sy * sz);

        boolean ceiling = level.dimensionType().hasCeiling();
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        for (int x = 0; x < sx; x++) {
            for (int z = 0; z < sz; z++) {
                int wx = minX + x, wz = minZ + z;
                if (!level.hasChunk(wx >> 4, wz >> 4)) continue;
                int ground = ceiling ? minY + sy
                        : level.getHeight(Heightmap.Types.OCEAN_FLOOR, wx, wz);
                for (int y = 0; y < sy && y + minY < ground; y++) {
                    BlockState state = level.getBlockState(pos.set(wx, y + minY, wz));
                    if (state.isAir()) air.set(index(x, y, z));
                    else if (state.blocksMotion()) solid.set(index(x, y, z));
                }
            }
        }
    }

    private int index(int x, int y, int z) {
        return (x * sz + z) * sy + y;
    }

    private boolean get(BitSet set, int x, int y, int z) {
        return x >= 0 && y >= 0 && z >= 0 && x < sx && y < sy && z < sz && set.get(index(x, y, z));
    }

    /** A 3x3 opening with mostly solid rock around it. a = along the tunnel, b = across. */
    private boolean slice(boolean alongX, int a, int b, int y) {
        for (int w = 0; w < 3; w++) {
            for (int h = 0; h < 3; h++) {
                if (!get(air, alongX ? a : b + w, y + h, alongX ? b + w : a)) return false;
            }
        }
        int walls = 0;
        for (int i = 0; i < 3; i++) {
            if (get(solid, alongX ? a : b + i, y - 1, alongX ? b + i : a)) walls++;
            if (get(solid, alongX ? a : b + i, y + 3, alongX ? b + i : a)) walls++;
            if (get(solid, alongX ? a : b - 1, y + i, alongX ? b - 1 : a)) walls++;
            if (get(solid, alongX ? a : b + 3, y + i, alongX ? b + 3 : a)) walls++;
        }
        return walls >= 8;
    }

    private void tunnels(boolean alongX, List<Found> out) {
        int length = alongX ? sx : sz, width = alongX ? sz : sx;
        for (int b = 0; b < width - 2; b++) {
            for (int y = 0; y < sy - 2; y++) {
                int run = 0;
                for (int a = 0; a <= length; a++) {
                    if (a < length && slice(alongX, a, b, y)) {
                        run++;
                        continue;
                    }
                    if (run >= MIN_TUNNEL) {
                        for (int i = a - run; i < a; i++) {
                            for (int w = 0; w < 3; w++) {
                                for (int h = 0; h < 3; h++) {
                                    used.set(index(alongX ? i : b + w, y + h, alongX ? b + w : i));
                                }
                            }
                        }
                        int x = minX + (alongX ? a - run : b + 1);
                        int z = minZ + (alongX ? b + 1 : a - run);
                        out.add(new Found(run, "3x3 tunnel, " + run + " blocks long, from x=" + x
                                + " y=" + (minY + y + 1) + " z=" + z + " heading " + (alongX ? "+X" : "+Z"), "Tunnel: " + run + " blocks",
                                new Vec3(x + (alongX ? run / 2.0 : 0.5), minY + y + 1.5,
                                        z + (alongX ? 0.5 : run / 2.0))));
                    }
                    run = 0;
                }
            }
        }
    }

    private void caves(List<Found> out) {
        BitSet open = (BitSet) air.clone();
        open.andNot(used);
        int[] queue = new int[open.cardinality()];
        int[][] steps = {{1, 0, 0}, {-1, 0, 0}, {0, 1, 0}, {0, -1, 0}, {0, 0, 1}, {0, 0, -1}};

        for (int start = open.nextSetBit(0); start >= 0; start = open.nextSetBit(start + 1)) {
            int head = 0, tail = 0;
            queue[tail++] = start;
            open.clear(start);
            long sumX = 0, sumY = 0, sumZ = 0;
            while (head < tail) {
                int i = queue[head++];
                int y = i % sy, z = (i / sy) % sz, x = i / sy / sz;
                sumX += x;
                sumY += y;
                sumZ += z;
                for (int[] s : steps) {
                    int nx = x + s[0], ny = y + s[1], nz = z + s[2];
                    if (!get(open, nx, ny, nz)) continue;
                    open.clear(index(nx, ny, nz));
                    queue[tail++] = index(nx, ny, nz);
                }
            }
            if (tail < MIN_CAVE) continue;
            String name = tail < 1500 ? "Small cave" : tail < 8000 ? "Medium cave" : "Big cave";
            out.add(new Found(tail, name + ", about " + tail + " blocks of space, near x="
                    + (minX + start / sy / sz) + " y=" + (minY + start % sy)
                    + " z=" + (minZ + (start / sy) % sz), name,
                    new Vec3(minX + (double) sumX / tail, minY + (double) sumY / tail,
                            minZ + (double) sumZ / tail)));
        }
    }

    static void run(ServerPlayer player, int radius) {
        Scanner scanner = new Scanner(player.level(), player.getBlockX() >> 4, player.getBlockZ() >> 4, radius);
        List<Found> tunnels = new ArrayList<>();
        scanner.tunnels(true, tunnels);
        scanner.tunnels(false, tunnels);
        List<Found> caves = new ArrayList<>();
        scanner.caves(caves);
        SusChunks.clearLabels(player);
        report(player, "tunnel(s)", tunnels);
        report(player, "cave(s)", caves);
    }

    private static void report(ServerPlayer player, String what, List<Found> found) {
        found.sort(Comparator.comparingInt(Found::size).reversed());
        player.sendSystemMessage(Component.literal("[SusChunks] " + found.size() + " " + what
                + (found.size() > 8 ? ", biggest 8:" : "")));
        found.stream().limit(8).forEach(f -> {
            player.sendSystemMessage(Component.literal(f.text()));
            SusChunks.label(player, f.centre(), f.label());
        });
    }
}
