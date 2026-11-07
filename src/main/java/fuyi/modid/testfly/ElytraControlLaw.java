package fuyi.modid.testfly;

import fuyi.modid.ancient.fly.events.TravelEvent;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;

import static meteordevelopment.meteorclient.MeteorClient.mc;

/**
 * 「鞘翅控制」（{@code fuyi.modid.elytra.ElytraControl}）的<b>控制律</b>，逐字复刻给「开箱测试」用。
 *
 * <p>★2.2.8（用户要求"将这套机制整个同步到自动古城之中"）之后，本律有<b>两个用户</b>：
 * 「开箱测试」自己的引擎（{@code ChestTest.engine}，含古城飞行接管期间的城内会话）与
 * 「古城飞行」自己的引擎（{@code AncientCityFly.engine}）。两份实例各自独立，
 * 日志前缀由 {@link #tag} 区分；任何一个时刻只允许一个实例 {@code active}（否则会双份注入）。
 *
 * <p><b>用户要求（2026-09-24）</b>："将这一套鞘翅控制的代码，全封不动的复刻进开箱测试里，替代原来甲飞的系统。"
 *
 * <h2>复刻了什么（与 {@code ElytraControl.onTravel} 一一对应）</h2>
 * <ol>
 *   <li><b>请求向量 → 注入</b>：{@code realVector = normalize(请求) × 量程}，在 {@code travel} 的 HEAD
 *       {@code player.setVelocity(realVector)}；其余重力/阻力/升力/位移/移动包全部交给原版
 *       （模块注释：「这是全模块唯一的输出」）。</li>
 *   <li><b>悬停</b>：请求为 0 → 注入 0 + {@code event.cancel()} 取消本 tick 的原版 travel
 *       （= SFH {@code FloatingUtils.applyBeforeTravelTick} 的 {@code cancel()}）。
 *       2.1.6 实测：悬停段 {@code 本tick位移=(0.000,0.000,0.000)}、服务端位置校正不涨。</li>
 *   <li><b>水平无重力</b>：{@code |vy| ≤ 0.01} 且不在落地态 → 本 tick {@code setNoGravity(true)}，
 *       travel 的 POST 还原（不还原会污染后续逻辑）。</li>
 *   <li><b>自动放烟花</b>（2.1.9~2.1.15）：{@code hasOwnedFireworkEntity()} 为真（自己名下已有火箭在烧）就不补；
 *       否则按 {@code 间隔 × fwLevel}（{@code fwLevel = 1 + 烟花飞行等级}）冷却，用
 *       {@code PlayerInteractItemC2SPacket(hand, seq, yaw, pitch)} <b>后台发包</b>（方向写进包里，
 *       客户端视角不动）；没烟花时<b>返回注入</b>，绝不出现"以为在放、其实掉下去"。</li>
 *   <li><b>静默转头</b>（2.1.11）：本 tick 把头转向请求方向（服务端据此更新 player yaw，滑翔方向由它决定），
 *       在 {@code sendMovementPackets()} 发完之后还原 —— 画面同 tick 转回，肉眼看不到。</li>
 * </ol>
 *
 * <h2>唯一的改动：请求向量不再来自键盘</h2>
 * 模块里请求向量来自 {@code ElytraPhysics.readInput(mc.options)}（人按 WASD）。
 * 开箱测试是<b>自动飞</b>，没有按键，所以这里换成引擎给的 {@code dirYaw/dirPitch/dirSpeed}
 * —— 与模块「视角控制」模式同义（脸朝哪飞哪），只是方向由路径规划给。
 * <b>控制律本身（量程、悬停、无重力、烟花、静默转头、注入点）一个字没改。</b>
 */
public final class ElytraControlLaw {

    // ==================================================================
    // 与模块一致的可调项（模块里是 Meteor 设置；这里取出厂默认值）
    // ★Meteor 的设置是存盘的，所以模块那边改了默认值不代表这里也要跟着改 —— 这里是"当前出厂行为"的快照。
    // ==================================================================

