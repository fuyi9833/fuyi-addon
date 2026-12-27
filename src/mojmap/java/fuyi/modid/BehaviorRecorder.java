package fuyi.modid;

import fi.dy.masa.litematica.data.DataManager;
import fi.dy.masa.litematica.schematic.placement.SchematicPlacement;
import fi.dy.masa.litematica.schematic.placement.SchematicPlacementManager;
import fi.dy.masa.litematica.world.SchematicWorldHandler;
import fi.dy.masa.litematica.world.WorldSchematic;
import fuyi.modid.dynamic.DV;
import meteordevelopment.meteorclient.events.packets.PacketEvent;
import meteordevelopment.meteorclient.events.world.TickEvent;
import meteordevelopment.meteorclient.settings.BoolSetting;
import meteordevelopment.meteorclient.settings.IntSetting;
import meteordevelopment.meteorclient.settings.Setting;
import meteordevelopment.meteorclient.settings.SettingGroup;
import meteordevelopment.meteorclient.systems.modules.Module;
import meteordevelopment.orbit.EventHandler;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.protocol.game.ServerboundPlayerActionPacket;
import net.minecraft.network.protocol.game.ServerboundPlayerCommandPacket;
import net.minecraft.network.protocol.game.ServerboundUseItemOnPacket;
import net.minecraft.network.protocol.game.ServerboundUseItemPacket;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.EnumProperty;
import net.minecraft.world.level.block.state.properties.Property;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import java.io.BufferedWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;

/**
 * 行为记录：把玩家在投影范围内的真实操作（移动 / 潜行 / 转头 / 放置 / 破坏）以及鞘翅动作
 * （张翅 / 收翅 / 烟花助推 / 换装）逐条记下来，用于事后分析「人是怎么建的 / 怎么飞的」，
 * 进而反推自动化应当模仿的策略。
 *
 * <p>每次开启生成一个新日志：{@code <游戏目录>/fuyi/behavior_<时间戳>.log}。</p>
 *
 * <h3>记录格式</h3>
 * 每条一行，字段用空格分隔，便于脚本解析：
 * <pre>
 * [时间][tick] 类型 字段=值 …   | 人话说明
 * </pre>
 *
 * <table>
 *   <tr><td>POS</td><td>位置变化（含 yaw/pitch/sneak 变化）</td></tr>
 *   <tr><td>PLACE</td><td>右键方块包（含点击位置、面、命中点、眼睛到命中点的距离、手持方块、前后世界状态、与投影关系）</td></tr>
 *   <tr><td>FACING</td><td>上一 tick 放置方块的朝向（facing=up/down/north/south/west/east），下一 tick 世界更新后补写</td></tr>
 *   <tr><td>BREAK</td><td>破坏方块包（START / ABORT / STOP）+ 破坏目标与投影关系</td></tr>
 *   <tr><td>USE</td><td>右键但手持不是方块（开箱、使用物品等）</td></tr>
 *   <tr><td>JUMP</td><td>起跳（离地且竖直速度为正）。带 sprint=疾跑标志、ep=空中段 id。</td></tr>
 *   <tr><td>STEP_OFF</td><td>走下台阶/掉落（离地但竖直速度非正）。带 sprint、ep。</td></tr>
 *   <tr><td>LAND</td><td>落地（vy=落地前最后一刻最低下冲速度，即真实冲击速度；带 sprint、ep，ep 与对应 JUMP/STEP_OFF 配对）。</td></tr>
 *   <tr><td>ELYTRA_ON</td><td>张鞘翅指令（START_FALL_FLYING 包）</td></tr>
 *   <tr><td>GLIDE</td><td>鞘翅滑翔状态切换（ON/OFF，含水平速度 / 竖直速度 / 已滑翔刻数）</td></tr>
 *   <tr><td>BOOST</td><td>烟花助推（右键使用烟花火箭）</td></tr>
 *   <tr><td>ARMOR_CHEST</td><td>胸甲/鞘翅槽位换装（old/new 物品 ID，isElytra 标记）</td></tr>
 *   <tr><td>NOTE</td><td>会话性说明（开启、投影信息、参数）</td></tr>
 * </table>
 *
 * <p>「与投影关系」字段：{@code schem=<方块名|AIR>} 表示投影在该位置要求什么；
 * {@code rel=<dx,dy,dz>} 表示目标相对玩家脚下格的偏移，可看出人是站在第几格、
 * 朝哪一侧、离目标多远放下去的。</p>
 *
 * <p>两个距离的区别：{@code dist=} 是眼睛到<b>方块中心</b>的距离（判断够不够得着）；
 * {@code hitDist=} 是眼睛到<b>准星实际命中的那个表面点</b>的距离（真实的伸手长度）。
 * 两者之差反映命中点偏向方块哪个角。</p>
 */
