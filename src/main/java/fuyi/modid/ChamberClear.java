package fuyi.modid;

import meteordevelopment.meteorclient.events.world.TickEvent;
import meteordevelopment.meteorclient.settings.*;
import meteordevelopment.meteorclient.utils.misc.Keybind;
import meteordevelopment.orbit.EventHandler;
import meteordevelopment.meteorclient.systems.modules.Module;
import meteordevelopment.meteorclient.utils.player.ChatUtils;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.MinecraftClient;
import net.minecraft.item.Item;
import net.minecraft.item.Items;

/**
 * 彗星端（Meteor Client）模块「密室清图」。
 *
 * <p>★ 2.1.0 新增。**外层框架与「自动宝库」完全一样**（同一份 {@link AutoVaultRunner} 代码）：
 * 用种子找试炼密室 → 鞘翅起飞 → 落到密室上方 → 男中音/手动下挖进密室 → 自动补给 → 上挖/竖井起飞去下一个密室。
 * 唯一不同的是**密室内的流程**：</p>
 *
 * <ol>
 *   <li>下挖寻路目标 = 本密室内的**试炼刷怪笼（Trial Spawner）**（自动宝库是红带釉陶瓦/红蜡烛标记）。</li>
 *   <li>进入密室后，把半径内扫到的所有试炼刷怪笼记录下来，按距离依次前往。</li>
 *   <li>走进刷怪笼检测范围（14 格，留余量走到 ~4 格）→ 刷怪笼转化为「不详试炼刷怪笼」
 *       （前提是玩家带「试炼之兆」；没有就自动喝不祥之瓶，见「自动不祥之瓶」设置）。</li>
 *   <li>听到「试炼刷怪笼：充能」(<code>block.trial_spawner.detect_player</code>) → 进入清怪模式：
 *       男中音寻路到怪物位置 + 杀戮光环击杀（与自动宝库同一套 KILL 逻辑）。</li>
 *   <li>听到「试炼刷怪笼：开启」(<code>block.trial_spawner.open_shutter</code>) → 男中音走到
 *       **不详刷怪笼顶部（正上方）** 吸取战利品。若听到复数个「充能」，则必须等到**同样数量**的
 *       「开启」之后才开始第一个战利品的收集（内部按净计数匹配）。</li>
 *   <li>一个刷怪笼走完 → 前往下一个（前往时目标是普通刷怪笼，清理完走到顶部时它已是不详刷怪笼）；
 *       本密室全部处理完 → 自动补给 → 上挖 → 起飞去下一个密室。</li>
 * </ol>
 *
 * <p>与「自动宝库」的关系：两个模块共用同一个 runner 单例（同一时间只应开启一个）。
 * 本模块的设置项与自动宝库一一对应（都写入同一批 runner 静态字段），因此两边调参等价。</p>
 */
public class ChamberClear extends Module {
    private final SettingGroup sgGeneral = settings.getDefaultGroup();
    private final SettingGroup sgTimings = settings.createGroup("时机");
    private final SettingGroup sgActions = settings.createGroup("操作");

    // ★ 2026-09-23（用户要求）：「保留食物」原来的下拉枚举 FoodKeep 已删除，
    //   改为与「保留物品白名单」同一套**自选列表**（ItemListSetting，列出全部物品、可勾多个），见下方 keepFood 设置。

    /** 与自动宝库同款「挖掘方式」（直接复用 AutoVault.DigMode，两边写入同一个 runner 字段）。 */
    private final Setting<AutoVault.DigMode> digMode = sgGeneral.add(new EnumSetting.Builder<AutoVault.DigMode>()
        .name("挖掘方式")
        .description("下挖/上挖由谁执行。手动垂直=只破脚下方块、视角恒定朝下、零水平移动；"
            + "男中音=交给 Baritone 分阶寻路并挖穿（清图模式下下挖目标 = 本密室的试炼刷怪笼）。")
        .defaultValue(AutoVault.DigMode.MANUAL)
        .onChanged(v -> AutoVaultRunner.DIG_MODE = v)
        .build());

