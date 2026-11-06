package fuyi.modid;

import meteordevelopment.meteorclient.events.world.TickEvent;
import meteordevelopment.meteorclient.settings.*;
import meteordevelopment.meteorclient.utils.misc.Keybind;
import meteordevelopment.orbit.EventHandler;
import meteordevelopment.meteorclient.systems.modules.Category;
import meteordevelopment.meteorclient.systems.modules.Module;
import meteordevelopment.meteorclient.utils.player.ChatUtils;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.MinecraftClient;
import net.minecraft.item.Item;
import net.minecraft.item.Items;

/**
 * 彗星端（Meteor Client）模块「自动宝库」。
 *
 * 由本插件（fuyi）注册，开启后驱动 {@link AutoVaultRunner} 自动寻找并清理试炼密室：
 * 鞘翅飞行前往 → 下挖 → 开宝库 → 挖蜡烛（依赖 Baritone）。
 *
 * 暴露的参数对应原 fuyi-mod 的常量；被本模块移除的微调项固定使用原 mod 的默认值。
 */
public class AutoVault extends Module {
    private final SettingGroup sgGeneral  = settings.getDefaultGroup();
    private final SettingGroup sgTimings  = settings.createGroup("时机");
    private final SettingGroup sgActions  = settings.createGroup("操作");

    // ★ 2026-09-23（用户要求）：「保留食物」原来的下拉枚举 FoodKeep 已删除，
    //   改为与「保留物品白名单」同一套**自选列表**（ItemListSetting，列出全部物品、可勾多个），
    //   见下方 keepFood 设置。语义：留空=所有食物一律保留；勾选后=只保留勾选的（其余食物按废弃物）。

    // 下拉选择「挖掘方式」：下挖/上挖由谁执行。
    //   MANUAL  = 手动纯垂直（2.0.46 起的既有行为）：下挖只破脚下方块、视角恒定朝下、零水平移动；上挖走男中音 + 卡死手动兜底。
    //   BARITONE= 男中音：下挖与上挖都交给 Baritone 分阶 pathTo（allowBreak 自行挖穿）——
    //             下挖目标 = 扫描到的「第一个红陶瓦」（水平距离最近的标记），上挖目标 = 地表。
    public enum DigMode {
        MANUAL("手动垂直"),
        BARITONE("男中音");

        private final String label;
        DigMode(String label) { this.label = label; }
        @Override public String toString() { return label; }
    }

    // ---- 通用 ----
    private final Setting<Integer> radius = sgGeneral.add(new IntSetting.Builder()
        .name("搜索半径")
        .description("用于搜索试炼密室的半径（方块）。")
        .defaultValue(32).min(8).max(128).sliderMin(8).sliderMax(128)
        .onChanged(v -> AutoVaultRunner.getInstance().setRadius(v))
        .build());

    private final Setting<DigMode> digMode = sgGeneral.add(new EnumSetting.Builder<DigMode>()
        .name("挖掘方式")
        .description("下挖/上挖由谁执行。手动垂直=只破脚下方块、视角恒定朝下、零水平移动（默认，竖井严格垂直，不会拐弯）；"
            + "男中音=交给 Baritone 分阶寻路并挖穿（下挖寻路到「第一个红陶瓦」、上挖挖到地表，允许它自行挖开路径与横向调整）。")
        .defaultValue(DigMode.MANUAL)
        .onChanged(v -> AutoVaultRunner.DIG_MODE = v)
        .build());

    private final Setting<Integer> targetAltitude = sgGeneral.add(new IntSetting.Builder()
        .name("飞行高度")
        .description("鞘翅滑翔的目标巡航/初始爬升高度（方块）。")
        .defaultValue(500).min(200).max(1000).sliderMin(200).sliderMax(1000)
        .onChanged(v -> AutoVaultRunner.TARGET_ALTITUDE = v)
        .build());

    private final Setting<Boolean> avoidSpawners = sgGeneral.add(new BoolSetting.Builder()
        .name("避开生成器")
        .description("开启后，试炼生成器附近的蜡烛会被排除，地面路径会绕开它们。注意：旋风人（Breeze）刷怪笼无论是否开启都会避开——其 14 格内且无遮挡的宝库必然放弃。")
        .defaultValue(true)
        .onChanged(v -> AutoVaultRunner.getInstance().setAvoidSpawners(v))
        .build());

    /** ★ 2.0.317（用户要求）背包白名单粒度：按开局数量保护（默认）/ 整类保护 / 关闭。 */
    private final Setting<AutoVaultRunner.CarryKeepMode> carryKeep = sgGeneral.add(new EnumSetting.Builder<AutoVaultRunner.CarryKeepMode>()
        .name("背包白名单")
        .description("开启功能时扫描背包记录下来的物品，本次会话不当垃圾丢（关闭功能即取消，且与战利品/指令白名单互相独立）。"
            + "按开局数量=只保护开局就有的那份数量，之后捡到的同类超出部分照丢（默认，推荐）；"
            + "整类保护=整类都不丢；关闭=不用这条白名单。")
        .defaultValue(AutoVaultRunner.CarryKeepMode.COUNT)
        .onChanged(v -> AutoVaultRunner.CARRY_KEEP_MODE = v)
        .build());

