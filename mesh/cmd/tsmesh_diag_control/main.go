package main

import (
	"crypto/tls"
	"flag"
	"fmt"
	"log"
	"net"
	"net/http"
	"net/http/httptest"
	"os"
	"os/signal"
	"syscall"

	"tailscale.com/derp/derpserver"
	"tailscale.com/net/stun"
	"tailscale.com/tailcfg"
	"tailscale.com/tstest/integration/testcontrol"
	"tailscale.com/types/key"
	"tailscale.com/types/logger"
)

// Diagnostic Tailscale Coordination + HTTPS DERP Relay server for testing
// AP-isolated public Wi-Fi mesh connectivity without external cloud credentials.
func main() {
	host := flag.String("host", "127.0.0.1", "Advertised IP/host for Control and DERP")
	controlPort := flag.Int("control-port", 19440, "HTTP coordination server port")
	derpPort := flag.Int("derp-port", 19443, "HTTPS DERP relay port")
	stunPort := flag.Int("stun-port", 19444, "UDP STUN port")
	authKey := flag.String("auth-key", "tskey-diag-imno", "Required auth key")
	derpOnly := flag.Bool("derp-only", true, "Strip direct P2P endpoints to force 100% HTTPS DERP relay (simulating AP client isolation)")
	flag.Parse()

	logf := logger.Discard

	derpSrv := derpserver.New(key.NewNode(), logf)
	defer derpSrv.Close()

	derpLn, err := net.Listen("tcp", fmt.Sprintf("0.0.0.0:%d", *derpPort))
	if err != nil {
		log.Fatalf("listen derp: %v", err)
	}
	defer derpLn.Close()

	derpHandler := derpserver.AddWebSocketSupport(derpSrv, derpserver.Handler(derpSrv))
	httpsrv := httptest.NewUnstartedServer(derpHandler)
	_ = httpsrv.Listener.Close()
	httpsrv.Listener = derpLn
	httpsrv.Config.TLSNextProto = make(map[string]func(*http.Server, *tls.Conn, http.Handler))
	httpsrv.StartTLS()
	defer httpsrv.Close()

	stunConn, err := net.ListenPacket("udp4", fmt.Sprintf("0.0.0.0:%d", *stunPort))
	if err != nil {
		log.Fatalf("listen stun: %v", err)
	}
	defer stunConn.Close()
	go func() {
		buf := make([]byte, 2048)
		for {
			n, addr, err := stunConn.ReadFrom(buf)
			if err != nil {
				return
			}
			uaddr, ok := addr.(*net.UDPAddr)
			if !ok || !stun.Is(buf[:n]) {
				continue
			}
			txID, err := stun.ParseBindingRequest(buf[:n])
			if err != nil {
				continue
			}
			ip, ok := netipAddrFromIP(uaddr.IP)
			if !ok {
				continue
			}
			resp := stun.Response(txID, netipAddrPort(ip, uint16(uaddr.Port)))
			_, _ = stunConn.WriteTo(resp, addr)
		}
	}()

	actualDerpPort := derpLn.Addr().(*net.TCPAddr).Port
	actualStunPort := stunConn.LocalAddr().(*net.UDPAddr).Port

	derpMap := &tailcfg.DERPMap{
		Regions: map[tailcfg.DERPRegionID]*tailcfg.DERPRegion{
			1: {
				RegionID:   1,
				RegionCode: "diag",
				RegionName: "IMNO Diagnostic Relay",
				Nodes: []*tailcfg.DERPNode{
					{
						Name:             "d1",
						RegionID:         1,
						HostName:         *host,
						IPv4:             *host,
						IPv6:             "none",
						STUNPort:         actualStunPort,
						DERPPort:         actualDerpPort,
						InsecureForTests: true,
						STUNTestIP:       *host,
					},
				},
			},
		},
	}

	ctrl := &testcontrol.Server{
		DERPMap:           derpMap,
		AllNodesSameUser:  true,
		AllOnline:         true,
		RequireAuthKey:    *authKey,
		MagicDNSDomain:    "imno.ts.net",
	}
	if *derpOnly {
		ctrl.HoldMapRequest = func(req *tailcfg.MapRequest) func() {
			// Strip all LAN/WAN UDP endpoints so peers CANNOT connect P2P —
			// 100% of WireGuard packets must traverse the HTTPS DERP relay!
			req.Endpoints = nil
			return nil
		}
	}

	ctrlLn, err := net.Listen("tcp", fmt.Sprintf("0.0.0.0:%d", *controlPort))
	if err != nil {
		log.Fatalf("listen control: %v", err)
	}
	defer ctrlLn.Close()
	actualCtrlPort := ctrlLn.Addr().(*net.TCPAddr).Port

	go func() {
		_ = http.Serve(ctrlLn, ctrl)
	}()

	fmt.Printf("[DIAG_CONTROL] ControlURL=http://%s:%d AuthKey=%s DERP=https://%s:%d DERPOnly=%v\n",
		*host, actualCtrlPort, *authKey, *host, actualDerpPort, *derpOnly)

	sigCh := make(chan os.Signal, 1)
	signal.Notify(sigCh, syscall.SIGINT, syscall.SIGTERM)
	<-sigCh
}
