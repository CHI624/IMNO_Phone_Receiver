package main

import (
	"context"
	"flag"
	"log"
	"os/signal"
	"syscall"

	"imno_tsmesh/internal/bridge"
)

func main() {
	role := flag.String("role", "receiver", "Mesh role: receiver or client")
	stateDir := flag.String("state-dir", "", "Writable directory for tsnet state")
	hostname := flag.String("hostname", "imno-phone", "Tailnet node hostname")
	authKey := flag.String("auth-key", "", "Tailscale auth key (tskey-auth-...)")
	controlURL := flag.String("control-url", "", "Optional custom coordination server URL")
	peerTarget := flag.String("peer", "imno-phone", "Target peer hostname or Tailscale IP (client role)")
	meshPort := flag.Int("mesh-port", 8080, "Tailnet TCP port for WebSocket ingest")
	localTargetPort := flag.Int("local-target-port", 8080, "Local receiver WebSocket port (receiver role)")
	localProxyPort := flag.Int("local-proxy-port", 18090, "Local loopback proxy port (client role)")
	statusPort := flag.Int("status-port", 18091, "Local loopback HTTP JSON status port")
	dnsServers := flag.String("dns", "", "Optional comma-separated fallback DNS servers")
	ephemeral := flag.Bool("ephemeral", false, "Register as ephemeral node")
	verbose := flag.Bool("verbose", false, "Enable verbose tsnet logging")
	flag.Parse()

	ctx, cancel := signal.NotifyContext(context.Background(), syscall.SIGINT, syscall.SIGTERM)
	defer cancel()

	node, err := bridge.Start(ctx, bridge.Config{
		Role:            *role,
		StateDir:        *stateDir,
		Hostname:        *hostname,
		AuthKey:         *authKey,
		ControlURL:      *controlURL,
		PeerTarget:      *peerTarget,
		MeshPort:        *meshPort,
		LocalTargetPort: *localTargetPort,
		LocalProxyPort:  *localProxyPort,
		StatusPort:      *statusPort,
		DNSServers:      *dnsServers,
		Ephemeral:       *ephemeral,
		Verbose:         *verbose,
		Logf:            log.Printf,
	})
	if err != nil {
		log.Fatalf("tsmesh failed to start: %v", err)
	}
	defer node.Close()

	<-ctx.Done()
}
