package dualnetwifi

import (
	"context"
	"encoding/binary"
	"errors"
	"fmt"
	"io"
	"net"
	"strconv"
	"sync"
	"syscall"
	"time"
)

// SocketBinder is implemented on Android (Kotlin) to protect a socket fd
// from VpnService loops and bind it to the Wi-Fi Network.
type SocketBinder interface {
	ProtectAndBindWifi(fd int32) bool
}

var (
	mu       sync.Mutex
	listener net.Listener
	binder   SocketBinder
)

// StartWifiSocks starts a local SOCKS5 TCP+UDP relay bound to 127.0.0.1:<port>.
func StartWifiSocks(port int32, b SocketBinder) error {
	mu.Lock()
	defer mu.Unlock()

	if listener != nil {
		_ = listener.Close()
		listener = nil
	}
	binder = b

	ln, err := net.Listen("tcp", fmt.Sprintf("127.0.0.1:%d", port))
	if err != nil {
		return err
	}
	listener = ln

	go func() {
		for {
			conn, err := ln.Accept()
			if err != nil {
				return
			}
			go handleClient(conn)
		}
	}()

	return nil
}

// StopWifiSocks stops the local SOCKS5 relay.
func StopWifiSocks() {
	mu.Lock()
	defer mu.Unlock()
	if listener != nil {
		_ = listener.Close()
		listener = nil
	}
	binder = nil
}

func bindControl(network, address string, c syscall.RawConn) error {
	mu.Lock()
	b := binder
	mu.Unlock()
	if b == nil {
		return nil
	}
	var bindErr error
	err := c.Control(func(fd uintptr) {
		if !b.ProtectAndBindWifi(int32(fd)) {
			bindErr = errors.New("ProtectAndBindWifi failed")
		}
	})
	if err != nil {
		return err
	}
	return bindErr
}

func handleClient(conn net.Conn) {
	defer conn.Close()
	_ = conn.SetDeadline(time.Now().Add(15 * time.Second))

	// 1. Greeting
	header := make([]byte, 2)
	if _, err := io.ReadFull(conn, header); err != nil || header[0] != 0x05 {
		return
	}
	methods := make([]byte, header[1])
	if _, err := io.ReadFull(conn, methods); err != nil {
		return
	}
	// Reply: No authentication required (0x00)
	if _, err := conn.Write([]byte{0x05, 0x00}); err != nil {
		return
	}

	// 2. Request
	req := make([]byte, 4)
	if _, err := io.ReadFull(conn, req); err != nil || req[0] != 0x05 {
		return
	}
	cmd := req[1]
	atyp := req[3]

	host, port, err := readAddress(conn, atyp)
	if err != nil {
		return
	}
	_ = conn.SetDeadline(time.Time{})

	switch cmd {
	case 0x01: // CONNECT
		targetAddr := net.JoinHostPort(host, strconv.Itoa(port))
		dialer := &net.Dialer{
			Timeout: 15 * time.Second,
			Control: bindControl,
		}
		remote, err := dialer.Dial("tcp", targetAddr)
		if err != nil {
			_, _ = conn.Write([]byte{0x05, 0x05, 0x00, 0x01, 0, 0, 0, 0, 0, 0})
			return
		}
		defer remote.Close()

		_, _ = conn.Write([]byte{0x05, 0x00, 0x00, 0x01, 0, 0, 0, 0, 0, 0})

		var wg sync.WaitGroup
		wg.Add(2)
		go func() {
			defer wg.Done()
			_, _ = io.Copy(remote, conn)
			if tc, ok := remote.(*net.TCPConn); ok {
				_ = tc.CloseWrite()
			}
		}()
		go func() {
			defer wg.Done()
			_, _ = io.Copy(conn, remote)
			if tc, ok := conn.(*net.TCPConn); ok {
				_ = tc.CloseWrite()
			}
		}()
		wg.Wait()

	case 0x03: // UDP ASSOCIATE
		handleUDPAssociate(conn)

	default:
		_, _ = conn.Write([]byte{0x05, 0x07, 0x00, 0x01, 0, 0, 0, 0, 0, 0})
	}
}

