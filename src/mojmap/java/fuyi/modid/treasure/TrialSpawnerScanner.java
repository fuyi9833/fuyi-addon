package fuyi.modid.treasure;

import java.util.ArrayList;
import java.util.List;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Property;
import net.minecraft.world.level.chunk.LevelChunk;

/**
 * 「密室清图」用的试炼刷怪笼（Trial Spawner）扫描器。
 *
 * <p>与 {@link TreasureScanner} 完全同构（同一个「全深度扫描」思路、同一个 {@link TreasureTarget} 承载类型），
 * 只是把「红带釉陶瓦标记 + 最近宝库」换成「试炼刷怪笼」：返回的 {@code TreasureTarget} 里
 * {@code redCandlePos} = 刷怪笼坐标（沿用既有字段名，好让下挖/起飞/补给这些**完全相同的框架**代码零改动复用），
 * {@code vaultPos} 恒为 null。</p>
 *
 * <p>为什么复用 TreasureTarget 而不是新类型：自动宝库的外层框架（地面全深度扫描 → 定下挖目标层 shaftTopY →
 * 男中音分阶下挖 → 记录竖井 → 补给 → 上挖/竖井起飞）全都以「一组 BlockPos + 最近者」为输入，
 * 换掉扫描器即可，不必碰框架代码。</p>
 */
public class TrialSpawnerScanner {

    /** 与 TreasureScanner 一致的 Y 上界（密室结构层位 upper bound，64 已足够冗余）。 */
    public static final int SCAN_Y_TOP = 64;

    /** 原语义扫描：只扫玩家上下 40 格（人已在密室层时的近距离高频调用）。 */
    public List<TreasureTarget> scan(int radius) {
        Minecraft client = Minecraft.getInstance();
        int py = (client.player != null) ? client.player.blockPosition().getY() : 0;
        return scan(radius, py - 40, py + 40);
    }

    /** 全深度扫描：Y 窗口 [世界底部, SCAN_Y_TOP]，站地表即可探到脚下几十上百格的刷怪笼。 */
    public List<TreasureTarget> scanDeep(int radius) {
        return scan(radius, Integer.MIN_VALUE, SCAN_Y_TOP);
    }

    /** Y 窗口版扫描；窗口会与每个 chunk 自身 [bottomY, top) 求交后使用。 */
    public List<TreasureTarget> scan(int radius, int yLo, int yHi) {
        List<TreasureTarget> found = new ArrayList<>();
        Minecraft client = Minecraft.getInstance();
        ClientLevel world = client.level;
        if (world == null || client.player == null) return found;
        BlockPos player = client.player.blockPosition();
        int cx0 = (player.getX() - radius) >> 4;
        int cx1 = (player.getX() + radius) >> 4;
        int cz0 = (player.getZ() - radius) >> 4;
        int cz1 = (player.getZ() + radius) >> 4;
        for (int cx = cx0; cx <= cx1; cx++) {
            for (int cz = cz0; cz <= cz1; cz++) {
                if (!world.getChunkSource().hasChunk(cx, cz)) continue; // 绝不强制加载区块
                LevelChunk chunk = world.getChunkAt(new BlockPos(cx << 4, world.getMinY(), cz << 4));
                scanChunk(world, chunk, player, radius, yLo, yHi, found);
            }
        }
        return found;
    }

    /** 半径内水平区块是否全部已加载（给「扫不到 = 该处没有」加一道诚实性检查）。 */
    public boolean isAreaFullyLoaded(int radius) {
        Minecraft client = Minecraft.getInstance();
        ClientLevel world = client.level;
        if (world == null || client.player == null) return false;
        BlockPos player = client.player.blockPosition();
        for (int cx = (player.getX() - radius) >> 4; cx <= (player.getX() + radius) >> 4; cx++) {
            for (int cz = (player.getZ() - radius) >> 4; cz <= (player.getZ() + radius) >> 4; cz++) {
                if (!world.getChunkSource().hasChunk(cx, cz)) return false;
            }
        }
        return true;
    }

    private void scanChunk(ClientLevel world, LevelChunk chunk, BlockPos player, int radius,
                           int winLo, int winHi, List<TreasureTarget> out) {
        int startX = chunk.getPos().getMinBlockX();
        int startZ = chunk.getPos().getMinBlockZ();
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        int bottom = chunk.getMinY();
        int top = bottom + chunk.getHeight();
        int yLo = Math.max(bottom, winLo);
        int yHi = Math.min(top, winHi);
        if (yHi <= yLo) return;
        for (int x = 0; x < 16; x++) {
            for (int z = 0; z < 16; z++) {
                int wx = startX + x;
                int wz = startZ + z;
                if (Math.abs(wx - player.getX()) > radius || Math.abs(wz - player.getZ()) > radius) continue;
                for (int y = yLo; y < yHi; y++) {
                    pos.set(wx, y, wz);
                    if (isTrialSpawner(chunk.getBlockState(pos))) {
                        out.add(new TreasureTarget(pos.immutable(), null));
                    }
                }
            }
        }
    }

    /** 该方块是否试炼刷怪笼（普通或不详都算，同名方块靠 blockstate 的 ominous 区分）。 */
    public static boolean isTrialSpawner(BlockState st) {
        return st != null && st.is(Blocks.TRIAL_SPAWNER);
    }

    /**
     * 该试炼刷怪笼是否已经转化为「不详试炼刷怪笼」。
     * 1.21 起不详形态仍是同一个方块 {@code minecraft:trial_spawner}，只是 blockstate 的 {@code ominous=true}。
     * 这里按属性名泛型读取（不写死 Yarn 常量名），跨版本编译更稳。
     */
    public static boolean isOminous(BlockState st) {
        if (!isTrialSpawner(st)) return false;
        for (Property<?> prop : st.getProperties()) {
            if (!"ominous".equals(prop.getName())) continue;
            Object v = st.getValue(prop);
            return Boolean.TRUE.equals(v);
        }
        return false;
    }
}
