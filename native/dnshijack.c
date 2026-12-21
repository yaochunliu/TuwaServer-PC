/*
 * DnsHijack.exe - 网卡层 DNS 劫持 + TCP 透明代理引擎 (Npcap / WinPcap 兼容)
 *
 * 【DNS 劫持】抓 UDP:53 查询，在网卡层伪造应答，源 IP 伪装成学习机查询的
 *   目标 IP (如 223.5.5.5)，A 记录指向热点 IP。绕开 ICS NAT。
 *
 * 【v2.7 TCP 透明代理】解决"学习机缓存公网 IP 直连、DNS 劫持管不到"的问题。
 *   抓热点网段发往公网 :80 的 TCP 连接，在网卡层伪造完整的 TCP 应答
 *   (SYN-ACK / ACK / PSH-ACK / FIN)，源 IP 伪装成学习机要连的公网 IP，
 *   让学习机以为连上了官方服务器；后端用一个真实的 Winsock socket 连接
 *   本机 127.0.0.1:80 (TuwaHttpServer)，把 HTTP 请求原样转发、把响应原样
 *   回传。全程不经过本机协议栈对学习机包的"本地交付"，与 DNS 劫持同理，
 *   是 Windows 移动热点 ICS 环境下唯一能真正接管公网 TCP 连接的方式。
 *
 * 用法：
 *   DnsHijack.exe [热点IP]               默认 192.168.137.1
 *   DnsHijack.exe [热点IP] -notcp        只做 DNS 劫持，关闭 TCP 透明代理
 *   DnsHijack.exe -list                  列出所有网卡及索引
 *   DnsHijack.exe [热点IP] -iface <索引>  只抓指定网卡（默认抓所有）
 *   DnsHijack.exe [热点IP] -quiet        不打印每条劫持日志
 *
 * 依赖：Npcap 安装后提供 wpcap.dll（动态加载，编译期不需要 SDK 头文件）
 * 编译：x86_64-w64-mingw32-gcc -O2 -o DnsHijack.exe dnshijack.c -lws2_32
 */
#define WIN32_LEAN_AND_MEAN
#include <windows.h>
#include <winsock2.h>
#include <stdio.h>
#include <string.h>
#include <stdlib.h>
#include <stdint.h>

/* ---------------- pcap ABI 结构（与 winpcap/npcap 二进制兼容） ---------------- */
typedef struct pcap pcap_t;

struct tuwa_timeval { long tv_sec; long tv_usec; };
typedef struct {
    struct tuwa_timeval ts;
    unsigned int caplen;
    unsigned int len;
} pcap_pkthdr_t;

struct bpf_insn_t { unsigned short code; unsigned char jt; unsigned char jf; unsigned int k; };
typedef struct { unsigned int bf_len; struct bpf_insn_t *bf_insns; } bpf_program_t;

typedef struct pcap_addr_t {
    struct pcap_addr_t *next;
    struct sockaddr *addr;
    struct sockaddr *netmask;
    struct sockaddr *broadaddr;
    struct sockaddr *dstaddr;
} pcap_addr_t;

typedef struct pcap_if_t {
    struct pcap_if_t *next;
    char *name;
    char *description;
    pcap_addr_t *addresses;
    unsigned int flags;
} pcap_if_t;

/* pcap_if  flags */
#define PCAP_IF_LOOPBACK 0x00000001

/* ---------------- 动态加载的 pcap 函数 ---------------- */
typedef int     (*fn_findalldevs)(pcap_if_t **, char *);
typedef void    (*fn_freealldevs)(pcap_if_t *);
typedef pcap_t *(*fn_open_live)(const char *, int, int, int, char *);
typedef int     (*fn_compile)(pcap_t *, bpf_program_t *, const char *, int, unsigned int);
typedef int     (*fn_setfilter)(pcap_t *, bpf_program_t *);
typedef int     (*fn_next_ex)(pcap_t *, pcap_pkthdr_t **, const u_char **);
typedef int     (*fn_sendpacket)(pcap_t *, const u_char *, int);
typedef int     (*fn_setbuff)(pcap_t *, int);
typedef void    (*fn_close)(pcap_t *);
typedef const char *(*fn_geterr)(pcap_t *);
typedef int     (*fn_datalink)(pcap_t *);

static fn_findalldevs p_findalldevs;
static fn_freealldevs p_freealldevs;
static fn_open_live  p_open_live;
static fn_compile    p_compile;
static fn_setfilter  p_setfilter;
static fn_next_ex    p_next_ex;
static fn_sendpacket p_sendpacket;
static fn_setbuff    p_setbuff;
static fn_close      p_close;
static fn_geterr     p_geterr;
static fn_datalink   p_datalink;

static volatile int g_running = 1;
static int g_quiet = 0;
static int g_tcp_enabled = 1;             /* v2.7: TCP 透明代理总开关 */
static uint32_t g_hotspot_ip_net;
static char g_hotspot_ip_str[64];
static uint32_t g_hotspot_net3;   /* 热点IP前3字节(主机序)，用于来源网段过滤 */

/* ---------------- DNS 去重表（同一查询可能出现在多块网卡） ---------------- */
#define DEDUP_SLOTS 512
typedef struct {
    uint32_t src_ip;
    uint16_t src_port;
    uint16_t txid;
    DWORD    ts;
} DedupEntry;
static DedupEntry g_dedup[DEDUP_SLOTS];
static CRITICAL_SECTION g_dedup_cs;

static int is_duplicate(uint32_t src_ip, uint16_t src_port, uint16_t txid) {
    int hit = 0, i;
    DWORD now = GetTickCount();
    EnterCriticalSection(&g_dedup_cs);
    for (i = 0; i < DEDUP_SLOTS; i++) {
        if (g_dedup[i].txid == txid && g_dedup[i].src_port == src_port &&
            g_dedup[i].src_ip == src_ip && (now - g_dedup[i].ts) < 3000) {
            hit = 1;
            break;
        }
    }
    if (!hit) {
        static int w = 0;
        g_dedup[w].src_ip = src_ip;
        g_dedup[w].src_port = src_port;
        g_dedup[w].txid = txid;
        g_dedup[w].ts = now;
        w = (w + 1) % DEDUP_SLOTS;
    }
    LeaveCriticalSection(&g_dedup_cs);
    return hit;
}

/* ---------------- 加载 pcap ---------------- */
static int load_pcap(void) {
    HMODULE h = LoadLibraryA("wpcap.dll");
    if (!h) h = LoadLibraryA("C:\\Windows\\System32\\Npcap\\wpcap.dll");
    if (!h) {
        fprintf(stderr, "[错误] 无法加载 wpcap.dll。请先安装 Npcap（安装时保持默认选项）。\n");
        return 0;
    }
#define BIND(fn, name) p_##fn = (fn_##fn)GetProcAddress(h, name); if (!p_##fn) { fprintf(stderr,"[错误] 缺少 pcap 函数: %s\n", name); return 0; }
    BIND(findalldevs,  "pcap_findalldevs")
    BIND(freealldevs,  "pcap_freealldevs")
    BIND(open_live,    "pcap_open_live")
    BIND(compile,      "pcap_compile")
    BIND(setfilter,    "pcap_setfilter")
    BIND(next_ex,      "pcap_next_ex")
    BIND(sendpacket,   "pcap_sendpacket")
    BIND(close,        "pcap_close")
    BIND(geterr,       "pcap_geterr")
    BIND(datalink,     "pcap_datalink")
#undef BIND
    /* 可选：加大内核抓包缓冲，降低热点网卡高负载时丢失第三次 ACK / HTTP 数据包的概率 */
    p_setbuff = (fn_setbuff)GetProcAddress(h, "pcap_setbuff");
    return 1;
}