public class BehaviorRecorder extends Module {

    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("HH:mm:ss.SSS");

    private final SettingGroup sgGeneral = settings.getDefaultGroup();

    private final Setting<Boolean> recordMovement = sgGeneral.add(new BoolSetting.Builder()
        .name("记录移动")
        .description("记录位置/朝向/潜行的变化（每 tick 检查，变化时才写）。")
        .defaultValue(true)
        .build());

    private final Setting<Boolean> recordPlaces = sgGeneral.add(new BoolSetting.Builder()
        .name("记录放置")
        .description("记录右键方块包（放置动作）。")
        .defaultValue(true)
        .build());

    private final Setting<Boolean> recordBreaks = sgGeneral.add(new BoolSetting.Builder()
        .name("记录破坏")
        .description("记录破坏方块包。")
        .defaultValue(true)
        .build());

    private final Setting<Boolean> recordElytra = sgGeneral.add(new BoolSetting.Builder()
        .name("记录鞘翅")
        .description("记录鞘翅动作：张翅(ELYTRA_ON)、收翅/滑翔状态切换(GLIDE)、烟花助推(BOOST)、胸甲/鞘翅换装(ARMOR_CHEST)，并在飞行中的位置行加 glide=1 标记。")
        .defaultValue(true)
        .build());

    private final Setting<Boolean> onlyInsideProjection = sgGeneral.add(new BoolSetting.Builder()
        .name("只在投影附近记录")
        .description("只记录目标落在「投影外接范围外扩 N 格」之内的动作，过滤无关操作。")
        .defaultValue(true)
        .build());

    private final Setting<Integer> projectionMargin = sgGeneral.add(new IntSetting.Builder()
        .name("投影外扩格数")
        .description("判定「投影附近」时向外扩的格数。")
        .defaultValue(8).min(0).sliderRange(0, 32)
        .visible(this.onlyInsideProjection::get)
        .build());

    private final Setting<Integer> flushEvery = sgGeneral.add(new IntSetting.Builder()
        .name("刷盘行数")
        .description("累积多少行写一次磁盘。")
        .defaultValue(8).min(1).sliderRange(1, 64)
        .build());

    // ==================== 运行时状态 ====================

    private final List<String> buffer = new ArrayList<>();
    private Path logPath = null;
    private long lastFlush = 0L;
    private long tick = 0L;

    /** 上一 tick 的玩家快照，用于只在变化时记录。 */
    private boolean hasPrev = false;
    private double prevX;
    private double prevY;
    private double prevZ;
    private float prevYaw;
    private float prevPitch;
    private boolean prevSneak;
    private boolean prevOnGround;
    private int prevSelectedSlot = -1;

    /** 鞘翅检测是否已初始化基线（与移动快照解耦，移动开关关闭时仍能记录鞘翅）。 */
    private boolean elytraInit = false;
    private boolean prevGliding = false;
    private String prevChestItem = "";
    /** PlayerInventory 槽位：36=靴 37=腿 38=胸甲/鞘翅 39=盔。 */
    private static final int CHEST_SLOT = 38;

    /** 本 tick 是否已经有实质动作（避免移动噪声淹没动作）。 */
    private boolean actedThisTick = false;

    /**
     * 待补记朝向的放置。
     *
     * <p>右键包的方块状态要等客户端下一 tick 应用了
     * {@code BlockUpdateS2CPacket} 才读得到，在发包瞬间读只会得到空气。
     * 所以这里先记下坐标，下一 tick 再读真实方块状态、把朝向补写成一行 FACING。</p>
     */
    private BlockPos pendingFacingLog = null;

    /** 空中段追踪：离地时 +1 作为段 id（JUMP/STEP_OFF 开启、LAND 关闭，便于配对）；
     *  airborneMinVy 累积空中帧最负的竖直速度，即「落地前最后一刻的下冲速度」（真实冲击速度，
     *  因为落地瞬间 velocity.y 已被碰撞清零，不能直接取）。 */
    private int airborneId = 0;
    private double airborneMinVy = 0.0;

    /**
     * 开启模块瞬间的玩家位置 = 整份记录的「坐标原点」。
     *
     * <p>只写进 NOTE 行，动作行仍保持绝对坐标；换算成偏移是「复刻建筑」在载入时做的。
     * 这样老记录（没有 anchor）仍能按绝对坐标复刻，新记录则与位置无关。</p>
     */
    private boolean hasAnchor = false;
    private double anchorX = 0.0;
    private double anchorY = 0.0;
    private double anchorZ = 0.0;

