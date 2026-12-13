# bports

bnodes 的港口插件：港口传送与管理、GUI、squaremap 地图标记。

## 依赖

- Paper 1.21+
- bnodes（必需，运行时提供领地/城镇 API）
- squaremap（可选，用于地图标记显示）

## 构建

环境要求：JDK 25。

1. 先构建 bnodes，将产物放到 `lib/bnodes.jar`。
2. 构建本插件：

```
./gradlew shadowJar
```

产物位于 `build/libs/`。

## 运行

将 jar 放入服务端 `plugins/`，插件数据目录为 `plugins/bports`。

- 玩家指令：`/port`
- 管理指令：`/portadmin`
- 权限：`ports`、`portsadmin`

港口存档路径由配置项 `dirSave` 控制，默认 `plugins/ports`。

## 许可证

本项目采用 [GNU Affero General Public License v3.0](./LICENSE)（AGPL-3.0）许可。

Copyright (C) 2026 ehun151
