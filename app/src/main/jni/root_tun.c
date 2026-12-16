// The only privileged part of root mode. No profile data or shell commands
// are accepted from the client. A non-persistent TUN owns all the routes.
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <linux/if_tun.h>
#include <net/if.h>
#include <signal.h>
#include <stddef.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <sys/wait.h>
#include <unistd.h>

// Let a root manager stopping the helper trigger the same rollback as EOF.
static volatile sig_atomic_t control_fd = -1;
static void stop_session(int signo) {
    (void)signo;
    int saved = errno;
    shutdown(control_fd, SHUT_RDWR);
    errno = saved;
}

static int run_ip(char *const args[]) {
    pid_t pid = fork();
    if (pid < 0) return -1;
    if (!pid) {
        execv("/system/bin/ip", args);
        _exit(127);
    }
    int status;
    while (waitpid(pid, &status, 0) < 0) {
        if (errno != EINTR) return -1;
    }
    return WIFEXITED(status) && WEXITSTATUS(status) == 0 ? 0 : -1;
}
#define IP(...) run_ip((char *const[]){"ip", __VA_ARGS__, NULL})

static int send_tun(int sock, int tun) {
    char ready = 'T';
    struct iovec vec = {&ready, 1};
    union { struct cmsghdr align; char data[CMSG_SPACE(sizeof(int))]; } control = {0};
    struct msghdr msg = {
        .msg_iov = &vec, .msg_iovlen = 1,
        .msg_control = control.data, .msg_controllen = sizeof(control.data),
    };
    struct cmsghdr *c = CMSG_FIRSTHDR(&msg);
    c->cmsg_level = SOL_SOCKET;
    c->cmsg_type = SCM_RIGHTS;
    c->cmsg_len = CMSG_LEN(sizeof(int));
    memcpy(CMSG_DATA(c), &tun, sizeof(tun));
    return sendmsg(sock, &msg, MSG_NOSIGNAL) == 1 ? 0 : -1;
}

static int session(int sock, unsigned uid) {
    int tun = open("/dev/tun", O_RDWR | O_CLOEXEC | O_NONBLOCK);
    if (tun < 0) tun = open("/dev/net/tun", O_RDWR | O_CLOEXEC | O_NONBLOCK);
    if (tun < 0) return 1;
    struct ifreq req = {0};
    strcpy(req.ifr_name, "throne%d");
    req.ifr_flags = (short)(IFF_TUN | IFF_NO_PI | IFF_TUN_EXCL);
    if (ioctl(tun, TUNSETIFF, &req) < 0) return 1;
    char *dev = req.ifr_name;
    unsigned index = if_nametoindex(dev);
    if (!index) return 1;
    // Keep this table separate from netd's per-network tables. No default
    // routes in main, no firewall changes and no flushing other apps' rules.
    char table[16], below[32], above[32];
    snprintf(table, sizeof(table), "%u", 1000000000U + index);
    snprintf(below, sizeof(below), "0-%u", uid - 1);
    snprintf(above, sizeof(above), "%u-4294967294", uid + 1);
    if (IP("link", "set", "dev", dev, "mtu", "1500", "up") ||
        IP("-4", "addr", "add", "172.19.0.1/32", "dev", dev) ||
        IP("-6", "addr", "add", "fdfe:dcba:9876::1/128", "dev", dev, "nodad")) return 1;

    // Unicast only. Leave multicast, limited broadcast and IPv6 link-local
    // to Android, including neighbour discovery and router advertisements.
    char *v4[] = {"0.0.0.0/1", "128.0.0.0/2", "192.0.0.0/3", NULL};
    char *v6[] = {"::/1", "8000::/2", "c000::/3", "e000::/4", "f000::/5", "f800::/6", "fc00::/7", NULL};
    for (char **r = v4; *r; ++r)
        if (IP("-4", "route", "add", *r, "dev", dev, "table", table)) return 1;
    for (char **r = v6; *r; ++r)
        if (IP("-6", "route", "add", *r, "dev", dev, "table", table)) return 1;
    if (send_tun(sock, tun)) return 1;

    // Wait until sing-box has started reading the fd. iif lo limits this
    // to local traffic. Exclude only Throne's UID so the core can dial out.
    char cmd;
    if (read(sock, &cmd, 1) != 1 || cmd != 'A') return 1;
    char *families[] = {"-4", "-4", "-6", "-6"};
    char *ranges[] = {below, above, below, above};
    int installed = 0, result = 1;
    for (; installed < 4; ++installed) {
        if (IP(families[installed], "rule", "add", "pref", "9000", "iif", "lo",
               "uidrange", ranges[installed], "lookup", table)) break;
    }
    if (installed == 4 && send(sock, "R", 1, MSG_NOSIGNAL) == 1) {
        // EOF also covers an app crash or a force stop.
        result = read(sock, &cmd, 1) < 0;
    }
    while (installed > 0) {
        --installed;
        if (IP(families[installed], "rule", "del", "pref", "9000", "iif", "lo",
               "uidrange", ranges[installed], "lookup", table)) result = 1;
    }
    return result;
}

int main(int argc, char **argv) {
    if (argc != 3 || geteuid() != 0) return 1;
    struct sockaddr_un addr = {.sun_family = AF_UNIX};
    size_t size = strlen(argv[1]);
    if (size == 0 || size >= sizeof(addr.sun_path)) return 1;
    memcpy(addr.sun_path + 1, argv[1], size);
    int sock = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (sock < 0 || connect(sock, (struct sockaddr *)&addr,
            offsetof(struct sockaddr_un, sun_path) + 1 + size)) return 1;
    struct ucred peer;
    socklen_t len = sizeof(peer);
    if (getsockopt(sock, SOL_SOCKET, SO_PEERCRED, &peer, &len) ||
        peer.uid < 10000 || peer.uid != strtoul(argv[2], NULL, 10)) return 1;
    control_fd = sock;
    signal(SIGTERM, stop_session);
    signal(SIGHUP, stop_session);
    return session(sock, peer.uid);
}
