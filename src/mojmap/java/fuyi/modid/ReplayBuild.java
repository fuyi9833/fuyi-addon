package fuyi.modid;

import fuyi.modid.dynamic.DV;
import fuyi.modid.interaction.BlockBreaker;
import fuyi.modid.supply.SlotUtil;
import meteordevelopment.meteorclient.events.world.TickEvent;
import meteordevelopment.meteorclient.settings.BoolSetting;
import meteordevelopment.meteorclient.settings.EnumSetting;
import meteordevelopment.meteorclient.settings.IntSetting;
import meteordevelopment.meteorclient.settings.ProvidedStringSetting;
import meteordevelopment.meteorclient.settings.Setting;
import meteordevelopment.meteorclient.settings.SettingGroup;
import meteordevelopment.meteorclient.settings.StringSetting;
import meteordevelopment.meteorclient.systems.modules.Module;
import meteordevelopment.orbit.EventHandler;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 「复刻建筑」：把「行为记录」模块录下来的建造过程原样重放一遍。
 *
 * <p>记录文件放在 {@code <游戏目录>/fuyi/replay/} 里（可在设置里改），一本建筑一个
 * {@code .log} 文件。开启模块后用下拉列表选中要复刻的那一本，就会按记录里的
 * 时间顺序逐步走位、转头、潜行、放置、破坏。</p>
 *
 * <p><b>为什么能 1:1 复刻</b>：记录里每一刀都带着完整的落点、基准方块、点击面、
 * 命中点、视角与潜行状态，直接把这些字段回放出去即可，不需要再判断朝向或支撑——
 * 朝向已经体现在「点的哪个面」里了。</p>
 *
 * <p><b>记录格式</b>（每行都是 {@code [时间][tick] @(x,y,z) yaw=.. pitch=.. sneak=n slot=n | 类型 字段…}）：</p>
 * <ul>
 *   <li>{@code PLACE}：落点、基准方块、点击面、命中点、物品、潜行</li>
 *   <li>{@code BREAK}：要破坏的坐标与动作</li>
 *   <li>{@code POS}：位置/视角发生变化时的采样，用来还原走位与转头</li>
 * </ul>
 */
public class ReplayBuild extends Module {

    /**
     * 锚点来源：决定记录里那些坐标被解释成「相对谁的偏移」。
     */
    public enum AnchorMode {
        /** 以开启模块时的玩家位置为锚点，对应记录里写的 {@code anchor=}。 */
        PLAYER("玩家位置(记录自带锚点)"),
        /** 以记录中第一个动作的位置为锚点。老记录没有 anchor 行时用这个。 */
        RECORD_START("录制起点(记录首个位置)"),
        /** 手动填一个锚点坐标。 */
        MANUAL("手动坐标"),
        /** 不平移，按绝对坐标原样复刻。 */
        ABSOLUTE("绝对坐标(原样复刻)");

        private final String title;

        AnchorMode(String title) {
            this.title = title;
        }

        @Override
        public String toString() {
            return this.title;
        }
    }

    /** 记录文件都是这个后缀。 */
    private static final String EXT = ".log";

    /** 解析每行统一的前缀：tick、坐标、yaw/pitch、潜行、选中槽。 */
    private static final Pattern PREFIX = Pattern.compile(
        "^\\[(?<time>[\\d:.]+)\\]\\[t(?<tick>-?\\d+)\\]\\s*@\\((?<x>-?[\\d.]+),(?<y>-?[\\d.]+),(?<z>-?[\\d.]+)\\)"
            + "\\s*yaw=(?<yaw>-?[\\d.]+)\\s*pitch=(?<pitch>-?[\\d.]+)"
            + "\\s*sneak=(?<sneak>[01])\\s*slot=(?<slot>\\d+)\\s*\\|\\s*(?<rest>.*)$");

    private static final Pattern PLACE_LAND = Pattern.compile("land=\\((?<x>-?\\d+),(?<y>-?\\d+),(?<z>-?\\d+)\\)");
    private static final Pattern PLACE_CLICK = Pattern.compile("clicked=\\((?<x>-?\\d+),(?<y>-?\\d+),(?<z>-?\\d+)\\)");
    private static final Pattern PLACE_SIDE = Pattern.compile("side=(?<side>[A-Za-z_]+)");
    private static final Pattern PLACE_ITEM = Pattern.compile("item=(?<item>\\S+)");
    /** 新记录会带注册表 ID（minecraft:hopper），优先用它；旧记录没有则退回译名。 */
    private static final Pattern PLACE_ITEM_ID = Pattern.compile("itemId=(?<id>[a-z0-9_:.\\-]+)");
    private static final Pattern PLACE_HIT = Pattern.compile(
        "hit=(?<x>-?[\\d.]+),(?<y>-?[\\d.]+),(?<z>-?[\\d.]+)");

