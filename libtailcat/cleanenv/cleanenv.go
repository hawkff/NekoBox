// Package cleanenv removes proxy settings and Tailscale knobs from the environment. Go initializes packages in
// import path order among those whose imports are ready, and this one needs only os and strings, so it runs
// before tailscale.com/envknob and the packages that register knobs at init.
package cleanenv

import (
	"os"
	"strings"
)

func init() {
	for _, entry := range os.Environ() {
		name, _, _ := strings.Cut(entry, "=")
		if strings.HasSuffix(strings.ToUpper(name), "_PROXY") || strings.HasPrefix(name, "TS_") {
			os.Unsetenv(name)
		}
	}
}
