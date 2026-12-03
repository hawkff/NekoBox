package libcore

import (
	"encoding/hex"
	"testing"
)

func TestBackupKeyMatchesRFC7914(t *testing.T) {
	// RFC 7914 section 12, third vector (N=16384, r=8, p=1): the first 32 of its 64 bytes.
	key, err := scryptKey("pleaseletmein", []byte("SodiumChloride"), 16384)
	if err != nil {
		t.Fatal(err)
	}
	if got := hex.EncodeToString(key); got != "7023bdcb3afd7348461c06cd81fd38ebfda8fbba904f8e3ea9b543f6545da1f2" {
		t.Fatalf("got %s", got)
	}
}

func TestBackupKeyUsesTheFixedTuple(t *testing.T) {
	salt := make([]byte, 32)
	for i := range salt {
		salt[i] = byte(i)
	}
	// Known answers from Python's hashlib.scrypt(n=32768, r=8, p=1, dklen=32); the second password is UTF-8.
	for password, want := range map[string]string{
		"correct horse battery staple": "450fa69545f7a2062c718965069c38be27c1789f5e8cf9b00acb95fdcc54c43d",
		"пароль-ключ":                  "c3ec8734cd295bb0aa7d35d566f2d4679272dadd2ce61487014fcdc3a29b2454",
	} {
		key, err := BackupKey(password, salt)
		if err != nil {
			t.Fatal(err)
		}
		if got := hex.EncodeToString(key); got != want {
			t.Fatalf("%q: got %s", password, got)
		}
	}
}

func TestBackupKeyRefusesOtherSaltLengths(t *testing.T) {
	for _, n := range []int{0, 16, 31, 33, 64} {
		if _, err := BackupKey("password", make([]byte, n)); err == nil {
			t.Fatalf("salt of %d bytes accepted", n)
		}
	}
}
