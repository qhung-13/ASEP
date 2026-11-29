package deliveryapi

import "testing"

func TestVnT16RecoveryCannotAttachToDevelopmentDatabase(t *testing.T) {
	for _, test := range []struct {
		dsn, ca string
		want    bool
	}{
		{"postgres://dummy:dummy@127.0.0.1:55433/asep", "/etc/asep/pki/postgres-ca.crt", true},
		{"postgres://dummy:dummy@127.0.0.1:55432/asep", "/etc/asep/pki/postgres-ca.crt", false},
		{"postgres://dummy:dummy@127.0.0.1:55433/another", "/etc/asep/pki/postgres-ca.crt", false},
		{"postgres://dummy:dummy@example.invalid:55433/asep", "/etc/asep/pki/postgres-ca.crt", false},
		{"postgres://dummy:dummy@127.0.0.1:55433/asep", "/tmp/dummy-ca.crt", false},
	} {
		if vnT16Target(test.dsn, test.ca) != test.want {
			t.Fatal("unexpected isolated target decision")
		}
	}
}