    private final Setting<Boolean> killMobs = sgGeneral.add(new BoolSetting.Builder()
        .name("自动杀怪")
        .description("开启后，在地面清理密室阶段自动攻击靠近的敌对生物（旋风人/僵尸等）。直接发攻击包、不锁旋转，Grim 服安全；用当前手持物攻击（持剑更快）。与刷怪笼规避共存。")
        .defaultValue(true)
        .onChanged(v -> AutoVaultRunner.getInstance().setKillMobs(v))
        .build());

    private final Setting<String> seed = sgGeneral.add(new StringSetting.Builder()
        .name("世界种子")
        .description("试炼密室坐标需要世界种子。留空则使用已记住的种子（单人模式用 /seed）。")
        .defaultValue("")
        .onChanged(this::applySeed)
        .build());

    /**
     * ★ 2026-09-23（用户要求）：GUI「保留食物」由**下拉单选**改为**自选列表**——与「保留物品白名单」完全同一套模式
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
     * ★ 2026-09-23（用户要求「把白名单系统同步」）：GUI「保留物品白名单」——下拉列表里**列出全部物品**
     * （可搜索、可勾选任意多个），勾中的物品在背包整理 / 跑远丢弃 / 补给打包里一律不丢。
     * 原先只有普通版本（1.21.11）那棵树有，开发者版（1.21.8）没有，此处补齐。
     * 与「背包白名单（开局快照）」、写死战利品白名单、/fuyi keep 三条互相独立，只影响它自己这一条。
     * 默认空 = 不额外保留任何物品（想保什么自己勾）。
     */
    private final Setting<java.util.List<Item>> keepWhitelist = sgGeneral.add(new ItemListSetting.Builder()
        .name("保留物品白名单")
        .description("点开列表（包含全部物品）勾选不想被丢掉的物品。勾中的物品在背包整理、跑远丢弃、补给打包时一律保留；"
            + "与「背包白名单」（开局快照）、写死战利品白名单、/fuyi keep 互相独立。留空=不额外保留任何物品。")
        .defaultValue()
        .onChanged(AutoVaultRunner::setGuiKeepItems)
        .build());

    // ---- 时机/时限 ----
    private final Setting<Integer> openWait = sgTimings.add(new IntSetting.Builder()
        .name("开宝库等待(tick)").description("打开宝库后等待的 tick 数。").defaultValue(8).min(0).max(200).sliderMax(200).onChanged(v -> AutoVaultRunner.OPEN_WAIT = v).build());
    private final Setting<Integer> mineTimeout = sgTimings.add(new IntSetting.Builder()
        .name("挖蜡烛超时(tick)").description("挖一个蜡烛的超时时间。").defaultValue(120).min(10).max(600).sliderMax(600).onChanged(v -> AutoVaultRunner.MINE_TIMEOUT = v).build());
    private final Setting<Integer> lootStay = sgTimings.add(new IntSetting.Builder()
        .name("拾取停留(tick)").description("在宝库附近停留收集掉落物的 tick 数。").defaultValue(160).min(0).max(600).sliderMax(600).onChanged(v -> AutoVaultRunner.LOOT_STAY = v).build());
    private final Setting<Integer> lootTimeout = sgTimings.add(new IntSetting.Builder()
        .name("拾取超时(tick)").description("尝试走到宝库收集掉落物的最大 tick 数。").defaultValue(160).min(0).max(600).sliderMax(600).onChanged(v -> AutoVaultRunner.LOOT_TIMEOUT = v).build());
    private final Setting<Double> lootPickupR = sgTimings.add(new DoubleSetting.Builder()
        .name("拾取半径").description("走到宝库多少格内收集掉落物。").defaultValue(4.0).min(1.0).max(12.0).sliderMin(1.0).sliderMax(12.0).onChanged(v -> AutoVaultRunner.LOOT_PICKUP_R = v).build());
    private final Setting<Integer> vaultScanMin = sgTimings.add(new IntSetting.Builder()
        .name("密室扫描半径").description("进入密室后的扫描半径（方块）。").defaultValue(128).min(32).max(256).sliderMax(256).onChanged(v -> AutoVaultRunner.VAULT_SCAN_MIN = v).build());
    private final Setting<Integer> verifyRadius = sgTimings.add(new IntSetting.Builder()
        .name("验证半径").description("落地后验证密室的扫描半径（方块）。").defaultValue(128).min(32).max(256).sliderMax(256).onChanged(v -> AutoVaultRunner.VERIFY_RADIUS = v).build());
    private final Setting<Integer> verifyTimeout = sgTimings.add(new IntSetting.Builder()
        .name("验证超时(tick)").description("密室验证的超时时间。").defaultValue(100).min(20).max(400).sliderMax(400).onChanged(v -> AutoVaultRunner.VERIFY_TIMEOUT = v).build());
    private final Setting<Integer> earlyScanRadius = sgTimings.add(new IntSetting.Builder()
        .name("起始扫描半径").description("开始时搜索陶瓦标记(红带釉陶瓦)的半径（方块）。").defaultValue(64).min(16).max(128).sliderMax(128).onChanged(v -> AutoVaultRunner.EARLY_SCAN_RADIUS = v).build());
    private final Setting<Integer> nopathLimit = sgTimings.add(new IntSetting.Builder()
        .name("无路时限(tick)").description("连续多少 tick 无法寻路后判定为真正不可达。").defaultValue(60).min(10).max(300).sliderMax(300).onChanged(v -> AutoVaultRunner.NOPATH_LIMIT = v).build());
    /** ★ 2.0.313（用户要求）：每隔多少秒丢一次垃圾（默认 3）。丢的是「非保留白名单 + 非起点已有」的杂物。 */
    private final Setting<Integer> dropInterval = sgTimings.add(new IntSetting.Builder()
        .name("丢垃圾间隔(秒)")
        .description("每隔多少秒把背包里的垃圾丢一次（默认 3 秒）。只丢不在保留白名单、且不是开启模块时包里就有的物品；"
            + "行走/挖掘过程中照样丢（clickSlot 丢物是独立 GUI 事务）。调小=丢得更勤。")
        .defaultValue(3).min(1).max(60).sliderMin(1).sliderMax(30)
        .onChanged(v -> AutoVaultRunner.DROP_INTERVAL_SECONDS = v).build());

