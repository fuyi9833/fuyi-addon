# Yarn 源码区（Minecraft 1.21.x）

本目录只用于 **1.21.x** 版本（当前为 1.21.1 / 1.21.4 / 1.21.8 / 1.21.11），
使用 Yarn 映射，由 `build.gradle` 以 `fabric-loom` remap 插件编译。

- `java/`：Yarn 映射的 Java 源码。
  - `fuyi/modid/impl/vXXXX/`：按版本选择的接口实现（如 `v1211`、`v1214`、`v1215`、`v12111`），
    构建时只选用版本号不高于目标 MC 版本的最高一份。
- `resources/`：Yarn 命名空间的 `fuyi.accesswidener`、`fuyi.mixins.json`、`fuyi.common.mixins.json`。

26.1+（无混淆、官方命名）的代码请放到 `src/mojmap/`，两套源码互不影响。
