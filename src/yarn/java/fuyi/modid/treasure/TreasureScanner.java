package fuyi.modid.treasure;

import net.minecraft.block.Blocks;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.chunk.WorldChunk;

import java.util.ArrayList;
import java.util.List;

/**
 * Scans the area around the player for red glazed terracotta markers (the vault-location
 * markers) and, for each one, locates the nearest trial-chamber vault (Blocks.VAULT —
 * the ominous variant is opened with the ominous trial key by TreasureOpener).
 */
public class TreasureScanner {

    // cubic radius (in blocks) used to locate the ominous vault near each red candle
    private static final int VAULT_SEARCH_RADIUS = 6;

    /** ★ 2.0.307：红带釉陶瓦标记的 Y 上界（"全深度扫描"用）。
     *  依据：该标记只存在于试炼密室结构内，层位由 vanilla `trial_chambers` 的
     *  start_height = uniform[-40,-20] 决定，实测陶瓦 Y ∈ [-31, +6]，故 64 已是安全冗余上界。 */
    public static final int SCAN_Y_TOP = 64;

    /** ★ 2.0.307：原语义扫描——只扫玩家上下 40 格。留给「人已在密室层」的近距离高频调用（省钱）。 */
    public List<TreasureTarget> scan(int radius) {
        MinecraftClient client = MinecraftClient.getInstance();
        int py = (client.player != null) ? client.player.getBlockPos().getY() : 0;
        return scan(radius, py - 40, py + 40);
    }

    /** ★ 2.0.307：**全深度扫描**——Y 窗口放宽到 [世界底部, SCAN_Y_TOP]，站地表即可探到脚下上百格的陶瓦标记。
     *
     *  动机（用户 2026-09-19）：「在地面上就检测陶瓦，这完全是可能的事情。」
     *  两个事实支撑：
     *   1. 1.21 的 chunk 是**整列**加载的（一个 chunk 覆盖 y -64..320），只要水平距离在加载范围内，
     *      站在地面的玩家读 y=-31 的方块与读 y=146 的方块成本完全相同 —— 垂直距离不是障碍。
     *   2. 真正的障碍是原 `scanChunk` 里 2.0.115 为降卡顿写死的 `playerY ± 40` 窗口：地表玩家 y≈146、
     *      陶瓦 y≈-31，垂直差 150+ 格 ⇒ **永远扫不到**。而垂直下挖场景下这个窗口自相矛盾——
     *      目标在脚下上百格，窗口却只看 ±40，等于「挖到跟前才看得见」，扫描形同虚设
     *      （sp:3c 实测挖到 Y=-58 全日志零陶瓦命中，根因即此，而非 2.0.306 修的扫描半径）。
     *  只扫已加载区块（见 scanChunk 的 isChunkLoaded 守卫），不会强制加载区块。 */
    public List<TreasureTarget> scanDeep(int radius) {
        return scan(radius, Integer.MIN_VALUE, SCAN_Y_TOP);
    }

    /** ★ 2.0.307：Y 窗口版扫描。yLo/yHi 会与每个 chunk 自身 [bottomY, top) 求交后使用。 */
    public List<TreasureTarget> scan(int radius, int yLo, int yHi) {
        List<TreasureTarget> found = new ArrayList<>();
        MinecraftClient client = MinecraftClient.getInstance();
        ClientWorld world = client.world;
        if (world == null || client.player == null) {
            return found;
        }

        BlockPos player = client.player.getBlockPos();
        int cx0 = (player.getX() - radius) >> 4;
        int cx1 = (player.getX() + radius) >> 4;
        int cz0 = (player.getZ() - radius) >> 4;
        int cz1 = (player.getZ() + radius) >> 4;

        for (int cx = cx0; cx <= cx1; cx++) {
            for (int cz = cz0; cz <= cz1; cz++) {
                // don't force-load chunks; only scan what is already present
                if (!world.getChunkManager().isChunkLoaded(cx, cz)) {
                    continue;
                }
                WorldChunk chunk = world.getWorldChunk(new BlockPos(cx << 4, world.getBottomY(), cz << 4));
                scanChunk(world, chunk, player, radius, yLo, yHi, found);
            }
        }
        return found;
    }

