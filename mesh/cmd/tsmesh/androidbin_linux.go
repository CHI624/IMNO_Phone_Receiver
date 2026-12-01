//go:build linux

package main

// Enable Tailscale's official Android binary sandbox hooks:
// 1. Synthetic UDP-route interface fallback when Android blocks NETLINK_ROUTE (SDK 30+)
// 2. Native Android dnsproxyd DNS resolution without /etc/resolv.conf
// 3. Android system CA root loading from /system/etc/security/cacerts
import _ "tailscale.com/feature/androidbin"
