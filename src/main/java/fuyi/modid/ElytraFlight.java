package fuyi.modid;

import fuyi.modid.McApi;
import fuyi.modid.dynamic.DV;
import fuyi.modid.supply.SlotUtil;
import net.minecraft.block.Blocks;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.client.option.KeyBinding;
import net.minecraft.entity.EquipmentSlot;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.network.packet.c2s.play.ClientCommandC2SPacket;
import net.minecraft.registry.tag.ItemTags;
import net.minecraft.screen.slot.SlotActionType;
import net.minecraft.util.Hand;
import net.minecraft.text.Text;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;

/**
 * 鞘翅飞行控制器（参考 meteor-stashhunting-addon 的 Pitch40 滑翔思路）。
 *
 * 核心：用「高度带振荡」实现快速前行 —— Pitch40 之所以快，是因为它用【固定俯角俯冲】把高度换成前向速度，
 *       而不是一直仰头慢爬。MC 中 pitch 负值=抬头/上视，正值=低头/下视；向下俯冲时重力把高度转成速度，
 *       所以滑翔速度远高于仰头。
 *
 * 起飞：垂直仰视(-85°)并按住跳跃键离地；离地后发送 START_FALL_FLYING 包（等同空中按空格张鞘翅），
 *       立即右键消耗一枚烟花给初始上推。海上起飞：若浮在水面/泡在水里则先持续按跳跃键上浮跳出水面
 *       （"多按几下空格"），等整个身体离开水后再张鞘翅+烟花——水中无法张开鞘翅。
 * 爬升段（低于高度带下界 315）：仰角 -40°（Pitch40 角度）朝目标，仅在「开始下坠」时补一枚烟花（自适应，
 *       不空耗）；同时按住前进键，爬升也带前进。
 * 俯冲滑翔段（315 以上）：【固定 +45° 俯角】按住前进键俯冲，把高度转成高速前向滑行 —— 这是快速前行的关键。
 *       初次抬升到 500 以上后，俯冲滑翔一直掉到 315 以下才再次消耗烟花抬升，如此在大高度带内往复，
 *       净效果高速前进又不会坠地，且极少耗烟花。
 * 降落：一旦「到目标上空(几乎头顶)」就「锁定降落」——**不做抬头失速**，采用「锁定视角→笔直下坠→临地抬头制动(flare)」的快速落地法
 *       （绝不使用水桶）。下坠段【绝不按前进键、且锁定视角】：进入降落瞬间即把 yaw 与俯角全部锁死，
 *       之后每 tick 不再用 atan2 重算俯角、不再追目标改朝向，只沿锁定的方向笔直下坠、直奔目标正上方，
 *       触地前最后 ~60 格(FLARE_HEIGHT)即开始抬头(负 pitch)靠空气阻力强力泄速、并【原地小范围绕圈】保持在目标点上方、松开前进键 → 无伤落地
 *       （比低头滑翔减速更猛更稳，且绝不前冲滑过目标）。
 *       全程不放烟花加速；锁定后未落地前绝不再转回俯冲，彻底解决“到达上空却一直往前滑、不降落”与“高空慢滑耗时间”。
 *       下坠阶段锁定视角不前进（垂直掉）、临地前冲滑翔+小圈保持在目标点（按住前进、保留触地水平速）——这就是用户要求的「锁定向下、近地前冲、原地小圈保持」。
 *       无摔伤关键：临地 flare 用「略向下俯角+按住前进」的前冲滑翔而非「抬头失速」，保证带着水平速度触地；
 *       原版鞘翅落地伤害随水平速度升高而骤减，水平速够高即无伤，由此彻底规避近垂直慢速触地的摔伤/摔死。
 *       地形避让：下坠时若「当前列及前进方向前方」夹着高于目标地表的实体方块（山），立即拉平滑翔飞越，杜绝近垂直螺旋下坠撞山。
 *       海洋上方密室已在「选点阶段」过滤；运行时还有一道海洋兜底（触水前取消并改飞下一陆地密室）。
 *
 * 飞行高空不做刷怪笼视线避让（地面已由 Baritone 的 14 格设置处理），避免 yaw 跳变。
 */
public final class ElytraFlight {

    // 仰角（MC 中 pitch 负值=抬头/上视，正值=低头/下视）
    /** 起飞仰角：正常爬升角（-45°），推力带前向 → 正常速度滑翔起飞；不再 -85° 垂直仰视（纯上推会失速被重力拉回）。
     *  ★ 2.0.309：由 private 改 public——AutoVaultRunner 的「起飞判线」必须与真实起飞仰角逐帧一致，
     *  共用同一常量，杜绝两处各写一份角度导致「判的那条线」与「真飞的方向」漂移。 */
    public static final float TAKEOFF_PITCH = -45f;
    private static final float CLIMB_PITCH   = -40f;  // 爬升：Pitch40 角度（抬头）
    private static final float DIVE_PITCH    =  45f;  // 俯冲滑翔：固定俯角（低头），把高度换成前向速度 → 快速前行
    private static final float APPROACH_PITCH = 62f;  // 接近目标时的陡角俯冲：比巡航俯冲(45°)更陡，真正「急转往下」扎向目标，同时仍按前进键收近水平距离；62°(原75°)让水平收得更快，避免俯冲中水平还没收完就贴地（无刹车间）
    // 男中音（Baritone）地狱落地法：受控滑翔下降、不用水桶。
    // 锁定降落后按「距地表高度」收俯角：高空略陡快速掉高，低空近平、触地前拉平制动，
    // 靠滑翔升力把竖直速度压到极低 → 无伤落地。全程不放烟花加速、不猛冲。
    // ★2.3.61（用户："将它改成这种模式"）：上面这套的**具体曲线**已改成照抄用户手飞实录
    //   （fuyi/behavior_20260927_130155.log 的三次无伤落地）：90° 垂直俯冲 → 离地 170 格起**连续**
    //   削到 5° → 贴地区不按前进、下沉率 3~5 格/s，**不绕圈、不提前关滑翔**；
    //   并删掉"240 tick 固定超时 → 重飞"（用户报的拉回感）。见 LAND_FLARE_HIGH / LAND_PITCH_* 。
    private static final double FLARE_HEIGHT      = 110.0; // 进入「抬头制动(flare)」区的高度（方块）：110 格，给高速下坠(尤其急转俯冲扎下后)充足刹车距离→无伤落地（vDist 改用向下真实地面扫描，杜绝区块未加载时 flare 永不触发）
    // 保留触地水平速（无摔伤关键）：flare 临地不再「完全抬头失速」(旧 -62° 把水平速也吃干→近垂直慢速触地仍可能摔伤)，
    // 改为「前冲滑翔」(略向下俯角 + 按住前进)，保持水平速度，靠鞘翅物理把落地冲击(含竖直分量)压到安全——
    // 原版鞘翅落地伤害随水平速度升高而骤减，水平速够高即无伤。★2.3.61：螺旋(CIRCLE_STEP)已不用（实录不绕圈）。
    private static final float  GLIDE_LAND_PITCH_TOP    = 30f; // ★2.3.61 起降落不再用这两档（保留常量备用）
    private static final float  GLIDE_LAND_PITCH_BOTTOM = 18f; // ★2.3.61 起降落不再用这两档（保留常量备用）
    // ====================================================================
    // ★2.3.92（用户 2026-09-28："查看日志，除了古城飞行之外，我还开启了行为记录。你的降落完全不符合我的行为。"）
    //   —— 我 2.3.61 那版把实录**读错了**，这一版按**逐 tick 的 pitch 真值**重读
    //   `fuyi/behavior_20260927_130155.log`（三次无伤落地），实测曲线是：
    //     ① **高空保持 ~84~85° 俯冲**（不是"开始抬头"）：13:02:39 y=346 pitch=84.6 → 13:02:43.95 y=149.5
    //        仍是 pitch=57 → 即 **到离地约 38 格才开始抬头**（不是 110~170 格！我 2.3.61 把"俯冲段"
    //        当成了"抬头段"，于是模块从 170 格就开始抬、整段以 3~4.7 格/s 往下爬）；
    //     ② **抬头是急拉**：13:02:44.553→44.755（0.2 秒）pitch 32°→15°→-2°→-13°（还过冲到抬头侧），
    //        然后稳定在 ~0~7° 近水平贴地；第二次（13:03:03，地面 y=90）从离地 47 格开始拉：
    //        60°→45°→38°→26°，最后 18 格稳定 26°、触地 4.7 格/s；
    //     ③ 下降**速度**对照（同一次降落）：实录 346→112 用 **8.3 秒（≈28 格/s，俯冲段 42 格/s）**；
    //        而 2.3.91 模块这次（21:59:55→22:00:17）261→116 用了 **31 秒（≈4.7 格/s）**，最后 30 格
    //        只有 **2.3 格/s**（实录同段 12~13 格/s）⇒ 用户看到的"完全不符合"就是这个：**抬头太早、整段太慢**。
    //   所以本版把抬头起点从 170 格压到 **45 格**、把贴地区收到 **8 格**、顶部俯角 90°→**85°**
    //   （线性 85°(45格) → 5°(8格) 与实录第二次逐点吻合：离地 25 格=42°(实录 38~42)、18 格=27°(实录 26)、
    //    10 格=9°(实录 #1 约 4~7)）。俯冲段（>45 格）仍是 STEEP_DESCENT_PITCH=89.9°，与实录 84~85° 同量级。
    // ====================================================================
    /** 抬头起点（离地格）：≥ 此高度保持 ~90° 俯冲（★2.3.92：实录 346→150 格都在 84° 俯冲，离地 ~38 格才急拉）。 */
    private static final double LAND_FLARE_HIGH = 45.0;
    /** 贴地区（离地格）：≤ 此高度保持 LAND_PITCH_GROUND 近水平，靠滑翔升力自然掉到触地。 */
    private static final double LAND_FLARE_LOW  = 8.0;
    /** 抬头区顶部俯角（≈垂直向下；实录抬头那一刻的俯角是 84~85°）。 */
    private static final float  LAND_PITCH_TOP    = 85f;
    /** 贴地区俯角（近水平）：实录贴地段俯角 5~15°，下沉率 3~5 格/s。 */
    private static final float  LAND_PITCH_GROUND =  5f;
    /** 「焊死」判据：连续这么多 tick 高度下降不足 {@link #LAND_STALL_DROP} 格才取消降落（取代原来的固定 240 tick）。 */
    private static final int    LAND_STALL_TICKS = 100;
    private static final double LAND_STALL_DROP  = 3.0;
    private static final float  TERRAIN_AVOID_PITCH = 12f; // 地形避让：正下方有山(高于目标地表)挡路时，拉平滑翔飞越，避免垂直硬冲撞山
    private static final int    TERRAIN_LOOKAHEAD   = 18;  // 地形避让近距前瞻（格）：仅检查脚下 18 格内是否有实体方块，杜绝「从脚底扫到地表整列」误判远处地形→强制平飞落不下来
    private static final int    DIVE_DWELL    = 15;     // 俯冲/爬升切换后的最小保持 tick（抗抖动）：杜绝高度带边界附近每 tick 互翻，导致高空剧烈正反转向(俯角↔仰角疯狂切换)
    private static final float  STEEP_DESCENT_PITCH = 89.9f;  // 下坠锁定俯角：≈90°(cos≈0 → look 向量水平分量≈0)，真正垂直向下、无前向残漂；原 87° 残留 ~3° 前向分量会沿锁定航向持续前漂
    private static final float  MLG_PITCH    = 90f;  // (保留：备用，主落地逻辑已改用滑翔，不依赖水桶)
    private static final int    MLG_TRIGGER  = 8;    // (保留：备用)

    private static final double ARRIVE_HORIZ =  12.0; // 进入降落的触发半径（方块）：放大到 12，确保飞临目标上空即锁定下坠，避免高速俯冲时水平距离卡在 7~9 反复绕圈、始终不降落
    private static final double OCEAN_ABORT_HORIZ = 12.0; // 海洋检验触发半径：与 ARRIVE_HORIZ 对齐，逼近目标到此范围才核海洋，避免远处巡航误弃
    private static final double APPROACH_HORIZ = 28.0; // 接近半径：水平距离 < 此值即强制转入下坠(diving)，杜绝「已在目标附近却处于爬升段往上飞、绕圈不降落」
    /**
     * ★2.6.150（用户 2026-10-25："2 的时候，我在地表也向下，你最好看看日志"）：**允许切陡角俯冲的最小离地高度**。
     *
     * <p>实跑 14:06:05–14:06:15 铁证：人刚被 DIG_UP 顶到地表（y=109，地表≈109），一起飞就滑进 28 格 →
     * 62° 俯冲直接扎进地面 → `flyIntoWall` 掉血 → 鞘翅断（isGliding=false）→ 起飞组件再补 START →
     * 起来又俯冲，10 秒里 `START_FALL_FLYING` 发了 12 次、8 次撞墙、1 次摔伤。
     * 没有高度就没有"高度换速度"，62° 只会往地里钻。现在离地不足这个高度时只爬升，有高度了再俯冲。
     */
    private static final double APPROACH_MIN_ALT = 40.0;
    private static final float  YAW_STEP = 5f;        // 每 tick 朝向最大缓动角度（度）：沿最短角路径缓动，消除突跳/翻转抖动
    private static final float  CIRCLE_STEP = 4f;      // 临地制动时「原地小范围绕圈」的每 tick 转向角（度）：不前进、只打小圈保持在目标点上方
    private static final double SPIRAL_MAX_RADIUS = 14.0; // 旋转降落允许的最大水平偏移：超过则停止自旋、改朝目标收敛，避免大半径扫入水域
    // —— 降落安全阀（修「落水/洼地焊死」）：flare 绕圈在小圈时若仍带前冲，会产生净位移把人带离目标；
    //    或落地位置误入水里/洼地致 standingOnGround 永不满足 → 降落锁定焊死、永不落地、卡死。
    //    正常情况玩家在 horiz≈0 真正落地（landing 块末返回 true），不会触发本阀。
    private static final double LANDING_DRIFT_MAX = 20.0; // 从锁定位置漂移超过此值（格）即取消降落、重飞
    // ★2.3.61：原 `LANDING_MAX_TICKS = 240`（"持续未落地超 12 秒即取消降落、重飞"）**已删除** ——
    //   用户报的"拉回感"就是它（2.3.58 那局两次都在整 12 秒触发）。超时判据换成 LAND_STALL_TICKS / LAND_STALL_DROP。
    private static final double CRUISE_CEIL  = 500.0; // 巡航上限 / 初次抬升目标（飞到 500 以上）
    private static final double DIVE_FLOOR   = 315.0; // 俯冲下界：俯冲滑翔掉到 315 以下才再次消耗烟花抬升
    private static final double TERR_CLEAR   = 15.0;  // 高度带下界相对地表最少净空（防撞地）
    private static final double CLIMB_BOOST_VY = -0.05; // 仅在竖直速度低于此值（开始下坠）才补烟花
    // PlayerScreenHandler 的护甲屏幕槽：head=5, chest=6, legs=7, feet=8（参考 Alien AutoArmor 的 44-invIndex 映射）
    private static final int CHEST_SCREEN_SLOT = 6;