    /** = 模块「自动放烟花」，默认开。 */
    public boolean autoFirework = true;
    /** = 模块「悬停时放烟花」（2.1.15 新增），默认开。 */
    public boolean hoverFirework = true;
    /** = 模块「无输入悬停」，默认开。 */
    public boolean autoHover = true;
    /**
     * = 模块「悬停取消移动」。
     *
     * <p>★2.6.160（用户 2026-10-26："为什么会矫正…历史对话里我说了多少次要根治"）：**默认关掉**。
     * 取消 travel = 这一拍客户端一动不动、可速度向量照样发出去；服务端（尤其 Grim 这类预测型 AC）
     * 按"朝向 + 按键"自己重算，算不出这个速度 → 把人拉回原位 —— 这就是日志里
     * `位置校正=80~624 次 / 速度校正=90~588 次` 的来源，而拉回又被按"水平被挡住"结算成
     * `fly_into_wall`（井里卡着、贴着方块掉血全是它）。关掉后悬停改由"每拍极小竖直注入"维持，
     * 移动包连续，服务端不会再拉回。
     */
    public boolean cancelTravelOnHover = false;
    /**
     * 服务端看不到客户端的 noGravity。临时打开它会让客户端跳过服务端仍会施加的重力，
     * 垂直预测从同一拍开始分叉。权威控制链必须保持关闭；字段仅为兼容旧配置保留。
     */
    public boolean horizontalNoGravity = false;
    /** = 模块「自动切换到烟花」，默认开。 */
    public boolean fireworkAutoSwap = true;
    /** = 模块「烟花间隔(tick)」，默认 10。 */
    public int fireworkInterval = 10;
    /** = 模块「火箭有效额外tick」，默认 3（SFH {@code rocketExtraEffectiveTicks} 默认值）。 */
    public int fireworkExtraTicks = 3;
    /** = 模块「起步平滑」，1.0 = 不平滑（出厂默认）。 */
    /** 1.0 = 直接按目标方向和速度注入，恢复 2.6.262 的飞行语义。 */
    public double lerpArgument = 1.0;
    /**
     * 日志前缀。★2026-09-25（2.2.8）：本律现在被「开箱测试」和「古城飞行」两个模块共用，
     * 原来写死的 {@code [开箱测试][鞘翅律]} 会让人以为古城飞行在跑开箱测试 —— 改成可设置，
     * 由各自的「上飞行岗」按自己的日志前缀填。
     */
    public String tag = "[开箱测试][鞘翅律]";
    /** 由上层航段控制器填写的低频取证上下文。 */
    public String debugCaller = "unknown";
    public double debugWaypointDistance = -1.0;
    /**
     * ★2.6.261：箱上悬停的独立高度支持。
     *
     * <p>前进刹车烟花必须能关；但悬停不能和它共用同一个“全关”开关。
     * hoverFreeze 本身只写零速度，原版 travel 仍会继续模拟滑翔重力。
     * 当上层确认要悬停开箱且玩家低于目标高度时，允许一枚**朝上**的烟花
     * 作为高度支持；其余方向/拐点烟花仍受 engine.fireworkSuppressed 控制。
     */
    public boolean hoverAltitudeAssist = false;
    public double hoverAltitudeTargetY = Double.NaN;
    /**
     * ★2026-09-25：注入速度的**下限**（防失速）。
     *
     * <p>原来恒为 {@code GrimElytraEngine.MIN_DIR_SPEED = 0.6} —— 于是不管调用方把
     * {@code dirSpeed} 设多小，律都按 0.6 注入：对位阶段一步 0.6 格比放行窗口（0.45）还大，
     * 越过箱子正上方后瞄准角立刻翻 180° → 在柱子两侧来回弹（实测 `vel(x=-1.27→+1.28→-1.28)`）。
     * 现在允许调用方（开箱测试）在目标附近把它降到 0.05，才能真正"刹车"。
     */
    public double amountFloor = GrimElytraEngine.MIN_DIR_SPEED;

    /** 服务端位置校正后，丢弃旧的客户端速度预测链。 */
    public void acceptServerPositionCorrection() {
        lastVelocity = null;
        nextInheritedVelocity = null;
        clearPending();
        lastPacketLook = null;
    }

    /** 下一拍从服务端确认的权威速度继续，而不是从旧预测继续。 */
    public void acceptServerVelocity(Vec3d authoritativeVelocity) {
        lastVelocity = authoritativeVelocity == null ? null : authoritativeVelocity;
        nextInheritedVelocity = authoritativeVelocity;
    }

    // ==================================================================
    // 运行时状态（与模块里的字段同名同义）
    // ==================================================================

    /** 上一 tick 实际注入的速度，供「起步平滑」用。 */
    private Vec3d lastVelocity = null;
    /** 服务端速度包晚于本拍 PRE 到达时，下一拍必须优先使用的 v1。 */
    private Vec3d nextInheritedVelocity = null;