func handleUDPAssociate(ctrlConn net.Conn) {
	clientUDP, err := net.ListenUDP("udp", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: 0})
	if err != nil {
		_, _ = ctrlConn.Write([]byte{0x05, 0x01, 0x00, 0x01, 0, 0, 0, 0, 0, 0})
		return
	}
	defer clientUDP.Close()

	lc := net.ListenConfig{Control: bindControl}
	outPacket, err := lc.ListenPacket(context.Background(), "udp", ":0")
	if err != nil {
		_, _ = ctrlConn.Write([]byte{0x05, 0x01, 0x00, 0x01, 0, 0, 0, 0, 0, 0})
		return
	}
	defer outPacket.Close()

	udpAddr := clientUDP.LocalAddr().(*net.UDPAddr)
	reply := []byte{0x05, 0x00, 0x00, 0x01, 127, 0, 0, 1, 0, 0}
	binary.BigEndian.PutUint16(reply[8:10], uint16(udpAddr.Port))
	if _, err := ctrlConn.Write(reply); err != nil {
		return
	}

	var clientAddrMu sync.Mutex
	var lastClientAddr *net.UDPAddr

	done := make(chan struct{})
	go func() {
		buf := make([]byte, 65535)
		for {
			n, cAddr, err := clientUDP.ReadFromUDP(buf)
			if err != nil {
				close(done)
				return
			}
			if n < 10 || buf[2] != 0x00 {
				continue
			}
			clientAddrMu.Lock()
			lastClientAddr = cAddr
			clientAddrMu.Unlock()

			dstHost, dstPort, offset, err := parseUDPPacketAddr(buf[3:n])
			if err != nil {
				continue
			}
			rAddr, err := net.ResolveUDPAddr("udp", net.JoinHostPort(dstHost, strconv.Itoa(dstPort)))
			if err != nil {
				continue
			}
			_, _ = outPacket.WriteTo(buf[3+offset:n], rAddr)
		}
	}()

	go func() {
		buf := make([]byte, 65535)
		for {
			n, rAddr, err := outPacket.ReadFrom(buf)
			if err != nil {
				return
			}
			clientAddrMu.Lock()
			cAddr := lastClientAddr
			clientAddrMu.Unlock()
			if cAddr == nil {
				continue
			}
			udpRAddr, ok := rAddr.(*net.UDPAddr)
			if !ok {
				continue
			}
			pkt := buildUDPReply(udpRAddr, buf[:n])
			_, _ = clientUDP.WriteToUDP(pkt, cAddr)
		}
	}()

	// Wait until TCP control connection closes
	tmp := make([]byte, 1)
	for {
		if _, err := ctrlConn.Read(tmp); err != nil {
			break
		}
	}
	_ = clientUDP.Close()
	_ = outPacket.Close()
	<-done
}

func readAddress(r io.Reader, atyp byte) (string, int, error) {
	var host string
	switch atyp {
	case 0x01:
		ip := make([]byte, 4)
		if _, err := io.ReadFull(r, ip); err != nil {
			return "", 0, err
		}
		host = net.IP(ip).String()
	case 0x03:
		lenBuf := make([]byte, 1)
		if _, err := io.ReadFull(r, lenBuf); err != nil {
			return "", 0, err
		}
		domain := make([]byte, lenBuf[0])
		if _, err := io.ReadFull(r, domain); err != nil {
			return "", 0, err
		}
		host = string(domain)
	case 0x04:
		ip := make([]byte, 16)
		if _, err := io.ReadFull(r, ip); err != nil {
			return "", 0, err
		}
		host = net.IP(ip).String()
	default:
		return "", 0, errors.New("unsupported address type")
	}
	portBuf := make([]byte, 2)
	if _, err := io.ReadFull(r, portBuf); err != nil {
		return "", 0, err
	}
	return host, int(binary.BigEndian.Uint16(portBuf)), nil
}

func parseUDPPacketAddr(data []byte) (string, int, int, error) {
	if len(data) < 2 {
		return "", 0, 0, errors.New("short udp packet")
	}
	atyp := data[0]
	idx := 1
	var host string
	switch atyp {
	case 0x01:
		if len(data) < idx+4+2 {
			return "", 0, 0, errors.New("short ipv4")
		}
		host = net.IP(data[idx : idx+4]).String()
		idx += 4
	case 0x03:
		dlen := int(data[idx])
		idx++
		if len(data) < idx+dlen+2 {
			return "", 0, 0, errors.New("short domain")
		}
		host = string(data[idx : idx+dlen])
		idx += dlen
	case 0x04:
		if len(data) < idx+16+2 {
			return "", 0, 0, errors.New("short ipv6")
		}
		host = net.IP(data[idx : idx+16]).String()
		idx += 16
	default:
		return "", 0, 0, errors.New("unsupported atyp")
	}
	port := int(binary.BigEndian.Uint16(data[idx : idx+2]))
	idx += 2
	return host, port, idx, nil
}

func buildUDPReply(addr *net.UDPAddr, payload []byte) []byte {
	ip4 := addr.IP.To4()
	if ip4 != nil {
		out := make([]byte, 10+len(payload))
		out[3] = 0x01
		copy(out[4:8], ip4)
		binary.BigEndian.PutUint16(out[8:10], uint16(addr.Port))
		copy(out[10:], payload)
		return out
	}
	ip16 := addr.IP.To16()
	out := make([]byte, 22+len(payload))
	out[3] = 0x04
	copy(out[4:20], ip16)
	binary.BigEndian.PutUint16(out[20:22], uint16(addr.Port))
	copy(out[22:], payload)
	return out
}
