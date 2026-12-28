package fuyi.modid.elytra;

import fuyi.modid.Addon;
import fuyi.modid.McApi;
import fuyi.modid.ancient.fly.events.TravelEvent;
import fuyi.modid.dynamic.DV;
import fuyi.modid.testfly.ElytraTakeoff;
import meteordevelopment.meteorclient.events.entity.player.SendMovementPacketsEvent;
import meteordevelopment.meteorclient.events.packets.PacketEvent;
import meteordevelopment.meteorclient.events.world.TickEvent;
import meteordevelopment.meteorclient.settings.BoolSetting;
import meteordevelopment.meteorclient.settings.DoubleSetting;
import meteordevelopment.meteorclient.settings.EnumSetting;
import meteordevelopment.meteorclient.settings.IntSetting;
import meteordevelopment.meteorclient.settings.Setting;
import meteordevelopment.meteorclient.settings.SettingGroup;
import meteordevelopment.meteorclient.systems.modules.Module;
import meteordevelopment.meteorclient.systems.modules.Modules;
import meteordevelopment.orbit.EventHandler;
import fuyi.modid.testfly.AncientCityFly;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.network.packet.Packet;
import net.minecraft.network.packet.s2c.play.EntityVelocityUpdateS2CPacket;
import net.minecraft.network.packet.s2c.play.PlayerPositionLookS2CPacket;
import net.minecraft.network.packet.s2c.play.PositionFlag;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;

import static meteordevelopment.meteorclient.MeteorClient.mc;

/**
 * 彗星端（Meteor Client）模块「鞘翅控制」—— <b>纯鞘翅</b>的平飞 / 悬停 / 爬升。
 *
 * <p>来源：把 {@code SlimefunHelper}（上游 {@code OpenKalama}）的
 * {@code me.matl114.hacks.modules.move.ElytraFlight} + {@code FloatingUtils} 的<b>控制律</b>
 * 搬到彗星的框架上重写。原版那套是自研 {@code BaseModule} + {@code Configs} + 自研
 * {@code LegalMovementManager} 事件总线；这里换成彗星的
 * {@link Module}/{@code Setting} + {@link meteordevelopment.orbit.EventHandler} +
 * 项目已有的 {@link TravelEvent}，<b>逻辑等价、依赖全无</b>。
 *
 * <p><b>它会不会碰装备/发假包</b>（2026-09-24 更新，原注释已不成立）：打开「开启即起飞」后，
 * 它<b>会</b>把背包里的鞘翅换到胸甲槽（走 {@code ElytraFlight.swapToChestSlot} 的正式换装包），
 * 并在起跳上升的那一 tick 发一次 {@code START_FALL_FLYING} —— 这两件事就是"自动张鞘翅起飞"本身。
 * 除此之外它<b>不伪造坐标、不发假 onGround</b>，速度也只在 {@code travel} 的 HEAD 注入。
 * 「自动放烟花」打开时会消耗烟花。
 *
 * <p><b>它到底怎么飞的（一句话）</b>
 * 它<b>从不伪造包、也不自己算位移</b>：只在原版 {@code PlayerEntity.travel} 的 HEAD 把
 * 「本 tick 的初速度」换成请求值，剩下的重力/阻力/滑翔升力/位移计算/移动包
 * <b>全部仍由原版代码产生</b>。所以服务端看到的物理和你本地看到的是同一套，
 * 唯一差别是初速度被抬高到了请求值 —— 这正是它能过 Grim 物理校验的原因。
 *
 * <h2>三种状态 = 三种「请求向量」</h2>
 * <ul>
 *   <li><b>平飞</b>：只按 WASD → 请求向量纯水平 → {@code |vy| ≤ 0.01} 时开
 *       {@code setNoGravity(true)}，把原版那份"每 tick 下沉 0.078 格"的重力掐掉
 *       （否则标称平飞实际每秒掉 1.5 格）。</li>
 *   <li><b>悬停</b>：什么都不按 → 请求向量为 0 → 速度写 0 + 无重力；
 *       {@link HoverMode#SILENT} 还会在发包前把坐标回滚到悬停锚点，
 *       让原版自然只发出「没有位移」的包（服务端以为你还在原地）。</li>
 *   <li><b>爬升 / 俯冲</b>：WASD + 跳跃（+Y）/ 潜行（-Y）→ 请求向量带竖直分量。</li>
 * </ul>
 *
 * <h2>钩子点为什么是这两个</h2>
 * <ul>
 *   <li>{@link TravelEvent#phase} == {@code PRE}（原版 {@code travel} 的 HEAD）：
 *       <b>速度注入</b>。必须在 travel 之前 —— 之后写就没意义了。</li>
 *   <li>{@code POST}（原版 {@code travel} 的 RETURN）：<b>还原</b>本 tick 临时开的
 *       {@code noGravity}。开着不还原会污染后续逻辑。</li>
 *   <li>{@link SendMovementPacketsEvent} {@code Pre}/{@code Post}（原版
 *       {@code ClientPlayerEntity.sendMovementPackets} 的 HEAD/TAIL）：
 *       悬停时<b>位置回滚</b>。这一段是"服务端即将看到什么"的唯一控制点。</li>
 * </ul>
 * 这四个钩子项目里都已存在（{@code FlyMixinPlayerEntity} + 彗星自带 mixin），
 * 所以本模块<b>不新增任何 mixin、不改 mixins.json、不改 accesswidener</b>。
 */
public class ElytraControl extends Module {

    /** 飞行模式：请求向量怎么来。 */
    public enum FlightMode {
        CONTROL("按键控制"),
        ROTATION("视角控制");

        private final String label;

        FlightMode(String label) {
            this.label = label;
        }

        @Override
        public String toString() {
            return label;
        }
    }

    /** 悬停实现方式。 */
    public enum HoverMode {        SILENT("静默悬停"),
        FREEZE("速度归零");

        private final String label;

        HoverMode(String label) {
            this.label = label;
        }

        @Override
        public String toString() {
            return label;
        }
    }

    /** 路线层交给统一鞘翅控制的唯一飞行意图。 */
    private record RouteCommand(
        Vec3d motion,
        Vec3d lookMotion,
        double speed,
        boolean hover,
        boolean transition,
        boolean suppressFirework,
        boolean altitudeAssist,
        double altitudeTargetY,
        String caller,
        double waypointDistance
    ) {}

    /** 单 tick 执行结果，仅用于开箱/古城的遥测，不参与飞行决策。 */
    public record RouteResult(
        Vec3d request,
        Vec3d injected,
        boolean hovering,
        boolean cancelled,
        boolean fireworkLaunched
    ) {}

    private RouteCommand activeRouteCommand;
    private RouteResult lastRouteResult;
    private Vec3d routeLastDirection = Vec3d.ZERO;
    private Vec3d routeHandoffDirection;
    private float routeHandoffYaw;
    private float routeHandoffPitch;
    private int routeHandoffTicks;
    private boolean routeHandoffLogged;
    private static final double ROUTE_TURN_THRESHOLD_DEG = 35.0;
    private static final float ROUTE_MAX_YAW_STEP = 20.0f;
    private static final float ROUTE_MAX_PITCH_STEP = 15.0f;
    private static final int ROUTE_HANDOFF_MAX_TICKS = 16;

    private final SettingGroup sg = settings.getDefaultGroup();
    private final SettingGroup sgFirework = settings.createGroup("烟花");
    private final SettingGroup sgTakeoff = settings.createGroup("起飞");

    // ---------------- 起飞（2026-09-24 新增：打开即起飞）----------------

    /**
     * ★用户要求（2026-09-24）："打开功能就立即自动张开鞘翅起飞"。
     *
     * <p>为什么要它：把「甲飞」整体去掉之后，飞行全程由本模块的鞘翅律负责；鞘翅律只在
     * <b>已滑翔</b>时接管（{@link #onTravel} 的第一道判据），所以"谁来起飞"必须由本模块自己承担
     * —— 以前那是甲飞引擎的活。
     *
     * <p>注意设置名是<b>新键</b>（Meteor 把值存进 config.nbt，改旧键的默认值对已有配置无效）。
     * 关掉即退回旧行为：自己穿鞘翅跳起来张翅，本模块只负责已滑翔之后的操控。
     */
    private final Setting<Boolean> autoTakeoff = sgTakeoff.add(new BoolSetting.Builder()
        .name("开启即起飞")
        .description("自动把背包里的鞘翅换到胸甲槽、按跳键离地并张开鞘翅；**只要没在滑翔就自动再来一次**（落地、掉出滑翔、被服务端打回标志都会重起飞）。关掉则自己穿好鞘翅起飞，本模块只管滑翔之后的飞行。")
        .defaultValue(true)
        .build());

    private final Setting<Double> takeoffPitch = sgTakeoff.add(new DoubleSetting.Builder()
        .name("起飞仰角")
        .description("起飞时把视角摆成的俯仰角（MC 约定：负=抬头向上）。默认 -45：初始带前向推力的正常爬升角（fuyi ElytraFlight 实跑验证过的值）。")
        .defaultValue(-45.0).min(-89.0).max(0.0).sliderMin(-89.0).sliderMax(0.0)
        .visible(autoTakeoff::get)
        .build());

    private final Setting<Integer> takeoffTimeout = sgTakeoff.add(new IntSetting.Builder()
        .name("起飞超时(tick)")
        .description("这么多 tick 还没张开鞘翅就放弃（松开跳键、不再尝试）。默认 200 = 10 秒。")
        .defaultValue(200).min(20).max(1200).sliderMin(20).sliderMax(600)
        .visible(autoTakeoff::get)
        .build());

    /** 起飞组件（与开箱测试共用同一份实现；这里只是又一个使用者）。 */
    private final ElytraTakeoff takeoff = new ElytraTakeoff();

    /** 起飞状态变化只打一次（避免每 tick 刷屏）。 */
    private ElytraTakeoff.State lastTakeoffState = ElytraTakeoff.State.IDLE;

