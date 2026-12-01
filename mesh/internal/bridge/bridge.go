package bridge

import (
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"io"
	"net"
	"net/http"
	"os"
	"regexp"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"tailscale.com/ipn/ipnstate"
	"tailscale.com/net/dnscache"
	"tailscale.com/tsnet"
)

type Config struct {
	Role            string
	StateDir        string
	Hostname        string
	AuthKey         string
	ControlURL      string
	PeerTarget      string
	MeshPort        int
	LocalTargetPort int
	LocalProxyPort  int
	StatusPort      int
	DNSServers      string
	Ephemeral       bool
	Verbose         bool
	Logf            func(string, ...any)
}

type StatusSnapshot struct {
	Role            string   `json:"role"`
	BackendState    string   `json:"backendState"`
	TailscaleIP     string   `json:"tailscaleIp"`
	Hostname        string   `json:"hostname"`
	PeerTarget      string   `json:"peerTarget"`
	ResolvedPeer    string   `json:"resolvedPeer"`
	PeerOnline      bool     `json:"peerOnline"`
	PeerRelay       string   `json:"peerRelay"`
	PeerCurAddr     string   `json:"peerCurAddr"`
	TransportMode   string   `json:"transportMode"`
	LocalProxyPort  int      `json:"localProxyPort"`
	LocalTargetPort int      `json:"localTargetPort"`
	ActiveStreams   int64    `json:"activeStreams"`
	TotalStreams    int64    `json:"totalStreams"`
	BytesForwarded  int64    `json:"bytesForwarded"`
	AuthURL         string   `json:"authUrl"`
	LastError       string   `json:"lastError"`
	PeerCandidates  []string `json:"peerCandidates,omitempty"`
}

type Node struct {
	cfg            Config
	srv            *tsnet.Server
	statusLn       net.Listener
	proxyLn        net.Listener
	meshLn         net.Listener
	cancel         context.CancelFunc
	mu             sync.RWMutex
	lastErrStr     string
	activeStreams  int64
	totalStreams   int64
	bytesForwarded int64
}

var (
	wsPortRegex        = regexp.MustCompile(`"wsPort"\s*:\s*\d+`)
	contentLengthRegex = regexp.MustCompile(`(?i)Content-Length:\s*\d+`)
)

func InstallFallbackDNSResolver(dnsCSV string) {
	seen := make(map[string]struct{})
	var servers []string
	addServer := func(raw string) {
		s := strings.TrimSpace(raw)
		if s == "" {
			return
		}
		if _, _, err := net.SplitHostPort(s); err != nil {
			s = net.JoinHostPort(strings.Trim(s, "[]"), "53")
		}
		if _, exists := seen[s]; !exists {
			seen[s] = struct{}{}
			servers = append(servers, s)
		}
	}
	for _, part := range strings.Split(dnsCSV, ",") {
		addServer(part)
	}
	addServer("1.1.1.1:53")
	addServer("8.8.8.8:53")

	var idx uint32
	dialer := &net.Dialer{Timeout: 3 * time.Second}
	dialDNS := func(ctx context.Context, network, _ string) (net.Conn, error) {
		n := atomic.AddUint32(&idx, 1)
		var lastErr error
		for i := 0; i < len(servers); i++ {
			target := servers[(int(n)+i)%len(servers)]
			conn, err := dialer.DialContext(ctx, network, target)
			if err == nil {
				return conn, nil
			}
			lastErr = err
		}
		if strings.HasPrefix(network, "udp") {
			for i := 0; i < len(servers); i++ {
				target := servers[(int(n)+i)%len(servers)]
				conn, err := dialer.DialContext(ctx, "tcp", target)
				if err == nil {
					return conn, nil
				}
				lastErr = err
			}
		}
		return nil, lastErr
	}
	net.DefaultResolver.PreferGo = true
	net.DefaultResolver.Dial = dialDNS
	dnscache.Get().Forward = &net.Resolver{
		PreferGo: true,
		Dial:     dialDNS,
	}
}

