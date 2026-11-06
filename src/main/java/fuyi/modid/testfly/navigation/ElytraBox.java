package fuyi.modid.testfly.navigation;

/**
 * 鞘翅「接受盒」解算（纯逻辑、零依赖，devtest 可自测）—— 2.0.246（借 ④）。
 *
 * <p><b>为什么要它</b>：2026-09-16 20:09 实跑日志实证 —— 引擎每 tick 写出去的速度<b>并不等于人实际飞的速度</b>：
 * <pre>
 *   FlyLog: dir(yaw=177.2 pitch=0.0 spd=0.60)   →  vel(x=-0.06 y=0.00 z=-1.15)   （水平是命令值的 1.9 倍）
 *   FlyLog: dir(yaw=0.0   pitch=-90.0 spd=1.70) →  vel(x=0.00  y=-1.06 z=0.00)   （命令向上、实际向下）
 *   YTrace: 每 tick 写 setY=+1.7000，velYBefore 却从 -0.30 一路跌到 -1.42（连续 16 tick 注入完全无效）
 * </pre>
 * 根因：原版 {@code PlayerEntity.travel} 的滑翔分支会拿「上一 tick 速度 + 视角」<b>重算</b>速度，
 * 我们写的整向量只是它的输入之一；而服务端（Grim 系）对鞘翅的位移检查是<b>相对它自己的模拟结果</b>的每轴容差盒 ——
 * 写一个"盒外"的速度，服务端要么拉回、要么让它的模拟主导，于是命令与实际脱钩。
 *
 * <p><b>做法</b>（照搬 OpenKalama {@code ElytraExtra.agC/agx} + SlimefunHelper {@code YCorner}）：
 * <ol>
 *   <li>{@link #simulateGlide}：用「上一 tick 速度 + 视角」模拟原版滑翔一步 → <b>不注入时这一 tick 会怎么动</b>（sim）；</li>
 *   <li>{@link #box}：把两个方向向量（我们<b>请求</b>的朝向 + 玩家<b>实际</b>视角）各按 {@link #SLACK}=0.05 松弛、
 *       乘上 {@code min(盒尺寸, |v|)} 后相加，再相对 sim 摊出每轴 [lo,hi] —— 这就是服务端愿意接受的范围；</li>
 *   <li>{@link #clampInto} / {@link #corner}：把我们想注入的速度<b>夹进盒里</b>（或按想要的方向推到盒边）。
 *       写出去的速度于是落在服务端接受的盒子内，命令与实际不再脱钩；竖直方向另有 {@code yCap} 封顶
 *       （YCorner 默认 8.0 格/tick=160m/s，我们给 2.5 足够换层又不会失控）。</li>
 * </ol>
 *
 * <p><b>棘轮效应</b>：盒尺寸 = {@code min(1.65, |v|)} → 速度越大盒越大，于是竖直速度可以逐 tick 往上棘轮，
 * 这就是 yclimb 能在几 tick 内把 Y 拉到 8 格/tick 的原因；我们靠它拿到比"写死 1.7"更靠谱的爬升/救高权限。
 *
 * <p><b>注意</b>：盒模拟的是<b>服务端</b>的物理，所以 {@code gravity} 一律给 0.08 —— 即使客户端那边
 * （2.0.245 的②水平无重力）把重力压掉了，服务端的期望值仍是 0.08；盒子语义正是"相对服务端模拟的容差"。
 */
public final class ElytraBox {

    /** 每个方向向量的每轴松弛（OpenKalama {@code var8 = 0.05}）。 */
    public static final double SLACK = 0.05;
    /** 角点填充留的安全边（YCorner 用 0.01，OpenKalama agx 用 0.002 —— 取保守的那个）。 */
    public static final double EDGE = 0.01;
    /** 盒尺寸默认上限（OpenKalama {@code autoRescaleFireworkAmount} 默认 1.65）。 */
    public static final double AMOUNT = 1.65;
    /** 竖直封顶（格/tick）。YCorner 默认 8.0=160m/s；我们只需要换层与救高，2.5 足够且更稳。 */
    public static final double Y_CAP = 2.5;

    private ElytraBox() {
    }

    /**
     * 视角/朝向 → 单位方向向量，分量顺序 {@code [x,y,z]}。
     * 与原版 {@code getRotationVector} 同约定：pitch 负 = 朝上，yaw 顺时针（-Z 为 0°）。
     */
    public static double[] unit(double yawDeg, double pitchDeg) {
        double ry = Math.toRadians(yawDeg);
        double rp = Math.toRadians(pitchDeg);
        double cp = Math.cos(rp);
        return new double[]{-Math.sin(ry) * cp, -Math.sin(rp), Math.cos(ry) * cp};
    }

    /** 方向向量 → 俯仰角（度，负 = 朝上）。等价 OpenKalama {@code EntityUtils.rotationToPitch}。 */
    public static double pitchOf(double x, double y, double z) {
        return -Math.toDegrees(Math.atan2(y, Math.hypot(x, z)));
    }