    /**
     * 「破坏前看到的方块」缓存：pos → 方块名。
     *
     * <p>修掉一个真实缺陷：破坏包到达时，客户端预测已经把该方块从本地世界移除了，
     * 于是直接读 {@code world.getBlockState(pos)} 只会得到「空气」——这正是之前
     * 15 条 BREAK 记录全部 {@code block=空气} 的原因（坐标本身是对的）。</p>
     *
     * <p>做法：每 tick 把玩家周围一小块范围内<b>非空气</b>的方块记进缓存（只增不删），
     * 破坏时优先查缓存，就能还原「到底敲掉的是什么」。</p>
     */
    private final java.util.Map<BlockPos, String> seenBlocks = new java.util.HashMap<>();

    /** 缓存的投影外接包围盒（用于「只在投影附近记录」）。 */
    private boolean boundsReady = false;
    private int boundMinX;
    private int boundMinY;
    private int boundMinZ;
    private int boundMaxX;
    private int boundMaxY;
    private int boundMaxZ;

    public BehaviorRecorder() {
        super(Addon.CATEGORY, "行为记录",
            "记录你在投影范围内的移动/潜行/转头/放置，用于分析你的建筑习惯。每次开启生成一个新日志。");
    }

    // ==================== 生命周期 ====================

    @Override
    public void onActivate() {
        this.buffer.clear();
        this.tick = 0;
        this.hasPrev = false;
        this.elytraInit = false;
        this.airborneId = 0;
        this.airborneMinVy = 0.0;
        this.logPath = null;
        this.seenBlocks.clear();
        openLog();
        refreshBounds();

        // 记下开启瞬间的玩家位置，作为整份记录的「坐标原点」。
        // 之后所有位置都写成相对它的偏移，于是复刻时只要站到新场地的对应起点，
        // 就能在别的位置（甚至别的地图）重建，不再绑定绝对坐标。
        if (this.mc.player != null) {
            this.anchorX = this.mc.player.getX();
            this.anchorY = this.mc.player.getY();
            this.anchorZ = this.mc.player.getZ();
            this.hasAnchor = true;
        }

        WorldSchematic sw = SchematicWorldHandler.getSchematicWorld();
        SchematicPlacement p = findPlacement();

        note("会话开始");
        if (this.hasAnchor) {
            note("锚点 anchor=" + fmt(this.anchorX) + "," + fmt(this.anchorY) + "," + fmt(this.anchorZ));
        }
        note("投影世界=" + (sw == null ? "无" : "OK")
            + " 选中投影=" + (p == null ? "无" : safeName(p)));

        if (p != null) {
            var boxes = p.getSubRegionBoxes(
                fi.dy.masa.litematica.schematic.placement.SubRegionPlacement.RequiredEnabled.PLACEMENT_ENABLED);
            note("子区域数=" + boxes.size());
            for (var e : boxes.entrySet()) {
                BlockPos p1 = e.getValue() == null ? null : e.getValue().getPos1();
                BlockPos p2 = e.getValue() == null ? null : e.getValue().getPos2();
                if (p1 == null || p2 == null) {
                    continue;
                }
                note("区域 " + e.getKey()
                    + " x[" + Math.min(p1.getX(), p2.getX()) + "," + Math.max(p1.getX(), p2.getX()) + "]"
                    + " y[" + Math.min(p1.getY(), p2.getY()) + "," + Math.max(p1.getY(), p2.getY()) + "]"
                    + " z[" + Math.min(p1.getZ(), p2.getZ()) + "," + Math.max(p1.getZ(), p2.getZ()) + "]");
            }
        }

        info("行为记录已开启。日志：%s", this.logPath == null ? "(写入失败)" : this.logPath.toString());
    }

    @Override
    public void onDeactivate() {
        note("会话结束：共 " + this.tick + " tick");
        flush(true);
    }

    private SchematicPlacement findPlacement() {
        SchematicPlacementManager mgr = DataManager.getSchematicPlacementManager();
        if (mgr == null) {
            return null;
        }
        SchematicPlacement p = mgr.getSelectedSchematicPlacement();
        if (p == null) {
            var all = mgr.getAllSchematicsPlacements();
            if (all != null) {
                for (SchematicPlacement c : all) {
                    if (c != null && c.isEnabled()) {
                        p = c;
                        break;
                    }
                }
            }
        }
        return p;
    }

