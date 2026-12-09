package libbox

import (
	"context"
	"encoding/binary"
	"fmt"
	"io"
	"net"
	"sync"

	mieruclient "github.com/enfein/mieru/v3/apis/client"
	mierumodel "github.com/enfein/mieru/v3/apis/model"
	"github.com/enfein/mieru/v3/pkg/appctl/appctlpb"
	"google.golang.org/protobuf/encoding/protojson"
)

type runningMieruBridge struct {
	client   mieruclient.Client
	listener net.Listener
	port     int32
}

var (
	mieruMu        sync.Mutex
	mieruBridges   = make(map[string]*runningMieruBridge)
	lastMieruError string
)

func setMieruErr(err error) int32 {
	if err != nil {
		lastMieruError = err.Error()
	}
	return -1
}

// GetLastMieruError returns the most recent Mieru bridge startup error string.
func GetLastMieruError() string {
	mieruMu.Lock()
	defer mieruMu.Unlock()
	return lastMieruError
}

// StartMieruProxy starts an in-process Mieru v3 client and binds a local 127.0.0.1 SOCKS5 listener
// inside the shared Go runtime (compatible with iOS NEPacketTunnelProvider where fork/exec is prohibited).
// Returns the bound local TCP port (> 0) on success, or -1 on failure (inspect via GetLastMieruError).
func StartMieruProxy(nodeID string, profileJSON string) int32 {
	mieruMu.Lock()
	defer mieruMu.Unlock()
	lastMieruError = ""

	if prev, ok := mieruBridges[nodeID]; ok {
		_ = prev.listener.Close()
		_ = prev.client.Stop()
		delete(mieruBridges, nodeID)
	}

	profile := &appctlpb.ClientProfile{}
	unmarshaler := protojson.UnmarshalOptions{DiscardUnknown: true}
	if err := unmarshaler.Unmarshal([]byte(profileJSON), profile); err != nil {
		return setMieruErr(fmt.Errorf("unmarshal mieru profile: %w", err))
	}

	mc := mieruclient.NewClient()
	if err := mc.Store(&mieruclient.ClientConfig{Profile: profile}); err != nil {
		return setMieruErr(fmt.Errorf("store mieru config: %w", err))
	}
	if err := mc.Start(); err != nil {
		return setMieruErr(fmt.Errorf("start mieru client: %w", err))
	}

	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		_ = mc.Stop()
		return setMieruErr(fmt.Errorf("listen local socks5: %w", err))
	}

	port := int32(ln.Addr().(*net.TCPAddr).Port)
	bridge := &runningMieruBridge{
		client:   mc,
		listener: ln,
		port:     port,
	}
	mieruBridges[nodeID] = bridge

	go serveMieruLocalSocks5(ln, mc)
	return port
}

func StopMieruProxy(nodeID string) {
	mieruMu.Lock()
	defer mieruMu.Unlock()
	if b, ok := mieruBridges[nodeID]; ok {
		_ = b.listener.Close()
		_ = b.client.Stop()
		delete(mieruBridges, nodeID)
	}
}

func StopAllMieruProxies() {
	mieruMu.Lock()
	defer mieruMu.Unlock()
	for id, b := range mieruBridges {
		_ = b.listener.Close()
		_ = b.client.Stop()
		delete(mieruBridges, id)
	}
}

func serveMieruLocalSocks5(ln net.Listener, mc mieruclient.Client) {
	for {
		conn, err := ln.Accept()
		if err != nil {
			return
		}
		go handleMieruSocks5Conn(conn, mc)
	}
}

func handleMieruSocks5Conn(conn net.Conn, mc mieruclient.Client) {
	defer conn.Close()

	// 1. SOCKS5 Greeting
	hdr := make([]byte, 2)
	if _, err := io.ReadFull(conn, hdr); err != nil || hdr[0] != 0x05 {
		return
	}
	methods := make([]byte, int(hdr[1]))
	if _, err := io.ReadFull(conn, methods); err != nil {
		return
	}
	if _, err := conn.Write([]byte{0x05, 0x00}); err != nil {
		return
	}

	// 2. SOCKS5 Request: VER(1), CMD(1), RSV(1), ATYP + ADDR + PORT
	reqHdr := make([]byte, 3)
	if _, err := io.ReadFull(conn, reqHdr); err != nil || reqHdr[0] != 0x05 || reqHdr[1] != 0x01 {
		_, _ = conn.Write([]byte{0x05, 0x07, 0x00, 0x01, 0, 0, 0, 0, 0, 0})
		return
	}

	var spec mierumodel.AddrSpec
	if err := spec.ReadFromSocks5(conn); err != nil {
		_, _ = conn.Write([]byte{0x05, 0x08, 0x00, 0x01, 0, 0, 0, 0, 0, 0})
		return
	}

	remote, err := mc.DialContext(context.Background(), &mierumodel.NetAddrSpec{
		AddrSpec: spec,
		Net:      "tcp",
	})
	if err != nil {
		_, _ = conn.Write([]byte{0x05, 0x05, 0x00, 0x01, 0, 0, 0, 0, 0, 0})
		return
	}
	defer remote.Close()

	reply := []byte{0x05, 0x00, 0x00, 0x01, 127, 0, 0, 1, 0, 0}
	binary.BigEndian.PutUint16(reply[8:10], uint16(spec.Port))
	if _, err := conn.Write(reply); err != nil {
		return
	}

	done := make(chan struct{}, 2)
	go func() {
		_, _ = io.Copy(remote, conn)
		done <- struct{}{}
	}()
	go func() {
		_, _ = io.Copy(conn, remote)
		done <- struct{}{}
	}()
	<-done
}
