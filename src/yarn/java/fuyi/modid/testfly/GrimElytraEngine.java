package fuyi.modid.testfly;

import fuyi.modid.McApi;
import fuyi.modid.dynamic.DV;
import fuyi.modid.flight.FireworkUse;

import fuyi.modid.ancient.asm.accessors.IPlayerMoveC2SPacket;
import fuyi.modid.ancient.asm.accessors.IVec3d;
import fuyi.modid.ancient.fly.events.ElytraUpdateEvent;
import fuyi.modid.ancient.fly.events.TravelEvent;
import fuyi.modid.flight.FlyInventory;
import fuyi.modid.ancient.fly.util.FlyRotation;
import fuyi.modid.flight.Timer;
import fuyi.modid.testfly.navigation.ElytraBox;
import meteordevelopment.meteorclient.MeteorClient;
import meteordevelopment.meteorclient.events.entity.player.SendMovementPacketsEvent;
import meteordevelopment.meteorclient.events.packets.PacketEvent;
import meteordevelopment.orbit.EventHandler;
import net.minecraft.client.gui.screen.ChatScreen;
import net.minecraft.client.gui.screen.ingame.CreativeInventoryScreen;
import net.minecraft.client.gui.screen.ingame.HandledScreen;
import net.minecraft.client.gui.screen.ingame.InventoryScreen;
import net.minecraft.entity.Entity;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.network.packet.Packet;
import net.minecraft.network.packet.c2s.play.ClientCommandC2SPacket;
import net.minecraft.network.packet.c2s.play.PlayerMoveC2SPacket;
import net.minecraft.network.packet.s2c.play.EntityVelocityUpdateS2CPacket;
import net.minecraft.network.packet.s2c.play.PlayerPositionLookS2CPacket;
import net.minecraft.network.packet.s2c.play.PositionFlag;
import net.minecraft.screen.slot.SlotActionType;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;

import static meteordevelopment.meteorclient.MeteorClient.mc;

/**
 * LeavesHack 1.7.2 GrimElytraFly 完整复刻（开箱测试用）。
 * 默认参数全部固定为常量（原版默认值），裁剪 Follower/SpearChase/GlobalSetting/ElytraPathing 依赖。
 * 按键输入由 ChestTest 状态机模拟（setPressed），引擎逻辑与 1.7.2 一致。
 */
public class GrimElytraEngine {
    public static GrimElytraEngine INSTANCE;

    // ---- 固定默认参数（原版 defaultValue）----
    public static final FireWorkMode FIRE_WORK_MODE = FireWorkMode.Auto;
    public static final int PACKET_DELAY = 3;
    public static final boolean STAND = true;
    public static final boolean RELEASE_SNEAK = true;
    public static final boolean PRESS_SNEAK = true;
    public static final int RELEASE_DELAY = 100;
    public static final double FIREWORK_DELAY = 1000.0;
    public static final double AUTO_FIREWORK_DELAY = 1000.0;
    public static final boolean CHECK_FIREWORK = true;
    public static final boolean INVENTORY_SWAP = true;
    public static final boolean CONTROL = true;
    public static final double FALL_SPEED = 0.02;
    public static final boolean DEBUG = false;
    public static final boolean AIR_COAST = false;
    public static final boolean ADAPTIVE_DELAY = false;
    public static final boolean SMART_START = false;
    public static final double LOOK_SMOOTH = 0.0;
    public static final double HOVER_DRIFT = 0.0;
    // ================= 客户端物理操纵开关（2.0.247 起全部默认关闭）=================
    // 2026-09-16 21:02 实跑铁证：这服的 AC 会**服务端纠正**任何"客户端脱离预测"的状态 ——
    //   ① 冻结期间客户端每 tick 写 (0,0,0)、客户端不可能下沉，却被服务端**拉回 11 格**（-40→-51）；
    //   ② 盒内小写入被无视：写 y=0 仍以 0.68 格/tick 下沉；写 +0.717 上爬 → 实际 -0.78；
    //      而紧接一次 raw 的 setY=1.7 立刻变成 +0.62 → +1.59（只有大幅度原样写入才动）。
    // 结论：②水平无重力 / ③悬浮冻结 / ④接受盒 在严苛 AC 上适得其反（会换来 setback），
    //   全部改成默认关闭、保留代码与开关（要复现/调参时一键打开）。①只穿不脱**保留**——
    //   服务端本来就要求胸槽是鞘翅才认滑翔，那条是与服务端一致的修正。
    /** ★② 水平无重力（2.0.245）—— 默认关。 */
    public static final boolean HORIZONTAL_NO_GRAVITY = false;
    /** 只有本 tick 注入速度的竖直分量 ≤ 这个值（格/tick）才开无重力：纯水平巡航/对位。 */
    public static final double NO_GRAVITY_MAX_AIM_Y = 0.2;
    /** ★④ 接受盒注入（2.0.246）—— 默认关（本服模型不匹配，见上）。 */
    public static final boolean ELYTRA_BOX = false;
    /** true = 角点填充（想要哪边就推到盒边，权限最大）；false = 把想注入的速度夹进盒里（更保守、更保精度）。 */
    public static final boolean ELYTRA_BOX_CORNER = false;
    /** 盒解算失败/过窄时的兜底：夹出来的速度小于"命令速度 × 这个比例"就退回原来的直接注入。 */
    public static final double ELYTRA_BOX_MIN_RATIO = 0.35;
    /** ★③ 悬浮冻结（2.0.246 起；2.0.251 改成"位置锁"）—— 由模块在 PLAN/PREVIEW/HOLD 期间置 true。
     *
     * <p><b>2.0.251 的关键修正（照抄参考端子 leavesHack / OpenKalama 的悬停）</b>：参考端子在悬停时
     * 坐标能 300+ tick 纹丝不动、而速度显示 1.70 —— 它靠的<b>不是写速度</b>，而是<b>把位置钉死</b>：
     * OpenKalama 的 {@code FloatingUtils}＝"取消移动 + {@code restorePos()}"，本项目
     * {@code ElytraControl.SILENT}＝"发包前回滚坐标"。我们原实现只在 travel HEAD 写速度，
     * 服务端照样按它自己的滑翔模拟把人推走（实测 226 次位置校正、驻留 4 tick 漂 2.51 格）。
     * 现在：HEAD 清零速度 + 关重力，<b>RETURN（travel 之后、发移动包之前）把坐标钉回锚点</b> ——
     * 客户端与"即将发出的移动包"都不动，服务端看不到位移。</p>
     */
    public static final boolean HOVER_FREEZE = true;
    /**
     * ★半悬停（2.0.248）：空闲悬浮只钉水平（x=z=0），<b>竖直交给原版物理</b>。
     *
     * <p>依据（2026-09-16 21:53 纠偏遥测）：PLAN 相位 226 次位置校正**全部 Δy&lt;0（只会往下拽）**，
     * 而同一个包里的 Δx/Δz ≈ 0 —— 服务端<b>接受我们"水平停住"</b>，只反对我们"把 y 撑住"
     * （旧写法每 tick 写 {@code y=+0.02} 去对抗它自己的滑翔下沉，于是差距累积、它定期拉一把）。
     * 关掉 y 写入后，客户端与它自己的模拟一致地下沉，横向仍然钉在箱列上。
     */
    public static final boolean HOVER_HOLD_Y = false;
    public static final double COAST_FEEL = 0.0;
    public static final double MAX_YAW_STEP = 32.0;
    public static final double MAX_PITCH_STEP = 22.0;
    public static final double CLIMB_PITCH_STEP = 40.0;
    public static final double DIAGONAL_PITCH = 40.0;
    public static final double SNEAK_BRAKE = 1.0;
    public static final double VELOCITY_ALIGN = 0.16;
    public static final double HARD_TURN_DEG = 95.0;
    public static final double TURN_FIREWORK_CD = 1000.0;
    public static final double CLIMB_FIREWORK_CD = 220.0;
    public static final boolean HARD_TURN_FORCE_SWAP = true;
    public static final boolean CLIMB_BOOST_FW = true;
    public static final boolean CUBE_SNAP_LOOK = true;
    public static final boolean CRUISE_BOOST = true;
    public static final double CRUISE_SPEED_BPS = 34.0;
    public static final double COMBO_PRIME_RATIO = 0.9;
    public static final boolean COMBO_INHERIT = true;
    public static final double CRUISE_ACCEL = 0.045;
    public static final double CRUISE_FIREWORK_CD = 480.0;
    public static final boolean SPOOF_OFF_GROUND = true;
    public static final boolean AUTO_TAKEOFF = true;
    public static final double TAKEOFF_HEIGHT_RATIO = 0.67;
    public static final double TAKEOFF_JUMP_HEIGHT = 1.25;
    public static final boolean TAKEOFF_FIREWORK = true;
    // ★照搬 LeavesHack：Follower speed = followSpeed(默认 1.7)；手动模式水平归一心同样用 flySpeed(1.7)。
    public static final double MANUAL_SPEED = 1.7;   // 手动模式水平归一速度（对应 LeavesHack flySpeed 默认）
    public static final double MIN_DIR_SPEED = 0.6;  // dirFly 防失速钳制下限：鞘翅水平速度过低会失速下坠

    // ---- 状态 ----
    public float yaw = FlyRotation.rotationYaw;
    public float pitch = FlyRotation.rotationPitch;
    public boolean isFallFlying = false;
    public int packetDelayInt = 0;
    private final Timer fireworkTimer = new Timer();
    private final Timer turnFireworkTimer = new Timer();
    private final Timer climbFireworkTimer = new Timer();
    private float smoothYaw;
    private float smoothPitch;
    private boolean smoothInit;
    private int ticksSinceStart = 999;
    private int effectiveDelay = 3;
    private double lastHorizSpeed;
    private long tickCounter;
    private boolean inEquipWindow;
    private boolean pendingTurnFirework;
    private boolean pendingClimbFirework;
    // ★按需发包（照搬 Rotation.snapAt）：视角变化才补发 Full；记录上次已发视角用于 diff。
    private boolean lookSent = false;
    private float lastSentYaw = 0f;
    private float lastSentPitch = 0f;
    private float lastCubeTargetYaw = Float.NaN;
    private float lastCubeTargetPitch = Float.NaN;
    private boolean cruisePrimed;
    private int lastDirId = -1;
    private float lastDirYaw;
    private float lastDirPitch;
    private boolean lastDirHadLook;
    private int takeoffPhase;
    private boolean takeoffJumpDone;
    private int jumpKeyHoldLeft;
    private int takeoffAirTicksLived;
    private double takeoffStartY;