    // ---- FINAL 阶段交给 Grim 允许盒的待提交值 ----
    private Vec3d pendingDesiredVelocity = null;
    private Vec3d pendingInheritedVelocity = null;
    private Vec3d pendingCurrentLook = null;
    private Vec3d pendingPreviousLook = null;
    private boolean pendingFireworkActive = false;
    private Vec3d lastPacketLook = null;
    private int lastServerBoxLogAge = -1000;
    private boolean fireworkSuppressedLogged = false;
    private int lastFireworkGateLogAge = -1000;
    /** 本 tick 是否临时改过 noGravity（配合 {@link #noGravityPrev} 做还原）。 */
    private boolean noGravitySet = false;
    private boolean noGravityPrev = false;
    /** 本 tick 是否处于悬停。 */
    public boolean hovering = false;
    /** 静默转头：本 tick 是否已把头转向目标方向等待还原（= SFH 的 resetRot 标记）。 */
    private boolean rotationSnapped = false;
    private float snapOrigYaw = 0f;
    private float snapOrigPitch = 0f;
    /** 上一次成功发烟花时的 player.age（Integer.MIN_VALUE = 还没发过；★2.1.8 的溢出修复就靠它）。 */
    private int lastFireworkTick = Integer.MIN_VALUE;
    /** 没烟花只提醒一次。 */
    private boolean loggedNoFirework = false;
    /** 临时切槽前记住的原槽（-1 = 没切过）。 */
    private int oldSelectedSlot = -1;

    // ---- 遥测（喂给引擎/开箱测试的日志） ----
    /** 累计发了多少枚烟花。 */
    public int fireworkCount = 0;
    /** 累计取消了多少 tick 的 travel（悬停生效 tick 数）。 */
    public int travelCancelCount = 0;
    /** 本 tick 注入的速度（日志用）。 */
    public Vec3d lastInjected = Vec3d.ZERO;
    /** 本 tick 的请求方向（日志用）。 */
    public Vec3d lastRequest = Vec3d.ZERO;
    /** 本 tick 的瞄准方向（日志用，pitch/yaw）。 */
    public float lastAimPitch = 0f;
    public float lastAimYaw = 0f;

    /**
     * ★2.6.87 探针：<b>上一拍（PRE 阶段）我们有没有取消 travel</b>。
     *
     * <p>为什么加：2026-10-18 那份 12 小时日志里，卡死现场是「位置一格不动、速度字段却是 0.850、
     * 服务端位置校正和速度校正都是 0」。速度有值却不动，能造成这件事的只有一种机制 ——
     * <b>这一拍的移动计算根本没执行</b>（travel 被取消 → 原版 {@code move()} 没跑）。
     * 日志里当时没有这个标记，所以「到底是不是 travel 被取消」问不出来。每拍 PRE 开头重置、
     * 取消时置 true，「本 tick 本体」的埋点就够，不用改逻辑。
     */
    public boolean travelCancelledLastTick = false;
    /** 最近一次取消 travel 发生在第几 tick（player.age；-1 = 本段从未取消过）。 */
    public long travelCancelledAtAge = -1;

    private static final String TAG = "[开箱测试][鞘翅律]";

    /** 实际写日志用的前缀（{@link #tag}；{@code TAG} 只作默认值参考，不再直接用）。 */
    private String logTag() {
        return tag == null || tag.isEmpty() ? TAG : tag;
    }

    /** 换一轮跑/停机时复位（对应模块的 {@code resetState()}）。 */
    public void reset() {
        lastVelocity = null;
        nextInheritedVelocity = null;
        clearPending();
        lastPacketLook = null;
        hovering = false;
        rotationSnapped = false;
        lastFireworkTick = Integer.MIN_VALUE;
        loggedNoFirework = false;
        oldSelectedSlot = -1;
        lastInjected = Vec3d.ZERO;
        lastRequest = Vec3d.ZERO;
        travelCancelCount = 0;
        fireworkCount = 0;
    }

