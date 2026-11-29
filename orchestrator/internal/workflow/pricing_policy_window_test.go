package workflow

import (
	"strings"
	"testing"
	"time"
)

func TestPricingPolicyWindowBoundsAndStableAudit(t *testing.T) {
	now := time.Date(2026, 11, 26, 4, 0, 0, 0, time.UTC)
	p := PricingPolicyWindow{"00000000-0000-4000-8000-000000000001", "00000000-0000-4000-8000-000000000002", "00000000-0000-4000-8000-000000000003", "00000000-0000-4000-8000-000000000004", strings.Repeat("a", 64), strings.Repeat("b", 40), strings.Repeat("c", 40), strings.Repeat("d", 64), now.Add(-time.Hour), now.Add(-time.Second), now.Add(time.Hour), 0}
	if !p.valid(now) || p.reference() != p.reference() {
		t.Fatal("valid window")
	}
	for _, fault := range []string{"future", "expired", "unbounded", "candidate", "old-policy"} {
		q := p
		switch fault {
		case "future":
			q.StartsAt = now.Add(time.Second)
		case "expired":
			q.ExpiresAt = now.Add(10 * time.Minute)
		case "unbounded":
			q.ExpiresAt = q.StartsAt.Add(6*time.Hour + time.Second)
		case "candidate":
			q.CandidateSHA = "agent-assertion"
		case "old-policy":
			q.OldExpiresAt = q.StartsAt.Add(time.Second)
		}
		if q.valid(now) {
			t.Fatal("invalid window", fault)
		}
		if q.reference() == p.reference() {
			t.Fatal("unbound audit", fault)
		}
	}
	for _, pair := range [][2]int64{{6, 2}, {7, 1}, {8, 2}, {7, 3}} {
		if pricingVersion(pair[0], pair[1]) {
			t.Fatal("unbound epoch/version", pair)
		}
	}
	next := p
	next.NextEpoch = 3
	if !next.valid(now) || next.reference() == p.reference() {
		t.Fatal("epoch 3 requires a distinct audit reference")
	}
	next.NextEpoch = 4
	if next.valid(now) || pricingVersion(9, 4) {
		t.Fatal("unapproved epoch admitted")
	}
	if !pricingVersion(6, 1) || !pricingVersion(7, 2) || !pricingVersion(8, 3) {
		t.Fatal("supported epoch/version")
	}
}
