package fuyi.modid;

import baritone.api.BaritoneAPI;
import baritone.api.IBaritone;
import baritone.api.Settings;
import baritone.api.pathing.goals.GoalBlock;
import baritone.api.pathing.goals.GoalNear;
import baritone.api.pathing.goals.GoalXZ;
import baritone.api.process.ICustomGoalProcess;
import baritone.api.process.IMineProcess;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;

/**
 * 唯一的 Baritone 访问收口类。
 *
 * <p>原因：fuyi 以 compileOnly 方式引用 baritone-api，设计上 Baritone 是「可选」依赖
 * （代码里到处用 FabricLoader.isModLoaded("baritone") 守卫）。但 Java 9+ 的字节码验证器在
 * <b>链接一个类时</b>就会急切解析其方法体里直接引用的类型，如果某个被链接的类（如 AutoVaultRunner）
 * 的方法直接写了 baritone 类型（GoalBlock / IBaritone / ...），而运行时没装 Baritone，链接即抛
 * NoClassDefFoundError，导致整个 mod 在模块注册阶段就崩溃、游戏起不来。</p>
 *
 * <p>把所有 baritone 类型引用集中到本类后，其它类只依赖 {@code BaritoneBridge}（fuyi 类，永远存在），
 * 不再直接引用任何 baritone 类型，因而能在「无 Baritone」时正常加载；当 Baritone 存在时，本类的
 * 方法才被真正调用、才被链接（届时 baritone 已就绪）。</p>
 *
 * <p>每个用到 baritone 的方法都先 {@link #present()} 守卫；无 Baritone 时安全返回默认值，
 * 绝不触达任何 baritone 类型，从而避免链接期/运行期 NoClassDefFoundError。</p>
 */
public final class BaritoneBridge {

    private BaritoneBridge() {
    }

    /**
     * Baritone 是否已安装。本方法只依赖 FabricLoader，链接绝对安全。
     *
     * <p>★ 2.0.324（多版本发布实证的严重 bug）：meteor 自带的男中音其 fabric.mod.json 的 mod id 是
     * {@code "baritone-meteor"}（不是 {@code "baritone"}），独立版 Baritone 才是 {@code "baritone"}。
     * 只认 "baritone" 会在「装了男中音却判成没装」时误停模块 / 弹「请安装 Baritone」——
     * 这就是用户实报的「我装了 1.21.11 的 baritone，插件还提示要 1.21.8 的 baritone」。两个 id 都认。</p>
     */
    public static boolean present() {
        FabricLoader fl = FabricLoader.getInstance();
        return fl.isModLoaded("baritone") || fl.isModLoaded("baritone-meteor");
    }

    /** 刷怪笼规避半径（与 safety.SpawnerAvoider.AVOID_RADIUS 保持一致）。内聚于此避免与 SpawnerAvoider 形成编译期循环引用。 */
    public static final int SPAWNER_AVOID_RADIUS = 14;

    /** 取得主 Baritone 实例；未安装或取得失败则返回 null。内部方法 primary() 才引用 baritone 类型。 */
    public static Object getPrimary() {
        if (!present()) {
            return null;
        }
        try {
            return primary();
        } catch (Throwable t) {
            System.out.println("[fuyi-mod] Baritone unavailable: " + t);
            return null;
        }
    }

    private static Object primary() {
        return BaritoneAPI.getProvider().getPrimaryBaritone();
    }

    /** 以 GoalBlock 形式寻路到指定方块坐标。b 为 null 或未安装 Baritone 时静默跳过。 */
    public static void pathTo(Object b, BlockPos goal) {
        if (b == null || !present()) {
            return;
        }
        ((IBaritone) b).getCustomGoalProcess().setGoalAndPath(new GoalBlock(goal));
    }

    /** 以 GoalNear 形式寻路到坐标附近 range 格内。b 为 null 或未安装 Baritone 时静默跳过。 */
    public static void pathNear(Object b, BlockPos pos, int range) {
        if (b == null || !present()) {
            return;
        }
        ((IBaritone) b).getCustomGoalProcess().setGoalAndPath(new GoalNear(pos, range));
    }

