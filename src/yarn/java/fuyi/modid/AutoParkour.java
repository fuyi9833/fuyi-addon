package fuyi.modid;

import fuyi.modid.Addon;
import fuyi.modid.dynamic.DV;
import meteordevelopment.meteorclient.events.entity.player.PlayerMoveEvent;
import meteordevelopment.meteorclient.events.entity.player.StartBreakingBlockEvent;
import meteordevelopment.meteorclient.events.meteor.KeyEvent;
import meteordevelopment.meteorclient.events.render.Render3DEvent;
import meteordevelopment.meteorclient.events.world.TickEvent;
import meteordevelopment.meteorclient.mixininterface.IVec3d;
import meteordevelopment.meteorclient.renderer.ShapeMode;
import meteordevelopment.meteorclient.settings.BoolSetting;
import meteordevelopment.meteorclient.settings.ColorSetting;
import meteordevelopment.meteorclient.settings.DoubleSetting;
import meteordevelopment.meteorclient.settings.EnumSetting;
import meteordevelopment.meteorclient.settings.IntSetting;
import meteordevelopment.meteorclient.settings.KeybindSetting;
import meteordevelopment.meteorclient.settings.Setting;
import meteordevelopment.meteorclient.settings.SettingGroup;
import meteordevelopment.meteorclient.systems.modules.Module;
import meteordevelopment.meteorclient.systems.modules.Modules;
import meteordevelopment.meteorclient.systems.modules.render.BlockSelection;
import meteordevelopment.meteorclient.utils.misc.Keybind;
import meteordevelopment.meteorclient.utils.misc.input.KeyAction;
import meteordevelopment.meteorclient.utils.render.color.SettingColor;
import meteordevelopment.meteorclient.events.meteor.KeyEvent;
import meteordevelopment.meteorclient.settings.KeybindSetting;
import meteordevelopment.meteorclient.utils.misc.Keybind;
import meteordevelopment.meteorclient.utils.misc.input.KeyAction;
import meteordevelopment.orbit.EventHandler;

import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.block.LadderBlock;
import net.minecraft.block.TwistingVinesBlock;
import net.minecraft.block.VineBlock;
import net.minecraft.block.WeepingVinesBlock;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import net.minecraft.util.shape.VoxelShape;

import java.io.IOException;
import java.io.PrintWriter;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;

import static meteordevelopment.meteorclient.MeteorClient.mc;

/**
 * 反射桥：把客户端玩家「本 tick 的输入」写进 {@code mc.player.input}，使
 * 服务端 / 反作弊（Grim）依据输入包预测出的位移与实测吻合，不再拉回。
 *
 * <h2>★ 写点必须落在 tick 内部，不能放在发包事件里</h2>
 * 1.21.8 的时序（反编译 {@code ClientPlayerEntity} 核实）：
 * <pre>
 * ClientPlayerEntity.tick()
 *   ├─ super.tick()      // tickMovement(): input.tick() 用真实按键重建 input
 *   ├─ L326 发 PlayerInputC2SPacket      ← 输入包在这
 *   └─ L338 sendMovementPackets()        ← SendMovementPacketsEvent.Pre 在这（太晚）
 * </pre>
 * 写在 Pre 里等于没写：输入包已经发完，下一 tick 的 {@code input.tick()} 还会把它抹掉。
 * 现在写在 {@link PlayerMoveEvent}（{@code Entity.move} HEAD，在 tick 内、输入包之前）。
 *
 * <h2>1.21.8 的 {@code Input}</h2>
 * <pre>
 * public class Input {
 *     public PlayerInput playerInput = PlayerInput.DEFAULT;   // ← 服务端 Input 包的内容
 *     protected Vec2f movementVector = Vec2f.ZERO;            // ← 原版 travel 用的 WASD 向量
 * }
 * </pre>
 * 没有 {@code keyPresses}（旧版才有），改为优先按类型名 {@code PlayerInput} 找。
 */
final class InputBridge {
    private static Field field;
    private static Constructor<?> ctor;
    private static String boundDesc = "(未初始化)";
    private static boolean ready = false;
    private static int retryCooldown = 0;
    private static boolean loggedFail = false;

    private InputBridge() {
    }

    static void tick() {
        if (ready) return;
        if (retryCooldown > 0) { retryCooldown--; return; }
        if (mc.player == null) return;
        retryCooldown = 40;
        try {
            Object input = mc.player.input;
            if (input == null) return;
            Field f = findInputField(input.getClass());
            if (f == null) throw new IllegalStateException("找不到玩家输入字段（PlayerInput / keyPresses）");
            f.setAccessible(true);
            Class<?> t = f.getType();
            Constructor<?> c = t.getConstructor(boolean.class, boolean.class, boolean.class,
                boolean.class, boolean.class, boolean.class, boolean.class);
            field = f;
            ctor = c;
            ready = true;
            boundDesc = f.getDeclaringClass().getSimpleName() + "." + f.getName()
                + " (" + t.getSimpleName() + ")";
            log("INPUTBRIDGE 初始化成功: " + boundDesc);
        } catch (Throwable e) {
            if (!loggedFail) {
                loggedFail = true;
                log("INPUTBRIDGE 初始化失败: " + e);
            }
        }
    }

    private static Field findInputField(Class<?> c) {
        for (Class<?> k = c; k != null; k = k.getSuperclass()) {
            for (Field f : k.getDeclaredFields()) {
                if (f.getType().getSimpleName().equals("PlayerInput")) return f;
            }
        }
        for (Class<?> k = c; k != null; k = k.getSuperclass()) {
            for (Field f : k.getDeclaredFields()) {
                if (Modifier.isStatic(f.getModifiers())) continue;
                try {
                    f.getType().getConstructor(boolean.class, boolean.class, boolean.class,
                        boolean.class, boolean.class, boolean.class, boolean.class);
                    return f;
                } catch (NoSuchMethodException ignored) {
                }
            }
        }
        for (Class<?> k = c; k != null; k = k.getSuperclass()) {
            try {
                return k.getDeclaredField("keyPresses");
            } catch (NoSuchFieldException ignored) {
            }
        }
        return null;
    }

    static boolean ok() {
        return ready;
    }

    static String describe() {
        return ready ? boundDesc : "(不可用)";
    }

    static boolean set(boolean forward, boolean back, boolean left, boolean right,
                       boolean jump, boolean sneak, boolean sprint) {
        if (!ready || mc.player == null) return false;
        try {
            field.set(mc.player.input, ctor.newInstance(forward, back, left, right, jump, sneak, sprint));
            return true;
        } catch (Throwable e) {
            ready = false;
            loggedFail = false;
            log("INPUTBRIDGE 写入失败，转为重新初始化: " + e);
            return false;
        }
    }

    /**
     * 按玩家「当前真实按键」写输入 —— 交还控制权时用。
     * <b>不能写全 false</b>：那会在松手那一 tick 把玩家正按着的方向键/跳跃键吃掉，
     * 表现就是「跑酷失败后我被定在原地」。
     */
    static void setFromOptions(net.minecraft.client.option.GameOptions o) {
        set(o.forwardKey.isPressed(), o.backKey.isPressed(), o.leftKey.isPressed(), o.rightKey.isPressed(),
            o.jumpKey.isPressed(), o.sneakKey.isPressed(), o.sprintKey.isPressed());
    }

    private static java.util.function.Consumer<String> sink;

    static void setSink(java.util.function.Consumer<String> s) {
        sink = s;
    }

    private static void log(String msg) {
        if (sink != null) sink.accept(msg);
        else System.out.println("[AutoParkour] " + msg);
    }
}

/**
 * 自动跑酷：开启后联动彗星自带「方块指标」(BlockSelection) 高亮准星指向的方块；
 * <b>空手</b>指向某个方块按左键，模块自动<b>助跑</b>（后退拉开距离 → 疾跑加速）→ 起跳 →
 * 精准落到该方块上表面。指向梯子/藤蔓等可攀爬方块时，改为跳到其表面并攀爬到顶。
 *
 * <h2>2.3.75：4 格跳不过去 —— 运动学模型错了（依据行为实录 behavior_20260927_151105.log）</h2>
 * 实录里用户手动疾跑跳 61 次，每次都是 <b>12 刻滞空、顶点 +1.25 格</b>，水平 <b>4.14~4.27 格</b>。
 * 逐刻水平位移：<pre>
 *   0.61 | 0.35 0.35 0.35 0.34 0.33 0.33 0.33 0.32 0.31 0.32 0.31
 * </pre>
 * 拆解：起跳那一 tick = 地面疾跑平衡速 {@code 0.287} + 本 tick 地面输入加速 {@code 0.130}
 * + 疾跑跳前冲 {@code 0.200} = <b>0.617</b>；空中稳定在 <b>≈0.333</b>（空中输入加速 0.030 与
 * 0.91 阻力平衡），几乎不衰减。
 *
 * <p>旧版错在两处：①滞空位移按 {@code launch × 0.91ⁿ} 衰减，实际空中是恒速；
 * ②{@code reach} 漏了起跳 tick 的地面输入加速。于是 {@code reach} 只有 3.4 格 ——
 * 4 格永远不满足起跳条件，只会在原地来回走。现在 {@code reach} = 0.617 + 0.333×11 = <b>4.28 格</b>。
 *
 * <p><b>起跳速度不是自由的</b>：由输入包报的 {@code forward/sprint + jump} 决定，服务端(Grim)
 * 就是这么预测的。所以不能缩放速度去「精确落在目标上」，只能固定速度、靠<b>选起跳时机</b>决定落点。
 *
 * <h3>问题②：近距离小跳冲过头</h3>
 * 旧版只在 {@code vy<0} 时压平水平速度；小跳会在上升途中就飞过目标列，等下坠时人已在 1~2 格外。
 * 现在只要「已在目标列上方」且「在下坠 <b>或脚已抬到方块顶面之上</b>」就压平水平，垂直落到顶面。
 *
 * <h3>问题③：贴着方块起跳 ⇒ 纯垂直跳 ⇒ 原地死循环（2.3.74 已修）</h3>
 * <pre>
 * t=157 JUMP dist=0.80 dY=1.00 airSpeed=0.126 sprint=false
 * t=158 TICK onG=false pos=(-89.30,-59.58,188.50) dist=0.80   ← x 完全没动
 * </pre>
 * 起跳那一 tick {@code Entity.move} 检测到水平碰撞会把该轴速度清零
 * （{@code move()} 里 {@code if (horizontalCollision) setVelocity(bl ? 0 : vx, vy, ...)}），
 * 而当时空中一律不注入水平 ⇒ 直上直下、无限重复。现在空中持续注入，且太近会先助跑。
 *
 * <h3>辅助：助跑 + 轨迹预测</h3>
 * <ul>
 *   <li><b>助跑</b>：太近先<b>倒着走</b>拉开到助跑距离（输入包报 {@code backward}，与原版倒走一致），
 *       再转身疾跑冲上去起跳；倒走不会越过身后的方块边沿。</li>
 *   <li><b>轨迹预测</b>（参考彗星 Trajectories）：按上面标定出的模型逐刻模拟本次跳跃并画线，
 *       地面显示「现在起跳会落在哪」，滞空显示这一跳剩下的弧线，并标出落点方块。</li>
 * </ul>
 *
 * <h2>2.3.77：按上梯实录（behavior_20260927_181427.log）修三处</h2>
 * <pre>
 * t=107 JUMP sprint=1 从 (-90.60,-58.58) 起跳
 * t=113~119 脚 -57.72 → -57.02（≈0.115/刻 = 原版梯子 0.2 − 重力0.08，再 ×0.98）
 * t=120 footBlock=梯子   ← 撞进梯子格抓住
 * t=123 LAND 脚 -57.00   ← 落到旁边平台（顶面 y=-57）
 * t=124~ 继续按前进走上羊毛平台
 * </pre>
 * <ol>
 *   <li><b>起跳门漏了</b>：{@code if (mode == Mode.JUMP && wJ ...)} —— 爬梯阶段 {@code wJ=true}
 *       却永远调不到 {@code jump()}，所以「点了梯子只走到下面站着」。现在只要 {@code wJ && isOnGround()} 就跳。</li>
 *   <li><b>到顶判据错</b>：原来用 {@code feetY ≥ topY + 1.0}，而实录里梯子最顶格 {@code y=-57}、
 *       玩家最终站在 <b>-57.00</b> —— 用 +1 永远不成立，会一直按着跳跃到超时。改成 {@code feetY ≥ topY}。</li>
 *   <li>转段用原版 {@code mc.player.isClimbing()} 判定（比我自己查方块更准），
 *       {@code CLIMB_APPROACH} 靠 {@code dist < 2.0} 时按住跳跃跳上去抓。</li>
 * </ol>
 *
 * <h2>2.3.76：控制权边界（按用户要求）</h2>
 * <ul>
 *   <li><b>没点击 = 绝对不碰玩家</b>：{@code mode == NONE} 时本模块不注入速度、不写输入包、
 *       不锁视角、不动疾跑 —— 哪怕功能开着也完全自由。空闲守卫自检会写一行 {@code IDLE} 日志。</li>
 *   <li><b>点击后完全自主</b>：整个跑酷过程不读玩家任何按键，只按自己的状态机跑，直到到达或失败。</li>
 *   <li><b>失败即交还控制</b>：超时 / 登不上去 / 卡死 / 爬到顶跨不上 / 关模块，一律走
 *       {@link #releaseControl()} —— 把输入写成<b>玩家当前真实按键</b>（不是全 false），
 *       疾跑与跳跃也按真实按键还原。之前写全 false 会在松手那一 tick 吃掉玩家按着的键，
 *       表现就是「失败了像被定在原地」。</li>
 * </ul>
 *
 * <h2>2.3.76：梯子 / 藤蔓 —— 跳上去 → 爬到顶 → 跨上方块顶面</h2>
 * <ol>
 *   <li>{@code CLIMB_APPROACH}：走向梯子所在列，靠近就按住跳跃<b>跳上去抓住</b>；
 *       玩家脚部/身体所在格出现可攀爬方块即转段。</li>
 *   <li>{@code CLIMB}：按<b>前进</b>把身体压进梯子 + 按跳跃。原版
 *       {@code LivingEntity.applyMovementInput} 里：
 *       <pre>if ((horizontalCollision || jumping) && isClimbing()) → y = 0.2 格/刻</pre>
 *       {@code jumping} 字段取自真实按键（我们注入的 playerInput 驱动不了它），
 *       但 {@code horizontalCollision} 能 —— 所以「按前进压进梯子」才是可靠的上爬方式
 *       （旧版 {@code wF=false} 只按跳跃，正是爬不动的原因）。</li>
 *   <li>{@code CLIMB_TOP}：脚到梯顶（{@code feetY ≥ topY+1−0.12}）后继续前进+跳跃，
 *       跨上方块顶面；{@code isOnGround() && feetY ≥ topY+1−0.05} 判定完成。
 *       50 刻还跨不上去就中止并交还控制。</li>
 * </ol>
 */