    private int  boostCooldown = 0;
    /** ★2.6.170：主手烟花是临时切上来的 —— 记录原选中格/原屏槽，发完立刻还原。 */
    private int  fireworkPrevSelected = -1;
    private int  fireworkSwapSourceScreen = -1;
    private int  fireworkSwapSelected = -1;
    private int  equipSwapCooldown = 0;   // 装备切换冷却：SWAP/PICKUP 发包后等服务端确认，避免每 tick 重复发导致来回互换
    private boolean tookOff = false;   // 本次起飞是否已放过初始烟花：防止「离地但未张鞘翅」窗口每 tick 连发多枚烟花
    private boolean diving = true;    // true=俯冲滑翔段，false=爬升段（带迟滞，往复于高度带）
    private int     diveDwell = 0;     // 俯冲/爬升抗抖动计时：切换后至少保持 DIVE_DWELL tick，防边界每 tick 互翻
    private boolean landing = false;  // 降落锁定：一旦进入降落，未落地前不再转回飞行（防高速过冲反复绕圈）
    private double landingLockHoriz = 0.0; // 进入降落锁定瞬间的水平距离：供「漂移过多」安全阀参考
    private int    landingTicks = 0;        // 已进入降落锁定的持续 tick 数（只用于日志）
    /** ★2.3.61：「焊死」判据用的两个量 —— 上一段高度基准 / 连续没降够 LAND_STALL_DROP 格的 tick 数。 */
    private double landingStartY = 0.0;
    private int    landStallTicks = 0;
    /** ★2.3.61：本次降落是否已打过"连续抬头"那一行（每次进入降落打一次）。 */
    private boolean landScheduleLogged = false;
    /** 供 runner 在落地前提前判定：是否已锁定降落（即将/正在下坠接近地表）。用于绕过 isGliding 时序弹飞。 */
    public boolean isLandingNow() { return landing; }
    /** ★2.6.98：HUD 用（只读）—— 当前是否在爬升段（补充高度）；false = 俯冲滑翔段。不改任何判定。 */
    public boolean isClimbing() { return !diving; }
    private boolean mlePlaced = false;
    /** ★2.6.214：放水时记下的水块坐标（收水瞄准用；被水冲开也能找回来）。 */
    private net.minecraft.util.math.BlockPos mlgWaterPos = null; // 本次降落是否已放置过 MLG 水（落地后尝试回收水桶）
    private boolean oceanAborted = false; // 本次飞行是否因海洋检验而取消降落（runner 每 tick 消费一次）
    private boolean lastLandingMlg = false; // 最近一次降落是否落在自己放的 MLG 水上（runner 用来区分「MLG 水」与「真海洋」）
    private int lastBucketSlot = -1;      // 已发起换槽请求的水桶源槽（避免每 tick 重复点击换槽）
    private int takeoffWaterLogCd = 0;    // ★ 2026-09-23：水中起飞日志限流（每 40 tick 一行，避免刷屏）
    private float yawSmooth = 0f;         // 平滑后的朝向（每 tick 沿最短角路径缓动到目标，杜绝左右摇头）
    private boolean yawInit = false;      // 本次飞行是否已完成 yawSmooth 初始化
    private boolean yawLocked = false;    // 降落阶段是否已锁定视角（锁定后 yaw 不再追目标、不再绕圈以外变动）
    private float   lockedYaw = 0f;        // 降落下坠阶段锁定的朝向（进入降落瞬间捕获，之后全程固定）
    private String  lastFlightLog = "";    // 聊天栏打印去重：相同事件不每 tick 重复刷屏
    private boolean wasGliding    = false; // 上一 tick 是否处于滑翔（用于滑翔状态翻转时重置去重，使每次起飞/降落都重新打印）

    // ================= ★2.3.14 起飞探针（用户："增加日志"）=================
    // 目的：把"START 发出去了、鞘翅却张不开"钉死到底卡在哪一环。**只读，不参与任何控制逻辑**。
    //   ① 发 START 那一刻的客户端快照（vy/onGround/胸槽/主手/跳键/距换装·距上次START 的 tick 数）；
    //   ② START 之后连续 PROBE_TICKS 个 tick 的逐 tick 观察（滑翔标志有没有翻真、翻了又掉没有）；
    //   ③ **单人档里同时打印"服务端那份玩家"的状态**（mc.getServer() → ServerPlayerEntity）——
    //      这样能直接分清是"服务端还没收到换装包（它眼里胸槽不是鞘翅）"、"服务端认为人在地面"，
    //      还是"服务端收到了但把滑翔标志清了"。
    private int probeStartAge = -100000;      // 上一次发 START 的 player.age
    private int probeTicksLeft = 0;           // START 后还要逐 tick 观察几 tick
    private int probeStartNo = 0;             // START 序号
    private boolean probeSawGliding = false;  // 观察期内客户端是否曾 isGliding==true
    private boolean probeSawServerGliding = false; // 观察期内服务端是否曾 isGliding==true
    private int probeLastEquipAge = -100000;  // 最近一次发换装包的 player.age
    private static final int PROBE_TICKS = 12;

    public boolean ensureElytraEquipped(MinecraftClient client) {
        ClientPlayerEntity player = client.player;
        if (player == null) {
            return false;
        }
        if (player.getEquippedStack(EquipmentSlot.CHEST).isOf(Items.ELYTRA)) {
            return true; // 已穿鞘翅
        }
        // 检测与换装分离：先扫描背包/副手是否有鞘翅（不受冷却影响），
        // 避免「背包里有鞘翅却误报无鞘翅」——冷却只在地面起飞阶段不被递减，若上一拍触发过换装
        // 而冷却仍 > 0，旧逻辑会直接返回 false，导致起飞守卫永久误判无鞘翅、卡死。
        var inv = player.getInventory();
        for (int i = 0; i <= 35; i++) {
            if (inv.getStack(i).isOf(Items.ELYTRA)) {
                if (equipSwapCooldown <= 0) { // 冷却仅闸门「实际换装动作」，不闸门「检测」
                    swapToChestSlot(client, i);
                    equipSwapCooldown = 10;
                    probeLastEquipAge = player.age;   // ★2.3.14 探针：记下换装包发出的时刻
                }
                return true; // 确认有鞘翅（已发起换装或冷却中等待服务端确认）
            }
        }
        if (inv.getStack(40).isOf(Items.ELYTRA)) {
            if (equipSwapCooldown <= 0) {
                swapToChestSlot(client, 40);
                equipSwapCooldown = 10;
                probeLastEquipAge = player.age;   // ★2.3.14 探针
            }
            return true;
        }
        return false; // 身上/背包都没有鞘翅
    }

    /**
     * 递减装备切换冷却。正常飞行阶段由 {@link #tick} 顶层统一递减；但 RISE_SHAFT 等
     * 不调用 {@link #tick} 的阶段（竖井垂直起飞自己处理 -90°+START_FALL_FLYING）若不复用此方法，
     * 冷却将永远停在落地换胸甲时设的值，导致 ensureElytraEquipped 找到鞘翅却永不发换装包，
     * 竖井起飞换不上鞘翅（服务端拒绝 START_FALL_FLYING，玩家原地反复跳）。
     */
    public void tickEquipCooldown() {
        if (equipSwapCooldown > 0) {
            equipSwapCooldown--;
        }
    }

    /**
     * 落地后换回胸甲（防护）：胸甲槽已是「下界合金胸甲」则直接返回；否则仅当背包/热键栏/副手有
     * 下界合金胸甲时才换上（屏幕槽 6）。与 {@link #ensureElytraEquipped} 成对：落地穿胸甲、起飞换鞘翅。
     * 背包无下界合金胸甲则保持当前穿着（可能是钻石胸甲/鞘翅），不降级换其它胸甲、不强制。
     */
    public boolean ensureChestplateEquipped(MinecraftClient client) {
        ClientPlayerEntity player = client.player;
        if (player == null) {
            return false;
        }
        // 仅「下界合金胸甲」算作已正确穿戴的胸甲；其它胸甲（钻石/铁等）或鞘翅都视为需要切换。
        if (player.getEquippedStack(EquipmentSlot.CHEST).getItem() == Items.NETHERITE_CHESTPLATE) {
            return true; // 已穿下界合金胸甲
        }
        if (equipSwapCooldown > 0) {
            return false; // 冷却中，等待服务端确认
        }
        var inv = player.getInventory();
        // 仅切换「下界合金胸甲」：热键栏 → 背包 → 副手，找到第一个下界合金胸甲换上；没有则不降级。
        for (int i = 0; i <= 8; i++) {
            if (inv.getStack(i).getItem() == Items.NETHERITE_CHESTPLATE) {
                swapToChestSlot(client, i);
                equipSwapCooldown = 10;
                return true;
            }
        }
        for (int i = 9; i <= 35; i++) {
            if (inv.getStack(i).getItem() == Items.NETHERITE_CHESTPLATE) {
                swapToChestSlot(client, i);
                equipSwapCooldown = 10;
                return true;
            }
        }
        if (inv.getStack(40).getItem() == Items.NETHERITE_CHESTPLATE) {
            swapToChestSlot(client, 40);
            equipSwapCooldown = 10;
            return true;
        }
        return false; // 没有下界合金胸甲可换，保持当前穿着（可能是钻石胸甲/鞘翅），不降级
    }

    /**
     * 关闭模块时脱鞘翅终止滑翔（通用版）：先 stopGliding 清本地 flag7；胸甲槽是鞘翅则换走
     * （优先胸甲 → 非鞘翅物品 → 空槽）→ 服务端 canGlide=false 自然清 flag7，彻底停止滑翔残留。
     * 不依赖背包是否有下界合金胸甲（区别于 {@link #ensureChestplateEquipped}）。
     */
    public void unequipElytra(MinecraftClient client) {
        ClientPlayerEntity player = client.player;
        if (player == null) return;
        player.stopGliding();
        if (player.getEquippedStack(EquipmentSlot.CHEST).getItem() != Items.ELYTRA) return;
        var inv = player.getInventory();
        // 1) 优先换胸甲（关闭后仍有盔甲穿）
        for (int i = 0; i <= 35; i++) {
            if (inv.getStack(i).isIn(ItemTags.CHEST_ARMOR)) {
                swapToChestSlot(client, i);
                return;
            }
        }
        // 2) 快捷栏非鞘翅物品
        for (int i = 0; i <= 8; i++) {
            if (inv.getStack(i).getItem() != Items.ELYTRA) {
                swapToChestSlot(client, i);
                return;
            }
        }
        // 3) 主背包非空物品槽
        for (int i = 9; i <= 35; i++) {
            if (!inv.getStack(i).isEmpty()) {
                swapToChestSlot(client, i);
                return;
            }
        }
        // 4) 主背包有空槽：★2026-10-08 改成**单包 QUICK_MOVE**（把胸槽那件 shift 出去，落点由原版自己挑），
        //    不再用"光标两步 PICKUP"（那会把鞘翅留在光标上，正是旧死锁的来源）。
        for (int i = 9; i <= 35; i++) {
            if (inv.getStack(i).isEmpty()) {
                client.interactionManager.clickSlot(player.playerScreenHandler.syncId,
                        CHEST_SCREEN_SLOT, 0, SlotActionType.QUICK_MOVE, player);
                return;
            }
        }
    }

    /**
     * ★2026-10-08（用户原话：「不是手持鞘翅右键一点就换甲了吗？后台使用不也是同理？」，授权"1-5"）：
     * **三步 PICKUP 分 tick 态机（`swapStage` / `swapSyncId` / `swapWait`）已退役**。
     *
     * <p>它的问题：三步里的第①步经过**光标**，之后没有任何调用方能继续驱动 ②③
     * （{@link #ensureElytraEquipped} / {@code ElytraTakeoff.ensureElytra} 都是"在背包里找鞘翅"，
     * 鞘翅一旦上了光标就找不到 ⇒ 直接 return false、不再调用）⇒ 现场就是
     * 「胸甲槽还不是鞘翅（当前=…，背包里有鞘翅=true）」→ 下一 tick 变 false → 永远等下去。
     *
     * <p>现在换甲只走两条**单包、绝不经过光标**的路：
     * <ul>
     *   <li>手法① {@link #equipElytraByUsePacket}：手持鞘翅发"使用物品"包
     *       （1.21.8 实证：`Item.use` → `EquippableComponent.swappable()` → `equip(ItemStack, PlayerEntity)`）；</li>
     *   <li>手法② {@link #equipElytraByQuickMove}（{@link #swapToChestSlot} 现在就是它）：
     *       背包内 `QUICK_MOVE`（= 背包里 shift 一下），`PlayerScreenHandler.quickMove` 会把鞘翅
     *       送进它自己的首选槽（`getPreferredEquipmentSlot` = CHEST）。</li>
     * </ul>
     *
     * <p>只保留 {@link #swapSrcSlot}：光标回滚 {@link #pushCursorBack} 的"优先放回槽"。
     */
    private static int swapSrcSlot = -1;

    /** ★2.6.35 11：手持右键换装途中记住的"原手持槽" —— 右键发包后切回它；-1 = 没切过/无需切回。 */
    private static int usePacketPrevSel = -1;

    /**
     * ★2026-10-08（手法②，用户原话：「后台使用不也是同理？」，授权"1-5"）：
     * **背包内单包**把某个背包槽的装备穿到它自己的"首选装备槽"（鞘翅/胸甲 → 胸槽）。
     *
     * <p>1.21.8 实证（javap）：`PlayerScreenHandler.quickMove` 用
     * `PlayerEntity.getPreferredEquipmentSlot(ItemStack)` + `EquipmentSlot.Type.HUMANOID_ARMOR`
     * ⇒ 鞘翅的首选槽就是 CHEST，**单包直接穿上/换上**，被换下的那件由原版 quickMove 逻辑回背包。
     * 全程不碰光标，因此不存在"第①步之后没人驱动"的死锁。
     */
    public static boolean quickMoveToPreferredSlot(MinecraftClient client, int srcInvSlot) {
        ClientPlayerEntity player = client.player;
        // ★2.6.32 项2（用户裁定"123"）：这 4 个守卫的 return false 与成功路径**原先全静默**，
        //   于是日志里根本无法区分"没发包"与"发了被服务端跳过"——古城开箱脱鞘翅就栽在这块盲区上
        //   （[脱鞘翅]/[换槽]/[quickMove] 三条日志一条都没有，只能靠探针里 `胸甲=minecraft:elytra`
        //   间接推断鞘翅没脱下来）。现在每条都带原因打出来，零行为改动。
        if (player == null || client.interactionManager == null) {
            System.out.println("[fuyi-mod][换槽] 守卫：player/interactionManager 为空 → 不发包");
            return false;
        }
        if (client.getNetworkHandler() == null) {
            System.out.println("[fuyi-mod][换槽] 守卫：断线（无 networkHandler）→ 不发包");
            return false; // 断线场景不发包（见旧注释：ViaFabricPlus 无连接时 scheduleSendToServer NPE）
        }
        if (player.currentScreenHandler != player.playerScreenHandler) {
            System.out.println("[fuyi-mod][换槽] 守卫：当前不是玩家物品栏（有容器界面开着）→ 不发包");
            return false; // 有其它容器屏幕打开时不操作（避免误操作箱子等）
        }
        if (srcInvSlot < 0) {
            System.out.println("[fuyi-mod][换槽] 守卫：srcInvSlot=" + srcInvSlot + " < 0 → 不发包");
            return false;
        }
        int screenSlot = SlotUtil.screenSlot(srcInvSlot);
        ItemStack chestNow = player.getEquippedStack(EquipmentSlot.CHEST);
        System.out.println("[fuyi-mod][换槽] 发 QUICK_MOVE srcInvSlot=" + srcInvSlot
            + " → 屏幕槽 " + screenSlot + "，发包前胸槽=" + chestNow.getItem()
            + "，光标=" + player.playerScreenHandler.getCursorStack().getItem());
        swapSrcSlot = srcInvSlot;      // 光标回滚时优先放回这个槽
        client.interactionManager.clickSlot(player.playerScreenHandler.syncId,
                screenSlot, 0, SlotActionType.QUICK_MOVE, player);
        return true;
    }

    /**
     * 把背包/副手里某槽物品换进胸甲槽（PlayerScreenHandler 屏幕槽 6）。
     *
     * <p><b>★2026-10-08：本方法现在是 {@link #quickMoveToPreferredSlot} 的同义包装</b> ——
     * 三步 PICKUP 态机已退役（见 {@link #swapSrcSlot} 上的说明）。保留这个名字只为**不动各调用方**
     * （`CitySupplyPack.ensureChestForRepair`、`supply/SupplyPack`、`GrimElytraEngine`、`ChestTest` 等），
     * 它们自动改用"背包内单包 QUICK_MOVE"。
     */
    public static boolean swapToChestSlot(MinecraftClient client, int srcInvSlot) {
        return quickMoveToPreferredSlot(client, srcInvSlot);
    }

