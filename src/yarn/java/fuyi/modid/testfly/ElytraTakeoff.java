package fuyi.modid.testfly;

import fuyi.modid.flight.FireworkUse;

import fuyi.modid.ElytraFlight;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.entity.EquipmentSlot;
import net.minecraft.item.Items;
import net.minecraft.network.packet.c2s.play.ClientCommandC2SPacket;
import net.minecraft.util.Hand;
import net.minecraft.util.math.BlockPos;

import static meteordevelopment.meteorclient.MeteorClient.mc;

/**
 * 「自动张鞘翅起飞」共用组件 —— 把 {@code fuyi.modid.ElytraFlight.takeoff()}（:659-755）
 * 那套<b>在本服被验证过</b>的起飞序列抽出来，供「鞘翅控制」模块与「开箱测试」共用。
 *
 * <p><b>为什么不能照抄甲飞引擎的 {@code tryStartFallFlying()}（:1083-1103）</b>：
 * 它靠 {@code setOnGround(false) + setPosition(y+0.2)} <b>假离地</b>再发 START，不看跳跃速度；
 * 而且 {@code runArmorSwapCycle()}（:1075-1079）在"刚穿上、又没在飞"时还会把鞘翅脱回原槽，
 * 导致滑翔标志闪断。实测（latest.log 20:22:48~20:23:18）整轮被服务端每 tick 拉回 Y，
 * 19 个箱子全被判"AC 不接受"跳过 —— 那条路是坏的，不能再走。
 *
 * <p><b>本组件遵守的硬判据</b>（都来自参考实现/实跑教训，逐条搬过来）：
 * <ol>
 *   <li><b>只在地面/水里动作</b>：地面按住跳键离地；水里只按跳键上浮，
 *       <b>出水前绝不发 START</b>（服务端必拒）；</li>
 *   <li><b>等服务端确认胸甲槽已是鞘翅</b>才发 START（换装包是 clickSlot，客户端立即改状态、
 *       服务端要下一拍才认；抢发会被拒）；</li>
 *   <li><b>只在「正在向上跳」（vy &gt; 0）时发 START</b>（ElytraFlight :736-742 的实跑结论）；</li>
 *   <li><b>★★发 START 前后各补一发 {@code PlayerInputC2SPacket} 把 jump 位摆对</b>
 *       （SFH {@code MovExtra.java:122-140}）。<b>这条 2.2.1 漏了，代价是"一个劲跳、鞘翅张不开"</b>：
 *       1.21.2+ 判"这次张鞘翅是不是合法跳跃"看的是 PlayerInput 的 jump 位，裸发 START 必被判非法，
 *       服务端不接受滑翔 → 标志 1~2 tick 就被打回、每 tick 位置校正（实测 10:42:19~10:42:39，START 15 次全废）；</li>
 *   <li><b>发 START 的同一 tick 补一枚初始烟花</b>（{@code ElytraFlight:749-750}、
 *       {@code AutoVaultRunner:4074-4084}）：让服务端看到一个"正被火箭推着上升"的鞘翅玩家；</li>
 *   <li><b>不本地 {@code startGliding()}</b>：参考实现都不自称滑翔，等服务端把标志同步回来
 *       （旧 {@code tryStartFallFlying} 多写了这一句，是闪断的来源之一）；</li>
 *   <li><b>START 有重试冷却</b>（{@value #START_RETRY_COOLDOWN} tick），防 AC 判 "too frequent"。</li>
 * </ol>
 *
 * <p>换装走两条**单包、绝不经过光标**的路（★2026-10-08 用户授权"1-5"）：
 * {@link ElytraFlight#equipElytraByUsePacket}（手持鞘翅发"使用物品"包，服务端原子换甲）为主，
 * {@link ElytraFlight#equipElytraBySwap}（<b>SWAP 槽交换</b>，★2.6.33 甲，对照 SlimefunHelper 原版
 * {@code InvExtra#swapInventorySlots}）兜底 —— 由 QUICK_MOVE 改来，因为后者在胸槽被占时必被原版
 * {@code quickMove} 的 {@code if (!armorSlot.hasStack())} 跳过；
 * 两者都只在 {@code playerScreenHandler == currentScreenHandler} 时动手；
 * 一次换装后进 {@link #equipCooldownTicks} 冷却等服务端确认，不每 tick 重发。
 * （旧的三步 PICKUP 态机经过**光标**、第①步之后没有任何调用方能继续驱动 ⇒ 已退役。）
 *
 * <p>本组件<b>不放烟花</b>：推进交给调用方（鞘翅控制在滑翔后会自己补，开箱测试走鞘翅律）。
 * 这样不会出现"同 tick 两枚"。
 */
public final class ElytraTakeoff {

    public enum State {
        /** 未启动。 */
        IDLE,
        /** 在水里上浮，等出水。 */
        WATER,
        /** 在地面按住跳键，等离地。 */
        GROUND,
        /** 已离地但胸槽还不是鞘翅（换装包还没被服务端确认，或全身上下没鞘翅）。 */
        AIR_EQUIP,
        /** ★身上/背包/副手都没有鞘翅 —— 什么都不做（绝不空跳）。 */
        NO_ELYTRA,
        /** 已离地、鞘翅已穿，但竖直速度还不是向上的（等一个起跳上升窗口）。 */
        AIR_JUMP,
        /** 已发出 START_FALL_FLYING，正在等服务端把滑翔标志同步回来。 */
        SENT,
        /** 已确认在滑翔（服务端回了标志）。 */
        STARTED,
        /** 超时失败。 */
        FAILED
    }