public class AutoParkour extends Module {

    private final SettingGroup sg = settings.getDefaultGroup();
    private final SettingGroup sgRecord = settings.createGroup("记录 / 复刻");
    private final SettingGroup sgRender = settings.createGroup("渲染");

    /** 运行模式；枚举覆写 toString 以显示中文。 */
    public enum RunMode {
        SEMI("半自动（点击即跑）"),
        REPLAY("复刻（按记录自动连跑）");

        private final String label;

        RunMode(String label) {
            this.label = label;
        }

        @Override
        public String toString() {
            return label;
        }
    }

    /** 一个记录点：方块坐标 + 当时是不是「可攀爬」目标（复刻时优先按记录走，避免世界变化误判）。 */
    private record Rec(BlockPos pos, boolean climb) {}

    // ===================== 设置 =====================

    private final Setting<Keybind> recordKey = sgRecord.add(new KeybindSetting.Builder()
        .name("记录快捷键")
        .description("按一次开始记录：之后每一次被接受的左键点击（触发跑酷的那一下）都会按顺序记下来；再按一次结束并写入文件。"
            + "再按一次（记录已结束时）会清空并重新开始一段新记录。")
        .defaultValue(Keybind.none())
        .build());

    private final Setting<Keybind> clearKey = sgRecord.add(new KeybindSetting.Builder()
        .name("清空记录")
        .description("按下后清空已记录的点（不会开始新记录）。")
        .defaultValue(Keybind.none())
        .build());

    private final Setting<RunMode> runMode = sgRecord.add(new EnumSetting.Builder<RunMode>()
        .name("运行模式")
        .description("半自动：和以前一样，你点哪个方块就跑哪个。"
            + "复刻：不动鼠标，模块按记录点顺序自动连续跑完。")
        .defaultValue(RunMode.SEMI)
        .build());

    private final Setting<Integer> replayGap = sgRecord.add(new IntSetting.Builder()
        .name("复刻间隔刻数")
        .description("复刻模式下，每跑完一个点后停顿多少刻再跑下一个（让人站稳、也让服务端跟上）。")
        .defaultValue(6).min(0).max(60).sliderMin(0).sliderMax(60)
        .visible(() -> runMode.get() == RunMode.REPLAY)
        .build());

    private final Setting<Boolean> replayLoop = sgRecord.add(new BoolSetting.Builder()
        .name("循环复刻")
        .description("复刻模式下跑完最后一个点后，回到第一个点继续跑。")
        .defaultValue(false)
        .visible(() -> runMode.get() == RunMode.REPLAY)
        .build());

    private final Setting<Boolean> replayAbortOnFail = sgRecord.add(new BoolSetting.Builder()
        .name("失败即停止复刻")
        .description("复刻模式下一个点跑失败（中止）就整体停下，而不是硬着头皮跑下一个。")
        .defaultValue(true)
        .visible(() -> runMode.get() == RunMode.REPLAY)
        .build());

    private final Setting<Boolean> linkBlockSelection = sg.add(new BoolSetting.Builder()
        .name("联动方块指标")
        .description("开启本模块时自动打开彗星自带的「方块指标」(BlockSelection)，高亮当前指向的方块；关闭时恢复原状态。")
        .defaultValue(true)
        .build());

    private final Setting<Boolean> allowClimb = sg.add(new BoolSetting.Builder()
        .name("可攀爬方块自动攀爬")
        .description("指向梯子/藤蔓等可攀爬方块时，跳到其表面并自动攀爬到顶；关闭则一律当作普通方块处理。")
        .defaultValue(true)
        .build());

    private final Setting<Boolean> runUp = sg.add(new BoolSetting.Builder()
        .name("助跑")
        .description("离目标太近时先倒着走拉开距离，再转身疾跑冲上去起跳（贴着方块起跳会被墙吃掉水平速度、跳不上去）。倒走时不会越过身后的方块边沿。")
        .defaultValue(true)
        .build());

    private final Setting<Double> runUpDist = sg.add(new DoubleSetting.Builder()
        .name("助跑距离")
        .description("助跑起跳前与目标方块中心保持的水平距离（格）。太短起跳没速度，太长要走很久。建议 1.5–3。")
        .defaultValue(2.2).min(1.0).max(4.0).sliderMin(1.0).sliderMax(4.0)
        .visible(runUp::get)
        .build());

    private final Setting<Double> speed = sg.add(new DoubleSetting.Builder()
        .name("疾跑速度")
        .description("疾跑时的水平速度上限（格/刻）。≥0.25 视为疾跑（原版约 0.287）。起跳瞬间会自动算出让抛物线正好落在目标上的速度。")
        .defaultValue(0.287)
        .min(0.1).max(0.4)
        .sliderMin(0.1).sliderMax(0.4)
        .build());

    private final Setting<Integer> timeout = sg.add(new IntSetting.Builder()
        .name("超时刻数")
        .description("单次跑酷若超过该刻数仍未到达/登顶，自动中止（防止卡死）。")
        .defaultValue(240)
        .min(40).max(800)
        .sliderMin(40).sliderMax(800)
        .build());

    private final Setting<Boolean> realKeys = sg.add(new BoolSetting.Builder()
        .name("模拟真实按键（推荐）")
        .description("★2.4.0 用**真实按键**驱动：直接按住 W/A/S/D/空格/疾跑键，让原版客户端自己产生移动、"
            + "自己发输入包、自己算速度。这样服务端(Grim)的预测和实际**必然一致**，不会再有拉回。"
            + "关闭则退回旧行为（注入 PlayerMoveEvent 速度 + 伪造输入包）—— 那条路服务端会按它自己的物理"
            + "推算，两边一对不上就把你拽回去，就是之前的「严重拉回」。")
        .defaultValue(true)
        .build());

    private final Setting<Boolean> manualExec = sg.add(new BoolSetting.Builder()
        .name("点击后需按快捷键执行")
        .description("★2.6.1 点方块只【规划】轨迹（不改动你的操作），按「执行轨迹」快捷键才真正跑。"
            + "关闭则和以前一样，点完立刻跑。")
        .defaultValue(true)
        .build());

    private final Setting<Keybind> execKey = sg.add(new KeybindSetting.Builder()
        .name("执行轨迹")
        .description("★2.6.1 按下后执行上一步点击规划好的固定轨迹。")
        .defaultValue(Keybind.none())
        .build());

    private final Setting<Boolean> verboseLog = sg.add(new BoolSetting.Builder()
        .name("逐刻日志")
        .description("把每刻的决策细节写进 ~/.fuyi/autoparkour.log（不刷聊天栏）。排查问题用，平时可关。")
        .defaultValue(true)
        .build());

    private final Setting<Boolean> renderPath = sgRender.add(new BoolSetting.Builder()
        .name("显示轨迹")
        .description("预测并画出本次跳跃的抛物线（按原版物理逐刻模拟）。地面上显示「现在起跳会落在哪」，滞空中显示这一跳剩下的弧线。")
        .defaultValue(true)
        .build());

    private final Setting<SettingColor> pathColor = sgRender.add(new ColorSetting.Builder()
        .name("轨迹颜色")
        .description("抛物线与落点标记的颜色。")
        .defaultValue(new SettingColor(0, 255, 180))
        .visible(renderPath::get)
        .build());

    private final Setting<Boolean> renderTarget = sgRender.add(new BoolSetting.Builder()
        .name("显示目标框")
        .description("把跑酷目标方块用方框标出来。")
        .defaultValue(true)
        .build());

    private final Setting<SettingColor> targetColor = sgRender.add(new ColorSetting.Builder()
        .name("目标框颜色")
        .description("目标方块方框的颜色。")
        .defaultValue(new SettingColor(255, 170, 0))
        .visible(renderTarget::get)
        .build());

    private final Setting<Boolean> renderRoute = sgRender.add(new BoolSetting.Builder()
        .name("显示记录路线")
        .description("把已记录的点连成一条线画出来，并标出下一个要跑的点。")
        .defaultValue(true)
        .build());

    private final Setting<SettingColor> routeColor = sgRender.add(new ColorSetting.Builder()
        .name("记录路线颜色")
        .description("记录点连线的颜色。")
        .defaultValue(new SettingColor(120, 200, 255))
        .visible(renderRoute::get)
        .build());

    // ===================== 运动学常量 =====================
    // ★ 全部由用户行为实录标定（behavior_20260927_151105.log，61 次手动疾跑跳）：
    //   每次 12 刻滞空、顶点 +1.25 格；水平 4.14~4.27 格（最远 4.27）。
    //   逐刻水平位移实测：0.61 | 0.35 0.35 0.35 0.34 0.33 0.33 0.33 0.32 0.31 0.32 0.31
    //   拆解：起跳那一 tick = 地面疾跑平衡速 0.287 + 本 tick 输入加速 0.130 + 疾跑跳前冲 0.200 = 0.617
    //         空中稳定在 ≈0.333（空中输入加速 0.030 与 0.91 阻力平衡），几乎不衰减。
    //   ★ 关键：起跳速度**不是自由的**，它由「输入包报的 forward/sprint + jump」决定 ——
    //     服务端(Grim)就是这么预测的。所以只能固定速度、靠选时机决定落点，不能把速度缩放成任意值。

    private enum Mode { NONE, JUMP, CLIMB_APPROACH, CLIMB, CLIMB_TOP }

    private static final double BASE_JUMP_V0 = 0.42;    // 普通起跳竖直速度
    private static final double GRAVITY = 0.08;
    private static final double VERT_DRAG = 0.98;

    private static final double SPRINT_LAUNCH = 0.617;  // （保留：旧的固定值，仅作参考）
    private static final double WALK_LAUNCH = 0.320;
    //  ★2.4.3 空中速度**实测校正**：改真实按键后终于能量准了 ——
    //    日志 t=1123~1135 逐刻位移 0.456（起跳刻）→ 0.278 0.270 0.278 0.278 …（空中恒定）。
    //    旧的 0.333 是早期「注入位移」时代从行为实录反推的，偏大 0.055/刻，
    //    11 刻就虚报 0.6 格射程 → 以为够得着就起跳 → 撞在目标方块侧面掉下去。
    //    起跳公式本身是对的：实录 launch=0.458 = groundV 0.258 + 0.200 前冲 ✓
    private static final double SPRINT_AIR = 0.333;     // 行为记录 t=330 实测：空中逐刻 0.338/0.333/0.330…
    private static final double WALK_AIR = 0.222;
    //  ★2.5.5 之前 2.4.3 把它「校正」成 0.278 是错的 —— 那不是真实物理不同，
    //  而是我的按键模拟没把疾跑带进空中（0.286 恰好等于地面疾跑位移）。
    //  行为记录 t=330 的完整疾跑跳：地面 0.286 → 起跳 0.585 → 空中 0.33，与 0.617/0.333 完全一致。

    // ★ 原版地面水平位移递推（2.3.79 校正）：
    //   move() 用的位移 u，下一 tick 的速度 = u × 地面摩擦；地面摩擦 = 方块滑移 0.6 × 0.91 = 0.546。
    //   所以 u ← 0.546·u + a，平衡速度 u* = a / (1 − 0.546) = a / 0.454。
    //   而「当前实际水平速度」正是 0.546·u，于是本刻位移 = 当前水平速度 + a（封顶到 u*）。
    //   疾跑 a=0.130 → u*=0.286（实录实测地面 0.28 ✓）；走 a=0.100 → u*=0.220。
    //   实录起跳刻 0.61 = 0.28 + 0.13 + 0.20（疾跑跳前冲）✓ —— 三个数全部对上。
    private static final double GROUND_FRICTION = 0.546;
    private static final double GROUND_ACCEL_SPRINT = 0.130;
    private static final double GROUND_ACCEL_WALK = 0.100;
    private static final double SPRINT_EQ = 0.286;
    private static final double WALK_EQ = 0.220;
    private static final double SPRINT_BOOST = 0.200;

    private static final double WALK_SPEED = 0.215;
    /** 起跳时与目标中心的最小水平距离：比这更近就先助跑拉开（贴着方块起跳会被墙吃掉水平速度）。 */
    private static final double MIN_LAUNCH_DIST = 1.00;
    /** 射程宽容量，避免刚好差一点错过起跳窗口。 */
    private static final double REACH_SLACK = 0.35;
    /** 疾跑斜坡刻数（模拟原版起步加速）。 */
    private static final int SPRINT_RAMP = 5;
    private static final int STUCK_TICKS = 18;
    private static final double STUCK_DIST = 1.20;
    private static final double BACK_PROBE = 0.45;
    /** 爬到梯顶后，最多再花这么多刻去跨上方块顶面，超时就中止并交还控制。 */
    private static final int CLIMB_TOP_TIMEOUT = 50;
    /**
     * 爬梯时直接注入的竖直速度（格/刻）。
     * <p>原版上爬靠 {@code applyMovementInput} 里
     * {@code if ((horizontalCollision || jumping) && isClimbing()) → y = 0.2}。
     * 实测（behavior_20260927_181427）那时 {@code jumping} 字段取真实按键、我们驱动不了，
     * 而 {@code horizontalCollision} 在当前朝向下也造不出来（见 {@link #faceClimb()}），
     * 于是人是纯自由落体。干脆自己注入 0.2，服务端按「按着前进+跳跃在梯子上」预测也是 0.2，一致。
     */
    private static final double CLIMB_UP = 0.20;
    /** 近距离时不再重算朝向的死区（格）。梯子格中心附近 atan2 会抖，导致视角疯狂旋转。 */
    private static final double YAW_DEADZONE = 0.30;

    // ===================== 状态 =====================