    private String safeName(SchematicPlacement p) {
        try {
            return p.getName();
        } catch (Throwable t) {
            return "?";
        }
    }

    // ==================== 事件 ====================

    @EventHandler
    private void onTick(TickEvent.Post event) {
        if (!isActive() || this.mc.player == null || this.mc.level == null) {
            return;
        }

        this.tick++;
        this.actedThisTick = false;

        rememberNearbyBlocks();
        flushPendingFacing();

        if (!recordMovement.get()) {
            return;
        }

        LocalPlayer p = this.mc.player;

        double x = p.getX();
        double y = p.getY();
        double z = p.getZ();
        float yaw = p.getYRot();
        float pitch = p.getXRot();
        boolean sneak = p.isShiftKeyDown();
        boolean ground = p.onGround();
        int slot = selectedSlot();

        // ---- 鞘翅动作检测（张/收翅状态、换装），与移动开关解耦 ----
        if (recordElytra.get()) {
            detectElytra(p);
        }

        if (!this.hasPrev) {
            remember(x, y, z, yaw, pitch, sneak, ground, slot);
            return;
        }

        StringBuilder changed = new StringBuilder();

        if (Math.abs(x - this.prevX) > 1.0E-4 || Math.abs(y - this.prevY) > 1.0E-4
            || Math.abs(z - this.prevZ) > 1.0E-4) {
            changed.append("move=1 ");
        }
        if (Math.abs(yaw - this.prevYaw) > 0.01F) {
            changed.append("yaw=1 ");
        }
        if (Math.abs(pitch - this.prevPitch) > 0.01F) {
            changed.append("pitch=1 ");
        }
        if (sneak != this.prevSneak) {
            changed.append("sneak=").append(sneak ? "ON " : "OFF ");
        }
        // 着地状态切换：离地且竖直速度为正(≈起跳冲量)记为 JUMP，否则记为走下/掉落 STEP_OFF；
        // 落地(0->1)记为 LAND。三者都带实时 yaw/pitch 前缀(可还原起跳朝向)、sprint=疾跑标志、
        // ep=空中段 id(JUMP/STEP_OFF 开、LAND 关,便于配对)。LAND 的 vy 取「落地前最后一刻的最低下冲速度」
        // (落地瞬间 velocity.y 已被碰撞清零,故须在空中帧累积 min,这才是真实的冲击速度)。
        if (ground != this.prevOnGround) {
            double vy = p.getDeltaMovement().y;
            boolean sprint = p.isSprinting();
            if (ground) {
                write("LAND vy=" + fmt(this.airborneMinVy)
                    + " sprint=" + (sprint ? 1 : 0)
                    + " ep=" + this.airborneId);
                this.airborneId = 0;
                this.airborneMinVy = 0.0;
            } else {
                this.airborneId++;
                this.airborneMinVy = vy;
                if (vy > 0.15) {
                    write("JUMP vy=" + fmt(vy)
                        + " sprint=" + (sprint ? 1 : 0)
                        + " ep=" + this.airborneId);
                } else {
                    write("STEP_OFF vy=" + fmt(vy)
                        + " sprint=" + (sprint ? 1 : 0)
                        + " ep=" + this.airborneId);
                }
            }
            this.actedThisTick = true;
        }
        // 仍在空中：累积最负的竖直速度，作为落地冲击速度
        if (!ground && this.airborneId != 0) {
            this.airborneMinVy = Math.min(this.airborneMinVy, p.getDeltaMovement().y);
        }
        if (recordElytra.get() && p.isFallFlying()) {
            changed.append("glide=1 ");
        }
        // 位置变化时也把是否有支撑记下来，方便看「是站在已建方块上还是悬空」
        if (changed.indexOf("move=1") >= 0) {
            BlockPos feet = p.blockPosition();
            changed.append("footBlock=").append(blockName(feet.below())).append(' ');
            changed.append("schemUnderFoot=").append(schemName(feet.below())).append(' ');
        }

        if (changed.length() > 0) {
            // 同一 tick 已有动作时，位置记录降级为短格式，避免淹没动作
            write("POS " + changed.toString().trim());
        }

        remember(x, y, z, yaw, pitch, sneak, ground, slot);
    }

