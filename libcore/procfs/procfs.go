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
	"slices"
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
	var exact, wildcard []int32
	search := func(table string, ip []byte) {
		file, err := tables.Open(table)
		if err != nil {
			return
		}
		defer file.Close()
		bound, everywhere := matchRows(file, ip, source.Port())
		exact = append(exact, bound...)
		wildcard = append(wildcard, everywhere...)
	}
	mapped := address.As16()
	search(table+"6", mapped[:])
	if address.Is4() {
		search(table, address.AsSlice())
	}
	// An unconnected UDP socket is bound to its port on every address.
	if len(exact) == 0 && network != N.NetworkTCP {
		return soleOwner(wildcard)
	}
	return soleOwner(exact)
}

// soleOwner returns the UID all sockets share, or -1: the firewall acts on the owner, and a wrong one is
// worse than none.
func soleOwner(uids []int32) int32 {
	if len(uids) == 0 || slices.Min(uids) != slices.Max(uids) {
		return -1
	}
	return uids[0]
}

// matchRows returns the UIDs of the sockets bound to ip and port in the rows of a /proc/net table, and of
// those bound to port on every address.
func matchRows(table io.Reader, ip []byte, port uint16) (exact, wildcard []int32) {
	local := fmt.Sprintf("%X:%04X", nativeEndianIP(ip), port)
	anyLocal := fmt.Sprintf("%X:%04X", make([]byte, len(ip)), port)
	reader := bufio.NewReader(table)
	for {
		row, _, err := reader.ReadLine()
		if err != nil {
			return exact, wildcard
		}
		fields := strings.Fields(string(row))
		if len(fields) <= netIndexOfUid+2 {
			continue
		}
		address := fields[netIndexOfLocal]
		// A socket the app has closed has no inode, and in TIME_WAIT lists UID 0 instead of its owner.
		if address != local && address != anyLocal || fields[netIndexOfUid+2] == "0" {
			continue
		}
		uid, err := strconv.ParseInt(fields[netIndexOfUid], 10, 32)
		if err != nil {
			continue
		}
		if address == local {
			exact = append(exact, int32(uid))
		} else {
			wildcard = append(wildcard, int32(uid))
		}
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