    // ---------------- 控制 ----------------

    private final Setting<FlightMode> flightMode = sg.add(new EnumSetting.Builder<FlightMode>()
        .name("飞行模式")
        .description("按键控制=按 WASD 算方向（W=朝当前朝向，A/D=侧移）；视角控制=脸朝哪飞哪，WASD 只当开关。")
        .defaultValue(FlightMode.CONTROL)
        .build());

    /**
     * ★自动放烟花（2.1.9，**默认开**）。
     *
     * <p><b>为什么把 2.1.7 的「推进方式」枚举删掉换成这个布尔量</b>：
     * <ol>
     *   <li>我 2.1.7 把枚举默认设成了 SFH 的默认值 {@code VOID}（注入速度），于是<b>开箱即不放烟花</b>；
     *       用户要的是"自动使用烟花"，默认就该是烟花；</li>
     *   <li>更致命的是：<b>Meteor 会把设置值写进 {@code config.nbt}</b>，改默认值<b>不会</b>改已保存的值 ——
     *       2.1.8 日志里 `已开启：… 推进=注入速度 …` 就是证据。换个新设置名（新键）才能让新默认值真正生效。</li>
     * </ol>
     *
     * <p>打开时（默认）：滑翔中<b>不注入伪造速度</b>，改为把视角摆到请求方向 + <b>真发烟花</b>，
     * 让服务端自己的原版鞘翅物理推进 —— 这就是 SFH {@code motionMode == FIRE_WORKS} 的做法，
     * 也是"kalama 端子能在严苛 AC 正常甲飞"的原因（伪造速度会被服务端每 tick 纠正）。
     * 关掉时退回旧的「注入速度」行为。
     *
     * <p>安全网：手上/快捷栏凑不出烟花时，<b>自动退回注入速度</b>，不会让你直接掉下去。
     */
    private final Setting<Boolean> autoFirework = sgFirework.add(new BoolSetting.Builder()
        .name("自动放烟花")
        .description("滑翔中自动消耗快捷栏里的烟花推进（合法、服务端不纠正）。手里没有任何烟花时自动退回「注入速度」，不会掉下去。默认开。")
        .defaultValue(true)
        .build());

    private final Setting<Integer> fireworkInterval = sgFirework.add(new IntSetting.Builder()
        .name("烟花间隔(tick)")
        .description("两枚烟花之间最少隔多少 tick（防浪费）。原版 1 级飞行烟花推进约 20 tick。")
        .defaultValue(10).min(1).max(200).sliderRange(1, 60)
        .visible(autoFirework::get)
        .build());

    private final Setting<Integer> fireworkExtraTicks = sgFirework.add(new IntSetting.Builder()
        .name("火箭有效额外tick")
        .description("SFH rocket-extra-effective-ticks：距上次烟花多少 tick 内仍算「火箭在推」。")
        .defaultValue(3).min(1).max(100).sliderRange(1, 60)
        .visible(autoFirework::get)
        .build());


    /**
     * ★2.1.12 照抄 SFH：`canFireworkControlMotion()` 为真（有存活火箭、或距上次烟花 ≤ extraTicks）时，
     * SFH 会把 `packetMotion` **重新打开** —— 也就是说 **FIRE_WORKS = 注入控速 + 烟花推进同时进行**，
     * 不是"二选一"（我 2.1.7~2.1.11 做成二选一 → 火箭间歇期完全没人控速，所以"上下都不行"）。
     * 注意：本设置**必须用新名字**（「火箭推进期间补注入」的旧值 false 已被 Meteor 存进 config.nbt，改默认值无效）。
     */
    private final Setting<Boolean> rocketControlSync = sgFirework.add(new BoolSetting.Builder()
        .name("火箭期间同步控速")
        .description("有火箭在推的时候照常按 WASD 注入速度（SFH 的原样行为：烟花给推力、注入给操控）。默认开；关掉=纯原版烟花飞行。")
        .defaultValue(true)
        .visible(autoFirework::get)
        .build());

    /**
     * ★2.1.15 悬停时也放烟花（用户要求："自动放烟花就是可以实现维持完全不动的"）。
     *
     * <p><b>为什么"边悬停边放烟花"反而能纹丝不动</b>（这是 SFH 的原样机制，不是我编的）：
     * <ol>
     *   <li>{@code ElytraFlight.java:280-297} FIRE_WORKS 先 {@code packetMotion = false; shouldCheckRocket = true;}
     *       —— 默认"只放烟花、不注入"；</li>
     *   <li>紧接着 {@code if (canFireworkControlMotion()) packetMotion = true;} —— <b>火箭在烧的这段时间把注入重新打开</b>；
     *       {@code ElytraExtra.java:1697} {@code canFireworkControlMotion() = anyAliveRocket() || 距上次烟花 ≤ extraTicks}
     *       （正是本模块的 {@code 火箭有效额外tick}）；</li>
     *   <li>{@code ElytraFlight.java:415-427} 注入就是一句 {@code mc.player.setVelocity(realVector)}，排在
     *       "服务端把烟花推力推回来"之后 —— <b>每 tick 覆盖掉烟花给的那份速度</b>；</li>
     *   <li>{@code ElytraFlight.java:440-442} 烟花用玩家当前 pitch/yaw 发。</li>
     * </ol>
     * 也就是说：烟花负责"给服务端一个合法的推进理由"，注入负责"把这份推进按我们的要求改写"。
     * 悬停时 {@code realVector = (0,0,0)} → 每 tick 注入零 + 取消 travel → 服务端看着你顶着火箭一动不动，
     * 位置校正一次都不发（实测 2.1.14 悬停段 {@code 位置校正=58} 恒定不涨）。
     *
     * <p><b>和 SFH 的差别</b>：SFH 的悬停分支（{@code :361-383}）三处都写了 {@code shouldCheckRocket = false}，
     * 即它悬停时不补新火箭，只靠"已经烧着的那枚"撑过 {@code extraTicks}。本设置把这个限制去掉：
     * 悬停照常按间隔补烟花。关掉即回到 SFH 原样。
     */
    private final Setting<Boolean> hoverFirework = sgFirework.add(new BoolSetting.Builder()
        .name("悬停时放烟花")
        .description("悬停（不按方向键）时也照常补烟花：烟花给服务端推进理由，注入把推力改写成零 → 顶着火箭原地不动。默认开；关掉=SFH 原样（悬停只靠已烧着的那枚）。")
        .defaultValue(true)
        .visible(autoFirework::get)
        .build());

    private final Setting<Boolean> fireworkAutoSwap = sgFirework.add(new BoolSetting.Builder()
        .name("自动切换到烟花")
        .description("主手/副手没有烟花时，从快捷栏自动切到有烟花的那一格。")
        .defaultValue(true)
        .visible(autoFirework::get)
        .build());

    private final Setting<Double> motionAmount = sg.add(new DoubleSetting.Builder()
        .name("速度量程")
        .description("每 tick 的飞行速度（格/tick）。1.0 ≈ 20 格/秒，接近原版鞘翅巡航；原版 SlimefunHelper 默认 0.05 是给它的「允许盒放大」路径用的，单开本模块会慢到几乎不动。范围 0.05–8。")
        .defaultValue(1.0).min(0.05).max(8.0).sliderMin(0.05).sliderMax(3.0)
        .build());

    private final Setting<Double> motionLerpArgument = sg.add(new DoubleSetting.Builder()
        .name("起步平滑")
        .description("1.0=不平滑（瞬间到量程）；小于 1 时本 tick 速度向上一 tick 过渡，消掉起飞/转向瞬间的方向跳变（反作弊最敏感的就是速度突变）。范围 0–1。")
        .defaultValue(1.0).min(0.0).max(1.0).sliderMin(0.0).sliderMax(1.0)
        .build());

    private final Setting<Boolean> horizontalNoGravity = sg.add(new BoolSetting.Builder()
        .name("水平无重力")
        .description("接近水平飞行且不在地面时，本 tick 临时关掉重力；服务端发送的位置/速度校正仍会完整接受。")
        .defaultValue(true)
        .build());

    private final Setting<Double> pullupAngle = sg.add(new DoubleSetting.Builder()
        .name("爬升角")
        .description("水平前进 + 跳跃时的向上角度（度）。默认 45。设 0 = 不接管，用按键向量的原始角度（只按 W+跳跃时原版就是 45°）。")
        .defaultValue(45.0).min(0.0).max(89.0).sliderMin(0.0).sliderMax(89.0)
        .build());

    private final Setting<Double> downwardAngle = sg.add(new DoubleSetting.Builder()
        .name("俯冲角")
        .description("水平前进 + 潜行时的向下角度（度）。默认 45。设 0 = 不接管。")
        .defaultValue(45.0).min(0.0).max(89.0).sliderMin(0.0).sliderMax(89.0)
        .build());

    // ---------------- 悬停 ----------------

    private final Setting<Boolean> autoHover = sg.add(new BoolSetting.Builder()
        .name("无输入悬停")
        .description("不按任何方向键时原地悬停（速度归零 + 位置不回传），而不是被重力拖着往下掉。")
        .defaultValue(true)
        .build());

    private final Setting<HoverMode> hoverMode = sg.add(new EnumSetting.Builder<HoverMode>()
        .name("悬停方式")
        .description("静默悬停=发包前把坐标回滚到锚点，服务端收到的包全都「没有位移」（推荐）；速度归零=只把速度写 0，位置照常同步（服务端会看到你「原地不动地滑翔」）。")
        .defaultValue(HoverMode.SILENT)
        .visible(() -> autoHover.get())
        .build());

