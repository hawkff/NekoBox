package main

import (
	"bytes"
	"encoding/json"
	"io"
	"strings"
	"time"

	"github.com/tailscale/tailcat"
	"tailscale.com/types/key"
)

const (
	maxToolInput = 2048
	toolDeadline = 2 * time.Second
)

// runTool answers genkey, pubkey and parse offline from a bounded input. Answers never repeat the input.
func runTool(name string, stdin io.Reader, stdout io.Writer) int {
	var answer any
	switch name {
	case "genkey":
		private := key.NewNode()
		privateText, _ := private.MarshalText()
		publicText, _ := private.Public().MarshalText()
		answer = map[string]string{"private": string(privateText), "public": string(publicText)}
	case "pubkey":
		input, ok := readToolInput(stdin)
		var private key.NodePrivate
		if !ok || !strings.HasPrefix(input, "privkey:") || private.UnmarshalText([]byte(input)) != nil || private.IsZero() {
			answer = map[string]any{"ok": false, "code": "malformed"}
			break
		}
		publicText, _ := private.Public().MarshalText()
		answer = map[string]string{"public": string(publicText)}
	case "parse":
		input, ok := readToolInput(stdin)
		answer = parseAnswer(input, ok)
	}
	line, _ := json.Marshal(answer)
	stdout.Write(append(line, '\n'))
	return exitStop
}

func readToolInput(stdin io.Reader) (string, bool) {
	input, err := io.ReadAll(io.LimitReader(stdin, maxToolInput+1))
	if err != nil || len(input) > maxToolInput {
		return "", false
	}
	return string(bytes.TrimSpace(input)), true
}

func parseAnswer(input string, ok bool) map[string]any {
	if ok && !strings.HasPrefix(input, "tc") {
		return map[string]any{"ok": false, "code": "not_tailcat"}
	}
	info, err := tailcat.ParseAddr(tailcat.Addr(input))
	if !ok || err != nil {
		return map[string]any{"ok": false, "code": "malformed"}
	}
	if info.ServerDiscoPublic.IsZero() {
		return map[string]any{"ok": false, "code": "legacy"}
	}
	relay := "default"
	if len(info.Region) > 0 {
		relay = "embedded"
	}
	return map[string]any{"ok": true, "hybrid": info.Hybrid, "psk": !info.PresharedKey.IsZero(), "relay": relay}
}