    /** 停机/关模块时把临时状态还原干净（对应模块 {@code onDeactivate()}）。 */
    public void restore() {
        if (rotationSnapped && mc.player != null) {
            mc.player.setYaw(snapOrigYaw);
            mc.player.setPitch(snapOrigPitch);
        }
        rotationSnapped = false;
        restoreNoGravity();
        // ★2.3.7：硬归位（同 ElytraControl.onDeactivate 的说明）—— 记账可能被另一个实例污染成 true，
        //   关闭时直接清掉，别让玩家关掉功能后浮在空中。
        if (mc.player != null) mc.player.setNoGravity(false);
        hovering = false;
        lastVelocity = null;
        nextInheritedVelocity = null;
        clearPending();
        lastPacketLook = null;
    }

    // ==================================================================
    // 主控制律（复刻 ElytraControl.onTravel）
    // ==================================================================

    /**
     * @param engine 提供 {@code dirFly/dirYaw/dirPitch/dirSpeed/hoverFreeze} 的甲飞引擎
     * @param event  {@link TravelEvent}（PRE = 原版 travel HEAD / POST = travel RETURN）
     */
    public void onTravel(GrimElytraEngine engine, TravelEvent event) {
        // FINAL = 原版 calcGlidingVelocity 已完成，只能在这里提交服务端盒内候选。
        if (event.phase == TravelEvent.Phase.FINAL) {
            event.setReplacementVelocity(finalizeGlidingVelocity(event.simulatedVelocity()));
            return;
        }
        // POST = travel 已返回：只做还原，绝不再写速度。
        if (event.phase == TravelEvent.Phase.POST) {
            restoreNoGravity();
            return;
        }
        // ★2.6.87 探针：每拍 PRE 开头重置（见 travelCancelledLastTick 字段注释）。
        //   放在 isGliding 判断之前 —— 非滑翔态律什么都不做，这一拍就是"没取消"。
        travelCancelledLastTick = false;

        ClientPlayerEntity player = mc.player;
        if (player == null || mc.world == null) {
            return;
        }

        // ---------- 0. 只在滑翔态接管（模块原样）----------
        // ★2026-09-24 修正：律**绝不在非滑翔态**做任何事 —— 连"悬浮冻结"也不行。
        //   证据（latest.log 20:22:48~20:23:18，2.2.0 实跑）：规划段(PLAN) hoverFreeze=true 时律
        //   取消 travel 把客户端钉在空中，而这一段人**没有滑翔**；服务端按"非滑翔自由落体"模拟，
        //   每 tick 发位置校正把人往下拉（Δ=(0.00,-1.6~-3.3,0.00)，x/z 一动不动），
        //   ChestTest 的"3 次连续校正"守卫于是把 19 个箱子全跳过（0 箱）。
        //   对照：鞘翅控制模块在同一服的**滑翔态**悬停被服务端接受（位置校正恒 1、本tick位移 0）。
        //   结论：冻结只允许发生在滑翔态；非滑翔态一律闭嘴，交给起飞组件/原版物理。
        if (!player.isGliding()) {
            lastVelocity = null;
            clearPending();
            hovering = false;
            restoreNoGravity();
            engine.wroteYThisTick = false;   // 本 tick 的 Y 不是律写的（YTrace 归因不能留上一 tick 的脏值）
            return;
        }

        // v1 必须是服务端本拍会继承的起始速度，而不是后面要提交的目标速度。
        pendingInheritedVelocity = nextInheritedVelocity != null
            ? nextInheritedVelocity
            : player.getVelocity();
        nextInheritedVelocity = null;

        // ---------- 1. 请求向量（模块：readInput → movementInputToVelocity；这里：引擎给的自动方向） ----------
        Vec3d controlMotion;
        if (engine.hoverFreeze) {
            controlMotion = Vec3d.ZERO;                                   // 规划/预览/驻留：钉住
        } else if (engine.dirFly) {
            controlMotion = unit(engine.dirYaw, engine.dirPitch);          // 自动飞的方向（视角控制语义）
        } else if (autoHover) {
            controlMotion = Vec3d.ZERO;                                   // 无输入悬停
        } else {
            // 既没有 dirFly 也没开悬停：本 tick 完全不接管（原版物理照跑）。
            // 对应模块里"没有输入 + 关了无输入悬停"时不写速度分支之外的语义差别：
            // 模块在那种情况下会注入 0，这里更保守（人在地面走路/开箱时引擎必须闭嘴，见 ChestTest 的注释）。
            lastVelocity = null;
            hovering = false;
            restoreNoGravity();
            return;
        }

        // ---------- 2. 归一化 + 量程（模块：realVector = wayVector × motionAmount） ----------
        double amount = engine.hoverFreeze ? 0.0
            : Math.max(Math.abs(engine.dirSpeed), amountFloor);
        Vec3d wayVector = controlMotion.normalize();
        Vec3d realVector = controlMotion.lengthSquared() < 1.0E-6
            ? Vec3d.ZERO
            : wayVector.multiply(amount);

        // ---------- 3. 起步平滑（模块原样；出厂 lerpArgument = 1.0 → 走不到这里） ----------
        if (lerpArgument != 1.0
            && lastVelocity != null
            && lastVelocity.lengthSquared() > 0.01 * amount * amount) {
            realVector = realVector.multiply(lerpArgument).add(lastVelocity.multiply(1.0 - lerpArgument));
            if (wayVector.lengthSquared() > 1.0E-6) {
                realVector = realVector.normalize().multiply(amount);
            }
        }

        // ---------- 4. 悬停判定（模块原样：无输入 + 未落地 + 请求长度为 0） ----------
        boolean hoverRequest = engine.hoverFreeze
            || (controlMotion.lengthSquared() < 1.0E-4 && !engine.dirFly);
        hovering = autoHover && hoverRequest;
        if (hovering) {
            realVector = Vec3d.ZERO;
        }

        // 平滑用的"上一 tick 速度"记注入值：悬停时归零。
        if (realVector.length() < 0.1 * Math.max(amount, 1.0E-9)) {
            lastVelocity = Vec3d.ZERO;
        } else {
            lastVelocity = realVector;
        }

        // ---------- 5b. 烟花推进（模块 2.1.7~2.1.15 原样） ----------
        if (autoFirework && (!hovering || hoverFirework)) {
            float aimPitch = player.getPitch();
            float aimYaw = player.getYaw();
            if (realVector.lengthSquared() > 1.0E-6) {
                Vec3d n = realVector.normalize();
                aimPitch = rotationToPitch(n);
                aimYaw = rotationToYaw(n);
            }
            boolean hoverAssist = hovering && hoverAltitudeAssist
                && Double.isFinite(hoverAltitudeTargetY)
                && player.getY() < hoverAltitudeTargetY - 0.02;
            // 近航点抑制只能压制平飞/转弯烟花；纯向上爬升仍必须有推力，
            // 否则服务端每拍把人往下拉，飞机会卡在第一个竖直航点。
            boolean verticalClimbAssist = !hovering && engine.dirFly
                && engine.dirPitch <= -75.0f && realVector.y > 0.05;
            boolean altitudeAssist = hoverAssist || verticalClimbAssist;
            if (hoverAssist) {
                // 开箱操作会把真实视角转向箱底；高度支持必须独立朝上，
                // 但静默转头只存在于本 tick 的发包窗口，不会影响开箱瞄准。
                aimPitch = -90.0f;
                aimYaw = player.getYaw();
            }
            lastAimPitch = aimPitch;
            lastAimYaw = aimYaw;
            // ★2.6.260：律模式此前没有读取 fireworkSuppressed，导致收速/对位/开箱门控
            // 只对旧的甲飞路径有效，律仍持续加推力。
            if (!engine.fireworkSuppressed || altitudeAssist) {
                fireworkSuppressedLogged = false;
                if (player.age - lastFireworkGateLogAge >= 40) {
                    lastFireworkGateLogAge = player.age;
                    System.out.println(String.format(
                        "%s [烟花门控] decision=launch caller=%s wpDist=%.2f suppressed=%b "
                            + "hoverAssist=%b climbAssist=%b targetY=%.2f cmdSpeed=%.3f actualH=%.3f",
                        tag, debugCaller, debugWaypointDistance,
                        engine.fireworkSuppressed, hoverAssist, verticalClimbAssist,
                        hoverAltitudeTargetY,
                        Math.max(engine.dirSpeed, amountFloor),
                        Math.hypot(player.getVelocity().x, player.getVelocity().z)));
                }
                // 静默转头（模块 2.1.11）：只有本 tick 真正放烟花时才临时转向。
                if (!rotationSnapped) {
                    snapOrigYaw = player.getYaw();
                    snapOrigPitch = player.getPitch();
                    rotationSnapped = true;
                }
                player.setYaw(aimYaw);
                player.setPitch(aimPitch);
                launchFirework(aimPitch, aimYaw);
            } else if (!fireworkSuppressedLogged) {
                fireworkSuppressedLogged = true;
                lastFireworkGateLogAge = player.age;
                System.out.println(String.format(
                    "%s [烟花门控] decision=skip caller=%s wpDist=%.2f suppressed=true "
                        + "hoverAssist=false climbAssist=false "
                        + "cmdSpeed=%.3f actualH=%.3f",
                    tag, debugCaller, debugWaypointDistance,
                    Math.max(engine.dirSpeed, amountFloor),
                    Math.hypot(player.getVelocity().x, player.getVelocity().z)));
            }
        }

        // ---------- 6. 记录 FINAL 待提交值（绝不能在这里写速度） ----------
        // travel HEAD 写速度会改写原版递推的输入，而服务端仍从自己的 v1 开始递推，
        // 下一拍必然产生预测分叉。真正写入点只在 wrapElytraFinalVelocity。
        pendingDesiredVelocity = realVector;
        pendingCurrentLook = player.getRotationVector().normalize();
        pendingPreviousLook = lastPacketLook == null ? pendingCurrentLook : lastPacketLook;
        pendingFireworkActive = FireworkUse.hasOwnedFireworkEntity();
        lastRequest = controlMotion;

        // 遥测：告诉引擎"这一 tick 的 Y 是鞘翅律写的"（ChestTest 的 YTrace 日志用）
        engine.wroteYThisTick = true;
        engine.yTraceSrc = hovering ? "ElytraControlLaw.hover" : "ElytraControlLaw.inject";

        // ---------- 6b. 悬停时取消 travel（模块 2.1.4；悬停守得住高度的关键） ----------
        if (hovering && cancelTravelOnHover) {
            event.cancel();
            travelCancelCount++;
            // ★2.6.87 探针：只记标记，不改任何行为（见 travelCancelledLastTick 字段注释）
            travelCancelledLastTick = true;
            travelCancelledAtAge = player.age;
        }
    }

