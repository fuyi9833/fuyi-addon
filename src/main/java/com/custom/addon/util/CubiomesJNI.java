package com.custom.addon.util;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

/**
 * cubiomes JNI 桥（复刻自 Misaka 0.6.5，MIT）。
 * ⚠️ 类名/包名/方法名必须与 CubiomesJNI.dll 的 JNI 注册一致（Java_com_custom_addon_util_CubiomesJNI_*），
 *    故保留原包名 com.custom.addon.util，不得改名。
 * 使用：initGenerator(MC版本, seed) → findAncientCity/isViableAncientCity/isAncientCityAt → freeGenerator。
 * 加载：从 classpath /natives/windows/ 解 cubiomes.dll + CubiomesJNI.dll 到临时目录 System.load。
 */
public class CubiomesJNI {

    // ---- native 接口（签名与 CubiomesJNI.dll 一致，勿改）----
    public native String getBiomeName(int var1);
    public native void freeGenerator(long var1);
    public native long initGenerator(int var1, long var2);
    public native int getBiomeAt(long var1, int var3, int var4, int var5);
    public native long findAncientCity(long var1, int var3, int var4);
    public native boolean isViableAncientCity(long var1, int var3, int var4);
    public native boolean isAncientCityAt(long var1, int var3, int var4);

    /** 是否已成功加载原生库。 */
    private static boolean loaded = false;

    public CubiomesJNI() {
    }

    /** 确认库可用（失败抛异常）。 */
    public static void ensureLoaded() {
        if (!loaded) {
            throw new IllegalStateException("[CubiomesJNI] 原生库未加载");
        }
    }

    /** findAncientCity 返回编码：高 26 位 = 结构起点方块X，低 38 位 = Z（cubiomes findStructurePos 编码）。 */
    public int[] findAncientCityChunk(long gen, int chunkX, int chunkZ) {
        long v = findAncientCity(gen, chunkX, chunkZ);
        if (v == 0L) return null;
        int x = (int) (v >> 38);
        int z = (int) (v & 0xFFFFFFFFL);
        return new int[]{x >> 4, z >> 4};
    }

    static {
        try {
            load();
            loaded = true;
            System.out.println("[CubiomesJNI] 原生库加载成功");
        } catch (Exception e) {
            loaded = false;
            System.err.println("[CubiomesJNI] 原生库加载失败: " + e.getMessage());
        }
    }

    private static void load() throws IOException {
        // ⚠️ 顺序铁律：CubiomesJNI.dll 依赖 cubiomes.dll（JNI 桥调用其 C 函数），
        //    必须先加载 cubiomes.dll 再加载 CubiomesJNI.dll，否则 "Can't find dependent libraries"。
        //    两个 dll 放同一临时目录（Windows DLL 依赖解析优先同目录）。
        Path tmpDir = Files.createTempDirectory("cubiomes_");
        tmpDir.toFile().deleteOnExit();
        String[] names = {"cubiomes", "CubiomesJNI"};
        for (String name : names) {
            InputStream is = CubiomesJNI.class.getResourceAsStream("/natives/windows/" + name + ".dll");
            if (is == null) continue;
            Path target = tmpDir.resolve(name + ".dll");
            Files.copy(is, target, StandardCopyOption.REPLACE_EXISTING);
            is.close();
            System.load(target.toString());
            System.out.println("[CubiomesJNI] Loaded: " + target);
        }
    }
}