    /**
     * ★2026-10-08（手法①，用户原话：「不是手持鞘翅右键一点就换甲了吗？」，授权"1-5"）：
     * **手持鞘翅发一发"使用物品"包**换甲 —— 由**服务端**原子完成换装。
     *
     * <p>1.21.8 实证（javap 读 yarn 映射 jar）：`net.minecraft.item.Item.use(World, PlayerEntity, Hand)`
     * 的字节码是 `DataComponentTypes.EQUIPPABLE` → `EquippableComponent.swappable()` →
     * `EquippableComponent.equip(ItemStack, PlayerEntity)`；而 `equip(...)` 内部是
     * `canUseSlot(slot)` → `getEquippedStack(slot)` → `equipStack(slot, 新的)` →
     * `equipStack(slot, 旧的)` ⇒ 旧胸甲自动回手/背包，**全程不经过光标**。
     *
     * <p>每 tick 调一次即可（内部按需推进，最多两步）：
     * <ol>
     *   <li>光标上有鞘翅残留（旧态机死锁留下的）→ 先放回背包（{@link #pushCursorBack}）后返回；</li>
     *   <li>已经穿着鞘翅 → true，什么都不做；</li>
     *   <li>鞘翅不在选中槽 → **单包 SWAP** 换进工作快捷栏槽（1~8，绝不用第 1 格=镐位、绝不经过光标），
     *       下 tick 服务端同步后手持即鞘翅；</li>
     *   <li>鞘翅已在选中槽 → 发 {@code PlayerInteractItemC2SPacket(MAIN_HAND)}（sequence 写法照抄
     *       {@code CitySupplyPack.sendUseMainHandPacket}）。</li>
     * </ol>
     *
     * @return true = 已穿着鞘翅，或本 tick 已推进/发出一步（调用方继续每 tick 调）；
     *         false = 没有鞘翅 / 有容器屏 / 断线。
     */
    public static boolean equipElytraByUsePacket(MinecraftClient client) {
        ClientPlayerEntity player = client.player;
        if (player == null || client.world == null || client.getNetworkHandler() == null) {
            return false;
        }
        if (player.currentScreenHandler != player.playerScreenHandler) {
            return false;   // 有容器屏：选槽包/使用包都会被服务端判非法，不动
        }
        // ① 光标残留（旧"三步 PICKUP"死锁会把鞘翅留在光标上）→ 先放回去
        if (!player.playerScreenHandler.getCursorStack().isEmpty()) {
            if (player.playerScreenHandler.getCursorStack().isOf(Items.ELYTRA)) {
                pushCursorBack(client, player);
            }
            return false;
        }
        if (player.getEquippedStack(EquipmentSlot.CHEST).isOf(Items.ELYTRA)) {
            return true;    // ② 已经穿着
        }
        var inv = player.getInventory();
        int src = -1;
        for (int i = 0; i <= 35; i++) {
            if (inv.getStack(i).isOf(Items.ELYTRA)) { src = i; break; }
        }
        if (src < 0 && inv.getStack(40).isOf(Items.ELYTRA)) src = 40;
        if (src < 0) {
            return false;   // 手上/背包都没有鞘翅
        }
        int sel = DV.of(McApi.class).getSelectedSlot(inv);
        if (src != sel) {
            // ③ 单包 SWAP：把鞘翅整槽换进"工作快捷栏槽"（1~8；绝不用第 1 格，绝不经过光标）
            int target = (sel >= 1 && sel <= 8) ? sel : SlotUtil.workHotbarSlotNot0(player);
            swapSrcSlot = src;
            client.interactionManager.clickSlot(player.playerScreenHandler.syncId,
                    SlotUtil.screenSlot(src), target, SlotActionType.SWAP, player);
            fuyi.modid.ancient.fly.util.FlyInventory.switchToSlot(target);
            return true;    // 下 tick 服务端同步后手持即鞘翅，那时再发包
        }
        // ④ 手持 = 鞘翅 → 发"使用物品"包（sequence 写法与 2.6.23 项7 的附魔瓶一致）
        try (net.minecraft.client.network.PendingUpdateManager pending =
                 ((fuyi.modid.ancient.asm.accessors.IClientWorld) client.world)
                     .invokeGetPendingUpdateManager().incrementSequence()) {
            int seq = pending.getSequence();
            client.getNetworkHandler().sendPacket(
                new net.minecraft.network.packet.c2s.play.PlayerInteractItemC2SPacket(
                    Hand.MAIN_HAND, seq, player.getYaw(), player.getPitch()));
        } catch (Throwable t) {
            return false;
        }
        // （★2.3.14 的 `probeLastEquipAge` 是**实例**字段，本方法是 static：这里不写它；
        //   探针仍由实例路径 `ensureElytraEquipped` / `tick` 负责。）
        return true;
    }

    /**
     * ★2026-10-08（手法②的"整包"入口，供 {@code ElytraTakeoff} 在①失败后兜底）：
     * **背包内 shift 单包**把鞘翅穿到胸槽。
     * <p>副手来源（40）先用单包 SWAP 换进工作快捷栏槽（button=40 = 与副手对调），下一 tick 再 QUICK_MOVE。
     */
    public static boolean equipElytraByQuickMove(MinecraftClient client) {
        ClientPlayerEntity player = client.player;
        if (player == null || client.interactionManager == null) {
            return false;
        }
        if (player.currentScreenHandler != player.playerScreenHandler) {
            return false;
        }
        if (player.getEquippedStack(EquipmentSlot.CHEST).isOf(Items.ELYTRA)) {
            return true;
        }
        var inv = player.getInventory();
        int src = -1;
        for (int i = 0; i <= 35; i++) {
            if (inv.getStack(i).isOf(Items.ELYTRA)) { src = i; break; }
        }
        if (src < 0 && inv.getStack(40).isOf(Items.ELYTRA)) {
            // 副手：单包 SWAP 到工作快捷栏槽（点那个槽、button=40 = 与副手交换），下 tick 再 QUICK_MOVE
            int target = SlotUtil.workHotbarSlotNot0(player);
            swapSrcSlot = 40;
            client.interactionManager.clickSlot(player.playerScreenHandler.syncId,
                    SlotUtil.screenSlot(target), 40, SlotActionType.SWAP, player);
            return true;
        }
        if (src < 0) {
            return false;
        }
        return quickMoveToPreferredSlot(client, src);
    }

    /**
     * ★2.6.33 甲（用户裁定"甲乙"，原话：「换鞘翅使用烟花出现问题，现在失效了呢？」+
     * 「鞘翅控制的代码来源于 D:\fuyi端\SlimefunHelper-yclimb-default8-main，你对比它的源代码…
     * 找出并解决换甲换鞘翅的问题方向」）：<b>把背包/副手里那件装备用 SWAP 换进胸槽</b>。
     *
     * <p><b>对照 SlimefunHelper 原版</b>（{@code me.matl114.hacks.modules.inv.InvExtra#swapInventorySlots}）：
     * 原版换甲走的是 {@code SlotActionType.SWAP} —— 把 {@code slotId} 的物品与<b>快捷栏第 button 格</b>
     * （button 0..8）或<b>副手</b>（button 40）<b>交换</b>。因为是"交换"，<b>无论胸槽是否被占都必然生效</b>；
     * 而原版 {@code PlayerScreenHandler.quickMove} 的装备分支是
     * {@code if (!armorSlot.hasStack()) } —— 槽被占就整段跳过，{@code QUICK_MOVE} 那条路是<b>死路</b>。
     * 上一版的"先清空胸槽、下 tick 再 shift 穿"两步法，就是在绕这条死路。
     *
     * <p><b>两步结构（只在目标位于主背包时才两步）</b>：
     * <ol>
     *   <li>目标在<b>副手</b>(40) 或<b>快捷栏</b>(0..8) → 一发
     *       {@code clickSlot(syncId, 6, button, SWAP)} 即成，<b>本地当 tick 生效</b>（
     *       {@code interactionManager.clickSlot} 先本地执行 {@code onSlotClick} 再发包），
     *       因此调用方紧接着查 {@code getEquippedStack(CHEST)} 已经能看到新值；</li>
     *   <li>目标在<b>主背包</b>(9..35) → 本 tick 先把它 SWAP 进一个空闲快捷栏格（中转），
     *       <b>下一 tick</b> 调用方再进来时它已在快捷栏 → 走第 1 步。</li>
     * </ol>
     *
     * <p><b>不碰任何共用方法</b>：本方法是<b>新增</b>的，{@link #quickMoveToPreferredSlot}、
     * {@link #ensureChestplateEquipped}、{@link #ensureElytraEquipped} 一字未动 ——
     * 自动宝库线 {@code AutoVaultRunner.java:2251 / :3947 / :4057 / :2436 / :8659} 走的还是老路，零变化。
     *
     * @param want 要换上的那件（按 {@code getStack(i)} 匹配；副手 index = 40）
     * @param tag  日志前缀，便于在日志里区分是换鞘翅还是换下界合金
     * @return 1 = 本 tick 已发"决定性"那一发（目标将进胸槽）；0 = 本 tick 只发了中转那一发
     *         （下 tick 继续）；-1 = 守卫失败（断线/容器开着/光标有残留/背包里找不到）
     */
    public static int swapStackIntoChestSlotBySwap(MinecraftClient client,
            java.util.function.Predicate<net.minecraft.item.ItemStack> want, String tag) {
        ClientPlayerEntity player = client.player;
        if (player == null || client.interactionManager == null || client.getNetworkHandler() == null) {
            return -1;
        }
        if (player.currentScreenHandler != player.playerScreenHandler) {
            // ★2.6.188（现场 2026-10-29 08:33:51：下挖完成时胸槽还是胸甲，[起飞] 连打
            //   「胸甲槽还不是鞘翅…等换装生效后再发 START」；人卡在 1 格竖井底被坚守者连续打死）。
            //   根因：y0 补给用过末影箱，补给结束后客户端可能还挂着那个容器（幽灵容器）——
            //   这里直接 return -1 → 鞘翅永远换不上 → 永远发不出 START。
            //   现在**先把幽灵容器关掉**，下一拍再换（SlotUtil 内部只在确实是幽灵容器时才发关闭包）。
            fuyi.modid.supply.SlotUtil.recoverForeignScreen(client);
            return -1;          // 非玩家自己的容器界面，绝不在别人界面里点槽
        }
        if (!player.playerScreenHandler.getCursorStack().isEmpty()) {
            return -1;          // 光标有残留 → 任何 clickSlot 的语义都会被污染，先等清空
        }
        if (want.test(player.getEquippedStack(EquipmentSlot.CHEST))) {
            return 1;           // 胸槽已经是它
        }

        var inv = player.getInventory();
        int syncId = player.playerScreenHandler.syncId;

        // ① 副手(40) / 快捷栏(0..8)：一发即成（button 只能是 0..8 或 40）
        if (want.test(inv.getStack(40))) {
            client.interactionManager.clickSlot(syncId, 6, 40, SlotActionType.SWAP, player);
            System.out.println("[换槽] SWAP " + tag + "：胸槽(6) ↔ 副手(button=40) → 本地当 tick 生效");
            return 1;
        }
        for (int h = 0; h <= 8; h++) {
            if (want.test(inv.getStack(h))) {
                client.interactionManager.clickSlot(syncId, 6, h, SlotActionType.SWAP, player);
                System.out.println("[换槽] SWAP " + tag + "：胸槽(6) ↔ 快捷栏" + h
                    + "(button=" + h + ") → 本地当 tick 生效");
                return 1;
            }
        }

        // ② 主背包(9..35)：先 SWAP 进一个空闲快捷栏格，下一 tick 再走 ①。
        //    优先挑**空的**快捷栏格（不覆盖任何东西），全满就用工作中转槽（与原版 swapTwoIdiotSlot 同思路）。
        int free = -1;
        for (int h = 0; h <= 8; h++) {
            if (inv.getStack(h).isEmpty()) { free = h; break; }
        }
        if (free < 0) {
            free = SlotUtil.workHotbarSlotNot0(player);
        }
        for (int i = 9; i <= 35; i++) {
            if (want.test(inv.getStack(i))) {
                client.interactionManager.clickSlot(syncId, i, free, SlotActionType.SWAP, player);
                System.out.println("[换槽] SWAP " + tag + "：背包槽" + i + " → 快捷栏" + free
                    + "（中转，下 tick 再进胸槽；胸槽现状=" + player.getEquippedStack(EquipmentSlot.CHEST).getItem() + ")");
                return 0;
            }
        }
        return -1;
    }

    /**
     * ★2.6.33 甲：{@link #swapStackIntoChestSlotBySwap} 的鞘翅特例（给 {@code ElytraTakeoff} 手法②用）。
     *
     * @return true = 已穿上 / 本 tick 已发出决定性那一发 / 本 tick 发了中转那一发；false = 守卫失败或没鞘翅
     */
    public static boolean equipElytraBySwap(MinecraftClient client) {
        return swapStackIntoChestSlotBySwap(client, s -> s.isOf(Items.ELYTRA), "鞘翅") >= 0;
    }

    /**
     * ★2.6.35 11（用户裁定原话："12-B不改，其他改了。改完编译。"；原诉求："手持胸甲右键不就换上
     * 去了？为什么要舍近求远多此一举？"）：<b>原版手持右键换装</b> —— 走服务端原生 {@code Equipable}
     * 路径（选槽 → {@code PlayerInteractItemC2SPacket} → 切回），服务端原生右键语义，槽被占也必成功。
     *
     * <p>每次调用只推进一步，调用方按 <b>10 tick 一发</b>的铁律隔开（与 SWAP 版同一条节奏，
     * 绝不每 tick 连发）：
     * <ol>
     *   <li>目标在副手(40)/主背包(9..35) → 一发 SWAP 换进空闲快捷栏 + 切过去。<b>优先选空格</b>
     *       （手里那件绝不动；全满才挤"非当前手持"的工作槽，挤开的日志会说出来）；</li>
     *   <li>目标已在快捷栏但不是手持 → 只发切槽一发（记下原手持槽）；</li>
     *   <li>目标已在手持 → 发使用物品包（sequence 写法与 {@link #equipElytraByUsePacket} 一致），
     *       随后<b>切回</b>原手持槽（挖矿手里的镐子原样回来）。</li>
     * </ol>
     *
     * <p><b>范围口径</b>：只给古城线 {@code AncientCityFly.equipChestplateForEnterDig} 换甲用；
     * 鞘翅 SWAP（{@link #equipElytraBySwap}，2.6.34 实测 7/7）保留不动，本方法不碰它。
     * 共用方法 {@link #ensureChestplateEquipped} / {@link #ensureElytraEquipped} /
     * {@link #quickMoveToPreferredSlot} 一字未改。
     *
     * @return 1 = 本 tick 已发"决定性"的右键使用包（下 tick 调用方复检确认）；0 = 本 tick 只发了
     *         中转/切槽（下一步继续）；-1 = 守卫失败（断线/容器开着/光标有残留/背包里没有）
     */
    public static int equipStackByUsePacket(MinecraftClient client,
            java.util.function.Predicate<net.minecraft.item.ItemStack> want, String tag) {
        ClientPlayerEntity player = client.player;
        if (player == null || client.world == null || client.interactionManager == null
                || client.getNetworkHandler() == null) {
            return -1;
        }
        if (player.currentScreenHandler != player.playerScreenHandler) {
            return -1;          // 容器开着：选槽包/使用包都会被服务端判非法，不动
        }
        // ★2.6.179（用户 2026-10-28）：**撤掉「界面开着就不换装」这条守卫**。
        //   它把"挂机时开着 Esc 菜单"也当成阻塞条件（GameMenuScreen），导致入城换甲一次都没成功。
        //   背包/暂停菜单开着不影响 playerScreenHandler 上的 clickSlot；真正要防的只有
        //   「幽灵容器」（上面已判 currentScreenHandler）和「光标有残留」（下面几行）。
        if (!player.playerScreenHandler.getCursorStack().isEmpty()) {
            return -1;          // 光标有残留：任何 clickSlot 的语义都被污染，先等清空
        }
        var inv = player.getInventory();
        if (want.test(player.getEquippedStack(EquipmentSlot.CHEST))) {
            usePacketPrevSel = -1;   // 已穿着 → 顺带作废可能残留的切回槽
            return 1;
        }
        int sel = DV.of(McApi.class).getSelectedSlot(inv);
        int src = -1;
        for (int i = 0; i <= 35; i++) {
            if (want.test(inv.getStack(i))) { src = i; break; }
        }
        if (src < 0 && want.test(inv.getStack(40))) src = 40;
        if (src < 0) return -1;      // 手上/背包/副手都没有

        // ② 手持就是它 → 发"使用物品"包（Equipable 原生装进胸槽），随后切回原手持槽
        if (src == sel) {
            try (net.minecraft.client.network.PendingUpdateManager pending =
                     ((fuyi.modid.ancient.asm.accessors.IClientWorld) client.world)
                         .invokeGetPendingUpdateManager().incrementSequence()) {
                int seq = pending.getSequence();
                client.getNetworkHandler().sendPacket(
                    new net.minecraft.network.packet.c2s.play.PlayerInteractItemC2SPacket(
                        Hand.MAIN_HAND, seq, player.getYaw(), player.getPitch()));
            } catch (Throwable t) {
                return -1;
            }
            System.out.println("[换槽] 右键 " + tag + "：已发 PlayerInteractItem(MAIN_HAND) → 服务端原生装备");
            if (usePacketPrevSel >= 0 && usePacketPrevSel != sel) {
                selectHotbarForEquip(player, usePacketPrevSel);
                System.out.println("[换槽] 右键 " + tag + "：用完切回原手持槽 " + usePacketPrevSel);
            }
            usePacketPrevSel = -1;
            return 1;
        }

        // ③ 中转：换进空闲快捷栏 —— 手持槽恰好是空的就原地用（零挤占零切槽），
        //    否则第一个空格；全满才挤 1..8 里非当前手持的工作槽（手里那件绝不动）。
        int target = -1;
        if (inv.getStack(sel).isEmpty()) {
            target = sel;
        } else {
            for (int h = 0; h <= 8; h++) {
                if (inv.getStack(h).isEmpty()) { target = h; break; }
            }
        }
        if (target < 0) {
            for (int h = 1; h <= 8; h++) {
                if (h != sel) { target = h; break; }
            }
            System.out.println("[换槽] 右键 " + tag + "：快捷栏无空格，挤开槽 " + target
                + "（其原物品 → 槽 " + src + "；当前手持槽 " + sel + " 不动）");
        }
        if (src == 40) {
            // 副手：点目标槽、button=40 = 与副手对调（与 equipElytraByQuickMove 同手法）
            client.interactionManager.clickSlot(player.playerScreenHandler.syncId,
                    SlotUtil.screenSlot(target), 40, SlotActionType.SWAP, player);
        } else {
            client.interactionManager.clickSlot(player.playerScreenHandler.syncId,
                    SlotUtil.screenSlot(src), target, SlotActionType.SWAP, player);
        }
        usePacketPrevSel = sel;
        if (target != sel) {
            selectHotbarForEquip(player, target);
        }
        System.out.println("[换槽] 右键 " + tag + "：槽 " + src + " → 快捷栏 " + target
            + "（中转+切槽，下一步右键；原手持槽=" + sel + "）");
        return 0;
    }