    /**
     * ★悬停时取消 travel（2.1.4，照抄 SlimefunHelper {@code FloatingUtils.applyBeforeTravelTick} 的 {@code cancel()}）。
     *
     * <p>为什么这才是悬停守不住高度的关键：只回滚坐标时，原版 {@code travel} <b>照常跑完</b>——
     * 滑翔物理每 tick 都在把人往下推、速度在涨，服务端自己也在跑同一套模拟；两边的"应该在哪"
     * 越差越多，服务端就用 {@code PlayerPositionLookS2CPacket} 把人纠正下来（实测 Δy 恒为负）。
     * SFH 的做法是<b>把 travel 整个取消</b>：这一 tick 不产生任何位移，速度也不积累，
     * 本地与服务端完全不产生分歧 —— 再叠加坐标回滚，服务端眼里你就是纹丝不动。
     */
    private final Setting<Boolean> cancelTravelOnHover = sg.add(new BoolSetting.Builder()
        .name("悬停取消移动")
        .description("悬停时直接取消本 tick 的原版 travel（SlimefunHelper FloatingUtils 的做法）。关掉则只做坐标回滚，滑翔物理仍会把人往下拽。")
        .defaultValue(true)
        .visible(() -> autoHover.get())
        .build());

    /**
     * ★悬停假装着地（2.1.6，照抄 SFH {@code FloatingUtils} 的 {@code on-ground-float}）。
     *
     * <p>悬停时把 {@code onGround} 谎报成 true，并手发一个只带朝向+onGround 的
     * {@code PlayerMoveC2SPacket.LookAndOnGround}（<b>不含坐标</b>）。目的：让服务端以为你站在地上
     * → 服务端自己的鞘翅滑翔模拟对你失效 → 不再按它的模拟把你往前下方推。
     * SFH 里这个开关默认是关的，所以这里也默认关；若"取消移动"后仍被推着漂，就打开它。
     */
    private final Setting<Boolean> hoverOnGroundFloat = sg.add(new BoolSetting.Builder()
        .name("悬停假装着地")
        .description("悬停时谎报 onGround=true（只发朝向包、不发坐标包），让服务端停掉它的滑翔模拟。SFH 默认关；被推着漂时打开。")
        .defaultValue(false)
        .visible(() -> autoHover.get())
        .build());

    // ---------------- 杂项 ----------------

    private final Setting<Boolean> autoFly = sg.add(new BoolSetting.Builder()
        .name("无输入续航")
        .description("不按方向键时沿「当前视角方向」继续飞，而不是停下来悬停。优先级高于「无输入悬停」。")
        .defaultValue(false)
        .build());

    private final Setting<Boolean> debug = sg.add(new BoolSetting.Builder()
        .name("调试信息")
        .description("每 20 tick 在聊天栏打印一次当前状态（模式/请求向量/是否悬停）。仅本地提示。")
        .defaultValue(false)
        .build());

    /**
     * ★详细日志（2.0.327）：把状态写进 {@code latest.log}（{@code [STDOUT]}），而不是只发聊天栏。
     *
     * <p>为什么必须加：本模块原先唯一的输出是上面的「调试信息」，走 Meteor 聊天栏 ——
     * 在 {@code latest.log} 里最多只以 `[Meteor] …` 聊天行出现，而且默认关闭。
     * 于是"开了模块却看不出它在干什么"，也没法事后对着日志诊断。
     * 现在默认开：每 {@link #LOG_INTERVAL} tick 打一行完整状态，悬停进出、位置回滚、无重力、
     * 未滑翔等原因各打事件行。
     */
    private final Setting<Boolean> logDetail = sg.add(new BoolSetting.Builder()
        .name("详细日志")
        .description("每 10 tick 往 latest.log 写一行状态（位置/速度/滑翔/悬停/锚点/回滚次数），并记录悬停进出、未滑翔等原因。默认开，方便事后诊断。")
        .defaultValue(true)
        .build());

    // ---------------- 运行时状态（全部只在本模块内用） ----------------

    /** 上一 tick 实际注入的速度，供「起步平滑」用。 */
    private Vec3d lastVelocity = null;

    /** 本 tick 是否临时改过 noGravity（配合 {@link #noGravityPrev} 做还原）。 */
    private boolean noGravitySet = false;
    private boolean noGravityPrev = false;

    /** 本 tick 是否处于悬停。 */
    private boolean hovering = false;

    /** 悬停锚点：进入悬停那一刻的坐标，发包前回滚到这里。 */
    private Vec3d hoverAnchor = null;

    /** 位置回滚用：发包前存下真实坐标，发完包还原回去。 */
    private Vec3d rollbackRestorePos = null;

    /** 调试打印节流。 */
    private int debugTicks = 0;

    // ---------------- ★2.0.327 日志状态 ----------------
    /** 日志标签（统一前缀，方便 grep）。 */
    private static final String TAG = "[鞘翅控制]";
    /** 详细日志的状态行间隔（tick）。 */
    private static final int LOG_INTERVAL = 10;
    private int logTicks = 0;
    /** 位置回滚累计次数（静默悬停"生效了多少 tick"）。 */
    private int rollbackCount = 0;
    /** 上一 tick 的悬停/滑翔状态，用于打状态切换事件。 */
    private boolean wasHovering = false;
    private boolean wasGliding = false;
    /** 本会话是否打过"未滑翔"的原因行（避免刷屏，只打一次/每次上滑翔后重置）。 */
    private boolean loggedNotGliding = false;

    // ==================================================================
    // ★2.3.31 关闭时的"压住"阶段（用户要求）
    // ==================================================================

    /**
     * 用户原话（2.3.31）："鞘翅控制功能关闭时，不是立即解除控制，而是在已经消耗的烟花时间内保持静止。"
     *
     * <p><b>为什么要挂一个临时订阅者</b>：Meteor 的 {@code Module.toggle()} 在调用 {@link #onDeactivate()}
     * <b>之前</b>就已经 {@code EVENT_BUS.unsubscribe(this)}（Meteor 源码 {@code Module.java} 第 100 行），
     * 也就是说"模块关了"= 本类的 {@code @EventHandler} 一个都不会再被调用。想"关了还继续压住不动"
     * 只能另挂一个订阅者；它<b>只做转发</b>（{@code TickEvent.Pre} → {@link #holdTick()}，
     * {@code TravelEvent} → {@link #onTravel}，同一条律，不复制任何控制逻辑），压住一结束立刻退订。
     */
    private final Object releaseBridge = new Object() {
        @EventHandler
        private void onBridgeTick(TickEvent.Pre event) {
            if (releasePending) holdTick();
        }

        @EventHandler
        private void onBridgeTravel(TravelEvent event) {
            if (releasePending) ElytraControl.this.onTravel(event);
        }
    };

    /** true = 模块已关、但自己名下的烟花还在烧 → 暂不撒手，原地压住不动。 */
    private boolean releasePending = false;
    /** 压住用的转发订阅者当前是否已挂（只用来保证 subscribe/unsubscribe 严格配对）。 */
    private boolean releaseBridgeSubscribed = false;
    /** 压住的剩余 tick（兜底，防"烟花实体没被清掉"把人永久冻住）。 */
    private int releaseHoldTicks = 0;
    private static final int RELEASE_HOLD_MAX = 200;
    /** 最近一次自己发的烟花**预期烧完的时刻**（player.age 坐标；原版 lifetime = 10*(1+等级)+随机 0~12）。 */
    private int lastFireworkEndAge = Integer.MIN_VALUE;

    private void log(String fmt, Object... args) {
        if (!logDetail.get()) {
            return;
        }
        System.out.println(TAG + " " + String.format(fmt, args));
    }

    // ==================================================================
    // ★2.1.5 移位归因遥测：把"这一 tick 到底是谁在移动玩家"钉死
    // ==================================================================

    /**
     * 为什么要这个：2.1.4 的日志里，悬停段 {@code 注入=(0,0,0) 速度=(0,0,0) 无重力=true} 且每 tick 都在
     * 回滚坐标，可<b>真实坐标仍在漂</b>（y 每 5 tick 掉 0.28、z 每 5 tick 前进 0.8）。
     * 光看注入值无法区分两种完全不同的原因：
     * <ul>
     *   <li><b>客户端物理还在跑</b>（比如 {@code travel} 其实没被取消）→ 该继续修客户端；</li>
     *   <li><b>服务端在推我们</b>（位置校正/速度校正包）→ 客户端怎么改都没用，必须改策略。</li>
     * </ul>
     * 于是记录三样东西，一次实跑就能判定：
     * <ol>
     *   <li>{@link #travelCancelCount}：悬停时"取消 travel"实际发出去了多少次（证明改动生效）；</li>
     *   <li>{@link #lastTickMove}：<b>每个 tick 真实坐标实际移动了多少</b>（用 {@code player.age}
     *       保证一 tick 只算一次，不受 mixin 重复 post 影响）；</li>
     *   <li>{@link #posCorrCount}/{@link #velCorrCount}：服务端发来的
     *       {@code PlayerPositionLookS2CPacket} / 自身 {@code EntityVelocityUpdateS2CPacket} 次数与增量。</li>
     * </ol>
     * 判据：取消 travel 的次数在涨、而"本 tick 位移"仍非零 → 位移只可能来自服务端；
     * 若同一 tick 里还收到位置/速度校正包，则是铁证。
     */
    private int travelCancelCount = 0;
    /** 是否正在谎报 onGround（SFH 的 lastUsingOnGroundDeceive）。 */
    private boolean onGroundDeceived = false;
    /** 上一次成功发烟花时的 player.age（-1 = 本次开启还没发过）。 */
    private int lastFireworkTick = Integer.MIN_VALUE;
    /** 没烟花只提醒一次。 */
    private boolean loggedNoFirework = false;
    /** 临时切槽前记住的原槽（-1 = 没切过），发完烟花要换回。 */
    private int oldSelectedSlot = -1;
    /** ★2.1.11 静默转头：本 tick 是否已把头转向目标方向等待还原（= SFH 的 resetRot 标记）。 */
    private boolean rotationSnapped = false;
    private float snapOrigYaw = 0f;
    private float snapOrigPitch = 0f;
    private int posCorrCount = 0;
    private int velCorrCount = 0;
    private int lastMoveAge = -1;
    private Vec3d lastMovePos = null;
    private Vec3d lastTickMove = Vec3d.ZERO;
    private double lastCorrDx, lastCorrDy, lastCorrDz;
    private double lastCorrVx, lastCorrVy, lastCorrVz;
    private int lastCorrAge = -1;

