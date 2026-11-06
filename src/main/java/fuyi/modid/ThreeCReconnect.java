package fuyi.modid;

import meteordevelopment.meteorclient.events.game.GameLeftEvent;
import meteordevelopment.meteorclient.events.world.TickEvent;
import meteordevelopment.meteorclient.settings.*;
import meteordevelopment.meteorclient.utils.misc.Keybind;
import meteordevelopment.meteorclient.systems.modules.Module;
import meteordevelopment.meteorclient.utils.player.ChatUtils;
import meteordevelopment.orbit.EventHandler;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.screen.multiplayer.ConnectScreen;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.client.network.CookieStorage;
import net.minecraft.client.network.ServerAddress;
import net.minecraft.client.network.ServerInfo;

/**
 * 3C重连：基于彗星端的自动重连，但增加了「重连后自动登录」。
 *
 * <p>功能：
 * <ul>
 *   <li><b>自动重连</b>：检测到断开（GameLeftEvent，且当前在多人服）后，按设定延迟用 {@link ConnectScreen}
 *       自动重连回上次服务器；连接失败会每隔数秒重试，直到重新进服。</li>
 *   <li><b>自动登录</b>：重连成功进入世界后，按「已登录玩家的账号 ID」查到对应密码，
 *       仅发送一次 {@code /login <密码>}。账号与密码在下方的「账号管理」里维护。</li>
 * </ul>
 *
 * <p>账号管理：
 * <ul>
 *   <li>「账号(下拉)」列出所有记录过的 fuyi 端账号 ID；选中后「密码」会自动载入该账号密码。</li>
 *   <li>「新增账号ID」输入新 ID，按「添加账号」键加入下拉列表（已存在则直接选中）。</li>
 *   <li>「删除账号」键删除当前选中的账号。</li>
 *   <li>「密码」每次修改都会自动保存到本地 {@code fuyi/accounts.properties}。</li>
 * </ul>
 */
public class ThreeCReconnect extends Module {

    private final SettingGroup sgGeneral = settings.getDefaultGroup();
    private final SettingGroup sgAccounts = settings.createGroup("账号管理");

    // ---------------- 自动重连 ----------------
    private final Setting<Boolean> autoReconnect = sgGeneral.add(new BoolSetting.Builder()
        .name("自动重连")
        .description("断开后自动重连回服务器（类似彗星的自动重连）。若已启用彗星自带的 AutoReconnect，可关闭此项避免重复重连。")
        .defaultValue(true)
        .build());

    private final Setting<Double> reconnectDelay = sgGeneral.add(new DoubleSetting.Builder()
        .name("重连延迟(秒)")
        .description("断开后等待多少秒开始重连（重连失败后的重试间隔也用此值）。")
        .defaultValue(3.5).min(0).max(60).decimalPlaces(1)
        .visible(() -> autoReconnect.get())
        .build());

    private final Setting<Double> loginDelay = sgGeneral.add(new DoubleSetting.Builder()
        .name("登录延迟(秒)")
        .description("重连成功进入世界后，等待多少秒再发送 /login（确保服务端已就绪）。")
        .defaultValue(1.5).min(0).max(10).decimalPlaces(1)
        .build());

    // ---------------- 账号管理 ----------------
    private final Setting<String> account = sgAccounts.add(new ProvidedStringSetting.Builder()
        .name("账号(下拉)")
        .description("已记录的 fuyi 端账号 ID。下拉选择后，下方『密码』会自动载入该账号的密码；重连时按『已登录玩家账号 ID』取密码发 /login。")
        .defaultValue("")
        .supplier(() -> AccountStore.listIds().toArray(new String[0]))
        .onChanged(this::onAccountSelected)
        .build());

    private final Setting<String> password = sgAccounts.add(new StringSetting.Builder()
        .name("密码")
        .description("当前选中账号的登录密码。修改后自动保存到账号记忆；重连时发送 /login <此密码>。")
        .defaultValue("")
        .onChanged(pw -> AccountStore.setPassword(account.get(), pw == null ? "" : pw))
        .build());

    private final Setting<String> newAccount = sgAccounts.add(new StringSetting.Builder()
        .name("新增账号ID")
        .description("输入一个新的 fuyi 端账号 ID，然后按『添加账号』键加入下拉列表。")
        .defaultValue("")
        .build());

    private final Setting<Keybind> addKey = sgAccounts.add(new KeybindSetting.Builder()
        .name("添加账号")
        .description("把『新增账号ID』里输入的 ID 加入账号下拉列表（已存在则直接选中）。")
        .action(this::doAddAccount)
        .build());

    private final Setting<Keybind> delKey = sgAccounts.add(new KeybindSetting.Builder()
        .name("删除账号")
        .description("删除『账号(下拉)』当前选中的账号。")
        .action(this::doDeleteAccount)
        .build());

    // ---------------- 运行状态 ----------------
    private ServerInfo serverInfo = null;   // 断线前所在的服务器
    private boolean disconnected = false;   // 曾断线，等待重连 / 已重连待登录
    private boolean reconnecting = false;   // 正在自动重连倒计时
    private int reconnectCountdown = 0;     // 自动重连倒计时（tick）
    private boolean pendingLogin = false;   // 已重连，等待发 /login
    private int loginCountdown = 0;         // 发 /login 倒计时（tick）

