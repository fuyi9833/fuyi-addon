package fuyi.modid;

import fuyi.modid.Addon;
import fuyi.modid.compat.IClientWorld;
import fuyi.modid.dynamic.DV;
import meteordevelopment.meteorclient.events.entity.EntityAddedEvent;
import meteordevelopment.meteorclient.events.entity.EntityRemovedEvent;
import meteordevelopment.meteorclient.events.world.TickEvent;
import meteordevelopment.meteorclient.settings.BoolSetting;
import meteordevelopment.meteorclient.settings.DoubleSetting;
import meteordevelopment.meteorclient.settings.IntSetting;
import meteordevelopment.meteorclient.settings.Setting;
import meteordevelopment.meteorclient.settings.SettingGroup;
import meteordevelopment.meteorclient.systems.modules.Module;
import meteordevelopment.orbit.EventHandler;

import net.minecraft.client.network.PendingUpdateManager;
import net.minecraft.entity.Entity;
import net.minecraft.entity.EntityType;
import net.minecraft.entity.LivingEntity;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.entity.projectile.FireballEntity;
import net.minecraft.entity.projectile.FireworkRocketEntity;
import net.minecraft.entity.projectile.PersistentProjectileEntity;
import net.minecraft.entity.projectile.ProjectileEntity;
import net.minecraft.entity.projectile.ShulkerBulletEntity;
import net.minecraft.entity.projectile.SmallFireballEntity;
import net.minecraft.entity.projectile.WindChargeEntity;
import net.minecraft.entity.projectile.thrown.PotionEntity;
import net.minecraft.entity.mob.AbstractSkeletonEntity;
import net.minecraft.entity.mob.CreeperEntity;
import net.minecraft.entity.mob.PillagerEntity;
import net.minecraft.item.BowItem;
import net.minecraft.item.CrossbowItem;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.network.packet.c2s.play.PlayerActionC2SPacket;
import net.minecraft.network.packet.c2s.play.PlayerInteractEntityC2SPacket;
import net.minecraft.network.packet.c2s.play.PlayerInteractItemC2SPacket;
import net.minecraft.network.packet.c2s.play.UpdateSelectedSlotC2SPacket;
import net.minecraft.util.Hand;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.hit.HitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.RaycastContext;

import java.io.IOException;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

import static meteordevelopment.meteorclient.MeteorClient.mc;

/**
 * 自动防御：剑防（风弹/潜影弹）+ 盾防（箭矢/烟花/他人瞄准）。
 *
 * <h2>★2.3.84：为什么以前「总是慢于箭矢」</h2>
 * 旧版盾防只做一件事 —— {@code hitSelf()}：投掷物的碰撞箱<b>已经和玩家碰撞箱相交</b>才举盾。
 * 那时箭已经贴到脸上了，我们发「使用物品」包要再走半个 ping 才到服务端，
 * 服务端那一 tick 早就把命中结算完了 → 盾永远晚一步。
 *
 * <h2>现在怎么算</h2>
 * <ol>
 *   <li><b>弹道预判</b>：每刻对附近每支投掷物按<b>原版逐刻物理</b>往前模拟，
 *       算出「还有几刻会打到玩家」，在 ≤ {@link #leadNeeded()} 刻时就举盾。
 *       箭的原版物理（PersistentProjectileEntity.tick + Entity.applyGravity，getGravity()=0.05）：
 *       <pre>位置 += 速度;  速度 *= 0.99;  速度.y -= 0.05</pre>
 *       位移用的是「本刻开始时的速度」，所以从当前速度开始递推就和服务端一致。</li>
 *   <li><b>ping 补偿</b>：我们发的举盾包要走 ping/2 才到服务端，这段时间里箭在服务端又飞了
 *       {@code ping/100} 刻。所以阈值 = {@code 1 + ceil(pingMs/100) + 额外提前刻数}。</li>
 *   <li><b>拉弓预警</b>：骷髅/掠夺者/玩家拉弓时是<b>看得见</b>的（{@code isUsingItem()} 走追踪数据，
 *       客户端可靠）。原版 {@code BowAttackGoal} 拉满 {@code getItemUseTime() >= 20} 才射，
 *       所以一看到「拉弓且朝向自己」就直接举盾，整整提前约 20 刻（1 秒）—— 这是最稳的一条路。</li>
 * </ol>
 *
 * <h2>日志</h2>
 * 打开「弹道日志」后写 {@code ~/.fuyi/autodefense.log}，每支投掷物从出现到命中逐条记录，
 * 直接量出「骷髅射击 → 被击中」隔了几刻（×50ms），以及我们提前了几刻举盾。
 * 格式：{@code SPAWN / PRED / SHIELD_UP / HIT / MISS / DRAW}。
 *
 * <h2>反作弊（Grim）</h2>
 * 不改写任何速度：只改朝向（合法旋转）+ 发选槽/换手/使用物品/松手这几类 legit 包，不伪造坐标包。
 */
public class AutoDefense extends Module {

    private final SettingGroup sg = settings.getDefaultGroup();
    private final SettingGroup sgPredict = settings.createGroup("弹道预判");

    private final Setting<Boolean> blockWindCharge = sg.add(new BoolSetting.Builder()
        .name("防御风弹")
        .description("用剑击退微风风弹与玩家风弹（BREEZE_WIND_CHARGE / WIND_CHARGE）。")
        .defaultValue(true)
        .build());

    private final Setting<Boolean> blockShulker = sg.add(new BoolSetting.Builder()
        .name("防御潜影弹")
        .description("用剑击退潜影贝射出的潜影弹（ShulkerBulletEntity，会追踪玩家）。")
        .defaultValue(true)
        .build());

    private final Setting<Boolean> blockFireball = sg.add(new BoolSetting.Builder()
        .name("挥剑反击火焰弹")
        .description("★2.3.90 朝来袭火球挥剑把它打回去。原版 PlayerEntity.attack 里："
            + "目标在 REDIRECTABLE_PROJECTILE 标签里（fireball / wind_charge / breeze_wind_charge）时，"
            + "会被 deflect(REDIRECTED) —— 沿着你的视线方向反弹、并把你设为新主人，也就是「打回去」。"
            + "注意：烈焰人的小火球（small_fireball）不在这个标签里，机制上打不回去，模块只会朝向它。")
        .defaultValue(true)
        .build());

    private final Setting<Double> fireballRange = sg.add(new DoubleSetting.Builder()
        .name("火焰弹扫描半径")
        .description("火球从恶魂/烈焰人那边飞过来，距离通常比风弹远，所以单独一个半径（格）。")
        .defaultValue(20.0)
        .min(6.0).max(48.0)
        .sliderMin(6.0).sliderMax(48.0)
        .visible(blockFireball::get)
        .build());

    private final Setting<Boolean> blockPotion = sg.add(new BoolSetting.Builder()
        .name("举盾防御药水")
        .description("★2.3.90 女巫/他人投掷药水飞来时，转向它并举盾。"
            + "⚠️ 说清楚：原版 1.21.8 里 magic / indirect_magic 都在 #bypasses_armor 下，"
            + "而盾的 blocks_attacks 组件按 #bypasses_shield 判定，所以盾**减少不了药水伤害、也挡不住状态效果**。"
            + "这一项只做「面向来袭方向举盾」，真正有效的是下面的「躲避药水溅射」。")
        .defaultValue(true)
        .build());

    private final Setting<Boolean> dodgePotion = sg.add(new BoolSetting.Builder()
        .name("躲避药水溅射")
        .description("★2.3.90 预测药水落点，用**真实移动键**走出溅射范围"
            + "（原版溅射半径 4 格：expand(4,2,4)）。只按键、不注入任何速度、不发任何伪造包，完全合法。")
        .defaultValue(true)
        .build());

