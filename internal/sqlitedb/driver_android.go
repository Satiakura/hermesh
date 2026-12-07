//go:build cgo

package sqlitedb

// The NDK builds SQLite for Android's libc. Android does not expose its own
// SQLite library through the public NDK, so use the bundled version.
import _ "github.com/mattn/go-sqlite3"

const (
	driverName        = "sqlite3"
	busyTimeout       = "_busy_timeout=5000"
	writerOptions     = busyTimeout + "&_journal_mode=WAL&_foreign_keys=1&_synchronous=NORMAL"
	readerOptions     = busyTimeout + "&_query_only=1&_foreign_keys=1&_synchronous=FULL"
	checkpointOptions = busyTimeout + "&_synchronous=FULL"
)
