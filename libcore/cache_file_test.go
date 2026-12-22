package libcore

import (
	"os"
	"path/filepath"
	"sync"
	"testing"
	"time"

	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/common/trafficcontrol"
	"github.com/sagernet/sing-box/experimental/clashmode"
	sblog "github.com/sagernet/sing-box/log"
	"github.com/sagernet/sing-box/option"
	"github.com/sagernet/sing/service"
	"golang.org/x/sys/unix"
)

// Cores side by side, as URL tests run them, open their own cache files: on the one sing-box picks by
// default, the second waited for the first's lock and failed with "initialize cache-file: timeout".
func TestCoresSideBySideOpenTheirOwnCacheFiles(t *testing.T) {
	t.Chdir(t.TempDir())
	started := time.Now()
	var instances []*BoxInstance
	for range 3 {
		instance, err := NewSingBoxInstance(`{"log":{"level":"panic"},"outbounds":[{"type":"direct","tag":"direct"}]}`, nil)
		if err != nil {
			t.Fatal(err)
		}
		// Closed again below; Close is safe to repeat, and this covers a test that stops early.
		t.Cleanup(func() { instance.Close() })
		instances = append(instances, instance)
		if err := instance.PreStart(); err != nil {
			t.Fatal(err)
		}
	}
	if waited := time.Since(started); waited > 5*time.Second {
		t.Fatalf("the cores waited %v for each other", waited)
	}
	if dirs, _ := filepath.Glob("core-cache-*"); len(dirs) != 3 {
		t.Fatalf("cache directories %v, want one a core", dirs)
	}
	for _, instance := range instances {
		if err := instance.Close(); err != nil {
			t.Fatal(err)
		}
	}
	if dirs, _ := filepath.Glob("core-cache-*"); len(dirs) != 0 {
		t.Fatalf("cache directories left after closing: %v", dirs)
	}
}

// A config that keeps a cache file of its own, as the running service's and full sing-box configs do, keeps
// it where sing-box puts it: at the path it names, or at cache.db when it only enables one.
func TestACoreKeepsTheCacheFileItsConfigKeeps(t *testing.T) {
	for _, c := range []struct{ cacheFile, file string }{
		{`{"enabled":true,"path":"named.db"}`, "named.db"},
		{`{"enabled":true}`, "cache.db"},
	} {
		t.Run(c.file, func(t *testing.T) {
			t.Chdir(t.TempDir())
			instance, err := NewSingBoxInstance(`{"log":{"level":"panic"},"experimental":{"cache_file":`+c.cacheFile+`},
				"outbounds":[{"type":"direct","tag":"direct"}]}`, nil)
			if err != nil {
				t.Fatal(err)
			}
			t.Cleanup(func() { instance.Close() })
			if err := instance.PreStart(); err != nil {
				t.Fatal(err)
			}
			if err := instance.Close(); err != nil {
				t.Fatal(err)
			}
			if _, err := os.Stat(c.file); err != nil {
				t.Fatalf("the config's cache file: %v", err)
			}
			if dirs, _ := filepath.Glob("core-cache-*"); len(dirs) != 0 {
				t.Fatalf("a core with its own cache file made %v", dirs)
			}
		})
	}
}

// A selector takes up the outbound it was last switched to from the cache file. A start that is for
// another one, as the app's are for the selected profile, has that forgotten before the core starts.
func TestACoreStartsWithItsConfigsOutboundOnceTheKeptOneIsForgotten(t *testing.T) {
	t.Chdir(t.TempDir())
	started := func(forget bool) *BoxInstance {
		instance, err := NewSingBoxInstance(`{"log":{"level":"panic"},"experimental":{"cache_file":{"enabled":true}},
			"outbounds":[{"type":"selector","tag":"proxy","outbounds":["first","second"],"default":"first"},
			{"type":"direct","tag":"first"},{"type":"direct","tag":"second"}]}`, nil)
		if err != nil {
			t.Fatal(err)
		}
		t.Cleanup(func() { instance.Close() })
		if forget {
			if err := instance.ForgetSelected(); err != nil {
				t.Fatal(err)
			}
		}
		if err := instance.PreStart(); err != nil {
			t.Fatal(err)
		}
		return instance
	}
	switched := started(false)
	if !switched.SelectOutbound("second") {
		t.Fatal("the selector did not take the switch")
	}
	switched.Close()
	kept := started(false)
	if selected := kept.SelectedOutbound(); selected != "second" {
		t.Fatalf("the core started with %q, where it keeps what it was switched to", selected)
	}
	kept.Close()
	// Forgetting is not a switch: twice in a row it still leaves the config's outbound.
	for range 2 {
		forgotten := started(true)
		if selected := forgotten.SelectedOutbound(); selected != "first" {
			t.Fatalf("the core started with %q after the kept outbound was forgotten", selected)
		}
		forgotten.Close()
	}
}

