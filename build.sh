#!/bin/bash
# 途蛙本地服务器 PC 版 —— 构建脚本
# 产出：dist/TuwaServer/ 目录（含 exe 启动器 + 内置 JRE + 应用 jar）
set -e

APP_VERSION="2.15.0"   # 每次发版必须递增，与 MainApp.VERSION 保持一致

cd "$(dirname "$0")"
ROOT=$(pwd)

# 路径可通过环境变量覆盖，便于在不同机器上构建
JFX="${JFX:-}"
JRE_WIN="${JRE_WIN:-}"
MINGW_CC="${MINGW_CC:-x86_64-w64-mingw32-gcc}"

# Windows（Git Bash / MSYS2）与 Linux 的路径分隔符不同
case "$(uname -s)" in
  MINGW*|MSYS*|CYGWIN*) CP_SEP=";" ;;
  *)                    CP_SEP=":" ;;
esac

if [ -z "$JFX" ] || [ -z "$JRE_WIN" ]; then
  echo "[错误] 请先设置 JFX 和 JRE_WIN 环境变量，再运行 build.sh。"
  echo "  JFX      = JavaFX SDK 的 lib 目录（含 javafx-*.jar）或展开的模块目录"
  echo "  JRE_WIN  = Windows JRE 目录（需包含 bin/javaw.exe 和 JavaFX 模块）"
  exit 1
fi

# 把 JavaFX 目录下的 jar 拼成 --module-path 可识别的列表
JFX_MP=""
for j in "$JFX"/javafx-*.jar; do
  [ -f "$j" ] || continue
  if [ -n "$JFX_MP" ]; then JFX_MP="$JFX_MP$CP_SEP$j"; else JFX_MP="$j"; fi
done
[ -z "$JFX_MP" ] && JFX_MP="$JFX"

echo "===== 1. 同步版本号并清理编译 ====="
# 以本脚本的 APP_VERSION 为唯一事实来源，改写源码里的 VERSION 常量，
# 避免出现「改了源码但忘记重新编译 / 打包了旧 class」导致标题版本号不更新。
MAIN_APP="src/com/tuwa/pc/ui/MainApp.java"
if [ -f "$MAIN_APP" ]; then
  if grep -q 'public static final String VERSION' "$MAIN_APP"; then
    sed -i "s/public static final String VERSION = \"[^\"]*\"/public static final String VERSION = \"$APP_VERSION\"/" "$MAIN_APP"
    echo "版本号已同步为 v$APP_VERSION"
  fi
fi

rm -rf build/classes
mkdir -p build/classes
javac -encoding UTF-8 \
  --module-path "$JFX_MP" \
  --add-modules javafx.controls,javafx.fxml \
  -cp "lib/json.jar${CP_SEP}lib/sqlite-jdbc.jar" \
  -d build/classes $(find src -name "*.java")
echo "编译完成"

echo "===== 2. 展开依赖到 classes（打 fat jar） ====="
cd build/classes
# 展开 org.json
unzip -qo "$ROOT/lib/json.jar" -x "META-INF/MANIFEST.MF" "META-INF/*.SF" "META-INF/*.DSA" "META-INF/*.RSA" || true
# 展开 sqlite-jdbc（含 Windows 原生库）
unzip -qo "$ROOT/lib/sqlite-jdbc.jar" -x "META-INF/MANIFEST.MF" "META-INF/*.SF" "META-INF/*.DSA" "META-INF/*.RSA" || true
cd "$ROOT"

echo "===== 3. 打 fat jar ====="
mkdir -p dist/TuwaServer/app
cat > build/manifest.txt << 'EOF'
Manifest-Version: 1.0
Main-Class: com.tuwa.pc.ui.MainApp

EOF
jar cfm dist/TuwaServer/app/TuwaServer.jar build/manifest.txt -C build/classes .
echo "jar 大小: $(du -h dist/TuwaServer/app/TuwaServer.jar | cut -f1)"

# 校验 jar 内确实是本次要发布的版本号，防止打包到旧 class
JAR_VER=$(strings build/classes/com/tuwa/pc/ui/MainApp.class 2>/dev/null \
  | grep -oE '^2\.[0-9]+(\.[0-9]+)?$' | head -1)
if [ -n "$JAR_VER" ] && [ "$JAR_VER" != "$APP_VERSION" ]; then
  echo "[错误] jar 内版本为 $JAR_VER，与目标版本 $APP_VERSION 不一致，已中止打包。"
  exit 1
fi
echo "jar 版本校验通过: v$JAR_VER"