    private static final Pattern BREAK_POS = Pattern.compile("pos=\\((?<x>-?\\d+),(?<y>-?\\d+),(?<z>-?\\d+)\\)");

    /** NOTE 行里的锚点：{@code anchor=x,y,z}。 */
    private static final Pattern ANCHOR = Pattern.compile(
        "anchor=(?<x>-?[\\d.]+),(?<y>-?[\\d.]+),(?<z>-?[\\d.]+)");

    // ==================== 设置 ====================

    private final SettingGroup sgGeneral = settings.getDefaultGroup();
    private final SettingGroup sgPlay = settings.createGroup("回放");

    private final Setting<String> folder = sgGeneral.add(new StringSetting.Builder()
        .name("记录文件夹")
        .description("存放「行为记录」录制文件的文件夹。留空表示 <游戏目录>/fuyi/replay。")
        .defaultValue("")
        .wide()
        .build());

    private final Setting<String> recording = sgGeneral.add(new ProvidedStringSetting.Builder()
        .name("选择建筑")
        .description("下拉列表里的每一项都是文件夹里的一个录制文件。改完文件夹后关掉再开一次模块即可刷新列表。")
        .defaultValue("(无)")
        .supplier(this::recordingNames)
        .build());

    private final Setting<AnchorMode> anchorMode = sgGeneral.add(new EnumSetting.Builder<AnchorMode>()
        .name("锚点")
        .description("坐标以谁为基准。选「玩家位置」时，记录里的坐标会被当作相对录制起点的偏移，"
            + "叠加到你开启模块时站的地方；选「绝对坐标」则原样复刻（必须站在原来那片坐标上）。"
            + "只做平移，不支持旋转/镜像。")
        .defaultValue(AnchorMode.PLAYER)
        .build());

    private final Setting<Integer> anchorX = sgGeneral.add(new IntSetting.Builder()
        .name("手动锚点 X")
        .description("锚点选「手动坐标」时用这个 X。")
        .defaultValue(0).min(-30000000).max(30000000).noSlider()
        .visible(() -> anchorMode.get() == AnchorMode.MANUAL)
        .build());

    private final Setting<Integer> anchorY = sgGeneral.add(new IntSetting.Builder()
        .name("手动锚点 Y")
        .description("锚点选「手动坐标」时用这个 Y。")
        .defaultValue(64).min(-2048).max(2048).noSlider()
        .visible(() -> anchorMode.get() == AnchorMode.MANUAL)
        .build());

    private final Setting<Integer> anchorZ = sgGeneral.add(new IntSetting.Builder()
        .name("手动锚点 Z")
        .description("锚点选「手动坐标」时用这个 Z。")
        .defaultValue(0).min(-30000000).max(30000000).noSlider()
        .visible(() -> anchorMode.get() == AnchorMode.MANUAL)
        .build());

    private final Setting<Integer> speed = sgPlay.add(new IntSetting.Builder()
        .name("速度倍率")
        .description("按录制时间轴推进的倍率。1 = 与录制时同样的节奏；越大越快。")
        .defaultValue(4).min(1).max(50).sliderMin(1).sliderMax(20)
        .build());

    private final Setting<Boolean> replayMovement = sgPlay.add(new BoolSetting.Builder()
        .name("复刻走位")
        .description("按记录还原走位与转头。关掉则只复刻放置与破坏（需要你自己站到附近）。")
        .defaultValue(true)
        .build());

    private final Setting<Boolean> replaySneak = sgPlay.add(new BoolSetting.Builder()
        .name("复刻潜行")
        .description("按记录还原潜行状态。实测记录里 98% 的放置都是在潜行下完成的，建议开着。")
        .defaultValue(true)
        .build());

    private final Setting<Boolean> replayBreak = sgPlay.add(new BoolSetting.Builder()
        .name("复刻破坏")
        .description("按记录还原破坏动作（挖掉放错的方块那段）。")
        .defaultValue(true)
        .build());

    private final Setting<Boolean> verifyPlace = sgPlay.add(new BoolSetting.Builder()
        .name("重放前校验")
        .description("放置前检查世界里那一格是否已经是目标方块：已经是就跳过，避免重复放置。")
        .defaultValue(true)
        .build());

    private final Setting<Integer> navRange = sgPlay.add(new IntSetting.Builder()
        .name("寻路接近距离")
        .description("交给 Baritone 走过去时，离目标点多近就算到了。")
        .defaultValue(2).min(1).max(8).sliderMin(1).sliderMax(6)
        .build());