    private Mode mode = Mode.NONE;
    private BlockPos target = null;
    private int topY = 0;
    /** ★2.3.81 目标方块「真正能站的那一面」的世界 Y（按碰撞箱算，不是 Y+1）。 */
    private double targetTop = 0.0;
    /** 上一次「到站立面中心」的水平距离，用于检测是否已从中心正上方掠过（精确落点）。 */
    private double lastTargetDist = Double.NaN;
    /** 本刻是否刚从目标中心正上方掠过（dc 由减变增）。 */
    private boolean passedTarget = false;
    /** ★2.3.82 自己维护的地面水平速度（原版摩擦递推的状态量）。 */
    private double groundV = 0.0;
    private boolean wasOnGround = true;

    // ===================== 记录 / 复刻状态 =====================

    /** 是否正在记录点击序列。 */
    private boolean recording = false;
    /** 记录下来的点（按点击顺序）。 */
    private final List<Rec> recorded = new ArrayList<>();
    /** 复刻进度：下一个要跑的点下标。 */
    private int replayIndex = 0;
    /** 复刻停顿计时。 */
    private int replayWait = 0;
    /** 停顿时长快照：跑完一个点后把 replayGap 存下来逐刻递减（改设置不会打断当前停顿）。 */
    private int replayWaitTo = 0;
    /** 已经就「记录为空」提示过一次。 */
    private boolean warnedEmpty = false;
    /** 上一段复刻是不是因为失败而中断的（用于「失败即停止复刻」）。 */
    private boolean replayFailed = false;
    private int ticks = 0;
    private boolean prevBlockSelection = false;

    // 本刻期望输入（computeWant 算，PlayerMoveEvent 与输入包共用）
    private boolean wF = false;   // forward
    private boolean wB = false;   // backward（助跑倒走）
    private boolean wJ = false;   // jump
    private boolean wS = false;   // sprint
    private boolean airDrop = false;
    /** 本刻要注入的水平速度（>0 = 沿 yaw 向前；computeWant 定，位移与输入包共用）。 */
    private double injectSpeed = 0.0;
    /** 本刻要注入的竖直速度；NaN = 一律保留原版（普通起跳的冲量来自 mc.player.jump()）。 */
    private double injectVy = Double.NaN;

    // 起跳/滞空
    private double launchSpeed = 0.0;
    private double airSpeed = 0.0;
    private boolean launchSprint = false;
    private int airTick = 0;
    private double lastX = Double.NaN, lastZ = Double.NaN;
    /** ★2.4.1 竖直方向的上一刻数据，用来抓「纯竖直回弹」式拉回。 */
    private double lastY = Double.NaN;
    private double prevVy = 0.0;
    /** ★2.4.4 是否正在后退助跑（只用于日志去重）。★2.4.6 同时作为「已提交」的刻数计数器。 */
    private boolean runUpLogged = false;
    private int runUpTicks = 0;
    /** ★2.5.0 本次跳跃「按住前进」的刻数（由轨迹算出）与已按住刻数。 */
    private int holdTicks = 0;
    private int holdCounter = 0;
    /** 后退助跑最少持续刻数：退这么久的位移约 1.2 格，够把速度拉起来；同时防止探针抖动导致 1 刻翻转。 */
    private static final int MIN_RUNUP_TICKS = 6;
    /** 把速度拉满大约需要这么多格跑道（原版地面加速 0.130/刻，6 刻 ≈ 1.2 格）。 */
    private static final double NEEDED_RUNWAY = 1.6;
    private static final double RUNWAY_PROBE = 5.0;
    private int sprintTicks = 0;
    /** 助跑是否已完成（拉开距离后就不再后退，避免「退—冲—退」来回抖动）。 */
    private boolean runUpDone = false;

    // 卡死检测
    private double lastFeetY = Double.NaN;
    private double lastStuckDist = Double.NaN;
    private int stuckTicks = 0;
    /** 进入「跨上顶面」阶段后的刻数。 */
    private int climbTopTicks = 0;
    /** 空闲守卫自检只打一次。 */
    private boolean idleCheckPending = false;

    // 日志快照
    private double snapDist = 0, snapDY = 0, snapReach = 0;
    private boolean snapOnGround = false;

    // ===================== 文件日志 =====================

    private PrintWriter logw;
    private int logSeq = 0;

    private void flog(String msg) {
        if (logw == null) return;
        logSeq++;
        logw.println(String.format("%05d t=%d %s", logSeq, mc.player != null ? mc.player.age : -1, msg));
        logw.flush();
    }

    private void event(String msg) {
        flog("EVENT " + msg);
        System.out.println("[AutoParkour] " + msg);
    }

    public AutoParkour() {
        super(Addon.CATEGORY, "自动跑酷",
            "空手指向方块按左键：自动助跑（后退拉开→疾跑加速）起跳，精准落到该方块上表面；指向梯子/藤蔓则跳到其面并攀爬到顶。");
    }

    // ===================== 生命周期 =====================

    @Override
    public void onActivate() {
        if (linkBlockSelection.get()) {
            BlockSelection bs = Modules.get().get(BlockSelection.class);
            prevBlockSelection = bs.isActive();
            if (!prevBlockSelection) bs.toggle();
        }
        openLog();
        InputBridge.setSink(this::flog);
        InputBridge.tick();
        // ★2.3.83 复刻：启动时读回记录并从头开始
        loadRecord();
        replayIndex = 0;
        replayWait = 0;
        replayFailed = false;
        warnedEmpty = false;
        event("已开启。输入包桥接: " + InputBridge.describe());
        stopControl();
        info("§b[自动跑酷] 已开启。空手指向方块按左键触发跑酷。"
            + (runMode.get() == RunMode.REPLAY ? "（复刻模式：" + recorded.size() + " 个记录点）" : ""));
    }

    @Override
    public void onDeactivate() {
        if (linkBlockSelection.get()) {
            BlockSelection bs = Modules.get().get(BlockSelection.class);
            if (bs.isActive() != prevBlockSelection) bs.toggle();
        }
        // ★2.3.83 关模块时若还在记录，自动收尾落盘，别把录了一半的路线丢了
        if (recording) {
            recording = false;
            saveRecord();
        }
        stopControl();
        event("已关闭。");
        closeLog();
    }

    private void openLog() {
        try {
            Path p = Path.of(System.getProperty("user.home"), ".fuyi", "autoparkour.log");
            Files.createDirectories(p.getParent());
            logw = new PrintWriter(Files.newBufferedWriter(p, StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.APPEND));
            logSeq = 0;
            flog("=== 自动跑酷日志 " + LocalTime.now() + " ===");
        } catch (IOException e) {
            logw = null;
            System.out.println("[AutoParkour] 日志文件打开失败: " + e);
        }
    }

    private void closeLog() {
        if (logw != null) {
            flog("=== 结束 " + LocalTime.now() + "（共 " + logSeq + " 行）===");
            logw.close();
            logw = null;
        }
    }

    // ===================== ★2.4.0 真实按键模拟 =====================
    //  用户原话：「为什么不模拟玩家操作呢」——对。之前往 PlayerMoveEvent.movement 里写速度，
    //  服务端却按它自己的物理从「输入包报的 forward/sprint/jump」推算，两边对不上就判 off 然后拽回去。
    //  改成直接按住真实按键后，移动由原版客户端产生、输入包由原版客户端发出、速度由原版客户端计算，
    //  服务端的预测和实际**必然一致**，这一整类拉回从原理上消失。

    private boolean keysOverridden = false;
    private boolean kFwd, kBack, kLeft, kRight, kJump, kSprint;

    private void saveRealKeys() {
        if (keysOverridden) return;
        kFwd = mc.options.forwardKey.isPressed();
        kBack = mc.options.backKey.isPressed();
        kLeft = mc.options.leftKey.isPressed();
        kRight = mc.options.rightKey.isPressed();
        kJump = mc.options.jumpKey.isPressed();
        kSprint = mc.options.sprintKey.isPressed();
        keysOverridden = true;
    }

    /** 按本刻意图按下真实按键（含空格起跳、疾跑键）。 */
    private void applyRealKeys() {
        if (mc.player == null) return;
        saveRealKeys();
        // 落地前的「松手」：真实按键模式下压平水平 = 松开前进/后退键，靠原版 0.91/刻 阻力滑行
        boolean f = wF && !airDrop;
        boolean b = wB && !airDrop;
        mc.options.forwardKey.setPressed(f);
        mc.options.backKey.setPressed(b);
        mc.options.leftKey.setPressed(false);
        mc.options.rightKey.setPressed(false);
        mc.options.jumpKey.setPressed(wJ);
        mc.options.sprintKey.setPressed(wS);
        // ★2.5.5 疾跑必须真的带上：之前只在「地面+前进」时 setSprinting，
        //   而空中要的是 isSprinting() 为真（getOffGroundSpeed 0.026 vs 0.02），
        //   没带上就会掉到走跳的空中速度 —— 这正是我把 0.333 误测成 0.286 的原因。
        if (wS) mc.player.setSprinting(true);
    }

    /** 把按键还原成接管前的真实状态。 */
    private void restoreRealKeys() {
        if (!keysOverridden || mc.player == null) return;
        keysOverridden = false;
        mc.options.forwardKey.setPressed(kFwd);
        mc.options.backKey.setPressed(kBack);
        mc.options.leftKey.setPressed(kLeft);
        mc.options.rightKey.setPressed(kRight);
        mc.options.jumpKey.setPressed(kJump);
        mc.options.sprintKey.setPressed(kSprint);
        mc.player.setSprinting(kSprint && mc.options.forwardKey.isPressed());
    }

    /** 空中松手后按 0.91/刻 阻力滑行到落地的水平距离。 */
    private double coastDistance(double v, int n) {
        return v * 0.91 * (1.0 - Math.pow(0.91, Math.max(0, n))) / 0.09;
    }

    /** 从当前位置/竖直速度起，还有几刻落到站立顶面。 */
    private int ticksToLand() {
        double y = mc.player.getY();
        double vy = mc.player.getVelocity().y;
        for (int t = 1; t <= 40; t++) {
            y += vy;
            vy = (vy - GRAVITY) * VERT_DRAG;
            if (y <= targetTop) return t;
        }
        return 40;
    }

    /**
     * airDrop = 「本刻该压平水平」。
     * <p>注入速度模式：本刻就是最近点时才压平（落点最准）。
     * <p>真实按键模式：松开前进后会靠阻力继续滑行 {@link #coastDistance} 那么多格，
     * 所以要<b>提前</b>松手 —— 判据是「滑行距离刚好够到目标中心」。
     */
    private void updateAirDrop() {
        if (mc.player == null || mode != Mode.JUMP || mc.player.isOnGround()) { airDrop = false; return; }
        double dc = Math.hypot(standCenterX(target) - mc.player.getX(),
                               standCenterZ(target) - mc.player.getZ());
        boolean aboveTop = mc.player.getY() >= targetTop - 0.06;
        boolean closeEnough = dc <= standRadius(target) + 0.30;
        if (realKeys.get()) {
            // ★2.5.0 释放时机直接来自轨迹模拟：按住 holdTicks 刻，然后松手让阻力把落点收在面上
            airDrop = holdCounter > holdTicks;
        } else {
            double nextDc = Math.abs(dc - injectSpeed);
            airDrop = aboveTop && closeEnough && (nextDc >= dc || dc <= 0.08);
        }
    }

    // ===================== 记录 / 复刻 =====================

    /**
     * 快捷键入口（写法与「开箱测试」「古城飞行」一致：KeyEvent + KeybindSetting）。
     *
     * <p><b>记录</b>：按一次开始记录，之后每一次「被接受的左键点击」（也就是真正触发跑酷的那一下）
     * 都会按顺序记进 {@link #recorded}；再按一次结束、写文件。记录已结束时再按，会清空并重开一段。
     *
     * <p>只记「被接受的点击」，不记被忽略的（主手拿东西 / 已有跑酷进行中）—— 那些点模块根本没跑，
     * 记进去复刻时必然对不上。
     */
    @EventHandler
    private void onKey(KeyEvent event) {
        if (event.action != KeyAction.Press || mc.currentScreen != null) return;

        // ★2.6.1 执行轨迹：把上一步点击规划好的固定轨迹真正跑起来
        if (false && execKey.get().isPressed()) {
            if (planArmed && target != null) {
                planArmed = false;
                planPhase = 0;
                planReady = true;
                mode = Mode.JUMP;
                event("EXEC 执行已规划轨迹 target=" + target.toShortString());
                info("§b[自动跑酷] 开始执行轨迹。");
            }
            return;
        }

        if (clearKey.get().isPressed()) {
            recorded.clear();
            replayIndex = 0;
            replayWait = 0;
            warnedEmpty = false;
            saveRecord();
            event("REC_CLEAR");
            info("§e[自动跑酷] 记录已清空。");
            return;
        }
        if (!recordKey.get().isPressed()) return;

        if (recording) {
            recording = false;
            saveRecord();
            event("REC_STOP " + recorded.size());
            info("§b[自动跑酷] 记录结束，共 " + recorded.size() + " 个点（已写入文件）。");
        } else {
            recorded.clear();
            replayIndex = 0;
            replayWait = 0;
            warnedEmpty = false;
            recording = true;
            event("REC_START");
            info("§b[自动跑酷] 开始记录。现在开始每次左键点方块都会被记下；再按一次结束。");
        }
    }

    /** 记录一个被接受的点击。 */
    private void recordPoint(BlockPos bp, boolean climb) {
        recorded.add(new Rec(bp, climb));
        event("REC + " + bp.toShortString() + (climb ? " 可攀爬" : "") + " (" + recorded.size() + ")");
    }

    /**
     * 复刻模式的空闲推进：{@code mode == NONE} 时每刻调用一次。
     *
     * <p>有记录且不在记录中 → 按顺序取下一个点开跑；跑完最后一个点后按 {@link #replayLoop} 决定
     * 是回到第一个点还是停下。点到点之间留 {@link #replayGap} 刻让人站稳（服务端位置同步也需要时间）。
     */
    private void tickReplay() {
        if (recording) return;
        if (recorded.isEmpty()) {
            if (!warnedEmpty) {
                warnedEmpty = true;
                event("REPLAY 记录为空");
                info("§e[自动跑酷] 复刻模式：还没有记录点。先按「记录快捷键」录一段。");
            }
            return;
        }
        if (replayFailed && replayAbortOnFail.get()) return;

        if (replayIndex >= recorded.size()) {
            if (replayLoop.get()) {
                replayIndex = 0;
                event("REPLAY 循环回第 1 点");
            } else {
                if (!warnedEmpty) {
                    warnedEmpty = true;
                    event("REPLAY_DONE " + recorded.size());
                    info("§a[自动跑酷] 复刻完成：共 " + recorded.size() + " 个点。");
                }
                return;
            }
        }
        if (replayWait > 0) {
            replayWait--;
            return;
        }

        Rec r = recorded.get(replayIndex);
        replayIndex++;
        replayWait = replayGap.get();

        boolean climb = r.climb() && allowClimb.get()
            && mc.world != null && isClimbable(mc.world.getBlockState(r.pos()));
        event("REPLAY " + replayIndex + "/" + recorded.size() + " -> " + r.pos().toShortString()
            + (climb ? " 攀爬" : " 跳跃"));
        if (climb) startClimb(r.pos());
        else startJump(r.pos());
    }