    /**
     * ★ 2.0.322：以 {@link GoalXZ} 寻路到指定坐标的**所在列**（不限定 Y）。
     *
     * <p>用途：目标是「踩不上去的格」（蜡烛 / 红带釉陶瓦标记 / 宝库，或蜡烛正上方一格）时，
     * {@code GoalNear(pos, r)} 是<b>三维</b>半径——蜡烛在玩家站立层上方 2 格时，任何可站格到它的
     * 距离都 ≥2.24，GoalNear(2) 永远不满足，玩家走到最近处就停住并反复重算（用户实测「卡蜡烛」）。
     * GoalXZ 只关心 XZ 列，Baritone 会自己挑可行的高度过去，从根上避免「不可达目标」。</p>
     */
    public static void pathXZ(Object b, BlockPos pos) {
        if (b == null || !present()) {
            return;
        }
        ((IBaritone) b).getCustomGoalProcess().setGoalAndPath(new GoalXZ(pos.getX(), pos.getZ()));
    }

    /** 是否正在寻路。b 为 null 或未安装 Baritone 时返回 false。 */
    public static boolean isPathing(Object b) {
        if (b == null || !present()) {
            return false;
        }
        return ((IBaritone) b).getPathingBehavior().isPathing();
    }

    /**
     * ★ 2.0.311：Baritone 是否正在「为当前目标工作」＝ 算路中 或 执行路径中。
     *
     * <p><b>为什么必须单独有这个方法：</b>Baritone 的 {@code IPathingBehavior.isPathing()} 实现是
     * {@code hasPath() && !pausedThisTick} —— 在 <b>A* 计算期间恒为 false</b>（还没有可执行的路径）。
     * 上层若用它判断「Baritone 是否在忙」，就会把「正在算路」误判成「无路」：
     * 取消并重发目标 → CustomGoalProcess 状态被重置 → 算路从头开始 → 永远算不完 → 玩家原地不动。
     * 实测症状就是用户报的「在密室内走两步就重新规划路线」（试炼密室里一条 70 格跨层路径要算很久）。</p>
     *
     * <p>{@code getCustomGoalProcess().isActive()} 在 setGoal/path 之后直到「到达或算路失败」都为 true，
     * 因此「isActive() || isPathing()」= 真正的「忙」。</p>
     */
    public static boolean isBusy(Object b) {
        if (b == null || !present()) {
            return false;
        }
        try {
            IBaritone bar = (IBaritone) b;
            return bar.getPathingBehavior().isPathing() || bar.getCustomGoalProcess().isActive();
        } catch (Throwable t) {
            return false;
        }
    }

    /** ★ 2.0.311：Baritone 是否「正在算路但还没有可执行路径」（此时玩家不动是正常的，绝不可判卡死/无路）。 */
    public static boolean isCalculating(Object b) {
        if (b == null || !present()) {
            return false;
        }
        try {
            IBaritone bar = (IBaritone) b;
            return bar.getCustomGoalProcess().isActive() && !bar.getPathingBehavior().isPathing();
        } catch (Throwable t) {
            return false;
        }
    }

    /** 取消当前寻路。b 为 null 或未安装 Baritone 时静默跳过。 */
    public static void cancel(Object b) {
        if (b == null || !present()) {
            return;
        }
        BaritoneCancel.pathing((IBaritone) b);
    }

    /** 启动 Baritone 挖掘进程（挖 count 个指定方块）。b 为 null 或未安装 Baritone 时静默跳过。 */
    public static void mine(Object b, int count, Block block) {
        if (b == null || !present()) {
            return;
        }
        ((IBaritone) b).getMineProcess().mine(count, block);
    }

    /** 取得挖掘进程对象（供轮询）；未安装 Baritone 或 b 为 null 时返回 null。 */
    public static Object mineProcess(Object b) {
        if (b == null || !present()) {
            return null;
        }
        return ((IBaritone) b).getMineProcess();
    }

    /** 挖掘进程是否仍活跃。mp 为 null 或未安装 Baritone 时返回 false。 */
    public static boolean isMineActive(Object mp) {
        if (mp == null || !present()) {
            return false;
        }
        return ((IMineProcess) mp).isActive();
    }