    /** ★ 2.0.307：半径内的水平区块是否**全部**已加载。
     *  给「扫描为空 ⇒ 判定该处无密室」这个结论加一道诚实性检查：
     *  `isChunkLoaded=false` 的区块会被 scan 直接跳过，若存在这种区块，空结果可能只是漏检而非真的没有。 */
    public boolean isAreaFullyLoaded(int radius) {
        MinecraftClient client = MinecraftClient.getInstance();
        ClientWorld world = client.world;
        if (world == null || client.player == null) return false;
        BlockPos player = client.player.getBlockPos();
        int cx0 = (player.getX() - radius) >> 4;
        int cx1 = (player.getX() + radius) >> 4;
        int cz0 = (player.getZ() - radius) >> 4;
        int cz1 = (player.getZ() + radius) >> 4;
        for (int cx = cx0; cx <= cx1; cx++) {
            for (int cz = cz0; cz <= cz1; cz++) {
                if (!world.getChunkManager().isChunkLoaded(cx, cz)) return false;
            }
        }
        return true;
    }

    private void scanChunk(ClientWorld world, WorldChunk chunk, BlockPos player, int radius,
                           int winLo, int winHi, List<TreasureTarget> out) {
        int startX = chunk.getPos().getStartX();
        int startZ = chunk.getPos().getStartZ();
        BlockPos.Mutable pos = new BlockPos.Mutable();
        int bottom = chunk.getBottomY();
        int top = bottom + chunk.getHeight();
        // ★ 2.0.115 曾在此写死 `player ± 40`（当时理由是"陶瓦标记只在玩家周围地下"）。
        //   ★ 2.0.307 修正：该假设在「垂直下挖」场景下自相矛盾——玩家在地面(y 上百)时窗口够不到
        //   密室层(y≈-31)，必须挖到跟前才看得见，扫描形同虚设。现改为由调用方传入窗口：
        //   · scan(radius)      → player±40（人已在密室层的近距离高频调用，保留原省钱行为）
        //   · scanDeep(radius)  → [世界底部, SCAN_Y_TOP]，站地表即可探到深层陶瓦
        int yLo = Math.max(bottom, winLo);
        int yHi = Math.min(top, winHi);
        if (yHi <= yLo) return;
        for (int x = 0; x < 16; x++) {
            for (int z = 0; z < 16; z++) {
                int wx = startX + x;
                int wz = startZ + z;
                if (Math.abs(wx - player.getX()) > radius || Math.abs(wz - player.getZ()) > radius) {
                    continue;
                }
                for (int y = yLo; y < yHi; y++) {
                    pos.set(wx, y, wz);
                    if (chunk.getBlockState(pos).isOf(Blocks.RED_GLAZED_TERRACOTTA)) {
                        BlockPos candle = pos.toImmutable();
                        BlockPos vault = findNearestVault(world, candle);
                        out.add(new TreasureTarget(candle, vault));
                    }
                }
            }
        }
    }

    private BlockPos findNearestVault(ClientWorld world, BlockPos candle) {
        BlockPos best = null;
        double bestDist = Double.MAX_VALUE;
        BlockPos.Mutable p = new BlockPos.Mutable();
        for (int dx = -VAULT_SEARCH_RADIUS; dx <= VAULT_SEARCH_RADIUS; dx++) {
            for (int dy = -VAULT_SEARCH_RADIUS; dy <= VAULT_SEARCH_RADIUS; dy++) {
                for (int dz = -VAULT_SEARCH_RADIUS; dz <= VAULT_SEARCH_RADIUS; dz++) {
                    p.set(candle.getX() + dx, candle.getY() + dy, candle.getZ() + dz);
                    if (world.getBlockState(p).isOf(Blocks.VAULT)) {
                        double d = candle.getSquaredDistance(p);
                        if (d < bestDist) {
                            bestDist = d;
                            best = p.toImmutable();
                        }
                    }
                }
            }
        }
        return best;
    }
}