    private Path recordPath() {
        return Path.of(System.getProperty("user.home"), ".fuyi", "autoparkour_record.txt");
    }

    /** 把记录写成一行一个点：{@code x y z climb}，方便手改。 */
    private void saveRecord() {
        Path p = recordPath();
        try {
            Files.createDirectories(p.getParent());
            List<String> lines = new ArrayList<>();
            lines.add("# 自动跑酷记录点：x y z climb(0/1)  共 " + recorded.size() + " 点  " + LocalTime.now());
            for (Rec r : recorded) {
                lines.add(r.pos().getX() + " " + r.pos().getY() + " " + r.pos().getZ() + " " + (r.climb() ? 1 : 0));
            }
            Files.write(p, lines, StandardCharsets.UTF_8);
        } catch (IOException e) {
            flog("REC_SAVE_FAIL " + e);
        }
    }

    private void loadRecord() {
        recorded.clear();
        Path p = recordPath();
        if (!Files.isRegularFile(p)) return;
        try {
            for (String line : Files.readAllLines(p, StandardCharsets.UTF_8)) {
                String s = line.trim();
                if (s.isEmpty() || s.startsWith("#")) continue;
                String[] a = s.split("\\s+");
                if (a.length < 3) continue;
                recorded.add(new Rec(
                    new BlockPos(Integer.parseInt(a[0]), Integer.parseInt(a[1]), Integer.parseInt(a[2])),
                    a.length >= 4 && "1".equals(a[3])));
            }
            event("REC_LOADED " + recorded.size());
        } catch (Exception e) {
            flog("REC_LOAD_FAIL " + e);
        }
    }

    // ===================== 触发 =====================

    @EventHandler
    private void onStartBreaking(StartBreakingBlockEvent event) {
        if (mc.player == null || mc.world == null) return;
        if (mode != Mode.NONE) {
            flog("TRIGGER 忽略：已有进行中的跑酷（mode=" + mode + "）");
            return;
        }
        if (!mc.player.getMainHandStack().isEmpty()) {
            flog("TRIGGER 忽略：主手不是空的（" + mc.player.getMainHandStack().getName().getString() + "）");
            return;
        }
        if (!(mc.crosshairTarget instanceof net.minecraft.util.hit.BlockHitResult)) {
            flog("TRIGGER 忽略：准星没指向方块");
            return;
        }
        BlockPos bp = event.blockPos;
        if (bp == null) return;
        BlockState st = mc.world.getBlockState(bp);
        if (st.isAir()) return;

        event.setCancelled(true);
        event("TRIGGER 命中 " + bp.toShortString() + " 方块=" + st.getBlock().getName().getString()
            + " 可攀爬=" + isClimbable(st));

        // ★2.3.83 记录：只记「被接受的点击」，这样复刻时点和实际跑过的完全一致
        if (recording) recordPoint(bp, isClimbable(st));

        // ★2.3.83 复刻模式下由模块自己按记录推进，手动点击不接管（否则会和复刻抢目标）
        if (runMode.get() == RunMode.REPLAY) {
            event("TRIGGER 忽略：复刻模式下手动点击不接管（记录点 " + recorded.size() + " 个）");
            return;
        }

        if (allowClimb.get() && isClimbable(st)) startClimb(bp);
        else startJump(bp);
    }

    // ===================== 每刻主逻辑 =====================

    @EventHandler
    private void onPreTick(TickEvent.Pre event) {
        if (mc.player == null || mc.world == null) return;
        InputBridge.tick();

        // ★2.3.83 复刻模式：空闲时自动推进到下一个记录点（放在空闲守卫之前，
        //   否则 mode==NONE 会直接 return，永远开不了下一段）。
        if (mode == Mode.NONE && runMode.get() == RunMode.REPLAY) tickReplay();

        if (mode == Mode.NONE) {
            // ★ 空闲守卫：没有点过（mode=NONE）时，本模块**绝不碰玩家** ——
            //   不注入速度、不写输入包、不改视角、不动疾跑。哪怕功能开着也一样。
            //   （之前 stopControl 里写全 false 的输入，会在松手那一 tick 把玩家按住的方向键吃掉，
            //     表现就是「失败了像被定在原地」；现在改成按真实按键交还。）
            if (idleCheckPending) {
                idleCheckPending = false;
                flog("IDLE 空闲守卫：mode=NONE —— 不写输入 / 不注入速度 / 不锁视角");
            }
            return;
        }

        ticks++;
        if (ticks > timeout.get()) {
            abort("超时（" + ticks + " 刻）仍未完成，目标 " + target.toShortString());
            return;
        }

        checkSetback();
        if (mode == Mode.NONE) return;   // checkSetback 可能已中止并交还控制
        prevVy = mc.player.getVelocity().y;

        computeWant();

        // 不是我们起跳却离地（走出边缘 / 被服务端拉回）→ 别在空中继续硬推，直接交还控制。
        if (!mc.player.isOnGround() && launchSpeed == 0.0 && airTick >= 2
            && (mode == Mode.JUMP || mode == Mode.CLIMB_APPROACH)) {
            abort(String.format("非起跳状态离地 %d 刻（走出边缘或被拉回），交还控制", airTick));
            return;
        }

        // ★2.3.80 先判到达，再考虑起跳。
        //   之前顺序反了：落在目标方块上的那一 tick 会「一边 ARRIVED 一边又 jump()」——
        //   dist 只有 0.2 却因为 `farEnough` 里的 `|| !canBack` 判定可跳，多跳一记前冲，
        //   人就顺着惯性从方块另一侧冲下去（用户报的「每次都要多跳一下，以至于从方块上冲下去」）。
        checkArrival();
        if (mode == Mode.NONE) return;   // 已到达，控制权已交还

        if (mode == Mode.CLIMB || mode == Mode.CLIMB_TOP) {
            faceClimb();   // 爬梯：面朝墙（不用位置算 atan2，避免近距离视角乱转）
        } else {
            faceTarget();
        }

        // 已经到梯顶却跨不上方块顶面 → 中止并把控制权交还玩家
        if (mode == Mode.CLIMB_TOP) {
            climbTopTicks++;
            if (climbTopTicks > CLIMB_TOP_TIMEOUT) {
                abort("已爬到梯子顶端，但 " + climbTopTicks + " 刻内没能跨上方块顶面"
                    + "（顶面高度 topY+1=" + (topY + 1) + "）");
                return;
            }
        }

        // ★起跳：原版入口。
        //   ★2.4.0 真实按键模式：不自己调 jump()，而是按住空格 ——
        //   Input.tick() 会读到它、this.jumping 变 true、原版 tickMovement 走它自己的起跳路径，
        //   服务端看到的和真人按空格完全一样。
        boolean wantJumpNow = wJ && mc.player.isOnGround();
        if (wantJumpNow) {
            mc.player.jump();
            airTick = 0;
            launchSprint = wS;
            stuckTicks = 0;
            if (mode == Mode.JUMP) {
                flog(String.format("JUMP dist=%.2f dY=%.2f reach=%.2f launch=%.3f sprint=%b",
                    snapDist, snapDY, snapReach, launchSpeed, wS));
            } else {
                flog(String.format("JUMP(%s) dist=%.2f feetY=%.2f 跳上去抓梯子",
                    mode, snapDist, mc.player.getY()));
            }
        }

        checkStuck();

        if (verboseLog.get() && mode != Mode.NONE) {
            int airN = airTicks(Math.max(0.0, snapDY));
            flog(String.format(
                "TICK mode=%s onG=%b pos=(%.2f,%.2f,%.2f) dist=%.2f dY=%.2f vy=%.3f "
                    + "F=%b B=%b J=%b S=%b airDrop=%b hv=%.3f launch=%.3f airTick=%d reach=%.2f airN=%d bridge=%b stuck=%d",
                mode, snapOnGround, mc.player.getX(), mc.player.getY(), mc.player.getZ(),
                snapDist, snapDY, mc.player.getVelocity().y,
                wF, wB, wJ, wS, airDrop, injectSpeed, launchSpeed, airTick, snapReach, airN,
                InputBridge.ok(), stuckTicks));
        }
        if (mode != Mode.NONE && ticks % 20 == 0) {
            System.out.println(String.format(
                "[AutoParkour] SNAP dist=%.2f dY=%.2f onG=%b reach=%.2f J=%b S=%b drop=%b",
                snapDist, snapDY, snapOnGround, snapReach, wJ, wS, airDrop));
        }
    }

    /** 算出本刻期望输入（wF/wB/wJ/wS）与注入水平速度。 */
    private void computeWant() {
        ClientPlayerEntity p = mc.player;
        injectVy = Double.NaN;   // 默认保留原版竖直速度；只有爬梯分支会覆盖成 CLIMB_UP
        double tx = standCenterX(target), tz = standCenterZ(target);
        double dist = Math.hypot(tx - p.getX(), tz - p.getZ());
        double feetY = p.getY();
        double dY = targetTop - feetY;
        boolean onGround = p.isOnGround();
        double dc = Math.hypot(tx - p.getX(), tz - p.getZ());   // 到站立面中心的水平距离
        passedTarget = !Double.isNaN(lastTargetDist) && dc > lastTargetDist + 1.0e-4;
        lastTargetDist = dc;

        switch (mode) {
            case JUMP -> {
                int airN = airTicks(Math.max(0.0, dY));
                boolean canSprint = speed.get() >= 0.25;
                // 这次跳跃用疾跑跳还是走跳 —— 由输入包报的 sprint 决定，服务端据此预测，所以速度不能自由缩放。
                boolean useSprint = canSprint && dist > 1.2;
                double reach = jumpReach(useSprint, airN);

                snapDist = dist;
                snapDY = dY;
                snapReach = reach;
                snapOnGround = onGround;

                boolean canBack = canBackUp();
                if (onGround) airTick = 0;

                if (!onGround) {
                    // ---------- 空中：固定注入实录标定的空中水平速度 ----------
                    // 之前按 ×0.91 衰减是错的（实录里空中几乎不衰减，稳定在 0.333），
                    // 那正是「4 格跳不过去」的直接原因。
                    airTick++;
                    // airSpeed==0 表示这不是我们发起的跳跃（走出边缘/被拉回）：不要硬注入 0 把水平掐死，
                    // 沿用当前水平速度保持原版惯性；下面会在几刻内判定失败并交还控制。
                    // ★2.4.3 真实按键模式：速度是原版算的，直接读真实值，别再套标定常量
                    if (realKeys.get()) {
                        airSpeed = Math.hypot(mc.player.getVelocity().x, mc.player.getVelocity().z);
                        injectSpeed = airSpeed;
                    } else {
                        injectSpeed = airSpeed > 0
                            ? airSpeed
                            : Math.hypot(mc.player.getVelocity().x, mc.player.getVelocity().z);
                    }
                    holdCounter++;   // ★2.5.0 记录已经按住前进几刻
                    wF = true; wB = false; wJ = false;
                    wS = launchSprint;
                } else if (runUp.get() && !runUpDone && canBack && dist < runUpDist.get()) {
                    // ---------- 助跑①：倒着走拉开距离（面向目标，输入报 backward） ----------
                    // ★2.4.2 除了「太近」，「前方地面就要断」也进来助跑。
                    // ★2.4.4 条件改成每刻重算（见 shouldBackUp）：旧版那个一次性锁 runUpDone
                    //   导致「跑着跑着才发现前面没路」时再也退不回去 —— 就是用户报的
                    //   「好几个跳跃都不后退，明明在方块边缘」。
                    if (!runUpLogged) {
                        runUpLogged = true;
                        flog(String.format("RUNUP 开始后退助跑 dist=%.2f 跑道=%.2f格 站立射程=[%.2f,%.2f] 目标=%s",
                            dist, runwayAhead(), jumpRange(groundV, useSprint, airN)[0],
                            jumpRange(groundV, useSprint, airN)[1], target.toShortString()));
                    }
                    sprintTicks = 0;
                    launchSpeed = 0.0;
                    airSpeed = 0.0;
                    wF = false; wB = true; wJ = false; wS = false;
                    groundStep(GROUND_ACCEL_WALK, WALK_EQ);
                    injectSpeed = groundV;
                } else {
                    // ---------- 助跑②：疾跑接近 → 进射程起跳 ----------
                    // ★2.4.4 这里不再锁 runUpDone（由 shouldBackUp 负责）。
                    // ★2.4.6 也【不】在这里打「RUNUP 结束」—— 那个分支每刻都可能走到，
                    //   会导致日志每刻翻转（t=545~569 的死循环就是这么看出来的，但真正的锁必须由
                    //   shouldBackUp 的提交机制来关）。结束日志已移进 finishRunUp()。
                    runUpLogged = false;
                    runUpTicks = 0;
                    sprintTicks++;
                    wF = true; wB = false;
                    wS = useSprint;

                    // ★回退：恢复 2.3.83 的射程判据（注入速度版）
                    groundStep(useSprint ? GROUND_ACCEL_SPRINT : GROUND_ACCEL_WALK,
                              useSprint ? SPRINT_EQ : WALK_EQ);
                    double launchNow = groundV + (useSprint ? SPRINT_BOOST : 0.0);
                    double airNow = useSprint ? SPRINT_AIR : WALK_AIR;
                    double reachNow = launchNow + airNow * Math.max(0, airN - 1);
                    snapReach = reachNow;
                    boolean farEnough = dist >= MIN_LAUNCH_DIST;
                    boolean withinReach = dist <= reachNow + REACH_SLACK;
                    wJ = farEnough && withinReach;
                    if (wJ) {
                        launchSpeed = launchNow;
                        airSpeed = airNow;
                        injectSpeed = launchSpeed;
                        flog(String.format("JUMP dist=%.2f dY=%.2f reach=%.2f launch=%.3f sprint=%b",
                            dist, dY, reachNow, launchSpeed, useSprint));
                    } else {
                        injectSpeed = groundV;
                        launchSpeed = 0.0;
                        airSpeed = 0.0;
                    }
                }
            }
            case CLIMB_APPROACH -> {
                // 走到梯子/藤蔓所在列；靠近就按住跳跃**跳上去抓住**
                // （实录 t=107：用户就是疾跑跳过去、在上升途中撞进梯子格抓住的）
                //
                // ★2.3.80：改成「疾跑接近 + 遇沟先跳」。
                //   实录 t=2593：之前恒定 hv=0.100、wS=false，走到梯子前的落差上直接掉进坑底，
                //   然后在坑底原地弹跳（梯子在 y=-55，坑底 y=-60，差 5 格根本够不到）到超时。
                //   真实玩家是疾跑过去、在边沿起跳过沟，上升途中撞进梯子格抓住。
                if (mc.player.isOnGround()) airTick = 0; else airTick++;
                boolean sprintApproach = dist > 1.6 && speed.get() >= 0.25;
                wF = true; wB = false; wS = sprintApproach;
                if (!onGround && launchSpeed > 0.0) {
                    // 已经为过沟起跳：空中保持标定水平速度，别掉速
                    wJ = false; wS = launchSprint;
                    injectSpeed = airSpeed;
                } else {
                    groundStep(sprintApproach ? GROUND_ACCEL_SPRINT : GROUND_ACCEL_WALK,
                               sprintApproach ? SPRINT_EQ : WALK_EQ);
                    boolean gap = gapAhead();
                    // ★2.4.1 同样要先把速度拉起来再跳过沟（静止跳过沟必然掉进去）
                    boolean readyToLeap = groundV >= (sprintApproach ? SPRINT_EQ : WALK_EQ) * 0.85;
                    wJ = dist < 2.0
                        || (gap && readyToLeap && dist <= jumpReach(sprintApproach, airTicks(0)) + REACH_SLACK);
                    if (wJ) {
                        // 起跳刻要有足够水平位移，且输入包报的 sprint 必须和实际一致
                        launchSpeed = groundV + (sprintApproach ? SPRINT_BOOST : 0.0);
                        injectSpeed = launchSpeed;
                    } else {
                        injectSpeed = groundV;
                        launchSpeed = 0.0;
                    }
                    airSpeed = sprintApproach ? SPRINT_AIR : WALK_AIR;
                }
                snapDist = dist; snapDY = 0; snapReach = 0; snapOnGround = onGround;
                if (mc.player.isClimbing() || isPlayerOnClimbable()) {
                    mode = Mode.CLIMB;
                    event("APPROACH->CLIMB target=" + target.toShortString() + " topY=" + topY
                        + " feetY=" + String.format("%.2f", mc.player.getY()));
                }
            }
            case CLIMB, CLIMB_TOP -> {
                // ★2.3.78：不再依赖原版的 horizontalCollision/jumping（实测两者都不成立，人是自由落体），
                //   直接注入竖直 0.2/刻上爬；水平只按固定朝向轻推（保持输入包与位移一致）。
                wF = true; wB = false; wJ = true; wS = false;
                injectSpeed = 0.15;
                injectVy = (mode == Mode.CLIMB) ? CLIMB_UP : Double.NaN;
                snapDist = dist; snapDY = 0; snapReach = 0; snapOnGround = onGround;
                if (mode == Mode.CLIMB && mc.player.getY() >= topY - 0.05) {
                    mode = Mode.CLIMB_TOP;
                    climbTopTicks = 0;
                    event("CLIMB->CLIMB_TOP 已到梯顶 feetY=" + String.format("%.2f", mc.player.getY())
                        + " topY=" + topY + "（开始跨上方块顶面）");
                }
            }
            default -> {
                wF = wB = wJ = wS = false;
                injectSpeed = 0.0;
            }
        }
        wasOnGround = onGround;
    }

