
package junbridge

import (
	"errors"
	"sync"
	"sync/atomic"

	"localhost/Intra/Android/app/src/go/backend"
	"localhost/Intra/Android/app/src/go/intra"
)

type eventListener struct{}

func (eventListener) OnTCPSocketClosed(*intra.TCPSocketSummary) {}
func (eventListener) OnUDPSocketClosed(*intra.UDPSocketSummary) {}

var (
	sessionsMu sync.Mutex
	sessions   = make(map[int64]*backend.Session)
	nextID     atomic.Int64
)

func Start(fd int, fakeDNS string, dohURL string, dohServerIPs string) (int64, error) {
	if fd < 0 {
		return 0, errors.New("invalid VPN file descriptor")
	}
	if fakeDNS == "" || dohURL == "" {
		return 0, errors.New("fake DNS and DoH URL are required")
	}

	dohServer, err := backend.NewDoHServer(dohURL, dohServerIPs, nil, nil)
	if err != nil {
		return 0, err
	}

	session, err := backend.ConnectSession(fd, fakeDNS, dohServer, nil, eventListener{})
	if err != nil {
		return 0, err
	}

	id := nextID.Add(1)
	sessionsMu.Lock()
	sessions[id] = session
	sessionsMu.Unlock()

	return id, nil
}

func Stop(id int64) error {
	sessionsMu.Lock()
	session, ok := sessions[id]
	if ok {
		delete(sessions, id)
	}
	sessionsMu.Unlock()

	if !ok {
		return errors.New("Intra session not found")
	}

	session.Disconnect()
	return nil
}
