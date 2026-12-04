package libcore

import (
	"errors"

	"golang.org/x/crypto/scrypt"
)

// The one scrypt tuple encrypted backups accept (Aegis's; about 32 MiB). It is fixed here so a backup file cannot
// choose the work factor the app runs.
const (
	backupScryptN = 32768
	backupScryptR = 8
	backupScryptP = 1
	backupSaltLen = 32
	backupKeyLen  = 32
)

// BackupKey derives the AES-256 key of an encrypted backup from its password and 32-byte salt.
func BackupKey(password string, salt []byte) ([]byte, error) {
	if len(salt) != backupSaltLen {
		return nil, errors.New("backup salt must be 32 bytes")
	}
	return scryptKey(password, salt, backupScryptN)
}

func scryptKey(password string, salt []byte, n int) ([]byte, error) {
	return scrypt.Key([]byte(password), salt, n, backupScryptR, backupScryptP, backupKeyLen)
}