    /**
     * 降落换胸甲专用：切快捷栏前先补一个与当前状态一致的 PlayerMove，避免 Grim 把
     * UpdateSelectedSlot 判成 invalid_order 后回退选中槽。只服务于本类的换装序列，
     * 不动 {@link SlotUtil} 与飞行控制。
     */
    private static void selectHotbarForEquip(ClientPlayerEntity player, int slot) {
        var inv = player.getInventory();
        if (DV.of(McApi.class).getSelectedSlot(inv) == slot) {
            return;
        }
        PacketDedup.forceLook();
        DV.of(McApi.class).sendLook(player, player.getX(), player.getY(), player.getZ(),
                player.getYaw(), player.getPitch(), player.isOnGround());
        DV.of(McApi.class).setSelectedSlot(inv, slot);
    }

    /**
     * ★2.6.23 项4（用户原话："打开背包发现胸甲/鞘翅在光标上"）：把光标上的残留物品放回它原来的槽。
     *
     * <p>光标是**跨 tick 的全局状态**：换装序列任何一步被中断，物品就被永久钉在光标上，
     * 之后所有 PICKUP 的语义都从"拿起"变成"与光标交换"——序列全体错位，产出"胸甲槽变 air /
     * 鞘翅跑到光标上"。这里给一个确定性的回滚出口（放回原源槽，退而求其次放回背包空槽）。
     *
     * @return true = 这一 tick 已发了一步放回包（下 tick 继续）；false = 光标已空，或暂时没地方放
     */
    private static boolean pushCursorBack(MinecraftClient client, ClientPlayerEntity player) {
        if (client.interactionManager == null) {
            return false;
        }
        if (player.playerScreenHandler.getCursorStack().isEmpty()) {
            return false;
        }
        int target = -1;
        int srcScreen = swapSrcSlot >= 0 ? SlotUtil.screenSlot(swapSrcSlot) : -1;
        // ① 原来的源槽还空着 → 放回原位（等于"什么都没发生过"）
        if (srcScreen >= 0 && srcScreen < player.playerScreenHandler.slots.size()
                && player.playerScreenHandler.getSlot(srcScreen).getStack().isEmpty()) {
            target = srcScreen;
        } else {
            // ② 否则放回背包第一个空槽（绝不丢、也绝不停在光标上）
            var inv = player.getInventory();
            for (int i = 9; i <= 35; i++) {
                if (inv.getStack(i).isEmpty()) {
                    target = SlotUtil.screenSlot(i);
                    break;
                }
            }
        }
        if (target < 0) {
            return false;   // 背包全满 → 下 tick 再试（宁可不发，也不发错包）
        }
        client.interactionManager.clickSlot(player.playerScreenHandler.syncId,
                target, 0, SlotActionType.PICKUP, player);
        return true;
    }

    public boolean hasFireworks(MinecraftClient client) {
        ClientPlayerEntity player = client.player;
        return player != null && player.getInventory().count(Items.FIREWORK_ROCKET) > 0;
    }