    public boolean active = false;

    // ★空闲悬浮总开关（ChestTest 关掉）：dirFly=false 且无操控输入时，onTravel 会走 applyHover 抵消重力
    //   把玩家悬停/缓慢上飘。ChestTest 只在 dirFly/起飞相位机驱动，空闲（SCAN 等）绝不需要悬浮——
    //   关掉后空闲态不再写速度，玩家自然滑翔下落，消除"开完箱子无动作缓慢上升"。单独用 Follower 保持 true。
    public boolean autoHover = true;

    // ★Y 变动来源追踪（受 yTrace 开关）：记录本 tick 最后一个写 y 的引擎入口（yTraceSrc）；
    //   wroteYThisTick 标记本 tick 引擎是否写过 y 速度。用于定位"直飞段上下震荡"——
    //   看 [YTrace] 里 src 是 applyDirFly（位置反馈闭环）还是 vanilla（原版物理/重力）。
    public boolean yTrace = false;
    public String yTraceSrc = "none";
    public boolean wroteYThisTick = false;

    // ---- RISE 稳定起飞模式：保持穿着鞘翅（只 START 不脱鞘翅、不起飞烟花）----
    // 1.21.8 服务端 canGlide 检查会在"穿鞘翅窗"脱鞘翅瞬间清滑翔 → 起飞时放烟花推一下、滑翔断、掉下来；
    // ChestTest 在 RISE 阶段置 true，滑翔稳定一次爬升；其他阶段保持原版"穿鞘翅窗"行为。
    public boolean keepElytraOn = false;

    // ---- ★② 水平无重力（2.0.245）：本 tick 是否临时把 noGravity 打开过，以及打开前的原值 ----
    private boolean noGravitySet = false;
    private boolean noGravityPrev = false;

    // ---- ★③ 悬浮冻结（2.0.246）：规划/预览/驻留期间由模块置 true ----
    //   true 时：HEAD 清零速度 + 关重力，RETURN 把坐标钉回锚点（2.0.251 的位置锁）。
    //   实测（2026-09-16 18:55）旧写法（只写 +0.02 抵重力）在规划期间仍会一路漂：-40→-55（1 秒 15 格）。
    public boolean hoverFreeze = false;
    /** ★悬停锚点（进入悬停那一刻的坐标，位置锁用）。 */
    private Vec3d hoverAnchor = null;
    // ★2.6.42 拆「静止同步位置锁」（settlePositionLock，2.6.40 刀2 引入）：
    //   2.6.41 实跑证明它和飞行是**每 tick 对撞**的两套写入 —— 静止同步期间锚点把人写回旧坐标，
    //   服务端按它认可的飞行位置下发校正又把人写到飞行点，同一字段每 tick 横跳 100~217 格，
    //   全会话 524 次"拉回"、18 次大校正（12:53~12:59）18 次前置都是"连续 3 次校正→静止同步"。
    //   用户裁定（2026-10-11："全都改"）：静止期间**只留控制链一套** —— 律保持在控、目标速度写零
    //   （autoHover 分支自带无重力），锚点回钉整个拆除，位置锁只保留 hoverFreeze 的原语义。
    /** 静止同步结束时作废悬停锚点（hoverFreeze 位置锁的收尾，原 2.6.40 刀2 逻辑保留）。 */
    public void clearHoverAnchor() {
        hoverAnchor = null;
    }

    // ================= ★2.6.35 12-A/12-C（用户裁定原话："12-B不改，其他改了。改完编译。"）=================
    //   12-A：**静止段吞自身速度包** —— HOLD / DROP / 静止同步（acSettleTicks>0）期间，服务端发给
    //     我们自己的 `EntityVelocityUpdateS2CPacket` 一律 `event.cancel()` 吞掉（Meteor
    //     ClientConnectionMixin 对取消的 Receive 包直接丢弃，永远不会应用到玩家）。
    //     这是"速度寄存 → 解冻一次性兑现 ≈1.2 格横移"的**通道级根除**：12-B 的"解冻兑现"按裁定
    //     不改，那就从源头不让速度进门。只取消包本身 —— 计数、记账、日志全部照旧；
    //     位置包（PlayerPositionLookS2CPacket）**永不取消**。HOLD/DROP 没有烟花发射，无误伤。
    //     标记由 ChestTest 每 tick 刷新（acSettleTicks 分支提前 return 之前就要置位）。
    //   12-C：**证据包** —— 置位期间放开"前 5 条 / 每 20 条才露 1 条"的门槛，
    //     全量打印速度包 + 位置包（含 Δx/Δz 横移分量），纯日志、零行为变更。
    public boolean suppressVelocityCorrections = false;
    public boolean fullCorrectionLog = false;

    // ================= ★纠偏遥测（2.0.247）=================
    // 严苛 AC 上"客户端脱离服务端预测"会被拉回：位置校正 `PlayerPositionLookS2CPacket` 与
    // 自身速度校正 `EntityVelocityUpdateS2CPacket`。这两个包以前**一个都没监听**，于是
    // 「掉高/卡住/漂移」到底是"我们写错了"还是"服务端把我们拽回去了"根本分不清
    // （2026-09-16 21:02 那次冻结期间客户端每 tick 写 0 却掉 11 格，就是典型的无解释漂移）。
    // 现在每个事件都计数 + 记最近一次的量，模块据此立刻重规划/换目标，并把它写进日志。
    public int setbackCount = 0;                // 位置校正累计次数
    // ★2.6.23 探针：**未激活（active=false）时段**的位置校正计数 —— 降落段/竖井下挖段原来一条都不记
    //   （见 onPacketReceive 里 inactive 分支的注释）。模块据此回答"降落/下挖到底有没有被拉回"。
    public int inactiveSetbackCount = 0;
    public double lastInactiveSetbackDist;
    public int velocityCorrectionCount = 0;     // 自身速度校正累计次数
    public long lastSetbackTick = -1;           // 最近一次位置校正发生在第几 tick
    public double lastSetbackDx, lastSetbackDy, lastSetbackDz, lastSetbackDist;
    public double lastVelocityCorrectionY;
    /**
     * ★2.6.87 探针：**最近一次服务端速度包（{@code EntityVelocityUpdateS2CPacket}）的完整三分量 + 到达时的玩家年龄**。
     *
     * <p>为什么加：2026-10-18 那份 12 小时日志里，卡死现场反复出现「程序指令是 0.08、实测 vy 却是 0.850」
     * 这种差 10 倍的数，而服务端位置校正/速度校正计数都是 0（服务端没拽人）。到底是
     * 「服务端发了个速度包把值改成 0.85」还是「我们自己的代码写进去的」，光看旧的
     * {@code lastVelocityCorrectionY} 分不出（只有一个 y 分量、没有到达时刻），所以补全。
     */
    public double lastVelocityCorrectionX, lastVelocityCorrectionZ;
    public long lastVelocityCorrectionAge = -1;   // 速度包到达时的 player.age（-1 = 本段还没收到过）
    /** 距最近一次位置校正过了多少 tick（模块用它判断"刚刚被拉回"）。 */
    public int ticksSinceSetback = Integer.MAX_VALUE;

    /** 复位纠偏计数（换目标/新一轮跑）。 */
    public void resetCorrections() {
        setbackCount = 0;
        velocityCorrectionCount = 0;
        ticksSinceSetback = Integer.MAX_VALUE;
    }