/* ---------------- IP 校验和 ---------------- */
static uint16_t ip_checksum(const u_char *data, int len) {
    uint32_t sum = 0;
    int i;
    for (i = 0; i + 1 < len; i += 2) sum += ((uint16_t)data[i] << 8) | data[i + 1];
    if (i < len) sum += (uint16_t)data[i] << 8;
    while (sum >> 16) sum = (sum & 0xFFFF) + (sum >> 16);
    return (uint16_t)(~sum);
}

/* ==================================================================== *
 *                 v2.7 TCP 透明代理（网卡层伪造 TCP 应答）               *
 * ==================================================================== */
#define MAX_TCP_CONN      128
#define TCP_MSS           1400
#define TCP_WIN_BASE      65535
#define PENDING_CAP       (256 * 1024)
#define CONN_TIMEOUT_MS   60000

/* 连接状态 */
#define ST_SYN_RCV   1   /* 已回 SYN-ACK，等第三次握手 */
#define ST_ESTAB     2   /* 已建立，转发 HTTP */
#define ST_CLI_FIN   3   /* 客户端发来 FIN */
#define ST_SERV_FIN  4   /* 我方已发 FIN，等客户端 ACK */
#define ST_CLOSE     5   /* 待回收 */

typedef struct {
    int used;
    DWORD last_ts;
    DWORD create_ts;
    /* 四元组（网络序原始字节，直接用于构造包） */
    u_char cli_ip[4];
    u_char srv_ip[4];
    uint16_t cli_port;      /* 主机序 */
    uint16_t srv_port;      /* 主机序 */
    /* 二层 MAC */
    u_char cli_mac[6];
    u_char gw_mac[6];
    /* 序号（主机序 uint32，用无符号加减天然处理回绕） */
    uint32_t cli_isn;
    uint32_t srv_isn;
    uint32_t cli_seq;       /* 期望收到的客户端下一序号 = 应答 ACK 值 */
    uint32_t srv_seq;       /* 我方下一个发送序号 */
    uint32_t srv_ack;       /* 客户端已确认的我方序号 */
    uint16_t cli_win;       /* 客户端通告窗口 */
    int state;
    int fin_sent;
    int logged_req;         /* v2.10.2：每个连接只打印一次请求行，便于定位 */
    int synack_retries;     /* v2.12.1：伪造 SYN-ACK 丢失时补发次数 */
    /* 【v2.14.6】SYN 阶段主动向真实服务器发 RST，从源头阻止 SYN-ACK 产生。
       延迟到 rst_due_ts 再发，确保设备的 SYN 已经过 ICS NAT 出去、NAT 映射已建立。 */
    int rst_to_server_pending;
    DWORD rst_due_ts;
    /* 后端 socket -> 127.0.0.1:80 */
    SOCKET backend;
    int backend_eof;
    /* 客户端请求缓冲（多余的字节暂存，最多一点） */
    unsigned char reqbuf[16384];
    int req_len;
    /* 待发给客户端的响应缓冲（环形压缩用线性 + off/len） */
    unsigned char *pending;
    int pending_cap;
    int pending_off;
    int pending_len;
    /* 抓到 SYN 的 handle，发包用它，保证从同一网卡发出 */
    pcap_t *handle;
} TcpConn;

static TcpConn g_tcp[MAX_TCP_CONN];
static CRITICAL_SECTION g_tcp_cs;
static uint32_t g_isn_seed = 0;

static uint32_t gen_isn(void) {
    g_isn_seed += 0x10019;
    return (uint32_t)GetTickCount() + g_isn_seed;
}

/* 判断目标 IP 是否公网（排除私网/回环/链路本地/组播/保留）。 */
static int is_public_ip(const u_char *ip) {
    int a = ip[0], b = ip[1];
    if (a == 10 || a == 127 || a == 0) return 0;
    if (a == 172 && b >= 16 && b <= 31) return 0;
    if (a == 192 && b == 168) return 0;
    if (a == 169 && b == 254) return 0;
    if (a >= 224) return 0;
    if (a == 100 && b >= 64 && b <= 127) return 0; /* CGNAT */
    return 1;
}

static uint16_t tcp_checksum(const u_char *src_ip, const u_char *dst_ip,
                             const u_char *tcp, int tcplen) {
    uint32_t sum = 0;
    int i;
    sum += ((uint16_t)src_ip[0] << 8) | src_ip[1];
    sum += ((uint16_t)src_ip[2] << 8) | src_ip[3];
    sum += ((uint16_t)dst_ip[0] << 8) | dst_ip[1];
    sum += ((uint16_t)dst_ip[2] << 8) | dst_ip[3];
    sum += 6;                       /* IPPROTO_TCP */
    sum += (uint16_t)tcplen;
    for (i = 0; i + 1 < tcplen; i += 2) sum += ((uint16_t)tcp[i] << 8) | tcp[i + 1];
    if (i < tcplen) sum += (uint16_t)tcp[i] << 8;
    while (sum >> 16) sum = (sum & 0xFFFF) + (sum >> 16);
    return (uint16_t)(~sum);
}

/* 【v2.10.2】发送失败计数，避免 pcap_sendpacket 静默失败被误记为"已应答" */
static int g_tcp_send_fail = 0;

/* 构造并发送一个 TCP 包给学习机（源 IP 伪装成公网目标 IP） */
static void send_tcp_pkt(pcap_t *h, TcpConn *c, uint8_t flags,
                         const u_char *payload, int plen) {
    u_char out[1600];
    u_char *oip, *otcp;
    uint16_t total, cs, tcs;
    uint32_t s, a;
    int out_len;

    if (plen > TCP_MSS) plen = TCP_MSS;
    memset(out, 0, sizeof(out));
    memcpy(out,     c->cli_mac, 6);   /* dst MAC = 学习机 */
    memcpy(out + 6, c->gw_mac,  6);   /* src MAC = 网关 */
    out[12] = 0x08; out[13] = 0x00;

    oip = out + 14;
    total = (uint16_t)(20 + 20 + plen);
    oip[0] = 0x45; oip[1] = 0;
    oip[2] = (total >> 8) & 0xFF; oip[3] = total & 0xFF;
    oip[4] = 0x12; oip[5] = 0x34;
    oip[6] = 0x40; oip[7] = 0;
    oip[8] = 64; oip[9] = 6;          /* TTL=64, TCP */
    oip[10] = 0; oip[11] = 0;
    memcpy(oip + 12, c->srv_ip, 4);  /* 源 IP = 伪装的公网 IP */
    memcpy(oip + 16, c->cli_ip, 4);  /* 目的 IP = 学习机 */
    cs = ip_checksum(oip, 20);
    oip[10] = (cs >> 8) & 0xFF; oip[11] = cs & 0xFF;

    otcp = out + 34;
    otcp[0] = (c->srv_port >> 8) & 0xFF; otcp[1] = c->srv_port & 0xFF;
    otcp[2] = (c->cli_port >> 8) & 0xFF; otcp[3] = c->cli_port & 0xFF;
    s = htonl(c->srv_seq); memcpy(otcp + 4, &s, 4);
    a = htonl(c->cli_seq); memcpy(otcp + 8, &a, 4);
    otcp[12] = 0x50;                  /* data offset = 5 (20 bytes) */
    otcp[13] = flags;
    otcp[14] = 0xFF; otcp[15] = 0xFF; /* window = 65535 */
    otcp[16] = 0; otcp[17] = 0;       /* checksum 先清零 */
    otcp[18] = 0; otcp[19] = 0;
    if (plen > 0) memcpy(out + 54, payload, (size_t)plen);
    tcs = tcp_checksum(c->srv_ip, c->cli_ip, otcp, 20 + plen);
    otcp[16] = (tcs >> 8) & 0xFF; otcp[17] = tcs & 0xFF;

    out_len = 54 + plen;
    /* 【v2.10.2 关键修复】以太网最小帧长 60 字节（不含 FCS）。
       纯 ACK/SYN-ACK 只有 54 字节，属于 runt frame，Windows 移动热点虚拟网卡
       会直接丢弃，导致设备永远收不到伪造应答、反复重发 SYN；旧代码还把
       p_sendpacket 的结果忽略掉，日志误报"已应答 SYN-ACK"。
       out[] 已 memset 为 0，补齐的尾部就是合法 Ethernet padding；
       IP Total Length 仍是 20+20+plen，上层会忽略这些填充字节。 */
    if (out_len < 60) out_len = 60;

    if (p_sendpacket(h, out, out_len) != 0 && !g_quiet) {
        if (g_tcp_send_fail++ < 20) {
            printf("[发送失败] TCP 应答 %d.%d.%d.%d:%d → %d.%d.%d.%d  flags=0x%02x len=%d: %s\n",
                   c->srv_ip[0], c->srv_ip[1], c->srv_ip[2], c->srv_ip[3], c->srv_port,
                   c->cli_ip[0], c->cli_ip[1], c->cli_ip[2], c->cli_ip[3],
                   flags, out_len, p_geterr(h));
            fflush(stdout);
        }
    }
}