    /**
     * 只在原版 v3 之后提交。
     *
     * <p>无烟花时直接沿用 v3；服务端的基础起始速度容差约 0.0002，任何
     * “看起来很小”的额外改写都会累计 offset。有烟花时才按 Grim
     * fireworksBox 的三轴允许空间裁剪目标速度。
     */
    private Vec3d finalizeGlidingVelocity(Vec3d simulatedVelocity) {
        if (simulatedVelocity == null) {
            return null;
        }
        Vec3d finalVelocity = simulatedVelocity;
        if (pendingFireworkActive
            && pendingDesiredVelocity != null
            && pendingInheritedVelocity != null
            && pendingCurrentLook != null
            && pendingPreviousLook != null) {
            finalVelocity = clampToFireworkBox(
                pendingDesiredVelocity,
                pendingInheritedVelocity,
                simulatedVelocity,
                pendingCurrentLook,
                pendingPreviousLook
            );
        }

        lastInjected = finalVelocity;
        ClientPlayerEntity player = mc.player;
        if (player != null && player.age - lastServerBoxLogAge >= 20) {
            lastServerBoxLogAge = player.age;
            System.out.println(String.format(
                "%s [服务端盒] caller=%s fw=%b want=(%s) v1=(%s) "
                    + "sim=(%s) final=(%s) look=(%s) prevLook=(%s)",
                tag, debugCaller, pendingFireworkActive,
                vec(pendingDesiredVelocity), vec(pendingInheritedVelocity),
                vec(simulatedVelocity), vec(finalVelocity),
                vec(pendingCurrentLook), vec(pendingPreviousLook)
            ));
        }
        clearPending();
        return finalVelocity;
    }