    private final Setting<Integer> actionTimeout = sgPlay.add(new IntSetting.Builder()
        .name("单步超时(秒)")
        .description("一步动作（寻路/放置/破坏）最多等多久，超时就跳过这一步继续往下，避免整场卡死。")
        .defaultValue(15).min(3).max(120).sliderMin(3).sliderMax(60)
        .build());

    // ==================== 运行时状态 ====================

    /** 解析出来的完整时间轴。 */
    private final List<Action> actions = new ArrayList<>();

    private int cursor = 0;
    private long replayTick = 0L;

    /** 这一步开始的 tick；配合 actionTimeout 判断是否卡住。 */
    private long stepStartTick = 0L;

    /** 当前这一步重试了多少 tick（放置路径上用于「换手后仍放不出去」的兜底）。 */
    private int stepIssued = 0;

    private String loadedName = null;
    private int placeTotal = 0;
    private int breakTotal = 0;
    private int placedCount = 0;
    private int brokenCount = 0;
    private int skippedCount = 0;

    private final BlockBreaker breaker = new BlockBreaker();

    private int tickCounter = 0;

    /**
     * 坐标平移量 = 本次锚点 − 录制锚点。
     *
     * <p>载入时算一次，之后所有记录坐标（玩家位置、基准方块、落点、命中点）都加上它。</p>
     */
    private Vec3 offset = Vec3.ZERO;

    /** 本次采用的锚点（开启模块瞬间玩家所在位置）。 */
    private Vec3 newAnchor = null;

    /** 录制文件里记的锚点；null 表示这份记录没有锚点（旧记录），只能按绝对坐标复刻。 */
    private Vec3 oldAnchor = null;

    /** 从记录文件 NOTE 行里读到的 {@code anchor=x,y,z}；旧记录为 null。 */
    private Vec3 fileAnchor = null;

    public ReplayBuild() {
        super(Addon.CATEGORY, "复刻建筑",
            "把「行为记录」录下来的建造过程原样重放：走位、转头、潜行、放置、破坏都按记录复刻。"
                + "记录文件放在 <游戏目录>/fuyi/replay/，用下拉列表选择要复刻的建筑。");
    }

    // ==================== 生命周期 ====================

    @Override
    public void onActivate() {
        this.actions.clear();
        this.cursor = 0;
        this.replayTick = 0L;
        this.stepIssued = 0;
        this.stepStartTick = 0L;
        this.placedCount = 0;
        this.brokenCount = 0;
        this.skippedCount = 0;
        this.tickCounter = 0;

        Path dir = replayFolder();
        try {
            Files.createDirectories(dir);
        } catch (Throwable t) {
            warning("无法创建记录文件夹：" + dir + " —— " + t);
            toggle();
            return;
        }

        String name = recording.get();
        if (name == null || name.isBlank() || "(无)".equals(name)) {
            warning("没有选择要复刻的建筑。把录制文件放进 " + dir + " 后，关掉再开一次本模块刷新列表。");
            toggle();
            return;
        }

        Path file = dir.resolve(name);

        if (!Files.isRegularFile(file)) {
            warning("找不到录制文件：" + file);
            toggle();
            return;
        }

        parse(file);

        if (this.actions.isEmpty()) {
            warning("录制文件里没有解析出任何动作：" + file);
            toggle();
            return;
        }

        // ---- 锚点：把记录坐标平移到本次基准点 ----
        this.offset = Vec3.ZERO;
        this.oldAnchor = null;
        this.newAnchor = null;
        resolveAnchor();

        this.placeTotal = 0;
        this.breakTotal = 0;

        for (Action a : this.actions) {
            if (a.place != null) {
                this.placeTotal++;
            } else if (a.breakPos != null) {
                this.breakTotal++;
            }
        }

        this.loadedName = name;
        this.stepStartTick = 0L;

        info("开始复刻「%s」：放置 %d 步、破坏 %d 步、走位采样 %d 条。",
            name, this.placeTotal, this.breakTotal, this.actions.size());

        if (this.offset.equals(Vec3.ZERO)) {
            info("锚点=%s：按记录里的原始坐标复刻。", anchorMode.get());
        } else {
            info("锚点=%s：%s → %s（整体平移 %s）。",
                anchorMode.get(), shortVec(this.oldAnchor), shortVec(this.newAnchor), shortVec(this.offset));
        }
    }

    @Override
    public void onDeactivate() {
        if (BaritoneBridge.present()) {
            BaritoneBridge.cancel(BaritoneBridge.getPrimary());
        }
        this.breaker.reset();
        info("复刻结束：已放置 %d / %d，已破坏 %d / %d，跳过 %d 步。",
            this.placedCount, this.placeTotal, this.brokenCount, this.breakTotal, this.skippedCount);
        this.actions.clear();
        this.cursor = 0;
    }