    @EventHandler
    private void onPacketReceive(PacketEvent.Receive event) {
        // 即使详细日志关闭，也必须消费服务端权威校正来重置本地预测链。
        if (!isActive() || mc.player == null) {
            return;
        }
        Packet<?> p = event.packet;
        if (p instanceof PlayerPositionLookS2CPacket pos) {
            Vec3d here = DV.of(McApi.class).getEntityPos(mc.player);
            Vec3d target = pos.change().position();
            boolean relative = pos.relatives().contains(PositionFlag.DELTA_X)
                || pos.relatives().contains(PositionFlag.DELTA_Y)
                || pos.relatives().contains(PositionFlag.DELTA_Z);
            lastCorrDx = target.x - here.x;
            lastCorrDy = target.y - here.y;
            lastCorrDz = target.z - here.z;
            lastCorrAge = mc.player.age;
            posCorrCount++;
            lastVelocity = null;
            hoverAnchor = null;
            double dist = Math.sqrt(lastCorrDx * lastCorrDx + lastCorrDy * lastCorrDy + lastCorrDz * lastCorrDz);
            if (dist > 0.5 || posCorrCount <= 5 || posCorrCount % 20 == 0) {
                log("★位置校正 #%d Δ=(%.2f,%.2f,%.2f) |Δ|=%.2f %s 滑翔=%b 悬停=%b 取消travel=%d",
                    posCorrCount, lastCorrDx, lastCorrDy, lastCorrDz, dist,
                    relative ? "相对量" : "绝对坐标", mc.player.isGliding(), hovering, travelCancelCount);
            }
        } else if (p instanceof EntityVelocityUpdateS2CPacket vel && vel.getEntityId() == mc.player.getId()) {
            Vec3d velVec = DV.of(McApi.class).getPacketVelocity(vel);
            lastCorrVx = velVec.x;
            lastCorrVy = velVec.y;
            lastCorrVz = velVec.z;
            lastCorrAge = mc.player.age;
            velCorrCount++;
            lastVelocity = new Vec3d(lastCorrVx, lastCorrVy, lastCorrVz);
            if (velCorrCount <= 5 || velCorrCount % 20 == 0) {
                log("★速度校正 #%d v=(%.3f,%.3f,%.3f) 滑翔=%b 悬停=%b 取消travel=%d",
                    velCorrCount, lastCorrVx, lastCorrVy, lastCorrVz,
                    mc.player.isGliding(), hovering, travelCancelCount);
            }
        }
    }

    public ElytraControl() {
        super(Addon.CATEGORY, "鞘翅控制",
            "纯鞘翅飞行控制：开启即自动穿鞘翅起飞，之后平飞、悬停、爬升/俯冲。速度快慢只由 travel 之前的一次速度注入决定，其余交给原版物理。");
    }

    @Override
    public void onActivate() {
        resetState();
        // ★2.3.31：重新开启时先取消上一轮可能还挂着的"压住"阶段（否则两个订阅者会同 tick 各跑一遍律）
        if (releasePending) {
            releasePending = false;
            releaseHoldTicks = 0;
            unsubscribeReleaseBridge();
        }
        // ★2026-09-24：打开即自动张鞘翅起飞（用户要求）。真正的按键/换装动作在 TickEvent.Pre 里做
        //   —— onActivate 是按键线程调用的，这里只"上膛"。
        if (autoTakeoff.get()) {
            takeoff.enabled = true;
            takeoff.pitch = takeoffPitch.get().floatValue();
            takeoff.maxTicks = takeoffTimeout.get();
            takeoff.arm();
            lastTakeoffState = ElytraTakeoff.State.IDLE;
        }
        System.out.println(TAG + " 已开启：模式=" + flightMode.get() + " 量程=" + motionAmount.get()
            + " 悬停=" + (autoHover.get() ? hoverMode.get().toString() : "关")
            + " 推进=" + (autoFirework.get() ? "自动放烟花" : "注入速度")
            + " 水平无重力=" + horizontalNoGravity.get() + " 开启即起飞=" + autoTakeoff.get()
            + " 详细日志=" + logDetail.get());
        if (debug.get()) {
            info(autoTakeoff.get()
                ? "§b[fuyi-鞘翅控制] 已开启：正在自动穿鞘翅起飞（起跳后自动张开）。起飞后 WASD 平飞，松开全部方向键即悬停。"
                : "§b[fuyi-鞘翅控制] 已开启。穿好鞘翅起飞后即可用 WASD 平飞，松开全部方向键即悬停。");
        }
    }

    @Override
    public void onDeactivate() {
        takeoff.disarm(mc.player);
        if (rotationSnapped && mc.player != null) { mc.player.setYaw(snapOrigYaw); mc.player.setPitch(snapOrigPitch); rotationSnapped = false; }
        System.out.println(TAG + " 已关闭：位置回滚累计 " + rollbackCount + " tick、取消travel " + travelCancelCount
            + " tick、服务端位置校正 " + posCorrCount + " 次、速度校正 " + velCorrCount + " 次");
        restoreNoGravity();
        // ★2.3.7（用户："为什么关闭功能了这些东西还是不关闭？！"）：**硬归位**。
        //   原来只按自己那份记账还原（`noGravityPrev`），而"悬停 = 取消 travel"时 travel 尾的还原点
        //   根本不会执行（mixin 里补的那次还错写成 PRE），再加上多实例（鞘翅控制 + 开箱测试/古城的律）
        //   在同一个 tick 里都设 noGravity，`noGravityPrev` 会被对方写成 true → 关闭后 noGravity 留在身上
        //   （人浮空、WASD 几乎不动、服务端位置校正 Δy 全负）。原版玩家正常不会有 noGravity，直接清掉。
        //
        // ★2.3.31（用户："关闭时不是立即解除控制，而是在已经消耗的烟花时间内保持静止"）：
        //   上面这些收尾动作**全部推迟**到"自己名下的烟花烧完"之后（见 beginDeferredReleaseIfBurning）。
        if (beginDeferredReleaseIfBurning()) return;
        finishRelease();
    }

    /**
     * 关闭时：自己名下还有烟花在烧 → 进入"压住"阶段（原地静止）并返回 true。
     * 判据用两样：① 世界上还有归属自己的烟花实体（最忠实）；② 距上次发射还在"预期烧完时刻"之内。
     */
    private boolean beginDeferredReleaseIfBurning() {
        if (mc.player == null || mc.world == null) return false;
        if (mc.player.isOnGround()) return false;      // 已经落地：没有"保持静止"的意义，直接按老流程收尾
        if (!isFireworkStillBurning()) return false;
        releasePending = true;
        releaseHoldTicks = RELEASE_HOLD_MAX;
        subscribeReleaseBridge();
        System.out.println(TAG + " 已关闭：但自己名下的烟花还在烧 → 先原地压住不动，等它烧完再解除控制"
            + "（最多 " + RELEASE_HOLD_MAX + " tick；期间不接受任何输入）");
        return true;
    }

    /** 挂/摘"压住"转发订阅者 —— 严格配对（否则未订阅时去 unsubscribe 是未定义行为）。 */
    private void subscribeReleaseBridge() {
        if (releaseBridgeSubscribed) return;
        meteordevelopment.meteorclient.MeteorClient.EVENT_BUS.subscribe(releaseBridge);
        releaseBridgeSubscribed = true;
    }

    private void unsubscribeReleaseBridge() {
        if (!releaseBridgeSubscribed) return;
        meteordevelopment.meteorclient.MeteorClient.EVENT_BUS.unsubscribe(releaseBridge);
        releaseBridgeSubscribed = false;
    }

    /** 还在烧吗：自己名下有存活烟花实体，或距上次发射还没到"预期烧完时刻"。 */
    private boolean isFireworkStillBurning() {
        if (mc.player == null) return false;
        if (fuyi.modid.flight.FireworkUse.hasOwnedFireworkEntity()) return true;
        return lastFireworkEndAge != Integer.MIN_VALUE && mc.player.age < lastFireworkEndAge;
    }

    /** "压住"阶段的每 tick 驱动（由 releaseBridge 转发，模块此时已不是 active）。 */
    private void holdTick() {
        if (mc.player == null || mc.world == null || !releasePending) { finishRelease(); return; }
        if (releaseHoldTicks > 0) releaseHoldTicks--;
        boolean burning = isFireworkStillBurning();
        boolean landed = mc.player.isOnGround();
        if (!burning || landed || releaseHoldTicks <= 0) {
            System.out.println(TAG + " 压住结束（" + (!burning ? "烟花已烧完" : landed ? "已落地" : "到达上限")
                + "）→ 解除控制 位置=" + String.format("%.2f,%.2f,%.2f",
                    mc.player.getX(), mc.player.getY(), mc.player.getZ()));
            finishRelease();
        }
    }

    /** 真正解除控制（原 onDeactivate 的收尾；"压住"阶段结束时也走这里）。 */
    private void finishRelease() {
        releasePending = false;
        releaseHoldTicks = 0;
        lastFireworkEndAge = Integer.MIN_VALUE;
        unsubscribeReleaseBridge();
        restoreNoGravity();
        if (mc.player != null) mc.player.setNoGravity(false);
        restoreRolledBackPosition();
        resetState();
    }

