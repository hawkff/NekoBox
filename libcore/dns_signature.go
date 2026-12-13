package libcore

import (
	"bytes"
	"crypto/ed25519"
	"io"
	"os"

	"filippo.io/edwards25519"
)

// VerifyDnsListSignature checks the exact staged bytes, before parsing or normalizing lines.
func VerifyDnsListSignature(inputPath string, publicKey, signature []byte) bool {
	if len(publicKey) != ed25519.PublicKeySize || len(signature) != ed25519.SignatureSize {
		return false
	}
	// A small-order pin can accept signatures made without a private key.
	point, err := new(edwards25519.Point).SetBytes(publicKey)
	if err != nil || !bytes.Equal(point.Bytes(), publicKey) || point.MultByCofactor(point).Equal(edwards25519.NewIdentityPoint()) == 1 {
		return false
	}
	file, err := os.Open(inputPath)
	if err != nil {
		return false
	}
	defer file.Close()
	stat, err := file.Stat()
	if err != nil || !stat.Mode().IsRegular() || stat.Size() <= 0 || stat.Size() > dnsListBytes {
		return false
	}
	data := make([]byte, stat.Size())
	if _, err := io.ReadFull(file, data); err != nil {
		return false
	}
	var extra [1]byte
	_, err = file.Read(extra[:])
	return err == io.EOF && ed25519.Verify(publicKey, data, signature)
}