    /**
     * 每 tick 飞行控制。玩家已降落在目标上方时返回 true。
     */
    public boolean tick(MinecraftClient client, double targetX, double targetZ,
                        int surfaceY, int targetAltitude) {
        ClientPlayerEntity player = client.player;
        if (player == null) {
            return false;
        }
        if (equipSwapCooldown > 0) {
            equipSwapCooldown--; // 装备切换冷却递减
        }

        double dx = targetX - player.getX();
        double dz = targetZ - player.getZ();
        double horiz = Math.sqrt(dx * dx + dz * dz);
        // surfaceY 由 AutoVaultRunner.surfaceYAt 经 world.getTopY 取得；若目标区块尚未加载，
        // getTopY 可能返回错误值（如 0/异常），直接用会让 vDist 与「落地高度闸门」失真，
        // 表现为「已落到地表却不判定落地、卡在下坠姿态」。兜底：surfaceY 明显异常时，用
        // 「玩家当前高度 - FLARE_HEIGHT 余量」近似（仅用于临地制动/下坠判定），落地改由脚下方块确认。
        boolean surfaceBad = (surfaceY <= 1 || surfaceY > (int) player.getY());
        int safeSurface = surfaceBad ? (int) (player.getY() - FLARE_HEIGHT - 2) : surfaceY;
        // vDist：优先用「向下真实地面距离」扫描（groundDistBelow），完全独立于不可靠的 surfaceY，
        // 杜绝「目标区块未加载导致 safeSurface 兜底把 vDist 钉在 ~96 > FLARE_HEIGHT」使 flare 永不触发、
        // 全程直坠撞地（用户实测「根本没有刹车环节」）。扫描不到地面(>256)才退回 surfaceY 兜底。
        int groundBelow = groundDistBelow(client, player);
        double vDist = (groundBelow < 999) ? groundBelow : (player.getY() - (safeSurface + 1.0));
        // 朝目标的 yaw：MC 前向向量（来自 Vec3d.fromPolar / getRotationVector）为
        //   ( -sin(yaw)·cos(pitch), -sin(pitch), +cos(yaw)·cos(pitch) )
        // 水平方向即 ( -sin(yaw), +cos(yaw) )。要指向 (dx, dz) 需满足
        //   -sin(yaw)=dx/r,  +cos(yaw)=dz/r  →  yaw = atan2(-dx, +dz)
        // 注意 z 分量是 +cos(yaw)；若写成 -dz 会让玩家朝反方向滑翔（180° 偏离）。
        float desiredYaw = (float) Math.toDegrees(Math.atan2(-dx, dz));
        // 朝向平滑：沿「最短角路径」缓动到目标 yaw，避免每 tick 直接 setYaw 造成的突跳/180°翻转抖动；
        // 落地下方水平距离极小时冻结 yaw，改为垂直直线降落，彻底杜绝「绕着目标打转、左右摇头」。
        if (!yawInit) {
            yawSmooth = desiredYaw;
            yawInit = true;
        } else if (!landing && !(horiz <= 6.0 || vDist <= FLARE_HEIGHT)) {
            // 巡航阶段才缓动朝向；一旦进入降落(landing)即冻结 yawSmooth，绝不每 tick 追目标造成视角摆动
            yawSmooth = approachYaw(yawSmooth, desiredYaw, YAW_STEP);
        }

        boolean glidingNow = DV.of(McApi.class).isGliding(player);
        if (glidingNow != wasGliding) {
            lastFlightLog = "";   // 滑翔状态翻转（起飞/落地）时重置去重，使本次起飞/降落都重新打印
            wasGliding = glidingNow;
        }
        // ★2.3.14 起飞探针：START 之后的逐 tick 观察（只读，见字段注释）
        if (probeTicksLeft > 0) {
            if (glidingNow) probeSawGliding = true;
            String srv = "";
            net.minecraft.server.MinecraftServer server = client.getServer();
            if (server != null) {
                net.minecraft.server.network.ServerPlayerEntity sp =
                    server.getPlayerManager().getPlayer(player.getUuid());
                if (sp != null) {
                    if (sp.isGliding()) probeSawServerGliding = true;
                    srv = " | 服务端：滑翔=" + sp.isGliding()
                        + " onGround=" + sp.isOnGround()
                        + " vy=" + String.format("%.3f", sp.getVelocity().y)
                        + " 胸槽=" + sp.getEquippedStack(EquipmentSlot.CHEST).getItem()
                        + " y=" + String.format("%.1f", sp.getY());
                } else {
                    srv = " | 服务端：查不到该玩家";
                }
            }
            probeTicksLeft--;
            logFlight("probe_tick_" + probeStartNo + "_" + (PROBE_TICKS - probeTicksLeft),
                "§e[fuyi][起飞探针] START#" + probeStartNo + " 后 +" + (PROBE_TICKS - probeTicksLeft)
                + " tick：客户端 滑翔=" + glidingNow
                + " onGround=" + player.isOnGround()
                + " vy=" + String.format("%.3f", player.getVelocity().y)
                + " 胸槽=" + player.getEquippedStack(EquipmentSlot.CHEST).getItem()
                + srv);
            if (probeTicksLeft == 0) {
                logFlight("probe_verdict_" + probeStartNo,
                    "§c[fuyi][起飞探针] START#" + probeStartNo + " 结论："
                    + PROBE_TICKS + " tick 内 客户端曾滑翔=" + probeSawGliding
                    + " / 服务端曾滑翔=" + probeSawServerGliding
                    + (probeSawServerGliding ? "（服务端接受过——若又掉回 false，是被踢回而不是没收）"
                        : "（服务端一次都没接受这次张鞘翅）"));
            }
        }
        if (!glidingNow) {
            // 起飞入口-I（通用/兜底）：飞行引擎每 tick 检测到「当前未处于滑翔状态(isGliding==false)」即进入起飞流程。
            // 触发场景：①落地后下一 tick 重试张鞘翅；②被 Grim setback 拉回地面后重新张鞘翅；③外部(如地表/竖井起飞)调用 flight.tick 接力。
            // ★ 关键修正(2.0.15)：若正处于降落锁定(landing)且已真正触地(脚下为实体方块、非空气非水)，
            //   直接判定「降落完成」return true，绝不调 takeoff() 把人弹起 —— 否则「俯冲触地→isGliding 翻 false→
            //   入口-I 弹飞→又俯冲」无限循环，后段 landing 完成判定(isOnGround && standingOnGround)永远执行不到，
            //   runner 永不进下挖（见 232547 日志：落地没有挖、直接又起飞）。doFly 因有「提前拦截落地」避开了入口-I，
            //   但 doTakeoff 直接调 flight.tick 没拦截，故在此源头修：降落中触地即完成，不再弹飞。
            if (landing && player.isOnGround() && standingOnGround(client, player)) {
                landing = false;
                yawLocked = false;
                yawInit = false;
                logFlight("land_done", "§a[fuyi] 降落：触地(isGliding翻false)且脚下实体 → 直接判定降落完成，不弹飞");
                return true;
            }
            logFlight("takeoff_entry_I", "§6[fuyi] 起飞入口-I（通用/兜底）：判断=isGliding==false（当前未滑翔）→ 进入起飞流程（落地重试 / 被Grim拉回重张鞘翅 / 外部接力）");
            takeoff(client, player);
            return false;
        }
        // 已张开鞘翅：松开跳跃键
        releaseJump(client);

        // 降落锁定：一旦接近目标（或已锁定降落），未落地前绝不再转回俯冲，
        // 否则高速俯冲会冲过目标、水平距离重新变大、又切回俯冲，陷入“一直飞不降落”的死循环。
        if (landing || horiz < ARRIVE_HORIZ) {
            // —— 运行时海洋检验（兜底）：一旦已锁定降落或已逼近目标（水平≤OCEAN_ABORT_HORIZ），
            //    若「当前所在列是海洋 / 目标列是海洋 / 脚下数格内是水」任一成立，绝不在此落水。
            //    改为取消降落、原地拉高，由 runner 跳到下一个陆地密室。选点阶段的过滤偶有漏网
            //    （小岛/海岸沙滩/下扎漂移），必须靠这一道空中兜底真正避免坠海。
            if (landing || horiz < OCEAN_ABORT_HORIZ) {
                // ★2.6.43 修问题7（2.6.42 实跑 19:06:22 / 19:07:02 两次同文）：落地水（MLG）已经把水放下去了
                //   时，海洋检验**豁免** —— 旧代码在放水后立刻被 waterBelow/脚下是水 命中（那水正是我们
                //   自己刚放的），于是"取消降落 + 拉高 + 换下一座城"：桶已经用掉、水白放、整城被跳过。
                //   豁免后直接落在自己放的水里收尾（落地水的本意就是落在水上）。
                boolean oceanHit = !mlgWaterPlaced() && (overOcean(client, player)
                        || ChamberFinder.isOceanColumn(client, (int) targetX, (int) targetZ)
                        || waterBelow(client, player, 4)
                        || player.isTouchingWater()); // 兜底：万一已落入水中，立即中止降落并拉高，绝不卡在海里
                if (oceanHit) {
                    logFlight("land_ocean", "§c[fuyi] 降落：海洋检验命中（所在列/目标列/脚下是水），取消降落并拉高，runner 将切换下一陆地密室");
                    oceanAborted = true;
                    landing = false;
                    diving = false;          // 进入爬升，重新拉高脱离海面
                    yawInit = false;         // 重新拉高时让平滑朝向重新初始化
                    yawLocked = false;       // 弃飞后下次降落需重新锁定视角
                    player.setYaw(yawSmooth);
                    player.setPitch(CLIMB_PITCH);
                    pressForward(client, false);
                    if (boostCooldown > 0) {
                        boostCooldown--;
                    } else if (player.getVelocity().y < CLIMB_BOOST_VY) {
                        // ★2.6.170：发射成功才按全局冷却等；被全局闸门挡住就 2 tick 后重试。
                        boostCooldown = useFirework(client)
                            ? fuyi.modid.testfly.FireworkUse.cooldownTicks() : 2;
                    }
                    return false;           // 未降落，runner 会切换目标
                }
            }
            // 仅在 false→true 跃迁时记录基准/清零，避免每 tick 重设导致超时累加失效
            if (!landing) {
                landingLockHoriz = horiz;   // 记录进入降落时的水平距离，作漂移安全阀基准
                landingTicks = 0;
                landingStartY = player.getY();   // ★2.3.61：焊死判据的高度基准
                landStallTicks = 0;
                landScheduleLogged = false;      // ★2.3.61：本次降落重新打一次"连续抬头"说明
            }
            landing = true;
            if (!yawLocked) {
                lockedYaw = player.getYaw(); // 锁定进入降落的瞬间朝向，之后下坠阶段不再变动
                yawLocked = true;
                logFlight("land_lock", "§d[fuyi] 降落锁定：surfaceY=" + surfaceY + " safeSurface=" + safeSurface
                        + " playerY=" + String.format("%.1f", player.getY()) + " vDist=" + String.format("%.1f", (player.getY() - (safeSurface + 1.0)))
                        + " horiz=" + String.format("%.1f", horiz) + " hSpeed=" + String.format("%.2f", Math.hypot(player.getVelocity().x, player.getVelocity().z))
                        + " isGliding=" + DV.of(McApi.class).isGliding(player));
            }
            // 地形避让：仅在「仍处高空(vDist>FLARE_HEIGHT)且脚下近距窗口内有实体方块(山/地形)」时才拉平滑翔飞越，
            // 避免垂直下坠撞山。临近落地(vDist<=FLARE_HEIGHT)一律不再避让，直接下坠/flare 落地——
            // 旧逻辑无此闸门，近地面仍可能被远处地形误判触发避让，把玩家压成 12° 平飞「继续滑翔落不下来」。
            if (vDist > FLARE_HEIGHT && blockedBelow(client, player, surfaceY, desiredYaw)) {
                logFlight("land_terrain", "§e[fuyi] 降落：下坠路径前方有山/地形，拉平滑翔飞越（避免撞山）");
                player.setYaw(desiredYaw);            // 果断对向目标，杜绝螺旋旋转下坠撞山
                player.setPitch(TERRAIN_AVOID_PITCH); // 平缓滑翔：缓慢下降同时前进越过地形
                pressForward(client, true);
                diving = false;
                boostCooldown = 0;
                if (player.isOnGround() && player.getY() <= surfaceY + 3.0) {
                    landing = false;
                    return true;
                }
                return false;
            }
            // —— 降落姿态：★2.3.61 起 = 照抄用户手飞实录（高空 90° 俯冲 → 离地 170 格起连续抬头 → 贴地 5°）。
            //    仍然沿用"进入降落即锁定/稳定朝向"的思路，但**不再螺旋绕圈**、不再「临地才突然拉平」。
            player.setYaw(lockedYaw);
            // ★2.6.42 刀1b（问题1 实跑证据 12:50:34 y=122 / 12:56:13 y=152 图腾）：
            //   抬头区**随当前下沉速度自适应**。LAND_FLARE_HIGH=45 是按实录（末速 ~2.1 格/tick、
            //   离地 38~47 格急抬头）标定的；本次从巡航 464 一口气俯冲 349 格，末速 ~3 格/tick，
            //   45 格抬头区只有 15 tick、刹不住 → 砸地。制动距离 ∝ v²：以实录标定点为基准
            //   flareHigh = 45 × (v/2.1)²，钳制 [45, 240] —— 慢速俯冲（v ≤ 2.1）恒等于 45，
            //   行为与 2.6.41 完全一致，只有更快的俯冲才提前抬头。
            double flareNow = -player.getVelocity().y;
            double flareHigh = LAND_FLARE_HIGH;
            if (flareNow > 2.1) {
                flareHigh = Math.min(240.0, LAND_FLARE_HIGH * (flareNow / 2.1) * (flareNow / 2.1));
            }
            if (vDist <= flareHigh) {   // ★2.3.92：抬头区从离地 45 格开始（2.3.61 错写成 170 格）
                logFlight("land_flare", "§d[fuyi] 降落：进入抬头区（离地 " + (int) flareHigh
                        + " 格内）——按高度**急抬头** " + (int) LAND_PITCH_TOP + "°→" + (int) LAND_PITCH_GROUND
                        + "°，朝目标直线下降（★2.6.42：抬头区随下沉速度自适应，当前 vy="
                        + String.format("%.2f", flareNow) + " 格/tick）");
                // ★2.3.92（旧注释按新证据改写）：2.3.61 我写成"离地 110~170 格就开始连续抬头"，
                //   那是**读错了实录**：那三段其实是 84~85° 的**俯冲**，抬头（急拉）发生在**离地约 38~47 格**。
                //   后果就是用户这次看到的"降落完全不符合我的行为"：从 170 格起就抬、整段 3~4.7 格/s 爬下来，
                //   而实录同一次降落是 28 格/s（俯冲段 42 格/s）。现在抬头起点 45 格、贴地区 8 格。
                // ★2.3.61：f 改成「离地高度在 LAND_FLARE_LOW(8)~抬头区顶 之间的比例」。
                // ★2.6.42 刀1b：曲线顶点用自适应的 flareHigh（慢速俯冲时 = LAND_FLARE_HIGH，行为不变）。
                double f = Math.max(0.0, Math.min(1.0, (vDist - LAND_FLARE_LOW) / (flareHigh - LAND_FLARE_LOW))); // flareHigh=1，8 格=0
                // ★2.3.61/2.3.92：俯角按 f 连续插值 85°(45格) → 5°(8格)，**不螺旋绕圈**（实录朝目标直线下降）。
                float landPitch = (float) (LAND_PITCH_GROUND + (LAND_PITCH_TOP - LAND_PITCH_GROUND) * f);
                player.setPitch(landPitch);
                player.setYaw(desiredYaw);
                if (!landScheduleLogged) {
                    landScheduleLogged = true;
                    logFlight("land_schedule", "§d[fuyi] 降落：抬头曲线 离地" + (int) flareHigh + "格="
                            + (int) LAND_PITCH_TOP + "° → " + (int) LAND_FLARE_LOW + "格=" + (int) LAND_PITCH_GROUND
                            + "°；当前 vDist=" + String.format("%.1f", vDist)
                            + " → 俯角 " + String.format("%.1f", landPitch)
                            + "°（★2.3.92：按逐 tick pitch 重读实录 —— 俯冲段 84~85°、离地 ~38~47 格才急抬头、"
                            + "最后 18 格俯角 ~26°、触地 3.5~10.3 格/s）");
                }
                // ★2.6.29（用户裁定 A：删掉额外发包）：抬头区原本也补发一发视角包，现删除。
                //   用户原话「本来就是可以不拉回的，C:\fuyi插件\fuyi开发版备份」（备份只读、绝不改动）。
                //   走「不发」而非照抄备份的「带位置 Full」——发 Full 会撞
                //   「每 tick 只发一发视角包（LookAndOnGround，禁发 Full）」铁律（PROJECT_HANOVER §6.4）。
                //   位置与旋转交回原版移动引擎每 tick 自带的移动包；onGround 声明同理不再手发。
                //   本段（离地 ≤45 格抬头区）本次未实测——那局 vDist 全程 166~189 格、从没降到 ≤45，
                //   安全阀三次也没让高度掉下去，所以一次都没进抬头区；与下坠段同源，一并删，因果链见下坠段注释。
                pressForward(client, false); // ★2.3.61：不按前进 —— 实录三次无伤落地触地水平速度本来就≈0（0.02~0.16），靠"俯角小 + 滑翔升力"把下沉率压到 3~5 格/s
            } else {
                // 下坠保持阶段：视图【锁定】——yaw 已锁、pitch 取固定陡角，绝不前进。
                logFlight("land_descent", "§d[fuyi] 降落：下坠保持段，近垂直下坠（稳定掉高）");
                // 若仍有前冲惯性(水平速度高)，锁定一个抬头制动角把水平速度吃干；
                // 水平速度已低，则锁定近垂直下坠角，纯向下掉。两者都不追目标、不改视角、不前进。
                // 一律用近垂直下坠角 STEEP_DESCENT_PITCH：靠阻力自然吃掉前冲惯性，且【持续掉高度】。
                // 原逻辑在水平速度>阈值时锁定 BRAKE_PITCH(-80° 抬头)制动，但高速俯冲接近时水平速度几乎
                // 永远 > 阈值，导致整个高空下坠段都在「抬头飘」、几乎不掉高度——表现「到达上空却不下落」。
                // 临地(离地 170 格内)改由上面的"连续抬头"接管（★2.3.61），本段只负责 170 格以上的垂直俯冲。
                // 近垂直下坠：STEEP_DESCENT_PITCH 已改 ≈90°（cos≈0 → look 向量水平分量≈0），
                // 杜绝原 87° 残留的 ~3° 前向分量让玩家沿锁定航向(dive 航向)持续前漂、永远掉不"直"。
                // 若锁定时仍带前冲惯性(水平速度高)，把 yaw 指向「与水平速度反向」，用鞘翅物理
                // （仅改旋转、不碰 velocity，Grim 安全）把前冲速度吃干；水平速度耗尽后回到 lockedYaw 锁定下坠。
                player.setPitch(STEEP_DESCENT_PITCH);
                // ★ 修正(2.0.17) 反「反复掉头」：旧逻辑在水平速度>1 时令 yaw=atan2(hvx,-hvz)（与速度反向）制动，
                //   但速度被刹到过零并反向时 atan2 会 180° 翻转，下一 tick 又反向 → heading 反复掉头死循环。
                //   改用稳定朝向目标(desiredYaw)：近垂直俯角配合鞘翅阻力自然吃掉前冲，且任何位移都朝目标收敛，
                //   永不翻转（与 flare 段一致）。lockedYaw 仅作进入降落瞬间的初始航向记录，不用于此处避免翻转。
                player.setYaw(desiredYaw);
                pressForward(client, false); // 下坠阶段绝不前进：视图锁死，杜绝前冲
                // ★2.6.29（用户裁定 A：删掉额外发包）：本段原本补发一发视角包，现删除 —— 这就是本次
                //   「在空中一直不下落 + 被拉回」的元凶。实测因果链（logs/latest.log + fuyi/behavior_20261008_183259.log）：
                //     18:32:40 起飞 → 18:33:17 强制俯冲前：**37 秒零拉回**（探针只剩起飞瞬间 #2/#3 两次）；
                //     18:33:17 fly_approach（水平<28）→ 18:33:18 land_lock(playerY=294.9 horiz=11.3)
                //     → land_descent（本段）开始，**同一秒**起探针连续 279 次 Δy>0（全会话 281 次中的 279）、
                //     **0 次 Δy<0**、累计上拽 698 格、13.3 次/秒 —— 拉回 100% 落在本段执行期间；
                //     形态：客户端被钉在服务端锚点下方 1.75~3.65 格反复拽回，行为记录 y 在
                //     275.80↔274.05(18:33:20)、270.76↔268.98(18:33:35) 两值间弹跳；
                //     21 秒净掉高仅 22.6 格（1.1 格/s），锚点自身 15 秒只挪 5.0 格（0.34 格/s）→ 表现「一直不下落」；
                //     安全阀 18:33:24/:29/:34 三次报「连续 100 tick 高度没降 3 格」并取消锁定，
                //     但下一 tick 因 horiz(2.2) ≤ lockHoriz 立即重锁、策略零变化 → 三次空转；
                //     18:33:39 手动停止（本行不再执行、鞘翅同秒收起）→ 同一秒 Δy 归 0.00（其后 55 次全 0），
                //     立刻 ≥23 格/s 正常自由落体。
                //   排除「其实没发出去」：行为记录里 pitch 恒 89.90、yaw 逐 tick 在 -1.44~-1.38 变化，
                //     PacketDedup.lookChanged 每次都为 true → 这发包确实每 tick 都在发；
                //     且抬头区全程没进（vDist 166~189 > 45），全会话**只有本段**调用过 sendLookRotOnly。
                //   排除「别的地方也在发」：2.6.29 全库排查 —— 30 处 McApi.sendLook(=Full) 全不在城外降落路径；
                //     GrimElytraEngine:402 的 Full 只在起飞换装关闭时发一次(18:32:29)；AncientCityFly:1685/1961
                //     属起飞判线/破块；ElytraControl:1107/1155 随鞘翅控制于 18:32:29 关闭。该时段只有本段。
                //   对照组（同一次飞行、同一段鞘翅滑翔）：18:32:40~18:33:17 那 37 秒没有这发包 → 零拉回。
                //   备份（C:\fuyi插件\fuyi开发版备份，只读）同段发的是带位置的 Full，与本行等价处仅此一行之差；
                //   用户裁定走「不发」而非「照抄 Full」，避免撞「每 tick 只发一发视角包（禁发 Full）」铁律。
                //   ★2.6.29 起铁律：凡"额外补发的视角/移动包"一律先怀疑是拉回元凶，新增前必须有实测对照组。
            }
            diving = false;
            boostCooldown = 0;
            // ★2.6.42 刀1a（问题1）：降落段也接**落地水** —— 12:50:34 / 12:56:13 两次大落差（334~349 格）
            //   俯冲砸地证明抬头区再长也未必刹得住，最后一道保命给落地水。判据完全复用 descentMlgTick
            //   自己那四道门（真实坠落 ≥4、脚下实心 1..8、vy ≤ -0.5、放不出就下 tick 重试），
            //   够不着就不放 —— 正常无伤降落（vy 已压到 0.5 格/tick 以内）一次都不会进。
            if (descentMlgTick(client, player)) {
                if (mlePlaced) {
                    // 放水中/收水中：本 tick 归落地水管 —— 跳过安全阀与落地判定（人泡在水里高度
                    // 不再降，别把"没在掉高"误判成焊死），下一 tick 继续交给它。
                    landingTicks++;
                    return false;
                }
                // 管了本 tick 但水已收（或触地后放弃收水，见 :1676）—— descentMlgTick 保证此时
                // 人已在实地/水里 → 降落完成（顺带覆盖"落进水里 isOnGround 永远不成立"的场景）。
                landing = false;
                yawLocked = false;
                logFlight("land_mlg_done", "§a[fuyi] 降落：落地水保命 → 已收水/已触地，降落完成 y="
                        + String.format("%.2f", player.getY()));
                return true;
            }
            // 安全阀（2.0.14 / ★2.3.61 改判据）：降落期间若从锁定位置漂移过远、或**真的没在掉高**（焊死），
            // 取消降落锁定、返回 false，让 runner 重新飞向目标再降落，避免「落水/洼地」时 landing 焊死导致无限悬停
            // （见 224246 日志）。★2.3.61 起**不再有"固定 240 tick 超时"**——那个判据会把人从快落地的位置拉回去。
            landingTicks++;
            // ★2.3.61（用户："拉回感"）：**删掉"240 tick 固定超时 → 取消降落、重新飞向目标"** ——
            //   2.3.58 那局 12:40:42 / 12:40:55 两次都在"进入降落整 12 秒"时触发，把人从快落地的位置又拉出去。
            //   改成只在**真的没在掉高**（焊死：连续 LAND_STALL_TICKS 内高度下降 < LAND_STALL_DROP 格）才取消；
            //   漂移阀保留（水平漂出锁定距离 +LANDING_DRIFT_MAX 格）—— 按实录的垂直/近垂直下降不会漂，正常不触发。
            if (landingStartY - player.getY() < LAND_STALL_DROP) {
                landStallTicks++;
            } else {
                landingStartY = player.getY();
                landStallTicks = 0;
            }
            boolean landDrifted = horiz > landingLockHoriz + LANDING_DRIFT_MAX;
            boolean landStalled = landStallTicks > LAND_STALL_TICKS;
            if (landDrifted || landStalled) {
                logFlight("land_drift", "§c[fuyi] 降落安全阀：" + (landDrifted
                        ? "水平漂移超限（" + String.format("%.1f", horiz - landingLockHoriz) + " 格 > " + (int) LANDING_DRIFT_MAX + "）"
                        : "焊死（连续 " + LAND_STALL_TICKS + " tick 高度没降 " + (int) LAND_STALL_DROP + " 格）")
                        + "：horiz=" + String.format("%.1f", horiz)
                        + " lockHoriz=" + String.format("%.1f", landingLockHoriz)
                        + " ticks=" + landingTicks + " 当前 y=" + String.format("%.1f", player.getY())
                        + " vDist=" + String.format("%.1f", vDist)
                        + " → 取消降落锁定、重新飞向目标");
                landing = false;
                yawLocked = false;
                yawInit = false;
                landingTicks = 0;
                landStallTicks = 0;
                return false;
            }
            // 落地判定：真正站到实体地面，且已降到「该列地表附近」(y <= surfaceY + 3)。
            // 受控滑翔下触地竖直速度极低，无需水桶；高度闸门防几百米高空误判下挖。
            // 落地判定：玩家真正站在实体地面（isOnGround 且脚下方块为实体、非空气非水）。
            // 不依赖 surfaceY 高度闸门（surfaceY 在区块未加载时可能错误，导致「已落地却不判定」卡死）。
            if (player.isOnGround() && standingOnGround(client, player)) {
                logFlight("land_done", "§a[fuyi] 降落：已落到地面，降落完成（触地下沉率 vy="
                        + String.format("%.3f", player.getVelocity().y) + " 格/tick，俯角="
                        + String.format("%.1f", player.getPitch()) + "°，水平速="
                        + String.format("%.2f", Math.hypot(player.getVelocity().x, player.getVelocity().z))
                        + "；实录无伤样本：触地 3.5~10.3 格/s、水平速≈0）");
                landing = false;
                yawLocked = false;   // 本次降落结束，解锁（下次降落重新锁定）
                return true;
            }
            return false;
        }

        // 高度带（带迟滞 + 抗抖动）：往复于「下界(floor)」与「上界(ceil)」之间。
        // ★ 关键修正：floor/ceil 必须保证 ceil 严格大于 floor（至少 40 格余量），否则当玩家把巡航高度
        //   (TARGET_ALTITUDE) 调得过低、或 surfaceY 异常偏大时，下界会 ≥ 上界，导致「俯冲/爬升」每 tick 互翻
        //   —— 表现为高空剧烈「正反转向」(俯角↔仰角疯狂切换)。这里对带做钳制，杜绝退化。
        //   同时 floor 改用 safeSurface（与降落一致），避免未加载区块的 surfaceY 异常把下界顶得过高。
        double floor = Math.max(safeSurface + TERR_CLEAR, Math.min(DIVE_FLOOR, targetAltitude - 40.0));
        double ceil  = Math.max(targetAltitude, floor + 40.0);

        // 迟滞切换 + 抗抖动：切换俯冲/爬升后至少保持 DIVE_DWELL tick，杜绝边界附近（尤其烟花助推）每 tick 互翻。
        if (diveDwell > 0) {
            diveDwell--;
        } else if (diving) {
            if (player.getY() <= floor) {
                diving = false;
                diveDwell = DIVE_DWELL;
            }
        } else {
            if (player.getY() >= ceil) {
                diving = true;
                diveDwell = DIVE_DWELL;
            }
        }

        // 接近目标：水平距离已进入接近半径 → 强制下坠(diving=true)，
        // 否则若此刻处于爬升段(低于高度带下界)会一路往上飞、在目标附近绕圈、永远不降落。
        // ★2.6.150（用户 2026-10-25："2 的时候，我在地表也向下"）：**没高度就不许俯冲**（见 APPROACH_MIN_ALT）。
        if (horiz < APPROACH_HORIZ) {
            double clear = player.getY() - safeSurface;
            if (clear >= APPROACH_MIN_ALT) {
                logFlight("fly_approach", "§d[fuyi] 飞行：水平距离<" + String.format("%.0f", APPROACH_HORIZ) + "，接近目标，强制陡角俯冲下坠");
                diving = true;
                diveDwell = DIVE_DWELL;
            } else {
                logFlight("fly_approach_low", "§d[fuyi] 飞行：水平距离<" + String.format("%.0f", APPROACH_HORIZ)
                    + " 但离地只有 " + String.format("%.0f", clear) + " 格（< " + String.format("%.0f", APPROACH_MIN_ALT)
                    + "）→ 不俯冲，先爬升（否则 62° 直接扎地）");
                diving = false;
                diveDwell = DIVE_DWELL;
            }
        }

        player.setYaw(yawSmooth);
        if (diving) {
            // ★2.6.154（用户 2026-10-25："俯冲/出城贴墙你如何解决？"；实跑 17:25:59 `-450933,142` −6.0）：
            //   **俯冲前先看前面的坡**：沿俯冲方向每 3 格采一个点（最多 12 个），只要落到实心方块上，
            //   说明这一头扎下去是山体 → 立刻抬头（flare 角度）而不是继续按 62°/45° 往下怼。
            boolean slopeAhead = diveHitsTerrain(client, player, horiz < APPROACH_HORIZ ? APPROACH_PITCH : DIVE_PITCH);
            if (slopeAhead) {
                player.setPitch(CLIMB_PITCH);
                pressForward(client, true);
                logFlight("fly_dive_guard", "§d[fuyi] 飞行：俯冲方向前方是山体 → 抬头避让（不按 62°/45° 扎进去）");
                return false;
            }
            if (horiz < APPROACH_HORIZ) {
                // 接近目标：陡角俯冲（比巡航 45° 更陡），真正「急转往下」扎向目标，
                // 同时仍按前进键收近水平距离，避免 45° 前冲滑翔那种「说了强制下却几乎不降高」的观感。
                player.setPitch(APPROACH_PITCH);
                pressForward(client, true);
            } else {
                // 俯冲滑翔：固定俯角，把高度转成高速前向滑行 —— 快速前行的关键
                player.setPitch(DIVE_PITCH);
                pressForward(client, true);
                boostCooldown = 0;
            }
        } else {
            // 爬升：Pitch40 角度抬头，仅在开始下坠时补烟花（自适应，不空耗），同时带前进
            player.setPitch(CLIMB_PITCH);
            pressForward(client, true);
            if (boostCooldown > 0) {
                boostCooldown--;
            } else if (player.getVelocity().y < CLIMB_BOOST_VY) {
                // ★2.6.170：与出口分支同一条全局冷却；成功后按真实时长等待。
                boostCooldown = useFirework(client)
                    ? fuyi.modid.testfly.FireworkUse.cooldownTicks() : 2;
            }
        }
        return false;
    }

