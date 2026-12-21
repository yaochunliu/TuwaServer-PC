# v2.15.0 — 拦截机制回退至 v2.10.2 稳定版

这一版停止继续给 SYN-ACK 竞态打补丁，改为**整体回退到用户实测可稳定拦截的 v2.10 机制**，同时保留 v2.14.x 新增的全部业务功能。

## 背景与根因

用户反馈 `D:\TuwaServer-PC-v2.10` 可以稳定拦截，而 v2.14.5~v2.14.8 连续多个版本都是"重启后正常、刷新列表又失败、删除不稳定"。

对照 git 历史 `1831977`（Initial open-source release, v2.10.2 —— 即 v2.10.1 安装包对应源码）逐文件比对，找到了答案：

**稳定版只用一套机制**：纯 DNS 劫持 + v2.7 网卡层 TCP 透明代理（抓到学习机发往公网 :80 的连接，伪造 SYN-ACK/数据应答，源 IP 伪装成官方 IP，后端桥接 `127.0.0.1:80`）。没有 RST、没有按 IP 阻断、没有路由层绑 IP、没有 keep-alive。

**v2.14.x 引入的干扰项**：

| 版本 | 加入的东西 | 真机后果 |
|---|---|---|
| v2.14.1 | 删掉热点网卡出站 80 阻断，改按官方 IP 精确阻断 | CDN 轮换 IP、ICS NAT 转发导致规则命中不了 |
| v2.14.2 | 拦截真实 SYN-ACK 并回 RST | RST 序号用错字段，从未真正生效 |
| v2.14.6 | 路由层预绑定官方 IP、SYN 阶段 RST | 两套机制并存打架 |
| v2.14.7 | 按官方 IP 出站阻断 | netsh 对 ICS NAT 转发流量无效 |
| v2.14.8 | 同步 RST、keep-alive、线程池 32 | 与 v2.7 引擎状态机不同步 |

实测确认 `netsh advfirewall firewall add rule` **不支持 `interface=` 参数**（报"指定的接口类型无效"），所以 v2.10 里那条按热点网卡的出站阻断规则其实也没建上；稳定完全来自 v2.7 引擎简洁的单一伪造应答链路。后续所有"增强"都在制造真实服务器 SYN-ACK 与本地伪造应答的竞争。

## 本次改动

把**拦截基础设施**完整回退到 v2.10.2 状态：

- `native/dnshijack.c` → v2.7 引擎（无 `handle_tcp_inbound`、无 SYN 阶段 RST、无 SYN-ACK 补发、无 ACK 兼容）
- `WinNet.java` → 删除官方 IP 列表、按 IP 入站/出站阻断、域名预阻断、热点子网记录
- `DnsHijackManager.java` → 恢复两参构造，删除 `TCP_TARGET_LINE` 与 `ensureBlockIpRule` 调用
- `TcpTakeover.java` → 删除 `prebindKnownIps()` 预绑定
- `MainApp.java` → 启动接线回到纯 DNS 劫持 + 网卡层 TCP 代理
- `TuwaHttpServer.java` → 恢复单请求短连接（`Connection: close`，线程池 8），与 v2.7 引擎"后端 EOF → 发 FIN"状态机一致

**业务功能全部保留**：书目管理集成传资源、TXT/HD/TC/BIN 资源类型选择、图片解析预览、分层新建 HD/TC、纯文本电子书、`/wms/token` 返回本地下载 base、`/book/v1/` 下载路径多级回退、设备参数大小写不敏感、`devices.clientIp` 与推送队列按 IP 关联回退、账号显示修复、删除报告等。

## 验证

- Java 全量编译通过，C 引擎（mingw）编译通过。
- jar 内确认：无 `ProxyBlockIP`/`preblockOfficialIps`/`TCP_TARGET_LINE`/`prebindKnownIps`/`Connection: keep-alive`；保留 `/wms/token`、`report/delete`、`Connection: close` 及全部业务类（CustomBookPane、TransferPane、FileInspector、HdFileParser、TcFileGenerator、LayerComposer 等）。
- `DnsHijack.exe` 引擎标识 `v2.10.2`，无 RST / SYN 阶段 / 入站拦截相关逻辑。
- jar 版本校验 `2.15.0`，zip 版本说明 `v2.15.0`。

## 真机确认点

请以管理员身份运行。启动日志应显示：

```
版本: v2.15.0（拦截机制回退至 v2.10.2 稳定版 + ...）
防火墙：已放行入站 UDP 53 / TCP 80，并阻断热点网卡公网 80 直连（防 TCP 代理应答竞争）
[TCP代理] 公网 :80 连接由网卡层接管到本机（v2.7 稳定机制），无需绑 IP。
[DnsHijack] === DnsHijack 网卡层 DNS 劫持引擎 v2.10.2 ===
```

**不应再出现** `[TCP接管] 路由层确定性接管已启动`、`已预绑定 ... 官方 IP`、`已向真实服务器 ... 发RST`、`拦截到真实服务器 SYN-ACK`、`已阻断官方服务器回包` 等 v2.14.x 字样。设备连续多次刷新列表应持续返回 `[LOCAL] 200`。

## 下载

- 安装包：`TuwaServer-PC-v2.15.0.zip`（解压即用，含内置 JRE / JavaFX / Npcap）