    /** 取消挖掘进程。mp 为 null 或未安装 Baritone 时静默跳过。 */
    public static void cancelMine(Object mp) {
        if (mp == null || !present()) {
            return;
        }
        try {
            ((IMineProcess) mp).cancel();
        } catch (Throwable ignored) {        }
    }

    /**
     * ★ 2.1.0（密室清图）：运行期开关「避开试炼刷怪笼」。
     *
     * <p>自动宝库靠它绕开刷怪笼；而「密室清图」的目标**就是**刷怪笼 —— 必须关掉，
     * 否则 Baritone 会给「走向刷怪笼」的路径叠加巨额规避代价、绕远甚至拒绝接近。
     * 关闭时同时把 TRIAL_SPAWNER 从 blocksToAvoid 里移除（保持设置自洽）；不改变 blocksToAvoidBreaking，
     * 破不破刷怪笼由模块自己决定。</p>
     */
    public static void setTrialSpawnerAvoidance(boolean enabled) {
        if (!present()) return;
        try {
            Settings s = BaritoneAPI.getSettings();
            s.avoidance.value = enabled;
            s.mobSpawnerAvoidanceRadius.value = enabled ? SPAWNER_AVOID_RADIUS : 0;
            if (enabled) {
                if (!s.blocksToAvoid.value.contains(Blocks.TRIAL_SPAWNER)) {
                    s.blocksToAvoid.value.add(Blocks.TRIAL_SPAWNER);
                }
            } else {
                s.blocksToAvoid.value.remove(Blocks.TRIAL_SPAWNER);
            }
        } catch (Throwable t) {
            System.out.println("[fuyi-mod] setTrialSpawnerAvoidance failed: " + t);
        }
    }

    /**
     * 配置 Baritone 的刷怪笼规避（仅地面阶段有意义）。未安装 Baritone 时静默返回。
     * 原逻辑来自 safety.SpawnerAvoider.init()。
     */
    public static void configureSpawnerAvoidance() {
        if (!present()) {
            return;
        }
        try {
            Settings settings = BaritoneAPI.getSettings();
            int avoidRadius = SPAWNER_AVOID_RADIUS;

            settings.mobSpawnerAvoidanceRadius.value = avoidRadius;
            settings.avoidance.value = true;
            settings.mobSpawnerAvoidanceCoefficient.value = 5.0; // strongly avoid

            if (!settings.blocksToAvoid.value.contains(Blocks.TRIAL_SPAWNER)) {
                settings.blocksToAvoid.value.add(Blocks.TRIAL_SPAWNER);
            }
            // 梯子冲突修复(2.0.29)：把梯子加入「避开」集合，Baritone 寻路时不再把玩家路由到梯子上。
            // 试炼密室/宝库竖井常带梯子，玩家一旦站上梯子，梯子物理（减速下落/可攀爬）会使 Baritone 的
            // 水平位移预期落空 → 原地上下振荡、永远到不了目标（日志实证：x/z 恒定、y 小幅振荡）。
            // 加为大代价避开项后，Baritone 优先绕开梯子；狭窄竖井无路可绕时仍会借道（不致死）。
            if (!settings.blocksToAvoid.value.contains(Blocks.LADDER)) {
                settings.blocksToAvoid.value.add(Blocks.LADDER);
            }
            addAvoidBreaking(settings, Blocks.TRIAL_SPAWNER);
            addAvoidBreaking(settings, Blocks.VAULT);
            addAvoidBreaking(settings, Blocks.RED_CANDLE);
            addAvoidBreaking(settings, Blocks.RED_GLAZED_TERRACOTTA);

            // ★ 用户 2026-08-18 #4/#5：防止 Baritone 到方块时速度过快冲下格子/冲过宝库边缘。
            //   关闭疾跑(allowSprint)削减到目标时的冲量，避免到宝库边缘冲过去导致吸取不到掉落物（问题4/5）。
            settings.allowSprint.value = false;

            System.out.println("[fuyi-mod] Spawner avoidance enabled (radius=" + avoidRadius + ").");
        } catch (Throwable t) {
            System.out.println("[fuyi-mod] Could not configure baritone spawner avoidance: " + t);
        }
    }