    // ---- 配置（调用方在 arm() 前设置）----
    /** false = 整个组件不工作。 */
    public boolean enabled = true;
    /** 起飞仰角（MC 约定：负 = 抬头向上）。默认 -45（ElytraFlight.TAKEOFF_PITCH，实跑验证过的值）。 */
    public float pitch = -45f;
    /** 超时（tick）；<= 0 = 不限时（由调用方自己的相位超时负责）。 */
    public int maxTicks = 0;
    /** 一次换装包之后等服务端确认的冷却（tick）。 */
    public int equipCooldownTicks = 10;
    /** ★2026-10-08：手法①（手持"使用物品"包）连试几次仍没换上 → 退手法②（SWAP）。 */
    /** ★2.6.33 乙（用户裁定"甲乙"）：3 → <b>1</b> —— 原本 {@code 3 × equipCooldownTicks(10)} = 30 tick
     *  空转才轮到手法②（现场 16:17:28→29 实测 1 秒"胸甲槽还不是鞘翅→等换装生效"）。
     *  手法①若当 tick 成功，{@code getEquippedStack(CHEST)} 立即可见 → 起飞判据当 tick 通过；
     *  若当 tick 没成，10 tick 冷却后立刻转手法② SWAP（本地当 tick 生效）→ 最坏 10 tick。 */
    private static final int EQUIP_USE_TRIES = 1;
    /** ★2026-10-08：手法①已经连试了几次（换上鞘翅或 arm() 时清零）。 */
    private int equipUseTries = 0;

    // ---- 运行时 ----
    private boolean armed = false;
    private State state = State.IDLE;
    private int ticks = 0;
    private int equipCooldown = 0;
    /** 跳键是不是"我们按下的"（只还原我们自己按的，不动玩家自己按的键）。 */
    private boolean jumpHeld = false;
    private boolean started = false;
    private String failReason = "";
    private boolean loggedNoElytra = false;
    /** 上一次发 START 的 {@code player.age}（做重试冷却，防 AC 判 "too frequent"）。
     *  初值给 -1000 而**不是** {@code Integer.MIN_VALUE} —— 后者参与减法会溢出成负数
     *  （2.1.8 的 `lastFireworkTick` 就是被这个坑埋过一次）。 */
    private int lastStartAge = -1000;
    /** 本次起飞发了几次 START（日志用）。 */
    private int startAttempts = 0;
    /** 两次 START 之间的最小间隔（tick）。 */
    private static final int START_RETRY_COOLDOWN = 10;
    /**
     * ★2026-10-27：地面连续按跳多少 tick 仍没离地（被头顶古城结构挡住）就**强制发 START** 兜底。
     * 正常起飞只会在 GROUND 分支待 1 tick（下一 tick 就离地进空中分支），所以 4 tick 阈值
     * 不会误伤正常起飞；只有"按跳键跳不起来"的卡死场景才会触发。
     */
    private static final int GROUND_FORCE_START_TICKS = 4;
    // ================= ★2.3.91（用户 2026-09-28："全部修改"）：静默分支补日志 + 水面起飞能出水 =================
    /**
     * 上一 tick 是不是"人在水里"。用户拿到的 2.3.65 现场（16:09~18:45 那局）：
     * 10 次地表起飞全部 `起飞失败（200 tick 未张开鞘翅）`，而这 10 次里
     * **一次 START 都没发过**（`已发 START_FALL_FLYING` 只出现在城内箱间起飞与 8 次成功起飞里），
     * 探针全程 `滑翔=false … onGround=false`、人贴水面上下 1.2 格。
     * 原因是本类的 5 条分支**全都不打日志**（未上膛 / 水 / 胸槽不是鞘翅 / 10 tick 冷却 / 网络未就绪），
     * 而且水面上永远凑不出"离地 + vy&gt;0 + 不在水里"同一 tick ⇒ 死锁到看门狗报错。
     * 现在：①每条分支都打日志（限流）；②刚出水那一 tick 直接给一次 START 机会（照抄
     * {@code ElytraFlight} 的水面起飞条件 `!tookOff && !p.isTouchingWater()`）。
     */
    private boolean wasInWater = false;
    /** ① 水面/静默分支的日志限流（每 40 tick 一行）。 */
    private int waterLogCd = 0;
    /** ② "刚出水"这张门票只给一次（避免在空中反复满足条件刷 START）。 */
    private boolean justLeftWaterTicket = false;
    /** 静默分支（未上膛 / 胸槽不是鞘翅 / 网络未就绪）的日志限流。 */
    private int silentLogCd = 0;
    /** ★2026-10-27：地面连续按跳的 tick 计数（离开地面即清零，避免误触强制兜底）。 */
    private int groundJumpTicks = 0;
    /**
     * ★2.6.249（用户 2026-11-04 裁定"乙"）：**这一次起跳是否已经发过 START。**
     *
     * <p>为什么要有它：原版语义是"跳起来之后在空中再按一次空格" —— **一次跳跃只张一次**。
     * 旧代码用 `player.age - lastStartAge >= 10` 当节流（防 AC 判 too frequent），但 `player.age`
     * 是**玩家实体的存活拍数**：角色被重建（传送/换维度/重生）时它归零，而 `lastStartAge` 留着旧值
     * → 差值变负数 → 永远"还没到时间" → 不发 START、不打日志、原地跳 140 tick，
     * 最后被看门狗判"无法起飞"（2026-11-04 20:35 实跑：20:28 与 20:31 各归零一次）。
     * 改成状态位后与"年龄/时间"彻底解耦：落地那一拍复位，一次起跳最多发一次。
     */
    private boolean sentThisJump = false;
    /** 上一拍是否在地面（用于检测"落地"这个沿，复位 sentThisJump）。 */
    private boolean wasOnGround = false;
    /**
     * ★2.6.175：已经在空中、却连续多少拍没抓到「vy &gt; 0」。
     *
     * <p>为什么需要：216 次成功起飞的样本里 **216/216 都是 `onGround=false vy=0.33`**
     * （跳起第一拍）—— 说明本组件只认「那一拍」。而落地后/被服务端退回后，
     * 客户端可能再也采不到那一拍（2026-10-27 的 8 次失败就是这样：落地那拍是
     * `onGround=true vy=-1.457`，之后 140 tick 全是 `glide=false` 且没有任何上升采样）。
     * 原版「跳起来后在空中再按一次空格」本来就是任意 vy 都能张鞘翅的；这里补一个兜底：
     * 空中连续 {@value #AIR_FALLBACK_START_TICKS} 拍没见到上升，就按同一套
     * pre/post jump 位序列直接发 START。
     */
    private int airTicksNoRise = 0;
    /** ★2.6.175：空中连续多少拍没上升就改用「空中直接发 START」的兜底。 */
    private static final int AIR_FALLBACK_START_TICKS = 3;

