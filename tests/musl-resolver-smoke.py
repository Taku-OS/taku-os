#!/usr/bin/env python3
"""Linux-only DNS smoke test: --cc /path/to/musl-gcc (requires bubblewrap).

Runs a statically linked musl getaddrinfo client with no /etc/resolv.conf, the
image's config only in /system_ext, and a deterministic DNS server in a private
network namespace. No host DNS settings, network listeners or devices change.
"""
import argparse
from pathlib import Path
import socket
import struct
import subprocess
import sys
import tempfile

ROOT = Path(__file__).resolve().parents[1]
CLIENT = r'''
#include <netdb.h>
#include <arpa/inet.h>
#include <stdio.h>
#include <string.h>
#ifdef __GLIBC__
#error Use musl-gcc, not the glibc host compiler
#endif
int main(void) {
    struct addrinfo hints = {.ai_family = AF_INET, .ai_socktype = SOCK_STREAM};
    struct addrinfo *result = 0;
    int code = getaddrinfo("taku-resolver.invalid", 0, &hints, &result);
    if (code) { fprintf(stderr, "%s\n", gai_strerror(code)); return 1; }
    char ip[INET_ADDRSTRLEN];
    inet_ntop(AF_INET, &((struct sockaddr_in *)result->ai_addr)->sin_addr, ip, sizeof ip);
    printf("%s\n", ip);
    freeaddrinfo(result);
    return strcmp(ip, "192.0.2.7") != 0;
}
'''


def inside(binary):
    assert not Path('/etc/resolv.conf').exists()
    assert Path('/system_ext/etc/resolv.conf').read_bytes() == (ROOT / 'image/runtime/resolv.conf').read_bytes()
    with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as server:
        server.bind(('127.0.0.1', 53))
        server.settimeout(10)
        client = subprocess.Popen([binary], stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)
        try:
            query, peer = server.recvfrom(4096)
            question = query[12:]
            assert question == b'\x0dtaku-resolver\x07invalid\0\0\1\0\1', question
            header = query[:2] + struct.pack('!HHHHH', 0x8180, 1, 1, 0, 0)
            answer = b'\xc0\x0c' + struct.pack('!HHIH', 1, 1, 60, 4) + socket.inet_aton('192.0.2.7')
            server.sendto(header + question + answer, peer)
            stdout, stderr = client.communicate(timeout=10)
            assert client.returncode == 0, stderr
            assert stdout.strip() == '192.0.2.7', stdout
            print('PASS: musl getaddrinfo used 127.0.0.1:53 with no /etc/resolv.conf; result 192.0.2.7')
        finally:
            if client.poll() is None:
                client.kill()
            client.wait()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--cc')
    parser.add_argument('--inside', help=argparse.SUPPRESS)
    args = parser.parse_args()
    if args.inside:
        inside(args.inside)
        return
    if not args.cc:
        parser.error('--cc must name a musl compiler')
    with tempfile.TemporaryDirectory() as directory:
        source = Path(directory) / 'client.c'
        binary = Path(directory) / 'client'
        source.write_text(CLIENT)
        subprocess.run([args.cc, '-static', str(source), '-o', str(binary)], check=True)
        # A fresh root lets us create Android's /system_ext without touching the
        # host root. All existing host directories remain read-only.
        mounts = []
        for entry in Path('/').iterdir():
            if entry.name in ('etc', 'proc', 'dev', 'system_ext'):
                continue
            if entry.is_symlink():
                mounts += ['--symlink', str(entry.readlink()), str(entry)]
            else:
                mounts += ['--ro-bind', str(entry), str(entry)]
        subprocess.run([
            'bwrap', '--unshare-user', '--unshare-net', '--uid', '0', '--gid', '0',
            '--cap-add', 'CAP_NET_BIND_SERVICE', '--tmpfs', '/', *mounts,
            '--tmpfs', '/etc', '--proc', '/proc', '--dev', '/dev',
            '--tmpfs', '/system_ext', '--dir', '/system_ext/etc',
            '--ro-bind', str(ROOT / 'image/runtime/resolv.conf'), '/system_ext/etc/resolv.conf',
            sys.executable, str(Path(__file__).resolve()), '--inside', str(binary),
        ], check=True)


if __name__ == '__main__':
    main()
