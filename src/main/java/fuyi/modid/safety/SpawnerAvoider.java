package fuyi.modid.safety;

import fuyi.modid.McApi;
import fuyi.modid.dynamic.DV;
import fuyi.modid.BaritoneBridge;
import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.block.entity.BlockEntity;
import net.minecraft.block.entity.TrialSpawnerBlockEntity;
import net.minecraft.block.spawner.MobSpawnerEntry;
import net.minecraft.block.spawner.TrialSpawnerConfig;
import net.minecraft.block.spawner.TrialSpawnerLogic;
import net.minecraft.client.MinecraftClient;
import net.minecraft.entity.Entity;
import net.minecraft.entity.EntityType;
import net.minecraft.util.collection.Weighted;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.MathHelper;
import net.minecraft.world.World;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Keeps the player away from trial spawners.
 *
 * NOTE: Baritone's native {@code mobSpawnerAvoidanceRadius} only avoids regular
 * {@code MOB_SPAWNER} blocks — it does NOT cover {@code TRIAL_SPAWNER}. The trial-chamber
 * avoidance therefore relies on our own proximity scan ({@link #nearestSpawnerWithin}) plus
 * the reactive retreat driven from AutoVaultRunner's ground phases: whenever the player gets
 * within the safe margin of a trial spawner, we cancel the current path and steer away until
 * clear. We still add {@link Blocks#TRIAL_SPAWNER} to {@code blocksToAvoid} so Baritone never
 * walks onto / mines a spawner block itself.
 *
 * The optional "head / line-of-sight" nudge ({@link #adjustYawForSpawners}) is a best-effort
 * bias used during elytra flight: if a spawner is directly ahead, we veer the heading.
 */
public final class SpawnerAvoider {

    /** Radius (blocks) Baritone keeps clear of spawners. */
    public static final int AVOID_RADIUS = 14;

    /**
     * 旋风人（Breeze）刷怪笼威胁判定半径：宝库落在该半径（3D 方块距离）内、
     * 且与刷怪笼之间无遮挡方块时，即使「避开生成器」关闭也要放弃该宝库。
     */
    public static final int BREEZE_SPAWNER_RADIUS = 14;

    private static boolean initialized = false;

    public static void init() {
        if (initialized) {
            return;
        }
        initialized = true;
        BaritoneBridge.configureSpawnerAvoidance();
    }

    // ------------------------------------------------------------------------
    // Spawner proximity scan (cached) + reactive steering helpers
    //
    // IMPORTANT: Baritone's native {@code mobSpawnerAvoidanceRadius} ONLY avoids
    // regular {@code MOB_SPAWNER} blocks — it does NOT cover {@code TRIAL_SPAWNER}.
    // Trial chambers therefore need our own proximity scan + reactive retreat, which
    // is what {@link #nearestSpawnerWithin} and the ground-phase avoidance in
    // AutoVaultRunner provide.
    // ------------------------------------------------------------------------

    private static final int SCAN_RADIUS = 32;     // cube half-size for detecting nearby trial spawners
    private static List<BlockPos> cachedSpawners = new ArrayList<>();
    private static int cacheTimer = 0;

    /** Returns nearby trial spawners (cached, refreshed every few ticks). */
    private static List<BlockPos> getCachedSpawners(MinecraftClient client) {
        if (cacheTimer <= 0) {
            cachedSpawners = scanSpawners(client, SCAN_RADIUS);
            cacheTimer = 5;
        } else {
            cacheTimer--;
        }
        return cachedSpawners;
    }

    /** Scan a cube around the player (limited Y band) for trial spawners. */
    private static List<BlockPos> scanSpawners(MinecraftClient client, int radius) {
        List<BlockPos> out = new ArrayList<>();
        if (client.world == null || client.player == null) {
            return out;
        }
        BlockPos p = client.player.getBlockPos();
        for (int x = -radius; x <= radius; x++) {
            for (int y = -12; y <= 12; y++) {
                for (int z = -radius; z <= radius; z++) {
                    BlockPos pos = p.add(x, y, z);
                    if (client.world.getBlockState(pos).isOf(Blocks.TRIAL_SPAWNER)) {
                        out.add(pos);
                    }
                }
            }
        }
        return out;
    }

    /**
     * Nearest trial spawner within {@code radius} of (px,py,pz); null if none.
     * Used by the ground-phase reactive avoidance in AutoVaultRunner to keep the
     * player out of the ~14-block activation radius of every trial spawner.
     */
    public static BlockPos nearestSpawnerWithin(MinecraftClient client, double px, double py, double pz, int radius) {
        List<BlockPos> list = getCachedSpawners(client);
        BlockPos best = null;
        double bestD = (double) radius * radius;
        for (BlockPos s : list) {
            double dx = s.getX() + 0.5 - px;
            double dy = s.getY() + 0.5 - py;
            double dz = s.getZ() + 0.5 - pz;
            double d = dx * dx + dy * dy + dz * dz;
            if (d < bestD) {
                bestD = d;
                best = s;
            }
        }
        return best;
    }

    // ------------------------------------------------------------------------
    // Optional line-of-sight nudge (used during elytra flight)
    // ------------------------------------------------------------------------

    private static final int SIGHT_RANGE = 26;

    /**
     * Bias {@code baseYaw} away from any trial spawner that is roughly in front of the
     * player. Returns the (possibly) adjusted yaw in degrees.
     */
    public static float adjustYawForSpawners(MinecraftClient client, float baseYaw,
                                             double px, double py, double pz) {
        List<BlockPos> spawners = getCachedSpawners(client);
        if (spawners.isEmpty()) {
            return baseYaw;
        }

        // Player's current look direction (XZ only).
        float yawRad = (float) Math.toRadians(client.player != null ? client.player.getYaw() : baseYaw);
        float lookX = -MathHelper.sin(yawRad);
        float lookZ = MathHelper.cos(yawRad);

        float steer = 0f;
        for (BlockPos s : spawners) {
            double tx = s.getX() + 0.5 - px;
            double ty = s.getY() + 0.5 - py;
            double tz = s.getZ() + 0.5 - pz;
            double dist = Math.sqrt(tx * tx + ty * ty + tz * tz);
            if (dist > SIGHT_RANGE || dist < 0.001) {
                continue;
            }
            // direction to spawner (XZ normalised)
            double nx = tx / dist;
            double nz = tz / dist;
            double dot = lookX * nx + lookZ * nz; // 1 = straight ahead
            if (dot > 0.6) {
                // cross product (y) tells us which side it's on -> steer the other way
                double cross = lookX * nz - lookZ * nx;
                steer += (cross > 0 ? -1 : 1) * 30f;
            }
        }
        return baseYaw + steer;
    }

    /** Scan a cube around the player for trial spawners (only loaded chunks). */
    public static List<BlockPos> findNearbySpawners(MinecraftClient client, int radius) {
        return scanSpawners(client, radius);
    }

    /**
     * True if any trial spawner sits within {@code radius} (blocks) of {@code pos}.
     * Used to exclude red candles that fall inside a spawner's activation zone so the
     * runner never has to walk into / mine next to a spawner just to clear that candle.
     */
    public static boolean isNearSpawner(MinecraftClient client, BlockPos pos, int radius) {
        if (client.world == null) {
            return false;
        }
        for (int x = -radius; x <= radius; x++) {
            for (int y = -radius; y <= radius; y++) {
                for (int z = -radius; z <= radius; z++) {
                    if (client.world.getBlockState(pos.add(x, y, z)).isOf(Blocks.TRIAL_SPAWNER)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    // ------------------------------------------------------------------------
    // 旋风人（Breeze）刷怪笼专项：无论「避开生成器」是否开启，位于其激活半径内且无遮挡的宝库都放弃
    //
    // 旋风人难以自动击败，故即便用户选择不避开刷怪笼，也要放弃这类宝库。
    // 判定分两步：① 该试炼刷怪笼的 spawn 配置（normal/ominous）包含 breeze 实体；
    //           ② 宝库与刷怪笼连线之间没有任何「实心、有碰撞体积」的遮挡方块。
    // ------------------------------------------------------------------------

    /**
     * 判断 vaultPos 周围 radius 格（3D 方块距离）内是否存在旋风人试炼刷怪笼，
     * 且该刷怪笼与 vaultPos 之间没有遮挡方块。此规则不受「避开生成器」开关影响。
     */
    public static boolean isBreezeSpawnerThreat(MinecraftClient client, BlockPos vaultPos, int radius) {
        if (client.world == null || vaultPos == null) {
            return false;
        }
        World world = client.world;
        long r2 = (long) radius * radius;
        for (int x = -radius; x <= radius; x++) {
            for (int y = -radius; y <= radius; y++) {
                for (int z = -radius; z <= radius; z++) {
                    BlockPos sp = vaultPos.add(x, y, z);
                    if (!world.getBlockState(sp).isOf(Blocks.TRIAL_SPAWNER)) {
                        continue;
                    }
                    // 3D 方块距离 ≤ radius
                    long dx = vaultPos.getX() - sp.getX();
                    long dy = vaultPos.getY() - sp.getY();
                    long dz = vaultPos.getZ() - sp.getZ();
                    if (dx * dx + dy * dy + dz * dz > r2) {
                        continue;
                    }
                    BlockEntity be = world.getBlockEntity(sp);
                    boolean breeze;
                    if (be instanceof TrialSpawnerBlockEntity tbe) {
                        breeze = spawnerSpawnsBreeze(tbe) || liveBreezeNear(client, sp, radius);
                    } else {
                        breeze = liveBreezeNear(client, sp, radius);
                    }
                    if (!breeze) {
                        continue;
                    }
                    // 有墙/遮挡隔着则旋风人飞不过来，安全 → 不视为威胁。
                    if (noObstructionBetween(world, vaultPos, sp)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    /** 该试炼刷怪笼是否会刷出旋风人：检查其 normal / ominous 两套配置的 spawn 池。 */
    private static boolean spawnerSpawnsBreeze(TrialSpawnerBlockEntity tbe) {
        TrialSpawnerLogic logic = tbe.getSpawner();
        if (poolHasBreeze(logic.getNormalConfig())) {
            return true;
        }
        if (poolHasBreeze(logic.getOminousConfig())) {
            return true;
        }
        return false;
    }

    /** 配置中的 spawn 池是否包含 breeze 实体。 */
    private static boolean poolHasBreeze(TrialSpawnerConfig cfg) {
        if (cfg == null) {
            return false;
        }
        return DV.of(McApi.class).spawnerSpawnsBreeze(cfg);
    }

    /** 兜底：刷怪笼 radius 格内是否已存在存活的旋风人（应对客户端配置未同步等极端情况）。 */
    private static boolean liveBreezeNear(MinecraftClient client, BlockPos sp, int radius) {
        if (client.world == null) {
            return false;
        }
        double r2 = (double) radius * radius;
        for (Entity e : client.world.getEntities()) {
            if (e.getType() != EntityType.BREEZE) {
                continue;
            }
            double dx = e.getX() - (sp.getX() + 0.5);
            double dy = e.getY() - (sp.getY() + 0.5);
            double dz = e.getZ() - (sp.getZ() + 0.5);
            if (dx * dx + dy * dy + dz * dz <= r2) {
                return true;
            }
        }
        return false;
    }

    /**
     * 判断 a、b 两方块中心连线之间是否存在遮挡（有碰撞体积的实心方块）。
     * 返回 true = 全程空旷（无遮挡）；返回 false = 中途有遮挡方块。
     * 仅在两端点之间的内部点采样，端点自身的方块不算遮挡。
     */
    private static boolean noObstructionBetween(World world, BlockPos a, BlockPos b) {
        double ax = a.getX() + 0.5, ay = a.getY() + 0.5, az = a.getZ() + 0.5;
        double bx = b.getX() + 0.5, by = b.getY() + 0.5, bz = b.getZ() + 0.5;
        double dx = bx - ax, dy = by - ay, dz = bz - az;
        double len = Math.sqrt(dx * dx + dy * dy + dz * dz);
        if (len < 1e-6) {
            return true; // 同一格
        }
        // 两端各留 0.5 格（端点自身方块），中间按 0.5 格步长采样。
        double step = 0.5;
        int steps = (int) Math.floor((len - 1.0) / step);
        if (steps < 1) {
            return true; // 端点相邻，中间没有空间放遮挡
        }
        for (int i = 1; i <= steps; i++) {
            double t = (double) i / (steps + 1);
            double x = ax + dx * t, y = ay + dy * t, z = az + dz * t;
            BlockPos p = BlockPos.ofFloored(x, y, z);
            BlockState bs = world.getBlockState(p);
            if (!bs.isAir() && !bs.getCollisionShape(world, p).isEmpty()) {
                return false; // 命中遮挡方块
            }
        }
        return true;
    }
}
