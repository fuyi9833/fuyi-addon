package fuyi.modid.testfly;

import fuyi.modid.Addon;
import fuyi.modid.BaritoneBridge;
import fuyi.modid.ElytraFlight;
import fuyi.modid.McApi;
import fuyi.modid.PacketDedup;
import fuyi.modid.SeedStore;
import fuyi.modid.ancient.AncientCityChestFinder;
import fuyi.modid.ancient.AncientCityProgressStore;
import fuyi.modid.ancient.AncientCitySearch;
import fuyi.modid.ancient.CubiomesLocator;
import fuyi.modid.ancient.interaction.PacketMine;
import fuyi.modid.dynamic.DV;
import fuyi.modid.supply.ContainerAccess;
import fuyi.modid.supply.SlotUtil;
import meteordevelopment.meteorclient.events.meteor.KeyEvent;
import meteordevelopment.meteorclient.events.render.Render2DEvent;
import meteordevelopment.meteorclient.events.world.TickEvent;
import meteordevelopment.meteorclient.settings.BoolSetting;
import meteordevelopment.meteorclient.settings.DoubleSetting;
import meteordevelopment.meteorclient.settings.EnumSetting;
import meteordevelopment.meteorclient.settings.IntSetting;
import meteordevelopment.meteorclient.settings.ItemListSetting;
import meteordevelopment.meteorclient.settings.KeybindSetting;
import meteordevelopment.meteorclient.settings.Setting;
import meteordevelopment.meteorclient.settings.SettingGroup;
import meteordevelopment.meteorclient.settings.StringSetting;
import meteordevelopment.meteorclient.systems.modules.Module;
import meteordevelopment.meteorclient.systems.modules.Modules;
import meteordevelopment.meteorclient.systems.modules.combat.KillAura;
import meteordevelopment.meteorclient.systems.modules.player.AutoEat;
import meteordevelopment.meteorclient.utils.misc.Keybind;
import meteordevelopment.meteorclient.utils.misc.input.KeyAction;
import meteordevelopment.orbit.EventHandler;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.entity.Entity;
import net.minecraft.entity.damage.DamageSource;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.registry.tag.BlockTags;
import net.minecraft.registry.tag.ItemTags;
import net.minecraft.screen.slot.SlotActionType;
import net.minecraft.util.Hand;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.Heightmap;
import net.minecraft.world.biome.BiomeKeys;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;

import static meteordevelopment.meteorclient.MeteorClient.mc;

/**
 * 古城飞行（简化版古城搜索）。**两层分工，不许混**：
 *
 * <ul>
 *   <li><b>城外（本模块）</b>：选最近古城 → 枚举该城箱子坐标 → <b>整段飞行交给自动宝库那套
 *       {@link ElytraFlight}</b>（起飞/巡航/俯冲着陆全在里面，像 {@code AutoVaultRunner} 那样
 *       {@code flight.tick(client, 城x, 城z, 地表y, 巡航高度)}）→ 落地后 Baritone 挖竖井入城 →
 *       出城时 Baritone 上挖到地表 → 换下一座城。</li>
 *   <li><b>城内（「开箱测试」）</b>：全部箱子流程（清洗 / A* / 对位 / 驻留 / 掉落 / 走正 / 开箱 / 破箱 /
 *       取物 / 升井 / 脱困）由 {@code ChestTest} 的相位机执行（{@code startExternal()} /
 *       {@code tickExternal()} / {@code stopExternal()}）。</li>
 * </ul>
 *
 * <p><b>★★铁律（用户 2026-09-25 原话）</b>：
 * <ol>
 *   <li>"在古城内完完全全使用开箱测试的代码，其他的任何代码都不要有。" —— 城内只允许那一份实现；
 *       2.2.10 已把本模块历史上那套城内循环（TAKEOFF/FLY_TO/DESCEND/BREAK/PICKUP/RISE）**整段删除**。</li>
 *   <li>"起飞下降不是套用自动宝库的代码吗？" → 2.3.0 起城外的起飞/巡航/下降**整体换成
 *       {@link ElytraFlight}**（自动宝库在跑的那一只）：本模块不再自带鞘翅律注入、不再自带起飞组件、
 *       不再"关鞘自由落体"当下降 —— 鞘翅怎么动全部由 {@code flight.tick()} 说了算。</li>
 * </ol>
 *
 * <p><b>为什么换</b>：{@code ElytraFlight.tick()} 内部按<b>高度带</b>（315~500）巡航、到目标附近俯冲、
 * 近地前冲滑翔（flare）无伤落地，而且地面距离用"向下真实扫描"，<b>不依赖 getTopY</b> ——
 * 老写法用「城市列 getTopY + 30」当巡航高度，城在 300 格外区块未加载时会拿到世界底部(-64)，
 * 目标变成比人低 129 格 → 一直往地里扎（2.2.10 实测）。
 *
 * 与旧「古城搜索」的区别：去掉了独立的「古城标记」模块 + 标点文件 + 逐标点 waypoint 状态机；
 * 箱子坐标直接由 AncientCityChestFinder 枚举得到并绑定到城，不开箱测试那样自己扫世界。
 */
public class AncientCityFly extends Module {
    /**
     * 相位表：只保留"城外 + 交接 + 出城"。城内一切由「开箱测试」的相位机负责（LOOTING 期间由它驱动）。
     */
    private enum Phase {
        SELECT, DIG_UP, TAKEOFF, ENTER_FLY, ENTER_DIG, LOOTING, EXIT_FIND, EXIT_FLY, EXIT_DIG, RECOVER, DONE
    }

    /** 城内每箱怎么处理（2.0.241 新增）：开箱搜刮 / 斧子破箱。只作为参数传给「开箱测试」。 */
    public enum LootMode {
        SEARCH, BREAK
    }

    // ================= ★2.3.91（用户 2026-09-28 原话）=================
    // "将自动宝库的垂直下挖和顺着竖井返回地面增加进来作为可选择的模式，只不过更改下挖锁定的方块。"
    //   → 两件事，都照抄自动宝库（AutoVaultRunner）：
    //     ① 入城下挖方式：`自动宝库的垂直下挖` = DIG_MODE.MANUAL 的纯垂直破块
    //        （只破脚下方块、视角恒定朝下、水平速度钉 0、零水平移动，见 AutoVaultRunner.doDescendVertical）；
    //     ② 出城返回方式：`顺着竖井返回地面` = RISE_SHAFT（沿来时那条竖井垂直起飞回地表，不另挖新列，
    //        见 AutoVaultRunner.doRiseShaft）。
    //   **唯一改动 = 下挖锁定的方块**：自动宝库锁的是「第一个红陶瓦标记」(descendBaritoneGoal)，
    //   古城里没有红陶瓦 → 这里锁**入口箱那一列（箱子上方一格）**，即 `chestQueue.get(0)`。

    /** 入城下挖方式。 */
    public enum DigDownMode {
        /** 现状：交给男中音（Baritone）挖竖井到入口箱正上方。 */
        BARITONE("男中音竖井"),
        /** 纯垂直下挖，使用 PacketMine 发包驱动。保留枚举名以兼容已保存的配置。 */
        VERTICAL("竖直下挖(发包挖掘)"),
        /** 纯垂直下挖，恢复旧稳定版的 BlockBreaker 逐 tick 正常挖掘。 */
        VERTICAL_NORMAL("竖直下挖(正常挖掘)");

        private final String label;

        DigDownMode(String label) { this.label = label; }

        @Override
        public String toString() { return label; }
    }

    /** 出城（回地表）方式。 */
    public enum ExitReturnMode {
        /** 现状：在城中心附近找一列"干净"的位置，从那里挖到地表。 */
        NEW_COLUMN("新挖一列(现状)"),
        /** ★2.3.91：照抄自动宝库 RISE_SHAFT——沿"来时那条竖井"垂直起飞/挖回地表，不另挖新列。 */
        SHAFT_RETURN("顺着竖井返回地面");

        private final String label;

        ExitReturnMode(String label) { this.label = label; }

        @Override
        public String toString() { return label; }
    }

    /**
     * ★2.3.0（用户："城外整段换了"）：城外飞行 = 「自动宝库」那一只 {@link ElytraFlight}
     * （起飞 / 高度带巡航 / 接近俯冲 / flare 无伤落地 全在里面）。
     * 它只在被 {@code tick()} 调用的 tick 里动手，所以城内会话期间本模块"不 tick 它"= 它闭嘴。
     */
    private final ElytraFlight flight = new ElytraFlight();
    /**
     * ★2.3.17：「张鞘翅那一下」走 {@link ElytraTakeoff}。
     *
     * <p><b>为什么（2.3.14 探针实测，2026-09-25）</b>：自动宝库那只 {@code ElytraFlight.takeoff()} 的
     * **裸发 START** 在**服务器**上**一次都没被接受** —— 服务器会话 8 条探针结论全是
     * {@code 客户端曾滑翔=false / 服务端曾滑翔=false}，而**同一台服务器**上 {@link ElytraTakeoff}
     * （START 前后各补一发 SFH 的 {@code PlayerInput}）**两次都成功张开**；单人档里两条都能成，
     * 所以"单人好、服务器不行"的差别就落在这两发 PlayerInput 上（2.2.2 也查过同一件事）。
     *
     * <p>另外：自动宝库那条路径失败时是**每 tick** 刷 `起飞入口-I / 进入起飞流程 / 已离地`（3 行/ tick）
     * 并且每 tick 试一次 START + 初始烟花 —— 那是"严重卡顿"的直接来源；本相位改成不再在"还没滑翔"
     * 的时候调 {@code flight.tick()}，那些刷屏行也就没了。
     *
     * <p><b>只动"张鞘翅"这一下</b>：起飞判线（DIG_UP + TAKEOFF 那两段）与**起飞之后的巡航/降落**
     * 仍然完全是自动宝库那只 {@code ElytraFlight}（{@code flight.tick()}）。
     */
    private final ElytraTakeoff takeoff = new ElytraTakeoff();
    /**
     * 巡航高度带中心（格）：与自动宝库 {@code TARGET_ALTITUDE} 默认值一致（500）。
     * ElytraFlight 内部据此算 [min(315, alt-40), max(alt, floor+40)] 的高度带。
     */
    private static final int CRUISE_ALTITUDE = 500;
    /** 飞往一座城最长允许 tick（超时 = 这次入城失败，换下一座城，**不**标记已探索）。 */
    private static final int ENTER_FLY_TIMEOUT = 12000;
    /**
     * ★2.6.111：入城落地段（交给「开箱测试」平飞到竖井列顶端）的兜底超时 tick。
     * 规划 5 秒 + 下飞约 10 秒，2 分钟足够；超时 → 收飞交回 ElytraFlight 原路兜底。
     */
    private static final int ENTRY_LAND_TIMEOUT = 2400;
    /**
     * ★2.6.112：ElytraFlight 原降落（俯冲 + 抬头制动）走到**离地约 20 格**时，
     * 才把控制权交给「开箱测试」平飞到竖井列顶端。
     * 用户原话："仍然抬头制动，但是在玩家距离地面20格左右的时候，进入平飞模式"。
     */
    private static final int ENTRY_LAND_HANDOFF_HEIGHT = 20;

    // ================= ★2.3.7：起飞前处理（照抄自动宝库的 DIG_UP + TAKEOFF） =================
    // 用户质问："为什么我在密闭空间里打开古城飞行，直接换上鞘翅起飞？不应该挖到地表吗？我是不是让你完全抄自动宝库？"
    //   —— 对。2.3.0 我只搬了 ElytraFlight（飞+降落），**漏了自动宝库在它外面的两段**：
    //      ① `Phase.DIG_UP`：人在地下/密闭 → 交给男中音按 `#surface`（脚底向上第一个非空方块之上那一格）挖到地表；
    //         出口判据 `hasHeadroom() && y >= 地表-1`；**绝不在未到地表时张鞘翅**（自动宝库原文注释：
    //         "绝不在未到地表时强制起飞（旧逻辑会因 DIG_TIMEOUT 在地下张开鞘翅）"）。
    //      ② `Phase.TAKEOFF`：地表起飞前的**起飞判线** —— 从眼睛沿 `ElytraFlight.TAKEOFF_PITCH(-45°)`
    //         朝目标方向射一条 `TAKEOFF_RAY_LEN` 格线；被挡就先在 `TAKEOFF_SPOT_R` 内找空旷起飞点走过去，
    //         走不到就就地破掉阻挡（≤TAKEOFF_LINE_BREAK_MAX 格），实在无解才原地起飞兜底。
    /** 起飞所需最小头顶净空（格）。 */
    private static final int HEADROOM = 3;
    /** 起飞判线长度（格）：线上有方块就不起飞。 */
    private static final int TAKEOFF_RAY_LEN = 40;
    /** 判线被挡时，在玩家周围这个半径（格）内螺旋找空旷起飞点。 */
    private static final int TAKEOFF_SPOT_R = 12;
    private static final int TAKEOFF_SPOT_TIMEOUT = 120;
    private static final int TAKEOFF_SPOT_STALL_TICKS = 40;
    /** 判线兜底"就地破块疏通"最多破几格。 */
    private static final int TAKEOFF_LINE_BREAK_MAX = 4;

    // ================= ★② 「判线仍被挡 → 向上垫方块抬高自己」（用户 2026-09-26 要求） =================
    // 用户原话："当已经到达寻路目标也就是这一列最高时，射线仍旧被阻挡时，向上垫方块抬高自己，
    //   遇到头顶方块就挖掉，直到射线不被阻挡。"
    // 现场（2.3.43 日志实证的死循环）：上挖到顶后
    //   `起飞判线被 … 挡住 → 改道空旷起飞点（距 1.0 格）` → `已到空旷起飞点，但判线仍被挡 → 转入就地疏通`
    //   → `判线被 … 挡住且附近无空旷起飞点 → 就地破掉阻挡疏通判线（最多 4 格）` → START 反复不被接受 → 人反复下坠撞墙。
    // 本段只改"射线仍被阻挡"时的**处置方式**：判线怎么算（firstBlockingOnLine）一字未动；
    // 垫高失败一律打日志说明原因后交回既有逻辑（改道 → 就地疏通 → 原地起飞兜底），绝不在这里卡死。
    //
    // ★★2.3.52（用户 2026-09-26："男中音有稳定垫高的代码，你原封不动抄来。"）：
    //   **我自己写的那套垫高（AIM 两阶段 → 按跳键 → 静候离地 → 低头发放置包 → 自己挖头顶）整段删除。**
    //   实测（2026-09-26 16:55 那局，加载 2.3.51）：垫高启动后只打了「换手持石头」一行，此后 320 tick 一行都没有，
    //   探针全程 `onGround=false`、vy 在 +0.248/-0.374/-0.075 三点循环 —— 人物**原地连跳、一块都垫不上**。
    //   根因是我那套状态机自己锁死：`if (!p.isOnGround()) return true;` 这道硬门闸在人离地后每 tick 直接吞掉
    //   整个 tick（连改道/就地破块/原地起飞兜底一起吞），而它按下的跳键只有门闸**后面**的"已离地"分支才会松开
    //   → 按住空格连跳 → 永远不落地 → 门闸永远拦 → 死循环。
    //   现在：**把"脚上一格"作为目标交给男中音**，由它自己的 `Moves.PILLAR` / `MovementPillar`
    //   （潜行 → 居中 → 起跳 → 低头对准脚下 → 右键放置；头顶那格由 `Movement.prepared` 左键挖掉）
    //   在它自己的 PathExecutor 里执行（见 {@link fuyi.modid.BaritoneBridge#pillarUpTo}）。
    //   我们这边只剩三件事：① 出发时打一行；② 每 tick 看"脚高是否 +1 / 男中音是否在忙"；
    //   ③ 男中音明说给不出这一格（不忙、人也没升高，重发若干次仍如此）→ 打日志放弃，交回既有兜底。
    //   ★我这边**一个跳键/攻击键都不再按**（原来的按键自锁从根上消失）。
    //   ★为什么不能"把男中音的源码贴进来"（如实登记，避免下次又走弯路）：本工程编译期只依赖
    //     `meteordevelopment:baritone`（compileOnly），而该制品**内部类是混淆的**
    //     （javap 实证 `MovementHelper.a(...)`、`CalculationContext.a(...)`），只有 `baritone.api.*` 可读
    //     → 贴 `MovementPillar.java` 根本编译不过；能真正跑到男中音那套代码的唯一方式就是给它目标。
    // ★2.3.45/2.3.46 已删掉的那几条"我自己加的绝对上限/限时"（12 格上限、900t 总超时、200t 无进展、
    //   100t 单格挖掘、40t 起跳等待、10t 换手、同一格 3 次放置）**不会因为这次改动回来**：
    //   新实现里唯一的"放弃"判据是「男中音不忙 + 人没升高 + 重发若干次」= 它自己给不出这一格，
    //   放弃后接的是既有兜底动作（不是原地干等）。
    /** ② 放弃垫高的原因口径（日志里必须写清是哪一种）。 */
    private static final String GIVEUP_NO_PATH = "男中音给不出垫高路径";
    private static final String GIVEUP_NO_BARITONE = "没装男中音";
    /**
     * ② 节流进度日志的间隔（单位：tick）：每这么多 tick 打一行"进行中"。
     * ★它**只是日志节拍**：不参与任何判定、不倒计时、不会因为到达这个数就放弃/改变行为。
     */
    private static final int TAKEOFF_PILLAR_PROGRESS_TICKS = 40;
    /**
     * ② 刚发出"脚上一格"目标后，给男中音多少 tick 起算/启程（这段时间里"不忙"不算失败）。
     * ★不是限时：它只用于把"目标刚发出"与"男中音确实给不出路"区分开。
     */
    private static final int TAKEOFF_PILLAR_BUSY_GRACE = 5;
    /** ② 同一格最多重发几次目标；仍不升高 = 男中音给不出这一格 → 放弃并交回既有兜底。 */
    private static final int TAKEOFF_PILLAR_MAX_REISSUE = 3;
    /** ① 垫方块保留数量（用户口径：石头/原石保留 64 个；低于 64 不丢、高于 64 只丢多出来的）。 */
    private static final int PILLAR_KEEP_COUNT = 64;
    /** ① 一轮丢弃最多发出的丢弃动作数（沿用本方法 2.3.x 既有的"一次最多 12 下"口径）。 */
    private static final int TRASH_DROPS_PER_PASS = 12;
    /**
     * ★2.3.49（用户 2026-09-26："去掉"）：**上挖回地表不再有硬超时**。
     *
     * <p>原来这里是 `DIG_TIMEOUT = 900`，配 `doDigUp()` 里的 `waitTicks &gt; DIG_TIMEOUT * 8`
     * （= 7200 tick = **6 分钟**）兜底，超时就 `error("向上挖掘超时仍未能到达地表，已停止")`。
     * 2026-09-26 14:21~14:27 那局就是被它停掉的：玩家在 y=14 卡住（该处地表≈157）、
     * 每秒重发 `#surface` 目标共约 335 次，到点自己停。按用户口径（与 2.3.45/2.3.46 处置
     * 「垫方块抬高」限时的做法一致）**整条超时删除**：只要还在按 `digStuck &gt; 20`（1 秒无位移）
     * 重发目标就一直挖，直到真到地表才转 {@link Phase#TAKEOFF}。
     *
     * <p><b>如实登记的风险</b>：若真的永远挖不上去（头顶方块不可破坏 / 男中音假寻路），DIG_UP 会
     * **无限重试且模块不会自己停**。判活依据 = 既有的每秒一行
     * `上挖卡死 → 重发 #surface 目标 y=… surfaceMin=…`。
     */
    /** ★2.3.26：交棒"空中进入"时允许的最大高度差（脚相对箱顶+1）——高出去就让男中音继续挖。 */
    private static final int AIR_ENTRY_ALT_MARGIN = 4;
    /** 已探索标记的起始位置（第一批中心）等沿用原注释：本批搜索中心 = 开模块时玩家位置。 */
    private static final int INSIDE_CITY_SEARCH_RADIUS = 200;
    /**
     * ★2.3.106（用户 2026-09-30："落地了要展开鞘翅做什么？"）：滑翔中断时，若人**已落地**且距目标列
     * 在这个半径内，就当作"已经抵达并落地"直接进下挖，**不再武装起飞组件重张鞘翅**。
     * **这 8 格是我定的**：够覆盖落点横向偏差，又不会把"掉在半路"误判成已到达。
     */
    private static final double AT_TARGET_ON_GROUND_RADIUS = 8.0;
    private static final double INSIDE_CITY_MAX_DIST = 120.0;
    /**
     * ★2.3.3 兜底判据的门槛：深暗之域 + 在地下（y≤0）+ 最近的古城 ≤ 这个距离，也算"在古城内部"。
     * 为什么需要：古城很多房间/走廊宽 20~40 格，站在中间时最近的人造方块可能超出任何扫描半径。
     */
    private static final double INSIDE_CITY_FALLBACK_DIST = 64.0;
    private Phase phase = Phase.SELECT;

    // ---- 城/箱状态 ----
    private List<BlockPos> cities = null;     // 本批次全部古城（按距离排序，一次性加载）
    /**
     * ★2.6.78：整批候选共用的古城结构搜索会话（持有解压出来的 58 个模板的临时目录）。
     * null = 还没建 / 已释放。只在后台枚举任务里创建与使用（同一时刻只有一个枚举在跑）。
     */
    private AncientCityChestFinder.SearchSession cityScanSession = null;
    /** ★2.6.78：关模块时正好有枚举在跑 → 让那个后台任务收尾时自己关（不强抽）。 */
    private boolean cityScanSessionClosePending = false;
    private int cityIndex = 0;                // 当前城下标
    private BlockPos currentCity = null;      // 当前城中心（块坐标）
    private List<BlockPos> chestQueue = null; // 当前城箱子队列（★2.2.10：只做"列出候选"，清洗与执行都在开箱测试）
    private boolean loading = false;          // 后台枚举箱子进行中
    private long seed = 0;
    // ---- 分批东移扫图（2.0.240，用户要求）----
    // 一批 = 以 batchOrigin 为中心、半径「搜索半径」搜出来的所有古城；这一批全部处理完，
    // 就把中心往**正东**移「东移步长」（默认 16000 = 2×默认半径 8000，相邻两批正好无缝拼接、不重叠），
    // 再搜下一批。例：第一次中心 (0,100,0) → 下一批中心 (16000,100,0)。
    private BlockPos batchOrigin = null;      // 本批搜索中心
    private int batchIndex = 0;               // 第几批（0 起）
    /** ★2.3.34：上一次看到的图腾总数（-1 = 还没采样）—— 图腾消耗监视用。 */
    private int lastTotemCount = -1;
    /**
     * ★2.6.147（用户要求："给模块加上检测何时掉血，如果可以还要加上原因"）：
     * 掉血探针 —— 每 tick 比对生命值；一降就打一行（时间/相位/位置/掉多少/原因/环境）。
     * -1 = 本会话还没采样（第一 tick 只建立基线，不误报）。
     */
    private float healthProbeLast = -1.0f;
    private int healthProbeLossCount = 0;
    private float healthProbeTotalLost = 0.0f;
    private int batchesDone = 0;              // 已完成的批次数（用于「最大批次」限制）

    // ---- 通用状态（★2.2.10：城内那套状态字段已随旧循环一起删除）----
    private int waitTicks = 0;
    /**
     * ★2.6.112（用户 2026-10-22："将原来的降落代码加回来……仍然抬头制动，但是在玩家距离地面20格左右的时候，
     * 进入平飞模式"）：入城落地段是否已经把控制权交给「开箱测试」。
     * 为 false 时由 {@code ElytraFlight} 按原代码俯冲 + 抬头制动；到离地约 20 格置 true，
     * 之后 {@link #doEnterFly()} 只驱动 {@code tickExternal()}，平飞到竖井列顶端落地。
     */
    private boolean entryLandingHandedOff = false;
    /** 入城落地段已驱动 tick（{@link #ENTRY_LAND_TIMEOUT} 兜底）。 */
    private int entryLandingTicks = 0;
    /** 本座城是否已经尝试过入城落地段（失败后不再反复接管，交回 ElytraFlight 原路兜底）。 */
    private boolean entryLandingAttempted = false;
    private int trashTimer = 0;
    private int trashCooldown = 0;
    private BlockPos lastDigGoal = null;      // 竖井目标防抖

    // ---- 设置 ----
    private final SettingGroup sgGeneral = settings.getDefaultGroup();
    private final Setting<String> seedSetting = sgGeneral.add(new StringSetting.Builder()
        .name("种子")
        .description("世界种子（多人服用 /fuyi seed 设置后这里留空读取）")
        .defaultValue("")
        .build()
    );
    private final Setting<Integer> radius = sgGeneral.add(new IntSetting.Builder()
        .name("搜索半径")
        .description("以「本批搜索中心」为中心的古城搜索半径（方块）。默认 8000。")
        .defaultValue(8000).min(500).max(60000).sliderMin(500).sliderMax(30000)
        .build()
    );
    private final Setting<Integer> batchStep = sgGeneral.add(new IntSetting.Builder()
        .name("东移步长")
        .description("一批全部处理完后，下一批的搜索中心往正东移这么多格。默认 16000 = 2×默认半径 8000，"
            + "相邻两批正好无缝拼接（不重叠、不留缝）。例：中心 (0,100,0) → 下一批 (16000,100,0)。")
        .defaultValue(16000).min(1000).max(200000).sliderMin(2000).sliderMax(64000)
        .build()
    );
    private final Setting<Integer> maxBatches = sgGeneral.add(new IntSetting.Builder()
        .name("最大批次")
        .description("最多扫多少批（0 = 不限，一直往东扫到你自己关模块）。")
        .defaultValue(0).min(0).max(1000).sliderMin(0).sliderMax(100)
        .build()
    );
    private final Setting<LootMode> lootMode = sgGeneral.add(new EnumSetting.Builder<LootMode>()
        .name("处理模式")
        .description("城内每箱怎么处理：搜箱=飞到箱列正上方竖直掉落→开箱取物；破箱=斧子破坏后吸走掉落物。")
        .defaultValue(LootMode.SEARCH)
        .build()
    );
    private final Setting<Boolean> onlyAppleChests = sgGeneral.add(new BoolSetting.Builder()
        .name("只找附魔金苹果")
        .description("只把判定含附魔金苹果的箱子当目标（用 LootTableSeed 离线掷骰）；关闭 = 全城战利品箱全取。")
        .defaultValue(true)
        .build()
    );

    /**
     * ★2.6.104（用户 2026-10-21 原话："给联动自动吃和杀戮光环加上可以选择的勾选项"）：
     * 「彗星联动」要开/关哪两个模块。默认都勾上（= 2.3.41 起的原有行为）。
     *
     * <p>取消勾选的模块，本模块**一律不碰**（不代你开、也不代你关）——你手动开着的就一直开着，
     * 手动关着的一直关着；联动只在勾选时才按相位切换。
     */
    private final Setting<Boolean> cometLinkAutoEat = sgGeneral.add(new BoolSetting.Builder()
        .name("联动·自动吃")
        .description("按相位自动开/关「自动吃」（下挖与出城流程开、起飞/飞行与城内搜箱关）。"
            + "取消勾选 = 古城飞行完全不碰这个模块，保持你手动设置的状态。")
        .defaultValue(true)
        .build()
    );
    private final Setting<Boolean> cometLinkKillAura = sgGeneral.add(new BoolSetting.Builder()
        .name("联动·杀戮光环")
        .description("按相位自动开/关「杀戮光环」（下挖与出城流程开、起飞/飞行与城内搜箱关）。"
            + "取消勾选 = 古城飞行完全不碰这个模块，保持你手动设置的状态。")
        .defaultValue(true)
        .build()
    );

    /**
     * ★2.3.91（用户 2026-09-28 原话："将自动宝库的垂直下挖和顺着竖井返回地面增加进来作为可选择的模式，
     * 只不过更改下挖锁定的方块。"）：**入城下挖方式**。
     *
     * <p>默认 = 现状（男中音竖井，`doEnterDig`）；两种竖直下挖都只破脚下方块、视角朝下、
     * 零水平移动，区别只在破块驱动：PacketMine 发包，或旧稳定版的 BlockBreaker 正常挖掘；
     * **下挖锁定的方块改成入口箱**（自动宝库锁的是第一个红陶瓦标记，古城没有）。
     */
    private final Setting<DigDownMode> digDownMode = sgGeneral.add(new EnumSetting.Builder<DigDownMode>()
        .name("入城下挖方式")
        .description("男中音竖井 = Baritone 挖竖井；竖直下挖(发包挖掘) = PacketMine 发包破块；"
            + "竖直下挖(正常挖掘) = 旧稳定版 BlockBreaker 逐 tick 破块。两种竖直模式都只破脚下方块。")
        .defaultValue(DigDownMode.BARITONE)
        .build()
    );

    /**
     * SlimefunHelper PacketMine 的原参数口径：默认每 tick 1 个 STOP、挖掘阈值 0.7。
     * 只影响「竖直下挖(发包挖掘)」；其余模式仍走各自原有的破块驱动。
     */
    private final SettingGroup sgPacketMine = settings.createGroup("下挖·发包挖掘");
    private final Setting<Integer> packetMineMultiple = sgPacketMine.add(new IntSetting.Builder()
        .name("每tick分包数量")
        .description("每 tick 对脚下方块发送多少个 STOP_DESTROY_BLOCK。默认 1（PacketMine 原默认值）。")
        .defaultValue(1).min(1).max(32).sliderRange(1, 10)
        .visible(this::usesPacketMine)
        .build()
    );
    private final Setting<Double> packetMineThreshold = sgPacketMine.add(new DoubleSetting.Builder()
        .name("挖掘阈值")
        .description("预测进度超过该值后才批量发送 STOP_DESTROY_BLOCK。默认 0.7；0 = 立即发送。")
        .defaultValue(0.7D).range(0.0D, 1.0D).sliderRange(0.0D, 0.98D)
        .visible(this::usesPacketMine)
        .build()
    );
    private final Setting<Boolean> packetMineRealBreak = sgPacketMine.add(new BoolSetting.Builder()
        .name("模拟真实破坏")
        .description("预测进度超过 0.98 时调用原版 breakBlock，让本地方块状态立即结算。默认关闭，与 PacketMine 原默认一致。")
        .defaultValue(false)
        .visible(this::usesPacketMine)
        .build()
    );
    private final Setting<Boolean> packetMineSwing = sgPacketMine.add(new BoolSetting.Builder()
        .name("摆手")
        .description("每个 STOP_DESTROY_BLOCK 前发送 HandSwingC2SPacket。默认关闭，与 PacketMine 原默认一致。")
        .defaultValue(false)
        .visible(this::usesPacketMine)
        .build()
    );

    /**
     * ★2.3.91（同上）：**出城（回地表）方式**。
     *
     * <p>默认 = 现状（在城中心附近找一列干净位置，从那里挖到地表，`doExitFind`）；
     * 选「顺着竖井返回地面」= 照抄 `AutoVaultRunner.RISE_SHAFT`：**沿来时那条竖井**垂直起飞/挖回地表，
     * 不再另找新列（竖井是入城时自己挖出来的，本来就通向地表）。
     */
    private final Setting<ExitReturnMode> exitReturnMode = sgGeneral.add(new EnumSetting.Builder<ExitReturnMode>()
        .name("出城返回方式")
        .description("新挖一列(现状) = 在城中心附近找一列干净位置挖到地表；顺着竖井返回地面 = 沿入城时挖的那条竖井回地表"
            + "（照抄自动宝库 RISE_SHAFT，不另挖新列）。")
        // ★2.3.111（用户 2026-09-30："为什么结束探索之后是男中音上挖，而不是飞到竖井正下方沿着竖井起飞？
        //   我挖竖井的意义是什么，不就是为了快速出入吗？"）→ **默认值从「新挖一列」改成「顺着竖井返回地面」**；
        //   「新挖一列」仍作为可选模式保留（他当初要的是"可选择"）。
        .defaultValue(ExitReturnMode.SHAFT_RETURN)
        .build()
    );

    /**
     * ★2.3.37（用户："增加一个补给是否开启的开关"）：**y0 自动补给的总开关**。
     *
     * <p>关闭 = 出城上挖经过脚底 y≥0 时**完全不做任何补给**（不挖 3×3×2、不放末影箱、不动背包），
     * 照旧一路挖到地表；每座城只在日志/聊天栏提示一次"开关关着，跳过补给"（不刷屏）。
     * 开启（默认）= 2.3.36 那套流程。
     */
    private final Setting<Boolean> y0SupplyEnabled = sgGeneral.add(new BoolSetting.Builder()
        .name("y0 自动补给")
        .description("出城上挖经过脚底 y≥0 时就地补给：挖 3×3×2 → 正中放末影箱 → 附魔金苹果装进战利品盒（空盒/金苹果盒都能用）→ 放回 → 图腾补到 GUI 数 → 烟花 3 组 → 修装备；食物按「y0 补给·补食物」开关（默认不补）。关闭 = 完全不补给，直接挖到地表。")
        .defaultValue(true)
        .build()
    );

    /**
     * ★2.3.38（用户："根本就没有可以调整图腾补给数量的设置选项"）：**y0 补给要补多少个不死图腾**。
     * 之前借用的是 `AutoVaultRunner.TOTEM_TARGET`（那由「自动宝库/密室清图」的设置写入）——古城这边
     * 根本没有可调入口。现在改成本设置 → `CitySupplyPack.CITY_TOTEM_TARGET`（0 = 不补图腾）。
     */
    private final Setting<Integer> y0SupplyTotems = sgGeneral.add(new IntSetting.Builder()
        .name("y0 补给·图腾数")
        .description("y0 自动补给时把背包里的不死图腾补到几个（0 = 不补图腾）。")
        .defaultValue(1).min(0).max(64).sliderRange(0, 10)
        .visible(y0SupplyEnabled::get)
        .onChanged(CitySupplyPack::setCityTotemTarget)
        .build()
    );

    /**
     * ★2.6.85（用户 2026-10-14 原话："加入可以改烟花补给数量的 gui"）：
     * **y0 补给要把烟花火箭补到几组**。跟「y0 补给·图腾数」同一套做法：
     * 本设置 → `CitySupplyPack.setCityFireworkStacks()` → 补给那一步读它。
     * 单位是**组**（一组 = 64 个），0 = 不补烟花。原来是写死三组，改不了。
     */
    private final Setting<Integer> y0SupplyFireworks = sgGeneral.add(new IntSetting.Builder()
        .name("y0 补给·烟花组数")
        .description("y0 自动补给时把烟花火箭补到几组（1 组 = 64 个；0 = 不补烟花）。默认 3 组。")
        .defaultValue(3).min(0).max(16).sliderRange(0, 10)
        .visible(y0SupplyEnabled::get)
        .onChanged(CitySupplyPack::setCityFireworkStacks)
        .build()
    );

    /**
     * ★2.3.38（用户："物品白名单要加上"）：**古城补给自己的保留物品白名单** —— 勾中的物品在 y0 补给的
     * 「跑远丢弃 / 装盒打包」里一律保留。与「自动宝库/密室清图」那份白名单**互相独立**（避免两边的设置
     * 互相覆盖），实现放在 {@link CitySupplyPack#setCityKeepItems}。
     */
    private final Setting<java.util.List<Item>> y0SupplyKeep = sgGeneral.add(new ItemListSetting.Builder()
        .name("y0 补给·保留物品白名单")
        .description("点开列表（包含全部物品）勾选不想被丢掉的物品；勾中的物品在 y0 补给的跑远丢弃/装盒打包里一律保留。留空 = 不额外保留。")
        .defaultValue()
        // ★2.6.43 修问题2：改为常显 —— 旧写法 .visible(y0SupplyEnabled::get) 会把这份白名单藏在
        //   「y0 自动补给」开关后面；补给关着时用户根本看不到/改不了它，开箱测试丢垃圾也就不认它。
        .onChanged(CitySupplyPack::setCityKeepItems)
        .build()
    );

    /**
     * ★2.3.43（用户："同时，加上是否补给食物的选项，可开可关"）：**y0 补给要不要补食物**。
     *
     * <p>默认 **false = 不补食物** —— 与 2.3.36 起用户当时的要求一致（那一版把 {@code FOOD_FETCH}
     * 整步删掉）。开着才会跑 {@code FOOD_FETCH}（补到 {@link CitySupplyPack} 的 {@code FOOD_TARGET}
     * = 一组 64），并且只有这时「y0 补给·食物种类」里勾中的食物才会在跑远丢弃/装盒打包里被保留。
     */
    private final Setting<Boolean> y0SupplyFood = sgGeneral.add(new BoolSetting.Builder()
        .name("y0 补给·补食物")
        .description("开启 = y0 自动补给时补食物（补到一组 64，只补下面「食物种类」里勾选的那些）；"
            + "关闭（默认）= 不补食物，与 2.3.36 起的行为一致（日志会打一行说明）。")
        .defaultValue(false)
        .visible(y0SupplyEnabled::get)
        .onChanged(CitySupplyPack::setCityFoodEnabled)
        .build()
    );

    /**
     * ★2.3.43（用户："加上补给食物种类的选择"）：**y0 补给补哪些食物**（点开列表只列食物）。
     *
     * <p>★2.3.47（用户："怎么没有食物的选择项？"）：**可见性原来被"补食物"开关挡住**（`visible(总开关 && 补食物)`），
     * 而"补食物"默认是关的 → 这一项在设置里根本看不见。现在改成**只要 y0 补给总开关开着就能看见**
     * （与「图腾数」「保留物品白名单」同一套可见性），勾完再决定要不要打开「补食物」。
     * 留空 = 一种都不补（会打日志跳过食物补给，不卡住流程）。写入 {@link CitySupplyPack#setCityFoodTypes}。
     */
    private final Setting<java.util.List<Item>> y0SupplyFoodTypes = sgGeneral.add(new ItemListSetting.Builder()
        .name("y0 补给·食物种类")
        .description("点开列表（只列食物）勾选 y0 补给时要补的食物种类，可勾多个；"
            + "留空 = 跳过食物补给（打日志说明，不卡住）。只有「y0 补给·补食物」开启时才生效。")
        .filter(fuyi.modid.AutoVaultRunner::isFoodItem)
        .defaultValue()
        .visible(y0SupplyEnabled::get)
        .onChanged(CitySupplyPack::setCityFoodTypes)
        .build()
    );
    /**
     * ★2026-10-27（用户："将古城飞行的补给高度从固定y0改为可调"）：
     * **y0 补给的触发高度**（脚底 y 低于该值才触发补给；原来是固定 0，即「y0」）。
     * 改成本设置 → {@code CitySupplyRunner.setTriggerY} → 补给触发点随之改变；改动即时生效，无需重启模块。
     * 值越大 = 在更高处（更早）触发补给；负数 = 在更深（更晚）处触发。
     */
    private final Setting<Integer> y0SupplyTriggerY = sgGeneral.add(new IntSetting.Builder()
        .name("y0 补给·触发高度")
        .description("y0 自动补给的触发高度（脚底 y 低于该值才触发补给；原来是固定 0）。"
            + "改成更大的正数 = 在更高处（更早）触发补给；负数 = 在更深（更晚）处触发。改动即时生效。")
        .defaultValue(0)
        .min(-64).max(319)
        .visible(y0SupplyEnabled::get)
        .onChanged(CitySupplyRunner::setTriggerY)
        .build()
    );
    private final Setting<Integer> exitSearchRadius = sgGeneral.add(new IntSetting.Builder()
        .name("结束点搜索半径")
        .description("一城箱子全部处理完后，在「以城中心为圆心、这个半径」范围内挑结束点（不考虑地形凹凸/是否平地）。")
        .defaultValue(64).min(16).max(256).sliderMin(16).sliderMax(160)
        .build()
    );
    private final Setting<Integer> exitClearRadius = sgGeneral.add(new IntSetting.Builder()
        .name("结束点安全半径")
        .description("结束点的「无幽匿感测体/尖啸体」范围：以结束点为中心 (2r+1)×(2r+1) 的水平范围里 "
            + "不允许有 sculk_sensor / calibrated_sculk_sensor / sculk_shrieker。默认 5 → 11×11 ≈ 10×10。")
        .defaultValue(5).min(1).max(24).sliderMin(1).sliderMax(24)
        .build()
    );
    /**
     * ★2.3.9（用户要求）：模块内快捷键「本城完成」。
     * 按下后**立即**把当前这座古城判定为"已探索完成"，并走**标准离开流程**：标记已探索 → 找出城上挖列
     * → 男中音挖到地表 → 去下一座古城（见 {@link #finishCurrentCityNow(String)}）。
     */
    private final Setting<Keybind> finishCityKey = sgGeneral.add(new KeybindSetting.Builder()
        .name("本城完成")
        .description("按下后立即把当前古城判定为「已探索完成」，按标准离开流程（标记已探索 → 找上挖列 → 挖到地表）"
            + "出城，然后前往下一座古城。城内正在开箱时会终止城内会话。")
        .defaultValue(Keybind.none())
        .build()
    );
    /**
     * ★2.6.41（用户要求："加入快捷键，按下后将最近的一个古城视为没有探索(使得我可以在一个古城测试，
     * 哪怕这个古城已经被探索)"）：模块内快捷键<b>「最近古城标记未探索」</b>。
     *
     * <p>按下后把**离玩家最近的一座古城**从「已探索」记忆里摘掉
     * （{@link AncientCityProgressStore#unmarkDoneCity}），于是它还能被 {@code doSelect()} 重新选中。
     *
     * <p>★用户裁定原话：<b>"只取消标记"</b> —— 按下后模块当前动作一律不变（不复位选城、不重新进城、
     * 不动正在跑的城内会话）；想重新进城就自己关了再开功能。
     */
    private final Setting<Keybind> unmarkNearestCityKey = sgGeneral.add(new KeybindSetting.Builder()
        .name("最近古城标记未探索")
        .description("按下后把离你最近的一座古城从「已探索」记忆里移除（候选 = 记忆里的已探索古城 + 本次会话扫到的城列表），"
            + "这样它还能被重新选中开箱（在一个城里反复测试用）。按用户裁定：**只取消标记**，模块当前动作不变。")
        .defaultValue(Keybind.none())
        .build()
    );
    /**
     * ★2.6.48（用户要求："加入一个按键，可以让我立即飞到井底然后向上竖直飞到地表"）：
     * 模块内快捷键<b>「立即飞回井口升地表」</b>。
     *
     * <p>按下的效果只有一件事：<b>跳过「男中音走回井口」这一步，直接进「出城飞行段」</b> ——
     * {@code EXIT_FLY}（开箱测试按开箱那条 A* + 走廊规划飞过去）→ 到列上后 {@code EXIT_DIG}
     * 竖直起飞穿上去到地表。走还是飞，由你按这个键决定。
     *
     * <p>与「本城完成」不同：<b>不标记已探索、不换城</b>，只把"走"换成"飞"；城内正在开箱时会先
     * 按同一条收尾停掉城内会话（剩余箱子不再处理）。
     */
    private final Setting<Keybind> flyExitKey = sgGeneral.add(new KeybindSetting.Builder()
        .name("立即飞回井口升地表")
        .description("按下后跳过「男中音走回井口」，直接起飞飞到出城结束点，到列上再竖直升到地表。"
            + "不改「本城完成」那条：不标记已探索、不换城。")
        .defaultValue(Keybind.none())
        .build()
    );

    /**
     * ★2.6.259（用户 2026-11-05 裁定）：**补给失败只"中断"，不关功能；按这个键继续。**
     * 中断后按下去：走回竖井列 → 继续下挖（就是原来"补给结束"之后那条路）。
     */
    private final Setting<Keybind> resumeSuspendedKey = sgGeneral.add(new KeybindSetting.Builder()
        .name("继续被中断的运行")
        .description("补给失败等导致中断后，按此键恢复：走回竖井列并继续下挖。中断期间不做任何自动动作。")
        .defaultValue(Keybind.none())
        .build()
    );

    /** ★2.6.259：中断状态与原因（补给失败 → 中断，而不是关功能）。 */
    private boolean suspended = false;
    private String suspendReason = "";
    /** 中断恢复时是否要"先走回竖井列再下挖"（补给失败中断就是这一类）。 */
    private boolean suspendResumeToShaft = false;

    /** ★2.6.259：中断当前运行（不关功能）。补给失败时 resumeToShaft=true → 继续时先走回竖井列再下挖。 */
    private void suspendRun(String reason, boolean resumeToShaft) {
        suspended = true;
        suspendReason = reason == null ? "" : reason;
        suspendResumeToShaft = resumeToShaft;
        releaseMoveKeys();
        BaritoneBridge.cancel(BaritoneBridge.getPrimary());
        // 记住"要继续下挖的竖井列"（补给失败后就是这条）
        if (resumeToShaft && citySupply != null) {
            BlockPos col = citySupply.shaftColumn();
            if (col != null && mc.player != null) {
                descentReturnColumn = new BlockPos(col.getX(), mc.player.getBlockY(), col.getZ());
                returnShaftTicks = 0;
            }
        }
        System.out.println("[古城飞行] 已中断（不关功能）：" + suspendReason
            + " → 按「继续被中断的运行」恢复"
            + (resumeToShaft ? "（会先走回竖井列再继续下挖）" : ""));
        note("§e[fuyi] 已中断：%s → 按快捷键继续", suspendReason);
    }

    /** ★2.6.259：按快捷键恢复被中断的运行。 */
    private void resumeSuspended() {
        if (!suspended) return;
        suspended = false;
        waitTicks = 0;
        if (suspendResumeToShaft && descentReturnColumn != null) {
            vertDigStarted = false;
            lastDigGoal = null;
            hotbarFixPending = true;
            hotbarFixTicks = 0;
            phase = Phase.ENTER_DIG;
            System.out.println("[古城飞行] 继续被中断的运行 → 先走回竖井列 " + descentReturnColumn.getX()
                + "," + descentReturnColumn.getZ() + " 再继续下挖（中断原因：" + suspendReason + "）");
            note("§a[fuyi] 已恢复：走回竖井列继续下挖");
        } else {
            phase = Phase.ENTER_DIG;
            System.out.println("[古城飞行] 继续被中断的运行 → 恢复下挖（中断原因：" + suspendReason + "）");
            note("§a[fuyi] 已恢复运行");
        }
        suspendReason = "";
        suspendResumeToShaft = false;
    }

    public AncientCityFly() {
        super(Addon.CATEGORY, "古城飞行", "选最近古城→列出该城箱子→整段飞行交给自动宝库那套（ElytraFlight 起飞/巡航/俯冲着陆）→Baritone 竖井入城；城内一切（A* 飞行/对位/驻留/自然掉落/开箱/破箱/取物/升井）完整交给「开箱测试」的相位机");
    }

    @Override
    public void onActivate() {
        phase = Phase.SELECT;
        // ★2.6.98（用户要求）：古城飞行接管期间，ElytraFlight 的起飞/降落提示也不再进聊天栏（只写日志）。
        ElytraFlight.setChatMuted(true);
        ContainerAccess.setChatMuted(true);   // ★2.6.99：容器类失败/换镐提示也只写日志，改由右上角红字报
        HudStatus.clear();
        hudLastPhase = null;
        hudLastSupply = false;
        cities = null;
        cityIndex = 0;
        currentCity = null;
        chestQueue = null;
        loading = false;
        seed = 0;
        waitTicks = 0;
        lastDigGoal = null;
        batchOrigin = null;      // 第一批中心 = 开模块时的玩家位置（在 doSelect 里取）
        batchIndex = 0;
        batchesDone = 0;
        healthProbeLast = -1.0f; // ★2.6.147：掉血探针按会话重新取基线
        healthProbeLossCount = 0;
        healthProbeTotalLost = 0.0f;
        // ★2.3.0（用户："城外整段换了"）：城外飞行整体交给自动宝库那只 ElytraFlight ——
        //   本模块不再有鞘翅律注入、不再有起飞组件、不再有"关鞘自由落体"当下降。
        //   ElytraFlight 只在被 tick() 调用的 tick 里动手，所以这里只需把它的内部状态复位。
        flight.releaseKeys(mc);
        needInsideCheck = true;      // ★2.3.2：第一 tick 检测"是否已在古城内"
        insideCityStart = false;
        airEntry = false;
        exitPoint = null;            // ★2.3.12：出城飞行段的现场
        exitAirHandover = false;
        exitAirVelocityZeroed = false;
        exitFlightStarted = false;
        entryLandingHandedOff = false;   // ★2.6.111：开模块 = 入城落地段重新开始
        entryLandingTicks = 0;
        entryLandingAttempted = false;
        exitDigAnnounced = false;
        exitNoElytraWaitTicks = 0;    // ★2.6.43 修问题9：没鞘翅等待计时随会话复位
        citySupply.reset();          // ★2.3.36：本次会话的第一座城允许触发 y0 自动补给
        enterDigChestDone = false;   // ★2.3.40 ⑤：本次会话的入城下挖段允许换下界合金胸甲
        enterDigChestTries = 0;
        cometPhase = null;           // ★2.3.41 ④：相位联动状态复位（下一 tick 按当前相位重新判定一次）
        autoEatEatingGraceTicks = 0;
        autoEatStateTicks = 0;
        autoEatNoUseTicks = 0;
        autoEatOverUseTicks = 0;
        autoEatWatchdogCooldownTicks = 0;
        resetPillarUpAll();          // ★② 本次会话的"垫高"状态（含"已放弃"）复位
        lastTrashKeepLog = null;     // ★① 本次会话重新允许打一次"保留垫方块"的说明日志
        // ★2.3.98（用户 2026-09-29 原话："当玩家开启鞘翅控制的时候，立即关闭古城飞行。"）：
        //   2.3.91 我在这里只做了"警告"，不算执行他的要求 —— 现在改成**立即关掉「古城飞行」**。
        //   注意：不能在 onActivate 里直接 toggle()（Meteor 正在 toggle 本模块，重入不安全）→ 置一个标志，
        //   本模块的第一个 tick 里立刻执行关闭。
        stopByElytraControl = checkElytraControlActive("开模块时检测到");
        releaseWaterJump();
        onGroundGraceTicks = 0;
        takeoffTryTicks = 0;
        enterShaftColumn = null;     // ★2.3.91・新模式①：新会话重新记"入城竖井列"
        shaftFluidAbort = false;     // ★2.6.194：新会话清掉“竖井流体放弃”标记
        descentReturnColumn = null;  // ★2.6.89：新会话 = 上一次的「走回竖井列」作废
        returnShaftTicks = 0;
        // ★2.3.118（用户 2026-09-30："一个已经在山体里被记录的竖井，**即使后面重新开启功能**，
        //   也不从山顶重新挖"——他说的是**垂直下挖**那一路）：根因就是下挖选址的结果**跨会话留着了** ——
        //   `vertDigColumn` 只在"选到新城"时清空，关掉再开功能时它还在 ⇒ 直接用旧的那条（可能在山体里的）
        //   竖井列，压根不重新选址。现在**开模块即清空整套下挖选址状态**，于是每次都重新走
        //   `chooseSummitShaftColumn`（山顶 + 上方到天顶无方块）。
        vertDigColumn = null;
        vertDigRoofY = Integer.MIN_VALUE;
        vertDigWalkGoal = null;
        vertDigWalkRetry = 0;
        vertDigWalkStuckTicks = 0;              // ★2.6.43 修问题3：走位看门狗随会话复位
        vertDigWalkWatchdogRounds = 0;
        vertDigStarted = false;
        System.out.println("[古城飞行] 启动：先检测是否已在古城内，否则选最近古城（城外飞行 = 自动宝库 ElytraFlight，城内 = 开箱测试）");
    }

    /**
     * ★2.3.98（用户 2026-09-29）：**只要「鞘翅控制」开着就立即关掉「古城飞行」**。
     *
     * <p>为什么必须选一个：两个模块各有一份 {@link ElytraTakeoff}（ElytraControl:146），会抢同一个
     * {@code mc.options.jumpKey}、各发一份 START + 初始烟花 —— 现场表现就是"偶尔只跳跃不起飞"。
     * 用户 2026-09-28 给的是"警告"，2026-09-29 明确改成"**立即关闭古城飞行**"。
     *
     * @return true = 检测到「鞘翅控制」正开着（调用方应立刻停本模块）
     */
    private boolean checkElytraControlActive(String when) {
        try {
            fuyi.modid.elytra.ElytraControl ctl = Modules.get().get(fuyi.modid.elytra.ElytraControl.class);
            if (ctl != null && ctl.isActive()) {
                note("§c[fuyi] 「鞘翅控制」正开着（" + when + "）→ 立即关闭「古城飞行」（用户要求：开鞘翅控制就关古城飞行）");
                System.out.println("[古城飞行] ★「鞘翅控制」正开着（" + when
                    + "）→ 立即关闭「古城飞行」（两个模块各有一份起飞组件、抢同一个跳键）");
                return true;
            }
        } catch (Throwable t) {
            System.out.println("[古城飞行] 检查「鞘翅控制」状态失败（忽略）：" + t);
        }
        return false;
    }

    @Override
    public void onDeactivate() {
        // ★2.6.78：整批复用的古城结构搜索会话持有解压模板的临时目录 → 关模块时释放。
        //   正在枚举的话不硬抽（会把后台任务正在用的 session 抽掉），只打一个"关完再关"的标记，
        //   由那个后台任务收尾时自己关掉（见 startEnumeration）。
        if (cityScanSession != null) {
            if (loading) {
                cityScanSessionClosePending = true;
            } else {
                closeCityScanSession();
                cityScanSessionClosePending = false;
            }
        }
        if (looting) {                    // 正把控制权交给城内执行器 → 先让它收尾复位
            ChestTest ex = executor();
            if (ex != null) ex.stopExternal();
            looting = false;
        }
        // ★2.3.11：出城飞行段同样是把控制权交给了「开箱测试」→ 中途关模块也要让它收尾
        if (exitFlightStarted) {
            ChestTest ex = executor();
            if (ex != null) ex.stopExternal();
            exitFlightStarted = false;
        }
        // ★2.6.111：入城落地段同样把控制权交给了「开箱测试」→ 中途关模块也要让它收尾
        if (entryLandingHandedOff) {
            ChestTest ex = executor();
            if (ex != null) ex.stopExternal();
            entryLandingHandedOff = false;
            entryLandingTicks = 0;
        }
        // ★2.3.36：y0 自动补给跑到一半被关模块 → 中止补给、尽力复原物品栏（日志里会说明）
        citySupply.cancel(mc);
        HudStatus.clear();           // ★2.6.98：关模块 → 右上角环节状态一起清掉
        ElytraFlight.setChatMuted(false);   // ★2.6.98：恢复飞行组件的聊天提示（自动宝库等还要用）
        ContainerAccess.setChatMuted(false);
        cometPhase = null;           // ★2.3.41 ④：关模块 → 相位联动状态复位（下次开启重新判定一次）
        autoEatEatingGraceTicks = 0;
        autoEatStateTicks = 0;
        autoEatNoUseTicks = 0;
        autoEatOverUseTicks = 0;
        autoEatWatchdogCooldownTicks = 0;
        // ★2.3.7（用户："为什么关闭功能了这些东西还是不关闭？！"）：
        //   ① **取消 Baritone**：挖竖井/上挖只在"到达或超时"才 cancel，中途关模块会让它的 Goal
        //      一直挂着、继续接管移动（你按 WASD 也没用）。这里必须显式取消。
        //   ② 硬清 noGravity：见 ElytraControlLaw.restore() 的说明（关掉后浮空就是它漏的）。
        resetVerticalDigDrivers(true);
        BaritoneBridge.cancel(BaritoneBridge.getPrimary());
        releaseBaritoneState();
        resetTakeoffRunwayState();
        takeoff.disarm(mc.player);   // ★2.3.17：收起飞组件（松我们自己按下的跳键）
        flight.releaseKeys(mc);
        if (mc.player != null) {
            mc.player.stopGliding();
            mc.player.setNoGravity(false);
        }
        // ★2.3.31（用户原话："关闭古城飞行时，不要切换到铠甲"）：**不脱鞘翅、不换胸甲**。
        //   原来这里调 `flight.unequipElytra(mc)`（自动宝库那套：stopGliding + 从背包找一件胸甲换上，
        //   目的是让服务端 canGlide=false 把滑翔残留清干净）——用户不要这个换装动作：关掉模块后
        //   **保持当前穿着**（胸槽里是鞘翅就还是鞘翅，是铠甲就还是铠甲）。
        //   滑翔标志仍由上面那一次 stopGliding() 清；若因鞘翅仍在身上被服务端重新拉回滑翔，
        //   那是"保留鞘翅"本身的代价，本组件不再替用户换装。
        System.out.println("[古城飞行] 已停止（已取消男中音寻路、已清无重力残留；按你的要求不换胸甲）");
        // ★2.3.102（用户 2026-09-30 原话："关闭古城飞行时，把自动吃和杀戮光环也一起关闭。"）：
        //   这两个是相位联动（ENTER_DIG/EXIT_FIND 开）在我们手里被打开的彗星模块；
        //   关模块时**无条件一起关掉**（不判断"是不是我们开的"——用户要的就是"关古城飞行 = 这两个也关"）。
        setCometSwitch(false, "关闭「古城飞行」");
        startPostCloseProbe();
    }

    /** ★2.3.34：图腾消耗监视（每 tick 数一次；只要减少就打一行）。 */
    private void watchTotems() {
        if (mc.player == null) return;
        int now = countTotems();
        if (lastTotemCount < 0) { lastTotemCount = now; return; }
        if (now < lastTotemCount) {
            int lost = lastTotemCount - now;
            String line = "[古城飞行][不死图腾] 消耗 " + lost + " 个（剩 " + now
                + "；相位=" + phase
                + "；生命=" + String.format("%.1f", mc.player.getHealth())
                + "；滑翔=" + mc.player.isGliding()
                + "；位置=" + String.format("%.2f,%.2f,%.2f", mc.player.getX(), mc.player.getY(), mc.player.getZ()) + "）";
            System.out.println(line);
            note("§c[fuyi] %s", line);
        }
        lastTotemCount = now;
    }

    private int countTotems() {
        if (mc.player == null) return 0;
        int n = 0;
        var inv = mc.player.getInventory();
        for (int i = 0; i < 36; i++) {
            var s = inv.getStack(i);
            if (!s.isEmpty() && s.isOf(net.minecraft.item.Items.TOTEM_OF_UNDYING)) n += s.getCount();
        }
        var off = mc.player.getOffHandStack();
        if (!off.isEmpty() && off.isOf(net.minecraft.item.Items.TOTEM_OF_UNDYING)) n += off.getCount();
        return n;
    }

    /**
     * ★2.6.147：**掉血探针**（只读）。
     *
     * <p>每 tick 比对一次生命值，一降就打印：掉了多少、累计多少、相位/位置/滑翔/落地/vy、
     * 以及原因。原因取 {@link net.minecraft.entity.LivingEntity#getRecentDamageSource()} ——
     * 客户端收到 {@code EntityDamageS2CPacket} 时会写入，最近 40 tick 内有效；若伤害包还没到
     * （或已过 40 tick）就明确写"未捕获"，同时把环境（岩浆/着火/卡墙/水中/冰冻/下落/窒息）
     * 打出来兜底，避免只看到"掉血了但不知道为什么"。
     *
     * <p>为什么不改原版/不去 Mixin 抓包：这是一个诊断探针，不能影响任何既有判定；
     * 现有 API 已能覆盖绝大多数伤害类型，拿不到时环境快照也足够定位。
     */
    private void watchHealthLoss() {
        ClientPlayerEntity p = mc.player;
        if (p == null) return;
        float health = p.getHealth();
        if (healthProbeLast < 0.0f) {
            healthProbeLast = health;
            return;
        }
        if (health < healthProbeLast - 0.01f) {
            float before = healthProbeLast;
            float lost = before - health;
            healthProbeLossCount++;
            healthProbeTotalLost += lost;
            DamageSource src = p.getRecentDamageSource();
            long worldTime = (mc.world == null) ? -1L : mc.world.getTime();
            Object dim = p.getWorld() == null ? "?" : p.getWorld().getRegistryKey().getValue();
            System.out.println(String.format(
                "[古城飞行][掉血探针] 生命 %.1f→%.1f（-%.1f，累计 %d 次/-%.1f）"
                    + " | 原因=%s | 环境=%s | 相位=%s | 维度=%s 位置=%.2f,%.2f,%.2f"
                    + " | 滑翔=%b onGround=%b vy=%.3f hurtTime=%d | 世界时间=%d",
                before, health, lost, healthProbeLossCount, healthProbeTotalLost,
                describeDamageSource(src), damageEnvironment(p), phase, dim,
                p.getX(), p.getY(), p.getZ(),
                p.isGliding(), p.isOnGround(), p.getVelocity().y, p.hurtTime, worldTime));
        }
        healthProbeLast = health;
    }

    /** 把 DamageSource 翻成一行可读原因：类型 + 直接来源 + 攻击者 + 伤害位置。 */
    private String describeDamageSource(DamageSource src) {
        if (src == null) return "未捕获（伤害包未到/已超过40 tick）";
        StringBuilder sb = new StringBuilder();
        var type = src.getType();
        sb.append(type == null ? "unknown" : type.msgId());
        String name = src.getName();
        if (name != null && !name.isEmpty() && !name.equals(type == null ? null : type.msgId())) {
            sb.append("(").append(name).append(")");
        }
        Entity direct = src.getSource();
        Entity attacker = src.getAttacker();
        if (direct != null) sb.append(" 直接来源=").append(entityLabel(direct));
        if (attacker != null && attacker != direct) sb.append(" 攻击者=").append(entityLabel(attacker));
        Vec3d at = src.getPosition();
        if (at != null) sb.append(" 伤害位置=").append(String.format("%.1f,%.1f,%.1f", at.x, at.y, at.z));
        return sb.toString();
    }

    private static String entityLabel(Entity e) {
        String type = e.getType().getName().getString();
        String name = e.getName().getString();
        return type + "(" + name + ",id=" + e.getId() + ")";
    }

    /** 掉血当拍的环境快照：原因拿不到时至少能看出"是不是岩浆/着火/卡墙/摔落"。 */
    private String damageEnvironment(ClientPlayerEntity p) {
        List<String> flags = new ArrayList<>();
        if (p.isInLava()) flags.add("岩浆");
        if (p.isOnFire()) flags.add("着火");
        if (p.isInsideWall()) flags.add("卡墙");
        if (p.isSubmergedInWater()) flags.add("水中");
        if (p.getFrozenTicks() > 0) flags.add("冰冻" + p.getFrozenTicks());
        if (p.fallDistance > 0.5) flags.add("下落" + String.format("%.2f", p.fallDistance));
        if (p.getAir() <= 0) flags.add("窒息");
        return flags.isEmpty() ? "无" : String.join(",", flags);
    }

    /** 关闭后滑翔残留探针（诊断）：临时订阅 5 秒，每 20 tick 打印本地滑翔状态/胸甲槽/位置。 */
    private void startPostCloseProbe() {
        final Object sub = new Object() {
            private int t = 0;
            @EventHandler
            private void onProbeTick(TickEvent.Pre e) {
                t++;
                if (t % 20 == 0 && mc.player != null) {
                    System.out.println("[古城飞行][探针] t=" + t
                        + " isGliding=" + mc.player.isGliding()
                        + " 胸甲=" + mc.player.getEquippedStack(net.minecraft.entity.EquipmentSlot.CHEST).getItem()
                        + " onGround=" + mc.player.isOnGround()
                        + " y=" + String.format("%.1f", mc.player.getY()));
                }
                if (t >= 100 || mc.player == null) {
                    meteordevelopment.meteorclient.MeteorClient.EVENT_BUS.unsubscribe(this);
                }
            }
        };
        meteordevelopment.meteorclient.MeteorClient.EVENT_BUS.subscribe(sub);
    }

    @EventHandler
    private void onTick(TickEvent.Pre event) {
        if (mc.player == null || mc.world == null) return;
        // ★2.6.259（用户 2026-11-05 裁定）：**中断期间不做任何自动动作**；只认「继续」快捷键。
        if (suspended) {
            releaseMoveKeys();
            if (resumeSuspendedKey.get().isPressed()) {
                resumeSuspended();
            }
            return;
        }
        // ★2.3.98（用户 2026-09-29："当玩家开启鞘翅控制的时候，立即关闭古城飞行。"）：
        //   ① 开模块那一刻就检测到「鞘翅控制」开着（onActivate 置的标志）→ 立刻关；
        //   ② 之后每 tick 复查一次，玩家中途打开「鞘翅控制」也当场关掉本模块。
        if (stopByElytraControl || checkElytraControlActive("运行时检测到")) {
            stopByElytraControl = false;
            toggle();          // Meteor：关掉「古城飞行」→ 会走 onDeactivate 收尾（取消男中音/松键/中止补给）
            return;
        }
        // ★2.3.93：每 tick 重置"垂直下挖"的破块互斥锁（照抄 AutoVaultRunner:1671 brokeThisTick=false）。
        vertDigBrokeThisTick = false;
        // ★2.3.34（用户："我说的死亡是指不死图腾爆炸"）：**图腾消耗监视**。
        //   原版不播报图腾被消耗，`BetterLog` 只在"数量低于阈值"时才打一行（且打了就 loggedOut 不再看）→
        //   上一局你在古城里被打了两次图腾，日志里**一个字都没有**，我只能靠"血量 6.2→3.0"反推。
        //   这里改成：每 tick 数一次（背包 main 0~35 + 副手），**只要减少就打一行**（含相位/生命/位置），
        //   下一次就能把"图腾是哪一秒、在哪个相位、什么位置被吃掉的"钉死。
        watchTotems();
        watchHealthLoss();  // ★2.6.147 掉血探针：生命一降就记时间/位置/原因/环境
        tickBreakProbe();   // ★2.3.54 探针：每 tick 采样破块目标的方块状态（只读、只打日志）
        // ★2.3.41 ④（用户："进入下挖阶段，自动开启原版彗星的自动吃和杀戮光环，进入古城关闭，离开古城开启，
        //   起飞阶段关闭。"）：按**相位变化**同步这两个彗星模块的开/关（同一相位只处理一次，不刷屏）。
        syncCometModulesByAction();
        // ★2.3.2（用户要求）：开启功能后的第一 tick 先检测"是不是已经在古城内部"——
        //   是的话直接开始开箱流程（跳过选城飞行与挖竖井）。放在 tick 里而不是 onActivate，
        //   是因为 onActivate 是按键线程调的，读世界要回主线程。
        if (needInsideCheck) {
            needInsideCheck = false;
            if (insideAncientCity()) {
                if (startLootingInPlace()) return;   // 已转入"枚举箱子 → LOOTING"
            }
        }
        // ★2.3.0 相位表：
        //   城外 = SELECT（选城）/ ENTER_FLY（ElytraFlight 飞抵并着陆）/ ENTER_DIG（竖井入城）/
        //          EXIT_FIND（选上挖列）/ EXIT_FLY（★2.3.11：飞到出城列）/ EXIT_DIG（竖直挖到地表）
        //   城内 = LOOTING（整段交给「开箱测试」的相位机，由它驱动）
        //   ★已经没有 ENTER_TAKEOFF / EXIT_FLY / RISE_OUT —— 起飞、巡航、下降到落地全在 ElytraFlight.tick() 里。
        switch (phase) {
            case SELECT -> doSelect();
            case DIG_UP -> doDigUp();
            case TAKEOFF -> doTakeoff();
            case ENTER_FLY -> doEnterFly();
            case ENTER_DIG -> doEnterDig();
            case LOOTING -> doLooting();
            case EXIT_FIND -> doExitFind();
            case EXIT_FLY -> doExitFly();
            case EXIT_DIG -> doExitDig();
            case RECOVER -> doRecover();
            default -> {}
        }
        // 垃圾丢弃只在**不飞行、不在城里**的时候做：
        //   飞行中（ENTER_FLY/TAKEOFF）ElytraFlight 自己在换槽/换鞘翅，别去插一手；
        //   城里背包归「开箱测试」管（它有自己那份 doTrash）。
        switch (phase) {
            case SELECT, DIG_UP, ENTER_DIG -> doTrash();
            default -> { }
        }
        updateHudStatus();   // ★2.6.98：把当前环节推到右上角坐标下方（聊天栏不再报进度）
    }

    // ================= ★2.3.9：快捷键「本城完成」 =================

    /** 快捷键入口（写法与「开箱测试」的「开始搜索」一致：KeyEvent + KeybindSetting）。 */
    @EventHandler
    private void onKey(KeyEvent event) {
        if (event.action != KeyAction.Press || mc.currentScreen != null) return;
        // ★2.6.41：「最近古城标记未探索」优先判定（两个键都按时它先吃掉，避免误触发「本城完成」）。
        if (unmarkNearestCityKey.get().isPressed()) {
            markNearestCityUnexplored("快捷键「最近古城标记未探索」");
            return;
        }
        // ★2.6.48：先判「立即飞回井口升地表」（它和「本城完成」语义相邻，两个键都按时它先吃掉）。
        if (flyExitKey.get().isPressed()) {
            flyToExitShaftNow("快捷键「立即飞回井口升地表」");
            return;
        }
        if (!finishCityKey.get().isPressed()) return;
        finishCurrentCityNow("快捷键「本城完成」");
    }

    /**
     * ★2.6.48（用户要求："加入一个按键，可以让我立即飞到井底然后向上竖直飞到地表"）：
     * 快捷键「立即飞回井口升地表」的实现。
     *
     * <p>本方法<b>只做一件事</b>：把收尾时那道「不在出城目标列就不起飞、改用男中音走回井口」
     * 的硬门（★2.6.44 修问题5）<b>跳过</b>，直接进「出城飞行段」。
     *
     * <p>为什么需要这个键（2.6.48 实跑 16:24:20–21 铁证）：收尾挑「结束点」时是<b>绕城中心</b>
     * 在 {@code exitSearchRadius} 内找<b>离城中心最远</b>的干净列（见 {@code doExitFind}），
     * 而人可能早就飞到城边。那一局人已经离城中心 106 格，挑出来的结束点却离人 <b>175.2 格</b>，
     * 于是硬门生效，开始用男中音走 175 格（16:24:21 打出「先走回井口再起飞（约 175 格）」）。
     *
     * <p>另外那一局还暴露了一处<b>日志与代码不一致</b>：挑不到可飞格时打的是
     * 「就地（玩家所在格）竖直挖到地表」，但代码那一行实际把结束点设成了 {@code best}
     * （同样是绕城中心找的远列），不是玩家脚下 —— 所以下一拍就变成了"人不在目标列，走回去"。
     * 这条属于自动挑点的口径问题，本方法不碰它，只给你一个手动选择。
     */
    private void flyToExitShaftNow(String why) {
        ClientPlayerEntity p = mc.player;
        if (p == null || mc.world == null) return;
        // ① 正在城里开箱 → 先按「本城完成」那条同款收尾把城内会话停掉（剩余箱子不再处理）
        ChestTest ex = executor();
        if (ex != null && ex.isExternalSession()) {
            ex.stopExternal();
            looting = false;
            System.out.println("[古城飞行] " + why + "：已终止城内会话（剩余箱子不再处理）");
        }
        // ② 只有"人确实还没进城/正在城外起飞"才忽略；其余一律照办。
        //   ★2.6.49 修正（2.6.49 实跑 16:49:21–26 铁证）：原来这份忽略表把 DIG_UP（上挖到地表）
        //   和 ENTER_DIG（正在挖入城竖井）也算成"城外"，于是玩家明明人在城里地下、正是最需要
        //   "立刻飞出去"的场景，按 11 次全被打回「忽略」——按键等于没装。
        //   现在只在 SELECT（还没选城）/ TAKEOFF（地表起飞）/ ENTER_FLY（正在飞进城）三种
        //   "人确实不在城里"的相位忽略。
        if (phase == Phase.SELECT || phase == Phase.TAKEOFF || phase == Phase.ENTER_FLY) {
            System.out.println("[古城飞行] " + why + "：人还在城外或正在飞进城，没有出城飞回可言 → 忽略");
            return;
        }
        // ③ 撤掉男中音走位现场（否则它会接着把人往井口拖）
        Object b = BaritoneBridge.getPrimary();
        if (b != null) BaritoneBridge.cancel(b);
        lastDigGoal = null;        // ★2.6.49：别让"上挖到地表"那条旧目标在换相位后又冒出来
        // ★2.6.55：原来这里还要撤"走回井口"的现场（exitBack* 六件套），那一整块已随 doExitDig 删掉。
        // ④ 还没有结束点 → 先按标准挑一列（挑完自然进 EXIT_FLY 飞行段）
        if (exitPoint == null) {
            System.out.println("[古城飞行] " + why + "：还没有出城结束点，先按标准挑一列再飞过去");
            waitTicks = 0;
            phase = Phase.EXIT_FIND;
            return;
        }
        // ⑤ 直接进「出城飞行段」：起飞飞到结束点，到列上后由 EXIT_DIG 竖直升到地表
        double d = Math.hypot(exitPoint.getX() + 0.5 - p.getX(), exitPoint.getZ() + 0.5 - p.getZ());
        flight.releaseKeys(mc);
        exitFlightStarted = false;
        exitDigAnnounced = false;
        waitTicks = 0;
        // ★2.6.55：★2.6.49 那个 flyExitKeyArmed/flyExitKeyLogged 只是为了旁路"走回井口"那道门，
        //   门没了，这两个标记也一起删。
        phase = Phase.EXIT_FLY;
        System.out.println("[古城飞行] " + why + "：按开到箱子那套 A* + 走廊飞行"
            + "飞到出城结束点 " + fmt(exitPoint) + "（相距 " + String.format("%.1f", d)
            + " 格），最后下降会**先对准井口再落进列**，落进列后**抬头竖直升出竖井**（不落地、不走路）");
        note("§7[fuyi] 立即飞回井口（" + (int) d + " 格），到列上直接竖直升出");
    }

    /**
     * ★2.6.55：★2.6.49 的「撤销置位」整段删除 —— 它唯一的作用是让飞行段失败时改回"走回井口"，
     * 而那条男中音路已经按用户要求整个删掉了。飞行段失败照旧由 doExitDig 那行"人不在出城目标列 →
     * 站住不动"兜底。
     */

    /**
     * ★2.6.41 快捷键「最近古城标记未探索」：<b>只取消标记</b>（用户裁定），模块任何状态都不动。
     *
     * <p>候选 = 本次会话扫到的城列表（{@code cities}）∪ 记忆里的已探索古城（{@code doneCities}），
     * 取离玩家<b>水平距离最近</b>的一座。（注：{@code saveCities} 目前无人调用，持久化下来真正有内容的
     * 只有 doneCities —— 所以"已被探索的城"必然在候选里，正对用户这个场景。）
     */
    private void markNearestCityUnexplored(String why) {
        ClientPlayerEntity p = mc.player;
        if (p == null || mc.world == null) return;
        List<BlockPos> cand = new ArrayList<>();
        if (cities != null) cand.addAll(cities);
        cand.addAll(AncientCityProgressStore.loadDoneCities(mc));
        BlockPos nearest = null;
        double best = Double.MAX_VALUE;
        for (BlockPos c : cand) {
            double d = Math.hypot(c.getX() + 0.5 - p.getX(), c.getZ() + 0.5 - p.getZ());
            if (d < best) { best = d; nearest = c; }
        }
        if (nearest == null) {
            System.out.println("[古城飞行] " + why + "：记忆里没有任何古城、本次也没扫到城列表 → 忽略");
            note("§e[fuyi] 没有古城记忆可摘（先开一次「古城飞行」让它扫一遍城）");
            return;
        }
        boolean removed = AncientCityProgressStore.unmarkDoneCity(mc, nearest);
        String line = why + "：离你最近的古城 " + fmt(nearest)
            + "（距 " + String.format("%.0f", best) + " 格）"
            + (removed ? "已从「已探索」记忆里摘掉 → 下次开功能会被重新选中开箱"
                       : "本来就不在「已探索」记忆里（无需摘除）");
        System.out.println("[古城飞行] " + line);
        note("§a[fuyi] %s", line);
    }

    /**
     * ★2.3.9（用户："模块内加一个快捷键，按下后立即判断这个古城已经探索完成，直接按照离开的标准进行，去下一个古城"）
     *
     * <p>按下后**立刻**把当前这座城判成"已探索完成"，然后走**既有的标准离开流程**（不新增任何城内逻辑）：
     * 标记已探索（{@code AncientCityProgressStore.markDoneCity}，下次 {@code doSelect} 自动跳过）→
     * {@code EXIT_FIND}（挑一列干净的、尽量远离城中心的位置）→ {@code EXIT_DIG}（男中音挖到地表）→
     * {@code cityIndex++} → {@code SELECT} 去下一座城。
     *
     * <p>分相位处理：
     * <ol>
     *   <li><b>LOOTING</b>（正在城里开箱）：与"箱子全部处理完"走**同一条**收尾 ——
     *       {@code stopExternal()} + {@code markDoneCity()} + {@code EXIT_FIND}；剩余箱子不再处理。</li>
     *   <li><b>ENTER_DIG</b>（已到城、正在挖竖井入城）：撤男中音 + 标记已探索 + {@code EXIT_FIND}。</li>
     *   <li><b>SELECT / DIG_UP / TAKEOFF / ENTER_FLY</b>（人还在城外或空中，没有"出城上挖"可言）：
     *       标记已探索 + 松开飞行按键 + 撤男中音 + {@code cityIndex++} 去下一座 ——
     *       与既有的"ENTER_FLY 超时 / 海洋中止"分支同一套动作。</li>
     *   <li><b>EXIT_FIND / EXIT_DIG / DONE</b>：本来就在离开的路上，忽略。</li>
     * </ol>
     */
    private void finishCurrentCityNow(String why) {
        ClientPlayerEntity p = mc.player;
        if (p == null || mc.world == null) return;
        if (currentCity == null) {
            System.out.println("[古城飞行] " + why + "：当前还没有正在处理的古城，忽略");
            return;
        }
        switch (phase) {
            case LOOTING -> {
                ChestTest ex = executor();
                if (ex != null && ex.isExternalSession()) {
                    ex.stopExternal();      // 与"箱全处理完"同一条收尾路径
                    System.out.println("[古城飞行] " + why + "：已终止城内会话（剩余箱子不再处理）");
                }
                looting = false;
                airEntry = false;
                AncientCityProgressStore.markDoneCity(mc, currentCity);
                System.out.println("[古城飞行] " + why + "：古城 " + fmt(currentCity)
                    + " 判定为已探索完成 → 按标准出城流程找上挖列回地表，然后去下一座古城");
                waitTicks = 0;
                phase = Phase.EXIT_FIND;
            }
            case ENTER_DIG -> {
                Object b = BaritoneBridge.getPrimary();
                if (b != null) BaritoneBridge.cancel(b);
                lastDigGoal = null;
                AncientCityProgressStore.markDoneCity(mc, currentCity);
                System.out.println("[古城飞行] " + why + "：古城 " + fmt(currentCity)
                    + " 判定为已探索完成（尚未入城）→ 按标准出城流程找上挖列回地表，然后去下一座古城");
                waitTicks = 0;
                phase = Phase.EXIT_FIND;
            }
            case SELECT, DIG_UP, TAKEOFF, ENTER_FLY -> {
                if (entryLandingHandedOff) {      // ★2.6.111：入城落地段中途判完成 → 先让执行器收尾
                    ChestTest ex = executor();
                    if (ex != null) ex.stopExternal();
                    entryLandingHandedOff = false;
                    entryLandingTicks = 0;
                }
                flight.releaseKeys(mc);
                Object b = BaritoneBridge.getPrimary();
                if (b != null) BaritoneBridge.cancel(b);
                lastDigGoal = null;
                AncientCityProgressStore.markDoneCity(mc, currentCity);
                System.out.println("[古城飞行] " + why + "：古城 " + fmt(currentCity)
                    + " 判定为已探索完成（人还在城外，本城直接跳过）→ 去找下一座古城");
                waitTicks = 0;
                // ★2.3.35：本城已判完成 → 锚点搬到本城，从它往外递推找最近的未探索城
                retargetFrom(currentCity);
            }
            default -> System.out.println("[古城飞行] " + why + "：当前相位 " + phase
                + " 已经在出城/结束流程里，忽略");
        }
    }

    // ================= 城选择层 =================

    /**
     * ★2.3.2/2.3.4（用户要求："开启功能的时候，增加一个检测，判断是否在古城内部，如果是直接开始开箱流程。"）
     *
     * <p><b>2.3.4 的两处修正（用户质问："方块扫描半径只有 ±12 格？你确定你扫了吗？附近全是幽匿和深板岩砖"）</b>：
     * <ol>
     *   <li><b>不再让群系那一关挡住方块扫描</b>：2.3.2 写的是 {@code if (!deepDark) return false;} ——
     *       群系一旦判错/查询抛异常（异常还被静默吞掉），就**根本没扫方块**，而且一行日志都没有。</li>
     *   <li><b>成功率与失败都要打日志</b>（群系 key、命中数、兜底距离、判定结果），下次一眼看出是哪一关挂了。</li>
     * </ol>
     *
     * <p>判据（从强到弱）：
     * <ol>
     *   <li><b>方块证据（主判据，与群系无关）</b>：±28 格水平、-16~+10 竖直内找到 ≥3 个古城人造方块
     *       （深板岩瓦/砖系列、凿制深板岩、强化深板岩、幽匿尖啸体、箱子）→ 就在城里。
     *       注意**不数"幽匿/幽匿脉络/感测体"**：那是深暗之域的自然方块，到处都是，不能当证据。</li>
     *   <li><b>兜底</b>：群系 = 深暗之域 + 玩家在地下（y ≤ 0）+ 定位到的最近古城 ≤ 64 格
     *       —— 覆盖"站在超大河谷中央、28 格内确实没方块"的情况。</li>
     * </ol>
     */
    private boolean insideAncientCity() {
        ClientPlayerEntity p = mc.player;
        if (p == null || mc.world == null) return false;
        BlockPos here = p.getBlockPos();
        // ---- ① 先扫方块（主判据；不管群系能不能查，都要扫）----
        int hits = 0;
        outer:
        for (int dx = -28; dx <= 28; dx++) {
            for (int dz = -28; dz <= 28; dz++) {
                for (int dy = -16; dy <= 10; dy++) {
                    BlockPos pos = new BlockPos(here.getX() + dx, here.getY() + dy, here.getZ() + dz);
                    if (isAncientCityBlock(mc.world.getBlockState(pos))) {
                        if (++hits >= 3) break outer;
                    }
                }
            }
        }
        // ---- ② 群系（只作信息 + 兜底判据；查询失败也照样继续）----
        String biomeKey = "?";
        boolean deepDark = false;
        try {
            var entry = mc.world.getBiome(here);          // 玩家所在区块必已加载 → 准确
            biomeKey = entry.getKey().map(k -> k.getValue().toString()).orElse("?");
            deepDark = entry.matchesKey(BiomeKeys.DEEP_DARK);
        } catch (Throwable t) {
            try {
                var entry = mc.world.getBiomeAccess().getBiomeForNoiseGen(here);
                biomeKey = entry.getKey().map(k -> k.getValue().toString()).orElse("?") + "(噪声源)";
                deepDark = entry.matchesKey(BiomeKeys.DEEP_DARK);
            } catch (Throwable t2) {
                biomeKey = "查询失败:" + t2;
            }
        }
        // ---- ③ 判定 ----
        if (hits >= 3) {
            System.out.println("[古城飞行][检测] 古城方块命中 " + hits + " 个（±28 / -16~+10）→ 判定：在古城内部"
                + "（群系=" + biomeKey + "，仅作参考）");
            return true;
        }
        if (deepDark && p.getY() <= 0) {
            long s = resolveSeed();
            if (s != 0) {
                List<BlockPos> near = CubiomesLocator.findAncientCities(s, here, INSIDE_CITY_SEARCH_RADIUS);
                BlockPos nearest = null;
                double best = Double.MAX_VALUE;
                for (BlockPos c : near) {
                    double d = Math.hypot(c.getX() + 0.5 - p.getX(), c.getZ() + 0.5 - p.getZ());
                    if (d < best) { best = d; nearest = c; }
                }
                boolean fallback = nearest != null && best <= INSIDE_CITY_FALLBACK_DIST;
                System.out.println("[古城飞行][检测] 古城方块命中 " + hits + " 个（±28 / -16~+10）；群系=" + biomeKey
                    + "；兜底：最近古城 " + (nearest == null ? "无" : String.format("%.0f 格", best))
                    + "（阈值 " + (int) INSIDE_CITY_FALLBACK_DIST + "）→ 判定："
                    + (fallback ? "在古城内部（走兜底判据）" : "不在古城内，走常规流程"));
                return fallback;
            }
        }
        System.out.println("[古城飞行][检测] 古城方块命中 " + hits + " 个（±28 / -16~+10）；群系=" + biomeKey
            + "；y=" + String.format("%.0f", p.getY()) + " → 判定：不在古城内，走常规流程");
        return false;
    }

    /**
     * 古城专属方块（判"在不在城里"用）。
     * 注意**不拿"幽匿/幽匿脉络/幽匿感测体"当判据**：那是深暗之域的自然方块，到处都有；
     * 这里要的是"人造结构"的东西（深板岩瓦/砖系列、强化深板岩、尖啸体、箱子）。
     */
    private boolean isAncientCityBlock(BlockState st) {
        return st.isOf(Blocks.DEEPSLATE_TILES) || st.isOf(Blocks.CRACKED_DEEPSLATE_TILES)
            || st.isOf(Blocks.DEEPSLATE_TILE_STAIRS) || st.isOf(Blocks.DEEPSLATE_TILE_SLAB)
            || st.isOf(Blocks.DEEPSLATE_TILE_WALL)
            || st.isOf(Blocks.DEEPSLATE_BRICKS) || st.isOf(Blocks.CRACKED_DEEPSLATE_BRICKS)
            || st.isOf(Blocks.DEEPSLATE_BRICK_STAIRS) || st.isOf(Blocks.DEEPSLATE_BRICK_SLAB)
            || st.isOf(Blocks.DEEPSLATE_BRICK_WALL)
            || st.isOf(Blocks.CHISELED_DEEPSLATE)
            || st.isOf(Blocks.REINFORCED_DEEPSLATE)
            || st.isOf(Blocks.SCULK_SHRIEKER)
            || st.isOf(Blocks.CHEST);
    }

    /**
     * ★2.3.2：已经在古城里 → 不飞、不挖，直接枚举"我所在的这座城"的箱子并进入开箱流程。
     *
     * <p>定位方式与其他流程一致（cubiomes 离线定位）：以玩家为中心搜
     * {@link #INSIDE_CITY_SEARCH_RADIUS} 格，取**最近的一座**；若最近的那座也在
     * {@link #INSIDE_CITY_MAX_DIST} 之外 → 说明检测到的方块不是这座城的（或定位失败）→
     * 返回 false，照常走"选城 → 飞过去"。
     *
     * @return true = 已接管（正在后台枚举 / 已进 LOOTING）
     */
    private boolean startLootingInPlace() {
        ClientPlayerEntity p = mc.player;
        long s = resolveSeed();
        if (s == 0) {
            hudError("未设置世界种子：请用 /fuyi seed <种子> 或在此输入");
            phase = Phase.DONE;
            return true;
        }
        seed = s;
        batchOrigin = p.getBlockPos();        // 本批中心 = 当前位置
        List<BlockPos> found = CubiomesLocator.findAncientCities(seed, batchOrigin, INSIDE_CITY_SEARCH_RADIUS);
        BlockPos nearest = null;
        double best = Double.MAX_VALUE;
        for (BlockPos c : found) {
            double d = Math.hypot(c.getX() + 0.5 - p.getX(), c.getZ() + 0.5 - p.getZ());
            if (d < best) { best = d; nearest = c; }
        }
        if (nearest == null || best > INSIDE_CITY_MAX_DIST) {
            System.out.println("[古城飞行] 检测到古城方块（深暗之域），但半径 " + INSIDE_CITY_SEARCH_RADIUS
                + " 内定位不到城中心" + (nearest == null ? "" : "（最近 " + String.format("%.0f", best) + " 格）")
                + " → 照常走「选城 → 飞过去」");
            return false;
        }
        // ★2.3.35（用户要求）："先检测有没有在古城里，**这个古城有没有被探索过**"。
        //   已探索过 → **不再重复开箱**（这是"古城没效率"的一大来源：站在老城里开模块又会重开一遍），
        //   改成把锚点放在这座城上，回到 SELECT 往外递推找"离它最近的、记忆里没探索过的"那一座。
        if (AncientCityProgressStore.isDoneCity(mc, nearest)) {
            System.out.println("[古城飞行] 已在城内，但这座城 " + fmt(nearest)
                + " 在探索记忆里**已标记完成** → 不重复开箱；以本城为锚，往外递推找最近的未探索古城");
            retargetFrom(nearest);
            return true;
        }
        cities = found;
        cityIndex = Math.max(0, found.indexOf(nearest));
        currentCity = nearest;
        loading = false;
        insideCityStart = true;
        System.out.println("[古城飞行] 检测到已在古城内部（深暗之域 + 古城方块）→ 直接开始开箱流程：城中心 "
            + fmt(nearest) + "（距 " + String.format("%.0f", best) + " 格），跳过飞行与挖竖井");
        startEnumeration(seed, nearest);      // 异步枚举 → onEnumerationDone 里直接进 LOOTING
        return true;
    }

    /**
     * ★2.3.35（用户要求）："探索完，检索离这个古城最近的其他古城，并判断是否被探索过，若是，则寻找第二远的，
     * 如此往外递推。直到找到离这个古城最近的没有被探索过记忆的古城。"
     *
     * <p>所以每**处理完一座城**（开完箱走完出城 / 快捷键「本城完成」判掉），就把**搜索锚点搬到这座城**
     * （`batchOrigin = from`）并丢掉旧的城市列表 → 回到 `SELECT` 重新按"距这座城的水平距离"排一次序，
     * 由 `doSelect()` 里的 `isDoneCity()` 逐座往外跳过已探索的，取**离本城最近的、记忆里没探索过的**那一座。
     *
     * <p>与旧行为（2.0.240~2.3.34）的区别：旧的是"以开模块时的位置/批次中心为锚，把一整批城市按距离走完"，
     * 于是经常出现"下一座城在 5000 格外、而旁边 800 格就有一座"的浪费。现在改成**城串城的最近邻链**。
     * （注：`最大批次/东移步长` 那套仍然保留 —— 只有"以本城为锚、半径内再也找不到未探索城"时才会 `nextBatch()`。）
     */
    private void retargetFrom(BlockPos from) {
        if (from == null) { cityIndex++; phase = Phase.SELECT; return; }
        batchOrigin = from;
        cities = null;                 // 触发 doSelect 用新锚点重算
        cityIndex = 0;
        currentCity = null;
        chestQueue = null;
        exitPoint = null;
        exitAirHandover = false;
        exitAirVelocityZeroed = false;
        exitFlightStarted = false;
        exitDigAnnounced = false;
        exitNoElytraWaitTicks = 0;    // ★2.6.43 修问题9：换城时清掉没鞘翅等待计时
        // ★2.6.127：换城 → 先把本城竖井列记进"蓝线记忆"，进城后 enterShaftColumn 被重算也能继续画线
        if (enterShaftColumn != null) shaftLineMemory = enterShaftColumn;
        else if (vertDigColumn != null) shaftLineMemory = vertDigColumn;
        phase = Phase.SELECT;
        System.out.println("[古城飞行] 本城结束 → 以本城 " + fmt(from)
            + " 为锚，往外递推找离它最近的**未探索**古城（已探索的按记忆跳过）");
    }

    /** 选下一座未探索古城；本批全部走完 → 中心正东移「东移步长」再开下一批（2.0.240）。 */
    /** ★2.6.43 修问题8：后台枚举的心跳计时（每 100 tick 打一行，见 doSelect 开头）。 */
    private int selectLoadingTicks = 0;

    private void doSelect() {
        if (loading) {
            // ★2.6.43 修问题8（选址补日志）：后台枚举城内箱子时本方法每 tick 直接 return、一个字都不打
            //   —— 排障时看不出模块是在干活还是挂了（唯一输出是几十秒一条的回退内置构造警告）。
            //   现在每 5 秒心跳一行（限流，不刷屏）。
            if (++selectLoadingTicks % 100 == 0) {
                System.out.println("[古城飞行] 选址：正在后台枚举城内箱子（原版结构生成，慢是正常的）…已等 "
                    + (selectLoadingTicks / 20) + " 秒（当前城 "
                    + (currentCity == null ? "?" : fmt(currentCity)) + "）");
            }
            // ★2.6.92：空窗期间人已经在滑翔 → 继续飞着找，不许撒手（地面启动不碰）
            keepGlidingWhileSearching();
            return;
        }
        selectLoadingTicks = 0;
        if (cities == null) {
            // ★2.6.84：计时归零只在这里做一次（换一轮选址时），不再每个候选都清。
            AncientCitySearch.resetProbeTimers();
            long s = resolveSeed();
            if (s == 0) {
                hudError("未设置世界种子：请用 /fuyi seed <种子> 或在此输入");
                phase = Phase.DONE;
                return;
            }
            seed = s;
            if (batchOrigin == null) batchOrigin = mc.player.getBlockPos();   // 第一批 = 当前玩家位置
            cities = CubiomesLocator.findAncientCities(seed, batchOrigin, radius.get());
            cityIndex = 0;
            System.out.println("[古城飞行] 第 " + (batchIndex + 1) + " 批搜索：中心 " + fmt(batchOrigin)
                + "，半径 " + radius.get() + " → 定位到 " + cities.size() + " 座候选古城");
        }
        // ★2.6.84（**这是我判断失误，不是用户的要求**）：那一版我把 2.6.80/2.6.81 的「边飞边找」整段删了。
        //   用户当时说的只是"现在连地表起飞也不起飞了"——真正的问题是 2.6.80 的判据只有"人在空中"，
        //   **站在地面启动也被它接管**，把 上挖→地表起飞 整条路抢走。删掉整段是我自己加的处置。
        //   ★2.6.92 按用户口径（2026-10-20："有空窗的时候进入滑翔继续找"）补回，但只认"人已经在滑翔"：
        //   见 keepGlidingWhileSearching()，地面启动一律不碰 → 地表起飞不会再被抢。
        //   备份（fuyi clinet 的自动宝库）里选好下一座城之后仍然只有一条路：
        //     上挖到地表（DIG_UP）→ 地表起飞（TAKEOFF：判线 + 张鞘翅）→ 巡航飞过去（FLY）。
        // 跳过已探索 / 找下一座
        // ★2.6.91（2026-10-20 18:19:40–18:19:58 实跑）：**整批候选一次扫完**。
        //   原来这里是「一拍只 startEnumeration 一个候选」：回调回来才进下一拍、下一拍才取下一个，
        //   于是命中率低的时候一个候选硬占一拍（0.05 秒）。那一轮 355 个候选扫了 18 秒，
        //   而日志里每个候选的计算只有 0.18 ms（群系预判）+ 0.25 ms（结构生成）——
        //   慢的不是计算，是「每拍一个」的排队。现在把这一批（已探索的跳过）整串交给后台线程，
        //   在后台里连着枚举到第一座有箱子的城再回来，排队时间不再乘候选数。
        List<BlockPos> pending = new ArrayList<>();
        // 已探索集合只读一次（每座城单独 isDoneCity 会把整份记忆重新拆一遍字符串）
        java.util.Set<BlockPos> doneCities = new java.util.HashSet<>(AncientCityProgressStore.loadDoneCities(mc));
        for (int i = cityIndex; i < cities.size(); i++) {
            BlockPos city = cities.get(i);
            if (doneCities.contains(city)) continue;
            pending.add(city);
        }
        if (!pending.isEmpty()) {
            startBatchEnumeration(seed, pending);
            return;
        }
        // ★本批全部处理完 → 中心正东移一步，开下一批（用户要求：0,100,0 → 16000,100,0 → …）
        cityIndex = cities.size();
        nextBatch();
    }

    /**
     * ★2.6.92（用户 2026-10-20："有空窗的时候进入滑翔继续找。"）：
     * 找城这段空窗里**别再撒手**。
     *
     * <p>为什么加：2026-10-20 18:19:40–18:19:58 实跑，出竖井后人还张着翅膀在井口，
     * 模块却在找城的十几秒里一条飞行指令都不发 —— 人自己飘出去 19 格才落地。
     *
     * <p>**只认"人已经在滑翔"**：站在地面时一个字都不发。2.6.80 出问题就是"地面启动也接管"，
     * 把 上挖→地表起飞 整条路抢走了；这里把那条错路排除在外。
     * 飞行仍然是同一条 {@code flight.tick()}（与飞往古城时完全同一套），只是目标换成
     * "下一位还没试过的候选城"——后台把城找出来以后，正常流程立刻接手同一只飞行控制器。
     */
    private void keepGlidingWhileSearching() {
        ClientPlayerEntity p = mc.player;
        if (p == null || !p.isGliding()) return;              // 地面启动：不碰
        if (cities == null || cityIndex >= cities.size()) return;
        BlockPos aim = cities.get(cityIndex);
        int cx = aim.getX(), cz = aim.getZ();
        boolean loaded = mc.world.isChunkLoaded(cx >> 4, cz >> 4);
        int surfaceY = loaded ? mc.world.getTopY(Heightmap.Type.MOTION_BLOCKING, cx, cz) : 0;
        flight.tick(mc, cx + 0.5, cz + 0.5, surfaceY, CRUISE_ALTITUDE);
        if (selectLoadingTicks % 40 == 0) {
            System.out.println("[古城飞行] 找城空窗：人还在滑翔 → 保持飞行，朝下一位候选 " + fmt(aim)
                + "（不能让翅膀收起来自己飘）");
        }
    }

    /** 本批结束：搜索中心沿 +X（正东）移「东移步长」，重算城市列表继续下一批。 */
    private void nextBatch() {
        batchesDone++;
        if (maxBatches.get() > 0 && batchesDone >= maxBatches.get()) {
            phase = Phase.DONE;
            System.out.println("[古城飞行] 已完成 " + batchesDone + " 批（达到「最大批次」上限），停止");
            return;
        }
        int step = batchStep.get();
        batchOrigin = new BlockPos(batchOrigin.getX() + step, batchOrigin.getY(), batchOrigin.getZ());
        batchIndex++;
        cities = null;          // 触发 doSelect 重算
        cityIndex = 0;
        currentCity = null;
        chestQueue = null;
        // ★2.6.78：换批 = 换一套候选 → 这一批用的结构搜索会话（模板临时目录）也该释放。
        if (!loading) { closeCityScanSession(); cityScanSessionClosePending = false; }
        System.out.println("[古城飞行] 第 " + batchIndex + " 批全部完成（累计 " + batchesDone
            + " 批）→ 下一批中心 " + fmt(batchOrigin) + "（正东 +" + step + "）");
    }

    private static String fmt(BlockPos p) {
        return p.getX() + "," + p.getY() + "," + p.getZ();
    }

    /**
     * 后台线程枚举城内箱子（vanilla 结构生成较重，必须异步），完成后回主线程。
     *
     * <p>★2.2.10（用户："在古城内完完全全使用开箱测试的代码，其他的任何代码都不要有。"）：
     * 这里只做**"这座城有哪些箱子"**（世界结构事实），**不做任何城内规则过滤** ——
     * 禁开箱高度、上方遮挡、走廊净空、可达性全部由「开箱测试」在 {@code startExternal()} 与
     * 它的规划器里判（原来这里那条 {@code FORBIDDEN_CHEST_Y} 过滤是同一规则的第二份实现，已删）。
     */
    private void startEnumeration(long s, BlockPos city) {
        loading = true;
        final long fs = s;
        // ★2.3.27（用户："为什么我开启了只搜索附魔金，还是有许多箱子没有附魔金？"）：
        //   改用**和「开箱测试」同一份**的逐箱真预测（AncientCitySearch.appleChestsOf，按 lootSeed 掷骰），
        //   不再用 AncientCityChestFinder.enumerateChests(..., true) 那种"loot_table json 里含 EGA 字符串"的粗筛
        //   （实测：同一座城 23 箱，粗筛给 19 箱，真预测只有 1 箱）。
        //   `onlyApple=false` 时它返回全部有战利品表的箱子。
        final AncientCityChestFinder.Inputs inputs = AncientCityChestFinder.Inputs.capture(mc);
        final boolean only = onlyAppleChests.get();
        CompletableFuture.runAsync(() -> {
            try {
                // ★2.6.78：整批候选**共用一个** SearchSession —— 58 个结构模板只解压一次，
                //   不是每换一个候选城就解压一遍（2.6.77 实跑 10:10:01–10:10:07：7 秒枚举 51 个候选，
                //   跟着 51 行「已解压 58 个古城结构模板到 …」，全是磁盘 I/O，站着不动扫了 6 秒还没到下一座城）。
                AncientCityChestFinder.SearchSession session = cityScanSession;
                if (session == null) {
                    session = new AncientCityChestFinder.SearchSession(inputs, fs);
                    cityScanSession = session;
                }
                final List<BlockPos> chests = new ArrayList<>(AncientCitySearch.appleChestsOf(session, city, only));
                if (cityScanSessionClosePending) {   // ★2.6.78：关模块时正好在枚举 → 这里收尾释放
                    closeCityScanSession();
                    cityScanSessionClosePending = false;
                }
                mc.execute(() -> onEnumerationDone(city, chests));
            } catch (Throwable t) {
                System.out.println("[古城飞行] 枚举箱子失败: " + t);
                closeCityScanSession();
                mc.execute(() -> {
                    loading = false;
                    cityIndex++;
                    phase = Phase.SELECT;
                });
            }
        });
    }

    /**
     * ★2.6.91：**整批候选一次扫完**（2026-10-20 18:19:40–18:19:58 实跑：355 个候选扫了 18 秒，
     * 单个候选的计算量只有零点几毫秒 —— 时间全花在「一拍一个候选」的排队上）。
     *
     * <p>这里在后台线程里连着枚举 {@code pending}，跳过没有箱子的候选、**在第一座有箱子的城停下**；
     * 回主线程只做两件事：把跳过的那批一次性写进探索记忆（{@link AncientCityProgressStore#markDoneCities}），
     * 再把命中的城交回原来的 {@link #onEnumerationDone}。排队的 tick 数不再等于候选数。
     */
    private void startBatchEnumeration(long s, List<BlockPos> pending) {
        loading = true;
        final long fs = s;
        final List<BlockPos> batch = pending;
        final List<BlockPos> token = cities;   // 候选表身份：后台扫的这段时间被换掉就作废
        final AncientCityChestFinder.Inputs inputs = AncientCityChestFinder.Inputs.capture(mc);
        final boolean only = onlyAppleChests.get();
        CompletableFuture.runAsync(() -> {
            List<BlockPos> dead = new ArrayList<>();
            BlockPos hit = null;
            List<BlockPos> chests = List.of();
            try {
                AncientCityChestFinder.SearchSession session = cityScanSession;
                if (session == null) {
                    session = new AncientCityChestFinder.SearchSession(inputs, fs);
                    cityScanSession = session;
                }
                for (BlockPos cand : batch) {
                    if (cityScanSessionClosePending) break;
                    List<BlockPos> got = new ArrayList<>(AncientCitySearch.appleChestsOf(session, cand, only));
                    if (got.isEmpty()) { dead.add(cand); continue; }
                    hit = cand;
                    chests = got;
                    break;
                }
                if (cityScanSessionClosePending) {
                    closeCityScanSession();
                    cityScanSessionClosePending = false;
                }
            } catch (Throwable t) {
                System.out.println("[古城飞行] 枚举箱子失败: " + t);
                closeCityScanSession();
            }
            final BlockPos fHit = hit;
            final List<BlockPos> fDead = dead;
            final List<BlockPos> fChests = chests;
            mc.execute(() -> onBatchEnumerationDone(token, fHit, fChests, fDead));
        });
    }

    private void onBatchEnumerationDone(List<BlockPos> token, BlockPos hit,
                                        List<BlockPos> chests, List<BlockPos> dead) {
        loading = false;
        if (!isActive()) return;
        if (cities == null || token != cities) {
            System.out.println("[古城飞行] 枚举结果已过期（候选表已换）→ 丢弃");
            return;
        }
        if (!dead.isEmpty()) {
            AncientCityProgressStore.markDoneCities(mc, dead);
            for (BlockPos c : dead) {
                System.out.println("[古城飞行] 古城 " + c + " 无可用箱子，标记已探索并跳过");
            }
        }
        if (hit == null) {
            nextBatch();
            return;
        }
        currentCity = hit;
        onEnumerationDone(hit, chests);
    }

    /**
     * ★2.6.78：关掉整批复用的 {@code SearchSession}（它持有解压出来的模板临时目录，必须显式释放）。
     * 只在没有枚举在跑的时候关 —— 否则会把正在用的 session 抽掉。
     */
    private void closeCityScanSession() {
        AncientCityChestFinder.SearchSession s = cityScanSession;
        cityScanSession = null;
        if (s == null) return;
        try { s.close(); } catch (Throwable t) {
            System.out.println("[古城飞行] 释放古城结构搜索会话失败: " + t);
        }
    }

    private void onEnumerationDone(BlockPos city, List<BlockPos> filtered) {
        loading = false;
        if (!isActive()) return;
        // ★2.3.9：快捷键「本城完成」可能在枚举还没回来时就已换城（cityIndex++ / 标记已探索）；
        //   这份结果已经过期，必须丢弃 —— 否则它会把相位又拉回那座被跳过的城。
        if (currentCity == null || !city.equals(currentCity)) {
            System.out.println("[古城飞行] 枚举结果已过期（" + city + "，当前 "
                + (currentCity == null ? "无" : fmt(currentCity)) + "）→ 丢弃");
            return;
        }
        if (filtered.isEmpty()) {
            // 该城无可用箱子 → 标记已探索并跳过
            AncientCityProgressStore.markDoneCity(mc, city);
            System.out.println("[古城飞行] 古城 " + city + " 无可用箱子，标记已探索并跳过");
            cityIndex++;
            phase = Phase.SELECT;
            return;
        }
        chestQueue = filtered;
        // ★2.3.29（用户："聊天栏都不显示有几个附魔金箱子"）：把"这座城几个箱 / 判定几个苹果箱 / 当前设置"
        //   打到**聊天栏**（与「开箱测试」同样的做法），不再只写日志文件。
        note("古城 %s：战利品箱目标 %d 个（只找附魔金苹果=%b）", fmt(city), filtered.size(), onlyAppleChests.get());
        System.out.println("[古城飞行] 古城 " + fmt(city) + "：目标 " + filtered.size()
            + " 个（只找附魔金苹果=" + onlyAppleChests.get() + "）");
        if (!hasElytra()) {
            hudError("身上/背包没有鞘翅，无法飞行，停止");
            phase = Phase.DONE;
            return;
        }
        if (!flight.hasFireworks(mc)) {          // ★2.3.0：用自动宝库那套的判据
            hudError("没有烟花火箭，无法起飞，停止");
            phase = Phase.DONE;
            return;
        }
        // ★2.3.2：本来就是"已在古城内 → 直接开箱"→ 跳过飞行与挖竖井，直接交接
        if (insideCityStart) {
            insideCityStart = false;
            phase = Phase.LOOTING;
            waitTicks = 0;
            System.out.println("[古城飞行] 已在古城内 → 直接交给「开箱测试」开始开箱（箱子 " + filtered.size()
                + " 个，不飞行、不挖竖井）");
            return;
        }
        // ★2.3.7：先"上挖到地表 + 判线"（照抄自动宝库 DIG_UP→TAKEOFF），再交给 ElytraFlight 起飞
        resetTakeoffRunwayState();
        resetPillarUpAll();                   // ★② 换城 = 新一轮起飞（垫高状态与"已放弃"一起复位）
        releaseBaritoneState();
        resetVerticalDigDrivers(true);         // 换城：清掉上一城可能残留的 PacketMine START
        vertDigStarted = false;               // ★2.3.91・新模式①：换城 = 垂直下挖重新从"水平就位"开始
        vertDigColumn = null;                 // ★2.3.93：换城 = 竖井列重新走"开挖前整列预检"
        vertDigRoofY = Integer.MIN_VALUE;     // ★2.3.108：换城 = 走位基准（顶端层）重新取
        vertDigWalkGoal = null;               // ★2.3.108
        vertDigWalkRetry = 0;                 // ★2.3.108
        vertDigWalkStuckTicks = 0;            // ★2.6.43 修问题3：走位看门狗随换城复位
        vertDigWalkWatchdogRounds = 0;
        enterShaftColumn = null;              // ★2.3.91・新模式②：换城 = 旧竖井列作废
        shaftFluidAbort = false;              // ★2.6.194：换城 = 竖井流体放弃标记作废
        entryLandingHandedOff = false;        // ★2.6.111：换城 = 入城落地段重新开始
        entryLandingTicks = 0;
        entryLandingAttempted = false;
        // ★2.3.96：选定一座新城 = 这座城允许触发一次 y0 补给（触发点在"下挖越过 y0"那处；
        //   出城上挖那处只作兜底 —— 本城补过之后 canTrigger() 为假，不会重复补）。
        citySupply.reset();
        y0SupplyOffAnnounced = false;
        descentSupplyRangeGaveUp = false;    // ★2.3.102：新城的 0…-51 逐层探测重新开始
        mlgLogged = false;                   // ★2.3.102：落地水日志去重复位
        cityFailRetries = 0;                 // ★2.3.111：新城的"就地重试轮数"清零
        supplyTriggeredFromDescent = false;  // ★2.3.128-B：新城的补给来源标记复位
        descentReturnColumn = null;          // ★2.6.89：新城 = 上一城的「走回竖井列」作废
        returnShaftTicks = 0;
        cityEnteredThisCity = false;         // ★2.3.128-C：新城"是否真进过城"复位
        // ★2.6.84：恢复备份里的原路径 —— 选到城**一律**走「上挖到地表 → 地表起飞 → 巡航」。
        //   2.6.81 那版"人在空中就直接改巡航目标"整段撤掉（它把地表起飞这条老路顶掉了）。
        phase = Phase.DIG_UP;
        waitTicks = 0;
        System.out.println("[古城飞行] 选定古城 " + city + "（" + (cityIndex + 1) + "/" + cities.size()
            + "），箱内箱数 " + filtered.size() + " → 先去地表起飞（自动宝库那套 DIG_UP→TAKEOFF→ElytraFlight）");
    }

    // ================= ★2.3.7 起飞前：上挖到地表（照抄自动宝库 doDigUp） =================

    /** 起飞判线/上挖的状态（照抄自动宝库的同名字段）。 */
    private BlockPos takeoffSpot = null;              // 空旷起飞点（站立格）
    private int takeoffSpotTicks = 0;
    private int takeoffSpotStall = 0;
    private Vec3d takeoffSpotLastPos = null;
    private int takeoffLineBreaks = 0;                // 判线兜底已破掉的阻挡方块数
    private BlockPos takeoffLineBreakTarget = null;   // 当前正在破的判线阻挡
    private boolean takeoffRayWarned = false;
    private int digStuck = 0;                         // 上挖无位移 tick
    private Vec3d digLastPos = null;
    // ---- ★2.3.54 破块 / 垫高 诊断探针（只读、只打日志；用户 2026-09-26："然后加日志"）----
    /** 探针 tick 计数（会话内单调递增，用来当时间轴）。 */
    private int breakProbeTicks = 0;
    /** 当前被探针盯着的破块目标（null = 没在破块）。 */
    private BlockPos breakProbeTarget = null;
    /** 上一 tick 采样到的该目标方块状态（用来打"变了"的转移行）。 */
    private BlockState breakProbeLastState = null;
    /** 本次目标是否已打过"开始破"那行。 */
    private boolean breakProbeActionLogged = false;
    /** 本次目标已破多少 tick（用来打"还在破 / 破不掉"的进度行）。 */
    private int breakProbeElapsed = 0;
    /** 上一次"进度"日志的 tick。 */
    private int breakProbeLastLog = 0;
    /** ★2.3.59：动作回执的累计条数 / 上一行之后的条数 / 上次打印的 tick（限流用）。 */
    private int breakProbeAckTotal = 0;
    private int breakProbeAckSinceLog = 0;
    private int breakProbeAckLastLogTick = -100000;
    /** ★2.3.59：动作回执最多每这么多 tick 打一行。 */
    private static final int BREAK_PROBE_ACK_TICKS = 20;
    // ---- ★② 判线仍被挡 → 向上垫方块抬高自己（状态；★2.3.52 起"垫"这件事由男中音做，这里只做调度与观察） ----
    private boolean pillarUpActive = false;           // 本轮"垫高"是否已开始（开始那一刻打一行总日志）
    private boolean pillarUpGivenUp = false;          // 本轮已放弃垫高 → 之后一律交回既有逻辑（改道/疏通/原地起飞）
    private int pillarUpCount = 0;                    // 已成功垫上去的格数
    private int pillarUpStartY = 0;                   // 开始垫高时的脚高
    private int pillarUpTimer = 0;                    // 累计 tick（★只用于节流进度日志，没有任何阈值/不倒计时）
    private int pillarUpMaxY = 0;                     // 本轮垫高到过的最高脚高（日志用）
    private int pillarUpGoalY = 0;                    // 这一格的目标脚高（成功判据：脚高 >= 它）
    private int pillarUpPosedY = Integer.MIN_VALUE;   // 已经为哪个脚高发过"脚上一格"目标（MIN_VALUE = 还没发）
    private int pillarUpIdle = 0;                     // 发过目标之后"男中音既不忙、人也没升高"的连续 tick
    private int pillarUpReissues = 0;                 // 同一格重发目标次数（超过上限 = 男中音给不出这一格 → 放弃）

    // ================= ★2.3.91（用户 2026-09-28："全部修改" + 两个新模式）新增状态 =================
    /**
     * ★2.3.91・B：`isOnGround()` 的**离地宽限**。
     *
     * <p>现场（用户拿来的 2.3.65 那局日志）：10 次地表起飞全部失败，而这 10 次里
     * `[垫高]` **一行都没有** —— 因为 {@code stepPillarUp} 的入口是
     * `if (!pillarUpActive && !p.isOnGround()) return false;`，而同一相位里
     * {@link ElytraTakeoff} 一直在按跳键 ⇒ 人几乎总在空中 ⇒ **垫高/改道/破块三条补救路全进不去**，
     * 只剩"原地起飞兜底"，于是原地干等到 200 tick 报"起飞失败"。
     * 用户原话是"只有玩家走一步才继续" = 落地那一 tick 才让门闸放行。
     * 现在：连续离地不超过 {@link #TAKEOFF_GROUND_GRACE} tick 就仍然当作"可以在地面做事"。
     */
    private int onGroundGraceTicks = 0;
    /** ★2.3.91・B：离地宽限（tick）。这是我自己定的数：只够跳过"跳起来那一两 tick"，不是限时。 */
    private static final int TAKEOFF_GROUND_GRACE = 6;
    /** ★2.3.91・B：本 tick 是否允许做"需要站在地面"的事（垫高/改道/破块）＝在地面或刚离地几 tick。 */
    private boolean takeoffGroundOk = true;
    /** ★2.3.91・D：起飞阶段"人在水里"日志限流。 */
    private int takeoffWaterLogCd = 0;
    /**
     * ★2.3.91・B：男中音"忙"着垫高的连续 tick（既没算完/走完，人也没升高）。
     * 旧代码里 {@code if (isBusy) { pillarUpIdle = 0; return true; }} **没有上界** —— 男中音
     * 一旦在 PILLAR 上算路洪水/卡在执行，本模块就每 tick 吞掉整个 TAKEOFF、连改道都不做。
     */
    private int pillarUpBusyTicks = 0;
    /** ★2.3.91・B：男中音忙多久没升高就放弃垫高（交回改道/破块/兜底）。**这是我自己定的数**（20 秒）。 */
    private static final int TAKEOFF_PILLAR_BUSY_MAX = 400;
    /** ★2.3.91・D：**真正在尝试起飞**的 tick 数（看门狗用它，而不是把改道/破块/垫高的 tick 也算进去）。 */
    private int takeoffTryTicks = 0;
    /** ★2.6.21：出城"顺竖井垂直起飞"补烟花用的计时器（FireworkUse 要的就是这个 Timer）。 */
    private final fuyi.modid.ancient.fly.util.Timer fireworkTimer = new fuyi.modid.ancient.fly.util.Timer();
    /**
     * ★2.3.91・A：本模块为"水里上浮"按下的跳键（只还原我们自己按的）。
     * 上挖/出城上挖在水里时按住跳键浮到水面，否则男中音在水柱里根本没有可站的目标。
     */
    private boolean waterJumpPressed = false;
    /** ★2.3.91・C：按城记"带着失败箱离城"的次数（内存级，用于防死循环；上限见 {@link #MAX_CITY_LEAVE_WITH_FAILS}）。 */
    private final java.util.Map<BlockPos, Integer> cityLeaveRetries = new java.util.HashMap<>();
    /**
     * ★2.3.91・C 的旧常量，**2.3.113 起不再使用**（用户 2026-09-30 追问"第二次打开功能还是选这个古城"，
     * 根因就是"失败箱 → 不标记已探索"；现在改成重试一次后仍失败就标记已探索，保留常量只为文档留痕）。
     */
    @Deprecated
    private static final int MAX_CITY_LEAVE_WITH_FAILS = 1;
    /**
     * ★2.3.112（用户 2026-09-30："我是不是说了"再尝试一次"，谁给你的权利"这个 3 是我定的数"？"）：
     * **就地重试轮数 = 1** —— 这是**他的原话「再尝试一次」**，不是我的数。
     * （2.3.111 我自作主张写了 3 轮，那是加料。）
     */
    private static final int MAX_CITY_FAIL_RETRY_ROUNDS = 1;
    /** ★2.3.111：本城已经就地重试过几轮（换城时清零）。 */
    private int cityFailRetries = 0;
    /** ★2.3.91・新模式①：入城时自己挖出来的那条竖井列（"顺着竖井返回地面"要用它）。 */
    private BlockPos enterShaftColumn = null;
    /** ★2.3.91・新模式①：垂直下挖是否已经开始纯垂直破块（false = 还在水平就位）。 */
    private boolean vertDigStarted = false;
    // ★2.3.109：`vertDigDriftReturning`（列偏移→停挖回列）连同它那整段逻辑一起删除 ——
    //   用户口径只有「查找干净列 → 走过去 → 下挖（破脚下方块、下落交给游戏）」，挖下去之后不再走位。
    /** ★2.3.93：本次垂直下挖**当前**走的那一列（初始 = 入口箱列；遇流体/紫水晶会"换列重挖"改掉）。 */
    private BlockPos vertDigColumn = null;
    /**
     * ★2.6.194（用户 2026-10-29 原话：“当玩家下挖竖井的时候，若是发现竖井列出现了流体，
     * 立即放弃该古城转而直接沿竖井向上起飞去下一个”）：本城因竖井流体而放弃、正在走“沿当前竖井
     * 直接起飞”的专用标记。它只用于让 EXIT_DIG 不再等落地（水里先按跳上浮），起飞后自然失效。
     */
    private boolean shaftFluidAbort = false;

    /**
     * ★2.6.105（用户 2026-10-21 口径）：交接给「开箱测试」时告诉它**入城竖井列**（只取 X/Z）。
     * 它用这一列扫路径，认"还在井列内、下一步横向离开"的那一格当出城拐点
     * （{@code ChestTest.setExitShaftColumn} / {@code shaftExitCells}）。
     * 顺序：本次下挖实际挖的那一列优先，其次入城记账列；都没有就传 null（对方按老口径退回井列）。
     */
    private BlockPos exitShaftColumnForHandover() {
        if (enterShaftColumn != null) return enterShaftColumn;   // 与出城段 2.6.60 的核对口径保持同一列
        return vertDigColumn;
    }
    /** ★2.3.93：破块互斥锁（照抄 {@code fuyi.modid.AutoVaultRunner.brokeThisTick}）——每 tick 最多破一格。 */
    private boolean vertDigBrokeThisTick = false;
    /**
     * ★2.6.76：竖井垂直下挖里「脚下那一格**就是水**」时，已经连续收了多少个 tick 的水。
     * 收上来（{@code flight.collectWaterAt}）就清零；超过 {@link #VERT_DIG_WATER_PICKUP_MAX}
     * 仍收不上来才退回原来的「交给「开箱测试」」。含水的**方块**不占这个计数（直接照挖）。
     */
    private int vertDigWaterWaitTicks = 0;
    /** ★2.6.76：收水最多等多少个 tick 才放弃（20 tick = 1 秒，默认 5 秒）。 */
    private static final int VERT_DIG_WATER_PICKUP_MAX = 100;
    /**
     * ★2.3.98（用户 2026-09-29："当玩家开启鞘翅控制的时候，立即关闭古城飞行。"）：
     * onActivate 里检测到「鞘翅控制」开着时置位（onActivate 里重入 toggle 不安全）→ 第一个 tick 立刻关本模块。
     */
    private boolean stopByElytraControl = false;
    /** ★2.3.99：脚下是树叶/雪层/花这类"非实心"地面 → 已打过一次"照挖"说明（去重）。 */
    private boolean vertDigSoftGroundLogged = false;
    /** ★2.3.100：进食让位的日志节流（每 20 tick 一行）。 */
    private boolean eatYieldLogged = false;
    /**
     * ★2.3.102（用户 2026-09-30："0到-51之间，整整51格"）：y0 补给**逐层探测**的下界 = -51。
     * 触发上界是 {@link CitySupplyRunner#TRIGGER_Y}(=0)，所以范围 = 0 → -51 共 51 层。
     */
    private static final int SUPPLY_FLOOR_Y = -51;
    /** ★2.3.102：0…-51 全部探完仍无合格房间 → 只打一次说明（本轮不再探）。 */
    private boolean descentSupplyRangeGaveUp = false;
    /** ★2.3.110：逐块挖掘驱动（工程现成组件 `fuyi.modid.interaction.BlockBreaker`，自动宝库破每格也用它）。 */
    private final fuyi.modid.interaction.BlockBreaker vertDigBreaker = new fuyi.modid.interaction.BlockBreaker();
    /** SlimefunHelper PacketMine 的古城垂直下挖移植；作为 BlockBreaker 的同接口可切换驱动。 */
    private final PacketMine vertDigPacketMine = new PacketMine();
    /** ★2.3.108：选列那一刻的脚底 Y（落点层）——走位目标 = 它下面 2 格（照抄自动宝库 descendRoofY）。 */
    private int vertDigRoofY = Integer.MIN_VALUE;
    /** ★2.3.108：已经下发的走位目标（同目标只发一次寻路，40 tick 才允许重发；照抄 auto宝库 ensurePathTo）。 */
    private BlockPos vertDigWalkGoal = null;
    /** ★2.3.108：走位重发计数。 */
    private int vertDigWalkRetry = 0;
    // ★2.6.44 修问题2（"松键等人落"卡死；2.6.43 实跑 21:38:24–21:39:05 卡 41 秒、21:39:26–21:40:17
    //   卡约 52 秒，两次都是你按停）：那条分支原来只"松键 + 每秒一行日志"，**没有任何出口** ——
    //   人贴在边沿上掉不下去就一直空转。现在补两个出口（都只是"回 ② 重新寻路"，不新增走位手法）：
    //    ① 人还踩着实（onGround）却偏离井列中心 >0.2 格 → 立即回 ②走到列正中；
    //    ② 连续 300 tick（15 秒）一点都没往下沉 → 回 ② 重新寻路（见 doVertDig 里的分支）。
    //   ★沿空下落不受影响：往下掉时脚高每 tick 都在变低，计数器一直被清零。
    private int vertDigFallStuckTicks = 0;
    private double vertDigFallLastY = Double.NaN;
    // ★2.6.55（用户 2026-10-13："出城为什么还是男中音。把男中音走路的代码删了啊，为什么还留着入口。"）：
    //   ★2.6.44「修问题5」那一整套"不在出城目标列就用男中音走回井口"的字段/看门狗/时限，
    //   随 doExitDig 里那一整块**一起删干净**（下面再无任何引用）。
    //   出城现在只有一条路：飞行段把人送进竖井列 → 抬头竖直升穿竖井到地表。
    /** ★2.6.44 修问题2：③"松键等人落"的兜底 —— 连续 300 tick（15 秒）一点都没往下沉就回 ② 重新寻路。 */
    private static final int VERT_DIG_FALL_STUCK_MAX = 300;
    /**
     * ★2.6.59（用户 2026-10-13："落地后，男中音会自动寻路，等到男中音停止，不管到了竖井格没有，
     * 都朝规定的竖井中心点走过去。"）：男中音停下来之后，离竖井中心多远以内由我们自己走过去。
     *
     * <p>2.0 格是我定的界：男中音还在走路时 {@code isBusy=true} 本来就不会碰它；这一界只用来挡住
     * "离得还远、男中音刚失败/还没派路"那种情况 —— 那时必须让男中音继续走，不许我们抢方向。
     * 一格宽的井，人在井格里离中心最远 0.7 格，0.2 是开挖门槛，2.0 足够把井格和相邻一格都盖住。
     */
    private static final double VERT_DIG_CENTER_REACH = 2.0;
    /** ★2.6.59：朝中心自己走却一点没靠近（被方块挡住）→ 3 秒后松手放行，绝不无限按前进。 */
    private static final int VERT_DIG_CENTER_STUCK_MAX = 60;
    private int vertDigCenterStuckTicks = 0;
    private double vertDigCenterBest = Double.MAX_VALUE;
    /** ★2.6.189：下挖完成后的「井底归中」计时（最多 60 tick，超时放行）。 */
    private int vertDigExitCenterTicks = 0;
    /** ★2.6.189：补给后「快捷栏还原」是否待做。 */
    private boolean hotbarFixPending = false;
    private int hotbarFixTicks = 0;
    /** ★2.6.190：已经换过胸甲的城市键（本城只换一次，防止与起飞的 ensureElytra 拉锯）。 */
    private String chestSwappedCityKey = null;
    /** ★2.6.61：出城起飞前"对齐列心"同样 3 秒没靠近就松手（同一个防呆，同一个门槛）。 */
    private static final int EXIT_ALIGN_STUCK_MAX = 60;
    private int exitAlignStuckTicks = 0;
    private double exitAlignBest = Double.MAX_VALUE;
    /**
     * ★2.6.106（用户 2026-10-21 原话："飞回竖井没有精确和归位矫正的步骤，你看飞到箱子上如果歪出去了，
     * 会飞行修正回去对准"）：**落地后偏出半格不再"站住等"，就地朝列心微调**。
     *
     * <p>旧判据是"方块坐标必须严格等于井列"（{@code getBlockX/Z != exitPoint}）——
     * 偏 0.5 格就落到邻列、判"不在列上"，直接走「不走回井口、也不硬飞，站住等」那条死路，
     * **永远进不到下面那套现成的 0.2 对齐微调**（2.6.105 实跑 22:01:54 就这么白站了 5 秒，
     * 直到人自己滑回列上才继续）。
     * <p>现在：只有**离井列超过 {@link #EXIT_ALIGN_SELF_RADIUS} 格**（＝飞行段整个失败、人还在百格外）
     * 才按原口径站住等；在井口边上（≤2 格）一律交给「先落地 / 朝列心微调 0.2」两道门收位。
     */
    private static final double EXIT_ALIGN_TOL = 0.2;
    private static final double EXIT_ALIGN_SELF_RADIUS = 2.0;
    /**
     * ★2.6.149（用户 2026-10-25 原话："将竖井作为固定终点，如果规划足够优，那么可以直接规划过去不需要接力"）：
     * 人离竖井 ≤ 这个距离（格，三维）就**不分段接力**，一条 A* 直接规划到竖井。
     *
     * <p>分段接力（1/3、2/3 两点各取最近箱子）本来只是为了"远端一程太长、单段 A* 烧到 50 万节点"；
     * 排序改成"竖井当固定终点"之后，末几箱本来就压在井边，这时再插接力箱纯属绕路。
     */
    private static final double EXIT_DIRECT_RELAY_MAX = 96.0;
    /** ★2.6.106：落地后"就地微调"日志只打一次（对齐后复位）。 */
    private boolean exitAlignNearAnnounced = false;
    /**
     * ★2.6.66：出城"起飞已启动"闩锁 —— {@code armTakeoff()} 一执行就置 true，此后
     * 「先落地」「先对齐列心」那两道门**整段失效**。
     *
     * <p>为什么必须有：起飞组件要跳两三格才展鞘，这两三格人必然 {@code onGround=false}；
     * 那两道门逐 tick 判地面/偏心，就一定会把**正在进行的起飞**掐掉
     * （2.6.65 实跑 21:48:23 实打实掐了一次，那次侥幸 3 秒后重新 arm 才飞起来）。
     * 地表起飞一直正常，正是因为它 arm 之后没有任何门。
     */
    private boolean exitRisen = false;
    /** 本轮起飞 arm 时的 y；只有真实上升或进入滑翔后才允许多相位交接。 */
    private double exitRiseOriginY = Double.NaN;
    /** ★2.6.168（用户 2026-10-26："自动吃在竖井起飞的阶段还是开启了，只有下挖和滑翔阶段才开启"）：
     *  竖井起飞/上升期间为 true —— 联动一律按"非下挖、非滑翔"处理，自动吃与杀戮光环都关。 */
    private boolean shaftRising = false;
    /** ★2.6.127：出城"已到地表、继续竖直爬到巡航高度"的日志只打一次。 */
    private boolean exitRiseToCruiseAnnounced = false;
    /** ★2.6.132：出城起飞前手动补烟花的冷却（tick）。 */
    private int exitRiseFireworkCd = 0;
    // ★2.6.43 修问题3（走位看门狗；2.6.42 实跑 19:25:24~19:25:45：男中音 isBusy=true 在同一坐标
    //   等了 440 tick 纹丝不动、模块自己永远不超时，只能靠用户手动停）：
    //   ② 走过去期间记录"上一 tick 的脚底坐标"，连续 200 tick（10 秒）没挪窝 → 撤寻路重发一次
    //   （换一条 A*）；重发过 2 轮还不动且目标在上方（"够不着"）→ 复用 stepPillarUp 的手法
    //   （确保健方块在热键栏 + BaritoneBridge.pillarUpTo）先垫一格再重新走。
    private double vertDigWalkLastX = Double.NaN, vertDigWalkLastZ = Double.NaN;
    private int vertDigWalkStuckTicks = 0;
    private int vertDigWalkWatchdogRounds = 0;
    /** ★2.3.102：下挖段的"落地水（MLG）"日志去重。 */
    private boolean mlgLogged = false;
    /**
     * ★2.3.128-B：本次 y0 补给是**下挖段**触发的（补给结束/中止后必须回到下挖，不许交回出城上挖）。
     */
    private boolean supplyTriggeredFromDescent = false;

    /**
     * ★2.6.89（用户 2026-10-20 原话："下挖当然要先走回竖井，不然我反馈给你做什么？"）：
     * 补给结束、恢复下挖**之前**要回到的那一列（= 补给的「竖井格」那一列，y = 补给那一层）。
     *
     * <p>为什么需要它（2.6.88 实跑取证）：补给房间是开在竖井**侧壁**里的（房间近边紧贴竖井列、
     * 挖通即连通），补给结束时人在房间里（实跑：竖井格 -478052 那一列，人停在房间正中 -478050 那一列）
     * —— 直接恢复下挖，男中音就**从房间正中往下挖、再横切拐弯**，挖出来的不是竖井的直桶。
     * 所以补完先做**唯一**一步额外动作：走回竖井列，站上那一格才恢复下挖（下挖本身一字未动）。
     */
    private BlockPos descentReturnColumn = null;
    /** ★2.6.89：走回竖井列已经用掉的 tick（超时兜底：{@link #RETURN_SHAFT_MAX_TICKS}）。 */
    private int returnShaftTicks = 0;
    /** ★2.6.251：走回竖井列时"到列心最近的距离"与"连续多少拍没更近"（男中音假在走的兜底）。 */
    private double returnShaftBest = Double.MAX_VALUE;
    private int returnShaftStuck = 0;
    /**
     * ★2.6.89：走回竖井列的超时兜底（200 tick = 10 秒）。仍没走到就**放弃这一步、照旧恢复下挖** ——
     * 绝不把下挖卡死（与 2.3.50 删掉下挖限时同一个口径：宁可按现状继续，也不能卡着不动）。
     */
    private static final int RETURN_SHAFT_MAX_TICKS = 200;
    /**
     * ★2.3.128-C（用户 2026-09-30："我进入城市搜索完了吗就去下一座城市"）：
     * 本城是否**真的进过城**（把控制权交给「开箱测试」的城内会话）。没进过就不许走"出城"这条路。
     */
    private boolean cityEnteredThisCity = false;

    /**
     * ★2.3.100（用户 2026-09-30："为什么不给自动吃让位？……自动宝库的代码里是不是有将自动吃设置为最高级优先？"）
     * —— **是**，这里照抄自动宝库 {@code shouldYieldForEating}（AutoVaultRunner:5877）：
     * <pre>
     *   /** 仅进食让位（最高优先）：下挖/上挖阶段用它替代 shouldYieldMining，使杀戮光环不再阻塞挖掘。
     *       KillAura 不接管移动、仅攻击，故下挖优先于杀戮；进食仍最高优先让位。 *&#47;
     *   if (p != null &amp;&amp; SlotUtil.isEating(p)) return true;
     * </pre>
     * 调用点也照抄（{@code :1860} 上挖、{@code :1864} 下挖都是"进食就不进挖掘函数"）。
     *
     * <p>为什么要让位：进食要**占用主手**（持续 32 tick 的使用动作），我们若同时破块/换镐，会把
     * 使用动作打断 → 自动吃一直吃不上；现场（`latest.log` 08:43:17）正是"图腾被吃掉、生命只剩 2.0"
     * 那一刻还在闷头下挖。
     */
    private boolean yieldForEating() {
        ClientPlayerEntity p = mc.player;
        boolean eating = false;
        // 看门狗刚判定 AutoEat 卡死时，isUsingItem 往往还会残留若干 tick。
        // 抑制窗口内必须让挖掘继续，否则“关闭 AutoEat”后仍会永远给同一个残留动作让位。
        if (autoEatWatchdogCooldownTicks <= 0) {
            try {
                eating = p != null && fuyi.modid.supply.SlotUtil.isEating(p);
            } catch (Throwable ignore) {
                eating = false;
            }
        }
        if (eating) {
            if (!eatYieldLogged) {
                eatYieldLogged = true;
                System.out.println("[古城飞行] ★正在进食（自动吃最高优先）→ 本阶段暂停破块/换手，把手让给 AutoEat"
                    + "（照抄自动宝库 shouldYieldForEating）");
            }
            // ★2.6.260：这里只让出主手；杀戮光环统一由 syncCometModulesByAction()
            // 按“当前相位 + 是否进食”声明式同步，避免两套恢复标记互相覆盖。
        } else {
            eatYieldLogged = false;
        }
        return eating;
    }

    /** ★2.6.135：全空检查诊断的限流（同一处只打一次，每 100 tick 提醒一次）。 */
    private BlockPos skyCheckLastBlocker = null;
    private int skyCheckLogTicks = 0;

    /** ★2.6.135：竖井上升/悬停时补烟花的冷却（ms）—— 由 {@link #fireworkCooldownMs()} 按烟花时长推导。 */

    /**
     * ★2.6.135（用户 2026-10-24 原话："悬停在空中搜索路径过久时，会停放烟花导致滑落；
     * 计算评估飞行时长 3 的烟花对于这个模块的影响"）：**烟花飞行时长（1/2/3）**。
     *
     * <p>MC 的推进时长 ≈ 时长 × 20 tick（1 = 1 秒、3 = 3 秒）。这里按它推导补烟花节奏：
     * 冷却 = 时长 × 20 tick × 0.75（留 25% 余量），所以时长 3 时冷却约 900ms、时长 1 时约 300ms。
     * 由「开箱测试」的设置项写入（{@link #setFireworkFlightDuration}）。
     */
    private static int FIREWORK_FLIGHT_DURATION = 1;

    /** ★2.6.135：外部（开箱测试设置）写入烟花飞行时长（1..3）。 */
    public static void setFireworkFlightDuration(int d) {
        FIREWORK_FLIGHT_DURATION = Math.max(1, Math.min(3, d));
        // ★2.6.170：所有路径共享同一道全局下限；时长 1/2 至少 1500ms，时长 3 按时长推到 2250ms。
        FireworkUse.setMinLaunchIntervalMs(Math.max(1500L,
            (long) (FIREWORK_FLIGHT_DURATION * 20 * 50 * 0.75)));
    }

    /** ★2.6.135：按烟花时长算出的补发冷却（ms）。★2.6.153：下限收到老版本那样的 1200ms。 */
    private static long fireworkCooldownMs() {
        // ★2.6.153（用户 2026-10-25："飞出竖井的时候，你放烟花的速度过快，需要调整到以前那样的速度"）：
        //   原来 时长×20×50×0.75 = 750ms（时长 1），实测井里 100 拍烧 7 发 ≈1.4 发/秒，太密。
        //   老版本是 ~1200ms，这里取下限 1200（时长 3 时 2250 仍按它自己算）。
        return Math.max(2000L, (long) (FIREWORK_FLIGHT_DURATION * 20 * 50 * 0.75));   // ★2.6.157：再放慢到 2000ms 起
    }

    /**
     * ★2.6.131（用户 2026-10-24 原话："自动吃的优先级高于自动杀戮的优先级高于挖掘，
     * 我说了多少遍了？！为什么还是只顾挖掘不杀戮！被僵尸堵在井里一直被打爆图腾你给我物资吗？"）：
     * **挖掘还要让位给杀戮光环** —— 身边 {@value #KILL_YIELD_RADIUS} 格内有敌对生物时，本 tick 不挖
     * （释放破块/移动键，让 KillAura 放手打），打干净了自动接着挖。
     *
     * <p>优先级链：自动吃 &gt; 杀戮光环 &gt; 挖掘。进食仍由 {@link #yieldForEating()} 先判。
     */
    private static final double KILL_YIELD_RADIUS = 6.0;
    private boolean killYieldLogged = false;
    /** ★2.6.177：让位给杀戮光环已经连续多少拍（打不到就超时恢复挖掘，见 {@link #yieldForKillAura}）。 */
    private int killYieldStuckTicks = 0;
    /** ★2.6.177：超时后"忽略怪物、恢复挖掘"的截止 age（玩家 age）。 */
    private int killYieldIgnoreUntil = 0;
    /** ★2.6.177：让位最多持续多少拍（10 秒）——超过就认为这只怪打不到，恢复挖掘 10 秒。 */
    private static final int KILL_YIELD_MAX_TICKS = 200;
    /** ★2.6.177：进食期间"挡下杀戮光环开启"的日志只打一次。 */
    private boolean killAuraHoldBackLogged = false;
    private int eatingStuckTicks = 0;   // ★2.6.222：连续"在进食"的拍数（判卡死）

    private boolean yieldForKillAura(String where) {
        ClientPlayerEntity p = mc.player;
        if (p == null || mc.world == null) return false;
        // ★2.6.177（用户 2026-10-28："我说了多少次了把自动吃的优先级设置最高！为什么杀戮光环会和自动吃抢？！
        //   导致拿着食物打怪。"）：**进食最高优先 —— 正在吃/喝/用物品时绝不让位给杀戮光环**
        //   （让位等于停手，而杀戮光环会拿着手里的食物去攻击、还会把进食打断）。
        try {
            if (fuyi.modid.supply.SlotUtil.isEating(p)) {
                killYieldStuckTicks = 0;
                return false;
            }
        } catch (Throwable ignored) {
        }
        // ★2.6.177：刚超时"忽略"过的窗口内不再让位（见下面的 200 拍超时）
        if (p.age < killYieldIgnoreUntil) {
            return false;
        }
        // ★2.6.153（用户 2026-10-25："即使没有开启杀戮光环，周围有怪物你也会停住什么都不做"）：
        //   **只有杀戮光环真的开着才让位**。它没开时停下来的后果是：没人打怪 → 挖掘永远卡在那儿。
        Module ka = Modules.get().get(KillAura.class);
        if (ka == null || !ka.isActive()) {
            killYieldStuckTicks = 0;
            if (killYieldLogged) {
                killYieldLogged = false;
                System.out.println("[古城飞行] ★" + where + "：杀戮光环没开 → 不让位，继续破块");
            }
            return false;
        }
        boolean mob = false;
        try {
            for (net.minecraft.entity.Entity e : mc.world.getEntities()) {
                if (!(e instanceof net.minecraft.entity.mob.HostileEntity)) continue;
                if (e.isRemoved() || !e.isAlive()) continue;
                if (e.squaredDistanceTo(p) > KILL_YIELD_RADIUS * KILL_YIELD_RADIUS) continue;
                // ★2.6.177（用户 2026-10-28："玩家在竖井内，察觉到有怪物停住，那怪物又没法打到，
                //   然后就一直卡着"）：**隔着墙/看不见的怪不让位** —— 它们打不到你，你也打不到它，
                //   让位只会把整个流程停死。只有真能看见（能打）的怪才交给杀戮光环。
                if (!p.canSee(e)) continue;
                mob = true;
                break;
            }
        } catch (Throwable ignore) {
            mob = false;
        }
        if (mob) {
            releaseMoveKeys();
            // ★2.6.177：让位超时兜底 —— 连续 10 秒怪还没清掉，就当它打不到（卡在墙里/在射程外），
            //   恢复挖掘 10 秒，之后再看。否则竖井/走廊里一只够不到的怪就能把整局卡死。
            if (++killYieldStuckTicks > KILL_YIELD_MAX_TICKS) {
                killYieldStuckTicks = 0;
                killYieldIgnoreUntil = p.age + KILL_YIELD_MAX_TICKS;
                System.out.println("[古城飞行] ★" + where + "：让位给杀戮光环已 "
                    + (KILL_YIELD_MAX_TICKS / 20) + " 秒仍未清掉（怪可能卡在墙里/打不到）→ **恢复挖掘 "
                    + (KILL_YIELD_MAX_TICKS / 20) + " 秒**，之后再试");
                killYieldLogged = false;
                return false;
            }
            if (!killYieldLogged) {
                killYieldLogged = true;
                System.out.println("[古城飞行] ★" + where + "让位：身边 " + (int) KILL_YIELD_RADIUS
                    + " 格内有敌对生物 → 暂停破块交给杀戮光环（优先级：自动吃 > 杀戮 > 挖掘）");
            }
            return true;
        }
        killYieldStuckTicks = 0;
        if (killYieldLogged) {
            killYieldLogged = false;
            System.out.println("[古城飞行] ★" + where + "：身边敌对生物已清空 → 继续破块");
        }
        return false;
    }

    /**
     * ★2.3.7（照抄自动宝库 {@code doDigUp}）：人在密闭/地下 → 男中音按 {@code #surface}
     * （脚底向上第一个非空方块<b>之上那一格</b>）挖到地表；**绝不在未到地表时张鞘翅起飞**。
     */
    private void doDigUp() {
        ClientPlayerEntity p = mc.player;
        if (p == null || currentCity == null) { phase = Phase.SELECT; return; }
        // ★2.3.100：进食最高优先 —— 上挖同样让位（照抄自动宝库 :1860 `DIG_UP -> { if (!shouldYieldForEating(client)) doDigUp(client); }`）
        if (yieldForEating()) { releaseMoveKeys(); return; }
        int surfaceMin = surfaceYMinAround(p.getBlockX(), p.getBlockZ());
        // #surface 目标：脚底向上第一个**非流体**方块那一格（水体不算地表）。
        //   ★2.3.91・A（用户 2026-09-28："全部修改"）：**这里原来只判 `!isAir()` ⇒ 水算"地表"**。
        //   现场（用户拿来的 2.3.65 那局）：`上挖卡死 → 重发 #surface 目标` 共 354 次，其中
        //   `surfaceMin=62/63`（海平面）77 次，最长一段 17:58:12→17:59:14（62 秒）y 卡在 42~47；
        //   最后 `已上挖到地表（y=62.1，地表≈63）` = 人停在水面上。机制：目标落进水柱里，
        //   而男中音**没有"在水里向上"的走法**（MovementAscend 要 canWalkOn，水里恒 COST_INF）⇒ 目标不可达。
        //   现在：跳过水/熔岩，取上面第一个非流体格子（实心 = 挖它；空气 = 水面之上，靠"水里按跳上浮"到达）。
        BlockPos surfaceGoal = digUpGoal(p);
        // ★2.3.91・A：在水里时按住跳键浮上去（男中音在水柱里没有可站目标，只能靠浮力）。
        assistFloatInWater(p);
        // 出口：真露天（流体不算遮挡）+ 已到地表高度 → 转起飞（**只在这里**才允许张鞘翅）
        if (hasHeadroom(p) && p.getY() >= surfaceMin - 1.0) {
            BaritoneBridge.cancel(BaritoneBridge.getPrimary());
            releaseWaterJump();
            releaseBaritoneState();
            waitTicks = 0;
            resetPillarUpAll();               // ★② 刚到地表：新一轮起飞，连"已放弃垫高"一起复位
            if (p.isTouchingWater()) {
                System.out.println("[古城飞行] 已上挖到地表但**人在水里**（y=" + String.format("%.1f", p.getY())
                    + "，地表≈" + surfaceMin + "）→ 转起飞；水里那一段由「起飞」组件先浮出水面再张鞘翅");
            }
            phase = Phase.TAKEOFF;
            System.out.println("[古城飞行] 已上挖到地表（y=" + String.format("%.1f", p.getY())
                + "，地表≈" + surfaceMin + "）→ 准备起飞（先判线）");
            return;
        }
        Object b = BaritoneBridge.getPrimary();
        if (b == null) {
            hudError("未安装 Baritone，无法上挖到地表（不允许在地下张鞘翅）→ 停止");
            phase = Phase.DONE;
            return;
        }
        waitTicks++;
        // 卡死检测：已"正在寻路"却长时间无位移 → 取消重发（男中音假寻路的经典状态）
        boolean moving = digLastPos != null && p.getLerpedPos(1.0F).distanceTo(digLastPos) > 0.15;
        if (moving) digStuck = 0; else digStuck++;
        digLastPos = p.getLerpedPos(1.0F);
        boolean needReplan = waitTicks == 1 || (surfaceGoal != null && !BaritoneBridge.isPathing(b)) || digStuck > 20;
        if (needReplan) {
            if (digStuck > 20) {
                BaritoneBridge.cancel(b);
                digStuck = 0;
                System.out.println("[古城飞行] 上挖卡死 → 重发 #surface 目标 " + fmt(surfaceGoal)
                    + "（人现在 y=" + (int) p.getBlockY() + "） surfaceMin=" + surfaceMin + waterNote(p));
            }
            if (surfaceGoal != null) {
                BaritoneBridge.pathTo(b, surfaceGoal);
                if (waitTicks == 1) {
                    System.out.println("[古城飞行] 在密闭/地下 → 先让男中音上挖到地表（#surface 目标 " + fmt(surfaceGoal)
                        + "），**到地表前绝不张鞘翅**");
                }
            }
        } else if (surfaceGoal == null && p.isTouchingWater()) {
            // ★2.3.91・A：头顶到世界顶都没有非流体方块 = 已经在开阔水面/水里 → 只需要浮上去。
            if (waitTicks % 40 == 0) {
                System.out.println("[古城飞行] 上挖：头顶到世界顶没有非流体方块（在开阔水里）→ 只按跳跃键上浮，"
                    + "等脚底 y >= 地表-1（y=" + String.format("%.1f", p.getY()) + "，地表≈" + surfaceMin + "）");
            }
        }
        // ★2.3.49：这里原有 `if (waitTicks > DIG_TIMEOUT * 8) { … error("向上挖掘超时仍未能到达地表，已停止…") }`
        //   （6 分钟硬超时）—— 已按用户"去掉"整段删除。DIG_UP 现在只由两件事结束：
        //   ① 真到地表（上面的出口 → TAKEOFF）；② 没装男中音（上面的 error）。
        //   无位移时仍按 digStuck>20 每秒取消重发目标（那行日志就是判活依据），但**不再自动停止**。
    }

    // ================= ★2.3.91・A：水判据（用户 2026-09-28："全部修改"） =================
    /**
     * ★2.3.91・A：上挖目标 = 脚底向上**第一个非流体**格子。
     *
     * <p>返回 null = 头顶到世界顶没有非流体方块（开阔水面/露天）。
     * 与旧写法的区别：旧写法第一个 `!isAir()` 就返回（水算非空气）⇒ 目标落进水柱里；
     * 现在跳过水/熔岩 —— 实心方块 = 挖它；空气（水面之上那格）= 靠"水里按跳上浮"到达。
     */
    /**
     * ★2.6.52：人已经站上竖井列、但偏在列边沿时，**把这最后 ≤0.5 格挪到列正中**。
     *
     * <p>为什么需要（用户 2026-10-13 原话 + 2.6.51 实跑 17:27:57–17:28:00 / 17:30:08 铁证）：
     * 男中音的目标是<b>一整格</b>，人一进那一格它就认为到了、照旧罢手；而下挖与顺井起飞都要求
     * 偏心 ≤0.2 格（人宽 0.6、井宽 1 格，偏 0.5 就有三分之一脚掌悬在井外，挖下去卡边沿）。
     * 差的就是这 0.27 格 —— 原来"回 ②"只是把同一个目标再发一次，等于没人管。
     *
     * <p>做法：面朝列心转身 + 按前进键（一次按键同时修正两个轴，不依赖视角基准），走正就松手。
     * 用的就是本模块已有的移动键写法（{@code releaseMoveKeys} / 水中上浮那条），不新造寻路手法。
     *
     * <p>★2.6.52 <b>只用在入城下挖那一处</b>。出城顺井起飞<b>不用</b>（用户 2026-10-13："竖井是不行"）——
     * 2.6.51 局 17:30:08–17:30:13 的逐帧显示：那段人根本还没进 {@code doExitDig}，是**出城飞行段最后
     * 5 秒自己在原地打转**（反复 起飞 → 直落 → 落在井外那格的方块上 → 再起飞，x/z 一格没动：
     * {@code @(-512799.24,-43.00,-137256.00) LAND footBlock=裂纹深板岩砖}）—— 偏出列 0.26 格，
     * 身体骑在井沿上，脚下是井外那一格的顶面，所以掉不进井。卡点在**飞行段的最后下降**，不在起飞前。
     */
    private void stepTowardColumnCenter(ClientPlayerEntity p, int colX, int colZ) {
        if (mc.options == null || mc.options.forwardKey == null) return;
        double dx = (colX + 0.5) - p.getX();
        double dz = (colZ + 0.5) - p.getZ();
        if (Math.abs(dx) < 1.0E-4 && Math.abs(dz) < 1.0E-4) {
            mc.options.forwardKey.setPressed(false);
            return;
        }
        p.setYaw((float) Math.toDegrees(Math.atan2(-dx, dz)));
        mc.options.forwardKey.setPressed(true);
    }

    /** ★2.6.52：走正 / 离开列正微调时松手（幂等，幂等键位不按"只在取消时清"那套）。 */
    private void releaseCenterStep() {
        if (mc.options != null && mc.options.forwardKey != null) {
            mc.options.forwardKey.setPressed(false);
        }
    }

    /** ★2.6.107：门户列表的一行文本（日志用）。 */
    private static String portalListText(java.util.List<BlockPos> portals) {
        StringBuilder sb = new StringBuilder();
        for (BlockPos c : portals) {
            if (sb.length() > 0) sb.append(' ');
            sb.append(c.toShortString());
        }
        return sb.toString();
    }

    /**
     * ★2.6.121（用户 2026-10-23 原话）：把「玩家 → 竖井」这条线段**平均分成三段**，每段的端点取
     * **最近的箱子**当目标（导航到那个箱子的开箱位置）；到了再规划下一个三分之一点最近的箱子；
     * 最后从最后一个箱子直接规划到竖井。
     *
     * <p>返回按顺序要飞的箱子列表（0~2 个）；null/空 = 本城没有可用箱子，直接飞竖井。
     */
    private java.util.List<BlockPos> buildExitChain(ClientPlayerEntity p, BlockPos shaftGoal) {
        if (p == null || shaftGoal == null || chestQueue == null || chestQueue.isEmpty()) return null;
        double dx = shaftGoal.getX() - p.getX();
        double dy = shaftGoal.getY() - p.getY();
        double dz = shaftGoal.getZ() - p.getZ();
        // ★2.6.149：够近就先试直连；★2.6.155（20:34:27 实跑：33 格直连规划烧了 45 万格/20 秒）：
        //   **接力链照算不丢**，只是"先试直连"，直连超过 4 秒由执行器自动换接力（见 ChestTest 的 4 秒闸门）。
        double distToShaft = Math.sqrt(dx * dx + dy * dy + dz * dz);
        boolean directFirst = distToShaft <= EXIT_DIRECT_RELAY_MAX;
        if (directFirst) {
            System.out.println(String.format(
                "[古城飞行] 出城：人离竖井 %.1f 格（≤ %.0f）→ **先试直连规划**（接力链照算，超 4 秒就换它）",
                distToShaft, EXIT_DIRECT_RELAY_MAX));
        }
        BlockPos p1 = new BlockPos((int) Math.round(p.getX() + dx / 3.0),
            (int) Math.round(p.getY() + dy / 3.0), (int) Math.round(p.getZ() + dz / 3.0));
        BlockPos p2 = new BlockPos((int) Math.round(p.getX() + dx * 2.0 / 3.0),
            (int) Math.round(p.getY() + dy * 2.0 / 3.0), (int) Math.round(p.getZ() + dz * 2.0 / 3.0));
        // ★2.6.127（用户 2026-10-23 实跑 19:57:38 铁证）：**开箱阶段已判死/不可达的箱子不许当接力点。**
        //   那一局 2/3 点最近的箱子 -391229,-49,-131679 在开箱时已经"预算用尽 → 不可达"，
        //   出城却拿它当路标 → 目标格进不去 → 50 万节点白烧。现在只从"没失败过"的箱子里挑。
        // ★2.6.129（用户 2026-10-23 追加铁证）：2.6.127 只排了 FAILED，漏了 UNREACHABLE。
        //   本城 -403501,-44,-159265 明明已在开箱阶段判"正上方 y+2 处深板岩瓦 → 不可达"，
        //   出城分三段仍把它选成 1/3 点最近箱子；现在 FAILED + UNREACHABLE 一起排除，
        //   并在 nearestChestTo 里再用 hoverCell() 同一套"上方通道"规则复核。
        java.util.Set<BlockPos> bad = chestsWithFailedOutcome();
        ChestTest ex = executor();
        if (ex != null) ex.setExitDirectPreferred(directFirst);   // ★2.6.155：先试直连，接力链照算别丢
        java.util.List<BlockPos> candidates = new java.util.ArrayList<>();
        int blocked = 0;
        for (BlockPos c : chestQueue) {
            if (bad.contains(c)) continue;
            if (ex != null && !ex.isChestUsableForExitRelay(c)) {
                blocked++;
                System.out.println("[古城飞行] 出城接力候选箱 " + fmt(c)
                    + " 上方通道/入边格不合格 → 排除（不把上方有遮挡的箱子当路标）");
                continue;
            }
            candidates.add(c);
        }
        BlockPos c1 = nearestChestTo(p1, candidates);
        BlockPos c2 = nearestChestTo(p2, candidates);
        java.util.List<BlockPos> chain = new java.util.ArrayList<>();
        if (c1 != null) chain.add(c1);
        if (c2 != null && (c1 == null || !c2.equals(c1))) chain.add(c2);
        System.out.println("[古城飞行] 出城分三段：玩家→竖井 "
            + String.format("%.1f", Math.sqrt(dx * dx + dy * dy + dz * dz)) + " 格；1/3 点 " + fmt(p1)
            + " → 最近箱子 " + (c1 == null ? "-" : fmt(c1))
            + "；2/3 点 " + fmt(p2) + " → 最近箱子 " + (c2 == null ? "-" : fmt(c2))
            + (bad.isEmpty() && blocked == 0 ? ""
                : "（已排除 " + bad.size() + " 个开箱失败/不可达 + " + blocked + " 个上方通道不合格的箱子）")
            + (chain.isEmpty() ? "（本城没有可用箱子接力 → 直接飞竖井）" : ""));
        return chain.isEmpty() ? null : chain;
    }

    /** ★2.6.127/2.6.129：本次会话里开箱阶段 FAILED 或 UNREACHABLE 的箱子（出城接力选点排除）。 */
    private java.util.Set<BlockPos> chestsWithFailedOutcome() {
        java.util.Set<BlockPos> out = new java.util.HashSet<>();
        ChestTest ex = executor();
        if (ex == null) return out;
        try {
            out.addAll(ex.externalUnusableTargets());
        } catch (Throwable ignored) {
            // 没有会话/台账未建立：当作"没有失败记录"
        }
        return out;
    }

    /**
     * ★2.6.121/2.6.127/2.6.129：在**已经过滤过的候选箱**里找离 q 最近的一个（三维距离）。
     *
     * <p>过滤在 {@link #buildExitChain} 里一次完成：台账 FAILED/UNREACHABLE 的箱子、
     * 以及现场复核 {@code hoverCell()} 通不过的箱子（上方 y+1..y+3 被方块/流体占住、
     * 或悬停格/入边格不可用）都不进入这里。**上方有遮挡的箱子直接放弃，不再当出城路标。**
     */
    private BlockPos nearestChestTo(BlockPos q, java.util.List<BlockPos> candidates) {
        if (candidates == null || candidates.isEmpty()) return null;
        BlockPos best = null;
        double bestD = Double.MAX_VALUE;
        for (BlockPos c : candidates) {
            double d = Math.sqrt(Math.pow(c.getX() + 0.5 - q.getX(), 2)
                + Math.pow(c.getY() + 1.0 - q.getY(), 2)
                + Math.pow(c.getZ() + 0.5 - q.getZ(), 2));
            if (d < bestD) { bestD = d; best = c; }
        }
        return best;
    }

    /**
     * ★2.6.51（用户裁定"出城问题B"）：**出城终点 = 竖井列里实际通着的那一格**。
     *
     * <p>为什么不能直接用记账的锁定层（2.6.50 实跑 16:55:41–43 铁证）：{@code enterShaftColumn}
     * 记的是<b>入城下挖的锁定层</b>（＝入口箱顶上一格），而下挖常常在够到锁定层之前就提前收工
     * （那局就是"脚下是流体、深板岩砖台阶 → 不判死，交给开箱测试"，停在 y=-46，锁定层却是 -48）。
     * 于是出城终点指向 (-513755,-48,-137359) 那一格 —— **实心幽匿块**。规划器判定终点不可达，
     * 两轮各烧 40000 节点也没路，飞行段只能收飞；接着我 2.6.44 那道硬门生效 → 改走回井口 109 格。
     *
     * <p>口径B：出城不需要"从正上方竖直插进去"那种悬停到位，只要人<b>进到竖井里</b>就能往上飞。
     * 所以从记账那一格往上找第一格"本格与上一格都是空气"的竖井格当终点（两格空气 = 人站得下）。
     */
    private BlockPos shaftExitGoal(BlockPos recorded) {
        if (mc.world == null) return recorded;
        int top = mc.world.getBottomY() + mc.world.getHeight();
        for (int y = recorded.getY(); y < top; y++) {
            BlockPos at = new BlockPos(recorded.getX(), y, recorded.getZ());
            if (mc.world.getBlockState(at).isAir() && mc.world.getBlockState(at.up()).isAir()) {
                return at;
            }
        }
        return recorded;   // 这一列一路到天顶都不通 → 照旧用记账那一格，让后面走回井口/失败兜底接手
    }

    /**
     * ★2.6.173（用户 2026-10-27 原话："古城飞行出竖井的时候，只有进竖井的那一格才从趴着（平飞姿态）
     * 转换到竖直状态，这导致了出城必掉一大管血，将转换的时机定为进入井壁段的竖直下方两格"）：
     * **空中交接点（趴着 → 竖直）下移到井壁段入口竖直下方 {@value #EXIT_VERTICAL_HANDOVER_DROP} 格。**
     *
     * <p>病根：飞行段终点原来就是井壁段入口那一格 —— 人到点时还保持平飞（趴着）姿态，一进 1×1
     * 井壁段就是"横着撞进去"：服务端按动能/贴墙结算 → 出城必掉一大管血，而且横着的身体在 1 格宽
     * 的井里会蹭井壁、速度被吃掉。现在终点下移两格：人在这两格里先完成「抬头 -90° + 张鞘翅」的
     * 姿态转换，**到井壁段入口时已经是竖直状态**再穿进去。
     *
     * <p>落点校验：只认空气格；下移后不是空气就逐格往上退，最差退回入口本身（绝不把终点指进方块）。
     */
    private BlockPos verticalHandoverPoint(BlockPos walledEntry) {
        if (walledEntry == null) return null;
        if (mc.world == null) return walledEntry;
        for (int drop = EXIT_VERTICAL_HANDOVER_DROP; drop >= 1; drop--) {
            BlockPos cand = walledEntry.down(drop);
            if (cand.getY() <= mc.world.getBottomY()) break;
            if (mc.world.getBlockState(cand).isAir()) return cand;
        }
        return walledEntry;
    }

    /**
     * ★2.6.194（用户 2026-10-29 原话：“将拐进竖井的高度再往下降三格，正好，也就是你手动加一个步骤”）：
     * 空中交接（趴着 → 竖直）相对井壁段入口的提前量。2.6.173 是 2 格，现在再降 3 格 = 5 格。
     * 也就是说最后一段规划会先飞到入口竖直下方 5 格的空中交接点，在那里完成抬头/张鞘翅，
     * 再沿同一列穿进井壁段；多出的 3 格专门给姿态转换和残余速度，避免头/翅膀先蹭到井沿。
     */
    private static final int EXIT_VERTICAL_HANDOVER_DROP = 5;

    /**
     * ★2.6.130：**井壁段入口** —— 从 {@code from} 往上找第一段连续两格“空中 + 四壁实心”的竖井格。
     *
     * <p>为什么要它（用户 2026-10-24 原话："最后一段飞行也列入规划，平飞向上飞进有井壁的段然后
     * 无缝转交上升"）：井底那一段常常是古城的大空腔，真正的 1×1 井壁从上方某一层才开始。
     * 原来飞行段只规划到空腔里的门户，然后竖直下降到井底、落地、再原地起飞 —— 起跳时残余水平速度
     * 会把身体带偏，撞在井壁入口上（2.6.129 实跑：偏 0.16 → 0.40，卡在 y≈-32.6 反复掉）。
     * 现在把终点直接规划到井壁段入口；飞行段从空腔里平飞/爬升进入井壁，到点保持滑翔交给上升段，
     * 不再落地重新起飞。
     *
     * <p>判据只认“**头格与身下那格都是空气** + 四个水平邻格在这两层都有碰撞体积”。找不到连续两格就
     * 返回 {@code null}，调用方退回原来的门户/井底终点，不改变老路。
     *
     * <p>注意线格语义：{@code GridPathPlanner.Cell}/{@code exitPoint} 是**头所在方块**（见
     * {@code ChestTest.headY()}），所以身体在 {@code y-1}，不是 {@code y+1}。这里必须按头/身两层查墙。
     */
    private BlockPos walledShaftEntry(BlockPos from) {
        if (from == null || mc.world == null) return null;
        int x = from.getX();
        int z = from.getZ();
        if (!mc.world.isChunkLoaded(x >> 4, z >> 4)) return null;
        int top = mc.world.getTopYInclusive();
        int startY = Math.max(from.getY(), mc.world.getBottomY() + 1);
        int run = 0;
        for (int y = startY; y <= top; y++) {
            if (isWalledShaftCell(x, y, z)) {
                run++;
                if (run >= 2) return new BlockPos(x, y - 1, z);
            } else {
                run = 0;
            }
        }
        return null;
    }

    /** ★2.6.130：头格 y 与身下 y-1 都空气，四个水平邻格在这两层都有碰撞体积。 */
    private boolean isWalledShaftCell(int x, int y, int z) {
        if (mc.world == null || y <= mc.world.getBottomY()) return false;
        BlockPos at = new BlockPos(x, y, z);
        BlockPos body = at.down();
        if (!mc.world.getBlockState(at).isAir()) return false;
        if (!mc.world.getBlockState(body).isAir()) return false;
        Direction[] walls = {Direction.NORTH, Direction.SOUTH, Direction.EAST, Direction.WEST};
        for (Direction d : walls) {
            BlockPos n = at.offset(d);
            BlockPos nBody = n.down();
            if (mc.world.getBlockState(n).getCollisionShape(mc.world, n).isEmpty()) return false;
            if (mc.world.getBlockState(nBody).getCollisionShape(mc.world, nBody).isEmpty()) return false;
        }
        return true;
    }

    private BlockPos digUpGoal(ClientPlayerEntity p) {
        if (mc.world == null) return null;
        int worldTop = mc.world.getBottomY() + mc.world.getHeight();
        BlockPos feet = p.getBlockPos();
        for (int y = feet.getY() + 1; y < worldTop; y++) {
            BlockPos at = new BlockPos(feet.getX(), y, feet.getZ());
            BlockState st = mc.world.getBlockState(at);
            if (!st.getFluidState().isEmpty()) continue;   // ★ 水/熔岩不是地表，跳过去
            if (st.isAir()) return at;                     // ★ 水柱之上的第一格空气 = 水面目标
            return at;                                     // ★ 第一个非流体实心方块 = 挖它
        }
        return null;
    }

    /** ★2.3.91・A：在水里时按住跳键上浮（只按我们自己这一份，出水面/离开该相位时松开）。 */
    private void assistFloatInWater(ClientPlayerEntity p) {
        if (mc.options == null || mc.options.jumpKey == null) return;
        if (p.isTouchingWater()) {
            if (!waterJumpPressed) {
                waterJumpPressed = true;
                System.out.println("[古城飞行] 上挖：人在水里（y=" + String.format("%.1f", p.getY())
                    + "）→ 按住跳跃键上浮到水面（水里没有可站目标，男中音给不出路）");
            }
            mc.options.jumpKey.setPressed(true);
        } else {
            releaseWaterJump();
        }
    }

    /** ★2.3.91・A：松开我们自己为"水里上浮"按下的跳键。 */
    private void releaseWaterJump() {
        if (!waterJumpPressed) return;
        waterJumpPressed = false;
        if (mc.options != null && mc.options.jumpKey != null) mc.options.jumpKey.setPressed(false);
    }

    /** ★2.3.91・A：日志尾巴 —— 把"人在水里 / 脚下方块是流体"这类事实写进上挖日志。 */
    private String waterNote(ClientPlayerEntity p) {
        if (p.isTouchingWater()) return "（★人在水里：水里没有可站目标，男中音给不出路 → 改按跳上浮）";
        return "";
    }

    // ================= ★2.3.7 地表起飞（照抄自动宝库 doTakeoff + stepTakeoffRunway） =================

    /**
     * ★2.3.7（照抄自动宝库 {@code doTakeoff}/{@code stepTakeoffRunway}）：
     * ① 人还在地表以下（{@code y < 地表-2}）且没滑翔 → 直接踢回 {@link Phase#DIG_UP}，**绝不在下面起飞**；
     * ② 起飞判线：从眼睛沿 {@code TAKEOFF_PITCH(-45°)} 朝目标城射 {@code TAKEOFF_RAY_LEN} 格，
     *    被挡 → 先在附近找空旷起飞点走过去 → 走不到就就地破阻挡（≤4 格）→ 实在无解才原地起飞兜底；
     * ③ 才把控制权交给 {@code ElytraFlight.tick()}（它的入口-I 会张鞘翅起飞）。
     */
    private void doTakeoff() {
        ClientPlayerEntity p = mc.player;
        if (p == null || currentCity == null) { phase = Phase.SELECT; return; }
        int surfaceMin = surfaceYMinAround(p.getBlockX(), p.getBlockZ());
        if (!p.isGliding() && p.getY() < surfaceMin - 2.0) {
            System.out.println("[古城飞行] 尚未具备起飞条件（y=" + (int) p.getY() + "，地表≈" + surfaceMin
                + "，仍在地表以下）→ 回去继续上挖，不在密闭空间里起飞");
            BaritoneBridge.cancel(BaritoneBridge.getPrimary());
            flight.releaseKeys(mc);
            waitTicks = 0;
            phase = Phase.DIG_UP;
            return;
        }
        if (!hasElytra()) {
            hudError("身上/背包没有鞘翅，无法飞行，停止");
            phase = Phase.DONE;
            return;
        }
        if (!flight.hasFireworks(mc)) {
            hudError("没有烟花火箭，无法起飞，停止");
            phase = Phase.DONE;
            return;
        }
        // ★2.3.15（用户："卡顿及其强烈，而且全部失败"）：这里**只能松移动键**。
        //   2.3.7 我抄自动宝库的 DIG_UP/TAKEOFF 时把这一句抄成了 flight.releaseKeys(mc) —— 而
        //   ElytraFlight.releaseKeys() 的末尾是 `tookOff = false`，等于**每 tick 把"已经发过 START"的闸门复位**：
        //   自动宝库那只于是每 tick 重发一次 START + 补一枚初始烟花（日志实证 `发 START#1 age=22` → `发 START#2 age=23`，
        //   `距上次START=1 tick`）→ 火箭/包刷屏 → **强卡顿**，而且服务端始终不接受（`滑翔=false`）→ 200 tick 后报错。
        //   自动宝库原文用的是它自己的 releaseMoveKeys（只动 5 个移动键），不是 releaseKeys。
        if (takeoffSpot == null) releaseMoveKeys();
        waitTicks++;
        // ★2.3.14 起飞探针（用户："增加日志"）：起飞阶段每 20 tick 打一行状态，用来分辨"在跳但张不开"、
        //   "根本没离地"、"胸槽不是鞘翅"这几种情况（只读，不改任何行为）。
        if (waitTicks % 20 == 0) {
            System.out.println(String.format(
                "[古城飞行][起飞探针] t=%d 客户端：滑翔=%b onGround=%b vy=%.3f 胸槽=%s 主手=%s | 判线点=%s",
                waitTicks, p.isGliding(), p.isOnGround(), p.getVelocity().y,
                p.getEquippedStack(net.minecraft.entity.EquipmentSlot.CHEST).getItem(),
                p.getMainHandStack().getItem(), takeoffSpot == null ? "-" : fmt(takeoffSpot)));
        }
        if (stepTakeoffRunway(p)) return;      // 判线/改道接管：本 tick 不起飞
        // ★2.3.17：张鞘翅这一下走 ElytraTakeoff（SFH pre/post PlayerInput + 10 tick 重试冷却、
        //   不本地 startGliding）——理由见字段注释里的 2.3.14 探针实测（服务器上只有这条张得开）。
        //   ★这一段**不再**调 flight.tick()：自动宝库那只的入口-I 只在"已经滑翔"之后才接手，
        //   免得失败时每 tick 刷 3 行聊天 + 每 tick 试一次 START（那就是卡顿的来源）。
        if (!p.isGliding()) {
            if (!takeoff.isArmed()) armTakeoff();
            takeoffTryTicks++;                 // ★2.3.91・D：**只数真正在尝试起飞的 tick**（见下）
            ElytraTakeoff.State st = takeoff.tick(p);
            if (st == ElytraTakeoff.State.NO_ELYTRA) {
                abortAirborne("身上/背包没有鞘翅，无法起飞，停止");
                return;
            }
            // ★2.3.91・D（用户 2026-09-28："全部修改"）：看门狗原来用 `waitTicks` —— 而
            //   `waitTicks++` 每 tick 都涨（含 stepTakeoffRunway 接管的改道/破块/垫高 tick），
            //   所以"判线刚通、START 刚发"就会被 200 tick 判死（现场日志里 `判线已畅通` 之后
            //   紧跟着 `起飞失败（200 tick 未张开鞘翅）`）。现在只数真正尝试起飞的 tick。
            //   ★200 这个数沿用原值，不是我新定的。
            if (takeoffTryTicks > 200) {
                abortAirborne("起飞失败（尝试 200 tick 未张开鞘翅"
                    + (takeoff.failReason().isEmpty() ? "" : "；" + takeoff.failReason()) + "）"
                    + "｜诊断：ElytraTakeoff 的每个分支都会打日志（水/胸槽/未上膛/网络），"
                    + "请按最后那几行定位是卡在哪一条");
            }
            return;
        }
        takeoff.disarm(mc.player);
        takeoffTryTicks = 0;
        // ★2.3.18：**已经滑翔 = 起飞成功** → 立刻把控制交给巡航段（ENTER_FLY）。
        //   2.3.17 这里还等着"爬到 y=490 才转"，而末尾那道 `waitTicks > 200` 会在这之前就报
        //   `起飞失败（无法张开鞘翅）；请确认鞘翅在身上、背包里有烟花` 并把相位打成 DONE ——
        //   于是人**已经在天上滑翔着**、模块却停了、按下的前进/跳键还留着 = 用户说的
        //   "在空中丢失了控制 + 打印背包无鞘翅"（实测日志 19:10:06~19:10:15：滑翔=true 一直成立，
        //   到 t=200 却报"无法张开鞘翅"）。巡航/爬升本来就由 `flight.tick()` 在 ENTER_FLY 里做，
        //   所以这里直接转段，不再自设 200 tick 上限。
        releaseBaritoneState();
        waitTicks = 0;
        phase = Phase.ENTER_FLY;
        System.out.println("[古城飞行] 已滑翔（胸槽="
            + p.getEquippedStack(net.minecraft.entity.EquipmentSlot.CHEST).getItem()
            + "，y=" + String.format("%.1f", p.getY()) + "）→ 交给巡航段（爬升到高度带 / 飞往古城）");
    }

    /**
     * ★2.3.18：起飞/飞行途中放弃时**必须先松掉本模块按下的键**再停 ——
     * 否则人还带着"前进/跳"在天上滑翔，模块却不再 tick 它 = 用户说的"在空中丢失了控制"。
     * 松键之后玩家立刻能自己用 WASD/空格接管（滑翔标志也留着，能自己找地方落）。
     */
    /**
     * ★2.6.190（用户 2026-10-29："加入重新张鞘翅 / 重新接管起飞"）：
     * 滑翔中断后的<b>自动恢复入口</b> —— 取代原来"等 200 tick 直接 {@code phase=DONE} 死锁"。
     *
     * <p>进入 {@link Phase#RECOVER} 相位后由 {@link #doRecover()} 每 tick 尝试恢复：
     * <ul>
     *   <li>已重新滑翔 → 回 {@code ENTER_FLY} 继续飞往古城；</li>
     *   <li>已落地且在目标列附近 → 直接进下挖（落地即交接）；</li>
     *   <li>已落地但不在目标列 → 从地面重新起飞飞往古城；</li>
     *   <li>仍在半空 → 继续用 {@code ElytraTakeoff} 重张（空中兜底发 START，落地后地面强制 START 兜底）；</li>
     * </ul>
     * 累计重试超过 {@link #RECOVER_MAX_TICKS} 仍失败才调 {@link #abortAirborne} 真 DONE（交还手动控制）。
     */
    private int recoverTicks = 0;
    /** RECOVER 相位最大重试时长（tick）。半空下落落地一般几秒，30 秒兜底足够多次尝试。 */
    private static final int RECOVER_MAX_TICKS = 600;

    private void enterRecover(String reason) {
        takeoff.disarm(mc.player);
        flight.releaseKeys(mc);
        hudError(reason);
        entryLandingHandedOff = false;   // ★2.6.190：复位入城落地段接管标志，恢复回 ENTER_FLY 不再误重入
        recoverTicks = 0;
        phase = Phase.RECOVER;
        System.out.println("[古城飞行] 滑翔中断 → 进入恢复相位，尝试重新张鞘翅 / 重新接管起飞（" + reason + "）");
    }

    /**
     * ★2.6.190：RECOVER 相位每 tick 驱动。逻辑比 {@code doEnterFly} 的 {@code !isGliding()} 分支更完整：
     * 落地后先判定是"就近下挖"还是"重新起飞"，避免被起飞组件的按跳键反复弹离地面而永远抓不到落地 tick。
     */
    private void doRecover() {
        ClientPlayerEntity p = mc.player;
        if (p == null) { abortAirborne("恢复：玩家为空 → 停止"); return; }
        // ① 已重新滑翔 → 回入城飞行继续前往古城
        if (p.isGliding()) {
            takeoff.disarm(p);
            waitTicks = 0;
            phase = Phase.ENTER_FLY;
            System.out.println("[古城飞行] 恢复成功：已重新张鞘翅 → 回到入城飞行（继续飞往古城）");
            return;
        }
        // ② 已落地：就近进下挖，或重新起飞飞往目标列
        if (p.isOnGround()) {
            double hz = Math.hypot(p.getX() - (currentCity.getX() + 0.5), p.getZ() - (currentCity.getZ() + 0.5));
            if (hz <= AT_TARGET_ON_GROUND_RADIUS) {
                flight.releaseKeys(mc);
                enterDigChestDone = false;
                enterDigChestTries = 0;
                waitTicks = 0;
                phase = Phase.ENTER_DIG;
                System.out.println("[古城飞行] 恢复：人已落在目标上（距目标列 "
                    + String.format("%.1f", hz) + " 格 ≤ " + (int) AT_TARGET_ON_GROUND_RADIUS
                    + "）→ 直接进入下挖（落地即交接）");
                return;
            }
            // 落地但不在目标列：从地面重新起飞飞往古城（reset 后交给 doEnterFly 重新走 ElytraFlight 主流程）
            takeoff.disarm(p);
            waitTicks = 0;
            phase = Phase.ENTER_FLY;
            System.out.println("[古城飞行] 恢复：人已落地但不在目标列（hz=" + String.format("%.1f", hz)
                + "）→ 从地面重新起飞飞往古城");
            return;
        }
        // ③ 仍在半空：继续用 ElytraTakeoff 重张（空中兜底发 START；落地后地面强制 START 兜底）
        if (!takeoff.isArmed()) armTakeoff();
        ElytraTakeoff.State st = takeoff.tick(p);
        if (st == ElytraTakeoff.State.NO_ELYTRA) {
            // 真没鞘翅 → 放弃
            takeoff.disarm(p);
            flight.releaseKeys(mc);
            phase = Phase.DONE;
            System.out.println("[古城飞行] 恢复失败：身上/背包/副手都没有鞘翅 → 停止，交还手动控制");
            return;
        }
        recoverTicks++;
        if (recoverTicks > RECOVER_MAX_TICKS) {
            // 彻底失败，交还玩家手动接管
            abortAirborne("恢复超时（" + RECOVER_MAX_TICKS + " tick）仍无法重新张鞘翅 → 停止");
        }
    }

    private void abortAirborne(String reason) {
        takeoff.disarm(mc.player);
        flight.releaseKeys(mc);
        hudError(reason);
        phase = Phase.DONE;
    }

    /** 上膛一次竖直起飞（配置与「鞘翅控制」「开箱测试」完全一致）。 */
    private void armTakeoff() {
        takeoff.enabled = true;
        takeoff.pitch = fuyi.modid.ElytraFlight.TAKEOFF_PITCH;
        takeoff.maxTicks = 0;          // 超时由本模块自己的相位守卫管
        takeoff.arm();
    }

    /**
     * ★2.3.17：**只松移动键** —— 与自动宝库 {@code AutoVaultRunner.releaseMoveKeys()} 逐字一致
     * （前/后/左/右/跳，5 个键；它们的压键由 {@code flight.tick()} 自己按需重新按下）。
     *
     * <p>为什么不能用 {@code flight.releaseKeys(mc)}：那个方法的末尾是 {@code tookOff = false}，
     * 每 tick 调用就等于把自动宝库起飞里的"已发过 START"闸门复位 → 每 tick 重发 START + 初始烟花
     * → 卡顿 + 永远起飞不了（见 {@link #doTakeoff()} 里的说明与 2.3.14 探针日志）。
     */
    private void releaseMoveKeys() {
        if (mc.options.forwardKey != null) mc.options.forwardKey.setPressed(false);
        if (mc.options.backKey != null) mc.options.backKey.setPressed(false);
        if (mc.options.leftKey != null) mc.options.leftKey.setPressed(false);
        if (mc.options.rightKey != null) mc.options.rightKey.setPressed(false);
        if (mc.options.jumpKey != null) mc.options.jumpKey.setPressed(false);
    }

    /**
     * 起飞判线（照抄自动宝库 {@code stepTakeoffRunway}）。
     * @return true = 本 tick 由判线/改道/破块接管，调用方必须直接返回（不要起飞）
     */
    private boolean stepTakeoffRunway(ClientPlayerEntity p) {
        if (mc.world == null) return false;
        if (p.isGliding()) return false;                  // 已滑翔：判线只在"起飞那一刻"决定
        if (!p.isOnGround() && takeoffSpot != null) resetTakeoffRunwayState();
        // ★2.3.91・B：离地宽限 —— 见字段注释。三条补救路（垫高/改道/破块）原来都硬要求
        //   `p.isOnGround()`，而起飞组件一直在按跳键 ⇒ 人几乎总在空中 ⇒ 三条路全进不去。
        if (p.isOnGround()) onGroundGraceTicks = 0; else onGroundGraceTicks++;
        takeoffGroundOk = p.isOnGround() || onGroundGraceTicks <= TAKEOFF_GROUND_GRACE;
        // ★2.3.91・D：人在水里时这里整段跳过（判线/垫高/改道/破块都不做）—— 旧代码是**静默** return，
        //   现场表现为"起飞射线受阻也不垫高、一行日志都没有"（2.3.65 那局 17:59/18:00/18:02/18:05/18:14）。
        //   现在照旧跳过（交给起飞组件先出水），但要说话。
        if (p.isTouchingWater()) {
            if (takeoffWaterLogCd <= 0) {
                takeoffWaterLogCd = 40;
                System.out.println("[古城飞行] 起飞：★人在水里（y=" + String.format("%.1f", p.getY())
                    + "）→ 判线/垫高/改道/破块整段跳过（旧代码在这里静默 return），"
                    + "交给「起飞」组件先浮出水面再张鞘翅（水面起飞分支）");
            } else {
                takeoffWaterLogCd--;
            }
            return false;
        }
        takeoffWaterLogCd = 0;
        float yaw = takeoffHeading(p, currentCity);
        BlockPos hit = firstBlockingOnLine(p.getEyePos(), takeoffLook(yaw, fuyi.modid.ElytraFlight.TAKEOFF_PITCH),
            TAKEOFF_RAY_LEN);
        // ① 判线畅通 → 放行起飞（先把 yaw 摆到判线上：起飞仰角只设 pitch，初始烟花推力用的是 yaw）
        if (hit == null) {
            if (takeoffSpot != null) System.out.println("[古城飞行] 改道途中起飞判线已畅通 → 就地起飞");
            // ★② 垫高之后判线终于通了：把结果打出来（用户要求"判线是否通了"必须有日志）
            if (pillarUpActive || pillarUpCount > 0) {
                System.out.println("[古城飞行][垫高] 判线已畅通（垫到 y=" + p.getBlockY() + "，本轮共垫 "
                    + pillarUpCount + " 格）→ 放行起飞");
                // ★2.3.59（用户 2026-09-26："改吧"）①：**垫高的 tick 不能算进起飞看门狗**。
                //   实证（19:13:44~19:14:00，2.3.58）：垫高在 Phase.TAKEOFF 里连垫 8 格、跑了 ~320 tick，
                //   而 doTakeoff() 的 `waitTicks++` 一直在涨 → 判线一畅通、START 刚发出去，
                //   下一 tick 就 `waitTicks > 200` → `起飞失败（200 tick 未张开鞘翅）`（日志里 START 与
                //   "起飞失败" 在同一秒）。这里在"放行起飞"这一刻把看门狗清零 ——
                //   本分支只会走一次（紧跟其后的 resetTakeoffRunwayState() 会把 pillarUp* 清掉），
                //   所以不会变成"每 tick 都清零、看门狗永不触发"。
                waitTicks = 0;
            }
            resetTakeoffRunwayState();
            aimTakeoffHeading(p, yaw);
            return false;
        }
        // ★② 判线仍被挡 → **新的处置方式**：向上垫方块抬高自己 + 挖掉头顶方块，直到判线不再被挡。
        //   触发口径（用户原话）："已经到达寻路目标（这一列最高）"= 人在地面（Phase.TAKEOFF 本身就在上挖到地表之后）。
        //   垫高失败 → 打日志说明原因后返回 false，下面那几段既有逻辑（改道/就地疏通/原地起飞兜底）照旧接管。
        if (stepPillarUp(p, hit)) return true;
        // ② 判线被挡 → 在地面上时先找空旷起飞点走过去
        //   ★2.3.91・B：判据从 `p.isOnGround()` 放宽成 takeoffGroundOk（在地面或刚离地几 tick）。
        if (takeoffSpot == null && takeoffGroundOk) {
            BlockPos alt = findOpenTakeoffSpot(p, yaw);
            if (alt != null) {
                takeoffSpot = alt;
                takeoffSpotTicks = 0;
                takeoffSpotStall = 0;
                takeoffSpotLastPos = p.getLerpedPos(1.0F);
                System.out.println("[古城飞行] 起飞判线被 " + fmt(hit) + " 挡住（仰角 "
                    + (int) fuyi.modid.ElytraFlight.TAKEOFF_PITCH + "°、" + TAKEOFF_RAY_LEN
                    + " 格内有方块）→ 改道空旷起飞点 " + fmt(alt) + "（距 "
                    + String.format("%.1f", Math.hypot(alt.getX() + 0.5 - p.getX(), alt.getZ() + 0.5 - p.getZ()))
                    + " 格）");
            }
        }
        if (takeoffSpot != null) {
            takeoffSpotTicks++;
            boolean moved = takeoffSpotLastPos == null || p.getLerpedPos(1.0F).distanceTo(takeoffSpotLastPos) > 0.35;
            takeoffSpotLastPos = p.getLerpedPos(1.0F);
            takeoffSpotStall = moved ? 0 : takeoffSpotStall + 1;
            boolean atSpot = takeoffGroundOk && p.getBlockX() == takeoffSpot.getX() && p.getBlockZ() == takeoffSpot.getZ();
            if (atSpot || takeoffSpotStall > TAKEOFF_SPOT_STALL_TICKS || takeoffSpotTicks > TAKEOFF_SPOT_TIMEOUT) {
                if (atSpot) System.out.println("[古城飞行] 已到空旷起飞点，但判线仍被挡 → 转入就地疏通");
                else if (takeoffSpotStall > TAKEOFF_SPOT_STALL_TICKS)
                    System.out.println("[古城飞行] 走向空旷起飞点连续 " + TAKEOFF_SPOT_STALL_TICKS + " tick 无位移 → 放弃改道，就地疏通");
                else System.out.println("[古城飞行] 前往空旷起飞点超时（" + TAKEOFF_SPOT_TIMEOUT + " tick）→ 放弃改道，就地疏通");
                resetTakeoffRunwayState();
            } else {
                BaritoneBridge.pathTo(BaritoneBridge.getPrimary(), takeoffSpot);
                return true;
            }
        }
        // ③ 兜底：阻挡在手边且可破 → 就地破掉它疏通判线
        //   ★2.3.54（用户 2026-09-26："上面的2+3修了，然后加日志。A。"）修两处：
        //   ① **换到正确工具**：原来手里是什么就用什么（上挖留下的铲子去敲石头 = 敲不掉）；
        //      现在按方块标签（镐/锹/斧）换到 1~8 工作槽再破（与工程既有"按方块选工具"同一套口径）。
        //   ② **破块预算改成"真正破掉的格数"**：原来 `sameTarget` 用"hit 是否等于上次目标"判断，
        //      而 hit 只要射线/朝向抖一下就变 → 4 格预算几 tick 就烧光 → 立刻掉到 ④ 原地起飞兜底。
        //      现在：目标选一次就**咬住不放**（只要那格还是非空气就继续破它），只有**它真的变成空气**
        //      才计一格成功、并允许换下一个目标。
        //   ★A（用户选的）：**破块朝向不改** —— 仍是原来的 Direction.UP；探针会把我们实际发的方向记下来。
        // (1) 上一格真破了？→ 计一格成功、清目标、本 tick 交回上层重判判线
        if (takeoffLineBreakTarget != null && mc.world.getBlockState(takeoffLineBreakTarget).isAir()) {
            takeoffLineBreaks++;
            System.out.println("[古城飞行] 就地破块成功：" + fmt(takeoffLineBreakTarget) + " 已变成空气（本轮已破 "
                + takeoffLineBreaks + "/" + TAKEOFF_LINE_BREAK_MAX + " 格）→ 重新判起飞判线");
            clearBreakProbe("破块成功");
            takeoffLineBreakTarget = null;
            return true;
        }
        // (2) 咬住目标：有目标就继续破它；没目标才拿这一 tick 的判线阻挡当新目标
        BlockPos breakGoal = takeoffLineBreakTarget != null ? takeoffLineBreakTarget : hit;
        BlockState breakState = mc.world.getBlockState(breakGoal);
        double breakReach = p.getEyePos().distanceTo(new Vec3d(
            breakGoal.getX() + 0.5, breakGoal.getY() + 0.5, breakGoal.getZ() + 0.5));
        if (takeoffGroundOk && breakReach <= 4.5 && isBreakableObstacle(breakGoal, breakState)
            && (takeoffLineBreakTarget != null || takeoffLineBreaks < TAKEOFF_LINE_BREAK_MAX)) {
            if (takeoffLineBreakTarget == null) {
                takeoffLineBreakTarget = breakGoal;
                System.out.println("[古城飞行] 判线被 " + fmt(hit) + " 挡住且附近无空旷起飞点 → 就地破掉阻挡疏通判线（最多 "
                    + TAKEOFF_LINE_BREAK_MAX + " 格；★2.3.54 先换对工具再破，且咬住同一格不因射线抖动换目标）");
            }
            // ★2.6.90：工具还没到手（界面开着 / 交换在等服务端确认）→ 这一拍不乱破，直接算"本拍已处理"。
            if (!holdBestToolFor(p, breakState)) return true;
            lookAtBlock(breakGoal);
            armBreakProbe(p, breakGoal, breakState, breakReach);  // ★2.3.54：探针登记
            mc.interactionManager.updateBlockBreakingProgress(breakGoal, net.minecraft.util.math.Direction.UP);
            return true;
        }
        // ④ 实在无解 → 原地起飞兜底（绝不卡死）
        if (!takeoffRayWarned) {
            takeoffRayWarned = true;
            System.out.println("[古城飞行] 起飞判线被 " + fmt(hit) + " 挡住，且 " + TAKEOFF_SPOT_R
                + " 格内没有判线畅通的空旷起飞点、眼前阻挡也破不开 → 原地起飞兜底（可能蹭到方块）");
        }
        aimTakeoffHeading(p, yaw);
        return false;
    }

    /** 把玩家朝向摆到判线方向（起飞仰角只管 pitch，初始烟花推力用的是 yaw）。 */
    private void aimTakeoffHeading(ClientPlayerEntity p, float yaw) {
        p.setYaw(yaw);
        DV.of(McApi.class).sendLook(p, p.getX(), p.getY(), p.getZ(), yaw, p.getPitch(), p.isOnGround());
    }

    /** 起飞判线朝向：目标古城方向（与 ElytraFlight 的 desiredYaw=atan2(-dx,+dz) 同一套公式）。 */
    private float takeoffHeading(ClientPlayerEntity p, BlockPos city) {
        double dx = city.getX() - p.getX();
        double dz = city.getZ() - p.getZ();
        return MathHelper.wrapDegrees((float) Math.toDegrees(Math.atan2(-dx, dz)));
    }

    /** 仰角+朝向 → 单位视线向量（MC 约定：(-sin(yaw)cos(pitch), -sin(pitch), cos(yaw)cos(pitch))）。 */
    private static Vec3d takeoffLook(float yawDeg, float pitchDeg) {
        double yaw = Math.toRadians(yawDeg);
        double pitch = Math.toRadians(pitchDeg);
        double cosP = Math.cos(pitch);
        return new Vec3d(-Math.sin(yaw) * cosP, -Math.sin(pitch), Math.cos(yaw) * cosP);
    }

    /** 沿「起点 + 方向」以 0.25 格分辨率扫 len 格，返回第一个方块（流体不算；无则 null）。 */
    private BlockPos firstBlockingOnLine(Vec3d from, Vec3d dir, double len) {
        if (mc.world == null) return null;
        final double STEP = 0.25;
        for (double t = STEP; t <= len; t += STEP) {
            BlockPos bp = BlockPos.ofFloored(from.x + dir.x * t, from.y + dir.y * t, from.z + dir.z * t);
            BlockState st = mc.world.getBlockState(bp);
            if (st.isAir() || !st.getFluidState().isEmpty()) continue;
            return bp;
        }
        return null;
    }

    /**
     * 判线被挡时，在玩家周围 {@link #TAKEOFF_SPOT_R} 内螺旋找"空旷起飞点"（照抄自动宝库）：
     * ① 踩得到真地面（不含树叶/原木列）；② 站得直（该格与其上一格都是空气）；③ 与玩家高差 ≤6；
     * ④ 从该点眼睛、同仰角朝目标再扫一次判线必须无方块。返回站立格，找不到返回 null。
     */
    private BlockPos findOpenTakeoffSpot(ClientPlayerEntity p, float yaw) {
        if (mc.world == null) return null;
        for (int r = 1; r <= TAKEOFF_SPOT_R; r++) {
            for (int dx = -r; dx <= r; dx++) {
                for (int dz = -r; dz <= r; dz++) {
                    if (Math.max(Math.abs(dx), Math.abs(dz)) != r) continue;   // 只在环上（由近到远）
                    int x = p.getBlockX() + dx, z = p.getBlockZ() + dz;
                    int feetY = mc.world.getTopY(Heightmap.Type.MOTION_BLOCKING_NO_LEAVES, x, z);
                    if (Math.abs(feetY - p.getBlockY()) > 6) continue;
                    BlockPos feet = new BlockPos(x, feetY, z);
                    BlockState ground = mc.world.getBlockState(feet.down());
                    if (ground.isAir() || !ground.getFluidState().isEmpty()) continue;
                    if (ground.isIn(net.minecraft.registry.tag.BlockTags.LEAVES)
                        || ground.isIn(net.minecraft.registry.tag.BlockTags.LOGS)) continue;
                    if (!mc.world.getBlockState(feet).isAir() || !mc.world.getBlockState(feet.up()).isAir()) continue;
                    Vec3d eye = new Vec3d(x + 0.5, feetY + 1.62, z + 0.5);
                    if (firstBlockingOnLine(eye, takeoffLook(yaw, fuyi.modid.ElytraFlight.TAKEOFF_PITCH),
                        TAKEOFF_RAY_LEN) == null) {
                        return feet;
                    }
                }
            }
        }
        return null;
    }

    /**
     * ★2.3.54 ①（用户 2026-09-26："上面的2+3修了"）：**破块前换到正确工具**。
     *
     * <p>原来"就地破块"手里是什么就用什么 —— 上挖一趟留下的是铲子，拿铲子去敲石头就永远敲不掉
     * （实测被服务端回退、方块"消失一下又回来"）。这里按原版方块标签选：镐 / 锹 / 斧，
     * 用工程既有的 {@link SlotUtil#selectWorkSlotNot0} + {@link SlotUtil#ensureHolding} 换到 1~8 工作槽
     * （口径与 CitySupplyRunner / ChestTest 的"按方块选工具"一致，绝不占第 1 格）。
     */
    private boolean holdBestToolFor(ClientPlayerEntity p, BlockState st) {
        // ★2.6.237（① 下挖阶段自动吃卡住）：**进食中一律不换手**。
        //   现场（2026-11-02 这局）：下挖阶段 `yieldForEating()` 只让出了"破块"，没管住"换工具"——
        //   下面 selectWorkSlotNot0 / ensureHolding 会切选中槽、甚至做 SWAP 换手，而**换手会打断正在进行
        //   的进食**（原版：手持物一变，这一口就废了）。AutoEat 重新起手，下挖又换一次工具，于是
        //   "起手→被打断→再起手"，一口永远吃不完，表现就是站在井里卡着不动。
        //   判了进食的两个方法（ensurePickaxeSlot1:308 / ensureShovelSlot1:347）偏偏不是下挖这条路走的，
        //   所以这一道必须加在这里：进食时返回 false = 这一拍不挖（调用方两处都按"本拍不挖"处理），
        //   也不碰手，吃完自然继续。
        if (fuyi.modid.supply.SlotUtil.isEating(p)) {
            return false;
        }
        if (toolGiveUpUntil > mc.player.age) {
            return true;   // ★2.6.172：刚放弃过换手（10 秒窗口）→ 直接用现有手持物挖
        }
        Item tool = bestToolFor(p, st);
        if (tool == null) {
            // 背包里没有这块方块的对应工具（例如本局没有斧头却挖到木板）→ 用现有的挖。
            // ★2.6.172：这时**不能**再靠固定 60 tick 兜底 —— 空手挖木板正好 60 拍，会被判超时；
            //   调用方已改成按「硬度 + 当前手持物」算超时（BlockBreaker.timeoutTicks），这里只提示一次。
            toolEquipWait = 0;
            toolEquipStallTicks = 0;
            if (!noToolForBlockLogged) {
                noToolForBlockLogged = true;
                System.out.println("[古城飞行] 挖 " + st.getBlock().getName().getString()
                    + " 需要 " + toolTagName(st) + "，但背包里没有 → 用现有的 "
                    + p.getMainHandStack().getItem().getName().getString()
                    + " 挖（超时按实际手持物算，见 BlockBreaker.timeoutTicks）");
            }
            return true;
        }
        noToolForBlockLogged = false;
        if (p.getMainHandStack().isOf(tool)) { toolEquipWait = 0; toolEquipStallTicks = 0; return true; }
        // ★2.6.90（用户 2026-10-20："挖泥土的时候发的是铲子的包，但物品栏内选中的是盔甲，挖不了"）：
        //   换手是网络事务，可从前的写法发出去就当成功了 —— 界面开着那一刻点击会被客户端整段丢掉
        //   （本局实跑 76 次 "Ignoring click in mismatching container"），于是手里还是原来那件（盔甲），
        //   挖掘却照常进行：包一直在发、方块一直不掉。现在**确认手上真的拿到工具才允许开挖**。
        if (fuyi.modid.supply.SlotUtil.foreignScreen(p)) {
            // ★2.6.172：幽灵容器（syncId≠0）→ 点击会被整包丢弃。先正确关掉它，下一拍再换手。
            toolEquipWait = 0;
            fuyi.modid.supply.SlotUtil.recoverForeignScreen(mc);
            if (toolEquipStallTicks++ % 40 == 0) {
                System.out.println("[古城飞行] 挖 " + st.getBlock().getName().getString() + " 需要 "
                    + tool.getName().getString() + "，但客户端还挂着容器界面（幽灵容器）→ 已强制关闭复位，下一拍再换手");
            }
            return false;
        }
        if (toolEquipWait > 0) {
            toolEquipWait--;
            // ★2.6.172：换手一直不生效（点击被丢 / 服务端不回滚 / 手上物品被别处换走）→ 别站着干等：
            //   累计 10 秒还没换上手 → 接下来 10 秒不再尝试换手，直接用现有手持物挖
            //   （超时已按实际手持物算，木/土方块照样能挖掉）。旧逻辑只会永远等下去。
            if (toolEquipStallTicks >= 200) {
                System.out.println("[古城飞行] 换手 " + (toolEquipStallTicks / 20) + " 秒仍未生效（要 "
                    + tool.getName().getString() + "，手里是 "
                    + p.getMainHandStack().getItem().getName().getString()
                    + "）→ 暂停换手 10 秒，先用现有手持物挖");
                toolGiveUpUntil = mc.player.age + 200;
                toolEquipWait = 0;
                toolEquipStallTicks = 0;
                return true;
            }
            if (toolEquipStallTicks++ % 100 == 0) {
                System.out.println("[古城飞行] 换手等待中：手里是 " + p.getMainHandStack().getItem().getName().getString()
                    + "，要换 " + tool.getName().getString() + "（已等 " + (toolEquipStallTicks / 20) + " 秒）→ 不挖");
            }
            return false;
        }
        SlotUtil.selectWorkSlotNot0(mc, p);
        SlotUtil.ensureHolding(mc, p, tool);
        if (p.getMainHandStack().isOf(tool)) { toolEquipWait = 0; toolEquipStallTicks = 0; return true; }
        // 交换发出去了，但手上这一刻还是旧物品 → 接下来 5 拍**不挖**，等服务端确认。
        // 也不要同一拍再发第二次交换：两次交换 = 把刚换过去的又换回来。
        toolEquipWait = 5;
        toolEquipStallTicks++;
        return false;
    }

    /** ★2.6.172：「没有对应工具」的提示只打一次（换方块类型时重置）。 */
    private boolean noToolForBlockLogged = false;

    /** ★2.6.172：换手一直不生效 → 到这一刻（玩家 age）之前不再尝试换手，直接用现有手持物挖。 */
    private int toolGiveUpUntil = 0;

    /** ★2.6.172：给提示用 —— 这块方块该用什么工具。 */
    private static String toolTagName(BlockState st) {
        if (st.isIn(BlockTags.PICKAXE_MINEABLE)) return "镐";
        if (st.isIn(BlockTags.SHOVEL_MINEABLE)) return "锹";
        if (st.isIn(BlockTags.AXE_MINEABLE)) return "斧";
        return "空手";
    }

    /** ★2.6.90：换工具后"等服务端确认"的拍数（见 holdBestToolFor）。 */
    private int toolEquipWait = 0;
    /** ★2.6.90：换不上工具时等了多少拍（只用来打日志，不改变行为）。 */
    private int toolEquipStallTicks = 0;

    /** 按方块标签找背包里的工具（石头类→镐、土类→锹、木类→斧）；没有返回 null。★2.3.54 ① */
    private static Item bestToolFor(ClientPlayerEntity p, BlockState st) {
        net.minecraft.registry.tag.TagKey<Item> tag = null;
        if (st.isIn(BlockTags.PICKAXE_MINEABLE)) tag = ItemTags.PICKAXES;
        else if (st.isIn(BlockTags.SHOVEL_MINEABLE)) tag = ItemTags.SHOVELS;
        else if (st.isIn(BlockTags.AXE_MINEABLE)) tag = ItemTags.AXES;
        if (tag == null) return null;
        var inv = p.getInventory();
        for (int i = 1; i <= 35; i++) {                            // 从 1 开始：跳过快捷栏第 1 格（镐位）
            ItemStack s = inv.getStack(i);
            if (!s.isEmpty() && s.isIn(tag)) return s.getItem();
        }
        ItemStack s0 = inv.getStack(0);
        if (!s0.isEmpty() && s0.isIn(tag)) return s0.getItem();
        return null;
    }

    /**
     * ★2.3.54 探针：登记"我们现在在破这一格"，并打出**我们这一侧**的全部事实。
     * 用户 2026-09-26 的现场是"裂纹有、方块消失一下又回来"（= 客户端本地预测成功、服务端不接受），
     * 所以要把"我们发的动作"和"服务端回包"两头都记下来才能定性。
     */
    private void armBreakProbe(ClientPlayerEntity p, BlockPos pos, BlockState st, double reach) {
        if (!pos.equals(breakProbeTarget)) {
            breakProbeTarget = pos;
            breakProbeLastState = st;
            breakProbeActionLogged = false;
            breakProbeElapsed = 0;
            breakProbeAckSinceLog = 0;     // ★2.3.59：回执条数按"每个破块目标"重新计
        }
        if (!breakProbeActionLogged) {
            breakProbeActionLogged = true;
            System.out.println(String.format(
                "[古城飞行][破块探针] 开始破 %s（方块=%s，手里=%s，发的 direction=%s，相位=%s，t=%d，距离=%.2f）",
                fmt(pos), blockId(st), net.minecraft.registry.Registries.ITEM.getId(p.getMainHandStack().getItem()),
                net.minecraft.util.math.Direction.UP, phase, breakProbeTicks, reach));
        }
    }

    /** ★2.3.54 探针：清掉当前破块目标（破成功 / 放弃时调），必要时打一行收尾。 */
    private void clearBreakProbe(String why) {
        if (breakProbeTarget != null) {
            // ★2.3.59：收尾时把"这一格期间服务端回了多少条动作回执"汇总一行（限流后仍要留住这个信息）
            System.out.println("[古城飞行][破块探针] 结束盯 " + fmt(breakProbeTarget) + "：" + why
                + "（共盯 " + breakProbeElapsed + " tick；期间服务端动作回执 " + breakProbeAckSinceLog + " 条）");
        }
        breakProbeTarget = null;
        breakProbeLastState = null;
        breakProbeActionLogged = false;
        breakProbeElapsed = 0;
        breakProbeAckSinceLog = 0;
    }

    /**
     * ★2.3.54 探针：**每 tick 采样**当前破块目标的方块状态并打"变化"行。
     *
     * <p>为什么这条最关键：用户看到的现象是"方块消失一下又回来"。那正好对应
     * 「客户端把这一格设成空气（本地预测）」→「服务端把真实方块发回来」这一对事件；
     * 只要把每次状态转移打出来（空气 → 又变回 X），配合同一秒里服务端回的包，
     * 就能确定"是服务端不认我们的破块"，而不是渲染或工具问题。
     * ★本方法只读、只打日志。
     */
    private void tickBreakProbe() {
        breakProbeTicks++;
        if (breakProbeTarget == null || mc.world == null) return;
        breakProbeElapsed++;
        BlockState now = mc.world.getBlockState(breakProbeTarget);
        if (breakProbeLastState != null && now != breakProbeLastState) {
            System.out.println("[古城飞行][破块探针] " + fmt(breakProbeTarget) + " 方块状态变了："
                + blockId(breakProbeLastState) + " → " + blockId(now)
                + (now.isAir() ? "（变空气 = 客户端本地破了）" : "（又变回来了 = 服务端把真实方块发回来了）")
                + "｜相位=" + phase + "，t=" + breakProbeTicks + "，手里="
                + net.minecraft.registry.Registries.ITEM.getId(mc.player == null ? net.minecraft.item.Items.AIR
                    : mc.player.getMainHandStack().getItem()));
        }
        breakProbeLastState = now;
        if (breakProbeElapsed % 40 == 0 && breakProbeElapsed != breakProbeLastLog) {
            breakProbeLastLog = breakProbeElapsed;
            System.out.println("[古城飞行][破块探针] 还在盯 " + fmt(breakProbeTarget) + "：已 " + breakProbeElapsed
                + " tick，方块仍是 " + blockId(now) + "（相位=" + phase + "，手里="
                + net.minecraft.registry.Registries.ITEM.getId(mc.player == null ? net.minecraft.item.Items.AIR
                    : mc.player.getMainHandStack().getItem()) + "）");
        }
    }

    /**
     * ★2.3.54 探针：抓**服务端回包**。三个来源：
     * <ol>
     *   <li>{@code PlayerActionResponseS2CPacket} —— 服务端对我们动作的序列号回执
     *       （★注意：1.21.8 这个包**只有 sequence，没有 accepted 字段**，所以它只能告诉我们
     *       "服务端处理到哪个序列号了"，不能直接说"拒了"；我上一轮把它说成"accepted=false"是错的，已更正）；</li>
     *   <li>{@code BlockUpdateS2CPacket} —— 单格方块更新；命中我们破块目标/判线阻挡时就是"把方块发回来了"；</li>
     *   <li>{@code ChunkDeltaUpdateS2CPacket} —— 批量方块更新（命中目标格的用 toString 里带坐标判断）。</li>
     * </ol>
     * 只在"有破块目标"或"起飞/上挖相位"时打，避免刷屏。
     */
    @EventHandler
    private void onPacketReceiveBreakProbe(meteordevelopment.meteorclient.events.packets.PacketEvent.Receive event) {
        try {
            Object pk = event.packet;
            // ★2.3.109：**删掉我 2.3.105 加的「[下挖纠偏] 逐条打印」** —— 用户明确要求少写代码，
            //   而且那段在卡住时一秒刷了 282 行。位置校正包在这里不再单独处理。
            if (pk instanceof net.minecraft.network.packet.s2c.play.BlockUpdateS2CPacket bu) {
                if (breakProbeTarget != null && bu.getPos().equals(breakProbeTarget)) {
                    System.out.println("[古城飞行][破块探针] 服务端方块更新 " + fmt(bu.getPos()) + " → "
                        + blockId(bu.getState()) + "｜相位=" + phase + "，t=" + breakProbeTicks);
                }
                return;
            }
            if (pk instanceof net.minecraft.network.packet.s2c.play.PlayerActionResponseS2CPacket par) {
                // ★2.3.59（用户 2026-09-26："改吧"）②：**动作回执限流**。
                //   原来这里无条件"一条包一行" —— 实测整局 545 行（DIG_UP 段一秒 3~5 条、垫高那 16 秒峰值 13 行/秒），
                //   全是主线程 System.out 的日志 I/O；用户报"踮脚（垫高）的时候很卡"。
                //   现在：DIG_UP 段整段不打（那一段不是"破块被拒"的排查场景）；
                //   其余相位只累计条数，**只在有破块目标时**每 BREAK_PROBE_ACK_TICKS tick 打一行（带累计数）。
                if (phase == Phase.DIG_UP) return;
                breakProbeAckTotal++;
                breakProbeAckSinceLog++;
                // ★2.3.60 B：y0 补给（DIG_SPACE 挖房间）期间也按同一节流打一行 —— 那一整段的
                //   "动作包到底发没发"就是这次要看的判据（2.3.58 那次整段 0 条回执）。
                // ★2.6.75：出城补给整块删掉后，补给只在**入城下挖**阶段跑（`tickDescentSupply()` 挂在 Phase.ENTER_DIG 上），
                //   所以这条「破块回执」节流跟着改成盯 ENTER_DIG（原来盯 EXIT_DIG，那个相位已不再有补给）。
                boolean watchSupplyDig = (phase == Phase.ENTER_DIG) && citySupply.isRunning();
                if ((breakProbeTarget != null || watchSupplyDig)
                    && breakProbeTicks - breakProbeAckLastLogTick >= BREAK_PROBE_ACK_TICKS) {
                    breakProbeAckLastLogTick = breakProbeTicks;
                    System.out.println("[古城飞行][破块探针] 服务端动作回执：本段已收 " + breakProbeAckSinceLog
                        + " 条（整局累计 " + breakProbeAckTotal + "），最近一条 " + par
                        + "｜相位=" + phase + "，t=" + breakProbeTicks
                        + (watchSupplyDig ? "，★y0 补给挖房间中（显式发包的次数就看这个计数）"
                                          : "，当前破块目标=" + fmt(breakProbeTarget)));
                    breakProbeAckSinceLog = 0;
                }
                return;
            }
            if (pk instanceof net.minecraft.network.packet.s2c.play.ChunkDeltaUpdateS2CPacket cdu) {
                if (breakProbeTarget != null) {
                    String s = cdu.toString();
                    if (s.contains(String.valueOf(breakProbeTarget.getX()))
                        && s.contains(String.valueOf(breakProbeTarget.getZ()))) {
                        System.out.println("[古城飞行][破块探针] 服务端区块批量更新命中目标附近：" + s
                            + "｜相位=" + phase + "，t=" + breakProbeTicks);
                    }
                }
            }
        } catch (Throwable ignored) {
            // 探针绝不影响主流程
        }
    }

    /** 可破的阻挡（流体/基岩/屏障/黑曜石/宝库/**强化深板岩**不破）。 */
    private boolean isBreakableObstacle(BlockPos pos, BlockState st) {
        if (st.isAir()) return false;
        if (mc.world == null || !mc.world.getFluidState(pos).isEmpty()) return false;
        // ★2.3.100（用户 2026-09-30："还有你居然不排除强化深板岩，你指望我去挖掘一个不能被破坏的方块吗？"）：
        //   强化深板岩（minecraft:reinforced_deepslate，硬度 -1 = 原版**挖不动**）是古城的结构方块 ——
        //   现场（`latest.log` 08:43:32）垂直下挖到 y=-27 时 `脚下方块=reinforced_deepslate`，
        //   2.3.99 还会一直对着它破块（白挖）。现在与基岩/屏障/黑曜石同列 → 走"不可破"那条处置。
        return !(st.isOf(Blocks.BEDROCK) || st.isOf(Blocks.BARRIER) || st.isOf(Blocks.OBSIDIAN)
            || st.isOf(Blocks.VAULT) || st.isOf(Blocks.REINFORCED_DEEPSLATE));
    }

    /**
     * ★2.3.100：**只发"朝向包（不带位置）"**的瞄准（照抄工程铁律 PROJECT_HANDOVER §6.4：
     * "每 tick 只发一发视角包（LookAndOnGround，不带位置）；若同时用 Full 包会与原版移动包形成
     * 「一 tick 双位置包」→ moved wrongly! → 反复拉回"）。
     *
     * <p>为什么专门的挖掘路径要用它：垂直下挖一挖就是 160+ 格，中途穿过洞穴时人一直在**自由落体**，
     * 眼睛位置每 tick 都在动 ⇒ {@code lookAtBlock}（= {@code sendLook} → {@code PlayerMoveC2SPacket.Full}）
     * 会**每 tick 带一次位置包**，与客户端自己的移动包叠加 ⇒ 服务端判 {@code moved wrongly} ⇒
     * 用户报的"**回拉严重**"。这里改成 LookAndOnGround（只带朝向）＋沿用 {@code PacketDedup} 去重。
     */
    private void lookAtBlockRotOnly(BlockPos pos) {
        ClientPlayerEntity p = mc.player;
        if (p == null || mc.getNetworkHandler() == null) return;
        Vec3d target = new Vec3d(pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5);
        Vec3d eye = p.getEyePos();
        double dx = target.x - eye.x, dy = target.y - eye.y, dz = target.z - eye.z;
        double horiz = Math.sqrt(dx * dx + dz * dz);
        float yaw = MathHelper.wrapDegrees((float) Math.toDegrees(Math.atan2(-dx, dz)));
        float pitch = MathHelper.clamp((float) Math.toDegrees(Math.atan2(-dy, horiz)), -90.0F, 90.0F);
        p.setYaw(yaw);
        p.setPitch(pitch);
        if (!PacketDedup.lookChanged(yaw, pitch)) return;   // 朝向没变 → 不发（避免 AimDuplicateLook）
        mc.getNetworkHandler().sendPacket(new net.minecraft.network.packet.c2s.play.PlayerMoveC2SPacket.LookAndOnGround(
            yaw, pitch, p.isOnGround(), true));
    }

    /** 把某格作为挖掘目标（发旋转包后持续破块用）。 */
    private void lookAtBlock(BlockPos pos) {
        ClientPlayerEntity p = mc.player;
        if (p == null) return;
        Vec3d target = new Vec3d(pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5);
        Vec3d eye = p.getEyePos();
        double dx = target.x - eye.x, dy = target.y - eye.y, dz = target.z - eye.z;
        double horiz = Math.sqrt(dx * dx + dz * dz);
        float yaw = MathHelper.wrapDegrees((float) Math.toDegrees(Math.atan2(-dx, dz)));
        float pitch = MathHelper.clamp((float) Math.toDegrees(Math.atan2(-dy, horiz)), -90.0F, 90.0F);
        p.setYaw(yaw);
        p.setPitch(pitch);
        DV.of(McApi.class).sendLook(p, p.getX(), p.getY(), p.getZ(), yaw, pitch, p.isOnGround());
    }

    // ================= ★② 判线仍被挡 → 向上垫方块抬高自己（★2.3.52：垫这件事交给男中音做） =================
    // 只改"射线仍被阻挡"时的处置方式；判线怎么算（firstBlockingOnLine）一字未动。

    /**
     * ★② 判线仍被挡时的处置：**把「向上垫一格」交给男中音自己的垫高代码**（2.3.52 起）。
     *
     * <p>男中音那边就是 {@code Moves.PILLAR}（A* 的一个走法）→ {@code MovementPillar.updateState}：
     * 换手到可丢弃方块 → 潜行 → 水平居中对齐 → 起跳 → 低头对准脚下 → 右键放置；头顶挡着的那一格由
     * {@code Movement.prepared} 用左键挖掉；输入/点击/转头全部走它自己的
     * {@code InputOverrideHandler} + {@code LookBehavior}，由它自己的 {@code PathExecutor} 每 tick 驱动
     * （见 {@link BaritoneBridge#pillarUpTo}）。
     *
     * <p>本模块只做三件事：
     * <ol>
     *   <li>决定何时开始（这一列最高 + 人在地面 + 判线仍被挡）并打一行总日志；</li>
     *   <li>把目标格（= 当前脚上一格）交给男中音；</li>
     *   <li>观察结果：脚高 +1 = 这一格垫上了（打日志、继续下一格）；男中音**既不忙、人也没升高**连续
     *       {@link #TAKEOFF_PILLAR_BUSY_GRACE} tick → 重发目标；重发超过 {@link #TAKEOFF_PILLAR_MAX_REISSUE}
     *       次仍不升高 = 它自己给不出这一格 → 打日志放弃并把 tick 交回既有兜底
     *       （改道空旷起飞点 / 就地疏通 / 原地起飞兜底）。</li>
     * </ol>
     *
     * <p>★2.3.52 删掉的旧实现（我自己写的）：AIM 两阶段 → 按跳键 → 静候离地 → 低头发
     * {@code BlockHitResult} 放置包 → 自己挖头顶 → 自己换手。就是它把跳键按下后只在自己够不到的分支里松开，
     * 导致"按住空格连跳 → 永远不落地 → 硬门闸永远吞 tick"，实测表现就是用户看到的"只会原地跳、垫不了方块"。
     * 现在**一个跳键/攻击键都不按**。
     *
     * @param hit 本 tick 判线上的第一个阻挡方块（只用于日志）
     * @return true = 本 tick 由"垫高"接管（调用方直接返回、不要起飞）；false = 交回既有逻辑
     */
    private boolean stepPillarUp(ClientPlayerEntity p, BlockPos hit) {
        if (mc.world == null || hit == null) return false;
        if (pillarUpGivenUp) return false;                       // 本轮已放弃 → 交回既有逻辑
        // ★2.3.91・B：判据从 `p.isOnGround()` 放宽成 takeoffGroundOk（在地面或刚离地几 tick）——
        //   现场：10 次失败里 `[垫高]` 一行都没有，因为起飞组件一直在按跳、人几乎总在空中。
        if (!pillarUpActive && !takeoffGroundOk) return false;    // 还没开始垫高、人又长时间在空中 → 不管
        if (!pillarUpActive) {
            pillarUpActive = true;
            pillarUpCount = 0;
            pillarUpTimer = 0;
            pillarUpStartY = p.getBlockY();
            pillarUpMaxY = pillarUpStartY;
            pillarUpGoalY = pillarUpStartY + 1;
            pillarUpPosedY = Integer.MIN_VALUE;
            pillarUpIdle = 0;
            pillarUpReissues = 0;
            System.out.println("[古城飞行][垫高] 已到这一列最高（y=" + pillarUpStartY + "，这一列地表≈"
                + surfaceYMinAround(p.getBlockX(), p.getBlockZ()) + "）但起飞判线仍被 " + fmt(hit)
                + " 挡住 → 交给男中音垫高（用 Baritone 自己的 Moves.PILLAR / MovementPillar："
                + "换手可丢弃方块 → 潜行 → 居中对齐 → 起跳 → 低头对准脚下放方块，头顶那格它自己挖；"
                + "本模块只发目标、看结果，**不自己按任何键**）");
        }
        Object b = BaritoneBridge.getPrimary();
        if (b == null) {
            giveUpPillarUp(p, hit, GIVEUP_NO_BARITONE, "拿不到男中音实例（垫高只能由它做）");
            return false;
        }
        pillarUpTimer++;
        if (pillarUpTimer % TAKEOFF_PILLAR_PROGRESS_TICKS == 0) logPillarUpProgress(p, hit, b);
        // ---- ① 成功：脚高到了目标（这一格是男中音垫上去的）----
        int feet = p.getBlockY();
        if (feet >= pillarUpGoalY) {
            pillarUpCount++;
            pillarUpMaxY = Math.max(pillarUpMaxY, feet);
            System.out.println("[古城飞行][垫高] 第 " + pillarUpCount + " 格成功（男中音垫的）：脚高 y=" + feet
                + "，本轮已垫 " + pillarUpCount + " 格 → 下一 tick 重新判起飞判线");
            pillarUpGoalY = feet + 1;                 // 下一格
            pillarUpPosedY = Integer.MIN_VALUE;       // 允许为新脚高重发目标
            pillarUpIdle = 0;
            pillarUpReissues = 0;
            pillarUpBusyTicks = 0;                    // ★2.3.91・B：真升高了 → "忙"的计数清零（它有进展）
            return true;                              // 本 tick 归垫高；下一 tick 开头会重新判线
        }
        // ---- ② 还没为当前脚高发过目标 → 发（脚上一格）----
        if (pillarUpPosedY != feet) {
            System.out.println("[古城飞行][垫高] 第 " + (pillarUpCount + 1) + " 格：目标 = 脚上一格 "
                + fmt(p.getBlockPos().up()) + "（交给男中音；换手/潜行/起跳/低头放方块/挖头顶全由它做）");
            logPillarEvidence(p, "发目标前");
            ensurePillarMaterialInHotbar(p);          // ★2.3.55：**先把可垫方块弄进热键栏**再交给男中音
            BaritoneBridge.pillarUpTo(b, p.getBlockPos());
            pillarUpPosedY = feet;
            pillarUpIdle = 0;
            return true;
        }
        // ---- ③ 男中音在忙（算路 / 执行）→ 正常，等它 ----
        //   ★2.3.91・B（用户 2026-09-28："全部修改"）：这里原来**没有上界** —— 男中音只要还"忙"
        //   （在算 PILLAR 的 A*，工程实测过 490~578 万走法给不出路；或在执行里卡住），本模块就
        //   每 tick 吞掉整个 TAKEOFF（既不做改道/破块，也不起飞），只留每 40 tick 一行心跳。
        //   现场观感就是用户说的"停在原地、只有玩家走一步才继续"。现在：忙够 TAKEOFF_PILLAR_BUSY_MAX
        //   而人一直没升高 → 打日志放弃垫高，交回改道/破块/原地起飞兜底。
        if (BaritoneBridge.isBusy(b)) {
            pillarUpIdle = 0;
            pillarUpBusyTicks++;
            if (pillarUpBusyTicks > TAKEOFF_PILLAR_BUSY_MAX) {
                logPillarEvidence(p, "忙超时放弃前");
                giveUpPillarUp(p, hit, GIVEUP_NO_PATH, "男中音「忙」了 " + pillarUpBusyTicks
                    + " tick（算垫高路径/执行中）而脚高一直停在 y=" + feet + "，判定它给不出这一格"
                    + "（★这个上限 " + TAKEOFF_PILLAR_BUSY_MAX + " tick 是我自己定的，不是用户口径）");
                return false;
            }
            return true;
        }
        pillarUpBusyTicks = 0;
        pillarUpIdle++;
        if (pillarUpIdle <= TAKEOFF_PILLAR_BUSY_GRACE) return true;   // 刚发出目标：给它几 tick 起算（不是限时）
        // ---- 既不忙、人也没升高 → 它没在垫这一格 ----
        pillarUpReissues++;
        if (pillarUpReissues > TAKEOFF_PILLAR_MAX_REISSUE) {
            logPillarEvidence(p, "放弃前");                            // ★2.3.54：放弃前把证据全打出来
            giveUpPillarUp(p, hit, GIVEUP_NO_PATH, "男中音自己也没能把这一格垫上去（无路 / 没有可垫方块 / "
                + "够不到 / 头顶不可破），已重发目标 " + (pillarUpReissues - 1) + " 次人仍未升高");
            return false;
        }
        System.out.println("[古城飞行][垫高] 男中音第 " + pillarUpReissues + " 次没垫上第 " + (pillarUpCount + 1)
            + " 格（不忙、人也没升高 y=" + feet + "）→ 重发「脚上一格」目标");
        logPillarEvidence(p, "重发前");
        BaritoneBridge.pillarUpTo(b, p.getBlockPos());
        pillarUpIdle = 0;
        return true;
    }

    /**
     * ★2.3.54（用户 2026-09-26："上面的2+3修了，然后加日志"）：**垫高失败的原因证据**。
     *
     * <p>为什么要它：18:11 那局男中音的 A\* 洪水式搜了 **546 万个走法 / 27.2 万节点**、
     * 一次路径都没出来，然后我们只打了一句"男中音给不出垫高路径（无路 / 没有可垫方块 / 够不到 / 头顶不可破）"
     * —— 四种可能全写在一句里，**等于没说**。而这几样我们都能直接读到：
     * 脚上一格/脚上二格是什么方块、背包里有没有男中音认的可垫方块、`allowPlace`/`allowBreak` 当前值。
     * ★本方法只读、只打日志，不改变任何行为。
     */
    private void logPillarEvidence(ClientPlayerEntity p, String when) {
        if (mc.world == null) return;
        BlockPos feet = p.getBlockPos();
        BlockState above1 = mc.world.getBlockState(feet.up());
        BlockState above2 = mc.world.getBlockState(feet.up(2));
        System.out.println("[古城飞行][垫高][证据/" + when + "] 脚=" + fmt(feet)
            + "｜脚上一格=" + blockId(above1) + "，脚上二格=" + blockId(above2)
            + "｜" + BaritoneBridge.pillarSettingsSnapshot()
            + "｜" + pillarMaterialReport(p));
    }

    /** ★2.3.54：数一数背包里男中音认的可垫方块各有多少（清单从 Baritone 设置里读，不写死）。 */
    private String pillarMaterialReport(ClientPlayerEntity p) {
        java.util.List<String> ids = BaritoneBridge.acceptableThrowawayIds();
        if (ids.isEmpty()) return "可垫方块清单读不到";
        // ★2.3.55：**热键栏与背包分开报** —— 男中音的 throwaway() 只看热键栏 0~8（除非 allowInventory，
        //   默认 false），而 2.3.54 那版只报了"整个背包"的总数，正是这条把上一轮诊断带偏了。
        StringBuilder hot = new StringBuilder();
        StringBuilder bag = new StringBuilder();
        for (String id : ids) {
            int inHot = 0, inBag = 0;
            for (int i = 0; i < 36; i++) {
                ItemStack s = p.getInventory().getStack(i);
                if (!s.isEmpty() && net.minecraft.registry.Registries.ITEM.getId(s.getItem()).toString().equals(id)) {
                    if (i <= 8) inHot += s.getCount(); else inBag += s.getCount();
                }
            }
            if (inHot > 0) hot.append(id).append(" x").append(inHot).append(" ");
            if (inBag > 0) bag.append(id).append(" x").append(inBag).append(" ");
        }
        return "可垫方块（★男中音只看热键栏）：热键栏=" + (hot.length() == 0 ? "无" : hot.toString().trim())
            + "｜背包=" + (bag.length() == 0 ? "无" : bag.toString().trim());
    }

    /**
     * ★2.3.55（用户 2026-09-26："全修"）：发"脚上一格"目标**之前**，把可垫方块弄进热键栏（拿在手上）。
     *
     * <p>为什么必须我们自己动手：男中音 {@code InventoryBehavior.throwaway(...)} **只在热键栏 0~8 里找**
     * 可垫方块，只有 `allowInventory`（默认 **false**）为真时才去背包 9~35 找并换进热键栏；
     * {@code hasGenericThrowaway()} 走的是同一条路 → 石头在背包里时它判"没有可垫方块"
     * → {@code CalculationContext.costOfPlacingAt} 返回 COST_INF → **`Moves.PILLAR` 代价 = ∞**
     * → A\* 找不到"脚上一格"的路，洪水式搜索几百万走法。
     * 实证（2026-09-26 18:27）：`movements considered` 490 万 → 540 万、PathNode 27 万，一次路径都没出来；
     * 而 17:40 那局能连垫 3 格，就是因为当时石头/泥土恰好在热键栏（探针显示主手=dirt/stone）。
     *
     * <p>做法：用工程既有的 {@link SlotUtil}（别的模块一直用它从背包里取工具；切槽前会先发一个
     * PlayerMove 包，规避服务端的包顺序检查）把数量最多的那种可垫方块换到主手。
     * **不改男中音任何全局设置**（不碰 `allowInventory`）。
     */
    private void ensurePillarMaterialInHotbar(ClientPlayerEntity p) {
        java.util.List<String> ids = BaritoneBridge.acceptableThrowawayIds();
        if (ids.isEmpty()) return;
        // ① 手上已经是可垫方块 → 什么都不用做
        String held = net.minecraft.registry.Registries.ITEM.getId(p.getMainHandStack().getItem()).toString();
        if (ids.contains(held)) return;
        // ② 热键栏里已有可垫方块（只是没选中）→ 直接选中它
        for (int h = 0; h <= 8; h++) {
            ItemStack s = p.getInventory().getStack(h);
            if (!s.isEmpty() && ids.contains(net.minecraft.registry.Registries.ITEM.getId(s.getItem()).toString())) {
                SlotUtil.ensureHolding(mc, p, s.getItem());
                System.out.println("[古城飞行][垫高] 热键栏第 " + h + " 格有 " + held0(s)
                    + " → 选中它（男中音只看热键栏，必须先拿到手上）");
                return;
            }
        }
        // ③ 背包里有 → 挑数量最多的那种换到主手（= 进热键栏）
        Item best = null;
        int bestN = 0;
        for (int i = 0; i < 36; i++) {
            ItemStack s = p.getInventory().getStack(i);
            if (s.isEmpty()) continue;
            if (!ids.contains(net.minecraft.registry.Registries.ITEM.getId(s.getItem()).toString())) continue;
            if (s.getCount() > bestN) { bestN = s.getCount(); best = s.getItem(); }
        }
        if (best == null) {
            System.out.println("[古城飞行][垫高] 背包 0~35 格没有任何男中音认的可垫方块（"
                + String.join("/", ids) + "）→ 垫高大概率给不出路径（这不是男中音的问题，是没材料）");
            return;
        }
        SlotUtil.selectWorkSlotNot0(mc, p);           // 先避开第 1 格（工程口径）
        SlotUtil.ensureHolding(mc, p, best);
        System.out.println("[古城飞行][垫高] 背包里有 " + net.minecraft.registry.Registries.ITEM.getId(best)
            + " x" + bestN + " → 已换到主手（男中音只看热键栏 0~8，不换它就等于没材料）");
    }

    /** ★2.3.55：SlotUtil 用的物品栈名（日志用）。 */
    private static String held0(ItemStack s) {
        return net.minecraft.registry.Registries.ITEM.getId(s.getItem()).toString();
    }

    /**
     * ★② 节流进度日志——用来证明"垫高还在进行、没死"。
     * <p>由 {@link #stepPillarUp} 每 {@link #TAKEOFF_PILLAR_PROGRESS_TICKS} tick 调一次（同一句不刷屏）。
     * ★本方法**只读状态、只打日志**，不做任何判定、不改任何行为。
     */
    private void logPillarUpProgress(ClientPlayerEntity p, BlockPos hit, Object b) {
        String doing;
        if (BaritoneBridge.isCalculating(b)) {
            doing = "男中音正在算垫高路径";
        } else if (BaritoneBridge.isBusy(b)) {
            doing = "男中音正在执行垫高（潜行/居中/起跳/放置都是它做的）";
        } else {
            doing = "等男中音（已重发目标 " + pillarUpReissues + " 次；不忙且人未升高 " + pillarUpIdle + " tick）";
        }
        System.out.println("[古城飞行][垫高] 进行中：当前 y=" + p.getBlockY() + "（本轮已垫 " + pillarUpCount
            + " 格、到过最高 y=" + pillarUpMaxY + "），判线仍被 " + fmt(hit) + " 挡住；" + doing
            + "；累计 " + pillarUpTimer + " tick");
    }


    /**
     * ② 放弃垫高（★2.3.52：现在只有两种，**都不是限时**）：
     * {@link #GIVEUP_NO_PATH 男中音给不出垫高路径}（它自己不忙、人也没升高，重发目标若干次仍如此）、
     * {@link #GIVEUP_NO_BARITONE 没装男中音}（垫高只能由它做）。
     * <p>日志必须写清是**哪一种**、当前 y 是多少、**本轮已垫几格**、**判线被哪个坐标挡住**，
     * 随后交回既有逻辑（改道空旷起飞点 / 就地疏通 / 原地起飞兜底），绝不在这里卡死。
     * <p>★2.3.45：这里不再有"垫到 N 格上限""总超时"这类我自己加的绝对限制。
     * <p>★2.3.46：也不再有"按 tick / 按次数"的放弃条件（无进展 200 tick、单格挖 100 tick、
     * 起跳等 40 tick、换手等 10 tick、同格放 3 次 —— 全部删掉）。
     * <p>★2.3.52：这里额外**撤掉交给男中音的"脚上一格"目标**，并保持攻击/跳跃键松开状态
     * （新实现一个键都不按；这两行只是把旧实现可能留下的按键状态清干净）。
     */
    private void giveUpPillarUp(ClientPlayerEntity p, BlockPos hit, String category, String detail) {
        if (pillarUpGivenUp) return;
        pillarUpGivenUp = true;
        pillarUpActive = false;
        BaritoneBridge.cancel(BaritoneBridge.getPrimary());   // ★2.3.52：撤掉"脚上一格"目标，别让男中音接着垫
        if (mc.options.attackKey != null) mc.options.attackKey.setPressed(false);
        if (mc.options.jumpKey != null) mc.options.jumpKey.setPressed(false);
        System.out.println("[古城飞行][垫高] 放弃垫高：" + category + "（" + detail
            + "；当前 y=" + p.getBlockY() + "，本轮已垫 " + pillarUpCount + " 格、到过最高 y=" + pillarUpMaxY
            + "，累计 " + pillarUpTimer + " tick，判线被 " + fmt(hit) + " 挡住）"
            + " → 按既有逻辑继续（改道空旷起飞点 / 就地疏通 / 原地起飞兜底）");
    }

    /** ② 清空"垫高"的进行中状态（**不清** givenUp：放弃了就不再自动重来，免得"放弃→复位→再垫"来回打转）。 */
    private void resetPillarUpProgress() {
        if (pillarUpActive) {
            // ★2.3.52：垫高是男中音在做的 —— 复位时必须把"脚上一格"目标撤掉，
            //   否则判线通了、人已经起飞，男中音还在原地想垫一格。
            BaritoneBridge.cancel(BaritoneBridge.getPrimary());
        }
        pillarUpActive = false;
        pillarUpCount = 0;
        pillarUpTimer = 0;
        pillarUpMaxY = 0;
        pillarUpGoalY = 0;
        pillarUpPosedY = Integer.MIN_VALUE;
        pillarUpIdle = 0;
        pillarUpReissues = 0;
        pillarUpBusyTicks = 0;      // ★2.3.91・B
    }

    /** ② 新一轮起飞：连"已放弃"一起清掉（换城 / 刚上挖到地表进 TAKEOFF 时调用）。 */
    private void resetPillarUpAll() {
        resetPillarUpProgress();
        pillarUpGivenUp = false;
    }

    /** 清空整套「起飞判线」状态（照抄自动宝库 resetTakeoffRunwayState）。 */
    private void resetTakeoffRunwayState() {
        takeoffSpot = null;
        takeoffSpotTicks = 0;
        takeoffSpotStall = 0;
        takeoffSpotLastPos = null;
        takeoffLineBreaks = 0;
        takeoffLineBreakTarget = null;
        takeoffRayWarned = false;
        resetPillarUpProgress();          // ★② 垫高的进行中状态一并复位（givenUp 保留，见方法注释）
    }

    /** 上挖/寻路的残留状态（切阶段时清）。 */
    private void releaseBaritoneState() {
        digStuck = 0;
        digLastPos = null;
        lastDigGoal = null;
    }

    /** 玩家所在位置周围 3 圈的地表最低高度（照抄自动宝库 surfaceYMinAround，跳过被挖低的中心列）。 */
    private int surfaceYMinAround(int x, int z) {
        if (mc.world == null) return 64;
        int min = Integer.MAX_VALUE;
        final int RING = 3;
        for (int dx = -RING; dx <= RING; dx++) {
            for (int dz = -RING; dz <= RING; dz++) {
                if (dx == 0 && dz == 0) continue;
                int h = mc.world.getTopY(Heightmap.Type.WORLD_SURFACE, x + dx, z + dz);
                if (h < min) min = h;
            }
        }
        return min == Integer.MAX_VALUE ? 64 : min;
    }

    /**
     * 起飞所需的头顶净空判定（照抄自动宝库 hasHeadroom）：
     * ① 头顶 {@link #HEADROOM} 格必须都是空气（防撞顶/张不开鞘翅）；
     * ② HEADROOM 之上再向上找第一个实心方块，它<b>上方还必须全空</b>（真露天）——
     *    否则说明人还在竖井/建筑/山体内部，不能起飞。
     */
    private boolean hasHeadroom(ClientPlayerEntity p) {
        if (mc.world == null) return true;
        BlockPos base = p.getBlockPos();
        int top = base.getY() + 64;
        // ★2.3.91・A：**流体不算遮挡**。旧写法要求头上 3 格全是 `isAir()` ⇒ 只要人在水里/水面
        //   `hasHeadroom` 恒 false ⇒ DIG_UP 的出口永远不成立（现场：水面那 77 次重发 + 在水面
        //   `已上挖到地表(y=62.1)` 之后立刻起飞失败）。水是"可穿过"的，不该当顶板。
        for (int i = 1; i <= HEADROOM; i++) {
            BlockPos at = base.add(0, i, 0);
            if (at.getY() > top) break;
            if (!isPassableOrAir(at)) return false;
        }
        int firstSolid = -1;
        for (int i = HEADROOM + 1; ; i++) {
            BlockPos at = base.add(0, i, 0);
            if (at.getY() > top) break;
            if (!isPassableOrAir(at)) { firstSolid = i; break; }
        }
        if (firstSolid == -1) return true;               // 头顶到扫描上限全空 → 真露天
        for (int i = firstSolid + 1; ; i++) {
            BlockPos at = base.add(0, i, 0);
            if (at.getY() > top) break;
            if (!isPassableOrAir(at)) return false;      // 上方还有方块 → 仍在内部
        }
        return true;
    }

    /** ★2.3.91・A：空气或流体（水/熔岩）都算"不挡路"——用来判头顶净空。 */
    private boolean isPassableOrAir(BlockPos at) {
        if (mc.world == null) return true;
        BlockState st = mc.world.getBlockState(at);
        return st.isAir() || !st.getFluidState().isEmpty();
    }


    // ================= 进入古城：ElytraFlight 飞抵并着陆 → Baritone 竖井 =================

    /**
     * ★2.3.0（用户："城外整段换了"）：<b>城外飞行整段 = 自动宝库那一只 {@link ElytraFlight}</b>。
     *
     * <p>调用方式与 {@code AutoVaultRunner} 完全一致：
     * {@code flight.tick(client, 目标x, 目标z, 目标列地表y, 巡航高度)}。
     * 这一次调用内部就把「没滑翔就先起飞 → 高度带(315~500)巡航 → 到目标附近俯冲 → 临地 flare
     * 无伤落地」全做完，返回 {@code true} = 已经落在目标上。
     *
     * <p><b>地表高度怎么取</b>：只在目标区块已加载时读 {@code getTopY}；没加载就传 0 ——
     * ElytraFlight 自己会判「surfaceY 明显异常」（{@code <=1}）并改用"向下真实扫描"的
     * {@code groundDistBelow} 做下坠/flare 判据。这样不会再出现老写法的
     * "未加载区块 getTopY 返回世界底部(-64) → 目标比人低 129 格 → 一直往地里扎"。
     */
    private void doEnterFly() {
        ClientPlayerEntity p = mc.player;
        // ★2.6.111：入城落地段已交给「开箱测试」→ 本相位只驱动它，绝不再 tick ElytraFlight
        //   （因此旧俯冲/抬头制动/落地水的入口在这个流程里根本不会被走到）。
        if (entryLandingHandedOff) {
            driveEntryLanding(p);
            return;
        }
        // ★2.3.106（用户 2026-09-30："落地之后这么还弹出无法展开鞘翅？落地了要展开鞘翅做什么？"）：
        //   现场（`latest.log` 09:45:55 → 09:46:01）：
        //     `飞往古城 -522768,0,-140336：剩余 0 格，当前 (-522767.4,94.8,-140335.5) 滑翔=true`
        //     → 6 秒后 `滑翔中断后无法重新张开鞘翅`
        //   即：**人已经到目标正上方/落在目标上**，滑翔一中断，我这条 `!isGliding()` 分支就又把
        //   `ElytraTakeoff` 武装起来重张鞘翅，试满 200 tick 后报"无法重新张开鞘翅" —— 落地了当然张不开。
        //   正确处置：**脚踩实地面 + 已经在目标列附近 → 就是"已落地"**，直接按落地的出口进下挖，
        //   一个字都不提鞘翅（"落地即交接"）。
        //   判据里的 8 格是**我定的**：够覆盖落点横向偏差，又不会把"掉在半路"当成已到达。
        if (!p.isGliding()) {
            double hz = Math.hypot(p.getX() - (currentCity.getX() + 0.5), p.getZ() - (currentCity.getZ() + 0.5));
            if (p.isOnGround() && hz <= AT_TARGET_ON_GROUND_RADIUS) {
                flight.releaseKeys(mc);
                waitTicks = 0;
                enterDigChestDone = false;      // ★2.3.40 ⑤：与"飞到并落地"同一条出口
                enterDigChestTries = 0;
                phase = Phase.ENTER_DIG;
                System.out.println("[古城飞行] 滑翔中断但人已落在目标上（距目标列 "
                    + String.format("%.1f", hz) + " 格 ≤ " + (int) AT_TARGET_ON_GROUND_RADIUS
                    + "，y=" + String.format("%.1f", p.getY()) + "）→ **不再张鞘翅**，直接进入下挖（落地即交接）");
                return;
            }
            // ★2.3.17：滑翔标志中途被打回时，**不要**让自动宝库那只用裸 START 去重张
            //   （服务器上那条一次都张不开，还会每 tick 刷屏 + 每 tick 重试），统一交回 ElytraTakeoff。
            if (!takeoff.isArmed()) armTakeoff();
            ElytraTakeoff.State st = takeoff.tick(p);
            if (st == ElytraTakeoff.State.NO_ELYTRA) {
                enterRecover("滑翔中断且身上没有鞘翅 → 尝试恢复");
                return;
            }
            waitTicks++;
            if (waitTicks > 200) {
                enterRecover("滑翔中断后无法重新张开鞘翅"
                    + (takeoff.failReason().isEmpty() ? "" : "（" + takeoff.failReason() + "）"));
            }
            return;
        }
        takeoff.disarm(mc.player);
        int cx = currentCity.getX(), cz = currentCity.getZ();
        boolean loaded = mc.world.isChunkLoaded(cx >> 4, cz >> 4);
        int surfaceY = loaded ? mc.world.getTopY(Heightmap.Type.MOTION_BLOCKING, cx, cz) : 0;
        boolean landed = flight.tick(mc, cx + 0.5, cz + 0.5, surfaceY, CRUISE_ALTITUDE);
        // ★2.6.112：先让 ElytraFlight 按**原来的降落代码**俯冲 + 抬头制动；
        //   离**最终目标竖井列顶端**约 20 格时才切「开箱测试」的城内鞘翅平飞。
        //   竖井列若还没算出来，执行器先悬停等，算出来再平飞（见 driveEntryLanding）。
        BlockPos entryTop = flight.isLandingNow() ? entryLandingShaftTop(p) : null;
        int handoffClearance = entryTop == null ? Integer.MAX_VALUE
            : (int) Math.ceil(p.getY() - (entryTop.getY() + 1.0));
        if (!landed && flight.isLandingNow()
                && handoffClearance >= 0
                && handoffClearance <= ENTRY_LAND_HANDOFF_HEIGHT) {
            if (tryStartEntryLanding(p, entryTop)) return;
        }
        if (flight.consumeOceanAbort()) {
            // 目标落在水上（古城正常不会）→ 这次入城作废：换下一座城，**不**标记已探索
            System.out.println("[古城飞行] 古城 " + fmt(currentCity) + " 目标列是水（ElytraFlight 海洋中止）→ 跳过，换下一座城");
            flight.releaseKeys(mc);
            cityIndex++;
            phase = Phase.SELECT;
            return;
        }
        waitTicks++;
        if (landed) {
            flight.releaseKeys(mc);
            waitTicks = 0;
            // ★2.3.40 ⑤：进入入城下挖段 → 允许换上下界合金胸甲（每座城一次）
            enterDigChestDone = false;
            enterDigChestTries = 0;
            phase = Phase.ENTER_DIG;
            System.out.println("[古城飞行] 已落到古城地表（" + fmt(p.getBlockPos()) + "）→ 开始下挖竖井");
            return;
        }
        if (waitTicks % 200 == 0) {      // 每 10 秒一行进度，方便看它到底在干嘛
            double dist = Math.hypot(cx + 0.5 - p.getX(), cz + 0.5 - p.getZ());
            System.out.println(String.format(
                "[古城飞行] 飞往古城 %s：剩余 %.0f 格，当前 (%.1f,%.1f,%.1f) 滑翔=%b",
                fmt(currentCity), dist, p.getX(), p.getY(), p.getZ(), p.isGliding()));
        }
        if (waitTicks > ENTER_FLY_TIMEOUT) {
            // 飞不到（超时）→ 这次入城失败：换下一座城，**不**标记已探索（下次还会被选中重试）
            flight.releaseKeys(mc);
            System.out.println("[古城飞行] 飞往古城 " + fmt(currentCity) + " 超时（"
                + ENTER_FLY_TIMEOUT + " tick）→ 不标记已探索，换下一座城");
            cityIndex++;
            phase = Phase.SELECT;
        }
    }

    /**
     * ★2.6.112（用户原话："将原来的降落代码加回来……仍然抬头制动，但是在玩家距离地面20格左右的时候，
     * 进入平飞模式，此时应该已经计算出了竖井的位置，如果没有计算出，就停在空中直到计算出来，然后平飞过去。"）：
     * ElytraFlight 按原代码俯冲 + 抬头制动到离地约 20 格，这里把控制权交给「开箱测试」，
     * 用城内开箱/出城**同一条** A* + 航段走廊 + 鞘翅律，平飞到竖井列顶端方块正上方再落地。
     *
     * <p>目标列 = {@link #chooseSummitShaftColumn} 选出的**本城竖井列**（不是入口箱列；
     * 入口箱列不合格时它会选附近干净列）。竖井列还没算出来时，执行器先悬停等，算出来再平飞。
     *
     * <p>本城只接管一次（失败交回 ElytraFlight 原路兜底，绝不反复抢控制）。
     *
     * @return true = 已接管（本 tick 不要再 tick ElytraFlight）
     */
    private boolean tryStartEntryLanding(ClientPlayerEntity p, BlockPos top) {
        if (entryLandingAttempted) return false;
        if (chestQueue == null || chestQueue.isEmpty()) return false;
        ChestTest ex = executor();
        if (ex == null) return false;
        if (ex.isActive()) {
            System.out.println("[古城飞行] 入城落地段需要「开箱测试」执行器，但它正被你手动开着 → 不接管，继续原飞行");
            return false;
        }
        if (top == null) return false;
        int clearance = (int) Math.ceil(p.getY() - (top.getY() + 1.0));
        double horizontal = Math.hypot(p.getX() - (top.getX() + 0.5), p.getZ() - (top.getZ() + 0.5));
        entryLandingAttempted = true;
        entryLandingHandedOff = true;
        entryLandingTicks = 0;
        flight.releaseKeys(mc);
        takeoff.disarm(p);
        ex.startExternalEntryLanding(top);
        System.out.println("[古城飞行] 距最终竖井列顶端 " + clearance + " 格（≤ "
            + ENTRY_LAND_HANDOFF_HEIGHT + "，水平 " + String.format("%.1f", horizontal)
            + " 格）→ 入城落地段交给「开箱测试」：竖井列 " + top.getX() + "," + top.getZ()
            + " 顶端方块 " + fmt(top) + "（不再按当前脚下地形误判交接高度）");
        return true;
    }

    /**
     * ★2.6.112：取本城竖井列的顶端方块（必要时先调用 {@link #chooseSummitShaftColumn} 选址）。
     * 返回 null = 竖井列还没算出来 / 目标列区块未加载 → 调用方保持悬停，稍后重试。
     */
    private BlockPos entryLandingShaftTop(ClientPlayerEntity p) {
        if (p == null || chestQueue == null || chestQueue.isEmpty()) return null;
        BlockPos first = chestQueue.get(0);
        // 男中音竖井：下挖目标就是入口箱这一列，落点也取这一列的顶端方块。
        if (!isVerticalDigMode()) {
            return columnTopBlock(first.getX(), first.getZ());
        }
        // 垂直下挖：竖井列由 chooseSummitShaftColumn 选（入口箱列不合格时会选附近干净列），
        // 落地必须落在**真正要挖的那一列**上，否则落地后还要横向挪。
        if (vertDigColumn == null) {
            chooseSummitShaftColumn(p, first, first.getY() + 1, true);
        }
        if (vertDigColumn == null) return null;
        return columnTopBlock(vertDigColumn.getX(), vertDigColumn.getZ());
    }

    /** ★2.6.112：驱动入城落地段；收工后按是否落地决定进下挖还是交回 ElytraFlight 兜底。 */
    private void driveEntryLanding(ClientPlayerEntity p) {
        ChestTest ex = executor();
        if (ex == null || !ex.isExternalSession()) {
            entryLandingHandedOff = false;
            entryLandingTicks = 0;
            flight.releaseKeys(mc);
            System.out.println("[古城飞行] 入城落地段执行器会话中断 → 回到 ElytraFlight 原路兜底");
            return;
        }
        ex.tickExternal();
        entryLandingTicks++;
        // ★2.6.112：竖井列还没算出来 → 执行器原地悬停；每 10 tick 重试一次选址。
        if (ex.isEntryWaiting() && entryLandingTicks % 10 == 1) {
            BlockPos top = entryLandingShaftTop(p);
            if (top != null) {
                ex.setEntryLandingTarget(top);
                System.out.println("[古城飞行] 入城落地段：竖井列已算出 → " + top.getX() + "," + top.getZ()
                    + " 顶端方块 " + fmt(top) + "，结束悬停，平飞过去");
            } else if (entryLandingTicks % 100 == 1) {
                System.out.println("[古城飞行] 入城落地段：还在等竖井列选址（已悬停 "
                    + entryLandingTicks + " tick）");
            }
        }
        if (ex.externalFinished()) {
            ex.stopExternal();
            entryLandingHandedOff = false;
            entryLandingTicks = 0;
            flight.releaseKeys(mc);
            if (p != null && p.isOnGround()) {
                waitTicks = 0;
                enterDigChestDone = false;      // 与"飞到并落地"同一条出口
                enterDigChestTries = 0;
                phase = Phase.ENTER_DIG;
                System.out.println("[古城飞行] 入城落地段收工：人已落地 " + fmt(p.getBlockPos())
                    + " → 开始下挖竖井（本段全程未使用俯冲/落地水）");
            } else {
                // ★2.6.139（实跑 21:07:12 铁证：落地段已经"落到 B 上方"收工了，这里却因为 isOnGround=false
                //   判"未落地"→ 交回 ElytraFlight → 又发 START_FALL_FLYING 弹出去 → 再掉下来 → 反复）：
                //   **只要人站在竖井列顶端那一格上方（水平偏 ≤2.5、脚高与目标差 ≤2 格），就算落地成功**，
                //   不再要求 onGround（A→C→D→B 走完时人本来就悬在方块上方 0.4 格）。
                BlockPos top = entryLandingShaftTop(p);
                double hz = (p == null || top == null) ? 99
                    : Math.hypot(p.getX() - (top.getX() + 0.5), p.getZ() - (top.getZ() + 0.5));
                double targetFootY = top == null ? Double.NaN : top.getY() + 1.0;
                boolean atTop = p != null && top != null && hz <= 2.5
                    && p.getY() >= targetFootY - 0.15
                    && p.getY() <= targetFootY + 1.25;
                if (atTop) {
                    waitTicks = 0;
                    enterDigChestDone = false;
                    enterDigChestTries = 0;
                    phase = Phase.ENTER_DIG;
                    System.out.println("[古城飞行] 入城落地段收工：人已在竖井列顶端 " + fmt(p.getBlockPos())
                        + "（水平偏 " + String.format("%.2f", hz) + " 格）→ 开始下挖竖井（不再交回 ElytraFlight）");
                } else {
                    System.out.println("[古城飞行] 入城落地段收工但人未落地（y="
                        + (p == null ? "?" : String.format("%.1f", p.getY()))
                        + "）→ 回到 ElytraFlight 原路兜底（本城不再接管）");
                }
            }
            return;
        }
        if (entryLandingTicks > ENTRY_LAND_TIMEOUT) {
            ex.stopExternal();
            System.out.println("[古城飞行] 入城落地段超时（" + ENTRY_LAND_TIMEOUT
                + " tick）→ 收飞，进入恢复相位尝试重新张鞘翅 / 重新接管起飞");
            enterRecover("入城落地段超时（" + ENTRY_LAND_TIMEOUT + " tick）");
        }
    }

    /**
     * Baritone 下挖竖井：挖到首箱正上方（箱顶），玩家落到那里之后**把控制权交给「开箱测试」**。
     *
     * <p>★2.3.0/2.3.1：
     * <ul>
     *   <li>本模块只做"入城"这一件事（竖井是「开箱测试」的相位机里没有的动作）；到了之后不再自己开箱/破箱。</li>
     *   <li><b>★2.3.1（用户要求）</b>：每 tick 检查"玩家与入口箱之间**竖直无阻挡**"——
     *       一旦挖穿（或本来就有通路），立刻停止下挖，把入口箱交给执行器，由它用
     *       <b>鞘翅控制的下降</b>把人送下去（与入口箱只差 3 格时转成和后续箱子一样的竖直自由落体）。</li>
     * </ul>
     */
    /**
     * ★2.6.189（用户 2026-10-29 原话）："补给过程可以换进背包，但是补给完要还原物品栏：
     * 烟花，胸甲，食物，镐子，铲子，剑，末影箱，水桶，斧头（如果有），锄头（如果有）。"
     *
     * <p>做法：每 tick 只发一发 {@code clickSlot SWAP}（源槽 → 空闲快捷栏），把"关键物品但不在快捷栏"的
     * 东西补回去；最多 10 秒，超时打一行放弃（不卡死）。已在快捷栏的同类不动。
     *
     * @return true = 还在还原（调用方本拍不挖）
     */
    private boolean tickHotbarFix(ClientPlayerEntity p) {
        if (!hotbarFixPending) return false;
        if (mc.interactionManager == null || !fuyi.modid.supply.SlotUtil.clicksReady(mc, p)) return true;
        if (++hotbarFixTicks > 200) {
            hotbarFixPending = false;
            System.out.println("[古城飞行][补给还原] 快捷栏还原超时（可能背包挤满）→ 放弃，继续下挖");
            return false;
        }
        for (int i = 9; i < 36; i++) {
            var s = p.getInventory().getStack(i);
            if (s.isEmpty() || !isHotbarEssential(s)) continue;
            boolean already = false;
            for (int k = 0; k < 9; k++) {
                var h = p.getInventory().getStack(k);
                if (!h.isEmpty() && h.getItem() == s.getItem()) { already = true; break; }
            }
            if (already) continue;
            int hb = -1;
            for (int k = 0; k < 9; k++) {
                if (p.getInventory().getStack(k).isEmpty()) { hb = k; break; }
            }
            if (hb < 0) continue;                     // 快捷栏没空格：留给下一轮（不硬挤）
            mc.interactionManager.clickSlot(p.playerScreenHandler.syncId,
                fuyi.modid.supply.SlotUtil.screenSlot(i), hb,
                net.minecraft.screen.slot.SlotActionType.SWAP, p);
            System.out.println("[古城飞行][补给还原] 快捷栏补回 " + s.getItem() + "（背包槽" + i
                + " → 快捷栏 " + hb + "）");
            return true;
        }
        hotbarFixPending = false;
        System.out.println("[古城飞行][补给还原] 快捷栏已还原（烟花/胸甲/食物/镐/铲/剑/末影箱/水桶/斧/锄）");
        return false;
    }

    /** ★2.6.189：这些物品必须能在快捷栏里直接拿到（补给后还原）。 */
    private static boolean isHotbarEssential(net.minecraft.item.ItemStack s) {
        var it = s.getItem();
        if (it == Items.FIREWORK_ROCKET || it == Items.NETHERITE_CHESTPLATE || it == Items.ELYTRA
                || it == Items.ENDER_CHEST || it == Items.WATER_BUCKET) {
            return true;
        }
        if (s.contains(net.minecraft.component.DataComponentTypes.FOOD)) return true;   // 食物
        // 1.21.5+ 起工具/武器是数据驱动组件，没有 PickaxeItem 这些类了：
        //   TOOL = 镐/铲/斧/锄（以及剪刀等），WEAPON = 剑/斧。按组件判最稳。
        return s.contains(net.minecraft.component.DataComponentTypes.TOOL)      // 镐/铲/斧/锄
            || s.contains(net.minecraft.component.DataComponentTypes.WEAPON);  // 剑
    }

    private void doEnterDig() {
        ClientPlayerEntity p = mc.player;
        if (p == null) return;
        // ★2.6.189（用户 2026-10-29："补给之后物品必须还原到快捷栏：烟花、胸甲、食物、镐子、铲子、剑、
        //   末影箱、水桶、斧头（有的话）、锄头（有的话）"）：补给完先把关键物品补回快捷栏，再继续挖。
        if (tickHotbarFix(p)) { releaseMoveKeys(); return; }
        // ★2.3.40 ⑤（用户："出城下落之后，开始下挖阶段就换上胸甲，直到进古城开始搜箱。"）
        //   下挖段一开始就把下界合金胸甲换上（换装是网络事务，靠每 tick 推进；成功/失败都打日志）。
        // ★2.3.41 ④：进入本相位（Phase.ENTER_DIG 开始）时「自动吃 / 杀戮光环」会被**开启** ——
        //   统一由 onTick 的相位变化钩子 syncCometModulesOnPhase() 处理（不在这里再写一次，避免两处各开一次）。
        // ★2.6.55（撤回）：2.6.55 我误把这一段连同 equipChestplateForEnterDig 整个删了 ——
        //   用户 2026-10-13："我当然要换甲啊，我让你挖之前先换到挖掘工具，我说了一个字删了吗？"，
        //   换甲是用户明确要的、2.6.35 11 亲手裁定过的一套流程，不是"没触发入口的东西"，不许删。
        //   已按 D:\fuyi插件备份\fuyi开发版备份 里的原文逐字恢复（一字未改）。
        // ★2.6.172（用户 2026-10-27："为什么吃的时候会换甲？"）：**换甲挪到两道让位之后**。
        //   旧顺序是 换甲(3582) → 判进食(3589) → 判杀戮(3593)：换甲跑在"进食最高优先"之前，
        //   而它每次都要「切选中槽 + 发 PlayerInteractItemC2SPacket」，正好把 AutoEat 正在进行的
        //   32 tick 使用动作清零 → 自动吃被反复重起（日志 16:23:05/16:39:55/16:47:41 都是
        //   「★正在进食」与「[换槽] 换胸甲」同一秒）。换甲属于"挖掘"的准备动作，按优先级链
        //   （自动吃 > 杀戮光环 > 挖掘）必须排在两个让位判断之后。
        if (chestQueue == null || chestQueue.isEmpty()) { phase = Phase.DONE; return; }
        // ★2.6.194：两种下挖模式共用的竖井流体预检。竖井列（优先用已选定的，男中音模式
        //   还没有记录时就用入口箱的 X/Z）从目标箱顶层到当前脚底只要有流体，立刻放弃本城。
        BlockPos firstChestForFluid = chestQueue.get(0);
        BlockPos fluidShaftCol = enterShaftColumn;
        if (fluidShaftCol == null && !isVerticalDigMode()) {
            // 男中音模式没有单独记“选定竖井列”，它直接挖入口箱那一列；两种竖直下挖模式
            // 会先 chooseSummitShaftColumn 选一条干净列，预检放到 doEnterDigVertical 里做。
            fluidShaftCol = new BlockPos(firstChestForFluid.getX(), 0, firstChestForFluid.getZ());
        }
        if (fluidShaftCol != null && !flight.mlgWaterPlaced()
            && shaftColumnHasFluid(fluidShaftCol, firstChestForFluid.getY() + 1, p.getBlockY())) {
            abortCityForShaftFluid(fluidShaftCol, "下挖竖井列 " + fluidShaftCol.getX() + ","
                + fluidShaftCol.getZ() + " 从目标层 " + (firstChestForFluid.getY() + 1)
                + " 到当前脚底 " + p.getBlockY() + " 之间出现流体");
            return;
        }
        // ★2.3.116（用户 2026-09-30："我已经指出了你改错了降落代码，为什么不改回去？"）：
        //   **2.3.114 我加的这段"下挖段收掉滑翔"已按铁律 8 逐字删除** —— 那是我把"扭曲滑翔"读成
        //   入城降落造成的误改（他指的是城内逐个箱子那一段）。降落/入场这段回到 2.3.113 的样子：
        //   这里**不再**碰 `isGliding()`。
        // ★2.6.183（用户 2026-10-28 第四次："从空中落地之后还是不换甲，一次换甲都没有！"）：
        //   上面 2.6.177 的顺序还是错的 —— 换甲排在 `yieldForEating()` **之后**，而井里 AutoEat
        //   几乎每 tick 都在进食（日志 22:32:14 起「★正在进食…暂停换手」连刷），于是永远轮不到换甲；
        //   即使 22:32:15 起过一次「中转」，进食一起来就再也发不出右键，卡在中途。
        //   换甲是**一次性**动作（~1 秒），必须最先做；吃完再继续进食就行。
        equipChestplateForEnterDig();
        // ★2.3.100：进食最高优先 —— 人在吃饭就先别挖（照抄自动宝库 shouldYieldForEating，:1864）
        if (yieldForEating()) { releaseMoveKeys(); return; }
        // ★2.6.131（用户 2026-10-24 原话："自动吃的优先级高于自动杀戮的优先级高于挖掘，
        //   我说了多少遍了？！为什么还是只顾挖掘不杀戮！被僵尸堵在井里一直被打爆图腾你给我物资吗？"）：
        //   **下挖这一段让位给杀戮光环** —— 井里被围住时先打人再挖；打完了自动继续挖（KillAura 不接管移动）。
        if (yieldForKillAura("下挖")) { return; }
        // ★2.3.96（用户 2026-09-28 原话）："在垂直下挖的模式里，本来没有补给的阶段，那什么时候补给和装盒呢，
        //   在离开古城，前往下一个古城的时候，当玩家下挖进入 y0 以下，但是进入古城之前。也就是说在竖井的
        //   一个侧壁掏出 3×3×2 的空间，在这里面进行一样的自动补给。"
        //   → **补给触发点搬到"下挖"这半段**：脚底越过 y0、人还在竖井里（还没进古城）就地补给；
        //   两种下挖方式（男中音竖井 / 垂直下挖）都吃这一处；补完继续往下挖到入口箱。
        //   （出城那段的老触发点保留作兜底：本城已经补过时 canTrigger() 为假，不会重复补。）
        if (tickDescentSupply()) return;      // 补给进行中 / 刚结束 → 本 tick 不推进下挖
        // ★2.6.89（用户 2026-10-20 原话："下挖当然要先走回竖井，不然我反馈给你做什么？"）：
        //   补给结束时人在**侧壁房间**里、不在竖井列上；直接恢复下挖，男中音就从房间正中往下挖再横切
        //   拐弯（2.6.88 实跑取证：竖井格 -478052 那一列，人停在房间正中 -478050 那一列）。
        //   所以补完先做**唯一**一步额外动作 —— 走回竖井列，站上那一格才放行下挖。
        if (returnToShaftBeforeDig(p)) return;
        // ★2.3.94：选了「垂直下挖(照抄自动宝库)」→ 走 doEnterDigVertical()（只破脚下方块、视角恒定朝下、
        //   零水平移动；下挖锁定的方块 = 入口箱那一列）。默认仍是男中音竖井（现状）。
        //   ★2.3.95：不再有"半途改回男中音竖井"这条路（原来那个 vertDigGivenUp 兜底是我自己发明的，已删）。
        if (isVerticalDigMode()) {
            doEnterDigVertical();
            return;
        }
        BlockPos first = chestQueue.get(0);
        int targetY = first.getY() + 1;     // 箱顶（空气层），不挖箱子本身
        // ★2.3.118（用户 2026-09-30："我就是在垂直下挖下挖时后…你二擅自给我的指令加条件，擅自更改"）：
        //   **2.3.117 我对"男中音竖井"这一路的改动已按铁律 8 逐字回退** —— 他说的是**垂直下挖**那一路，
        //   我却把男中音那一路的竖井列也换成了"山顶选址"（他没让改）。这里回到 2.3.116 的样子：
        //   男中音的目标仍是**入口箱那一列**（男中音自己会挖穿顶板直达目标层）。
        BlockPos goal = new BlockPos(first.getX(), targetY, first.getZ());
        // ★2.3.91・新模式②：把"我要下挖的这一列"记下来 —— 出城选「顺着竖井返回地面」时用它。
        // ★2.6.60（用户："每次进入新城市，都记录新的竖井的不就行了？"）：选定本城这一列时，
        //   把上一座城记下的出城拐点扔掉，本城第一程重新记 —— 否则换城后会拿着上一座城的拐点当终点。
        ChestTest preCity = executor();
        if (preCity != null) preCity.clearEntryExitCorner();
        enterShaftColumn = new BlockPos(first.getX(), targetY, first.getZ());
        Object b = BaritoneBridge.getPrimary();
        if (b == null) {
            hudError("未安装 Baritone，无法下挖竖井，停止");
            phase = Phase.DONE;
            return;
        }
        // ★2.3.1：玩家 ↔ 入口箱 竖直无阻挡 → 不挖了，交给执行器"空中进入"（鞘翅下降 → 差 3 格竖直落体）
        if (verticalLineClearTo(first)) {
            BaritoneBridge.cancel(b);
            lastDigGoal = null;
            waitTicks = 0;
            airEntry = true;
            phase = Phase.LOOTING;
            System.out.println("[古城飞行] 与入口箱 " + fmt(first) + " 之间竖直无阻挡（人 y="
                + (int) mc.player.getY() + "，箱顶 y=" + (first.getY() + 1) + "，高差 "
                + (int) (mc.player.getY() - (first.getY() + 1)) + " 格）→ 停止下挖，交给「开箱测试」从空中用鞘翅下降");
            return;
        }
        if (!goal.equals(lastDigGoal)) {
            BaritoneBridge.pathTo(b, goal);
            lastDigGoal = goal;
            System.out.println("[古城飞行] 下挖竖井到 " + goal);
        } else if (!BaritoneBridge.isPathing(b)) {
            BaritoneBridge.pathTo(b, goal);
        }
        if (mc.player.getBlockY() <= targetY + 1) {
            BaritoneBridge.cancel(b);
            lastDigGoal = null;
            waitTicks = 0;
            phase = Phase.LOOTING;          // ★2.0.241：入城后交给「开箱测试」的城内执行器
            System.out.println("[古城飞行] 已入城，城内一切交给「开箱测试」的相位机");
            return;
        }
        waitTicks++;
        // ★2.3.50（用户 2026-09-26："下挖一百秒超时，超时了之后干嘛呢？……你既不在超时后设置一个其他的
        //   方案能够保证解决，只是卡着不动，有点搞笑"）：**删掉原来的 `waitTicks > 2000`（100 秒）兜底**。
        //   它超时后只做一件事 —— "就地交给开箱测试"，可人还在半路：2026-09-26 13:28 实测从 y=125 只挖到
        //   y=90（箱子在 y≈-48），交接后 20 个目标全部因"要穿 138 格实心岩"在 1 秒内判死、一步没飞。
        //   正确逻辑 = **一直挖到真到达才交接**（到达判据就在上面：`mc.player.getBlockY() <= targetY + 1`）。
        //   没有限时就必须能看出它没死 → 每 100 tick 一行进度（与 2.3.46 垫高那条同一口径）。
        if (waitTicks % 100 == 0) {
            System.out.println("[古城飞行] 下挖竖井进行中：y=" + (int) mc.player.getY()
                + " → 目标 y=" + targetY + "（还差 " + (int) (mc.player.getY() - targetY)
                + " 格），男中音寻路中=" + BaritoneBridge.isPathing(b));
        }
    }

    // ================= ★2.3.96：下挖途中的 y0 补给（用户 2026-09-28 指定的新触发点）=================
    /**
     * <b>用户 2026-09-28 原话</b>："在垂直下挖的模式里，本来没有补给的阶段，那什么时候补给和装盒呢，
     * 在离开古城，前往下一个古城的时候，当玩家下挖进入 y0 以下，但是进入古城之前。也就是说在竖井的一个
     * 侧壁掏出 3×3×2 的空间，在这里面进行一样的自动补给。"
     *
     * <p>所以补给挂在**下挖**这半段：脚底越过 {@link CitySupplyRunner#TRIGGER_Y}（=0）→ 人还在竖井里、
     * 尚未进入古城 → 中断下挖、就地掏 3×3×2（侧壁，密闭性由 {@code CitySupplyRunner.roomSealed} 把关）
     * 走与出城段**同一套**补给流程 → 补完继续往下挖到入口箱。
     *
     * <p>与出城段那处老触发点的关系：本城只要补过一次，{@link CitySupplyRunner#canTrigger()} 就为假
     * ⇒ 出城段不会再补第二遍（那座城的补给状态在 {@code onEnumerationDone} 选到这座城时复位一次）。
     *
     * @return true = 本 tick 归补给（调用方必须直接返回、不要推进下挖）
     */
    private boolean tickDescentSupply() {
        ClientPlayerEntity p = mc.player;
        if (p == null) return false;
        // ① 补给进行中 → 每 tick 推进；结束时撤掉可能残留的寻路，让下挖重新发目标
        if (citySupply.isRunning()) {
            citySupply.tick(mc);
            if (citySupply.isRunning()) return true;
            BaritoneBridge.cancel(BaritoneBridge.getPrimary());
            lastDigGoal = null;
            // ★2.6.260：补给结束只认结构化结果。操作失败/地形失败绝不能再因为
            // lastRoundFailed() 的旧文字匹配而关闭整个古城飞行。
            boolean supplyFailureDescribed = false;
            if (citySupply.lastRoundFailed()) {
                String why = citySupply.lastReason();
                if (citySupply.isStockShort() && !citySupply.isOpFailure()) {
                    suspendRun("y0 补给失败（末影箱内确实缺货）：" + why, true);
                    return true;
                }
                System.out.println("[古城飞行][y0补给] 本轮未完成（" + why + "）→ 不是可确认的真缺货，"
                    + "**不关闭功能**，继续下挖（当前 y=" + p.getBlockY() + "）");
                note("§e[fuyi] y0 补给未完成（%s）→ 不关功能，继续", why);
                supplyFailureDescribed = true;
            }
            vertDigStarted = false;            // 垂直下挖：补给后重新就位（人此刻在侧壁房间里）
            // ★2.6.256（用户 2026-11-05 裁定）：**只有"末影箱里真的缺少这种物资"才关功能。**
            //   操作失败（放置潜影盒放不上去/开盒失败/搬运未生效）只记一笔、继续跑；
            //   CitySupplyPack 那边已经做了"检查修复 → 重试（最多 3 次）"，同一位置不会原地死放。
            // ★2.6.257（用户 2026-11-05）：**先看操作失败，再看缺货。**
            //   上一版两个标记同时为真时先看 stockShort，于是"开不了屏（操作失败）"被当成"真缺货"关功能。
            if (!supplyFailureDescribed && citySupply.isOpFailure()) {
                System.out.println("[古城飞行][y0补给] 本轮出现过取物**操作失败**（放置/开盒/搬运），"
                    + "**不是缺物资 → 不关闭功能**，继续下挖（下一座城再补；当前 y=" + p.getBlockY() + "）");
                note("§e[fuyi] y0 补给有操作失败 → 不关功能，继续");
            } else if (!supplyFailureDescribed && citySupply.isStockShort()) {
                // ★2.6.259（用户 2026-11-05 裁定）：**补给失败不关功能，只"中断"。**
                //   中断后按「继续被中断的运行」→ 走回竖井列并继续下挖。
                suspendRun("y0 补给失败（末影箱内确实缺货）", true);
                return true;
            }
            // ★2.6.184（用户 2026-10-28："为什么补给完不从鞘翅换回胸甲！补给完还在下挖过程吧？
            //   被爬行者炸掉一条命！"）：补给一圈里玩家要飞上 y0、再飞回来，胸槽早就被换成了鞘翅；
            //   而 `enterDigChestDone` 早在本城第一次下挖时就被置 true ⇒ 换甲逻辑直接跳过，
            //   重开下挖时一直穿着鞘翅（脆皮）。这里**清掉结论**，让下挖段重新换回胸甲。
            enterDigChestDone = false;
            // ★2.6.189：补给完还要把关键物品**还原到快捷栏**（用户 2026-10-29 的要求）。
            hotbarFixPending = true;
            hotbarFixTicks = 0;
            waitTicks = 0;
            // ★2.6.89（用户 2026-10-20："下挖当然要先走回竖井"）：记下"要先走回竖井列" ——
            //   补给房间开在竖井侧壁，此刻人在房间里、不在竖井列上（见 {@link #descentReturnColumn}）。
            BlockPos shaftCol = citySupply.shaftColumn();
            if (shaftCol != null) {
                descentReturnColumn = new BlockPos(shaftCol.getX(), p.getBlockY(), shaftCol.getZ());
                returnShaftTicks = 0;
                System.out.println("[古城飞行][y0补给] 补给结束 → 先走回竖井列 " + descentReturnColumn.getX()
                    + "," + descentReturnColumn.getZ() + "（人此刻在 " + p.getBlockX() + "," + p.getBlockZ()
                    + "，房间在侧壁、不在竖井列上）再恢复下挖");
            }
            System.out.println("[古城飞行][y0补给] 下挖途中的补给结束（成功）→ 继续下挖到入口箱（当前 y="
                + p.getBlockY() + "）");
            return true;
        }
        // ② 本城还没补过 + 人已越过 y0（还在竖井里、没进城）
        if (!citySupply.canTrigger()) return false;
        if (p.getBlockY() >= CitySupplyRunner.TRIGGER_Y) return false;
        if (!y0SupplyEnabled.get()) {
            if (!y0SupplyOffAnnounced) {
                y0SupplyOffAnnounced = true;
                System.out.println("[古城飞行][y0补给] 设置里「y0 自动补给」已关闭 → 下挖途中不补给，直接挖到入口箱");
                note("§7[fuyi] 「y0 自动补给」关着：下挖途中不补给（本城）");
            }
            return false;
        }
        // ★2.3.102（用户 2026-09-30："我给了这么一大段范围，0到-51之间，整整51格，你找不出三格可以补给点地方吗？
        //   还是根本就没有找？"）：**逐层找**。原来只在越过 y0 的那一层（y=-1）试 4 方向 × 3 偏移 = 12 个候选，
        //   那一层不合适就直接放弃 —— 等于"根本没找"。现在 y=0 → -51 一共 51 层，每层静默探测一次
        //   （`probeAt`：只读校验"底面 9 格 + 可挖 + 走廊 + 六面密闭"，不挖、不打日志），
        //   哪一层探测到合格房间就在那一层立刻开挖补给；整段范围都没有才放弃（并且把层数写进日志）。
        int floorY = (chestQueue != null && !chestQueue.isEmpty())
            ? Math.min(SUPPLY_FLOOR_Y, chestQueue.get(0).getY() + 1)
            : SUPPLY_FLOOR_Y;
        if (p.getBlockY() < floorY) {
            if (!descentSupplyRangeGaveUp) {
                descentSupplyRangeGaveUp = true;
                System.out.println("[古城飞行][y0补给] 下挖已过 y=" + floorY + "（范围 "
                    + CitySupplyRunner.TRIGGER_Y + " → " + floorY + "，共 "
                    + (CitySupplyRunner.TRIGGER_Y - floorY) + " 层）都没探到合格房间"
                    + "（要求：底面 9 格完整 + 3×3×2 可挖 + 走廊可走 + 六面密闭）→ 本次不补给，直接挖到入口箱");
            }
            return false;
        }
        if (p.getBlockY() == floorY) {
            System.out.println("[古城飞行][y0补给] 正在逐层探测（当前 y=" + p.getBlockY() + "，底层 y=" + floorY
                + "）：每层试 4 方向 × 偏移 2/3/4 = 12 个候选，命中就开挖");
        }
        if (!citySupply.probeAt(mc, p.getBlockPos())) {
            return false;      // 这一层没有合格房间 → 继续下挖一层再探（这就是"51 格范围"的用法）
        }
        BaritoneBridge.cancel(BaritoneBridge.getPrimary());   // 中断下挖，把控制权交给补给
        // ★2.6.93（用户 2026-10-20）：「装盒」装的就是「开箱测试 → 拿取战利品」白名单里勾中的东西，
        //   不再另写一份「只装附魔金苹果」的清单；每轮补给开始时把当前勾选原样交给补给引擎。
        ChestTest lootSrc = executor();
        CitySupplyPack.setPackLootItems(lootSrc == null ? null : lootSrc.lootWhitelistItems());
        if (citySupply.tryStart(mc, "下挖到 y=" + p.getBlockY() + "（" + CitySupplyRunner.TRIGGER_Y + " → "
                + floorY + " 范围内逐层探测到的合格层，进入古城之前）")) {
            // ★2.3.128-B（用户 2026-09-30："为什么这么多次了还是补给完上挖，打印了还寻路"）：
            //   记下"这次补给是**下挖段**触发的" —— 补给结束/中止后必须**回到下挖**（继续往下挖到入口箱），
            //   绝不能被那份"交回出城上挖"的旧口径顶回地表（现场 20:21:25：补给中止 → `男中音上挖：goal=…挖到地表`）。
            supplyTriggeredFromDescent = true;
            System.out.println("[古城飞行][y0补给] ★下挖途中触发（脚底 y=" + p.getBlockY()
                + " < " + CitySupplyRunner.TRIGGER_Y + "，尚未进入古城）：在竖井侧壁掏 3×3×2 房间做同一套补给"
                + "（补给结束/中止后**回到下挖**，不上挖）");
            return true;
        }
        return false;   // 不能补给（tryStart 内部已打日志说明原因）→ 继续下挖
    }

    /**
     * ★2.6.89（用户 2026-10-20 原话："下挖当然要先走回竖井，不然我反馈给你做什么？"）：
     * 补给结束后、恢复下挖之前的**唯一**一步额外动作 —— 从竖井侧壁的补给房间走回竖井列
     * （{@link #descentReturnColumn}）。回到那一列（同一层）后本方法立即清零并放行，下挖原样继续。
     *
     * <p>走位用的是与下挖同一套男中音寻路（{@code BaritoneBridge.pathTo} + 等到达 + 没在寻路就重发），
     * **没有另造走位/下挖手法**；超时（{@link #RETURN_SHAFT_MAX_TICKS}，10 秒）没走到就放弃这一步、
     * 照旧恢复下挖，绝不卡死。
     *
     * @return true = 本 tick 归「走回竖井」，调用方直接返回、不要推进下挖
     */
    private boolean returnToShaftBeforeDig(ClientPlayerEntity p) {
        if (descentReturnColumn == null) return false;
        // 到达判据：与竖井列同 x/z（y 允许差 1 格 —— 房间地板与竖井脚下可能差一层）
        if (p.getBlockX() == descentReturnColumn.getX() && p.getBlockZ() == descentReturnColumn.getZ()
                && Math.abs(p.getBlockY() - descentReturnColumn.getY()) <= 1) {
            BaritoneBridge.cancel(BaritoneBridge.getPrimary());
            lastDigGoal = null;                // 让下面的下挖重新发一次目标
            waitTicks = 0;
            System.out.println("[古城飞行][y0补给] 已走回竖井列 " + descentReturnColumn.getX() + ","
                + descentReturnColumn.getZ() + "（人 y=" + p.getBlockY() + "）→ 恢复下挖");
            descentReturnColumn = null;
            returnShaftTicks = 0;
            return false;                      // 本 tick 放行：下面就是原样的下挖
        }
        if (++returnShaftTicks > RETURN_SHAFT_MAX_TICKS) {
            System.out.println("[古城飞行][y0补给] 走回竖井列超时（" + (RETURN_SHAFT_MAX_TICKS / 20)
                + " 秒）→ 放弃这一步，照旧恢复下挖（人在 " + p.getBlockX() + "," + p.getBlockZ()
                + "，目标列 " + descentReturnColumn.getX() + "," + descentReturnColumn.getZ() + "）");
            descentReturnColumn = null;
            returnShaftTicks = 0;
            lastDigGoal = null;
            return false;
        }
        Object b = BaritoneBridge.getPrimary();
        if (b == null) {                       // 没装男中音：这一步做不了 → 立刻放行（与下挖的兜底一致）
            descentReturnColumn = null;
            returnShaftTicks = 0;
            return false;
        }
        if (!descentReturnColumn.equals(lastDigGoal)) {
            BaritoneBridge.pathTo(b, descentReturnColumn);
            lastDigGoal = descentReturnColumn;
            returnShaftBest = Double.MAX_VALUE;
            returnShaftStuck = 0;
            System.out.println("[古城飞行][y0补给] 走回竖井列 " + descentReturnColumn.getX() + ","
                + descentReturnColumn.getZ() + "（人此刻 " + p.getBlockX() + "," + p.getBlockZ() + "）");
        } else if (!BaritoneBridge.isPathing(b)) {
            BaritoneBridge.pathTo(b, descentReturnColumn);
        }
        // ★2.6.251（用户 2026-11-04："补给完不回去下挖还需要我手动走过去"）：**男中音"以为在走、其实没动"时重新下发目标。**
        //   实跑日志 21:52:06 `pathTo` 已发、`isPathing` 一直是真，可人站在房间里一格没挪，
        //   直到用户手动走过去才打印"已走回竖井列"。旧代码只在 `!isPathing` 时重发 → 这种"挂了路但不动"永远救不回来。
        //   现在盯"到列心的距离有没有变小"，2 秒没靠近就 cancel + 重发一次。
        double dCol = Math.hypot(p.getX() - (descentReturnColumn.getX() + 0.5),
                                 p.getZ() - (descentReturnColumn.getZ() + 0.5));
        if (dCol < returnShaftBest - 0.05) {
            returnShaftBest = dCol;
            returnShaftStuck = 0;
        } else if (++returnShaftStuck > 40) {
            returnShaftStuck = 0;
            returnShaftBest = Double.MAX_VALUE;
            BaritoneBridge.cancel(b);
            BaritoneBridge.pathTo(b, descentReturnColumn);
            System.out.println("[古城飞行][y0补给] 走回竖井列：男中音 2 秒没靠近（还差 "
                + String.format("%.2f", dCol) + " 格）→ 撤销并重新下发目标");
        }
        return true;
    }

    /**
     * ★2.3.117（用户 2026-09-30："一个已经在山体里被记录的竖井，即使后面重新开启功能，也不从山顶重新挖，
     * 你这是什么意思"）：**下挖选址只有这一处实现**，男中音竖井与垂直下挖共用：
     * <ol>
     *   <li>落点列（人当前这一列）是否合格：整列干净（无流体/紫水晶母岩/强化深板岩/基岩…）、无树叶原木、
     *       **且从玩家脚底那一格往上到天顶全是空气**（`isColumnOpenToSky(p.getBlockY())` —— 旧代码用高度图的顶，
     *       落点上方有岩檐时会被高度图骗过去）；</li>
     *   <li>不合格 → 螺旋搜 `SHAFT_SEARCH_R(16)` 格内**地表最高**的那一列（= 山顶；同高取最近）；</li>
     *   <li>起点层 = **选定列自己的地表顶**（不是玩家的降落 y）→ `vertDigRoofY`，走位目标 = 那一列地表下 2 格；</li>
     *   <li>找不到合格列 → 交给执行器并返回 null（调用方必须直接 return）。</li>
     * </ol>
     * 结果缓存在 {@link #vertDigColumn}（换城时清空）—— 同一座城只选址一次。
     */
    private BlockPos chooseSummitShaftColumn(ClientPlayerEntity p, BlockPos first, int targetY) {
        return chooseSummitShaftColumn(p, first, targetY, false);
    }

    /**
     * ★2.6.112：{@code forEntryLanding=true} 时，选址失败**不**把相位交给执行器
     * （入城落地段本来就在执行器手里，交接会打乱降落），只返回 null 让调用方继续悬停重试。
     */
    private BlockPos chooseSummitShaftColumn(ClientPlayerEntity p, BlockPos first, int targetY,
                                             boolean forEntryLanding) {
        if (vertDigColumn != null) {
            return vertDigColumn;                       // 本城已选址完毕
        }
        // ★2.6.90（16:48:13–16:48:27 实跑铁证：竖井挖在"选区自己的列"(-476929,-133873)，
        //   入口箱在 (-476910,-50,-133916) —— 横着差 47 格。挖到 -48 就按"深度到了"收工，
        //   人站在深板岩里的 1×1 井底，最近的可挖方块在两格外 → 16 个箱子同一秒全判"去不了"，
        //   整座城空手出城；程序自己在出城时也打了"脚下是实心的方块（不在古城里）"）。
        //   本文件 2.3.91 那条口径一直是"目标列 = 入口箱的 (x,z)"，男中音那条路也是照这个口径挖的；
        //   这里按同一口径锚定：入口箱所在的那一格一定是空气（箱子在房间里），
        //   竖井落到它上方就**必然**在古城里，不会再出现"挖到实心岩里"。
        BlockPos anchor = new BlockPos(first.getX(), targetY, first.getZ());
        int floorY = targetY;                           // 下挖只到箱顶那一层
        // ★2.3.124（用户 2026-09-30："我让你改了吗？我让你改了吗！"）：
        //   **2.3.123 又是我未经指令改的 —— 已逐字回退到 2.3.122 的原样**（选址只在落点列不合格时才去搜）。
        //   2.3.123 那句注释里我写的"他的指令 = 每次都先查找干净列"同样是**我自己的解读**，不是他下的指令。
        // ★2.6.90：锚点改成入口箱列后，"上方到天顶全空"要按**这一列自己的地表**算（原来按玩家脚高算，
        //   人站在低处时会把高处的合格列误判成不合格）。
        int anchorSurf = surfaceYAtLocal(anchor.getX(), anchor.getZ());
        boolean anchorDirty = !isVertColumnClean(anchor.getX(), anchor.getZ(), floorY)
            || columnHasLeavesOrLogs(anchor.getX(), anchor.getZ(), floorY)
            || !isColumnOpenToSky(anchor.getX(), anchor.getZ(), anchorSurf - 1);
        if (anchorDirty) {
            BlockPos alt = findCleanVertColumn(anchor.getX(), anchor.getZ(), floorY,
                fuyi.modid.AutoVaultRunner.SHAFT_SEARCH_R);
            if (alt == null) {
                if (forEntryLanding) {
                    System.out.println("[古城飞行] 入城落地段：落点列(" + anchor.getX() + "," + anchor.getZ()
                        + ")不合格，且半径 " + fuyi.modid.AutoVaultRunner.SHAFT_SEARCH_R
                        + " 格内没有任何合格竖井列（干净 + 该列上方到天顶无方块）→ 保持悬停，稍后重试");
                    return null;
                }
                handOverToExecutorBecauseLocked("下挖前选址：落点列(" + anchor.getX() + "," + anchor.getZ()
                    + ")不合格，且半径 " + fuyi.modid.AutoVaultRunner.SHAFT_SEARCH_R
                    + " 格内没有任何合格竖井列（干净 + 该列上方到天顶无方块）");
                return null;
            }
            int dist = (int) Math.round(Math.hypot(alt.getX() - anchor.getX(), alt.getZ() - anchor.getZ()));
            anchor = new BlockPos(alt.getX(), floorY, alt.getZ());
            System.out.println("[古城飞行] 下挖选址：① 查找干净列 —— 入口箱列(" + first.getX() + ","
                + first.getZ() + ")不合格（脏 / 上方有遮挡）→ 找到合格竖井列 X=" + alt.getX() + " Z=" + alt.getZ()
                + "（离入口箱 " + dist + " 格，取合格候选里地表最高的一列）→ ② 走过去 → ③ 下挖");
        } else {
            System.out.println("[古城飞行] 下挖选址：① 查找干净列 —— 入口箱列 X=" + anchor.getX() + " Z="
                + anchor.getZ() + " 本身合格（整列干净、上方到天顶无方块）→ 就地即目标列（挖下去必然落在古城房间里）");
        }
        vertDigColumn = anchor;
        int colTopY = surfaceYAtLocal(anchor.getX(), anchor.getZ());
        vertDigRoofY = colTopY;
        System.out.println("[古城飞行] 下挖选址：起点 = 选定列(" + anchor.getX() + "," + anchor.getZ()
            + ") 自己的地表顶 y=" + colTopY + "（不是落点 y=" + p.getBlockY()
            + "）→ 走位目标 y=" + (colTopY - 2) + "；锁定层 = 入口箱 " + fmt(first) + " 的箱顶 y=" + targetY);
        return vertDigColumn;
    }

    // ================= ★2.3.91・新模式①：垂直下挖（照抄自动宝库，锁定的方块改成入口箱）=================
    /**
     * <b>用户 2026-09-28 原话</b>："将自动宝库的垂直下挖和顺着竖井返回地面增加进来作为可选择的模式，
     * 只不过更改下挖锁定的方块。" —— 本方法就是「垂直下挖」那一半。
     *
     * <p>照抄 {@code AutoVaultRunner.doDescendVertical}（DIG_MODE.MANUAL）的三条本体：
     * <ol>
     *   <li>先把人弄到目标列上（男中音走位；AutoVault 是 pathTo 到竖井顶端下方两格）；</li>
     *   <li>纯垂直破块：`cancelPathing` + 松开移动键 + **水平速度钉 0** +
     *       **视角恒定朝下**（`lookAtBlock(脚下一格)`）+ 每 tick `updateBlockBreakingProgress(脚下方块)`；</li>
     *   <li>到达「锁定的方块」那一层就停手，转室内/交接。</li>
     * </ol>
     *
     * <p><b>唯一改动 = 下挖锁定的方块</b>：自动宝库锁的是"第一个红陶瓦标记"
     * （{@code descendBaritoneGoal}），古城里没有红陶瓦 ⇒ 这里锁**入口箱**：
     * 目标列 = 入口箱的 (x,z)，停在**箱顶那一格**（{@code chest.y + 1}），绝不挖箱子本身。
     *
     * <p><b>★2.3.93（用户 2026-09-28 质问："我 2.3.91 没抄那段 —— 为什么不抄？又把我的指令当耳旁风吗？"）</b>：
     * 2.3.91/2.3.92 我只抄了"破块动作 + 回列"，把 {@code doDescendVertical} 里其余几段**擅自换成了
     * 我自己写的"改回男中音竖井"兜底** —— 违铁律 2（替换 = 完整照抄，不许只抄一半、不许混进我自己的东西）。
     * 本版逐条补齐，**每一条都注明出处行号**：
     * <ol>
     *   <li>{@code isStandingForDig}（AutoVaultRunner:3291）**就位门控**：脚下方块必须是
     *       非空气/非流体/实心（**树叶也算**）才允许破块，否则只等待；</li>
     *   <li>{@code brokeThisTick}（:602/:1671/:2797）**破块互斥锁**：每 tick 最多破一格；</li>
     *   <li>流体 / 紫水晶母岩：**开挖前**用 {@code findCleanShaftColumn}（:3431）+{@code isShaftColumnClean}（:3457）
     *       +{@code columnHasLeavesOrLogs}（:3487）+{@code isColumnClearAbove}（:3365）选干净列；
     *       ★2.3.95/2.3.97：**挖下去之后不再换列**（用户："中途换列你给我直飞上去撞死吗？"）——
     *       自动宝库的 {@code tryRelocateShaft} 判据本身就写着"仅已下挖 ≤2 格才可换列"；</li>
     *   <li>不可破方块（基岩/屏障/黑曜石）→ 照抄 {@code skipChamberNoChamber}（:4157）的**守卫语义**：
     *       "目标已锁定 → 不判死，直接按已知目标进室内流程" ⇒ 古城里就是**交给城内执行器**；</li>
     *   <li>超时 → 同样走上面那条守卫语义（照抄 {@code DIG_TIMEOUT*2}，:2799；不再用我自己定的 800）。</li>
     * </ol>
     */
    private boolean isVerticalDigMode() {
        DigDownMode mode = digDownMode.get();
        return mode == DigDownMode.VERTICAL || mode == DigDownMode.VERTICAL_NORMAL;
    }

    /** 只有显式选择「竖直下挖(发包挖掘)」才触碰 PacketMine。 */
    private boolean usesPacketMine() {
        return digDownMode.get() == DigDownMode.VERTICAL;
    }

    private String verticalDigDriverName() {
        return usesPacketMine() ? "PacketMine" : "BlockBreaker";
    }

    private int verticalDigElapsedTicks() {
        return usesPacketMine() ? vertDigPacketMine.ticks() : vertDigBreaker.ticks();
    }

    private void resetVerticalDigDrivers(boolean abortPacketMine) {
        if (abortPacketMine) {
            vertDigPacketMine.cancel(mc);
        } else {
            vertDigPacketMine.reset();
        }
        vertDigBreaker.reset();
    }

    private void doEnterDigVertical() {
        ClientPlayerEntity p = mc.player;
        if (p == null) return;
        if (!vertDigStarted) {
            // 离开当前竖井/补给/重新就位时，顺手清掉可能残留的 START 破块状态。
            resetVerticalDigDrivers(true);
        }
        // ★2.6.131（用户 2026-10-24：优先级 = 自动吃 > 杀戮光环 > 挖掘）：垂直下挖同样让位。
        if (yieldForEating()) { releaseMoveKeys(); return; }
        if (yieldForKillAura("垂直下挖")) { return; }
        BlockPos first = chestQueue.get(0);
        int targetY = first.getY() + 1;                       // ★ 锁定的方块 = 入口箱；停在箱顶空气层
        BlockPos col = new BlockPos(first.getX(), targetY, first.getZ());
        // ★2.3.117：选址整段搬到 {@link #chooseSummitShaftColumn}（男中音竖井与垂直下挖**共用一套**），
        //   这里只调用它；返回 null 表示附近没有合格列 → 交给执行器。
        if (vertDigColumn == null) {
            if (chooseSummitShaftColumn(p, first, targetY) == null) {
                return;      // 里面已经 handOver 并打过日志
            }
        }
        ChestTest vc = executor();
        if (vc != null) vc.clearEntryExitCorner();   // ★2.6.60：选定本城竖井列 → 上一座城的出城拐点作废，本城重新记
        enterShaftColumn = vertDigColumn;                     // 新模式②"顺着竖井返回地面"要用它
        BlockPos shaftCol = vertDigColumn;
        // ★2.6.194（用户 2026-10-29）：下挖竖井时只要这一列（从目标箱顶层到当前脚底）出现
        //   水/熔岩等流体，**立刻放弃本城**，不再收水/不再交给开箱执行器；直接沿当前竖井
        //   竖直起飞去下一座。自己刚放的落地水（mlgWaterPlaced）不算，交给原收水分支处理。
        if (!flight.mlgWaterPlaced() && shaftColumnHasFluid(shaftCol, targetY, p.getBlockY())) {
            abortCityForShaftFluid(shaftCol, "竖井列 " + shaftCol.getX() + "," + shaftCol.getZ()
                + " 从目标层 " + targetY + " 到当前脚底 " + p.getBlockY() + " 之间出现流体");
            return;
        }
        // 与男中音模式同一条交棒判据：这一列本来就通 → 交给执行器"空中进入"
        // ★2.6.176：**只有人已经落地/落水才允许空中交接**。旧代码一看到竖井列通就交接，
        //   人还在半空自由落体，本方法的 flight.descentMlgTick 立刻停摆 → 落地水只剩
        //   "破进洞穴、累计坠落 ≥4 格"那一段会触发；直井到底或脚下有石笋时水一次都放不出，
        //   直接砸地/卡在石笋上。现在下落途中继续每 tick 调 descentMlgTick，等真正落地再交接。
        if (verticalLineClearTo(first) && (p.isOnGround() || p.isTouchingWater())
                && !flight.mlgWaterPlaced()) {
            resetVerticalDigDrivers(true);
            BaritoneBridge.cancel(BaritoneBridge.getPrimary());
            lastDigGoal = null;
            waitTicks = 0;
            airEntry = true;
            phase = Phase.LOOTING;
            System.out.println("[古城飞行] 垂直下挖：与入口箱 " + fmt(first) + " 之间竖直无阻挡 → 直接交给「开箱测试」");
            return;
        }
        // 到底了：交接（与男中音模式同一个出口）
        // ★2.6.97：**必须等脚落地才交接**。10/20 19:16:25 实跑：竖井在 y=-35 破进古城顶，
        //   人一路自由落体，落地水在 -42.6 / -43.6 / -44.7 连试三次都因为「眼睛离地 >4.5 够不着」
        //   没放出去；就在够得着的前一 tick，本判据只看「脚已经过箱顶」就把相位切给「开箱测试」，
        //   落地水分支随之停摆 → 人从 -46 直接砸到 -49.6，水一次都没放成。
        //   改法只加两个条件：脚已落地、且没有待回收的落地水（放出去的水要先收回来再交接，
        //   否则一摊水留在城里、桶还是空的）。正常「挖到箱顶站着」的交接完全不受影响。
        if (p.getBlockY() <= targetY + 1 && (p.isOnGround() || p.isTouchingWater())
                && !flight.mlgWaterPlaced()) {
            // ★2.6.189（用户 2026-10-29："只改偏移归中"；现场 08:33:26 下挖前就报「还差 0.41 格」，
            //   挖到井底 0.41 的偏移一直没人纠 → 竖井 1×1、人宽 0.6，要穿过去必须 ≲0.2，于是飞不出去）。
            //   下挖完成时**先归中再交接**：偏移 >0.15 就朝列心按前进键，最多 3 秒，超时放行（不卡死）。
            double offExit = Math.hypot(p.getX() - (shaftCol.getX() + 0.5),
                p.getZ() - (shaftCol.getZ() + 0.5));
            if (offExit > 0.15 && vertDigExitCenterTicks < 60) {
                vertDigExitCenterTicks++;
                stepTowardColumnCenter(p, shaftCol.getX(), shaftCol.getZ());
                if (vertDigExitCenterTicks % 10 == 1) {
                    System.out.println("[古城飞行] 井底归中：距列心还差 " + String.format("%.2f", offExit)
                        + " 格（" + vertDigExitCenterTicks + "/60）→ 先走正再交接");
                }
                return;
            }
            releaseCenterStep();
            if (vertDigExitCenterTicks > 0) {
                System.out.println("[古城飞行] 井底归中完成（剩余偏移 " + String.format("%.2f", offExit) + " 格）→ 交接");
                vertDigExitCenterTicks = 0;
            }
            resetVerticalDigDrivers(true);
            BaritoneBridge.cancel(BaritoneBridge.getPrimary());
            lastDigGoal = null;
            releaseMoveKeys();
            waitTicks = 0;
            phase = Phase.LOOTING;
            System.out.println("[古城飞行] 垂直下挖完成（y=" + p.getBlockY() + " ≤ 箱顶 " + targetY
                + "）→ 城内一切交给「开箱测试」的相位机");
            return;
        }
        Object b = BaritoneBridge.getPrimary();
        if (b == null) {
            hudError("未安装 Baritone：垂直下挖也要它把人带到箱列正上方 → 无法下挖，停止");
            phase = Phase.DONE;
            return;
        }
        // ★2.6.59（用户 2026-10-13 原话："落地后，男中音会自动寻路，等到男中音停止，不管到了竖井格没有，
        //   都朝规定的竖井中心点走过去。"）：
        //   **男中音一停（isBusy=false），只要人离竖井中心还在 2 格以内，就朝那个中心按前进键** ——
        //   不看人在不在井格、不看脚底下是不是顶端方块。走正了（≤0.2）才松手，才轮到后面的判据。
        //   2.6.58 实跑 19:32:29–19:32:31 铁证（第二座城）：人在 -515679,128,-143049，
        //   而硬门要求脚踩 -515679,126,-143049 ⇒「还没确切站上 → 回 ② 走位」每 tick 退一次；
        //   但人已经在列上（inCol=true），男中音那套根本没被派上，**没有任何东西在挪人** —— 只能你手动前进。
        //   开挖硬门本身一个字没动：走正了、且脚踩在顶端方块上，才许开挖。
        if (!vertDigStarted && !BaritoneBridge.isBusy(b)) {
            double offToCenter = Math.hypot(p.getX() - (shaftCol.getX() + 0.5),
                p.getZ() - (shaftCol.getZ() + 0.5));
            if (offToCenter > 0.2 && offToCenter <= VERT_DIG_CENTER_REACH) {
                if (offToCenter < vertDigCenterBest - 1.0E-3) {
                    vertDigCenterBest = offToCenter;
                    vertDigCenterStuckTicks = 0;
                } else {
                    vertDigCenterStuckTicks++;
                }
                if (vertDigCenterStuckTicks < VERT_DIG_CENTER_STUCK_MAX) {
                    stepTowardColumnCenter(p, shaftCol.getX(), shaftCol.getZ());
                    if (waitTicks % 20 == 0) {
                        System.out.println("[古城飞行] 垂直下挖：男中音已停 → 朝竖井中心自己走过去（还差 "
                            + String.format("%.2f", offToCenter) + " 格；当前 " + fmt(p.getBlockPos())
                            + "，男中音 isBusy=false）");
                    }
                    waitTicks++;
                    return;                 // 没走正之前绝不开挖
                }
                releaseCenterStep();
                System.out.println("[古城飞行] 垂直下挖：朝竖井中心自己走了 3 秒一点没靠近（还差 "
                    + String.format("%.2f", offToCenter) + " 格，当前 " + fmt(p.getBlockPos())
                    + "）→ 松手放行，交给后面的判据处理");
            }
            releaseCenterStep();
            vertDigCenterStuckTicks = 0;
            vertDigCenterBest = Double.MAX_VALUE;
        }
        // ★2.3.109（用户 2026-09-30："为什么还是不自然掉落？我让你少写代码还不听吗？"）：
        //   **删掉"列偏移 → 停挖 → 交男中音走回竖井列"整段**（2.3.92 照抄来的 `shaftDriftReturning`）。
        //   现场证据（`latest.log` 10:09:26–10:09:28）：`③ 下挖` 刚开始，玩家与目标列只差 1 格
        //   （当前列 -520600 ≠ 竖井列 -520601）⇒ 我这段立刻"停挖 + 走回去"，之后人卡在井沿上
        //   （`onGround=true`、脚下是空气、人不动）→ 一秒钟 282 行 `[下挖纠偏]`、`挖了=N` 一直涨但 y 不降
        //   = 用户看到的「卡在边缘 / 不自然掉落」。
        //   用户的模型只有三步：**① 查找干净列 ② 走过去 ③ 下挖（破脚下方块，下落交给游戏）** ——
        //   挖下去之后不再做任何走位/纠正。这段删掉之后，玩家在井里怎么偏都继续往下破，不再停手。
        // ---- ② 走过去：照抄自动宝库 `doDescendVertical:2638-2653` 的走位（这是我 2.3.94–2.3.107 一直
        //   没照抄对的那一段：我用的是 `pathXZ`(GoalXZ，高度任意) + "方块坐标完全相等"当到位判据 ⇒
        //   男中音站在列边缘、方块坐标差 1，就永远算"没到位" ⇒ **卡在边缘**。
        //   自动宝库的做法：目标 = `(列X, 顶端下方 2 格, 列Z)`；**到位判据 = 玩家脚底 Y ≤ 顶端-2**
        //   （即已经进到竖井里去了）；同目标只发一次寻路（40 tick 才允许重发），中途绝不 cancelPathing。）
        // ★2.6.150（用户 2026-10-25："当玩家被打出竖井或者是什么别的原因时，并不会回到竖井，
        //   而且就地下挖，回到竖井的代码呢？"）：**已经开始挖了也可能被打出竖井** —— 只要人不在选定列上，
        //   就退回 ②（走回竖井列）再谈挖，脚下有没有方块都一样。
        //   原来"回竖井"只在下面"脚下是空气"那一支里检查列，脚下有方块时就按 2.6.16 的"踩不实也挖"
        //   直接往下开洞 → 被打飞到旁边/掉到城体里，它就在新位置开一条新井。
        if (vertDigStarted && (p.getBlockX() != shaftCol.getX() || p.getBlockZ() != shaftCol.getZ())) {
            System.out.println("[古城飞行] 垂直下挖：当前列 " + p.getBlockX() + "," + p.getBlockZ()
                + " ≠ 竖井列 " + shaftCol.getX() + "," + shaftCol.getZ()
                + "（脚下有方块也不挖）→ **退回 ② 走回竖井列**再继续下挖");
            vertDigStarted = false;
            vertDigWalkGoal = null;
            vertDigWalkStuckTicks = 0;
            vertDigFallStuckTicks = 0;
            vertDigFallLastY = Double.NaN;
        }
        if (!vertDigStarted) {
            boolean inCol = p.getBlockX() == shaftCol.getX() && p.getBlockZ() == shaftCol.getZ();
            if (!inCol) {
                // ★2.3.119（用户 2026-09-30："还是走山体里的老路，你删了个什么？"）：
                //   现场（`latest.log` 19:08:32–36，fuyi 2.3.118）—— 选址本身是对的（跑到 18 格外的山顶列
                //   `-522979,-136676`，地表 y=131），**但紧接着被"已进竖井"判据截住**：
                //     `已进竖井但不在竖井列上（当前列 -522992,-136688 ≠ 竖井列 -522979,-136676，y=120）→ 同一层走回竖井列`
                //     → 4 秒后 `③ 下挖 —— 已进到竖井内（y=120 ≤ 顶端-2=129）→ 开始纯垂直下挖`
                //   即：**人站在半山腰 y=120（比选定列的地表顶 131 低），被判成"已经在井里"，
                //   于是原地（山体里那条老列）开挖** —— 老路就是这么回来的。
                //   现在按"人在哪"分两种走位目标（判据用**他自己那一列的地表**，不需要我另定阈值）：
                //     · 在地表（脚底还没钻到本列地表以下）→ 走到**选定列顶端下方 2 格**（= 上山，照抄自动宝库
                //       `descendRoofY-2` 那个目标）；
                //     · 已经在地下（例如 y0 补给结束后人在侧壁房间里）→ **同一层**走回选定列再挖。
                // ★2.6.17（用户 2026-10-03 原话："**怎么又没有检查竖井是否全是空的？给我看日志！**"）：
                //   现场（`latest.log` 22:44:07–22:44:25，fuyi 2.6.16）：选定列地表顶 y=141，人却在 y=118~121 的
                //   洞里，模块照样认这一列 ⇒ `③ 下挖 —— 已在选定竖井列 上（y=119，选定列地表顶 y=141）`
                //   在山体里开挖、脚下还是空气 ⇒ 空转（且走位目标每秒在"已在地下/还在地表"之间翻，反复取消重发）。
                //   现在两条一起修：
                //   ① **认列之前先查"这条竖井从将要开挖的那一层往上一路到天顶是不是全空的"**
                //      （`isColumnOpenToSky`，就是选址时用的同一个判据）：
                //        · 全空 → 确实是一条通天的井（例如 y0 补给后回到已挖好的竖井）→ 同一层走回列内继续往下挖；
                //        · 不全空 → 上方是山体/顶板 ⇒ 这一层不能开挖 ⇒ 走到**选定列的地表顶**（上山）再挖。
                //   ② 走位目标**选定一次就锁死**（`vertDigWalkGoal == null` 才重算），不再随人移动每 tick 变目标。
                boolean skyOpen = isColumnOpenToSkyChecked(shaftCol.getX(), shaftCol.getZ(), p.getBlockY());
                // ★2.6.135（实跑 17:14:27 起同一行刷了 400+ 次，看着就是"下挖停住不动"）：这条诊断**限流**。
                if (!skyOpen && skyCheckBlocker != null) {
                    if (skyCheckBlocker != skyCheckLastBlocker || ++skyCheckLogTicks % 100 == 0) {
                        skyCheckLastBlocker = skyCheckBlocker;
                        System.out.println("[古城飞行] 垂直下挖：全空检查（②）失败 —— 选定列(" + shaftCol.getX() + ","
                            + shaftCol.getZ() + ") 从 y=" + (p.getBlockY() + 1) + " 往上的第一个非空气格 = "
                            + fmt(skyCheckBlocker) + " " + mc.world.getBlockState(skyCheckBlocker).getBlock()
                            + "（★2.6.20 诊断：就是它挡着；同一处只打一次，每 5 秒提醒一次）");
                    }
                } else {
                    skyCheckLastBlocker = null;
                    skyCheckLogTicks = 0;
                }
                // ★2.6.19（用户 2026-10-03 原话："补给完怎么还是上挖到地表？！根本就**不该有上挖到地表**啊？！
                //   无论怎么样都是竖井起飞，怎么会有上挖到地表的代码？！"）：
                //   现场（`latest.log` 23:10:13–14，fuyi 2.6.18）：人刚补给完在 **y=-1**（地下），
                //   我 2.6.17 那道"该列到天顶是否全空"的检查判"不是全空"（因为下落时会横向漂，
                //   **实际挖出来的井不在这个"选定列"上**）⇒ 于是把人往 **139 的地表顶**赶 ✗ = "补给完上挖到地表"。
                //   ⇒ **在地下（脚底离选定列地表顶还有 4 格以上）时，绝不允许把目标设成地表顶**：
                //      目标永远是"**同一层**走回选定列"，然后继续往下挖；天顶检查在地下这一段**不适用**。
                // ★2026-10-05（用户原话："寻路到竖井的时候，应当选竖井这一列顶端的最高无遮挡方块"
                //   + "在确切站到这个方块上之前不允许挖掘"）：走位目标 = 该列**最高无遮挡方块的正上方那一格**
                //   （脚底踩在那个方块上）。井已挖开时它就是井底那一格 ⇒ 地下时同样是"方块"，不是空中格。
                //   ⇒ 我 2.6.17 自己加的 `(skyOpen || underground) ? (col, p.getBlockY()) : …` 两个分支、
                //     以及 2.6.19 的 `|| underground` 一律撤回（那两处没有你的原话）。
                BlockPos topBlock = columnTopBlock(shaftCol.getX(), shaftCol.getZ());
                BlockPos walkGoal = (topBlock != null)
                    ? topBlock.up()
                    : new BlockPos(shaftCol.getX(), vertDigRoofY - 2, shaftCol.getZ());
                releaseWaterJump();
                // ★回退 2.6.17 的"目标锁死"（也是我加的）：用 2.3.123 的判据，目标变了就重发。
                if (vertDigWalkGoal == null || !vertDigWalkGoal.equals(walkGoal)) {
                    BaritoneBridge.cancel(b);
                    releaseMoveKeys();
                    BaritoneBridge.pathTo(b, walkGoal);
                    vertDigWalkGoal = walkGoal;
                    vertDigWalkRetry = 0;
                    vertDigCenterStuckTicks = 0;         // ★2.6.59：新目标 → 男中音自己走去看门狗复位
                    vertDigCenterBest = Double.MAX_VALUE;
                    vertDigWalkStuckTicks = 0;              // ★2.6.43 修问题3：新目标重置看门狗
                    vertDigWalkWatchdogRounds = 0;
                    vertDigWalkLastX = p.getX();
                    vertDigWalkLastZ = p.getZ();
                    System.out.println("[古城飞行] 垂直下挖：② 走过去 —— 目标 = 选定列("
                        + shaftCol.getX() + "," + shaftCol.getZ() + ") 顶端最高无遮挡方块"
                        + (topBlock == null ? "(该列未加载，退回旧目标)" : fmt(topBlock))
                        + " 的正上方那一格 " + fmt(walkGoal) + "（没走到/没站上就绝不开挖）");
                } else if (!BaritoneBridge.isBusy(b)) {
                    // ★2.3.120（用户 2026-09-30："为什么一开始都规划好路径了，走到附近不动疯狂寻路，
                    //   本来定好的路径你取消它做什么？给我看日志！"）：
                    //   **这里必须是 `isBusy`，不能是 `isPathing`** —— 工程自己的注释（`AutoVaultRunner:8259-8264`）写着：
                    //   "Baritone 的 `isPathing()` 在 **A\* 计算期间恒为 false**，用它会把「正在算路」当成「无路」
                    //    → 取消+重发 → 算路从头开始 → **永远算不完** → 玩家走两步就原地不动（用户 2026-09-19 实跑症状）"。
                    //   现场（`latest.log` 19:16:16–19:16:32，fuyi 2.3.119）：人从 20 格外走到 `(-522984,132,-136667)`
                    //   就停下，`男中音寻路中=false→true→false` 反复（目标一直没变，是我每满 40 tick 就
                    //   `cancel + pathTo` 把它的算路/路径连根拔掉）。现在只在 `isBusy()==false`（真正没在算也没在走）
                    //   时才计数重发，而且**重发前不再无脑 cancel**（照抄自动宝库 ensurePathTo）。
                    vertDigWalkRetry++;
                    if (vertDigWalkRetry > 40) {          // 照抄自动宝库 PATH_REPATH_TICKS=40
                        BaritoneBridge.pathTo(b, walkGoal);
                        vertDigWalkRetry = 0;
                    }
                } else {
                    vertDigWalkRetry = 0;                  // 还在算路/还在走 → 不许碰它
                }
                // ★2.6.43 修问题3（走位看门狗；2.6.42 实跑 19:25:24~19:25:45 男中音 isBusy 440 tick
                //   纹丝不动、模块自己永远不超时，只能靠用户手动停）：连续 10 秒没挪窝 → 撤寻路重发；
                //   重发 2 轮还不动且目标在上方（"够不着"）→ 复用 stepPillarUp 的手法（健方块进热键栏
                //   + BaritoneBridge.pillarUpTo）先垫一格再重新走。
                if (!Double.isNaN(vertDigWalkLastX)
                        && Math.hypot(p.getX() - vertDigWalkLastX, p.getZ() - vertDigWalkLastZ) < 0.3) {
                    vertDigWalkStuckTicks++;
                } else {
                    vertDigWalkStuckTicks = 0;
                    vertDigWalkWatchdogRounds = 0;
                }
                vertDigWalkLastX = p.getX();
                vertDigWalkLastZ = p.getZ();
                if (vertDigWalkStuckTicks >= 200) {
                    vertDigWalkStuckTicks = 0;
                    vertDigWalkWatchdogRounds++;
                    BaritoneBridge.cancel(b);
                    if (vertDigWalkWatchdogRounds <= 2) {
                        System.out.println("[古城飞行] 垂直下挖·走位看门狗：连续 10 秒没挪窝（当前 "
                            + fmt(p.getBlockPos()) + "，第 " + vertDigWalkWatchdogRounds
                            + " 轮）→ 撤寻路重发一次（换一条 A*）");
                        BaritoneBridge.pathTo(b, walkGoal);
                    } else if (walkGoal.getY() > p.getY()) {
                        ensurePillarMaterialInHotbar(p);
                        BaritoneBridge.pillarUpTo(b, p.getBlockPos());
                        System.out.println("[古城飞行] 垂直下挖·走位看门狗：重发 2 轮仍走不动且目标在上方（够不着）"
                            + " → 复用 stepPillarUp 的手法先垫一格（垫高交给男中音），再重新走");
                        vertDigWalkWatchdogRounds = 0;
                    } else {
                        System.out.println("[古城飞行] 垂直下挖·走位看门狗：重发 2 轮仍走不动（目标不在上方，不垫高）"
                            + " → 再撤寻路重发一次");
                        BaritoneBridge.pathTo(b, walkGoal);
                        vertDigWalkWatchdogRounds = 0;
                    }
                }
                waitTicks++;
                if (waitTicks % 40 == 0) {
                    System.out.println("[古城飞行] 垂直下挖·走过去中：当前 (" + p.getBlockX() + "," + p.getBlockY()
                        + "," + p.getBlockZ() + ") → 选定列 " + shaftCol.getX() + "," + shaftCol.getZ()
                        + "（本步目标 " + fmt(walkGoal) + "），男中音 isBusy=" + BaritoneBridge.isBusy(b)
                        + "（isPathing=" + BaritoneBridge.isPathing(b) + "），已等 " + waitTicks + " tick");
                }
                return;
            }
            // ---- ③ 下挖：人已经**站在选定那一列上** → 撤寻路，转入纯垂直破块 ----
            // ★2.6.17（用户 2026-10-03："怎么又没有检查竖井是否全是空的？"）：**开挖前再查一次**
            //   "从这一层往上一路到天顶是不是全空的"；不是全空（上方是山体/顶板）⇒ **不许在这里开挖**
            //   （否则就是在山体里挖竖井），回 ② 走去选定列的地表顶。
            // ★2.6.19：**在地下时这道检查不适用** —— 人已经在井里/井下（刚补给完就是这种），
            //   上面是不是全空由"已经挖出来的那条井"决定，跟"选定列"这个名字无关；
            //   这时**只许继续往下挖**，绝不许把人往地表赶。
            // ★2026-10-05（用户原话："在确切站到这个方块上之前不允许挖掘"）：**开挖硬门** ——
            //   必须"脚底就踩在该列顶端那个无遮挡方块上"（脚下那一格 = 那个方块 + onGround）才许开挖；
            //   否则回 ② 走位。这样也不会出现"先把井挖出来、再让人寻路到空中"（就是你说的卡边沿来源）。
            //   ★同时撤回 2.6.19 我自己加的"地下就跳过全空检查"（那也没有你的原话）。
            BlockPos topNow = columnTopBlock(shaftCol.getX(), shaftCol.getZ());
            boolean exactlyOnTop = topNow != null
                && p.isOnGround()
                && BlockPos.ofFloored(p.getX(), p.getY() - 0.05, p.getZ()).equals(topNow);
            if (!exactlyOnTop) {
                if (waitTicks % 40 == 0) {
                    System.out.println("[古城飞行] 垂直下挖：还没**确切站上**选定列顶端方块 "
                        + (topNow == null ? "(该列未加载)" : fmt(topNow))
                        + "（当前 " + fmt(p.getBlockPos()) + "，onGround=" + p.isOnGround()
                        + "）→ 回 ② 走位，**不开挖**（★2026-10-05 你定的硬门）");
                }
                vertDigStarted = false;
                vertDigWalkGoal = null;
                waitTicks++;
                return;
            }
            // ★2.6.43 修问题1（站井列正中；2.6.42 实跑 19:42:15~19:42:53）：站在顶块上但**偏离列中心**
            //   超过 0.4 格（半只脚悬在边沿）同样不许开挖 —— 那次人就卡在草丛边沿：脚下方块是空气
            //   却被旁边方块的边沿托住掉不下去，"松键等人落"空转 38 秒。回 ② 重新寻路到列正中
            //   （男中音目标本来就是格心），站正了才开挖；这里不新增任何走位/纠正代码（2.3.109 口径不变）。
            // ★2.6.44 修问题2：门槛 0.4 → **0.2**。0.4 是我自己定的数，没有你的原话；而物理安全线只有 0.2 ——
            //   人宽 0.6（±0.3），偏心 >0.2 就已经有超过 1/3 的脚掌悬在井外，下一步踩空就卡边沿。
            //   2.6.43 实跑 21:30:07 那次偏心 0.28 被旧门槛放行（"卡边沿回正"没盖住），
            //   随后就是 21:38:24 起两次"松键等人落"卡死 41 秒 / 52 秒（都是你按停的）。
            double offCenterDist = Math.hypot(p.getX() - (topNow.getX() + 0.5), p.getZ() - (topNow.getZ() + 0.5));
            if (offCenterDist > 0.2) {
                // ★2.6.52（用户 2026-10-13 原话："走到那一格之内后，男中音罢手不管，因为已经到了一格之内，
                //   但是下挖要求完全在正中央，否则卡边沿，所以不得不靠我手动微调"）：
                //   男中音的目标是**一整格**，人一进那一格它就认为到了。2.6.51 实跑 17:27:57–17:28:00
                //   连着 4 秒打「偏离列中心 0.27 格（卡边沿）→ 回 ②」，而"回 ②"只是把**同一个目标**
                //   再发给它一次，它照旧罢手 —— 这最后 0.27 格没人管。
                //   现在这 ≤0.5 格我们自己挪：面朝列心按前进键（用的就是本模块已有的移动键，见
                //   releaseMoveKeys / 水中上浮），走正了松手才许开挖；**没走正之前照样不开挖**，门槛不变。
                BaritoneBridge.cancel(b);
                stepTowardColumnCenter(p, topNow.getX(), topNow.getZ());
                if (waitTicks % 20 == 0) {
                    System.out.println("[古城飞行] 垂直下挖：已站上选定列顶端方块 " + fmt(topNow)
                        + " 但偏离列中心 " + String.format("%.2f", offCenterDist)
                        + " 格 → **自己挪到列正中**（男中音到格就罢手，2.6.52）；没走正不开挖");
                }
                vertDigStarted = false;
                vertDigWalkGoal = null;
                waitTicks++;
                return;
            }
            releaseCenterStep();
            if (!isColumnOpenToSkyChecked(shaftCol.getX(), shaftCol.getZ(), p.getBlockY())) {
                System.out.println("[古城飞行] 垂直下挖：全空检查（③开挖前）失败 —— 选定列(" + shaftCol.getX() + ","
                    + shaftCol.getZ() + ") 从 y=" + (p.getBlockY() + 1) + " 往上的第一个非空气格 = "
                    + fmt(skyCheckBlocker) + " " + (skyCheckBlocker == null ? "?"
                        : String.valueOf(mc.world.getBlockState(skyCheckBlocker).getBlock()))
                    + "（★2.6.20 诊断）");
                vertDigStarted = false;
                vertDigWalkGoal = null;
                waitTicks = 0;
                return;
            }
            if (!isColumnOpenToSky(shaftCol.getX(), shaftCol.getZ(), p.getBlockY())) {
                System.out.println("[古城飞行] 垂直下挖：人已在选定列(" + shaftCol.getX() + "," + shaftCol.getZ()
                    + ") 上，但该列 y=" + p.getBlockY() + " 上方**不是全空**（山体/顶板）"
                    + " → **不许在这里开挖**，回到 ② 走去选定列的地表顶（★2.6.17 竖井全空检查）");
                vertDigStarted = false;
                vertDigWalkGoal = null;
                waitTicks = 0;
                return;
            }
            vertDigStarted = true;
            waitTicks = 0;
            vertDigWalkGoal = null;
            BaritoneBridge.cancel(b);
            System.out.println("[古城飞行] 垂直下挖：③ 下挖 —— 已在选定竖井列(" + shaftCol.getX() + ","
                + shaftCol.getZ() + ") 上（y=" + p.getBlockY() + "，选定列地表顶 y=" + vertDigRoofY
                + "），该列从这一层到天顶**全空 ✓**（就是这条井）→ 开始纯垂直下挖；锁定层 = 入口箱 "
                + fmt(first) + " 的箱顶 y=" + targetY
                + "；只破脚下方块、视角恒定朝下、**不钉速度**（下落交给游戏），"
                + "破块驱动=" + verticalDigDriverName() + "；"
                + "竖井列**一旦出现流体，立即放弃本城，沿当前竖井竖直起飞去下一座**（★2.6.194）；"
                + "只有按硬度/手持工具算出的超时仍没掉/真撞到不可破物，才交给「开箱测试」");
        }
        // ★2.3.105（用户 2026-09-30："下挖回拉更加严重"）：**只有确实放过落地水时**才在方法最前面处理
        //   （收水必须每 tick 都试，否则人泡在自己放的水里等不到收水 —— 2.3.103 的 bug）。
        //   没放过水时这里只判一个 boolean，不再每 tick 调用整个 MLG 逻辑（2.3.103 把它挂在这儿，
        //   等于给正常下挖路径加了一层每 tick 的额外工作，回拉更严重时它是首要嫌疑）。
        // ★2026-10-05：按你 2026-09-30 的原话（"你确认一下下挖过程中有没有落地水，如果没有，你最好赶紧去
        //   自动宝库给我抄来"）—— **放水必须能第一次触发**：这里无条件调 descentMlgTick（它内部自己判
        //   "真实坠落 ≥4 格 且 vy ≤ -0.5 且脚下 4..8 格是陆地"才放水；放过水才走收水分支）。
        //   我 2.3.105 把它收进 `if (flight.mlgWaterPlaced())` 里 ⇒ 放水永远等不到第一次调用（死代码），已改回。
        if (flight.descentMlgTick(mc, p)) {
            releaseMoveKeys();
            waitTicks++;
            return;
        }
        // ★2.6.16（用户 2026-10-03 原话："**踩不实的方块不挖干什么？没有不挖的理由。**"）：
        //   **门控只剩一条判据：脚下那一格是不是空气。**
        //   只要脚下有方块 —— 石头/泥土/树叶/**雪层**/花/活板门/地毯……**一律照挖**，
        //   不再问 `isSolidBlock`（原来那道"非实心就不算就位"的条件按他的口径删掉：挖它就是，没有不挖的理由）。
        //   空气 = 脚下没东西可挖 → 才走下面这两条：
        //     · 不在竖井列上 → 回 ② 走过去（同一层走回竖井列）再继续；
        //     · 就在竖井列上 → 松键，让游戏自己把人落下去（★2.3.130"直接走下"）。
        //   （★2.6.194：脚下/竖井列**一旦有流体，不再收水、不再挖含水方块** ——
        //     立即放弃本城，沿当前竖井竖直起飞去下一座；自己放的落地水由 mlgWaterPlaced 分支处理。）
        // ★2.6.45 修问题1：要挖的那一格按 vertDigTargetBelow() 取（见该方法注释）——
        //   人站在蜡烛/雪片这类"不满一格"的方块里时，托住他的就是脚所在那一格本身，
        //   只看"再往下"会永远判成"脚下是空气、无可挖方块"，人就卡死在上面掉不下去。
        BlockPos belowNow = vertDigTargetBelow(p);
        if (mc.world.getBlockState(belowNow).isAir()) {
            resetVerticalDigDrivers(false);
            if (p.getBlockX() != shaftCol.getX() || p.getBlockZ() != shaftCol.getZ()) {
                System.out.println("[古城飞行] 垂直下挖：脚下 " + fmt(belowNow) + " 是空气，"
                    + "且当前列 " + p.getBlockX() + "," + p.getBlockZ()
                    + " ≠ 竖井列 " + shaftCol.getX() + "," + shaftCol.getZ()
                    + " → **同一层走回竖井列**再继续下挖（脚下没东西可挖，不空转）");
                vertDigStarted = false;
                vertDigWalkGoal = null;
                waitTicks = 0;
                vertDigFallStuckTicks = 0;      // ★2.6.44 修问题2：走回竖井列 = "等人下落"重新计
                vertDigFallLastY = Double.NaN;
                return;
            }
            // ★回退 2.6.18（我自己加的"先正对到格心 + 每 tick !isBusy 就 cancel+pathTo"）：
            //   你当时只说了"该死的还是卡在边沿，就不能一次性搞搞好你？"（症状），那个实现没有你的原话，
            //   而且它每 tick 重发（2026-10-05 那局刷了 112 行、偏移从不收敛）。
            //   现在"必须确切站上该列顶端方块才许开挖"由 ③ 的硬门保证（你 2026-10-05 的原话）；
            //   人已在竖井列上、脚下是空气 ⇒ 照老规矩松键，让游戏自己把人落下去（★2.3.130"直接走下"）。
            // ★2.6.44 修问题2（2.6.43 实跑 21:38:24–21:39:05 卡 41 秒、21:39:26–21:40:17 卡约 52 秒，
            //   两次都是你按停）：这条分支原来**只有松键，没有任何出口** —— 人半只脚悬在井沿上
            //   （脚下方块是空气、却被旁边方块的边沿托住掉不下去）就永远空转。补两个出口：
            //   ①人还踩着实却偏心 >0.2 → 立即回 ②；②15 秒一点没往下沉 → 回 ②。都只是回 ② 重新寻路，
            //   不新增任何走位/纠正手法（2.3.109 口径不变）；沿空下落时脚高每 tick 变低、计数器一直被清零，不受影响。
            double offNow = Math.hypot(p.getX() - (shaftCol.getX() + 0.5), p.getZ() - (shaftCol.getZ() + 0.5));
            if (p.isOnGround() && offNow > 0.2) {
                System.out.println("[古城飞行] 垂直下挖：脚下是空气但人还**踩着实**，且偏离井列中心 "
                    + String.format("%.2f", offNow) + " 格（卡边沿，这么等下去只会空转）→ 回 ② 走到**列正中**"
                    + "再继续（★2.6.44 修问题2 出口①）");
                vertDigStarted = false;
                vertDigWalkGoal = null;
                waitTicks = 0;
                vertDigFallStuckTicks = 0;
                vertDigFallLastY = Double.NaN;
                return;
            }
            if (Double.isNaN(vertDigFallLastY) || p.getY() < vertDigFallLastY - 0.01) {
                vertDigFallStuckTicks = 0;
                vertDigFallLastY = p.getY();
            } else {
                vertDigFallStuckTicks++;
                if (vertDigFallStuckTicks > VERT_DIG_FALL_STUCK_MAX) {
                    System.out.println("[古城飞行] 垂直下挖：脚下是空气、人已在竖井列 " + shaftCol.getX() + ","
                        + shaftCol.getZ() + " 上，但已经等了 " + (VERT_DIG_FALL_STUCK_MAX / 20)
                        + " 秒一点都没往下沉（不是在往下掉，是卡住了）→ 回 ② 重新寻路"
                        + "（★2.6.44 修问题2 出口②）");
                    vertDigStarted = false;
                    vertDigWalkGoal = null;
                    waitTicks = 0;
                    vertDigFallStuckTicks = 0;
                    vertDigFallLastY = Double.NaN;
                    return;
                }
            }
            releaseMoveKeys();
            // ★2.6.43 修问题1（松刀托底）：等人下落的这一段把攻击键也松掉 ——
            //   BlockBreaker 中断时可能把攻击键留在按下状态（挥着刀干等），顺带把"卡边沿"现场盖住。
            if (mc.options.attackKey != null && mc.options.attackKey.isPressed()) {
                mc.options.attackKey.setPressed(false);
                System.out.println("[古城飞行] 垂直下挖：等人下落期间发现攻击键还按着 → 松刀托底（已松开）");
            }
            if (waitTicks % 20 == 0) {
                System.out.println("[古城飞行] 垂直下挖：脚下 " + fmt(belowNow) + " 是空气（无可挖方块），"
                    + "人已在竖井列 " + shaftCol.getX() + "," + shaftCol.getZ()
                    + " 上 → **松键**，让游戏自己把人落下去（每秒一行；直接走下）");
            }
            waitTicks++;
            return;
        }
        if (vertDigBrokeThisTick) {                    // ★2.3.93（照抄 brokeThisTick 互斥锁）：每 tick 最多破一格
            return;
        }
        releaseMoveKeys();
        // ★2.3.107（用户 2026-09-30 原话："还有你非得写那个矫正做什么？下挖的时候直接挖了脚底下的方块，
        //   接下来交给游戏自己不就好了，让它自然下落很难吗，这是不是画蛇添足？！"）：
        //   **删掉水平速度钉零**（原来照抄自动宝库那句 `p.setVelocity(0, vy, 0)`，2.3.105 又给它加了
        //   "挨打时跳过"的补丁）—— 用户说得对：下挖只需要**破掉脚下方块**，之后**下落完全交给游戏**。
        //   钉速度既解决不了"回拉"（反而在挨打时与服务端预测对拉），也是多余动作。整段连同
        //   `hurtVelSkipLogged` 字段一起删除。
        BlockPos below = vertDigTargetBelow(p);   // ★2.6.45 修问题1：同上，挖"真正托住人"的那一格
        if (mc.world == null) return;
        BlockState st = mc.world.getBlockState(below);
        // ★2.3.109（用户 2026-09-30："为什么还是不自然掉落？我让你少写代码还不听吗？"）：
        //   **先判"脚下方块"，空气就什么都不做地直接返回**（原来先 `lookAtBlockRotOnly` 发朝向包，
        //   于是下落途中每 tick 还在发视角包、还去判工具 ⇒ 干扰下落）。现在的顺序 =
        //   空气 → 直接等下落；流体 → 直接等；**只有脚下方块确实是个要破的方块时**才瞄准 + 破块。
        if (st.isAir()) {
            waitTicks++;                              // 空气 → 下落完全交给游戏，本模块不做任何事
            return;
        }
        if (!st.getFluidState().isEmpty()) {
            if (flight.mlgWaterPlaced()) {
                waitTicks++;
                return;
            }
            // ★2.6.194（用户 2026-10-29）：下挖途中竖井列一旦出现流体，**立即放弃本城**，
            //   不再“先收水再挖”，也不再交给开箱执行器。直接沿当前竖井竖直起飞去下一座。
            abortCityForShaftFluid(shaftCol, "脚下 " + fmt(below) + " 是 " + st.getBlock()
                + "（流体 " + st.getFluidState().getFluid() + "）");
            return;
        }
        // 默认走 SlimefunHelper PacketMine 的 START + 逐 tick STOP 发包驱动；关闭后回退到工程
        // 现成的 `BlockBreaker`（`fuyi.modid.interaction.BlockBreaker`，文件头原文：
        //   "状态化、合规的方块挖掘驱动（修复「挖到一半重新开始挖」「用镐挖泥土挖不掉」）"），
        //   并且明确列出它规避的 Grim 判定：`PositionBreakA`（impossible eye position）、
        //   `AirLiquidBreak`、`FastBreak`、`Timer` —— 这正是"回拉"的来源。
        //   自动宝库 `AutoVaultRunner:6710` 破每一格用的就是它（我 2.3.91–2.3.109 却一直自己手搓
        //   `updateBlockBreakingProgress` + 自己的朝向包 = 把写好的东西换掉了）。
        // ★2.6.172：超时不再写死 60 tick —— 按「方块硬度 + 当前实际手持物」算预计拍数，
        //   取 max(60, 预计×3+20)。旧写死的 60 对"空手挖木板（硬度 2.0 = 正好 60 拍）"永远差
        //   最后一拍：实跑 2026-10-27 15:55:30「脚下方块(dark_oak_planks) 挖了 60 tick 仍未掉」
        //   就是这么来的（背包里没有斧头，木结构必然走这条死路）。
        int digLimit = fuyi.modid.interaction.BlockBreaker.timeoutTicks(mc, p, below);
        if (digLimit < 0) {                            // 硬度 < 0 = 原版不可破坏（加固深板岩等）
            resetVerticalDigDrivers(true);
            handOverToExecutorBecauseLocked("竖井下挖：脚下方块(" + st.getBlock()
                + ") 硬度<0（原版不可破）→ 不磨了");
            return;
        }
        if (verticalDigElapsedTicks() > digLimit) {    // 超时兜底（按实际手持物算出来的拍数）
            resetVerticalDigDrivers(true);
            handOverToExecutorBecauseLocked("竖井下挖：脚下方块(" + st.getBlock() + ") 挖了 "
                + digLimit + " tick 仍未掉（手持=" + p.getMainHandStack().getItem() + "）");
            return;
        }
        // ★2.3.128-D（用户 2026-09-30："泥土也是手挖的"）：**每 tick 都确保手里是正确的工具**
        //   （`holdBestToolFor` 里"已经拿着对应工具"会直接返回，所以不会打断挖掘进度；
        //   原来只在 `ticks()==0` 调一次，方块从石头换成泥土时就不再换铲子了）。
        // ★2.6.238（② 镐子卡住 / 一直在挖但服务器不接受）：**工具没到手也照挖，绝不整拍 return。**
        //   原来这里 `if (!holdBestToolFor(p, st)) return;` —— 一旦它返回 false，这一拍就**不调**
        //   当前破块驱动的 mine()。而 mine() 必须每拍推进；跳过它等于把这一格的进度反复打回，
        //   方块永远不掉，表现就是"镐子在挖、服务器不认"。
        //   实跑铁证（2026-11-02 22:40:52–22:41:32 卡在 y=85 四十秒）：下挖心跳是 `waitTicks % 100` 打的，
        //   正常每 5 秒一行，那一段却**少了一拍**（22:41:07 → 22:41:17），说明确实发生过整拍 return。
        //   现在只调它去尝试换手，返回值不再拦挖掘：拿错工具只会慢（超时按实际手持物算，
        //   见 BlockBreaker.timeoutTicks），不会把进度打断。
        holdBestToolFor(p, st);
        boolean dug;
        if (usesPacketMine()) {
            vertDigBreaker.reset();
            dug = vertDigPacketMine.mine(
                mc,
                p,
                below,
                packetMineMultiple.get(),
                packetMineThreshold.get(),
                packetMineRealBreak.get(),
                packetMineSwing.get()
            );
        } else {
            // 旧稳定版路径：BlockBreaker 每 tick 推进原版破坏状态，不发送 PacketMine STOP。
            vertDigPacketMine.cancel(mc);
            dug = vertDigBreaker.mine(mc, p, below);
        }
        if (dug) {                                    // true = 这一格已经没了 → 下一格重新开始
            resetVerticalDigDrivers(false);
        }
        waitTicks++;
        if (waitTicks % 100 == 0) {
            System.out.println("[古城飞行] 垂直下挖进行中：y=" + p.getBlockY() + " → 箱顶 " + targetY
                + "（还差 " + (p.getBlockY() - targetY) + " 格），脚下方块=" + st.getBlock()
                + "，本格已挖 " + verticalDigElapsedTicks() + " tick，驱动="
                + verticalDigDriverName());
        }
    }

    /**
     * ★2.3.93：**目标已锁定 → 不判死，交给城内执行器**（照抄 {@code AutoVaultRunner.skipChamberNoChamber}
     * 开头那段守卫：{@code if (hasLockedChamberTarget()) { … enterChamberRun(known); return; }}）。
     */
    private void handOverToExecutorBecauseLocked(String why) {
        ClientPlayerEntity p = mc.player;
        resetVerticalDigDrivers(true);
        BaritoneBridge.cancel(BaritoneBridge.getPrimary());
        lastDigGoal = null;
        releaseMoveKeys();
        waitTicks = 0;
        airEntry = false;             // 让执行器自己去规划到入口箱（它本来就会破块/垫方块）
        phase = Phase.LOOTING;
        System.out.println("[古城飞行] 垂直下挖：" + why + " → 目标箱是**已锁定**的（入口箱 "
            + (chestQueue != null && !chestQueue.isEmpty() ? fmt(chestQueue.get(0)) : "-")
            + "），**不判死**，交给「开箱测试」按已知目标处理"
            + (p == null ? "" : "（当前 y=" + p.getBlockY() + "）"));
    }

    /**
     * ★2.6.194：从 {@code fromY} 到 {@code toY}（含两端）扫竖井列有没有流体。
     * 只看这一列，不扫四周 —— 用户要的是“竖井列出现了流体”就放弃本城。
     */
    private boolean shaftColumnHasFluid(BlockPos col, int fromY, int toY) {
        if (col == null || mc.world == null) return false;
        int minY = Math.min(fromY, toY);
        int maxY = Math.max(fromY, toY);
        for (int y = minY; y <= maxY; y++) {
            BlockPos at = new BlockPos(col.getX(), y, col.getZ());
            if (!mc.world.getFluidState(at).isEmpty()) return true;
        }
        return false;
    }

    /**
     * ★2.6.194（用户 2026-10-29 原话：“若是发现竖井列出现了流体，立即放弃该古城转而直接
     * 沿竖井向上起飞去下一个”）：
     * <ol>
     *   <li>标记本城已探索，不再回到这里开箱；</li>
     *   <li>终止开箱会话 / 男中音，松开移动键；</li>
     *   <li>不另找上挖列：把出城目标直接设为**当前竖井列**，进 EXIT_DIG 沿它竖直起飞。</li>
     * </ol>
     * 若当前人在水里，EXIT_DIG 会先按住跳键上浮，出水后再张鞘翅起飞（见 doExitDig 的
     * {@code shaftFluidAbort} 分支），不会因为“没落地”卡死。
     */
    private void abortCityForShaftFluid(BlockPos shaftCol, String why) {
        ClientPlayerEntity p = mc.player;
        resetVerticalDigDrivers(true);
        if (p == null || mc.world == null || currentCity == null) return;
        ChestTest ex = executor();
        if (ex != null && ex.isExternalSession()) {
            ex.stopExternal();
            System.out.println("[古城飞行] 竖井流体放弃：已终止城内开箱会话（剩余箱子不再处理）");
        }
        looting = false;
        airEntry = false;
        Object b = BaritoneBridge.getPrimary();
        if (b != null) BaritoneBridge.cancel(b);
        lastDigGoal = null;
        releaseMoveKeys();
        releaseCenterStep();
        AncientCityProgressStore.markDoneCity(mc, currentCity);
        int y = Math.max(mc.world.getBottomY() + 1, p.getBlockY());
        enterShaftColumn = new BlockPos(shaftCol.getX(), y, shaftCol.getZ());
        exitPoint = new BlockPos(shaftCol.getX(), y, shaftCol.getZ());
        exitAirHandover = false;
        exitAirVelocityZeroed = false;
        exitFlightStarted = false;
        exitDigAnnounced = false;
        exitRisen = false;
        exitRiseOriginY = Double.NaN;
        shaftRising = false;
        shaftFluidAbort = true;
        // 下挖时可能还有水平残余；出城上升要贴着 1×1 井列，先把水平分量清掉（竖直分量保留）。
        Vec3d v = p.getVelocity();
        p.setVelocity(0.0, v.y, 0.0);
        waitTicks = 0;
        phase = Phase.EXIT_DIG;
        System.out.println("[古城飞行] ★2.6.194 " + why
            + " → **立即放弃本城**（已标记已探索），不找新列，直接沿当前竖井列 "
            + shaftCol.getX() + "," + shaftCol.getZ() + " 竖直起飞去下一座古城");
    }

    // ============ ★2.3.93：垂直下挖"换列重挖"需要的那几个判据（逐条照抄 AutoVaultRunner） ============

    /** ★2.6.16（用户 2026-10-03 原话："踩不实的方块不挖干什么？没有不挖的理由。"）：这里原来那个
     *  「就位判定」（照抄 AutoVaultRunner:3291，要求脚下 非空气/非流体/**实心**）**整段删除** ——
     *  下挖现在只看"脚下是不是空气"（见 {@code doEnterDigVertical} 里 ★2.6.16 那段），
     *  非实心的方块（雪层/树叶/花/活板门/地毯……）一律照挖。 */

    /** 该列地表站立块的高度（照抄 {@code fuyi.modid.AutoVaultRunner.surfaceYAt}，:8049）。 */
    private int surfaceYAtLocal(int x, int z) {
        if (mc.world == null) return 64;
        return mc.world.getTopY(Heightmap.Type.WORLD_SURFACE, x, z);
    }

    /**
     * 用户 2026-10-05 原话："寻路到竖井的时候，应当选竖井这一列顶端的最高无遮挡方块"。
     *
     * <p>该列从世界顶往下看，**最高的那个方块**（它上方按定义全是空气 = 无遮挡）。
     * 井一旦挖开，上面被挖空的那些格子就不是方块了 ⇒ 这里返回的就是**井底当前那一格**
     * （与"从侧面掏出来的补给房间地板"同高）——所以地下时目标同样是**方块本身**，不是空中格。
     *
     * @return 该列最高的非空气方块；列未加载 / 整列无方块时返回 null。
     */
    /**
     * ★2.6.45 修问题1（2.6.44 实跑 12:21:52–12:22:20 铁证）：**竖直下挖真正要挖的那一格**。
     *
     * <p>实跑现场：人顺着竖井掉下来，落在一根<b>蜡烛</b>上 —— 蜡烛碰撞箱只有 0.375 格高，
     * 脚底停在 -42.63，"脚所在的那一格"就是蜡烛那一格。旧代码只看"脚所在的格再往下一格"
     * （= 蜡烛下面那格已经被挖空的空气），于是每秒打一行「脚下是空气（无可挖方块）→ 松键，
     * 让游戏自己把人落下去」，可人根本掉不下去：托住他的正是脚边这根蜡烛，而它从来不在挖的名单里。
     * 我上一轮加的 15 秒兜底虽然识破了卡住（12:22:08 触发），但只是"回 ② 再走回来"，
     * 回来还是同一条死路 —— 卡满 28 秒，最后是你手动停的。
     *
     * <p>判据（不新增手法，还是 2.3.109 那条"只破脚下那一格、下落交给游戏"）：
     * 脚所在的格<b>不是空气</b> = 人站在一个不满一格的方块里（蜡烛/雪片/台阶…），
     * 托住他的就是这一格本身 → 挖这一格；否则照老规矩挖下面一格。
     * 正常站着（脚下是整格方块）时脚所在格是空气、掉落途中也是空气 —— 这两种情况行为一字不变。
     */
    private BlockPos vertDigTargetBelow(ClientPlayerEntity p) {
        BlockPos feet = p.getBlockPos();
        if (mc.world != null && !mc.world.getBlockState(feet).isAir()) return feet;
        return feet.down();
    }

    private BlockPos columnTopBlock(int x, int z) {
        if (mc.world == null) return null;
        if (!mc.world.isChunkLoaded(x >> 4, z >> 4)) return null;
        for (int y = mc.world.getTopYInclusive(); y >= mc.world.getBottomY(); y--) {
            BlockPos pos = new BlockPos(x, y, z);
            BlockState st = mc.world.getBlockState(pos);
            if (st.isAir()) continue;
            // ★2.6.42 刀2（问题2 实跑证据 12:53~12:57）：**踩不实的方块不算"顶端方块"** ——
            //   洞顶一层薄雪片（minecraft:snow，y=155）曾被当成井顶：走位目标变成雪片上方 156，
            //   而人站在下面 snow_block 顶面 Y=155.0 → floored(154.95)=154 ≠ 雪片 155 →
            //   exactlyOnTop 硬门永不过、目标在 155↔156 抖、②全空检查 blocker 轮流 gravel/snow_block/snow
            //   → 刷屏空转（雪片踩掉才自解）。判据按 2.6.16「踩不实就挖」口径：
            //   碰撞箱为空（薄雪片/火把/花/铁轨等）一律跳过，顶端方块必须是踩得实的。
            if (st.getCollisionShape(mc.world, pos).isEmpty()) continue;
            return pos;
        }
        return null;
    }

    /** 该列从 fromY+1 起是否连续 {@code SHAFT_CLEAR_AIR} 格空气（照抄 {@code isColumnClearAbove}，:3365）。 */
    private boolean isColumnClearAbove(int x, int z, int fromY) {
        if (mc.world == null) return true;
        int air = 0;
        for (int y = fromY + 1; y <= 319; y++) {
            if (mc.world.getBlockState(new BlockPos(x, y, z)).isAir()) {
                if (++air >= fuyi.modid.AutoVaultRunner.SHAFT_CLEAR_AIR) return true;
            } else {
                return false;
            }
        }
        return air >= fuyi.modid.AutoVaultRunner.SHAFT_CLEAR_AIR;
    }

    /** 该列从天空(319)到 floorY 是否有树叶/原木/藤蔓（照抄 {@code columnHasLeavesOrLogs}，:3487）。 */
    private boolean columnHasLeavesOrLogs(int x, int z, int floorY) {
        if (mc.world == null) return false;
        if (!mc.world.isChunkLoaded(x >> 4, z >> 4)) return false;
        for (int y = 319; y >= floorY; y--) {
            BlockState st = mc.world.getBlockState(new BlockPos(x, y, z));
            if (st.isIn(net.minecraft.registry.tag.BlockTags.LEAVES)
                || st.isIn(net.minecraft.registry.tag.BlockTags.LOGS)
                || st.getBlock() == net.minecraft.block.Blocks.VINE) {
                return true;
            }
        }
        return false;
    }

    /** 该列从地表站立块下方到 floorY 是否干净（照抄 {@code isShaftColumnClean}，:3457；含流体缓冲环）。 */
    private boolean isVertColumnClean(int x, int z, int floorY) {
        if (mc.world == null) return false;
        if (!mc.world.isChunkLoaded(x >> 4, z >> 4)) return false;
        int topY = surfaceYAtLocal(x, z) - 1;
        if (topY < floorY) return false;
        for (int y = topY; y >= floorY; y--) {
            BlockState st = mc.world.getBlockState(new BlockPos(x, y, z));
            if (st.isOf(net.minecraft.block.Blocks.BUDDING_AMETHYST)) return false;
            if (!st.getFluidState().isEmpty()) return false;
            if (st.isOf(net.minecraft.block.Blocks.VAULT)) return false;
            // ★2.3.100（用户 2026-09-30："你居然不排除强化深板岩"）：强化深板岩（古城结构方块、
            //   原版硬度 -1 = 挖不动）也算"脏" ⇒ **开挖前的整列预检**就会避开这种列，
            //   而不是等挖到 y=-27 才发现挖不动（现场 `latest.log` 08:43:32）。
            if (st.isOf(net.minecraft.block.Blocks.REINFORCED_DEEPSLATE)) return false;
            if (st.isOf(net.minecraft.block.Blocks.BEDROCK)
                || st.isOf(net.minecraft.block.Blocks.BARRIER)
                || st.isOf(net.minecraft.block.Blocks.OBSIDIAN)) return false;
        }
        for (int dx = -fuyi.modid.AutoVaultRunner.SHAFT_FLUID_BUFFER; dx <= fuyi.modid.AutoVaultRunner.SHAFT_FLUID_BUFFER; dx++) {
            for (int dz = -fuyi.modid.AutoVaultRunner.SHAFT_FLUID_BUFFER; dz <= fuyi.modid.AutoVaultRunner.SHAFT_FLUID_BUFFER; dz++) {
                if (dx == 0 && dz == 0) continue;
                int nx = x + dx, nz = z + dz;
                if (!mc.world.isChunkLoaded(nx >> 4, nz >> 4)) return false;
                int nTop = surfaceYAtLocal(nx, nz) - 1;
                int hi = Math.max(topY, nTop);
                for (int y = hi; y >= floorY; y--) {
                    if (!mc.world.getBlockState(new BlockPos(nx, y, nz)).getFluidState().isEmpty()) return false;
                }
            }
        }
        return true;
    }

    /**
     * 螺旋搜一列干净竖井（照抄 {@code findCleanShaftColumn}，:3431）。找不到返回 null。
     *
     * <p>★2.3.101：改成**逐圈找、找到就回**（半径 1、2、3… 由近到远）：一是语义上"最近优先"与自动宝库一致，
     * 二是性能 —— 半径放大到 {@code SHAFT_SEARCH_R}(16) 时全扫是 33×33 ≈ 1089 列 × 100+ 格 × 流体缓冲环，
     * 会卡住整帧；逐圈回退通常几列就命中。
     */
    private BlockPos findCleanVertColumn(int cx, int cz, int floorY, int maxRadius) {
        if (mc.world == null) return null;
        int lim = Math.min(maxRadius, fuyi.modid.AutoVaultRunner.SHAFT_SEARCH_R);
        // ★2.3.113（用户 2026-09-30："我降落在半山腰，你的开始下挖点还是得取在山顶啊，
        //   你要确保这个开始点它从你取了开始的那个坐标，上方不能有方块啊"）：
        //   候选列必须**整列一直到世界顶都没有方块**（`isColumnOpenToSky`），并且在所有合格候选里
        //   **取地表最高的那一列**（= 山顶，而不是半山腰；半山腰起飞会一头撞在旁边的岩壁上）。
        BlockPos best = null;
        int bestSurf = Integer.MIN_VALUE;
        int bestDist = Integer.MAX_VALUE;
        for (int r = 0; r <= lim; r++) {
            for (int dx = -r; dx <= r; dx++) {
                for (int dz = -r; dz <= r; dz++) {
                    if (r > 0 && Math.max(Math.abs(dx), Math.abs(dz)) != r) continue;
                    int x = cx + dx, z = cz + dz;
                    if (!isVertColumnClean(x, z, floorY)) continue;
                    if (columnHasLeavesOrLogs(x, z, floorY)) continue;
                    int surf = surfaceYAtLocal(x, z);
                    // ★2.3.116：候选列的"上方无遮挡"= 从**它自己的地表顶**往上到天顶全是空气
                    //   （`surfaceYAtLocal` 已含树叶/岩檐这类 motion-blocking 方块 ⇒ 有树/悬挑的列在这里被刷掉）。
                    if (!isColumnOpenToSky(x, z, surf - 1)) continue;
                    int dist = dx * dx + dz * dz;
                    if (surf > bestSurf || (surf == bestSurf && dist < bestDist)) {
                        best = new BlockPos(x, 0, z);
                        bestSurf = surf;
                        bestDist = dist;
                    }
                }
            }
        }
        return best;      // 找到的最高那列（同高取最近的）
    }

    /**
     * ★2.3.113（用户原话："你要确保这个开始点它从你取了开始的那个坐标，**上方不能有方块**"）：
     * 该列从 {@code fromY+1} 一直到世界顶（320）**必须全是空气** —— 这就是"取在山顶 / 露天的起点"，
     * 从这列起飞不会撞到旁边的岩壁。
     */
    /** ★2.6.20：上一次「全空检查」失败时，列里**第一个不是空气**的格子（诊断用；没失败则为 null）。 */
    private BlockPos skyCheckBlocker = null;

    /**
     * ★2.6.20（用户 2026-10-03："该死的你为什么不看代码在这里胡乱狗叫？！"）：查"这一列到天顶是否全空"，
     * **失败时把"第一个不是空气的格子（y + 方块名）"记下来**（{@link #skyCheckBlocker}）—— 不靠猜，
     * 下一局日志里直接能看到是哪一层、什么方块挡着。
     */
    private boolean isColumnOpenToSkyChecked(int x, int z, int fromY) {
        skyCheckBlocker = null;
        if (mc.world == null) return false;
        if (!mc.world.isChunkLoaded(x >> 4, z >> 4)) return false;
        for (int y = fromY + 1; y <= mc.world.getTopYInclusive(); y++) {
            BlockPos pos = new BlockPos(x, y, z);
            BlockState st = mc.world.getBlockState(pos);
            // ★2.6.43 修问题1（2.6.42 实跑 19:42:12~19:42:53）：**认碰撞箱** —— 高草/花/雪片这类
            //   无碰撞箱的植被不算"挡着"。旧代码只问 isAir()：tall_grass 被记成 skyCheckBlocker，
            //   该列永远"不全空" → ② 走位/③ 开挖反复打回，人卡在草丛边沿 40 秒。
            //   判据与 columnTopBlock 的 2.6.42 刀2（雪片那次）同一口径：碰撞箱为空 = 踩不实也不挡路。
            if (st.isAir() || st.getCollisionShape(mc.world, pos).isEmpty()) continue;
            skyCheckBlocker = pos;
            return false;
        }
        return true;
    }

    /**
     * ★2.3.113（用户原话："你要确保这个开始点它从你取了开始的那个坐标，**上方不能有方块**"）：
     * 该列从 {@code fromY+1} 一直到世界顶（320）**必须全是空气** —— 这就是"取在山顶 / 露天的起点"。
     * （★2.6.20：失败原因由 {@link #isColumnOpenToSkyChecked} 记录。）
     */
    private boolean isColumnOpenToSky(int x, int z, int fromY) {
        if (mc.world == null) return false;
        if (!mc.world.isChunkLoaded(x >> 4, z >> 4)) return false;
        for (int y = fromY + 1; y <= mc.world.getTopYInclusive(); y++) {
            BlockPos pos = new BlockPos(x, y, z);
            BlockState st = mc.world.getBlockState(pos);
            // ★2.6.43 修问题1：与 isColumnOpenToSkyChecked 同口径 —— 无碰撞箱的植被不算挡路（认碰撞箱）。
            if (st.isAir() || st.getCollisionShape(mc.world, pos).isEmpty()) continue;
            return false;
        }
        return true;
    }

    // ★2.3.95（用户 2026-09-28："撞脏就换干净列 居然在挖下去之后？……中途换列你给我直飞上去撞死吗？"）：
    //   `tryRelocateVertShaft`（我 2.3.93 照抄的 AutoVaultRunner.tryRelocateShaft）**整段删除** ——
    //   它的判据本身写着"只有已下挖 ≤ SHAFT_RELOCATE_DEPTH(2) 格、几乎还没挖时才允许换列"，
    //   我把它接到"挖下去之后撞到脏方块"这条路上，等于**挖下去之后还想换列** = 用户说的"中途换列"，
    //   那是斜井（要横着开洞或往回爬），不是竖井。
    //   换列现在**只剩开挖前那一次**（本方法开头的"开挖前整列预检"，照抄 AutoVaultRunner:2487-2507：
    //   锚定入口箱列 → 脏则紧邻 1 格换干净列 → 都没有才按原列挖），做完才开始往下挖。

    /**
     * ★2.3.1：玩家与入口箱之间是否**竖直无阻挡**（用来决定"能不能不挖、直接飞下去"）。
     *
     * <p>判据（两条都要满足）：
     * <ol>
     *   <li>玩家水平上就在这一列上（到箱列中心 ≤1.5 格）—— 下降是直着下去的；</li>
     *   <li>从箱顶上一格到玩家脚下一格，这一列**没有带碰撞箱的方块**（幽匿脉络这类无碰撞的不算挡）。</li>
     * </ol>
     */
    private boolean verticalLineClearTo(BlockPos chest) {
        ClientPlayerEntity p = mc.player;
        if (p == null || chest == null) return false;
        double hz = Math.hypot(chest.getX() + 0.5 - p.getX(), chest.getZ() + 0.5 - p.getZ());
        if (hz > 1.5) return false;
        int feetY = p.getBlockY();
        if (feetY <= chest.getY() + 1) return false;      // 人已经在箱顶或更低 → 没什么好飞的
        // ★2.3.26（用户："明明寻路到入口箱子上的，结果快要挖到的时候取消了寻路，换了别的地方下坠，
        //   下坠也没有开启鞘翅控制导致触发不死图腾"）：**必须"已经挖到接近入口箱的高度"才交棒**。
        //   2.3.25 日志实证：Baritone 还在往下挖（`Path goes for 97 blocks`）、人在 **y=-12.6**，
        //   而入口箱在 **y=-44** —— 只因为"这一列已经通了"就把寻路取消、把 **31 格的高空下降**交给了
        //   "空中进入"（那套只负责 chest.y+3 附近的短掉落）→ 执行器随即判"箱列竖直通道被方块挡住"
        //   跳过入口箱 → 人悬在半空、没人管 → 摔下来触发不死图腾。
        //   现在加高度闸门：脚不得高于 箱顶+1+{@value #AIR_ENTRY_ALT_MARGIN}；高出去就继续交给男中音挖下去。
        if (feetY > chest.getY() + 1 + AIR_ENTRY_ALT_MARGIN) return false;
        for (int y = chest.getY() + 1; y < feetY; y++) {
            BlockPos pos = new BlockPos(chest.getX(), y, chest.getZ());
            var st = mc.world.getBlockState(pos);
            if (!st.isAir() && !st.getCollisionShape(mc.world, pos).isEmpty()) return false;
        }
        return true;
    }

    // ================= 城内执行器（★铁律：城内 = 只有「开箱测试」那份代码） =================
    // 用户原话（2026-09-25）："在古城内完完全全使用开箱测试的代码，其他的任何代码都不要有。"
    //   → 本模块只给**数据**（哪座城、哪些候选箱、搜箱还是破箱），**代码**一律由开箱测试的相位机跑：
    //     目标清洗（禁开箱高度）、A* + 航段走廊、预规划队列、起飞/对位/驻留/掉落/走正/开箱/破箱/取物/
    //     升井/脱困/垃圾丢弃 —— 全在 startExternal() / tickExternal() / stopExternal() 里。
    //   → 本模块自己的城内循环（原 TAKEOFF/FLY_TO/DESCEND/BREAK/PICKUP/RISE 那一段）已在 2.2.10 整段删除，
    //     连同"当前是第几箱""破箱进度""上方障碍检查""近距刹车策略"这些第二份实现一起删掉。
    //     本模块**绝不允许**再长出第二份城内逻辑。

    private boolean looting = false;      // 是否已经把控制权交给城内执行器
    /** ★2.3.1：本次交接是不是"空中进入"（与入口箱之间竖直无阻挡 → 由执行器用鞘翅下降送下去）。 */
    private boolean airEntry = false;
    /** ★2.3.2：开启后第一 tick 要做"是否已在古城内"检测 / 本轮是不是"已在城内直接开箱"。 */
    private boolean needInsideCheck = false;
    private boolean insideCityStart = false;

    private ChestTest executor() {
        return Modules.get().get(ChestTest.class);
    }

    private void doLooting() {
        ChestTest ex = executor();
        if (ex == null) {
            hudError("内部错误：找不到「开箱测试」执行器，停止");
            phase = Phase.DONE;
            return;
        }
        if (!looting) {
            if (ex.isActive()) {
                hudError("「开箱测试」模块正被你自己开着：请先关掉它，再用「古城飞行」（两者不能同时驱动）");
                phase = Phase.DONE;
                return;
            }
            if (chestQueue == null || chestQueue.isEmpty()) {
                AncientCityProgressStore.markDoneCity(mc, currentCity);
                phase = Phase.EXIT_FIND;   // ★2.0.242：先找上挖列，再由男中音挖到地表
                waitTicks = 0;
                return;
            }
            // 交接前把飞行松开（★2.3.0：ElytraFlight 只在被 tick 的 tick 里动手，这里 stop ticking 它就等于闭嘴；
            //   releaseKeys 清掉它按下的前进/跳键，免得干扰执行器）
            flight.releaseKeys(mc);
            looting = true;
            // ★2.3.1：airEntry=true 时把入口箱（就是挖竖井时用的那一个）交给执行器做"空中进入"
            ex.setExitShaftColumn(exitShaftColumnForHandover());   // ★2.6.105：告诉它井列在哪，供记"井内出城拐点"
            ex.startExternal(chestQueue, lootMode.get() == LootMode.BREAK, onlyAppleChests.get(),
                airEntry ? chestQueue.get(0) : null);
            System.out.println("[古城飞行] 已交接城内执行器：" + chestQueue.size() + " 箱，模式="
                + (lootMode.get() == LootMode.BREAK ? "破箱" : "搜箱")
                + (airEntry ? "，空中进入入口箱 " + fmt(chestQueue.get(0)) : ""));
            cityEnteredThisCity = true;     // ★2.3.128-C：真的进过城了（没进过不许走"出城"）
            airEntry = false;
            return;
        }
        ex.tickExternal();
        // ★2.3.7：用户手动关掉「开箱测试」时它走的是 ChestTest.onDeactivate()，会把 externalSession 清掉；
        //   这里必须能察觉（旧写法只等 externalFinished()，于是"驱动方以为还在跑、被执行方已经收工"，
        //   表现就是"关了却还不动/不结束"）。察觉后**不标记已探索**（本轮只清了一部分箱子，下次还能再来）。
        if (!ex.isExternalSession()) {
            looting = false;
            System.out.println("[古城飞行] 城内会话已结束（很可能你手动关了「开箱测试」）→ 不标记已探索，转出城");
            phase = Phase.EXIT_FIND;
            waitTicks = 0;
            return;
        }
        if (ex.externalFinished()) {
            ex.stopExternal();
            looting = false;
            // ★2.6.134（用户 2026-10-24 原话："古城内若是到达开箱的位置，发现箱子的位置是空的，被挖掉的，
            //   直接判定为探索完成立即出城"）：**箱子位置上已不是箱子 → 不重试、不判死排队，直接出城**。
            if (ex.chestMissingEncountered()) {
                AncientCityProgressStore.markDoneCity(mc, currentCity);
                System.out.println("[古城飞行] 本城有箱子位置已被挖空/替换 → **判定探索完成，立即出城**（★2.6.134）");
                note("§a[fuyi] 箱子已不存在 → 判定本城探索完成，立即出城");
                phase = Phase.EXIT_FIND;
                waitTicks = 0;
                exitFlightStarted = false;
                exitDigAnnounced = false;
                return;
            }
            // ★2.3.91・C（用户 2026-09-28："全部修改"）：**"处理完毕"不等于"箱子搜完了"**。
            //   ChestTest.externalFinished() 的判据是"台账里没有 PENDING"，而被 skipTarget() 判死的箱子
            //   直接进 FAILED、同样离开 PENDING ⇒ "剩下的箱子全判死"也会被判成处理完毕。
            //   现场（2.3.65 那局）：8 座城的收尾统计是 `失败 3~22`、`未处理 0`（一座城 22/22 全败），
            //   全都被标成"已探索"→ 出城 → y0 补给（顺带修装备）→ 换下一座城，**永不回城**。
            //   用户原话就是"补完耐久不回去古城上挖了 / 把古城跳过了"。
            //   现在：失败数 > 0 就**不钉成已探索**（下次还会被选中回来），但同一座城最多这样放回去
            //   MAX_CITY_LEAVE_WITH_FAILS 次（这个数是我自己定的），之后仍标记已探索 —— 防死循环。
            long failed = ex.externalFailedCount();
            if (failed > 0) {
                // ★2.3.112（用户 2026-09-30："我是不是说了"再尝试一次""）：**只重试一次**（1 轮），
                //   轮数来自他的原话，不是我定的数（2.3.111 我写 3 轮 = 加料）。
                java.util.List<BlockPos> failedTargets = ex.externalFailedTargets();
                if (cityFailRetries < MAX_CITY_FAIL_RETRY_ROUNDS && !failedTargets.isEmpty()) {
                    cityFailRetries++;
                    System.out.println("[古城飞行] 古城 " + fmt(currentCity) + " 有 " + failed
                        + " 个箱子判死 → **再尝试一次**（就地重跑一轮；重试清单=" + failedTargets.size() + " 箱）");
                    note("§e[fuyi] 古城 %s 有 %d 个箱子没拿到 → 再尝试一次（就地重跑）",
                        fmt(currentCity), failed);
                    looting = true;
                    ex.setExitShaftColumn(exitShaftColumnForHandover());   // ★2.6.105：同上，重跑一轮也带上井列
                    ex.startExternal(failedTargets, lootMode.get() == LootMode.BREAK, onlyAppleChests.get(), null);
                    return;                       // 本 tick 只负责重开，下一 tick 继续驱动
                }
                int tries = cityLeaveRetries.getOrDefault(currentCity, 0) + 1;
                cityLeaveRetries.put(currentCity, tries);
                // ★2.3.113（用户 2026-09-30："我需要你解释一下为什么从古城里搜索完上来，第二次打开功能
                //   还是一味的选这个古城。"）：根因就是这里 —— 2.3.91・C 起"有失败箱 → **不标记已探索**"，
                //   于是每次启动选城时它又是最近的未探索城 ⇒ **第二次打开还是这座城**。
                //   既然"再尝试一次"也失败了，就按他的口径**标记已探索、继续下一座**（不再让下次启动
                //   又回到同一座城）。旧的"带着失败箱离城 N 次"那套（MAX_CITY_LEAVE_WITH_FAILS /
                //   cityLeaveRetries）随之作废，只留一行日志说明。
                AncientCityProgressStore.markDoneCity(mc, currentCity);
                System.out.println("[古城飞行] 古城 " + fmt(currentCity) + " 重试一次后仍有 " + failed
                    + " 个箱子判死 → **标记已探索**（这样下次启动不会又选回这座城；第 " + tries + " 次到此城）");
                note("§e[fuyi] 古城 %s 重试一次后仍有 %d 箱没拿到 → 标记已探索，继续下一座",
                    fmt(currentCity), failed);
            } else {
                long unreachable = ex.externalUnreachableCount();
                AncientCityProgressStore.markDoneCity(mc, currentCity);
                if (unreachable > 0) {
                    // ★2.6.98：结构性不可达的箱子（上方永久遮挡 / 没有竖直进入通道 / 搜索到节点上限仍无路）
                    //   不再说"再尝试一次"—— 实跑 20:33:55→20:34:04 那轮"重跑"9 秒内把同一批箱子按同一理由
                    //   又跳过了一遍，用户看到的就是"说重跑却直接回了竖井"。这里如实报"不可达"。
                    System.out.println("[古城飞行] 古城 " + fmt(currentCity) + " 有 " + unreachable
                        + " 个箱子按规则不可达（上方遮挡 / 没有竖直进入通道）→ 不重跑，标记已探索，继续下一座");
                } else {
                    System.out.println("[古城飞行] 古城 " + fmt(currentCity) + " 城内箱子处理完毕（0 个失败），标记已探索");
                }
            }
            phase = Phase.EXIT_FIND;   // ★2.0.242：先找上挖列，再由男中音挖到地表
            waitTicks = 0;
        }
    }

    // ================= 出城（★2.3.0：不再在城里飞，直接选一列上挖回地表） =================
    // 为什么不在城里飞：城内的"飞"必须由开箱测试的代码做（铁律）；而 ElytraFlight 是高空带巡航（315~500），
    // 在地下城里根本用不了。所以出城 = 挑一列干净的地面位置，让 Baritone 挖上去 —— 与"入城挖竖井"同一套工具。

    private BlockPos exitPoint = null;
    private boolean exitDigAnnounced = false;
    /**
     * ★2.6.130（用户 2026-10-24："最后一段飞行也列入规划，平飞向上飞进有井壁的段然后无缝转交上升"）：
     * 本轮出城的终点不再只到井底/门户，而是**规划到井壁段的入口格**；到点后不落地、不重新起飞，
     * 保持滑翔直接交给 {@link #doExitDig()} 的竖直上升段。
     */
    private boolean exitAirHandover = false;
    /** 空中交接后只清一次水平速度，保证竖井上升 x/z 恒定。 */
    private boolean exitAirVelocityZeroed = false;
    // ★2.6.43 修问题9：顺竖井起飞时「没看到鞘翅」的等待计时（0 = 没在等）。
    //   2.6.42 实跑 19:14:20 / 19:28:23 两次：起飞检查同一秒从「背包里有鞘翅=true」翻成「都没有」，
    //   旧代码立刻报警关功能把人留在井底；而 19:17:10 的记录证明鞘翅只是瞬时视图丢失、几秒后还在背包里。
    //   现在改为：没鞘翅 → 最多等 30 秒（期间限流打日志、每轮先关掉可能开着的界面），等到就继续起飞。
    private int exitNoElytraWaitTicks = 0;
    private static final int EXIT_NO_ELYTRA_WAIT_MAX = 600;   // 30 秒（20 tick/秒）
    // ★2.3.12（用户："离开古城你居然蠢到用走？……我从来都说的是像前面开箱一样直接飞过去的吧？"）：
    //   出城**飞过去**：由「开箱测试」竖直起飞后朝结束点**直飞**（与 2.2.9 那段 doExitFly 同一套语义），
    //   到点/飞不到都交回本模块，再由男中音从**人当前所在那一列**竖直挖到地表。
    private boolean exitFlightStarted = false;
    /** ★2026-10-27：出城飞行段「偏离竖井列回正」的冷却计数（跨 tick 保持）。 */
    private int exitRealignCd = 0;
    /**
     * ★2.6.116（用户 2026-10-22 原话："取消了你好歹回头飞到空的地方重新找路啊，
     * 放弃这一趟没有下一趟了等死吗？"）：出城飞行段失败后的**返航重规划**次数。
     * 每次失败都从当前位置重新规划再飞一次（起点变了，绕法也会变），用完才真正放弃。
     */
    private int exitFlightRetries = 0;
    private static final int MAX_EXIT_FLIGHT_RETRIES = 5;
    /** 出城飞行段的最长 tick（超时 = 就地收工挖上去，不卡死；正常由「开箱测试」自己的 600 tick 收）。 */
    private static final int EXIT_FLY_TIMEOUT = 2400;
    /**
     * ★2026-10-27：出城飞行段偏离竖井列中心超过这个距离（格）就判定为「飞偏进井壁/洞壁」，
     * 触发 {@code ChestTest.forceReplanToShaft()} 把目标重新钉回竖井列并重规划。
     * 阈值取 8 格：正常「箱子接力」飞行时人也会暂时偏离竖井列（接力箱本就不在井列上），
     * 8 格足以区分「正常接力中途」与「真正嵌进墙里」（日志里那次卡死是偏离 5.4 格，
     * 但人在岩石里的贴墙卡死远比接力中途危险，且此处只在滑翔中检测，地面卡死交给超时兜底）。
     */
    private static final double EXIT_FLY_REALIGN_DIST = 8.0;
    /** 回正重规划的冷却（tick）：避免每 tick 都触发 replan 烧光额度。 */
    private static final int EXIT_FLY_REALIGN_COOLDOWN = 60;

    // ================= ★2.3.36：y0 自动补给（挂在这条「出城上挖」路上） =================
    /**
     * 用户原话："在古城飞行中，增加相同的自动补给，但是它的开启时机在 y0。其他的部分和自动宝库的流程
     * 一样，照搬即可。……先是将附魔金苹果装入战利品盒……然后是依次补给图腾到 gui 上的图腾数，烟花依旧
     * 补给到三组，然后修补装备，不补给食物。"
     *
     * <p>组件自成一体的新类 {@link CitySupplyRunner}（自挖 3×3×2 → 正中放末影箱 → 装附魔金苹果 →
     * 图腾/烟花/修补 + 物品栏快照复原），**没有改动自动宝库/开箱测试的任何代码**。
     * 触发点：{@link #doExitDig()} 里，玩家脚底 y ≥ {@link CitySupplyRunner#TRIGGER_Y}（=0）时中断上挖就地补给；
     * 补给结束（成功或放弃）后继续原本的上挖到地表。每座城一次（进 EXIT_FIND 时复位）。
     */
    private final CitySupplyRunner citySupply = new CitySupplyRunner();
    /** ★2.3.37：本城是否已经提示过"开关关着、跳过补给"（每座城一次，避免每 tick 刷屏）。 */
    private boolean y0SupplyOffAnnounced = false;

    // ================= ★2.3.40 ⑤：入城下挖段换上下界合金胸甲 =================
    /**
     * <b>用户原话</b>："出城下落之后，开始下挖阶段就换上胸甲，直到进古城开始搜箱。"
     *
     * <p>挂点 = {@link #doEnterDig()} 的起点（即 {@code Phase.ENTER_DIG} 进入后每 tick 的第一件事，
     * 换装是网络事务需按 tick 推进）；一直穿着，直到把控制权交给「开箱测试」开始搜箱
     * （{@code Phase.LOOTING} 开始）为止 —— 那一刻起本模块不再管胸甲，按城内原有逻辑处理。
     * 复用 {@code ElytraFlight.ensureChestplateEquipped(MinecraftClient)} 这个**已存在的 public** 工具
     * （ElytraFlight 一字未改）；找不到胸甲只打日志继续下挖，绝不卡住。
     */
    private boolean enterDigChestDone = false;    // 本座城这次入城下挖是否已经给出"换胸甲"的结论
    private int enterDigChestTries = 0;           // 已经尝试换装多少 tick（到上限就放弃并打日志）
    /** ★2.6.172：界面开着导致"本拍不换甲"的日志只打一次（避免每 tick 刷屏）。 */
    private boolean enterDigScreenLogged = false;
    /** ★2.6.33 甲：一发 SWAP 之后的复检间隔（10 tick 才发下一发 —— 铁律"绝不每 tick 连发"）。 */
    private int enterDigSwapCd = 0;
    /** 我定的上限：换装最多尝试 40 tick（换装是 clickSlot + 10 tick 冷却，40 tick 足够走完两轮）。 */
    private static final int ENTER_DIG_CHEST_MAX_TRIES = 40;

    /**
     * ★2.3.40 ⑤：入城下挖开始 → 换上下界合金胸甲。
     *
     * <p>三种结局都打日志：① 已经穿着；② 本次换上了（或已发出换装包）；③ 背包里没有 / 尝试超限 →
     * 保持当前穿着继续下挖（不卡住）。
     */
    /**
     * ★2.6.185：用 clickSlot SWAP 把背包里的下界合金胸甲换进胸槽（playerScreenHandler 的 6 号位）。
     *
     * <p>为什么不用「中转→右键」：那条多拍流程实测会空转（`槽 1 → 快捷栏 1`，源=目标），
     * 连发三次都到不了右键那一步，40 tick 后整段放弃 —— 玩家就一直穿着鞘翅下挖。
     *
     * @return true = 本拍已经发出换甲点击（下一拍由调用方复检是否真的穿上）
     */
    private boolean equipChestplateBySwap(ClientPlayerEntity p) {
        if (mc.interactionManager == null) return false;
        // ★2.6.190（用户 2026-10-29："进入古城又是胸甲鞘翅来回换"）：用**本城一次性**标记兜住。
        //   2.6.186 的 `enterDigChestDone = true` 会被别处（入城落地段收工 / 飞到了落地的出口）
        //   每重新进一次 ENTER_DIG 就清成 false ⇒ 换甲又跑一遍 ⇒ 与起飞的 ensureElytra 拉锯
        //   （日志 09:26:22/24/25/26/28/29/32，每 ~29 tick 一对）。这里改用"城市键"记，谁都清不掉。
        String cityKey = currentCity == null ? null : currentCity.toString();
        if (cityKey != null && cityKey.equals(chestSwappedCityKey)) return false;
        if (p.getEquippedStack(net.minecraft.entity.EquipmentSlot.CHEST).getItem()
                == Items.NETHERITE_CHESTPLATE) {
            return false;                       // 已经穿着，无需动作
        }
        int src = -1;
        for (int i = 0; i < 36; i++) {
            if (p.getInventory().getStack(i).getItem() == Items.NETHERITE_CHESTPLATE) { src = i; break; }
        }
        if (src < 0) return false;              // 身上没有胸甲 → 交给下面的原逻辑去报"没有"
        if (!fuyi.modid.supply.SlotUtil.clicksReady(mc, p)) return false;   // 幽灵容器/光标有残留
        int syncId = p.playerScreenHandler.syncId;
        if (src >= 9) {                          // 主背包 → 先挪进快捷栏（SWAP 的 button 只能是 0..8）
            int hb = -1;
            for (int k = 0; k < 9; k++) {
                if (p.getInventory().getStack(k).isEmpty()) { hb = k; break; }
            }
            if (hb < 0) hb = p.getInventory().getSelectedSlot();
            mc.interactionManager.clickSlot(syncId, fuyi.modid.supply.SlotUtil.screenSlot(src), hb,
                SlotActionType.SWAP, p);
            src = hb;
        }
        mc.interactionManager.clickSlot(syncId, 6, src, SlotActionType.SWAP, p);
        // ★2.6.186（用户 2026-10-29："进入古城之后一直在鞘翅和胸甲之间切换"）：
        //   换甲成功就**立刻记"本城已完成"**，不再每拍复检。否则遇到"入城落地段把飞行交给开箱测试"
        //   的时段（它会自己把鞘翅穿回去）就变成 胸甲→鞘翅→胸甲→鞘翅 的拉锯
        //   （日志 08:17:12 t=13/t=16、08:17:14 t=55/t=56 两对）。
        enterDigChestDone = true;
        chestSwappedCityKey = cityKey;   // ★2.6.190：本城已换过，任何人清 enterDigChestDone 都不会再换第二次
        System.out.println("[古城飞行] 入城下挖开始：clickSlot SWAP 下界合金胸甲 → 胸槽(6)（源=快捷栏 " + src + "）");
        return true;
    }

    private void equipChestplateForEnterDig() {
        ClientPlayerEntity p = mc.player;
        if (p == null || enterDigChestDone) {
            return;
        }
        // ★2.6.185（用户 2026-10-28："补给完不从鞘翅换回胸甲，被爬行者炸掉一条命"）：
        //   日志铁证：补给阶段为了修鞘翅，鞘翅被换进胸槽（「换到胸甲槽参与修补」），补给完没有换回；
        //   而下挖段的换甲走的是「中转→右键」多拍流程，实测会死循环（`槽 1 → 快捷栏 1` 源=目标空转，
        //   连发 3 次到不了右键，40 tick 后放弃）→ 一直穿鞘翅下挖。
        //   这里改为**一条 clickSlot SWAP 直接换进胸槽(6 号位)**：先（必要时）把胸甲挪到快捷栏，
        //   再用 SWAP 把快捷栏那格和胸槽对调 —— 不切手持、不发右键、不依赖多拍状态机。
        if (equipChestplateBySwap(p)) {
            return;      // 下一拍复检：胸槽已是胸甲 → 走下面的"无需换装"分支
        }
        // ★2.6.183：**撤掉进食守卫**。它在井里等于永久阻塞（AutoEat 一直在进食），
        //   2.6.177 那版就因此一次都没换成功（22:32:14 起「正在进食…暂停换手」连刷）。
        //   换甲是一次性 ~1 秒的动作，做完继续吃；比"穿着鞘翅被怪打爆图腾"划算得多。
        // ★2.6.179（用户 2026-10-28："只有空中降落进入下挖的阶段才需要换甲"）：
        //   2.6.172 我在这里加了「界面开着就不换甲」，结果他挂机时开着 Esc 菜单（class_433），
        //   整局一次都没换成（日志 186 条「界面开着（class_433）→ 不换胸甲」）。**撤掉这条守卫**：
        //   暂停菜单/背包开着并不影响 playerScreenHandler 上的 clickSlot，真正要防的只是
        //   「幽灵容器」（下面那条 foreignScreen 检查）和光标有残留（equipStackByUsePacket 内已判）。
        enterDigScreenLogged = false;
        // ★2.6.172：客户端挂着别人/别处留下的容器（幽灵容器）→ 点击会被整包丢弃
        //   （"Ignoring click in mismatching container"）。先正确关掉它，下一拍再换。
        if (fuyi.modid.supply.SlotUtil.foreignScreen(p)) {
            fuyi.modid.supply.SlotUtil.recoverForeignScreen(mc);
            return;
        }
        // ★2.6.33 甲：本方法改走 SWAP 后**不再调用** `flight.ensureChestplateEquipped`（那条路走
        //   QUICK_MOVE，正是"槽被占就整段跳过"的死路），所以原本为它服务的 `flight.tickEquipCooldown()`
        //   一并撤掉 —— 换装节奏改由本方法自己的 `enterDigSwapCd`（10 tick 一发）控制。
        ItemStack chest = p.getEquippedStack(net.minecraft.entity.EquipmentSlot.CHEST);
        if (chest.getItem() == Items.NETHERITE_CHESTPLATE) {
            enterDigChestDone = true;
            System.out.println("[古城飞行] 入城下挖开始：胸甲槽已穿着下界合金胸甲（无需换装；将一直穿着直到进古城开始搜箱）");
            return;
        }
        // ★2.6.32 项3（用户裁定"123" + "只改古城线"）：**先确认背包里确实有下界合金胸甲，再动胸槽**。
        //   顺序必须在"清空胸槽"之前 —— 否则玩家没有下界合金、身上是件钻石胸甲时，会先把好好的
        //   胸甲脱掉、然后才发现无甲可换（等于白脱一件）。
        if (!hasNetheriteChestplate(p)) {
            // ★2.6.160（12:29:03 实跑：先打两行「[换槽] 右键 下界合金胸甲：槽 1 → 快捷栏 8（中转+切槽）」，
            //   紧接着就判「身上没有下界合金胸甲 → 不换装」—— 中转把胸甲挪走了、这次扫描扫不到，
            //   于是自己把它弄丢又宣布"没有"，全程穿着鞘翅下挖）：
            //   **先看光标有没有残留** —— 中转留下的东西在光标上不算"没有"，继续重试把它放回去/装上。
            var cursor = p.currentScreenHandler.getCursorStack();
            boolean cursorHasIt = cursor != null && !cursor.isEmpty()
                && cursor.getItem() == Items.NETHERITE_CHESTPLATE;
            if (cursorHasIt && enterDigChestTries < ENTER_DIG_CHEST_MAX_TRIES) {
                enterDigChestTries++;
                System.out.println("[古城飞行] 入城下挖开始：胸甲在**光标**上（中转残留）→ 不判没有，继续放回/装上（第 "
                    + enterDigChestTries + " 次）");
                enterDigSwapCd = 0;   // 下一 tick 立刻重试
                return;
            }
            enterDigChestDone = true;
            System.out.println("[古城飞行] 入城下挖开始：身上没有下界合金胸甲（背包/副手"
                + (cursorHasIt ? "/光标（重试用完）" : "/光标") + "都没有，胸甲槽="
                + chest.getItem() + "）→ 不换装，保持当前穿着继续下挖（不卡住）");
            return;
        }
        enterDigChestTries++;

        // ★2.6.35 11（用户裁定原话："12-B不改，其他改了。改完编译。"；原诉求："手持胸甲右键不就换上
        //   去了？为什么要舍近求远多此一举？"）：**SWAP → 原版手持右键**。
        //   流程改为 `ElytraFlight.equipStackByUsePacket`：中转（SWAP 进空闲快捷栏 + 切槽）→
        //   手持后发 `PlayerInteractItemC2SPacket`（服务端原生 Equipable 装进胸槽）→ 切回原手持槽。
        //   胸槽被占也必成功（原版右键语义），且手里挖矿的镐子用完原样切回。
        //
        //   节奏仍保留 **10 tick 一发**（用户铁律："之前的修改者总是喜欢使用额外的发包导致问题…
        //   你要谨慎考察是否是发包问题导致的" —— 绝不每 tick 连发），40 tick 上限 = 最多 4 发，
        //   两步流程（中转+右键）20 tick 即可走完。
        //
        //   **真假成功仍交给方法开头那句复检**（`chest.getItem() == NETHERITE_CHESTPLATE` 才置 done），
        //   本段**绝不**自行置 `enterDigChestDone` —— 那是未裁定项②"假成功"的病灶，不碰。
        //
        //   这条只改古城线：`ensureChestplateEquipped` 本体一字未动（`AutoVaultRunner.java:2436 / :8659`
        //   自动宝库线共用），本方法现已不再调用它；鞘翅 SWAP（equipElytraBySwap，2.6.34 实测 7/7）
        //   保留不动，本条只换胸甲的换装方式。
        if (enterDigSwapCd > 0) {
            enterDigSwapCd--;
        } else {
            int swapRet = ElytraFlight.equipStackByUsePacket(mc,
                s -> s.isOf(Items.NETHERITE_CHESTPLATE), "下界合金胸甲");
            if (swapRet == 1) {
                System.out.println("[古城飞行] 入城下挖开始：已发【决定性】右键使用包（第 " + enterDigChestTries
                    + " tick；胸槽原为 " + chest.getItem() + "）→ 下一 tick 由方法开头复检确认真穿上");
            } else if (swapRet == 0) {
                System.out.println("[古城飞行] 入城下挖开始：已发【中转】（第 " + enterDigChestTries
                    + " tick，SWAP 进空闲快捷栏/切槽）→ 下一发（10 tick 后）右键");
            } else {
                System.out.println("[古城飞行] 入城下挖开始：本轮右键流程未发出（断线/容器开着/光标有残留/背包没找到）"
                    + " → 下 tick 重试");
            }
            enterDigSwapCd = 10;
        }
        if (enterDigChestTries >= ENTER_DIG_CHEST_MAX_TRIES) {
            enterDigChestDone = true;
            System.out.println("[古城飞行] 入城下挖开始：右键换装尝试 " + enterDigChestTries
                + " tick 仍未穿上 → 保持当前穿着继续下挖（不卡住）");
        }
    }

    /** ★2.3.40 ⑤：背包(0..35)/副手里有没有下界合金胸甲（用来区分"没有胸甲"与"换装冷却中"）。 */
    private boolean hasNetheriteChestplate(ClientPlayerEntity p) {
        var inv = p.getInventory();
        for (int i = 0; i < inv.size(); i++) {
            if (inv.getStack(i).getItem() == Items.NETHERITE_CHESTPLATE) {
                return true;
            }
        }
        return false;
    }

    // ================= ★2.3.41 ④：彗星（Meteor）自带「自动吃 / 杀戮光环」随相位联动 =================
    /**
     * <b>用户原话</b>："进入下挖阶段，自动开启原版彗星的自动吃和杀戮光环，进入古城关闭，离开古古城开启，
     * 起飞阶段关闭。"
     *
     * <p>控制的就是彗星自带的这两个模块：{@code systems.modules.player.AutoEat}（自动吃）与
     * {@code systems.modules.combat.KillAura}（杀戮光环）。四个时机（全部挂在相位上）：
     * <ol>
     *   <li>{@link Phase#ENTER_DIG} 开始（{@code doEnterDig()} 起点）→ <b>开启</b>两个；</li>
     *   <li>{@link Phase#LOOTING} 开始（交接给「开箱测试」开始搜箱那一刻）→ <b>关闭</b>两个；</li>
     *   <li>{@link Phase#EXIT_FIND} 开始（离开古城、进入出城流程）→ <b>开启</b>两个；</li>
     *   <li>{@link Phase#TAKEOFF} 与 {@link Phase#ENTER_FLY}（起飞阶段 / 飞行）→ <b>关闭</b>两个。</li>
     * </ol>
     * 其余相位（SELECT / DIG_UP / EXIT_FLY / EXIT_DIG / DONE）**不动**这两个模块的状态。
     *
     * <p>实现在 {@link #onTick} 里按「相位变化」触发：同一相位只处理一次（不刷屏）；每次切换都打日志
     * （哪个模块 → 开/关，因为哪个相位）；模块本来就已经是目标状态时只打一行说明、不做动作
     * （关闭一个已经关着的模块不会报错）。**只动这两个模块的开/关**，不改它们的任何设置、不碰别的模块。
     *
     * <p><b>如实登记</b>：本工程依赖的 Meteor（1.21.8-SNAPSHOT）里 {@code Module} 只有
     * {@code toggle()} / {@code isActive()}，**没有** {@code enable()/disable()}（已用 javap 核验），
     * 所以这里按本工程既有写法（{@code AutoVaultRunner} / {@code TestSupplyRunner}）用
     * {@code if (m.isActive() != want) m.toggle();} 实现"开/关"。
     */
    private Phase cometPhase = null;
    /** ★2.6.176：离开“下挖/500 以上平飞”后，AutoEat 若还在进食，允许它把这一口吃完的最多 tick 数。 */
    private int autoEatEatingGraceTicks = 0;
    private int autoEatStateTicks = 0;
    private int autoEatNoUseTicks = 0;
    private int autoEatOverUseTicks = 0;
    private int autoEatWatchdogCooldownTicks = 0;
    private static final int AUTO_EAT_STATE_MAX_TICKS = 160;
    private static final int AUTO_EAT_NO_USE_MAX_TICKS = 12;
    private static final int AUTO_EAT_USE_MAX_TICKS = 80;
    private static final int AUTO_EAT_OVER_USE_MAX_TICKS = 10;
    private static final int AUTO_EAT_RESTART_COOLDOWN_TICKS = 100;

    /**
     * ★2.6.153（用户 2026-10-25："在勾选联动杀戮光环的情况下，只有下挖的时候才联动杀戮光环，
     * 其他的时候（尤其是竖井起飞的阶段，因为会不发烟花）需要关闭；在勾选联动自动吃的时候，
     * 只有下挖和在 500m 以上进入滑翔的时候开启自动吃，其他时候关闭"）：
     * **联动改成"按当前在干什么"逐拍判定**，不再按相位变化。
     *
     * <p>老写法只在相位**切换**时动作，于是杀戮光环在 ENTER_DIG 打开后会一路带到
     * EXIT_FIND → EXIT_FLY（竖井起飞）→ EXIT_DIG，全都不关；自动吃同理。
     *
     * <ul>
     *   <li>杀戮光环：只在**下挖**（ENTER_DIG / EXIT_DIG）开，其余全关；</li>
     *   <li>自动吃：**下挖** 或 **在 y ≥ 500 的滑翔**（高空平飞）时开，其余全关。</li>
     * </ul>
     * 只动这两个模块，且只在状态真的需要变化时才 toggle（不刷屏、不反复开关）。
     */
    /**
     * ★2.6.182（用户第三次强调："把自动吃权限调最高！为什么还是拿着食物杀戮！"）：
     * 进食期间**硬性关闭**杀戮光环 —— 不管它当时是开着的还是这一拍被相位同步打开的。
     */
        /** ★2.6.235：是否"自动吃模块正在吃"（用模块自身状态，避免 isUsingItem 残留把逻辑冻死）。 */
        private boolean autoEatIsEating() {
            try {
                var ae = meteordevelopment.meteorclient.systems.modules.Modules.get()
                    .get(meteordevelopment.meteorclient.systems.modules.player.AutoEat.class);
                return ae != null && ae.isActive() && ae.eating;
            } catch (Throwable ignored) { return false; }
        }

    private void syncCometModulesByAction() {        // ★2.6.168（用户 2026-10-26："自动吃的开启时机还是不对，在竖井起飞的阶段还是开启了，
        // ★2.6.260：进食时不再跳过整个同步。AutoEat 的相位开关仍要正常执行，
        // 杀戮光环则在同一处按 eatingNow 强制 want=false；吃完后由同一套相位规则恢复。
        if (autoEatWatchdogCooldownTicks > 0) {
            autoEatWatchdogCooldownTicks--;
        }
        boolean autoEatSuppressed = autoEatWatchdogCooldownTicks > 0;

        //   我明确要求，只有下挖和滑翔阶段才开启，其余时候都是关闭"）：
        //   用**显式闩锁** shaftRising 标记"正在竖井起飞/上升"，不再靠 phase/gliding 猜 ——
        //   上升段本来就是滑翔态、y 也会冲过 500，之前就是这么被误判成"高空平飞"的。
        boolean rising = shaftRising || exitRisen || (mc.player != null && mc.player.isGliding() && phase == Phase.EXIT_DIG);
        boolean digging = phase == Phase.ENTER_DIG || (phase == Phase.EXIT_DIG && !rising);
        // ★2.6.240（城内不许开自动吃 —— 2.6.238 是我改出来的回归）：**"在滑翔"不等于"在飞往古城"。**
        //   2.6.238 把判据从 "y ≥ 500" 放宽成 "只要 isGliding()"，可**城内悬停开箱同样是滑翔态**：
        //   2026-11-03 16:34:57 实跑铁证 `相位=FLY，偏移=74.01 格，滑翔=true`（人在古城里、目标箱 74 格外），
        //   紧接着就是 `自动吃 → 开启（滑翔中（平飞/巡航））` —— 之前从没出现过，就是这次改的。
        //   旧代码的 `y ≥ 500` 事实上充当了"城内护栏"（城内都在 y=-50 上下），我把它一并删掉了。
        //   现在只认"飞往古城那一段"：ENTER_FLY / TAKEOFF；LOOTING 与 EXIT_FIND/FLY/DIG 全在城内 → 一律关。
        //   （杀戮光环走的是下面的 digging，本来就不含城内相位，未受影响。）
        boolean flyingToCity = phase == Phase.ENTER_FLY || phase == Phase.TAKEOFF;
        boolean highGlide = !rising && flyingToCity && mc.player != null
            && mc.player.isGliding();
        boolean eatingNow = !autoEatSuppressed && autoEatIsEating();
        if (eatingNow) {
            autoEatStateTicks++;
            boolean actualUse = false;
            int itemUseTicks = 0;
            try {
                actualUse = mc.player != null && fuyi.modid.supply.SlotUtil.isEating(mc.player);
                itemUseTicks = mc.player == null ? 0 : mc.player.getItemUseTime();
            } catch (Throwable ignored) {
            }
            autoEatNoUseTicks = actualUse ? 0 : autoEatNoUseTicks + 1;
            autoEatOverUseTicks = actualUse && itemUseTicks > AUTO_EAT_USE_MAX_TICKS
                ? autoEatOverUseTicks + 1 : 0;
            if (autoEatStateTicks >= AUTO_EAT_STATE_MAX_TICKS
                    || autoEatNoUseTicks >= AUTO_EAT_NO_USE_MAX_TICKS
                    || autoEatOverUseTicks >= AUTO_EAT_OVER_USE_MAX_TICKS) {
                System.out.println("[古城飞行][进食看门狗] AutoEat 状态异常持续 " + autoEatStateTicks
                    + " tick（连续未使用 " + autoEatNoUseTicks + " tick，物品使用时长 "
                    + itemUseTicks + " tick）→ 强制停止残留使用、关闭 AutoEat，并抑制 "
                    + AUTO_EAT_RESTART_COOLDOWN_TICKS + " tick，禁止同拍重开");
                try {
                    AutoEat stuck = Modules.get().get(AutoEat.class);
                    if (stuck != null && stuck.isActive()) stuck.toggle();
                } catch (Throwable ignored) {
                }
                try {
                    if (mc.options != null && mc.options.useKey != null) {
                        mc.options.useKey.setPressed(false);
                    }
                    if (mc.player != null && mc.player.isUsingItem()
                            && mc.interactionManager != null) {
                        mc.interactionManager.stopUsingItem(mc.player);
                    }
                } catch (Throwable ignored) {
                }
                eatingNow = false;
                autoEatSuppressed = true;
                autoEatWatchdogCooldownTicks = AUTO_EAT_RESTART_COOLDOWN_TICKS;
                autoEatStateTicks = 0;
                autoEatNoUseTicks = 0;
                autoEatOverUseTicks = 0;
            }
        } else {
            autoEatStateTicks = 0;
            autoEatNoUseTicks = 0;
            autoEatOverUseTicks = 0;
        }
        if (cometLinkKillAura.get()) {
            boolean wantAura = digging && !eatingNow;
            applyCometModule(Modules.get().get(KillAura.class), "杀戮光环", wantAura,
                eatingNow ? "自动吃正在进食（最高优先）"
                    : (digging ? "正在下挖" : (rising ? "竖井起飞/上升中" : "不在下挖（飞行/搜箱一律关）")));
        }
        if (cometLinkAutoEat.get()) {
            AutoEat autoEat = Modules.get().get(AutoEat.class);
            // ★2.6.176：城内 HOLD 期间 AutoEat 归「开箱测试」管（它在箱子正上方停顿 1 秒时
            //   特意开自动吃，开箱前再关）。这里若还按“下挖/500 以上平飞”逐拍关，会把它刚开的
            //   自动吃当场关掉 —— 一口 32 tick 永远吃不完，正是“进食时间过短”的根因之一。
            ChestTest holdOwner = executor();
            boolean holdOwnsAutoEat = holdOwner != null && holdOwner.isActive()
                && holdOwner.ownsAutoEatForHold();
            if (holdOwnsAutoEat) {
                return;
            }
            boolean wantEat = !autoEatSuppressed && (digging || highGlide);
            String eatWhy = autoEatSuppressed ? "看门狗刚关闭卡住的 AutoEat，抑制重开"
                : digging ? "正在下挖"
                : (highGlide ? "滑翔中（平飞/巡航）"
                : (rising ? "竖井起飞/上升中" : "既没下挖也没在滑翔"));
            // ★2.6.176：旧代码在“刚离开下挖/500 以上平飞”的那一拍就立刻关 AutoEat，
            //   哪怕它刚起手、一口 32 tick 还没吃完；关掉时 stopEating 会换槽/松键，
            //   下一拍条件又满足再开，表现为“进食时间过短 / 放下食物后还一直发食物的包”。
            //   现在只额外等“正在 eating”这一口（最多 5 秒），吃完下一拍立刻关；没在吃就不等。
            if (!wantEat && autoEat != null && autoEat.isActive() && autoEat.eating
                    && autoEatEatingGraceTicks < 100) {
                autoEatEatingGraceTicks++;
                wantEat = true;
                eatWhy = "刚离开下挖/滑翔，但还在进食 → 等这一口吃完";
            } else if (wantEat || autoEat == null || !autoEat.eating) {
                autoEatEatingGraceTicks = 0;
            }
            applyCometModule(autoEat, "自动吃", wantEat, eatWhy);
        }
    }

    /** ★2.6.153：状态真的变了才 toggle（避免每拍开关 + 日志刷屏）。 */
    private void applyCometModule(Module m, String label, boolean want, String why) {
        if (m == null) return;
        if (m.isActive() == want) return;
        m.toggle();
        System.out.println("[古城飞行][彗星联动] " + label + " → " + (want ? "开启" : "关闭") + "（" + why + "）");
    }

    /** ★2.3.41 ④：开/关「自动吃」与「杀戮光环」两个彗星模块（只动这两个）。 */
    private void setCometSwitch(boolean on, String why) {
        // ★2.6.104（用户要求"加上可以选择的勾选项"）：按勾选逐个放行；没勾的那个一律不碰。
        if (cometLinkAutoEat.get()) {
            setCometModule(Modules.get().get(AutoEat.class), "自动吃", on, why);
        } else {
            skipCometModule("自动吃", why);
        }
        if (cometLinkKillAura.get()) {
            setCometModule(Modules.get().get(KillAura.class), "杀戮光环", on, why);
        } else {
            skipCometModule("杀戮光环", why);
        }
    }

    /** ★2.6.104：这个模块的联动勾选是关的 → 不动它，只打一行说明（只在相位切换时调用，不刷屏）。 */
    private void skipCometModule(String label, String why) {
        System.out.println("[古城飞行][彗星联动] " + label + "：联动勾选已关 → 不动它（因为" + why + "）");
    }

    /** ★2.3.41 ④：单个模块的开关 + 日志（已经是目标状态就不动它，只打一行说明）。 */
    private void setCometModule(Module m, String label, boolean on, String why) {
        if (m == null) {
            System.out.println("[古城飞行][彗星联动] " + label + "：本 Meteor 里找不到这个模块 → 跳过（因为" + why + "）");
            return;
        }
        // ★2.6.177（用户 2026-10-28："把自动吃的优先级设置最高！为什么杀戮光环会和自动吃抢？！
        //   导致拿着食物打怪"）：**进食期间绝不允许把杀戮光环打开**。AutoEat 自己在进食时会把
        //   KillAura 暂停（pause-auras），而本模块按相位每拍同步会把它又打开 ⇒ 两边打架、
        //   KillAura 拿着主手的食物去攻击。这里直接挡掉"开启"这一半（关闭永远放行）。
        if (on && m instanceof KillAura) {
            boolean eatingNow = false;
            try {
                eatingNow = mc.player != null && fuyi.modid.supply.SlotUtil.isEating(mc.player);
            } catch (Throwable ignored) {
            }
            if (eatingNow) {
                if (!killAuraHoldBackLogged) {
                    killAuraHoldBackLogged = true;
                    System.out.println("[古城飞行][彗星联动] 杀戮光环：正在进食（自动吃最高优先）→ 暂不开启，吃完再同步");
                }
                return;
            }
            if (killAuraHoldBackLogged) {
                killAuraHoldBackLogged = false;
                System.out.println("[古城飞行][彗星联动] 杀戮光环：进食结束 → 恢复按相位同步");
            }
        }
        if (m.isActive() == on) {
            System.out.println("[古城飞行][彗星联动] " + label + " 当前已经是「" + (on ? "开启" : "关闭")
                + "」状态 → 不做动作（因为" + why + "）");
            return;
        }
        m.toggle();
        System.out.println("[古城飞行][彗星联动] " + label + " → " + (on ? "开启" : "关闭")
            + "（因为" + why + "）；现在 isActive=" + m.isActive());
    }

    private boolean hasSculkSensorOrShrieker(int x, int y, int z) {
        var st = mc.world.getBlockState(new BlockPos(x, y, z));
        return st.isOf(net.minecraft.block.Blocks.SCULK_SENSOR)
            || st.isOf(net.minecraft.block.Blocks.CALIBRATED_SCULK_SENSOR)
            || st.isOf(net.minecraft.block.Blocks.SCULK_SHRIEKER);
    }

    /** 结束点周围 (2r+1)² 水平范围内是否干净（只看方块本身，不看地形是否平整）。 */
    private boolean exitAreaClean(int cx, int cz, int r, int y) {
        for (int dx = -r; dx <= r; dx++) {
            for (int dz = -r; dz <= r; dz++) {
                for (int dy = -8; dy <= 8; dy++) {      // 竖直留 ±8 窗口：感测体/尖啸体通常贴地
                    if (hasSculkSensorOrShrieker(cx + dx, y + dy, cz + dz)) return false;
                }
            }
        }
        return true;
    }

    /**
     * 挑一列「干净」的位置用来上挖回地表：以城中心为圆心，在「结束点搜索半径」内从远到近找，
     * 要求该点 (2×安全半径+1)² 的水平范围里没有 幽匿感测体/校准幽匿感测体/尖啸体（不管地形平不平）。
     * 找不到就用**自己脚下这一列**（也照样能上挖）。
     *
     * <p>★2.3.12（用户："离开古城你居然蠢到用走？……我从来都说的是像前面开箱一样直接飞过去的吧？"）：
     * 挑完这一列之后**飞过去**（{@link Phase#EXIT_FLY}，照 2.2.9 的 `doExitFly` 语义：
     * 朝结束点直飞、到点收工），**不再走过去**。2.3.11 我拿"箱子/悬停格"那套规则去验这一列，
     * 结果必然被判"周边太窄/正上方遮挡"而退回走路（实测日志：`悬停格 … 周边太窄 → 跳过 → 未到位，按原路走过去挖`），
     * 那一版的做法已整段撤掉：直飞不要求终点可悬停。
     */
    private void doExitFind() {
        ClientPlayerEntity p = mc.player;
        if (currentCity == null) { phase = Phase.SELECT; return; }
        // ★2.6.116：进入本城的出城流程 = 返航重规划额度重新计（失败后"回头重新找路"用）。
        exitFlightRetries = 0;
        // ★2.6.130：本轮出城默认仍是老路（到门户/井底后下降），只有找到井壁段入口才切空中交接。
        exitAirHandover = false;
        exitAirVelocityZeroed = false;
        // ★2.3.128-B/C（用户 2026-09-30："为什么这么多次了还是补给完上挖，打印了还寻路，为什么还留着这代码？！"
        //   以及"我进入城市搜索完了吗就去下一座城市"）：**没真正进过城的城，不许走"出城"这条路**。
        //   现场（`latest.log` 20:20:24-20:21:25）：人还在下挖（y=51→7），y0 补给中止后直接
        //   `男中音上挖：goal=…（挖到地表）` —— 城一次都没进，人就往地表爬、接着就会换下一座城。
        //   判据只看事实：`cityEnteredThisCity`（是否把控制权交给过「开箱测试」的城内会话）+ 还有箱子要开。
        if (!cityEnteredThisCity && chestQueue != null && !chestQueue.isEmpty()) {
            System.out.println("[古城飞行] 本城还没进过城（没交接给「开箱测试」）→ **不走出城/不上挖**，"
                + "回到下挖继续挖到入口箱（★2.3.128-B/C 闸门）");
            supplyTriggeredFromDescent = false;
            vertDigStarted = false;          // 垂直下挖：重新就位后继续往下挖
            vertDigWalkGoal = null;
            phase = Phase.ENTER_DIG;
            waitTicks = 0;
            return;
        }
        // ★2.3.114（用户 2026-09-30："为什么还是男中音上挖"）：**不再看设置项** —— 只要本次记着入城竖井列，
        //   出城一律**顺着这条竖井回地表**。（2.3.113 我只把默认值改成 SHAFT_RETURN，但 Meteor 的
        //   已保存配置里旧值仍是「新挖一列」⇒ 他那边还是男中音上挖；这次直接把这个分支变成唯一路径。
        //   他原话："我挖竖井的意义是什么，不就是为了快速出入吗？"）
        // ★2.6.72（用户 2026-10-13："2为什么寻路到了竖井之后长时间在空中卡死，落地后出现男中音选框，
        //   已经落到竖底部不起飞？"）：
        //   **记下的出城拐点优先于一切，**`enterShaftColumn` 为 null 也照样用它。
        //   2.6.70 实跑 22:37–22:42 取证：那一局 `enterShaftColumn` 是 null，于是掉进下面
        //   「本次没有入城竖井记录 → 退回另找一列上挖」那条老路 ——
        //     「结束点 -470782,-20,-141217（距城中心 2 格；…列里 y=-20 能待）」
        //     → 出城飞行段落在 -470782,-32,-141217（**明明就在竖井列里**）
        //     → 然后走的是「上挖到地表」，连打十几行「上挖卡死 → 重发 #surface 目标 -470782,-46,-141217
        //       （人现在 y=-47）」，人在井底弹了十几秒才上去 —— 男中音选框就是它。
        //   而那一局明明记过拐点：22:39:57「★2.6.57 记下出城拐点 -470782,-41,-141217」。
        //   根因：**拐点查找被我写在了 `enterShaftColumn != null` 里面**，竖井记录一丢就整段跳过。
        ChestTest cornerHolder = executor();
        BlockPos entryCorner = (cornerHolder == null) ? null : cornerHolder.entryExitCorner();
        if (entryCorner != null && enterShaftColumn != null
                && (entryCorner.getX() != enterShaftColumn.getX()
                    || entryCorner.getZ() != enterShaftColumn.getZ())) {
            // ★2.6.60 兜底核对：万一还有别的路径带着上一座城的拐点过来，这一句会说清楚为什么不用它。
            System.out.println("[古城飞行] ★2.6.60 兜底：记下的出城拐点 " + fmt(entryCorner)
                + " 与本城竖井列 " + enterShaftColumn.getX() + "," + enterShaftColumn.getZ()
                + " 对不上 → 这一格不用（本城第一程重记的那一格为准）");
            entryCorner = null;
        }
        // ★2.6.107（用户 2026-10-21 原话："改成门户吧"）：**出城挑离玩家最近的那个门户。**
        //   同一口竖井可能在不同高度与城体相通（挖穿时经过洞穴/房间/走廊），从哪个口下去代价差很多；
        //   门户表由「开箱测试」在每次规划路径时记（都在竖井列内 ⇒ 2.6.60 的列核对天然通过）。
        //   挑法 = 3D 距离（含 Y：优先挑与玩家同层、不用在城里爬/降几十格的那个口）。
        java.util.List<BlockPos> exitPortals = (cornerHolder == null) ? null : cornerHolder.exitPortals();
        boolean pickedWalled = false;
        if (exitPortals != null && !exitPortals.isEmpty()) {
            BlockPos pickPortal = null;
            BlockPos pickTarget = null;
            double best3D = Double.MAX_VALUE;
            for (BlockPos c : exitPortals) {
                // ★2.6.130：每个门户先抬到它上面第一段井壁入口；终点直接按这个入口算距离。
                // ★2.6.194：入口再往下 {@link #EXIT_VERTICAL_HANDOVER_DROP}=5 格 = 空中交接点
                //   （在那里开始转竖直，见 verticalHandoverPoint；比 2.6.173 再降 3 格）。
                BlockPos walled = walledShaftEntry(c);
                BlockPos target = (walled != null) ? verticalHandoverPoint(walled) : c;
                double d3 = Math.sqrt(Math.pow(target.getX() + 0.5 - p.getX(), 2)
                    + Math.pow(target.getZ() + 0.5 - p.getZ(), 2)
                    + Math.pow(target.getY() + 0.5 - (p.getY() + 1.0), 2));
                if (d3 < best3D) { best3D = d3; pickPortal = c; pickTarget = target; }
            }
            if (pickTarget != null) {
                entryCorner = pickTarget;
                pickedWalled = walledShaftEntry(pickPortal) != null;
                System.out.println(String.format("[古城飞行] 出城：本城记了 %d 个门户，挑离你最近的井壁段入口 %s"
                    + "（由门户 %s 上抬；3D 距 %.1f 格）｜全部门户：%s",
                    exitPortals.size(), fmt(entryCorner), fmt(pickPortal), best3D,
                    portalListText(exitPortals)));
            }
        }
        if (entryCorner != null) {
            // ★2.6.130：如果手上还是门户格（不是上面循环抬出来的），也尝试抬到井壁段入口。
            if (!pickedWalled && enterShaftColumn != null
                && entryCorner.getX() == enterShaftColumn.getX()
                && entryCorner.getZ() == enterShaftColumn.getZ()) {
                BlockPos walled = walledShaftEntry(entryCorner);
                if (walled != null) {
                    entryCorner = verticalHandoverPoint(walled);   // ★2.6.194：入口下方 5 格开始转竖直（再降 3 格）
                    pickedWalled = true;
                }
            }
            exitPoint = entryCorner;
            exitAirHandover = pickedWalled;
            exitFlightStarted = false;
            waitTicks = 0;
            exitDigAnnounced = false;
            System.out.println("[古城飞行] 结束点 = " + (exitAirHandover ? "井壁段入口" : "门户（井列内那一格）")
                + " " + fmt(exitPoint)
                + (exitAirHandover
                    ? "（★2.6.173：这是**井壁段入口竖直下方 " + EXIT_VERTICAL_HANDOVER_DROP
                      + " 格**的空中交接点 → 在这里先转竖直，再穿进井壁段）"
                    : "")
                + "（精确中心 = " + (exitPoint.getX() + 0.5) + "," + (exitPoint.getY() + 0.5) + ","
                + (exitPoint.getZ() + 0.5) + "；竖井列 " + (enterShaftColumn != null
                    ? enterShaftColumn.getX() + "," + enterShaftColumn.getZ() : "本次没记到（用门户自带的列）")
                + "；距人 " + String.format("%.1f", Math.hypot(exitPoint.getX() + 0.5 - p.getX(),
                    exitPoint.getZ() + 0.5 - p.getZ())) + " 格）"
                + (exitAirHandover
                    ? " → 最后一段**规划飞到井壁段**，到点保持滑翔、无缝转竖直上升（不落地/不重新起飞）"
                    : " → 交给「开箱测试」飞过去"));
            note("§7[fuyi] 出城终点 = %s %s（距你 %.0f 格）",
                exitAirHandover ? "井壁段入口" : "门户", fmt(exitPoint),
                Math.hypot(exitPoint.getX() + 0.5 - p.getX(), exitPoint.getZ() + 0.5 - p.getZ()));
            phase = Phase.EXIT_FLY;
            return;
        }
        if (enterShaftColumn != null) {
            // ★2.6.57（用户 2026-10-13："玩家下挖的时候，到达竖井底部，开始向上起飞的时候，记录第一个水平拐点，
            //   之后完成了开箱之后，就飞行寻路到那个拐点。那个拐点（注意是绝对精确的中心）下落必然在竖井内部。"）：
            //   记下的拐点已在上面对照过了（那里才是主判据，enterShaftColumn 为 null 也照样用）；
            //   到这里说明这一城**没记到**可用拐点 → 退回竖井列本身。
            System.out.println("[古城飞行] 这一城没记到「第一程竖井内拐点」（空中进入或本程全是竖直）"
                + " → 出城终点仍按竖井列 " + fmt(enterShaftColumn));
            BlockPos shaftGoal = shaftExitGoal(enterShaftColumn);
            if (!shaftGoal.equals(enterShaftColumn)) {
                System.out.println("[古城飞行] 顺竖井返回：记账的锁定层 " + fmt(enterShaftColumn)
                    + " 是实心方块（下挖常在够到锁定层之前就提前收工，那格根本没挖开）"
                    + " → 出城终点改用竖井里实际通着的那一格 " + fmt(shaftGoal) + "（★2.6.51 出城口径B）");
            }
            // ★2.6.130：先别停在井底空腔 —— 往上找井壁段入口，把最后一段飞行也纳入规划。
            // ★2.6.194：终点 = 井壁段入口**竖直下方 5 格**（空中交接点，在那里先转竖直；
            //   2.6.173 是 2 格，按用户要求再降 3 格）。
            BlockPos walled = walledShaftEntry(shaftGoal);
            exitAirHandover = walled != null;
            exitPoint = (walled != null) ? verticalHandoverPoint(walled) : shaftGoal;
            exitFlightStarted = false;
            waitTicks = 0;
            exitDigAnnounced = false;
            System.out.println("[古城飞行] 结束点 = " + (exitAirHandover ? "井壁段入口" : "入城竖井列")
                + " " + fmt(exitPoint)
                + (exitAirHandover
                    ? "（★2.6.173：井壁段入口竖直下方 " + EXIT_VERTICAL_HANDOVER_DROP
                      + " 格 = 空中交接点；从井底空腔平飞/爬升到这里先转竖直，再无缝穿进井壁段上升，"
                      + "不落地/不重新起飞）"
                    : "（**顺着竖井返回地面**：不另找新列，沿原竖井回地表）")
                + "；距人 " + String.format("%.1f", Math.hypot(exitPoint.getX() + 0.5 - p.getX(),
                    exitPoint.getZ() + 0.5 - p.getZ())) + " 格 → 交给「开箱测试」飞过去");
            phase = Phase.EXIT_FLY;
            return;
        }
        System.out.println("[古城飞行] 本次没有入城竖井记录（ENTER_DIG 未走过竖井 / 空中进入），"
            + "**也没有记到第一程竖井内拐点**"
            + "→ 退回「另找一列上挖」流程（★2.6.72：记到过拐点的话上面早就用掉了，不会走到这里）");
        int r = exitClearRadius.get();
        int radius = exitSearchRadius.get();
        int baseY = p.getBlockY();
        BlockPos best = null;             // 最远的"干净"列（只在找不到可飞格时用来兜底/记日志）
        double bestD = -1;
        BlockPos goal = null;             // ★2.3.13：最远的"干净 **且人在这一列待得住**"的格子 → 规划飞过去
        double goalD = -1;
        for (int dx = -radius; dx <= radius; dx++) {
            for (int dz = -radius; dz <= radius; dz++) {
                int cx = currentCity.getX() + dx;
                int cz = currentCity.getZ() + dz;
                double d = Math.hypot(dx, dz);
                if (d <= bestD && d <= goalD) continue;          // 两条线都够不着更远 → 跳过
                if (!mc.world.isChunkLoaded(cx >> 4, cz >> 4)) continue;
                // 便宜的检查先做（列里有没有能容下人的格子），再做贵的尖啸体扫描
                BlockPos cell = d > goalD ? flyableCellIn(cx, cz, baseY) : null;
                // ★2.6.41 刀乙（用户裁定"刀甲+刀乙"）：这一列还必须**头顶直通地表**。
                //   否则挑出来的终点在基岩/实心层底下，出城规划永远到不了 —— 2.6.40 实跑（23:07:58）：
                //   挑中 y=-66 的格子、正上方 y=-65 就是基岩 → 出城 A* 两轮 40000 节点全烧完、
                //   出城飞行段必败作废，人只能就地起飞。挑不通天的列 = 白烧搜索预算，不如现在就跳过。
                if (cell != null && !columnOpenToSky(cx, cz, cell.getY())) cell = null;
                if (!exitAreaClean(cx, cz, r, baseY)) continue;
                if (cell != null && d > goalD) {
                    goalD = d;
                    goal = cell;
                }
                if (d > bestD) {
                    bestD = d;
                    best = new BlockPos(cx, baseY, cz);
                }
            }
        }
        if (goal == null) {
            // ★2.3.13：找不到"干净且能飞"的格子 → **不飞**，就地挖上去（绝不长距离横着走）
            exitPoint = best != null ? best : p.getBlockPos();
            exitFlightStarted = false;
            waitTicks = 0;
            exitDigAnnounced = false;
            // ★2.3.96：不再在出城段复位（补给已搬到"下挖越过 y0"那处；没补过时这里照样能补）
            System.out.println("[古城飞行] 结束点：半径 " + radius + " 内找不到「无幽匿感测体/尖啸体 且 人能待得住"
                + " 且 ★2.6.41 头顶直通地表」的格子"
                + " → 不飞，就地（" + fmt(p.getBlockPos()) + "）竖直挖到地表");
            
            phase = Phase.EXIT_DIG;
            return;
        }
        exitPoint = goal;
        exitFlightStarted = false;
        waitTicks = 0;
        exitDigAnnounced = false;
        System.out.println("[古城飞行] 结束点 " + fmt(goal) + "（距城中心 " + String.format("%.0f", goalD)
            + " 格；(2×" + r + "+1)² 内无幽匿感测体/尖啸体，列里 y=" + goal.getY() + " 能待）"
            + " → 交给「开箱测试」按开箱那条 A* + 走廊**规划**飞过去（有遮挡就绕，不再直着撞）");
        phase = Phase.EXIT_FLY;
    }

    /**
     * ★2.3.13/2.3.16：结束点那一列里，离玩家当前深度最近的、**开阔得能飞进去**的一格。
     *
     * <p>★2.3.16 修正（用户："离开古城不起作用"，单人档日志实证）：2.3.13 只要求"两格高净空"，
     * 于是挑中了 `-14080,-66,9680` —— 那是**实心岩层里的一个孤立小空腔**（离城中心 91 格），
     * A\* 从城里根本走不到 → `搜索节点超限（已探 200000 格仍未到终点）→ 再加一轮（上限 1000000）`，
     * 白烧 8 秒以上，人站着不动 = "不起作用"。
     * 现在要求它是**开阔空间**：脚/头两格空 + 这两层的水平四邻都空（城里房间/走廊都满足，
     * 岩石里的一格小洞不满足）→ 规划器才真能到。
     */
    private BlockPos flyableCellIn(int cx, int cz, int baseY) {
        if (!mc.world.isChunkLoaded(cx >> 4, cz >> 4)) return null;
        for (int dy = 0; dy <= 24; dy++) {
            for (int step = -1; step <= 1; step += 2) {
                if (dy == 0 && step > 0) continue;      // dy=0 只查一次
                BlockPos feet = new BlockPos(cx, baseY + dy * step, cz);
                if (openSpaceAt(feet)) return feet;
            }
        }
        return null;
    }

    /** 脚/头两格空，且这两层的水平四邻也空（= 房间/走廊那种开阔处，不是岩层里的一格洞）。 */
    private boolean openSpaceAt(BlockPos feet) {
        for (int dy = 0; dy <= 1; dy++) {
            for (int dx = -1; dx <= 1; dx++) {
                for (int dz = -1; dz <= 1; dz++) {
                    BlockPos pos = feet.add(dx, dy, dz);
                    var st = mc.world.getBlockState(pos);
                    if (!st.isAir() && !st.getCollisionShape(mc.world, pos).isEmpty()) return false;
                }
            }
        }
        return true;
    }

    /**
     * ★2.6.41 刀乙：这一列从 {@code fromY} 起往上，是不是**一个带碰撞/液体的方块都没有** ——
     * 也就是"顺着它能直上直出地表"。
     *
     * <p>用 {@code MOTION_BLOCKING} 高度图：它的返回值 = 最高那个挡运动方块的<b>上沿 y</b>
     * （水/岩浆这类液体也算 motion blocking）。只要 {@code getTopY ≤ fromY}，就说明 fromY 之上
     * 到天空没有任何挡路的东西，出城垂直起飞出得去；否则这一列被基岩/实心层封着，
     * 出城规划必然烧满节点也到不了终点（2.6.40 实跑：y=-66 的格子、正上方 y=-65 是基岩）。
     *
     * <p>区块没加载时保守判"不通"（与 {@code flyableCellIn} 开头的 isChunkLoaded 一个口径）。
     */
    private boolean columnOpenToSky(int cx, int cz, int fromY) {
        if (!mc.world.isChunkLoaded(cx >> 4, cz >> 4)) return false;
        return mc.world.getTopY(Heightmap.Type.MOTION_BLOCKING, cx, cz) <= fromY;
    }

    /**
     * ★2.3.12：出城飞行段 —— 由「开箱测试」**朝结束点直飞过去**（竖直起飞 → 直飞 → 到点收工），
     * 与 2.2.9「古城飞行」自己那段 `doExitFly` 同一套语义；执行方是「开箱测试」（§6.0 铁律：城内飞行只有这一份）。
     *
     * <p>本模块在这里只做三件事：起（`startExternalExitFlight`）、每 tick 驱动（`tickExternal`）、
     * 收（`externalFinished` → `stopExternal`）→ 然后进 {@link Phase#EXIT_DIG}
     * （男中音从**人当前所在那一列**竖直挖到地表，不再横着走）。
     *
     * <p>失败/超时/被手动关掉 → 同样进 {@code EXIT_DIG} 就地挖（绝不卡死）。
     */
    private void doExitFly() {
        ClientPlayerEntity p = mc.player;
        ChestTest ex = executor();
        if (ex == null || exitPoint == null) {
            
            phase = Phase.EXIT_DIG;
            waitTicks = 0;
            exitDigAnnounced = false;
            return;
        }
        if (!exitFlightStarted) {
            if (ex.isActive()) {
                System.out.println("[古城飞行] 「开箱测试」正被你自己开着 → 出城飞行段跳过，就地挖上去");
                
                phase = Phase.EXIT_DIG;
                waitTicks = 0;
                exitDigAnnounced = false;
                return;
            }
            flight.releaseKeys(mc);
            ex.setExitShaftColumn(exitShaftColumnForHandover());   // ★2.6.105：出城段也让它知道井列（决定终点核对）
            // ★2.6.121（用户 2026-10-23 原话："把玩家到竖井这条线段平均分成三段，每段端点取最近的箱子当目标，
            //   导航到那个箱子的开箱位置，再从那里规划下一个三分之一点最近的箱子，最后规划到竖井"）。
            ex.setExitChain(buildExitChain(mc.player, exitPoint));
            ex.startExternalExitFlight(exitPoint, exitAirHandover);
            exitFlightStarted = true;
            waitTicks = 0;
            return;
        }
        ex.tickExternal();
        // ★2.6.247（用户 2026-11-04 裁定）：**"偏离回正"不再每拍判、也不再在规划中插一脚。**
        //   旧代码在这里每 tick 测"离竖井列 > 8 格"就 forceReplanToShaft()，而：
        //   ① 出城起点本来就可能是 20 格（末箱距竖井 20.6 格是箱序的正常结果，历史还出现过 62.2 格）→
        //      从第一拍就成立；
        //   ② forceReplanToShaft() 内部走 replanOrFail → planner = null，把正在算的 A* 扔掉；
        //   ③ 冷却 60 tick（3 秒）< 接力门槛 4 秒 → 接力永远等不到。
        //   实跑后果（2026-11-04 17:41:18–36）：人停在最后一只箱子上方原地悬停 18 秒，一次没飞出去，
        //   最后用户手动关模块。
        //   现在改为：**这一段（箱子→竖井）跑完之后再判**，判定点见下面 externalFinished() 分支。
        if (exitRealignCd > 0) exitRealignCd--;
        if (!ex.isExternalSession()) {
            exitFlightStarted = false;
            System.out.println("[古城飞行] 出城飞行段提前结束（很可能你手动关了「开箱测试」）→ 就地挖上去");
            
            phase = Phase.EXIT_DIG;
            waitTicks = 0;
            exitDigAnnounced = false;
            return;
        }
        if (ex.externalFinished()) {
            // ★2.6.247（用户裁定）：**"回正"只在这一段跑完之后判定 —— 不管飞到了没有。**
            //   段进行中（规划中/飞行中）一律不许干预，让 A* 和接力按自己的节奏跑完。
            if (enterShaftColumn != null) {
                double dShaft = Math.hypot(p.getX() - (enterShaftColumn.getX() + 0.5),
                                           p.getZ() - (enterShaftColumn.getZ() + 0.5));
                if (dShaft > EXIT_FLY_REALIGN_DIST && exitFlightRetries < MAX_EXIT_FLIGHT_RETRIES) {
                    exitFlightRetries++;
                    ex.stopExternal();
                    exitFlightStarted = false;
                    System.out.println(String.format(
                        "[古城飞行] 出城飞行段结束，但人离竖井列还有 %.1f 格（>%.0f）→ 回正："
                            + "从当前位置重新规划飞回竖井列 %d, %d（第 %d/%d 次）",
                        dShaft, EXIT_FLY_REALIGN_DIST, enterShaftColumn.getX(), enterShaftColumn.getZ(),
                        exitFlightRetries, MAX_EXIT_FLIGHT_RETRIES));
                    ex.startExternalExitFlight(exitPoint, exitAirHandover);
                    exitFlightStarted = true;
                    waitTicks = 0;
                    return;
                }
            }
            boolean airHandover = exitAirHandover && p.isGliding();
            ex.stopExternal();
            exitFlightStarted = false;
            double d = Math.hypot(exitPoint.getX() + 0.5 - p.getX(), exitPoint.getZ() + 0.5 - p.getZ());
            if (airHandover) {
                // ★2.6.130：最后一段已经把玩家送进井壁段，保持滑翔直接转竖井上升。
                takeoff.holdGlideAfterStart = true;
                takeoff.keepGlide(p);
                System.out.println(String.format(
                    "[古城飞行] 出城飞行段结束：停在 %s，距**空中交接点** %s %.1f 格（= 井壁段入口竖直下方 "
                        + EXIT_VERTICAL_HANDOVER_DROP + " 格），滑翔=%b"
                        + " → **空中交接：保持滑翔直接转竖直上升**（这里就开始抬头 -90°，"
                        + "到井壁段入口时已是竖直状态，不落地/不重新起飞）",
                    fmt(p.getBlockPos()), fmt(exitPoint), d, p.isGliding()));
            } else {
                exitAirHandover = false;   // 没保持滑翔 → 按老路落地/对齐/起飞兜底
                System.out.println(String.format(
                    "[古城飞行] 出城飞行段结束：停在 %s，距结束点 %s %.1f 格 → 从当前这一列竖直挖到地表",
                    fmt(p.getBlockPos()), fmt(exitPoint), d));
            }
            phase = Phase.EXIT_DIG;
            waitTicks = 0;
            exitDigAnnounced = false;
            return;
        }
        waitTicks++;
        if (waitTicks % 200 == 0) {
            double d = Math.hypot(exitPoint.getX() + 0.5 - p.getX(), exitPoint.getZ() + 0.5 - p.getZ());
            System.out.println(String.format(
                "[古城飞行] 出城飞行段进行中：距结束点 %.0f 格，当前 (%.1f,%.1f,%.1f) 滑翔=%b",
                d, p.getX(), p.getY(), p.getZ(), p.isGliding()));
        }
        if (waitTicks > EXIT_FLY_TIMEOUT) {
            ex.stopExternal();
            exitFlightStarted = false;
            System.out.println("[古城飞行] 出城飞行段超时（" + EXIT_FLY_TIMEOUT
                + " tick）→ 就地挖上去（不卡死）");
            
            phase = Phase.EXIT_DIG;
            waitTicks = 0;
            exitDigAnnounced = false;
        }
    }

    /**
     * ★2.6.41 刀甲（用户裁定"刀甲+刀乙"）：出城「顺竖井垂直起飞/爬升」专用仰角（MC 约定：负 = 抬头）。
     *
     * <p>-90 = 正上方。<b>为什么不能沿用共用的 {@link ElytraFlight#TAKEOFF_PITCH}(-45)</b>：那是"朝目标
     * 斜着冲出去"的起飞仰角，给入城飞箱/城间飞行用正合适；而出城这一条的语义是**贴着井列直上直下**。
     * 2.6.40 实跑（latest.log 23:07:58~23:08:02）：出城起飞瞬间按 -45° 斜着出去，3 秒升 16.9 格、
     * z 偏 +8.6 格（≈27° 斜线），根本没在井列上；张开鞘翅后又只把俯仰压到 -85（仍留 5° 斜量）、
     * 且只本地 setPitch 不发旋转包。照抄自动宝库 {@code AutoVaultRunner.RISE_SHAFT}（:4105/:4128-4129）
     * 那套实证手法：起飞与爬升都用 -90，并把旋转发给服务端。
     */
    private static final float EXIT_RISE_PITCH = -90f;

    /**
     * 出城：**顺竖井垂直起飞**（★2.6.21 用户原话："无论怎么样都是竖井起飞，怎么会有上挖到地表的代码？！"）。
     *
     * <p>**不再用男中音挖上去**：那条竖井是入城时自己挖空的，直接（抬头 + 跳键张鞘翅 → 沿井用烟花垂直上升）
     * 飞出来即可。起飞和上升都不挖任何方块 —— "上挖到地表"这条路在本模块里**不存在了**。
     * 没鞘翅 / 起飞失败 ⇒ 报警 + **关闭功能**（与"补给失败=关闭功能"同一口径，绝不硬来）。
     */
    private void doExitDig() {
        ClientPlayerEntity p = mc.player;
        if (p == null) { phase = Phase.DONE; return; }
        // ★2.3.100：进食最高优先
        if (yieldForEating()) { releaseMoveKeys(); return; }
        // ★2.6.131（用户 2026-10-24：优先级 = 自动吃 > 杀戮光环 > 挖掘）：出城上挖也先打人。
        if (yieldForKillAura("出城上挖")) { return; }

        // ★2.6.75（用户 2026-10-13 原话："见鬼，什么时候有出城补给了？从来只要入城补给吧？
//   出城都是竖井飞出，哪里来的补给阶段？"）：
//   **出城段的 y0 补给整块删掉。**补给只有一处 —— 入城下挖越过 y0 时的 `tickDescentSupply()`。
//   出城就是「飞到出城点 → 竖直下降 12 格 → 顺竖井垂直起飞」，路上没有任何补给阶段。
//   2.6.74 实跑 22:59:23 的后果就是这块留下来的祸根：人还停在地表层 y=98（压根没下到 y0），
//   这块只判「y ≥ 0」就启动了补给 → 12 个侧壁候选全不合格（满地是水+滴水石+洞穴空气）
//   → 挖前验证中止 → 「补给未能完成」→ 按口径把「古城飞行」关掉了。

        int x = (enterShaftColumn != null) ? enterShaftColumn.getX() : p.getBlockX();
        int z = (enterShaftColumn != null) ? enterShaftColumn.getZ() : p.getBlockZ();
        // ★2.6.42 刀5b（问题5 实跑证据 12:53:26~12:53:29）：地表高度**用入城挖井时记下的数**
        //   （vertDigRoofY，:2709 选定列地表顶），不再现问高度图 ——
        //   井已挖开（-49~地表全空气）时 getTopY(MOTION_BLOCKING) 返回的是**井底 -48** 而非真地表 116，
        //   于是 `p.getY() >= surf-1`（-47 ≥ -49）瞬间成立 → 假"顺竖井起飞完成" → 不挖不飞直接切城，
        //   人仍在城里 y=-47 → 新城入城 DIG_UP 判"密闭/地下" → 上挖被顶板卡死 = 用户所见无限寻路。
        //   兜底：vertDigRoofY 从未记录（理论不可达，进井必经 :2709）才退回旧高度图口径。
        int surf = (vertDigRoofY != Integer.MIN_VALUE)
            ? vertDigRoofY
            : mc.world.getTopY(Heightmap.Type.MOTION_BLOCKING, x, z);
        // ① 已经到原定高度（竖井顶/地表）→ 收工，去下一座城。
        // ★2.6.118（用户 2026-10-23 原话："飞出竖井不再斜着飞行，而是仍然竖直向上到原定高度，
        //   后面的补充高度不变还是斜着的。"）：原来到 surf-1 就交接，脚还差 1 格没到竖井顶，
        //   后续 ElytraFlight 一接手就带水平分量，看起来就是"斜着飞出井口"。这里必须到 surf 再交；
        //   交接后的「补充高度」仍由 ElytraFlight 原样负责，不改。
        // ★2.6.127（用户 2026-10-23 原话："为什么出城到地表之后还是斜着飞行，我不是说了竖直飞到标准高度 500 格吗？！"）：
        //   **出井后不许立刻交接** —— 先把人沿竖井列竖直飞到巡航高度 {@link #CRUISE_ALTITUDE}（500），
        //   再交给 ElytraFlight。原来到地表（surf）就 retargetFrom → TAKEOFF，而 ElytraFlight 的起飞仰角是
        //   TAKEOFF_PITCH=-45° ⇒ 一出井口就斜着飞，这正是用户看到的"到地表还是斜着"。
        //   这里的竖直爬升仍用同一套起飞组件（抬头 + 跳键 + 烟花），只是把"到点交接"的判据从 surf 抬到 500。
        if (p.getY() >= surf - 0.01 && !exitRiseToCruiseAnnounced) {
            exitRiseToCruiseAnnounced = true;
            System.out.println("[古城飞行] 已竖直升到地表 y=" + String.format("%.2f", p.getY())
                + " → **继续竖直飞到巡航高度 " + CRUISE_ALTITUDE + "**（到高度再交给斜飞，★2.6.127）");
        }
        if (p.getY() >= CRUISE_ALTITUDE - 0.5) {
            shaftRising = false;   // ★2.6.168：上升结束（接下来才是 500 以上的平飞）
            // ★2.6.88：收工时把「按住跳键」关掉（人已经在巡航高度，不需要维持鞘翅）
            takeoff.holdGlideAfterStart = false;
            takeoff.disarm(p);
            releaseMoveKeys();
            releaseWaterJump();
            System.out.println("[古城飞行] 顺竖井起飞完成（y=" + String.format("%.2f", p.getY())
                + " ≥ 巡航高度 " + CRUISE_ALTITUDE + "，竖井列 " + x + "," + z + "）→ 前往下一座古城");
            retargetFrom(currentCity);      // ★2.3.35
            return;
        }
        // ★2.6.55（用户 2026-10-13 原话："出城为什么还是男中音。把男中音走路的代码删了啊，"
        //   + "为什么还留着入口。"）：**出城这一路的男中音「走回井口」整块删掉**（原 2.6.44「修问题5 硬门」）。
        //   实跑代价：2.6.48 / 2.6.50 / 2.6.54 三局分别地下拖人走了 175.2 / 109.6 / 60.8 格。
        //   出城现在只有一条路：飞行段把人送进竖井列 → 抬头竖直升穿竖井到地表。
        //   ★2.6.54 的「最后下降必须正对井口才许下降」保证飞行段会自己把人对正了再落进列；
        //   万一还是不在列上（用户口径：卡住没法自救），**既不走路也不硬飞** —— 站住不动、打一行日志。
        // ★2.6.66：出城进入本相位 = 一次新的出城起飞流程 → **闩锁与对齐看门狗复位**
        //   （上一座城的出城已经飞完；不复位的话这一座城的两道门会被上一座的闩锁跳过）。
        // ★2.6.78（用户 2026-10-14 原话："3 依旧竖井不起飞。"）：**这段复位原来没有条件，
        //   每 tick 都跑** —— 于是 2.6.66 刚在下面置上的闩锁 `exitRisen`，下一 tick 就被这里抹成 false，
        //   「先落地」那道门立刻又把起飞掐住。2.6.77 实跑 10:09:5x 的现场就是**两条日志交替刷**：
        //     「出城：对齐已通过、起飞已启动 → 那两道门…**从此不再干预**（★2.6.66）」
        //     「出城：人还在空中（onGround=false）→ 先落地，**不起飞**（已停机、松跳键）」
        //   反复十几遍（起飞组件要跳两三格才展鞘，这两三格人必然离地，没有闩锁就一定被掐）。
        //   现在**只在进入本相位的第一拍**复位：`exitDigAnnounced` 为假 = 本相位还没宣布过起飞。
        if (!exitDigAnnounced) {
            exitRisen = false;
            exitRiseOriginY = Double.NaN;
            shaftRising = false;   // ★2.6.168：新一轮出城 → 上升闩锁复位
            exitAlignStuckTicks = 0;
            exitAlignBest = Double.MAX_VALUE;
            exitAlignNearAnnounced = false;   // ★2.6.106：新一次出城，微调日志重新允许打一次
        }
        // ★2.6.194：竖井流体放弃的专用出城。人在水里先按住跳键上浮；出水后不再等“落地”
        //   （1×1 井里没有可站平台），对正列心就直接 armTakeoff 沿井上升。
        if (shaftFluidAbort) {
            if (p.isTouchingWater()) {
                assistFloatInWater(p);
                return;
            }
            releaseWaterJump();
            // 只在“还没起飞”时做列心对齐；一旦已经滑翔/已 arm，绝不能再 return 打断上升。
            if (!p.isGliding() && !takeoff.isArmed()) {
                double offAbort = Math.hypot(p.getX() - (x + 0.5), p.getZ() - (z + 0.5));
                if (offAbort > 0.2) {
                    stepTowardColumnCenter(p, x, z);
                    if (!exitDigAnnounced) {
                        System.out.println("[古城飞行] 竖井流体放弃：已离开流体，先朝井列中心对齐（还差 "
                            + String.format("%.2f", offAbort) + " 格）再起飞");
                    }
                    return;
                }
                if (!exitDigAnnounced) {
                    System.out.println("[古城飞行] 竖井流体放弃：已出水且对正井列 → **不等落地，直接沿竖井起飞**");
                }
            }
        }
        if (exitPoint != null) {
            // ★2.6.106：判据从"方块坐标必须相等"换成"到列心的距离"，并给"井口边上"留一条就地微调的路。
            double offNow = Math.hypot(p.getX() - (exitPoint.getX() + 0.5),
                p.getZ() - (exitPoint.getZ() + 0.5));
            boolean offColumn = p.getBlockX() != exitPoint.getX() || p.getBlockZ() != exitPoint.getZ();
            boolean off = offColumn || offNow > EXIT_ALIGN_TOL;
            if (off && offNow > EXIT_ALIGN_SELF_RADIUS) {
                // ★2.6.156（21:35:25 实跑：偏移涨到 2.0 → "飞行段失败" → 重新规划，目标又是同一个井口
                //   -448320,-16,-166434 → 又飞回井里，三次循环）：**离井 ≤4 格时不再重规划飞回去**，
                //   就地朝列心挪（0.2/拍），挪到 0.35 以内再上升。
                if (offNow <= 4.0) {
                    double dxc = (exitPoint.getX() + 0.5) - p.getX();
                    double dzc = (exitPoint.getZ() + 0.5) - p.getZ();
                    double len = Math.hypot(dxc, dzc);
                    if (len > 1e-6) {
                        p.setVelocity(dxc / len * 0.2, p.getVelocity().y, dzc / len * 0.2);
                    }
                    releaseCenterStep();
                    return;
                }
                // ★2.6.116（用户 2026-10-22 原话："取消了你好歹回头飞到空的地方重新找路啊，
                //   放弃这一趟没有下一趟了等死吗？"）：**飞行段失败不再"站住等死"** ——
                //   用**当前位置**当起点重新规划再飞一次（飞过的这一段已经把人带到别处，绕法自然变了），
                //   最多 MAX_EXIT_FLIGHT_RETRIES 次；全部用完才按原口径站着。
                if (exitFlightRetries < MAX_EXIT_FLIGHT_RETRIES) {
                    exitFlightRetries++;
                    takeoff.holdGlideAfterStart = false;
                    if (!takeoff.hasStarted()) takeoff.disarm(p);
                    releaseCenterStep();
                    System.out.println(String.format("[古城飞行] 出城：离井列 %.1f 格（飞行段失败）"
                        + " → 不站着等，**从当前位置重新规划再飞一次**（第 %d/%d 次）",
                        offNow, exitFlightRetries, MAX_EXIT_FLIGHT_RETRIES));
                    exitFlightStarted = false;
                    exitDigAnnounced = false;
                    waitTicks = 0;
                    phase = Phase.EXIT_FLY;
                    return;
                }
                if (!exitDigAnnounced) {
                    exitDigAnnounced = true;
                    // ★2.6.88：站住等 = 不飞了，把「按住跳键」关掉并松开（别把跳键留在按下状态）
                    takeoff.holdGlideAfterStart = false;
                    takeoff.disarm(p);       // ★2.6.64：站住等也一样先停机（别把跳键留在按下状态）
                    System.out.println("[古城飞行] 出城：人不在出城目标列 " + exitPoint.getX() + "," + exitPoint.getZ()
                        + " 上（当前 " + p.getBlockX() + "," + p.getBlockZ() + "，距列心 "
                        + String.format("%.1f", offNow) + " 格；返航重规划已用完 " + MAX_EXIT_FLIGHT_RETRIES
                        + " 次）→ 按你的口径**不走回井口、也不硬飞**，站住等（★2.6.55 男中音那条路已删）");
                }
                return;
            }
            if (off) {
                // ★2.6.128（用户 2026-10-23 实跑 21:15:08–21:15:42 铁证：起飞后同一秒就打「落地后偏出井列 0.22 格」，
                //   START_FALL_FLYING 第 1→2→1→1→2→3→4→5 次反复、35 秒里一次都没滑翔、一发烟花都没真发）：
                //   **起飞已经开始就绝不回头做"落地微调"**（★2.6.66 闩锁的口径）。这一分支原来无条件
                //   `if (!takeoff.hasStarted()) takeoff.disarm(p);` 然后 return —— 于是"跳起来 → 被判偏列 →
                //   停掉起飞 → 落地 → 再 arm → 再跳"，死循环；计数被清零就是"第 2 次"又变回"第 1 次"的那一刻。
                //   现在：arm 过就一路放行，交给下面 takeoff.tick 跑到滑翔；只有**还没 arm** 时才做列心微调。
                if (takeoff.isArmed() || exitRisen) {
                    System.out.println(String.format("[古城飞行] 出城：起飞已启动（偏列 %.2f 格）→ **不再回头做落地微调**，"
                        + "放行到滑翔（★2.6.128）", offNow));
                } else if (!exitAlignNearAnnounced) {
                    exitAlignNearAnnounced = true;
                    System.out.println(String.format("[古城飞行] 出城：偏出井列 %.2f 格（当前 %d,%d，井列 %d,%d，%s）"
                        + " → %s",
                        offNow, p.getBlockX(), p.getBlockZ(), exitPoint.getX(), exitPoint.getZ(),
                        p.isOnGround() ? "已落地" : "在空中",
                        p.isGliding() ? "空中朝列心挪一小步再转上升" : "就地朝列心微调（不站住、不硬飞，★2.6.106）"));
                }
                if (p.isGliding()) {
                    // ★2.6.156（21:35:23–21:35:38 实跑：空中交接过来了、人还在滑翔、偏移正好 0.20，
                    //   每拍都走到这里 `return` → 既不上升也不发烟花，卡到偏移涨到 2.0 再"重新规划飞回来"）：
                    //   **偏得多就先朝列心挪一小步；偏得少就直接进入竖井上升**，不再每拍 return。
                    if (offNow > 0.35) {
                        double dxc = (exitPoint.getX() + 0.5) - p.getX();
                        double dzc = (exitPoint.getZ() + 0.5) - p.getZ();
                        double len = Math.hypot(dxc, dzc);
                        if (len > 1e-6) {
                            p.setVelocity(dxc / len * 0.2, p.getVelocity().y, dzc / len * 0.2);
                        }
                        releaseCenterStep();
                        return;
                    }
                    if (!takeoff.isArmed()) armTakeoff();
                    // 不 return：落到下面 ③ 直接转竖直上升（补烟花在那里）
                } else {
                    releaseCenterStep();
                    if (!takeoff.hasStarted()) takeoff.disarm(p);
                    return;
                }
                if (takeoff.isArmed() || exitRisen) {
                    // 起飞已启动：不 return，直接往下走 takeoff.tick
                } else {
                    return;   // 还没起飞的偏列：交给下面「先落地 / 朝列心微调 0.2」两道门
                }
            } else if (exitAlignNearAnnounced) {
                exitAlignNearAnnounced = false;
            }
        }
        // ★2.6.130：空中交接进来时把最后一点水平残余速度清掉，保证竖井上升 x/z 恒定。
        //   只清一次；这是出城上升段，不是 2.3.107 的下挖/挖矿走位。
        if (exitAirHandover && !exitAirVelocityZeroed) {
            exitAirVelocityZeroed = true;
            net.minecraft.util.math.Vec3d v = p.getVelocity();
            if (v.x != 0.0 || v.z != 0.0) {
                p.setVelocity(0.0, v.y, 0.0);
                System.out.println(String.format(
                    "[古城飞行] 空中交接：清掉水平残余速度 (%.3f, %.3f) → 竖井上升 x/z 恒定",
                    v.x, v.z));
            }
        }
        // ★2.6.88：**从这里往后的出城全程按住跳键**（起飞后的每一拍都要 jump=true，
        //   否则服务端收鞘翅 → 火箭失效 → 掉下去 → 重新上膛（计数清零，日志全打「第 1 次」）→
        //   无限循环烧 42 分钟烟花。详见 {@link ElytraTakeoff#holdGlideAfterStart}）。
        takeoff.holdGlideAfterStart = true;
        if (!p.isGliding()) {
            // ★2.6.61（用户 2026-10-13 原话："导航到达拐点之后，竖直向下飞，落地就停止，然后像下挖的那样，
            //   对齐竖井列的中心走过去，直到对齐，一定要先对齐，不要没有对齐就起飞。然后抬头起飞。"）：
            //   **起飞前的硬门**：人还在空中 → 等它落地；落在竖井列上但偏心 >0.2 → 自己朝列心走过去。
            //   两样都做到了才许 armTakeoff 抬头起飞（上一版没这道门，2.6.61 实跑就是偏着列直接起飞，
            //   顶着井壁卡死）。对齐手法与入城下挖那处完全相同（stepTowardColumnCenter / 0.2 门槛）。
            // ★2.6.66（用户 2026-10-13："还是需要我手动起飞，之前不是好好的吗？而且，玩家在地表打开功能的
            //   自动起飞不也是正常的吗？"）：**一旦 armTakeoff() 发出去，这两道门就永久失效**。
            //   2.6.65 实跑 21:48:21–21:48:35 逐帧：21:48:21 落地正中（0.0 格）→ 打出「顺竖井垂直起飞」；
            //   21:48:23 人离地 → 我的门又「已停机、松跳键」把它掐了（那次靠 3 秒后重新 arm 侥幸飞起来，
            //   21:48:26 y=-2、21:48:35 y=141 才出城 —— 属于"差点又没出去"，不是正常起飞）。
            //   地表起飞正常，是因为**它根本没有这两道门**：arm 之后一路 tick 到滑翔。
            //   真正要防的只是"**起飞还没开始**时位置不对"；一旦开始，就必须让 takeoff.tick 一路跑到底。
            //   起飞组件要跳两三格才展鞘，这两三格人必然不在地面 —— 逐 tick 判 onGround 就会一直把它掐掉。
            //   所以加一道**闩锁**：armTakeoff() 一执行就置位，此后这两道门整段跳过（含 disarm）。
            //   —— 也顺手补回了 2.6.64 之前这两条分支里的 releaseCenterStep()：
            //   门拦住时前进键必须松手，否则人一边被拦一边还在往前走。
            // ★2.6.128：起飞一旦启动（arm 过 / 闩锁已置位），"先落地"这道门也整段跳过 ——
            //   起飞组件本来就要跳两三格才展鞘，用户实跑 21:15:08 那一秒就是被这道门判"偏列 → 停机 → 落地 → 重来"。
            if (!p.isOnGround() && !exitRisen && !takeoff.isArmed() && !shaftFluidAbort) {
                releaseCenterStep();
                if (!takeoff.hasStarted()) takeoff.disarm(p);
                waitTicks++;
                if (waitTicks % 40 == 0) {
                    System.out.println("[古城飞行] 出城：人还在空中（" + fmt(p.getBlockPos())
                        + "，onGround=false）→ 先落地，**不起飞**"
                        + (takeoff.hasStarted() ? "（起飞已开始，放行不管）" : "（已停机、松跳键）"));
                }
                return;
            }
            double exitOff = Math.hypot(p.getX() - (x + 0.5), p.getZ() - (z + 0.5));
            if (exitOff > 0.2 && !exitRisen && !takeoff.isArmed()) {
                if (exitOff < exitAlignBest - 1.0E-3) {
                    exitAlignBest = exitOff;
                    exitAlignStuckTicks = 0;
                } else {
                    exitAlignStuckTicks++;
                }
                if (exitAlignStuckTicks < EXIT_ALIGN_STUCK_MAX) {
                    // ★2.6.64：同样**必须 disarm** —— 对齐期间不许起飞组件留着上一 tick 的跳键
                    //   （2.6.63 实跑：JUMP 连着 12 次、鞘翅 10 秒不展开，就是这里漏了 disarm）。
                    // ★2.6.65：但**只在还没开始起飞时**停机（已发 START 的一律放行，见上面那条）。
                    if (!takeoff.hasStarted()) takeoff.disarm(p);
                    stepTowardColumnCenter(p, x, z);
                    if (waitTicks % 20 == 0) {
                        System.out.println("[古城飞行] 出城：已落在竖井列 " + x + "," + z + " 上但偏离列心 "
                            + String.format("%.2f", exitOff) + " 格 → 朝列心自己走过去"
                            + "（**对齐了才起飞**，★2.6.61；已停机，不会一边跳一边走）");
                    }
                    return;
                }
                releaseCenterStep();
                if (!takeoff.hasStarted()) takeoff.disarm(p);   // ★2.6.65：同前，已起飞的不碰
                System.out.println("[古城飞行] 出城：朝列心自己走了 "
                    + (EXIT_ALIGN_STUCK_MAX / 20) + " 秒一点没靠近（还差 "
                    + String.format("%.2f", exitOff) + " 格）→ 松手继续往下走（不无限按前进）");
            }
            releaseCenterStep();
            exitAlignStuckTicks = 0;
            exitAlignBest = Double.MAX_VALUE;
            if (!exitDigAnnounced) {
                exitDigAnnounced = true;
                System.out.println("[古城飞行] 顺竖井**垂直起飞**：抬头 + 跳键张鞘翅，沿竖井列 " + x + "," + z
                    + " 用烟花升起（★2.6.21：不挖任何方块、不再上挖；当前 y=" + p.getBlockY() + " → 地表 " + surf + "）");
            }
            // ★2.6.132（用户 2026-10-24 原话："出城时一直不放烟花？落下来才放一个，然后又不发！"）：
            //   起飞组件先跳两三格才展鞘，那段时间一发烟花都不发，人是靠"跳 + 重力"原地上下，
            //   看着就是"只跳不放烟花 → 落下来 → 再跳"。这里在 arm 之前手动补一发，
            //   之后 takeoff / 鞘翅律 自己按间隔继续发。
            if (exitRiseFireworkCd <= 0) {
                // ★2.6.153：这一发也按新冷却（原来是写死的 300ms / 每 10 拍，比上升段还密）
                FireworkUse.tryUseFirework(fireworkTimer, fireworkCooldownMs(), false, true, false);
                exitRiseFireworkCd = 24;
            } else {
                exitRiseFireworkCd--;
            }
            if (!takeoff.isArmed()) {
                exitRiseOriginY = p.getY();
                armTakeoff();
            }
            // ★2.6.66：**闩锁置位** —— 从这一刻起，"先落地 / 先对齐"那两道门整段失效，
            //   takeoff.tick 一路跑到滑翔为止（地表起飞就是这条：arm 之后不再有任何门）。
            //   起飞组件要跳两三格才展鞘，这两三格人必然不在地面 —— 没有闩锁就一定会被门掐掉。
            boolean actuallyRising = p.isGliding()
                || (Double.isFinite(exitRiseOriginY) && p.getY() >= exitRiseOriginY + 0.75);
            if (!exitRisen && actuallyRising) {
                exitRisen = true;
                shaftRising = true;
                System.out.println("[古城飞行] 出城：已确认真实上升（gliding=" + p.isGliding()
                    + "，Δy=" + String.format("%.2f", p.getY() - exitRiseOriginY)
                    + "）→ 才切换到竖井上升相位；arm 本身不再提前关闭杀戮光环");
            }
            // ★2.6.41 刀甲：只在**本相位**把起飞仰角从共用的 -45° 换成 -90°（正上方）。
            //   armTakeoff() 每次 arm 都会把 pitch 写回 TAKEOFF_PITCH，所以这里每 tick 覆盖一次最稳；
            //   入城/城间起飞走的是别的调用点，不受影响（不改 armTakeoff() 本体）。
            takeoff.pitch = EXIT_RISE_PITCH;
            takeoffTryTicks++;
            ElytraTakeoff.State st = takeoff.tick(p);
            if (st == ElytraTakeoff.State.NO_ELYTRA) {
                // ★2.6.43 修问题9（2.6.42 实跑 19:14:20 / 19:28:23 两次同秒红字）：**不再"没鞘翅就立刻关"**。
                //   实跑证据：两次都是几秒前我们自己的「出城收尾脱鞘翅」把鞘翅从胸槽 shift 走，起飞检查
                //   同一秒翻脸 → 旧代码直接报警关功能、人留井底；而 19:17:10 的记录证明鞘翅还在背包里
                //   （瞬时视图丢失，不是真没了）。所以这里改为：先等最多 30 秒 ——
                //   ① 每轮先把可能开着的界面关掉（换装/起飞包只认玩家物品栏，界面开着必被丢）；
                //   ② 起飞组件本身每 tick 重查鞘翅，鞘翅一回来就自动接着换装 + 发 START，不用额外动作；
                //   ③ 等满 30 秒还是没有，才按旧口径报警关功能（不上挖，2.6.21 口径不变）。
                exitNoElytraWaitTicks++;
                if (p.currentScreenHandler != null && p.currentScreenHandler != p.playerScreenHandler) {
                    p.closeHandledScreen();
                    System.out.println("[古城飞行] 顺竖井起飞：先关掉开着的容器界面（界面开着时换装/起飞包会被服务端丢弃）");
                }
                if (mc.currentScreen != null) mc.setScreen(null);
                takeoffTryTicks = 0;      // 等鞘翅期间不计"200 tick 起飞失败"的账
                if (exitNoElytraWaitTicks == 1) {
                    System.out.println("[古城飞行] 顺竖井起飞：当前身上/背包都没看到鞘翅 → 不关功能，先等它回来"
                        + "（鞘翅可能只是瞬时丢失；最多等 " + (EXIT_NO_ELYTRA_WAIT_MAX / 20) + " 秒）");
                } else if (exitNoElytraWaitTicks % 100 == 0) {
                    System.out.println("[古城飞行] 顺竖井起飞：仍在等鞘翅（已等 " + (exitNoElytraWaitTicks / 20)
                        + " 秒 / 上限 " + (EXIT_NO_ELYTRA_WAIT_MAX / 20) + " 秒），继续等，不关功能");
                }
                if (exitNoElytraWaitTicks >= EXIT_NO_ELYTRA_WAIT_MAX) {
                    System.out.println("[古城飞行] 顺竖井起飞失败：等了 " + (EXIT_NO_ELYTRA_WAIT_MAX / 20)
                        + " 秒还是身上/背包没有鞘翅 → **关闭「古城飞行」**（按你的口径不上挖）");
                    note("§c[fuyi] 出城没有鞘翅（等了 " + (EXIT_NO_ELYTRA_WAIT_MAX / 20)
                        + " 秒仍没有）→ 已关闭「古城飞行」（不再上挖）");
                    toggle();
                }
                return;
            }
            exitNoElytraWaitTicks = 0;   // ★2.6.43：看到鞘翅（或已滑翔）就清掉等待计时
            if (takeoffTryTicks > 200) {
                System.out.println("[古城飞行] 顺竖井起飞失败（尝试 200 tick 未张开鞘翅"
                    + (takeoff.failReason().isEmpty() ? "" : "；" + takeoff.failReason())
                    + "）→ **关闭「古城飞行」**（按你的口径不硬来、不上挖）");
                note("§c[fuyi] 顺竖井起飞失败 → 已关闭「古城飞行」（不再上挖）");
                toggle();
            }
            return;
        }
        // ③ 已滑翔 → 正上仰角 + 补烟花，沿井垂直上升
        // ★2.6.157（22:29:10–12 实跑：`出城：偏出井列 0.20 格 …` 每 tick 刷一行，同时人已经在 y=480 上升）：
        //   因为 `if (!exitDigAnnounced)` 那段**每 tick 都在复位** exitRisen/exitAlignNearAnnounced，
        //   而 `exitDigAnnounced=true` 只写在"离井 >2 格"那一支里 —— 人一靠近井就永远置不上，
        //   于是闩锁每拍被抹掉、日志每拍重打。真正开始上升时在这里补一次置位。
        if (!exitDigAnnounced) {
            exitDigAnnounced = true;
            shaftRising = true;    // ★2.6.168：从这一刻起算"竖井起飞/上升"，自动吃必须关闭
            System.out.println("[古城飞行] 顺竖井**垂直起飞**：抬头 + 跳键张鞘翅，沿竖井列 "
                + p.getBlockX() + "," + p.getBlockZ() + " 用烟花升起（★2.6.21：不挖任何方块、不再上挖；当前 y="
                + p.getBlockY() + " → 地表 " + surf + "）");
        }
        shaftRising = true;
        // ★2.6.88：这里是 disarm（会松开跳键）——改成 keepGlide（按住）。
        //   2.6.87 及以前每拍在这里松开跳键 → 服务端收鞘翅 → 火箭失效 → 人掉下去 →
        //   下一拍 !isGliding 回到起飞分支 → armTakeoff 重新上膛（startAttempts 清零，
        //   所以日志里 339 次重试全打「第 1 次」）→ 再起飞。实测 25 次竖井上升有 19 次这样
        //   空转，最长一次 2511 秒（42 分钟），烟花生烧掉几百发。
        // ★2.6.130：**先松前进键，再按住跳键**。旧顺序是 keepGlide() 之后又 releaseMoveKeys()，
        //   后者会把 jump 一起松开 —— 2.6.88 想让上升段一直按住跳键，实际每拍都被这条松掉。
        //   出城爬升只需要竖直方向，前进键必须松；跳键必须留。
        takeoffTryTicks = 0;
        releaseMoveKeys();
        takeoff.keepGlide(p);
        takeoff.pitch = ElytraFlight.TAKEOFF_PITCH;   // ★2.6.41 刀甲：把共用值还回去，别污染下一程的起飞
        // ★2.6.41 刀甲：-85 → -90，并把旋转**发给服务端**。原写法只本地 setPitch(-85)：既留了 5° 斜量
        //   （2.6.40 实跑 3 秒 z 偏 +8.6 格），服务端/Grim 认的还是旧朝向。照抄自动宝库
        //   AutoVaultRunner.RISE_SHAFT（:4128-4129）那套实证手法。
        p.setPitch(EXIT_RISE_PITCH);
        DV.of(McApi.class).sendLook(p, p.getX(), p.getY(), p.getZ(), p.getYaw(), EXIT_RISE_PITCH, p.isOnGround());
        // ★2.6.135（用户 2026-10-24："竖井向上飞行中途莫名奇妙停止放烟花"）：
        //   旧写法是 `waitTicks % 20 == 0` 才试一次 + 冷却 1200ms —— 卡顿/被按回时**这一拍永远轮不到**，
        //   于是 17:00:55 那 11 拍（0.55 秒）竖直速度归零、人往下掉，烟花却一发没补。
        //   现在：**每 tick 都试**（冷却由 tryUseFirework 的时间戳自己控），并把冷却收到
        //   {@link #RISE_FIREWORK_COOLDOWN_MS}，保证"卡住那一拍"也能补上一发。
        FireworkUse.tryUseFirework(fireworkTimer, fireworkCooldownMs(), false, true, false);
        waitTicks++;
        if (waitTicks % 100 == 0) {
            System.out.println("[古城飞行] 顺竖井上升中：y=" + (int) p.getY() + " → 地表 y=" + surf
                + "（还差 " + (int) (surf - p.getY()) + " 格），滑翔=" + p.isGliding()
                + "，烟花=" + FireworkUse.countFireworks(true));
        }
        // ★2.6.88 探针（用户 2026-10-19「新探针也加上」）：井里上升这一路**逐拍快照**。
        //   为什么必须单独埋：2.6.87 那套探针挂在「开箱测试」的 stuck() 判定里，
        //   而竖井上升走的是本文件这条独立流程，**根本不经过那个判定** —— 2.6.87 那一版
        //   根本抓不到「人卡在井里」这件事。
        //   现在每 20 拍打一行（正常爬 160~240 格 ≈ 10 行/次，可接受），并且**卡住时加密到每拍一行**。
        shaftRiseProbe(p, x, z, surf);
    }

    /** ★2.6.88 探针：本段竖井上升的进度（上一拍 y / 已上升格数），用来判「在动」还是「定住」。 */
    private double shaftProbeLastY = Double.NaN;
    private int shaftProbeStillTicks = 0;

    /**
     * ★2.6.88 探针：井里上升的逐拍快照（只打，不改任何行为）。
     *
     * <p><b>要能一眼分清的两件事</b>：
     * <ol>
     *   <li><b>人到底在不在动</b> —— 印本拍 y 与上一拍 y 的差（0 就是定住了）。</li>
     *   <li><b>头顶那一格是什么方块</b> —— 空 = 井确实是通的（那问题就在速度/滑翔上）；
     *       是方块 = 井真的堵死了。竖井是自己挖的，本该全空，所以这一项是反证用的。</li>
     * </ol>
     * 另外印滑翔标志、跳键是否按住（验 2.6.88 的改动有没有真的生效）、速度、烟花数、服务端校正次数。
     */
    private void shaftRiseProbe(ClientPlayerEntity p, int x, int z, int surf) {
        double y = p.getY();
        if (Double.isNaN(shaftProbeLastY)) shaftProbeLastY = y;
        double dy = y - shaftProbeLastY;
        if (Math.abs(dy) < 0.0001) shaftProbeStillTicks++;
        else shaftProbeStillTicks = 0;
        shaftProbeLastY = y;

        // 正常 20 拍一行；定住后每拍一行（最多连打 60 行，再卡就是稳定的死循环，没必要铺满）
        boolean still = shaftProbeStillTicks > 3;
        if (!still && waitTicks % 20 != 0) return;
        if (still && shaftProbeStillTicks > 60) return;

        String head = "?";
        try {
            if (mc.world != null) {
                net.minecraft.util.math.BlockPos hp = p.getBlockPos().up();
                head = mc.world.getBlockState(hp).getBlock().getName().getString();
            }
        } catch (Throwable ignored) { }

        System.out.println(String.format(
            "[古城飞行][井里探针]%s tick=%d 位置=(%.1f,%.1f,%.1f) 本拍dy=%+.3f 定住=%d拍 速度=(%.2f,%.2f,%.2f) "
                + "滑翔=%b 跳键按住=%b 烟花=%d 头顶格(y+%d)=%s 地表=%d",
            still ? "【卡】" : "      ", waitTicks, p.getX(), p.getY(), p.getZ(), dy, shaftProbeStillTicks,
            p.getVelocity().x, p.getVelocity().y, p.getVelocity().z,
            p.isGliding(), takeoff.holdGlideAfterStart, FireworkUse.countFireworks(true),
            1, head, surf));
    }

    // ================= 垃圾丢弃（★只在城外相位做，见 onTick 的相位白名单） =================
    // 进到城里之后背包归「开箱测试」管（它有自己那份 doTrash，跑在它的相位机里）——
    // 按铁律，城内不许有本模块的动作，所以这里只在 SELECT/ENTER_FLY/ENTER_DIG 三个城外相位被调用。

    /**
     * ① 丢垃圾（用户 2026-09-26 要求）：**保留石头或原石 64 个**（垫方块要用的材料，起飞前"垫高"靠它）。
     * <p>规则严格按用户口径：
     * <ul>
     *   <li>只认两种：{@code minecraft:stone}（石头）与 {@code minecraft:cobblestone}（原石），别的都不算；</li>
     *   <li>两者选其一：两种都有 → **保石头**（原石按普通废弃物丢）；只有原石 → 保原石；</li>
     *   <li>低于 64 不丢；高于 64 **只丢多出来的**（最终恰好留 64 个）。</li>
     * </ul>
     * 计数按"本轮已经保留了多少"算：`keepExcess - excessThrown`（keepExcess = 背包现有 - 64），
     * 只有落在这个额度内的才丢；额度和用完之后该种方块**一个都不动** ——
     * 既不会把第 65 个又留下，也不会把要保留的 64 个丢掉。
     */
    private void doTrash() {
        if (mc.player == null) return;
        trashTimer++;
        if (trashTimer < 60) return;
        trashTimer = 0;
        if (trashCooldown > 0) {
            trashCooldown--;
            return;
        }
        ClientPlayerEntity p = mc.player;
        // ★① 本轮保留的垫方块（石头优先，其次原石；两种都没有 = null）
        Item keepBlock = pillarKeepItem(p);
        int keepHave = keepBlock == null ? 0 : countItems(p, keepBlock);
        int keepExcess = Math.max(0, keepHave - PILLAR_KEEP_COUNT);
        logTrashKeepPlan(p, keepBlock, keepHave, keepExcess);
        int dropped = 0;            // 本 tick 已发出的丢弃动作数
        int excessThrown = 0;       // 其中属于"多余的垫方块"的个数
        // ★2.6.44 修问题4：本轮丢掉的东西（名字 × 个数），只用来留痕 —— 见方法末尾那行日志。
        java.util.LinkedHashMap<String, Integer> droppedNames = new java.util.LinkedHashMap<>();
        for (int i = 0; i <= 35 && dropped < TRASH_DROPS_PER_PASS; i++) {
            ItemStack s = p.getInventory().getStack(i);
            if (s.isEmpty()) continue;
            if (keepBlock != null && s.isOf(keepBlock)) {
                // ★① 垫方块：只丢"高于 64 的多出来的部分"，额度 = keepExcess - 本轮已丢的个数
                int allow = keepExcess - excessThrown;
                if (allow <= 0) continue;                     // 这一格整个属于要保留的 64 个 → 一个都不动
                if (s.getCount() <= allow) {
                    throwSlot(p, i, 1);                       // 整堆都是多余的 → 一次丢整组（沿用既有写法）
                    dropped++;
                    excessThrown += s.getCount();
                } else {
                    // 只多出一部分 → 一个一个丢（button=0），绝不整组丢（整组丢会把要保留的 64 个里的也丢掉）
                    while (excessThrown < keepExcess && dropped < TRASH_DROPS_PER_PASS) {
                        throwSlot(p, i, 0);
                        dropped++;
                        excessThrown++;
                    }
                }
                continue;
            }
            if (keepItem(s)) continue;
            throwSlot(p, i, 1);
            dropped++;
            // ★2.6.71（用户 2026-10-13："还是丢出了紫水晶"）：**打物品 id，不打显示名**。
            //   2.6.70 实跑 22:40:04 / 22:40:10 / 22:41:47 / 22:41:53 四行全是
            //   「丢弃垃圾：**空气** x6 / x8 / x3 / x2」—— 显示名根本认不出丢的是什么东西
            //   （本版本没装中文语言包，getName() 拿不到正常名字），于是"到底丢没丢紫水晶"根本查不了。
            //   改成打注册表 id（minecraft:amethyst_shard 这种），日志不会再骗人。
            droppedNames.merge(net.minecraft.registry.Registries.ITEM.getId(s.getItem()).toString(),
                    1, Integer::sum);
        }
        if (excessThrown > 0) {
            System.out.println("[古城飞行] 丢弃多余的" + pillarItemName(keepBlock) + " x" + excessThrown);
        }
        // ★2.6.44 修问题4（2.6.43 实跑取证：本方法一轮丢 12 次动作却**一行物品名都没有**，
        //   白名单里的末影珍珠就是这么被静默丢掉的）：现在每轮把丢掉的东西按"名字 ×个数"打一行，
        //   再丢错东西也能一眼从日志看出来。
        if (!droppedNames.isEmpty()) {
            StringBuilder sb = new StringBuilder();
            droppedNames.forEach((n, c) -> {
                if (sb.length() > 0) sb.append("、");
                sb.append(n).append(" x").append(c);
            });
            System.out.println("[古城飞行] 丢弃垃圾：" + sb + "（本轮丢弃动作 " + dropped + " 次）");
        }
        if (dropped > 0) trashCooldown = 1;
    }

    /** ① 发一次"丢弃"点击包：button=1 丢整组、button=0 只丢一个（与工程既有的丢垃圾写法一致）。 */
    private void throwSlot(ClientPlayerEntity p, int invSlot, int button) {
        mc.interactionManager.clickSlot(p.playerScreenHandler.syncId, SlotUtil.screenSlot(invSlot), button,
            SlotActionType.THROW, p);
    }

    /**
     * ① 垫方块类型：背包(0..35)里有**石头** → 石头；没石头只有**原石** → 原石；都没有 → null。
     * （只有这两种，深板岩/圆石变种/泥土等一律不算 —— 用户明确"只有这两种"。）
     */
    private static Item pillarKeepItem(ClientPlayerEntity p) {
        boolean stone = false, cobble = false;
        var inv = p.getInventory();
        for (int i = 0; i <= 35; i++) {
            ItemStack s = inv.getStack(i);
            if (s.isEmpty()) continue;
            if (s.isOf(Items.STONE)) stone = true;
            else if (s.isOf(Items.COBBLESTONE)) cobble = true;
        }
        return stone ? Items.STONE : (cobble ? Items.COBBLESTONE : null);
    }

    /** ① 背包(0..35)里某种物品的总数。 */
    private static int countItems(ClientPlayerEntity p, Item item) {
        int c = 0;
        var inv = p.getInventory();
        for (int i = 0; i <= 35; i++) {
            ItemStack s = inv.getStack(i);
            if (!s.isEmpty() && s.isOf(item)) c += s.getCount();
        }
        return c;
    }

    /** ① 垫方块的中文名（日志用；只认石头/原石两种）。 */
    private static String pillarItemName(Item item) {
        if (item == Items.STONE) return "石头";
        if (item == Items.COBBLESTONE) return "原石";
        return "石头/原石";          // item == null（手上已经没有了）：日志里也写清楚
    }

    /** ② 方块 id（头顶挖掘日志用；照 CitySupplyRunner 的写法走 Registries.BLOCK）。 */
    private static String blockId(BlockState st) {
        return net.minecraft.registry.Registries.BLOCK.getId(st.getBlock()).toString();
    }
    /** ① 本轮丢弃的"保留垫方块"计划日志（同一句话只打一次，防每 3 秒刷一行）。 */
    private void logTrashKeepPlan(ClientPlayerEntity p, Item keepBlock, int keepHave, int keepExcess) {
        String msg;
        if (keepBlock == null) {
            msg = "[古城飞行] 背包里没有石头/原石，垫方块可能没材料";
        } else {
            msg = "[古城飞行] 丢垃圾保留垫方块：" + pillarItemName(keepBlock) + " x" + PILLAR_KEEP_COUNT;
            if (keepBlock == Items.STONE && hasItemOf(p, Items.COBBLESTONE)) {
                msg += "（背包里石头与原石都有 → 优先石头，原石按普通废弃物处理）";
            }
            if (keepExcess > 0) msg += "（背包现有 " + keepHave + " 个，多余 " + keepExcess + " 个待丢）";
        }
        if (msg.equals(lastTrashKeepLog)) return;
        lastTrashKeepLog = msg;
        System.out.println(msg);
    }

    /** ① 背包(0..35)里有没有这种物品（只用于"两种都有 → 优先石头"那行说明日志的准确性）。 */
    private static boolean hasItemOf(ClientPlayerEntity p, Item item) {
        var inv = p.getInventory();
        for (int i = 0; i <= 35; i++) {
            ItemStack s = inv.getStack(i);
            if (!s.isEmpty() && s.isOf(item)) return true;
        }
        return false;
    }

    /** ① 上一行"保留垫方块"日志（去重用；内容变了才再打）。 */
    private String lastTrashKeepLog = null;

    private boolean keepItem(ItemStack s) {
        // ★① 注意：垫方块（石头/原石）**不在这里**判定 —— 它要在 doTrash 里按"保留 64 个、
        //   只丢多出来的"处理（单看一件物品判不出"该不该丢"），见 doTrash 里 keepBlock 那一段。
        if (fuyi.modid.AutoVaultRunner.isKeepItem(s)) return true;
        // ★2.6.44 修问题4（2.6.43 实跑 21:27–21:44 一条"丢弃"日志都没有、珍珠却不翼而飞）：
        //   本方法原来是**唯一**的丢弃判据，而它不认「y0 补给·保留物品」白名单（modules.nbt 里
        //   确实存着 minecraft:ender_pearl），于是白名单上的东西被当成普通垃圾丢掉，还一行日志都没有。
        //   开箱测试那边的 ChestTest.keepItem 早就在认这份白名单（所以那边的珍珠没事），
        //   这里照同一口径补上（同包直呼，CitySupplyPack.isCityProtectedPublic 就是为它开的口子）。
        if (CitySupplyPack.isCityProtectedPublic(s)) return true;
        // ★2.6.68（用户 2026-10-13 原话："我在需要从箱子里拿取的物品里加入的紫水晶，结果呢，
        //   因为丢弃白名单里没有，你就把紫水晶当垃圾丢掉，我希望获取的东西可能是垃圾吗？"）：
        //   **丢弃判定 = 并集**，「拿取白名单」是这个并集里的**一项**（不是替代其余各项）：
        //   自动宝库保留项 ∪ y0 补给保留项 ∪ **拿取白名单** ∪ 食物 ∪ 斧头 ∪ 盔甲。
        //   白名单里新增物品时只改「开箱测试」那一处，这边自动跟着生效，
        //   再不会出现"从箱子里取出来、转头又被当垃圾丢掉"。
        ChestTest lootOwner = executor();
        if (lootOwner != null && lootOwner.lootWhitelisted(s)) return true;
        // ★2.0.243（用户要求）：食物一律不丢（同开箱测试）
        if (DV.of(fuyi.modid.FoodDetector.class).isFood(s)) return true;
        if (s.isIn(ItemTags.AXES)) return true;
        return s.isIn(ItemTags.HEAD_ARMOR) || s.isIn(ItemTags.CHEST_ARMOR)
            || s.isIn(ItemTags.LEG_ARMOR) || s.isIn(ItemTags.FOOT_ARMOR);
    }

    // ================= 工具 =================

    /**
     * 身上有没有鞘翅（胸槽 / 背包 0-35 / 副手 / 手上光标）。
     * ★2.3.0：只做"检查"，不做换装 —— 换装交给自动宝库那套（{@code ElytraFlight.ensureElytraEquipped}
     * 在它自己的 takeoff 里会做）。
     */
    private boolean hasElytra() {
        ClientPlayerEntity p = mc.player;
        if (p == null) return false;
        if (p.getEquippedStack(net.minecraft.entity.EquipmentSlot.CHEST).isOf(Items.ELYTRA)) return true;
        var inv = p.getInventory();
        for (int i = 0; i <= 35; i++) {
            if (inv.getStack(i).isOf(Items.ELYTRA)) return true;
        }
        if (inv.getStack(40).isOf(Items.ELYTRA)) return true;   // 副手
        return p.currentScreenHandler != null
            && p.currentScreenHandler.getCursorStack().isOf(Items.ELYTRA);
    }

    private long resolveSeed() {
        String v = seedSetting.get().trim();
        if (!isEmptyString(v)) {
            try {
                return Long.parseLong(v);
            } catch (NumberFormatException e) {
                return v.hashCode();
            }
        }
        return SeedStore.getSeed(mc);
    }

    private static boolean isEmptyString(String v) {
        return v == null || v.isEmpty();
    }

    // ================= ★2.6.127：井列蓝线（常显） =================
    /**
     * ★2.6.127（用户 2026-10-23："只要功能没有关闭，在数据内就一直标一条和规划线一样的蓝色数值线，
     * 从最底一直到地表"）→ ★2.6.135（"线很细、只标没挖的部分"）→ **2.6.148 定稿**。
     *
     * ★2.6.148（用户 2026-10-25 原话："我要的竖井线是一根！…它只能放在竖井正中间啊，
     * 它就是玩家飞行出去的路线，就是为了你规划不出来的时候我也能手动飞出去"）：
     * **一根**贯穿整个竖井的深蓝线，位置 = 井列正中心（{@code col.x+0.5, col.z+0.5}）。
     *
     * <p>画法照搬平飞规划线（{@code ChestTest.rV}）：两片互相垂直、有宽度的竖直面 —— 看上去就是一条线，
     * 不是逐格方框（旧写法一列 300 格 = 300 个立方框），也不是 4 条棱。
     * 底端取竖井最底格（不跟玩家走），顶端取地表，挖没挖过都画满。
     */
    private static final meteordevelopment.meteorclient.utils.render.color.Color C_SHAFT_LINE =
        new meteordevelopment.meteorclient.utils.render.color.Color(20, 70, 220, 255);
    /** ★2.6.148：竖井线宽度（格），与平飞规划线同一量级。 */
    private static final double SHAFT_LINE_WIDTH = 0.22;

    @meteordevelopment.orbit.EventHandler
    private void onRenderShaftLine(meteordevelopment.meteorclient.events.render.Render3DEvent event) {
        if (mc.player == null || mc.world == null) return;
        BlockPos col = (enterShaftColumn != null) ? enterShaftColumn
            : (vertDigColumn != null ? vertDigColumn : shaftLineMemory);
        if (col == null) return;
        int bottom = col.getY();
        // ★2.6.150（用户 2026-10-25："你的深蓝色竖井线只标出没有挖掘的部分，而已经挖掘的部分就没有蓝线"）：
        //   **顶端不能用这一列的 getTopY** —— 井挖下去以后，这一列最高的方块就是"当前挖到的深度"，
        //   top 跟着往下走，于是只剩"井底 → 当前深度"那一段（没挖的），挖成空气的上半段就不画了。
        //   改取井列周围 ±2 那几列的最高地表（它们没被挖，代表原地表），整根井就画满了。
        int top = 0;
        for (int dx = -2; dx <= 2; dx += 2) {
            for (int dz = -2; dz <= 2; dz += 2) {
                top = Math.max(top, mc.world.getTopY(net.minecraft.world.Heightmap.Type.MOTION_BLOCKING,
                    col.getX() + dx, col.getZ() + dz));
            }
        }
        if (top <= bottom) top = bottom + 1;
        // 一根线：井列正中心，贯穿井底 → 地表。
        double cx = col.getX() + 0.5, cz = col.getZ() + 0.5;
        double hw = SHAFT_LINE_WIDTH / 2.0;
        event.renderer.quadVertical(cx - hw, bottom, cz, cx + hw, top, cz, C_SHAFT_LINE);
        event.renderer.quadVertical(cx, bottom, cz - hw, cx, top, cz + hw, C_SHAFT_LINE);
    }

    /** ★2.6.127：本次会话最近一次确定的竖井列（换城清空，模块关闭也清空）。 */
    private BlockPos shaftLineMemory = null;

    /** ★2.6.98：进度只写日志，不再发聊天栏（用户要求：改在坐标下方显示）。 */
    private void note(String fmt, Object... args) {
        System.out.println("[古城飞行] " + String.format(fmt, args));
    }

    /** ★2.6.98：出错 → 右上角红字（并写日志），不再发聊天栏。 */
    private void hudError(String msg) {
        HudStatus.error(msg);
        System.out.println("[古城飞行] 错误：" + msg);
    }

    private Phase hudLastPhase = null;
    private boolean hudLastSupply = false;

    /**
     * ★2.6.98（用户要求）：把**当前环节**推到右上角坐标下方。
     * <p>主环节一行、子环节缩进一行、细节再缩进一行（例如 飞行前往 → 降落 → 预备落地水）。
     * 相位一变，旧环节先变绿闪几秒，再换上新环节；出错由 {@link #hudError} 直接标红。
     */
    private void updateHudStatus() {
        boolean supply = citySupply.isRunning();
        if (supply) {
            if (!hudLastSupply) {
                HudStatus.done();          // 上一个环节（入城下挖 / 出城上挖）完成
                hudLastSupply = true;
            }
            HudStatus.set("y0 补给", citySupply.hudPhaseLabel(), null);
            hudLastPhase = phase;
            return;
        }
        if (hudLastSupply) {
            HudStatus.done();              // 补给完成
            hudLastSupply = false;
        }
        if (phase != hudLastPhase) {
            if (hudLastPhase != null) {
                HudStatus.done();
            }
            hudLastPhase = phase;
        }
        switch (phase) {
            case SELECT -> HudStatus.set("寻找古城", "搜索中", null);
            case DIG_UP -> HudStatus.set("准备起飞", "确认地表", null);
            case TAKEOFF -> HudStatus.set("起飞", "张开鞘翅", null);
            case ENTER_FLY -> {
                String sub;
                String detail = null;
                if (entryLandingHandedOff) {
                    // ★2.6.111：入城落地段 = 古城内同一条鞘翅平飞，不再显示"预备落地水"
                    ChestTest ex = executor();
                    sub = "平飞落地";
                    detail = (ex != null && ex.isExternalSession())
                        ? "竖井列顶 · " + ex.externalPhaseLabel()
                        : "竖井列顶";
                } else if (flight.isLandingNow()) {
                    sub = "降落";
                    detail = flight.mlgWaterPlaced() ? "落地水已放" : "预备落地水";
                } else if (flight.isClimbing()) {
                    sub = "补充高度";
                } else {
                    sub = "滑翔";
                }
                HudStatus.set("飞行前往", sub, detail);
            }
            case ENTER_DIG -> HudStatus.set("入城下挖", "垂直下挖", null);
            case LOOTING -> {
                ChestTest ex = executor();
                if (ex != null && ex.isExternalSession()) {
                    HudStatus.set("城内开箱",
                        "目标 " + ex.externalTargetNumber() + "/" + ex.externalTargetTotal(),
                        ex.externalPhaseLabel());
                } else {
                    HudStatus.set("城内开箱", "收尾", null);
                }
            }
            case EXIT_FIND -> HudStatus.set("出城", "找返回竖井的路", null);
            case EXIT_FLY -> HudStatus.set("出城", "飞回竖井", null);
            case EXIT_DIG -> HudStatus.set("出城", "顺竖井升到地表", null);
            case RECOVER -> HudStatus.set("恢复中", "重新张鞘翅/起飞", null);
            case DONE -> HudStatus.set("已停止", null, null);
        }
    }

    /**
     * 右上角 HUD：下一座古城目的地的坐标 + 实时剩余距离 + 当前环节。
     * <p>只在「古城飞行」模块启用时才会被事件总线派发（Module.toggle 时订阅/退订），
     * 所以不额外做启用判断；关掉模块，这个 HUD 就跟着消失。
     */
    @EventHandler
    private void onRenderHud(Render2DEvent event) {
        if (mc.player == null || mc.world == null || event.drawContext == null) {
            return;
        }
        String line1;
        String line2;
        if (currentCity == null) {
            line1 = "古城目的地：搜索中";
            line2 = "";
        } else {
            line1 = "古城目的地 " + currentCity.getX() + " " + currentCity.getY() + " " + currentCity.getZ();
            double dist = Math.hypot(mc.player.getX() - (currentCity.getX() + 0.5),
                mc.player.getZ() - (currentCity.getZ() + 0.5));
            line2 = "剩余距离 " + Math.round(dist) + " 格";
        }
        int right = event.screenWidth - 6;
        int y = 6;
        int lineH = mc.textRenderer.fontHeight + 2;
        int coordWidth = mc.textRenderer.getWidth(line1);
        int coordCenterX = right - coordWidth / 2;   // 环节名以这一行为中心对齐
        event.drawContext.drawText(mc.textRenderer, line1,
            right - coordWidth, y, 0xFF55FFFF, true);
        if (!line2.isEmpty()) {
            y += lineH;
            event.drawContext.drawText(mc.textRenderer, line2,
                coordCenterX - mc.textRenderer.getWidth(line2) / 2, y, 0xFFFFFF55, true);
        }
        // ★2.6.99：坐标下方逐行显示当前环节（主 / 子 / 细节），每一行都与坐标行居中对齐。
        HudStatus.Snapshot st = HudStatus.snapshot();
        if (st.empty()) {
            return;
        }
        int color = switch (st.state()) {
            case RUNNING -> 0xFFFFD24A;    // 黄：正在运行
            case ERROR -> 0xFFFF5555;      // 红：出错 / 本环节失败
            case DONE -> st.blinkOn() ? 0xFF55FF55 : 0xFFFFFFFF;   // 绿/白快速闪烁
        };
        y += lineH + 4;
        event.drawContext.drawText(mc.textRenderer, st.main(),
            coordCenterX - mc.textRenderer.getWidth(st.main()) / 2, y, color, true);
        if (!st.sub().isEmpty()) {
            y += lineH;
            event.drawContext.drawText(mc.textRenderer, st.sub(),
                coordCenterX - mc.textRenderer.getWidth(st.sub()) / 2, y, color, true);
        }
        if (!st.detail().isEmpty()) {
            y += lineH;
            event.drawContext.drawText(mc.textRenderer, st.detail(),
                coordCenterX - mc.textRenderer.getWidth(st.detail()) / 2, y, color, true);
        }
    }

    @Override
    public String getInfoString() {
        return phase.name();
    }
}