    private final Setting<Double> potionSplashRadius = sg.add(new DoubleSetting.Builder()
        .name("药水溅射半径")
        .description("原版 SplashPotionEntity 的影响范围是 expand(4.0, 2.0, 4.0)，即水平 4 格。留点余量。")
        .defaultValue(4.5)
        .min(2.0).max(8.0)
        .sliderMin(2.0).sliderMax(8.0)
        .visible(dodgePotion::get)
        .build());

    private final Setting<Boolean> blockArrow = sg.add(new BoolSetting.Builder()
        .name("防御箭矢")
        .description("用盾格挡箭矢与光谱箭（含药水箭），排除你自己射出的。需持有盾。")
        .defaultValue(true)
        .build());

    private final Setting<Boolean> blockFirework = sg.add(new BoolSetting.Builder()
        .name("防御烟花")
        .description("用盾格挡他人用烟花射来的实体烟花（FireworkRocketEntity），排除你自己的鞘翅助推烟花。需持有盾。")
        .defaultValue(true)
        .build());

    // ================= 弹道预判（★2.3.84 新增，修「慢于箭矢」） =================

    private final Setting<Boolean> predict = sgPredict.add(new BoolSetting.Builder()
        .name("弹道预判举盾")
        .description("按原版逐刻物理模拟来袭投掷物，算出「还有几刻打到身上」，提前举盾。"
            + "关掉就退回旧行为（碰撞箱已经相交才举盾，必然晚一步）。")
        .defaultValue(true)
        .build());

    private final Setting<Double> predictRadius = sgPredict.add(new DoubleSetting.Builder()
        .name("预判扫描半径")
        .description("每刻扫描这个半径内的投掷物并做弹道模拟（格）。箭速约 1.6~3 格/刻，24 格≈8~15 刻提前量。")
        .defaultValue(24.0)
        .min(6.0).max(48.0)
        .sliderMin(6.0).sliderMax(48.0)
        .visible(predict::get)
        .build());

    private final Setting<Integer> maxPredictTicks = sgPredict.add(new IntSetting.Builder()
        .name("最多预判刻数")
        .description("单支投掷物最多向前模拟多少刻（格数上限）。箭 3 格/刻 × 20 刻 = 60 格。")
        .defaultValue(24)
        .min(4).max(60)
        .sliderMin(4).sliderMax(60)
        .visible(predict::get)
        .build());

    private final Setting<Integer> leadTicks = sgPredict.add(new IntSetting.Builder()
        .name("额外提前刻数")
        .description("在「1 刻 + ping 补偿」之外再多提前几刻举盾，给服务端处理留余量。")
        .defaultValue(2)
        .min(0).max(15)
        .sliderMin(0).sliderMax(15)
        .visible(predict::get)
        .build());

    private final Setting<Boolean> pingComp = sgPredict.add(new BoolSetting.Builder()
        .name("ping 自动补偿")
        .description("我们发的举盾包要走 ping/2 才到服务端，同时箭在服务端又飞了 ping/100 刻；"
            + "勾选后用玩家列表里的延迟自动加进提前量。")
        .defaultValue(true)
        .visible(predict::get)
        .build());

    private final Setting<Boolean> blockMobDraw = sgPredict.add(new BoolSetting.Builder()
        .name("拉弓预警（生物）")
        .description("骷髅/掠夺者等拉弓或举弩且朝向自己时就举盾。原版拉满 20 刻（1 秒）才射，"
            + "这是最早、最稳的提前量。")
        .defaultValue(true)
        .build());

    private final Setting<Double> mobAimRange = sgPredict.add(new DoubleSetting.Builder()
        .name("生物预警距离")
        .description("拉弓预警的扫描距离（格）。")
        .defaultValue(28.0)
        .min(6.0).max(64.0)
        .sliderMin(6.0).sliderMax(64.0)
        .visible(blockMobDraw::get)
        .build());

    private final Setting<Boolean> requireLos = sg.add(new BoolSetting.Builder()
        .name("需要视线（不防御隔墙目标）")
        .description("★2.3.91 对「拉弓预警」和「爬行者防御」做视线检测（玩家眼睛→目标眼睛的方块射线）："
            + "中间有方块挡着就当作没有威胁。隔墙的骷髅/爬行者不会再骗你举盾。"
            + "箭矢类的弹道预判不受影响（箭本来就飞不过墙）。")
        .defaultValue(true)
        .build());

    private final Setting<Boolean> blockCreeper = sg.add(new BoolSetting.Builder()
        .name("防御引爆爬行者")
        .description("★2.3.91 爬行者一旦进入引爆状态就举盾对着它，并且**优先级最高**"
            + "（同时有骷髅射箭/其他来袭时，先挡爬行者）。"
            + "原版 CreeperEntity.getFuseSpeed()>0 就是引爆中（走追踪数据，客户端可靠），"
            + "fuseTime=30 刻 → 最多 1.5 秒就炸；盾能挡爆炸伤害（explosion 不在 #bypasses_shield 里）。")
        .defaultValue(true)
        .build());

    private final Setting<Double> creeperRange = sg.add(new DoubleSetting.Builder()
        .name("爬行者检测距离")
        .description("引爆爬行者的检测半径（格）。爬行者贴到 3 格内才开始引爆，取 6~10 足够。")
        .defaultValue(8.0)
        .min(3.0).max(16.0)
        .sliderMin(3.0).sliderMax(16.0)
        .visible(blockCreeper::get)
        .build());

    private final Setting<Boolean> blockAim = sg.add(new BoolSetting.Builder()
        .name("瞄准预判举盾（玩家）")
        .description("检测到其他玩家拉弓或已装填的弩且视线指向你时立即举盾——箭尚未射出就先挡。需持有盾。")
        .defaultValue(true)
        .build());

    private final Setting<Double> aimRange = sg.add(new DoubleSetting.Builder()
        .name("玩家瞄准检测距离")
        .description("预判举盾时，扫描「玩家拉弓/装填弩瞄准你」的距离上限（格）。")
        .defaultValue(36.0)
        .min(8.0).max(64.0)
        .sliderMin(8.0).sliderMax(64.0)
        .build());

    private final Setting<Double> range = sg.add(new DoubleSetting.Builder()
        .name("剑防扫描半径")
        .description("风弹/潜影弹（剑防）的近距离扫描半径（格）。")
        .defaultValue(12.0)
        .min(4.0).max(32.0)
        .sliderMin(4.0).sliderMax(32.0)
        .build());

    private final Setting<Integer> graceTicks = sg.add(new IntSetting.Builder()
        .name("收盾延迟")
        .description("最近一次盾类威胁消失后，再过多少刻才收盾并还原（避免弹体擦肩而过就立刻收盾）。")
        .defaultValue(8)
        .min(0).max(40)
        .sliderMin(0).sliderMax(40)
        .build());

    private final Setting<Boolean> traceLog = sg.add(new BoolSetting.Builder()
        .name("弹道日志")
        .description("把每支投掷物的「出现刻 / 预判命中刻 / 举盾刻 / 实际命中刻」写进 ~/.fuyi/autodefense.log，"
            + "用来量「骷髅射击 → 被击中」隔了多久、我们提前了几刻。")
        .defaultValue(true)
        .build());

    private final Setting<Boolean> debug = sg.add(new BoolSetting.Builder()
        .name("调试日志")
        .description("逐刻诊断打印到游戏 logs/latest.log。")
        .defaultValue(false)
        .build());

    // ===== 状态 =====
    private enum Def { NONE, SWORD, SHIELD }
    private enum Restore { NONE, HOTBAR, SWAP }