echo "===== 4. 编译 Windows exe 启动器 ====="
mkdir -p build/launcher
cat > build/launcher/launcher.c << 'CEOF'
/*
 * 途蛙本地服务器 PC 版 —— Windows 启动器
 * 作用：用内置的 Liberica JRE 启动 app\TuwaServer.jar，无需用户安装 Java。
 * 若检测到 javaw.exe 缺失，给出明确提示。
 */
#include <windows.h>
#include <stdio.h>
#include <shlwapi.h>

#pragma comment(lib, "shlwapi.lib")

static void showError(const char *msg) {
    MessageBoxA(NULL, msg, "途蛙本地服务器", MB_OK | MB_ICONERROR);
}

int WINAPI WinMain(HINSTANCE hInst, HINSTANCE hPrev, LPSTR lpCmd, int nShow) {
    char exePath[MAX_PATH];
    char baseDir[MAX_PATH];
    char jrew[MAX_PATH];
    char javaw[MAX_PATH];
    char jar[MAX_PATH];
    char cmdLine[4096];

    /* 取本 exe 所在目录 */
    GetModuleFileNameA(NULL, exePath, MAX_PATH);
    strcpy_s(baseDir, MAX_PATH, exePath);
    PathRemoveFileSpecA(baseDir);

    /* 内置 JRE 的 javaw.exe */
    sprintf_s(jrew, MAX_PATH, "%s\\jre\\bin\\javaw.exe", baseDir);
    sprintf_s(javaw, MAX_PATH, "%s\\jre\\bin\\java.exe", baseDir);
    sprintf_s(jar, MAX_PATH, "%s\\app\\TuwaServer.jar", baseDir);

    if (GetFileAttributesA(jar) == INVALID_FILE_ATTRIBUTES) {
        showError("找不到 app\\TuwaServer.jar，请确认程序完整解压后再运行。");
        return 1;
    }

    /* 优先 javaw.exe（无控制台窗口） */
    char *javaBin = jrew;
    if (GetFileAttributesA(jrew) == INVALID_FILE_ATTRIBUTES) {
        javaBin = javaw;
        if (GetFileAttributesA(javaw) == INVALID_FILE_ATTRIBUTES) {
            showError("找不到内置 Java 运行环境 (jre\\bin\\javaw.exe)。\n请确认 jre 目录已完整解压。");
            return 1;
        }
    }

    /* 组装命令行：--add-modules 启用 JavaFX（Liberica Full JRE 内置） */
    sprintf_s(cmdLine, sizeof(cmdLine),
        "\"%s\" --add-modules javafx.controls,javafx.fxml "
        "-Dfile.encoding=UTF-8 -Dtuwa.app.dir=\"%s\" "
        "-jar \"%s\"",
        javaBin, baseDir, jar);

    STARTUPINFOA si;
    PROCESS_INFORMATION pi;
    ZeroMemory(&si, sizeof(si));
    si.cb = sizeof(si);
    ZeroMemory(&pi, sizeof(pi));

    if (!CreateProcessA(NULL, cmdLine, NULL, NULL, FALSE, 0, NULL, baseDir, &si, &pi)) {
        char err[512];
        sprintf_s(err, sizeof(err),
            "启动 Java 虚拟机失败。\n\n命令：%s\n错误码：%lu\n\n"
            "如果提示权限不足，请右键以管理员身份运行（DNS 需要 53 端口）。",
            cmdLine, (unsigned long)GetLastError());
        showError(err);
        return 1;
    }

    CloseHandle(pi.hThread);
    CloseHandle(pi.hProcess);
    return 0;
}
CEOF

command -v "$MINGW_CC" >/dev/null 2>&1 || MINGW_CC="gcc"
if ! command -v "$MINGW_CC" >/dev/null 2>&1; then
  echo "[错误] 找不到 MinGW-w64 C 编译器。请安装后重试，或设置 MINGW_CC 指向 gcc.exe。"
  exit 1
fi
"$MINGW_CC" -O2 -mwindows \
  -o dist/TuwaServer/TuwaServer.exe build/launcher/launcher.c \
  -lshlwapi
echo "启动器大小: $(du -h dist/TuwaServer/TuwaServer.exe 2>/dev/null | cut -f1)"

echo "===== 4b. 编译网卡层 DNS 劫持 / TCP 透明代理引擎 ====="
"$MINGW_CC" -O2 \
  -o dist/TuwaServer/DnsHijack.exe native/dnshijack.c \
  -lws2_32
echo "DnsHijack.exe 大小: $(du -h dist/TuwaServer/DnsHijack.exe 2>/dev/null | cut -f1)"