func RewriteDiscoverPort(data []byte, proxyPort int) []byte {
	if proxyPort <= 0 || !bytes.Contains(data, []byte("imno-glasses-receiver")) || !bytes.Contains(data, []byte(`"wsPort"`)) {
		return data
	}
	replacement := []byte(fmt.Sprintf(`"wsPort":%d`, proxyPort))
	rewritten := wsPortRegex.ReplaceAll(data, replacement)
	if sepIdx := bytes.Index(rewritten, []byte("\r\n\r\n")); sepIdx >= 0 {
		headers := rewritten[:sepIdx]
		body := rewritten[sepIdx+4:]
		newCL := []byte(fmt.Sprintf("Content-Length: %d", len(body)))
		headers = contentLengthRegex.ReplaceAll(headers, newCL)
		out := make([]byte, 0, len(headers)+4+len(body))
		out = append(out, headers...)
		out = append(out, "\r\n\r\n"...)
		out = append(out, body...)
		return out
	}
	return rewritten
}

func pipeConn(dst net.Conn, src net.Conn, rewriteFirstPort int, bytesCounter *int64) {
	defer func() {
		_ = dst.Close()
		_ = src.Close()
	}()
	buf := make([]byte, 64*1024)
	first := true
	for {
		n, err := src.Read(buf)
		if n > 0 {
			chunk := buf[:n]
			if first && rewriteFirstPort > 0 {
				chunk = RewriteDiscoverPort(chunk, rewriteFirstPort)
				first = false
			}
			written := 0
			for written < len(chunk) {
				w, werr := dst.Write(chunk[written:])
				if w > 0 {
					written += w
					atomic.AddInt64(bytesCounter, int64(w))
				}
				if werr != nil {
					return
				}
			}
		}
		if err != nil {
			if err != io.EOF {
				_ = err
			}
			return
		}
	}
}

func setNoDelay(c net.Conn) {
	if tc, ok := c.(*net.TCPConn); ok {
		_ = tc.SetNoDelay(true)
		_ = tc.SetKeepAlive(true)
	}
}