static TcpConn *tcp_find(const u_char *cli_ip, uint16_t cli_port,
                         const u_char *srv_ip, uint16_t srv_port) {
    int i;
    for (i = 0; i < MAX_TCP_CONN; i++) {
        TcpConn *c = &g_tcp[i];
        if (c->used && c->cli_port == cli_port && c->srv_port == srv_port &&
            memcmp(c->cli_ip, cli_ip, 4) == 0 && memcmp(c->srv_ip, srv_ip, 4) == 0)
            return c;
    }
    return NULL;
}

static void tcp_release(TcpConn *c) {
    if (c->backend != INVALID_SOCKET) {
        closesocket(c->backend);
        c->backend = INVALID_SOCKET;
    }
    if (c->pending) { free(c->pending); c->pending = NULL; }
    memset(c, 0, sizeof(*c));
}

/* 【v2.14.2】向真实服务器发 RST，掐断它的半开连接。
 *
 * 背景：学习机的 SYN 会被 ICS 转发到公网，真实服务器回一个 SYN-ACK；
 *       同时网卡层也在伪造一个 SYN-ACK。两者竞争，谁先到学习机就由谁接管。
 *       Windows 移动热点的 ICS 转发走内核态 NAT，出站防火墙规则对源地址
 *       已被改写的转发流量命中不了，靠防火墙并不稳妥。
 *
 * 做法：伪造一个源 IP = 学习机、目标 = 真实服务器的 RST 包。
 *       真实服务器收到 RST 立即关闭半开连接，来不及回 SYN-ACK，
 *       学习机就只会收到网卡层伪造的那一个。
 *       RST 的 seq 取学习机的当前序号（cli_seq-1，即刚发出的 SYN 的序号），
 *       ack 字段对 RST 无意义（RFC 793：RST 段不校验 ack）。
 */
static void send_rst_to_server(pcap_t *h, const u_char *cli_ip, uint16_t cli_port,
                               const u_char *srv_ip, uint16_t srv_port,
                               const u_char *cli_mac, const u_char *gw_mac,
                               uint32_t seq) {
    u_char out[1600];
    u_char *oip, *otcp;
    uint16_t total, cs, tcs;
    int out_len;

    if (!h) return;
    memset(out, 0, sizeof(out));
    memcpy(out,     gw_mac, 6);   /* dst MAC = 网关（RST 由学习机发出，经网关转发） */
    memcpy(out + 6, cli_mac, 6);  /* src MAC = 学习机 */
    out[12] = 0x08; out[13] = 0x00;

    oip = out + 14;
    total = (uint16_t)(20 + 20);
    oip[0] = 0x45; oip[1] = 0;
    oip[2] = (total >> 8) & 0xFF; oip[3] = total & 0xFF;
    oip[4] = 0x12; oip[5] = 0x34;
    oip[6] = 0x40; oip[7] = 0;
    oip[8] = 64; oip[9] = 6;
    oip[10] = 0; oip[11] = 0;
    memcpy(oip + 12, cli_ip, 4);  /* 源 IP = 学习机（冒充） */
    memcpy(oip + 16, srv_ip, 4);  /* 目的 IP = 真实服务器 */
    cs = ip_checksum(oip, 20);
    oip[10] = (cs >> 8) & 0xFF; oip[11] = cs & 0xFF;

    otcp = out + 34;
    otcp[0] = (cli_port >> 8) & 0xFF; otcp[1] = cli_port & 0xFF;
    otcp[2] = (srv_port >> 8) & 0xFF; otcp[3] = srv_port & 0xFF;
    otcp[4] = (seq >> 24) & 0xFF; otcp[5] = (seq >> 16) & 0xFF;
    otcp[6] = (seq >> 8) & 0xFF;  otcp[7] = seq & 0xFF;
    otcp[8] = 0; otcp[9] = 0; otcp[10] = 0; otcp[11] = 0;
    otcp[12] = 0x50;              /* data offset = 5 */
    otcp[13] = 0x04;              /* RST */
    otcp[14] = 0; otcp[15] = 0;
    otcp[16] = 0; otcp[17] = 0;
    otcp[18] = 0; otcp[19] = 0;
    tcs = tcp_checksum(cli_ip, srv_ip, otcp, 20);
    otcp[16] = (tcs >> 8) & 0xFF; otcp[17] = tcs & 0xFF;

    out_len = 54;
    if (out_len < 60) out_len = 60;
    p_sendpacket(h, out, out_len);
}

static TcpConn *tcp_new(void) {
    int i;
    DWORD now = GetTickCount();
    /* 先找空闲槽；没有则淘汰最老的非 ESTAB 连接，再不行淘汰最老的 */
    int victim = -1;
    DWORD oldest = 0xFFFFFFFF;
    for (i = 0; i < MAX_TCP_CONN; i++) {
        TcpConn *c = &g_tcp[i];
        if (!c->used) {
            memset(c, 0, sizeof(*c));
            c->pending = (unsigned char *)malloc(PENDING_CAP);
            if (!c->pending) return NULL;
            c->pending_cap = PENDING_CAP;
            c->used = 1;
            c->create_ts = c->last_ts = now;
            c->backend = INVALID_SOCKET;
            return c;
        }
        if (c->create_ts < oldest) { oldest = c->create_ts; victim = i; }
    }
    if (victim >= 0) {
        TcpConn *c = &g_tcp[victim];
        tcp_release(c);
        c->pending = (unsigned char *)malloc(PENDING_CAP);
        if (!c->pending) return NULL;
        c->pending_cap = PENDING_CAP;
        c->used = 1;
        c->create_ts = c->last_ts = now;
        c->backend = INVALID_SOCKET;
        return c;
    }
    return NULL;
}