    private Def mode = Def.NONE;
    private Restore restore = Restore.NONE;
    private int prevSelected = -1;
    private int grace = 0;
    private Entity lastThreat = null;
    private boolean holdingShield = false;
    private boolean toldNoSword = false;
    private boolean toldStorage = false;
    /** ★2.3.89 被我们顶住的「使用物品」键的原状态（收尾要还原）。 */
    private boolean savedUseKey = false;
    private boolean useKeyOverridden = false;
    private int reassertCount = 0;
    /** 本次盾防是在哪一 tick 举起来的（用于给「盾先于箭」的投掷物标提前量）。 */
    private int shieldUpTick = -1;
    /** ★2.3.91 正在警戒的引爆爬行者（用于统计举盾刻数 / 去重日志）。 */
    private int creeperId = -1;
    private int creeperSeenTick = -1;

    // ★2.3.90 躲避药水：只按真实移动键，接管前记录原状态、结束后原样还原
    private boolean dodging = false;
    private Entity dodgeTarget = null;
    private boolean moveKeysOverridden = false;
    private boolean savedFwd, savedBack, savedLeft, savedRight;

    /** 每支投掷物的追踪记录（按 entity id）。 */
    private static final class Trace {
        int spawnTick;
        int lastPredicted = -1;
        int predictedAt = -1;     // 首次预测出的命中刻数
        int shieldTick = -1;
        int hitTick = -1;
        int lastSeenTick;
        String kind = "?";
        String owner = "?";
        double spawnDist;
        boolean loggedHit = false;
    }

    private final Map<Integer, Trace> traces = new HashMap<>();
    /** 生物拉弓计时：entity id → 已经拉了第几刻。 */
    private final Map<Integer, Integer> drawTicks = new HashMap<>();

    // ===== 日志 =====
    private PrintWriter logw = null;
    private int logSeq = 0;

    public AutoDefense() {
        super(Addon.CATEGORY, "自动防御",
            "风弹/潜影弹用剑击退；箭矢/烟花用盾格挡。★2.3.84：按原版逐刻物理做弹道预判 + ping 补偿 + 拉弓预警，"
                + "在箭到达之前举盾，不再慢一步。");
    }

    // ================= 日志 =================
    private void dbg(String msg) {
        if (debug.get()) System.out.println("[AutoDefense] " + msg);
    }

    private void flog(String msg) {
        if (logw == null) return;
        logw.printf("%05d t=%d %s%n", ++logSeq, mc.player == null ? 0 : mc.player.age, msg);
        logw.flush();
    }

    private void openLog() {
        try {
            Path p = Path.of(System.getProperty("user.home"), ".fuyi", "autodefense.log");
            Files.createDirectories(p.getParent());
            logw = new PrintWriter(Files.newBufferedWriter(p, StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.APPEND));
            logSeq = 0;
            flog("=== 自动防御日志 " + LocalTime.now() + " ===");
            flog("参数 预判=" + predict.get() + " 扫描半径=" + predictRadius.get()
                + " 最多预判刻=" + maxPredictTicks.get() + " 额外提前=" + leadTicks.get()
                + " ping补偿=" + pingComp.get() + " ping=" + pingMs() + "ms → 阈值=" + leadNeeded() + "刻");
        } catch (IOException e) {
            logw = null;
            System.out.println("[AutoDefense] 日志文件打开失败: " + e);
        }
    }

    private void closeLog() {
        if (logw != null) {
            flog("=== 结束 " + LocalTime.now() + "（共 " + logSeq + " 行）===");
            logw.close();
            logw = null;
        }
    }

    // ================= 生命周期 =================
    @Override
    public void onActivate() {
        resetState();
        toldNoSword = false;
        toldStorage = false;
        traces.clear();
        drawTicks.clear();
        if (traceLog.get()) openLog();
        info("§b[自动防御] 已开启。弹道预判=" + predict.get()
            + "，提前阈值=" + leadNeeded() + " 刻（ping " + pingMs() + "ms）。");
    }

    @Override
    public void onDeactivate() {
        stopDefense();
        stopDodge();
        traces.clear();
        drawTicks.clear();
        closeLog();
    }

    private void resetState() {
        mode = Def.NONE;
        restore = Restore.NONE;
        prevSelected = -1;
        grace = 0;
        lastThreat = null;
        holdingShield = false;
        shieldUpTick = -1;
        reassertCount = 0;
    }

    /** 本机到服务端的单程刻数（向上取整）：ping/2 毫秒 → /50 得到刻。 */
    private int pingMs() {
        if (mc.getNetworkHandler() == null || mc.player == null) return 0;
        var entry = mc.getNetworkHandler().getPlayerListEntry(mc.player.getUuid());
        return entry == null ? 0 : Math.max(0, entry.getLatency());
    }

    /**
     * 提前阈值（刻）：预测命中刻数 ≤ 这个值就举盾。
     *
     * <p>为什么不是 1 刻就够：我们这一 tick 发出的「使用物品」包要走 ping/2 毫秒才到服务端；
     * 这段时间里箭在服务端又往前飞了 {@code (ping/2)/50 = ping/100} 刻。
     * 所以只要「现在还剩的刻数 > 1 + ping/100」就还来得及，取整再留 {@link #leadTicks} 刻余量。
     */
    private int leadNeeded() {
        int pingHalf = pingComp.get() ? (int) Math.ceil(pingMs() / 100.0) : 0;
        return 1 + pingHalf + Math.max(0, leadTicks.get());
    }

    // ================= 投掷物出现 / 消失 =================
    @EventHandler
    private void onEntityAdded(EntityAddedEvent event) {
        if (mc.player == null || logw == null) return;
        Entity e = event.entity;
        if (!(e instanceof ProjectileEntity)) return;
        if (isOwn(e)) return;
        Trace t = new Trace();
        t.spawnTick = mc.player.age;
        t.lastSeenTick = t.spawnTick;
        t.kind = kindOf(e);
        t.owner = ownerOf(e);
        t.spawnDist = Math.sqrt(e.squaredDistanceTo(DV.of(McApi.class).getEntityPos(mc.player)));
        // 如果是「拉弓预警」先把盾举好了，这支箭一出生就已在盾的保护下：举盾刻 = 我们举盾的那一刻
        if (mode == Def.SHIELD && shieldUpTick >= 0) t.shieldTick = shieldUpTick;
        traces.put(e.getId(), t);
        flog(String.format("SPAWN id=%d 类型=%s 发射者=%s 距玩家=%.2f格 pos=(%.2f,%.2f,%.2f) vel=(%.2f,%.2f,%.2f)",
            e.getId(), t.kind, t.owner, t.spawnDist,
            e.getX(), e.getY(), e.getZ(),
            e.getVelocity().x, e.getVelocity().y, e.getVelocity().z));
    }

    @EventHandler
    private void onEntityRemoved(EntityRemovedEvent event) {
        if (logw == null || mc.player == null) return;
        Entity e = event.entity;
        Trace t = traces.remove(e.getId());
        if (t == null) return;
        int life = mc.player.age - t.spawnTick;
        int hitTick = t.hitTick >= 0 ? t.hitTick : mc.player.age;
        int hitLife = hitTick - t.spawnTick;
        double endDist = Math.sqrt(e.squaredDistanceTo(DV.of(McApi.class).getEntityPos(mc.player)));
        // ★2.3.89 箭打到人身上后服务端会立刻把它移除，所以「消失时几乎贴着你」就是命中。
        //   之前只看碰撞箱相交，而箭 1.6~3 格/刻，相交发生在两刻之间 → 全部被误判成 MISS，
        //   命中时刻也就测不出来。用「消失时的距离」判定才量得准。
        boolean hit = t.hitTick >= 0 || endDist <= 2.0;
        flog(String.format("%s id=%d 类型=%s 发射者=%s ★出现→%s = %d 刻（%.0f ms）消失时距玩家=%.2f格；"
                + "首次预判=%d刻 举盾刻=%s%s",
            hit ? "HIT" : "MISS", e.getId(), t.kind, t.owner, hit ? "命中" : "消失",
            hit ? hitLife : life, (hit ? hitLife : life) * 50.0, endDist, t.predictedAt,
            t.shieldTick < 0 ? "未举" : String.valueOf(t.shieldTick),
            t.shieldTick < 0 ? "" : String.format("（提前 %d 刻）", hitTick - t.shieldTick)));
    }