echo "===== 5. 复制 Windows JRE（含 JavaFX） ====="
rm -rf dist/TuwaServer/jre
cp -r "$JRE_WIN" dist/TuwaServer/jre
echo "JRE 复制完成: $(du -sh dist/TuwaServer/jre | cut -f1)"
echo "javaw 检查: $(ls dist/TuwaServer/jre/bin/javaw.exe 2>&1)"

echo "===== 5b. 复制 Npcap 安装包 ====="
NPCAP_SRC="$ROOT/thirdparty/npcap-1.90.exe"
if [ -f "$NPCAP_SRC" ]; then
  cp "$NPCAP_SRC" dist/TuwaServer/npcap-1.90.exe
  echo "Npcap 安装包已打包: $(du -h dist/TuwaServer/npcap-1.90.exe | cut -f1)"
else
  echo "[警告] 找不到 $NPCAP_SRC，发布包将不含 Npcap 安装包！"
fi

echo "===== 6. 建立数据目录 ====="
mkdir -p dist/TuwaServer/data/books/book/v1

echo "===== 7. 写说明文件 ====="
cat > dist/TuwaServer/使用说明.txt << EOF
途蛙本地服务器 PC 版
====================
版本：v$APP_VERSION

【这是什么】
官方服务器关闭后，用本机搭建一个"假的"途蛙服务器，让墨水屏阅读器继续正常下载书籍。
原理：本机开 WiFi 热点 → 阅读器连上来 → DNS 把域名指向本机 → 本机 HTTP 服务器应答。
DNS 支持 UDP+TCP 双协议，并自动接管固件硬编码的 223.5.5.5 / 223.6.6.6。

【网卡层 DNS 劫持（v2.4 起一键集成，重要）】
Windows 移动热点的 ICS 会把阅读器发往 223.5.5.5 的 DNS 查询经 NAT 直接转公网，
程序自带的 socket 层 DNS 服务收不到——这是之前"始终连原服务器"的根本原因。
v2.4 起，点"启动服务"后程序会自动在后台拉起 DnsHijack.exe（网卡层抓包伪造应答），
无需再手动开第二个程序；其劫持日志实时显示在程序"日志"标签页中，停止服务时自动关闭。
★ 前置依赖：需安装 Npcap（安装时保持默认选项），DnsHijack 才能抓包。
  v2.5 起已内置最新版 Npcap 1.90 安装包（npcap-1.90.exe），软件启动时会自动检测：
  未安装时会弹窗询问，点确定即打开安装程序（保持默认选项，弹 UAC 时点是），
  装完重启软件再点"启动服务"即可。若想手动装，也可双击包内的 npcap-1.90.exe。
  若从未装过，装完 Npcap 后需重启一次电脑。

【公网 IP 直连接管（v2.7 网卡层 TCP 透明代理，重要升级）】
部分请求学习机不走 DNS，而是直连缓存的官方服务器 IP（如 39.107.79.193:80），
日志里表现为"[连接] ... → 公网IP:80"——DNS 劫持对这些无效。
v2.6 尝试"把公网 IP 绑到本机 + 弱主机"让流量本地交付，实测无效：
Windows 移动热点 ICS 在网卡入口就把发往公网目标的包 NAT 转走了，本机协议栈收不到。
v2.7 改用与 DNS 劫持相同的、久经考验的网卡层方案：DnsHijack.exe 抓到学习机发往
公网 :80 的连接后，直接伪造 TCP 应答（SYN-ACK / ACK / 数据 / FIN），源 IP 伪装成
学习机要连的公网 IP，让学习机以为连上了官方服务器；后端真正桥接到本机 127.0.0.1:80，
把 HTTP 请求原样转发、把本地服务器的响应原样回传。日志显示"[TCP代理] ... 接管到本地"。
★ 所有公网 :80 连接一律接管到本机，不挑 IP、不需重连、不留残留 IP。
★ 只接管明文 80 端口，443 / HTTPS 一律放行，不影响需要证书的服务。
★ 停止服务时 DnsHijack 进程退出，连接与线程自动清理。

【本地服务数据 + 推送机制（v2.8 重要升级）】
拦截成功后，学习机会请求 /wms/firm/config/info、/wms/wait/download、/wms/notify、
/wms/book/push/info/list 等接口。v2.8 把这些接口的返回数据完整对齐原版 Android 服务端：
- 待下载列表按分类 cId 返回"已推送、未下载、本地有文件"的书，字段与原版逐项一致；
- 通知接口返回真实通知，学习机据此提示"有新书"；推送详情、推送书单也全部实现。
- 未推送过书时自动兼容回退：本地已有的书仍可直接下载（老用户不受影响）。