/* 【v2.10.2】三次握手完成后建立到本机 HTTP 服务的后端连接。
   抽成函数，便于"第三次 ACK 丢失但 HTTP 数据捎带 ACK 到达"时补做握手。 */
static void tcp_connect_backend(TcpConn *c) {
    SOCKET s;
    struct sockaddr_in sa;
    u_long mode;

    if (c->backend != INVALID_SOCKET) return;

    s = socket(AF_INET, SOCK_STREAM, IPPROTO_TCP);
    if (s == INVALID_SOCKET) { c->backend_eof = 1; return; }
    memset(&sa, 0, sizeof(sa));
    sa.sin_family = AF_INET;
    sa.sin_port = htons(80);
    sa.sin_addr.s_addr = inet_addr("127.0.0.1");
    if (connect(s, (struct sockaddr *)&sa, sizeof(sa)) == 0) {
        mode = 1;
        ioctlsocket(s, FIONBIO, &mode);   /* 切非阻塞，泵里读写 */
        c->backend = s;
        if (!g_quiet)
            printf("[TCP代理] 握手完成 %d.%d.%d.%d:%d → %d.%d.%d.%d:80  后端=OK\n",
                   c->cli_ip[0], c->cli_ip[1], c->cli_ip[2], c->cli_ip[3], c->cli_port,
                   c->srv_ip[0], c->srv_ip[1], c->srv_ip[2], c->srv_ip[3]);
    } else {
        closesocket(s);
        c->backend_eof = 1;
        if (!g_quiet)
            printf("[TCP代理] 握手完成但连接本机 127.0.0.1:80 失败: WSAGetLastError=%d\n",
                   WSAGetLastError());
    }
    fflush(stdout);
}

/* 处理一个热点网段发往公网 :80 的 TCP 包 */
static void handle_tcp(pcap_t *h, const pcap_pkthdr_t *hdr, const u_char *pkt) {
    const u_char *eth, *ip, *tcp, *payload;
    uint16_t sport, dport, win;
    uint8_t flags;
    uint32_t pseq, pack;
    int ipihl, tcpdoff, plen, has_syn, has_ack, has_fin, has_rst, has_psh;
    TcpConn *c;

    if (hdr->caplen < 14 + 20) return;
    eth = pkt;
    if (((eth[12] << 8) | eth[13]) != 0x0800) return;   /* 仅 IPv4 */
    ip = pkt + 14;
    ipihl = (ip[0] & 0x0F) * 4;
    if (ipihl < 20 || ip[9] != 6) return;               /* 仅 TCP */
    tcp = ip + ipihl;
    if (ipihl + 20 > (int)hdr->caplen - 14) return;
    tcpdoff = (tcp[12] >> 4) * 4;
    if (tcpdoff < 20) return;

    /* 只处理热点网段(学习机)发出的包 */
    {
        uint32_t s3 = ((uint32_t)ip[12] << 16) | ((uint32_t)ip[13] << 8) | ip[14];
        if (s3 != g_hotspot_net3) return;
    }
    /* 只接管发往公网 :80 的连接 */
    sport = (uint16_t)((tcp[0] << 8) | tcp[1]);
    dport = (uint16_t)((tcp[2] << 8) | tcp[3]);
    if (dport != 80) return;
    if (!is_public_ip(ip + 16)) return;   /* 目标必须是公网 IP */

    flags = tcp[13];
    has_fin = flags & 0x01; has_syn = flags & 0x02;
    has_rst = flags & 0x04; has_psh = flags & 0x08; has_ack = flags & 0x10;
    pseq = (uint32_t)((tcp[4] << 24) | (tcp[5] << 16) | (tcp[6] << 8) | tcp[7]);
    pack = (uint32_t)((tcp[8] << 24) | (tcp[9] << 16) | (tcp[10] << 8) | tcp[11]);
    win  = (uint16_t)((tcp[14] << 8) | tcp[15]);

    payload = tcp + tcpdoff;
    plen = (int)hdr->caplen - 14 - ipihl - tcpdoff;
    if (plen < 0) plen = 0;

    EnterCriticalSection(&g_tcp_cs);

    /* ---- SYN：新建连接，回 SYN-ACK ---- */
    if (has_syn && !has_ack) {
        c = tcp_find(ip + 12, sport, ip + 16, dport);
        if (c && c->state == ST_SYN_RCV) {
            /* SYN 重传：重发 SYN-ACK（seq 必须是 ISN，不是 ISN+1）。
               v2.12.1：更新发包 handle/MAC，避免同一 SYN 被多块网卡抓到时
               一直从错误网卡回包，设备永远收不到 SYN-ACK。 */
            c->handle = h;
            memcpy(c->cli_mac, eth + 6, 6);
            memcpy(c->gw_mac,  eth,     6);
            c->cli_win = win;
            {
                uint32_t saved = c->srv_seq;
                c->srv_seq = c->srv_isn;
                send_tcp_pkt(c->handle, c, 0x12, NULL, 0);
                c->srv_seq = saved;
            }
            if (!g_quiet)
                printf("[TCP代理] 收到 SYN 重传，从当前抓包网卡重发 SYN-ACK\n");
            fflush(stdout);
            LeaveCriticalSection(&g_tcp_cs);
            return;
        }
        c = tcp_new();
        if (!c) { LeaveCriticalSection(&g_tcp_cs); return; }
        memcpy(c->cli_ip, ip + 12, 4);
        memcpy(c->srv_ip, ip + 16, 4);
        memcpy(c->cli_mac, eth + 6, 6);   /* 源 MAC = 学习机 */
        memcpy(c->gw_mac,  eth,     6);   /* 目的 MAC = 网关 */
        c->cli_port = sport;
        c->srv_port = dport;
        c->cli_isn  = pseq;
        c->srv_isn  = gen_isn();
        c->cli_seq  = pseq + 1;
        c->srv_seq  = c->srv_isn + 1;   /* SYN 占一个序号：下次发数据的起点 */
        c->srv_ack  = 0;
        c->cli_win  = win;
        c->state    = ST_SYN_RCV;
        c->handle   = h;
        /* SYN-ACK 的 seq 必须等于服务端 ISN（Y），客户端才会回 ack=Y+1。
           临时把 srv_seq 设为 ISN 发包，随后恢复到 ISN+1。 */
        {
            uint32_t saved = c->srv_seq;
            c->srv_seq = c->srv_isn;
            send_tcp_pkt(h, c, 0x12, NULL, 0);   /* SYN-ACK, seq=Y */
            c->srv_seq = saved;
        }
        /* 【v2.14.6 关键修复】在 SYN 阶段就主动向真实服务器发 RST，
           从源头阻止它回 SYN-ACK。旧逻辑等到收到 SYN-ACK 才回 RST
           （handle_tcp_inbound），此时设备可能已接受真实 SYN-ACK 并完成握手，
           序号滑动后那个固定 seq 的 RST 落在窗口外被忽略，真实服务器继续发
           官方数据（日志里的 flags=0x10/0x18），与本地伪造应答竞争，表现为
           "第一次正常、后续官方数据或被截断"。提前 RST 让服务器根本不回
           SYN-ACK，设备只会看到我们伪造的那一条，握手稳定。
           由 pump 线程延迟发出，确保 SYN 先经 ICS NAT 出去、映射已建立。 */
        c->rst_to_server_pending = 1;
        c->rst_due_ts = GetTickCount() + 12;
        if (!g_quiet)
            printf("[TCP代理] %d.%d.%d.%d → %d.%d.%d.%d:80  已应答SYN-ACK，接管到本地\n",
                   ip[12], ip[13], ip[14], ip[15], ip[16], ip[17], ip[18], ip[19]);
        fflush(stdout);
        LeaveCriticalSection(&g_tcp_cs);
        return;
    }

    c = tcp_find(ip + 12, sport, ip + 16, dport);
    if (!c) { LeaveCriticalSection(&g_tcp_cs); return; }
    c->last_ts = GetTickCount();
    (void)has_psh;

    if (has_rst) {
        tcp_release(c);
        LeaveCriticalSection(&g_tcp_cs);
        return;
    }

    /* ---- 三次握手第三次 ACK ---- */
    /* 不要求 plen==0：有些客户端会在第三次 ACK 捎带 HTTP 数据，照样要进入 ESTAB，
       后面的数据分支会一并处理。
       【v2.10.2】原来要求 pack 严格等于 srv_isn+1；若第三次纯 ACK 的抓包偶发丢失，
       后续带数据的 ACK 也会被卡在 SYN_RCV，请求永远不转发。改为 >= 并在数据分支补做握手。 */
    if (c->state == ST_SYN_RCV && has_ack && !has_fin) {
        /* v2.12.1：不再要求 pack 严格等于本地 ISN+1。
           真实服务器 SYN-ACK 竞争或第三次 ACK 抓包丢失时，设备回的 ACK 可能
           对应另一 ISN；旧逻辑直接丢弃，表现为"日志有 SYN-ACK、没有请求"。
           这里一律按已建立处理，并用本地发送基点初始化窗口，避免不可信的
           pack 让 inflight 变成巨值、响应永远发不出去。 */
        if (pack < c->srv_isn + 1 && !g_quiet) {
            printf("[TCP代理] 兼容处理：握手 ACK=%u 低于本地 ISN+1=%u，按已建立继续\n",
                   pack, c->srv_isn + 1);
            fflush(stdout);
        }
        c->state = ST_ESTAB;
        c->srv_ack = c->srv_seq;   /* = srv_isn+1 */
        tcp_connect_backend(c);
    }

    /* ---- 客户端数据：转发到后端，并回 ACK ---- */
    /* 【v2.10.2】第三次 ACK 没抓到时，带数据的 ACK 也要能完成握手 */
    if (plen > 0 && c->state == ST_SYN_RCV && has_ack) {
        c->state = ST_ESTAB;
        c->srv_ack = c->srv_seq;
        tcp_connect_backend(c);
    }
    if (plen > 0 && (c->state == ST_ESTAB || c->state == ST_CLI_FIN)) {
        if (c->req_len + plen <= (int)sizeof(c->reqbuf)) {
            memcpy(c->reqbuf + c->req_len, payload, (size_t)plen);
            c->req_len += plen;
        }
        c->cli_seq = pseq + plen;
        send_tcp_pkt(c->handle, c, 0x10, NULL, 0);   /* 纯 ACK */
    }

    /* ---- 客户端 FIN ---- */
    if (has_fin && c->state == ST_ESTAB) {
        c->cli_seq = pseq + 1;
        c->state = ST_CLI_FIN;
        send_tcp_pkt(c->handle, c, 0x10, NULL, 0);   /* ACK FIN */
    }

    /* ---- 我方 FIN 的 ACK（进入 CLOSE） ---- */
    if (c->state == ST_SERV_FIN && has_ack && pack >= c->srv_seq) {
        c->state = ST_CLOSE;
    }

    /* ---- 客户端 ACK：更新发送窗口 ----
       只接受不低于本地 ISN+1 的序号；真实服务器应答竞争时设备可能确认
       另一个 ISN，若直接覆盖会让 inflight=srv_seq-srv_ack 变成巨值，
       伪造响应再也发不出去（表现为"握手完成但没有 HTTP 请求"）。 */
    if (has_ack) {
        uint32_t base = c->srv_isn + 1;
        if (pack >= base && (uint32_t)(pack - base) < 0x40000000u) {
            if (pack > c->srv_ack) c->srv_ack = pack;
        }
    }

    LeaveCriticalSection(&g_tcp_cs);
}