    // ==================== 主循环 ====================

    @EventHandler
    private void onTick(TickEvent.Post event) {
        if (!isActive() || this.mc.player == null || this.mc.level == null) {
            return;
        }

        this.tickCounter++;

        if (this.cursor >= this.actions.size()) {
            info("「%s」复刻完成：放置 %d，破坏 %d，跳过 %d。",
                this.loadedName, this.placedCount, this.brokenCount, this.skippedCount);
            toggle();
            return;
        }

        Action a = this.actions.get(this.cursor);

        // replayTick 表示「复刻时钟」，语义与记录里的 tick 相同：只在等待下一步时才推进。
        // 推进速度 = 速度倍率；某一步实际耗时超过它在记录里的间隔时，时间就自然落后，
        // 从而压缩掉那一段空档，而不是把后续几十步一次性放出去。
        this.replayTick += Math.max(1, speed.get());

        if (a.tick > this.replayTick) {
            if (replayMovement.get()) {
                followPaths();
            }
            return;
        }

        // 单步超时：这一步卡住太久就跳过，避免整场停在这里
        if (this.stepStartTick == 0L) {
            this.stepStartTick = this.tickCounter;
        } else if (this.tickCounter - this.stepStartTick > timeoutTicks()) {
            warning("第 %d/%d 步超时跳过（记录 tick=%d）。", this.cursor + 1, this.actions.size(), a.tick);
            this.skippedCount++;
            advance();
            return;
        }

        // ---- PLACE：放置 ----
        // 注意：这个分支必须排在 POS 前面！
        // 记录里每一行的行首都有 @(x,y,z)，所以「有位置」并不代表这是走位采样——
        // 若用 playerPos != null 判断 POS，PLACE/BREAK 就永远进不去（只会转视角、不放方块）。
        if (a.place != null) {
            if (doPlace(a)) {
                advance();
            } else if (++this.stepIssued > 20) {
                warning("第 %d/%d 步换手后仍无法放置，跳过（需要 %s）。",
                    this.cursor + 1, this.actions.size(),
                    a.place.item == null ? "?" : new ItemStack(a.place.item).getHoverName().getString());
                this.skippedCount++;
                advance();
            }
            return;
        }

        // ---- BREAK：破坏 ----
        if (a.breakPos != null) {
            if (!replayBreak.get()) {
                advance();
                return;
            }
            if (!doBreak(a)) {
                advance(); // 挖完了
            }
            return;
        }

        // ---- POS：走位采样。这一步本身就是「到达目标点」，所以就地推进时间轴 ----
        if (a.playerPos != null) {
            if (replayMovement.get()) {
                faceBy(a.yaw, a.pitch, true);
                setSneak(a.sneak);
                walkTo(a.playerPos);
            }
            advance();
        }
    }

    /**
     * 执行一次放置。
     *
     * @return true 表示这一步已经完成（成功或确定跳过），可以推进游标
     */
    private boolean doPlace(Action a) {
        PlaceStep s = a.place;

        BlockPos target = s.land;

        // 几何自检：点击面 + 偏移必须正好落在记录里的落点上
        BlockPos landPos = s.clicked.relative(s.face);
        if (!landPos.equals(target)) {
            warning("记录的几何不自洽，跳过：点击 " + s.clicked.toShortString() + " 的 " + s.face
                + " 面会落在 " + landPos.toShortString() + "，但落点是 " + target.toShortString());
            this.skippedCount++;
            return true;
        }

        if (s.item == null) {
            this.skippedCount++;
            return true;
        }

        // 已经是目标方块 → 跳过，避免重复放置
        if (verifyPlace.get() && this.mc.level.getBlockState(target).getBlock().asItem() == s.item) {
            return true;
        }

        // 走位：先站到记录里那个位置
        if (replayMovement.get()) {
            walkTo(a.playerPos);

            // 够得着就放。记录里 98% 的刀都在 2 格内，这里放宽到 5.5 格
            // （玩家触及距离 4.5 + 一点余量），免得因为差半格就永远卡住。
            double dist = this.mc.player.getEyePosition().distanceTo(Vec3.atCenterOf(s.clicked));
            if (dist > 5.5) {
                return false; // 还够不着，先走过去
            }
        }

        // 换手：把记录里的那个物品拿到主手
        ItemStack hand = this.mc.player.getMainHandItem();

        if (hand == null || !hand.is(s.item)) {
            if (!SlotUtil.ensureHolding(this.mc, this.mc.player, s.item)) {
                warning("持有不了 " + new ItemStack(s.item).getHoverName().getString() + "，跳过这一步。");
                this.skippedCount++;
                return true;
            }
            return false; // 等下一 tick 让换手包生效
        }

        // 复刻潜行
        boolean sneak = replaySneak.get() && a.sneak;

        if (sneak) {
            setSneak(true);
        }

        // 复刻视角（放在最后，确保放置包带着正确的朝向）
        faceBy(a.yaw, a.pitch, true);

        Vec3 hit = s.hit != null ? s.hit : hitPoint(s.clicked, s.face);

        DV.of(McApi.class).sendBlockInteract(this.mc.player, InteractionHand.MAIN_HAND,
            new BlockHitResult(hit, s.face, s.clicked, false));
        this.mc.player.swing(InteractionHand.MAIN_HAND);

        if (sneak) {
            setSneak(false);
        }

        this.placedCount++;

        // 每 20 刀报一次进度，便于在聊天栏直接看到复刻是否真的在推进
        if (this.placedCount % 20 == 0) {
            info("复刻进度：已放置 %d / %d（第 %d 步 / 共 %d 步）。",
                this.placedCount, this.placeTotal, this.cursor + 1, this.actions.size());
        }

        return true;
    }