    private static void addAvoidBreaking(Settings settings, Block block) {
        if (!settings.blocksToAvoidBreaking.value.contains(block)) {
            settings.blocksToAvoidBreaking.value.add(block);
        }
    }

    /**
     * ★2.3.54（用户 2026-09-26："上面的2+3修了，然后加日志"）：把"男中音垫高"当前的关键设置读出来。
     *
     * <p>用途：垫高失败时把证据打进日志 —— 原来只打一句"无路 / 没有可垫方块 / 够不到 / 头顶不可破"，
     * 四种可能混在一起等于没说。`allowPlace`/`allowBreak` 与"可垫方块清单"是其中两样能直接读到的。
     * ★只读；baritone 类型只在本类出现（工程既有约束）。
     */
    public static String pillarSettingsSnapshot() {
        if (!present()) return "未装男中音";
        try {
            Settings s = BaritoneAPI.getSettings();
            return "allowPlace=" + s.allowPlace.value + " allowBreak=" + s.allowBreak.value
                + " 可垫清单=" + s.acceptableThrowawayItems.value.size() + " 种";
        } catch (Throwable t) {
            return "设置读取失败: " + t;
        }
    }

    /** ★2.3.54：男中音认的"可垫方块"物品 id 清单（默认 = 泥土/圆石/下界岩/石头；读它的设置，不写死）。 */
    public static java.util.List<String> acceptableThrowawayIds() {
        java.util.List<String> out = new java.util.ArrayList<>();
        if (!present()) return out;
        try {
            for (net.minecraft.world.item.Item item : BaritoneAPI.getSettings().acceptableThrowawayItems.value) {
                out.add(net.minecraft.core.registries.BuiltInRegistries.ITEM.getKey(item).toString());
            }
        } catch (Throwable t) {
            System.out.println("[fuyi-mod] acceptableThrowawayIds failed: " + t);
        }
        return out;
    }

    /**
     * ★2.3.52（用户 2026-09-26："男中音有稳定垫高的代码，你原封不动抄来"）：
     * **把「向上垫一格」整个交给男中音自己的垫高代码去做。**
     *
     * <p>男中音里就是 {@code Moves.PILLAR}（A* 的一个走法）→ {@code MovementPillar.updateState}：
     * 换手到可丢弃方块 → 潜行 → 水平居中对齐脚下那格 → 起跳 → 低头对准脚下 → 右键放置；
     * 头顶挡着的那一格由 {@code Movement.prepared} 用左键挖掉。它由男中音自己的
     * {@code PathExecutor} 每 tick 驱动，输入/点击/转头全部走男中音自己的
     * {@code InputOverrideHandler} + {@code LookBehavior}（逐 tick 置位，不存在"按键被按住不放"的问题）。
     *
     * <p><b>为什么只能是"把目标交给它"而不是把源码贴进来</b>：本工程编译期只依赖
     * {@code meteordevelopment:baritone}（compileOnly），而那个制品**内部类是混淆的**
     * （javap 实证：`MovementHelper.a(...)`、`CalculationContext.a(...)`），只有 `baritone.api.*` 是可读的。
     * 所以贴源码根本编译不过 —— 唯一能真正跑到男中音那套垫高的方式，就是**给它一个"脚上一格"的目标**，
     * 让它的 A* 生成 PILLAR 走法、由它的 PathExecutor 执行。
     *
     * @param feet 玩家当前所在（脚）格；目标 = 它的上一格
     */
    public static void pillarUpTo(Object b, BlockPos feet) {
        if (b == null || feet == null || !present()) {
            return;
        }
        try {
            Settings s = BaritoneAPI.getSettings();
            // 垫方块要允许放置（Baritone 默认 true，这里显式保证；可垫方块清单保持 Baritone 默认：
            // 泥土 / 圆石 / 下界岩 / 石头 —— 与前一条"丢垃圾保留石头或原石 64 个"的材料口径一致）
            s.allowPlace.value = true;
            pathTo(b, feet.above());
        } catch (Throwable t) {
            System.out.println("[fuyi-mod] pillarUpTo failed: " + t);
        }
    }