    private static final String TAG = "[起飞]";

    /** 启动一次起飞（模块开启时 / 每个航段起飞前调用）。可重复调用：已在跑就不重置。 */
    public void arm() {
        if (armed) return;
        armed = true;
        state = State.IDLE;
        ticks = 0;
        started = false;
        startAttempts = 0;
        failReason = "";
        loggedNoElytra = false;
        equipUseTries = 0;        // ★2026-10-08：新一轮起飞，手法①的试次清零
        // ★2.3.91：水面/静默分支的状态也随新一轮起飞复位（否则上一轮的"刚出水门票"会漏到下一轮）。
        wasInWater = false;
        justLeftWaterTicket = false;
        waterLogCd = 0;
        silentLogCd = 0;
        groundJumpTicks = 0;      // ★2.6.175
        airTicksNoRise = 0;       // ★2.6.175
        sentThisJump = false;     // ★2.6.249：新一轮起飞，允许发一次
        wasOnGround = false;      // ★2.6.249
    }

    /** 停机：松开我们自己按下的跳键，复位状态（已张开鞘翅的事实保留在 {@link #hasStarted()}）。 */
    public void disarm(ClientPlayerEntity player) {
        armed = false;
        releaseJump();
    }

    /**
     * ★2.6.88（用户 2026-10-19「改」）：<b>滑翔建立后要不要一直按住跳键</b>。
     *
     * <p><b>默认 false = 保持 2.6.87 的原行为</b>（滑翔一建立就 {@code releaseJump()}）。
     * 只有「出城顺竖井垂直上升」把它置成 true —— 见 {@link #keepGlide}。
     *
     * <p><b>为什么出城上升要开着</b>（2026-10-18 12 小时日志，25 次竖井上升里 19 次卡住，最长 2511 秒）：
     * 原版规则是<b>玩家松开跳键、鞘翅就收起</b>。所以 {@link #tick()} 里
     * 「已经在滑翔 → 起飞完成」那一支原本会 {@code releaseJump()} —— 滑翔刚建立就被自己关了。
     * 服务端随之收回鞘翅 → <b>火箭的加速只在滑翔时生效（{@code FireworkRocketEntity.tick} 里
     * {@code if (shooter.isGliding())}），鞘翅一收烟花立刻失效</b> → 人掉下去 →
     * 上层 {@code armTakeoff()} 重新上膛（而 {@link #arm()} 会把 {@code startAttempts} 清零，
     * 所以日志里 339 次重试**全都打「第 1 次」**）→ 再起飞 → 再被关 → 无限循环烧 42 分钟烟花。
     *
     * <p>取证：井里卡住时的日志逐拍是
     * {@code 起飞 pos=86.4 → 滑翔=true（1 拍）→ 滑翔=false → 位置回落 → 再起飞}，
     * 期间「顺竖井上升中」同一行 y 重复 4 次、烟花从 416 一路烧到 408。
     *
     * <p><b>为什么必须在本拍内按住</b>：松一拍的间隔就够了 —— 本组件自己的历史注释写着
     * 「START 后第 1 tick 滑翔=true、<b>第 2 tick 就被打回 false</b>」。
     * 所以不能只在上一层每 tick 补按（晚一拍），必须让 {@link #tick()} 那一支自己改成按住。
     */
    public boolean holdGlideAfterStart = false;

    /**
     * ★2.6.88：<b>停机但把跳键按住</b>（出城上升段专用）。
     *
     * <p>{@link #disarm} 是「停机 + 松开跳键」；出城竖井上升要的是「停机 + <b>一直按住</b>」——
     * 上层每 tick 调一次，和 {@link #tick()} 里的 {@code holdGlideAfterStart} 一起保证
     * 移动包发出去时 jump 位恒为 true，服务端不会收鞘翅。
     */
    public void keepGlide(ClientPlayerEntity player) {
        armed = false;
        if (holdGlideAfterStart) pressJump();
    }