    // ---- 通用 ----
    private final Setting<Integer> radius = sgGeneral.add(new IntSetting.Builder()
        .name("搜索半径").description("用于搜索试炼密室的半径（方块）。")
        .defaultValue(32).min(8).max(128).sliderMin(8).sliderMax(128)
        .onChanged(v -> AutoVaultRunner.getInstance().setRadius(v))
        .build());

    private final Setting<Integer> targetAltitude = sgGeneral.add(new IntSetting.Builder()
        .name("飞行高度").description("鞘翅滑翔的目标巡航/初始爬升高度（方块）。")
        .defaultValue(500).min(200).max(1000).sliderMin(200).sliderMax(1000)
        .onChanged(v -> AutoVaultRunner.TARGET_ALTITUDE = v)
        .build());

    /** ★ 2.1.0：清图专用——自动喝不祥之瓶拿「试炼之兆」（不详刷怪笼转化的前提）。 */
    private final Setting<Boolean> autoOmen = sgGeneral.add(new BoolSetting.Builder()
        .name("自动不祥之瓶")
        .description("靠近试炼刷怪笼时若没有「试炼之兆」，自动喝一瓶不祥之瓶——只有带试炼之兆的玩家靠近，"
            + "刷怪笼才会转化为不详试炼刷怪笼。已有试炼之兆/不祥之兆时不喝。")
        .defaultValue(true)
        .onChanged(v -> AutoVaultRunner.AUTO_OMEN_DRINK = v)
        .build());

    private final Setting<AutoVaultRunner.CarryKeepMode> carryKeep = sgGeneral.add(new EnumSetting.Builder<AutoVaultRunner.CarryKeepMode>()
        .name("背包白名单")
        .description("开启功能时扫描背包记录下来的物品，本次会话不当垃圾丢（关闭功能即取消，与战利品/指令白名单互相独立）。")
        .defaultValue(AutoVaultRunner.CarryKeepMode.COUNT)
        .onChanged(v -> AutoVaultRunner.CARRY_KEEP_MODE = v)
        .build());

    private final Setting<String> seed = sgGeneral.add(new StringSetting.Builder()
        .name("世界种子")
        .description("试炼密室坐标需要世界种子。留空则使用已记住的种子（单人模式用 /seed）。")
        .defaultValue("")
        .onChanged(this::applySeed)
        .build());

    /**
     * ★ 2026-09-23（用户要求）：GUI「保留食物」由**下拉单选**改为**自选列表**——与「保留物品白名单」同一套模式
     * （ItemListSetting：点开列表含全部物品、可勾选任意多个）。
     * 留空 = 所有食物一律保留；勾选后 = 只保留勾选的（勾中的非食物物品同样一律保留），其余食物按废弃物处理。
     */
    private final Setting<java.util.List<Item>> keepFood = sgGeneral.add(new ItemListSetting.Builder()
        .name("保留食物")
        .description("点开列表（**只列食物**）勾选要保留的食物，可勾多个。留空=所有食物一律保留；"
            + "勾选后=只保留勾选的，其余食物按废弃物处理（与「保留物品白名单」互相独立）。")
        .filter(AutoVaultRunner::isFoodItem)
        .defaultValue()
        .onChanged(AutoVaultRunner::setKeepFoodItems)
        .build());

    /**
     * ★ 2026-09-23（用户要求「全面照搬 + 把白名单系统同步」）：GUI「保留物品白名单」——下拉列表里**列出全部物品**，
     * 勾中的物品在背包整理 / 跑远丢弃 / 补给打包里一律不丢。与自动宝库那一项写入同一个 runner 字段，两边等价。
     * 与「背包白名单（开局快照）」、写死战利品白名单、/fuyi keep 三条互相独立，只影响它自己这一条。
     */
    private final Setting<java.util.List<Item>> keepWhitelist = sgGeneral.add(new ItemListSetting.Builder()
        .name("保留物品白名单")
        .description("点开列表（包含全部物品）勾选不想被丢掉的物品。勾中的物品在背包整理、跑远丢弃、补给打包时一律保留；"
            + "与「背包白名单」（开局快照）、写死战利品白名单、/fuyi keep 互相独立。留空=不额外保留任何物品。")
        .defaultValue()
        .onChanged(AutoVaultRunner::setGuiKeepItems)
        .build());