    /**
     * ★2026-09-24 自动起飞驱动（用户要求："打开功能就立即自动张开鞘翅起飞"）。
     *
     * <p>为什么必须挂在 {@link TickEvent.Pre} 而不是 {@link #onTravel}：起跳要
     * {@code mc.options.jumpKey.setPressed(true)}，这一句必须赶在<b>本 tick 读输入之前</b>；
     * travel 事件发生在玩家 tick 内部，那时输入早就读完了（会白等一 tick）。
     * 换装包与 START_FALL_FLYING 也在同一处按相位发（见 {@link ElytraTakeoff}）。
     */
    @EventHandler
    private void onTick(TickEvent.Pre event) {
        if (!isActive() || mc.player == null) {
            return;
        }
        if (!autoTakeoff.get()) {
            return;
        }
        // ★2026-10-27 修复1（用户）：「古城飞行」自带一份 ElytraTakeoff，与这里抢同一个全局 jumpKey
        //   → 现场「只跳跃不起飞」。古城飞行 active 时，本模块的自动起飞**完全交还**给它，
        //   不再上膛/驱动 jumpKey，避免两份 ElytraTakeoff 把跳键在 true/false 间来回拉扯。
        AncientCityFly ancientCityFly = Modules.get().get(AncientCityFly.class);
        if (ancientCityFly != null && ancientCityFly.isActive()) {
            return;
        }
        // ★★2026-09-24（用户要求，我上一版擅自定成"每次开启只起一次"是错的）：
        //   **只要没在滑翔就自动再起飞** —— 落地、撞墙掉出滑翔、被服务端打回滑翔标志，都立刻重来。
        //   ★只在**站在地面**时才上膛：不然别人（开箱测试的"关鞘自然掉落"）有意在半空放你下去时，
        //   本模块会中途把你重新拉起来滑翔 —— 实测 latest.log 10:54:22~24 就是这样把竖直掉落
        //   变成"斜着飘 4.117 格"的。
        //   没鞘翅也绝不上膛（否则会原地跳个没完）。
        if (!mc.player.isGliding() && !takeoff.isArmed()
            && mc.player.isOnGround() && ElytraTakeoff.hasElytra(mc.player)) {
            takeoff.arm();
        }
        ElytraTakeoff.State st = takeoff.tick(mc.player);
        if (st == ElytraTakeoff.State.NO_ELYTRA && lastTakeoffState != ElytraTakeoff.State.NO_ELYTRA) {
            info("§c[fuyi-鞘翅控制] 身上没有鞘翅 → 不自动起飞。把鞘翅放进背包/副手即可。");
        }
        if (st != lastTakeoffState) {
            lastTakeoffState = st;
            switch (st) {
                case GROUND -> log("起飞：在地面按住跳键离地（胸槽=%s）",
                    mc.player.getEquippedStack(net.minecraft.entity.EquipmentSlot.CHEST).getItem());
                case WATER -> log("起飞：在水中，按跳键上浮，出水后才张鞘翅");
                case NO_ELYTRA -> log("起飞：身上/背包/副手都没有鞘翅 → 不自动起飞（也不按跳键）");
                case AIR_EQUIP -> log("起飞：已离地，等鞘翅换装被服务端确认（胸槽=%s）",
                    mc.player.getEquippedStack(net.minecraft.entity.EquipmentSlot.CHEST).getItem());
                case AIR_JUMP -> log("起飞：已离地且鞘翅已穿，等一个「向上跳」的窗口再发 START（vy=%.3f）",
                    mc.player.getVelocity().y);
                case SENT -> log("起飞：START 已发（含 SFH 的 pre/post PlayerInput），等服务端回滑翔标志");
                case STARTED -> log("起飞完成：鞘翅已张开，鞘翅律接管");
                case FAILED -> log("起飞失败：%s", takeoff.failReason());
                default -> { }
            }
        }
    }

    private void resetState() {
        lastVelocity = null;
        hovering = false;
        hoverAnchor = null;
        rollbackRestorePos = null;
        debugTicks = 0;
        logTicks = 0;
        rollbackCount = 0;
        wasHovering = false;
        wasGliding = false;
        loggedNotGliding = false;
        travelCancelCount = 0;
        posCorrCount = 0;
        velCorrCount = 0;
        lastMoveAge = -1;
        lastMovePos = null;
        lastTickMove = Vec3d.ZERO;
        lastCorrAge = -1;
    }

    /**
     * 路线层唯一入口。古城/开箱只提交方向、速度和任务状态，
     * 真正的速度、无重力、烟花、静默转头和悬停全部走本类 {@link #onTravel}。
     */
    public RouteResult driveRouteTravel(
        TravelEvent event,
        float yaw,
        float pitch,
        double speed,
        boolean hover,
        boolean suppressFirework,
        boolean altitudeAssist,
        double altitudeTargetY,
        String caller,
        double waypointDistance
    ) {
        Vec3d targetDirection = hover || speed <= 1.0E-6
            ? Vec3d.ZERO
            : rotationVector(yaw, pitch);
        Vec3d commandMotion = targetDirection;
        Vec3d commandLook = Vec3d.ZERO;
        boolean commandHover = hover;
        boolean transition = false;

        if (targetDirection.lengthSquared() < 1.0E-8) {
            routeHandoffTicks = 0;
            routeHandoffDirection = null;
            routeLastDirection = Vec3d.ZERO;
        } else {
            float targetYaw = rotationToYaw(targetDirection);
            float targetPitch = rotationToPitch(targetDirection);
            double turn = routeLastDirection.lengthSquared() < 1.0E-8
                ? 180.0
                : angleDegrees(routeLastDirection, targetDirection);

            if (routeHandoffTicks > 0) {
                transition = true;
            } else if (turn > ROUTE_TURN_THRESHOLD_DEG) {
                routeHandoffDirection = routeLastDirection.lengthSquared() < 1.0E-8
                    ? (mc.player == null
                        ? rotationVector(0.0f, 0.0f)
                        : mc.player.getRotationVector().normalize())
                    : routeLastDirection;
                routeHandoffYaw = rotationToYaw(routeHandoffDirection);
                routeHandoffPitch = rotationToPitch(routeHandoffDirection);
                routeHandoffTicks = ROUTE_HANDOFF_MAX_TICKS;
                transition = true;
                if (!routeHandoffLogged) {
                    routeHandoffLogged = true;
                    System.out.println(String.format(
                        "[鞘翅控制] 路线姿态交接：from=(%.1f,%.1f) to=(%.1f,%.1f) "
                            + "转向=%.1f caller=%s",
                        routeHandoffYaw, routeHandoffPitch, targetYaw, targetPitch,
                        turn, caller
                    ));
                }
            }

            if (transition) {
                commandHover = true;
                commandMotion = Vec3d.ZERO;
                float yawDelta = MathHelper.wrapDegrees(targetYaw - routeHandoffYaw);
                routeHandoffYaw = MathHelper.wrapDegrees(routeHandoffYaw + MathHelper.clamp(
                    yawDelta, -ROUTE_MAX_YAW_STEP, ROUTE_MAX_YAW_STEP
                ));
                float pitchDelta = targetPitch - routeHandoffPitch;
                routeHandoffPitch += MathHelper.clamp(
                    pitchDelta, -ROUTE_MAX_PITCH_STEP, ROUTE_MAX_PITCH_STEP
                );
                routeHandoffDirection = rotationVector(routeHandoffYaw, routeHandoffPitch);
                commandLook = routeHandoffDirection;
                routeHandoffTicks--;

                if (angleDegrees(routeHandoffDirection, targetDirection) <= 0.1
                    || routeHandoffTicks <= 0) {
                    routeHandoffDirection = targetDirection;
                    routeHandoffYaw = targetYaw;
                    routeHandoffPitch = targetPitch;
                    routeHandoffTicks = 0;
                    routeLastDirection = targetDirection;
                }
            } else {
                routeLastDirection = targetDirection;
                routeHandoffLogged = false;
            }
        }

        activeRouteCommand = new RouteCommand(
            commandMotion,
            commandLook,
            transition ? 0.0 : Math.max(0.0, speed),
            commandHover,
            transition,
            suppressFirework,
            altitudeAssist,
            altitudeTargetY,
            caller == null ? "route" : caller,
            waypointDistance
        );
        lastRouteResult = null;
        try {
            onTravel(event);
        } finally {
            activeRouteCommand = null;
        }
        if (lastRouteResult == null) {
            return new RouteResult(targetDirection, Vec3d.ZERO, commandHover, false, false);
        }
        return new RouteResult(
            targetDirection,
            lastRouteResult.injected(),
            lastRouteResult.hovering(),
            lastRouteResult.cancelled(),
            lastRouteResult.fireworkLaunched()
        );
    }

    /** 路线模式的位置校正：丢弃旧平滑速度链。 */
    public void acceptRoutePositionCorrection() {
        lastVelocity = null;
        hoverAnchor = null;
        if (!isActive()) {
            posCorrCount++;
        }
    }

    /** 路线模式的速度校正：下一拍从服务端权威速度继续。 */
    public void acceptRouteVelocity(Vec3d velocity) {
        lastVelocity = velocity;
        if (!isActive()) {
            velCorrCount++;
        }
    }

    /** 移动包发出后还原路线模式下的静默转头。 */
    public void restoreRouteRotation() {
        if (rotationSnapped && mc.player != null) {
            mc.player.setYaw(snapOrigYaw);
            mc.player.setPitch(snapOrigPitch);
            rotationSnapped = false;
        }
    }

    public void restoreRouteNoGravity() {
        restoreNoGravity();
    }

    public void resetRouteDriveState() {
        if (isActive()) {
            return;
        }
        restoreRouteRotation();
        restoreNoGravity();
        activeRouteCommand = null;
        lastRouteResult = null;
        routeLastDirection = Vec3d.ZERO;
        routeHandoffDirection = null;
        routeHandoffTicks = 0;
        routeHandoffLogged = false;
        resetState();
    }

    private static Vec3d rotationVector(float yaw, float pitch) {
        double radYaw = Math.toRadians(yaw);
        double radPitch = Math.toRadians(pitch);
        double cosPitch = Math.cos(radPitch);
        return new Vec3d(
            -Math.sin(radYaw) * cosPitch,
            -Math.sin(radPitch),
            Math.cos(radYaw) * cosPitch
        );
    }

    private static float rotationToPitch(Vec3d direction) {
        double horizontal = Math.sqrt(
            direction.x * direction.x + direction.z * direction.z
        );
        return (float) -Math.toDegrees(Math.atan2(direction.y, horizontal));
    }