【书目管理：多级文件夹 + 推送按钮】
- "书目管理"页改为树形显示，按原始层级 功能分类 / 学段 / 出版社组 / 出版社 分层，
  和云端目录一致；从云端同步的书会自动保留四级路径。
- 新增"推送选中书籍"和"一键推送全部"按钮：选中书或文件夹 → 用导入区同一目标设备 SN → 推送。
  推送后学习机联网即可在待下载列表看到，并收到"新书推送"通知。
  必须先让学习机连上并请求一次服务（"设备"页出现 SN）才能选择设备推送。
- 提示：即使不点推送，本机已有的书也能被学习机直接下载（兼容模式）；推送按钮用于
  精确控制"哪本书推给哪台设备"以及让学习机主动收到新书提醒。

【传资源 + 纯文本电子书（v2.12 / v2.12.1）】
- 书目管理页同一视图内完成传资源：上方"选择资源文件…"添加 .txt/.hd/.tc/.bin，
  下方"导入并传新资源"一键转换/入库/推送；上下不再重复按钮，书库推送与导入推送
  共用同一目标设备 SN。
- .txt 电子书按官方实测格式转成 UTF-8 纯文本 .hd（不是二进制 TLV），默认归类"电子书"。
- 解析预览支持纯文本电子书 .hd：按墨水屏尺寸分页显示正文，右侧可直接编辑全文并另存新 .hd；
  二进制 TLV .hd / .tc / .bin 仍走原有条目解析与墨水屏预览。
- v2.12.1 劫持稳定性：伪造 SYN-ACK 丢失时自动补发；第三次 ACK 序号与本地 ISN 不一致时
  按兼容模式继续；增大抓包缓冲并按热点网段补强公网 80 阻断规则，减少"有 SYN-ACK 但没请求"。

【图片解析与新建资源（v2.13）】
- .hd / .tc / .bin 内嵌的 1bpp 位图块会被解析出来，在墨水屏预览中按 XML 位置叠加显示；
  详情页可逐张导出 PNG。TC/BIN 的 front/back/trumpet 与自定义图片引用均已覆盖。
- 文件解析窗口的"生成新文件…"改为自定义书籍向导：
  * HD：每行"标题|作者|朝代|正文[|图片路径[|音频路径]]"，可批量生成带插图/音频的 .hd；
  * TC：封面/背景用分层编辑器添加图片、文字、符号、图标，支持拖动/缩放/旋转/翻转/调序/
    交集差集布尔运算，再选择 MP3 生成 .tc；生成后自动加入书库并刷新书目管理。
- 抖动方式可选 Floyd–Steinberg / 4×4 / 8×8，预览与最终写入一致；提供"抖动预览"按最终效果查看。

【单词书音频与插图修复 + 生成向导升级（v2.14）】
- 修复单词类 .hd 在解析界面看不到音频和图片的问题：
  * 单词音频实际存放在 wordAudioOffset / exampleAudioOffset 两个槽位，改为分别显示
    "单词发音""例句发音""朗读音频"，可播放并导出 MP3；
  * 官方 .hd 的音频与图片都是明文（ID3 头 / MP3 帧同步），旧版会把明文 MP3 当密文
    DES 解密成乱码，现改为先识别明文格式再决定是否解密；
  * 单词插图位于条目的 etype=3 槽位，改为正确提取，并在墨水屏预览里与文字叠加显示；
  * 新增"导出全书音频为 MP3…"批量导出；
  * 修复 MP3 提取缺陷：低码率帧放不下 LAME 扩展头的数组越界崩溃、大 ID3 标签找不到音频帧。
- "生成书籍"页与解析窗口"生成新文件…"共用同一套向导：
  * "生成格式"可选 HD·古诗文 / HD·单词 / HD·句子 / TC·音乐 / BIN（暂未支持）；
  * "分类"可选 背单词/听力练习/口语通关/古诗文/知识卡片/电子书/听书馆；
  * 逐条填写主字段（单词或标题）、音标/作者、正文或例句、插图、发音、例句发音；
    TC 逐首填写歌名、作者、歌词、封面、背景、MP3。
- 版本号自动同步：构建时以 build.sh 的 APP_VERSION 改写源码版本常量，打包后校验
  jar 内版本，不一致直接中止，修复"改了版本号但打包了旧 class 导致标题版本不更新"。

【学习机请求被转到官方服务器（v2.14.1）】
根因是防火墙的"阻断热点网卡公网 80 直连"规则从未真正创建：
- netsh advfirewall 不支持 interface= 参数（合法的是 interfacetype=），
  用 interface= 会报"指定的接口类型无效"并直接中止整条命令，规则根本不存在；