    public boolean isArmed() {
        return armed;
    }

    /** 本次起飞是否已经发出过 START（或已经滑翔）。 */
    public boolean hasStarted() {
        return started;
    }

    /** 是否已结束（成功或失败）。 */
    public boolean finished() {
        return state == State.STARTED || state == State.FAILED;
    }

    public State state() {
        return state;
    }

    public String failReason() {
        return failReason;
    }

    /**
     * 每 tick 调一次（越快越好：要赶在玩家 tick 读输入之前按键，用 {@code TickEvent.Pre}）。
     *
     * @return 本 tick 结束后的状态
     */
    public State tick(ClientPlayerEntity player) {
        if (!armed || !enabled || player == null || mc.options == null) {
            // ★2.3.91：这里原来是**完全静默**的（未上膛/未启用就什么都不做、也不打日志），
            //   现场表现为"模块在 TAKEOFF 相位干等 200 tick 却一行日志都没有"。现在限流说明。
            if (silentLogCd <= 0) {
                silentLogCd = 40;
                System.out.println(TAG + " 本 tick 不起飞：armed=" + armed + " enabled=" + enabled
                    + "（调用方应先 armTakeoff()；这条日志每 40 tick 一行）");
            } else {
                silentLogCd--;
            }
            return state;
        }
        if (equipCooldown > 0) equipCooldown--;

        // 已经在滑翔 → 起飞完成（无论是我们发的 START 还是玩家自己张的）
        if (player.isGliding()) {
            // ★2.6.88：出城竖井上升时**按住不放**（默认 false = 保持 2.6.87 原行为）。
            //   松开跳键服务端就收鞘翅，火箭随之失效（加速只在 isGliding() 时生效），
            //   于是"滑翔 1 拍→ 掉下去 → 再起飞"无限循环。详见 holdGlideAfterStart 字段注释。
            if (holdGlideAfterStart) pressJump(); else releaseJump();
            started = true;
            state = State.STARTED;
            armed = false;
            return state;
        }

        if (maxTicks > 0 && ++ticks > maxTicks) {
            releaseJump();
            failReason = "起飞超时（" + maxTicks + " tick 未张开鞘翅）";
            state = State.FAILED;
            armed = false;
            return state;
        }

        // ⓪ ★2026-09-24：身上/背包/副手**没有鞘翅** → 什么都不做（连跳键都不按）。
        //   实测（latest.log 10:54:29~10:54:39）：胸槽是 netherite_chestplate、全身没有鞘翅时，
        //   本组件仍每 tick 按跳键 → 玩家原地跳个不停（用户报"鞘翅控制一打开还是原地跳"）。
        if (!hasElytra(player)) {
            releaseJump();
            if (!loggedNoElytra) {
                loggedNoElytra = true;
                System.out.println(TAG + " 身上/背包/副手都没有鞘翅 → 不自动起飞（把鞘翅放进背包）");
            }
            state = State.NO_ELYTRA;
            return state;
        }

        // ① 水里：只按跳键上浮。服务端必拒水中的 START_FALL_FLYING，出水前什么都不发。
        //   ★2.3.91：这里原来一行日志都没有 —— 现场（2.3.65 那局 17:59/18:00/18:02/18:05/18:14
        //   五次失败）就是人被卡在水面：本分支每 tick 只按跳（人上下浮动 1.2 格），
        //   永远不发 START、也永远不出声，最后被 200 tick 看门狗打成"起飞失败"。
        //   现在：①限流打日志；②离开水的那一 tick 给一张"立刻发 START"的门票。
        if (player.isTouchingWater()) {
            wasInWater = true;
            player.setPitch(pitch);
            pressJump();
            if (waterLogCd <= 0) {
                waterLogCd = 40;
                System.out.println(TAG + " 仍在水中（isTouchingWater=true，y="
                    + String.format("%.1f", player.getY()) + "）→ 只按跳跃键上浮，出水后才发 START"
                    + "（服务端必拒水中的 START_FALL_FLYING）；这就是「只跳跃不起飞」的那条分支");
            } else {
                waterLogCd--;
            }
            state = State.WATER;
            return state;
        }
        waterLogCd = 0;
        if (wasInWater) {          // ★2.3.91②：刚从水里出来 ⇒ 给一次立刻 START 的机会（vy 可能仍 ≤0）
            wasInWater = false;
            justLeftWaterTicket = true;
        }

        // ★2.6.237（⑤ 古城内起飞频繁失效）：**两个兜底计数器一律"从本次上膛开始累计"，谁都不许把对方清零。**
        //   现场（2026-11-02 19:41:25–19:43:55，同一目标连续 22 次「无法起飞（140 tick 未进入滑翔）」，
        //   期间 FlyLog 全是原地跳、`[起飞]` 一条日志都没有）：人在**头顶被方块压住**的落地格里按跳，
        //   跳起来被顶棚压回、下一拍又落地 —— 旧代码在这里每拍清零 groundJumpTicks，下面地面分支里又每拍
        //   清零 airTicksNoRise ⇒ 兜底A（地面连按跳 4 拍）和兜底B（空中连续 3 拍没上升）**永远都凑不满**，
        //   两个 START 兜底同时失效、且一条日志都不打，只剩原地跳。
        //   改成累计后这个"互相清零"的死角不存在：只要跳不起来，4 拍内一定发一次 START（并且打日志）。
        //   （arm() 每次起飞都会把这两个计数清零，所以不会跨航段累积。）

        // ★2.6.249（乙 · 一次起跳只发一次）：**落地那一拍复位**（检测"落地"这个沿）。
        //   原来这里靠 `player.age - lastStartAge` 当节流阀；换成状态位后与时间/年龄彻底解耦，
        //   角色被重建（传送/重生/换维度导致 age 归零）也不会再锁死（见字段 sentThisJump 的注释）。
        boolean onGroundNow = player.isOnGround();
        if (onGroundNow && !wasOnGround) sentThisJump = false;
        wasOnGround = onGroundNow;

        // ② 地面：按住跳键离地，同时先把鞘翅换上（免得离地首帧胸槽还不是鞘翅，白等一轮）
        if (player.isOnGround()) {
            player.setPitch(pitch);
            pressJump();
            ensureElytra(player);
            groundJumpTicks++;
            // ★2.6.237（⑤）：这里**不再清零** airTicksNoRise —— 落地不该把"空中没上升"的累计抹掉，
            //   否则"地面1拍/空中2拍"的抖动会让兜底B永远达不到 3 拍（见上方长注释）。
            // ★2026-10-27：城内落地后重起飞，常遇头顶被古城结构挡住、按跳键跳不起来（vy 永远 ≤0）
            // → 永远卡在 GROUND 分支只按跳、到不了「vy>0 才发 START」那一行 → 表现「一直跳不张鞘翅」。
            // 兜底：已穿鞘翅、且连续按跳 N tick 仍没离地 ⇒ 直接发 START。
            // （jump 位此刻已被 pressJump 置 true，服务端按「正在跳」判合法；原版 1×2 空间穿鞘翅右键同理可飞。）
            if (player.getEquippedStack(EquipmentSlot.CHEST).isOf(Items.ELYTRA)
                    && groundJumpTicks >= GROUND_FORCE_START_TICKS
                    && !sentThisJump) {   // ★2.6.249：这一次起跳还没发过
                if (!takeoffHeadroomClear(player)) {
                    if (groundJumpTicks == GROUND_FORCE_START_TICKS) {
                        BlockPos blocker = firstTakeoffBlocker(player);
                        System.out.println(TAG + " 地面强制 START 已阻止：头顶起飞净空不足"
                            + (blocker == null ? "" : "，首个阻挡方块 " + blocker.getX() + ","
                                + blocker.getY() + "," + blocker.getZ()
                                + "=" + mc.world.getBlockState(blocker).getBlock())
                            + " [pos=(" + String.format("%.1f,%.1f,%.1f",
                                player.getX(), player.getY(), player.getZ()) + ")]"
                            + "；继续等待净空，绝不对着顶棚发 START");
                    }
                    state = State.GROUND;
                    return state;
                }
                groundJumpTicks = 0;
                sentThisJump = true;      // ★2.6.249：发过就不再重复，等下一次落地
                if (mc.getNetworkHandler() != null) {
                    sendPlayerInputJump(player, false);   // ① pre
                    mc.getNetworkHandler().sendPacket(
                        new ClientCommandC2SPacket(player, ClientCommandC2SPacket.Mode.START_FALL_FLYING));
                    sendPlayerInputJump(player, true);    // ② post
                    fireInitialFirework(player);
                    lastStartAge = player.age;
                    startAttempts++;
                    started = true;
                    System.out.println(TAG + " 已在地面连按跳 " + GROUND_FORCE_START_TICKS
                        + " tick 仍没离地（可能被头顶方块挡住）→ 直接发 START（jump 位已 true）"
                        + " [pos=(" + String.format("%.1f,%.1f,%.1f", player.getX(), player.getY(), player.getZ()) + ")]");
                }
                state = State.SENT;
                return state;
            }
            state = State.GROUND;
            return state;
        }

        // ③ 空中：松开跳键，确保鞘翅（这一步是兜底，正常已在 ② 换好）
        releaseJump();
        player.setPitch(pitch);
        boolean hasElytra = ensureElytra(player);

        // 必须等服务端确认胸甲槽是鞘翅 —— 这是 ElytraFlight :725-730 的实跑结论
        if (!player.getEquippedStack(EquipmentSlot.CHEST).isOf(Items.ELYTRA)) {
            if (!hasElytra && !loggedNoElytra) {
                loggedNoElytra = true;
                System.out.println(TAG + " 身上/背包都没有鞘翅 → 无法起飞");
            }
            // ★2.3.91：原来这里**静默** return（胸槽不是鞘翅、但背包里有鞘翅时一行日志都没有），
            //   现场就是"只跳不发 START、日志空白"。现在限流说明"在等换装/换装被拒"。
            if (silentLogCd <= 0) {
                silentLogCd = 40;
                System.out.println(TAG + " 胸甲槽还不是鞘翅（当前="
                    + player.getEquippedStack(EquipmentSlot.CHEST).getItem()
                    + "，背包里有鞘翅=" + hasElytra + "）→ 等换装生效后再发 START"
                    + "（换装包被容器界面/断线拒绝时会一直停在这里；这条日志每 40 tick 一行）");
            } else {
                silentLogCd--;
            }
            state = State.AIR_EQUIP;
            return state;
        }

        if (sentThisJump) {
            state = State.SENT;      // ★2.6.249：这一次起跳已经发过了，不重复发；落地后自动复位
            return state;
        }

        // 只在「正在向上跳」时发 START：vy<=0（落地缓冲/下坠）绝不发。
        // ★2.3.91②：刚从水里出来那一 tick 例外 —— 浮出水面时 vy 常常刚好 ≤0，
        //   旧代码因此永远错过那一 tick（水面起飞的死锁之一）；照抄 ElytraFlight 的水面起飞条件。
        // ★2.6.175：再加一道兜底 —— 空中连续 AIR_FALLBACK_START_TICKS 拍都没抓到上升，
        //   就按原版「空中按空格张鞘翅」的语义直接发（成功样本 216/216 都卡在 vy=0.33 那一拍，
        //   一旦落地后采不到那一拍就永远发不出去；见字段 airTicksNoRise 的注释）。
        boolean risingNow = player.getVelocity().y > 0.0;
        airTicksNoRise = risingNow ? 0 : (airTicksNoRise + 1);
        if (risingNow || justLeftWaterTicket || airTicksNoRise >= AIR_FALLBACK_START_TICKS) {
            justLeftWaterTicket = false;

            // ★★2026-09-24 修"一个劲跳就是张不开鞘翅"：这里原来少了 SFH 的两发 PlayerInput 包。
            //   实测（latest.log 10:42:19~10:42:39）：裸发 START 15 次、每次胸槽都是 elytra，
            //   但 START 后第 1 tick 滑翔=true、**第 2 tick 就被打回 false**，服务端每 tick 位置/速度校正
            //   （Δ=(0.00,-0.57,0.00)、v=(0.000,0.248,0.000)）→ 人一直原地跳。
            //   根因：1.21.2+ 服务端/AC 判"这次张鞘翅是不是一次合法跳跃"看的是 PlayerInputC2SPacket 的
            //   jump 位（不是速度、不是按键状态）。裸发 START 时输入序列里没有"正在跳"的 jump → 判非法。
            //   照抄 SFH `MovExtra.sendPacketsForPreStartFallFlying/PostStartFallFlying`（:122-140）：
            //     ① 发 START 前先把 jump 压成 false；② 发完 START 再把 jump 打回 true。
            if (!sentThisJump) {   // ★2.6.249（乙）：一次起跳只发一次，不再按时间节流
                if (mc.getNetworkHandler() != null) {
                    sendPlayerInputJump(player, false);   // ① pre
                    mc.getNetworkHandler().sendPacket(
                        new ClientCommandC2SPacket(player, ClientCommandC2SPacket.Mode.START_FALL_FLYING));
                    sendPlayerInputJump(player, true);    // ② post
                    // ★参考实现在发 START 的同一 tick 补一枚初始烟花（ElytraFlight :749-750、
                    //   AutoVaultRunner :4074-4084）：让服务端看到的是一个"正在被火箭推着上升"的鞘翅玩家。
                    fireInitialFirework(player);
                    lastStartAge = player.age;
                    startAttempts++;
                    started = true;
                    sentThisJump = true;   // ★2.6.249：这一次起跳已发，落地后再允许下一次
                    System.out.println(TAG + " 已发 START_FALL_FLYING（第 " + startAttempts + " 次，跳跃上升中，胸槽="
                        + player.getEquippedStack(EquipmentSlot.CHEST).getItem().toString()
                        + "，已按 SFH 补 pre/post PlayerInput + 初始烟花）"
                        // ★2.3.14 探针：和自动宝库那条打印同样的快照，便于逐项对照（用户："增加日志"）
                        + " [快照 age=" + player.age
                        + " isGliding=" + player.isGliding()
                        + " onGround=" + player.isOnGround()
                        + " vy=" + String.format("%.3f", player.getVelocity().y)
                        + " pos=(" + String.format("%.1f,%.1f,%.1f", player.getX(), player.getY(), player.getZ()) + ")]"
                        + "，等服务端回滑翔标志");
                } else if (silentLogCd <= 0) {
                    // ★2.3.91：网络未就绪时旧代码**静默跳过**整个发 START 块，却仍把 state 置成 SENT
                    //   ⇒ 现场"每 tick 都在尝试、日志里一条 START 都没有"。现在把它说出来。
                    silentLogCd = 40;
                    System.out.println(TAG + " 网络未就绪（getNetworkHandler()==null）→ 本 tick 不发 START"
                        + "（这条日志每 40 tick 一行；ViaFabricPlus/断线场景会出现）");
                } else {
                    silentLogCd--;
                }
            }
            // ★2026-09-24：**不再**本地 player.startGliding()，也不再"发完就宣布成功"。
            //   参考实现（ElytraFlight/AutoVaultRunner）都不自称滑翔 —— 服务端接受后会把滑翔标志
            //   同步回来；本地抢先置位只会造成"客户端以为在滑翔、服务端不认"的闪断
            //   （旧 tryStartFallFlying 就多写了这一句）。所以这里 armed **保持 true**，
            //   下一 tick 由开头的 `player.isGliding()` 判定真正成功。
            state = State.SENT;
            return state;
        }

        state = State.AIR_JUMP;
        return state;
    }