    /**
     * 执行一次破坏。
     *
     * @return true 表示还在挖（本 tick 不该推进游标）
     */
    private boolean doBreak(Action a) {
        BlockPos pos = a.breakPos;

        if (replayMovement.get()) {
            walkTo(a.playerPos);
        }

        // mine() 的返回值就是「这一格现在是不是已经挖掉了」（空气/流体也算完成）。
        // 注意不能用 breaker.target() != null 判断：挖完后 target 不会被清掉，会永远不推进。
        boolean done = this.breaker.mine(this.mc, this.mc.player, pos);

        if (done) {
            this.brokenCount++;
            return false;
        }

        return true; // 还在挖
    }

    // ==================== 走位 ====================

    /**
     * 交给 Baritone 走到记录里的那一点；已经很近就直接停下。
     *
     * @param goal 记录里的玩家位置（实数）。寻路只需要格子，取整即可。
     */
    private void walkTo(Vec3 goal) {
        if (goal == null || this.mc.player == null) {
            return;
        }

        if (near(goal, navRange.get())) {
            cancelNav();
            return;
        }

        BlockPos blockGoal = BlockPos.containing(goal);

        if (!BaritoneBridge.present()) {
            // 没有 Baritone 时退化成「朝目标走」：转头 + 前进
            double dx = goal.x - this.mc.player.getX();
            double dz = goal.z - this.mc.player.getZ();
            float yaw = (float) (Mth.atan2(dz, dx) * 57.29577951308232) - 90.0F;
            this.mc.player.setYRot(yaw);
            this.mc.options.keyUp.setDown(true);
            return;
        }

        Object baritone = BaritoneBridge.getPrimary();

        if (BaritoneBridge.isPathing(baritone)) {
            return; // 已经在走了
        }

        this.mc.options.keyUp.setDown(false);
        BaritoneBridge.pathNear(baritone, blockGoal, navRange.get());
    }

    private void cancelNav() {
        if (BaritoneBridge.present()) {
            BaritoneBridge.cancel(BaritoneBridge.getPrimary());
        }
        if (this.mc.options != null && this.mc.options.keyUp != null) {
            this.mc.options.keyUp.setDown(false);
        }
    }

    /** 让 Baritone 朝着「当前正在等的那一步」引路。 */
    private void followPaths() {
        if (this.cursor >= this.actions.size()) {
            return;
        }

        Action a = this.actions.get(this.cursor);

        if (a.playerPos != null) {
            walkTo(a.playerPos);
        }
    }

    private boolean near(Vec3 goal, double range) {
        if (goal == null || this.mc.player == null) {
            return true;
        }
        return this.mc.player.getEyePosition().distanceTo(goal) <= range;
    }

    /** 复刻视角。force = true 时即使变化很小也下发（放置前必须确保服务端拿到朝向）。 */
    private void faceBy(float yaw, float pitch, boolean force) {
        if (this.mc.player == null) {
            return;
        }

        float curYaw = this.mc.player.getYRot();
        float curPitch = this.mc.player.getXRot();

        boolean changed = Math.abs(Mth.wrapDegrees(curYaw - yaw)) > 0.01F
            || Math.abs(curPitch - pitch) > 0.01F;

        if (!force && !changed) {
            return;
        }

        this.mc.player.setYRot(yaw);
        this.mc.player.setXRot(pitch);
        DV.of(McApi.class).sendLook(this.mc.player,
            this.mc.player.getX(), this.mc.player.getY(), this.mc.player.getZ(),
            yaw, pitch, this.mc.player.onGround());
    }

    private void setSneak(boolean sneaking) {
        if (this.mc.player == null) {
            return;
        }
        if (this.mc.player.isShiftKeyDown() == sneaking) {
            return;
        }
        this.mc.player.setShiftKeyDown(sneaking);
        DV.of(McApi.class).sendSneak(this.mc.player, sneaking);
    }