    // ---- 时机/时限（与自动宝库同款；清图相关的新增项在最上面） ----
    /** ★ 2.1.0：走到离刷怪笼多少格开始等待转化/充能。 */
    private final Setting<Double> approachR = sgTimings.add(new DoubleSetting.Builder()
        .name("接近距离").description("走到离试炼刷怪笼多少格内就算「进入检测范围」（刷怪笼检测范围 14 格，默认 4 格留余量）。")
        .defaultValue(4.0).min(2.0).max(14.0).sliderMin(2.0).sliderMax(14.0)
        .onChanged(v -> AutoVaultRunner.SPAWNER_APPROACH_R = v).build());
    /** ★ 2.1.0：顶部吸取战利品的停留时间。 */
    private final Setting<Integer> lootStay2 = sgTimings.add(new IntSetting.Builder()
        .name("刷怪笼停留(tick)").description("走到不详刷怪笼顶部后停留吸取战利品的 tick 数（默认 120 = 6 秒；若还在喷物品会自动顺延）。")
        .defaultValue(120).min(20).max(600).sliderMax(600)
        .onChanged(v -> AutoVaultRunner.SPAWNER_LOOT_TICKS = v).build());
    /** ★ 2.1.0：单个刷怪笼总超时。 */
    private final Setting<Integer> spawnerTimeout = sgTimings.add(new IntSetting.Builder()
        .name("单笼超时(tick)").description("单个试炼刷怪笼处理多久还没走完就跳下一个（默认 4000 tick = 200 秒）。")
        .defaultValue(4000).min(200).max(20000).sliderMin(600).sliderMax(12000)
        .onChanged(v -> AutoVaultRunner.SPAWNER_TOTAL_TIMEOUT = v).build());

    private final Setting<Integer> openWait = sgTimings.add(new IntSetting.Builder()
        .name("开宝库等待(tick)").description("（清图不使用，保留以与自动宝库设置一致）").defaultValue(8).min(0).max(200).sliderMax(200).onChanged(v -> AutoVaultRunner.OPEN_WAIT = v).build());
    private final Setting<Integer> mineTimeout = sgTimings.add(new IntSetting.Builder()
        .name("挖蜡烛超时(tick)").description("（清图不使用）").defaultValue(120).min(10).max(600).sliderMax(600).onChanged(v -> AutoVaultRunner.MINE_TIMEOUT = v).build());
    private final Setting<Integer> lootStay = sgTimings.add(new IntSetting.Builder()
        .name("拾取停留(tick)").description("在宝库附近停留收集掉落物的 tick 数（清图不使用）。").defaultValue(160).min(0).max(600).sliderMax(600).onChanged(v -> AutoVaultRunner.LOOT_STAY = v).build());
    private final Setting<Integer> lootTimeout = sgTimings.add(new IntSetting.Builder()
        .name("拾取超时(tick)").description("（清图不使用）").defaultValue(160).min(0).max(600).sliderMax(600).onChanged(v -> AutoVaultRunner.LOOT_TIMEOUT = v).build());
    private final Setting<Double> lootPickupR = sgTimings.add(new DoubleSetting.Builder()
        .name("拾取半径").description("（清图不使用）").defaultValue(4.0).min(1.0).max(12.0).sliderMin(1.0).sliderMax(12.0).onChanged(v -> AutoVaultRunner.LOOT_PICKUP_R = v).build());
    private final Setting<Integer> vaultScanMin = sgTimings.add(new IntSetting.Builder()
        .name("密室扫描半径").description("进入密室后的扫描半径（方块）。").defaultValue(128).min(32).max(256).sliderMax(256).onChanged(v -> AutoVaultRunner.VAULT_SCAN_MIN = v).build());
    private final Setting<Integer> verifyRadius = sgTimings.add(new IntSetting.Builder()
        .name("验证半径").description("落地后验证密室的扫描半径（方块）。").defaultValue(128).min(32).max(256).sliderMax(256).onChanged(v -> AutoVaultRunner.VERIFY_RADIUS = v).build());
    private final Setting<Integer> verifyTimeout = sgTimings.add(new IntSetting.Builder()
        .name("验证超时(tick)").description("密室验证的超时时间。").defaultValue(100).min(20).max(400).sliderMax(400).onChanged(v -> AutoVaultRunner.VERIFY_TIMEOUT = v).build());
    private final Setting<Integer> earlyScanRadius = sgTimings.add(new IntSetting.Builder()
        .name("起始扫描半径").description("开始时搜索目标的半径（方块）。").defaultValue(64).min(16).max(128).sliderMax(128).onChanged(v -> AutoVaultRunner.EARLY_SCAN_RADIUS = v).build());
    private final Setting<Integer> nopathLimit = sgTimings.add(new IntSetting.Builder()
        .name("无路时限(tick)").description("连续多少 tick 无法寻路后判定为真正不可达。").defaultValue(60).min(10).max(300).sliderMax(300).onChanged(v -> AutoVaultRunner.NOPATH_LIMIT = v).build());
    private final Setting<Integer> dropInterval = sgTimings.add(new IntSetting.Builder()
        .name("丢垃圾间隔(秒)").description("每隔多少秒把背包里的垃圾丢一次（默认 3 秒）。只丢不在保留白名单、且不是开局包里就有的物品。")
        .defaultValue(3).min(1).max(60).sliderMin(1).sliderMax(30)
        .onChanged(v -> AutoVaultRunner.DROP_INTERVAL_SECONDS = v).build());