    private static final int RETRY_TICKS = 100; // 重连失败后约 5 秒重试

    public ThreeCReconnect() {
        super(Addon.CATEGORY, "3C重连", "断线自动重连，并在重连后自动发送 /login 登录 fuyi 端。");
    }

    @Override
    public void onDeactivate() {
        reset();
    }

    private void reset() {
        serverInfo = null;
        disconnected = false;
        reconnecting = false;
        reconnectCountdown = 0;
        pendingLogin = false;
        loginCountdown = 0;
    }

    /** 断开连接：捕获服务器信息，标记待重连 / 待登录。仅处理多人服（fuyi 端）。 */
    @EventHandler
    private void onGameLeft(GameLeftEvent event) {
        MinecraftClient client = MinecraftClient.getInstance();
        if (client.getCurrentServerEntry() == null) {
            return;
        }
        serverInfo = client.getCurrentServerEntry();
        disconnected = true;
        if (autoReconnect.get()) {
            reconnecting = true;
            reconnectCountdown = (int) (reconnectDelay.get() * 20);
        }
        info("§e[fuyi-3C] 检测到断开连接，准备自动重连…");
    }

    @EventHandler
    private void onTick(TickEvent.Post event) {
        MinecraftClient client = MinecraftClient.getInstance();
        ClientPlayerEntity player = client.player;

        // 1) 自动重连倒计时（仅在尚未连上时进行）
        if (reconnecting && player == null && client.getNetworkHandler() == null && serverInfo != null) {
            if (reconnectCountdown > 0) {
                reconnectCountdown--;
            }
            if (reconnectCountdown <= 0) {
                doReconnect(client);
                reconnectCountdown = RETRY_TICKS; // 失败则到时重试
            }
        }

        // 2) 已重连，等待发 /login（仅一次）
        if (pendingLogin) {
            if (loginCountdown > 0) {
                loginCountdown--;
            }
            if (loginCountdown <= 0) {
                sendLogin(client);
                pendingLogin = false;
            }
            return;
        }

        // 3) 检测重连完成：曾断线，现在已在世界内
        if (disconnected && player != null && client.world != null && client.getCurrentServerEntry() != null) {
            disconnected = false;
            reconnecting = false;
            pendingLogin = true;
            loginCountdown = (int) (loginDelay.get() * 20);
            info("§b[fuyi-3C] 已重连，将在 " + loginDelay.get() + " 秒后自动登录…");
        }
    }

    private void doReconnect(MinecraftClient client) {
        if (client.player != null) {
            reconnecting = false;
            return;
        }
        String name = serverInfo.name != null ? serverInfo.name : serverInfo.address;
        info("§b[fuyi-3C] 正在重连到 " + name + " …");
        ConnectScreen.connect(client.currentScreen, client, ServerAddress.parse(serverInfo.address), serverInfo, false, null);
    }

    private void sendLogin(MinecraftClient client) {
        ClientPlayerEntity player = client.player;
        if (player == null || player.networkHandler == null) {
            return;
        }
        String id = player.getName().getString(); // 已登录玩家的账号 ID
        String pw = AccountStore.getPassword(id);
        if (pw == null || pw.isEmpty()) {
            // 兜底：改用当前选中的账号
            String sel = account.get().trim();
            if (!sel.isEmpty()) {
                pw = AccountStore.getPassword(sel);
                info("§e[fuyi-3C] 未找到登录玩家 '" + id + "' 的密码，改用选中账号 '" + sel + "'。");
            }
        }
        if (pw == null || pw.isEmpty()) {
            info("§c[fuyi-3C] 未找到账号 '" + id + "' 的密码，跳过自动登录（请先在『账号管理』添加并填写密码）。");
            return;
        }
        player.networkHandler.sendChatCommand("login " + pw);
        info("§a[fuyi-3C] 已发送 /login（账号 " + id + "）。");
    }

    /** 下拉选中某个账号时，把该账号已存密码载入『密码』输入框。 */
    private void onAccountSelected(String id) {
        if (id != null && !id.isEmpty()) {
            String pw = AccountStore.getPassword(id);
            password.set(pw == null ? "" : pw);
        }
    }

    private void doAddAccount() {
        String id = newAccount.get().trim();
        if (id.isEmpty()) {
            info("§e[fuyi-3C] 请先在『新增账号ID』里输入要添加的账号 ID。");
            return;
        }
        AccountStore.addAccount(id);
        account.set(id);
        String pw = AccountStore.getPassword(id);
        password.set(pw == null ? "" : pw);
        info("§a[fuyi-3C] 已添加/选中账号：" + id);
    }

    private void doDeleteAccount() {
        String id = account.get().trim();
        if (id.isEmpty()) {
            info("§e[fuyi-3C] 当前未选中任何账号，无法删除。");
            return;
        }
        AccountStore.removeAccount(id);
        account.set("");
        password.set("");
        info("§c[fuyi-3C] 已删除账号：" + id);
    }
}
