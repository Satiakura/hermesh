package mobile

import (
	"errors"
	"os"
	"path/filepath"
	"regexp"
)

var workspaceCleanupID = regexp.MustCompile(`^o_[a-z2-7]{24}$`)

// Keep the marker outside the profile directory so process death, relay
// erasures and completed native cleanup cannot lose the pending app cleanup.
func noteWorkspaceErase(dataDir, ownerID string) error {
	if !workspaceCleanupID.MatchString(ownerID) {
		return errors.New("invalid workspace cleanup identity")
	}
	dir := filepath.Join(dataDir, "erase-cleanup")
	if err := os.MkdirAll(dir, 0700); err != nil {
		return err
	}
	f, err := os.OpenFile(filepath.Join(dir, ownerID), os.O_CREATE|os.O_EXCL|os.O_WRONLY, 0600)
	if errors.Is(err, os.ErrExist) {
		return nil // A previous call already left this owner-scoped marker.
	}
	if err != nil {
		return err
	}
	return f.Close()
}
