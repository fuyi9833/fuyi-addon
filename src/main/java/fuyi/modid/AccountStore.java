package fuyi.modid;

import net.fabricmc.loader.api.FabricLoader;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.TreeSet;

/**
 * fuyi 端账号密码记忆：供「3C重连」模块在重连后自动发送 /login 使用。
 *
 * <p>记忆文件位于 &lt;游戏配置目录&gt;/fuyi/accounts.properties，每行一个 {@code 账号ID=密码}。
 * 账号 ID 即登录 fuyi 端（破解服）时使用的玩家名；重连时按「已登录玩家账号 ID」查密码并发 /login。
 * 仅本地保存，不会上传。</p>
 */
public final class AccountStore {

    private static final Properties props = new Properties();

    static {
        load();
    }

    private AccountStore() {
    }

    private static Path file() {
        Path dir = FabricLoader.getInstance().getConfigDir().resolve("fuyi");
        return dir.resolve("accounts.properties");
    }

    private static void load() {
        try {
            Path f = file();
            if (Files.exists(f)) {
                try (InputStream in = Files.newInputStream(f)) {
                    props.load(in);
                }
            }
        } catch (IOException e) {
            System.out.println("[fuyi-mod] 读取账号记忆失败: " + e);
        }
    }

    private static void save() {
        try {
            Path f = file();
            Path dir = f.getParent();
            if (dir != null) {
                Files.createDirectories(dir);
            }
            try (OutputStream out = Files.newOutputStream(f)) {
                props.store(out, "fuyi-mod accounts (accountId=password) for 3C auto-login.");
            }
        } catch (IOException e) {
            System.out.println("[fuyi-mod] 保存账号记忆失败: " + e);
        }
    }

    /** 已记录的账号 ID 列表（排序，便于下拉展示）。 */
    public static List<String> listIds() {
        return new ArrayList<>(new TreeSet<>(props.stringPropertyNames()));
    }

    /** 取某账号的密码；未记录或为空返回 null。 */
    public static String getPassword(String id) {
        if (id == null || id.isEmpty()) {
            return null;
        }
        return props.getProperty(id.trim());
    }

    /** 新增账号（若已存在则无操作）；密码置空，待用户在模块里填写。 */
    public static void addAccount(String id) {
        if (id == null) {
            return;
        }
        id = id.trim();
        if (id.isEmpty() || props.containsKey(id)) {
            return;
        }
        props.setProperty(id, "");
        save();
    }

    /** 设置/覆盖某账号的密码（自动保存）。 */
    public static void setPassword(String id, String pw) {
        if (id == null) {
            return;
        }
        id = id.trim();
        if (id.isEmpty()) {
            return;
        }
        props.setProperty(id, pw == null ? "" : pw);
        save();
    }

    /** 删除某账号及其密码。 */
    public static void removeAccount(String id) {
        if (id == null) {
            return;
        }
        id = id.trim();
        if (id.isEmpty()) {
            return;
        }
        props.remove(id);
        save();
    }
}