    private static float rotationToYaw(Vec3d direction) {
        return (float) Math.toDegrees(Math.atan2(-direction.x, direction.z));
    }

    private static double angleDegrees(Vec3d a, Vec3d b) {
        double lengthA = a.length();
        double lengthB = b.length();
        if (lengthA < 1.0E-8 || lengthB < 1.0E-8) {
            return 0.0;
        }
        double dot = MathHelper.clamp(a.dotProduct(b) / (lengthA * lengthB), -1.0, 1.0);
        return Math.toDegrees(Math.acos(dot));
    }

    // ==================================================================
    // 主控制律：原版 travel 之前注入速度 / 之后还原 noGravity
    // ==================================================================

    @EventHandler
    private void onTravel(TravelEvent event) {
        RouteCommand route = activeRouteCommand;
        // ★2.3.31：关闭后的"压住"阶段由 releaseBridge 转发进来 —— 此时 isActive() 已是 false，
        //   但这条律必须继续跑（否则关掉那一刻就直接撒手，用户要的是"等烟花烧完再静止解除"）。
        if (!isActive() && !releasePending && route == null) {
            lastRouteResult = null;
            return;
        }

        // POST = travel 已返回：只做还原，绝不再写速度。
        if (event.phase == TravelEvent.Phase.POST) {
            restoreNoGravity();
            return;
        }

        ClientPlayerEntity player = mc.player;
        if (player == null || mc.world == null) {
            lastRouteResult = null;
            return;
        }

        // ★2.1.5：每 tick 算一次「真实坐标实际移动了多少」。用 player.age 去重，
        //   这样即使 mixin 因为取消 travel 而重复 post，也不会把结果冲掉。
        if (player.age != lastMoveAge) {
            if (lastMovePos != null) {
                lastTickMove = DV.of(McApi.class).getEntityPos(player).subtract(lastMovePos);
            }
            lastMoveAge = player.age;
            lastMovePos = DV.of(McApi.class).getEntityPos(player);
        }

        // 注：原来的「落地自动关闭」已按用户要求删除 —— 它会在刚开启、人还站在地上时就把模块关掉
        // （2.1.3 日志 23:15:22 / 23:15:31：“已落地，自动关闭”，开一秒就没了）。落地后的处理交给用户。

        // 不在滑翔态就什么都不做：地面走路/跳跃保持原版手感。
        if (!DV.of(McApi.class).isGliding(player)) {
            lastVelocity = null;
            hovering = false;
            hoverAnchor = null;
            lastRouteResult = new RouteResult(Vec3d.ZERO, Vec3d.ZERO, false, false, false);
            if (wasGliding) {
                log("滑翔结束 → 停止接管（位置=(%.2f,%.2f,%.2f) onGround=%b）",
                    player.getX(), player.getY(), player.getZ(), player.isOnGround());
                wasGliding = false;
                loggedNotGliding = false;
            }
            // 每 40 tick 提醒一次"为什么没反应"（原先完全静默，用户以为模块坏了）
            if (!loggedNotGliding && ++logTicks % 40 == 0) {
                loggedNotGliding = true;
                log("未滑翔 → 不接管。位置=(%.2f,%.2f,%.2f) onGround=%b 胸槽=%s"
                        + "（本模块只在【已经在滑翔】时接管速度；先穿鞘翅跳起/起飞再开）",
                    player.getX(), player.getY(), player.getZ(), player.isOnGround(),
                    player.getEquippedStack(net.minecraft.entity.EquipmentSlot.CHEST).getItem());
            }
            return;
        }
        wasGliding = true;
        loggedNotGliding = false;

        // ---------- 1. 请求向量 ----------
        Vec3d input;
        Vec3d controlMotion;
        double amount;
        if (route != null) {
            input = route.lookMotion().lengthSquared() > 1.0E-8
                ? route.lookMotion()
                : route.motion();
            controlMotion = route.motion();
            amount = route.speed();
        } else {
            input = ElytraPhysics.readInput(mc.options);
            if (flightMode.get() == FlightMode.CONTROL) {
                // 平飞的来源：只按 WASD 时这里就是一条纯水平向量。
                controlMotion = ElytraPhysics.movementInputToVelocity(input, 1.0F, player.getYaw());
                if (input.horizontalLengthSquared() > 0.0) {
                    if (input.y > 0.0) {
                        controlMotion = ElytraPhysics.applyAngle(controlMotion, pullupAngle.get(), true);
                    } else if (input.y < 0.0) {
                        controlMotion = ElytraPhysics.applyAngle(controlMotion, downwardAngle.get(), false);
                    }
                }
            } else {
                // 视角控制：脸朝哪飞哪；跳跃/潜行在 Y 上叠加。没有任何输入时长度为 0 → 悬停。
                controlMotion = input.lengthSquared() > 1.0E-6
                    ? player.getRotationVector().add(0.0, input.y, 0.0)
                    : Vec3d.ZERO;
            }
            amount = motionAmount.get();
        }

        if (route == null && controlMotion.lengthSquared() < 1.0E-6 && autoFly.get()) {
            controlMotion = player.getRotationVector();
        }

        // ---------- 2. 归一化 + 量程（速度大小恒定，与按几个键无关） ----------
        Vec3d wayVector = controlMotion.normalize();
        Vec3d realVector = wayVector.multiply(amount);

        // ---------- 3. 起步平滑 ----------
        double lerpArg = motionLerpArgument.get();
        if (lerpArg != 1.0
            && lastVelocity != null
            && lastVelocity.lengthSquared() > 0.01 * amount * amount) {
            realVector = realVector.multiply(lerpArg).add(lastVelocity.multiply(1.0 - lerpArg));
            if (wayVector.lengthSquared() > 1.0E-6) {
                realVector = realVector.normalize().multiply(amount);
            }
        }

        // ---------- 4. 悬停判定 ----------
        // ★2.3.31："压住"阶段一律按悬停处理（不看输入、不看「自动悬停」设置）—— 用户要的就是
        //   "在已经消耗的烟花时间内保持静止"。
        hovering = releasePending
            ? !player.isOnGround()
            : ((route != null && route.hover()) || autoHover.get())
                && !player.isOnGround()
                && realVector.lengthSquared() < 1.0E-4;
        if (hovering) {
            realVector = Vec3d.ZERO;
            // ★2.1.6（照抄 SFH `EntityMovementStatus.restorePos()` 的语义）：
            //   锚点每 tick 刷新成「本 tick 开始时的位置」。SFH 恢复的是 tick 开始快照里那个 pos，
            //   也就是它【接受服务端上一 tick 把你放到的位置】，只阻止"客户端自己再动"。
            //   2.1.4/2.1.5 用的是"进入悬停那一刻冻结的锚点" → 每 tick 对服务端宣称"我在旧地方"，
            //   服务端按它自己的模拟纠正 → 人被推着漂（日志里每 5 tick 沉 0.28、还有 13 格跳变就是这个）。
            hoverAnchor = DV.of(McApi.class).getEntityPos(player);
        } else {
            hoverAnchor = null;
        }
        if (hovering != wasHovering) {
            wasHovering = hovering;
            if (hovering) {
                log("进入悬停：方式=%s 位置=(%.2f,%.2f,%.2f) 滑翔=%b",
                    hoverMode.get(), player.getX(), player.getY(), player.getZ(), player.isGliding());
            } else {
                log("退出悬停：请求=(%.2f,%.2f,%.2f) 位置=(%.2f,%.2f,%.2f)",
                    input.x, input.y, input.z, player.getX(), player.getY(), player.getZ());
            }
        }

        // 平滑用的"上一 tick 速度"记注入值：悬停时归零，下一次起步就是从 0 平滑加速。
        if (realVector.length() < 0.1 * amount) {
            lastVelocity = Vec3d.ZERO;
        } else {
            lastVelocity = realVector;
        }

        // ---------- 5. 水平无重力 ----------
        if (Math.abs(realVector.y) <= 0.01 && horizontalNoGravity.get() && !player.isOnGround()) {
            if (!noGravitySet) {
                noGravityPrev = player.hasNoGravity();
                noGravitySet = true;
            }
            player.setNoGravity(true);
        }

        // ---------- 5b. ★烟花推进（2.1.7，照抄 SFH `motionMode == FIRE_WORKS` 分支）----------
        // SFH 原码：FIRE_WORKS 时 `packetMotion = false; shouldCheckRocket = true;`
        //   → **不注入速度**，改成朝目标方向把玩家视角摆正 + 真发一枚烟花，
        //     由服务端自己的原版鞘翅物理完成加速（这就是 kalama 端子能在严苛 AC 上飞的原因：
        //     它用的是原版机制，服务端认；而注入速度是伪造，服务端每 tick 都要纠正 —— 见 2.1.6 遥测
        //     "位置校正 299 次 / 速度校正 299 次，Δy 恒为负"）。
        // 另外 `canFireworkControlMotion()`（有存活火箭 或 距上次烟花 ≤ extraTicks）为真时，
        // SFH 会把 packetMotion 重新打开（火箭推进期间也补注入，用来加力）。
        boolean fireworkMode = autoFirework.get();
        boolean shouldControl = true;
        int fireworkTickBefore = lastFireworkTick;
        // ★2.1.15：悬停**不再**排除在放烟花之外（用户要求）。SFH 悬停分支写的是 shouldCheckRocket=false，
        //   但"烟花推力由注入每 tick 覆盖"这条机制在悬停时同样成立（而且悬停注入的就是 0），
        //   所以悬停补烟花不会破坏纹丝不动。要退回 SFH 原样就把「悬停时放烟花」关掉。
        // ★2.3.31：压住阶段**不再发新烟花**（用户关掉功能后不该再消耗烟花；正在烧的那枚自己烧完即可）。
        if (!releasePending
            && fireworkMode
            && (route == null || !route.suppressFirework())
            && (!hovering || hoverFirework.get())) {
            // ★2.1.10：**不动视角**。方向由包本身携带（见 launchFirework），
            //   2.1.7~2.1.9 用 `interactItem` 只能取"玩家当前视角"，所以被迫先 setPitch/setYaw
            //   → 屏幕上就是"一直被强行转头"。现在改走后台发包，视角完全不动。
            float aimPitch = player.getPitch();
            float aimYaw = player.getYaw();
            if (realVector.lengthSquared() > 1.0E-6) {
                Vec3d n = realVector.normalize();
                aimPitch = ElytraPhysics.rotationToPitch(n);
                aimYaw = ElytraPhysics.rotationToYaw(n);
            } else if (route != null && route.lookMotion().lengthSquared() > 1.0E-8) {
                Vec3d n = route.lookMotion().normalize();
                aimPitch = ElytraPhysics.rotationToPitch(n);
                aimYaw = ElytraPhysics.rotationToYaw(n);
            }
            if (route != null
                && route.altitudeAssist()
                && hovering
                && Double.isFinite(route.altitudeTargetY())
                && player.getY() < route.altitudeTargetY() - 0.02) {
                aimPitch = -90.0f;
                aimYaw = player.getYaw();
            }
            // ★★2.1.11 静默转头（这才是"不改视角也能转向"的关键，照抄 SFH 的
            //   `markForResetRot()` + `LegalMovementManager.postProgress` 里的 `playerStatus.restoreRotation()`）：
            //   1) 本 tick 开始先记住原朝向；
            //   2) 把玩家朝向改成目标方向 —— 于是**本 tick 的 travel 与随后的移动包都带目标朝向**，
            //      服务端据此更新它的 player yaw（滑翔方向就是服务端 yaw 决定的）；
            //   3) 在 `sendMovementPackets()` **发完之后**（SendMovementPacketsEvent.Post）把朝向还原成原值
            //      → 画面同一 tick 内就还原了，**你看到的视角纹丝不动**。
            //   SFH 是在整个 tick 结束后统一 `restoreRotation()`；我们用彗星自带的发包后钩子，效果等价。
            if (!rotationSnapped) {
                snapOrigYaw = player.getYaw();
                snapOrigPitch = player.getPitch();
                rotationSnapped = true;
            }
            player.setYaw(aimYaw);
            player.setPitch(aimPitch);
            // 有火箭在推的这段时间才补注入；没火箭时纯靠原版物理（= SFH 的 packetMotion=false）
            // 同样避开 Integer.MIN_VALUE 溢出（见 launchFirework 里的说明）。
            boolean rocketPropelling = lastFireworkTick != Integer.MIN_VALUE
                && player.age - lastFireworkTick <= Math.max(1, fireworkExtraTicks.get());
            // ★2.1.9 安全网：手里凑不出烟花时 launchFirework 返回 false → 本 tick 退回注入速度，
            //   绝不会出现"以为在放烟花、其实一个字都没写、人直接掉下去"。
            boolean hasFirework = launchFirework(aimPitch, aimYaw);
            // ★2.1.14（用户明确要求："按左就是完完全全的左边，按向下就完完全全下降"）：
            //   烟花模式**每 tick 都注入** SFH CONTROL 的纯输入向量，不再只在火箭推进窗口注入
            //   —— 之前只在窗口内注入，窗口外一个字节都不写，就是"上下都不行/左右没反应"。
            //   注入向量 = movementInputToVelocity((左右,上下,前后), 1.0, 玩家yaw)：按左=(−1,0,0) 旋转 → 纯左；
            //   按潜行=(0,−1,0) → 纯下降（水平为 0 时不套角度覆盖）。
            shouldControl = true;
        }

        // ---------- 6. 写回速度 ----------
        // 这是全模块唯一的"输出"。后续的重力/阻力/升力/位移/移动包全部由原版代码产生。
        // 烟花模式下 shouldControl=false → 一个字都不写，全交给原版鞘翅 + 烟花。
        if (shouldControl) {
            player.setVelocity(realVector);
        }

        // ---------- 6b. ★悬停时取消 travel（2.1.4）----------
        // 必须放在 setVelocity 之后、且只在悬停那一 tick：原版 travel 被取消 → 本 tick 零位移、
        // 零速度积累 → 本地与服务端不产生分歧（这才是 SFH 悬停守得住高度的原因）。
        // ★2.3.31：压住阶段**必须**取消 travel（这一条是"纹丝不动"的关键，不受「悬停时取消travel」设置影响）。
        boolean cancelled = false;
        if (hovering && (releasePending || cancelTravelOnHover.get())) {
            event.cancel();
            cancelled = true;
            travelCancelCount++;
        }

        if (route != null) {
            lastRouteResult = new RouteResult(
                wayVector,
                realVector,
                hovering,
                cancelled,
                lastFireworkTick != fireworkTickBefore
            );
        }

        // ---------- 7. ★详细日志（写进 latest.log，不是聊天栏） ----------
        if (logDetail.get() && ++logTicks % LOG_INTERVAL == 0) {
            Vec3d v = player.getVelocity();
            log("%s 请求=(%.2f,%.2f,%.2f) 注入=(%.3f,%.3f,%.3f) 速度=(%.3f,%.3f,%.3f)"
                    + " 位置=(%.2f,%.2f,%.2f) 滑翔=%b 悬停=%b 锚点=%s 回滚=%d 无重力=%b"
                    + " | 本tick位移=(%.3f,%.3f,%.3f) 取消travel=%d 位置校正=%d 速度校正=%d",
                route == null ? flightMode.get() : "路线控制", input.x, input.y, input.z,
                realVector.x, realVector.y, realVector.z, v.x, v.y, v.z,
                player.getX(), player.getY(), player.getZ(), player.isGliding(), hovering,
                hoverAnchor == null ? "-" : String.format("%.2f,%.2f,%.2f", hoverAnchor.x, hoverAnchor.y, hoverAnchor.z),
                rollbackCount, player.hasNoGravity(),
                lastTickMove.x, lastTickMove.y, lastTickMove.z,
                travelCancelCount, posCorrCount, velCorrCount);
        }

        if (debug.get() && ++debugTicks >= 20) {
            debugTicks = 0;
            info("§7[鞘翅控制] 模式=%s 请求=(%.2f, %.2f, %.2f) 注入=(%.3f, %.3f, %.3f) %s",
                route == null ? flightMode.get() : "路线控制", input.x, input.y, input.z,
                realVector.x, realVector.y, realVector.z,
                hovering ? "§b悬停中" : "");
        }
    }