    /**
     * 转向目标（yaw = atan2(dz,dx) − 90 的等价式）。倒走时也保持面向目标，靠输入包的 backward 表达后退。
     *
     * <p><b>近距离死区</b>：站到目标格中心附近时 dx/dz 只剩 ±0.01，{@code atan2} 每刻翻符号 →
     * yaw 180° 乱跳（用户报的「疯狂在下面旋转」）→ 注入的水平速度方向每刻反向 → 人在原地抖。
     * 所以水平距离小于 {@link #YAW_DEADZONE} 时保持上一刻朝向不动。
     */
    private void faceTarget() {
        double dx = standCenterX(target) - mc.player.getX();
        double dz = standCenterZ(target) - mc.player.getZ();
        if (Math.hypot(dx, dz) < YAW_DEADZONE) return;
        mc.player.setYaw((float) Math.toDegrees(Math.atan2(dz, dx)) - 90f);
        mc.player.setPitch(0f);
    }

    /**
     * 爬梯专用朝向：<b>面朝墙</b>（而不是朝向梯子格中心）。
     *
     * <p>梯子方块是 {@code HorizontalFacingBlock}，其 {@code HORIZONTAL_FACING} 指向「空地那一侧」，
     * 墙就在它的反方向。爬梯时要一直朝墙推（按前进），既符合玩家直觉，也让服务端预测对得上。
     * 找不到朝向属性（藤蔓等）时退回 {@link #faceTarget()}。
     */
    private void faceClimb() {
        net.minecraft.util.math.Direction into = null;
        try {
            BlockState st = mc.world.getBlockState(target);
            if (st.contains(net.minecraft.state.property.Properties.HORIZONTAL_FACING)) {
                into = st.get(net.minecraft.state.property.Properties.HORIZONTAL_FACING).getOpposite();
            }
        } catch (Throwable ignored) {
        }
        if (into == null) {
            faceTarget();
            return;
        }
        // look = (-sin(yaw), cos(yaw))；要 look = (dx, dz) ⇒ yaw = atan2(-dx, dz)
        mc.player.setYaw((float) Math.toDegrees(Math.atan2(-into.getOffsetX(), into.getOffsetZ())));
        mc.player.setPitch(0f);
    }

    /**
     * 能不能再往后退：目标反方向 {@link #BACK_PROBE} 格处
     * <b>脚下要有方块</b>（否则是边沿，退下去就掉）且脚下/头部不能是实体方块（墙）。
     */
    // ===================== ★2.6.0 固定轨迹（用户："不管你站在方块哪里，都走到疾跑开始的点，
    //   然后完全一板一眼地按轨迹进行"） =====================
    //  以前轨迹是「从玩家当前位置出发」逐刻现算的，于是站在方块前/后/中间三种位置得到三条完全不同的解，
    //  判据也就跟着到处漏。现在先【固定】一条轨迹，再让玩家去执行它：
    //    加速起点 planStart ──疾跑──> 起跳点 planTakeoff ──跳──> 落点 planLand(目标中心)
    //  不论玩家初始在哪，都先走到 planStart，再一板一眼走完。

    /** 计划：0=走到加速起点，1=疾跑冲刺，2=已起跳(空中)。 */
    private int planPhase = 0;
    /** ★2.6.1 轨迹已规划、等执行快捷键。 */
    private boolean planArmed = false;
    /** ★2.6.7 点击时玩家站立的那个方块 + 它的顶面高度 —— 加速段就贴在这个面上。 */
    private BlockPos planSrcBlock = BlockPos.ORIGIN;
    private double planSrcTop = 0.0;
    /** ★2.6.6 规划时用的起跳速度 / 空中速度 / 滞空刻数 —— 画弧线与判据共用同一组。 */
    private double planLaunch = 0.486, planAir = SPRINT_AIR;
    private int planN = 12;
    private double planStartX, planStartZ;
    private double planTakeoffX, planTakeoffZ;
    private boolean planReady = false;

    /** 把速度从起步拉到满速需要的跑道（格）。 */
    private static final double RUNUP_LEN = 2.0;
    /** 起跳点离边缘保留多少格（保证还站在实地上）。 */
    private static final double EDGE_KEEP = 0.35;
    private static final double START_TOL = 0.30;
    private static final double TAKEOFF_TOL = 0.12;

    /** 朝某个水平点转向。 */
    private void facePoint(double x, double z) {
        double dx = x - mc.player.getX();
        double dz = z - mc.player.getZ();
        if (Math.hypot(dx, dz) < 0.15) return;
        mc.player.setYaw((float) Math.toDegrees(Math.atan2(dz, dx)) - 90f);
        mc.player.setPitch(0f);
    }

    /**
     * 建立固定轨迹（每次点击/复刻只建一次）。返回可行性：false = 这条轨迹跳不到（距离超出这一跳的极限）。
     *
     * <p>起跳点 = 当前方块朝目标一侧的边缘（退 {@link #EDGE_KEEP} 格，保证还在实地上）；
     * 加速起点 = 起跳点沿反方向退 {@link #RUNUP_LEN}，并一步步往后缩到脚下有实地为止。
     */
    private boolean buildPlan(boolean sprint, int airN) {
        // ★2.6.1 固定轨迹：起跳点 / 加速起点都取在【脚下那个方块】上，与玩家站位无关。
        //   旧版 planTakeoff = player.getX() + dir*take —— 是从玩家出发算的，你指出得对。
        //   现在整条轨迹只由「脚下方块中心」和「目标方块中心」决定：
        //     加速起点 = 方块中心 − dir×(0.5−EDGE_KEEP)   （近侧边缘）
        //     起跳点   = 方块中心 + dir×(0.5−EDGE_KEEP)   （远侧/沟边）
        //     落点     = 目标方块中心
        double tx = standCenterX(target), tz = standCenterZ(target);
        // ★2.6.7 锚定在【点击时玩家站立的那个方块】上（startJump 时记下来的），
        //   而不是"此刻玩家附近"的方块 —— 否则规划后你一动，轨迹就跟着飘。
        double scx = planSrcBlock.getX() + 0.5, scz = planSrcBlock.getZ() + 0.5;
        double dx = tx - scx;
        double dz = tz - scz;
        double len = Math.hypot(dx, dz);
        if (len < 1.0e-4) return false;
        dx /= len; dz /= len;

        // ★2.6.7 加速段【只允许贴在源方块顶面上】：沿 dir 最多能走这么远还在方块内。
        //   用户："只允许它紧贴玩家点击目标时所站立的方块的表面上"。
        // ★2.6.8 起跳点必须【确实落在源方块顶面上】，而且要留够「按跳跃键晚一拍」的余量。
        //   旧 inset=0.12 + TAKEOFF_TOL=0.25：取点离边沿 0.12，触发又允许晚 0.25，
        //   叠加起来人中心已经到方块外 —— 真正的起跳发生在空中（用户："真正的起跳点还是被你规划在空中"）。
        //   现在 inset=0.20（离边沿 0.20 格）且触发容差 0.12，最坏情况中心离方块中心 0.42 格，仍在方块上。
        double inset = 0.20;
        double diagMax = (0.5 - inset) / Math.max(Math.abs(dx), Math.abs(dz));
        planTakeoffX = scx + dx * diagMax;
        planTakeoffZ = scz + dz * diagMax;
        double maxBack = diagMax * 2;    // 退到头仍在方块内

        // ★2.6.3 起跳速度 = 用【实际助跑长度】积分出来的速度，而不是疾跑满速。
        //   空中只能靠惯性，几乎没有加速能力（原版空中输入加速 0.026 对 0.91 阻力只是维持），
        //   所以起跳那一刻的速度直接决定一切；之前固定用满速 0.486 算，等于凭空多给 0.1~0.2 格/刻，
        //   弧线因此画得比实际长 —— 看着就是「超出方块」。
        double air = sprint ? SPRINT_AIR : WALK_AIR;
        int n = Math.max(1, airN);

        // ★2.6.5 空中全程按住前进 —— 这样水平速度恒定，方块到方块之间就是【一条干净的抛物线】。
        //   用户："抛物线在空中会弯折？在空中松开和不松开方向键能改变什么？空中有受力吗？"
        //   —— 空中只有重力 + 0.91 阻力；松手只会让水平速度按 0.91 衰减，那不是抛物线。
        //   所以取消「空中松手」这个机制，改为【用助跑长度决定起跳速度】：
        //     需要的起跳刻位移 = 跳跃距离 − 空中每刻 × (滞空−1)      ← 反解抛物线
        //     再由它反解出需要多长的助跑（地面加速递推）
        holdTicks = n - 1;
        double jumpDist0 = Math.hypot(tx - planTakeoffX, tz - planTakeoffZ);
        double boost = sprint ? SPRINT_BOOST : 0.0;
        double needGround = jumpDist0 - air * (n - 1) - boost;   // 助跑末速需要多少
        double a = sprint ? GROUND_ACCEL_SPRINT : GROUND_ACCEL_WALK;
        double eq = sprint ? SPRINT_EQ : WALK_EQ;
        double u = 0, runLen = 0;
        while (u < needGround && runLen < 6.0) {
            u = Math.min(u * GROUND_FRICTION + a, eq);
            runLen += u;
        }
        // 起点从起跳点沿反方向退 runLen；★2.6.7 上限 = 退完仍在源方块内
        double back = Math.min(Math.max(0, runLen), maxBack);
        if (runLen > maxBack) {
            flog(String.format("PLAN 警告：要达到落点需要 %.2f 格助跑，本方块内最多只有 %.2f 格 —— "
                + "按本方块能给的助跑算，抛物线的落点会比目标近 %.2f 格",
                runLen, maxBack * 2, (runLen - maxBack * 2)));
        }
        planStartX = planTakeoffX - dx * back;
        planStartZ = planTakeoffZ - dz * back;
        double launch = needGround + boost;
        // ★2.6.6 把规划用的这组数【存下来】，画弧线与判据逐字复用同一组，
        //   否则两边用不同的起跳速度画/算，几何上必然出现折点（用户："为什么弯折点还是在空中"）。
        planLaunch = launch;
        planAir = air;
        planN = n;
        double maxTravel = launch + air * (n - 1);

        double jumpDist = Math.hypot(tx - planTakeoffX, tz - planTakeoffZ);
        // ★2.6.5 全程按住前进 → 落点固定由起跳速度决定，不再有「空中松手」
        double bestErr = Math.abs(jumpDist - maxTravel);
        int k = n - 1;
        planPhase = 0;
        planReady = true;
        flog(String.format("PLAN 固定轨迹：加速起点=(%.2f,%.2f) 起跳点=(%.2f,%.2f) "
                + "落点=(%.2f,%.2f) 跳跃距离=%.2f 抛物线射程=%.2f 落点差=%.2f 全程按住前进 sprint=%b",
            planStartX, planStartZ, planTakeoffX, planTakeoffZ, tx, tz,
            jumpDist, maxTravel, bestErr, sprint));
        // 只有抛物线真的压在目标面上才算这条轨迹成立
        return bestErr <= landTol();
    }