    @EventHandler
    private void onPacketReceive(PacketEvent.Receive event) {
        // ★2.0.248：只由"正在跑的那个引擎实例"记录 —— 工程里有两个实例（开箱测试 / 古城飞行），
        //   加了这个闸门日志才不会每行重复两遍（速度注入本来就有 onTravel 的 !active 闸门，不受影响）。
        if (mc.player == null) return;
        Packet<?> p = event.packet;
        if (!active) {
            // ★2.6.23 探针（用户 2026-10-07 授权"探针全部加上"）：
            //   用户报"降落阶段拉回严重""竖井下挖拉回严重"，但这两个时段引擎是 inactive 的 ——
            //   `enable()` 全工程只有 ChestTest.java:788 一处调用，于是在旧的 `if (!active) return`
            //   闸门下**一段纠偏都不记**（本轮 10/7 日志 13 分钟只有 1 条 [纠偏]，位置校正=0），
            //   "有没有被拉回"完全无从取证。
            //   现在**未激活时也记位置校正**（PlayerPositionLookS2CPacket = 服务端把人拽回去的那个包，
            //   本身罕见、不会刷屏）；速度校正（烟花推进每发都会触发一段）在未激活段不记，避免噪音。
            if (p instanceof PlayerPositionLookS2CPacket pos2) {
                Vec3d here2 = DV.of(McApi.class).getEntityPos(mc.player);
                Vec3d target2 = pos2.change().position();
                double dx2 = target2.x - here2.x, dy2 = target2.y - here2.y, dz2 = target2.z - here2.z;
                double dist2 = Math.sqrt(dx2 * dx2 + dy2 * dy2 + dz2 * dz2);
                inactiveSetbackCount++;
                lastInactiveSetbackDist = dist2;
                System.out.println(String.format(
                    "[纠偏·探针] 位置校正(未激活) #%d |Δ|=%.2f Δ=(%.2f,%.2f,%.2f) 滑翔=%b dirFly=%b 位置=(%.1f,%.1f,%.1f)",
                    inactiveSetbackCount, dist2, dx2, dy2, dz2,
                    mc.player.isGliding(), dirFly, here2.x, here2.y, here2.z));
            }
            return;
        }
        if (p instanceof PlayerPositionLookS2CPacket pos) {
            Vec3d here = DV.of(McApi.class).getEntityPos(mc.player);
            Vec3d target = pos.change().position();
            boolean relative = pos.relatives().contains(PositionFlag.DELTA_X)
                || pos.relatives().contains(PositionFlag.DELTA_Y)
                || pos.relatives().contains(PositionFlag.DELTA_Z);
            double dx = target.x - here.x, dy = target.y - here.y, dz = target.z - here.z;
            double dist = Math.sqrt(dx * dx + dy * dy + dz * dz);
            setbackCount++;
            ticksSinceSetback = 0;
            lastSetbackTick = tickCounter;
            lastSetbackDx = dx;
            lastSetbackDy = dy;
            lastSetbackDz = dz;
            lastSetbackDist = dist;
            // 服务端位置是唯一可信起点；旧的客户端速度/位置预测链立即作废。
            law.acceptServerPositionCorrection();
            // 小校正很频繁（保活/微调），只在"大校正或前几次"时打日志，避免刷屏；
            // ★2.6.35 12-C：静止段取证期间（fullCorrectionLog）放开门槛 → 位置包全量打印（看横移分量）
            if (fullCorrectionLog || dist > 0.5 || setbackCount <= 5 || setbackCount % 20 == 0) {
                System.out.println(String.format(
                    "[纠偏] 位置校正 #%d Δ=(%.2f,%.2f,%.2f) |Δ|=%.2f %s 滑翔=%b dirFly=%b 位置=(%.1f,%.1f,%.1f)",
                    setbackCount, dx, dy, dz, dist, relative ? "相对量包" : "绝对坐标",
                    mc.player.isGliding(), dirFly, here.x, here.y, here.z));
            }
        } else if (p instanceof EntityVelocityUpdateS2CPacket vel && vel.getEntityId() == mc.player.getId()) {
            velocityCorrectionCount++;
            Vec3d velVec = DV.of(McApi.class).getPacketVelocity(vel);
            lastVelocityCorrectionY = velVec.y;
            // ★2.6.87 探针：记全三分量 + 到达时刻（见字段注释：查"0.08 指令 vs 0.85 实测"那个差）
            lastVelocityCorrectionX = velVec.x;
            lastVelocityCorrectionZ = velVec.z;
            lastVelocityCorrectionAge = mc.player == null ? -1 : mc.player.age;
            law.acceptServerVelocity(DV.of(McApi.class).getPacketVelocity(vel));
            // ★2.6.35 12-C：静止段取证期间放开门槛全量打印（"每 20 条才露 1 条"查不了源头）
            if (fullCorrectionLog || velocityCorrectionCount <= 5 || velocityCorrectionCount % 20 == 0) {
                System.out.println(String.format(
                    "[纠偏] 速度校正 #%d v=(%.3f,%.3f,%.3f) 滑翔=%b dirFly=%b 位置=(%.1f,%.1f,%.1f)%s",
                    velocityCorrectionCount, velVec.x, velVec.y, velVec.z,
                    mc.player.isGliding(), dirFly, mc.player.getX(), mc.player.getY(), mc.player.getZ(),
                    suppressVelocityCorrections ? " ★服务端权威速度（不再吞包）" : ""));
            }
            // ★2.6.264：服务器始终是权威。位置/速度校正不再取消或隐藏，
            // 控制律下一拍从服务端确认值重新收敛。
        }
    }

    // ---- 奥卡姆 Follower 联动复刻：持续朝单一方向硬写速度飞行（dirFly 模式）----
    // 原版 Follower.onTick 算朝向（yaw/pitch）+ onTravel 按方向硬写速度；
    // 此处由 ChestTest 等外部设置 dirYaw/dirPitch 并置 dirFly=true，引擎完全按原版逻辑接管。
    public boolean dirFly = false;
    public float dirYaw;
    public float dirPitch;
    public double dirSpeed = 1.7;

    // ==================================================================
    // ★2.1.15（用户要求）：开箱测试改用「鞘翅控制」那套控制律，替代原来的甲飞注入。
    //
    //   打开时（开箱测试在 onActivate 里置 true）：{@link #onTravel} 把整条速度链交给
    //   {@link ElytraControlLaw} —— 它就是 fuyi.modid.elytra.ElytraControl 的逐字复刻
    //   （travel HEAD 注入 / 悬停取消 travel / 水平无重力 / 后台发包放烟花 / 静默转头）。
    //   LeavesHack 那套（applyDirFly / 接受盒 / 悬浮冻结的位置锁 / 巡航助推）在这一路径下完全不跑。
    //
    //   引擎的"支撑动作"保持不变：穿鞘翅、竖直起飞相位机、换装循环、纠偏遥测（setbackCount 等）
    //   —— 开箱测试靠它们起飞和收尾，那些不是"甲飞的飞行律"。
    //
    //   默认 false。★2.2.8（用户要求"将这套机制整个同步到自动古城之中"）：
    //   「古城飞行」（AncientCityFly）也置 true 了 —— 现在两个模块都走鞘翅律，
    //   甲飞的飞行链（tick() 里的穿脱鞘翅循环 / applyDirFly / 接受盒 / 悬浮冻结位置锁）在本工程里
    //   **不再有任何调用方**，只作为历史实现留着（要复现/调参时一键切回）。
    // ==================================================================
    public boolean elytraControlLaw = false;
    /** 鞘翅控制律实例（逐字复刻自 fuyi.modid.elytra.ElytraControl）。 */
    public final ElytraControlLaw law = new ElytraControlLaw();

    public GrimElytraEngine() {
        INSTANCE = this;
        MeteorClient.EVENT_BUS.subscribe(this);
    }

    // ================= 生命周期 =================

    public void enable() {
        active = true;
        restoreNoGravity();   // ★②：上一次飞行留下的临时无重力先还原干净
        dirFly = false;
        fireworkTimer.setMs(99999L);
        turnFireworkTimer.setMs(99999L);
        climbFireworkTimer.setMs(99999L);
        packetDelayInt = 0;
        ticksSinceStart = 999;
        effectiveDelay = Math.max(2, PACKET_DELAY);
        smoothInit = false;
        inEquipWindow = false;
        pendingTurnFirework = false;
        pendingClimbFirework = false;
        lastCubeTargetYaw = Float.NaN;
        lastCubeTargetPitch = Float.NaN;
        lastHorizSpeed = 0.0;
        tickCounter = 0L;
        cruisePrimed = false;
        lastDirId = -1;
        lastDirHadLook = false;
        takeoffJumpDone = false;
        jumpKeyHoldLeft = 0;
        takeoffAirTicksLived = 0;
        takeoffStartY = 0.0;
        resetTakeoffPhase();
        lookSent = false;   // 新飞行重置按需发包追踪
        lastSentYaw = 0f;
        lastSentPitch = 0f;
        law.reset();        // ★2.1.15：鞘翅控制律的运行时状态一并复位
    }

    public void disable() {
        active = false;
        hoverFreeze = false;   // ★③：关模块/停机时先解除冻结
        hoverAnchor = null;    // ★位置锁锚点一并作废
        suppressVelocityCorrections = false; // ★2.6.35 12-A：停机绝不把"吞包"标记留在身上
        fullCorrectionLog = false;           // ★2.6.35 12-C：取证标记同理
        restoreNoGravity();   // ★②：关模块时绝不把 noGravity 留着（否则退出后一直飘）
        inEquipWindow = false;
        takeoffPhase = 0;
        jumpKeyHoldLeft = 0;
        if (mc.options != null) {
            mc.options.jumpKey.setPressed(false);
        }
        // ★2026-09-24：走鞘翅律（开箱测试）时，下面这整段甲飞收尾**不再执行** ——
        //   "脱鞘翅三步 clickSlot + 速度清零 + 补发 Full 包"正是被服务端纠正的那条链；
        //   滑翔由调用方自己 stopGliding，鞘翅留着（落地/开箱都另有人管）。
        if (mc.player != null && !elytraControlLaw) {
            // ★ 修强制滑翔（同源 leavesHack onDeactivate 缺陷）：关闭时先 stopGliding 清本地 flag7，
            //   再若胸甲槽仍是鞘翅则换走（优先胸甲→非鞘翅→空槽），否则服务端 canGlide 仍 true
            //   → 关闭后持续滑翔、无法行动（用户实测强制滑翔）。
            DV.of(McApi.class).stopGliding(mc.player);
            if (mc.player.getEquippedStack(net.minecraft.entity.EquipmentSlot.CHEST).isOf(Items.ELYTRA)) {
                var inv = mc.player.getInventory();
                int swap = -1;
                for (int i = 0; i <= 35; i++) {
                    if (inv.getStack(i).isIn(net.minecraft.registry.tag.ItemTags.CHEST_ARMOR)) { swap = i; break; }
                }
                if (swap < 0) {
                    for (int i = 0; i <= 8; i++) {
                        if (inv.getStack(i).getItem() != Items.ELYTRA) { swap = i; break; }
                    }
                }
                if (swap < 0) {
                    for (int i = 9; i <= 35; i++) {
                        if (!inv.getStack(i).isEmpty()) { swap = i; break; }
                    }
                }
                // ★ 根因修复（"甲飞把鞘翅放到合成栏"）：swap 是 PlayerInventory 索引，直接当屏幕槽
                //   传给 clickSlot 会全线错位——inv 0 -> 屏幕槽 0（合成结果槽，物品卡在手上）、
                //   inv 1-4 -> 屏幕槽 1-4（2x2 合成栏，鞘翅被塞进去后不再属于 PlayerInventory，
                //   下次 findItemInventorySlot 找不到鞘翅 -> 无法再起飞）、inv 5-8 -> 屏幕槽 5-8（盔甲槽）。
                //   统一走 ElytraFlight.swapToChestSlot 做正确映射：热键栏 SWAP / 主背包 PICKUP 三步。
                if (swap >= 0 && mc.player.currentScreenHandler.getCursorStack().isEmpty() && mc.getNetworkHandler() != null) {
                    // 手上（光标）还有物品时 PICKUP 序列必然错乱，等清空再换（与 tick() 同一闸门），
                    // 但仍继续下面的清速度/发 Full 包，保证关闭动作完整。
                    fuyi.modid.ElytraFlight.swapToChestSlot(mc, swap);
                }
            }
            double beforeY = mc.player.getVelocity().y;
            mc.player.setVelocity(Vec3d.ZERO);
            wroteYThisTick = true;
            if (yTrace) {
                yTraceSrc = "takeoff-equip-swap";
                System.out.println("[YTrace] src=GrimElytraEngine.takeoff-equip-swap setY=0.0 velYBefore="
                    + String.format("%.4f", beforeY));
            }
            if (mc.getNetworkHandler() != null) {
                mc.getNetworkHandler().sendPacket(new PlayerMoveC2SPacket.Full(new Vec3d(mc.player.getX(), mc.player.getY(), mc.player.getZ()),
                    mc.player.getYaw(), mc.player.getPitch(), mc.player.isOnGround(), mc.player.horizontalCollision));
            }
        }
        law.restore();   // ★2.1.15：鞘翅控制律的临时状态（无重力/静默转头）绝不留到模块关闭之后
    }

