package fuyi.modid.testfly;

/**
 * ★2.6.98（用户要求）：聊天栏不再报进度，改在「古城目的地坐标」下方显示**当前环节**。
 *
 * <p>层级：主环节 → 子环节 → 细节（例如 飞行前往 → 降落 → 预备落地水）。
 * 颜色：运行中黄色、出错红色、完成绿色；完成的那一环节绿色闪烁几秒后消失，
 * 再换上新环节（新环节在闪烁期间先排队，闪完立刻接上）。
 *
 * <p>本类只存状态，不碰游戏逻辑；绘制在 {@code AncientCityFly.onRenderHud()}。
 */
public final class HudStatus {

    public enum State { RUNNING, ERROR, DONE }

    /** 绘制用快照。{@code blinkOn=false} 表示这一帧处于"熄灭"相位（完成闪烁）。 */
    public record Snapshot(String main, String sub, String detail, State state, boolean blinkOn) {
        public boolean empty() {
            return main == null || main.isEmpty();
        }
    }

    /** 完成环节绿色闪烁多久（毫秒）。 */
    private static final long DONE_BLINK_MS = 2500L;
    /** 绿/白快速闪烁的切换周期（毫秒）。 */
    private static final long BLINK_PERIOD_MS = 120L;

    private static String main = "";
    private static String sub = "";
    private static String detail = "";
    private static State state = State.RUNNING;

    /**
     * 出错标记。{@code HudStatus.error()} 只由"停下流程"的致命错误调用（模块内所有 error 都停止），
     * 所以这里锁住红字，直到下一次 {@link #clear()}（关模块/重新启用）才解除 ——
     * 不会被同一 tick 的常规进度立刻盖掉，用户一定能看到红字。
     */
    private static boolean errorLatched = false;

    /**
     * 非致命失败（例如图腾/烟花没补足、但流程继续）：把**当前主环节**标红并保留原因，
     * 直到主环节换名（下一阶段）才自动恢复黄色。与 {@link #errorLatched} 的区别是：
     * 它不会锁死到关模块，也不会挡住后续环节推进。
     */
    private static boolean phaseFailed = false;

    private static long doneAt = 0L;
    private static String doneMain = "";
    private static String doneSub = "";
    private static String doneDetail = "";

    /** 完成闪烁期间到来的新环节，闪完再接上。 */
    private static String pendingMain = null;
    private static String pendingSub = "";
    private static String pendingDetail = "";

    private HudStatus() {
    }

    /** 设置当前环节（运行中）。完成闪烁期间调用会排队，等闪完再显示。 */
    public static synchronized void set(String m, String s, String d) {
        String nm = m == null ? "" : m;
        String ns = s == null ? "" : s;
        String nd = d == null ? "" : d;
        long now = System.currentTimeMillis();
        if (errorLatched) {
            return;                       // 致命错误的红字优先，常规进度不许盖掉
        }
        if (phaseFailed) {
            if (nm.equals(main)) {
                sub = ns;                 // 同一环节里继续更新子环节，但保持红字和失败原因
                state = State.ERROR;
                return;
            }
            phaseFailed = false;          // 已换到下一环节 → 解除红字
        }
        if (doneAt > 0) {
            if (now - doneAt < DONE_BLINK_MS) {
                pendingMain = nm;
                pendingSub = ns;
                pendingDetail = nd;
                return;
            }
            doneAt = 0;
        }
        if (nm.equals(main) && ns.equals(sub) && nd.equals(detail) && state == State.RUNNING) {
            return;
        }
        main = nm;
        sub = ns;
        detail = nd;
        state = State.RUNNING;
        pendingMain = null;
    }

    /** 当前环节完成：变绿并闪烁 {@link #DONE_BLINK_MS}，然后换上新环节（若有）。 */
    public static synchronized void done() {
        if (main.isEmpty() || state == State.ERROR) {
            return;                       // 出错的红字优先，别被 phase 变化立刻染成绿色
        }
        doneMain = main;
        doneSub = sub;
        doneDetail = detail;
        doneAt = System.currentTimeMillis();
        state = State.DONE;
        pendingMain = null;
    }

    /**
     * 非致命失败：把当前主环节标红并在细节行保留原因；流程继续时子环节仍会更新，
     * 主环节换名（进入下一阶段）后自动恢复黄色。
     */
    public static synchronized void fail(String d) {
        if (errorLatched) {
            return;                       // 已经锁了更严重的红字，不被覆盖
        }
        if (main.isEmpty()) {
            main = "出错";
        }
        phaseFailed = true;
        detail = d == null ? "" : d;
        state = State.ERROR;
        doneAt = 0;
        pendingMain = null;
    }

    /** 出错：红字锁住，直到 {@link #clear()}（本模块所有 error 都意味着流程停下）。 */
    public static synchronized void error(String d) {
        errorLatched = true;
        phaseFailed = false;
        if (main.isEmpty()) {
            main = "出错";               // 还没有任何环节时也要能在坐标下方看到红字
        }
        detail = d == null ? "" : d;
        state = State.ERROR;
        doneAt = 0;
        pendingMain = null;
    }

    /** 停用模块时清空，下一次启用从干净状态开始。 */
    public static synchronized void clear() {
        main = "";
        sub = "";
        detail = "";
        state = State.RUNNING;
        errorLatched = false;
        phaseFailed = false;
        doneAt = 0L;
        doneMain = "";
        doneSub = "";
        doneDetail = "";
        pendingMain = null;
        pendingSub = "";
        pendingDetail = "";
    }

    /** 取本帧要画的内容（会把"闪完了要接上的新环节"推进到当前）。 */
    public static synchronized Snapshot snapshot() {
        long now = System.currentTimeMillis();
        if (state == State.ERROR) {
            return new Snapshot(main, sub, detail, State.ERROR, true);
        }
        if (doneAt > 0) {
            long elapsed = now - doneAt;
            if (elapsed < DONE_BLINK_MS) {
                boolean on = (elapsed / BLINK_PERIOD_MS) % 2 == 0;
                return new Snapshot(doneMain, doneSub, doneDetail, State.DONE, on);
            }
            doneAt = 0;
            if (pendingMain != null) {
                main = pendingMain;
                sub = pendingSub;
                detail = pendingDetail;
                pendingMain = null;
            } else {
                main = "";
                sub = "";
                detail = "";
            }
            state = State.RUNNING;
        }
        if (main.isEmpty()) {
            return new Snapshot("", "", "", State.RUNNING, true);
        }
        return new Snapshot(main, sub, detail, state, true);
    }
}
