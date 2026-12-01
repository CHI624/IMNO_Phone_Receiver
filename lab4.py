#!/usr/bin/env python3
"""lab4.py - pcap analysis using scapy.

Usage: python3 lab4.py [CASE] [Input pcap file] [Destination website]
  CASE: A, B, C or ALL (default ALL). Website is required for C and ALL.
"""
import sys
from collections import Counter, defaultdict

from scapy.all import ARP, BOOTP, DHCP, DNS, DNSRR, Ether, IP, PcapReader, UDP, linehexdump
from scapy.layers.dhcp import DHCPTypes

DHCP_NAMES = {k: v.upper() for k, v in DHCPTypes.items()}


def packets(path):
    """Yield (frame_number, scapy_packet) in capture order."""
    with PcapReader(path) as rd:
        for n, pkt in enumerate(rd, 1):
            yield n, pkt


def dhcp_info(pkt):
    """Return dict for a DHCP packet or None."""
    if not (pkt.haslayer(DHCP) and pkt.haslayer(BOOTP)):
        return None
    b = pkt[BOOTP]
    opts = {}
    for o in pkt[DHCP].options:
        if isinstance(o, tuple) and len(o) >= 2:
            opts[o[0]] = o[1]
    t = opts.get("message-type")
    chaddr = ":".join("%02x" % x for x in bytes(b.chaddr)[:6])
    return {"type": DHCP_NAMES.get(t, str(t)).upper(), "xid": b.xid,
            "chaddr": chaddr, "yiaddr": b.yiaddr, "router": opts.get("router")}


def case_a(path):
    """Return (frames, my_ip, gateway_ip, my_mac)."""
    sent = Counter()
    sessions = defaultdict(list)
    for n, pkt in packets(path):
        if pkt.haslayer(Ether):
            sent[pkt[Ether].src.lower()] += 1
        d = dhcp_info(pkt)
        if d:
            sessions[(d["chaddr"], d["xid"])].append((n, d))
    if not sessions:
        return [], None, None, None

    def score(item):
        (cmac, _), lst = item
        types = [d["type"] for _, d in lst]
        full = all(t in types for t in ("DISCOVER", "OFFER", "REQUEST", "ACK"))
        return (full, "ACK" in types, sent[cmac], -lst[0][0])

    # My own allocation: prefer a complete DORA exchange that ended in an ACK,
    # then the client that sent the most traffic. Other clients are ignored.
    (my_mac, _), lst = max(sessions.items(), key=score)
    lst.sort(key=lambda x: x[0])
    my_ip = gw = None
    for n, d in lst:
        if d["type"] in ("OFFER", "ACK") and d["yiaddr"] != "0.0.0.0":
            my_ip = d["yiaddr"]
            r = d["router"]
            if isinstance(r, (list, tuple)):
                r = r[0] if r else None
            gw = r or gw
    return [n for n, _ in lst], my_ip, gw, my_mac


def print_case_a(path):
    frames, my_ip, gw, my_mac = case_a(path)
    print("CASE A:")
    for n in frames:
        print("Frame %d" % n)
    print("IPAddr-computer: %s" % my_ip)
    print("IPAddr-gateway: %s" % gw)
    return my_ip, gw, my_mac


def print_case_b(path, my_ip, gw, my_mac):
    """ARP request/reply used to learn the gateway MAC."""
    req = rep = None
    gw_mac = None
    for n, pkt in packets(path):
        if not pkt.haslayer(ARP):
            continue
        a = pkt[ARP]
        if (a.op == 1 and a.psrc == my_ip and a.pdst == gw
                and a.hwsrc.lower() == my_mac):
            req = (n, pkt)
        elif req is not None and a.op == 2 and a.psrc == gw and a.pdst == my_ip:
            rep = (n, pkt)
            gw_mac = a.hwsrc.lower()
            break
    print("CASE B:")
    for item in (req, rep):
        if item:
            print("Frame %d" % item[0])
            print("Content: %s" % linehexdump(item[1], onlyhex=1, dump=True))
    print("IPAddr-gateway: %s" % gw)
    print("MACAddr-gateway: %s" % gw_mac)


def qname(dns):
    if not dns.qdcount or not dns.qd:
        return None, None
    q = dns.qd[0]
    name = q.qname.decode() if isinstance(q.qname, bytes) else str(q.qname)
    return name.rstrip(".").lower(), q.qtype


def a_records(dns):
    out = []
    for i in range(dns.ancount):
        rr = dns.an[i]
        if isinstance(rr, DNSRR) and rr.type == 1:
            out.append(rr.rdata)
    return out


def print_case_c(path, site, my_ip, my_mac):
    """DNS A query for `site` and its response."""
    site = site.strip().lower()
    if "://" in site:  # accept a full URL; keep only the host name
        site = site.split("://", 1)[1]
    site = site.split("/")[0].split("?")[0].split("#")[0].split(":")[0].rstrip(".")
    alt = site[4:] if site.startswith("www.") else "www." + site
    exact_q, exact_pair = {}, None
    alt_q, alt_pair = {}, None
    for n, pkt in packets(path):
        if not (pkt.haslayer(DNS) and pkt.haslayer(IP) and pkt.haslayer(UDP)):
            continue
        dns = pkt[DNS]
        name, qtype = qname(dns)
        if name == site:
            if dns.qr == 0 and qtype == 1 and pkt[Ether].src.lower() == my_mac:
                exact_q[dns.id] = (n, pkt, name)
            elif (dns.qr == 1 and dns.id in exact_q
                  and pkt[IP].dst == exact_q[dns.id][1][IP].src and a_records(dns)):
                exact_pair = (exact_q[dns.id], (n, pkt))
                break
        elif alt_pair is None and name == alt:
            if dns.qr == 0 and qtype == 1 and pkt[Ether].src.lower() == my_mac:
                alt_q[dns.id] = (n, pkt, name)
            elif (dns.qr == 1 and dns.id in alt_q
                  and pkt[IP].dst == alt_q[dns.id][1][IP].src and a_records(dns)):
                alt_pair = (alt_q[dns.id], (n, pkt))
    query, resp = (exact_pair or alt_pair) or (None, None)
    print("CASE C:")
    if query:
        print("Frame %d" % query[0])
    if resp:
        print("Frame %d" % resp[0])
    print("name: %s" % (query[2] if query else site))
    print("IPAddr: %s" % (a_records(resp[1][DNS])[0] if resp else None))


def main():
    args = sys.argv[1:]
    case = "ALL"
    if args and args[0].upper() in ("A", "B", "C", "ALL"):
        case = args.pop(0).upper()
    if not args or (case in ("C", "ALL") and len(args) < 2):
        print("Usage: python3 lab4.py [CASE] [Input pcap file] [Destination website]")
        sys.exit(1)
    path = args[0]
    site = args[1] if len(args) > 1 else None
    if case in ("A", "ALL"):
        my_ip, gw, my_mac = print_case_a(path)
    else:  # B or C still need the Case A result, computed silently
        _, my_ip, gw, my_mac = case_a(path)
    if case in ("B", "ALL"):
        print_case_b(path, my_ip, gw, my_mac)
    if case in ("C", "ALL"):
        print_case_c(path, site, my_ip, my_mac)


if __name__ == "__main__":
    main()