- 改用 PowerShell 的 -InterfaceAlias 同样失败：Windows 移动热点的虚拟网卡
  （Microsoft Wi-Fi Direct Virtual Adapter）不出现在 Get-NetAdapter 里，
  必然报 "The specified interface was not found"。
于是真实服务器照常应答，与网卡层伪造的 SYN-ACK 竞争，抢先到达的会把学习机的
连接带到官方服务器去（本地明明在应答，请求却走了官方）。

改为按「热点网段源 IP + 目标 IP + 远程端口 80」组合精确阻断：
- 官方服务器 IP 静态列表 + 运行时动态发现（DnsHijack 每次接管都会打印目标 IP，
  发现新 IP 立刻补规则），官方 IP 变化也能自动跟上；
- 带上源网段 192.168.137.0/24，只拦学习机流量，PC 自身的云端同步/官方接口访问不受影响；
- 修掉"规则添加失败却仍打印『已阻断』"的误导日志。

【设备加载不出资源列表（v2.14.4）】
设备能连上、能登录，但 wait/download 返回空列表，一个资源都加载不出来：
- 设备上报的 SN（jgcode）参数名大小写不敏感，原实现只认全小写 "jgcode"，
  取不到值就回退到占位 SN AAAA00000000 并把它注册成真实设备；
- 推送队列 push_state 里记的是另一个 SN，严格按 SN 过滤就查不到任何书。
现在：
- 参数名改为大小写不敏感（jgcode / Jgcode / JGCode 都能取到）；
- 解析出的 SN 若是占位值不再当设备身份，token 解析失败时改用最近活跃的真实设备；
- devices 表新增 clientIp 字段记录设备来源 IP；
- wait/download 查不到时依次回退：按来源 IP 关联推送记录 → 若全局只有一台设备在推送
  就用它的队列。SN 识别偏差不再导致设备加载不出资源。
- 顺带修掉 /book/v1/ 使用说明 404：传书时文件名统一用官方惯例「bookId_时间戳.ext」
  （原名含空格会被学习机截断 URL），服务端 handleOss 增加按书名/前缀的多级回退。

【拦截机制整体回退到 v2.10.2 稳定版（v2.15.0）】
用户实测 D:\TuwaServer-PC-v2.10 可稳定拦截。对照 git 历史 1831977（v2.10.2，
即 v2.10.1 安装包对应源码）逐文件比对发现：稳定版只使用「纯 DNS 劫持 +
v2.7 网卡层 TCP 透明代理（伪造 SYN-ACK，后端桥接 127.0.0.1:80）」一套机制。
v2.14.1 起删掉原有的热点网卡出站 80 阻断，改为按官方 IP 精确阻断，并陆续加入
入站/出站 IP 阻断、SYN 阶段 RST、入站 RST、路由层预绑定官方 IP、keep-alive，
真机表现为「重启正常、刷新走官方或被截断、删除不稳定」——这些增强彼此打架，
反而制造 SYN-ACK 竞态。实测 netsh advfirewall 根本不支持 interface= 参数
（报"指定的接口类型无效"），按官方 IP 的阻断规则又挡不住 CDN 轮换与 ICS NAT 转发。
现在：把拦截基础设施（native/dnshijack.c、WinNet、DnsHijackManager、
TcpTakeover、MainApp 启动接线、TuwaHttpServer 连接处理）完整回退到 v2.10.2 状态，
v2.14.x 新增的业务功能（书目管理集成传资源、图片解析预览、分层新建 HD/TC、
纯文本电子书、/wms/token 本地 base、下载路径回退、clientIp 推送队列关联）全部保留。
HTTP 恢复单请求短连接（Connection: close，线程池 8），与 v2.7 引擎
「后端 EOF → 发 FIN」状态机一致。

【重启后正常、刷新又失败、删除不稳定（v2.14.8）】
逐连接比对日志确认：出现"SYN阶段RST"的连接 100% 有"转发请求"并返回 [LOCAL] 200，
缺失该 RST 的连接 100% 无转发请求（设备与真实服务器完成握手）。根因有两个确定性 bug：
1) 入站 RST 的 seq 错用 SYN-ACK 的 seq（服务器 ISN），应取 ACK 字段（客户端 ISN+1）
   才能落在服务器接收窗口内——旧 RST 被内核直接丢弃，从没真正掐断过真实连接；
2) SYN 阶段 RST 设成 pending 交给 pump 延迟 12ms 发，设备若先收到真实 SYN-ACK
   会回 RST，handle_tcp 的 has_rst 分支立即 tcp_release，pump 再也发不出。