    private static Vec3d clampToFireworkBox(
        Vec3d desired,
        Vec3d inherited,
        Vec3d simulated,
        Vec3d currentLook,
        Vec3d previousLook
    ) {
        final double antiTickSkipping = 0.05;
        double minX = Math.min(-antiTickSkipping, currentLook.x) + Math.min(-antiTickSkipping, previousLook.x);
        double minY = Math.min(-antiTickSkipping, currentLook.y) + Math.min(-antiTickSkipping, previousLook.y);
        double minZ = Math.min(-antiTickSkipping, currentLook.z) + Math.min(-antiTickSkipping, previousLook.z);
        double maxX = Math.max(antiTickSkipping, currentLook.x) + Math.max(antiTickSkipping, previousLook.x);
        double maxY = Math.max(antiTickSkipping, currentLook.y) + Math.max(antiTickSkipping, previousLook.y);
        double maxZ = Math.max(antiTickSkipping, currentLook.z) + Math.max(antiTickSkipping, previousLook.z);

        minX = Math.max(-1.7, minX * 1.7);
        minY = Math.max(-1.7, minY * 1.7);
        minZ = Math.max(-1.7, minZ * 1.7);
        maxX = Math.min(1.7, maxX * 1.7);
        maxY = Math.min(1.7, maxY * 1.7);
        maxZ = Math.min(1.7, maxZ * 1.7);

        double expandMinX = Math.min(0.0, minX - inherited.x);
        double expandMinY = Math.min(0.0, minY - inherited.y);
        double expandMinZ = Math.min(0.0, minZ - inherited.z);
        double expandMaxX = Math.max(0.0, maxX - inherited.x);
        double expandMaxY = Math.max(0.0, maxY - inherited.y);
        double expandMaxZ = Math.max(0.0, maxZ - inherited.z);

        return new Vec3d(
            MathHelper.clamp(desired.x, simulated.x + expandMinX, simulated.x + expandMaxX),
            MathHelper.clamp(desired.y, simulated.y + expandMinY, simulated.y + expandMaxY),
            MathHelper.clamp(desired.z, simulated.z + expandMinZ, simulated.z + expandMaxZ)
        );
    }