/* 【v2.14.2】处理真实服务器发来的包（入站到热点网卡）。
 *
 * 学习机的 SYN 被 ICS 转发到公网后，真实服务器会回 SYN-ACK。这个 SYN-ACK
 * 沿着物理网卡 → ICS 反向 NAT → 热点虚拟网卡回到学习机，与网卡层伪造的
 * SYN-ACK 抢答。谁先到学习机就由谁接管连接。
 *
 * 这里在抓到真实服务器的 SYN-ACK 时立刻回一个 RST：真实服务器收到 RST
 * 就会放弃这条连接（连接已建立，RST 必定被接受），同时学习机也会作废
 * 真实服务器那条，只保留网卡层伪造的那条。
 *
 * 注意：源/目的 MAC 取自抓到的帧 —— 该帧是服务器 → 学习机，
 * 所以 eth+6（源 MAC）是服务器侧，eth（目的 MAC）是学习机侧。
 */
static void handle_tcp_inbound(pcap_t *h, const pcap_pkthdr_t *hdr, const u_char *pkt) {
    const u_char *eth, *ip, *tcp;
    uint16_t sport, dport;
    uint8_t flags;
    uint32_t pack;
    int ipihl, tcpdoff, plen, has_syn, has_ack, has_rst, has_fin;

    if (hdr->caplen < 14 + 20) return;
    eth = pkt;
    if (((eth[12] << 8) | eth[13]) != 0x0800) return;
    ip = pkt + 14;
    ipihl = (ip[0] & 0x0F) * 4;
    if (ipihl < 20 || ip[9] != 6) return;
    /* 目的必须是学习机（热点网段），源必须是公网 */
    {
        uint32_t dst_net3 = ((uint32_t)ip[16] << 16) | ((uint32_t)ip[17] << 8) | ip[18];
        if (dst_net3 != g_hotspot_net3) return;
    }
    if (!is_public_ip(ip + 12)) return;

    tcp = ip + ipihl;
    if (ipihl + 20 > (int)hdr->caplen - 14) return;
    tcpdoff = (tcp[12] >> 4) * 4;
    if (tcpdoff < 20) return;

    sport = (uint16_t)((tcp[0] << 8) | tcp[1]);
    dport = (uint16_t)((tcp[2] << 8) | tcp[3]);
    if (sport != 80) return;               /* 只关心服务器 80 端口的回包 */

    flags = tcp[13];
    has_syn = flags & 0x02; has_ack = flags & 0x10;
    has_rst = flags & 0x04; has_fin = flags & 0x01;
    if (has_rst || has_fin) return;        /* RST/FIN 不用管 */
    pack = (uint32_t)((tcp[8] << 24) | (tcp[9] << 16) | (tcp[10] << 8) | tcp[11]);

    /* 真实服务器的 SYN-ACK：回 RST 掐断它 */
    if (has_syn && has_ack) {
        /* RST 冒充学习机发给服务器：seq 取服务器 ISN+1（ACK 字段里的值） */
        u_char fake_cli_ip[4], fake_cli_mac[6], fake_gw_mac[6];
        memcpy(fake_cli_ip, ip + 16, 4);     /* 学习机 IP */
        memcpy(fake_cli_mac, eth, 6);        /* 学习机 MAC（帧目的 MAC） */
        memcpy(fake_gw_mac, eth + 6, 6);     /* 服务器侧 MAC（帧源 MAC） */
        send_rst_to_server(h, fake_cli_ip, dport, ip + 12, sport,
                           fake_cli_mac, fake_gw_mac, pack);
        if (!g_quiet) {
            printf("[TCP代理] 拦截到真实服务器 SYN-ACK %d.%d.%d.%d:%d → 已回RST掐断该连接\n",
                   ip[12], ip[13], ip[14], ip[15], sport);
            fflush(stdout);
        }
    } else if (!g_quiet && (has_ack || has_syn)) {
        /* 诊断：抓到了官方服务器方向的其他包，说明入站路径是通的 */
        printf("[TCP代理] 抓到官方服务器方向报文 %d.%d.%d.%d:%d flags=0x%02x\n",
               ip[12], ip[13], ip[14], ip[15], sport, flags);
        fflush(stdout);
    }
    (void)plen;
}