    private String kindOf(Entity e) {
        if (e instanceof net.minecraft.entity.projectile.ArrowEntity) return "arrow";
        if (e instanceof net.minecraft.entity.projectile.SpectralArrowEntity) return "spectral_arrow";
        if (e instanceof FireworkRocketEntity) return "firework";
        if (e instanceof FireballEntity) return "fireball(可反击)";
        if (e instanceof SmallFireballEntity) return "small_fireball(不可反击)";
        if (e instanceof PotionEntity) return "potion(药水)";
        if (e instanceof PersistentProjectileEntity) return "persistent_projectile";
        if (e instanceof WindChargeEntity) return "wind_charge";
        if (e instanceof ShulkerBulletEntity) return "shulker_bullet";
        return e.getType().getTranslationKey();
    }

    private String ownerOf(Entity e) {
        if (e instanceof ProjectileEntity p && p.getOwner() != null) {
            Entity o = p.getOwner();
            return o.getType().getTranslationKey() + "#" + o.getId();
        }
        return "未知";
    }

    // ================= 主循环 =================
    @EventHandler
    private void onTick(TickEvent.Pre event) {
        if (mc.player == null || mc.world == null) return;
        if (mc.currentScreen != null) { stopDefense(); stopDodge(); return; }
        if (mc.player.isDead()) { stopDefense(); stopDodge(); return; }

        Vec3d ppos = mc.player.getLerpedPos(1.0F);
        Vec3d pvel = mc.player.getVelocity();
        int lead = leadNeeded();

        // ★2.3.90 药水：机制上盾挡不住（magic/indirect_magic 在 #bypasses_shield 里），
        //   所以优先走位躲溅射；同时按需举盾朝向它（用户要求，也挡得住药水瓶本身的直接撞击判定）。
        tickDodgePotion();

        // ★2.3.91 最高优先级：正在引爆、且中间没有墙的爬行者。
        //   用户要求「同时要防骷髅射箭和爬行者时，优先防爬行者」——所以这一段放在最前面，
        //   一旦成立就直接 return，把剑防 / 箭防 / 拉弓预警全部后置。
        Entity creeperT = findPrimingCreeper(ppos);
        if (creeperT != null) {
            noteCreeperFuse((CreeperEntity) creeperT);
            grace = graceTicks.get();
            lastThreat = creeperT;
            if (mode != Def.SHIELD) { stopDefense(); startShield(creeperT); }
            if (mode == Def.SHIELD) faceThreat(creeperT);
            keepShieldUp();
            return;
        }
        // 爬行者威胁解除（炸了 / 走开了 / 被墙挡住了）：记下举盾顶了多久
        if (creeperSeenTick >= 0) {
            flog("CREEPER 解除引爆警戒：共举盾 " + (mc.player.age - creeperSeenTick)
                + " 刻（原版引信 30 刻）");
            creeperId = -1;
            creeperSeenTick = -1;
        }

        // ① 剑类威胁（风弹 / 潜影弹 / 火焰弹）
        List<Entity> swordThreats = new ArrayList<>();
        scanSword(ppos, swordThreats);
        Entity swordT = nearest(swordThreats, ppos);

        // ② 盾类：弹道预判（提前量）+ 已贴上身体（兜底）
        Entity predictedT = null;
        int predictedIn = Integer.MAX_VALUE;
        Entity touchedT = null;
        if (blockArrow.get() || blockFirework.get()) {
            Box scan = new Box(ppos.x - predictRadius.get(), ppos.y - predictRadius.get(),
                ppos.z - predictRadius.get(), ppos.x + predictRadius.get(),
                ppos.y + predictRadius.get(), ppos.z + predictRadius.get());
            for (Entity e : mc.world.getEntitiesByClass(ProjectileEntity.class, scan, this::isShieldThreat)) {
                Trace t = traces.get(e.getId());
                if (t != null) t.lastSeenTick = mc.player.age;

                boolean touches = e.getBoundingBox().expand(0.15).intersects(mc.player.getBoundingBox());
                if (touches) {
                    touchedT = e;
                    // 记下「已经贴上身」这一 tick（更精确的命中时刻）；最终那行 HIT 由消失事件统一打，
                    // 因为箭 1.6~3 格/刻，很多命中发生在两刻之间，碰撞箱这一采样根本抓不到。
                    if (t != null && t.hitTick < 0) t.hitTick = mc.player.age;
                }

                if (!predict.get()) continue;
                int ticks = predictImpact(e, maxPredictTicks.get(), pvel);
                if (t != null && ticks > 0) {
                    t.lastPredicted = ticks;
                    if (t.predictedAt < 0) t.predictedAt = ticks;
                }
                if (ticks > 0 && ticks <= lead && ticks < predictedIn) {
                    predictedIn = ticks;
                    predictedT = e;
                }
                if (t != null && debug.get() && mc.player.age % 4 == 0) {
                    dbg(String.format("PRED %s 距=%.2f 预计%d刻后命中 阈值=%d",
                        t.kind, Math.sqrt(e.squaredDistanceTo(DV.of(McApi.class).getEntityPos(mc.player))), ticks, lead));
                }
            }
        }

        // ③ 拉弓预警（生物 / 玩家）：拉满 20 刻才射，看到拉弓就举盾
        LivingEntity aimer = null;
        if (predictedT == null && touchedT == null) {
            aimer = findDrawer(lead);
        }

        Entity shieldTarget = predictedT != null ? predictedT : (touchedT != null ? touchedT : aimer);

        if (swordT != null) {
            grace = graceTicks.get();
            lastThreat = swordT;
            if (mode != Def.SWORD) { stopDefense(); startSword(); }
            if (mode == Def.SWORD) faceAndAttack(swordT);
        } else if (shieldTarget != null) {
            grace = graceTicks.get();
            lastThreat = shieldTarget;
            if (mode != Def.SHIELD) {
                stopDefense();
                startShield(shieldTarget);
                if (mode == Def.SHIELD && predictedT != null) {
                    Trace t = traces.get(predictedT.getId());
                    if (t != null) t.shieldTick = mc.player.age;
                    flog(String.format("SHIELD_UP id=%d 类型=%s 距命中还剩 %d 刻，阈值 %d 刻（ping %dms）",
                        predictedT.getId(), kindOf(predictedT), predictedIn, lead, pingMs()));
                } else if (mode == Def.SHIELD) {
                    flog("SHIELD_UP 目标=" + (shieldTarget instanceof PlayerEntity ? "玩家瞄准"
                        : kindOf(shieldTarget)) + "#" + shieldTarget.getId() + " 距离="
                        + String.format("%.2f", Math.sqrt(shieldTarget.squaredDistanceTo(DV.of(McApi.class).getEntityPos(mc.player))))
                        + "（拉弓预警，箭还没射出来）");
                }
            }
            if (mode == Def.SHIELD) faceThreat(shieldTarget);
        } else if (mode != Def.NONE) {
            if (grace > 0) {
                grace--;
                if (lastThreat != null && mode == Def.SHIELD) faceThreat(lastThreat);
            } else {
                stopDefense();
            }
        }

        // ★2.3.89 只要还在盾防，就每刻把「使用物品键」按回去并补举 —— 否则原版下一 tick 就替我们松手
        keepShieldUp();
    }