    // ==================== 解析 ====================

    private void parse(Path file) {
        List<String> lines;

        try {
            lines = Files.readAllLines(file, StandardCharsets.UTF_8);
        } catch (Throwable t) {
            warning("读取录制文件失败：" + t);
            return;
        }

        for (String line : lines) {
            if (line == null || line.isBlank()) {
                continue;
            }

            Matcher m = PREFIX.matcher(line);

            if (!m.matches()) {
                continue;
            }

            long tick;
            Vec3 pos;
            float yaw;
            float pitch;
            boolean sneak;

            try {
                tick = Long.parseLong(m.group("tick"));
                // 用实数保存玩家位置：位置无关模式要靠它算平移量，取整会丢精度
                pos = new Vec3(
                    Double.parseDouble(m.group("x")),
                    Double.parseDouble(m.group("y")),
                    Double.parseDouble(m.group("z")));
                yaw = Float.parseFloat(m.group("yaw"));
                pitch = Float.parseFloat(m.group("pitch"));
                sneak = "1".equals(m.group("sneak"));
            } catch (Throwable t) {
                continue;
            }

            String rest = m.group("rest");

            // NOTE 行里可能有 anchor=x,y,z —— 录制时玩家所在位置，位置无关复刻的基准
            if (rest.startsWith("NOTE") && this.fileAnchor == null) {
                Matcher am = ANCHOR.matcher(rest);

                if (am.find()) {
                    try {
                        this.fileAnchor = new Vec3(
                            Double.parseDouble(am.group("x")),
                            Double.parseDouble(am.group("y")),
                            Double.parseDouble(am.group("z")));
                    } catch (Throwable t) {
                        // 解析失败就当作没有锚点
                    }
                }
            }

            if (rest.startsWith("POS")) {
                this.actions.add(Action.pos(tick, pos, yaw, pitch, sneak));
                continue;
            }

            if (rest.startsWith("PLACE")) {
                PlaceStep s = parsePlace(rest);

                if (s != null) {
                    this.actions.add(Action.place(tick, pos, yaw, pitch, sneak, s));
                }
                continue;
            }

            if (rest.startsWith("BREAK")) {
                Matcher bp = BREAK_POS.matcher(rest);

                if (bp.find()) {
                    BlockPos target = new BlockPos(
                        Integer.parseInt(bp.group("x")),
                        Integer.parseInt(bp.group("y")),
                        Integer.parseInt(bp.group("z")));
                    this.actions.add(Action.breakAt(tick, pos, yaw, pitch, sneak, target));
                }
            }
        }
    }

    private PlaceStep parsePlace(String rest) {
        Matcher land = PLACE_LAND.matcher(rest);
        Matcher click = PLACE_CLICK.matcher(rest);
        Matcher side = PLACE_SIDE.matcher(rest);

        if (!land.find() || !click.find() || !side.find()) {
            return null;
        }

        Direction face = parseDirection(side.group("side"));

        if (face == null) {
            return null;
        }

        PlaceStep s = new PlaceStep();
        s.land = new BlockPos(
            Integer.parseInt(land.group("x")),
            Integer.parseInt(land.group("y")),
            Integer.parseInt(land.group("z")));
        s.clicked = new BlockPos(
            Integer.parseInt(click.group("x")),
            Integer.parseInt(click.group("y")),
            Integer.parseInt(click.group("z")));
        s.face = face;

        // 优先用注册表 ID（唯一且稳定）；旧记录没有 itemId 才退回译名匹配
        Matcher itemId = PLACE_ITEM_ID.matcher(rest);

        if (itemId.find()) {
            s.item = itemById(itemId.group("id"));
        }

        if (s.item == null) {
            Matcher item = PLACE_ITEM.matcher(rest);

            if (item.find()) {
                s.item = itemByName(item.group("item"));
            }
        }

        Matcher hit = PLACE_HIT.matcher(rest);

        if (hit.find()) {
            s.hit = new Vec3(
                Double.parseDouble(hit.group("x")),
                Double.parseDouble(hit.group("y")),
                Double.parseDouble(hit.group("z")));
        }

        return s.item == null ? null : s;
    }

    private Direction parseDirection(String s) {
        if (s == null) {
            return null;
        }
        return switch (s.toLowerCase()) {
            case "up" -> Direction.UP;
            case "down" -> Direction.DOWN;
            case "north" -> Direction.NORTH;
            case "south" -> Direction.SOUTH;
            case "west" -> Direction.WEST;
            case "east" -> Direction.EAST;
            default -> null;
        };
    }