    /** 模块的 {@code SendMovementPacketsEvent.Post}：把静默转头还原回玩家真实视角。 */
    public void onMovementPacketsPost() {
        if (mc.player == null) {
            return;
        }
        // 移动包已经带着这个朝向发出，它才是服务端下一拍的 previousLook。
        lastPacketLook = mc.player.getRotationVector().normalize();
        if (rotationSnapped) {
            mc.player.setYaw(snapOrigYaw);
            mc.player.setPitch(snapOrigPitch);
            rotationSnapped = false;
        }
    }

    private void clearPending() {
        pendingDesiredVelocity = null;
        pendingInheritedVelocity = null;
        pendingCurrentLook = null;
        pendingPreviousLook = null;
        pendingFireworkActive = false;
    }

    private static String vec(Vec3d value) {
        return value == null
            ? "null"
            : String.format("%.3f,%.3f,%.3f", value.x, value.y, value.z);
    }

    /** 还原本 tick 临时开的 noGravity（幂等，多路径调用安全）。 */
    public void restoreNoGravity() {
        if (!noGravitySet) {
            return;
        }
        noGravitySet = false;
        if (mc.player != null) {
            mc.player.setNoGravity(noGravityPrev);
        }
    }

    // ==================================================================
    // 烟花（复刻 ElytraControl.launchFirework / canBeUsedAsFireworks）
    // ==================================================================

    /** 判定物品是不是烟花（模块的 {@code canBeUsedAsFireworks}；自定义烟花列表未移植）。 */
    private static boolean canBeUsedAsFireworks(net.minecraft.item.ItemStack stack) {
        return !stack.isEmpty() && stack.isOf(net.minecraft.item.Items.FIREWORK_ROCKET);
    }