/* 把待发数据追加到 pending（必要时压缩已发部分） */static int pending_append(TcpConn *c, const u_char *data, int len) {
    if (c->pending_off > 0) {
        int remain = c->pending_len - c->pending_off;
        if (remain > 0) memmove(c->pending, c->pending + c->pending_off, (size_t)remain);
        c->pending_len = remain;
        c->pending_off = 0;
    }
    if (c->pending_len + len > c->pending_cap) return 0;
    memcpy(c->pending + c->pending_len, data, (size_t)len);
    c->pending_len += len;
    return 1;
}

/* 泵线程：驱动后端 socket 收发 + 窗口控制的响应发送 */
static DWORD WINAPI tcp_pump(LPVOID param) {
    (void)param;
    u_char buf[8192];
    while (g_running) {
        int i;
        for (i = 0; i < MAX_TCP_CONN; i++) {
            TcpConn *c = &g_tcp[i];
            if (!c->used) continue;
            EnterCriticalSection(&g_tcp_cs);

            /* 超时回收 */
            if (GetTickCount() - c->last_ts > CONN_TIMEOUT_MS) {
                tcp_release(c);
                LeaveCriticalSection(&g_tcp_cs);
                continue;
            }
            if (c->state == ST_CLOSE) {
                tcp_release(c);
                LeaveCriticalSection(&g_tcp_cs);
                continue;
            }

            /* 【v2.14.6】SYN 阶段延迟发 RST 到真实服务器：冒充学习机，
               seq = 客户端 ISN+1（对 SYN-RECEIVED 的服务器落在接收窗口内，
               必定被接受）。服务器收到后立即关闭半开连接，不再回 SYN-ACK，
               设备就只认我们伪造的那条 SYN-ACK，消除竞态。 */
            if (c->rst_to_server_pending && (int)(GetTickCount() - c->rst_due_ts) >= 0) {
                send_rst_to_server(c->handle, c->cli_ip, c->cli_port,
                                   c->srv_ip, c->srv_port,
                                   c->cli_mac, c->gw_mac, c->cli_isn + 1);
                c->rst_to_server_pending = 0;
                if (!g_quiet)
                    printf("[TCP代理] 已向真实服务器 %d.%d.%d.%d:80 发RST（SYN阶段掐断，防SYN-ACK竞争）\n",
                           c->srv_ip[0], c->srv_ip[1], c->srv_ip[2], c->srv_ip[3]);
                fflush(stdout);
            }

            if (c->state == ST_ESTAB || c->state == ST_CLI_FIN) {
                /* 1) 把客户端请求写给后端 */
                if (c->backend != INVALID_SOCKET && c->req_len > 0) {
                    int sent = send(c->backend, (const char *)c->reqbuf, c->req_len, 0);
                    if (sent > 0) {
                        /* 【v2.10.2】诊断：日志里能直接看到"请求是否真的转给本地服务器" */
                        if (!c->logged_req && !g_quiet) {
                            char first[80];
                            int nb = c->req_len < 79 ? c->req_len : 79, k;
                            memcpy(first, c->reqbuf, (size_t)nb);
                            first[nb] = 0;
                            for (k = 0; k < nb; k++)
                                if (first[k] == '\r' || first[k] == '\n') first[k] = ' ';
                            printf("[TCP代理] 转发请求 %s (%d 字节)\n", first, c->req_len);
                            fflush(stdout);
                            c->logged_req = 1;
                        }
                        if (sent < c->req_len)
                            memmove(c->reqbuf, c->reqbuf + sent, (size_t)(c->req_len - sent));
                        c->req_len -= sent;
                    } else if (sent < 0) {
                        int e = WSAGetLastError();
                        if (e != WSAEWOULDBLOCK) c->backend_eof = 1;
                    }
                }
                /* 2) 从后端读响应（只在 pending 有空间时读，形成背压） */
                if (c->backend != INVALID_SOCKET && !c->backend_eof) {
                    int room = c->pending_cap - c->pending_len;
                    if (room > 0) {
                        int want = room < (int)sizeof(buf) ? room : (int)sizeof(buf);
                        int n = recv(c->backend, (char *)buf, want, 0);
                        if (n > 0) {
                            pending_append(c, buf, n);
                            c->last_ts = GetTickCount();
                        } else if (n == 0) {
                            c->backend_eof = 1;
                        } else {
                            int e = WSAGetLastError();
                            if (e != WSAEWOULDBLOCK) c->backend_eof = 1;
                        }
                    }
                }
                /* 3) 受窗口控制地把 pending 发给学习机 */
                {
                    uint32_t inflight = c->srv_seq - c->srv_ack;
                    uint32_t win = c->cli_win ? c->cli_win : TCP_WIN_BASE;
                    int avail_pending = c->pending_len - c->pending_off;
                    if (inflight < win && avail_pending > 0) {
                        int can = (int)(win - inflight);
                        int n = avail_pending < can ? avail_pending : can;
                        if (n > TCP_MSS) n = TCP_MSS;
                        if (n > 0) {
                            send_tcp_pkt(c->handle, c, 0x18,
                                         c->pending + c->pending_off, n);  /* PSH-ACK */
                            c->pending_off += n;
                            c->srv_seq += (uint32_t)n;
                            c->last_ts = GetTickCount();
                            if (c->pending_off >= c->pending_len) {
                                c->pending_off = c->pending_len = 0;
                            }
                        }
                    }
                }
                /* 4) 后端 EOF 且响应发完 -> 发 FIN */
                if (c->backend_eof && c->pending_len == c->pending_off && !c->fin_sent) {
                    send_tcp_pkt(c->handle, c, 0x11, NULL, 0);   /* FIN-ACK */
                    c->srv_seq += 1;
                    c->fin_sent = 1;
                    c->state = ST_SERV_FIN;
                }
            }
            /* v2.12.1：伪造 SYN-ACK 偶发丢失时补发，设备不必等重传超时。
               只补发有限次数，避免设备已离线时日志刷屏。 */
            if (c->state == ST_SYN_RCV && c->synack_retries < 4 &&
                (GetTickCount() - c->last_ts) > 700) {
                uint32_t saved = c->srv_seq;
                c->srv_seq = c->srv_isn;
                send_tcp_pkt(c->handle, c, 0x12, NULL, 0);
                c->srv_seq = saved;
                c->synack_retries++;
                c->last_ts = GetTickCount();
                if (!g_quiet)
                    printf("[TCP代理] 未收到第三次 ACK，补发 SYN-ACK（第 %d 次）\n",
                           c->synack_retries);
                fflush(stdout);
            }
            LeaveCriticalSection(&g_tcp_cs);
        }
        Sleep(20);
    }
    return 0;
}