    /**
     * ★2.6.3 在长度 {@code len} 的助跑里，起跳那一刻真实能拿到的水平速度。
     *
     * <p>原版地面加速递推 {@code u ← 0.546u + a}（a = 疾跑 0.130 / 走 0.100），每刻位移就是 u。
     * 逐刻累加到位移达到 {@code len} 为止，最后那一刻的 u 就是起跳速度；
     * 再加上疾跑跳自带的 +0.2 前冲。
     *
     * <p>这样规划里的速度与实际助跑长度自洽 —— 不会再有「假设满速、实际半速」的虚高。
     */
    private double runUpSpeed(double len, boolean sprint) {
        double a = sprint ? GROUND_ACCEL_SPRINT : GROUND_ACCEL_WALK;
        double eq = sprint ? SPRINT_EQ : WALK_EQ;
        double u = 0, moved = 0;
        int ticks = 0;
        while (moved < len && ticks < 60) {
            u = Math.min(u * GROUND_FRICTION + a, eq);
            moved += u;
            ticks++;
        }
        return u + (sprint ? SPRINT_BOOST : 0.0);
    }

    /**
     * ★2.6.4 空中第 t 刻结束时的累计水平位移（t=0 就是起跳那一 tick）。
     *
     * <p><b>这是画抛物线唯一正确的量。</b>之前 drawPlan 里错把
     * {@link #jumpTravel(int, int, double, double)}（「按住 k 刻的总位移」）当成「第 t 刻的位置」，
     * 于是画出来的不是抛物线，而是一段一路冲出去的直线 —— 用户看到的「加速段放在空中」就是这个。
     *
     * <p>按住前进时每刻位移 = air；松开后按原版 0.91/刻 衰减（空中几乎没有加速能力）。
     */
    private double airPos(int t, int holdK, double launch, double air) {
        double d = launch, v = air;
        for (int i = 1; i <= t; i++) {
            if (i <= holdK) {
                d += v;
            } else {
                v *= 0.91;
                d += v;
            }
        }
        return d;
    }

    /** 按固定轨迹执行本刻（仅地面）。 */
    private void runPlan(boolean sprint, int airN, double dist, double dY) {
        if (!planReady && !buildPlan(sprint, airN)) {
            // 这条轨迹跳不到（超出这一跳极限）→ 不再乱试，直接交还控制并说明
            abort(String.format("这一跳跳不到：从起跳点到目标 %.2f 格，超出极限 %.2f 格",
                Math.hypot(standCenterX(target) - planTakeoffX, standCenterZ(target) - planTakeoffZ),
                (sprint ? SPRINT_EQ + SPRINT_BOOST : WALK_EQ + GROUND_ACCEL_WALK)
                    + (sprint ? SPRINT_AIR : WALK_AIR) * Math.max(0, airN - 1)));
            return;
        }
        switch (planPhase) {
            case 0 -> {
                // ① 走到加速起点（不管你现在站在方块的哪里，都先走过去）
                double d = Math.hypot(planStartX - mc.player.getX(), planStartZ - mc.player.getZ());
                facePoint(planStartX, planStartZ);
                wF = true; wB = false; wJ = false; wS = false;
                if (d <= START_TOL) {
                    planPhase = 1;
                    flog(String.format("PLAN 到达加速起点（偏差 %.2f 格），开始疾跑冲刺", d));
                }
            }
            case 1 -> {
                // ② 疾跑冲刺到起跳点
                facePoint(planTakeoffX, planTakeoffZ);
                wF = true; wB = false; wS = sprint;
                double remain = Math.hypot(planTakeoffX - mc.player.getX(),
                                           planTakeoffZ - mc.player.getZ());
                // ★2.6.8 只有【站在地上】才能按跳；走出方块还按跳就是在空中起跳（用户指出的根源）
                if (!mc.player.isOnGround()) {
                    // 还没起跳就离地 = 冲过了起跳点。不要再按跳（那正是空中起跳），直接说明并交还控制。
                    abort(String.format("冲过起跳点还没起跳（离起跳点 %.2f 格，已离地）—— "
                        + "起跳点取在源方块顶面 %.2f，实际位置 (%.2f,%.2f)",
                        remain, planSrcTop, planTakeoffX, planTakeoffZ));
                    return;
                }
                // ★2.6.9 触发时机改成「本刻位移」而不是固定 0.12 格容差。
                //   玩家每刻前进约 0.28 格：若用固定容差，上一步还在 0.30 格外、下一步就直接跨过起跳点，
                //   而人中心即使站到方块外 0.3 格内，碰撞箱仍压着方块、原版照样 isOnGround()=true ——
                //   于是跳跃键在方块外的「空中」被按下（用户："你实际上在空中的弯折点才跳跃"）。
                //   现在只要「下一 tick 就会到达/越过起跳点」就立刻按跳，最坏提前 0.28 格、稳稳落在方块面上。
                double tickMove = Math.max(0.12, Math.hypot(mc.player.getVelocity().x,
                                                            mc.player.getVelocity().z)
                    + (sprint ? GROUND_ACCEL_SPRINT : GROUND_ACCEL_WALK));
                boolean past = remain <= tickMove;
                wJ = past;
                if (wJ) {
                    planPhase = 2;
                    holdCounter = 0;
                    launchSprint = sprint;
                    airSpeed = sprint ? SPRINT_AIR : WALK_AIR;
                    launchSpeed = groundV + (sprint ? SPRINT_BOOST : 0.0);
                    injectSpeed = launchSpeed;
                    flog(String.format("PLAN 到起跳点（偏差 %.2f 格）→ 起跳，按住前进 %d 刻后松手",
                        remain, holdTicks));
                }
            }
            default -> {
                wF = true; wB = false; wJ = false; wS = launchSprint;
            }
        }
    }

    //  之前是一堆启发式叠出来的：reach+REACH_SLACK、speedReady、standingReach、助跑窗口、airDrop 兜底。
    //  既然逐刻物理已经校准（起跳刻 v0 = 地面速度 + 0.13 + 0.2、空中 0.278、竖直 0.42/0.08/0.98），
    //  就没有理由再猜 —— 直接把这一跳的抛物线算出来，看落点是不是压在目标方块面上。

    /**
     * 落点容差：允许偏离目标中心多少格仍算「落在面上」。
     *
     * <p>★2.5.4 <b>从 0.45 收紧到 0.22</b>。0.45 正好是方块半宽 ——
     * 等于把「落在方块边缘」也算成功，弧线末端压在边上，落地余速一滑就掉下去。
     * 用户原话：「轨迹都没有落在那个面上，为什么跳啊」。现在要求落点压在中心附近，
     * 宁可多跑近一点、多调一档按住刻数，也不允许贴着边跳。
     */
    private double landTol() {
        return Math.min(0.22, standRadius(target) + 0.08);
    }

    /**
     * 起跳后「按住前进 k 刻、之后松开」的空中水平总位移（含起跳那一 tick）。
     *
     * <p>按住前进时每刻 0.278（2.4.3 实测）；松开后按原版 0.91/刻 衰减。
     */
    private double jumpTravel(int k, int n, double v0, double vAir) {
        double d = v0, v = vAir;
        for (int t = 1; t < n; t++) {
            if (t <= k) {
                d += v;
            } else {
                v *= 0.91;
                d += v;
            }
        }
        return d;
    }

    /** 本刻起跳的水平位移区间：[立刻松开前进, 一直按住前进]。 */
    private double[] jumpRange(double vGround, boolean sprint, int n) {
        double v0 = vGround + (sprint ? GROUND_ACCEL_SPRINT + SPRINT_BOOST : GROUND_ACCEL_WALK);
        double vAir = sprint ? SPRINT_AIR : WALK_AIR;
        return new double[]{
            jumpTravel(0, Math.max(1, n), v0, vAir),
            jumpTravel(Math.max(0, n - 1), Math.max(1, n), v0, vAir)
        };
    }

    /**
     * ★2.5.3 本刻要不要后退助跑（用户："有些距离就是只有后退然后加速疾跑才能跳过去"）。
     *
     * <p>两种必须后退的情况：
     * <ol>
     *   <li><b>跳了会过头</b>：一离地就松手都超出目标面（站太近）；</li>
     *   <li><b>现在够不到、但跑起来够得到、而且前面没跑道</b>：起跳那一刻的速度直接决定射程
     *       （实测满速 0.486+0.286×8≈2.8 格 / 上1格，站着只有 2.6 格），
     *       而把速度拉满要约 1.2 格跑道。如果脚下离沟边不足这段，就只能退回去重新冲。</li>
     * </ol>
     * 一旦开始退就「提交」至少 {@link #MIN_RUNUP_TICKS} 刻，避免探针抖动导致逐刻反悔。
     */
    private boolean needsRunUp(boolean sprint, double dist, int airN) {
        double tol = landTol();
        double accel = sprint ? GROUND_ACCEL_SPRINT : GROUND_ACCEL_WALK;
        double vNow = Math.hypot(mc.player.getVelocity().x, mc.player.getVelocity().z) + accel;
        double vFull = sprint ? SPRINT_EQ : WALK_EQ;
        double[] now = jumpRange(vNow, sprint, airN);
        boolean overshootNow = now[0] > dist + tol;
        boolean reachNow = now[1] >= dist - tol;

        boolean want = overshootNow || (!reachNow
            && jumpRange(vFull, sprint, airN)[1] >= dist - tol    // 跑满速够得到
            && runwayAhead() < NEEDED_RUNWAY);                    // 但前面跑道不够加速

        if (runUpTicks > 0) {                 // 已提交：至少退够刻数
            if (runUpTicks < MIN_RUNUP_TICKS || want) { runUpTicks++; return true; }
            finishRunUp("退够了", dist);
            return false;
        }
        if (dist >= runUpDist.get() + 3.0) return false;   // 离太远，先跑近（不锁死）
        if (want) { runUpTicks = 1; return true; }
        return false;
    }

    /** 从当前位置到前方沟边的距离（格），最多探 {@link #RUNWAY_PROBE} 格。 */
    private double runwayAhead() {
        double dx = (target.getX() + 0.5) - mc.player.getX();
        double dz = (target.getZ() + 0.5) - mc.player.getZ();
        double len = Math.hypot(dx, dz);
        if (len < 1.0e-4) return RUNWAY_PROBE;
        dx /= len;
        dz /= len;
        for (double d = 0.4; d <= RUNWAY_PROBE; d += 0.2) {
            BlockPos below = BlockPos.ofFloored(
                mc.player.getX() + dx * d, mc.player.getY() - 0.2, mc.player.getZ() + dz * d);
            if (mc.world.getBlockState(below).getCollisionShape(mc.world, below).isEmpty()) return d;
        }
        return RUNWAY_PROBE;
    }

    /** ★2.5.0 本刻起跳会「过头」吗（立刻松开前进都超出目标面）→ 需要后退助跑。 */
    private boolean trajectoryTooClose(boolean sprint, double dist, int airN) {
        double accel = sprint ? GROUND_ACCEL_SPRINT : GROUND_ACCEL_WALK;
        double vGround = Math.hypot(mc.player.getVelocity().x, mc.player.getVelocity().z) + accel;
        return jumpRange(vGround, sprint, airN)[0] > dist + landTol();
    }

    private double standingReach(int airN) {
        double launch = GROUND_ACCEL_SPRINT + SPRINT_BOOST;   // 0.130 + 0.200 = 0.330
        return launch + SPRINT_AIR * Math.max(0, airN - 1) + REACH_SLACK;
    }

    /**
     * ★2.4.4 / 2.4.5 / 2.4.6 本刻要不要后退助跑。
     *
     * <p><b>2.4.5</b>：{@code dist <= 站立跳射程} 时直接站跳，绝不后退 —— 连续 1 格步进的 dist 只有 1.0，
     * 旧条件（只看 dist &lt; 助跑距离）会让每一格都退 1.2 格再跑回来。
     *
     * <p><b>2.4.6 提交机制</b>：日志 t=545~569 出现了真死循环 ——
     * `RUNUP 开始 / 结束` 每刻翻转，dist 在 5.0~5.3 之间拉锯到超时。两个原因：
     * <ol>
     *   <li>探针抖动：{@link #canBackUp()} 只探身后 0.45 格、{@link #gapAhead()} 只探身前 0.7~1.3 格，
     *       玩家一后退就跨过方块边界，「前方踩空」在 true/false 之间跳变；</li>
     *   <li>距离 5.1 格还后退毫无意义（满速跳射程才 3.67 格，本来就该先跑近）。</li>
     * </ol>
     * 所以现在：**一旦开始退就提交**（至少退 {@link #MIN_RUNUP_TICKS} 刻且达到助跑距离才收手，
     * 期间不再看探针），并且**离得远时根本不考虑后退**。
     */
    private boolean shouldBackUp(double dist, boolean canBack, double standReach) {
        if (!runUp.get() || runUpDone) return false;

        // 已经在退：提交到底，直到「退够刻数 + 达到助跑距离」，或后面被堵住
        if (runUpTicks > 0) {
            if (!canBack) { finishRunUp("后面被堵住", dist); return false; }
            if (runUpTicks >= MIN_RUNUP_TICKS && dist >= runUpDist.get()) {
                finishRunUp("退够了", dist);
                return false;
            }
            runUpTicks++;
            return true;
        }

        if (dist <= standReach) { finishRunUp("站着跳就够", dist); return false; }   // 2.4.5
        if (dist > runUpDist.get() + 1.5) return false;    // 还远着呢，先跑近（不锁死，靠近了再看）
        if (!gapAhead()) return false;                     // 前方有路 → 直接跑
        if (!canBack) { finishRunUp("后面是空的", dist); return false; }
        runUpTicks = 1;
        return true;
    }

    private void finishRunUp(String why, double dist) {
        runUpDone = true;
        runUpTicks = 0;
        if (runUpLogged) {
            runUpLogged = false;
            flog(String.format("RUNUP 结束（%s）dist=%.2f", why, dist));
        }
    }

