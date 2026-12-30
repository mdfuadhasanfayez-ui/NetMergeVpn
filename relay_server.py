#!/usr/bin/env python3
"""
Minimal Linux multi-path UDP relay server matching NetMergeVpnService.kt.
Run as root on a Linux VPS with IP forwarding & iptables NAT enabled:

  sysctl -w net.ipv4.ip_forward=1
  iptables -t nat -A POSTROUTING -s 10.8.0.0/24 -o eth0 -j MASQUERADE
  python3 relay_server.py --port 51820

NOTE: Starter framing has NO encryption. Add WireGuard / ChaCha20-Poly1305
before using on untrusted public networks.
"""
import argparse
import fcntl
import os
import select
import socket
import struct
import subprocess

TUNSETIFF = 0x400454CA
IFF_TUN = 0x0001
IFF_NO_PI = 0x1000
MAGIC = b"NMV1"
HEADER_FMT = "!4sBIB"  # magic(4), pathId(1), seq(4), flags(1)
HEADER_SIZE = struct.calcsize(HEADER_FMT)
FLAG_DATA = 0
FLAG_KEEPALIVE = 1


def create_tun(name="tun0", ip="10.8.0.1/24", mtu=1400):
    fd = os.open("/dev/net/tun", os.O_RDWR)
    ifr = struct.pack("16sH", name.encode(), IFF_TUN | IFF_NO_PI)
    fcntl.ioctl(fd, TUNSETIFF, ifr)
    subprocess.check_call(["ip", "addr", "add", ip, "dev", name])
    subprocess.check_call(["ip", "link", "set", name, "mtu", str(mtu), "up"])
    return fd


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--port", type=int, default=51820)
    args = parser.parse_args()

    tun_fd = create_tun()
    sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    sock.bind(("0.0.0.0", args.port))
    print(f"[NetMerge Relay] Listening on UDP :{args.port}, tun0 = 10.8.0.1/24")

    # Track latest NAT endpoint for each client path (1=Wi-Fi, 2=Cellular)
    paths = {}
    rr = 0
    seq = 0

    while True:
        rlist, _, _ = select.select([tun_fd, sock], [], [])
        if sock in rlist:
            data, addr = sock.recvfrom(2048)
            if len(data) < HEADER_SIZE:
                continue
            magic, path_id, _pseq, flags = struct.unpack(HEADER_FMT, data[:HEADER_SIZE])
            if magic != MAGIC:
                continue
            paths[path_id] = addr
            if flags == FLAG_KEEPALIVE:
                continue
            payload = data[HEADER_SIZE:]
            if payload:
                os.write(tun_fd, payload)

        if tun_fd in rlist:
            ip_pkt = os.read(tun_fd, 2048)
            if not ip_pkt or not paths:
                continue
            active = list(paths.items())
            path_id, dest = active[rr % len(active)]
            rr += 1
            header = struct.pack(HEADER_FMT, MAGIC, path_id, seq & 0xFFFFFFFF, FLAG_DATA)
            seq += 1
            sock.sendto(header + ip_pkt, dest)


if __name__ == "__main__":
    main()
