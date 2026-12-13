package libcore

import (
	"crypto/ed25519"
	"os"
	"path/filepath"
	"testing"
)

func TestVerifyDnsListSignature(t *testing.T) {
	key, signer, err := ed25519.GenerateKey(nil)
	if err != nil {
		t.Fatal(err)
	}
	path := filepath.Join(t.TempDir(), "input")
	list := []byte("\xef\xbb\xbfexample.org\r\n")
	if err := os.WriteFile(path, list, 0600); err != nil {
		t.Fatal(err)
	}
	signature := ed25519.Sign(signer, list)
	if !VerifyDnsListSignature(path, key, signature) {
		t.Fatal("rejected a valid signature")
	}
	other, _, err := ed25519.GenerateKey(nil)
	if err != nil {
		t.Fatal(err)
	}
	identity, forgery := make([]byte, 32), make([]byte, 64)
	identity[0], forgery[0] = 1, 1
	if VerifyDnsListSignature(path, key[:31], signature) || VerifyDnsListSignature(path, key, signature[:63]) ||
		VerifyDnsListSignature(path, other, signature) || VerifyDnsListSignature(path, identity, forgery) ||
		VerifyDnsListSignature(path, key, ed25519.Sign(signer, []byte("example.org\n"))) {
		t.Fatal("accepted an invalid pin, signature, or normalized message")
	}
	if err := os.Truncate(path, dnsListBytes+1); err != nil {
		t.Fatal(err)
	}
	if VerifyDnsListSignature(path, key, signature) {
		t.Fatal("accepted an oversized list")
	}
}