现在：SYN 回调里同步直接注入 RST（seq=客户端ISN+1），不再依赖 pump 调度；
入站 RST 序号改用 SYN-ACK 的 ACK 字段；本地 HTTP 服务与 TCP 代理改 keep-alive，
第一条落到本地的连接被设备连接池持续复用，不再每次刷新都新建连接触发竞态。
线程池 8→32 支撑长连接，空闲 30s 超时回收。

【二次刷新仍走官方/被截断（v2.14.7）】
v2.14.6 已确认路由层接管生效（14/14 官方 IP 预绑定、弱主机收发开启），
首次传书全程 [LOCAL] 且下载 200。但设备刷新列表时，应用层的 DNS 缓存
（okhttp 连接池）仍用缓存的官方 IP 直连，不重新查 DNS——DNS 劫持够不到。
更关键：现有入站阻断规则拦不住真实 SYN-ACK——Npcap 抓包在 NDIS 层、
比防火墙底层，且 ICS NAT 把学习机 SYN 源地址改写成 PC 物理 IP，
入站规则按源匹配不可靠；SYN 阶段伪造的 RST 经 NAT 后源地址也被改写，
服务器不认，真实 SYN-ACK 仍抢答，表现为"握手完成后端=OK 但没有转发请求"。
现在：为每个官方 IP 增加【出站阻断】规则（dir=out, action=block,
remoteport=80, remoteip=官方IP）。目标 IP 经 ICS NAT 转发时不被改写，
规则稳定命中，把学习机发往官方 IP:80 的 SYN 拦在本机——真实服务器
收不到 SYN 就不回 SYN-ACK，竞态从根源消除；Npcap 伪造的 SYN-ACK 由
网卡层直接注入 NDIS、不经防火墙出站，成为设备唯一可见的应答，
所有官方目标连接稳定落到本地 127.0.0.1:80。本机访问 127.0.0.1:80
代理后端不受影响（目标不是公网官方 IP）。停止服务时同步清理出站规则。

【首次正常、后续官方数据或被截断（v2.14.6）】
列表接口已稳定返回本地数据，但设备用缓存的官方 IP（如 39.107.79.193:80）
直连时，TCP 透明代理与真实服务器发生 SYN-ACK 竞态：旧逻辑等收到真实
SYN-ACK 才回 RST，此时设备可能已接受真实 SYN-ACK 完成握手、序号已滑动，
固定 seq 的 RST 被忽略，官方数据（flags=0x10/0x18）与本地应答竞争，
表现为"第一次能拿本地推送，后面变官方或被截断"。
现在：DnsHijack 在 SYN 阶段就主动向真实服务器发 RST（延迟 12ms 确保
ICS NAT 映射已建立），从源头阻止它回 SYN-ACK，设备只认本地伪造的应答；
保留入站 SYN-ACK RST 作为兜底。引擎版本标识升为 v2.14.6。

【下载仍走官方 OSS（v2.14.5）】
抓包实证：/wms/wait/download 虽然由本机返回，但响应里的 url 只是相对路径
「/book/v1/xxx.hd」。固件会把这个路径拼到「下载 base」后面，而 base 来自
/wms/token 响应的 data.base；旧版 PC 服务端没有这个路由，设备拿不到本地 base，
回退到固件硬编码的 http://p.s3.tuwa.starot.com，于是下载请求跑去了官方服务器。
现在：
- 补齐 /wms/token 与 /wms/token/refresh（GET/POST 都接受），返回
  data.base = http://热点IP（默认 http://192.168.137.1）；
- 同时返回 token/expired 与 access_token/refresh_token/expires_in/created_at
  两套字段，兼容不同固件解析；
- 登录响应也附带 base 作为兜底；
- 官方 IP 静态阻断列表补入抓包实测的 p.s3 两个 IP（54.222.112.3/.59）。

【设备下载书籍 404（v2.14.3）】
学习机请求 /book/v1/使用说明 返回 404：
- 传书时本地文件沿用原始名（含空格/中文，如「使用说明 - 副本.hd」），
  下载 URL 也就带上了空格。学习机解析这个 URL 时会截断，只取到「使用说明」，
  与磁盘上的文件名对不上 → 404。
- 现在传书统一用官方惯例命名「bookId_时间戳.ext」（纯 ASCII、无空格），
  原书名保留在数据库 name 字段，设备列表显示的仍是原名。
- 服务端 handleOss 增加多级回退：精确文件名 → book/v1/ 目录 → 书名精确匹配 →
  去掉扩展名再匹配 → 书名前缀匹配。旧文件（已带空格）也能正常下载。