// A full config may send the core's log to stderr. Stderr is a file of its own in the app, not
// cut back while the process runs, so that log goes where the core's log goes anyway.
func TestACoreThatLogsToStderrLogsThroughTheApp(t *testing.T) {
	t.Chdir(t.TempDir())
	logFile, err := os.CreateTemp(t.TempDir(), "log")
	if err != nil {
		t.Fatal(err)
	}
	defer logFile.Close()
	log, limit, disabled := nekoLog, nekoLogMax, nekoLogDisable
	nekoLog, nekoLogMax, nekoLogDisable = logFile, 1<<20, false
	defer func() { nekoLog, nekoLogMax, nekoLogDisable = log, limit, disabled }()
	saved, err := unix.Dup(2)
	if err != nil {
		t.Fatal(err)
	}
	defer unix.Close(saved)
	printed, err := os.CreateTemp(t.TempDir(), "stderr")
	if err != nil {
		t.Fatal(err)
	}
	defer printed.Close()
	// Both the descriptor and the variable: the core's logger takes the variable, which the
	// test runner can point elsewhere.
	stderr := os.Stderr
	if err := unix.Dup2(int(printed.Fd()), 2); err != nil {
		t.Fatal(err)
	}
	os.Stderr = printed
	restore := sync.OnceFunc(func() {
		os.Stderr = stderr
		unix.Dup2(saved, 2)
	})
	defer restore()
	instance, err := NewSingBoxInstance(`{"log":{"level":"trace","output":"stderr"},"outbounds":[{"type":"direct","tag":"direct"}]}`, nil)
	if err == nil {
		err = instance.PreStart()
		instance.Close()
	}
	restore()
	if err != nil {
		t.Fatal(err)
	}
	if info, err := printed.Stat(); err != nil || info.Size() != 0 {
		text, _ := os.ReadFile(printed.Name())
		t.Fatalf("the core printed to stderr: %q", text)
	}
	if info, err := logFile.Stat(); err != nil || info.Size() == 0 {
		t.Fatalf("the core's log did not reach the app's: %v, %v", info, err)
	}
}

// With logging off a core runs without a log writer. What sing-box otherwise starts only next to one stays:
// the cache file always, the Clash mode when a rule asks for it.
func TestACoreWithLoggingOffKeepsItsCacheFileAndClashMode(t *testing.T) {
	disabled := nekoLogDisable
	nekoLogDisable = true
	t.Cleanup(func() { nekoLogDisable = disabled })
	for _, c := range []struct {
		name, options string
		clashMode     bool
	}{
		{"no cache file", ``, false},
		{"cache file off with a path", `"experimental":{"cache_file":{"path":"named.db"}},`, false},
		{"cache file", `"experimental":{"cache_file":{"enabled":true,"store_fakeip":true}},`, false},
		{"mode rule", `"route":{"rules":[{"clash_mode":"rule","outbound":"direct"}]},`, true},
	} {
		t.Run(c.name, func(t *testing.T) {
			t.Chdir(t.TempDir())
			instance, err := NewSingBoxInstance(`{"log":{"level":"panic"},`+c.options+`"outbounds":[{"type":"direct","tag":"direct"}]}`, nil)
			if err != nil {
				t.Fatal(err)
			}
			t.Cleanup(func() { instance.Close() })
			if err := instance.PreStart(); err != nil {
				t.Fatal(err)
			}
			if service.FromContext[adapter.CacheFile](instance.ctx) == nil {
				t.Fatal("no cache file")
			}
			if mode := service.PtrFromContext[clashmode.Manager](instance.ctx); (mode != nil) != c.clashMode {
				t.Fatalf("Clash mode: %v, want %v", mode != nil, c.clashMode)
			}
			if tracker := service.PtrFromContext[trafficcontrol.Manager](instance.ctx); (tracker != nil) != c.clashMode {
				t.Fatalf("the core's own connection tracker: %v, want %v", tracker != nil, c.clashMode)
			}
		})
	}
}

// The app's log takes the lines up to the level the config names, and all of them when it names none.
func TestTheAppsLogKeepsToTheConfigsLevel(t *testing.T) {
	logFile, err := os.CreateTemp(t.TempDir(), "log")
	if err != nil {
		t.Fatal(err)
	}
	defer logFile.Close()
	log, limit, disabled := nekoLog, nekoLogMax, nekoLogDisable
	nekoLog, nekoLogMax, nekoLogDisable = logFile, 1<<20, false
	defer func() { nekoLog, nekoLogMax, nekoLogDisable = log, limit, disabled }()
	for _, options := range []option.Options{{Log: &option.LogOptions{Level: "warn"}}, {}} {
		writer := platformLogWriter(options)
		writer.WriteMessage(sblog.LevelError, "error")
		writer.WriteMessage(sblog.LevelWarn, "warn")
		writer.WriteMessage(sblog.LevelInfo, "info")
	}
	if logged, err := os.ReadFile(logFile.Name()); err != nil || string(logged) != "error\nwarn\nerror\nwarn\ninfo\n" {
		t.Fatalf("logged %q, %v", logged, err)
	}
}