    /** 用注册表 ID 查物品，例如 {@code minecraft:hopper}。这是最可靠的还原方式。 */
    private Item itemById(String id) {
        if (id == null || id.isBlank()) {
            return null;
        }

        try {
            net.minecraft.resources.Identifier ident = id.contains(":")
                ? net.minecraft.resources.Identifier.parse(id)
                : net.minecraft.resources.Identifier.withDefaultNamespace(id);

            if (!net.minecraft.core.registries.BuiltInRegistries.ITEM.containsKey(ident)) {
                return null;
            }

            return net.minecraft.core.registries.BuiltInRegistries.ITEM.getValue(ident);
        } catch (Throwable t) {
            return null;
        }
    }

    /** 用物品名反查 Item；遍历注册表，命中中文名或英文名（去空格、忽略大小写）。 */
    private Item itemByName(String name) {
        if (name == null || name.isBlank()) {
            return null;
        }

        String want = name.replace(" ", "").toLowerCase();

        for (Item item : net.minecraft.core.registries.BuiltInRegistries.ITEM) {
            String cn = new ItemStack(item).getHoverName().getString().replace(" ", "").toLowerCase();

            if (cn.equals(want)) {
                return item;
            }

            String path = net.minecraft.core.registries.BuiltInRegistries.ITEM.getKey(item).getPath().replace("_", "");

            if (path.equals(want)) {
                return item;
            }
        }

        return null;
    }

    private Vec3 hitPoint(BlockPos clicked, Direction face) {
        return Vec3.atCenterOf(clicked).add(
            face.getStepX() * 0.5, face.getStepY() * 0.5, face.getStepZ() * 0.5);
    }

    // ==================== 下拉列表 ====================

    /** 下拉列表的数据源：记录文件夹里的所有 .log 文件。 */
    private String[] recordingNames() {
        List<String> out = new ArrayList<>();

        try {
            Path dir = replayFolder();

            if (!Files.isDirectory(dir)) {
                out.add("(无)");
                return out.toArray(new String[0]);
            }

            try (var stream = Files.list(dir)) {
                stream.filter(Files::isRegularFile)
                    .map(p -> p.getFileName().toString())
                    .filter(n -> n.toLowerCase().endsWith(EXT))
                    .sorted()
                    .forEach(out::add);
            }
        } catch (Throwable t) {
            // 列表拿不到就退回占位项，不影响模块本身
        }

        if (out.isEmpty()) {
            out.add("(无)");
        }

        return out.toArray(new String[0]);
    }

    private Path replayFolder() {
        String f = folder.get();

        if (f == null || f.isBlank()) {
            return FabricLoader.getInstance().getGameDir().resolve("fuyi").resolve("replay");
        }

        return Path.of(f);
    }

    private int timeoutTicks() {
        return actionTimeout.get() * 20;
    }

    /**
     * 推进到下一步，并把复刻时钟补上「这一步在记录里占用的间隔」。
     *
     * <p>关键点：<b>不能</b>直接把时钟跳到下一步记录的绝对 tick。记录里两次动作之间
     * 可能隔着几千 tick 的空档（那段时间没有任何采样），跳过去会让整场在几十秒内
     * 被快进完——之前"只转视角、一个方块没放"就伴随这个现象。</p>
     */
    private void advance() {
        long doneTick = this.actions.get(this.cursor).tick;

        this.cursor++;
        this.stepIssued = 0;
        this.stepStartTick = 0L;

        if (this.cursor < this.actions.size()) {
            long gap = Math.max(0L, this.actions.get(this.cursor).tick - doneTick);
            this.replayTick = Math.max(this.replayTick, doneTick) + gap;
        }
    }