    /**
     * ★2.6.154（用户 2026-10-25："俯冲/出城贴墙你如何解决？"）：
     * 沿「当前朝向 + 给定俯角」往前走，**前方是不是山体**（实心方块）。
     *
     * <p>每 3 格采一个点、最多 12 个（36 格），每个点连同头顶那一格一起查；
     * 只要落进实心方块就返回 true → 调用方改为抬头避让，不再按 45°/62° 往下怼
     * （实跑 17:25:59 `-450933,142` 掉 6.0 点就是俯冲进山体）。
     */
    private boolean diveHitsTerrain(MinecraftClient client, ClientPlayerEntity player, float pitchDeg) {
        if (client == null || client.world == null) return false;
        double yaw = Math.toRadians(player.getYaw());
        double pitch = Math.toRadians(pitchDeg);
        double cosP = Math.cos(pitch);
        double dx = -Math.sin(yaw) * cosP;
        double dz = Math.cos(yaw) * cosP;
        double dy = -Math.sin(pitch);
        for (int i = 1; i <= 12; i++) {
            double x = player.getX() + dx * 3.0 * i;
            double y = player.getY() + dy * 3.0 * i;
            double z = player.getZ() + dz * 3.0 * i;
            BlockPos at = BlockPos.ofFloored(x, y, z);
            if (!client.world.isChunkLoaded(at.getX() >> 4, at.getZ() >> 4)) continue;
            if (solidAt(client, at) || solidAt(client, at.up())) return true;
        }
        return false;
    }

    private boolean solidAt(MinecraftClient client, BlockPos at) {
        if (client == null || client.world == null) return false;
        var st = client.world.getBlockState(at);
        return !st.isAir() && !st.getCollisionShape(client.world, at).isEmpty();
    }

    /** 松开所有飞行按键（落地/停止时调用）。 */
    public void releaseKeys(MinecraftClient client) {
        pressForward(client, false);
        releaseJump(client);
        restoreFireworkSlot(client);
        boostCooldown = 0;
        diving = true;
        diveDwell = 0;
        landing = false;
        landingTicks = 0;
        mlePlaced = false;
        oceanAborted = false;
        lastLandingMlg = false;
        lastBucketSlot = -1;
        yawSmooth = 0f;
        yawInit = false;
        yawLocked = false;
        lockedYaw = 0f;
        tookOff = false;
    }

    /** 是否因海洋检验而取消了本次降落（runner 每 tick 消费一次，消费后清零）。 */
    public boolean consumeOceanAbort() {
        boolean v = oceanAborted;
        oceanAborted = false;
        return v;
    }

    /** 最近一次「已降落」是否落在自己放置的 MLG 水上（runner 借此把落地水与真海洋区分开）。 */
    public boolean wasMlgLanding() {
        return lastLandingMlg;
    }

    /** 当前玩家所在 XZ 列是否为海洋群系（运行时海洋检验用）。 */
    private boolean overOcean(MinecraftClient client, ClientPlayerEntity p) {
        return ChamberFinder.isOceanColumn(client, (int) Math.floor(p.getX()), (int) Math.floor(p.getZ()));
    }

    /** 玩家脚下 n 格内是否存在水（含海洋）：用于兜底判断「即将落水」。 */
    private boolean waterBelow(MinecraftClient client, ClientPlayerEntity p, int n) {
        if (client.world == null) {
            return false;
        }
        int px = (int) Math.floor(p.getX());
        int pz = (int) Math.floor(p.getZ());
        int feetY = (int) Math.floor(p.getY());
        for (int dy = 1; dy <= n; dy++) {
            BlockPos bp = new BlockPos(px, feetY - dy, pz);
            if (!client.world.getFluidState(bp).isEmpty()) {
                return true;
            }
        }
        return false;
    }

    /**
     * 下坠地形避让：玩家下坠路径上（当前列 + 前进方向前方）是否存在「高于目标地表」的实体方块。
     * 存在 → 垂直下坠会先撞山，必须先滑翔飞越。
     */
    private boolean blockedBelow(MinecraftClient client, ClientPlayerEntity p, int surfaceY, float yaw) {
        int feetY = (int) Math.floor(p.getY());
        int px = (int) Math.floor(p.getX());
        int pz = (int) Math.floor(p.getZ());
        if (columnBlocked(client, px, pz, feetY, surfaceY)) {
            return true;
        }
        // 前进方向（desiredYaw）前方约 3 格列：提前预判，避免高速下坠时滞后撞到前方的山。
        double rad = Math.toRadians(yaw);
        double fx = -Math.sin(rad), fz = Math.cos(rad); // 与 yaw→前向向量一致
        int ax = (int) Math.floor(p.getX() + fx * 3.0);
        int az = (int) Math.floor(p.getZ() + fz * 3.0);
        return columnBlocked(client, ax, az, feetY, surfaceY);
    }

    /** 某 XZ 列、从脚底到目标地表之间是否夹着实体方块（山/地形）。 */
    private boolean columnBlocked(MinecraftClient client, int x, int z, int feetY, int surfaceY) {
        if (client.world == null) {
            return false;
        }
        int topY = feetY - 1;       // 脚底下方一格起
        // 仅检查「脚下 TERRAIN_LOOKAHEAD 格内」是否有实体方块（近距碰撞避让），
        // 不再扫到地表整列——远处地形/未加载区块误判会强制平飞、落不下来。
        int bottomY = Math.max(surfaceY + 1, feetY - TERRAIN_LOOKAHEAD);
        if (topY <= bottomY) {
            return false; // 近距窗口内无方块（或已贴近地表），不触发避让
        }
        for (int y = topY; y > bottomY; y--) {
            BlockPos bp = new BlockPos(x, y, z);
            if (!client.world.getBlockState(bp).isAir() && client.world.getFluidState(bp).isEmpty()) {
                return true;
            }
        }
        return false;
    }

    // --- internals ---

    /**
     * 起飞：在地面按住跳跃键离地；离地后发送 START_FALL_FLYING 包张开鞘翅，并立刻给一记初始烟花推力。
     */
    private void takeoff(MinecraftClient client, ClientPlayerEntity p) {
        logFlight("takeoff_enter", "§b[fuyi] 起飞：进入起飞流程（尚未张开鞘翅）");
        // 已落地且未在滑翔：允许重新起飞。被 Grim setback 拉回地面后 tookOff 可能仍为 true，
        // 导致无法重新张鞘翅（起飞失败）；此处重置使其能再次按「跳跃运动」张鞘翅。
        if (p.isOnGround() && !DV.of(McApi.class).isGliding(p)) {
            tookOff = false;
        }
        landing = false;   // 起飞重置降落锁定（起飞后先爬升）
        landingTicks = 0;
        yawInit = false;   // 新一次起飞：平滑朝向重新初始化，避免沿用上一段飞行的旧朝向
        yawLocked = false; // 新一次起飞：解除视角锁定，待下次降落重新锁定
        mlePlaced = false; // 起飞重置 MLG 状态
        oceanAborted = false; // 起飞重置海洋弃飞标志
        lastLandingMlg = false; // 起飞重置 MLG 降落标记
        lastBucketSlot = -1;    // 起飞重置换槽源槽记录
        // tookOff 不再此处每 tick 重置；改由 releaseKeys() 在每次飞行结束重置，避免 isGliding 抖动时连发烟花（详见字段注释）。
        KeyBinding jump = client.options.jumpKey;
        // 海上起飞：浮在水面/泡在水里时【无法】直接张开鞘翅（服务端会拒绝 START_FALL_FLYING）。
        // 必须先「多按几下空格」——持续按住跳跃键在水中上浮并跳出水面，等整个身体离开水
        // （!isTouchingWater 且 !isOnGround）后，才在下面的离地分支张鞘翅+烟花。
        if (p.isTouchingWater()) {
            // ★ 2026-09-23（用户报「起飞刷屏」142720 里 14:28:24~25 刷了 40+ 行）：这条日志限流——
            //   水里上浮本来就要好几秒，每 tick 打一行没有信息量，改为每 40 tick 一行。
            if (takeoffWaterLogCd <= 0) {
                takeoffWaterLogCd = 40;
                logFlight("takeoff_water", "§b[fuyi] 起飞：仍在水中，持续按跳跃键上浮跳出水面…");
            } else {
                takeoffWaterLogCd--;
            }
            p.setPitch(TAKEOFF_PITCH);          // 朝前上仰角，出水后烟花推力带前向（正常起飞）
            if (jump != null) {
                jump.setPressed(true);          // 连续按跳跃：水中上浮 → 跳出水面
            }
            diving = false;
            return;                             // 仍接触水，尚不能张开鞘翅，等下一 tick 出水
        }
        takeoffWaterLogCd = 0;                  // 已出水：下次落水重新打一行
        if (p.isOnGround()) {
            logFlight("takeoff_ground", "§b[fuyi] 起飞：在地面，持续按住跳跃键离地 + 提前备好鞘翅/烟花");
            p.setPitch(TAKEOFF_PITCH);          // 朝前上仰角，使初始烟花推力带前向（正常起飞）
            // 持续按住跳跃键离地：旧逻辑用「脉冲点按」(每 16 tick 仅按住 3 tick) 会在地面留下 13 tick 死区，
            // 玩家反复弹跳却始终得不到一段干净的离地窗口来发 START_FALL_FLYING，表现为「一直跳、飞不起来」。
            // 起飞阶段本就希望尽快离地，持续按住跳跃让玩家一旦落地立即再弹起，首个离地的 tick 即进入下方
            // 离地分支发 START_FALL_FLYING + 烟花，稳定起飞（落地后由 releaseJump 释放跳跃键）。
            if (jump != null) {
                jump.setPressed(true);
            }
            // 离地前就备好鞘翅与烟花：确保一离地首帧即可发出 START_FALL_FLYING + 初始烟花，
            // 避免「离地瞬间主手还不是烟花 / 胸甲槽还不是鞘翅」导致张不开鞘翅又落回地面反复弹跳。
            ensureElytraEquipped(client);
            ensureFireworkInHand(client);
        } else {
            // 已离地【且已出水】：松开跳跃键。
            logFlight("takeoff_air", "§b[fuyi] 起飞：已离地，检查鞘翅穿着情况");
            if (jump != null) {
                jump.setPressed(false);
            }
            p.setPitch(TAKEOFF_PITCH);
            // 第一步：确保鞘翅已换上（胸甲槽还不是鞘翅则 SWAP 换上；已穿则直接过）。
            // doTakeoff 已经先调用过一次 ensureElytraEquipped（在地面时），这里再做一次兜底。
            if (!ensureElytraEquipped(client)) {
                logFlight("takeoff_noelytra", "§c[fuyi] 起飞：身上/背包都没有鞘翅，无法起飞");
                // 身上/背包都没有鞘翅：无法起飞，保持当前姿态等落地或超时（doTakeoff 已做过无鞘翅停步）。
                diving = false;
                return;
            }
            // 第二步：必须等「服务端确认胸甲槽已是鞘翅」后，才把烟花换到主手并张鞘翅。
            // 否则主手一直切烟花会抢占/干扰穿鞘翅，导致 START_FALL_FLYING 被拒、张不开鞘翅、起飞失败。
            if (!p.getEquippedStack(EquipmentSlot.CHEST).isOf(Items.ELYTRA)) {
                logFlight("takeoff_waitconfirm", "§e[fuyi] 起飞：鞘翅换装包尚未被服务端确认，本 tick 等待…");
                return; // 鞘翅 SWAP 包尚未被服务端确认，本 tick 不换烟花、不张鞘翅，等下一 tick 确认
            }
            // 第三步：鞘翅确认穿上后，才换烟花（张鞘翅统一在 takeoff 末尾按「跳跃运动」条件发，见下方）。
            ensureFireworkInHand(client);
            diving = false;                     // 起飞后先进入爬升段，尽快拉高
            boostCooldown = 0;
        }
        // —— 张鞘翅统一在此判断（而非仅在 else 分支）——
        // 条件：① 尚未发过（tookOff 守卫，杜绝 ElytraA already_gliding / ElytraC too_frequent）；
        //      ② 未碰水；③ 胸甲槽确为鞘翅（已穿）；④ 正处于「跳跃运动」(垂直速度>0)。
        // 旧逻辑在「!isOnGround」时发，但玩家起跳到顶、失去向上速度后 isOnGround 才翻 false，
        // 此刻发张鞘翅 = 无跳跃运动 → Grim 判 ElytraB(no_jump)；且被 setback 拉回地面后又会重发。
        // 改为「垂直速度>0（正在向上跳）」即发：起跳瞬间 velocity.y 已为正，Grim 视为合法跳跃运动；
        // 落地缓冲(velocity.y<=0)绝不发 → 不会乱发张鞘翅（消除 setback 后的 no_jump 洪泛）。
        if (!tookOff && !p.isTouchingWater()
                && p.getEquippedStack(EquipmentSlot.CHEST).isOf(Items.ELYTRA)
                && p.getVelocity().y > 0.0
                && client.getNetworkHandler() != null) {
            // ★2.3.14 起飞探针：发 START 那一刻的完整快照（只读）
            probeStartNo++;
            int sincePrevStart = p.age - probeStartAge;
            probeStartAge = p.age;
            probeTicksLeft = PROBE_TICKS;
            probeSawGliding = false;
            probeSawServerGliding = false;
            String srvSnap = "";
            net.minecraft.server.MinecraftServer server = client.getServer();
            if (server != null) {
                net.minecraft.server.network.ServerPlayerEntity sp =
                    server.getPlayerManager().getPlayer(p.getUuid());
                srvSnap = sp == null ? " | 服务端：查不到该玩家"
                    : " | 服务端：滑翔=" + sp.isGliding() + " onGround=" + sp.isOnGround()
                      + " vy=" + String.format("%.3f", sp.getVelocity().y)
                      + " 胸槽=" + sp.getEquippedStack(EquipmentSlot.CHEST).getItem();
            }
            logFlight("probe_send_" + probeStartNo,
                "§e[fuyi][起飞探针] 发 START#" + probeStartNo
                + " age=" + p.age
                + " pos=(" + String.format("%.1f,%.1f,%.1f", p.getX(), p.getY(), p.getZ()) + ")"
                + " 客户端：滑翔=" + DV.of(McApi.class).isGliding(p)
                + " onGround=" + p.isOnGround()
                + " vy=" + String.format("%.3f", p.getVelocity().y)
                + " 胸槽=" + p.getEquippedStack(EquipmentSlot.CHEST).getItem()
                + " 主手=" + p.getMainHandStack().getItem()
                + " 跳键=" + (jump != null && jump.isPressed())
                + " tookOff=" + tookOff
                + " 距上次换装=" + (p.age - probeLastEquipAge) + " tick"
                + " 距上次START=" + sincePrevStart + " tick"
                + srvSnap);
            client.getNetworkHandler().sendPacket(
                    new ClientCommandC2SPacket(p, ClientCommandC2SPacket.Mode.START_FALL_FLYING));
            if (p.getMainHandStack().isOf(Items.FIREWORK_ROCKET)) {
                // ★2.6.170：初始烟花也走 FireworkUse（记全局 lastLaunchMs），发完把临时切上来的主手还原。
                final float yaw = p.getYaw();
                final float pitch = p.getPitch();
                fuyi.modid.testfly.FireworkUse.sendSequencedPacket(
                    id -> new net.minecraft.network.packet.c2s.play.PlayerInteractItemC2SPacket(
                        Hand.MAIN_HAND, id, yaw, pitch));
                restoreFireworkSlot(client);
            }
            tookOff = true;
            logFlight("takeoff_go", "§a[fuyi] 起飞：发 START_FALL_FLYING + 初始烟花（跳跃运动中），进入爬升段");
        }
    }