    /** 还原本 tick 临时开的 noGravity（幂等，多路径调用安全）。 */
    private void restoreNoGravity() {
        if (!noGravitySet) {
            return;
        }
        noGravitySet = false;
        if (mc.player != null) {
            mc.player.setNoGravity(noGravityPrev);
        }
    }

    // ==================================================================
    // ★烟花（2.1.7）：照抄 SFH `ElytraExtra.launchFirework` /
    //   `sendCustomUseFireworkPacket` / `sendUsePacket` / `canBeUsedAsFireworks`
    // ==================================================================

    /** 判定物品是不是烟花（SFH `canBeUsedAsFireworks`；自定义烟花列表未移植）。 */
    private static boolean canBeUsedAsFireworks(net.minecraft.item.ItemStack stack) {
        return !stack.isEmpty() && stack.isOf(net.minecraft.item.Items.FIREWORK_ROCKET);
    }

    /**
     * 照抄 SFH {@code launchFirework(pitch, yaw)}：
     * {@code if (checkFireworkUseCondition(true)) { timer.fire(); scheduleDelayedPre(() -> sendCustomUseFireworkPacket(pitch, yaw), 0); }}
     *
     * <p>这里把"条件检查"简化为两条等价判据：① 有烟花可用；② 距上次发射 ≥ {@code 烟花间隔}。
     * （SFH 的 {@code checkFireworkUseCondition} 还查了存活火箭实体、延迟队列、序列化管理器，
     * 那些依赖它的框架，本模块按等价语义简化。）
     *
     * <p>发包本身就是 SFH 的 {@code sendUsePacket}：
     * {@code mc.interactionManager.sendSequencedPacket(mc.world, s -> new PlayerInteractItemC2SPacket(hand, s, yaw, pitch))}
     * —— <b>yaw/pitch 是显式写进包里的</b>，所以服务端看到的发射方向就是我们想要的方向，
     * 与客户端此刻的真实视角无关（这正是它能把烟花当"推进器"用的原因）。
     */
    private boolean launchFirework(float pitch, float yaw) {
        ClientPlayerEntity player = mc.player;
        if (player == null || mc.interactionManager == null || mc.world == null) {
            return false;
        }
        // ★2.1.8 BUG 修复：`lastFireworkTick` 初值是 Integer.MIN_VALUE，
        //   `player.age - Integer.MIN_VALUE` 在 int 运算里**溢出成负数**（20000 + 2147483648 → -2147463648），
        //   于是 `差 < 间隔` 恒为真 → 这个 return 永远命中 → **一枚烟花都发不出去**（2.1.7 日志里
        //   `★发烟花` 一次都没有，就是这个）。必须先判"还没发过"。
        // ★2.1.12 照抄 SFH `checkFireworkUseCondition`：
        //   ① `shouldLaunchNextFirework()` = **自己名下没有存活的烟花实体**（上一枚飞完了才补下一枚，
        //      而不是我原来那种"死等固定间隔" → 原来会有 10 tick 的推力空档，人就在空档里掉高度）；
        //   ② `timer.tryFire(level)` = `距上次发射 > fireworkTicks(=10) * level`，level = 1 + 烟花飞行等级。
        //   冷却中直接 return true（手上确实有烟花 → 仍按烟花模式处理，不退回注入）。
        if (fuyi.modid.flight.FireworkUse.hasOwnedFireworkEntity()) {
            return true;
        }
        int fwLevel = 1;
        {
            net.minecraft.item.ItemStack held = player.getStackInHand(net.minecraft.util.Hand.MAIN_HAND);
            if (!canBeUsedAsFireworks(held)) {
                held = player.getStackInHand(net.minecraft.util.Hand.OFF_HAND);
            }
            // ★2.6.170：与 ElytraControlLaw 同步 —— 自动切烟花时先看快捷栏里即将使用的那 stack，
            // 否则 fwLevel 恒为 1，冷却减半。
            if (!canBeUsedAsFireworks(held) && fireworkAutoSwap.get()) {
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
        if (lastFireworkTick != Integer.MIN_VALUE
            && player.age - lastFireworkTick < Math.max(1, fireworkInterval.get()) * fwLevel) {
            return true;   // 冷却中，但烟花确实在手 → 仍然算"烟花模式"
        }
        // ★2.6.170：全工程共享下限。
        if (!fuyi.modid.flight.FireworkUse.launchAllowed(0L)) {
            return true;
        }

        net.minecraft.util.Hand hand = net.minecraft.util.Hand.MAIN_HAND;
        if (!canBeUsedAsFireworks(player.getStackInHand(net.minecraft.util.Hand.MAIN_HAND))) {
            if (canBeUsedAsFireworks(player.getStackInHand(net.minecraft.util.Hand.OFF_HAND))) {
                hand = net.minecraft.util.Hand.OFF_HAND;
            } else if (fireworkAutoSwap.get()) {
                // 从快捷栏找一个（照抄 SFH findRocket 的"背包里找烟花"意图，但只动快捷栏 selectedSlot，
                // 不做背包搬运，避免误改玩家物品栏）。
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
                        log("烟花推进：主手/副手/快捷栏都没有烟花 → 本 tick 退回注入速度（放一组烟花到快捷栏）");
                        if (debug.get()) {
                            info("§c[鞘翅控制] 没找到烟花：请把烟花放进快捷栏。");
                        }
                    }
                    return false;
                }
                // 临时切槽（FlyInventory.switchToSlot 会显式发 UpdateSelectedSlotC2SPacket），
                // 发完立刻换回原槽 —— 用户看到的快捷栏不会停在烟花那一格。
                oldSelectedSlot = DV.of(McApi.class).getSelectedSlot(player.getInventory());
                fuyi.modid.flight.FlyInventory.switchToSlot(found);
                hand = net.minecraft.util.Hand.MAIN_HAND;
            } else {
                if (!loggedNoFirework) {
                    loggedNoFirework = true;
                    log("烟花推进：手上没有烟花 → 本 tick 退回注入速度（或打开「自动切换到烟花」）");
                }
                return false;
            }
        }

        loggedNoFirework = false;
        final net.minecraft.util.Hand useHand = hand;
        final float fp = pitch;
        final float fy = yaw;
        // ★2.1.10 后台发烟花：照抄 SFH `sendUsePacket` —— 用 `PlayerInteractItemC2SPacket(hand, sequence, yaw, pitch)`
        // 把**方向写进包里**，服务端会按包里的 rotation 处理这次交互（原版 `onPlayerInteractItem` 会用它
        // 设定服务端侧的朝向校验），**客户端视角一点都不用动**。
        // 1.21.8 里 `interactionManager.sendSequencedPacket` 是 private，但**本工程早就移植好了等价物**：
        // `fuyi.modid.flight.FireworkUse.sendSequencedPacket`（用 `IClientWorld` accessor 调
        // `getPendingUpdateManager().incrementSequence()` 拿 sequence）。直接复用，不再自己造。
        fuyi.modid.flight.FireworkUse.sendSequencedPacket(
            id -> new net.minecraft.network.packet.c2s.play.PlayerInteractItemC2SPacket(useHand, id, fy, fp));
        lastFireworkTick = player.age;
        // ★2.3.31：记下"这枚烟花预期烧完的时刻"（原版 FireworkRocketEntity 的 lifetime =
        //   10*(1+飞行等级) + 随机 0~6 + 随机 0~7 ⇒ 上界 10*等级 + 13）。关闭模块时用它判"还在烧"。
        lastFireworkEndAge = player.age + 10 * fwLevel + 13;
        if (oldSelectedSlot >= 0) {
            fuyi.modid.flight.FlyInventory.switchToSlot(oldSelectedSlot);
            oldSelectedSlot = -1;
        }
        if (logDetail.get()) {
            log("★发烟花(后台发包，不转视角)：hand=%s 方向=(pitch=%.1f yaw=%.1f) age=%d 间隔=%d",
                useHand, pitch, yaw, player.age, fireworkInterval.get());
        }
        return true;
    }