/* ---------------- 从 DNS QNAME 提取可读域名 ---------------- */
static void extract_domain(const u_char *dns, int qend, char *out, int outsz) {
    int di = 0, i = 12;
    out[0] = 0;
    while (i < qend - 4 && di < outsz - 1) {
        int l = dns[i];
        if (l == 0 || (l & 0xC0)) break;
        if (di > 0) out[di++] = '.';
        i++;
        while (l-- > 0 && di < outsz - 1) out[di++] = dns[i++];
    }
    out[di] = 0;
}

/* ---------------- 处理一个 DNS 包（返回是否做了应答） ---------------- */
static int process_dns(pcap_t *h, const pcap_pkthdr_t *hdr, const u_char *pkt) {
    const u_char *eth, *ip, *udp, *dns;
    uint16_t ethertype, sport, dport, flags, qdcount, txid;
    int ipihl, dns_len, p, qend;
    u_char resp[512], out[1600];
    int resp_len, out_len, aoff;
    uint16_t total, ulen, cs;
    uint32_t src_ip_net;
    char domain[256];

    if (hdr->caplen < 14) return 0;
    eth = pkt;
    ethertype = (uint16_t)((eth[12] << 8) | eth[13]);
    if (ethertype != 0x0800) return 0;
    ip = pkt + 14;
    ipihl = (ip[0] & 0x0F) * 4;
    if (ipihl < 20) return 0;
    if (ip[9] != 17) return 0;
    udp = ip + ipihl;
    sport = (uint16_t)((udp[0] << 8) | udp[1]);
    dport = (uint16_t)((udp[2] << 8) | udp[3]);
    if (dport != 53) return 0;
    dns = udp + 8;
    dns_len = (int)hdr->caplen - 14 - ipihl - 8;
    if (dns_len < 12) return 0;
    flags = (uint16_t)((dns[2] << 8) | dns[3]);
    if (flags & 0x8000) return 0;
    qdcount = (uint16_t)((dns[4] << 8) | dns[5]);
    if (qdcount == 0) return 0;

    p = 12;
    while (p < dns_len && dns[p] != 0) {
        int l = dns[p];
        if (l & 0xC0) { p += 2; break; }
        p += 1 + l;
    }
    if (p >= dns_len) return 0;
    p += 1;
    p += 4;
    if (p > dns_len) return 0;
    qend = p;

    txid = (uint16_t)((dns[0] << 8) | dns[1]);
    memcpy(&src_ip_net, ip + 12, 4);

    {
        uint32_t src_net3 = ((uint32_t)ip[12] << 16) | ((uint32_t)ip[13] << 8) | ip[14];
        if (src_net3 != g_hotspot_net3) return 0;
    }

    if (is_duplicate(src_ip_net, sport, txid)) return 0;

    extract_domain(dns, qend, domain, sizeof(domain));

    memset(resp, 0, sizeof(resp));
    resp[0] = dns[0]; resp[1] = dns[1];
    resp[2] = 0x81; resp[3] = 0x80;
    resp[4] = 0; resp[5] = 1;
    memcpy(resp + 12, dns + 12, (size_t)(qend - 12));
    aoff = qend;
    resp[aoff]     = 0xC0; resp[aoff + 1] = 0x0C;
    resp[aoff + 2] = 0;    resp[aoff + 3] = 1;
    resp[aoff + 4] = 0;    resp[aoff + 5] = 1;
    resp[aoff + 6] = 0;    resp[aoff + 7] = 0;
    resp[aoff + 8] = 0;    resp[aoff + 9] = 60;
    resp[aoff + 10] = 0;   resp[aoff + 11] = 4;
    memcpy(resp + aoff + 12, &g_hotspot_ip_net, 4);
    resp[6] = 0; resp[7] = 1;
    resp_len = qend + 16;

    memset(out, 0, sizeof(out));
    memcpy(out,      eth + 6, 6);
    memcpy(out + 6,  eth,     6);
    out[12] = 0x08; out[13] = 0x00;

    {
        u_char *oip = out + 14;
        oip[0] = 0x45; oip[1] = 0;
        total = (uint16_t)(20 + 8 + resp_len);
        oip[2] = (total >> 8) & 0xFF; oip[3] = total & 0xFF;
        oip[4] = 0x12; oip[5] = 0x34;
        oip[6] = 0x40; oip[7] = 0;
        oip[8] = 64;   oip[9] = 17;
        oip[10] = 0;   oip[11] = 0;
        memcpy(oip + 12, ip + 16, 4);
        memcpy(oip + 16, ip + 12, 4);
        cs = ip_checksum(oip, 20);
        oip[10] = (cs >> 8) & 0xFF; oip[11] = cs & 0xFF;

        {
            u_char *oudp = out + 34;
            oudp[0] = 0; oudp[1] = 53;
            oudp[2] = (sport >> 8) & 0xFF; oudp[3] = sport & 0xFF;
            ulen = (uint16_t)(8 + resp_len);
            oudp[4] = (ulen >> 8) & 0xFF; oudp[5] = ulen & 0xFF;
            oudp[6] = 0; oudp[7] = 0;
        }
        memcpy(out + 42, resp, (size_t)resp_len);
    }
    out_len = 42 + resp_len;

    if (p_sendpacket(h, out, out_len) == 0) {
        if (!g_quiet) {
            printf("[劫持] %d.%d.%d.%d → %-40s → %s\n",
                   ip[12], ip[13], ip[14], ip[15], domain, g_hotspot_ip_str);
            fflush(stdout);
        }
        return 1;
    } else if (!g_quiet) {
        printf("[发送失败] %s\n", p_geterr(h));
        fflush(stdout);
    }
    return 0;
}

/* ---------------- 处理一个包 ---------------- */
static void process_packet(pcap_t *h, const pcap_pkthdr_t *hdr, const u_char *pkt) {
    if (hdr->caplen < 14) return;
    if (g_tcp_enabled) {
        handle_tcp(h, hdr, pkt);              /* v2.7: 先尝试 TCP 透明代理 */
        handle_tcp_inbound(h, hdr, pkt);      /* v2.14.2: 拦截真实服务器的 SYN-ACK 并回 RST */
    }
    process_dns(h, hdr, pkt);
}

/* ---------------- 列出网卡 ---------------- */
static void list_devices(void) {
    pcap_if_t *dev, *alldevs = NULL;
    char errbuf[256] = {0};
    int idx = 0;
    if (p_findalldevs(&alldevs, errbuf) < 0) {
        printf("[错误] 枚举网卡失败: %s\n", errbuf);
        return;
    }
    printf("索引  名称\n");
    printf("----  ----\n");
    for (dev = alldevs; dev != NULL; dev = dev->next, idx++) {
        pcap_addr_t *a;
        printf("%3d    %s", idx, dev->description ? dev->description : dev->name);
        if (dev->flags & PCAP_IF_LOOPBACK) printf("  (loopback)");
        for (a = dev->addresses; a; a = a->next) {
            if (a->addr && a->addr->sa_family == AF_INET) {
                struct sockaddr_in *sin = (struct sockaddr_in *)a->addr;
                u_char *b = (u_char *)&sin->sin_addr;
                printf("  [%d.%d.%d.%d]", b[0], b[1], b[2], b[3]);
            }
        }
        printf("\n");
    }
    p_freealldevs(alldevs);
}