    /**
     * 决定「记录坐标相对谁」，并算出整体平移量。
     *
     * <p>平移量 = 本次锚点 − 录制锚点。算出后立即作用到所有已解析的动作上。</p>
     */
    private void resolveAnchor() {
        AnchorMode mode = anchorMode.get();

        if (mode == AnchorMode.ABSOLUTE) {
            return; // 不平移
        }

        // ---- 录制锚点（记录里那个坐标原本相对谁） ----
        if (mode == AnchorMode.PLAYER) {
            // 只有新记录（写入了 anchor= 行）才认这个
            this.oldAnchor = this.fileAnchor;

            if (this.oldAnchor == null) {
                warning("这份记录没有 anchor 行（是旧版录制）→ 本次退回「录制起点」作为锚点。"
                    + "想精确控制请改用「录制起点」或「手动坐标」。");
                this.oldAnchor = firstActionPos();
            }
        } else {
            // 其余模式都以「记录里第一个动作的位置」为录制锚点
            this.oldAnchor = firstActionPos();
        }

        if (this.oldAnchor == null) {
            warning("记录里没有任何位置信息，无法平移 → 按绝对坐标复刻。");
            return;
        }

        // ---- 本次锚点（记录坐标要挪到哪） ----
        // PLAYER 与 RECORD_START 的「本次锚点」都是玩家当前位置：
        //   PLAYER       → 平移量 = 玩家位置 − 录制时玩家位置
        //   RECORD_START → 平移量 = 玩家位置 − 记录首个动作位置
        // 区别只在「录制锚点」取哪一个（见上）。
        switch (mode) {
            case PLAYER, RECORD_START -> {
                if (this.mc.player != null) {
                    this.newAnchor = new Vec3(this.mc.player.getX(), this.mc.player.getY(), this.mc.player.getZ());
                }
            }
            case MANUAL -> this.newAnchor = new Vec3(anchorX.get(), anchorY.get(), anchorZ.get());
            default -> {
            }
        }

        if (this.newAnchor == null) {
            warning("拿不到本次锚点（玩家为空？）→ 按绝对坐标复刻。");
            return;
        }

        // 先把「本次锚点 − 录制锚点」各自取整再相减，得到精确的整数平移量。
        // 若先相减再逐轴取整，小数部分会被各自舍入（例如 234.66→235），
        // 建筑相对玩家的位置就会整体偏掉零点几格。
        this.offset = new Vec3(
            Math.round(this.newAnchor.x) - Math.round(this.oldAnchor.x),
            Math.round(this.newAnchor.y) - Math.round(this.oldAnchor.y),
            Math.round(this.newAnchor.z) - Math.round(this.oldAnchor.z));

        applyOffset();
    }

    private Vec3 firstActionPos() {
        for (Action a : this.actions) {
            if (a.playerPos != null) {
                return a.playerPos;
            }
        }
        return null;
    }

    /**
     * 把所有记录坐标平移到本次锚点。
     *
     * <p>注意用 {@link Vec3} 而不是 BlockPos 保存玩家位置：记录里的 y 是实数
     * （例如 -58.00、-60.00 之间还有小数），取整会丢掉精度、影响站位还原。</p>
     */
    private void applyOffset() {
        if (this.offset.equals(Vec3.ZERO)) {
            return;
        }

        for (Action a : this.actions) {
            a.shift(this.offset);
        }
    }

    private static String shortVec(Vec3 v) {
        return String.format("(%.1f,%.1f,%.1f)", v.x, v.y, v.z);
    }

    /** 平移一个方块坐标：按取整后的偏移量整体挪动，避免浮点误差累积到格子边界外。 */
    private static BlockPos shiftPos(BlockPos p, Vec3 off) {
        if (p == null) {
            return null;
        }
        return p.offset((int) Math.round(off.x), (int) Math.round(off.y), (int) Math.round(off.z));
    }

    // ==================== 时间轴数据结构 ====================

    private static final class Action {
        final long tick;
        final float yaw;
        final float pitch;
        final boolean sneak;

        /** 玩家位置（实数），位置无关模式下会被整体平移。 */
        Vec3 playerPos;

        PlaceStep place;
        BlockPos breakPos;

        private Action(long tick, Vec3 playerPos, float yaw, float pitch, boolean sneak) {
            this.tick = tick;
            this.playerPos = playerPos;
            this.yaw = yaw;
            this.pitch = pitch;
            this.sneak = sneak;
        }

        /** 按平移量整体挪动这一步涉及的所有坐标。 */
        void shift(Vec3 off) {
            this.playerPos = this.playerPos.add(off);

            if (this.breakPos != null) {
                this.breakPos = shiftPos(this.breakPos, off);
            }

            if (this.place != null) {
                this.place.shift(off);
            }
        }

        static Action pos(long tick, Vec3 playerPos, float yaw, float pitch, boolean sneak) {
            return new Action(tick, playerPos, yaw, pitch, sneak);
        }

        static Action place(long tick, Vec3 playerPos, float yaw, float pitch, boolean sneak, PlaceStep s) {
            Action a = new Action(tick, playerPos, yaw, pitch, sneak);
            a.place = s;
            return a;
        }

        static Action breakAt(long tick, Vec3 playerPos, float yaw, float pitch, boolean sneak, BlockPos target) {
            Action a = new Action(tick, playerPos, yaw, pitch, sneak);
            a.breakPos = target;
            return a;
        }
    }

    private static final class PlaceStep {
        BlockPos land;
        BlockPos clicked;
        Direction face;
        Vec3 hit;
        Item item;

        void shift(Vec3 off) {
            this.land = shiftPos(this.land, off);
            this.clicked = shiftPos(this.clicked, off);
            this.hit = this.hit == null ? null : this.hit.add(off);
        }
    }
}
