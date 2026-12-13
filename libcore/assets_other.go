//go:build !android

package libcore

import "github.com/sagernet/sing-box/option"

func bundledAdRules() ([]option.HeadlessRule, error) { return nil, errDNSPolicy }

func extractAssets() {}