    // ================= 起飞相位机 =================

    private void resetTakeoffPhase() {
        if (!AUTO_TAKEOFF || mc.player == null) {
            takeoffPhase = 0;
            return;
        }
        if (mc.player.isGliding()) {
            takeoffPhase = 0;
            return;
        }
        if (!mc.player.isOnGround()) {
            takeoffJumpDone = true;
            jumpKeyHoldLeft = 0;
            takeoffPhase = 3;
            return;
        }
        takeoffPhase = 1;
        takeoffStartY = mc.player.getY();
        takeoffJumpDone = false;
    }

    private boolean inTakeoff() {
        return AUTO_TAKEOFF && takeoffPhase != 0;
    }

    private void doTakeoffSimJump() {
        if (mc.player == null || mc.options == null) return;
        if (!takeoffJumpDone) {
            takeoffStartY = mc.player.getY();
            mc.options.jumpKey.setPressed(true);
            jumpKeyHoldLeft = 4;
            takeoffJumpDone = true;
            takeoffAirTicksLived = 0;
            if (DEBUG) System.out.println("[GrimElytra] takeoff sim space y0=" + String.format("%.2f", takeoffStartY));
        }
        if (mc.player.isOnGround()) {
            mc.options.jumpKey.setPressed(true);
            return;
        }
        takeoffPhase = 2;
        takeoffAirTicksLived = 0;
    }

    private void tickTakeoff() {
        if (mc.player.isGliding() && takeoffPhase != 3) {
            releaseSimJumpKey();
            takeoffPhase = 0;
            return;
        }
        if (takeoffPhase == 1) {
            doTakeoffSimJump();
            return;
        }
        if (takeoffPhase == 2) {
            if (jumpKeyHoldLeft > 0) {
                mc.options.jumpKey.setPressed(true);
                jumpKeyHoldLeft--;
            } else {
                releaseSimJumpKey();
            }
            if (mc.player.isOnGround() && takeoffAirTicksLived > 2) {
                takeoffPhase = 1;
                takeoffJumpDone = false;
                takeoffAirTicksLived = 0;
                releaseSimJumpKey();
                return;
            }
            takeoffAirTicksLived++;
            double risen = mc.player.getY() - takeoffStartY;
            double need = TAKEOFF_JUMP_HEIGHT * TAKEOFF_HEIGHT_RATIO;
            boolean highEnough = risen >= need && takeoffAirTicksLived >= 1;
            if (highEnough || takeoffAirTicksLived >= 25) {
                releaseSimJumpKey();
                takeoffPhase = 3;
                if (DEBUG) System.out.println("[GrimElytra] takeoff 2/3 h=" + String.format("%.2f", risen));
            }
            return;
        }
        if (takeoffPhase == 3) {
            releaseSimJumpKey();
            if (mc.player.isOnGround()) {
                takeoffPhase = 1;
                takeoffJumpDone = false;
                return;
            }
            int elytra = resolveElytraSlot();   // 含"已穿在胸甲槽"哨兵，不再只查背包
            if (elytra == -1) {
                if (DEBUG) System.out.println("[GrimElytra] takeoff no elytra");
                takeoffPhase = 0;
                return;
            }
            if (!mc.player.currentScreenHandler.getCursorStack().isEmpty()) return;
            runArmorSwapCycle(elytra, TAKEOFF_FIREWORK, TAKEOFF_FIREWORK);
            takeoffPhase = 0;
            if (DEBUG) System.out.println("[GrimElytra] takeoff → 甲飞 START");
        }
    }

    private void releaseSimJumpKey() {
        jumpKeyHoldLeft = 0;
        if (mc.options != null) mc.options.jumpKey.setPressed(false);
    }

    // ================= 每 tick 核心（★2.2.8 起：本工程已无调用方） =================

    /**
     * ★2026-09-24：<b>开箱测试不再调用本方法</b>；★2.2.8 起「古城飞行」也不再调用 ——
     * 两个模块都改走「鞘翅律 + ElytraTakeoff」，本方法（甲飞动作链：
     * {@code resolveElytraSlot / runArmorSwapCycle（穿脱鞘翅三步 clickSlot + tryStartFallFlying 假离地 + START）
     * / sendLookIfChanged / 烟花助推}）现在是**历史实现**，全工程零调用。
     * 保留本类的 {@link #onTravel}（转交鞘翅律）与纠偏遥测（{@link #onPacketReceive}）。
     */
    public void tick() {
        if (!active || mc.player == null || mc.world == null) return;
        restoreNoGravity();   // ★②：tick 兜底还原（正常路径已由 travel 的 POST 还原）
        if (mc.currentScreen != null && mc.currentScreen instanceof HandledScreen<?>
            && !(mc.currentScreen instanceof InventoryScreen) && !(mc.currentScreen instanceof CreativeInventoryScreen)) return;
        tickCounter++;
        ticksSinceStart++;
        packetDelayInt++;
        inEquipWindow = false;
        if (inTakeoff()) {
            tickTakeoff();
            return;
        }
        float targetYaw = mc.player.getYaw();
        float targetPitch = 0.0f;
        // 奥卡姆 Follower 联动：dirFly 时假朝向直接锁定 dirYaw/dirPitch（仿原版 following 分支）
        boolean dirFollowing = dirFly;
        int dirId = dirFollowing ? -2 : encodeCube27();
        float[] cube = dirFollowing ? null : resolveCube26(mc.player.getYaw());
        boolean onCube = cube != null;
        boolean center = !dirFollowing && dirId == 0;
        if (dirFollowing) {
            targetYaw = dirYaw;
            targetPitch = dirPitch;
            lastCubeTargetYaw = Float.NaN;
            lastCubeTargetPitch = Float.NaN;
        } else if (onCube) {
            targetYaw = cube[0];
            targetPitch = cube[1];
        } else {
            targetYaw = mc.player.getYaw();
            targetPitch = 0.0f;
        }
        if (!dirFollowing) {
            if (lastDirId >= 0 && dirId != lastDirId) {
                boolean oldCenter = lastDirId == 0;
                boolean newCenter = dirId == 0;
                if (!oldCenter && !newCenter) {
                    float oldYaw = lastDirHadLook ? lastDirYaw : targetYaw;
                    float dy = Math.abs(MathHelper.wrapDegrees(targetYaw - oldYaw));
                    if (dy >= HARD_TURN_DEG) pendingTurnFirework = true;
                }
            }
            lastDirId = dirId;
            if (center) {
                lastDirHadLook = false;
            } else {
                lastDirYaw = targetYaw;
                lastDirPitch = targetPitch;
                lastDirHadLook = true;
            }
        }
        if (onCube) {
            lastCubeTargetYaw = targetYaw;
            lastCubeTargetPitch = targetPitch;
        } else if (!dirFollowing) {
            lastCubeTargetYaw = Float.NaN;
            lastCubeTargetPitch = Float.NaN;
        }
        if (dirFollowing || CUBE_SNAP_LOOK || center || onCube) {
            smoothYaw = targetYaw;
            smoothPitch = targetPitch;
            smoothInit = true;
        } else {
            stepControlLook(targetYaw, targetPitch, true);
        }
        yaw = smoothYaw;
        pitch = smoothPitch;
        Vec3d vel = mc.player.getVelocity();
        if (mc.options.jumpKey.isPressed() && CLIMB_BOOST_FW && vel.y < -0.08) {
            pendingClimbFirework = true;
        }
        // ★照搬 Follower/Rotation.snapAt 的「按需发包」：不再每 tick 发 Full 位置包（AI 魔改层）。
        //   本地玩家视角已由 ChestTest.aimFly 真实 setYaw/setPitch 同步到注入方向，故只需在
        //   视角变化(>0.1°)时补发一发 Full（含位置+ground+horizCollision）；视角不变时由原版
        //   移动包自然带玩家真实视角 —— 服务端看到的视角恒 = 注入方向，预测一致。
        sendLookIfChanged();
        updateAdaptiveDelay();
        int elytra = resolveElytraSlot();   // 含"已穿在胸甲槽"哨兵，不再只查背包
        boolean climbReady = pendingClimbFirework && CLIMB_BOOST_FW && climbFireworkTimer.passedMs(CLIMB_FIREWORK_CD);
        boolean turnReady = pendingTurnFirework && HARD_TURN_FORCE_SWAP && turnFireworkTimer.passedMs(TURN_FIREWORK_CD)
            && !fireworkSuppressed   // ★2.6.246：要刹车/悬停时不许再挂"转弯烟花"
            && (!mc.options.sneakKey.isPressed() || mc.options.jumpKey.isPressed());
        boolean airborne = !mc.player.isOnGround() || shouldSpoofOffGround();
        boolean forceAssistSwap = (climbReady || turnReady) && FIRE_WORK_MODE != FireWorkMode.None && elytra != -1 && airborne;
        // ★①(2.0.245) 滑翔闪断修复：鞘翅已经穿在身上、人正在滑翔 → 本 tick 什么都不做。
        //   旧实现每 effectiveDelay(≈3) tick 走一遍「借鞘翅 → START → 还胸甲」，还完那一 tick
        //   胸槽是胸甲 → 客户端 checkGliding() 失败 → stopGliding() → isFallFlying 变 false；
        //   而引擎的速度注入只在 isGliding() 的 tick 生效（见 onTravel 的 dirFly 分支）——
        //   于是那些 tick 一个字都不写、纯漏重力（实测 18:55 = 「水平飞行掉高 1.6~1.9 格」3 连发
        //   → 脱困 2 次 → 跳过目标）。已在滑翔就完全不需要碰装备，直接返回。
        //   注意：forceAssistSwap（爬升/急转烟花助推）仍然放行——那是需要重新取一次鞘翅态的动作。
        if (elytra == ELYTRA_WORN && mc.player.isGliding() && !forceAssistSwap) return;
        if (elytra == -1 || (!forceAssistSwap && packetDelayInt <= effectiveDelay)) return;
        if (!mc.player.currentScreenHandler.getCursorStack().isEmpty()) return;
        runArmorSwapCycle(elytra, forceAssistSwap, climbReady);
    }