    @EventHandler
    private void onSend(PacketEvent.Send event) {
        if (!isActive() || this.mc.player == null || this.mc.level == null) {
            return;
        }

        // ---- 放置 / 右键方块 ----
        if (recordPlaces.get() && event.packet instanceof ServerboundUseItemOnPacket pkt) {
            handleInteract(pkt);
            return;
        }

        // ---- 破坏 ----
        if (recordBreaks.get() && event.packet instanceof ServerboundPlayerActionPacket pkt) {
            handleAction(pkt);
        }

        // ---- 鞘翅：张翅指令（收翅不发包，由 isGliding 状态切换记录）----
        if (recordElytra.get() && event.packet instanceof ServerboundPlayerCommandPacket cp
            && cp.getAction() == ServerboundPlayerCommandPacket.Action.START_FALL_FLYING) {
            write("ELYTRA_ON");
            this.actedThisTick = true;
            return;
        }

        // ---- 鞘翅：烟花助推（右键使用烟花火箭）----
        if (recordElytra.get() && event.packet instanceof ServerboundUseItemPacket ip) {
            ItemStack held = ip.getHand() == InteractionHand.MAIN_HAND
                ? this.mc.player.getMainHandItem()
                : this.mc.player.getOffhandItem();
            if ("minecraft:firework_rocket".equals(itemId(held))) {
                write("BOOST hand=" + handName(ip.getHand()) + " item=" + itemName(held));
                this.actedThisTick = true;
            }
            return;
        }
    }

    private void handleInteract(ServerboundUseItemOnPacket pkt) {
        LocalPlayer p = this.mc.player;
        BlockHitResult hit = pkt.getHitResult();
        BlockPos clicked = hit.getBlockPos();
        Direction side = hit.getDirection();
        Vec3 hitVec = hit.getLocation();

        // 新方块会落在被点方块的 side 方向那一格
        BlockPos landPos = clicked.relative(side);

        ItemStack held = p.getMainHandItem();
        boolean isBlock = held.getItem() instanceof BlockItem;

        if (!isBlock) {
            if (inRange(clicked)) {
                write("USE hand=" + handName(pkt.getHand())
                    + " item=" + itemName(held)
                    + " clicked=" + pos(clicked) + " side=" + side
                    + " clickSchem=" + schemName(clicked)
                    + " clickMatch=" + matchAt(clicked)
                    + " rel=" + rel(clicked)
                    + " dist=" + fmt(p.getEyePosition().distanceTo(Vec3.atCenterOf(clicked))));
                this.actedThisTick = true;
            }
            return;
        }

        // 记录放置前该格原本是什么（用来分辨"往空气里放"还是"替换/覆盖"）
        String landBefore = this.mc.level.getBlockState(landPos).getBlock().getName().getString();

        // ★ 玩家眼睛到「准星命中的那个表面上的点」的直线距离。
        //   与 dist 的区别：dist 量的是眼睛到方块中心，这里是眼睛到实际命中点，
        //   更能反映「伸手」的真实长度（也用于反推该站多远才够得着）。
        double hitDist = p.getEyePosition().distanceTo(hitVec);

        // 朝向要等下一 tick 世界更新后才能读到，这里先排队
        this.pendingFacingLog = landPos;

        write("PLACE item=" + itemName(held) + " itemId=" + itemId(held)
            + " clicked=" + pos(clicked) + " side=" + side
            + " land=" + pos(landPos)
            + " landBefore=" + landBefore
            + " landSchem=" + schemName(landPos)
            + " landMatch=" + matchAt(landPos)
            + " dist=" + fmt(p.getEyePosition().distanceTo(Vec3.atCenterOf(landPos)))
            + " hitDist=" + fmt(hitDist)
            + " rel=" + rel(landPos)
            + " hit=" + fmt(hitVec.x) + "," + fmt(hitVec.y) + "," + fmt(hitVec.z)
            + " sneak=" + (p.isShiftKeyDown() ? 1 : 0));
        this.actedThisTick = true;
    }

    /**
     * 补写上一 tick 放置方块的朝向。
     *
     * <p>格式：{@code FACING land=(x,y,z) facing=up|down|north|south|west|east}</p>
     *
     * <p>朝上/朝下/东西南北分别是 Minecraft 的 {@link Direction} 取值：
     * {@code up=+Y(上) down=-Y(下) north=-Z(北) south=+Z(南) west=-X(西) east=+X(东)}。
     * 对于漏斗这类用 {@code FACING_HOPPER} 属性、且语义是「流向哪边」的方块，
     * 额外用 {@code to=} 标注它输出的方向。</p>
     */
    private void flushPendingFacing() {
        BlockPos pos = this.pendingFacingLog;

        if (pos == null) {
            return;
        }

        this.pendingFacingLog = null;

        try {
            BlockState s = this.mc.level.getBlockState(pos);

            if (s.isAir()) {
                return; // 还没更新到，或放置被服务端拒绝
            }

            Property<?> prop = findFacingProperty(s);

            if (!(prop instanceof EnumProperty<?> ep)) {
                write("FACING land=" + pos(pos) + " facing=none"
                    + " block=" + s.getBlock().getName().getString());
                return;
            }

            Object v = s.getValue(ep);
            String dir = v instanceof Direction d ? d.getSerializedName() : String.valueOf(v);

            StringBuilder sb = new StringBuilder("FACING land=").append(pos(pos))
                .append(" facing=").append(dir)
                .append(" prop=").append(prop.getName())
                .append(" block=").append(s.getBlock().getName().getString());

            // 漏斗的 FACING 语义是「输出方向」，单列出来便于分析漏斗链
            if (v instanceof Direction d) {
                sb.append(" to=").append(d.getSerializedName());
            }

            write(sb.toString());
        } catch (Throwable t) {
            error("补记朝向失败 @ " + pos(pos) + ": " + t);
        }
    }