    // ================= 内部 =================

    /**
     * 发一发 {@code PlayerInputC2SPacket}，只改 jump 位，其余字段沿用上一次发出去的值。
     *
     * <p>这是 SFH {@code PlayerInputUtils.Input.sendPlayerInputPacket()} 的等价物（本工程
     * {@code impl/v1215/McApiImpl.sendSneak} 里已有同样的写法，直接照用那套字段与
     * {@code lastPlayerInput} 记账，避免自己算"上一发发的是什么"）。
     */
    private void sendPlayerInputJump(ClientPlayerEntity p, boolean jump) {
        if (p == null || mc.getNetworkHandler() == null) return;
        net.minecraft.util.PlayerInput cur = p.getLastPlayerInput();
        if (cur.jump() == jump) return;   // 与 SFH 一样：值没变就不白发
        net.minecraft.util.PlayerInput next = new net.minecraft.util.PlayerInput(
            cur.forward(), cur.backward(), cur.left(), cur.right(), jump, cur.sneak(), cur.sprint());
        mc.getNetworkHandler().sendPacket(
            new net.minecraft.network.packet.c2s.play.PlayerInputC2SPacket(next));
        p.lastPlayerInput = next;         // 本地记账，保证后续比较/原版补发都以它为准
    }

    /**
     * 发 START 的同一 tick 补一枚初始烟花（照抄 {@code ElytraFlight.takeoff} :749-750 与
     * {@code AutoVaultRunner} :4074-4084）。手上/快捷栏都没有烟花就什么都不做。
     * 用后台发包（{@link FireworkUse#sendSequencedPacket}），不转视角。
     */
    private void fireInitialFirework(ClientPlayerEntity p) {
        if (FireworkUse.hasOwnedFireworkEntity()) return;    // 已经有一枚在烧，别浪费
        Hand hand = null;
        if (p.getStackInHand(Hand.MAIN_HAND).isOf(Items.FIREWORK_ROCKET)) {
            hand = Hand.MAIN_HAND;
        } else if (p.getStackInHand(Hand.OFF_HAND).isOf(Items.FIREWORK_ROCKET)) {
            hand = Hand.OFF_HAND;
        } else {
            // ★2.6.177（用户 2026-10-28："当补给完后有概率将烟花放在背包，导致进入古城后无法起飞"）：
            //   原来只扫快捷栏 0..8，补给把烟花塞进主背包(9..35)时这里 `found < 0` 直接 return ——，
            //   起飞那一拍一发烟花都没有，服务端不认"被火箭推着上升的鞘翅玩家"，起不来。
            //   现在交给 SlotUtil.ensureHolding：快捷栏 / 主背包 / 副手都能换到主手（正在进食时不动手）。
            try {
                if (fuyi.modid.supply.SlotUtil.isEating(p)) return;   // 进食最高优先：不用换手
            } catch (Throwable ignored) {
            }
            if (!fuyi.modid.supply.SlotUtil.ensureHolding(net.minecraft.client.MinecraftClient.getInstance(),
                    p, Items.FIREWORK_ROCKET)) {
                // 换手是网络事务：这一拍没换到手就先不发（下一拍再试），但也别把"没有烟花"当默认
                if (!p.getMainHandStack().isOf(Items.FIREWORK_ROCKET)) return;
            }
            final Hand h = Hand.MAIN_HAND;
            FireworkUse.sendSequencedPacket(
                id -> new net.minecraft.network.packet.c2s.play.PlayerInteractItemC2SPacket(h, id, p.getYaw(), p.getPitch()));
            return;
        }
        final Hand h = hand;
        FireworkUse.sendSequencedPacket(
            id -> new net.minecraft.network.packet.c2s.play.PlayerInteractItemC2SPacket(h, id, p.getYaw(), p.getPitch()));
    }