    // ==================================================================
    // 悬停的发包侧（2.1.6：照抄 SlimefunHelper FloatingUtils 的
    // applyBeforeMovementPacketModify + postModify）
    // ==================================================================

    /**
     * 原版 {@code sendMovementPackets} 的 HEAD。
     *
     * <h3>2.1.6 的关键修正</h3>
     * SFH 在悬停时做的是（{@code FloatingUtils}）：
     * <ol>
     *   <li>{@code applyBeforeTravelTick} → <b>cancel 移动事件</b>（≈ 我们的 {@code TravelEvent.cancel()}）；</li>
     *   <li>{@code applyBeforeMovementPacketModify} → <b>cancel 发包事件</b> + {@code playerStatus.restorePos()}
     *       —— 恢复到 <b>tick 开始时的位置</b>（{@code EntityMovementStatus} 的快照），
     *       也就是<b>接受服务端把你放到的位置</b>；</li>
     *   <li>{@code postModify} → <b>不发位置包</b>，只在需要时手发一个
     *       {@code PlayerMoveC2SPacket.LookAndOnGround}（<b>只带朝向 + onGround，不带坐标</b>）。</li>
     * </ol>
     * 我们 2.1.4/2.1.5 只抄了第 1 条，第 2 条抄成了"冻结锚点"（错），第 3 条完全没抄。
     * 现在对齐：{@code cancelTravelOnHover} 打开时位置本来就不动（travel 被取消），
     * <b>不需要也不应该再回滚</b>；只有在关掉取消、回到"靠原版发包"的老路径时才回滚。
     */
    @EventHandler
    private void onSendMovementPacketsPre(SendMovementPacketsEvent.Pre event) {
        if (!isActive() || !hovering) {
            return;
        }
        ClientPlayerEntity player = mc.player;
        if (player == null) {
            return;
        }

        // ★假装着地（SFH on-ground-float）：把 onGround 谎报成 true，并手发一个只带朝向的包。
        //   目的：让服务端认为你站在地上 → 它的鞘翅滑翔模拟对你失效，不再按自己的模拟推你。
        if (hoverOnGroundFloat.get()) {
            player.setOnGround(true);
            onGroundDeceived = true;
            if (mc.getNetworkHandler() != null) {
                mc.getNetworkHandler().sendPacket(new net.minecraft.network.packet.c2s.play.PlayerMoveC2SPacket
                    .LookAndOnGround(player.getYaw(), player.getPitch(), true, player.horizontalCollision));
            }
        }

        // travel 已被取消 → 位置本来就纹丝不动 → 不做任何回滚（这才是 SFH 的语义）。
        if (cancelTravelOnHover.get()) {
            return;
        }

        // ---- 老路径（悬停取消移动=关）：只能靠回滚让原版"算不出位移" ----
        if (hoverMode.get() != HoverMode.SILENT) {
            return;
        }
        if (hoverAnchor == null) {
            hoverAnchor = DV.of(McApi.class).getEntityPos(player);
            log("静默悬停：锚点定为 (%.2f,%.2f,%.2f)（本帧照常发出，之后每帧回滚到这里）",
                hoverAnchor.x, hoverAnchor.y, hoverAnchor.z);
            return;
        }
        rollbackRestorePos = DV.of(McApi.class).getEntityPos(player);
        player.setPosition(hoverAnchor.x, hoverAnchor.y, hoverAnchor.z);
        rollbackCount++;
        if (rollbackCount == 1 || rollbackCount % 20 == 0) {
            log("位置回滚 #%d：真实位置=(%.2f,%.2f,%.2f) → 锚点=(%.2f,%.2f,%.2f)",
                rollbackCount,
                rollbackRestorePos.x, rollbackRestorePos.y, rollbackRestorePos.z,
                hoverAnchor.x, hoverAnchor.y, hoverAnchor.z);
        }
    }

    /** 原版 {@code sendMovementPackets} 的 TAIL：把真实坐标还回去，本地照常继续模拟。 */
    @EventHandler
    private void onSendMovementPacketsPost(SendMovementPacketsEvent.Post event) {
        // ★2.1.11 静默转头还原：移动包**已经发出去**了，这里把朝向revert回玩家真实视角
        //   （= SFH `LegalMovementManager.postProgress` 里的 `if (resetRot) playerStatus.restoreRotation();`）。
        //   同一 tick 内转回来，所以画面上看不到任何转动。
        if (rotationSnapped && mc.player != null) {
            mc.player.setYaw(snapOrigYaw);
            mc.player.setPitch(snapOrigPitch);
            rotationSnapped = false;
        }
        // ★退出悬停时把 onGround 谎报收回来（SFH postModify 里对 lastUsingOnGroundDeceive 的处理）。
        if (onGroundDeceived && !hovering && mc.player != null) {
            onGroundDeceived = false;
            boolean real = mc.player.isOnGround();
            mc.player.setOnGround(real);
            if (mc.getNetworkHandler() != null) {
                mc.getNetworkHandler().sendPacket(new net.minecraft.network.packet.c2s.play.PlayerMoveC2SPacket
                    .LookAndOnGround(mc.player.getYaw(), mc.player.getPitch(), real, mc.player.horizontalCollision));
            }
        }
        restoreRolledBackPosition();
    }

    private void restoreRolledBackPosition() {
        if (rollbackRestorePos == null) {
            return;
        }
        Vec3d pos = rollbackRestorePos;
        rollbackRestorePos = null;
        if (mc.player != null) {
            mc.player.setPosition(pos.x, pos.y, pos.z);
        }
    }
}