func Start(parentCtx context.Context, cfg Config) (*Node, error) {
	if cfg.StateDir == "" {
		return nil, fmt.Errorf("StateDir is required")
	}
	if err := os.MkdirAll(cfg.StateDir, 0o700); err != nil {
		return nil, fmt.Errorf("mkdir StateDir: %w", err)
	}
	if cfg.MeshPort <= 0 {
		cfg.MeshPort = 8080
	}
	if cfg.LocalTargetPort <= 0 {
		cfg.LocalTargetPort = 8080
	}

	InstallFallbackDNSResolver(cfg.DNSServers)

	ctx, cancel := context.WithCancel(parentCtx)
	n := &Node{
		cfg:    cfg,
		cancel: cancel,
	}

	sysDialer := &net.Dialer{
		Timeout:   10 * time.Second,
		KeepAlive: 15 * time.Second,
	}
	srv := &tsnet.Server{
		Dir:        cfg.StateDir,
		Hostname:   cfg.Hostname,
		AuthKey:    strings.TrimSpace(cfg.AuthKey),
		ControlURL: strings.TrimSpace(cfg.ControlURL),
		Ephemeral:  cfg.Ephemeral,
		SystemDial: sysDialer.DialContext,
	}
	if cfg.Verbose && cfg.Logf != nil {
		srv.Logf = cfg.Logf
	} else {
		srv.Logf = func(string, ...any) {}
	}
	srv.UserLogf = func(format string, args ...any) {
		msg := fmt.Sprintf(format, args...)
		fmt.Fprintf(os.Stdout, "[TSMESH] %s\n", strings.TrimSpace(msg))
	}

	if err := srv.Start(); err != nil {
		cancel()
		return nil, fmt.Errorf("tsnet.Start: %w", err)
	}
	n.srv = srv

	if cfg.StatusPort >= 0 {
		addr := fmt.Sprintf("127.0.0.1:%d", cfg.StatusPort)
		statusLn, err := net.Listen("tcp", addr)
		if err == nil {
			n.statusLn = statusLn
			n.cfg.StatusPort = statusLn.Addr().(*net.TCPAddr).Port
			mux := http.NewServeMux()
			mux.HandleFunc("/status", func(w http.ResponseWriter, _ *http.Request) {
				w.Header().Set("Content-Type", "application/json")
				_ = json.NewEncoder(w).Encode(n.Status(ctx))
			})
			go func() {
				_ = http.Serve(statusLn, mux)
			}()
		}
	}

	readyCh := make(chan struct{})
	go func() {
		var once sync.Once
		for ctx.Err() == nil {
			upCtx, upCancel := context.WithTimeout(ctx, 45*time.Second)
			st, err := srv.Up(upCtx)
			upCancel()
			if err == nil && st != nil {
				b, _ := json.Marshal(n.Status(ctx))
				fmt.Fprintf(os.Stdout, "[TSMESH_READY] %s\n", string(b))
				once.Do(func() { close(readyCh) })
				return
			}
			n.setLastErr(err)
			time.Sleep(2 * time.Second)
		}
	}()

	switch strings.ToLower(cfg.Role) {
	case "receiver":
		go func() {
			select {
			case <-readyCh:
			case <-ctx.Done():
				return
			}
			ln, err := srv.Listen("tcp", ":"+strconv.Itoa(cfg.MeshPort))
			if err != nil {
				n.setLastErr(err)
				return
			}
			n.mu.Lock()
			n.meshLn = ln
			n.mu.Unlock()
			fmt.Fprintf(os.Stdout, "[TSMESH] Receiver listening on tailnet :%d -> 127.0.0.1:%d\n", cfg.MeshPort, cfg.LocalTargetPort)
			for ctx.Err() == nil {
				meshConn, err := ln.Accept()
				if err != nil {
					if ctx.Err() != nil {
						return
					}
					n.setLastErr(err)
					time.Sleep(150 * time.Millisecond)
					continue
				}
				go func(mc net.Conn) {
					localConn, err := net.DialTimeout("tcp", fmt.Sprintf("127.0.0.1:%d", n.LocalTargetPort()), 3*time.Second)
					if err != nil {
						n.setLastErr(err)
						_ = mc.Close()
						return
					}
					setNoDelay(localConn)
					atomic.AddInt64(&n.activeStreams, 1)
					atomic.AddInt64(&n.totalStreams, 1)
					var wg sync.WaitGroup
					wg.Add(2)
					go func() {
						defer wg.Done()
						pipeConn(localConn, mc, 0, &n.bytesForwarded)
					}()
					go func() {
						defer wg.Done()
						pipeConn(mc, localConn, 0, &n.bytesForwarded)
					}()
					wg.Wait()
					atomic.AddInt64(&n.activeStreams, -1)
				}(meshConn)
			}
		}()

	case "client":
		proxyLn, err := net.Listen("tcp", fmt.Sprintf("127.0.0.1:%d", cfg.LocalProxyPort))
		if err != nil {
			_ = srv.Close()
			cancel()
			return nil, fmt.Errorf("local proxy listen on 127.0.0.1:%d: %w", cfg.LocalProxyPort, err)
		}
		n.proxyLn = proxyLn
		n.cfg.LocalProxyPort = proxyLn.Addr().(*net.TCPAddr).Port
		fmt.Fprintf(os.Stdout, "[TSMESH] Client local proxy 127.0.0.1:%d -> tailnet %s:%d\n", n.cfg.LocalProxyPort, cfg.PeerTarget, cfg.MeshPort)

		go func() {
			for ctx.Err() == nil {
				localConn, err := proxyLn.Accept()
				if err != nil {
					if ctx.Err() != nil {
						return
					}
					continue
				}
				go func(lcConn net.Conn) {
					setNoDelay(lcConn)
					snap := n.Status(ctx)
					if snap.BackendState != "Running" {
						_ = lcConn.Close()
						return
					}
					var candidates []string
					if snap.ResolvedPeer != "" {
						candidates = append(candidates, net.JoinHostPort(snap.ResolvedPeer, strconv.Itoa(cfg.MeshPort)))
					}
					peerTrim := strings.TrimSpace(cfg.PeerTarget)
					if peerTrim != "" && peerTrim != snap.ResolvedPeer {
						candidates = append(candidates, net.JoinHostPort(peerTrim, strconv.Itoa(cfg.MeshPort)))
					}

					var meshConn net.Conn
					var dialErr error
					for _, targetAddr := range candidates {
						dialCtx, dialCancel := context.WithTimeout(ctx, 5*time.Second)
						meshConn, dialErr = srv.Dial(dialCtx, "tcp", targetAddr)
						dialCancel()
						if dialErr == nil && meshConn != nil {
							break
						}
					}
					if meshConn == nil {
						n.setLastErr(dialErr)
						_ = lcConn.Close()
						return
					}
					atomic.AddInt64(&n.activeStreams, 1)
					atomic.AddInt64(&n.totalStreams, 1)
					var wg sync.WaitGroup
					wg.Add(2)
					go func() {
						defer wg.Done()
						pipeConn(meshConn, lcConn, 0, &n.bytesForwarded)
					}()
					go func() {
						defer wg.Done()
						pipeConn(lcConn, meshConn, n.cfg.LocalProxyPort, &n.bytesForwarded)
					}()
					wg.Wait()
					atomic.AddInt64(&n.activeStreams, -1)
				}(localConn)
			}
		}()

	default:
		_ = srv.Close()
		cancel()
		return nil, fmt.Errorf("unknown Role %q", cfg.Role)
	}

	return n, nil
}