    /** 玩家身上（胸槽/背包/副手/手上光标）有没有鞘翅 —— 模块用它决定"要不要自动重起飞"。 */
    public static boolean hasElytra(ClientPlayerEntity p) {
        if (p == null) return false;
        if (p.getEquippedStack(EquipmentSlot.CHEST).isOf(Items.ELYTRA)) return true;
        var inv = p.getInventory();
        for (int i = 0; i <= 35; i++) {
            if (inv.getStack(i).isOf(Items.ELYTRA)) return true;
        }
        if (inv.getStack(40).isOf(Items.ELYTRA)) return true;
        // 光标（换装进行中）里也算，避免"刚换到一半被判定没有鞘翅"
        return p.currentScreenHandler != null
            && p.currentScreenHandler.getCursorStack().isOf(Items.ELYTRA);
    }

    private void pressJump() {
        if (mc.options == null) return;
        mc.options.jumpKey.setPressed(true);
        jumpHeld = true;
    }

    /** 地面强制 START 前至少要求碰撞箱上方 1.01 格无方块。 */
    private boolean takeoffHeadroomClear(ClientPlayerEntity player) {
        return mc.world != null
            && mc.world.isSpaceEmpty(player.getBoundingBox().offset(0.0, 1.01, 0.0));
    }

