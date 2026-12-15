package libcore

import (
	"encoding/json"
	"sync"
	"sync/atomic"
	"time"

	"github.com/miekg/dns"
)

const dnsActivityLimit = 512

// Only fixed codes belong in the anonymous session summary, never error text.
type dnsActivityFailure struct {
	Time     int64  `json:"time"`
	Location string `json:"location"`
	Reason   string `json:"reason"`
}

type dnsActivityEvent struct {
	Time   int64  `json:"time"`
	Domain string `json:"domain"`
	Type   string `json:"type"`
	UID    int32  `json:"uid"`
	dnsDecision
	Alias   string              `json:"alias"`
	Failure *dnsActivityFailure `json:"failure,omitempty"`
}

type dnsActivityBatch struct {
	Total    uint64              `json:"total"`
	Blocked  uint64              `json:"blocked"`
	Dropped  uint64              `json:"dropped"`
	Failures uint64              `json:"failures,omitempty"`
	Failure  *dnsActivityFailure `json:"failure,omitempty"`
	Events   []dnsActivityEvent  `json:"events"`
}

type dnsActivity struct {
	mu          sync.Mutex
	order       atomic.Uint64
	lastFailure uint64
	history     atomic.Uint64 // odd while enabled; an exchange cannot cross a consent change
	batch       dnsActivityBatch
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
	var failure *dnsActivityFailure
	if q.Blocked {
		a.batch.Blocked++
	}
	// A live resolver reply can still be blocked by a CNAME rule.
	if q.Source == "resolver_error" {
		a.batch.Failures++
		failure = &dnsActivityFailure{time.Now().UnixMilli(), q.location, q.reason}
		a.lastFailure = a.order.Add(1)
		a.batch.Failure = failure
	} else if q.answer != nil && q.answer.received.Load() > a.lastFailure {
		a.batch.Failure = nil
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
		UID: q.uid, dnsDecision: q.dnsDecision, Alias: alias, Failure: failure,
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
		if f := a.batch.Failure; f != nil && time.Since(time.UnixMilli(f.Time)) >= time.Minute {
			a.batch.Failure = nil
		}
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
