package procfs

import (
	"net/netip"
	"strings"
	"testing"
	"testing/fstest"
)

// row is a /proc/net row as a little-endian kernel prints it.
func row(local, state, uid string) string {
	return inodeRow(local, state, uid, "4242")
}

func inodeRow(local, state, uid, inode string) string {
	return "   0: " + local + " 00000000:0000 " + state + " 00000000:00000000 00:00000000 00000000 " + uid + "        0 " + inode + " 1 0 100 0 0 10 0\n"
}

func TestSearchTables(t *testing.T) {
	local, uid := netIndexOfLocal, netIndexOfUid
	netIndexOfLocal, netIndexOfUid = 1, 7
	t.Cleanup(func() { netIndexOfLocal, netIndexOfUid = local, uid })

	const (
		header   = "  sl  local_address rem_address   st tx_queue rx_queue tr tm->when retrnsmt   uid  timeout inode\n"
		v4       = "010013AC:9C40" // 172.19.0.1:40000
		mapped   = "0000000000000000FFFF0000010013AC:9C40"
		v6       = "B80D0120000000000000000001000000:9C40" // 2001:db8::1, port 40000
		anyV4    = "00000000:9C40"
		anyV6    = "00000000000000000000000000000000:9C40"
		otherV6  = "00000000000000000000000000000000:9C41"
		sourceV4 = "172.19.0.1:40000"
		sourceV6 = "[2001:db8::1]:40000"
	)
	for _, tc := range []struct {
		name, network, source string
		four, six             string
		want                  int32
	}{
		{"dual-stack TCP", "tcp", sourceV4, "", row(mapped, "01", "10123"), 10123},
		{"IPv4 TCP", "tcp", sourceV4, row(v4, "01", "10124"), "", 10124},
		{"mapped source", "tcp", "[::ffff:172.19.0.1]:40000", row(v4, "01", "10124"), "", 10124},
		{"IPv6 TCP", "tcp", sourceV6, row(anyV4, "0A", "10001"), row(v6, "01", "10125"), 10125},
		{"closed dual-stack socket", "tcp", sourceV4, row(v4, "01", "10124"), inodeRow(mapped, "06", "0", "0"), 10124},
		{"socket closed on one side", "tcp", sourceV4, "", inodeRow(mapped, "05", "0", "0") + row(mapped, "01", "10123"), 10123},
		{"one port, two apps", "tcp", sourceV4, "", row(mapped, "01", "10123") + row(mapped, "01", "10124"), -1},
		{"one port, two apps, two tables", "tcp", sourceV4, row(v4, "01", "10124"), row(mapped, "01", "10123"), -1},
		{"TCP listener", "tcp", sourceV4, row(anyV4, "0A", "10126"), row(anyV6, "0A", "10126"), -1},
		{"connected UDP", "udp", sourceV4, row(anyV4, "07", "10001"), row(anyV6, "07", "10002") + row(mapped, "01", "10127"), 10127},
		{"unconnected dual-stack UDP", "udp", sourceV4, "", row(otherV6, "07", "10001") + row(anyV6, "07", "10128"), 10128},
		{"unconnected IPv4 UDP", "udp", sourceV4, row(anyV4, "07", "10129"), "", 10129},
		{"one owner in both tables", "udp", sourceV4, row(anyV4, "07", "10130"), row(anyV6, "07", "10130"), 10130},
		{"owners in both tables", "udp", sourceV4, row(anyV4, "07", "10131"), row(anyV6, "07", "10132"), -1},
		{"owners in one table", "udp", sourceV6, "", row(anyV6, "07", "10131") + row(anyV6, "07", "10132") + row(anyV6, "07", "10131"), -1},
		{"IPv4 socket, IPv6 source", "udp", sourceV6, row(anyV4, "07", "10133"), "", -1},
		{"no socket", "udp", sourceV4, "", strings.Repeat(row(otherV6, "07", "10001"), 3), -1},
	} {
		t.Run(tc.name, func(t *testing.T) {
			tables := fstest.MapFS{
				tc.network:       {Data: []byte(header + tc.four)},
				tc.network + "6": {Data: []byte(header + tc.six)},
			}
			if got := searchTables(tables, tc.network, netip.MustParseAddrPort(tc.source)); got != tc.want {
				t.Fatalf("owner %d, want %d", got, tc.want)
			}
		})
	}
}