    /** 在方块状态里找「朝向」属性：优先 FACING_HOPPER / HOPPER_FACING，其次 FACING / AXIS。 */
    private Property<?> findFacingProperty(BlockState s) {        for (Property<?> prop : s.getProperties()) {
            String n = prop.getName();

            if (n.equals("facing") || n.equals("hopper_facing") || n.equals("facing_hopper")) {
                return prop;
            }
        }

        // 活板门 / 楼梯等的 FACING 已在上一步命中；这里兜底到水平朝向类属性
        for (Property<?> prop : s.getProperties()) {
            String n = prop.getName();

            if (n.equals("rotation") || n.equals("axis")) {
                return prop;
            }
        }

        return null;
    }

    private void handleAction(ServerboundPlayerActionPacket pkt) {
        LocalPlayer p = this.mc.player;
        BlockPos pos = pkt.getPos();
        String action = pkt.getAction() == null ? "?" : pkt.getAction().name();

        if (!inRange(pos)) {
            return;
        }

        // 只记意图明确的：中止包（每 tick 刷）跳过
        if ("ABORT_DESTROY_BLOCK".equals(action)) {
            return;
        }

        write("BREAK action=" + action
            + " pos=" + pos(pos)
            + " side=" + pkt.getDirection()
            + " block=" + breakBlockName(pos)
            + " schem=" + schemName(pos)
            + " match=" + matchAt(pos)
            + " dist=" + fmt(p.getEyePosition().distanceTo(Vec3.atCenterOf(pos)))
            + " rel=" + rel(pos)
            + " sneak=" + (p.isShiftKeyDown() ? 1 : 0));
        this.actedThisTick = true;
    }

    /**
     * 鞘翅动作检测（每 tick 调用）：张/收翅状态切换 + 胸甲/鞘翅换装。
     *
     * <ul>
     *   <li>{@code GLIDE state=ON/OFF}：来自 {@link LocalPlayer#isFallFlying()} 状态变化。
     *       张翅指令(START_FALL_FLYING)与 GLIDE ON 基本同时发生，互为印证；收翅无对应发包，
     *       只能用状态切换兜底记录。</li>
     *   <li>{@code ARMOR_CHEST old=.. new=.. isElytra=..}：胸甲槽(38)物品变化，换上/换下鞘翅都记。</li>
     * </ul>
     */
    private void detectElytra(LocalPlayer p) {
        boolean gliding = p.isFallFlying();
        String chest = chestId(p);

        if (!this.elytraInit) {
            this.prevGliding = gliding;
            this.prevChestItem = chest;
            this.elytraInit = true;
            return;
        }

        if (gliding != this.prevGliding) {
            Vec3 v = p.getDeltaMovement();
            write("GLIDE state=" + (gliding ? "ON" : "OFF")
                + " speed=" + fmt(Math.hypot(v.x, v.z))
                + " vy=" + fmt(v.y)
                + " glideTicks=" + p.getFallFlyingTicks());
            this.prevGliding = gliding;
            this.actedThisTick = true;
        }

        if (!chest.equals(this.prevChestItem)) {
            write("ARMOR_CHEST old=" + this.prevChestItem + " new=" + chest
                + " isElytra=" + ("minecraft:elytra".equals(chest) ? 1 : 0));
            this.prevChestItem = chest;
            this.actedThisTick = true;
        }
    }

    /** 胸甲槽(38)当前物品注册表 ID（空槽返回 "minecraft:air"）。 */
    private String chestId(LocalPlayer p) {
        try {
            ItemStack s = p.getInventory().getItem(CHEST_SLOT);
            return s.isEmpty() ? "minecraft:air" : itemId(s);
        } catch (Throwable t) {
            return "?";
        }
    }