    // ================= 事件（订阅 EVENT_BUS） =================

    @EventHandler
    public void onTravel(TravelEvent event) {
        // ★2.1.15：开箱测试的「鞘翅控制律」路径 —— 整条速度链交给 ElytraControlLaw，LeavesHack 那套不跑。
        //   （纠偏遥测的 ticksSinceSetback 仍按老路径的节奏推进，ChestTest 的"刚被拉回"判断不受影响。）
        // ★★2026-09-24 修「关闭功能后还在一直放烟花」：这条律路径原来只判 elytraControlLaw、
        //   **不判 active**，而 disable() 从来不把 elytraControlLaw 置回 false →
        //   开箱测试关掉之后律还在每 tick 跑：照样注入速度、照样按自己的节奏放烟花
        //   （实测 latest.log 10:54:27/10:54:35 关了模块，10:54:44~10:54:58 仍在
        //   `[开箱测试][鞘翅律] ★发烟花`），而且还和「鞘翅控制」抢注入。
        //   现在加 active 闸门：模块一关（disable() → active=false）这条律彻底闭嘴。
        if (elytraControlLaw && active) {
            if (event.phase == TravelEvent.Phase.PRE && ticksSinceSetback < Integer.MAX_VALUE) {
                ticksSinceSetback++;
            }
            law.onTravel(this, event);
            // ★2.6.42 拆「静止同步位置锁」：原 2.6.40 刀2 在这里对 settlePositionLock 挂
            //   `lockHoverPosition()`（travel 之后把坐标钉回锚点）。实跑证明它与飞行/服务端校正
            //   每 tick 对撞（100~217 格横跳，18 次大校正全部由此产生）——现整条拆除：
            //   静止同步期由律的 autoHover 分支零速 + 无重力单独在控（服务端实测接受的那套）。
            return;
        }
        if (elytraControlLaw) {
            // 律路径被关掉（模块关了）：本 tick 的 Y 不是律写的，归因别留上一 tick 的脏值。
            // ★2.2.9（用户："你确认甲飞一点都没有了对吧？"）：这里**直接 return**，
            //   不再落到下面的甲飞 POST 分支（位置锁 lockHoverPosition / 临时无重力还原 restoreNoGravity）。
            //   律的临时无重力由律自己在同一 tick 的 POST 还原（POST 也走上面的 `elytraControlLaw && active`
            //   分支交给 law.onTravel），disable() 还会再 law.restore() 兜一次 —— 所以不会漏还原。
            //   这样"甲飞一个语句都不执行"是**读代码就能验证**的：甲飞的每个写入点都在
            //   `active && !elytraControlLaw` 之后。
            wroteYThisTick = false;
            law.restoreNoGravity();
            return;
        }
        // ★2.0.245：事件现在带阶段（见 FlyMixinPlayerEntity：HEAD=PRE / RETURN=POST）。
        //   POST 只做还原：把本 tick 临时开过的"水平无重力"还回原值。
        //   速度注入仍然只在 PRE，语义与旧版一致（旧版两次都当 PRE，速度被写两遍）。
        if (event.phase == TravelEvent.Phase.POST) {
            // ★2.2.9：只有甲飞路径真的在跑（active && !elytraControlLaw）才需要这两个还原动作；
            //   模块全关时（active=false）它们本来就是空操作，直接跳过 → 甲飞零执行。
            if (active) {
                lockHoverPosition();   // ★2.0.251 悬停位置锁：travel 之后、发移动包之前把坐标钉回锚点
                restoreNoGravity();
            }
            return;
        }
        // ★纠偏遥测：每 tick 在这里推进"距上次被拉回多少 tick"（PLAN 期间 engine.tick() 不驱动，
        //   放在这里才真的每 tick 都走）
        if (ticksSinceSetback < Integer.MAX_VALUE) ticksSinceSetback++;
        if (!active || !CONTROL || mc.player == null) return;
        wroteYThisTick = false;   // 本 tick 进入有效逻辑先清，由各 setY 入口标 true
        // ★③(2.0.246/2.0.251) 悬浮冻结优先于一切（含下面的起飞相位机早退）：规划/预览/驻留期间人必须钉在原地。
        //   实现 = HEAD 清零速度 + 关重力，RETURN 位置锁（照抄参考端子的悬停）。
        if (hoverFreeze && HOVER_FREEZE) {
            applyHoverFreeze();
            return;
        }
        // 奥卡姆 Follower 联动：dirFly 时按 dirYaw/dirPitch 方向硬写速度持续飞（原版 Follower.onTravel 代码）
        if (dirFly) {
            // ★铁律修复（"无鞘翅/落地也缓慢上升"）：dirFly 只在真正滑翔时写速度。
            //   未滑翔（落地/手动脱鞘翅/起飞前）若仍每 tick 注入向上速度，玩家会持续上升且落不下来。
            //   原生甲飞只在滑翔态有意义，未滑翔由起飞相位机/落地逻辑处理，此处直接跳过速度写入。
            if (mc.player.isGliding()) {
                applyHorizontalNoGravity();   // ★②（必须在写速度之前：本 tick 的 travel 要靠它免重力）
                applyDirFly();
            }
            return;
        }
        if (mc.currentScreen instanceof ChatScreen) {
            applyHover(true);
            return;
        }
        if (inTakeoff()) {
            return;   // 原版 handleTakeoffTravel 为空实现
        }
        int dirId = encodeCube27();
        if (dirId == 0) {
            if (autoHover) applyHover(false);
            cruisePrimed = false;
            return;
        }
        if (wantToMove()) {
            // ★非滑翔态不接管移动/跳跃（修"按跳跃键跳异常高"）：与 2.0.199 的 dirFly 分支同哲学——
            //   引擎只在真正滑翔时写速度；玩家地面走路/跳跃恢复原版，不再被注入 1.7 格/tick 向上速度。
            //   根因：引擎 active 且玩家非滑翔时按跳跃键，wantToMove() 含 jump → alignVelocityToControlLook
            //   把跳跃改造成每 tick 朝上注入硬飞速度 → 跳得异常高。
            if (mc.player.isGliding()) alignVelocityToControlLook();
            return;
        }
        if (AIR_COAST && !inEquipWindow && !mc.player.isOnGround()) {
            if (autoHover) applyHoverCoastFriction();
        }
        cruisePrimed = false;
        if (autoHover) applyHover(false);
    }

    @EventHandler
    public void onElytraUpdate(ElytraUpdateEvent event) {
        if (!active) return;
        // ★2026-09-24：开箱测试走鞘翅律时，甲飞的"站飞姿态伪装"（STAND 取消滑翔姿态）一并停用
        if (elytraControlLaw) return;
        if (STAND) event.cancel();
    }

    @EventHandler(priority = 100)
    public void onPacketSend(PacketEvent.Send event) {
        // ★2026-09-24：开箱测试走鞘翅律时，不再把发出的移动包 onGround 改写成 false
        //   （那就是"发假包"；鞘翅律不需要它，日志里被服务端纠正的正是这类伪装）
        if (elytraControlLaw) return;
        if (!shouldSpoofOffGround()) return;
        Packet<?> pkt = event.packet;
        if (!(pkt instanceof PlayerMoveC2SPacket packet)) return;
        if (packet.isOnGround()) {
            ((IPlayerMoveC2SPacket) packet).setOnGround(false);
        }
    }

    /**
     * ★2.1.15 鞘翅控制律：移动包发完之后还原"静默转头"
     * （模块 ElytraControl 的 {@code SendMovementPacketsEvent.Post} 原样搬过来）。
     */
    @EventHandler
    public void onSendMovementPacketsPost(SendMovementPacketsEvent.Post event) {
        if (elytraControlLaw) {
            law.onMovementPacketsPost();
        }
    }

    // ================= 速度控制 =================

    /**
     * ★② 水平无重力（2.0.245；照搬 OpenKalama {@code ElytraFlight.horizontalNoGravity}：
     * {@code |velocity.y| <= 0.01 && !isOnGround() → setNoGravity(true)}，tick 末由 postModify 还原）。
     *
     * <p><b>为什么非做不可</b>：甲飞滑翔态每 tick 都吃一份重力（原版 {@code -0.08 × 0.98 ≈ -0.0784}
     * 格/tick）。我们的注入虽然是"整向量覆盖"，但覆盖发生在 {@code PlayerEntity.travel} 的 HEAD ——
     * 之后原版仍在<b>同一次 travel</b> 里把这份重力扣掉，于是"标称平飞"实际每 tick 下沉 0.078 格
     * （≈1.5 格/秒），全靠 {@code AltitudeGuard} 的 +0.15/+0.35 往回补；补不及就是实测的
     * 「水平飞行掉高 1.6~1.9 格 → 脱困 2 次 → 跳过目标」（2026-09-16 18:55 三次连发）。
     *
     * <p><b>只在"接近水平"时开</b>（{@code |注入 vy| <= }{@link #NO_GRAVITY_MAX_AIM_Y}）：这一段正是
     * 原版滑翔自身升力≈重力的区间，服务端预测与客户端位移差异最小；真正的爬升/下降/脱困抬升
     * （{@code |vy|≈1.7}）保持原版重力参与，不动。
     *
     * <p>还原点：本 tick travel 的 RETURN（POST 分支）→ 下一个 tick 开头 {@link #tick()} 兜底
     * → {@link #disable()} / {@link #enable()} 再兜底，任何一条路径漏了都只影响 1 tick。
     */
    private void applyHorizontalNoGravity() {
        if (!HORIZONTAL_NO_GRAVITY || mc.player == null || mc.player.isOnGround()) return;
        // 本 tick 注入速度的竖直分量（与 applyDirFly 同一公式：整向量已归一，y = -sin(pitch) × speed）
        double speed = Math.max(Math.abs(dirSpeed), MIN_DIR_SPEED);
        double aimY = -Math.sin(Math.toRadians(dirPitch)) * speed;
        if (Math.abs(aimY) > NO_GRAVITY_MAX_AIM_Y) return;
        if (!noGravitySet) {
            noGravityPrev = mc.player.hasNoGravity();
            noGravitySet = true;
        }
        mc.player.setNoGravity(true);
    }