    private void releaseJump(MinecraftClient client) {
        KeyBinding jump = client.options.jumpKey;
        if (jump != null) {
            jump.setPressed(false);
        }
    }

    /** 聊天栏打印（仅自己可见，不发送到公共聊天），并同步到 stdout。 */
    private void sendChat(String msg) {
        MinecraftClient client = MinecraftClient.getInstance();
        // ★2.6.98（用户要求：不再在聊天栏打印信息）：古城飞行接管期间静音聊天输出，日志照写。
        if (!chatMuted && client.player != null) {
            client.player.sendMessage(Text.literal(msg), false);
        }
        System.out.println("[fuyi-mod] " + msg);
        AutoVaultLogFile.log(msg); // 起飞/降落轨迹同步写入执行日志文件（无实例时静默 no-op）
    }

    /** ★2.6.98：古城飞行接管期间把本类聊天输出静音（只写日志）；其他模块不受影响。 */
    private static volatile boolean chatMuted = false;
    public static void setChatMuted(boolean muted) { chatMuted = muted; }

    /** 起飞/降落各阶段打印：相同事件（相同 key）不每 tick 重复刷，仅在滑翔状态翻转时重新打印。 */
    private void logFlight(String key, String msg) {
        if (key.equals(lastFlightLog)) {
            return;
        }
        lastFlightLog = key;
        sendChat(msg);
    }

    /** 沿最短角路径把 current 缓动到 target，单步不超过 maxStep 度（处理 ±180° 翻转）。 */
    private static float approachYaw(float current, float target, float maxStep) {
        float diff = ((target - current + 540f) % 360f) - 180f; // 归一到 (-180, 180]
        if (Math.abs(diff) <= maxStep) {
            return target;
        }
        return current + Math.signum(diff) * maxStep;
    }

    /**
     * ★2.6.170：发一发烟花，发完把主手还原。
     * 原实现直接用 {@code interactionManager.interactItem}，并且 {@link #ensureFireworkInHand}
     * 把烟花 SWAP 到选中格后**不还原** —— 主手长期是烟花；只要使用键被按住（右键/自动吃/举盾），
     * 原版 itemUseCooldown=4 tick 就会每 4 tick 自动放一发（实跑 12:12:14~12:12:22、12:57:30~12:57:50）。
     * 现在改走 FireworkUse.sendSequencedPacket（会记全局 lastLaunchMs），并在同一 tick 还原。
     */
    private boolean useFirework(MinecraftClient client) {
        ClientPlayerEntity player = client.player;
        if (player == null) {
            return false;
        }
        if (!fuyi.modid.testfly.FireworkUse.launchAllowed(0L)) {
            return false;
        }
        ensureFireworkInHand(client);
        if (!player.getMainHandStack().isOf(Items.FIREWORK_ROCKET)) {
            restoreFireworkSlot(client);
            return false;
        }
        final float yaw = player.getYaw();
        final float pitch = player.getPitch();
        fuyi.modid.testfly.FireworkUse.sendSequencedPacket(
            id -> new net.minecraft.network.packet.c2s.play.PlayerInteractItemC2SPacket(
                Hand.MAIN_HAND, id, yaw, pitch));
        restoreFireworkSlot(client);
        return true;
    }

    /**
     * 把烟花换到主手。
     * <ul>
     *   <li>烟花在快捷栏（0~8）：只切选中格，不动物品栏；发完切回原选中格。</li>
     *   <li>烟花在背包：用 SWAP 换到选中格，记录屏槽；发完再 SWAP 回去。</li>
     * </ul>
     */
    private void ensureFireworkInHand(MinecraftClient client) {
        ClientPlayerEntity player = client.player;
        if (player == null) {
            return;
        }
        if (player.getMainHandStack().isOf(Items.FIREWORK_ROCKET)) {
            return;
        }
        var inv = player.getInventory();
        int slot = -1;
        for (int i = 0; i < inv.size(); i++) {
            if (inv.getStack(i).isOf(Items.FIREWORK_ROCKET)) {
                slot = i;
                break;
            }
        }
        if (slot < 0) {
            return;
        }
        int sel = DV.of(McApi.class).getSelectedSlot(inv);
        if (slot < 9) {
            if (slot != sel) {
                if (fireworkPrevSelected < 0) fireworkPrevSelected = sel;
                fuyi.modid.ancient.fly.util.FlyInventory.switchToSlot(slot);
            }
            return;
        }
        // 背包槽：同一个 SWAP 发两次即还原（第一次把烟花换到选中格，第二次换回去）。
        if (fireworkSwapSourceScreen < 0 && client.interactionManager != null) {
            fireworkSwapSourceScreen = SlotUtil.screenSlot(slot);
            fireworkSwapSelected = sel;
            client.interactionManager.clickSlot(player.playerScreenHandler.syncId,
                fireworkSwapSourceScreen, sel, SlotActionType.SWAP, player);
        }
    }

    private void restoreFireworkSlot(MinecraftClient client) {
        ClientPlayerEntity player = client.player;
        if (player == null) return;
        if (fireworkPrevSelected >= 0) {
            fuyi.modid.ancient.fly.util.FlyInventory.switchToSlot(fireworkPrevSelected);
            fireworkPrevSelected = -1;
        }
        if (fireworkSwapSourceScreen >= 0 && fireworkSwapSelected >= 0
            && client.interactionManager != null) {
            client.interactionManager.clickSlot(player.playerScreenHandler.syncId,
                fireworkSwapSourceScreen, fireworkSwapSelected, SlotActionType.SWAP, player);
            fireworkSwapSourceScreen = -1;
            fireworkSwapSelected = -1;
        }
    }

    private void pressForward(MinecraftClient client, boolean pressed) {
        KeyBinding fb = client.options.forwardKey;
        if (fb != null) {
            fb.setPressed(pressed);
        }
    }

    // --- MLG 水桶落地（落地水）---

    /** 玩家脚下第一个实体方块的距离（向下 dy 格）；遇水返回 -1；触发距离内无实体返回 999。 */
    private int firstSolidBelow(MinecraftClient client, ClientPlayerEntity p) {
        if (client.world == null) {
            return 999;
        }
        int px = (int) Math.floor(p.getX());
        int pz = (int) Math.floor(p.getZ());
        int feetY = (int) Math.floor(p.getY());
        for (int dy = 1; dy <= MLG_TRIGGER; dy++) {
            BlockPos bp = new BlockPos(px, feetY - dy, pz);
            if (!client.world.getFluidState(bp).isEmpty()) {
                return -1; // 下方是水：落水即可，不需 MLG
            }
            if (!client.world.getBlockState(bp).isAir()) {
                return dy;  // 找到实体方块
            }
        }
        return 999;
    }

    /** 脚下 1..MLG_TRIGGER 格内是否有石笋（pointed dripstone）。
     *  石笋不是普通“洞穴地面”：直接砸上去会受伤/卡住，落地水不能只按“真实坠落 ≥4 格”判。 */
    private boolean pointedDripstoneBelow(MinecraftClient client, ClientPlayerEntity p) {
        if (client.world == null) return false;
        int px = (int) Math.floor(p.getX());
        int pz = (int) Math.floor(p.getZ());
        int feetY = (int) Math.floor(p.getY());
        for (int dy = 1; dy <= MLG_TRIGGER; dy++) {
            BlockPos bp = new BlockPos(px, feetY - dy, pz);
            if (client.world.getBlockState(bp).isOf(Blocks.POINTED_DRIPSTONE)) {
                return true;
            }
        }
        return false;
    }

    /** 玩家脚下真实地面距离（向下最多 256 格扫描首个实体方块）；用于 flare 触发，独立于不可靠的 surfaceY。
     *  也供 AutoVaultRunner 的「提前拦截落地」门控（用真实地面而非 getTopY，避免区块未加载误判高空落地）。 */
    public int groundDistBelow(MinecraftClient client, ClientPlayerEntity p) {
        if (client.world == null) {
            return 999;
        }
        int px = (int) Math.floor(p.getX());
        int pz = (int) Math.floor(p.getZ());
        int feetY = (int) Math.floor(p.getY());
        for (int dy = 1; dy <= 256; dy++) {
            BlockPos bp = new BlockPos(px, feetY - dy, pz);
            if (!client.world.getBlockState(bp).isAir() && client.world.getFluidState(bp).isEmpty()) {
                return dy;
            }
        }
        return 999;
    }

    /** 是否需要放水桶：下方是陆地(距离 1..TRIGGER)且正在下落。 */
    private boolean shouldMlg(MinecraftClient client, ClientPlayerEntity p) {
        int d = firstSolidBelow(client, p);
        // ★2.6.177（用户 2026-10-28："当使用杀戮光环攻击时，有概率使用水桶放水然后被水冲后卡死"）：
        //   旧判据 `d>=1 && d<=8 && vy<-0.05` —— 站在地上走一步（vy 被重力压到 -0.08、脚下距离 1）
        //   就会满足 ⇒ **打架时脚下有水桶就放水**，人被自己放的水冲走/泡住，卡死。
        //   现在：① 站在地上绝不放水；② 至少真的下落 3 格（原本 1 格就放）；③ 身边有敌对生物
        //   （正在打怪）时也不放 —— 那不是"落地"，是战斗中的位移。
        if (p.isOnGround()) return false;
        if (d < 3 || d > MLG_TRIGGER) return false;
        if (p.getVelocity().y >= -0.05) return false;
        try {
            if (client.world != null) {
                for (net.minecraft.entity.Entity e : client.world.getEntities()) {
                    if (!(e instanceof net.minecraft.entity.mob.HostileEntity)) continue;
                    if (e.isRemoved() || !e.isAlive()) continue;
                    if (e.squaredDistanceTo(p) <= 64.0) return false;   // 8 格内有敌对生物 → 战斗中不放水
                }
            }
        } catch (Throwable ignored) {
        }
        return true;
    }

    /**
     * ★2.6.23 项1（用户 2026-10-07 原话："降落阶段拉回严重"）：只发**朝向包** {@code LookAndOnGround}（不带位置）。
     *
     * <p>原实现走 {@code DV.of(McApi.class).sendLook(...)} → {@code PlayerMoveC2SPacket.Full}
     * （{@code impl/v1215/McApiImpl.java:120-125}），它自己带一份 (x,y,z)，与**原版移动引擎每 tick 发的
     * 位置包**叠成「每 tick 双位置包」→ 服务端移动校验失败 → 反复拉回。这条机理是本工程自己记的铁证：
     * {@code GrimElytraEngine.java:1002-1005}（"实测铁证 2026-09-08"）、{@code AncientCityFly.java:1923-1931}（★2.3.100）。
     * 正确参照是 {@code GrimElytraEngine.sendLookIfChanged:1006-1019} 与
     * {@code AncientCityFly.lookAtBlockRotOnly:1933-1947} —— 位置包完全交给原版移动引擎。
     */
    // ★2.6.29 停用：本方法现为**零调用点**（降落段两处调用已删，见 :712 / :739 注释）。
    //   铁律：任何「额外补发的移动/视角包」——**不论带不带位置**——都一律先怀疑是服务端拉回的元凶。
    //   恢复调用前必须先拿出实测对照组：同一段代码、有这发包时 13~14 次/秒被拽回，无这发包时零拉回。
    private void sendLookRotOnly(MinecraftClient client, ClientPlayerEntity player) {
        if (client.getNetworkHandler() == null) {
            return;
        }
        float yaw = player.getYaw();
        float pitch = player.getPitch();
        if (!PacketDedup.lookChanged(yaw, pitch)) {
            return; // 朝向没变 → 不发（避免 AimDuplicateLook）
        }
        // onGround 保持原判据：仅「真正站地」才声明 true，消除贴地滑翔误报 GroundSpoof
        boolean onGround = player.isOnGround() && standingOnGround(client, player);
        client.getNetworkHandler().sendPacket(
                new net.minecraft.network.packet.c2s.play.PlayerMoveC2SPacket.LookAndOnGround(
                        yaw, pitch, onGround, player.horizontalCollision));
    }

    /** 玩家是否已直接站在地面（脚下即实体、非水）——用于落地后安全回收水桶。 */
    private boolean standingOnGround(MinecraftClient client, ClientPlayerEntity p) {
        if (client.world == null) {
            return false;
        }
        BlockPos feet = new BlockPos((int) Math.floor(p.getX()),
                (int) Math.floor(p.getY()) - 1, (int) Math.floor(p.getZ()));
        return !client.world.getBlockState(feet).isAir() && client.world.getFluidState(feet).isEmpty();
    }

    /** 确保水桶在主手或副手；不在则把背包里的水桶换到主手选中槽。无水桶返回 false。 */
    private boolean ensureWaterBucketInHand(MinecraftClient client) {
        ClientPlayerEntity player = client.player;
        if (player == null) {
            return false;
        }
        if (player.getMainHandStack().isOf(Items.WATER_BUCKET)
                || player.getOffHandStack().isOf(Items.WATER_BUCKET)) {
            return true;
        }
        var inv = player.getInventory();
        for (int i = 0; i < inv.size(); i++) {
            if (inv.getStack(i).isOf(Items.WATER_BUCKET)) {
                if (i == lastBucketSlot) {
                    return true; // 已在换槽中，避免每 tick 重复点击换槽
                }
                lastBucketSlot = i;
                int sel = DV.of(McApi.class).getSelectedSlot(inv);
                client.interactionManager.clickSlot(player.playerScreenHandler.syncId,
                        SlotUtil.screenSlot(i), sel, SlotActionType.SWAP, player);
                return true;
            }
        }
        return false;
    }

    /**
     * 在脚下放一摊水（MLG）。**真的把桶用掉**才返回 true。
     *
     * <p>★2.6.23 项5（用户 2026-10-07 原话："无法完成落地水"）：旧实现无条件 {@code return true}，
     * 于是"够不着/被服务端拒"时照样把 `mlePlaced` 置上 —— 水没出去、桶还是满的，收水那步只认空桶，
     * 100 tick 空转后打"放弃（水里那摊留着）"。10/7 现场：10:45:13、10:45:21 主手从头到尾都是
     * `minecraft:water_bucket`，就是水根本没放出去的铁证。
     */
    /**
     * ★2.6.23 项5：确保**空桶**在主手或副手（收水用）；不在则把背包里的空桶换到主手选中槽。无空桶返回 false。
     *
     * <p>与 {@link #ensureWaterBucketInHand} 是一对：放水认 {@code WATER_BUCKET}，收水认 {@code BUCKET}。
     * 原来收水这一步**从不换手**，于是挖掘逻辑（ensurePickaxeSlot1 把镐换回选中槽）之后，
     * 那 100 tick 收水全部落在"手里没空桶"上 —— 10/7 10:44:22 主手=minecraft:netherite_pickaxe 即此。
     */
    private boolean ensureEmptyBucketInHand(MinecraftClient client) {
        ClientPlayerEntity player = client.player;
        if (player == null) {
            return false;
        }
        if (player.getMainHandStack().isOf(Items.BUCKET) || player.getOffHandStack().isOf(Items.BUCKET)) {
            return true;
        }
        var inv = player.getInventory();
        for (int i = 0; i < inv.size(); i++) {
            if (inv.getStack(i).isOf(Items.BUCKET)) {
                if (i == lastEmptyBucketSlot) {
                    return true; // 已在换槽中，避免每 tick 重复点击换槽
                }
                lastEmptyBucketSlot = i;
                int sel = DV.of(McApi.class).getSelectedSlot(inv);
                client.interactionManager.clickSlot(player.playerScreenHandler.syncId,
                        SlotUtil.screenSlot(i), sel, SlotActionType.SWAP, player);
                return true;
            }
        }
        return false;
    }