    /**
     * 每 tick 把玩家周围 6 格内<b>非空气</b>的方块记进 {@link #seenBlocks}。
     *
     * <p>破坏包到达时方块可能已被客户端预测移除，靠这份缓存才能在 BREAK 记录里
     * 还原「敲掉的到底是什么」。只增不删，因此不会因为方块刚被移除就丢失信息。</p>
     */
    private void rememberNearbyBlocks() {
        if (this.mc.level == null || this.mc.player == null) {
            return;
        }

        BlockPos c = this.mc.player.blockPosition();
        for (BlockPos pos : BlockPos.betweenClosed(c.offset(-6, -4, -6), c.offset(6, 4, 6))) {
            BlockState s = this.mc.level.getBlockState(pos);
            if (s.isAir()) {
                continue;
            }
            this.seenBlocks.put(pos.immutable(), s.getBlock().getName().getString());
        }
    }

    /** 破坏前缓存的方块名；缓存没有则退回当前世界状态。 */
    private String breakBlockName(BlockPos pos) {
        String cached = this.seenBlocks.get(pos);
        return cached != null ? cached : blockName(pos);
    }

    // ==================== 与投影的关系 ====================

    private WorldSchematic schem() {
        return SchematicWorldHandler.getSchematicWorld();
    }

    private BlockState schemState(BlockPos pos) {
        WorldSchematic sw = schem();
        return sw == null ? null : sw.getBlockState(pos);
    }

    /** 投影在该位置的方块名（AIR 表示投影这里是空气）。 */
    private String schemName(BlockPos pos) {
        BlockState s = schemState(pos);
        if (s == null) {
            return "?";
        }
        return s.isAir() ? "AIR" : s.getBlock().getName().getString();
    }

    /** 世界当前方块是否已经与投影一致。 */
    private String matchAt(BlockPos pos) {
        BlockState want = schemState(pos);
        if (want == null) {
            return "?";
        }
        BlockState cur = this.mc.level.getBlockState(pos);
        if (want.isAir()) {
            return cur.isAir() ? "Y" : "N";
        }
        return cur.getBlock() == want.getBlock() ? "Y" : "N";
    }

    private String blockName(BlockPos pos) {
        return this.mc.level.getBlockState(pos).getBlock().getName().getString();
    }

    /**
     * 物品的注册表 ID（形如 {@code minecraft:hopper}）。
     *
     * <p>译名会随语言文件变化，而方块名与物品名的翻译键还可能不同；注册表 ID 是唯一且稳定的，
     * 「复刻建筑」优先用它来还原该放什么，译名只作为旧记录的兜底。</p>
     */
    private String itemId(ItemStack stack) {
        if (stack == null || stack.isEmpty()) {
            return "?";
        }
        return net.minecraft.core.registries.BuiltInRegistries.ITEM.getKey(stack.getItem()).toString();
    }

    /** 目标相对玩家脚下格的偏移，例如 rel=(1,0,-2)：目标在玩家右前下方 2 格。 */
    private String rel(BlockPos target) {
        BlockPos feet = this.mc.player.blockPosition();
        return "(" + (target.getX() - feet.getX())
            + "," + (target.getY() - feet.getY())
            + "," + (target.getZ() - feet.getZ()) + ")";
    }

    /** 是否在「投影范围外扩 N 格」之内。用缓存的范围包围盒，避免每个包都重查。 */
    private boolean inRange(BlockPos pos) {
        if (!onlyInsideProjection.get()) {
            return true;
        }
        if (!this.boundsReady) {
            return true; // 没投影/没取到范围时不筛
        }

        int m = projectionMargin.get();
        return pos.getX() >= this.boundMinX - m && pos.getX() <= this.boundMaxX + m
            && pos.getY() >= this.boundMinY - m && pos.getY() <= this.boundMaxY + m
            && pos.getZ() >= this.boundMinZ - m && pos.getZ() <= this.boundMaxZ + m;
    }

