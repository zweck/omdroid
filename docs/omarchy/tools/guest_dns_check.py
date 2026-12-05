#!/usr/bin/env python3
"""Device check for guest name resolution (docs/omarchy/guest-dns.md).

Run inside the live guest, from the repo host:

    TABLET_SERIAL=<serial> docs/omarchy/tools/guest-dns-check.sh

It is read-only apart from a pacman database sync (`pacman -Syy`), which is what
makes the check prove the resolver end to end: a mirrorlist host that does not
exist prints "Could not resolve host" per mirror. It never installs or upgrades.

Prints one PASS/FAIL line per check and a final VERDICT. Exit 0 = PASS.
"""

import re
import socket
import subprocess
import sys

problems = []


def say(state, text):
    print("%s %s" % (state, text))
    if state == "FAIL":
        problems.append(text)


def read(path):
    try:
        with open(path, encoding="utf-8", errors="replace") as stream:
            return stream.read()
    except OSError as error:
        say("FAIL", "cannot read %s: %s" % (path, error))
        return ""


def check_resolv():
    text = read("/etc/resolv.conf")
    if not text:
        return
    servers = re.findall(r"^nameserver\s+(\S+)", text, re.M)
    options = " ".join(re.findall(r"^options\s+(.*)$", text, re.M))
    marked = text.startswith("# Managed by ProotService")
    if marked:
        say("PASS", "resolv.conf carries the host marker")
    else:
        say("FAIL", "resolv.conf is not the host-written file: %r" % text[:60])
    if 1 <= len(servers) <= 3:
        say("PASS", "resolv.conf lists %d nameserver(s): %s" % (len(servers), " ".join(servers)))
    else:
        say("FAIL", "resolv.conf lists %d nameservers (want 1..3)" % len(servers))
    if all(re.fullmatch(r"\d{1,3}(\.\d{1,3}){3}", server) for server in servers):
        say("PASS", "every nameserver is an IPv4 literal (no IPv6 route in the guest)")
    else:
        say("FAIL", "resolv.conf names a non-IPv4 server: %s" % " ".join(servers))
    if "timeout:1" in options and "attempts:" in options:
        say("PASS", "resolver fails fast: options %s" % options)
    else:
        say("FAIL", "resolver options are %r (want timeout:1 attempts:N)" % options)


def check_nsswitch():
    text = read("/etc/nsswitch.conf")
    line = next((row for row in text.splitlines() if row.startswith("hosts:")), "")
    if not line:
        say("FAIL", "nsswitch.conf has no hosts line")
        return
    if any(module in line.split() for module in ("resolve", "mymachines")):
        say("FAIL", "hosts line names a systemd module the guest cannot run: %s" % line)
    elif "dns" in line.split():
        say("PASS", "hosts line uses modules the guest has: %s" % line)
    else:
        say("FAIL", "hosts line does not consult dns: %s" % line)


def check_forward_lookup():
    for name in ("example.com", "mirror.archlinuxarm.org"):
        try:
            address = socket.getaddrinfo(name, 443, socket.AF_INET)[0][4][0]
            say("PASS", "getaddrinfo %s -> %s" % (name, address))
        except OSError as error:
            say("FAIL", "getaddrinfo %s failed: %s" % (name, error))


def mirror_servers():
    text = read("/etc/pacman.d/mirrorlist")
    hosts = re.findall(r"^Server\s*=\s*\S+?//([^/]+)/", text, re.M)
    return text, hosts


def check_mirrorlist():
    text, hosts = mirror_servers()
    if not text:
        return hosts
    if text.startswith("# Installed by Omdroid at session start"):
        say("PASS", "mirrorlist is the Omdroid copy, refreshed from the APK")
    else:
        say("FAIL", "mirrorlist is not the Omdroid copy: %r" % text.splitlines()[0][:60])
    resolved, failed = 0, []
    for host in hosts:
        result = subprocess.run(["getent", "ahostsv4", host], capture_output=True, text=True)
        if result.returncode == 0 and result.stdout.strip():
            resolved += 1
        else:
            failed.append(host)
    if not failed:
        say("PASS", "all %d enabled mirror hosts resolve" % resolved)
    else:
        say("FAIL", "%d of %d mirror hosts do not resolve: %s" %
            (len(failed), len(hosts), " ".join(failed)))
    return hosts


def check_pacman_sync():
    result = subprocess.run(["pacman", "-Syy"], capture_output=True, text=True,
                            timeout=240)
    if result.returncode != 0:
        # The guest runs as uid 1000; the database sync needs the fake-root broker.
        result = subprocess.run(["sudo", "pacman", "-Syy"], capture_output=True, text=True,
                                timeout=240)
    output = result.stdout + result.stderr
    unresolved = [line for line in output.splitlines() if "Could not resolve host" in line]
    if result.returncode != 0:
        say("FAIL", "pacman -Syy exited %d: %s" % (result.returncode, output.strip()[-200:]))
    elif unresolved:
        say("FAIL", "pacman -Syy printed %d unresolved hosts: %s" %
            (len(unresolved), unresolved[0]))
    else:
        say("PASS", "pacman -Syy completed with no unresolved host")


def check_duplicates():
    result = subprocess.run(["pacman", "-Sl"], capture_output=True, text=True, timeout=120)
    names = {}
    for line in result.stdout.splitlines():
        parts = line.split()
        if len(parts) >= 2:
            names[parts[1]] = names.get(parts[1], 0) + 1
    duplicates = sorted(name for name, count in names.items() if count > 1)
    if not names:
        say("FAIL", "pacman -Sl returned no packages; the sync databases are empty")
    elif duplicates:
        say("FAIL", "%d package names appear in more than one repository: %s" %
            (len(duplicates), " ".join(duplicates[:6])))
    else:
        say("PASS", "%d package rows across the sync databases, no duplicate names" % len(names))


def main():
    check_resolv()
    check_nsswitch()
    check_forward_lookup()
    check_mirrorlist()
    check_pacman_sync()
    check_duplicates()
    print("VERDICT: %s" % ("PASS" if not problems else "FAIL"))
    return 0 if not problems else 1


if __name__ == "__main__":
    sys.exit(main())