    // ---- 操作 ----
    private final Setting<Keybind> resetKey = sgActions.add(new KeybindSetting.Builder()
        .name("重置进度").description("绑定按键：清除已记录的密室/宝库/蜡烛。").action(() -> AutoVaultRunner.getInstance().resetProgress()).build());
    private final Setting<Keybind> statusKey = sgActions.add(new KeybindSetting.Builder()
        .name("状态").description("绑定按键：在聊天栏打印当前状态。").action(() -> AutoVaultRunner.getInstance().status()).build());
    private final Setting<Keybind> packKey = sgActions.add(new KeybindSetting.Builder()
        .name("打包自检").description("绑定按键：立即跑一次打包自检（等价于单人档 /fuyi test），通过聊天栏提示排查问题。若模块未启用会自动启用以驱动流程，并清除残留的暂停态。").action(() -> { if (!isActive()) toggle(); AutoVaultRunner.getInstance().runSupplyTest(); }).build());
    private final Setting<Keybind> finishKey = sgActions.add(new KeybindSetting.Builder()
        .name("标记完成并下一密室").description("测试/跳关用：绑定按键后按下，立即把当前密室标记为完全探索完毕（持久化，跨会话不再重飞），并前往下一个密室；不触发补给/清刷怪笼。可在任意阶段按下。")
        .action(() -> AutoVaultRunner.getInstance().forceFinishChamber(MinecraftClient.getInstance())).build());
    private final Setting<Keybind> pauseKey = sgActions.add(new KeybindSetting.Builder()
        .name("暂停/继续").description("绑定按键：暂停或继续自动宝库流程。暂停期间整个流程冻结（不推进阶段/不破块/不移动），但你的手动调试热键（其它 Meteor 模块）照常执行、互不干扰；再次按下即从原状态继续。")
        .action(() -> AutoVaultRunner.getInstance().togglePause()).build());
    private final Setting<Integer> totemTarget = sgActions.add(new IntSetting.Builder()
        .name("图腾补给数").description("补给阶段确保背包内不死图腾数量（1-10），由 AutoTotem 自动消耗。需将不死图腾存放于末影箱内的潜影盒中（同钥匙/烟花）。")        .defaultValue(1).min(1).max(10).sliderMin(1).sliderMax(10).onChanged(v -> AutoVaultRunner.TOTEM_TARGET = v).build());
    private final Setting<Integer> keyTarget = sgActions.add(new IntSetting.Builder()
        .name("钥匙补给数").description("补给阶段确保背包内不详试炼钥匙数量（1-64），开启宝库消耗。需将钥匙存放于末影箱内的潜影盒中（同图腾/烟花）。").defaultValue(27).min(1).max(64).sliderMin(1).sliderMax(64).onChanged(v -> AutoVaultRunner.KEY_TARGET = v).build());
    private final Setting<Integer> supplyAtY = sgActions.add(new IntSetting.Builder()
        .name("补给高度")
        .description("★补给时机：密室完成后先上挖，挖到 y ≥ 本值（默认 0）时中断男中音、就地补给，补给完成后继续上挖到地表。"
            + "（走竖井甲飞回地表时没有上挖动作，仍按原就地补给。）")
        .defaultValue(0).min(-64).max(320).sliderMin(-64).sliderMax(200)
        .onChanged(v -> AutoVaultRunner.SUPPLY_AT_Y = v).build());