    /** 重新抓取投影范围（外接包围盒），失败则标记为不可用。 */
    private void refreshBounds() {
        this.boundsReady = false;

        SchematicPlacement p = findPlacement();
        if (p == null) {
            return;
        }

        try {
            var boxes = p.getSubRegionBoxes(
                fi.dy.masa.litematica.schematic.placement.SubRegionPlacement.RequiredEnabled.PLACEMENT_ENABLED);
            int minX = Integer.MAX_VALUE;
            int minY = Integer.MAX_VALUE;
            int minZ = Integer.MAX_VALUE;
            int maxX = Integer.MIN_VALUE;
            int maxY = Integer.MIN_VALUE;
            int maxZ = Integer.MIN_VALUE;
            boolean any = false;

            for (var b : boxes.values()) {
                if (b == null) {
                    continue;
                }

                BlockPos p1 = b.getPos1();
                BlockPos p2 = b.getPos2();
                if (p1 == null || p2 == null) {
                    continue;
                }

                any = true;
                minX = Math.min(minX, Math.min(p1.getX(), p2.getX()));
                minY = Math.min(minY, Math.min(p1.getY(), p2.getY()));
                minZ = Math.min(minZ, Math.min(p1.getZ(), p2.getZ()));
                maxX = Math.max(maxX, Math.max(p1.getX(), p2.getX()));
                maxY = Math.max(maxY, Math.max(p1.getY(), p2.getY()));
                maxZ = Math.max(maxZ, Math.max(p1.getZ(), p2.getZ()));
            }

            if (any) {
                this.boundMinX = minX;
                this.boundMinY = minY;
                this.boundMinZ = minZ;
                this.boundMaxX = maxX;
                this.boundMaxY = maxY;
                this.boundMaxZ = maxZ;
                this.boundsReady = true;
            }
        } catch (Throwable ignored) {
        }
    }

    // ==================== 日志 ====================

    private void openLog() {
        try {
            Path dir = FabricLoader.getInstance().getGameDir().resolve("fuyi");
            Files.createDirectories(dir);
            String ts = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss"));
            this.logPath = dir.resolve("behavior_" + ts + ".log");
            Files.writeString(this.logPath, "", StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
            write("NOTE file=" + this.logPath);
            flush(true);
        } catch (Throwable t) {
            this.logPath = null;
            System.out.println("[fuyi-behavior] 无法创建日志文件: " + t);
        }
    }

    private void note(String msg) {
        write("NOTE " + msg);
    }

    /** 统一出口：加时间戳与玩家快照，再入缓冲。 */
    private void write(String payload) {
        if (this.logPath == null) {
            return;
        }

        String line;
        if (this.mc.player == null) {
            line = "[" + LocalDateTime.now().format(TS) + "][t" + this.tick + "] " + payload;
        } else {
            LocalPlayer p = this.mc.player;
            line = "[" + LocalDateTime.now().format(TS) + "][t" + this.tick + "]"
                + " @(" + fmt(p.getX()) + "," + fmt(p.getY()) + "," + fmt(p.getZ()) + ")"
                + " yaw=" + fmt(p.getYRot()) + " pitch=" + fmt(p.getXRot())
                + " sneak=" + (p.isShiftKeyDown() ? 1 : 0)
                + " slot=" + selectedSlot()
                + " | " + payload;
        }

        this.buffer.add(line);

        if (this.buffer.size() >= flushEvery.get()) {
            flush(false);
        }
    }

    private void flush(boolean force) {
        if (this.logPath == null || this.buffer.isEmpty()) {
            return;
        }
        if (!force && System.currentTimeMillis() - this.lastFlush < 1500L) {
            return;
        }

        try (BufferedWriter w = Files.newBufferedWriter(this.logPath, StandardCharsets.UTF_8,
            StandardOpenOption.CREATE, StandardOpenOption.APPEND)) {
            for (String l : this.buffer) {
                w.write(l);
                w.newLine();
            }
            this.buffer.clear();
            this.lastFlush = System.currentTimeMillis();
        } catch (Throwable t) {
            this.buffer.clear(); // 日志失败绝不影响游戏
        }
    }

    // ==================== 小工具 ====================

    private void remember(double x, double y, double z, float yaw, float pitch,
                          boolean sneak, boolean ground, int slot) {
        this.hasPrev = true;
        this.prevX = x;
        this.prevY = y;
        this.prevZ = z;
        this.prevYaw = yaw;
        this.prevPitch = pitch;
        this.prevSneak = sneak;
        this.prevOnGround = ground;
        this.prevSelectedSlot = slot;
    }

    private int selectedSlot() {
        try {
            return DV.of(McApi.class).getSelectedSlot(this.mc.player.getInventory());
        } catch (Throwable t) {
            return -1;
        }
    }

    private static String pos(BlockPos p) {
        return "(" + p.getX() + "," + p.getY() + "," + p.getZ() + ")";
    }

    private static String fmt(double d) {
        return String.format(java.util.Locale.ROOT, "%.2f", d);
    }

    private static String itemName(ItemStack s) {
        return s.isEmpty() ? "EMPTY" : s.getHoverName().getString();
    }

    private static String handName(InteractionHand h) {
        return h == null ? "?" : h.name();
    }
}
