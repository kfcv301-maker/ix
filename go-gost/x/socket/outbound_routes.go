package socket

import (
	"encoding/json"
	"errors"
	"maps"
	"slices"

	"github.com/go-gost/x/internal/util/outbound"
	"github.com/go-gost/x/registry"
)

const outboundPageSize = 12

type outboundPage struct {
	Version    int            `json:"version"`
	Routes     []outbound.Row `json:"routes"`
	NextOffset *int           `json:"nextOffset,omitempty"`
}

func getOutboundRoutes(data any) (outboundPage, error) {
	var request struct {
		Offset int `json:"offset"`
	}
	payload, err := json.Marshal(data)
	if err != nil || json.Unmarshal(payload, &request) != nil || request.Offset < 0 {
		return outboundPage{}, errors.New("invalid outbound route offset")
	}

	result := outboundPage{Version: 1, Routes: make([]outbound.Row, 0, outboundPageSize)}
	services := registry.ServiceRegistry().GetAll()
	offset := request.Offset
	for _, name := range slices.Sorted(maps.Keys(services)) {
		source, ok := services[name].(interface{ OutboundRoutes() *outbound.Routes })
		if !ok {
			continue
		}
		routes := source.OutboundRoutes()
		count := routes.Len()
		if offset >= count {
			offset -= count
			continue
		}
		for ; offset < count; offset++ {
			if len(result.Routes) == outboundPageSize {
				next := request.Offset + len(result.Routes)
				result.NextOffset = &next
				return result, nil
			}
			result.Routes = append(result.Routes, routes.Row(offset))
		}
		offset = 0
	}
	return result, nil
}