    // ---- 调试 ----
    private final Setting<Boolean> execLog = sgGeneral.add(new BoolSetting.Builder()
        .name("执行日志")
        .description("开启自动宝库时，在游戏目录 fuyi/ 下生成 autovault_*.log，把每一条执行轨迹（阶段切换、起飞/落地逐 tick 判定等）写入文件，便于排查问题。关闭则不生成。")
        .defaultValue(true)
        .onChanged(v -> AutoVaultRunner.getInstance().setAvTraceLog(v))
        .build());

    public AutoVault() {
        super(Addon.CATEGORY, "自动宝库", "自动搜索开启不详宝库。");
    }

    @Override
    public void onActivate() {
        // ★ 2.0.324（严重 bug 修复）：男中音的 mod id 有两种 —— meteor 自带的是 "baritone-meteor"，
        //   独立 Baritone 是 "baritone"，BaritoneBridge.present() 两者都认；只认 "baritone" 会在
        //   「装了男中音却判成没装」时误停模块并弹出「请安装 Baritone」（版本号还是写死的旧版）。
        //   提示文案也改为「与游戏同版本」+ 当前游戏版本，任何 MC 版本都不会再误导。
        if (!BaritoneBridge.present()) {
            String mcVer = FabricLoader.getInstance().getModContainer("minecraft")
                    .map(c -> c.getMetadata().getVersion().getFriendlyString()).orElse("当前");
            ChatUtils.info("§c[fuyi] 自动宝库需要 Baritone 才能运行，请安装与游戏同版本的 Baritone（" + mcVer + "）。");
            return;
        }
        applySeed(seed.get());
        pushTuning();
        AutoVaultRunner.setGuiKeepItems(keepWhitelist.get()); // ★ 2026-09-23：把 GUI 勾选的白名单同步给 runner
        AutoVaultRunner.setKeepFoodItems(keepFood.get());     // ★ 2026-09-23：把 GUI 自选的「保留食物」同步给 runner
        AutoVaultRunner.getInstance().start(radius.get());
    }

    @Override
    public void onDeactivate() {
        AutoVaultRunner.getInstance().stop();
    }

    @EventHandler
    private void onTick(TickEvent.Post event) {
        if (!isActive()) {
            return;
        }
        // ★ 2.1.0：只有「当前跑的是自动宝库」才推进——与「密室清图」共用同一个 runner 单例，
        //   若两个模块同时开着，避免同一 tick 被推进两次。
        if (AutoVaultRunner.getInstance().getMode() != AutoVaultRunner.Mode.VAULT) return;
        AutoVaultRunner.getInstance().tick();
    }

    private void applySeed(String s) {
        if (s == null || s.isBlank()) {
            return;
        }
        try {
            long v = Long.parseLong(s.trim());
            AutoVaultRunner.getInstance().setSeed(v);
            // 自检：立即打印最近密室，便于用 /locate structure minecraft:trial_chambers 核对
            if (MinecraftClient.getInstance().player != null) {
                ChamberFinder.debugPrint(MinecraftClient.getInstance(), v,
                        MinecraftClient.getInstance().player.getBlockPos(), 5);
            }
        } catch (NumberFormatException e) {
            ChatUtils.info("§c[fuyi] 种子不是有效数字：" + s);
        }
    }

    /** 把其余 setting 推送到 runner 的静态字段（setting 变更时实时生效）。被移除的微调项保持原 mod 默认值。 */
    private void pushTuning() {
        AutoVaultRunner.TARGET_ALTITUDE = targetAltitude.get();
        AutoVaultRunner.DIG_MODE = digMode.get(); // ★ 2.0.257：挖掘方式（手动垂直 / 男中音）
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
        AutoVaultRunner.DROP_INTERVAL_SECONDS = dropInterval.get(); // ★ 2.0.313：丢垃圾间隔（秒）
        AutoVaultRunner.CARRY_KEEP_MODE = carryKeep.get();          // ★ 2.0.317：背包白名单粒度
        AutoVaultRunner.TOTEM_TARGET = totemTarget.get();
        AutoVaultRunner.KEY_TARGET = keyTarget.get();
        AutoVaultRunner.getInstance().setAvTraceLog(execLog.get());
        AutoVaultRunner.refreshDerived();
    }
}