    /** 还原 {@link #applyHorizontalNoGravity()} 临时改的 noGravity（幂等）。 */
    private void restoreNoGravity() {
        if (!noGravitySet) return;
        noGravitySet = false;
        if (mc.player != null) mc.player.setNoGravity(noGravityPrev);
    }

    /**
     * ★③ 悬浮冻结（2.0.246）：规划/预览/驻留期间"真正站住"——三个分量全写 0 + 本 tick 无重力。
     *
     * <p>旧写法只写 {@code x=z=0, y=+0.02} 去抵消重力：一旦滑翔闪断或被物理重算，人就一路下沉
     * （实测 2026-09-16 18:55 `规划期间已漂离起点 -40→-55`）。现在把 y 也写 0 并把重力临时关掉，
     * 悬停不再依赖"每 tick 补 0.02 抵掉 0.078"这种不稳的平衡。
     */
    private void applyHoverFreeze() {
        if (mc.player == null || mc.player.isOnGround()) {
            hoverAnchor = null;   // 落地/无效：不要留锚点
            return;
        }
        if (hoverAnchor == null) {
            hoverAnchor = DV.of(McApi.class).getEntityPos(mc.player);   // ★进入悬停那一刻的位置 = 锚点
            yTraceSrc = "applyHoverFreeze";
            if (yTrace) {
                System.out.println(String.format("[悬浮] 锁定锚点 (%.2f,%.2f,%.2f)",
                    hoverAnchor.x, hoverAnchor.y, hoverAnchor.z));
            }
        }
        if (!noGravitySet) {
            noGravityPrev = mc.player.hasNoGravity();
            noGravitySet = true;
        }
        mc.player.setNoGravity(true);
        yTraceSrc = "applyHoverFreeze";   // 2.0.247：以前没设 → 冻结期间的 YTrace 被误标成 applyDirFly
        setX(0.0);
        setY(0.0);
        setZ(0.0);
    }

    /**
     * ★2.0.251 悬停位置锁（照抄参考端子的悬停）：在 travel 返回之后、{@code sendMovementPackets()}
     * 之前把玩家坐标钉回锚点 —— 客户端与"即将发出的移动包"都不动，服务端看不到位移，
     * 于是它不会用自己那份滑翔模拟把人推走。
     *
     * <p>证据（2026-09-21 22:49 参考端子日志）：它悬停时 {@code x=-14364.8 y=-0.7 z=10455.5}
     * 连续 300+ tick 纹丝不动，而同一时刻速度显示 {@code vel=1.70,0.00,0.07} —— 位置被钉死，
     * 速度是什么根本不影响。我们之前只写速度，所以服务端每 tick 把我们推 0.57 格。
     */
    private void lockHoverPosition() {
        // ★2.6.42 拆「静止同步位置锁」：上锁条件退回 hoverFreeze 原语义（静止同步期不再钉锚点）。
        if (!(hoverFreeze && HOVER_FREEZE) || !active || mc.player == null) {
            hoverAnchor = null;
            return;
        }
        if (mc.player.isOnGround()) return;
        // ★2.6.40 刀2：**锁内补锚点获取** —— 锚点原来只在 applyHoverFreeze() 里生成，而那个函数
        //   在「甲飞 + hoverFreeze」分支内；律模式的 onTravel 一进来就 return（见上方注释），
        //   → 律模式下 hoverAnchor 永远是 null → 原来紧跟着的 `if (hoverAnchor == null) return`
        //   等于把整条锁短路掉。现在**锁生效时自取一次锚点**（= 进锁那一刻的位置）。
        if (hoverAnchor == null) {
            hoverAnchor = DV.of(McApi.class).getEntityPos(mc.player);
            yTraceSrc = "lockHoverPosition";
            if (yTrace) {
                System.out.println(String.format("[位置锁] 取锚点 (%.2f,%.2f,%.2f)",
                    hoverAnchor.x, hoverAnchor.y, hoverAnchor.z));
            }
        }
        mc.player.setPosition(hoverAnchor.x, hoverAnchor.y, hoverAnchor.z);
        mc.player.setVelocity(Vec3d.ZERO);
        wroteYThisTick = true;
    }

    /**
     * ★④ 接受盒解算（2.0.246）：把"想注入的速度"换成"服务端愿意接受、且方向一致"的那一份。
     *
     * <p>背景见 {@link fuyi.modid.testfly.navigation.ElytraBox}：原版滑翔分支会拿「上一 tick 速度 + 视角」
     * 重算速度，我们写的整向量只是它的输入之一，写盒外值就会被打回/被模拟主导（实测"写 +1.7 上爬、
     * 实际一路跌到 -1.42"）。这里先用原版公式算出 sim，再用两个方向向量（请求朝向 + 玩家实际视角）
     * 摊出每轴 [lo,hi]，最后按 {@link #ELYTRA_BOX_CORNER} 选择"夹进盒"或"推到盒边"。
     *
     * @return true = 已按盒解算写完速度；false = 盒不可用/过窄，调用方走原来的直接注入
     */
    private boolean applyDirFlyViaBox(double aimX, double aimY, double aimZ, double speed) {
        if (!ELYTRA_BOX || mc.player == null) return false;
        Vec3d last = mc.player.getVelocity();
        // 服务端看到的是"玩家真实视角"，不是我们的假朝向 —— 两个都要进盒
        double[] look = ElytraBox.unit(mc.player.getYaw(), mc.player.getPitch());
        double[] aim = ElytraBox.unit(dirYaw, dirPitch);
        double gravity = 0.08;
        if (mc.player.hasStatusEffect(net.minecraft.entity.effect.StatusEffects.SLOW_FALLING)
            && last.y <= 0.0) {
            gravity = 0.01;
        }
        double[] sim = ElytraBox.simulateGlide(last.x, last.y, last.z, look[0], look[1], look[2], gravity);
        ElytraBox.Box box = ElytraBox.box(last.x, last.y, last.z,
            aim[0], aim[1], aim[2], look[0], look[1], look[2], sim, ElytraBox.AMOUNT);
        if (box.empty()) return false;
        double[] v = ELYTRA_BOX_CORNER
            ? ElytraBox.corner(box, sim, aim[0], aim[1], aim[2], ElytraBox.Y_CAP)
            : ElytraBox.clampInto(box, aimX, aimY, aimZ, ElytraBox.Y_CAP);
        // 盒太窄（夹完几乎飞不动）→ 兜底回原逻辑，绝不把自己钉死
        if (Math.sqrt(v[0] * v[0] + v[1] * v[1] + v[2] * v[2]) < speed * ELYTRA_BOX_MIN_RATIO) return false;
        setX(v[0]);
        setY(v[1]);
        setZ(v[2]);
        if (yTrace) {
            System.out.println(String.format(
                "[YTrace] box sim=(%.3f,%.3f,%.3f) %s want=(%.3f,%.3f,%.3f) → write=(%.3f,%.3f,%.3f)",
                sim[0], sim[1], sim[2], box, aimX, aimY, aimZ, v[0], v[1], v[2]));
        }
        return true;
    }

    /** 逐字照搬奥卡姆 Follower.onTravel（第 102-113 行）：自动沿路径飞（开箱测试即此场景）。
     *   先按方向算 x/y/z 单位向量，再把【整条 3D 向量】归一到 speed —— 保证任意俯仰/方向下
     *   合速度恒等于 speed（即用户所述"和速度都是121"），合成方向严格线性；重力存在时该向量落在
     *   Grim 允许的椭球内，不会被拉回/掉高。与手动版 FireworkElytraFly（仅水平归一化）不同：
     *   手动版在 45° 时合速度飙到 1.22×，易触 Grim 边界。自动追目标用 Follower 整向量归一化。 */
    private void applyDirFly() {
        // ★照搬 Follower：speed = dirSpeed（纯注入速度）。不再被 CRUISE_BOOST 的 hardFlySpeedPerTick()
        //   恒顶到 1.7（那会让 ChestTest 的距离减速 dirSpeed=max(0.35,min(1.4,dist*0.5)) 完全失效、靠近不减速）。
        //   仅保留 MIN_DIR_SPEED 防失速钳制：鞘翅滑翔水平速度过低会失速下坠，与 vy 注入语义冲突。
        double speed = Math.max(dirSpeed, MIN_DIR_SPEED);
        double radYaw = Math.toRadians(dirYaw);
        double radPitch = Math.toRadians(dirPitch);
        double x = -Math.sin(radYaw) * Math.cos(radPitch);
        double y = -Math.sin(radPitch);
        double z =  Math.cos(radYaw) * Math.cos(radPitch);
        double len = Math.sqrt(x * x + y * y + z * z);
        if (len > 0.001) {
            x = x / len * speed;
            y = y / len * speed;
            z = z / len * speed;
        }
        yTraceSrc = "applyDirFly";
        // ★④(2.0.246)：优先走"接受盒"注入（方向照命令、幅度落在服务端接受的盒内）
        if (applyDirFlyViaBox(x, y, z, speed)) return;
        yTraceSrc = "applyDirFly(raw)";
        setX(x);
        setY(y);
        setZ(z);
    }