    private boolean canBackUp() {        ClientPlayerEntity p = mc.player;
        double dx = (target.getX() + 0.5) - p.getX();
        double dz = (target.getZ() + 0.5) - p.getZ();
        double len = Math.hypot(dx, dz);
        if (len < 1.0E-3) return false;
        double nx = p.getX() - dx / len * BACK_PROBE;
        double nz = p.getZ() - dz / len * BACK_PROBE;
        int fx = (int) Math.floor(nx), fz = (int) Math.floor(nz);

        BlockPos below = new BlockPos(fx, (int) Math.floor(p.getY() - 0.1), fz);
        if (mc.world.getBlockState(below).isAir()) return false;      // 后面是空的 → 边沿
        BlockPos feet = new BlockPos(fx, (int) Math.floor(p.getY() + 0.1), fz);
        if (!mc.world.getBlockState(feet).isAir()) return false;      // 后面有墙
        BlockPos head = new BlockPos(fx, (int) Math.floor(p.getY() + 1.1), fz);
        if (!mc.world.getBlockState(head).isAir()) return false;      // 后面有墙（高）
        return true;
    }

    // ===================== 位移注入 + 输入包（同一处，保证一致） =====================

    @EventHandler
    private void onPlayerMove(PlayerMoveEvent event) {
        if (mc.player == null || mode == Mode.NONE) return;
        ClientPlayerEntity p = mc.player;

        // ① 先定 airDrop（只对普通跳跃有意义）
        boolean onGround = p.isOnGround();
        double vy = p.getVelocity().y;
        if (!onGround && mode == Mode.JUMP) {
            double tcx = standCenterX(target), tcz = standCenterZ(target);
            double dc = Math.hypot(tcx - p.getX(), tcz - p.getZ());
            boolean aboveTop = p.getY() >= targetTop - 0.06;
            boolean closeEnough = dc <= standRadius(target) + 0.30;
            double nextDc = Math.abs(dc - injectSpeed);
            airDrop = aboveTop && closeEnough && (nextDc >= dc || dc <= 0.08);
        } else {
            airDrop = false;
        }

        // ② ★ 输入包：必须写在 tick 内、PlayerInputC2SPacket 之前
        publishInput();

        // ③ 注入位移：水平归我们，竖直默认保留原版（爬梯分支会覆盖成 CLIMB_UP）
        double useVy = Double.isNaN(injectVy) ? vy : injectVy;
        if (!onGround) {
            if (airDrop) {
                DV.of(McApi.class).setVec(event.movement, 0, vy, 0);
                flog("AIRDROP overTarget vy=" + String.format("%.3f", vy));
                return;
            }
            double yr = Math.toRadians(p.getYaw());
            double sp = injectSpeed;
            DV.of(McApi.class).setVec(event.movement, -Math.sin(yr) * sp, useVy, Math.cos(yr) * sp);
            return;
        }

        double yr = Math.toRadians(p.getYaw());
        double sp = injectSpeed * (wB ? -1.0 : 1.0);   // 倒走 = 沿 yaw 反向
        DV.of(McApi.class).setVec(event.movement, -Math.sin(yr) * sp, useVy, Math.cos(yr) * sp);
    }

    private void publishInput() {
        if (!InputBridge.ok()) return;
        if (airDrop) {
            InputBridge.set(false, false, false, false, false, false, false);
            mc.player.setSprinting(false);
            return;
        }
        InputBridge.set(wF, wB, false, false, wJ, false, wS);
        mc.player.setSprinting(wS);
    }

    // ===================== 到达 / 登顶 / 卡死 =====================

    private void checkArrival() {
        if (mc.player == null) return;
        if (mode == Mode.JUMP) {
            // ★2.3.81 判定改成「到站立面中心的水平偏差 + 站在站立面高度上」。
            //   之前用 `(int)floor(x)==target.getX()` 判定「在目标格内」，
            //   对避雷针/栅栏这种细碰撞箱来说，人站在格子边上但没站在柱子上，也会被判成已到达，
            //   然后松开控制让人滑下去；反过来栅栏顶面在 1.5 格时又永远判不到（用 targetTop 修掉）。
            double dc = Math.hypot(standCenterX(target) - mc.player.getX(),
                                   standCenterZ(target) - mc.player.getZ());
            double tol = Math.max(0.40, standRadius(target) + 0.15);
            if (mc.player.isOnGround() && dc <= tol
                && Math.abs(mc.player.getY() - targetTop) < 0.25) {
                event(String.format("ARRIVED 已落到 %s 站立顶面=%.3f 水平偏差=%.2f",
                    target.toShortString(), targetTop, dc));
                info("§a[自动跑酷] 已精准落到 " + target.toShortString()
                    + String.format("（水平偏差 %.2f 格）", dc) + "。");
                stopControl();
            }
        } else if (mode == Mode.CLIMB || mode == Mode.CLIMB_TOP) {
            // ★2.3.77：`topY + 1.0` → `topY`。实录里梯子顶格 y=-57、玩家站在 -57.00 的平台，
            // 用 topY+1 的话这个条件永远不成立，会一直按着跳跃到超时。
            if (mc.player.isOnGround() && mc.player.getY() >= topY - 0.05) {
                event("CLIMBED_TOP " + target.toShortString() + " topY=" + topY
                    + " feetY=" + String.format("%.2f", mc.player.getY()));
                info("§a[自动跑酷] 已攀爬到顶并站上方块顶面 " + target.toShortString() + "（梯子顶格 Y=" + topY + "）。");
                stopControl();
            }
        }
    }

    /** 贴住目标、位置连续 {@link #STUCK_TICKS} 刻不变（且水平也没在推进）⇒ 判定登不上去。 */
    private void checkStuck() {
        if (mc.player == null || mode != Mode.JUMP) return;
        double feetY = mc.player.getY();
        boolean grounded = mc.player.isOnGround();
        boolean noProgress = !Double.isNaN(lastStuckDist) && Math.abs(snapDist - lastStuckDist) < 0.02;
        if (grounded && snapDist < STUCK_DIST
            && !Double.isNaN(lastFeetY) && Math.abs(feetY - lastFeetY) < 0.01 && noProgress) {
            stuckTicks++;
        } else {
            stuckTicks = 0;
        }
        lastFeetY = feetY;
        lastStuckDist = snapDist;
        if (stuckTicks > STUCK_TICKS) {
            abort(String.format("登不上去：贴住目标后 %d 刻位置没变（目标 %s，dY=%.2f）",
                stuckTicks, target.toShortString(), snapDY));
        }
    }

    /**
     * ★2.3.79 被服务端拉回（setback / 纠正传送）检测。
     *
     * <p>我们每刻注入的水平位移是已知量（{@link #injectSpeed}）。若本刻<b>实际</b>水平位移远大于它，
     * 说明位置不是我们推的，而是被服务端拽走的 —— Grim 判 off 后拉回就是这种特征。
     * 一旦发现立刻中止并交还控制，不要在被纠正后的新位置上继续硬推（那只会继续被判）。
     */
    private void checkSetback() {
        double x = mc.player.getX(), y = mc.player.getY(), z = mc.player.getZ();
        if (Double.isNaN(lastX)) { lastX = x; lastY = y; lastZ = z; return; }
        double actual = Math.hypot(x - lastX, z - lastZ);
        double dy = y - lastY;
        lastX = x; lastZ = z; lastY = y;
        double expect = airDrop ? 0.0 : injectSpeed;
        if (actual > expect + 0.6) {
            abort(String.format("被服务端拉回（水平）：本刻实际水平位移 %.2f 远大于我们注入的 %.2f"
                + "（目标 %s，位置 %.2f,%.2f,%.2f）", actual, expect, target.toShortString(), x, y, z));
            return;
        }
        // ★2.4.1 补上「纯竖直回弹」——日志 t=1107~1112 那种：上一刻在上升（vy≈0.42），
        //   下一刻整格被拽回起点高度，而 x/z 一模一样，所以只比水平位移的旧检测一次都没报警。
        if (!mc.player.isOnGround() && prevVy > 0.20 && dy < -0.35) {
            abort(String.format("被服务端拉回（竖直回弹）：上一刻还在上升(vy=%.2f)，本刻竖直掉了 %.2f 格"
                + "（目标 %s，位置 %.2f,%.2f,%.2f）", prevVy, -dy, target.toShortString(), x, y, z));
        }
    }

    private void abort(String reason) {
        event("ABORT " + reason);
        info("§c[自动跑酷] 中止：" + reason);
        // ★2.3.83 复刻模式下记下失败，「失败即停止复刻」时不再往下跑
        if (runMode.get() == RunMode.REPLAY) {
            replayFailed = true;
            if (replayAbortOnFail.get()) {
                event("REPLAY_STOP 第 " + replayIndex + "/" + recorded.size() + " 点失败，停止复刻");
                info("§c[自动跑酷] 复刻中止在第 " + replayIndex + " 点（共 " + recorded.size()
                    + "）。修好或改设置后再切一次模式即可重跑。");
            }
        }
        stopControl();
    }

    // ===================== 启动 / 收尾 =====================

    /**
     * ★2.3.81 目标方块的可站立顶面高度（世界坐标 Y），<b>读真实碰撞箱</b>而不是写死 {@code Y+1}。
     *
     * <p>之前一律按 {@code bp.getY() + 1.0} 算落点和到达判定，遇到非整格碰撞箱的方块就全错：
     * <ul>
     *   <li>栅栏：碰撞箱顶在 1.5 格（视觉也是 1.5）→ {@code |feetY − (Y+1)| = 0.5 > 0.25}，
     *       {@code checkArrival} 永远不成立，人明明站上去了模块还继续推 → 被推下去；</li>
     *   <li>避雷针：碰撞箱只有 4/16 × 16/16 的细柱，落点要精确到格中心才有支撑；</li>
     *   <li>台阶 0.5、地毯 1/16、土径 15/16、活板门…… 同理。</li>
     * </ul>
     * 直接问世界的碰撞箱，全部自动正确。
     */
    private VoxelShape shapeOf(BlockPos bp) {
        if (mc.world == null) return net.minecraft.util.shape.VoxelShapes.empty();
        return mc.world.getBlockState(bp).getCollisionShape(mc.world, bp);
    }

    /** 可站立顶面世界 Y。碰撞箱为空（草、花之类）时退回整格顶。 */
    private double standTop(BlockPos bp) {
        VoxelShape s = shapeOf(bp);
        if (s.isEmpty()) return bp.getY() + 1.0;
        return bp.getY() + s.getMax(Direction.Axis.Y);
    }

    /** 碰撞箱在水平面上的中心（细方块如避雷针必须瞄它，瞄格子中心会站到边上滑下去）。 */
    private double standCenterX(BlockPos bp) {
        VoxelShape s = shapeOf(bp);
        if (s.isEmpty()) return bp.getX() + 0.5;
        Box b = s.getBoundingBox();
        return bp.getX() + (b.minX + b.maxX) / 2.0;
    }

    private double standCenterZ(BlockPos bp) {
        VoxelShape s = shapeOf(bp);
        if (s.isEmpty()) return bp.getZ() + 0.5;
        Box b = s.getBoundingBox();
        return bp.getZ() + (b.minZ + b.maxZ) / 2.0;
    }

    /** 站立面在水平面上的「有效半径」（细方块越小）；用于决定空中何时该压平水平精确落下。 */
    private double standRadius(BlockPos bp) {
        VoxelShape s = shapeOf(bp);
        if (s.isEmpty()) return 0.5;
        Box b = s.getBoundingBox();
        return Math.max(0.06, Math.min(b.maxX - b.minX, b.maxZ - b.minZ) / 2.0);
    }

    private void startJump(BlockPos bp) {
        target = bp;
        targetTop = standTop(bp);
        double need = targetTop - mc.player.getY();
        // 原版起跳高度约 1.25 格（v0=0.42、g=0.08、drag=0.98）。顶面比脚高过这个数就物理上不可能，
        // 与其原地弹跳到超时，不如当场讲清楚。栅栏柱碰撞箱高 1.5 格，正是这一类。
        if (need > 1.26) {
            event(String.format("REJECT 目标 %s 站立顶面 y=%.2f 比脚高 %.2f 格，超出原版起跳高度 1.26",
                bp.toShortString(), targetTop, need));
            info(String.format("§e[自动跑酷] 这个方块站不上去：顶面 %.2f 比你现在高 %.2f 格，"
                + "原版起跳只有 1.25 格。", targetTop, need));
            stopControl();
            return;
        }
        mode = Mode.JUMP;
        resetRunState();
        event(String.format("START_JUMP target=%s 站立顶面=%.3f(y=%d) dY=%.2f 玩家=(%.2f,%.2f,%.2f)",
            bp.toShortString(), targetTop, bp.getY(), targetTop - mc.player.getY(),
            mc.player.getX(), mc.player.getY(), mc.player.getZ()));
        // ★回退：回到注入版 —— 点完立刻跑（不再有"规划/执行快捷键"这一步）
        mode = Mode.JUMP;
    }

    private boolean planSprint() {
        double d = Math.hypot(standCenterX(target) - mc.player.getX(),
                              standCenterZ(target) - mc.player.getZ());
        return speed.get() >= 0.25 && d > 1.2;
    }

    private int planAirN() {
        return airTicks(Math.max(0.0, targetTop - mc.player.getY()));
    }

    private void startClimb(BlockPos bp) {
        int y = bp.getY();
        while (isClimbable(mc.world.getBlockState(new BlockPos(bp.getX(), y + 1, bp.getZ())))) y++;
        topY = y;
        target = bp;
        mode = Mode.CLIMB_APPROACH;
        resetRunState();
        event("START_CLIMB target=" + bp.toShortString() + " topY=" + topY);
    }

    private void resetRunState() {
        ticks = 0;
        stuckTicks = 0;
        sprintTicks = 0;
        airTick = 0;
        runUpDone = false;
        runUpTicks = 0;
        runUpLogged = false;
        planReady = false;    // ★2.6.0 每次跑酷重建固定轨迹
        planPhase = 0;
        lastFeetY = Double.NaN;
        lastStuckDist = Double.NaN;
        lastX = Double.NaN;
        lastZ = Double.NaN;
        lastTargetDist = Double.NaN;
        passedTarget = false;
        groundV = 0.0;
        wasOnGround = true;
        climbTopTicks = 0;
        wF = wB = wJ = wS = airDrop = false;
        injectSpeed = 0.0;
        injectVy = Double.NaN;
        launchSpeed = 0.0;
        airSpeed = 0.0;
        launchSprint = false;
    }

