package procfs

import (
	"bufio"
	"encoding/binary"
	"fmt"
	"io"
	"io/fs"
	"net"
	"net/netip"
	"os"
	"strconv"
	"strings"
	"unsafe"

	N "github.com/sagernet/sing/common/network"
)

var (
	netIndexOfLocal = -1
	netIndexOfUid   = -1
	nativeEndian    binary.ByteOrder
)

func init() {
	var x uint32 = 0x01020304
	if *(*byte)(unsafe.Pointer(&x)) == 0x01 {
		nativeEndian = binary.BigEndian
	} else {
		nativeEndian = binary.LittleEndian
	}
}

func ResolveSocketByProcSearch(network string, source, _ netip.AddrPort) int32 {
	if netIndexOfLocal < 0 || netIndexOfUid < 0 {
		return -1
	}
	return searchTables(os.DirFS("/proc/net"), network, source)
}

// searchTables returns the UID that owns the socket source sends from, or -1. An app's IPv4 connection is
// usually made on a dual-stack socket, which only the IPv6 table lists, under the IPv4-mapped address.
func searchTables(tables fs.FS, network string, source netip.AddrPort) int32 {
	address := source.Addr().Unmap()
	if !address.IsValid() {
		return -1
	}
	table := "tcp"
	if network != N.NetworkTCP {
		table = "udp"
	}
	owner, ambiguous := int32(-1), false
	search := func(table string, ip []byte) int32 {
		file, err := tables.Open(table)
		if err != nil {
			return -1
		}
		defer file.Close()
		exact, wildcard := matchRows(file, ip, source.Port())
		for _, uid := range wildcard {
			ambiguous = ambiguous || owner != -1 && owner != uid
			owner = uid
		}
		return exact
	}
	mapped := address.As16()
	if uid := search(table+"6", mapped[:]); uid != -1 {
		return uid
	}
	if address.Is4() {
		if uid := search(table, address.AsSlice()); uid != -1 {
			return uid
		}
	}
	// An unconnected UDP socket is bound to its port on every address: only a sole owner of the port is sure.
	if network == N.NetworkTCP || ambiguous {
		return -1
	}
	return owner
}

// matchRows returns the UID of the socket bound to ip and port in the rows of a /proc/net table, or -1, and
// the UIDs of the sockets bound to port on every address.
func matchRows(table io.Reader, ip []byte, port uint16) (exact int32, wildcard []int32) {
	local := fmt.Sprintf("%X:%04X", nativeEndianIP(ip), port)
	anyLocal := fmt.Sprintf("%X:%04X", make([]byte, len(ip)), port)
	reader := bufio.NewReader(table)
	for {
		row, _, err := reader.ReadLine()
		if err != nil {
			return -1, wildcard
		}
		fields := strings.Fields(string(row))
		if len(fields) <= netIndexOfLocal+2 || len(fields) <= netIndexOfUid {
			continue
		}
		address := fields[netIndexOfLocal]
		// A TCP socket in TIME_WAIT (06) lists UID 0 instead of its owner.
		if address != local && address != anyLocal || fields[netIndexOfLocal+2] == "06" {
			continue
		}
		uid, err := strconv.ParseInt(fields[netIndexOfUid], 10, 32)
		if err != nil {
			continue
		}
		if address == local {
			return int32(uid), nil
		}
		wildcard = append(wildcard, int32(uid))
	}
}

func nativeEndianIP(ip net.IP) []byte {
	result := make([]byte, len(ip))

	for i := 0; i < len(ip); i += 4 {
		value := binary.BigEndian.Uint32(ip[i:])

		nativeEndian.PutUint32(result[i:], value)
	}

	return result
}

func init() {
	file, err := os.Open("/proc/net/tcp")
	if err != nil {
		return
	}

	defer file.Close()

	reader := bufio.NewReader(file)

	header, _, err := reader.ReadLine()
	if err != nil {
		return
	}

	columns := strings.Fields(string(header))

	var txQueue, rxQueue, tr, tmWhen bool

	for idx, col := range columns {
		offset := 0

		if txQueue && rxQueue {
			offset--
		}

		if tr && tmWhen {
			offset--
		}

		switch col {
		case "tx_queue":
			txQueue = true
		case "rx_queue":
			rxQueue = true
		case "tr":
			tr = true
		case "tm->when":
			tmWhen = true
		case "local_address":
			netIndexOfLocal = idx + offset
		case "uid":
			netIndexOfUid = idx + offset
		}
	}
}
