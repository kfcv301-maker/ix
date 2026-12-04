package service

import (
	"net"
	"time"

	"github.com/go-gost/core/service"
)

// NewPausedService keeps a saved rule registered without opening a listener.
// Resuming the rule replaces this entry with a live service.
func NewPausedService(network, address string) service.Service {
	return &pausedService{
		address: configuredAddress{network: network, address: address},
		status:  Status{createTime: time.Now(), state: StateClosed},
	}
}

type pausedService struct {
	address configuredAddress
	status  Status
}

func (s *pausedService) Addr() net.Addr  { return s.address }
func (s *pausedService) Status() *Status { return &s.status }
func (*pausedService) Serve() error      { return nil }
func (*pausedService) Close() error      { return nil }

// The caller saves the policy. There are no live connections to update.
func (*pausedService) SetUserProtocolPolicy(policy UserProtocolPolicy) error {
	return policy.Validate()
}

type configuredAddress struct {
	network, address string
}

func (a configuredAddress) Network() string { return a.network }
func (a configuredAddress) String() string  { return a.address }