    private void stopControl() {
        mode = Mode.NONE;
        target = null;
        resetRunState();
        idleCheckPending = true;
        releaseControl();
    }

    /**
     * 交还控制权 —— 到达 / 失败 / 超时 / 关模块，全部走这里。
     *
     * <p><b>关键：把输入写成「玩家当前真实按键」，不是全 false。</b>
     * 写全 false 会在松手那一 tick 把玩家正按着的方向键/跳跃键吃掉，
     * 表现就是「跑酷一失败我就像被定在原地」。同理不再强行
     * {@code setSprinting(false)} / {@code setJumping(false)} —— 疾跑状态也按玩家真实按键还原。
     */
    private void releaseControl() {
        if (mc.player == null) return;
        restoreRealKeys();   // ★2.4.0 先把真实按键还回去
        InputBridge.setFromOptions(mc.options);
        mc.player.setSprinting(mc.options.sprintKey.isPressed());
        mc.player.setJumping(mc.options.jumpKey.isPressed());
        flog("RELEASE 已把输入/疾跑/跳跃交还玩家真实按键");
    }

    // ===================== 轨迹预测渲染（参考彗星 Trajectories） =====================

    /**
     * ★2.6.2 画出已规划的固定轨迹：
     * <ul>
     *   <li>绿色小方块 = 加速起点（从这里开始疾跑）</li>
     *   <li>橙色小方块 = 起跳点（在这里起跳）</li>
     *   <li>青色小球 = 落点（目标方块中心）</li>
     *   <li>地面连线：你 → 加速起点 → 起跳点</li>
     *   <li>空中弧线：起跳点 → 落点，按规划时的逐刻位移（含按住/松手的切换点）</li>
     * </ul>
     * 只规划、还没按执行键时也照画，方便你先看轨迹再决定。
     */
    private void drawPlan(Render3DEvent event) {
        if (mc.player == null) return;
        double fy = planSrcTop;    // ★2.6.7 加速段画在【源方块顶面】上，不是玩家脚下高度
        SettingColor rp = routeColor.get();
        SettingColor tc = targetColor.get();
        SettingColor pc = pathColor.get();

        // ★2.6.7 加速段全部用橙色：起点标记、两个标记之间的连线都改成 targetColor
        event.renderer.box(planStartX - 0.13, fy + 0.02, planStartZ - 0.13,
            planStartX + 0.13, fy + 0.07, planStartZ + 0.13, tc, tc, ShapeMode.Lines, 0);
        event.renderer.box(planTakeoffX - 0.13, fy + 0.02, planTakeoffZ - 0.13,
            planTakeoffX + 0.13, fy + 0.07, planTakeoffZ + 0.13, tc, tc, ShapeMode.Lines, 0);

        // 地面段（橙色）：玩家 → 加速起点 → 起跳点
        event.renderer.line(mc.player.getX(), fy + 0.25, mc.player.getZ(),
            planStartX, fy + 0.25, planStartZ, tc);
        event.renderer.line(planStartX, fy + 0.25, planStartZ,
            planTakeoffX, fy + 0.25, planTakeoffZ, tc);

        // 空中弧线：起跳点 → 落点。★2.6.6 用 buildPlan 存下来的同一组数，
        //   水平 = planLaunch + t×planAir（全程按住前进，匀速），竖直 = 0.42 起、每刻 (v−0.08)×0.98。
        //   两者都是 t 的线性/二次函数 → 一条纯粹的抛物线，全程无折点。
        double launch = planLaunch;
        double air = planAir;
        int n = planN;
        double tx = standCenterX(target), tz = standCenterZ(target);
        double dxu = tx - planTakeoffX, dzu = tz - planTakeoffZ;
        double dl = Math.hypot(dxu, dzu);
        if (dl > 1.0e-4) { dxu /= dl; dzu /= dl; }

        double py = fy, vy = BASE_JUMP_V0;
        double px = planTakeoffX, pz = planTakeoffZ;
        for (int t = 1; t <= Math.max(2, n); t++) {
            double travel = launch + air * t;                    // 水平匀速：只有这一种才是抛物线
            double cx = planTakeoffX + dxu * travel;
            double cz = planTakeoffZ + dzu * travel;
            double ny = py + vy;
            vy = (vy - GRAVITY) * VERT_DRAG;
            event.renderer.line(px, py + 0.05, pz, cx, ny + 0.05, cz, pc);
            px = cx; pz = cz; py = ny;
        }
        // 落点标记
        event.renderer.box(tx - 0.10, targetTop + 0.02, tz - 0.10,
            tx + 0.10, targetTop + 0.07, tz + 0.10, tc, tc, ShapeMode.Lines, 0);
    }


    /**
     * ★2.3.83 画出记录路线：每个点画一个小方框（贴在真实站立面上），相邻点之间连线，
     * 当前玩家连到第一个点；复刻模式下把「下一个要跑的点」用目标框颜色高亮。
     */
    private void drawRoute(Render3DEvent event) {
        SettingColor base = routeColor.get();
        for (int i = 0; i < recorded.size(); i++) {
            BlockPos b = recorded.get(i).pos();
            double cx = b.getX() + 0.5, cz = b.getZ() + 0.5, top = standTop(b);
            boolean isNext = runMode.get() == RunMode.REPLAY && mode == Mode.NONE && i == replayIndex;
            SettingColor col = isNext ? targetColor.get() : base;
            event.renderer.box(cx - 0.28, top, cz - 0.28, cx + 0.28, top + 0.06, cz + 0.28,
                col, col, ShapeMode.Lines, 0);
            if (i == 0) {
                event.renderer.line(mc.player.getX(), mc.player.getY() + 0.3, mc.player.getZ(),
                    cx, top + 0.3, cz, base);
            } else {
                BlockPos pv = recorded.get(i - 1).pos();
                event.renderer.line(pv.getX() + 0.5, standTop(pv) + 0.3, pv.getZ() + 0.5,
                    cx, top + 0.3, cz, base);
            }
        }
    }

    @EventHandler
    private void onRender(Render3DEvent event) {
        if (mc.player == null || mc.world == null) return;

        // ★2.3.83 记录路线：随时都能看（不要求正在跑），复刻时高亮下一个点
        if (renderRoute.get() && !recorded.isEmpty()) drawRoute(event);

        // ★2.6.2 已规划的固定轨迹随时画出来（包括只规划、还没按执行键的时候）
        if (renderPath.get() && false && planReady && target != null) drawPlan(event);   // ★回退：不再画固定轨迹

        if (mode != Mode.JUMP) return;
        if (!renderPath.get() && !renderTarget.get()) return;

        ClientPlayerEntity p = mc.player;

        if (renderTarget.get()) {
            event.renderer.box(target.getX(), target.getY(), target.getZ(),
                target.getX() + 1, target.getY() + 1, target.getZ() + 1,
                targetColor.get(), targetColor.get(), ShapeMode.Lines, 0);
        }

        if (!renderPath.get()) return;
        double sp0;
        double spAir;
        double vy;
        if (p.isOnGround()) {
            double tx = standCenterX(target), tz = standCenterZ(target);
            double dist = Math.hypot(tx - p.getX(), tz - p.getZ());
            boolean useSprint = speed.get() >= 0.25 && dist > 1.2;
            sp0 = plannedLaunch(useSprint);
            spAir = useSprint ? SPRINT_AIR : WALK_AIR;
            vy = BASE_JUMP_V0;
        } else {
            Vec3d v = p.getVelocity();
            sp0 = Math.hypot(v.x, v.z);
            spAir = sp0;
            vy = v.y;
        }

        double yr = Math.toRadians(p.getYaw());
        double fx = -Math.sin(yr);
        double fz = Math.cos(yr);
        double x = p.getX(), y = p.getY(), z = p.getZ();

        double px = x, py = y, pz = z;
        for (int i = 0; i < 48; i++) {
            double sp = (i == 0) ? sp0 : spAir;
            x += fx * sp;
            y += vy;
            z += fz * sp;
            vy = (vy - GRAVITY) * VERT_DRAG;

            event.renderer.line(px, py + 0.05, pz, x, y + 0.05, z, pathColor.get());
            px = x;
            py = y;
            pz = z;

            // 撞进实体方块就停（落点）—— 落点用真实碰撞箱顶面，细方块/栅栏才对得上
            BlockPos bp = new BlockPos((int) Math.floor(x), (int) Math.floor(y + 0.1), (int) Math.floor(z));
            if (!mc.world.getBlockState(bp).isAir()) {
                double bt = standTop(bp);
                event.renderer.box(bp.getX(), bt, bp.getZ(),
                    bp.getX() + 1, bt + 0.02, bp.getZ() + 1,
                    pathColor.get(), pathColor.get(), ShapeMode.Lines, 0);
                break;
            }
            if (y < mc.world.getBottomY() - 8) break;
        }

        // 起跳点标记（地面上显示「从这里起跳」）
        if (p.isOnGround()) {
            event.renderer.box(p.getX() - 0.15, p.getY() + 0.02, p.getZ() - 0.15,
                p.getX() + 0.15, p.getY() + 0.06, p.getZ() + 0.15,
                pathColor.get(), pathColor.get(), ShapeMode.Lines, 0);
        }
    }

    // ===================== 运动学辅助 =====================

    /** 本次跳跃滞空刻数：模拟原版竖直运动（h += v，v ← (v−0.08)×0.98），返回高度回落到 dY 那刻。 */
    private int airTicks(double dY) {
        double h = 0.0;
        double v = BASE_JUMP_V0;
        for (int t = 1; t <= 60; t++) {
            h += v;
            if (v <= 0.0 && h <= dY) return t;
            v = (v - GRAVITY) * VERT_DRAG;
        }
        return 13;
    }

    /**
     * 本次跳跃能覆盖的水平距离 = 起跳那一 tick 的 {@code launch} + 之后 (N−1) 刻 × {@code air}。
     * <p>疾跑跳 N=12 → 0.617 + 0.333×11 = <b>4.28 格</b>（与实录的 4.14~4.27 吻合）；
     * 走跳 → 0.320 + 0.222×11 = 2.76 格。
     */
    private double jumpReach(boolean sprint, int airN) {
        double launch = plannedLaunch(sprint);
        double air = sprint ? SPRINT_AIR : WALK_AIR;
        return launch + air * Math.max(0, airN - 1);
    }

    /**
     * ★2.3.79 / 2.3.82 本刻地面水平位移：照抄原版摩擦递推，而不是自己编爬坡。
     *
     * <p>原版每 tick {@code updateVelocity} 把输入加速 a 加进速度 → {@code move()} 用该速度做位移 →
     * {@code travelMidAir} 再把速度乘地面摩擦 0.546。所以
     * {@code 本刻位移 = 上一刻位移×0.546 + a}，平衡值 {@code a/0.454}
     * （疾跑 0.130/0.454 = <b>0.286</b>、走 0.100/0.454 = <b>0.220</b>，与实录 0.28/0.215 吻合）。
     *
     * <p><b>2.3.82 修正</b>：递推的上一项不能再读 {@code getVelocity()} —— 实录里它每刻都≈0
     * （注入的位移没有留在速度字段里），于是速度永远停在最低档 0.130、永远加速不起来，
     * 起跳只有 0.330 而真实玩家是 0.617。改成用 {@link #groundV} 自己维护这份状态。
     */
    private double groundStep(double accel, double eq) {
        if (!wasOnGround) {
            // 刚落地：按空中的水平速度接着算，封顶平衡值
            groundV = Math.min(Math.max(groundV, airSpeed), eq);
        } else {
            groundV = Math.min(groundV * GROUND_FRICTION + accel, eq);
        }
        return groundV;
    }

    /** 起跳那一 tick 的地面位移 = 本刻地面位移 + 疾跑跳自带的 +0.2 前冲。 */
    private double plannedLaunch(boolean sprint) {
        return groundV + (sprint ? SPRINT_BOOST : 0.0);
    }

    /**
     * ★2.3.80 朝目标方向、脚前方 1 格内是否有「踩空」（碰撞箱是空的 = 沟 / 落差）。
     *
     * <p>梯子前面常有落差：直着走过去会掉下去，掉下去就再也够不到梯子了
     * （实录 t=2594 掉进 y=-60 的坑，梯子在 y=-55）。真实玩家是<b>在边沿起跳过沟</b>，
     * 上升途中撞进梯子格抓住 —— 这里就是给那次起跳做判断。
     */
    private boolean gapAhead() { return gapAhead(0.7, 1.3); }

    /**
     * ★2.5.2 可调探测距离版本。
     *
     * <p>{@code gapAhead(0.7,1.3)} 用来判断「前方有没有沟」—— 但注意跑酷里这个**本来就一直是 true**，
     * 所以它只能用来决定「要不要在沟边起跳」，绝不能当作「跨不过去」的判据
     * （我 2.5.1 就是这么用错的，导致正常跑酷被一路当成跨不过去而中止）。
     * 判断「再走一步就掉下去」要用 {@code gapAhead(0.25, 0.60)}。
     */
    private boolean gapAhead(double from, double to) {
        double dx = (target.getX() + 0.5) - mc.player.getX();
        double dz = (target.getZ() + 0.5) - mc.player.getZ();
        double len = Math.hypot(dx, dz);
        if (len < 1.0e-4) return false;
        dx /= len; dz /= len;
        for (double d = from; d <= to + 1.0e-6; d += 0.15) {
            BlockPos below = BlockPos.ofFloored(
                mc.player.getX() + dx * d, mc.player.getY() - 0.2, mc.player.getZ() + dz * d);
            if (mc.world.getBlockState(below).getCollisionShape(mc.world, below).isEmpty()) return true;
        }
        return false;
    }

    private static double clamp(double v, double lo, double hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }

    private boolean isClimbable(BlockState s) {
        Block b = s.getBlock();
        return b instanceof LadderBlock
            || b instanceof VineBlock
            || b instanceof WeepingVinesBlock
            || b instanceof TwistingVinesBlock;
    }

    /** 玩家脚部/身体所在格是否为可攀爬方块（用于「跳上去抓住梯子」的状态切换）。 */
    private boolean isPlayerOnClimbable() {
        ClientPlayerEntity p = mc.player;
        int fx = (int) Math.floor(p.getX());
        int fz = (int) Math.floor(p.getZ());
        for (int dy = 0; dy <= 1; dy++) {
            int fy = (int) Math.floor(p.getY()) + dy;
            if (isClimbable(mc.world.getBlockState(new BlockPos(fx, fy, fz)))) return true;
        }
        return false;
    }}