    // ================= 弹道预判 =================

    /** 过滤：只留「该用盾挡」的投掷物（排除自己的、排除走剑防的）。 */
    private boolean isShieldThreat(Entity e) {
        if (isOwn(e)) return false;
        if (e instanceof WindChargeEntity || e instanceof ShulkerBulletEntity) return false;
        if (e instanceof FireballEntity || e instanceof SmallFireballEntity) return false;   // 走剑防
        if (e instanceof FireworkRocketEntity) return blockFirework.get();
        if (e instanceof PotionEntity) return blockPotion.get() && !dodging;   // 正在走位躲就别举盾（举盾会减速）
        if (e instanceof PersistentProjectileEntity) return blockArrow.get();
        return false;
    }

    /** 过滤：药水（女巫等）—— 用来做「走位躲溅射」。 */
    private boolean isPotionThreat(Entity e) {
        return e instanceof PotionEntity && !isOwn(e) && dodgePotion.get();
    }

    /**
     * 预测药水会在哪里炸开；返回预计的爆点（水平坐标取那一刻的位置），预测不到返回 null。
     *
     * <p>物理和箭一样是逐刻递推，但 {@code PotionEntity.getGravity() = 0.05}（不是投掷物通用的 0.03）。
     * 判定「落地」用两种信号：掉到玩家脚底高度附近，或者前方撞到有碰撞箱的方块。
     */
    private Vec3d predictSplashPoint(Entity e, int maxTicks) {
        Vec3d pos = DV.of(McApi.class).getEntityPos(e);
        Vec3d vel = e.getVelocity();
        double floorY = mc.player.getY() + 0.2;
        for (int t = 1; t <= maxTicks; t++) {
            pos = pos.add(vel);
            vel = vel.multiply(0.99);
            vel = new Vec3d(vel.x, vel.y - 0.05, vel.z);
            if (pos.y <= floorY) return pos;
            BlockPos bp = BlockPos.ofFloored(pos);
            if (!mc.world.getBlockState(bp).getCollisionShape(mc.world, bp).isEmpty()) return pos;
        }
        return null;
    }

    /**
     * 预测投掷物还有几刻会打到玩家；返回 1..maxTicks，预测不到返回 -1。
     *
     * <p>逐刻复刻原版物理（{@code PersistentProjectileEntity.tick()} + {@code Entity.applyGravity()}）：
     * <pre>
     *   pos += vel;          // 用的是本刻开始时的速度
     *   vel *= 0.99;         // applyDrag(0.99)（水里是 0.8，这里不处理）
     *   vel.y -= gravity;    // getGravity() = 0.05（箭/光谱箭）
     * </pre>
     * 玩家自己也在动，所以把玩家碰撞箱按当前速度线性外推，并稍微放宽（投掷物本身也有碰撞箱）。
     */
    private int predictImpact(Entity e, int maxTicks, Vec3d pvel) {
        Vec3d pos = DV.of(McApi.class).getEntityPos(e);
        Vec3d vel = e.getVelocity();
        double drag = 0.99;
        // 各种投掷物自己的 getGravity()：箭/光谱箭/药水都是 0.05，烟花不落，其余按 0.03
        double grav = (e instanceof PersistentProjectileEntity) ? 0.05
            : (e instanceof PotionEntity) ? 0.05
            : (e instanceof FireworkRocketEntity) ? 0.0 : 0.03;
        Box pbox = mc.player.getBoundingBox();
        // 箭的碰撞箱约 0.5 宽 → 半宽 0.25；再加 0.05 余量
        double pr = (e instanceof PersistentProjectileEntity) ? 0.30 : 0.25;

        // 移动很快（3 格/刻）时，逐刻采样会「跳过」玩家箱子 —— 用子步细分，最多 4 步/刻
        for (int t = 1; t <= maxTicks; t++) {
            double len = vel.length();
            int sub = Math.max(1, Math.min(4, (int) Math.ceil(len / 0.5)));
            for (int s = 0; s < sub; s++) {
                pos = pos.add(vel.multiply(1.0 / sub));
                Box pAt = pbox.offset(pvel.x * (t + (s + 1.0) / sub), pvel.y * (t + (s + 1.0) / sub),
                    pvel.z * (t + (s + 1.0) / sub)).expand(pr);
                if (pAt.intersects(new Box(pos, pos))) {
                    return t;   // 本刻内命中；返回刻数（子步命中与整刻命中都算第 t 刻）
                }
            }
            vel = vel.multiply(drag);
            vel = new Vec3d(vel.x, vel.y - grav, vel.z);
        }
        return -1;
    }

    // ================= 检测 =================
    /** 扫描近距离的风弹/潜影弹/火焰弹（剑类威胁）。 */
    private void scanSword(Vec3d ppos, List<Entity> swordOut) {
        if (mc.world == null || mc.player == null) return;
        double r = range.get();
        Box box = new Box(ppos.x - r, ppos.y - r, ppos.z - r, ppos.x + r, ppos.y + r, ppos.z + r);

        if (blockWindCharge.get()) {
            swordOut.addAll(mc.world.getEntitiesByType(EntityType.BREEZE_WIND_CHARGE, box, e -> true));
            swordOut.addAll(mc.world.getEntitiesByType(EntityType.WIND_CHARGE, box, e -> true));
        }
        if (blockShulker.get()) {
            swordOut.addAll(mc.world.getEntitiesByType(EntityType.SHULKER_BULLET, box, e -> true));
        }
        // ★2.3.90 火焰弹：恶魂火球在 REDIRECTABLE_PROJECTILE 里，挥剑能打回去；
        //   烈焰人的小火球不在标签里（打不掉），但仍然朝向它，方便你判断要不要躲。
        if (blockFireball.get()) {
            double fr = fireballRange.get();
            Box fbox = new Box(ppos.x - fr, ppos.y - fr, ppos.z - fr, ppos.x + fr, ppos.y + fr, ppos.z + fr);
            swordOut.addAll(mc.world.getEntitiesByType(EntityType.FIREBALL, fbox, e -> true));
            swordOut.addAll(mc.world.getEntitiesByType(EntityType.SMALL_FIREBALL, fbox, e -> true));
        }
        swordOut.removeIf(this::isOwn);
    }

    /** 排除自己射出的抛射物。 */
    private boolean isOwn(Entity e) {
        return e instanceof ProjectileEntity p && p.getOwner() == mc.player;
    }

    private Entity nearest(List<Entity> list, Vec3d ppos) {
        Entity best = null;
        double bestD = Double.MAX_VALUE;
        for (Entity e : list) {
            double d = DV.of(McApi.class).getEntityPos(e).squaredDistanceTo(ppos);
            if (d < bestD) { bestD = d; best = e; }
        }
        return best;
    }

