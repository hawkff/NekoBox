package libcore

import (
	"encoding/json"
	"sync"
	"sync/atomic"
	"time"

	"github.com/miekg/dns"
)

const dnsActivityLimit = 512

type dnsActivityEvent struct {
	Time   int64  `json:"time"`
	Domain string `json:"domain"`
	Type   string `json:"type"`
	UID    int32  `json:"uid"`
	dnsDecision
	Alias string `json:"alias"`
}

type dnsActivityBatch struct {
	Total    uint64             `json:"total"`
	Blocked  uint64             `json:"blocked"`
	Dropped  uint64             `json:"dropped"`
	Failures uint64             `json:"failures,omitempty"`
	Events   []dnsActivityEvent `json:"events"`
}

type dnsActivity struct {
	mu      sync.Mutex
	history atomic.Uint64 // odd while enabled; an exchange cannot cross a consent change
	batch   dnsActivityBatch
}

func (a *dnsActivity) setHistory(enabled bool) {
	a.mu.Lock()
	defer a.mu.Unlock()
	if (a.history.Load()&1 != 0) != enabled {
		a.history.Add(1)
	}
	if !enabled {
		a.batch.Events = nil
	}
}

func (a *dnsActivity) record(q dnsFilterQuery, alias string) {
	a.mu.Lock()
	defer a.mu.Unlock()
	a.batch.Total++
	if q.Blocked {
		a.batch.Blocked++
	} else if q.Source == "resolver_error" {
		a.batch.Failures++
	}
	if q.history&1 == 0 || q.history != a.history.Load() {
		return
	}
	if len(a.batch.Events) == dnsActivityLimit {
		a.batch.Dropped++
		return
	}
	a.batch.Events = append(a.batch.Events, dnsActivityEvent{
		Time: time.Now().UnixMilli(), Domain: q.domain, Type: dns.Type(q.question.Qtype).String(),
		UID: q.uid, dnsDecision: q.dnsDecision, Alias: alias,
	})
}

func (b *BoxInstance) SetDnsHistory(enabled bool) {
	if b.dnsFilter != nil {
		b.dnsFilter.activity.setHistory(enabled)
	}
}

func (b *BoxInstance) DrainDnsActivity() string {
	var batch dnsActivityBatch
	if b.dnsFilter != nil {
		a := &b.dnsFilter.activity
		a.mu.Lock()
		batch = a.batch
		a.batch.Events = nil
		a.mu.Unlock()
	}
	if batch.Events == nil {
		batch.Events = []dnsActivityEvent{}
	}
	data, _ := json.Marshal(batch)
	return string(data)
}