    /** ★照搬 LeavesHack FireworkElytraFly.onTravel 手动路径（245-268 行）：
     *  速度 = 视角方向（yaw/pitch 由引擎每 tick 从按键 cube / 玩家视角算出），水平分量归一 × speed、
     *  y = -sin(pitch) × speed（LeavesHack 手动只水平归一 → 45° 时合速度≈1.22×speed，属原版行为，照搬保留）；
     *  无任何按键 → x/z 清零、vy = fallSpeed（自然缓落）。
     *  删除 AI 自创的 combo/prime/ACCEL/cruise/velocity-align/sneak-brake 注入链——
     *  LeavesHack 只有「手动水平归一」与「Follower 整向量归一」两种速度语义，本方法即前者。 */
    private void alignVelocityToControlLook() {
        if (!wantToMove()) {
            setX(0.0);
            setZ(0.0);
            yTraceSrc = "ctrl-idle";
            setY(FALL_SPEED);   // LeavesHack: 无键 → vy = fallSpeed(0.02)
            return;
        }
        double speed = MANUAL_SPEED;
        double radYaw = Math.toRadians(yaw);
        double radPitch = Math.toRadians(pitch);
        double x = -Math.sin(radYaw) * Math.cos(radPitch) * speed;
        double y = -Math.sin(radPitch) * speed;
        double z = Math.cos(radYaw) * Math.cos(radPitch) * speed;
        double horLen = Math.sqrt(x * x + z * z);
        if (horLen > 0.001) {
            x = x / horLen * speed;   // LeavesHack 手动：仅水平归一
            z = z / horLen * speed;
        }
        yTraceSrc = "ctrl-look";
        setX(x);
        setY(y);
        setZ(z);
    }

    private void setVel(Vec3d target) {
        setX(target.x);
        setY(target.y);
        setZ(target.z);
    }

    public double hardFlySpeedPerTick() {
        if (CRUISE_BOOST) {
            return Math.max(0.2, CRUISE_SPEED_BPS / 20.0);
        }
        Vec3d v = mc.player != null ? mc.player.getVelocity() : Vec3d.ZERO;
        return Math.max(0.2, v.length());
    }

    private static double angleDegrees(Vec3d a, Vec3d b) {
        double al = a.length();
        double bl = b.length();
        if (al < 1.0E-6 || bl < 1.0E-6) return 0.0;
        double dot = MathHelper.clamp(a.dotProduct(b) / (al * bl), -1.0, 1.0);
        return Math.toDegrees(Math.acos(dot));
    }

    private void applyHoverCoastFriction() {
        Vec3d v = mc.player.getVelocity();
        double feel = COAST_FEEL;
        double nx = v.x * 0.91;
        double nz = v.z * 0.91;
        if (feel > 0.0) {
            nx = MathHelper.lerp(feel * 0.25, nx, v.x);
            nz = MathHelper.lerp(feel * 0.25, nz, v.z);
        }
        setX(nx);
        setZ(nz);
    }

    /**
     * 空闲悬浮 = <b>只钉水平</b>（{@link #HOVER_HOLD_Y}=false 时不再写 y，竖直交给原版物理）。
     * 依据见 {@link #HOVER_HOLD_Y}：实测服务端接受"水平停住"、只反对"把 y 撑住"。
     */
    private void applyHover(boolean chat) {
        double drift = HOVER_DRIFT;
        if (!chat && drift > 0.0) {
            double phase = tickCounter * 0.37;
            setX(Math.sin(phase) * drift);
            setZ(Math.cos(phase * 0.91) * drift);
        } else if (chat || drift <= 0.0) {
            setX(0.0);
            setZ(0.0);
        }
        if (!HOVER_HOLD_Y) {
            // ★半悬停：不碰 y —— 客户端跟着原版一起下沉，服务端就不会再拉我们
            yTraceSrc = "applyHover(水平)";
            return;
        }
        double y = FALL_SPEED;
        if (!chat && HOVER_DRIFT > 0.0) {
            y += Math.sin(tickCounter * 0.23) * Math.min(0.008, FALL_SPEED * 0.4 + 0.004);
        }
        yTraceSrc = chat ? "applyHover(chat)" : "applyHover";
        setY(y);
    }

    private void stepControlLook(float targetYaw, float targetPitch, boolean snapDiscrete) {
        if (!smoothInit || snapDiscrete || CUBE_SNAP_LOOK) {
            smoothYaw = targetYaw;
            smoothPitch = targetPitch;
            smoothInit = true;
            return;
        }
        float aimYaw = targetYaw;
        float aimPitch = targetPitch;
        if (LOOK_SMOOTH > 1.0E-4) {
            float t = 1.0f - (float) LOOK_SMOOTH;
            if (t < 0.05f) t = 0.05f;
            aimYaw = lerpYaw(smoothYaw, targetYaw, t);
            aimPitch = MathHelper.lerp(t, smoothPitch, targetPitch);
        }
        float yawErr = MathHelper.wrapDegrees(aimYaw - smoothYaw);
        float maxY = (float) MAX_YAW_STEP;
        smoothYaw += MathHelper.clamp(yawErr, -maxY, maxY);
        float pitchErr = aimPitch - smoothPitch;
        boolean climbing = mc.options != null && mc.options.jumpKey.isPressed() && pitchErr < 0.0f;
        float maxP = climbing ? (float) CLIMB_PITCH_STEP : (float) MAX_PITCH_STEP;
        smoothPitch += MathHelper.clamp(pitchErr, -maxP, maxP);
        smoothPitch = MathHelper.clamp(smoothPitch, -90.0f, 90.0f);
    }

    private static float lerpYaw(float from, float to, float t) {
        float diff = MathHelper.wrapDegrees(to - from);
        return from + diff * t;
    }

    /** ★照搬 LeavesHack Rotation.snapAt（非 grimRotation 分支）：视角变化才发【纯视角包 LookAndOnGround】，
     *  不带位置——位置包完全交给原版移动引擎（每 tick 位置变化自动发 PositionAndOnGround）。
     *  ⚠切勿在此发 Full（位置+视角）：那会与原版位置包叠加成「每 tick 双位置包」→ 服务端移动校验失败
     *  （Paper 日志 "moved wrongly!"）→ 玩家被反复拉回、不走预定轨迹、滑翔被打断（实测铁证 2026-09-08）。 */
    private void sendLookIfChanged() {
        if (mc.player == null || mc.getNetworkHandler() == null) return;
        float py = mc.player.getYaw();
        float pp = mc.player.getPitch();
        boolean changed = !lookSent
            || Math.abs(MathHelper.wrapDegrees(py - lastSentYaw)) > 0.1f
            || Math.abs(pp - lastSentPitch) > 0.1f;
        if (!changed) return;
        mc.getNetworkHandler().sendPacket(new PlayerMoveC2SPacket.LookAndOnGround(
            py, pp, packetOnGround(), mc.player.horizontalCollision));
        lastSentYaw = py;
        lastSentPitch = pp;
        lookSent = true;
    }

    private void updateAdaptiveDelay() {
        int base = Math.max(2, PACKET_DELAY);
        if (!ADAPTIVE_DELAY || mc.player == null) {
            effectiveDelay = base;
            return;
        }
        Vec3d v = mc.player.getVelocity();
        double horiz = Math.sqrt(v.x * v.x + v.z * v.z);
        double delta = horiz - lastHorizSpeed;
        lastHorizSpeed = horiz;
        int bonus = 0;
        if (delta < -0.35) bonus = 2;
        else if (delta < -0.18) bonus = 1;
        effectiveDelay = Math.min(base + 4, base + bonus);
    }

    // ================= 换鞘翅循环 / START =================

    /** resolveElytraSlot 哨兵：鞘翅已经穿在胸甲槽（无需换装，直接 START）。 */
    private static final int ELYTRA_WORN = -2;

    /**
     * 解析鞘翅槽位（PlayerScreenHandler 屏幕槽）：
     *  - 已穿在胸甲槽 -> 返回 {@link #ELYTRA_WORN}（不再去背包找，避免把"身上的鞘翅"当成背包源槽反复穿脱）；
     *  - 背包/副手里有 -> 返回可换装的屏幕槽；
     *  - 都没有 -> -1。
     */
    private int resolveElytraSlot() {
        if (mc.player == null) return -1;
        if (mc.player.getEquippedStack(net.minecraft.entity.EquipmentSlot.CHEST).isOf(Items.ELYTRA)) {
            return ELYTRA_WORN;
        }
        return FlyInventory.findItemInventorySlot(Items.ELYTRA);
    }

    /** 是否无需换装（已穿鞘翅 / 背包里根本没有鞘翅）。 */
    private static boolean needsNoSwap(int elytra) {
        return elytra == ELYTRA_WORN || elytra < 0;
    }