    /**
     * ★2.3.90 走位躲药水溅射。
     *
     * <p>为什么不是「举盾挡」：1.21.8 的盾用 {@code blocks_attacks} 数据组件判定，
     * 而 {@code #minecraft:bypasses_shield} 里包含 {@code #minecraft:bypasses_armor}，
     * 后者又包含 {@code magic} 与 {@code indirect_magic} —— 药水的瞬间伤害正是这两类；
     * 状态效果（中毒/缓慢/虚弱）更是从来没被盾挡过。所以盾对药水无效，只能躲。
     *
     * <p>躲法：预测药水爆点，若自己落在溅射半径内，就朝「远离爆点」的方向按下<b>真实移动键</b>。
     * 只动键位、不注入速度、不发伪造包 —— 原版客户端照常生成移动，服务端看到的完全合法。
     */
    private void tickDodgePotion() {
        if (!dodgePotion.get() || mc.world == null || mc.player == null) { stopDodge(); return; }

        // 找最近的药水（排除自己扔的）
        Entity best = null;
        double bestSq = Double.MAX_VALUE;
        double r = potionSplashRadius.get() + 12.0;   // 提前 12 格开始观察
        Box scan = mc.player.getBoundingBox().expand(r, r, r);
        for (Entity e : mc.world.getEntitiesByClass(PotionEntity.class, scan, this::isPotionThreat)) {
            double sq = e.squaredDistanceTo(DV.of(McApi.class).getEntityPos(mc.player));
            if (sq < bestSq) { bestSq = sq; best = e; }
        }
        if (best == null) { stopDodge(); return; }

        Vec3d sp = predictSplashPoint(best, 40);
        if (sp == null) { stopDodge(); return; }

        double dx = mc.player.getX() - sp.x;
        double dz = mc.player.getZ() - sp.z;
        double d2 = Math.hypot(dx, dz);
        double danger = potionSplashRadius.get();
        if (d2 >= danger) { stopDodge(); return; }

        if (!dodging) {
            dodging = true;
            dodgeTarget = best;
            flog(String.format("POTION 预测爆点=(%.2f,%.2f,%.2f) 距你水平 %.2f 格 < 溅射 %.1f 格 → 开始走位躲避"
                    + "（用真实移动键，不改包）",
                sp.x, sp.y, sp.z, d2, danger));
        }
        dodgeTarget = best;

        // 「远离爆点」的方向换算成相对朝向的前/后/左/右
        if (d2 < 1.0e-3) { dx = 1; dz = 0; d2 = 1; }
        dx /= d2; dz /= d2;
        double yr = Math.toRadians(mc.player.getYaw());
        double fx = -Math.sin(yr), fz = Math.cos(yr);     // 前
        double rx = -fz, rz = fx;                          // 右（yaw+90）
        double f = dx * fx + dz * fz;
        double rr = dx * rx + dz * rz;
        boolean wF = f > 0.30, wB = f < -0.30, wR = rr > 0.30, wL = rr < -0.30;
        if (!wF && !wB && !wR && !wL) wF = true;           // 方向太垂直时兜底往前
        pressMoveKeys(wF, wB, wL, wR);
    }

    private void pressMoveKeys(boolean f, boolean b, boolean l, boolean r) {
        if (!moveKeysOverridden) {
            savedFwd = mc.options.forwardKey.isPressed();
            savedBack = mc.options.backKey.isPressed();
            savedLeft = mc.options.leftKey.isPressed();
            savedRight = mc.options.rightKey.isPressed();
            moveKeysOverridden = true;
        }
        mc.options.forwardKey.setPressed(f);
        mc.options.backKey.setPressed(b);
        mc.options.leftKey.setPressed(l);
        mc.options.rightKey.setPressed(r);
    }

    private void stopDodge() {
        if (!dodging && !moveKeysOverridden) return;
        dodging = false;
        dodgeTarget = null;
        if (moveKeysOverridden) {
            moveKeysOverridden = false;
            mc.options.forwardKey.setPressed(savedFwd);
            mc.options.backKey.setPressed(savedBack);
            mc.options.leftKey.setPressed(savedLeft);
            mc.options.rightKey.setPressed(savedRight);
            flog("POTION 已脱离溅射范围，交还移动键");
        }
    }

    /**
     * 拉弓预警：找出「正在拉弓 / 举着已装填的弩，且朝向自己」的生物或玩家，返回最近的。     *
     * <p>原版 {@code BowAttackGoal} 的节奏是：{@code setCurrentHand} 开始拉弓 → 拉满
     * {@code getItemUseTime() >= 20} 才 {@code shootAt}。而 {@code isUsingItem()} 读的是
     * {@code LIVING_FLAGS} 追踪数据，<b>客户端能可靠看到别的生物在拉弓</b>。
     * 所以看到拉弓就举盾 = 提前最多约 20 刻（1 秒），比任何弹道预判都早。
     *
     * <p>顺带把「拉弓第几刻」记进 {@link #drawTicks}，日志里能看到 20 刻的窗口。
     */
    private LivingEntity findDrawer(int lead) {
        if (mc.world == null || mc.player == null) return null;
        boolean wantMob = blockMobDraw.get();
        boolean wantPlayer = blockAim.get();
        if (!wantMob && !wantPlayer) return null;

        Vec3d peye = mc.player.getEyePos();
        Vec3d ppos = DV.of(McApi.class).getEntityPos(mc.player);
        LivingEntity best = null;
        double bestSq = Double.MAX_VALUE;

        for (LivingEntity e : mc.world.getEntitiesByClass(LivingEntity.class,
            new Box(ppos.x - mobAimRange.get(), ppos.y - mobAimRange.get(), ppos.z - mobAimRange.get(),
                ppos.x + mobAimRange.get(), ppos.y + mobAimRange.get(), ppos.z + mobAimRange.get()),
            x -> x != mc.player && x.isAlive() && !x.isRemoved())) {
            boolean isPlayer = e instanceof PlayerEntity;
            if (isPlayer && !wantPlayer) continue;
            if (!isPlayer && !wantMob) continue;
            if (isPlayer && e.squaredDistanceTo(ppos) > aimRange.get() * aimRange.get()) continue;

            if (!isDrawingRanged(e)) { drawTicks.remove(e.getId()); continue; }

            // 视线是否指向自己（弩/弓都是朝视线方向射）
            Vec3d look = e.getRotationVector();
            Vec3d toP = peye.subtract(e.getEyePos());
            double len = toP.length();
            double dot = len < 1e-4 ? 1.0 : look.dotProduct(toP.multiply(1.0 / len));
            if (dot <= 0.92) { drawTicks.remove(e.getId()); continue; }   // ≈23° 以内才算瞄准

            // ★2.3.91 视线检测：中间有方块挡着就不算威胁。
            //   用户报的问题正是「隔墙的骷髅也在骗我举盾」——骷髅隔墙根本射不到你，
            //   而它的拉弓状态（isUsingItem 追踪数据）隔着墙照样能看见。
            if (requireLos.get() && !hasLineOfSight(e)) {
                int dl = drawTicks.merge(e.getId(), 1, Integer::sum);
                if (logw != null && dl == 1) {
                    flog(String.format("DRAW 忽略 id=%d %s 拉弓/举弩中，但与你之间有方块遮挡（不防御隔墙目标）",
                        e.getId(), e.getType().getTranslationKey()));
                }
                continue;
            }

            int d = drawTicks.merge(e.getId(), 1, Integer::sum);
            if (logw != null && (d == 1 || d == 19 || d == 20)) {
                flog(String.format("DRAW id=%d %s 拉弓/举弩第 %d 刻 距=%.2f 视线dot=%.3f"
                        + (d == 20 ? "  → 原版这一刻就会射出（shootAt），我们已经举着盾了" : ""),
                    e.getId(), e.getType().getTranslationKey(), d,
                    Math.sqrt(e.squaredDistanceTo(ppos)), dot));
            }
            double sq = e.squaredDistanceTo(ppos);
            if (sq < bestSq) { bestSq = sq; best = e; }
        }
        // 清掉已经不在射的状态
        Iterator<Map.Entry<Integer, Integer>> it = drawTicks.entrySet().iterator();
        while (it.hasNext()) {
            Integer id = it.next().getKey();
            Entity ent = mc.world.getEntityById(id);
            if (!(ent instanceof LivingEntity le) || !isDrawingRanged(le)) it.remove();
        }
        return best;
    }