func (n *Node) LocalProxyPort() int {
	return n.cfg.LocalProxyPort
}

func (n *Node) LocalTargetPort() int {
	n.mu.RLock()
	defer n.mu.RUnlock()
	return n.cfg.LocalTargetPort
}

func (n *Node) StatusPort() int {
	return n.cfg.StatusPort
}

func (n *Node) setLastErr(err error) {
	if err == nil {
		return
	}
	n.mu.Lock()
	n.lastErrStr = err.Error()
	n.mu.Unlock()
}

func (n *Node) Status(parentCtx context.Context) StatusSnapshot {
	snap := StatusSnapshot{
		Role:            n.cfg.Role,
		Hostname:        n.cfg.Hostname,
		PeerTarget:      n.cfg.PeerTarget,
		LocalProxyPort:  n.cfg.LocalProxyPort,
		LocalTargetPort: n.LocalTargetPort(),
		ActiveStreams:   atomic.LoadInt64(&n.activeStreams),
		TotalStreams:    atomic.LoadInt64(&n.totalStreams),
		BytesForwarded:  atomic.LoadInt64(&n.bytesForwarded),
	}
	n.mu.RLock()
	snap.LastError = n.lastErrStr
	n.mu.RUnlock()

	lc, err := n.srv.LocalClient()
	if err != nil {
		snap.BackendState = "Error"
		snap.LastError = err.Error()
		return snap
	}
	stCtx, stCancel := context.WithTimeout(parentCtx, 1500*time.Millisecond)
	defer stCancel()
	st, err := lc.Status(stCtx)
	if err != nil {
		snap.BackendState = "Error"
		snap.LastError = err.Error()
		return snap
	}
	snap.BackendState = st.BackendState
	snap.AuthURL = st.AuthURL
	if ip4, _ := n.srv.TailscaleIPs(); ip4.IsValid() {
		snap.TailscaleIP = ip4.String()
	} else if len(st.TailscaleIPs) > 0 {
		snap.TailscaleIP = st.TailscaleIPs[0].String()
	}

	wantPeer := strings.ToLower(strings.TrimSpace(n.cfg.PeerTarget))
	var matched *ipnstate.PeerStatus
	for _, p := range st.Peer {
		if len(p.TailscaleIPs) == 0 {
			continue
		}
		pIP := p.TailscaleIPs[0].String()
		pHost := strings.ToLower(p.HostName)
		pDNS := strings.ToLower(strings.TrimSuffix(p.DNSName, "."))
		snap.PeerCandidates = append(snap.PeerCandidates, fmt.Sprintf("%s(%s)", p.HostName, pIP))
		if pIP == wantPeer || pHost == wantPeer || strings.HasPrefix(pHost, wantPeer) || strings.HasPrefix(pDNS, wantPeer+".") {
			matched = p
			break
		}
		if matched == nil && strings.EqualFold(n.cfg.Role, "client") &&
			(strings.Contains(pHost, "phone") || strings.Contains(pHost, "receiver")) {
			matched = p
		}
	}
	if matched != nil {
		if len(matched.TailscaleIPs) > 0 {
			snap.ResolvedPeer = matched.TailscaleIPs[0].String()
		}
		snap.PeerOnline = matched.Online
		snap.PeerRelay = matched.Relay
		snap.PeerCurAddr = matched.CurAddr
		switch {
		case matched.CurAddr != "":
			snap.TransportMode = "DIRECT_WIREGUARD"
		case matched.Relay != "":
			snap.TransportMode = "DERP_HTTPS_RELAY(" + matched.Relay + ")"
		default:
			snap.TransportMode = "READY"
		}
	}
	return snap
}

func (n *Node) Close() error {
	if n.cancel != nil {
		n.cancel()
	}
	if n.proxyLn != nil {
		_ = n.proxyLn.Close()
	}
	if n.statusLn != nil {
		_ = n.statusLn.Close()
	}
	n.mu.RLock()
	ml := n.meshLn
	n.mu.RUnlock()
	if ml != nil {
		_ = ml.Close()
	}
	if n.srv != nil {
		return n.srv.Close()
	}
	return nil
}
