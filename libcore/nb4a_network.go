package libcore

import (
	"errors"

	"github.com/sagernet/sing-box/common/dialer"
)

// Wire the dialer hook for per-protocol Android network (APN) binding:
// resolve logical network names through the NB4A Java interface
// (MmsNetworkKeeper on the Kotlin side) at dial time.
func init() {
	dialer.AndroidNetworkHandleResolver = func(name string) (int64, error) {
		if intfBox == nil {
			return 0, errors.New("nb4a platform interface is not initialized")
		}
		return intfBox.AndroidNetworkHandle(name)
	}
}