    /**
     * 原版滑翔物理一步：给定「上一 tick 速度」{@code (vx,vy,vz)}、「朝向单位向量」{@code (rx,ry,rz)} 与重力，
     * 返回"不做任何注入时这一 tick 的结果速度"。逐行等价 OpenKalama {@code EntityUtils.calculateGlidingVelocity}
     * （即原版 {@code PlayerEntity.travel} 滑翔分支的数学）。
     */
    public static double[] simulateGlide(double vx, double vy, double vz,
                                         double rx, double ry, double rz, double gravity) {
        double pitch = Math.toRadians(pitchOf(rx, ry, rz));
        double horizRot = Math.hypot(rx, rz);
        double hSpeed = Math.hypot(vx, vz);
        double cos2 = Math.cos(pitch) * Math.cos(pitch);
        double y = vy + gravity * (cos2 * 0.75 - 1.0);
        double x = vx;
        double z = vz;
        // ① 下滑时沿朝向再送一点（原版 y<0 分支）
        if (y < 0.0 && horizRot > 0.0) {
            double a = y * -0.1 * cos2;
            x += rx * a / horizRot;
            y += a;
            z += rz * a / horizRot;
        }
        // ② 抬头（pitch<0）时的升力（原版抬头分支，竖直增益 3.2）
        if (pitch < 0.0 && horizRot > 0.0) {
            double b = hSpeed * -Math.sin(pitch) * 0.04;
            x += -rx * b / horizRot;
            y += b * 3.2;
            z += -rz * b / horizRot;
        }
        // ③ 水平方向朝视角收敛 10%
        if (horizRot > 0.0) {
            double k = hSpeed / horizRot;
            x += (rx * k - x) * 0.1;
            z += (rz * k - z) * 0.1;
        }
        return new double[]{x * 0.99, y * 0.98, z * 0.99};
    }

    /** 每轴允许范围（相对服务端模拟 sim 摊出来的绝对速度区间）。 */
    public static final class Box {
        public static final Box INVALID = new Box();
        public final boolean valid;
        public final double[] lo;
        public final double[] hi;

        private Box() {
            this.valid = false;
            this.lo = new double[]{0, 0, 0};
            this.hi = new double[]{0, 0, 0};
        }

        public Box(double[] lo, double[] hi) {
            this.valid = true;
            this.lo = lo;
            this.hi = hi;
        }

        public boolean empty() {
            return !valid || lo[0] > hi[0] || lo[1] > hi[1] || lo[2] > hi[2];
        }

        @Override
        public String toString() {
            if (!valid) return "invalid";
            return String.format("x[%.3f,%.3f] y[%.3f,%.3f] z[%.3f,%.3f]",
                lo[0], hi[0], lo[1], hi[1], lo[2], hi[2]);
        }
    }

    /**
     * 构造接受盒。
     *
     * @param vx,vy,vz 上一 tick（服务端已知）的速度
     * @param ax,ay,az 我们<b>请求</b>的朝向单位向量（引擎的 dirYaw/dirPitch）
     * @param lx,ly,lz 玩家<b>实际</b>视角单位向量（服务端看到的是这个）
     * @param sim      {@link #simulateGlide} 的结果
     * @param amount   盒尺寸（{@link #AMOUNT}）
     */
    public static Box box(double vx, double vy, double vz,
                          double ax, double ay, double az,
                          double lx, double ly, double lz,
                          double[] sim, double amount) {
        if (sim == null || sim.length < 3) return Box.INVALID;
        double len = Math.sqrt(vx * vx + vy * vy + vz * vz);
        double amt = Math.min(amount, len);          // 速度越小盒越小 → 逐 tick 棘轮
        if (!(amt > 1e-6)) return Box.INVALID;
        double[] v = {vx, vy, vz};
        double[] a = {ax, ay, az};
        double[] l = {lx, ly, lz};
        double[] lo = new double[3];
        double[] hi = new double[3];
        for (int i = 0; i < 3; i++) {
            double mn = (Math.min(-SLACK, a[i]) + Math.min(-SLACK, l[i])) * amt;
            double mx = (Math.max(SLACK, a[i]) + Math.max(SLACK, l[i])) * amt;
            mn = Math.max(-amt, mn);
            mx = Math.min(amt, mx);
            lo[i] = sim[i] + Math.min(0.0, mn - v[i]);
            hi[i] = sim[i] + Math.max(0.0, mx - v[i]);
        }
        return new Box(lo, hi);
    }

    /** 我们想注入的速度按轴夹进盒（盒外的部分一律压到盒边），竖直再按 {@code yCap} 封顶。 */
    public static double[] clampInto(Box b, double wx, double wy, double wz, double yCap) {
        if (b == null || !b.valid) return new double[]{wx, wy, wz};
        double[] out = {
            clamp(wx, b.lo[0], b.hi[0]),
            clamp(wy, b.lo[1], b.hi[1]),
            clamp(wz, b.lo[2], b.hi[2])
        };
        out[1] = clamp(out[1], -yCap, yCap);
        return out;
    }

    /**
     * 角点填充（YCorner / OpenKalama {@code agx}）：想要正 → 取盒上沿；想要负 → 取盒下沿；
     * 该轴不需要动（朝向分量为 0）→ 用模拟值。竖直方向用 {@code yCap} 封顶。
     */
    public static double[] corner(Box b, double[] sim, double ax, double ay, double az, double yCap) {
        if (b == null || !b.valid || sim == null || sim.length < 3) {
            return new double[]{ax, ay, az};
        }
        double[] a = {ax, ay, az};
        double[] out = new double[3];
        for (int i = 0; i < 3; i++) {
            out[i] = pick(a[i], sim[i], b.lo[i], b.hi[i]);
        }
        double cap = (yCap > 0.0 && Double.isFinite(yCap)) ? yCap : Double.MAX_VALUE;
        out[1] = clamp(out[1], -cap, cap);
        return out;
    }

    private static double pick(double want, double fallback, double lo, double hi) {
        if (want > 1e-6) return Math.max(lo, hi - EDGE);
        if (want < -1e-6) return Math.min(hi, lo + EDGE);
        return clamp(fallback, lo, hi);
    }

    /** 与 {@code MathHelper.clamp} 同语义的本地实现，保持本类零依赖。 */
    public static double clamp(double v, double lo, double hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }
}
