package mesh_test

import (
	"bufio"
	"bytes"
	"context"
	"crypto/sha1"
	"crypto/tls"
	"encoding/base64"
	"encoding/binary"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	"imno_tsmesh/internal/bridge"

	"tailscale.com/derp/derpserver"
	"tailscale.com/tailcfg"
	"tailscale.com/tstest/integration/testcontrol"
	"tailscale.com/types/key"
	"tailscale.com/types/logger"
)

// TestAPIsolatedDerpMeshWebSocketStream verifies that when two devices are
// completely AP-isolated (zero direct UDP endpoints allowed — 100% forced
// through an HTTPS DERP relay), the embedded tsnet client and receiver nodes:
//  1. Authenticate to the coordination server and acquire 100.64.x.y mesh IPs,
//  2. Forward HTTP GET /discover through the local loopback proxy and rewrite wsPort,
//  3. Upgrade to RFC-6455 WebSocket and stream binary JPEG video packets + HUD JSON
//     bi-directionally over WireGuard-in-DERP.
func TestAPIsolatedDerpMeshWebSocketStream(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 45*time.Second)
	defer cancel()

	// 1. Start mock phone GlassesWebSocketServer on random localhost port
	mockReceiverLn, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatalf("mock receiver listen: %v", err)
	}
	defer mockReceiverLn.Close()
	receiverLocalPort := mockReceiverLn.Addr().(*net.TCPAddr).Port

	receivedFrameCh := make(chan []byte, 1)
	go func() {
		for {
			conn, err := mockReceiverLn.Accept()
			if err != nil {
				return
			}
			go handleMockPhoneWebSocket(conn, receiverLocalPort, receivedFrameCh)
		}
	}()

	// 2. Start HTTPS DERP relay + testcontrol with HoldMapRequest stripping all P2P endpoints
	derpSrv := derpserver.New(key.NewNode(), logger.Discard)
	defer derpSrv.Close()

	derpLn, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatalf("derp listen: %v", err)
	}
	defer derpLn.Close()

	httpsrv := httptest.NewUnstartedServer(derpserver.AddWebSocketSupport(derpSrv, derpserver.Handler(derpSrv)))
	_ = httpsrv.Listener.Close()
	httpsrv.Listener = derpLn
	httpsrv.Config.TLSNextProto = make(map[string]func(*http.Server, *tls.Conn, http.Handler))
	httpsrv.StartTLS()
	defer httpsrv.Close()

	derpPort := derpLn.Addr().(*net.TCPAddr).Port
	derpMap := &tailcfg.DERPMap{
		Regions: map[tailcfg.DERPRegionID]*tailcfg.DERPRegion{
			1: {
				RegionID:   1,
				RegionCode: "isolated-public-wifi",
				Nodes: []*tailcfg.DERPNode{{
					Name:             "derp1",
					RegionID:         1,
					HostName:         "127.0.0.1",
					IPv4:             "127.0.0.1",
					IPv6:             "none",
					DERPPort:         derpPort,
					STUNOnly:         false,
					STUNPort:         -1, // Disable STUN too -> strict DERP-only
					InsecureForTests: true,
				}},
			},
		},
	}

	const testKey = "tskey-ap-isolation-test"
	ctrl := &testcontrol.Server{
		DERPMap:          derpMap,
		AllNodesSameUser: true,
		AllOnline:        true,
		RequireAuthKey:   testKey,
		MagicDNSDomain:   "imno.ts.net",
		HoldMapRequest: func(req *tailcfg.MapRequest) func() {
			// Enforce 100% AP client isolation: neither node learns the other's direct IP:port
			req.Endpoints = nil
			return nil
		},
	}
	ctrlSrv := httptest.NewServer(ctrl)
	defer ctrlSrv.Close()

	// 3. Start embedded tsnet Receiver node (Phone) and Client node (Glasses)
	phoneNode, err := bridge.Start(ctx, bridge.Config{
		Role:            "receiver",
		StateDir:        t.TempDir(),
		Hostname:        "imno-phone",
		AuthKey:         testKey,
		ControlURL:      ctrlSrv.URL,
		MeshPort:        8080,
		LocalTargetPort: receiverLocalPort,
		StatusPort:      0,
		Ephemeral:       true,
	})
	if err != nil {
		t.Fatalf("start phone tsnet node: %v", err)
	}
	defer phoneNode.Close()

	glassesNode, err := bridge.Start(ctx, bridge.Config{
		Role:           "client",
		StateDir:       t.TempDir(),
		Hostname:       "imno-glasses",
		AuthKey:        testKey,
		ControlURL:     ctrlSrv.URL,
		PeerTarget:     "imno-phone",
		MeshPort:       8080,
		LocalProxyPort: 0,
		StatusPort:     0,
		Ephemeral:      true,
	})
	if err != nil {
		t.Fatalf("start glasses tsnet node: %v", err)
	}
	defer glassesNode.Close()

	// Wait until both tsnet nodes reach Running and discover each other on the tailnet
	deadline := time.Now().Add(25 * time.Second)
	var glassesSnap, phoneSnap bridge.StatusSnapshot
	for time.Now().Before(deadline) {
		phoneSnap = phoneNode.Status(ctx)
		glassesSnap = glassesNode.Status(ctx)
		if phoneSnap.BackendState == "Running" &&
			glassesSnap.BackendState == "Running" &&
			glassesSnap.ResolvedPeer != "" {
			break
		}
		time.Sleep(250 * time.Millisecond)
	}
	if glassesSnap.BackendState != "Running" || glassesSnap.ResolvedPeer == "" {
		t.Fatalf("mesh nodes did not converge: phone=%+v glasses=%+v", phoneSnap, glassesSnap)
	}
	t.Logf("Mesh converged! Phone IP=%s, Glasses IP=%s -> Peer=%s (Relay=%s)",
		phoneSnap.TailscaleIP, glassesSnap.TailscaleIP, glassesSnap.ResolvedPeer, glassesSnap.PeerRelay)

	proxyPort := glassesNode.LocalProxyPort()

	// 4. Probe HTTP GET /discover through glasses' local loopback proxy (127.0.0.1:proxyPort)
	var discBody string
	for attempt := 0; attempt < 10; attempt++ {
		resp, err := http.Get(fmt.Sprintf("http://127.0.0.1:%d/discover", proxyPort))
		if err == nil {
			b, _ := io.ReadAll(resp.Body)
			_ = resp.Body.Close()
			if resp.StatusCode == 200 {
				discBody = string(b)
				break
			}
		}
		time.Sleep(300 * time.Millisecond)
	}
	if !strings.Contains(discBody, "imno-glasses-receiver") {
		t.Fatalf("expected /discover response over DERP mesh, got %q", discBody)
	}
	expectedPortField := fmt.Sprintf(`"wsPort":%d`, proxyPort)
	if !strings.Contains(discBody, expectedPortField) {
		t.Fatalf("expected rewritten %s in %s", expectedPortField, discBody)
	}

	// 5. Open RFC-6455 WebSocket stream over the AP-isolated DERP mesh and stream JPEG + HUD JSON
	wsConn, err := net.DialTimeout("tcp", fmt.Sprintf("127.0.0.1:%d", proxyPort), 5*time.Second)
	if err != nil {
		t.Fatalf("dial local mesh proxy: %v", err)
	}
	defer wsConn.Close()
	_ = wsConn.SetDeadline(time.Now().Add(10 * time.Second))

	req := fmt.Sprintf("GET /ingest HTTP/1.1\r\nHost: 127.0.0.1:%d\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\nSec-WebSocket-Version: 13\r\n\r\n", proxyPort)
	if _, err := wsConn.Write([]byte(req)); err != nil {
		t.Fatalf("write ws upgrade: %v", err)
	}
	br := bufio.NewReader(wsConn)
	statusLine, err := br.ReadString('\n')
	if err != nil || !strings.Contains(statusLine, "101") {
		t.Fatalf("expected 101 Switching Protocols, got %q (err=%v)", statusLine, err)
	}
	for {
		line, err := br.ReadString('\n')
		if err != nil || strings.TrimSpace(line) == "" {
			break
		}
	}

	// Send masked binary camera frame [seq=99][ts=123456789][JPEG SOI..EOI]
	fakeJpeg := []byte{0xFF, 0xD8, 0xFF, 0xE0, 0x11, 0x22, 0x33, 0xFF, 0xD9}
	payload := make([]byte, 12+len(fakeJpeg))
	binary.BigEndian.PutUint32(payload[0:4], 99)
	binary.BigEndian.PutUint64(payload[4:12], 123456789)
	copy(payload[12:], fakeJpeg)

	mask := [4]byte{0xAA, 0xBB, 0xCC, 0xDD}
	var frameBuf bytes.Buffer
	frameBuf.WriteByte(0x82) // FIN + BINARY
	frameBuf.WriteByte(0x80 | byte(len(payload)))
	frameBuf.Write(mask[:])
	for i, b := range payload {
		frameBuf.WriteByte(b ^ mask[i%4])
	}
	if _, err := wsConn.Write(frameBuf.Bytes()); err != nil {
		t.Fatalf("write binary ws frame: %v", err)
	}

	select {
	case got := <-receivedFrameCh:
		if !bytes.Equal(got, payload) {
			t.Fatalf("payload mismatch over mesh: got %d bytes, want %d", len(got), len(payload))
		}
	case <-time.After(5 * time.Second):
		t.Fatalf("timed out waiting for JPEG frame over DERP mesh")
	}

	// Read unmasked HUD navigation prompt sent back from phone -> glasses over DERP mesh
	hdr := make([]byte, 2)
	if _, err := io.ReadFull(br, hdr); err != nil {
		t.Fatalf("read hud frame header: %v", err)
	}
	hudPayload := make([]byte, int(hdr[1]&0x7F))
	if _, err := io.ReadFull(br, hudPayload); err != nil {
		t.Fatalf("read hud frame payload: %v", err)
	}
	if !strings.Contains(string(hudPayload), `"text":"⬆️ Go Straight"`) {
		t.Fatalf("unexpected HUD message: %s", string(hudPayload))
	}

	finalSnap := glassesNode.Status(ctx)
	if finalSnap.PeerCurAddr != "" {
		t.Fatalf("expected strict AP-isolated DERP relay (empty CurAddr), got direct CurAddr=%s", finalSnap.PeerCurAddr)
	}
	t.Logf("SUCCESS: Streamed binary JPEG + HUD JSON over 100%% AP-isolated DERP relay (%d bytes forwarded, mode=%s)",
		finalSnap.BytesForwarded, finalSnap.TransportMode)
}

