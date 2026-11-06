package fuyi.modid.trade;

import net.minecraft.util.math.BlockPos;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 一个「交易所」的记忆：新建时记录下来的一组图书管理员村民、三个容器坐标，以及可交易的
 * 附魔书种类集合。之后交易时严格按此记忆行事——只认最初记录的附魔书种类，村民若消失 /
 * 改行 / 交易品变了都视为异常并停止。
 *
 * <p>持久化为单行字符串（见 {@link #encode()} / {@link #decode(String)}），由 {@link TradeStore}
 * 按存档/服务器上下文写入 {@code config/fuyi/trades.properties}。</p>
 */
public final class TradingPost {

    /** 单个村民记录：坐标 + 职业 + 它当时提供的附魔书种类 key 集合。 */
    public static final class Villager {
        public final BlockPos pos;
        public final String profession;
        public final Set<String> keys;

        public Villager(BlockPos pos, Set<String> keys, String profession) {
            this.pos = pos;
            this.keys = keys;
            this.profession = profession != null ? profession : "";
        }
    }

    public int id;
    public final List<Villager> villagers = new ArrayList<>();
    public BlockPos emeraldContainer;
    public BlockPos bookContainer;
    public BlockPos outputContainer;
    /** 全部村民合并后的附魔书种类集合（下拉列表用）。 */
    public final Set<String> enchantKeys = new LinkedHashSet<>();

    public TradingPost(int id) {
        this.id = id;
    }

    public String displayName() {
        return "交易所" + id;
    }

    /** 返回所有能提供指定附魔书 key 且坐标已知的村民。 */
    public List<BlockPos> villagersFor(String key) {
        List<BlockPos> out = new ArrayList<>();
        for (Villager v : villagers) {
            if (v.keys.contains(key)) {
                out.add(v.pos);
            }
        }
        return out;
    }

    // ------------------------------------------------------------------ codec
    // 行格式： id | emerald | book | output | v1~prof~k1,k2 ; v2~prof~k3 ; ...
    //   坐标编码为 x,y,z ；附魔 key 里本身不含 | ; ~ , ，因此这些做分隔符是安全的。
    //   旧格式（无 ~，即  v1$k1,k2 ）仍可兼容解析。

    public String encode() {
        StringBuilder sb = new StringBuilder();
        sb.append(id).append('|');
        sb.append(posEnc(emeraldContainer)).append('|');
        sb.append(posEnc(bookContainer)).append('|');
        sb.append(posEnc(outputContainer)).append('|');
        boolean firstV = true;
        for (Villager v : villagers) {
            if (!firstV) {
                sb.append(';');
            }
            sb.append(posEnc(v.pos)).append('~').append(v.profession).append('~');
            boolean firstK = true;
            for (String k : v.keys) {
                if (!firstK) {
                    sb.append(',');
                }
                sb.append(k);
                firstK = false;
            }
            firstV = false;
        }
        return sb.toString();
    }

    public static TradingPost decode(String raw) {
        if (raw == null || raw.isEmpty()) {
            return null;
        }
        String[] main = raw.split("\\|", -1);
        if (main.length < 5) {
            return null;
        }
        try {
            TradingPost tp = new TradingPost(Integer.parseInt(main[0].trim()));
            tp.emeraldContainer = posDec(main[1]);
            tp.bookContainer = posDec(main[2]);
            tp.outputContainer = posDec(main[3]);
            String vpart = main[4];
            if (!vpart.isEmpty()) {
                for (String vtok : vpart.split(";")) {
                    if (vtok.isEmpty()) {
                        continue;
                    }
                    if (vtok.contains("~")) {
                        // 新格式： pos~prof~keys
                        String[] pv = vtok.split("~", -1);
                        BlockPos vpos = posDec(pv[0]);
                        String prof = pv.length > 1 ? pv[1] : "";
                        Set<String> keys = new LinkedHashSet<>();
                        if (pv.length > 2 && !pv[2].isEmpty()) {
                            for (String k : pv[2].split(",")) {
                                if (!k.isEmpty()) {
                                    keys.add(k);
                                    tp.enchantKeys.add(k);
                                }
                            }
                        }
                        if (vpos != null) {
                            tp.villagers.add(new Villager(vpos, keys, prof));
                        }
                    } else {
                        // 兼容旧格式： pos$keys
                        String[] pv = vtok.split("\\$", -1);
                        BlockPos vpos = posDec(pv[0]);
                        Set<String> keys = new LinkedHashSet<>();
                        if (pv.length > 1 && !pv[1].isEmpty()) {
                            for (String k : pv[1].split(",")) {
                                if (!k.isEmpty()) {
                                    keys.add(k);
                                    tp.enchantKeys.add(k);
                                }
                            }
                        }
                        if (vpos != null) {
                            tp.villagers.add(new Villager(vpos, keys, ""));
                        }
                    }
                }
            }
            return tp;
        } catch (Exception e) {
            System.out.println("[fuyi-mod] 解析交易所记忆失败: " + e);
            return null;
        }
    }

    private static String posEnc(BlockPos p) {
        if (p == null) {
            return "";
        }
        return p.getX() + "," + p.getY() + "," + p.getZ();
    }

    private static BlockPos posDec(String s) {
        if (s == null || s.isBlank()) {
            return null;
        }
        String[] a = s.split(",");
        if (a.length != 3) {
            return null;
        }
        return new BlockPos(Integer.parseInt(a[0].trim()), Integer.parseInt(a[1].trim()), Integer.parseInt(a[2].trim()));
    }
}