    /**
     * 复刻 {@code ElytraControl.launchFirework}：
     * ① 自己名下已有存活火箭 → 直接返回（不重复放）；
     * ② 冷却 = {@code 间隔 × fwLevel}（fwLevel = 1 + 烟花飞行等级），冷却中返回；
     * ③ 主手/副手没有就（可选）从快捷栏找一个，发完立刻换回原槽；
     * ④ 用 {@code FireworkUse.sendSequencedPacket} 后台发包，方向写进包，客户端视角不动。
     */
    private boolean launchFirework(float pitch, float yaw) {
        ClientPlayerEntity player = mc.player;
        if (player == null || mc.interactionManager == null || mc.world == null) {
            return false;
        }
        if (FireworkUse.hasOwnedFireworkEntity()) {
            return true;
        }
        int fwLevel = 1;
        {
            net.minecraft.item.ItemStack held = player.getStackInHand(net.minecraft.util.Hand.MAIN_HAND);
            if (!canBeUsedAsFireworks(held)) {
                held = player.getStackInHand(net.minecraft.util.Hand.OFF_HAND);
            }
            // ★2.6.170：原来只检查主手/副手；自动切烟花时这里永远看不到烟花，fwLevel 恒为 1，
            // 冷却从 20 tick 掉到 10 tick（实跑 21363→21373 / 8431→8441）。现在先扫一遍
            // 即将被切上来的快捷栏烟花，用它的真实飞行等级算冷却。
            if (!canBeUsedAsFireworks(held) && fireworkAutoSwap) {
                for (int i = 0; i < 9; i++) {
                    net.minecraft.item.ItemStack candidate = player.getInventory().getStack(i);
                    if (canBeUsedAsFireworks(candidate)) {
                        held = candidate;
                        break;
                    }
                }
            }
            if (canBeUsedAsFireworks(held)) {
                var comp = held.get(net.minecraft.component.DataComponentTypes.FIREWORKS);
                if (comp != null) {
                    fwLevel = 1 + comp.flightDuration();
                }
            }
        }
        // ★2.1.8 的溢出修复：初值 Integer.MIN_VALUE 时绝不参与减法。
        if (lastFireworkTick != Integer.MIN_VALUE
            && player.age - lastFireworkTick < Math.max(1, fireworkInterval) * fwLevel) {
            return true;
        }
        // ★2.6.170：再叠一道全工程共享下限，避免律和开箱规划/甲飞各自计时叠成连发。
        if (!FireworkUse.launchAllowed(0L)) {
            return true;
        }

        net.minecraft.util.Hand hand = net.minecraft.util.Hand.MAIN_HAND;
        if (!canBeUsedAsFireworks(player.getStackInHand(net.minecraft.util.Hand.MAIN_HAND))) {
            if (canBeUsedAsFireworks(player.getStackInHand(net.minecraft.util.Hand.OFF_HAND))) {
                hand = net.minecraft.util.Hand.OFF_HAND;
            } else if (fireworkAutoSwap) {
                int found = -1;
                for (int i = 0; i < 9; i++) {
                    if (canBeUsedAsFireworks(player.getInventory().getStack(i))) {
                        found = i;
                        break;
                    }
                }
                if (found < 0) {
                    if (!loggedNoFirework) {
                        loggedNoFirework = true;
                        System.out.println(logTag() + " 烟花推进：主手/副手/快捷栏都没有烟花 → 退回注入速度");
                    }
                    return false;
                }
                oldSelectedSlot = player.getInventory().getSelectedSlot();
                fuyi.modid.ancient.fly.util.FlyInventory.switchToSlot(found);
                hand = net.minecraft.util.Hand.MAIN_HAND;
            } else {
                if (!loggedNoFirework) {
                    loggedNoFirework = true;
                    System.out.println(logTag() + " 烟花推进：手上没有烟花 → 退回注入速度");
                }
                return false;
            }
        }

        loggedNoFirework = false;
        final net.minecraft.util.Hand useHand = hand;
        final float fp = pitch;
        final float fy = yaw;
        FireworkUse.sendSequencedPacket(
            id -> new net.minecraft.network.packet.c2s.play.PlayerInteractItemC2SPacket(useHand, id, fy, fp));
        lastFireworkTick = player.age;
        fireworkCount++;
        if (oldSelectedSlot >= 0) {
            fuyi.modid.ancient.fly.util.FlyInventory.switchToSlot(oldSelectedSlot);
            oldSelectedSlot = -1;
        }
        System.out.println(logTag() + " ★发烟花(后台发包，不转视角)：hand=" + useHand
            + " 方向=(pitch=" + String.format("%.1f", pitch) + " yaw=" + String.format("%.1f", yaw) + ")"
            + " age=" + player.age + " 间隔=" + fireworkInterval);
        return true;
    }

    // ==================================================================
    // 数学（与 ElytraPhysics.rotationToPitch/Yaw 同式；方向向量 = 原版 getRotationVector）
    // ==================================================================

    /** (yaw,pitch) → 单位方向向量（与原版 {@code Entity.getRotationVector()} 同式）。 */
    public static Vec3d unit(float yaw, float pitch) {
        double radYaw = Math.toRadians(yaw);
        double radPitch = Math.toRadians(pitch);
        double cosPitch = Math.cos(radPitch);
        return new Vec3d(-Math.sin(radYaw) * cosPitch, -Math.sin(radPitch), Math.cos(radYaw) * cosPitch);
    }

    private static float rotationToPitch(Vec3d n) {
        double horizontal = Math.sqrt(n.x * n.x + n.z * n.z);
        return (float) -Math.toDegrees(Math.atan2(n.y, horizontal));
    }

    private static float rotationToYaw(Vec3d n) {
        return (float) Math.toDegrees(Math.atan2(-n.x, n.z));
    }
}