    // ---- 操作 ----
    private final Setting<Keybind> resetKey = sgActions.add(new KeybindSetting.Builder()
        .name("重置进度").description("绑定按键：清除已记录的密室/宝库/蜡烛。").action(() -> AutoVaultRunner.getInstance().resetProgress()).build());
    private final Setting<Keybind> statusKey = sgActions.add(new KeybindSetting.Builder()
        .name("状态").description("绑定按键：在聊天栏打印当前状态。").action(() -> AutoVaultRunner.getInstance().status()).build());
    private final Setting<Keybind> pauseKey = sgActions.add(new KeybindSetting.Builder()
        .name("暂停/继续").description("绑定按键：暂停或继续整个流程。").action(() -> AutoVaultRunner.getInstance().togglePause()).build());
    private final Setting<Keybind> finishKey = sgActions.add(new KeybindSetting.Builder()
        .name("标记完成并下一密室").description("测试/跳关用：立即把当前密室标记为完成并前往下一个密室。")
        .action(() -> AutoVaultRunner.getInstance().forceFinishChamber(MinecraftClient.getInstance())).build());
    private final Setting<Integer> totemTarget = sgActions.add(new IntSetting.Builder()
        .name("图腾补给数").description("补给阶段确保背包内不死图腾数量（1-10）。").defaultValue(1).min(1).max(10).sliderMin(1).sliderMax(10).onChanged(v -> AutoVaultRunner.TOTEM_TARGET = v).build());
    private final Setting<Integer> keyTarget = sgActions.add(new IntSetting.Builder()
        .name("钥匙补给数").description("补给阶段确保背包内不详试炼钥匙数量（1-64）。").defaultValue(27).min(1).max(64).sliderMin(1).sliderMax(64).onChanged(v -> AutoVaultRunner.KEY_TARGET = v).build());
    private final Setting<Integer> supplyAtY = sgActions.add(new IntSetting.Builder()
        .name("补给高度").description("密室完成后先上挖，挖到 y ≥ 本值（默认 0）时中断男中音、就地补给，补给完成后继续上挖到地表。")
        .defaultValue(0).min(-64).max(320).sliderMin(-64).sliderMax(200)
        .onChanged(v -> AutoVaultRunner.SUPPLY_AT_Y = v).build());

    // ---- 调试 ----
    private final Setting<Boolean> execLog = sgGeneral.add(new BoolSetting.Builder()
        .name("执行日志")
        .description("开启时在游戏目录 fuyi/ 下生成 autovault_*.log，把每一条执行轨迹写入文件，便于排查。")
        .defaultValue(true)
        .onChanged(v -> AutoVaultRunner.getInstance().setAvTraceLog(v))
        .build());