    /** 找出碰撞箱正上方第一层阻挡格，供日志直接定位顶棚。 */
    private BlockPos firstTakeoffBlocker(ClientPlayerEntity player) {
        if (mc.world == null) return null;
        var box = player.getBoundingBox();
        int minX = (int) Math.floor(box.minX + 1.0E-4);
        int maxX = (int) Math.floor(box.maxX - 1.0E-4);
        int minZ = (int) Math.floor(box.minZ + 1.0E-4);
        int maxZ = (int) Math.floor(box.maxZ - 1.0E-4);
        int baseY = (int) Math.floor(box.maxY + 0.001);
        for (int dy = 0; dy <= 1; dy++) {
            for (int x = minX; x <= maxX; x++) {
                for (int z = minZ; z <= maxZ; z++) {
                    BlockPos at = new BlockPos(x, baseY + dy, z);
                    var state = mc.world.getBlockState(at);
                    if (!state.getCollisionShape(mc.world, at).isEmpty()) return at;
                }
            }
        }
        return null;
    }

    private void releaseJump() {
        if (!jumpHeld || mc.options == null) return;
        mc.options.jumpKey.setPressed(false);
        jumpHeld = false;
    }

    /**
     * 确保胸甲槽是鞘翅；身上/背包/副手都没有鞘翅时返回 false。
     *
     * <p>★2026-10-08（用户原话：「不是手持鞘翅右键一点就换甲了吗？后台使用不也是同理？」，授权"1-5"）：
     * 换甲改走**两条单包、绝不经过光标**的路 ——
     * <ol>
     *   <li>手法① {@link ElytraFlight#equipElytraByUsePacket}：手持鞘翅发"使用物品"包
     *       （1.21.8 实证：`Item.use` → `EquippableComponent.equip`，服务端原子换甲）；</li>
     *   <li>手法② 连试 {@value #EQUIP_USE_TRIES} 次①仍没换上 → {@link ElytraFlight#equipElytraBySwap}
     *       （<b>SWAP 槽交换</b>）。</li>
     * </ol>
     *
     * <p><b>★2.6.33 甲（用户裁定"甲乙"）：手法② 由 QUICK_MOVE 改成 SWAP。</b>
     * 对照 SlimefunHelper 原版 {@code InvExtra#swapInventorySlots(armorSlot=6, target)} —— 原版换甲
     * 一直是 {@code SlotActionType.SWAP}：把 slotId 的物品与<b>快捷栏第 button 格</b>(0..8) 或<b>副手</b>(40)
     * <b>交换</b>，因为是交换，<b>无论胸槽是否被占都必然生效</b>；而 {@code QUICK_MOVE} 走原版
     * {@code PlayerScreenHandler.quickMove} 的装备分支 {@code if (!armorSlot.hasStack())}，槽被占就整段
     * 跳过 —— 那是条死路。另见 <b>乙</b>：{@code EQUIP_USE_TRIES} 由 3 降到 1（30 tick → 最坏 10 tick）。
     *
     * <p><b>★"当 tick 就允许发 START"</b>（乙的另一半）：{@code interactionManager.clickSlot} 先本地执行
     * {@code onSlotClick} 再发包 → SWAP 发出的<b>同一 tick</b>，{@code getEquippedStack(CHEST)} 就已经是
     * 鞘翅 → {@link #tick} 里那句 `必须等服务端确认胸甲槽是鞘翅` 当 tick 即通过 → <b>不需要</b>再等
     * {@code equipCooldown} 轮询（该冷却只管"不要重复发换装包"，不拦 START）。
     *
     * <p>旧的三步 PICKUP 态机（经过光标）已退役 —— 它第①步把鞘翅放上光标后，这里因为"背包里找不到鞘翅"
     * 就再也不调用它，②③ 永远发不出去（现场 2026-10-07 21:45：`胸甲槽还不是鞘翅…背包里有鞘翅=true`
     * → 下一 tick `身上/背包都没有鞘翅 → 无法起飞`，胸槽 2.5 秒没变）。
     *
     * <p><b>注意：即使背包里找不到鞘翅也要调一次手法①</b> —— 旧死锁可能把鞘翅留在**光标**上，
     * ① 会负责把它放回背包（否则会永远在"有鞘翅=true / false"之间反复跳）。
     *
     * <p>返回 true 只代表「有鞘翅（已发起换装或在冷却中等服务端确认）」——真正能不能发 START
     * 由调用处查 {@code getEquippedStack(CHEST)} 决定（那是服务端确认过的状态）。
     */
    private boolean ensureElytra(ClientPlayerEntity player) {
        if (player.getEquippedStack(EquipmentSlot.CHEST).isOf(Items.ELYTRA)) {
            equipUseTries = 0;
            return true;
        }
        var inv = player.getInventory();
        boolean has = false;
        for (int i = 0; i <= 35; i++) {          // 快捷栏 0-8 + 主背包 9-35
            if (inv.getStack(i).isOf(Items.ELYTRA)) { has = true; break; }
        }
        if (!has) has = inv.getStack(40).isOf(Items.ELYTRA);   // 副手
        if (equipCooldown <= 0) {
            if (equipUseTries < EQUIP_USE_TRIES) {
                ElytraFlight.equipElytraByUsePacket(mc);       // ① 手持发包（内部会先把它换到手上）
                equipUseTries++;
            } else {
                // ★2.6.33 甲：手法② 由 QUICK_MOVE 改成 SWAP —— 对照 SlimefunHelper 原版
                //   InvExtra.swapInventorySlots(armorSlot=6, target)：SWAP 是"交换"，**无论胸槽是否被占
                //   都必然生效**；而 QUICK_MOVE 走原版 quickMove 的 `if (!armorSlot.hasStack())`，
                //   槽被占就整段跳过（2026-10-09 16:17 现场：[起飞] 反复打印"胸甲槽还不是鞘翅…等换装生效"）。
                ElytraFlight.equipElytraBySwap(mc);
            }
            equipCooldown = Math.max(1, equipCooldownTicks);
        }
        return has;
    }
}