    /**
     * 允许 Baritone 在寻路时「穿过挡路的方块」（自动建造用）。
     *
     * <p>1.21.8 的跳跃只能跨 1 格高，玩家已放好的漏斗/箱子会正好卡在走廊里，
     * 默认 {@code allowBreak=false} 时 Baritone 既不肯破也不会绕，于是原地卡死，
     * 表现为「一直被已放置的方块阻拦」。</p>
     *
     * <p>安全约束：把已放置的容器（漏斗/箱子/熔炉…）与脚手架都列入
     * {@code blocksToDisallowBreaking} <b>白名单外</b>——即禁止 Baritone 破坏它们，
     * 只让它去清掉普通的地形方块来开路。脚手架例外，放进 {@code allowBreakAnyway}
     * 允许拆除（它本来就是本模块自己垫的临时方块）。</p>
     *
     * @param scaffold 本模块使用的临时脚手架方块（允许被 Baritone 拆除）
     */
    public static void enablePathBreakingForBuilding(Block scaffold) {
        if (!present()) {
            return;
        }
        try {
            Settings s = BaritoneAPI.getSettings();

            // ★ 禁止破方块开路。
            //   实测玩家的建造行为<b>从不下挖</b>——永远从上往下建、潜行低头放置；
            //   之前把 allowBreak 打开后，Baritone 会直接挖穿地形/建筑去够目标，
            //   于是出现「往下挖去放内层漏斗」这种完全不符合玩家习惯的动作。
            //   正确做法：绕过去，或垫方块爬过去（allowPlace）。
            s.allowBreak.value = false;
            s.allowPlace.value = true;      // 允许垫方块过去（对应玩家"垫一下再上"的习惯）

            // 禁止破坏：容器 + 各类功能方块，避免把已建好的投影内容挖掉
            for (Block b : new Block[]{
                Blocks.HOPPER, Blocks.DROPPER, Blocks.DISPENSER, Blocks.CHEST, Blocks.TRAPPED_CHEST,
                Blocks.ENDER_CHEST, Blocks.BARREL, Blocks.FURNACE, Blocks.BLAST_FURNACE, Blocks.SMOKER,
                Blocks.BREWING_STAND, Blocks.CRAFTER, Blocks.DECORATED_POT,
                Blocks.WHITE_SHULKER_BOX, Blocks.ORANGE_SHULKER_BOX, Blocks.MAGENTA_SHULKER_BOX,
                Blocks.LIGHT_BLUE_SHULKER_BOX, Blocks.YELLOW_SHULKER_BOX, Blocks.LIME_SHULKER_BOX,
                Blocks.PINK_SHULKER_BOX, Blocks.GRAY_SHULKER_BOX, Blocks.LIGHT_GRAY_SHULKER_BOX,
                Blocks.CYAN_SHULKER_BOX, Blocks.PURPLE_SHULKER_BOX, Blocks.BLUE_SHULKER_BOX,
                Blocks.BROWN_SHULKER_BOX, Blocks.GREEN_SHULKER_BOX, Blocks.RED_SHULKER_BOX,
                Blocks.BLACK_SHULKER_BOX,
                Blocks.LEVER, Blocks.NOTE_BLOCK, Blocks.JUKEBOX, Blocks.REDSTONE_TORCH
            }) {
                if (!s.blocksToDisallowBreaking.value.contains(b)) {
                    s.blocksToDisallowBreaking.value.add(b);
                }
            }

            // 脚手架例外：本来就是临时垫的，允许 Baritone 顺手拆掉
            if (scaffold != null && !s.allowBreakAnyway.value.contains(scaffold)) {
                s.allowBreakAnyway.value.add(scaffold);
            }

            System.out.println("[fuyi-mod] Path breaking enabled for AutoBuild (scaffold=" + scaffold + ").");
        } catch (Throwable t) {
            System.out.println("[fuyi-mod] Could not enable path breaking: " + t);
        }
    }
}