    public ChamberClear() {
        super(Addon.CATEGORY, "密室清图", "自动搜索试炼密室并逐个触发/清理其中的试炼刷怪笼（框架同自动宝库）。");
    }

    @Override
    public void onActivate() {
        // 男中音的 mod id 有两种：meteor 自带的是 "baritone-meteor"，独立 Baritone 是 "baritone"。
        if (!BaritoneBridge.present()) {
            String mcVer = FabricLoader.getInstance().getModContainer("minecraft")
                    .map(c -> c.getMetadata().getVersion().getFriendlyString()).orElse("当前");
            ChatUtils.info("§c[fuyi] 密室清图需要 Baritone 才能运行，请安装与游戏同版本的 Baritone（" + mcVer + "）。");
            return;
        }
        applySeed(seed.get());
        pushTuning();
        AutoVaultRunner.setGuiKeepItems(keepWhitelist.get()); // ★ 2026-09-23：GUI 勾选的白名单同步给 runner
        AutoVaultRunner.setKeepFoodItems(keepFood.get());     // ★ 2026-09-23：GUI 自选的「保留食物」同步给 runner
        AutoVaultRunner.getInstance().startSpawnerClear(radius.get());
    }

    @Override
    public void onDeactivate() {
        AutoVaultRunner.getInstance().stop();
    }

    @EventHandler
    private void onTick(TickEvent.Post event) {
        if (!isActive()) return;
        // 只有「当前跑的是清图」才推进——两个模块共用同一个 runner 单例，
        // 若同时开启，避免同一 tick 被推进两次。
        if (AutoVaultRunner.getInstance().getMode() != AutoVaultRunner.Mode.SPAWNER) return;
        AutoVaultRunner.getInstance().tick();
    }

    private void applySeed(String s) {
        if (s == null || s.isBlank()) return;
        try {
            long v = Long.parseLong(s.trim());
            AutoVaultRunner.getInstance().setSeed(v);
            if (MinecraftClient.getInstance().player != null) {
                ChamberFinder.debugPrint(MinecraftClient.getInstance(), v,
                        MinecraftClient.getInstance().player.getBlockPos(), 5);
            }
        } catch (NumberFormatException e) {
            ChatUtils.info("§c[fuyi] 种子不是有效数字：" + s);
        }
    }

    /** 把设置推送到 runner 静态字段（与自动宝库同一批字段）。 */
    private void pushTuning() {
        AutoVaultRunner.TARGET_ALTITUDE = targetAltitude.get();
        AutoVaultRunner.DIG_MODE = digMode.get();
        AutoVaultRunner.AUTO_OMEN_DRINK = autoOmen.get();
        AutoVaultRunner.SPAWNER_APPROACH_R = approachR.get();
        AutoVaultRunner.SPAWNER_LOOT_TICKS = lootStay2.get();
        AutoVaultRunner.SPAWNER_TOTAL_TIMEOUT = spawnerTimeout.get();
        AutoVaultRunner.OPEN_WAIT = openWait.get();
        AutoVaultRunner.MINE_TIMEOUT = mineTimeout.get();
        AutoVaultRunner.LOOT_STAY = lootStay.get();
        AutoVaultRunner.LOOT_TIMEOUT = lootTimeout.get();
        AutoVaultRunner.LOOT_PICKUP_R = lootPickupR.get();
        AutoVaultRunner.VAULT_SCAN_MIN = vaultScanMin.get();
        AutoVaultRunner.VERIFY_RADIUS = verifyRadius.get();
        AutoVaultRunner.VERIFY_TIMEOUT = verifyTimeout.get();
        AutoVaultRunner.EARLY_SCAN_RADIUS = earlyScanRadius.get();
        AutoVaultRunner.NOPATH_LIMIT = nopathLimit.get();
        AutoVaultRunner.DROP_INTERVAL_SECONDS = dropInterval.get();
        AutoVaultRunner.CARRY_KEEP_MODE = carryKeep.get();
        AutoVaultRunner.TOTEM_TARGET = totemTarget.get();
        AutoVaultRunner.KEY_TARGET = keyTarget.get();
        AutoVaultRunner.getInstance().setAvTraceLog(execLog.get());
        AutoVaultRunner.refreshDerived();
    }
}