/* ---------------- 抓包线程上下文 ---------------- */
typedef struct {
    char name[512];
    char desc[512];
} CapCtx;

static DWORD WINAPI capture_thread(LPVOID param) {
    CapCtx *ctx = (CapCtx *)param;
    char errbuf[256] = {0};
    pcap_t *handle;
    bpf_program_t fp;
    pcap_pkthdr_t *hdr;
    const u_char *pkt;
    int rc, dlink;

    handle = p_open_live(ctx->name, 65535, 1, 100, errbuf);
    if (!handle) handle = p_open_live(ctx->name, 65535, 0, 100, errbuf);
    if (!handle) {
        if (!g_quiet) printf("[跳过] %s : %s\n", ctx->desc, errbuf);
        free(ctx);
        return 0;
    }
    /* v2.12.1：4MB 内核缓冲，减少热点网卡瞬时流量导致的 ACK/请求丢包 */
    if (p_setbuff) p_setbuff(handle, 4 * 1024 * 1024);
    dlink = p_datalink(handle);
    if (dlink != 1 && !g_quiet)
        printf("[警告] %s 链路类型 %d（非以太网），可能无法应答\n", ctx->desc, dlink);

    /* v2.7: 抓 UDP:53 + 所有 TCP:80（原来只抓 SYN，无法做透明代理） */
    if (p_compile(handle, &fp,
                  g_tcp_enabled ? "udp port 53 or tcp port 80" : "udp port 53",
                  1, 0) < 0 || p_setfilter(handle, &fp) < 0) {
        if (p_compile(handle, &fp, "udp port 53", 1, 0) < 0 || p_setfilter(handle, &fp) < 0) {
            if (!g_quiet) printf("[跳过] %s : 过滤器失败 %s\n", ctx->desc, p_geterr(handle));
            p_close(handle); free(ctx); return 0;
        }
    }
    if (!g_quiet) printf("[抓包] %s\n", ctx->desc);
    fflush(stdout);

    while (g_running) {
        rc = p_next_ex(handle, &hdr, &pkt);
        if (rc == 1) {
            process_packet(handle, hdr, pkt);
        } else if (rc == -1) {
            if (!g_quiet) { printf("[错误] %s : %s\n", ctx->desc, p_geterr(handle)); fflush(stdout); }
            break;
        }
    }
    p_close(handle);
    free(ctx);
    return 0;
}

/* ---------------- 主程序 ---------------- */
int main(int argc, char **argv) {
    const char *hotspot_ip_str = "192.168.137.1";
    int iface_idx = -1, i;
    pcap_if_t *dev, *alldevs = NULL;
    char errbuf[256] = {0};
    HANDLE threads[256];
    HANDLE hPump = NULL;
    int nthreads = 0, idx;
    WSADATA wsa;

    SetConsoleOutputCP(CP_UTF8);
    setvbuf(stdout, NULL, _IOLBF, 0);
    InitializeCriticalSection(&g_dedup_cs);
    InitializeCriticalSection(&g_tcp_cs);
    memset(g_dedup, 0, sizeof(g_dedup));
    memset(g_tcp, 0, sizeof(g_tcp));

    /* 参数解析 */
    for (i = 1; i < argc; i++) {
        if (strcmp(argv[i], "-list") == 0) {
            if (!load_pcap()) return 1;
            list_devices();
            return 0;
        } else if (strcmp(argv[i], "-iface") == 0 && i + 1 < argc) {
            iface_idx = atoi(argv[++i]);
        } else if (strcmp(argv[i], "-quiet") == 0) {
            g_quiet = 1;
        } else if (strcmp(argv[i], "-notcp") == 0) {
            g_tcp_enabled = 0;
        } else if (argv[i][0] != '-') {
            hotspot_ip_str = argv[i];
        }
    }
    strncpy(g_hotspot_ip_str, hotspot_ip_str, sizeof(g_hotspot_ip_str) - 1);
    g_hotspot_ip_net = inet_addr(hotspot_ip_str);
    {
        int a = 0, b = 0, c = 0, d = 0;
        sscanf(hotspot_ip_str, "%d.%d.%d.%d", &a, &b, &c, &d);
        g_hotspot_net3 = ((uint32_t)a << 16) | ((uint32_t)b << 8) | (uint32_t)c;
    }

    if (WSAStartup(MAKEWORD(2, 2), &wsa) != 0) {
        fprintf(stderr, "[错误] WSAStartup 失败\n");
        return 1;
    }
    if (!load_pcap()) { system("pause"); return 1; }

    printf("=== DnsHijack 网卡层劫持引擎 v2.14.7（出站阻断全量劫持 / SYN阶段主动RST / SYN-ACK补发 / ACK兼容 / 抓包缓冲） ===\n");
    printf("DNS 应答 A 记录(热点IP): %s\n", g_hotspot_ip_str);
    printf("DNS 来源过滤: 只劫持 %d.%d.%d.x 网段查询\n",
           (g_hotspot_net3 >> 16) & 0xFF, (g_hotspot_net3 >> 8) & 0xFF, g_hotspot_net3 & 0xFF);
    if (g_tcp_enabled)
        printf("TCP 透明代理: 已开启（学习机→公网:80 的连接接管到本机 127.0.0.1:80）\n");
    else
        printf("TCP 透明代理: 已关闭（-notcp）\n");

    if (p_findalldevs(&alldevs, errbuf) < 0) {
        printf("[错误] 枚举网卡失败: %s\n", errbuf);
        system("pause"); return 1;
    }

    idx = 0;
    for (dev = alldevs; dev != NULL; dev = dev->next, idx++) {
        if (iface_idx >= 0 && idx != iface_idx) continue;
        if (iface_idx < 0 && (dev->flags & PCAP_IF_LOOPBACK)) continue;
        if (nthreads >= 256) break;
        CapCtx *ctx = (CapCtx *)malloc(sizeof(CapCtx));
        strncpy(ctx->name, dev->name, sizeof(ctx->name) - 1);
        strncpy(ctx->desc, dev->description ? dev->description : dev->name, sizeof(ctx->desc) - 1);
        threads[nthreads] = CreateThread(NULL, 0, capture_thread, ctx, 0, NULL);
        if (threads[nthreads]) nthreads++;
        else free(ctx);
    }

    if (nthreads == 0) {
        printf("[错误] 没有可用的抓包网卡。用 -list 查看后用 -iface 指定。\n");
        p_freealldevs(alldevs); system("pause"); return 1;
    }

    if (g_tcp_enabled) {
        hPump = CreateThread(NULL, 0, tcp_pump, NULL, 0, NULL);
        if (hPump) printf("TCP 代理泵线程已启动。\n");
    }
    printf("已启动 %d 个抓包线程。等待学习机请求（按 Ctrl+C 停止）...\n", nthreads);
    fflush(stdout);

    while (g_running) Sleep(500);

    g_running = 0;
    Sleep(500);
    printf("=== 正在停止 ===\n");
    {
        int k;
        EnterCriticalSection(&g_tcp_cs);
        for (k = 0; k < MAX_TCP_CONN; k++)
            if (g_tcp[k].used) tcp_release(&g_tcp[k]);
        LeaveCriticalSection(&g_tcp_cs);
    }
    p_freealldevs(alldevs);
    DeleteCriticalSection(&g_dedup_cs);
    DeleteCriticalSection(&g_tcp_cs);
    WSACleanup();
    return 0;
}