    /** 是否处于「马上能射出」的状态：拉弓中，或弩已装填/装填中。 */
    private boolean isDrawingRanged(LivingEntity e) {
        ItemStack active = e.getActiveItem();
        if (active.getItem() instanceof BowItem && e.isUsingItem()) return true;
        if (active.getItem() instanceof CrossbowItem
            && (CrossbowItem.isCharged(active) || e.isUsingItem())) return true;
        ItemStack main = e.getMainHandStack();
        ItemStack off = e.getOffHandStack();
        if (main.getItem() instanceof CrossbowItem && CrossbowItem.isCharged(main)) return true;
        if (off.getItem() instanceof CrossbowItem && CrossbowItem.isCharged(off)) return true;
        // 骷髅拉弓时手上就是弓；再兜一层「手持弓且 isUsingItem」
        if (e instanceof AbstractSkeletonEntity && e.isUsingItem()
            && (main.getItem() instanceof BowItem || off.getItem() instanceof BowItem)) return true;
        if (e instanceof PillagerEntity && e.isUsingItem()
            && (main.getItem() instanceof CrossbowItem || off.getItem() instanceof CrossbowItem)) return true;
        return false;
    }

    // ================= 剑防（击退/击落）=================
    private boolean startSword() {
        int slot = findSwordSlot();
        if (slot < 0) {
            if (!toldNoSword) { info("§e[自动防御] 未检测到剑，无法剑防（风弹/潜影弹）。"); toldNoSword = true; }
            dbg("身上无剑，忽略剑类威胁");
            return false;
        }
        if (!putInMainHand(slot)) return false;
        mode = Def.SWORD;
        flog("SWORD_UP 举剑防御");
        info("§b[自动防御] 检测到来袭弹体，举剑防御。");
        return true;
    }

    private void faceAndAttack(Entity e) {
        faceThreat(e);
        // ★2.3.90 只有够得着才真的挥剑。之前不论多远都 attackEntity + 发包，
        //   服务端 reach 检查会全部丢掉，纯属无意义的包；火球从 20 格外飞来时尤其明显。
        double dist = DV.of(McApi.class).getEntityPos(e).distanceTo(mc.player.getEyePos());
        if (dist > 4.5) return;
        float yaw = mc.player.getYaw();
        float pitch = mc.player.getPitch();
        DV.of(McApi.class).sendLook(mc.player, mc.player.getX(), mc.player.getY(),
            mc.player.getZ(), yaw, pitch, mc.player.isOnGround());
        mc.interactionManager.attackEntity(mc.player, e);
        mc.getNetworkHandler().sendPacket(PlayerInteractEntityC2SPacket.attack(e, mc.player.isSneaking()));
        mc.player.swingHand(Hand.MAIN_HAND);
        // ★2.3.90 火球在 REDIRECTABLE_PROJECTILE 里 → 这一下会沿我们视线方向把它打回去（恶魂火球/风弹）
        if (e instanceof FireballEntity && logw != null) {
            flog(String.format("SWING 挥剑反击 %s 距=%.2f → 原版会沿视线反射回去并把我们设为新主人",
                kindOf(e), dist));
        }
        if (debug.get() && (mc.player.age % 4 == 0)) {
            dbg(String.format("SWORD 击打 %s 距=%.2f", e.getType().getTranslationKey(), dist));
        }
    }

    private int findSwordSlot() {
        if (mc.player == null) return -1;
        var inv = mc.player.getInventory();
        for (int i = 0; i <= 40; i++) {
            if (isSword(inv.getStack(i))) return i;
        }
        return -1;
    }

    /** 1.21.8 已移除 SwordItem 类（仅保留 swords 标签），直接枚举六种标准剑常量判断。 */
    private boolean isSword(ItemStack s) {
        if (s == null || s.isEmpty()) return false;
        var it = s.getItem();
        return it == Items.WOODEN_SWORD || it == Items.STONE_SWORD || it == Items.IRON_SWORD
            || it == Items.GOLDEN_SWORD || it == Items.DIAMOND_SWORD || it == Items.NETHERITE_SWORD;
    }

    // ================= 盾防（格挡）=================
    // ================= 视线 / 爬行者（★2.3.91） =================

    /**
     * 玩家眼睛 → 目标眼睛之间有没有方块挡着。
     *
     * <p>用 {@code world.raycast} 走 {@code ShapeType.COLLIDER}（有碰撞箱的方块才算挡），
     * 射线返回 MISS 就是通视。用来实现「不防御隔墙的骷髅/爬行者」。
     */
    private boolean hasLineOfSight(Entity e) {
        if (mc.world == null || mc.player == null) return false;
        Vec3d from = mc.player.getEyePos();
        Vec3d to = e.getEyePos();
        BlockHitResult hit = mc.world.raycast(new RaycastContext(from, to,
            RaycastContext.ShapeType.COLLIDER, RaycastContext.FluidHandling.NONE, mc.player));
        return hit.getType() == HitResult.Type.MISS;
    }

    /**
     * 找「正在引爆 + 中间没有墙」的爬行者，取最近的。
     *
     * <p>原版 {@code CreeperEntity}（1.21.8）只有两个状态是同步给客户端的：
     * <ul>
     *   <li>{@code FUSE_SPEED}（追踪数据）→ {@code getFuseSpeed()}：{@code > 0} 就是<b>已经进入引爆</b>
     *       （那一 tick 会播 {@code ENTITY_CREEPER_PRIMED} 音效）；</li>
     *   <li>{@code IGNITED}（追踪数据）→ {@code isIgnited()}：被打火石/闪电点着。</li>
     * </ul>
     * 剩余引信（{@code currentFuseTime}）<b>不同步</b>，所以只能在客户端自己数：
     * {@code fuseTime = 30} 刻，摔落伤害最多把它预充到 25 刻 —— 也就是最多 1.5 秒。
     */
    private Entity findPrimingCreeper(Vec3d ppos) {
        if (!blockCreeper.get() || mc.world == null || mc.player == null) return null;
        double r = creeperRange.get();
        Box box = new Box(ppos.x - r, ppos.y - r, ppos.z - r, ppos.x + r, ppos.y + r, ppos.z + r);
        Entity best = null;
        double bestSq = Double.MAX_VALUE;
        for (CreeperEntity c : mc.world.getEntitiesByClass(CreeperEntity.class, box, x -> true)) {
            if (!c.isAlive() || c.isRemoved()) continue;
            if (c.getFuseSpeed() <= 0 && !c.isIgnited()) continue;      // 没在引爆
            if (requireLos.get() && !hasLineOfSight(c)) continue;       // 隔墙 → 不当威胁
            double sq = c.squaredDistanceTo(ppos);
            if (sq < bestSq) { bestSq = sq; best = c; }
        }
        return best;
    }

    private void noteCreeperFuse(CreeperEntity c) {
        if (logw == null) return;
        if (creeperId == c.getId()) return;
        creeperId = c.getId();
        creeperSeenTick = mc.player.age;
        flog(String.format("CREEPER 进入引爆状态 id=%d 距=%.2f格（无遮挡）fuseSpeed=%d ignited=%b"
                + " → 立刻举盾，并把它排在所有其他防御之前；原版 fuseTime=30 刻，最多 1.5 秒就炸",
            c.getId(), Math.sqrt(c.squaredDistanceTo(DV.of(McApi.class).getEntityPos(mc.player))),
            c.getFuseSpeed(), c.isIgnited()));
    }

