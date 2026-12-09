# 兼容性

Neoplay 针对 NeoForge 1.21.1 做了专门适配，并包含若干可选兼容层。兼容 mixin 会根据运行环境加载；没有安装对应 Mod 时不会启用。

## C2ME

C2ME 会改变区块系统的执行路径。Neoplay 对区块加载、卸载和录制初始化做了兼容处理，避免在异步区块流程中直接触碰不安全的服务端状态。

建议测试：

1. 安装 C2ME 与 Neoplay。
2. 启动区块录制。
3. 快速移动、传送或加载新区块。
4. 停止录制并检查 `.mcpr` 和 `.zip` 是否保存。

## Carpet

Carpet 兼容层处理假玩家相关录制行为，包括假玩家连接和视距更新。

## VMP

VMP 接管实体追踪时，Neoplay 会同步更新区块录制的实体追踪范围。

## Servux 与 Syncmatica

Servux 和 Syncmatica 会发送一些客户端辅助网络包。Neoplay 会过滤不适合写入回放的辅助包，避免回放编码失败。

## CMagic

CMagic 兼容默认关闭，需要手动执行 `/replay cmagic enable` 或修改 `cmagic_compat.enabled`。

启用后，Neoplay 会监听 `cmagic` 的 `OperaEvent.PerformStateChangeEvent`：

- 从待机切换到演出时，自动录制当前在线的 majo 和 operator 玩家。
- 从演出切换到待机时，自动停止并保存这些自动录制。
- 如果某个玩家已经有手动录制，CMagic 自动录制会跳过该玩家，不会接管或覆盖手动录制。

自动录制文件默认位于：

```text
recordings/cmagic/<session>/<role>/<name>/
```

文件名前缀默认为 `cmagic-`。查看和下载使用：

```mcfunction
/replay view cmagic <session> <role> <name> <replay>
/replay download cmagic <session> <role> <name> <replay>
```

## 排查顺序

遇到兼容问题时，优先提供：

1. `latest.log`
2. `debug.log`
3. Neoplay 版本
4. NeoForge 版本
5. 同服 Mod 列表
6. 使用的录制格式：`replay_mod`、`flashback` 或 `both`
7. 如果是 CMagic 自动录制，提供 CMagic 会话名、role 和玩家目录名

如果 `/replay view` 报错，请同时说明打开的是 `.mcpr` 还是 `.zip`。`.zip` 不是 `/replay view` 的目标格式。

## Simple Voice Chat

Optional compressed voice recording and server-viewer playback are described in [Server-side voice recordings](voice-chat.md). No client replay add-on is required for native playback.
