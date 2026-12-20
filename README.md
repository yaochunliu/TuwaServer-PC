# TuwaServer PC

让途蛙（Tuwa）墨水屏阅读器在官方服务不可用时，继续通过本机服务器下载书籍的 Windows 工具。

本项目在电脑上搭建一个本地 HTTP 服务器，通过 Windows 移动热点 + DNS 劫持 / TCP 透明代理，把阅读器原本发往公网的请求接管到本机，再用本地 SQLite 数据库和书籍文件应答。

> 本项目为个人逆向与学习用途，与途蛙官方无关。请仅使用你合法拥有的书籍文件，并遵守当地法律法规。

## 功能

- **本地服务器**：实现 `/wms/*`、`/Apiv/Users/jgcodeLogin` 等阅读器所需接口，按分类下发书籍、通知、学习计划、设备信息。
- **DNS 劫持**：UDP + TCP 双协议；支持万能劫持与白名单模式，并接管固件硬编码的 `223.5.5.5` / `223.6.6.6`。
- **TCP 透明代理**：在网卡层接管阅读器直连缓存公网 IP 的明文 HTTP（80）连接，桥接到本机 `127.0.0.1:80`。
- **书目管理（v2.12.1）**：四级目录树、推送到指定设备；传资源已并入同一视图，不再单独开标签页，也不再有重复的“选择资源文件”按钮。书库推送与传资源推送共用同一目标设备 SN。
- **传资源**：选择本地 `.txt` / `.hd` / `.tc` / `.bin`，自动转换/复制到书库、分配 pushId、推送到指定设备，并实时显示进度；重复文件覆盖更新。
  - `.txt` 电子书按官方实测格式转换成 UTF-8 纯文本 `.hd`（不是 TLV 二进制），默认归类为电子书(cId=6)；支持 UTF-8/GBK 输入。
  - 每个文件可单独选择资源类型（自动识别 / 背单词 / 听力练习 / 口语通关 / 古诗文 / 知识卡片 / 电子书 / 听书馆）。
  - “自动识别”会读取 `.hd` 内部条目：单词→背单词(cId=1)、句子→知识卡片(cId=5)、诗文→古诗文(cId=4)；`.tc/.bin` 默认电子书(cId=6)。
- **云端同步**：短信登录后扫描并下载官方资源（需你自己的账号；token 仅保存在本机 `config.json`）；可勾选“下载后推送到设备”，把云端下载和传书串成一步。
- **文件解析 / 编辑**：解析 `.hd` / `.tc` / `.bin`，模拟 232×344 墨水屏预览，编辑文本、导出 MP3、另存或生成新文件；官方电子书 `.hd` 为纯文本格式，按墨水屏分页直接显示正文，可编辑后另存。
- **劫持稳定性（v2.12.1）**：伪造 SYN-ACK 丢失自动补发、第三次 ACK 序号不严格匹配时兼容处理、抓包缓冲加大、按热点网段补强公网 80 阻断规则。
- **设备页**：编辑昵称、生日、性别、年级、核酸码、积分、通知、固件配置等。
- **资源包**：导出 / 导入带元数据的整包资源，便于离线分享。

## 快速开始

### 使用现成发布包（推荐）

到本仓库 **Releases** 下载 `TuwaServer-PC-v*.zip`，解压后：

1. 右键 `TuwaServer.exe` → **以管理员身份运行**（占用 53 / 80 端口需要管理员权限）。
2. 开启 Windows 移动热点，让阅读器连接该热点。
3. 在程序里点 **启动服务**，阅读器联网即可下载。

首次使用需要安装 Npcap（发布包内已附带安装包）和 Microsoft KM-TEST 环回网卡，详见发布包中的 `使用说明.txt`。

### 从源码构建

环境要求：

- Windows + Git Bash / MSYS2
- JDK 17 或更高，带 JavaFX 模块（例如 Liberica JDK Full）
- MinGW-w64（`x86_64-w64-mingw32-gcc` 或 `gcc`）
- Npcap 运行时（编译期不需要，运行期需要）

构建前设置路径：

```bash
export JFX="/path/to/javafx-sdk/lib"
export JRE_WIN="/path/to/jre-20.0.2-full"
bash build.sh
```

产物在 `dist/TuwaServer/`。`build.sh` 会：

1. 编译 Java 源码并打 fat jar；
2. 用 MinGW 编译 Windows 启动器和 `native/dnshijack.c`；
3. 复制 JRE、Npcap 安装包，生成数据目录和使用说明。

## 目录结构

```
src/                    Java 源码
  com/tuwa/pc/cloud/    云端 API 客户端
  com/tuwa/pc/data/     数据库、偏好、文件格式解析 / 生成
  com/tuwa/pc/dns/      DNS 劫持、TCP 接管、Windows 网络配置
  com/tuwa/pc/model/    数据模型
  com/tuwa/pc/server/   HTTP 服务器与 token
  com/tuwa/pc/ui/       JavaFX 界面
native/dnshijack.c      网卡层 DNS 应答 + TCP 透明代理（Npcap / WinPcap）
lib/                    org.json、sqlite-jdbc 依赖
thirdparty/             Npcap 安装包
test/                   本地测试脚本
build.sh                一键构建脚本
```

## 技术说明

- 阅读器固件把 DNS 写死为 `223.5.5.5` 等地址，Windows 移动热点的 ICS/NAT 会把这些查询直接转走，因此 socket 层 DNS 服务收不到。项目用 Npcap 在网卡层伪造 DNS 应答解决该问题。
- 部分请求不走 DNS，而是直连缓存的公网 IP。v2.10.2 的 TCP 透明代理在网卡层伪造 TCP 应答并桥接到本机 HTTP 服务，同时阻断热点网卡出站公网 80，避免真实服务器响应造成连接竞争。
- 所有书籍、账号 token 和设备数据只保存在本机 `data/` 目录，不会随源码仓库提交。

## 许可

MIT License，详见 `LICENSE`。

第三方组件：org.json、SQLite JDBC、Npcap、OpenJFX，各自遵循其原始许可。

## 免责声明

本项目不对因使用本软件造成的设备损坏、数据丢失或账号问题负责。请勿用于商业用途或侵犯他人版权。