    /** 把盾弄到主手并举盾；无盾或盾在背包储物栏则跳过。
     *  关键：先转向正对弹体，再用【更新后的】朝向举盾——否则第一刻盾朝向是旧的，箭在该 tick 内到达就挡不住。 */
    private boolean startShield(Entity threat) {
        int slot = findShieldSlot();
        if (slot < 0) { dbg("身上无盾，忽略盾类威胁"); return false; }
        if (!putInMainHand(slot)) return false;
        // 举盾前先正对来袭方向（预测到的是未来位置，朝向当前弹体方向即可覆盖扇形）
        if (threat != null) faceThreat(threat);
        // ★2.3.89 关键修复：必须把「使用物品键」按住。
        //   原版 MinecraftClient.handleInputEvents() 里每刻都有：
        //       if (!this.options.useKey.isPressed()) interactionManager.stopUsingItem(player);
        //   我们只发一次「使用物品」包的话，下一 tick 原版就替我们发了「松手」，盾立刻放下 ——
        //   表现就是用户看到的「只是切换了快捷栏，没有举盾」。
        pressUseKey();
        mc.player.setCurrentHand(Hand.MAIN_HAND);   // 本地立刻进入使用状态（盾会举起来、isUsingItem()=true）
        sendUseItem(mc.player.getYaw(), mc.player.getPitch());
        holdingShield = true;
        reassertCount = 0;
        shieldUpTick = mc.player.age;
        mode = Def.SHIELD;
        return true;
    }

    /** 顶住「使用物品」键：记住原状态，然后置为按下。
     *  ★2.6.172：改走全局所有权锁 —— 收盾时只放自己那一份，不会把 AutoEat 正在按着的键放掉
     *  （旧写法 `setPressed(savedUseKey)` 会把它还原成 false，等于替彗星发了 stopUsingItem，
     *  正在进行的进食 32 tick 计时瞬间归零）。 */
    private void pressUseKey() {
        if (!useKeyOverridden) {
            savedUseKey = mc.options.useKey.isPressed();
            useKeyOverridden = true;
        }
        fuyi.modid.supply.UseKeyLock.acquire(SHIELD_USE_KEY);
    }

    /** 还原「使用物品」键到接管前的状态。 */
    private void restoreUseKey() {
        if (!useKeyOverridden) return;
        useKeyOverridden = false;
        fuyi.modid.supply.UseKeyLock.release(SHIELD_USE_KEY);
    }

    /** ★2.6.172：举盾期间在 {@code UseKeyLock} 里的持有者标识。 */
    private static final Object SHIELD_USE_KEY = new Object();

    /**
     * ★2.3.89 每刻复举：只要还在盾防，就把使用键重新按住、必要时补发一次使用包。
     * 玩家真按/真松右键会覆盖这个字段，所以还要每刻压回来。
     */
    private void keepShieldUp() {
        if (mode != Def.SHIELD || mc.player == null) return;
        fuyi.modid.supply.UseKeyLock.acquire(SHIELD_USE_KEY);
        if (!mc.player.isUsingItem()) {
            mc.player.setCurrentHand(Hand.MAIN_HAND);
            sendUseItem(mc.player.getYaw(), mc.player.getPitch());
            if (++reassertCount <= 3) flog("SHIELD_REASSERT 第 " + reassertCount + " 次补举（原版刚把它松掉了）");
        }
    }

    /** 收盾（若举着）并还原快捷栏 / 副手 / 使用键。 */
    private void stopDefense() {
        if (holdingShield && mc.getNetworkHandler() != null) {
            mc.getNetworkHandler().sendPacket(new PlayerActionC2SPacket(
                PlayerActionC2SPacket.Action.RELEASE_USE_ITEM, BlockPos.ORIGIN, Direction.DOWN));
        }
        holdingShield = false;
        restoreUseKey();
        if (restore == Restore.HOTBAR && prevSelected >= 0 && mc.player != null) {
            var inv = mc.player.getInventory();
            DV.of(McApi.class).setSelectedSlot(inv, prevSelected);
            mc.getNetworkHandler().sendPacket(new UpdateSelectedSlotC2SPacket(prevSelected));
        } else if (restore == Restore.SWAP && mc.getNetworkHandler() != null) {
            mc.getNetworkHandler().sendPacket(new PlayerActionC2SPacket(
                PlayerActionC2SPacket.Action.SWAP_ITEM_WITH_OFFHAND, BlockPos.ORIGIN, Direction.DOWN));
        }
        if (debug.get()) dbg("收尾并还原（" + restore + "）");
        if (mode != Def.NONE) flog("SHIELD_DOWN 收盾还原");
        resetState();
    }

    // ================= 共用：把物品弄到主手 =================
    private boolean putInMainHand(int slot) {
        var inv = mc.player.getInventory();
        if (slot == DV.of(McApi.class).getSelectedSlot(inv)) { restore = Restore.NONE; return true; }
        if (slot >= 0 && slot <= 8) {
            prevSelected = DV.of(McApi.class).getSelectedSlot(inv);
            DV.of(McApi.class).setSelectedSlot(inv, slot);
            mc.getNetworkHandler().sendPacket(new UpdateSelectedSlotC2SPacket(slot));
            restore = Restore.HOTBAR;
            dbg("切换快捷栏槽 " + slot + " → 主手");
            return true;
        }
        if (slot == 40) {
            // 副手盾换到主手（off→main 单向交换）。盾一旦到主手就常驻主手，不换回副手。
            mc.getNetworkHandler().sendPacket(new PlayerActionC2SPacket(
                PlayerActionC2SPacket.Action.SWAP_ITEM_WITH_OFFHAND, BlockPos.ORIGIN, Direction.DOWN));
            restore = Restore.NONE;
            dbg("副手盾换到主手（常驻主手，不换回副手）");
            return true;
        }
        if (!toldStorage) {
            info("§e[自动防御] 剑/盾在背包储物栏而非快捷栏/副手，无法自动切换，请放到快捷栏或副手。");
            toldStorage = true;
        }
        dbg("物品在储物栏，不支持自动切换");
        return false;
    }

    /** 转向正对来袭弹体（举盾需正面朝向才能挡下）。 */
    private void faceThreat(Entity e) {
        if (mc.player == null) return;
        Vec3d eye = mc.player.getEyePos();
        Vec3d t = DV.of(McApi.class).getEntityPos(e);
        double dx = t.x - eye.x, dy = t.y - eye.y, dz = t.z - eye.z;
        double horiz = Math.sqrt(dx * dx + dz * dz);
        float yaw = (float) (Math.atan2(dz, dx) * 180.0 / Math.PI) - 90.0f;
        float pitch = (float) (-Math.atan2(dy, horiz) * 180.0 / Math.PI);
        mc.player.setYaw(yaw);
        mc.player.setPitch(pitch);
    }

    private int findShieldSlot() {
        if (mc.player == null) return -1;
        var inv = mc.player.getInventory();
        for (int i = 0; i <= 40; i++) {
            ItemStack s = inv.getStack(i);
            if (s != null && !s.isEmpty() && s.getItem() == Items.SHIELD) return i;
        }
        return -1;
    }

    /** 发送「使用主手物品」包（举盾）。1.21.8 需带 sequence，复用本地 PendingUpdateManager 取号。 */
    private void sendUseItem(float yaw, float pitch) {
        if (mc.getNetworkHandler() == null || mc.world == null) return;
        try (PendingUpdateManager mgr = ((IClientWorld) mc.world).invokeGetPendingUpdateManager().incrementSequence()) {
            int seq = mgr.getSequence();
            mc.getNetworkHandler().sendPacket(new PlayerInteractItemC2SPacket(Hand.MAIN_HAND, seq, yaw, pitch));
        }
    }
}