func handleMockPhoneWebSocket(conn net.Conn, port int, frameCh chan<- []byte) {
	defer conn.Close()
	br := bufio.NewReader(conn)
	var wsKey string
	var firstLine string
	for {
		line, err := br.ReadString('\n')
		if err != nil {
			return
		}
		trimmed := strings.TrimSpace(line)
		if firstLine == "" {
			firstLine = trimmed
		}
		if trimmed == "" {
			break
		}
		if strings.HasPrefix(strings.ToLower(trimmed), "sec-websocket-key:") {
			wsKey = strings.TrimSpace(strings.SplitN(trimmed, ":", 2)[1])
		}
	}
	if wsKey == "" {
		body := fmt.Sprintf(`{"service":"imno-glasses-receiver","wsPort":%d,"wsPath":"/ingest","connected":false}`, port)
		resp := fmt.Sprintf("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nConnection: close\r\nContent-Length: %d\r\n\r\n%s", len(body), body)
		_, _ = conn.Write([]byte(resp))
		return
	}

	sum := sha1.Sum([]byte(wsKey + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"))
	accept := base64.StdEncoding.EncodeToString(sum[:])
	upgrade := fmt.Sprintf("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: %s\r\n\r\n", accept)
	_, _ = conn.Write([]byte(upgrade))

	hdr := make([]byte, 2)
	if _, err := io.ReadFull(br, hdr); err != nil {
		return
	}
	length := int(hdr[1] & 0x7F)
	var mask [4]byte
	if _, err := io.ReadFull(br, mask[:]); err != nil {
		return
	}
	data := make([]byte, length)
	if _, err := io.ReadFull(br, data); err != nil {
		return
	}
	for i := range data {
		data[i] ^= mask[i%4]
	}
	select {
	case frameCh <- data:
	default:
	}

	hudMsg := []byte(`{"type":"msg","text":"⬆️ Go Straight"}`)
	_, _ = conn.Write(append([]byte{0x81, byte(len(hudMsg))}, hudMsg...))
}
