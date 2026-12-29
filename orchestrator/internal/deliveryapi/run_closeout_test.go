package deliveryapi

import (
	"testing"
	"time"
)

func TestRunCloseoutConfigurationIsStrict(t *testing.T) {
	const run = `"runId":"11111111-1111-4111-8111-111111111111"`
	settings, err := parseRunCloseout([]byte(`{"binarySha256":"x","closeout":{` + run + `,"state":"CANCEL_REQUESTED","runVersion":9,"remoteOutcome":"NO_SEND","remoteCheckedAt":"2026-12-29T08:00:00Z"}}`))
	if err != nil || settings.Closeout.RunVersion != 9 || !settings.Closeout.RemoteCheckedAt.Equal(time.Date(2026, 12, 29, 8, 0, 0, 0, time.UTC)) {
		t.Fatal("exact Owner configuration rejected", err)
	}
	for name, body := range map[string]string{
		"missing-run": `{"binarySha256":"x","closeout":{"state":"PLANNING","runVersion":2}}`,
		"unknown":     `{"binarySha256":"x","closeout":{` + run + `,"force":true}}`,
		"duplicate":   `{"binarySha256":"x","closeout":{` + run + `,` + run + `}}`,
		"trailing":    `{"binarySha256":"x","closeout":{` + run + `}} {}`,
	} {
		if _, err := parseRunCloseout([]byte(body)); err == nil {
			t.Fatalf("%s configuration accepted", name)
		}
	}
	if RunCloseout("run-closeout-force") == nil {
		t.Fatal("unsupported closeout action accepted")
	}
}