    /**
     * ★2.6.76（用户 2026-10-13 原话："不一样收掉水挖了了事。"）：
     * **收掉指定那一格的水**（古城竖井垂直下挖时，脚底下那一格本身就是水的情形）。
     *
     * <p>与 {@link #pickupMlg} 的区别：那一版把视角压到 90° 再 {@code interactItem}，靠准星"碰巧"指到水源；
     * 这里**直接点名要收的那一格**（{@code interactBlock}），不靠准星，也不改玩家视角。
     * 手上有空桶才收（{@link #ensureEmptyBucketInHand}）；空桶 → 满水桶 = 水源确实被收走，返回 true。
     * 没桶 / 服务端没接 / 那一格不是水源 → 返回 false，**由调用方决定退路**（本方法绝不代替它做决定）。
     */
    public boolean collectWaterAt(MinecraftClient client, ClientPlayerEntity p, BlockPos target) {
        if (client == null || client.world == null || p == null || target == null) return false;
        if (client.interactionManager == null) return false;
        if (!ensureEmptyBucketInHand(client)) return false;
        Hand hand = p.getMainHandStack().isOf(Items.BUCKET) ? Hand.MAIN_HAND
                  : (p.getOffHandStack().isOf(Items.BUCKET) ? Hand.OFF_HAND : null);
        if (hand == null) return false;
        client.interactionManager.interactBlock(p, hand,
            new BlockHitResult(Vec3d.ofCenter(target), Direction.UP, target, false));
        ItemStack after = hand == Hand.MAIN_HAND ? p.getMainHandStack() : p.getOffHandStack();
        return after.isOf(Items.WATER_BUCKET);
    }

    private boolean placeMlg(MinecraftClient client, ClientPlayerEntity p) {
        p.setPitch(MLG_PITCH); // 垂直俯视，使水出现在脚下
        Hand hand = p.getMainHandStack().isOf(Items.WATER_BUCKET) ? Hand.MAIN_HAND
                  : (p.getOffHandStack().isOf(Items.WATER_BUCKET) ? Hand.OFF_HAND : null);
        if (hand == null || client.interactionManager == null) {
            return false;
        }
        int d = firstSolidBelow(client, p);
        int feetY = (int) Math.floor(p.getY());
        double surfaceY = feetY - d + 1;
        double eyeToFloor = p.getEyeY() - surfaceY;
        BlockPos floor = new BlockPos((int) Math.floor(p.getX()), feetY - d,
                (int) Math.floor(p.getZ()));
        boolean pointed = client.world != null
                && client.world.getBlockState(floor).isOf(Blocks.POINTED_DRIPSTONE);
        if (pointed) {
            // 石笋是薄碰撞箱：pitch=90 的 interactItem 可能从侧面/缝隙穿过去，水落到旁边，
            // 人还是砸在石笋上。这里直接点名“石笋顶面”放水，水会落在石笋上方那一格。
            System.out.println("[fuyi-落地水] 脚下 " + floor.toShortString()
                    + " 是石笋 → 对准石笋顶面放水（避免水落到侧面/被石笋挡住）");
            client.interactionManager.interactBlock(p, hand,
                    new BlockHitResult(Vec3d.ofCenter(floor), Direction.UP, floor, false));
        } else {
            client.interactionManager.interactItem(p, hand);
        }
        // 判据：满水桶 → 空桶 = 桶确实被用掉了（放水成功）；否则就是被拒 / 超出交互距离。
        ItemStack after = hand == Hand.MAIN_HAND ? p.getMainHandStack() : p.getOffHandStack();
        boolean placed = after.isOf(Items.BUCKET);
        if (placed) { mlgWaterPos = floor.up(); }   // ★2.6.214: 记住水块坐标，收水时瞄准它
        if (placed) {
            System.out.println("[fuyi-落地水] 放落地水：脚下 " + d + " 格是陆地，vy="
                + String.format("%.2f", p.getVelocity().y) + "，y=" + String.format("%.1f", p.getY())
                + "，眼睛离地 " + String.format("%.2f", eyeToFloor) + " 格（桶已用掉）");
        } else {
            System.out.println("[fuyi-落地水] 放水未生效（桶仍是满的）：脚下 " + d + " 格是陆地，眼睛离地 "
                + String.format("%.2f", eyeToFloor) + " 格，y=" + String.format("%.1f", p.getY())
                + " → 本 tick **不**置「已放水」标志，落近后重试");
        }
        return placed;
    }

    /**
     * 落地后回收脚下 MLG 水（空桶右键）。**真的把桶打满**才返回 true。
     *
     * <p>★2.6.23 项5：旧实现同样无条件 `return true` —— 手里拿着空桶就算"收回了"，
     * 即便其实什么都没收到；而手里根本没有空桶时它连试都不试（10:44:22 主手=镐那轮 100 tick 全落空）。
     */
    private boolean pickupMlg(MinecraftClient client, ClientPlayerEntity p) {
        // ★2.6.214（日志 15:47:44：人放水后被水冲到一边，收水只认"垂直向下"，于是 5 秒收不回）：
        //   改为瞄准**放水时记下的那一格水**；够不到（>4.5 格）就返回 false，等走回去再说。
        if (mlgWaterPos != null) {
            double dx = mlgWaterPos.getX() + 0.5 - p.getX();
            double dy = mlgWaterPos.getY() + 0.5 - (p.getY() + p.getStandingEyeHeight());
            double dz = mlgWaterPos.getZ() + 0.5 - p.getZ();
            if (dx * dx + dy * dy + dz * dz > 4.5 * 4.5) {
                return false;
            }
            p.setYaw((float) (Math.toDegrees(Math.atan2(dz, dx)) - 90.0));
            p.setPitch((float) -Math.toDegrees(Math.atan2(dy, Math.hypot(dx, dz))));
        } else {
            p.setPitch(MLG_PITCH);
        }
        Hand hand = p.getMainHandStack().isOf(Items.BUCKET) ? Hand.MAIN_HAND
                  : (p.getOffHandStack().isOf(Items.BUCKET) ? Hand.OFF_HAND : null);
        if (hand == null || client.interactionManager == null) {
            return false;
        }
        client.interactionManager.interactItem(p, hand);
        ItemStack after = hand == Hand.MAIN_HAND ? p.getMainHandStack() : p.getOffHandStack();
        // 判据：空桶 → 满水桶 = 水源确实被收走了
        return after.isOf(Items.WATER_BUCKET);
    }

    // ★2.3.102（用户 2026-09-30："你确认一下下挖过程中有没有落地水，如果没有，你最好赶紧去自动宝库给我抄来。"）
    //   查证结果：**下挖（竖井自由落体）里没有落地水** —— 上面这套 MLG（`firstSolidBelow` / `shouldMlg` /
    //   `ensureWaterBucketInHand` / `placeMlg` / `pickupMlg`，ElytraFlight:990-1092）是自动宝库原有的**落地水**实现，
    //   但**从未被调用**（只有 `mlePlaced` 在起飞/重置时清零；主降落早已改用滑翔）⇒ 等于死代码/备用。
    //   现在按用户要求"抄来"用在**古城竖井垂直下挖**那段自由落体上（那里会连掉十几格、摔掉图腾）。
    //
    // ★2.3.103（用户 2026-09-30："刚落地就到一桶水下去也不收回。"）—— 2.3.102 我这层外壳**判错了**：
    //   直接用了自动宝库的 `shouldMlg`（脚下 1..8 格有陆地 + vy<-0.05），那是**从天上降落**的判据；
    //   竖井里"破一格、掉一格"的 1 格小坠也满足它 ⇒ **刚开挖就放水**（现场 09:22:29 放水 →
    //   09:22:33 人泡在自己放的水里、onGround=false、收水那步又被"等待就位"的早退挡住 ⇒ 永不收回）。
    //   现在加"真实坠落"门槛（数值是我定的，标注在此）：
    //     MLG_MIN_FALL = 4  —— 原版坠落伤害从 >3 格开始（1~3 格小坠不需要落地水）；
    //     MLG_MIN_VY  = -0.5 —— 必须已经明显在下坠（不是刚迈出一格的速度）；
    //   并且收水加"最多 MLG_PICKUP_MAX=100 tick（5 秒）"，超时就打日志放弃（绝不静默卡住）。

    /** ★2.3.103：只有落差 ≥ 这个格数才值得放落地水（**我定的**：原版坠落伤害从 >3 格开始）。 */
    public static final int MLG_MIN_FALL = 4;
    /** ★2.3.103：竖直速度要低于这个值才认为"真的在下坠"（**我定的**）。 */
    public static final double MLG_MIN_VY = -0.5;
    /** ★2.3.103：收水最多尝试的 tick 数（**我定的**：5 秒），超时打日志放弃、继续下挖。 */
    public static final int MLG_PICKUP_MAX = 600;   // ★2.6.214: 100→600 tick（被水冲开后有 30 秒回去收）
    private int mlgPickupTries = 0;
    /** ★2.6.30 项C1：落地水**门槛诊断**的节流计数（每 20 tick 最多一行，防刷屏）。 */
    private int mlgGateDiagTicks = 0;
    /** ★2.6.23 项5：本次空中累计坠落的格数 —— "真实坠落 ≥ MLG_MIN_FALL" 的真正实现（与脚下距离 d 是两个量）。 */
    private double mlgFallDist = 0.0;
    /** ★2.6.23 项5：ensureEmptyBucketInHand 上次换的槽（防每 tick 重复点击换槽）。 */
    private int lastEmptyBucketSlot = -1;

    /** 本次（含下挖段）是否已经放过 MLG 落地水（古城下挖段与飞行降落共用这一个标志）。 */
    public boolean mlgWaterPlaced() {
        return mlePlaced;
    }

    /**
     * 古城竖井**下挖途中**的落地水：**真实坠落**（落差 ≥ {@link #MLG_MIN_FALL} 且 vy ≤ {@link #MLG_MIN_VY}）
     * 且脚下 {@link #MLG_MIN_FALL}..{@link #MLG_TRIGGER} 格内是陆地 → 放水；落地/落水 → 用空桶收回。
     *
     * @return true = 本 tick 归落地水管（正在下落保护中，或正在收水）——调用方不要再做别的垂直动作
     */
    public boolean descentMlgTick(MinecraftClient client, ClientPlayerEntity p) {
        if (client == null || client.world == null || p == null) {
            return false;
        }
        // ★2.6.23 项5（用户原话："无法完成落地水"）：**累计坠落** 与 "脚下到地面的距离 d" 是两个量，不能混。
        //   本方法的文档（:1264）从 2.3.103 起就写着"**真实坠落**（落差 ≥ MLG_MIN_FALL…）"，
        //   代码却拿 `d`（脚下到地面的距离）去比 —— 而 `d ≥ 4` 意味着眼睛离地 ≥ 4+1.62 = 5.62 格
        //   **大于原版方块交互距离 4.5** ⇒ 那一 tick 必然放不出水，可它还照样把 mlePlaced 置上，
        //   收水又只认空桶 ⇒ 100 tick 空转后"放弃（水里那摊留着）"。
        //   现在拆开：本量只管"值不值得放"（竖井里破一格掉一格的小坠仍不放水），"够不够得着"交给
        //   placeMlg 的**真实结果**判断 —— 放不出就下一 tick 落近了再试，绝不提前把标志焊死。
        if (p.isOnGround() || standingOnGround(client, p)) {
            mlgFallDist = 0.0;
        } else if (p.getVelocity().y < 0) {
            mlgFallDist += -p.getVelocity().y;
        }
        if (mlePlaced) {
            // 已经放过水：踩到实地或已经泡在水里 → 用空桶把水源收回来（不然竖井里留一摊水，后面还要处理）
            // ★2.6.230 根治（水放到井旁边、人落在井里 → 原来"必须站住/泡在水里"才收，于是永远不收）：
            //   收水只认"放水时记下的那格水"，与人在哪无关：那格还是水 → 就朝它收。
            boolean waterStillThere = mlgWaterPos != null && client.world != null
                && !client.world.getFluidState(mlgWaterPos).isEmpty();
            if (waterStillThere) {
                // ★2.6.23 项5：**先把空桶换回主手**再收。原来只有放水那步调 ensureWaterBucketInHand，
                //   挖掘逻辑（ensurePickaxeSlot1）把镐换回选中槽后，收水那 100 tick 就全部落在"手里没空桶"上
                //   —— 10/7 10:44:22 主手=minecraft:netherite_pickaxe 就是这么来的。
                ensureEmptyBucketInHand(client);
                if (pickupMlg(client, p)) {
                    mlePlaced = false;
                    mlgPickupTries = 0;
                    System.out.println("[fuyi-落地水] 已收回落地水（空桶，y=" + String.format("%.1f", p.getY()) + "）");
                    return true;
                }
                if (++mlgPickupTries >= MLG_PICKUP_MAX) {
                    System.out.println("[fuyi-落地水] 收水尝试 " + mlgPickupTries + " tick 仍未收回"
                        + "（y=" + String.format("%.1f", p.getY()) + "，主手=" + p.getMainHandStack().getItem()
                        + "，副手=" + p.getOffHandStack().getItem() + "）→ 放弃收水、继续下挖（水里那摊留着）");
                    mlePlaced = false;
                    mlgPickupTries = 0;
                }
            }
            return true;                     // 还在下落保护中：本 tick 就交给它
        }
        // ★2.3.103 → ★2.6.23：**真实坠落**才放水 —— 2.3.103 加这个门槛是为了不让竖井里
        //   "破一格、掉一格"的 1 格小坠也放水（刚开挖就灌水）。现在门槛由上面累计的 mlgFallDist 承担；
        //   "脚下 d 格是陆地"只保留 d ≥ 1（脚下确实有地面）与 d ≤ MLG_TRIGGER（太远就不必试）。
        //   **删掉 `d >= MLG_MIN_FALL` 这个下界 —— 它正是项5 的病根**：d ≥ 4 ⇒ 眼睛离地 ≥ 5.62 格
        //   > 交互距离 4.5 ⇒ 放不出水却照样置 mlePlaced（详见本方法开头的注释）。
        //   改成"落近了再试、放不出就下一 tick 重试"，直到真把桶用掉为止。
        int d = firstSolidBelow(client, p);
        // ★2.6.30 项C1（用户 2026-10-08 裁定「A + C1」）：**只加诊断日志，放水判据与放水动作一字不改**。
        //   现场（10/8 实跑 fuyi 2.6.29）：整局 latest.log 里 `落地水` / `water_bucket` **零命中**，
        //   而本方法是每 tick 无条件调的（AncientCityFly.java:2902）⇒ `placeMlg` 一次都没进；
        //   但旧实现在这道门槛上**静默 return**，连「背包里没水桶」也不留痕 ⇒ 分不清卡在哪一条。
        //   现在每 20 tick 打一行，把四条判据与「没水桶」分开（★已知最可能卡点，先不改、等实跑证实：
        //   竖井下挖是**破一格掉一格**，1425-1429 一落地就把 mlgFallDist 清零，10/8 行为记录实测每格
        //   LAND vy 只有 -0.23/-0.38/-0.44/-0.52/-0.65 ⇒ 第 1 条(≥4 格)与第 4 条(≤-0.5)都差一截）。
        // ★2.6.176：脚下有石笋时放宽“真实坠落 ≥4 格 / vy ≤ -0.5”两个门槛 ——
        //   石笋本身就是要命的落地危险面，不能等攒够 4 格才放水（短坠/被石笋托住时水永远不触发）。
        boolean pointed = pointedDripstoneBelow(client, p);
        boolean gateOk = (mlgFallDist >= MLG_MIN_FALL || pointed) && d >= 1 && d <= MLG_TRIGGER
                && (p.getVelocity().y < MLG_MIN_VY || (pointed && p.getVelocity().y < -0.05));
        if (gateOk) {
            if (!ensureWaterBucketInHand(client)) {
                if (++mlgGateDiagTicks >= 20) {
                    mlgGateDiagTicks = 0;
                    System.out.println("[fuyi-落地水·门槛] 四条判据**都满足**，但背包里没有 water_bucket"
                        + " → 放不出水（y=" + String.format("%.1f", p.getY())
                        + "，真实坠落 " + String.format("%.2f", mlgFallDist) + " 格）→ 继续等");
                }
                return false;
            }
            mlgGateDiagTicks = 0;
            if (placeMlg(client, p)) {
                mlePlaced = true;
                mlgPickupTries = 0;
                return true;   // 真放出去了（placeMlg 自己已把几何量打进日志）
            }
            return false;      // placeMlg 已打「放落地水 / 放水未生效」，这里不重复
        }
        if (++mlgGateDiagTicks >= 20) {
            mlgGateDiagTicks = 0;
            System.out.println("[fuyi-落地水·门槛] 未满足：真实坠落 "
                + String.format("%.2f", mlgFallDist) + " 格（需 ≥" + MLG_MIN_FALL + "）；"
                + "脚下到实心 " + d + " 格（需 1.." + MLG_TRIGGER + "）；"
                + "vy=" + String.format("%.2f", p.getVelocity().y) + "（需 ≤" + MLG_MIN_VY + "）"
                + "；y=" + String.format("%.1f", p.getY()));
        }
        return false;
    }
}