    private void runArmorSwapCycle(int elytra, boolean forceFirework, boolean climbAssist) {
        // ★①(2.0.245) 飞行中"只穿不脱"：
        //   keepElytraOn（RISE 稳定起飞）之外，把 dirFly / 正在滑翔 也算进来 —— 只要人还在飞，
        //   胸槽就绝不能被换回胸甲。理由同 tick() 里那条：胸槽一变回胸甲，客户端 checkGliding()
        //   立刻 stopGliding()，isFallFlying 变 false，引擎那些 tick 完全不写速度 = 纯漏重力 = 掉高。
        //   胸甲由 disable()（每段飞行结束 / DROP / 关闭模块）统一换回，不会丢。
        boolean keepWorn = keepElytraOn || dirFly || mc.player.isGliding();
        // RISE 稳定起飞模式：确保穿鞘翅（未穿才换），只 START 不脱、不放烟花——滑翔稳定一次爬升
        if (keepElytraOn) {
            if (!needsNoSwap(elytra)) {
                int sync = mc.player.currentScreenHandler.syncId;
                mc.interactionManager.clickSlot(sync, elytra, 0, SlotActionType.PICKUP, (PlayerEntity) mc.player);
                mc.interactionManager.clickSlot(sync, 6, 0, SlotActionType.PICKUP, (PlayerEntity) mc.player);
                mc.interactionManager.clickSlot(sync, elytra, 0, SlotActionType.PICKUP, (PlayerEntity) mc.player);
            }
            tryStartFallFlying();
            packetDelayInt = 0;
            return;
        }
        int sync = mc.player.currentScreenHandler.syncId;
        inEquipWindow = true;
        // 已穿鞘翅（ELYTRA_WORN）时不再做"穿上"三步：否则会拿热键栏/背包物品去顶胸甲槽，
        // 造成物品乱窜（旧实现下 findItemInventorySlot 返回盔甲槽 38 -> 屏幕槽 38 = 热键栏第 3 格）。
        if (!needsNoSwap(elytra)) {
            mc.interactionManager.clickSlot(sync, elytra, 0, SlotActionType.PICKUP, (PlayerEntity) mc.player);
            mc.interactionManager.clickSlot(sync, 6, 0, SlotActionType.PICKUP, (PlayerEntity) mc.player);
            mc.interactionManager.clickSlot(sync, elytra, 0, SlotActionType.PICKUP, (PlayerEntity) mc.player);
        }
        tryStartFallFlying();
        boolean hasFirework = CHECK_FIREWORK && FireworkUse.hasOwnedFireworkEntity();
        // ★2.6.246（刹不住的根 · 堵住强制烟花）：**强制烟花也必须受 fireworkSuppressed 管。**
        //   实跑 2026-11-04 16:47:45 铁证：`拐点前压速：指令速度压到 0.25` 的下一行就是
        //   `[鞘翅律] ★发烟花`，紧接着进近探针 `水平速度=1.569`、`拐点已到 … 速度 (-1.33,0,0)`
        //   —— 压速被同一拍的一枚"转弯强制烟花"（forceFirework，冷却 0）完全抵消。
        //   2.6.244 我只关了 shouldAutoFirework/shouldDelayFirework，forceFirework 从旁边绕过去了。
        boolean wantFw = (forceFirework && !fireworkSuppressed)
            || shouldAutoFirework(hasFirework) || shouldDelayFirework(hasFirework);
        if (wantFw) {
            boolean used = FireworkUse.tryUseFirework(fireworkTimer,
                forceFirework ? 0L : getFireworkCooldownMs(),
                forceFirework ? false : CHECK_FIREWORK, INVENTORY_SWAP, false);
            if (climbAssist || (forceFirework && pendingClimbFirework)) {
                climbFireworkTimer.reset();
                pendingClimbFirework = false;
            }
            if (forceFirework && pendingTurnFirework) {
                turnFireworkTimer.reset();
                pendingTurnFirework = false;
            }
            if (used) {
                pendingTurnFirework = false;
                pendingClimbFirework = false;
            }
            if (DEBUG && forceFirework) {
                System.out.println("[GrimElytra] " + (climbAssist ? "climb" : "turn") + " fw " + (used ? "OK" : "miss"));
            }
        }
        // 脱鞘翅（换回源槽）：仅当本次是"刚从背包穿上"、且**人没有在飞**时才做；
        // 原本就穿着（ELYTRA_WORN）/ 正在飞行则保持穿着 —— 否则会把鞘翅甩回源槽，
        // 下一次穿上动作再拉锯一遍，滑翔就在这条拉锯里反复闪断（★① 的根因）。
        if (!keepWorn && !needsNoSwap(elytra)) {
            mc.interactionManager.clickSlot(sync, elytra, 0, SlotActionType.PICKUP, (PlayerEntity) mc.player);
            mc.interactionManager.clickSlot(sync, 6, 0, SlotActionType.PICKUP, (PlayerEntity) mc.player);
            mc.interactionManager.clickSlot(sync, elytra, 0, SlotActionType.PICKUP, (PlayerEntity) mc.player);
        }
        packetDelayInt = 0;
    }

    private void tryStartFallFlying() {
        if (mc.player == null) return;
        if (mc.player.isOnGround()) {
            mc.player.setOnGround(false);
            mc.player.setPosition(mc.player.getX(), mc.player.getY() + 0.2, mc.player.getZ());
            if (mc.player.isOnGround()) return;
        }
        boolean alreadyGliding = mc.player.isGliding();
        boolean gapOk = !SMART_START || ticksSinceStart >= 2;
        if (SMART_START && alreadyGliding) {
            if (DEBUG) System.out.println("[GrimElytra] skip START (already gliding)");
            return;
        }
        if (!gapOk) {
            if (DEBUG) System.out.println("[GrimElytra] skip START (gap<2)");
            return;
        }
        FlyRotation.sendPacket(new ClientCommandC2SPacket(mc.player, ClientCommandC2SPacket.Mode.START_FALL_FLYING));
        mc.player.startGliding();
        ticksSinceStart = 0;
    }

    private long getFireworkCooldownMs() {
        long base = FIRE_WORK_MODE == FireWorkMode.Delay
            ? (long) FIREWORK_DELAY : (long) AUTO_FIREWORK_DELAY;
        if (CRUISE_BOOST && wantToMove() && belowCruiseSpeed()) {
            return Math.min(base, (long) CRUISE_FIREWORK_CD);
        }
        return base;
    }

    private boolean belowCruiseSpeed() {
        return getSpeedBps() < CRUISE_SPEED_BPS - 2.0;
    }

    private double getSpeedBps() {
        if (mc.player == null) return 0.0;
        return mc.player.getVelocity().length() * 20.0;
    }

    /**
     * ★2.6.244（烟花门控）：由调用方按阶段关掉自动烟花。
     *
     * <p>为什么需要：2.6.48 把"靠近箱子就停发烟花"整条删掉后，**收速/悬停/竖直下降时烟花仍在满速推**。
     * 实跑 2026-11-04 15:50:13 铁证：`拐点前压速：指令速度压到 0.25`，同一 tick 进近探针
     * `水平速度=0.850`、探针里 `已发烟花=10` —— 指令再小也被烟花推回去，这就是"刹车刹不住"的直接来源。
     * 烟花是**推进手段**，不该在"我要停"的时候还在推（参见 ElytraControl 的设计：
     * 它的烟花是给自己加速用的，不是拿来顶住指令的）。
     */
    public boolean fireworkSuppressed = false;

    private boolean shouldAutoFirework(boolean hasFirework) {
        if (fireworkSuppressed) return false;
        if (FIRE_WORK_MODE != FireWorkMode.Auto) return false;
        if (!fireworkTimer.passedMs(getFireworkCooldownMs())) return false;
        return !CHECK_FIREWORK || !hasFirework;
    }

    private boolean shouldDelayFirework(boolean hasFirework) {
        if (fireworkSuppressed) return false;
        return FIRE_WORK_MODE == FireWorkMode.Delay && wantToMove()
            && fireworkTimer.passedMs(getFireworkCooldownMs()) && (!CHECK_FIREWORK || !hasFirework);
    }

    // ================= 工具 =================

    private void setY(double f) {
        double before = mc.player.getVelocity().y;
        ((IVec3d) mc.player.getVelocity()).setY(f);
        wroteYThisTick = true;
        if (yTrace) {
            System.out.println("[YTrace] src=GrimElytraEngine." + yTraceSrc
                + " setY=" + String.format("%.4f", f)
                + " velYBefore=" + String.format("%.4f", before));
        }
    }
    private void setX(double f) { ((IVec3d) mc.player.getVelocity()).setX(f); }
    private void setZ(double f) { ((IVec3d) mc.player.getVelocity()).setZ(f); }

    private boolean wantToMove() {
        return mc.options.forwardKey.isPressed() || mc.options.backKey.isPressed()
            || mc.options.leftKey.isPressed() || mc.options.rightKey.isPressed()
            || mc.options.jumpKey.isPressed() || mc.options.sneakKey.isPressed();
    }

    public boolean isMoving() {
        if (mc.player == null) return false;
        // 1.21.8 input 结构差异，用按键判定（与原版语义一致）
        return mc.options.forwardKey.isPressed() || mc.options.backKey.isPressed()
            || mc.options.leftKey.isPressed() || mc.options.rightKey.isPressed();
    }

    private int encodeCube27() {
        if (mc.currentScreen instanceof ChatScreen) return 0;
        boolean forward = mc.options.forwardKey.isPressed();
        boolean back = mc.options.backKey.isPressed();
        boolean left = mc.options.leftKey.isPressed();
        boolean right = mc.options.rightKey.isPressed();
        boolean jump = mc.options.jumpKey.isPressed();
        boolean sneak = mc.options.sneakKey.isPressed();
        if (jump && sneak) return 0;
        boolean f = forward && !back;
        boolean b = back && !forward;
        boolean l = left && !right;
        boolean r = right && !left;
        boolean u = jump;
        boolean d = sneak;
        if (!(f || b || l || r || u || d)) return 0;
        int bits = 0;
        if (f) bits |= 1;
        if (b) bits |= 2;
        if (l) bits |= 4;
        if (r) bits |= 8;
        if (u) bits |= 0x10;
        if (d) bits |= 0x20;
        return bits;
    }

    private boolean shouldSpoofOffGround() {
        if (!(active && SPOOF_OFF_GROUND && CONTROL && mc.player != null)) return false;
        return !inTakeoff() || takeoffPhase >= 3;
    }

    private boolean packetOnGround() {
        return !shouldSpoofOffGround() && mc.player.isOnGround();
    }

    private float[] resolveCube26(float baseYaw) {
        if (mc.currentScreen instanceof ChatScreen) return null;
        boolean forward = mc.options.forwardKey.isPressed();
        boolean back = mc.options.backKey.isPressed();
        boolean left = mc.options.leftKey.isPressed();
        boolean right = mc.options.rightKey.isPressed();
        boolean jump = mc.options.jumpKey.isPressed();
        boolean sneak = mc.options.sneakKey.isPressed();
        if (jump && sneak) return null;
        boolean f = forward && !back;
        boolean b = back && !forward;
        boolean l = left && !right;
        boolean r = right && !left;
        boolean u = jump;
        boolean d = sneak;
        boolean horiz = f || b || l || r;
        if (!(horiz || u || d)) return null;
        float yaw = baseYaw;
        if (f) {
            if (l) yaw -= 45.0f;
            else if (r) yaw += 45.0f;
        } else if (b) {
            yaw += 180.0f;
            if (l) yaw += 45.0f;
            else if (r) yaw -= 45.0f;
        } else if (l) {
            yaw -= 90.0f;
        } else if (r) {
            yaw += 90.0f;
        }
        float corner = (float) Math.toDegrees(Math.asin(1.0 / Math.sqrt(3.0)));
        float pitch;
        boolean diagonalHoriz = (f || b) && (l || r);
        if (u && horiz) {
            pitch = diagonalHoriz ? -corner : -45.0f;
        } else if (d && horiz) {
            pitch = diagonalHoriz ? corner : 45.0f;
        } else if (u) {
            pitch = -90.0f;
            yaw = baseYaw;
        } else if (d) {
            pitch = 90.0f;
            yaw = baseYaw;
        } else {
            pitch = 0.0f;
        }
        return new float[]{yaw, pitch};
    }

    public enum FireWorkMode {
        Auto,
        Delay,
        None
    }
}