【学习机仍被官方服务器抢答（v2.14.2）】
v2.14.1 的阻断规则有两个致命问题：
1) 方向错了 —— 建的是【出站】规则。学习机的 SYN 被 ICS 转发到物理网卡时源地址
   会被 NAT 改写成 PC 的物理 IP，按「源网段」匹配的出站规则根本命中不了；
2) 时序晚了 —— 规则是 DnsHijack 打印目标 IP 之后才动态建的，而 SYN 在那之前
   就已经发出去了，真实服务器照样抢答（日志里"已应答SYN-ACK"永远早于"已阻断"）。

v2.14.2 三管齐下：
- 改为【入站】阻断：真实服务器的 SYN-ACK 是入站到热点虚拟网卡的，目的地址还是
  学习机的 192.168.137.x，入站规则能稳定命中，真实服务器的回包被直接丢弃；
- 启动时先解析官方域名（CDN 会轮换 IP），把当前所有 IP 预建成规则，
  保证学习机第一次连接时规则就已存在（实测预建 10 条）；
- 新增网卡层拦截：DnsHijack 抓到真实服务器发来的 SYN-ACK 时立即回一个 RST，
  掐断真实服务器那条连接，从根本上消除抢答（不依赖防火墙是否生效）。

【设备页：设备信息编辑 + 功能模块（v2.9 重要升级）】
"设备"页完整对齐手机 App：
- 设备信息卡片显示 昵称 / 出生日期 / 性别 / 年级 / 核酸登记码 / SN / 型号 / 固件版本 / 账号。
  点"编辑"可修改昵称、出生年月、性别、年级、核酸登记码，保存后学习机下次请求
  /wms/baby 即返回新值并显示，无需重启服务。
- 功能模块入口 7 个：学习记录、学习计划、积分、通知、推送队列、功能开关管理、固件配置。
  积分 / 功能开关 / 固件配置写入设备配置后，学习机请求对应接口即时生效；
  通知模块可新增通知；学习记录 / 学习计划 / 推送队列实时查看本机数据。
- 多设备时顶部下拉框切换，每个设备的资料与配置独立保存。

【DNS 两种模式（设置页切换）】
- 万能劫持（默认，推荐）：所有域名的 A 查询一律返回本机 IP，不管阅读器查什么域名都接住。
  适合"不清楚固件实际查哪些域名"的情况。缺点：本机自身上网的 DNS 也会被指向本机。
- 白名单模式：只劫持途蛙/NTP 域名，其它域名放行到真实 DNS。本机上网不受影响，
  但阅读器若查询白名单外的域名就不会被劫持。

【使用步骤】
1. 右键 TuwaServer.exe → "以管理员身份运行"
   （管理员权限是必须的：DNS 要占用 53 端口，HTTP 占用 80 端口）

2. 在程序里点"启动服务"

3. 开启 Windows 移动热点：
   设置 → 网络和 Internet → 移动热点 → 打开
   （如果是 Win10 早期版本，也可以用命令：
     netsh wlan set hostednetwork mode=allow ssid=TuwaServer key=12345678
     netsh wlan start hostednetwork）

4. 确认"热点 IP"设置正确：
   Windows 移动热点的网关通常是 192.168.137.1
   可用 ipconfig 查看"无线局域网适配器 本地连接*"的 IPv4 地址确认

5. 让墨水屏阅读器连接这个热点，然后联网即可

【云端同步（v1.9 新增，推荐）】
如果你还有官方账号（能短信登录），可从云端把正版资源直接同步下来，
文件名与官方完全一致，学习机点下载/打开即可命中，无需手动改名：
1. 打开「云端同步」标签页
2. 填手机号 → 点"发送验证码" → 填收到的验证码 → 点"登录"
3. 点"获取我的设备 rid"（会自动填入，也可手动输入 rid）
4. 点"扫描全部资源"，按四级目录递归列出云端所有分类和书籍（约 441 本）
5. 勾选要的书点"同步选中"，或点"一键同步全部"
   下载的文件按官方文件名（如 6418_1672994681729.tc）存入 book/v1/ 并自动入库
token 只保存在本机 config.json；登录后有效期约 10 天，过期重新短信登录即可。

【离线分享：导出/导入资源包（v2.3 新增）】
官方服务器关闭后，仍可把已同步的资源打包分享给别人：
- 导出：云端同步页 → "导出资源包" → 选择保存位置，生成单个 zip
  （含所有已下载书籍文件 + 书名/分类/作者等元数据）
- 导入：云端同步页 → "导入资源包" → 选择别人分享的 zip
  文件按官方文件名还原到 book/v1/，自动入库；已存在的书自动跳过，不重复
- 对方无需登录官方账号，导入后启动服务，学习机即可正常下载/打开
- iPhone/安卓手机之间、不同电脑之间均可互传这个 zip 文件

【导入/生成书籍】
- 导入：书目管理 → "选择资源文件…"，选择 .txt / .hd / .tc / .bin 后点"导入并传新资源"
- 生成：生成书籍 → 填书名，按格式输入内容 → "生成 .hd 并入库"
  内容格式：每行一条，用 | 分隔
    标题|作者|朝代|正文
  正文中的换行写成 \n
  示例：
    静夜思|李白|唐|床前明月光，疑是地上霜。\n举头望明月，低头思故乡。

【常见问题】
Q: 提示端口被占用？
A: 80 端口常被 IIS/Skype/Apache 占用。到"设置"页把 HTTP 端口改成 8080，
   然后用管理员身份执行端口转发：
   netsh interface portproxy add v4tov4 listenport=80 listenaddress=0.0.0.0 connectport=8080 connectaddress=127.0.0.1

Q: DNS 启动失败？
A: 一定是没用管理员权限运行。退出后右键"以管理员身份运行"。

Q: 点击"启动服务"后窗口未响应、要等一两分钟才出日志？（v1.8 已修复）
A: 旧版把网卡绑定/防火墙/端口监听等阻塞命令串行跑在界面线程上，PowerShell 冷启动累计
   很久，导致窗口卡死、日志最后一次性吐出。v1.8 把整个启动/停止流程移到后台线程，
   点按钮后立即显示"正在启动…"，日志实时刷新，界面不再未响应。同时把原来十几次
   PowerShell 调用合并成 2 次，实际启动也快了很多。

Q: 启动服务后 Windows 移动热点自动关闭 / 本机断网？（v1.7 已彻底修复）
A: 根因：单块 WiFi 机器同时上网+开热点时，物理 WLAN 和热点虚拟网卡都由 ICS 管理。
   给它们任何一个绑 DNS 接管 IP 都会触发 Windows 网络诊断 DHCP 重置（v1.6 断网+热点退出）
   或 ICS 重置（v1.4 热点关闭）。v1.7 改为把 223.5.5.5/223.6.6.6 绑到独立的
   "Microsoft KM-TEST 环回网卡"——物理网卡和热点网卡都不动，实测热点不关、上网正常。
   首次使用需装一次环回网卡（见下面一问），之后程序自动绑定。

Q: 提示"找不到 KM-TEST 环回网卡"怎么办？（v1.7 新增）
A: 以管理员身份打开 PowerShell / 命令提示符，运行 hdwwiz 回车，依次选：
   「是，我已经连接了此硬件」→「安装我手动从列表选择的硬件(高级)」→「网络适配器」
   → 厂商 Microsoft、型号「Microsoft KM-TEST 环回适配器」→ 一路下一步到完成。
   装好后重新点"启动服务"即可。这是一次性操作，之后无需再管。
   （若装的时候提示驱动未签名，搜索"KM-TEST 环回适配器 未签名"按提示临时关闭驱动签名强制。）

Q: 停止服务后热点网卡残留 8.8.8.8 / 8.8.4.4 / 1.1.1.1？（v1.6 已修复）
A: 旧版按网卡名/索引删除 secondary IP，热点重启后索引变化导致删不干净。v1.6 启动前和停止时
   都会按 IP 全局清理全部历史接管地址（含旧版残留），无需手动处理。

Q: 阅读器还是连不上？
A: 检查四点：①程序是否已启动服务 ②热点 IP 设置是否和本机网关一致
   ③阅读器是否连的是本机的热点 ④日志页有没有 DNS 查询进来。
   若日志里只有 QQ/搜狗/360 等域名（本机自己），说明阅读器的查询没到本机——
   确认它连的是本机热点、且热点已开启。开启"万能劫持"后，任意域名的查询都会出现在日志里。

Q: 本机上网变慢或打不开网页？
A: 万能劫持模式下本机 DNS 也被指向本机。改回"白名单模式"即可（设置页取消勾选万能劫持，保存后重启服务）。

Q: 数据存在哪？
A: data 目录下：config.json（设置）、tuwa.db（书目数据库）、books（书籍文件）

【目录结构】
TuwaServer.exe     启动器
jre\               内置 Java 运行环境（含 JavaFX），无需另外安装 Java
app\TuwaServer.jar 主程序
data\              数据目录（设置、数据库、书籍）
EOF

echo "===== 构建完成 ====="
echo "输出目录: $(cd dist/TuwaServer && pwd)"
du -sh dist/TuwaServer
